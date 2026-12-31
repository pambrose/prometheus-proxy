package io.prometheus.agent

import io.prometheus.common.AgentValues.shownMessage
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.ShownThrowable
import io.prometheus.common.rootCause
import io.prometheus.common.shownRootCause
import io.prometheus.common.summary
import kotlin.concurrent.atomics.AtomicBoolean
import com.pambrose.common.delegate.AtomicDelegates.atomicBoolean
import com.pambrose.common.dsl.GrpcDsl.channel
import com.pambrose.common.util.hostInfo
import io.prometheus.common.MetricBuilders.metricLabel
import com.pambrose.common.utils.TlsContext
import com.pambrose.common.utils.TlsContext.Companion.PLAINTEXT_CONTEXT
import com.google.protobuf.ByteString.copyFrom
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.grpc.ClientInterceptors
import io.grpc.ManagedChannel
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.netty.NettyChannelBuilder
import io.netty.channel.ChannelOption.CONNECT_TIMEOUT_MILLIS
import io.prometheus.Agent
import io.prometheus.agent.AgentOptions.Companion.DEFAULT_GRPC_PORT
import io.prometheus.common.DefaultObjects.EMPTY_INSTANCE
import io.prometheus.common.DeferredClientInterceptor
import io.prometheus.common.Messages.BLANK_AGENT_ID_MSG
import io.prometheus.common.Messages.BLANK_PATH_MSG
import io.prometheus.common.ScrapeResults
import io.prometheus.common.TlsMaterial
import io.prometheus.common.Utils.failureKey
import io.prometheus.common.Utils.HostPort
import io.prometheus.common.Utils.parseEndpointList
import io.prometheus.common.runCatchingNonFatal
import io.prometheus.common.receiveCatchingWithin
import io.prometheus.common.Utils.sanitizeUrl
import io.prometheus.agent.relay.RelayTransport
import io.prometheus.grpc.AgentInfo
import io.prometheus.grpc.ChunkedScrapeResponse
import io.prometheus.grpc.DashboardRequest
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.ProxyServiceGrpcKt
import io.prometheus.grpc.RegisterPathRequestKt
import io.prometheus.grpc.RegisterPathResponse
import io.prometheus.grpc.ScrapeRequest
import io.prometheus.grpc.ScrapeResponse
import io.prometheus.grpc.UnregisterPathResponse
import io.prometheus.grpc.agentInfo
import io.prometheus.grpc.chunkData
import io.prometheus.grpc.chunkedScrapeResponse
import io.prometheus.grpc.heartBeatRequest
import io.prometheus.grpc.pathMapSizeRequest
import io.prometheus.grpc.registerAgentRequest
import io.prometheus.grpc.registerPathRequest
import io.prometheus.grpc.scrapeResponse
import io.prometheus.grpc.summaryData
import io.prometheus.grpc.unregisterPathRequest
import kotlin.concurrent.atomics.AtomicInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.consume
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.CRC32
import kotlin.concurrent.atomics.plusAssign
import kotlin.concurrent.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

/**
 * Outcome of a single [AgentGrpcService.sendHeartBeat] call, used by the agent's heartbeat loop to
 * decide whether the connection is healthy or should be torn down so the run loop reconnects.
 */
internal enum class HeartBeatResult {
  /** The proxy acknowledged the heartbeat; the connection is healthy. */
  SUCCESS,

  /** The proxy refused the heartbeat, usually because it evicted this agent's context; reconnect immediately. */
  EVICTED,

  /** The heartbeat RPC failed (deadline/transport/other); tolerated up to a threshold before reconnecting. */
  TRANSIENT_FAILURE,
}

/**
 * How agent_scrape_result_count_total counts one result: as its [type] once gRPC takes the result's last message to
 * send, or as dropped once a message of it can't be, the connection having ended first; whichever comes first, once.
 * It holds the label alone: holding the result kept its body in memory as long as a message of it was queued.
 */
internal class ResultCount(
  private val type: String,
) {
  private val counted = AtomicBoolean(false)

  fun sent(agent: Agent) = count(agent, type)

  fun dropped(agent: Agent) = count(agent, AgentMetrics.RESULT_DROPPED)

  private fun count(
    agent: Agent,
    countedAs: String,
  ) {
    if (counted.compareAndSet(expectedValue = false, newValue = true))
      agent.countScrapeResult(countedAs)
  }
}

/**
 * A message for the proxy, with the [count] of the result it belongs to, null for a dashboard's scrape, which the
 * metric leaves out. A chunked result's messages share one; only its [last], the summary, counts it as sent.
 */
internal class Outgoing<T>(
  private val message: T,
  private val count: ResultCount?,
  private val last: Boolean = true,
) {
  /** The message, as gRPC takes it to send. */
  fun sent(agent: Agent): T = message.also { if (last) count?.sent(agent) }

  /** The connection ended with the message unsent. */
  fun dropped(agent: Agent) = count?.dropped(agent)
}

// What tells one failed connect call from another: its gRPC status code, or class without one. Running out of time
// counts as UNAVAILABLE, the proxy not having been reached either way, and causeKey tells the two apart: one outage can
// go back and forth between them, as each time the agent starts over (see ConnectionBinding) with a name whose
// addresses never answer.
private fun connectFailureKey(e: Throwable): String =
  failureKey(e).let { if (it == Status.Code.DEADLINE_EXCEEDED.name) Status.Code.UNAVAILABLE.name else it }

// What tells one failed connect's cause from another's under the same key: its last cause's own status code, or class
// and message without one, since only the message tells an HTTP proxy's 407 from its 403, or one TLS alert from
// another. A failure with no cause under it is told by its status code or class alone. Redacted and cut as a log line
// shows it, since the activity feed's group holds it, which goes to a proxy that shows the agent.
private fun causeKey(e: Throwable): String {
  val cause = e.rootCause
  return shownMessage(failureKey(cause, withMessage = cause !== e))
}

/**
 * gRPC client that manages the agent's connection to the proxy.
 *
 * Handles the full gRPC lifecycle: channel and stub creation, TLS configuration, agent
 * registration, path registration/unregistration, heartbeat sending, and bidirectional
 * scrape request/response streaming (including chunked transfers for large payloads).
 * Supports reconnection by resetting stubs and channels on demand.
 *
 * @param agent the parent [Agent] instance
 * @param options agent configuration options (proxy hostname, keepalive, TLS, etc.)
 * @param inProcessServerName the in-process server name (empty for Netty mode)
 * @see io.prometheus.Agent
 * @see AgentConnectionContext
 * @see AgentHttpService
 */
internal class AgentGrpcService(
  internal val agent: Agent,
  private val options: AgentOptions,
  private val inProcessServerName: String,
  private val timeSource: TimeSource = TimeSource.Monotonic,
) {
  private val grpcLock = ReentrantLock()
  private var grpcStarted by atomicBoolean(false)

  // How long either side leaves a stream without a message before it sends a keepalive, as the proxy this connection
  // registered with says in its answer to registerAgent. INFINITE when it gives 0: keepalives off, or a proxy predating
  // them, which would take one for a result.
  @Volatile
  internal var streamKeepalive = Duration.INFINITE
    private set

  /**
   * Whether the proxy this connection registered with wants the agent's dashboard
   * (`RegisterAgentResponse.dashboard_relay`), so the connection runs the relay ([Agent.relay]). False before each
   * registration, and after one that fails.
   */
  @Volatile
  internal var proxyWantsRelay = false

  /** The relay's streams on the connection's current stub, for the agent the proxy registered. */
  internal val relayTransport: RelayTransport =
    object : RelayTransport {
      override fun requests(): Flow<DashboardRequest> = streamFromProxy { grpcStub.readDashboardRequestsFromProxy(it) }

      override suspend fun write(updates: Flow<DashboardUpdate>) {
        val _ = grpcStub.writeDashboardUpdatesToProxy(updates)
      }
    }

  // Latched by shutDownChannelPermanently() and never cleared: the agent is stopping for good, so no
  // further channel may be created. Read and written only under grpcLock, which is what makes the
  // stop-vs-reconnect ordering decisive rather than racy.
  private var shutDownRequested by atomicBoolean(false)

  // Installed on every channel a reconnect builds, but built once, on the first call: see Agent.tracing.
  private val tracingInterceptor =
    DeferredClientInterceptor { checkNotNull(agent.tracing).grpcTracing.newClientInterceptor() }

  internal lateinit var grpcStub: ProxyServiceGrpcKt.ProxyServiceCoroutineStub

  // Deadline applied to all unary RPCs. Set to 0 to disable (e.g., in tests).
  internal var unaryDeadlineSecs = options.unaryDeadlineSecs.toLong()

  private fun unaryStub() = stubWithDeadline(unaryDeadlineSecs)

  private fun stubWithDeadline(deadlineSecs: Long) =
    if (deadlineSecs > 0) grpcStub.withDeadlineAfter(deadlineSecs, SECONDS) else grpcStub

  lateinit var channel: ManagedChannel

  // The channel's, built with it
  private lateinit var binding: ConnectionBinding

  /**
   * Whether a running agent has given up its connection, which takes no more calls, as [ConnectionBinding] does by
   * shutting the channel down. Only the agent's stop shuts it down otherwise, but for a reconnect, between connections.
   */
  val isConnectionRetired: Boolean get() = channel.isShutdown

  // Ordered failover endpoints, parsed once. Never empty -- parseEndpointList throws on a spec that
  // yields none, and AgentOptions already validated the same string at startup. A single-endpoint list
  // (the overwhelmingly common case) makes every rotation call below a no-op, which is what keeps the
  // pre-failover behavior byte-for-byte intact.
  private val endpoints: List<HostPort> = parseEndpointList(options.proxyHostname, DEFAULT_GRPC_PORT)

  // Cursor into [endpoints]. Written only under grpcLock, but read without it from Agent.proxyHost on
  // the run loop (inside log lambdas), hence @Volatile. The list itself is immutable, so publishing the
  // index safely is enough to publish the selection.
  @Volatile
  private var endpointIndex = 0

  // Read the volatile index ONCE. Two independent reads (one for host, one for port) let a rotation
  // land between them, so a concurrent reader -- the /debug servlet runs on a Jetty thread -- could
  // render a host:port pair that was never configured.
  val currentEndpoint: HostPort get() = endpoints[endpointIndex]

  // Each proxy endpoint's connect failure, until a connect to it succeeds, which is once the proxy has registered the
  // agent and its static paths (see registrationSucceeded): the failure logged at WARN last, by its key (see
  // connectFailed), with its causes and when, and the latest one, for the agent's dashboard, which shows an agent that
  // can't reach its proxy, as the proxy's never can. A proxy that stays down, or a dead primary in a failover list,
  // logs its failure once and then at DEBUG (October #17), with a WARN again when its cause changes, as when the proxy
  // comes back with a certificate the agent refuses, and every CONNECT_FAILURE_REMINDER_INTERVAL while it lasts, since
  // a failure that won't clear by itself, such as a refused token, otherwise sat in the log's first lines. A refused
  // token logs at ERROR in place of each WARN, naming the setting, and again after a connect elsewhere. A proxy that
  // takes the connect call and then refuses the agent, or every static path of an agent without discovery, fails the
  // connect too (see registrationFailed). The endpoints are the configured list, so this stays as small.
  private val connectFailures = ConcurrentHashMap<String, LoggedFailure>()

  // [connects] is how many connects had succeeded when the activity feed was last told of the failure.
  private class LoggedFailure(
    val key: String,
    val warned: Warned,
    val latest: ShownFailure,
    val connects: Int,
  )

  // What the log has said of one failure above DEBUG: when it last did, and the [causes] it named since its last
  // reminder. A cause is news once between two reminders, and MAX_WARNED_CAUSES of them at most, so a failure that goes
  // back and forth between causes, as a proxy whose name has two addresses can, or whose cause's message differs every
  // time, doesn't log a WARN on every retry.
  private class Warned(
    val at: TimeMark,
    val causes: Set<String>,
  ) {
    fun isNews(cause: String): Boolean = cause !in causes && causes.size < MAX_WARNED_CAUSES
  }

  /** The latest failure to connect to each proxy endpoint, by its `host:port`, until a connect to it succeeds. */
  val connectFailuresByEndpoint: Map<String, ShownFailure> get() = connectFailures.mapValues { it.value.latest }

  // Whether the agent's latest connect attempt failed, for the agent's dashboard: an endpoint's failure stays until
  // that endpoint connects, so after a failover the failures left behind don't say the agent is failing now.
  @Volatile
  var lastConnectFailed = false
    private set

  // The connects that succeeded, the proxy registering the agent and its static paths, for the agent's dashboard.
  private val successfulConnects = AtomicInt(0)

  /** How many times the agent has connected to a proxy, which registered it and its static paths. */
  val connects: Int get() = successfulConnects.load()

  /** How the agent's connection to its proxy is secured: plaintext, TLS, or mutual TLS. */
  val tlsDescription: String get() = tlsContext.desc()

  // How the connect log lines say the agent reaches its current endpoint: its TLS, and any HTTP proxy it goes through.
  private val transportDesc: String
    get() = tlsDescription + options.httpProxies[currentEndpoint]?.let { " through the HTTP proxy at $it" }.orEmpty()

  val agentHostName: String get() = currentEndpoint.host
  val agentPort: Int get() = currentEndpoint.port

  /** All configured endpoints, in priority order, as `host:port` specs. Reported to the proxy at registration. */
  val endpointSpecs: List<String> get() = endpoints.map { it.spec }

  /** Index into [endpointSpecs] of the endpoint currently in use. */
  val currentEndpointIndex: Int get() = endpointIndex

  /** Endpoints in priority order for startup logging, or null when failover is not configured. */
  val failoverEndpointsDesc: String?
    get() = if (endpoints.size > 1) endpoints.joinToString(", ") { it.spec } else null

  /**
   * Advances to the next endpoint, wrapping at the end, and reports whether the selection changed.
   *
   * Called after an attempt that never became usable: a *failed connect*, or a registration the proxy rejected. A
   * `false` return (a single-endpoint list) tells the caller not to rebuild the channel, so a non-failover agent does
   * exactly what it always did.
   */
  fun advanceEndpoint(): Boolean =
    grpcLock.withLock {
      if (endpoints.size <= 1)
        return@withLock false
      val from = currentEndpoint.spec
      val leavingPrimary = endpointIndex == 0
      endpointIndex = (endpointIndex + 1) % endpoints.size
      logger.info { "Trying next proxy endpoint: ${currentEndpoint.spec}" }
      agent.metrics { endpointAdvanceCount.labelValues(agent.launchId).inc() }
      // Leaving the primary is the news for the activity feed; cycling on through the backups in the same outage isn't.
      if (leavingPrimary)
        agent.activityLog?.record(
          AgentActivityKind.FAILED_OVER,
          detail = "from $from to ${currentEndpoint.spec}",
          group = from,
        )
      true
    }

  /**
   * Returns to the first endpoint.
   *
   * Called after a connection that had succeeded and then dropped, which is what makes the list a
   * priority order rather than a ring: the next cycle re-probes the primary, so recovery of a preferred
   * proxy is picked up without a health prober, a timer, or any per-endpoint state.
   */
  fun resetEndpoint() =
    grpcLock.withLock {
      if (endpointIndex != 0) {
        endpointIndex = 0
        logger.info { "Returning to primary proxy endpoint: ${currentEndpoint.spec}" }
        agent.activityLog?.record(AgentActivityKind.FAILED_BACK, detail = "to ${currentEndpoint.spec}")
      }
    }

  private val tlsContext: TlsContext

  /**
   * When each TLS collection the agent uses first expires, in Unix seconds, by its `material` label: its trust
   * collection, and with mutual TLS its certificate chain; none with TLS off. Read once, as the material is, beside the
   * context, which reads it first, so a file it can't use fails there.
   */
  val tlsExpiries: Map<String, Double>

  init {
    tlsContext =
      agent.options.run {
        if (usesTls)
          TlsMaterial.clientContext(
            certChain = certChainSource,
            privateKey = privateKeySource,
            trust = trustCertCollectionSource,
          )
        else
          PLAINTEXT_CONTEXT
      }
    tlsExpiries =
      agent.options.run {
        if (usesTls)
          TlsMaterial.expiries(certChain = certChainSource, trust = trustCertCollectionSource)
        else
          emptyMap()
      }

    resetGrpcStubs()
  }

  // Must be called while holding grpcLock
  private fun shutDownChannelLocked() {
    if (grpcStarted) {
      channel.shutdownNow()
      // A false return means the channel did not terminate in time; a leftover call's late onHeaders can
      // then re-assign a stale agentId to the next connection (finding 20), so surface it instead of
      // ignoring the boolean.
      if (!awaitChannelTermination())
        logger.warn { "gRPC channel did not terminate within ${CHANNEL_TERMINATION_TIMEOUT_SECS}s" }
    }
  }

  // Waits up to CHANNEL_TERMINATION_TIMEOUT_SECS for the channel to terminate, through an interrupt, which the thread
  // keeps, as Guava's Uninterruptibles do, and returns whether it did. Agent.stop() runs this on its caller's thread
  // (Agent.triggerShutdown), where an interrupt ended the wait with an InterruptedException, which cleared the caller's
  // flag, though stop() promises to keep it, and was logged at WARN as a failure to shut the channel down, which
  // shutdownNow() had done (December 16 #26).
  private fun awaitChannelTermination(): Boolean {
    val deadline = TimeSource.Monotonic.markNow() + CHANNEL_TERMINATION_TIMEOUT_SECS.seconds
    var interrupted = false
    try {
      while (true) {
        try {
          return channel.awaitTermination((-deadline.elapsedNow()).inWholeNanoseconds, NANOSECONDS)
        } catch (_: InterruptedException) {
          interrupted = true
        }
      }
    } finally {
      if (interrupted)
        Thread.currentThread().interrupt()
    }
  }

  // Must be called while holding grpcLock
  private fun shutDownLocked() {
    shutDownChannelLocked()
  }

  fun shutDown() =
    grpcLock.withLock {
      shutDownLocked()
    }

  // Shuts the gRPC channel down for good, without touching tracing, breaking any in-flight RPCs (e.g. an idle
  // readRequestsFromProxy collect). Called from Agent.triggerShutdown() so stopSync() can unblock the run loop
  // (finding 1). Guava invokes triggerShutdown() exactly once, so tearing the current channel down is not enough on
  // its own: a run-loop iteration that read `while (isRunning)` as true just before stopAsync() flipped it can still
  // reach resetGrpcStubs() and build a fresh live channel that nothing will ever break, parking run() in an idle
  // collect and reinstating the deadlock. Latching shutDownRequested under grpcLock makes the outcome the same either
  // way the race lands: reset-then-stop tears the new channel down, stop-then-reset never creates it.
  //
  // shutDown() still runs from Agent's shutDown() hook, and channel.shutdownNow() is idempotent, so that later call is
  // a no-op on the channel. Agent closes the tracing itself, as it stops.
  fun shutDownChannelPermanently() =
    grpcLock.withLock {
      shutDownRequested = true
      shutDownChannelLocked()
    }

  fun resetGrpcStubs() =
    grpcLock.withLock {
      // A stop was already requested and the channel torn down; handing the run loop a fresh live
      // channel now would leave it parked in a collect nothing can break (see shutDownChannelPermanently).
      // Returning early leaves grpcStub pointing at the terminated channel, so the connectAgent() that
      // follows fails fast and the run loop falls out of its already-false while (isRunning) test.
      if (shutDownRequested) {
        logger.info { "Skipping gRPC stub creation: shutdown already requested" }
        return@withLock
      }

      logger.info { "Creating gRPC stubs" }

      // Only tear down the channel on reconnect, NOT tracing: Agent.tracing is one-shot, so closing it here
      // would leave every channel built after the first reconnect intercepting over a closed Tracing. The
      // agent closes it once, as it stops (finding 8).
      if (grpcStarted)
        shutDownChannelLocked()

      val endpoint = currentEndpoint
      binding = ConnectionBinding(agent, timeSource)
      channel =
        channel(
          hostName = endpoint.host,
          port = endpoint.port,
          // Retry, which with no retry policy gives only transparent retries, makes gRPC buffer each message a call
          // sends until the call commits. A client stream commits once that buffer passes its per-RPC limit, counted
          // from the message sizes the transport reports, and the in-process transport reports none, so in-process
          // the agent's result streams kept every message they sent for the whole connection. In-process has no
          // network for a transparent retry to help with, so retry is on only for a real transport (November #43).
          enableRetry = inProcessServerName.isEmpty(),
          tlsContext = tlsContext,
          overrideAuthority = agent.options.overrideAuthority,
          inProcessServerName = inProcessServerName,
        ) {
          if (agent.isZipkinEnabled)
            intercept(tracingInterceptor)

          // An in-process channel dials nothing
          if (this is NettyChannelBuilder) {
            withOption(CONNECT_TIMEOUT_MILLIS, connectTimeout(unaryDeadlineSecs).inWholeMilliseconds.toInt())

            // With no HTTP proxy here, gRPC's own detector follows the JVM's settings, such as -Dhttps.proxyHost
            options.httpProxies[endpoint]?.routeTo(endpoint, this)
          }

          addTransportFilter(binding)

          if (options.keepAliveTimeSecs > -1L)
            keepAliveTime(options.keepAliveTimeSecs, SECONDS)

          if (options.keepAliveTimeoutSecs > -1L)
            keepAliveTimeout(options.keepAliveTimeoutSecs, SECONDS)

          if (options.keepAliveWithoutCalls)
            keepAliveWithoutCalls(options.keepAliveWithoutCalls)
        }
      binding.channel = channel

      grpcStarted = true

      val interceptors =
        buildList {
          if (!options.transportFilterDisabled)
            add(AgentClientInterceptor(agent))
          // Attach the pre-shared token (when set) regardless of transportFilterDisabled, so it also works
          // when the Agent connects through an L7 reverse proxy (nginx) that strips transport info.
          if (options.agentToken.isNotEmpty())
            add(AgentTokenClientInterceptor(options.agentToken))
        }
      grpcStub = ProxyServiceGrpcKt.ProxyServiceCoroutineStub(ClientInterceptors.intercept(channel, interceptors))
    }

  // If successful, will create an agentContext on the Proxy and an interceptor will add an agent_id to the headers`
  //
  // Reads options.transportFilterDisabled directly rather than taking it as a parameter. The same field
  // already decides whether resetGrpcStubs() installs AgentClientInterceptor, and when the caller passed the
  // value in, the two reads could disagree: Agent.run() sourced it from configVals, which carries only the
  // config-file value, so an agent given --tf_disabled on the command line sent this RPC in transport-filter
  // mode while omitting the interceptor, and the proxy rejected it as a config mismatch. One read cannot
  // disagree with itself.
  suspend fun connectAgent(): Boolean {
    val proxyHost = agent.proxyHost
    // After a failed connect, a channel dials again only on gRPC's backoff, which grows to 2 minutes, and fails every
    // call in between at once, so an agent with one proxy found it again up to 2 minutes after it was back, not every
    // reconnectPauseSecs (November #60). Resetting the backoff has the channel resolve the proxy's name and dial it
    // now, and gRPC's own backoff starts over in between, so the agent's reconnect follows within about a pause. A
    // channel EndpointFailover just built, as for a failover list, has no backoff to reset. A dial left unanswered is
    // in no backoff, so once one may hold the channel, the channel drops them all and starts over instead.
    if (lastConnectFailed && !binding.startOverIfHeld(unaryDeadlineSecs))
      channel.resetConnectBackoff()
    return runCatchingNonFatal {
      if (connectFailures.containsKey(proxyHost))
        logger.debug { "Connecting to proxy at $proxyHost using $transportDesc again..." }
      else
        logger.info { "Connecting to proxy at $proxyHost using $transportDesc..." }
      // The agent keeps the agentId the proxy assigns only once AssignedAgentId takes it, as AgentClientInterceptor
      // does the header's (December 16 #28). The header's is good on this connection alone, where the other goes with
      // each call, on any.
      if (options.transportFilterDisabled)
        unaryStub().connectAgentWithTransportFilterDisabled(EMPTY_INSTANCE)
          .also { agent.agentId = AssignedAgentId.fromAnswer(it.agentId) }
      else
        unaryStub().connectAgent(EMPTY_INSTANCE).also { binding.bind() }

      // The endpoint's failure stays until the proxy registers the agent and its paths (see registrationSucceeded).
      logger.info { "Connected to proxy at $proxyHost using $transportDesc" }
      agent.activityLog?.record(AgentActivityKind.CONNECTED, detail = proxyHost, group = proxyHost)
      true
    }.getOrElse { e ->
      binding.connectFailed(e)
      // runCatchingNonFatal rethrows JVM Errors (OutOfMemoryError, StackOverflowError, etc.), so they propagate to
      // handleConnectionFailure() and terminate the agent instead of being collapsed into a routine "couldn't connect,
      // will retry". Only transient connection failures return false. One as the agent stops is no failed connect
      // (see isStopping): nearly every stop of an agent whose connect was still waiting for an unreachable proxy
      // catches one.
      if (!agent.cutShort(logger, e, "Connect to proxy at $proxyHost cut short"))
        connectFailed(proxyHost, e)
      false
    }
  }

  /**
   * The connect attempt now on [currentEndpoint] has registered the agent and its static paths, so it counts as a
   * connect: the endpoint's failure is gone, the agent isn't failing, and a failure after this is news again.
   */
  fun registrationSucceeded() {
    connectFailures.remove(agent.proxyHost)
    lastConnectFailed = false
    successfulConnects += 1
  }

  /**
   * The connect attempt now on [currentEndpoint] failed in [step], after its connect call and before the proxy
   * registered the agent and its static paths: the proxy refused the agent, or, with discovery off, every static path,
   * or a call failed. It is a failed connect, as one whose connect call fails, so a proxy that keeps refusing the agent
   * is logged, and in the activity feed, when it starts, when the reason changes, and not on every retry. [attempt]
   * holds the attempt's own lines in the feed, its connect and its paths', which are released with the failure when
   * it's news and dropped when it isn't. Compared by [step], by gRPC status code, or class without one, and by the
   * cause under it, but not by its own message: the proxy's refusal of the agent names the agent ID the connect gave
   * it, which changes every attempt. A connection that takes no more calls by then (see [ConnectionBinding]) fails the
   * attempt for that reason, since [e] says only that the channel was shut down. Nothing, as the agent stops: its
   * attempt was cut short, and its dashboard is stopping too (see isStopping).
   */
  fun registrationFailed(
    step: String,
    e: Throwable,
    attempt: AgentActivityLog.Hold?,
  ) {
    if (!agent.isStopping)
      binding.causeOf(e).let { connectFailed(agent.proxyHost, it, "$step ${failureKey(it)}", attempt) }
  }

  // A failed connect to [proxyHost]: kept for the agent's dashboard, told to the activity feed when it's news, with the
  // [attempt]'s held lines, which are dropped when it isn't, and logged. Compared by [failure], which leaves out its
  // description, since a deadline's changes every attempt (November #9), and by its last cause (causeKey). Shown, there
  // and in the log line, by that cause: gRPC describes any connection it can't open as an "io exception", with why in
  // its causes, such as a refused connection, a certificate the agent won't trust, or an HTTP proxy's 407.
  private fun connectFailed(
    proxyHost: String,
    e: Throwable,
    failure: String = connectFailureKey(e),
    attempt: AgentActivityLog.Hold? = null,
  ) {
    val latest = ShownFailure.of(e.rootCause)
    lastConnectFailed = true
    val last = connectFailures[proxyHost]
    // The activity feed is told of a failure when it is new or changes, as the log's WARN is, and again once a connect
    // has succeeded since, elsewhere, as when the agent fails back to a primary still down; its repeats would fill the
    // feed.
    val connects = successfulConnects.load()
    val warned = last?.takeIf { it.key == failure }?.warned
    val cause = causeKey(e)
    val news = warned == null || warned.isNews(cause) || last.connects != connects
    if (news) {
      attempt?.release()
      agent.activityLog?.record(
        AgentActivityKind.CONNECT_FAILED,
        detail = "$proxyHost: ${latest.message}",
        group = "$proxyHost $failure $cause",
      )
    } else {
      attempt?.discard()
    }
    val nowWarned = logConnectFailure(proxyHost, e, cause, warned, news)
    connectFailures[proxyHost] = LoggedFailure(failure, nowWarned, latest, connects)
  }

  // Logs a failed connect to [proxyHost], for [cause], given what the log has [warned] of the same failure before, if
  // anything, and returns what it has now. The first failure, and a change, of its cause too, at WARN with the stack
  // trace for diagnosis, unless it's the proxy's refusal, its answer; a repeat at DEBUG, and at WARN again, without
  // the stack trace, once the last WARN is CONNECT_FAILURE_REMINDER_INTERVAL old. A refused token is the agent's own
  // setting, which won't fix itself unless the proxy's changes, so it's an ERROR that names the setting, in place of
  // each WARN, without a stack trace, and again when it's [news] to the activity feed, as after a connect since.
  private fun logConnectFailure(
    proxyHost: String,
    e: Throwable,
    cause: String,
    warned: Warned?,
    news: Boolean,
  ): Warned {
    val message = "Cannot connect to proxy at $proxyHost using $transportDesc - ${e.shownRootCause()}"
    val refused = Status.fromThrowable(e).code == Status.Code.UNAUTHENTICATED
    val refusal =
      if (refused)
        tokenRefusal(proxyHost, hasToken = options.agentToken.isNotEmpty(), said = ShownFailure.of(e).message)
      else
        null
    return when {
      warned == null || warned.isNews(cause) || (refusal != null && news) -> {
        logAboveDebug(e, message, refusal, reminder = false)
        Warned(timeSource.markNow(), warned?.causes.orEmpty() + cause)
      }

      warned.at.elapsedNow() >= CONNECT_FAILURE_REMINDER_INTERVAL -> {
        logAboveDebug(e, message, refusal, reminder = true)
        Warned(timeSource.markNow(), [cause])
      }

      else -> {
        logger.debug { message }
        warned
      }
    }
  }

  // A failed connect logged above DEBUG: a refused token at ERROR, as [refusal] says it, and any other failure at WARN,
  // with its stack trace unless it's a [reminder] or the proxy's refusal of the agent or its paths, its answer.
  private fun logAboveDebug(
    e: Throwable,
    message: String,
    refusal: String?,
    reminder: Boolean,
  ) {
    when {
      refusal != null -> logger.error { if (reminder) "$refusal (still refused)" else refusal }
      reminder -> logger.warn { "$message (still failing, retrying every few seconds)" }
      e is RequestFailureException -> logger.warn { message }
      else -> logger.warn(ShownThrowable.of(e)) { message }
    }
  }

  suspend fun registerAgent(initialConnectionLatch: CountDownLatch) {
    // Only this registration's answer grants the relay.
    proxyWantsRelay = false
    val request =
      registerAgentRequest {
        require(agent.agentId.isNotBlank()) { BLANK_AGENT_ID_MSG }
        agentId = agent.agentId
        launchId = agent.launchId
        agentName = agent.agentName
        // This agent's OWN host, not agentHostName -- which is the proxy endpoint being dialed. The
        // proxy stores this on AgentContext and publishes it as the reserved `hostName` service-discovery
        // label, documented as "hostnames of agents serving this path", so reporting the proxy's host
        // made the label identical across every target and useless for identifying anything. It matters
        // more with failover: hostName participates in Prometheus target identity, so a value that
        // tracked the current endpoint would change targets on every failover and churn the series.
        hostName = hostInfo.hostName
        consolidated = agent.options.consolidated
        // Reported here rather than on a heartbeat because registration is exactly when this changes:
        // a failover is a reconnect, so the proxy learns the index at the moment it becomes true.
        proxyEndpoints.addAll(this@AgentGrpcService.endpointSpecs)
        currentEndpointIndex = this@AgentGrpcService.currentEndpointIndex
        // Every connection reads them; see readPathNoticesFromProxy.
        pathNotices = true
        // readRequestsFromProxy skips them.
        streamKeepalives = true
        // A proxy with agent screens on then asks for the agent's dashboard (agent.dashboard.showOnProxy).
        dashboardRelay = agent.showsOnProxy
      }
    unaryStub().registerAgent(request)
      .also { response ->
        agent.markMsgSent()
        if (!response.valid)
          throw RequestFailureException.fromProxy("registerAgent", response.reason)
        streamKeepalive =
          if (response.streamKeepaliveMillis > 0) response.streamKeepaliveMillis.milliseconds else Duration.INFINITE
        logger.info {
          if (streamKeepalive.isFinite())
            "Sending stream keepalives to proxy $agentHostName after $streamKeepalive without a result"
          else
            "Sending no stream keepalives to proxy $agentHostName: it gives no interval"
        }
        if (response.dashboardRelay) {
          // The relayed dashboard shows each path's recent scrapes, which the history keeps from now on.
          agent.scrapeHistory?.recording = true
          proxyWantsRelay = true
          logger.info { "Proxy $agentHostName shows this agent's dashboard on its screens page" }
        }
      }
    initialConnectionLatch.countDown()
  }

  suspend fun pathMapSize(): Int =
    unaryStub().pathMapSize(
      pathMapSizeRequest {
        require(agent.agentId.isNotBlank()) { BLANK_AGENT_ID_MSG }
        agentId = agent.agentId
      },
    ).run {
      agent.markMsgSent()
      pathCount
    }

  suspend fun registerPathOnProxy(
    pathVal: String,
    labelsJson: String,
    urlVal: String,
    sourceVal: String,
  ): RegisterPathResponse =
    sendRegisterPath(pathVal) {
      labels = labelsJson
      // The target and its origin are known only here. Reported at registration because that is the
      // one moment they are established -- a path is re-registered rather than mutated in place.
      // Redacted here: the proxy shows the target on its dashboard and /debug page.
      targetUrl = sanitizeUrl(urlVal)
      pathSource = sourceVal
    }

  // A registration of a path the proxy said another agent took over, or refused this one and then said was free, which
  // it refuses while a live agent of another launch serves it; see AgentPathManager.notePathNotice. Otherwise as
  // registerPathOnProxy.
  suspend fun reclaimPathOnProxy(
    pathVal: String,
    labelsJson: String,
    urlVal: String,
    sourceVal: String,
  ): RegisterPathResponse =
    sendRegisterPath(pathVal) {
      labels = labelsJson
      targetUrl = sanitizeUrl(urlVal)
      pathSource = sourceVal
      reclaim = true
    }

  // Registers [pathVal] for this agent, with what [fill] sets, and throws the proxy's refusal.
  private suspend fun sendRegisterPath(
    pathVal: String,
    fill: RegisterPathRequestKt.Dsl.() -> Unit,
  ): RegisterPathResponse =
    unaryStub().registerPath(
      registerPathRequest {
        require(agent.agentId.isNotBlank()) { BLANK_AGENT_ID_MSG }
        require(pathVal.isNotBlank()) { BLANK_PATH_MSG }
        agentId = agent.agentId
        path = pathVal
        fill()
      },
    ).apply {
      agent.markMsgSent()
      if (!valid)
        throw RequestFailureException.fromProxy("registerPathOnProxy", reason, rejectionCause)
    }

  suspend fun unregisterPathOnProxy(pathVal: String): UnregisterPathResponse =
    unaryStub().unregisterPath(
      unregisterPathRequest {
        require(agent.agentId.isNotBlank()) { BLANK_AGENT_ID_MSG }
        require(pathVal.isNotBlank()) { BLANK_PATH_MSG }
        agentId = agent.agentId
        path = pathVal
      },
    ).apply {
      agent.markMsgSent()
      if (!valid)
        throw RequestFailureException.fromProxy("unregisterPathOnProxy", reason)
    }

  // Sends one heartbeat and classifies the outcome for the caller (Agent.sendHeartBeat), which uses the
  // result to keep the connection or tear it down. A response with valid=false (the proxy has no context for this
  // agentId, usually because it evicted the agent, or the call's connection or identity doesn't match it) maps
  // to EVICTED; any RPC failure -- DEADLINE_EXCEEDED / UNAVAILABLE / non-gRPC -- maps to TRANSIENT_FAILURE
  // so the caller can force a reconnect after N consecutive failures rather than spinning forever on a
  // half-open transport (finding 2). Cancellation propagates for clean shutdown, and a JVM Error to stop the agent
  // (runCatchingNonFatal, November #7).
  // Takes its own deadline (see Agent.heartbeatDeadlineSecs) so a half-open connection is detected within a few
  // heartbeat intervals rather than several unary deadlines. A failure of the agent's own doing is logged at DEBUG
  // and counts no heartbeat (see endedConnectionBecause).
  suspend fun sendHeartBeat(deadlineSecs: Long = unaryDeadlineSecs): HeartBeatResult {
    val anAgentId = agent.agentId
    if (anAgentId.isEmpty())
      return HeartBeatResult.SUCCESS

    return runCatchingNonFatal {
      stubWithDeadline(deadlineSecs).sendHeartBeat(heartBeatRequest { agentId = anAgentId })
        .let { response ->
          agent.markMsgSent()
          if (response.valid) {
            HeartBeatResult.SUCCESS
          } else {
            logger.warn { "Heartbeat: agentId ${shownValue(anAgentId)} not found on proxy" }
            HeartBeatResult.EVICTED
          }
        }
    }.getOrElse { e ->
      // Log at WARN with the throwable attached so the stack trace is preserved (finding 13).
      if (!agent.cutShort(logger, e, "Heartbeat cut short"))
        logger.warn(ShownThrowable.of(e)) { "Heartbeat failure: ${e.summary(" - ")}" }
      HeartBeatResult.TRANSIENT_FAILURE
    }.also { result ->
      if (agent.endedConnectionBecause == null)
        agent.metrics { heartbeatCount.labelValues(agent.launchId, result.metricLabel).inc() }
    }
  }

  // A stream the proxy sends on, which [open] opens for the agent it registered. It fails once it goes quiet, so open
  // each one here.
  private fun <T> streamFromProxy(open: (AgentInfo) -> Flow<T>): Flow<T> =
    open(
      agentInfo {
        require(agent.agentId.isNotBlank()) { BLANK_AGENT_ID_MSG }
        agentId = agent.agentId
      },
    ).failingOnceQuiet(streamKeepalive)

  // Hands the path manager each notice the proxy sends about a path other agents hold (see PathNotice), for the
  // connection's lifetime. A proxy predating notices answers UNIMPLEMENTED: this then waits out the connection, since a
  // task that ends ends the connection, and the agent would reconnect to that proxy without end. A path taken over
  // there stays shown as registered, as before. Any other end ends the connection, as the scrape request stream's does.
  suspend fun readPathNoticesFromProxy() {
    try {
      streamFromProxy { grpcStub.readPathNoticesFromProxy(it) }
        .collect { notice -> agent.pathManager.notePathNotice(notice) }
    } catch (e: StatusException) {
      if (e.status.code != Status.Code.UNIMPLEMENTED)
        throw e
      logger.info { "Proxy $agentHostName predates path notices; a path another agent takes over stays shown here" }
      awaitCancellation()
    }
  }

  // Its one catch undoes the backlog's count of a request it couldn't queue, and rethrows.
  @Suppress("TooGenericExceptionCaught")
  suspend fun readRequestsFromProxy(
    agentHttpService: AgentHttpService,
    connectionContext: AgentConnectionContext,
  ) {
    streamFromProxy { grpcStub.readRequestsFromProxy(it) }
      .collect { grpcRequest: ScrapeRequest ->
        // The proxy keeping the stream open: nothing to scrape.
        if (grpcRequest.keepalive)
          return@collect
        // The actual fetch happens at the other end of the channel, not here.
        // Not the whole message: a scrape request carries the Authorization header Prometheus sent. The path is the
        // proxy's text, so it's shown escaped and cut (December 16 #28).
        logger.debug {
          "readRequestsFromProxy(): scrapeId=${grpcRequest.scrapeId} path=${shownValue(grpcRequest.path)}"
        }
        agent.scrapeRequestBacklogSize += 1
        val received = TimeSource.Monotonic.markNow()
        try {
          connectionContext.sendScrapeRequestAction {
            // How long it waited for one of maxConcurrentHttpClients; a dashboard's scrape is left out of the metric,
            // as from the agent's other scrape metrics.
            val waited = received.elapsedNow()
            val waitedSecs = waited.toDouble(DurationUnit.SECONDS)
            if (!grpcRequest.dashboardScrape)
              agent.metrics { scrapeQueueWait.labelValues(agent.launchId).observe(waitedSecs) }
            agentHttpService.fetchScrapeUrl(grpcRequest, waited)
          }
        } catch (e: Exception) {
          agent.decrementBacklog(1)
          throw e
        }
      }
  }

  private suspend fun processScrapeResults(
    connectionContext: AgentConnectionContext,
    nonChunkedChannel: Channel<Outgoing<ScrapeResponse>>,
    chunkedChannel: Channel<Outgoing<ChunkedScrapeResponse>>,
  ) {
    for (scrapeResults in connectionContext.scrapeResults()) {
      // A send fails once a writer's stream has failed: with the CancellationException its flow cancelled the channel
      // with as it ended, or, for the other writer's channel, which the failed writer's closeAll() closed, with a
      // ClosedSendChannelException. Either way the connection is over, which isn't this task's failure, so the second
      // isn't logged as one: it read as an UNKNOWN status, and logged an ERROR with a stack trace (November #6). The
      // channel counts the message it couldn't take as dropped (outgoingChannel), and the caller what's still queued.
      try {
        forwardScrapeResult(scrapeResults, nonChunkedChannel, chunkedChannel)
      } catch (_: ClosedSendChannelException) {
        return
      }
    }
  }

  private suspend fun forwardScrapeResult(
    scrapeResults: ScrapeResults,
    nonChunkedChannel: Channel<Outgoing<ScrapeResponse>>,
    chunkedChannel: Channel<Outgoing<ChunkedScrapeResponse>>,
  ) {
    val scrapeId = scrapeResults.srScrapeId

    fun countAs(type: String) = if (scrapeResults.dashboardScrape) null else ResultCount(type)

    if (!scrapeResults.srZipped) {
      logger.debug { "Writing non-chunked msg scrapeId: $scrapeId length: ${scrapeResults.srContentAsText.length}" }
      nonChunkedChannel.send(Outgoing(scrapeResults.toScrapeResponse(), countAs(AgentMetrics.RESULT_NON_GZIPPED)))
    } else {
      val zipped = scrapeResults.srContentAsZipped
      val chunkContentSize = options.chunkContentSizeBytes

      logger.debug { "Comparing ${zipped.size} and $chunkContentSize" }

      if (!scrapeResults.isChunked(chunkContentSize)) {
        logger.debug { "Writing zipped non-chunked msg scrapeId: $scrapeId length: ${zipped.size}" }
        nonChunkedChannel.send(Outgoing(scrapeResults.toScrapeResponse(), countAs(AgentMetrics.RESULT_GZIPPED)))
      } else {
        val count = countAs(AgentMetrics.RESULT_CHUNKED)
        scrapeResults.toScrapeResponseHeader()
          .also {
            logger.debug { "Writing header length: ${zipped.size} for scrapeId: $scrapeId " }
            chunkedChannel.send(Outgoing(it, count, last = false))
          }

        var totalChunkCount = 0
        val checksum = CRC32()

        // Each chunk is copied once, from the zipped result into its message.
        for (offset in zipped.indices step chunkContentSize) {
          val length = minOf(chunkContentSize, zipped.size - offset)
          totalChunkCount++
          checksum.update(zipped, offset, length)

          chunkedScrapeResponse {
            chunk = chunkData {
              chunkScrapeId = scrapeId
              chunkCount = totalChunkCount
              chunkByteCount = length
              chunkChecksum = checksum.value
              chunkBytes = copyFrom(zipped, offset, length)
            }
          }.also {
            logger.debug { "Writing chunk $totalChunkCount for scrapeId: $scrapeId" }
            chunkedChannel.send(Outgoing(it, count, last = false))
          }
        }

        chunkedScrapeResponse {
          summary = summaryData {
            summaryScrapeId = scrapeId
            summaryChunkCount = totalChunkCount
            summaryByteCount = zipped.size
            summaryChecksum = checksum.value
          }
        }.also {
          logger.debug { "Writing summary totalChunkCount: $totalChunkCount for scrapeID: $scrapeId" }
          chunkedChannel.send(Outgoing(it, count))
        }
      }
    }
  }

  // The messages of [channel], for one of the response streams, and [keepalive] after streamKeepalive with none.
  // Consumes [channel] as consumeAsFlow does: once the flow ends, by its end or a failure, what's left in it is
  // dropped. A message that comes as a wait ends isn't lost (see receiveCatchingWithin). Each is marked sent once gRPC
  // has room for another, which a slow link takes a while to make, so that its heartbeats' failures don't count.
  private fun <T> streamOf(
    channel: ReceiveChannel<Outgoing<T>>,
    agent: Agent,
    keepalive: T,
  ): Flow<T> =
    flow {
      channel.consume {
        while (true) {
          val next = channel.receiveCatchingWithin(streamKeepalive)
          when {
            next == null -> emit(keepalive)
            next.isClosed -> next.exceptionOrNull()?.let { throw it } ?: break
            else -> emit(next.getOrThrow().sent(agent)).also { agent.markMsgSent() }
          }
        }
      }
    }

  // Room for every message of the largest result the agent reads, its header and summary among them: the producer,
  // which feeds both streams, hands a chunked result over whole, so the results behind it go on to the other stream
  // rather than wait for its chunks to be sent, as with no bound they did. Internal for its tests.
  internal fun chunkedCapacity(): Int {
    val largest = options.maxContentLengthMBytes * 1024L * 1024L
    val chunks = largest / options.chunkContentSizeBytes + CHUNKED_EXTRA_MESSAGES
    return chunks.coerceIn(OUTGOING_CAPACITY.toLong(), Int.MAX_VALUE - 1L).toInt()
  }

  suspend fun writeResponsesToProxyUntilDisconnected(
    agent: Agent,
    connectionContext: AgentConnectionContext,
  ) {
    val nonChunkedChannel = outgoingChannel<ScrapeResponse>(agent)
    val chunkedChannel = outgoingChannel<ChunkedScrapeResponse>(agent, chunkedCapacity())

    fun closeAll() {
      // The response channels close first, so a connection that reads as closed forwards nothing more: a result the
      // producer forwarded between the two was still sent, by a writer whose stream hadn't failed.
      nonChunkedChannel.close()
      chunkedChannel.close()
      // close() drains N buffered scrape actions; decrement the backlog by that count here too (mirroring
      // Agent.launchConnectionTask's invokeOnCompletion) so the gauge isn't left inflated by N until the
      // next connect resets it (finding 18).
      val drained = connectionContext.close()
      if (drained > 0) agent.decrementBacklog(drained)
    }

    // The producer is the results' one reader, so once it stops, however it stops, none can be sent: end the
    // connection, which closes the response channels, so each streamOf flow ends, and has a scrape that finishes later
    // count its own result as dropped, then drop the results it left queued, which counts each as dropped. Those were
    // counted as neither when a writer's failure stopped the producer (November #6).
    fun endConnection() {
      closeAll()
      connectionContext.dropUnsentResults()
    }

    // Shared per-stream policy: run [block], and hand a failure to streamFailed, tagged with [name]. However
    // [block] ends, the shared channels are torn down: a writer the proxy ended with an answer, as it ends a stream it
    // can't read, left the other stream and the producer running until the next result for it, which was lost
    // (November 26 #15).
    // Cancellation and a JVM Error propagate, the Error failing the connection and stopping the agent (November #7).
    // Factored out of the three coroutines below so the policy lives in one place.
    suspend fun runStreamTask(
      name: String,
      block: suspend () -> Unit,
    ) {
      try {
        runCatchingNonFatal { block() }.onFailure { e -> agent.streamFailed(logger, name, e, connectionContext) }
      } finally {
        closeAll()
      }
    }

    try {
      coroutineScope {
        // Ends by connectionContext.close()
        launch(Dispatchers.IO) {
          try {
            runStreamTask("processScrapeResults") {
              processScrapeResults(connectionContext, nonChunkedChannel, chunkedChannel)
            }
          } finally {
            endConnection()
          }
        }

        // Ends by disconnection from server
        launch(Dispatchers.IO) {
          runStreamTask("writeResponsesToProxy") {
            grpcStub.writeResponsesToProxy(streamOf(nonChunkedChannel, agent, KEEPALIVE_RESPONSE))
          }
        }

        launch(Dispatchers.IO) {
          runStreamTask("writeChunkedResponsesToProxy") {
            grpcStub.writeChunkedResponsesToProxy(streamOf(chunkedChannel, agent, KEEPALIVE_CHUNKED_RESPONSE))
          }
        }
      }
    } finally {
      // A writer's JVM Error cancels the scope, and a producer it cancels before the producer has run never reaches
      // its finally block, which left the connection open and its results queued. Every task has stopped here.
      endConnection()
      // Only the flow a writer's stream collects drops what's left in its channel, so a message queued for a stream
      // that failed before reading it stayed there, its result counted neither as sent nor as dropped (November 26
      // #15). Each is dropped here, which counts it.
      nonChunkedChannel.cancel()
      chunkedChannel.cancel()
    }
  }

  companion object {
    private val logger = logger {}

    private val KEEPALIVE_RESPONSE: ScrapeResponse = scrapeResponse { keepalive = true }
    private val KEEPALIVE_CHUNKED_RESPONSE: ChunkedScrapeResponse = chunkedScrapeResponse { keepalive = true }

    /**
     * A channel of messages for the proxy that counts what it can't deliver as dropped: what's queued when a writer's
     * stream fails, which gRPC cancels, discarding it, and a message sent after the channel closed. It holds at most
     * [capacity] messages, each a chunk or a result sent whole, so a proxy that doesn't read a stream has the results
     * wait in the scrapes that made them (December 4 audit, #7), not pile up here.
     */
    internal fun <T> outgoingChannel(
      agent: Agent,
      capacity: Int = OUTGOING_CAPACITY,
    ): Channel<Outgoing<T>> = Channel(capacity, onUndeliveredElement = { it.dropped(agent) })

    /**
     * How long each address of a proxy's name, or an HTTP proxy's, has to take a connection, given the connect call's
     * deadline, or 0 or less for none. Netty's own 30 seconds are that whole deadline by default, so an address that
     * never answers, as a gone host's doesn't, left no time for the name's next one: with a failover list, whose every
     * attempt starts on a new channel at the first address, the agent never got past it.
     */
    internal fun connectTimeout(unaryDeadlineSecs: Long): Duration =
      if (unaryDeadlineSecs > 0)
        (unaryDeadlineSecs.seconds / ADDRESSES_AN_ATTEMPT).coerceIn(1.seconds, MAX_CONNECT_TIMEOUT)
      else
        MAX_CONNECT_TIMEOUT

    // How many addresses a connect call has time to try, so it gets past two that never answer
    private const val ADDRESSES_AN_ATTEMPT = 3

    // As long as Netty gives an HTTP proxy to answer, and a TLS handshake
    private val MAX_CONNECT_TIMEOUT = 10.seconds

    // How many messages wait for the stream of results sent whole at most.
    private const val OUTGOING_CAPACITY = 16

    // A chunked result's header and summary, and its last chunk, which is partly full.
    private const val CHUNKED_EXTRA_MESSAGES = 3L

    // Max time to wait for the gRPC channel to terminate after shutdownNow() (finding 28).
    private const val CHANNEL_TERMINATION_TIMEOUT_SECS = 5L

    // How often a connect failure that persists is logged at WARN again.
    private val CONNECT_FAILURE_REMINDER_INTERVAL = 10.minutes

    // How many causes of one connect failure are logged at WARN between two of its reminders, at most.
    private const val MAX_WARNED_CAUSES = 5

    /**
     * Why the proxy at [proxyHost] refused the agent with UNAUTHENTICATED, as [said], and the setting to check: the
     * proxy refused its token, or, when it [hasToken] not, requires one. The setting is named for every way the token
     * is given, since an embedded agent's comes from its app, and a standalone one's from its config or environment.
     */
    internal fun tokenRefusal(
      proxyHost: String,
      hasToken: Boolean,
      said: String,
    ): String {
      val refused =
        if (hasToken)
          "refused the agent's token ($said). Check that the agent has a token the proxy accepts"
        else
          "requires an agent token, and the agent sends none ($said). Give the agent a token the proxy accepts"
      return "The proxy at $proxyHost $refused: it's given with --agent_token, AGENT_TOKEN, or agent.agentToken, in " +
        "that order of precedence, which an embedded agent's token() sets, and fromEnvironment() reads from " +
        "PROMETHEUS_AGENT_TOKEN. The agent keeps retrying"
    }
  }
}

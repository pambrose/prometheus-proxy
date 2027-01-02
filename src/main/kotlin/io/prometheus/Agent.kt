package io.prometheus

import io.prometheus.common.MetricBuilders.setToCurrentTime
import com.codahale.metrics.health.HealthCheck
import com.google.common.util.concurrent.RateLimiter
import com.pambrose.common.concurrent.await
import com.pambrose.common.delegate.AtomicDelegates.nonNullableReference
import com.pambrose.common.dsl.GuavaDsl.toStringElements
import com.pambrose.common.dsl.MetricsDsl.healthCheck
import com.pambrose.common.metrics.SystemMetrics
import com.google.common.util.concurrent.Service
import com.pambrose.common.service.GenericService
import com.pambrose.common.servlet.LambdaServlet
import com.pambrose.common.time.format
import com.pambrose.common.util.Version
import com.pambrose.common.util.getBanner
import com.pambrose.common.util.hostInfo
import com.pambrose.common.util.randomId
import com.pambrose.common.util.runCatchingCancellable
import com.pambrose.common.util.simpleClassName
import com.typesafe.config.Config
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.agent.AgentConnectionContext
import io.prometheus.agent.newConnectionContext
import io.prometheus.agent.AgentGrpcService
import io.prometheus.agent.AgentHttpService
import io.prometheus.agent.AgentMetrics
import io.prometheus.agent.AgentOptions
import io.prometheus.agent.AgentPathManager
import io.prometheus.agent.AgentScrapeHistory
import io.prometheus.agent.EmbeddedAgentInfo
import io.prometheus.agent.EndpointFailover
import io.prometheus.agent.HeartBeatResult
import io.prometheus.agent.RuntimeLibraries
import io.prometheus.agent.connectOutcome
import io.prometheus.agent.endedConnectionBecause
import io.prometheus.agent.isStopping
import io.prometheus.agent.streamFailed
import io.prometheus.agent.dashboard.AgentDashboardService
import io.prometheus.agent.dashboard.AgentScrapeNow
import io.prometheus.agent.dashboard.AgentSettings
import io.prometheus.agent.dashboard.AgentSnapshot
import io.prometheus.agent.relay.AgentRelay
import io.prometheus.agent.discovery.FileDiscoverySource
import io.prometheus.agent.discovery.PathDiscoveryService
import io.prometheus.common.ShownThrowable
import io.prometheus.common.shownSummary
import io.prometheus.common.summary
import io.prometheus.common.scrapeTracingHolder
import io.prometheus.metrics.core.datapoints.Timer
import io.prometheus.common.BaseOptions.Companion.DEBUG
import io.prometheus.common.BaseOptions.Companion.failOnInvalidConfig
import io.prometheus.common.ConfigVals
import io.prometheus.common.ConfigWrappers.newZipkinConfig
import io.prometheus.common.Utils.getVersionDesc
import io.prometheus.common.runCatchingNonFatal
import io.prometheus.common.runEachOrThrow
import io.prometheus.common.startOrRelease
import io.prometheus.common.stopUnlessFailed
import io.prometheus.common.ScrapeRequestAction
import io.prometheus.common.ScrapeResults
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.update
import kotlin.math.roundToInt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource.Monotonic
import io.prometheus.agent.AgentActivityLog
import io.prometheus.agent.AgentActivityKind
import io.prometheus.agent.ShownFailure

/**
 * Prometheus Agent that connects to a Proxy to enable metrics scraping across firewalls.
 *
 * The Agent is the component that runs inside the firewall alongside the services being monitored.
 * It establishes an outbound connection to the Proxy, registers the metrics endpoints it can scrape,
 * and responds to scrape requests by fetching metrics from the actual endpoints and returning them
 * to the Proxy.
 *
 * ## Architecture
 *
 * The Agent maintains a persistent gRPC connection to the Proxy and handles:
 * - **Connection Management**: Establishes and maintains connection to proxy with automatic reconnection
 * - **Path Registration**: Registers configured metrics endpoints with the proxy
 * - **Scrape Processing**: Responds to scrape requests by fetching metrics from local endpoints
 * - **Concurrent Scraping**: Handles multiple concurrent scrape requests with configurable limits
 * - **Heartbeat**: Sends periodic heartbeat messages to maintain connection health
 * - **Metrics Collection**: Exposes operational metrics about the agent itself
 *
 * ## Configuration
 *
 * Agents are configured via HOCON configuration files that specify:
 * - Proxy connection details (hostname, port, TLS settings)
 * - Path configurations (endpoints to scrape and their metadata)
 * - Operational parameters (timeouts, concurrency limits, retry policies)
 * - Admin and metrics endpoints for monitoring the agent itself
 *
 * ## Usage Examples
 *
 * ### Basic Usage
 * ```kotlin
 * val agent = Agent(AgentOptions(args, exitOnMissingConfig = true))
 * agent.startSync()
 * ```
 *
 * ### Embedded Usage
 * ```kotlin
 * val agentInfo = Agent.startAsyncAgent(configFilename = "config.conf", exitOnMissingConfig = false)
 * println("Started agent: ${agentInfo.agentName}")
 * ```
 *
 * ### With Custom Initialization
 * ```kotlin
 * val agent = Agent(options) {
 *     // Custom initialization logic
 *     logger.info { "Agent initialized with custom settings" }
 * }
 * agent.startSync()
 * ```
 *
 * ## Connection Lifecycle
 *
 * 1. **Startup**: Agent reads configuration and initializes services
 * 2. **Connection**: Establishes gRPC connection to proxy
 * 3. **Registration**: Registers configured paths with proxy
 * 4. **Operation**: Processes scrape requests and sends heartbeats
 * 5. **Reconnection**: Automatically reconnects on connection failures
 * 6. **Shutdown**: Gracefully closes connections and cleans up resources
 *
 * ## Error Handling
 *
 * The Agent includes robust error handling for:
 * - Network connectivity issues, retrying at a fixed rate of one connect attempt per
 *   `agent.internal.reconnectPauseSecs` (3 by default), each one dialing the proxy
 * - Individual scrape failures without affecting other scrapes
 * - Configuration errors with detailed error messages
 * - Resource exhaustion with proper cleanup: a JVM `Error`, such as `OutOfMemoryError`, stops the agent, which ends
 *   `FAILED`, rather than ending only a connection or a scrape
 *
 * Built directly, the constructor throws [IllegalArgumentException] for a setting it rejects: an HTTPS trust store or
 * TLS certificate file that is missing, unreadable, or malformed, a duplicate `pathConfigs` or `filters` entry, a path
 * with a character the proxy refuses (whitespace, a control character, `?`, or `#`), or a filter regex that doesn't
 * compile. [startAsyncAgent] and [startSyncAgent] report those as they report an invalid option: a
 * [io.prometheus.common.ConfigLoadException] when embedded, and a logged error and exit code 1 otherwise.
 *
 * @param options Configuration options for the agent, typically loaded from command line or config files
 * @param inProcessServerName Optional in-process server name for testing scenarios. When specified,
 *                           the agent will connect to an in-process gRPC server instead of a network server.
 * @param testMode Whether to run in test mode. Test mode may disable certain features or use
 *                 different defaults suitable for testing environments.
 * @param initBlock Optional initialization block executed after construction but before startup.
 *                  Useful for custom configuration or testing setup.
 *
 * @since 1.0.0
 * @see AgentOptions for configuration details
 * @see Proxy for the corresponding proxy component
 * @see EmbeddedAgentInfo for information about embedded agent instances
 */
@Version(
  version = BuildConfig.APP_VERSION,
  releaseDate = BuildConfig.APP_RELEASE_DATE,
  buildTime = BuildConfig.BUILD_TIME,
)
class Agent(
  val options: AgentOptions,
  inProcessServerName: String = "",
  testMode: Boolean = false,
  initBlock: (Agent.() -> Unit)? = null,
) : GenericService<ConfigVals>(
  configVals = options.configVals,
  adminConfig = options.adminConfig,
  metricsConfig = options.metricsConfig,
  zipkinConfig = newZipkinConfig(options.configVals.agent.internal.zipkin),
  versionBlock = { getVersionDesc(true) },
  isTestMode = testMode,
) {
  private val clock = Monotonic
  internal val agentHttpService = AgentHttpService(this)
  private val initialConnectionLatch = CountDownLatch(1)
  private val initialPathsRegisteredLatch = CountDownLatch(1)

  // Primed (one acquire) at construction. internal + var so tests can substitute a mock to verify
  // reconnect pacing (finding 3). reconnectPauseSecs is validated > 0 in AgentOptions (finding 11).
  internal var reconnectLimiter: RateLimiter =
    RateLimiter.create(1.0 / agentConfigVals.internal.reconnectPauseSecs).apply { acquire() }
  private var lastMsgSentMark: TimeMark by nonNullableReference(clock.markNow())

  internal val agentName = options.agentName.ifBlank { "Unnamed-${hostInfo.hostName}" }

  /**
   * The scrape requests that wait for their scrape to start, for one of maxConcurrentHttpClients: those in the
   * connection's channel and the one [processScrapeRequests] holds. A scrape that runs isn't one of them.
   */
  internal val scrapeRequestBacklogSize = AtomicInt(0)

  /**
   * Atomically decrements scrapeRequestBacklogSize by [delta], clamping at zero.
   *
   * As a connection ends, a request can be counted out twice: readRequestsFromProxy, cancelled as the channel took its
   * request, counts it out, and so does the connection's close, which finds it in the channel. This CAS loop keeps the
   * count from going negative.
   */
  internal fun decrementBacklog(delta: Int) {
    scrapeRequestBacklogSize.update { maxOf(it - delta, 0) }
  }

  // Whether a proxy with agent screens on may show this agent's dashboard through its connection
  // (agent.dashboard.showOnProxy, on by default), which needs the feed and the history below even with the agent's own
  // dashboard off.
  internal val showsOnProxy: Boolean = agentConfigVals.dashboard.showOnProxy

  // What happened to the agent's connection, paths, discovery, and filters, for its dashboard's activity feed. Null
  // unless the dashboard is on or the agent shows on the proxy, as scrapeHistory is. Declared first: the path manager
  // and discovery record into it.
  internal val activityLog: AgentActivityLog? =
    if (options.dashboardEnabled || showsOnProxy) AgentActivityLog(agentConfigVals.dashboard.activityLogSize) else null

  internal val pathManager = AgentPathManager(this)
  internal val pathDiscoveryService: PathDiscoveryService? = createPathDiscoveryService()
  internal val grpcService = AgentGrpcService(this, options, inProcessServerName)
  internal var agentId: String by nonNullableReference("")

  // The Scrape now of the agent's dashboard and of the proxy's view of it, one so they share its limits. Null unless
  // agent.dashboard.scrapeNowEnabled, which leaves the route unregistered, so it answers 404.
  internal val scrapeNow: AgentScrapeNow? by lazy {
    if (agentConfigVals.dashboard.scrapeNowEnabled) AgentScrapeNow(this) else null
  }

  // The agent's dashboard, on its own port, off unless agent.dashboard.enabled: an agent embedded in another app opens
  // no port of its own unless asked. It renders the agent's paths, target URLs, and proxy endpoints, on a port with no
  // auth unless agent.dashboard.password is set.
  internal val dashboardService =
    if (options.dashboardEnabled)
      AgentDashboardService(
        agent = this,
        dashboardHost = options.dashboardHost,
        dashboardPort = options.dashboardPort,
        dashboardPath = options.dashboardPath,
        login = options.dashboardLogin,
      )
    else
      null

  // Each path's last scrapes as the agent saw them, for its dashboard's history strips and Recent scrapes. Null unless
  // the dashboard is on or the agent shows on the proxy, so with both off nothing is kept that nothing would read.
  // Recording from the start only with the dashboard on: otherwise once a proxy grants the relay (registerAgent), so an
  // agent no proxy shows pays nothing on its scrapes. Bounded by the paths the agent knows: configured, discovered, and
  // registered.
  internal val scrapeHistory: AgentScrapeHistory? =
    if (options.dashboardEnabled || showsOnProxy)
      AgentScrapeHistory(
        historySize = agentConfigVals.dashboard.pathHistorySize,
        pathCount = {
          pathManager.pathConfigs.size + pathManager.registeredPaths.size +
            pathDiscoveryService?.discoveredEntries.orEmpty().size
        },
        recording = options.dashboardEnabled,
      )
    else
      null

  // The agent's side of the dashboard relay, which a connection runs once its proxy grants it (see
  // AgentGrpcService.proxyWantsRelay). Null unless the agent shows on the proxy. Built at the first such connection,
  // once the agent's services are, so the settings it reads once are the ones the agent runs with.
  internal val relay: AgentRelay? by lazy {
    if (showsOnProxy) {
      val settings = AgentSettings.of(this)
      AgentRelay(
        agentId = { agentId },
        snapshot = { AgentSnapshot.collect(this, settings) },
        // A write to the activity feed; the first value is the count at the start, which is no change.
        changes = activityLog?.changes?.drop(1) ?: emptyFlow(),
        tick = agentConfigVals.dashboard.refreshIntervalSecs.seconds,
        scrapeNow = scrapeNow,
        transport = grpcService.relayTransport,
        keepalive = { grpcService.streamKeepalive },
        onFailure = { metrics { dashboardRelayFailureCount.labelValues(launchId).inc() } },
      )
    } else {
      null
    }
  }

  // The connection Prometheus can scrape through: open, with the agent's paths registered on it. Null before the
  // first one, between one ending and the next registering, and once the agent stops.
  private val liveConnection = AtomicReference<AgentConnectionContext?>(null)

  // Whether the agent is connected to a proxy that can scrape through it now (EmbeddedAgentInfo.isConnected).
  internal val isConnectedToProxy: Boolean get() = isRunning && liveConnection.load()?.connected == true

  // The agent's current connection to a proxy, whose start its dashboard reads; null while it has none.
  internal val currentConnection: AgentConnectionContext? get() = liveConnection.load()

  // The endpoint of that connection, as host:port, or null without one (EmbeddedAgentInfo.proxyEndpoint).
  internal val connectedProxyEndpoint: String? get() = if (isConnectedToProxy) proxyHost else null
  internal val launchId = randomId(15)
  private val metricsHolder = lazy { AgentMetrics(this) }
  internal val metrics by metricsHolder

  // Whether the agent keeps its metrics: with their port on (isMetricsEnabled), or served at a proxy path of their own,
  // in-process (agent.metrics.proxyPath, which EmbeddedAgentConfig.Builder.agentMetricsAt sets), which opens no port. A
  // getter, as the properties declared above this one can read it while the agent is built.
  internal val collectsMetrics: Boolean get() = isMetricsEnabled || options.metricsProxyPath.isNotEmpty()

  // Whether the agent registers its JVM metric groups itself, as it starts. A standalone agent's proxy path
  // (agent.metrics.proxyPath) serves the groups its agent.metrics settings turn on, as its port does, but the port's
  // service registers them only while the port is on. An embedded agent's JVM metrics are its host's, served on the
  // host's own path. A getter, as isEmbedded is set after the agent is built.
  private val registersJvmMetrics: Boolean
    get() = !isMetricsEnabled && !isEmbedded && options.metricsProxyPath.isNotEmpty()

  // Null with Zipkin off. One for the agent's life, shared by every channel a reconnect builds, and built on the first
  // call (see scrapeTracingHolder).
  private val tracingHolder = scrapeTracingHolder(agentConfigVals.internal.zipkin.sampleRate)
  internal val tracing by tracingHolder

  internal val agentConfigVals: ConfigVals.Agent get() = configVals.agent

  init {
    fun toPlainText() =
      """
        Prometheus Agent Info [${getVersionDesc(false)}]

        Uptime:    ${upTime.format(true)}
        AgentId:   $agentId
        AgentName: $agentName
        ProxyHost: $proxyHost

        Admin Service:
        ${if (isAdminEnabled) servletService.toString() else "Disabled"}

        Metrics Service:
        ${if (isMetricsEnabled) metricsService.toString() else "Disabled"}

        Metrics Proxy Path: ${options.metricsProxyPath.ifEmpty { null }?.let { "/$it" } ?: "None"}

      """.trimIndent()

    logger.info { "Agent name: $agentName" }
    grpcService.failoverEndpointsDesc?.also { logger.info { "Proxy failover endpoints, tried in order: $it" } }
    logger.info { "Proxy reconnect pause time: ${agentConfigVals.internal.reconnectPauseSecs.seconds}" }
    logger.info { "Scrape timeout time: ${options.scrapeTimeoutSecs.seconds}" }

    // Must precede initServletService: the ServiceManager snapshots this list there, so a service registered
    // afterwards is invisible to it and to the all_services_healthy check.
    dashboardService?.also { addServices(it) }

    initServletService {
      if (options.debugEnabled) {
        logger.info { "Adding /$DEBUG endpoint" }
        addServlet(
          path = DEBUG,
          servlet =
            LambdaServlet {
              [toPlainText(), pathManager.toPlainText(), discoveryToPlainText()].joinToString("\n")
            },
        )
      }
    }

    initBlock?.invoke(this)
  }

  // The discovery half of the debug page: the paths discovery registered, and the entries it skipped as unusable,
  // which otherwise appeared only in one log line when the file was first read.
  private fun discoveryToPlainText(): String {
    val service = pathDiscoveryService ?: return "Path Discovery: disabled"
    return pathManager.discoveredToPlainText() + "\n\n" + service.skippedToPlainText()
  }

  // Built once at construction; null when discovery is disabled. AgentOptions has already validated
  // the file path and interval when discovery is enabled, so no misconfig branch is needed here.
  private fun createPathDiscoveryService(): PathDiscoveryService? {
    val discovery = configVals.agent.discovery
    if (!discovery.enabled)
      return null
    logger.info { "Path discovery enabled from file: ${discovery.file.path}" }
    return PathDiscoveryService(
      pathManager,
      FileDiscoverySource(discovery.file.path, activityLog),
      discovery.reconcileIntervalSecs,
      activityLog,
    ) { succeeded ->
      metrics {
        discoveryReconcileCount.labelValues(
          launchId,
          if (succeeded) AgentMetrics.SUCCESS else AgentMetrics.FAILURE,
        ).inc()
        if (succeeded)
          discoveryLastSuccess.labelValues(launchId).setToCurrentTime()
      }
    }
  }

  override fun run() {
    val endpointFailover = EndpointFailover(grpcService)
    while (isRunning) {
      runCatchingCancellable {
        runBlocking {
          connectToProxy(endpointFailover)
          logger.info { "Disconnected from proxy at $proxyHost" }
        }
      }.onFailure { e -> handleConnectionFailure(e) }
      // Skip the rate-limiter wait once shutdown has flipped isRunning to false. acquire() is not
      // interruptible, so blocking here would stall Agent.shutDown()/awaitTerminated() for up to
      // reconnectPauseSecs; there is also no reconnect to pace when the agent is stopping. Not in a finally block: a
      // JVM Error that handleConnectionFailure rethrows stops the agent, which reads as running until the Error leaves
      // run(), so the agent waited out the pause first, and logged a reconnect it would never make (November 26 #16).
      if (isRunning)
        reconnectPause()
    }
  }

  // One connection attempt: connect and register, then run the connection's tasks until it ends.
  private suspend fun connectToProxy(endpointFailover: EndpointFailover) {
    // A non-empty agentId means the previous attempt connected. EndpointFailover combines that with whether
    // the attempt also registered to choose between failing back to the primary and failing forward.
    val previousAttemptConnected = agentId.isNotEmpty()
    endpointFailover.beforeAttempt(previousAttemptConnected)
    if (previousAttemptConnected) {
      logger.info { "Resetting agentId" }
      agentId = ""
    }

    // Reset values for each connection attempt
    pathManager.clear()
    lastMsgSentMark = clock.markNow()

    // The attempt's own lines in the activity feed, its connect and its static paths', wait for how it ends: they're
    // shown once it registers, or fails for a new reason, and dropped when it fails as the last attempt to its endpoint
    // did (see AgentGrpcService.registrationFailed). A proxy that kept refusing the agent added them on every attempt.
    val attempt = activityLog?.holdAttempt()
    try {
      if (!grpcService.connectAgent()) {
        if (!isStopping)
          metrics { connectCount.labelValues(launchId, AgentMetrics.FAILURE).inc() }
        return
      }
      registerAndServe(endpointFailover, attempt)
    } finally {
      // Ended by then, unless the agent's stop cut the attempt short, which shows what it held.
      attempt?.release()
    }
    logger.info { "connectToProxy() completed" }
  }

  // Registers the agent and its paths on the connection connectAgent made, then serves it until it ends. One that
  // registered both ends as a disconnect in the activity feed, with the failure that ended it, the first of its tasks
  // to fail, or an exception, which is caught only to name it there, and rethrown. One that failed before is a failed
  // connect, logged as one, when it's news and then as a repeat, rather than at WARN on every attempt, unless the agent
  // is stopping (see AgentGrpcService.registrationFailed); a JVM Error propagates, to stop the agent.
  @Suppress("TooGenericExceptionCaught")
  private suspend fun registerAndServe(
    endpointFailover: EndpointFailover,
    attempt: AgentActivityLog.Hold?,
  ) {
    // The connect attempt counts once the proxy has answered the registration: a proxy that took the connection and
    // then refused the agent counted as a success.
    runCatchingNonFatal { grpcService.registerAgent(initialConnectionLatch) }
      .also { result ->
        if (!isStopping)
          metrics { connectCount.labelValues(launchId, connectOutcome(result.exceptionOrNull())).inc() }
      }.onFailure { e ->
        grpcService.registrationFailed("registerAgent", e, attempt)
        return
      }
    // Close connectionContext when disconnected from the server or the service is shutdown and isRunning is false
    val connectionContext = newConnectionContext()
    var pathsRegistered = false
    var cause: Throwable? = null
    try {
      runCatchingNonFatal { pathManager.registerPaths() }
        .onFailure { e ->
          grpcService.registrationFailed("registerPaths", e, attempt)
          return
        }
      endpointFailover.registrationSucceeded()
      grpcService.registrationSucceeded()
      attempt?.release()
      pathsRegistered = true
      // Signal that any config-driven paths have been registered. CountDownLatch(1) ignores
      // subsequent countDowns, so only the first successful connect cycle matters.
      initialPathsRegisteredLatch.countDown()

      liveConnection.store(connectionContext)
      coroutineScope { launchConnectionTasks(connectionContext) }
      cause = connectionContext.endedBy
    } catch (e: Throwable) {
      cause = e
      throw e
    } finally {
      liveConnection.store(null)
      // Each task has ended, so no request waits. A request the channel was handing over as its tasks were cancelled is
      // lost with its count, which would show until the next connection ended. A task's completion handler may still
      // count out those it drains after this, which decrementBacklog, clamping at zero, makes harmless.
      scrapeRequestBacklogSize.store(0)
      // Only a connection that registered the agent ends as a disconnect, as only one that did counted as a connect.
      if (!isStopping)
        metrics { disconnectCount.labelValues(launchId).inc() }
      // Only one that registered its paths too ends as a disconnect in the activity feed.
      if (pathsRegistered && !isStopping)
        activityLog?.record(
          AgentActivityKind.DISCONNECTED,
          detail = listOfNotNull(proxyHost, cause?.let { ShownFailure.of(it).message }).joinToString(": "),
          group = proxyHost,
        )
    }
  }

  // Each task runs for the connection's lifetime; on completion launchConnectionTask closes the shared
  // connectionContext and adjusts the backlog. Ends on disconnect/shutdown.
  private fun CoroutineScope.launchConnectionTasks(connectionContext: AgentConnectionContext) {
    launchConnectionTask(connectionContext, "readRequestsFromProxy") {
      grpcService.readRequestsFromProxy(agentHttpService, connectionContext)
    }

    launchConnectionTask(connectionContext, "startHeartBeat") {
      startHeartBeat(connectionContext)
    }

    // The proxy's notices about paths other agents hold, and the task that takes back each one they took over once it's
    // free, which ends the connection once a refusal that can't clear leaves it serving nothing.
    launchConnectionTask(connectionContext, "readPathNoticesFromProxy") {
      grpcService.readPathNoticesFromProxy()
    }

    launchConnectionTask(connectionContext, "reclaimTakenOverPaths") {
      pathManager.reclaimTakenOverPathsWhile { isConnectionLive(connectionContext) }
    }

    // Dynamic target discovery: reconcile discovered paths for the connection's lifetime. Another task ending cancels
    // it (see launchConnectionTask); it also polls isRunning/connected, as a backstop, as startHeartBeat does.
    pathDiscoveryService?.let { service ->
      launchConnectionTask(connectionContext, "reconcilePaths") {
        service.run { isConnectionLive(connectionContext) }
      }
    }

    if (pathManager.hasRejectedStaticPaths)
      launchConnectionTask(connectionContext, "retryRejectedStaticPaths") {
        retryRejectedStaticPathsForConnection(connectionContext)
      }

    launchConnectionTask(connectionContext, "writeResponsesToProxyUntilDisconnected") {
      grpcService.writeResponsesToProxyUntilDisconnected(this@Agent, connectionContext)
      logger.info { "writeResponsesToProxyUntilDisconnected() completed" }
    }

    launchConnectionTask(connectionContext, "processScrapeRequests") {
      processScrapeRequests(connectionContext)
    }

    // The dashboard relay, only for a proxy that granted it at this connection's registration. It catches its own
    // failures and never returns, so it never ends the connection.
    if (grpcService.proxyWantsRelay)
      relay?.also { dashboardRelay ->
        launchConnectionTask(connectionContext, "dashboardRelay") {
          dashboardRelay.run { isConnectionLive(connectionContext) }
        }
      }
  }

  // Whether a connection task should keep going: the connection is still open, and the agent hasn't ended it itself, as
  // it stops or as the connection takes no more calls. Internal for its tests.
  internal fun isConnectionLive(connectionContext: AgentConnectionContext) =
    endedConnectionBecause == null && connectionContext.connected

  // Retries the static paths the proxy rejected at connect; see AgentPathManager.retryRejectedStaticPaths.
  private suspend fun retryRejectedStaticPathsForConnection(connectionContext: AgentConnectionContext) {
    val retryInterval = agentConfigVals.internal.rejectedPathRetrySecs.seconds
    pathManager.retryRejectedStaticPathsWhile(retryInterval) { isConnectionLive(connectionContext) }
    if (!isConnectionLive(connectionContext))
      return
    // Retrying ended with no static path registered or taken over -- each rejection turned out not to clear -- and no
    // discovery to serve anything else, so this proxy serves nothing for the agent. Returning ends the connection (see
    // launchConnectionTask), as registerPaths does at connect, so the agent reconnects or fails over; the reclaim task
    // does the same once it drops the last taken-over path (see AgentPathManager.servesNothing). Otherwise every
    // rejected path registered, or a taken-over one waits for its reclaim: idle until the connection ends.
    if (pathManager.servesNothing)
      logger.warn { "Proxy rejected every static path for a cause that can't clear; ending the connection" }
    else
      awaitCancellation()
  }

  // Runs the scrape requests the proxy sends for the connection's lifetime, at most maxConcurrentHttpClients at once,
  // and returns once each has ended. The scrapes run in this function's own scope, so a scrape's failure is thrown to
  // launchConnectionTask, as its KDoc says (December 16 #33). Internal for its tests.
  internal suspend fun processScrapeRequests(connectionContext: AgentConnectionContext) =
    coroutineScope {
      val max = options.maxConcurrentHttpClients
      logger.info { "Starting scrape request processing with maxConcurrentClients: $max" }
      // Limits the number of concurrent scrapes below
      val semaphore = Semaphore(max)

      for (scrapeRequestAction in connectionContext.scrapeRequestActions()) {
        // Acquisition must happen before launch to provide backpressure to the channel
        // and avoid creating unbounded waiting coroutines (Bug #1).
        try {
          semaphore.acquire()
        } finally {
          // It waits no more: its scrape starts, or the connection ended first
          decrementBacklog(1)
        }
        launch {
          try {
            scrape(scrapeRequestAction, connectionContext)
          } finally {
            semaphore.release()
          }
        }
      }
    }

  // Runs one scrape request and sends its result to the proxy.
  private suspend fun scrape(
    scrapeRequestAction: ScrapeRequestAction,
    connectionContext: AgentConnectionContext,
  ) {
    // The url fetch occurs here during scrapeRequestAction.invoke()
    val scrapeResponse = scrapeRequestAction.invoke()
    // Waits, holding the scrape's permit, while the proxy's results are full (December 4 audit, #7). A result the
    // connection can't send is counted as dropped by its channel (newConnectionContext), so the loss is observable.
    val _ = connectionContext.sendScrapeResults(scrapeResponse)
  }

  // Blocks on the reconnect rate limiter to pace reconnect attempts, then logs the wait.
  // acquire() MUST stay outside the logger.info { } lambda: kotlin-logging skips lambda bodies when the
  // level is disabled, so an acquire() inside the lambda silently stops pacing reconnects at log levels
  // above INFO -- a hot reconnect loop that hammers the proxy (finding 3).
  internal fun reconnectPause() {
    val waited = reconnectLimiter.acquire()
    logger.info { "Waited ${waited.roundToInt().seconds} to reconnect" }
  }

  /**
   * Launches one connection-lifetime task on [Dispatchers.IO]: runs [block], hands any
   * non-cancellation failure to [streamFailed], tagged with [name], and on
   * completion closes the shared [connectionContext], decrementing the backlog by whatever it
   * drained. A task that launches coroutines gives them a scope of its own, as processScrapeRequests
   * does its scrapes, so a failure of one is thrown from [block] and handled here.
   *
   * A JVM [Error] isn't logged here but rethrown, so it fails the connection's scope and reaches
   * handleConnectionFailure, which stops the agent, as a scrape's does. Caught here, it ended only the connection, and
   * the agent reconnected (November #7).
   *
   * Any task ending ends the connection, so completion also cancels the receiver scope's other tasks. Closing the
   * context stops the tasks that poll it, but not an idle readRequestsFromProxy collect: without the cancellation, a
   * failed write stream left that collect holding the connection open until a scrape request arrived or the proxy
   * evicted the agent. That reaches only the tasks launched by then, so one launched once the connection has ended is
   * cancelled here: the dashboard relay's, launched last, waits to be cancelled, and held the agent for good on a
   * connection that was gone.
   */
  internal fun CoroutineScope.launchConnectionTask(
    connectionContext: AgentConnectionContext,
    name: String,
    block: suspend () -> Unit,
  ): Job {
    val connectionJob = coroutineContext.job
    return launch(Dispatchers.IO) {
      runCatchingNonFatal { block() }.onFailure { e -> streamFailed(logger, name, e, connectionContext) }
    }.apply {
      invokeOnCompletion {
        val drained = connectionContext.close()
        if (drained > 0) decrementBacklog(drained)
        connectionJob.cancelChildren()
      }
      // Checked once the task can be reached, as the context is closed before the tasks are cancelled: whichever comes
      // first, one of the two cancels it.
      if (!connectionContext.connected)
        cancel()
    }
  }

  // What the run loop does with a failure that left a connection attempt. Only a JVM Error or a failure no call handled
  // comes here: each call that can fail with a gRPC status or a proxy's refusal handles its own (December 16 #34).
  internal fun handleConnectionFailure(e: Throwable) {
    // Re-throw JVM Errors (OutOfMemoryError, StackOverflowError, etc.)
    // so the agent terminates instead of running in a corrupted state.
    if (e is Error) {
      logger.error(e) { "Fatal JVM error ${e.shownSummary}" }
      throw e
    }
    // Catch anything else to avoid exiting the retry loop
    logger.warn(ShownThrowable.of(e)) { "Throwable caught ${e.summary(" ")}" }
  }

  internal val proxyHost get() = grpcService.currentEndpoint.spec

  // A timer for agent_scrape_request_latency_seconds, or null with the metrics off, which builds none.
  internal fun startTimer(): Timer? =
    if (collectsMetrics) metrics.scrapeRequestLatency.labelValues(launchId, agentName).startTimer() else null

  override fun serviceName() = "$simpleClassName $agentName"

  override fun registerHealthChecks() {
    super.registerHealthChecks()
    dashboardService?.also { healthCheckRegistry.register("dashboard_service", it.healthCheck) }
    healthCheckRegistry.register(
      "scrape_request_backlog_check",
      healthCheck {
        val currentBacklog = scrapeRequestBacklogSize.load()
        val threshold = agentConfigVals.internal.scrapeRequestBacklogUnhealthySize
        if (currentBacklog >= threshold)
          HealthCheck.Result.unhealthy("Scrape request backlog size $currentBacklog >= threshold $threshold")
        else
          HealthCheck.Result.healthy()
      },
    )
    // The http_client_cache_size_check health check was removed (finding 24): its threshold
    // (maxCacheSize + 1) was unreachable because the cache evicts before insert, so cache.size never
    // exceeds maxCacheSize and the unhealthy branch could never fire. The cache size is still exported
    // as a metric (AgentMetrics).
  }

  private suspend fun startHeartBeat(connectionContext: AgentConnectionContext) {
    if (agentConfigVals.internal.heartbeatEnabled)
      sendHeartBeats(connectionContext)
    else
      awaitDisconnectWithoutHeartBeat(connectionContext)
  }

  // Stays alive for the connection's lifetime instead of returning: launchConnectionTask treats any
  // task's completion as a disconnect and closes the shared connectionContext, so returning at once would
  // close the context right after connect -- the first scrape then hits a ClosedSendChannelException
  // and the agent flaps, dropping its paths (finding 6). Polls connected so the task ends promptly once the
  // connection closes; a sibling task ending also cancels it (see launchConnectionTask).
  private suspend fun awaitDisconnectWithoutHeartBeat(connectionContext: AgentConnectionContext) {
    logger.info { "Heartbeat disabled" }
    val heartbeatPauseTime = agentConfigVals.internal.heartbeatCheckPauseMillis.milliseconds
    while (isConnectionLive(connectionContext)) {
      delay(heartbeatPauseTime)
    }
    logger.info { "Heartbeat (disabled) completed" }
  }

  // Sends a heartbeat whenever the connection has been idle for heartbeatMaxInactivitySecs, until the connection ends
  // or a heartbeat says to tear it down.
  private suspend fun sendHeartBeats(connectionContext: AgentConnectionContext) {
    val cfg = agentConfigVals.internal
    val heartbeatPauseTime = cfg.heartbeatCheckPauseMillis.milliseconds
    val maxInactivityTime = cfg.heartbeatMaxInactivitySecs.seconds
    logger.info { "Heartbeat scheduled to fire after $maxInactivityTime of inactivity" }

    var consecutiveFailures = 0
    while (isConnectionLive(connectionContext)) {
      if (lastMsgSentMark.elapsedNow() > maxInactivityTime)
        consecutiveFailures = sendHeartBeat(consecutiveFailures) ?: break
      delay(heartbeatPauseTime)
    }
    logger.info { "Heartbeat completed" }
  }

  // Sends one heartbeat and returns the updated count of consecutive failures, or null when the connection should be
  // torn down; see nextHeartbeatFailureCount.
  private suspend fun sendHeartBeat(consecutiveFailures: Int): Int? {
    logger.debug { "Sending heartbeat" }
    // Evaluated per heartbeat so a change to the unary deadline takes effect on the next one.
    val deadlineSecs =
      heartbeatDeadlineSecs(agentConfigVals.internal.heartbeatMaxInactivitySecs, grpcService.unaryDeadlineSecs)
    val lastMsgBefore = lastMsgSentMark
    val result = grpcService.sendHeartBeat(deadlineSecs)
    val hasSentMore = lastMsgSentMark != lastMsgBefore
    val nextCount = nextHeartbeatFailureCount(result, consecutiveFailures, MAX_HEARTBEAT_FAILURES, hasSentMore)
    // EVICTED, or MAX_HEARTBEAT_FAILURES consecutive failures on a half-open transport. Ending the heartbeat task
    // ends the connection (findings 1 & 2): launchConnectionTask cancels the sibling tasks, including the
    // idle readRequestsFromProxy collect, and the next attempt replaces the channel.
    if (nextCount == null)
      logger.warn { "Heartbeat signalled disconnect ($result); tearing down connection to reconnect" }
    return nextCount
  }

  /**
   * Deadline for a single heartbeat RPC: the heartbeat interval, capped at the unary deadline and never below 1s.
   *
   * Inheriting the 30s unary deadline meant a silently dropped connection took three 30s timeouts -- about 90s
   * -- to detect, longer than the proxy's 60s eviction. A healthy proxy answers a heartbeat in milliseconds, so
   * the heartbeat interval is ample. When unary deadlines are disabled (a non-positive [unaryDeadlineSecs]),
   * heartbeats get none either, like every other unary RPC; that returns 0, which applies no deadline.
   */
  internal fun heartbeatDeadlineSecs(
    heartbeatMaxInactivitySecs: Int,
    unaryDeadlineSecs: Long,
  ): Long =
    if (unaryDeadlineSecs > 0)
      minOf(heartbeatMaxInactivitySecs.toLong().coerceAtLeast(1L), unaryDeadlineSecs)
    else
      0L

  // Given the latest heartbeat [result] and the running [consecutiveFailures] count, returns the updated
  // count, or null to signal the connection should be torn down: immediately on EVICTED, or once transient
  // failures reach [maxFailures] in a row (a half-open transport fails every heartbeat -- finding 2). A
  // SUCCESS resets the count to 0, and so does a failure while the agent [hasSentMore]: a heartbeat waits behind a
  // result, and a slow link that is still taking one isn't gone (December 27 #23).
  // Pure and side-effect-free so the threshold logic is unit-testable.
  internal fun nextHeartbeatFailureCount(
    result: HeartBeatResult,
    consecutiveFailures: Int,
    maxFailures: Int,
    hasSentMore: Boolean = false,
  ): Int? =
    when (result) {
      HeartBeatResult.SUCCESS -> 0
      HeartBeatResult.EVICTED -> null
      HeartBeatResult.TRANSIENT_FAILURE -> if (hasSentMore) 0 else (consecutiveFailures + 1).takeIf { it < maxFailures }
    }

  /**
   * Updates the scrape counter metrics for the specified operation type.
   *
   * This method increments the counter for scrape operations, categorized by type
   * (e.g., "success", "failure", "timed_out"). The metrics are labeled with the
   * agent's launch ID for tracking across agent restarts.
   *
   * @param type The type/category of scrape operation. Empty strings are ignored.
   */
  internal fun updateScrapeCounter(type: String) {
    if (type.isNotEmpty())
      metrics { scrapeRequestCount.labelValues(launchId, type).inc() }
  }

  /**
   * Counts [results], which the agent sent or dropped, under [type], unless the proxy's dashboard asked for their
   * scrape: `agent_scrape_result_count_total` counts only Prometheus's scrapes, and [updateDashboardScrapeCounter] the
   * dashboard's.
   */
  internal fun updateScrapeResultCounter(
    results: ScrapeResults,
    type: String,
  ) {
    if (!results.dashboardScrape)
      countScrapeResult(type)
  }

  /** Counts a result of Prometheus's scrape, sent or dropped, under [type]; see updateScrapeResultCounter. */
  internal fun countScrapeResult(type: String) = metrics { scrapeResultCount.labelValues(launchId, type).inc() }

  /** Counts a scrape the proxy's dashboard asked for, which the `agent_scrape_*` metrics leave out. */
  internal fun updateDashboardScrapeCounter() = metrics { dashboardScrapeCount.labelValues(launchId).inc() }

  /**
   * Marks the current time as when the last message was sent to the proxy.
   *
   * This timestamp is used by the heartbeat mechanism to determine when to send
   * keep-alive messages to maintain the connection with the proxy.
   */
  internal fun markMsgSent() {
    lastMsgSentMark = clock.markNow()
  }

  /**
   * Waits for the initial connection to the proxy to be established.
   *
   * This method blocks until either the agent successfully connects to the proxy
   * and completes registration, or the specified timeout is reached.
   *
   * @param timeout Maximum time to wait for initial connection
   * @return true if connection was established within the timeout, false otherwise
   */
  internal fun awaitInitialConnection(timeout: Duration) = initialConnectionLatch.await(timeout)

  // Test hook: releases the initial-connection latch so tests can drive awaitInitialConnection()
  // without reflecting into the private field.
  internal fun countDownInitialConnectionLatch() = initialConnectionLatch.countDown()

  internal fun awaitInitialPathsRegistered(timeout: Duration) = initialPathsRegisteredLatch.await(timeout)

  /**
   * Executes metrics operations if the agent collects its metrics ([collectsMetrics]).
   *
   * This method provides a safe way to perform metrics operations that will only
   * execute if metrics collection is enabled in the agent configuration.
   *
   * @param args Lambda function containing metrics operations to execute
   */
  internal fun metrics(args: AgentMetrics.() -> Unit) {
    if (collectsMetrics)
      args.invoke(metrics)
  }

  // Guava's AbstractExecutionThreadService invokes the shutDown() hook only AFTER run() returns, but
  // run() can be parked in an idle readRequestsFromProxy collect that nothing else cancels. Shut the
  // gRPC channel down here -- triggerShutdown() runs on the stopping thread, concurrently with the
  // blocked run() -- so that collect errors out, the connection coroutineScope completes, runBlocking
  // returns, and the while(isRunning) loop exits. Without this, stopSync()/awaitTerminated() deadlocks
  // until a scrape arrives, the proxy evicts the agent, or the OS TCP timeout fires (finding 1).
  // Mirrors AgentContextCleanupService.triggerShutdown().
  //
  // Uses the permanent variant because Guava calls this exactly once: a run-loop iteration that read
  // isRunning as true just before stopAsync() flipped it could otherwise reach resetGrpcStubs() and
  // build a fresh channel that no second triggerShutdown() will ever break.
  override fun triggerShutdown() {
    runCatchingCancellable { grpcService.shutDownChannelPermanently() }
      .onFailure { e -> logger.warn(e) { "triggerShutdown() failed to shut down the gRPC channel: ${e.shownSummary}" } }
  }

  // Set by startEmbedded before the agent starts. An agent embedded in a host registers no JVM shutdown hook: its host
  // stops it (EmbeddedAgentInfo, the Ktor plugin, the Spring Boot starter) once the work that needs it is done, where
  // a hook would stop it at the same time as the host's own hooks, in no set order. Nor does its thread keep the JVM
  // up: see executor(). The standalone agent, and an Agent built and started directly, keep the hook, and a thread that
  // isn't a daemon.
  internal var isEmbedded = false

  override val registersShutDownHook: Boolean get() = !isEmbedded

  // The thread Guava runs startUp() and run() on, which startAsync() asks for, after startEmbedded has set isEmbedded.
  // An embedded agent's is a daemon, so it never keeps its host's JVM up: the host's own threads do. A host that dies
  // without stopping its agent then exits, as a Ktor app whose port is taken does, whose start throws after the plugin
  // started the agent, leaving nothing to stop it; its agent stayed connected, holding up a process that should have
  // died and been restarted (November 23 review, #10). So does one whose agent's startUp() never returns, which
  // startWithin can't stop (#12). The admin and metrics servers' Jetty threads, which common-utils builds, aren't
  // daemons, so with either port on they still hold the JVM. The standalone agent's thread isn't one: it keeps the JVM
  // up until the agent stops.
  override fun executor(): Executor =
    if (isEmbedded)
      Executor { command -> val _ = thread(isDaemon = true, name = serviceName(), block = command::run) }
    else
      super.executor()

  // Guava calls shutDown() only after startUp() succeeds: when startUp() throws -- a port already in use -- the service
  // goes straight to FAILED, so each part of the startup that fails releases what came before it. super.startUp()
  // stops the admin, metrics, and Zipkin services it had started when it fails itself (common-utils 5.0.0), but not the
  // gRPC channel and HTTP client cache this class's constructor built.
  override fun startUp() {
    startOrRelease(releaseSteps) {
      // Built here, so a registry that rejects them fails startup visibly instead of every connect, forever.
      if (collectsMetrics) {
        val _ = metrics
        if (registersJvmMetrics) registerJvmMetricGroups(agentConfigVals.metrics)
      }
      super.startUp()
    }
    // Once super.startUp() returns, its admin, metrics, and Zipkin services run and its JVM shutdown hook is
    // registered, so a dashboard that fails to start, on a port that's taken, releases them too, as shutDown() does.
    // Left running, they kept a standalone agent's JVM up after main() threw, its /ping answering 200 with no
    // connection (November 23 review, #5).
    startOrRelease(releaseSteps + { super.shutDown() }) { dashboardService?.startSync() }
  }

  // What this class's constructor built and startup started, released whether startup failed or the agent stops. The
  // tracing closes after the services that trace, and before super.shutDown() stops the reporter, which sends what's
  // still queued. A dashboard that failed to start has already stopped its server (DashboardService.startUp), and a
  // FAILED service rejects stopSync(). A getter: an initBlock that starts the agent runs in the init block, before a
  // property declared down here is set, so a startup that failed there released through a null list, and a
  // NullPointerException took the failure's place. Being a getter also keeps the collection literal from failing the
  // KDoc build: Dokka 2.3.0 can't translate a public class's property initialized with one.
  private val releaseSteps: List<() -> Unit>
    get() =
      [
        { dashboardService?.stopUnlessFailed() },
        { grpcService.shutDown() },
        { runBlocking { agentHttpService.close() } },
        { if (tracingHolder.isInitialized()) tracing?.close() },
        { closeMetrics() },
      ]

  // Every step runs even when an earlier one fails, so a gRPC shutdown that throws can't leave the client cache open,
  // or the admin and metrics servers that super.shutDown() stops running. The first failure is rethrown with the rest
  // attached as suppressed exceptions.
  override fun shutDown() = (releaseSteps + { super.shutDown() }).runEachOrThrow()

  // Removes this agent from the agent metrics every agent in the JVM shares, if it built them.
  private fun closeMetrics() {
    if (metricsHolder.isInitialized())
      metrics.close()
  }

  // Called from EmbeddedAgentInfo to let external callers shut the agent down without access to the
  // full Agent instance. Must drive the Guava service lifecycle (stopSync) rather than invoking the
  // shutDown() hook directly: stopSync() transitions the service to STOPPING (flipping isRunning to
  // false) so the run() loop exits, then Guava invokes the shutDown() hook exactly once for cleanup,
  // and blocks until the service reaches TERMINATED. Calling shutDown() directly would tear down the
  // channel/servlets but leave isRunning true, so the run loop would reconnect forever.
  fun stop() {
    // A FAILED service rejects stopSync(), and has nothing left to stop: a failure in run() already went through
    // shutDown(), and a failure in startUp() through startUp()'s own release, which stops what super.startUp() started
    // whether super.startUp() or the dashboard failed.
    if (state() == Service.State.FAILED)
      return
    // stopSync() gives up after 30 seconds with Guava's checked TimeoutException, which Kotlin doesn't declare, so a
    // Java caller couldn't catch it, and a catch of RuntimeException missed it (November 26 review, #21): unchecked
    // instead, as startWithin's, with it as the cause. The agent goes on stopping, as stopAsync() asked it to.
    try {
      stopSync()
    } catch (e: TimeoutException) {
      throw IllegalStateException("The agent didn't stop within 30 seconds; it goes on stopping", e)
    }
  }

  // Starts the agent and waits up to [timeout] for it to run, as startEmbedded does. Guava leaves a start that takes
  // longer STARTING, and runs it to the end, so an embedded agent whose start timed out then connected and served its
  // paths with no handle to stop it, its thread, which wasn't a daemon then, holding up its host's JVM (November 23
  // review, #12). stopAsync() on a STARTING service stops it as soon as startUp() returns: Guava skips run(), so the
  // agent never connects, and calls shutDown(), which releases what startUp() opened. A startUp() that fails
  // releases it itself, and one that never returns holds only its own thread, a daemon (executor()).
  internal fun startWithin(timeout: Duration) {
    try {
      startSync(timeout)
    } catch (e: TimeoutException) {
      stopAsync()
      throw IllegalStateException("The agent didn't start within $timeout; it stops as soon as its startup ends", e)
    }
  }

  override fun toString() =
    toStringElements {
      add("agentId", agentId)
      add("agentName", agentName)
      add("proxyHost", proxyHost)
      add("adminService", if (isAdminEnabled) servletService else "Disabled")
      add("metricsService", if (isMetricsEnabled) metricsService else "Disabled")
      add("metricsProxyPath", options.metricsProxyPath.ifEmpty { "None" })
    }

  companion object {
    private val logger = logger {}

    // Consecutive heartbeat failures tolerated before forcing a reconnect. On a half-open transport
    // every heartbeat fails; a small threshold keeps a transient blip from reconnecting while still
    // detecting a truly dead connection within a few heartbeat cycles (finding 2).
    private const val MAX_HEARTBEAT_FAILURES = 3

    // How long startAsyncAgent and EmbeddedAgentConfig.start wait for the agent to start, startSync()'s default.
    private val EMBEDDED_START_TIMEOUT = 30.seconds

    /**
     * JVM entry point for the standalone Agent process.
     *
     * Equivalent to calling [startSyncAgent] with `exitOnMissingConfig = true`, meaning the process
     * terminates with a non-zero exit code if no config file or URL is provided via `--config`/`-c` or
     * the `AGENT_CONFIG` environment variable. `prometheus-agent.jar` starts an agent as this does, through a
     * launcher that also ends the process with status 1 if the agent fails while it runs. This returns once the
     * agent runs, and leaves what follows its failure to the caller.
     *
     * @param args Raw command-line arguments forwarded to [AgentOptions] for parsing.
     */
    @JvmStatic
    fun main(args: Array<String>) {
      startSyncAgent(args, exitOnMissingConfig = true)
    }

    /**
     * Starts an Agent and returns once it is running.
     *
     * Logs the agent banner and version, parses [args] into an [AgentOptions], constructs an [Agent], and
     * calls `startSync()`, which waits up to 30 seconds for the Agent to start and throws if it doesn't. The
     * Agent then runs on its own service thread, which isn't a daemon thread, so a JVM whose `main()` calls
     * this keeps running until the Agent stops (e.g. a process signal, a fatal error, or [stop]).
     *
     * Use this from `main()`, as the standalone Agent does. For embedded usage inside another running JVM,
     * use [startAsyncAgent], which returns an [EmbeddedAgentInfo] handle for stopping it.
     *
     * @param args Raw command-line arguments forwarded to [AgentOptions] for parsing.
     * @param exitOnMissingConfig When `true`, the Agent behaves as the standalone CLI does: it requires a config
     *   file or URL, and logs the reason and exits the process when the config can't be loaded, a setting is invalid
     *   (from the config, the command line, or an environment variable; see [startAsyncAgent] for what that covers),
     *   or `-v`/`-u` is given. When `false`, as when embedding, it falls back to the built-in reference config when
     *   none is given, and throws [io.prometheus.common.ConfigLoadException] in those cases instead.
     * @throws io.prometheus.common.ConfigLoadException when `exitOnMissingConfig` is `false` and the config can't be
     *   loaded, a setting is invalid, or `-v`/`-u` is given.
     * @throws IllegalStateException if the Agent fails to start, with the startup failure as the cause.
     */
    @JvmStatic
    fun startSyncAgent(
      args: Array<String>,
      exitOnMissingConfig: Boolean,
    ) {
      startStandalone(args, exitOnMissingConfig) {}
    }

    // What startSyncAgent does, with [beforeStart] run on the agent once it's built: AgentLauncher has the agent end
    // the process if it fails (exitOnFailure), which one an app started mustn't.
    internal fun startStandalone(
      args: Array<String>,
      exitOnMissingConfig: Boolean,
      beforeStart: Agent.() -> Unit,
    ) {
      // Check for version and usage flags and exit before the banner is logged
      AgentOptions(args, exitOnMissingConfig, parseOnly = true)
      logger.apply {
        info { getBanner("banners/agent.txt", this) }
        info { getVersionDesc() }
      }
      newAgent(exitOnMissingConfig) { AgentOptions(args, exitOnMissingConfig) }.apply(beforeStart).startSync()
    }

    // Builds the Agent an entry point starts. A setting its options or the Agent itself rejects -- a wrong type, a
    // value out of range, a trust store it can't load, a duplicate pathConfigs or filters entry, a path with a
    // character the proxy refuses, a filter regex that doesn't compile -- throws a redacted ConfigLoadException when
    // embedded, and exits 1 otherwise, as a config that can't be loaded does (November #8). Only the build is covered:
    // a failure to start is an IllegalStateException.
    private fun newAgent(
      exitOnMissingConfig: Boolean,
      options: () -> AgentOptions,
    ): Agent = failOnInvalidConfig(embedded = !exitOnMissingConfig) { Agent(options = options()) }

    /**
     * Starts an Agent on a background thread and returns once it has started, suitable for embedding inside
     * another JVM application.
     *
     * Unlike [startSyncAgent], this does not block for the Agent's lifetime. It waits only for startup -- the
     * admin, metrics, and dashboard servers binding their ports -- and not for a proxy connection. The Agent's
     * lifecycle is then owned by the caller via the returned [EmbeddedAgentInfo], which exposes the agent's
     * `launchId`, `agentName`, and connection (`isConnected`, `proxyEndpoint`), and a `shutdown()` method for graceful
     * shutdown. Since 4.7.0 the Agent registers no JVM shutdown hook of its own: the host stops it, with `shutdown()`
     * or `close()`, once the work that needs it is done. Its thread is a daemon too, so it doesn't keep the JVM
     * running: a host that fails without stopping it still exits, and a `main()` that only starts it and returns
     * ends the JVM, and the Agent with it. Its admin and metrics servers, when their ports are on, run threads that
     * aren't daemons.
     *
     * @param configFilename Path or URL to the HOCON config file. Forwarded to the
     *   [AgentOptions] config-filename constructor so it follows the same resolution rules as the
     *   `--config` CLI flag.
     * @param exitOnMissingConfig Pass `false` when embedding: a config that can't be loaded or parsed, a setting that
     *   is invalid, or `-v`/`-u` then throws [io.prometheus.common.ConfigLoadException] for the host to catch. `true`
     *   gives the standalone CLI's behavior, which requires a config and exits the process on any of these, host and
     *   all.
     * @param logBanner When `true` (default), logs the Agent ASCII banner and version on startup. Pass `false`
     *   to suppress banner output when embedding inside an app that owns its own logging surface. Java callers can
     *   leave it out too: `@JvmOverloads` gives them the two-argument form, which a Kotlin default alone doesn't.
     * @return An [EmbeddedAgentInfo] handle for inspecting and shutting down the launched Agent.
     * @throws io.prometheus.common.ConfigLoadException when `exitOnMissingConfig` is `false` and the config can't be
     *   loaded or parsed, or a setting is invalid, whether it comes from the config or an environment variable: a
     *   value of the wrong type or out of range, an unresolved `${…}` substitution, a malformed proxy endpoint, a
     *   duplicate `pathConfigs` or `filters` entry, a path with a character the proxy refuses (whitespace, a control
     *   character, `?`, or `#`), a filter regex that doesn't compile, or an HTTPS trust store or TLS certificate file
     *   that is missing, unreadable, or malformed. Credentials in a config URL are redacted from its message and from
     *   every message in its cause chain.
     * @throws IllegalStateException if the Agent fails to start, for example because its admin, metrics, or dashboard
     *   port is already in use. The startup failure is the cause, and whatever the Agent had opened is released first.
     *   Also when the Agent doesn't start within 30 seconds, with a `java.util.concurrent.TimeoutException` as the
     *   cause: the Agent then stops as soon as its startup ends, releasing what it opened, and never connects. Also
     *   when the app has kotlinx-coroutines below 1.11.0 or the Prometheus Java client below 1.7.0, as Spring Boot 4.0
     *   and 4.1 set them, protobuf-java below 4.31.1, or, as Spring Boot 4.0.7 and earlier set it, a Netty below 4.2.16
     *   that the Agent's gRPC can't run on. It's thrown before the Agent is built, and its message names the Spring
     *   Boot property that sets each.
     */
    @Suppress("unused")
    @JvmStatic
    @JvmOverloads
    fun startAsyncAgent(
      configFilename: String,
      exitOnMissingConfig: Boolean,
      logBanner: Boolean = true,
    ): EmbeddedAgentInfo =
      startEmbedded(exitOnMissingConfig, logBanner) { AgentOptions(configFilename, exitOnMissingConfig) }

    /**
     * Starts an Agent from a config built in memory, on a background thread, and returns once it has started, as the
     * [startAsyncAgent] that takes a config file does. A host that holds the agent's settings itself, such as a token,
     * a trusted certificate (`agent.tls.trustCertCollectionPem`), or credentials in a scrape URL, passes them here
     * without writing a config file that would hold them on disk.
     *
     * [config] is the tree a config file holds, rooted at `agent`: build it with `ConfigFactory.parseString`,
     * `ConfigFactory.parseMap`, or `ConfigValueFactory.fromMap(...).toConfig()`. It falls back to
     * `ConfigFactory.load()`, with the agent's own defaults added whatever the calling thread's context class loader,
     * and is then resolved, as a config file is, so a `${?ENV_VAR}` substitution in it works.
     * The `AGENT_CONFIG` environment variable is not read, but the environment variables of single settings, such as
     * `AGENT_TOKEN` or `PROXY_HOSTNAME`, still take precedence over it, as they do over a config file, but for a blank
     * `PROXY_HOSTNAME` or `DASHBOARD_USERNAME`, which the agent reads as unset.
     *
     * The agent is always started embedded: a config it can't use throws [io.prometheus.common.ConfigLoadException],
     * and never exits the process.
     *
     * @param config The agent's configuration, rooted at `agent`.
     * @param logBanner When `true` (default), logs the Agent ASCII banner and version on startup. Pass `false`
     *   to suppress banner output when embedding inside an app that owns its own logging surface.
     * @return An [EmbeddedAgentInfo] handle for inspecting and shutting down the launched Agent.
     * @throws io.prometheus.common.ConfigLoadException when a setting is invalid, in the cases the [startAsyncAgent]
     *   that takes a config file lists.
     * @throws IllegalStateException if the Agent fails to start, for example because its admin, metrics, or dashboard
     *   port is already in use. The startup failure is the cause, and whatever the Agent had opened is released first.
     *   Also when the Agent doesn't start within 30 seconds, with a `java.util.concurrent.TimeoutException` as the
     *   cause: the Agent then stops as soon as its startup ends, releasing what it opened, and never connects. Also
     *   when the app has kotlinx-coroutines below 1.11.0 or the Prometheus Java client below 1.7.0, as Spring Boot 4.0
     *   and 4.1 set them, protobuf-java below 4.31.1, or, as Spring Boot 4.0.7 and earlier set it, a Netty below 4.2.16
     *   that the Agent's gRPC can't run on. It's thrown before the Agent is built, and its message names the Spring
     *   Boot property that sets each.
     */
    @Suppress("unused")
    @JvmStatic
    @JvmOverloads
    fun startAsyncAgent(
      config: Config,
      logBanner: Boolean = true,
    ): EmbeddedAgentInfo = startEmbedded(exitOnMissingConfig = false, logBanner) { AgentOptions(config) }

    // Internal for EmbeddedAgentConfig.start, whose options hold the paths served in-process, which no Config can.
    internal fun startEmbedded(
      exitOnMissingConfig: Boolean,
      logBanner: Boolean,
      options: () -> AgentOptions,
    ): EmbeddedAgentInfo {
      if (logBanner)
        logger.apply {
          info { getBanner("banners/agent.txt", this) }
          info { getVersionDesc() }
        }
      // An app's dependency management, Spring Boot's among them, can set a library below the version the agent runs
      // on, which would fail it only once it ran
      RuntimeLibraries.requireSupported()
      // Waits for the start, not startAsync(): a startup failure must reach the caller as an exception rather than
      // leave it holding a handle to a FAILED agent. A start that times out stops rather than run on with no handle.
      val agent = newAgent(exitOnMissingConfig, options).apply { isEmbedded = true }
      agent.startWithin(EMBEDDED_START_TIMEOUT)
      return EmbeddedAgentInfo(agent)
    }
  }
}

// Registers the JVM metric groups [metrics] turns on in the default registry, as the metrics port's service does while
// the port is on; SystemMetrics registers each group once per JVM.
private fun registerJvmMetricGroups(metrics: ConfigVals.Agent.Metrics) =
  with(metrics) {
    SystemMetrics.initialize(
      enableStandardExports = standardExportsEnabled,
      enableMemoryPoolsExports = memoryPoolsExportsEnabled,
      enableGarbageCollectorExports = garbageCollectorExportsEnabled,
      enableThreadExports = threadExportsEnabled,
      enableClassLoadingExports = classLoadingExportsEnabled,
      enableVersionInfoExports = versionInfoExportsEnabled,
      enableBufferPoolExports = bufferPoolExportsEnabled,
      enableCompilationExports = compilationExportsEnabled,
      enableNativeMemoryExports = nativeMemoryExportsEnabled,
    )
  }

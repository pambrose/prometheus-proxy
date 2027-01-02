package io.prometheus.proxy

import com.pambrose.common.util.runCatchingCancellable
import com.google.protobuf.Empty
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.github.oshai.kotlinlogging.Level
import io.grpc.Status
import io.grpc.StatusException
import io.prometheus.Proxy
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.AgentValues.truncate
import io.prometheus.common.DefaultObjects.EMPTY_INSTANCE
import io.prometheus.common.KeyedThrottle
import io.prometheus.common.KeyedThrottles
import io.prometheus.common.Messages.BLANK_PATH_MSG
import io.prometheus.common.MetricBuilders.rejectionCauseLabel
import io.prometheus.common.ScrapeResults.Companion.toScrapeResults
import io.prometheus.common.ScrapeTracing.Companion.SENT_TO_AGENT
import io.prometheus.common.ScrapeTracing.Companion.TAG_QUEUE_WAIT
import io.prometheus.common.shownEndpoint
import io.prometheus.common.shownSummary
import io.prometheus.common.warnThrottled
import io.prometheus.grpc.AgentInfo
import io.prometheus.grpc.ChunkData
import io.prometheus.grpc.DashboardRequest
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.ChunkedScrapeResponse
import io.prometheus.grpc.ChunkedScrapeResponse.ChunkOneOfCase
import io.prometheus.grpc.HeartBeatRequest
import io.prometheus.grpc.PathMapSizeRequest
import io.prometheus.grpc.PathNotice
import io.prometheus.grpc.PathRejectionCause.BINDING_MISMATCH
import io.prometheus.grpc.PathRejectionCause.INVALID_AGENT
import io.prometheus.grpc.PathRejectionCause.NOT_AUTHORIZED
import io.prometheus.grpc.ProxyServiceGrpcKt
import io.prometheus.grpc.RegisterAgentRequest
import io.prometheus.grpc.RegisterAgentResponse
import io.prometheus.grpc.RegisterPathRequest
import io.prometheus.grpc.RegisterPathResponse
import io.prometheus.grpc.ScrapeRequest
import io.prometheus.grpc.ScrapeResponse
import io.prometheus.proxy.ResultFields.boundedHeader
import io.prometheus.proxy.ResultFields.boundedResponse
import io.prometheus.grpc.SummaryData
import io.prometheus.grpc.UnregisterPathRequest
import io.prometheus.grpc.UnregisterPathResponse
import io.prometheus.grpc.agentInfo
import io.prometheus.grpc.heartBeatResponse
import io.prometheus.grpc.pathMapSizeResponse
import io.prometheus.grpc.registerAgentResponse
import io.prometheus.grpc.scrapeRequest
import io.prometheus.grpc.registerPathResponse
import io.prometheus.grpc.unregisterPathResponse
import io.prometheus.proxy.ProxyPathManager.PathMetadata
import io.prometheus.proxy.ProxyPathManager.PathRejection
import io.prometheus.proxy.relay.RelayStreams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.DurationUnit

/**
 * Server-side implementation of the `ProxyService` gRPC service.
 *
 * Handles all gRPC RPCs defined in `proxy_service.proto`: agent connection and registration,
 * path registration/unregistration, heartbeat processing, and bidirectional scrape request/response
 * streaming (including chunked transfers for large payloads). Validates agent identity on every
 * call that names an agent, and delegates state management to
 * [AgentContextManager], [ProxyPathManager], and [ScrapeRequestManager].
 *
 * @param proxy the parent [Proxy] instance
 * @see ProxyGrpcService
 * @see AgentContextManager
 * @see ScrapeRequestManager
 */
internal class ProxyServiceImpl(
  private val proxy: Proxy,
) : ProxyServiceGrpcKt.ProxyServiceCoroutineImplBase() {
  // How long a stream between the proxy and an agent goes without a message before a keepalive, zero for none (see
  // Proxy.streamKeepalive), and the longest the streams to an agent wait for something to send: forever when off.
  private val streamKeepalive = proxy.streamKeepalive
  private val keepaliveIdle = if (streamKeepalive.isPositive()) streamKeepalive else Duration.INFINITE
  private val relayStreams = RelayStreams(proxy, keepaliveIdle, ::readableAgentContext, ::callerIdentityName)

  // Which of the WARNs a caller can repeat at will may be logged now, a throttle for each kind (Warning); the rest go
  // to DEBUG (December 4 audit, #12; December 16 review, #9).
  private val warnings = KeyedThrottles(Warning::class)

  // The kinds of [warnings], each with what its key is. The metric each names counts every one.
  private enum class Warning {
    /** An agentId that isn't the connection's, by the connection's agentId; the binding-mismatch metric. */
    BINDING_MISMATCH,

    /** A call naming an agent the proxy doesn't know, by RPC and caller identity. */
    MISSING_CONTEXT,

    /** A call naming another identity's agent, by caller identity; the binding-mismatch metric. */
    IDENTITY_MISMATCH,

    /** A path the caller's identity may not register, by identity and the path as shown. */
    DENIED_PATH,

    /** Scrape data for a scrape sent to another agent, by the connection's agentId; the binding-mismatch metric. */
    FOREIGN_SCRAPE,

    /** A connect in the other transportFilterDisabled mode, by caller identity; the refusal metric. */
    MODE_MISMATCH,

    /** A registration on another agent's connection, by the connection's agentId; the refusal metric. */
    SHARED_CONNECTION,

    /** A registration with fields past their limits, by agentId. */
    CUT_FIELDS,

    // The rest are a chunked response stream's, by its connection's agentId, or its caller identity with the transport
    // filter off (ChunkedResponseReader.warningKey); the chunked-transfer metrics.

    /** A message with no part set. */
    EMPTY_CHUNK,

    /** A second header for a transfer under way. */
    SECOND_HEADER,

    /** Data for a transfer another stream opened. */
    FOREIGN_TRANSFER,

    /** A header past the transfers one stream may have. */
    TRANSFER_LIMIT,

    /** A chunk that fails its checks, as a result past maxZippedContentSizeMBytes does on every scrape. */
    CHUNK_VALIDATION,

    /** A summary that fails its checks. */
    SUMMARY_VALIDATION,

    /** A transfer the stream left unfinished. */
    ORPHANED_TRANSFER,
  }

  // Which agents' "Connected to" may be logged at INFO now, once a minute for each, so an agent calling registerAgent
  // in a loop on its connection logs it at DEBUG, while a fleet reconnecting at once, each agent with an agentId of its
  // own, logs every one: unlike a warning's, it has no cap on the agents that pass together.
  private val connectedLines = KeyedThrottle<String>(1.minutes, MAX_CONNECTED_AGENTS)

  override suspend fun connectAgent(request: Empty): Empty {
    requireMatchingMode(agentDisabled = false)

    // The answer's agent-id header gives the agent the ID of the connection's context, a new one when the agent the
    // connection was for has gone.
    ProxyServerInterceptor.CALL_CONNECTION_KEY.get()?.agentForConnect()
    proxy.metrics { connectCount.inc() }
    // The connection's context is already announced: ProxyServerInterceptor announces it on every authenticated call,
    // this one included, so a client can't stay unannounced by skipping this call (October #26).
    return EMPTY_INSTANCE
  }

  override suspend fun connectAgentWithTransportFilterDisabled(request: Empty): AgentInfo {
    requireMatchingMode(agentDisabled = true)

    // With no transport filter there is no connection-assigned agentId to bind later calls to, so bind them
    // to the auth identity this call presented instead (see callerMayActOn). Empty when auth is off.
    val agentContext = AgentContext(UNKNOWN_ADDRESS, callerIdentityName())
    // Every call creates a context, which lasts until its stream ends or it is evicted, so the contexts one identity
    // may hold are limited (November #17). A connect past the limit is refused rather than evicting another context:
    // after a proxy restart a whole fleet reconnects at once, and evicting would drop agents that just connected. The
    // agent retries a refused connect after its reconnect pause.
    val maxAgents = proxy.maxAgentsPerIdentity
    if (!proxy.agentContextManager.addAgentContextWithinLimit(agentContext, maxAgents)) {
      val msg =
        "The proxy already has $maxAgents agents connected with this agent's identity, its " +
          "proxy.internal.maxAgentsPerIdentity limit; retry once one disconnects"
      countRefusal(ProxyMetrics.REFUSAL_IDENTITY_LIMIT)
      throw StatusException(Status.RESOURCE_EXHAUSTED.withDescription(msg))
    }
    // Counted once the connect is accepted, as connectAgent counts it; a refused one counts as a refusal.
    proxy.metrics { connectCount.inc() }
    return agentInfo { agentId = agentContext.agentId }
  }

  // Refuses the connect of an agent whose transportFilterDisabled, [agentDisabled], isn't the proxy's. Its WARN is
  // throttled (Warning.MODE_MISMATCH): with auth off, any peer that can reach the port can make such a call in a loop,
  // and each logged an ERROR (December 16 review, #9).
  private fun requireMatchingMode(agentDisabled: Boolean) {
    val proxyDisabled = proxy.options.transportFilterDisabled
    if (agentDisabled == proxyDisabled)
      return
    val msg =
      "Agent ($agentDisabled) and Proxy ($proxyDisabled) do not have matching transportFilterDisabled config values"
    logger.warnThrottled(warnings[Warning.MODE_MISMATCH], callerIdentityName()) { msg }
    countRefusal(ProxyMetrics.REFUSAL_TRANSPORT_FILTER_MISMATCH)
    throw StatusException(Status.FAILED_PRECONDITION.withDescription(msg))
  }

  private fun countRefusal(reason: String) = proxy.metrics { agentConnectRefusalCount.labelValues(reason).inc() }

  private fun countBindingMismatch(rpcName: String) = proxy.metrics { bindingMismatchCount.labelValues(rpcName).inc() }

  /**
   * Rejects a request whose `agentId` is not the one the transport assigned to this connection.
   *
   * `request.agentId` is caller-supplied, and agentIds count up by one from the first the proxy gives
   * out, each echoed back in the `agent-id` response header — so without this check an authenticated
   * agent could enumerate its neighbors and pass a victim's agentId to act on the victim's
   * [AgentContext] while presenting its own valid token.
   *
   * Returns null (allow) when the connection agentId is unset, which happens when no transport
   * filter ran: `transportFilterDisabled` deployments, and tests that call this class with no gRPC
   * server. The in-process server runs the filter too. With no transport-assigned identity to compare
   * against, [callerMayActOn] binds the calls instead.
   */
  private fun connectionMismatchReason(
    requestAgentId: String,
    rpcName: String,
  ): String? {
    val connectionAgentId = ProxyServerInterceptor.CONNECTION_AGENT_ID_KEY.get()
    return if (connectionAgentId == null || connectionAgentId == requestAgentId) {
      null
    } else {
      val shown = shownAgentId(requestAgentId)
      logger.warnThrottled(warnings[Warning.BINDING_MISMATCH], connectionAgentId) {
        "Agent on connection $connectionAgentId sent agentId $shown to $rpcName(); rejecting"
      }
      countBindingMismatch(rpcName)
      "agentId $shown does not match the connection's agentId ($rpcName)"
    }
  }

  // The name of the auth identity this call presented; empty when per-agent auth is off.
  private fun callerIdentityName(): String = AgentAuthManager.AGENT_IDENTITY_KEY.get()?.name.orEmpty()

  // [agentId]'s context, when a call to [rpcName] may act on it, from one lookup; null when the proxy doesn't know the
  // agent, or it connected as another identity, which the callers answer alike, as an unknown agent
  // ([unknownAgentReason]), so a caller probing the agentIds, which count up, can't tell which are other identities'
  // agents; the WARNs and the binding mismatch count keep the difference (December 4 audit, #30).
  private fun boundContext(
    agentId: String,
    rpcName: String,
  ): AgentContext? {
    val agentContext = proxy.agentContextManager.getAgentContext(agentId)
    if (agentContext == null)
      warnMissingContext(rpcName, agentId)
    return agentContext?.takeIf { callerMayActOn(it, rpcName) }
  }

  // Logs a call to [rpcName] naming an agent the proxy doesn't know, [agentId]: an agent it evicted, or, with the
  // transport filter off, where the caller names its agent on every call, any agentId at all, so at WARN once a minute
  // for each RPC and identity (#12).
  private fun warnMissingContext(
    rpcName: String,
    agentId: String,
  ) {
    logger.warnThrottled(warnings[Warning.MISSING_CONTEXT], "$rpcName/${callerIdentityName()}") {
      "$rpcName() missing AgentContext agentId: ${shownAgentId(agentId)}"
    }
  }

  // What a call to [rpcName] naming [agentId] is told when the proxy doesn't know that agent, or won't say it does.
  private fun unknownAgentReason(
    agentId: String,
    rpcName: String,
  ) = "Invalid agentId: ${shownAgentId(agentId)} ($rpcName)"

  /**
   * Whether a call to [rpcName] may act on [agentContext], warning of and counting one that may not: that agent
   * connected as a different auth identity.
   *
   * With `transportFilterDisabled` there is no transport-assigned agentId, so [connectionMismatchReason]
   * can't bind calls to a connection. The auth identity presented at connect is the remaining signal:
   * [connectAgentWithTransportFilterDisabled] records it on the context, and every later call naming that
   * agent must present the same one. With the transport filter, the calls on one connection can still come from
   * several agents, through a reverse proxy that shares it, so each must present the identity of the first that named
   * the agent ([ConnectionHold]). True with per-agent auth off. Agents that share one identity, such as the legacy
   * `proxy.agentToken`, remain indistinguishable from each other in either mode.
   */
  private fun callerMayActOn(
    agentContext: AgentContext,
    rpcName: String,
  ): Boolean {
    if (isCallerBoundTo(agentContext))
      return true
    val callerIdentityName = AgentAuthManager.AGENT_IDENTITY_KEY.get()?.name
    logger.warnThrottled(warnings[Warning.IDENTITY_MISMATCH], callerIdentityName.orEmpty()) {
      "Identity '$callerIdentityName' sent $rpcName() for agentId ${agentContext.agentId}, " +
        "which connected as identity '${agentContext.authIdentityName.ifEmpty { agentContext.hold.identity }}'; " +
        "rejecting"
    }
    countBindingMismatch(rpcName)
    return false
  }

  // Whether this call may act on [agentContext], which is its connection's when it has one: the context has no bound
  // identity, or the call presented that one. The check callerMayActOn makes, without its warning.
  private fun isCallerBoundTo(agentContext: AgentContext): Boolean {
    if (ProxyServerInterceptor.CONNECTION_AGENT_ID_KEY.get() != null)
      return agentContext.hold.admits(callerIdentityName())
    val boundIdentityName = agentContext.authIdentityName
    return boundIdentityName.isEmpty() || callerIdentityName() == boundIdentityName
  }

  // Why the agent registering with [request] may not, or null when it may: another agent has the connection it came
  // on, which something in front of the proxy shares among agents. The two would read one queue of scrape requests, so
  // each would lose the scrapes the other took. Another connection's agentId, and one the proxy doesn't know, are left
  // to withCallerContext. The reason goes to the agent, which may be another team's, so only the log names the holder.
  private fun sharedConnectionReason(request: RegisterAgentRequest): String? {
    val agentId = request.agentId
    val holder =
      proxy.agentContextManager.getAgentContext(agentId)
        ?.takeIf { ProxyServerInterceptor.CONNECTION_AGENT_ID_KEY.get() == agentId }
    val launchId = truncate(request.launchId, proxy.maxAgentFieldLength)
    if (holder == null || holder.hold.register(callerIdentityName(), launchId))
      return null
    logger.warnThrottled(warnings[Warning.SHARED_CONNECTION], agentId) {
      "Refused agent ${shownValue(request.agentName)}: the connection it came on is agent " +
        "${shownValue(holder.agentName)}'s, so a reverse proxy or service mesh shares one among agents, which needs " +
        "proxy.transportFilterDisabled and each agent's agent.transportFilterDisabled set"
    }
    countRefusal(ProxyMetrics.REFUSAL_SHARED_CONNECTION)
    return SHARED_CONNECTION_REASON
  }

  override suspend fun registerAgent(request: RegisterAgentRequest): RegisterAgentResponse {
    var relayGranted = false
    val failureReason: String? =
      sharedConnectionReason(request)
        ?: withCallerContext(request.agentId, "registerAgent", refused = { it.reason }) { agentContext ->
          // The identity is the operator's name for a token, not an agent-supplied value.
          val registration = boundedRegistration(request, agentContext.agentId)
          agentContext.assignProperties(registration, callerIdentityName())
          // An agent registering again, on a connection that already serves paths, may name itself otherwise.
          proxy.pathManager.noteAgentChanged(agentContext.agentId)
          relayGranted = relayStreams.grantRelay(agentContext, registration)
          agentContext.markActivityTime(false)
          logger.warnThrottled(connectedLines, agentContext.agentId, Level.INFO) { "Connected to $agentContext" }
          proxy.activityLog?.record(
            ActivityKind.AGENT_CONNECTED,
            agentContext,
            detail = "From ${agentContext.remoteAddr}, host ${agentContext.hostName}",
          )
          // Identity is only populated here; AgentConnected fired at the connection's first authenticated call
          // (connectAgent, for the stock agent), before the agent had told us who it is.
          proxy.eventBus.emit(ProxyEvent.AgentRegistered(request.agentId))
          null
        }

    val isValid = failureReason == null
    return registerAgentResponse {
      valid = isValid
      agentId = request.agentId
      // writeResponsesToProxy and writeChunkedResponsesToProxy skip them.
      streamKeepaliveMillis = streamKeepalive.inWholeMilliseconds
      dashboardRelay = isValid && relayGranted
      if (!isValid) {
        // Smart-cast to non-null: isValid == false implies failureReason != null.
        reason = failureReason
      }
    }
  }

  /**
   * [request] with its agent name, host name, launch ID, and each proxy endpoint cut to
   * `proxy.internal.maxAgentFieldLength` characters, and its endpoint list to `maxAgentProxyEndpoints` entries;
   * 0 leaves either whole. A login in an endpoint is masked before that's cut. Logs one warning naming what was cut,
   * and how long it was, when anything was: at WARN once a minute for the agent, and at DEBUG otherwise, since an agent
   * can call registerAgent again and again.
   *
   * The proxy only shows these fields, but it repeats them for every path the agent serves: in logs, service
   * discovery, the dashboard, and `/debug`. Bounded only by gRPC's 4 MiB message limit, one agent's fields times
   * `maxPathsPerAgent` paths could exhaust the heap or the log volume (October #23). They are cut rather than
   * rejected, so an agent with an unusually long host name keeps serving its paths.
   */
  private fun boundedRegistration(
    request: RegisterAgentRequest,
    agentId: String,
  ): RegisterAgentRequest {
    val maxLength = proxy.maxAgentFieldLength
    val maxEndpoints = proxy.maxAgentProxyEndpoints
    // What was cut, for the warning: field names and sizes, never the values.
    val cut = mutableListOf<String>()

    fun isLong(value: String) = maxLength in 1..<value.length

    fun bounded(
      field: String,
      value: String,
    ): String =
      if (isLong(value)) {
        cut += "$field (${value.length} characters)"
        truncate(value, maxLength)
      } else {
        value
      }

    val endpoints =
      request.proxyEndpointsList.let { all ->
        if (maxEndpoints in 1..<all.size) {
          cut += "proxyEndpoints (${all.size} entries)"
          all.take(maxEndpoints)
        } else {
          all
        }
      }.map(::shownEndpoint)
    val longEndpoints = endpoints.count { isLong(it) }
    if (longEndpoints > 0)
      cut += "$longEndpoints proxy endpoints (up to ${endpoints.maxOf { it.length }} characters)"

    val bounded =
      request.toBuilder()
        .setAgentName(bounded("agentName", request.agentName))
        .setHostName(bounded("hostName", request.hostName))
        .setLaunchId(bounded("launchId", request.launchId))
        .clearProxyEndpoints()
        .addAllProxyEndpoints(endpoints.map { if (isLong(it)) truncate(it, maxLength) else it })
        .build()
    if (cut.isNotEmpty())
      logger.warnThrottled(warnings[Warning.CUT_FIELDS], agentId) {
        "Agent $agentId registered with ${cut.joinToString()}, over proxy.internal.maxAgentFieldLength ($maxLength) " +
          "or maxAgentProxyEndpoints ($maxEndpoints); keeping the start of each"
      }
    return bounded
  }

  override suspend fun registerPath(request: RegisterPathRequest): RegisterPathResponse {
    // The rejection is null iff the path was registered. The count is the agent's own, as pathMapSize answers, where
    // the proxy's told any agent how many paths every identity serves (December 4 audit, #30), and none for a call
    // that may not name its agent.
    val (rejection, count) =
      withCallerContext(request.agentId, "registerPath", refused = { it to 0 }) { agentContext ->
        // AGENT_IDENTITY_KEY is null when per-agent auth is disabled (no interceptor); an identity with no path
        // patterns authorizes everything, so legacy single-token behavior is unchanged.
        val identity = AgentAuthManager.AGENT_IDENTITY_KEY.get()
        // The path's form and size are checked first, so the identity's globs, and the denial's log line, only ever see
        // a path of bounded length (October #22).
        val result =
          proxy.pathManager.formRejection(request.path, request.labels, agentContext)
            ?: authorizationRejection(identity, request.path, agentContext)
            ?: proxy.pathManager.addPath(
              request.path,
              request.labels,
              agentContext,
              PathMetadata(
                targetUrl = request.targetUrl,
                pathSource = request.pathSource,
                // Only the same identity may take over a path a live agent already serves.
                identityName = identity?.name.orEmpty(),
                reclaim = request.reclaim,
              ),
            )
        agentContext.markActivityTime(false)
        result to proxy.pathManager.pathCountFor(agentContext.agentId)
      }

    return registerPathResponse {
      pathId = if (rejection == null) PATH_ID_GENERATOR.fetchAndIncrement() else -1
      valid = rejection == null
      if (rejection != null) {
        reason = rejection.reason
        rejectionCause = rejection.cause
        proxy.metrics { pathRejectionCount.labelValues(rejectionCauseLabel(rejection.cause)).inc() }
      }
      pathCount = count
    }
  }

  // [bound] of the context a call to [rpcName] naming [agentId] may act on, from one lookup, or [refused] of why it
  // may not: the call names another connection's agent (BINDING_MISMATCH), or an agent the proxy doesn't know or
  // another identity's, which are answered alike (INVALID_AGENT, see boundContext). Every call naming an agent is
  // resolved here, so no answer can tell the two apart.
  private inline fun <T> withCallerContext(
    agentId: String,
    rpcName: String,
    refused: (PathRejection) -> T,
    bound: (AgentContext) -> T,
  ): T {
    val connectionMismatch = connectionMismatchReason(agentId, rpcName)
    if (connectionMismatch != null)
      return refused(PathRejection(connectionMismatch, BINDING_MISMATCH))
    val agentContext =
      boundContext(agentId, rpcName)
        ?: return refused(PathRejection(unknownAgentReason(agentId, rpcName), INVALID_AGENT))
    return bound(agentContext)
  }

  // Why [identity] may not register [path], or null when it may, or when per-agent auth is off (no identity). The log
  // line and the reason show the path as ProxyPathManager's rejections do, cut to its first characters, and like them
  // it goes in the activity feed the first time [agentContext] is told it (noteRejection); the WARN is logged every
  // time.
  private fun authorizationRejection(
    identity: AgentIdentity?,
    path: String,
    agentContext: AgentContext,
  ): PathRejection? {
    if (identity == null || identity.isAuthorized(path))
      return null
    val shown = ProxyPathManager.shownPath(path.removePrefix("/"))
    logger.warnThrottled(warnings[Warning.DENIED_PATH], "${identity.name}/$shown") {
      "Agent identity '${identity.name}' denied registration of path /$shown"
    }
    val reason = "Agent identity '${identity.name}' is not authorized to register path /$shown"
    proxy.pathManager.noteRejection(agentContext, shown, reason, NOT_AUTHORIZED)
    return PathRejection(reason, NOT_AUTHORIZED)
  }

  // A blank path is refused, as registerPath refuses one: removePath requires a path, so a blank one threw, and the
  // caller got Status.UNKNOWN. The activity-time bump is unrelated to the response receiver, so .also (not .apply) --
  // finding 36.
  override suspend fun unregisterPath(request: UnregisterPathRequest): UnregisterPathResponse =
    withCallerContext(request.agentId, "unregisterPath", refused = { refusedUnregister(it.reason) }) { agentContext ->
      if (request.path.isBlank())
        refusedUnregister(BLANK_PATH_MSG)
      else
        proxy.pathManager.removePath(request.path, request.agentId).also { agentContext.markActivityTime(false) }
    }

  private fun refusedUnregister(why: String) =
    unregisterPathResponse {
      valid = false
      reason = why
    }

  // How many paths the calling agent serves, as registerPath answers, never the proxy's count (December 4 audit, #30),
  // and none for a call that may not name its agent, or one naming an agent the proxy doesn't know.
  override suspend fun pathMapSize(request: PathMapSizeRequest) =
    pathMapSizeResponse {
      pathCount =
        withCallerContext(request.agentId, "pathMapSize", refused = { 0 }) {
          proxy.pathManager.pathCountFor(it.agentId)
        }
    }

  // Bound like every other agent RPC: a spoofed heartbeat would otherwise keep another agent's context from ever being
  // evicted. Only an accepted heartbeat is counted: a refused one, usually from an agent the proxy evicted, is in the
  // eviction or binding mismatch counts.
  override suspend fun sendHeartBeat(request: HeartBeatRequest) =
    withCallerContext(request.agentId, "sendHeartBeat", refused = { refusedHeartBeat(it.reason) }) { agentContext ->
      agentContext.markActivityTime(false)
      proxy.metrics { heartbeatCount.inc() }
      heartBeatResponse { valid = true }
    }

  private fun refusedHeartBeat(why: String) =
    heartBeatResponse {
      valid = false
      reason = why
    }

  // The HTTP handler stops tracking a request when Prometheus times out or disconnects, but the request stays
  // queued. Delivering it would have the agent scrape for nobody and grow a slow agent's backlog.
  private fun isStillAwaited(wrapper: ScrapeRequestWrapper): Boolean =
    proxy.scrapeRequestManager.containsScrapeRequest(wrapper.scrapeId).also { awaited ->
      if (!awaited)
        logger.debug { "Skipping scrapeId ${wrapper.scrapeId}: no longer awaited" }
    }

  override fun readRequestsFromProxy(request: AgentInfo): Flow<ScrapeRequest> =
    flow {
      // Looked up, and checked, before the try/finally, so a call that is refused never reaches the cleanup, and the
      // context the cleanup removes is the one checked and streamed.
      val agentContext = readableAgentContext(request.agentId, "readRequestsFromProxy")
      // With the transport filter on, the connection's end removes the agent. A reverse proxy can keep the connection
      // open, though, so the stream's end tells the connection's next connect that this agent has left it.
      val stream = currentCoroutineContext().job
      if (!proxy.options.transportFilterDisabled)
        agentContext.hold.streamOpened(stream)
      try {
        emitScrapeRequests(agentContext)
      } finally {
        // When transportFilterDisabled is true, there is no ProxyServerTransportFilter to
        // detect agent disconnect and clean up. Handle cleanup here on stream termination.
        if (proxy.options.transportFilterDisabled)
          proxy.removeAgentContextIfCurrent(agentContext, RemovalReason.STREAM_TERMINATED)
        else
          agentContext.hold.streamEnded(stream)
      }
    }

  // Sends the agent the notices about paths other agents hold (see PathNotice), until the proxy stops or the context is
  // invalidated; see PathWaiters. Unlike readRequestsFromProxy, its end removes nothing, even with
  // the transport filter disabled: the scrape request stream, which every agent reads, does that. Notices are rare, so
  // it sends a notice with no path, which the agent ignores, after keepaliveIdle with nothing else (see
  // Proxy.streamKeepalive). Every agent that reads the stream ignores one, so no flag is needed.
  override fun readPathNoticesFromProxy(request: AgentInfo): Flow<PathNotice> =
    flow {
      val agentContext = readableAgentContext(request.agentId, "readPathNoticesFromProxy")
      // Which ends one the agent has left, that a reverse proxy still holds open: it would take some of the notices
      if (!proxy.options.transportFilterDisabled)
        agentContext.hold.noticesOpened(currentCoroutineContext().job)
      while (proxy.isStartingOrRunning) {
        val notices = agentContext.awaitPathNotices(keepaliveIdle) ?: break
        if (notices.isEmpty()) emit(KEEPALIVE_NOTICE) else notices.forEach { emit(it) }
      }
    }

  // The relay streams of the proxy's screens page: see RelayStreams.
  override fun readDashboardRequestsFromProxy(request: AgentInfo): Flow<DashboardRequest> =
    flow {
      relayStreams.readRequests(readableAgentContext(request.agentId, "readDashboardRequestsFromProxy")) { emit(it) }
    }

  override suspend fun writeDashboardUpdatesToProxy(requests: Flow<DashboardUpdate>): Empty {
    relayStreams.writeUpdates(requests)
    return EMPTY_INSTANCE
  }

  /**
   * The context whose scrape requests or path notices this connection may read: [agentId]'s, from one lookup.
   *
   * Throws PERMISSION_DENIED when the transport belongs to another agentId, and NOT_FOUND when there is no context, or
   * the caller's auth identity isn't the one the context is bound to, which is answered alike (see [boundContext]). The
   * identity was checked on one lookup and the stream read from a second, so a caller that named an agentId about to be
   * assigned passed the check while it was free, and then streamed the context another identity connected with under
   * it, or, when the second lookup also found nothing, removed that context as its stream ended (November #14).
   */
  private fun readableAgentContext(
    agentId: String,
    rpcName: String,
  ): AgentContext = withCallerContext(agentId, rpcName, refused = { throw StatusException(statusOf(it)) }) { it }

  // The status a stream is refused with for [rejection]: PERMISSION_DENIED for another connection's agent, and
  // NOT_FOUND for an agent the proxy doesn't know or won't say it does.
  private fun statusOf(rejection: PathRejection): Status =
    (if (rejection.cause == BINDING_MISMATCH) Status.PERMISSION_DENIED else Status.NOT_FOUND)
      .withDescription(rejection.reason)

  // Delivers [agentContext]'s queued scrape requests until the proxy stops or the context is invalidated, skipping
  // the ones no longer awaited. Starting counts: see Proxy.isStartingOrRunning. An agent that takes them gets a
  // keepalive after keepaliveIdle with no request (see Proxy.streamKeepalive), and never one that doesn't, whatever
  // the wait returns.
  private suspend fun FlowCollector<ScrapeRequest>.emitScrapeRequests(agentContext: AgentContext) {
    val idle = if (agentContext.acceptsStreamKeepalives) keepaliveIdle else Duration.INFINITE
    while (proxy.isStartingOrRunning && agentContext.isValid()) {
      val wrapper = agentContext.readScrapeRequest(idle)
      when {
        wrapper == null -> if (idle.isFinite() && agentContext.isValid()) emit(KEEPALIVE_REQUEST)
        isStillAwaited(wrapper) -> sendScrapeRequest(wrapper) { emit(it) }
      }
    }
  }

  // Sends the agent [wrapper]'s request with [send].
  private suspend fun sendScrapeRequest(
    wrapper: ScrapeRequestWrapper,
    send: suspend (ScrapeRequest) -> Unit,
  ) {
    val queueWait = wrapper.ageDuration()
    // A dashboard's scrape-now is left out, as it is from the latency histogram.
    if (!wrapper.scrapeRequest.dashboardScrape)
      proxy.metrics { scrapeQueueWait.observe(queueWait.toDouble(DurationUnit.SECONDS)) }
    // On the forward span, so the time the request waited in the proxy's queue for the agent shows, and reads as a
    // number. Before the send: it suspends while gRPC's flow control holds an agent that stopped reading, and a scrape
    // that times out meanwhile finishes the span, which drops what is written to it afterwards.
    wrapper.traceSpan?.tag(TAG_QUEUE_WAIT, queueWait.inWholeMilliseconds.toString())
    try {
      send(wrapper.scrapeRequest)
      // Only while the scrape still awaits the result: one that stopped awaiting it finished its span, or is about to.
      wrapper.traceSpan
        ?.takeIf { proxy.scrapeRequestManager.containsScrapeRequest(wrapper.scrapeId) }
        ?.annotate(SENT_TO_AGENT)
    } catch (e: CancellationException) {
      // Cancelled after polling the wrapper out of the queue but before delivering it: fail the
      // wrapper so the waiting HTTP handler gets a prompt error instead of blocking the full
      // scrape-timeout window (finding 14).
      proxy.scrapeRequestManager.failScrapeRequest(
        wrapper.scrapeId,
        "readRequestsFromProxy cancelled",
        ProxyFailure.AGENT_DISCONNECTED,
      )
      throw e
    }
  }

  /**
   * Returns whether this connection may act on [scrapeId]'s result, whose scrape was sent to [owner].
   *
   * Scrape IDs come from one process-wide counter, so without this check any authenticated agent could
   * answer, fail, or disrupt the chunked transfer of a scrape that was sent to a different agent. Compares the
   * connection's transport-assigned agentId when there is one, and then the owner's bound auth identity
   * (see [callerMayActOn]).
   *
   * [owner] must come from the object the caller then acts on: the tracked wrapper it completes, or the chunked
   * transfer it extends. Checking on a separate lookup first let a scrapeId that was untracked at the check, and
   * tracked for another agent before the act, take this connection's data (October #21).
   */
  private fun isScrapeOwnedByConnection(
    connectionAgentId: String?,
    owner: AgentContext,
    scrapeId: Long,
    rpcName: String,
  ): Boolean =
    if (connectionAgentId == null || connectionAgentId == owner.agentId) {
      callerMayActOn(owner, rpcName)
    } else {
      logger.warnThrottled(warnings[Warning.FOREIGN_SCRAPE], connectionAgentId) {
        "Agent on connection $connectionAgentId sent $rpcName() data for scrapeId $scrapeId, " +
          "which was sent to agent ${owner.agentId}; ignoring"
      }
      countBindingMismatch(rpcName)
      false
    }

  // The owner check ScrapeRequestManager applies to the wrapper it completes or fails for this connection.
  private fun ownedByConnection(
    connectionAgentId: String?,
    rpcName: String,
  ): (ScrapeRequestWrapper) -> Boolean =
    { wrapper -> isScrapeOwnedByConnection(connectionAgentId, wrapper.agentContext, wrapper.scrapeId, rpcName) }

  /**
   * The agent sending one response stream, which each message the stream delivers marks active.
   *
   * Every message counts, whether or not the scrape it answers is still tracked: a result that arrives after
   * Prometheus's timeout, or a chunk of one, still proves the agent is alive. ScrapeRequestManager marks only a result
   * for a tracked scrape, and the agent heartbeats only once it has sent nothing for `heartbeatMaxInactivitySecs`,
   * so an agent on a link too slow for the scrape timeout, always sending and never in time, was evicted every
   * `maxAgentInactivitySecs` while its data kept arriving. A late result isn't a completed request, so the mark
   * leaves the agent's last request time alone.
   *
   * With the transport filter, the connection names the agent. Without it, a result or a chunked header names one.
   * Either is marked only when the call presents the identity that agent connected as, the check [sendHeartBeat]
   * makes, so one identity can't keep another's agents connected. A chunk or a summary names no agent, so it marks
   * the one the stream's last accepted message named. Confined to one coroutine, as [ChunkedResponseReader] is.
   */
  private inner class StreamSender(
    private val connectionAgentId: String?,
  ) {
    // The agent the stream's last accepted naming message named; null until one is accepted.
    private var lastNamed: AgentContext? = null

    // Marks the agent that sent a message naming [namedAgentId], or naming none when it's null. Marks nothing for an
    // agent whose context is gone, or one the call may not act on. The identity is checked quietly: for a tracked
    // scrape the owner check logs the mismatch already, and once is enough.
    fun markActive(namedAgentId: String?) {
      val agentId = connectionAgentId ?: namedAgentId
      val sender =
        if (agentId == null)
          lastNamed
        else
          proxy.agentContextManager.getAgentContext(agentId)?.takeIf { isCallerBoundTo(it) }?.also { lastNamed = it }
      sender?.markActivityTime(false)
    }
  }

  @Suppress("TooGenericExceptionCaught")
  override suspend fun writeResponsesToProxy(requests: Flow<ScrapeResponse>): Empty {
    val connectionAgentId = ProxyServerInterceptor.CONNECTION_AGENT_ID_KEY.get()
    val isOwner = ownedByConnection(connectionAgentId, "writeResponsesToProxy")
    val sender = StreamSender(connectionAgentId)
    runCatchingCancellable {
      requests.collect { response ->
        // The agent keeping the stream open, for a reverse proxy in front of this one, and nothing else.
        if (response.keepalive)
          return@collect
        // Whatever becomes of the result: one whose scrape is no longer tracked still proves the agent is alive.
        sender.markActive(response.agentId)
        try {
          val results = boundedResponse(response).toScrapeResults()
          if (!proxy.scrapeRequestManager.assignScrapeResults(results, isOwner))
            proxy.metrics { lateScrapeResultCount.inc() }
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          logger.error(e) { "Error processing scrape response for scrapeId: ${response.scrapeId}" }
          // Fail the in-flight request immediately so the waiting HTTP handler returns a 502 now
          // instead of blocking until scrapeRequestTimeoutSecs and reporting a misleading timeout.
          // Mirrors the failScrapeRequest() handling in writeChunkedResponsesToProxy().
          proxy.scrapeRequestManager.failScrapeRequest(
            response.scrapeId,
            "Error processing scrape response: ${e.shownSummary}",
            ProxyFailure.INVALID_RESPONSE,
            isOwner,
          )
        }
      }
    }.onFailure { logResponseStreamFailure("writeResponsesToProxy", it) }
    return EMPTY_INSTANCE
  }

  // A chunked transfer its scrape ended before; see Proxy.releaseRemovedAgent for why each counts once.
  private fun countAbandonedTransfer() = proxy.metrics { chunkedTransfersAbandoned.inc() }

  // Logs why a response stream failed, unless the proxy is stopping or the stream was just cancelled. A starting proxy
  // logs it too: see Proxy.isStartingOrRunning.
  private fun logResponseStreamFailure(
    rpcName: String,
    throwable: Throwable,
  ) {
    if (!proxy.isStartingOrRunning)
      return
    val status = Status.fromThrowable(throwable)
    if (status.code != Status.Code.CANCELLED && status.cause !is CancellationException)
      logger.error(throwable) { "Error in $rpcName(): $status" }
  }

  override suspend fun writeChunkedResponsesToProxy(requests: Flow<ChunkedScrapeResponse>): Empty {
    val reader = ChunkedResponseReader(ProxyServerInterceptor.CONNECTION_AGENT_ID_KEY.get())
    try {
      runCatchingCancellable { requests.collect { reader.read(it) } }
        .onFailure { logResponseStreamFailure("writeChunkedResponsesToProxy", it) }
    } finally {
      // In a finally because runCatchingCancellable rethrows CancellationException, and grpc-kotlin cancels the RPC
      // when the agent disconnects mid-transfer: the most common way a stream ends. The sweep doesn't suspend, so it
      // is safe to run while cancelled.
      reader.abandonUnfinished()
    }
    return EMPTY_INSTANCE
  }

  // One writeChunkedResponsesToProxy stream: reassembles each chunked scrape result from its header, chunks, and
  // summary, and fails the transfers the stream leaves unfinished.
  private inner class ChunkedResponseReader(
    private val connectionAgentId: String?,
  ) {
    // The scrapeIds of the transfers this stream opened and hasn't finished. Only their IDs, so a transfer's chunks go
    // as its scrape's handler removes it, not when the stream ends. A plain (non-thread-safe) set, which is safe ONLY
    // because grpc-kotlin confines a client-streaming RPC's collect{} and the cleanup in its finally to a single
    // coroutine -- there is no launch/async/flowOn here that would fan the body across threads. The genuinely shared
    // chunkedContextMap is a ConcurrentHashMap. If this RPC is ever refactored to process chunks concurrently, switch
    // this to a thread-safe/synchronized set.
    private val transfers = mutableSetOf<Long>()
    private val contextManager get() = proxy.agentContextManager
    private val isOwner = ownedByConnection(connectionAgentId, RPC_NAME)
    private val sender = StreamSender(connectionAgentId)

    // What the stream's warnings are throttled by: its connection's agentId, or its caller's identity with the
    // transport filter off, read as the stream opens, so every stream of one connection or identity shares it.
    private val warningKey = connectionAgentId ?: callerIdentityName()

    // The most transfers this stream may have under way: the cap on one agent's queue of scrape requests. The stock
    // agent sends each transfer whole before the next, so it has one at a time (November #13).
    private val maxTransfers = ScrapeDispatch.maxAgentBacklog(proxy)

    // The scrapeId of the last chunk that found no transfer, so a late transfer's chunks log that once, not each time.
    private var lastMissingChunkScrapeId: Long? = null

    // The scrapeId of the last message for a transfer another stream opened, so its chunks are logged once, not each
    // time. A stream alternating two such transfers changes it with every message, so the line is throttled too.
    private var lastForeignScrapeId: Long? = null

    fun read(response: ChunkedScrapeResponse) {
      // The agent keeping the stream open, as on writeResponsesToProxy: none of the three parts, and no warning.
      if (response.keepalive)
        return
      // Whatever becomes of the message: a transfer whose scrape is no longer tracked still proves the agent is alive,
      // and on a slow link one transfer can take longer than maxAgentInactivitySecs. Only a header names the agent.
      sender.markActive(if (response.hasHeader()) response.header.headerAgentId else null)
      when (response.chunkOneOfCase) {
        ChunkOneOfCase.HEADER -> {
          readHeader(response)
        }

        ChunkOneOfCase.CHUNK -> {
          readChunk(response.chunk)
        }

        ChunkOneOfCase.SUMMARY -> {
          readSummary(response.summary)
        }

        ChunkOneOfCase.CHUNKONEOF_NOT_SET, null -> {
          logger.warnThrottled(warnings[Warning.EMPTY_CHUNK], warningKey) {
            "Received chunked response with no field set, skipping"
          }
        }
      }
    }

    // Whether this stream may extend or finish [context], the transfer for [scrapeId]: it opened the transfer, which
    // its header could only once the connection's owner check passed. A connection can carry more than one stream, as
    // can an identity with the transport filter disabled, and a second stream passed that check, so it could extend a
    // transfer the first had opened, and the two updated its checksum, counts, and buffer at once (November 26 #1).
    // Data for a transfer this stream didn't open is refused: another agent's is logged and counted by the owner
    // check, checked on the owner the transfer recorded, and another stream's of this connection is warned of here.
    private fun owns(
      context: ChunkedContext,
      scrapeId: Long,
    ): Boolean {
      if (context.stream === this)
        return true
      if (!isScrapeOwnedByConnection(connectionAgentId, context.owner, scrapeId, RPC_NAME))
        return false
      if (scrapeId != lastForeignScrapeId) {
        lastForeignScrapeId = scrapeId
        logger.warnThrottled(warnings[Warning.FOREIGN_TRANSFER], warningKey) {
          "Agent sent $RPC_NAME() data for scrapeId $scrapeId, whose transfer another stream opened; ignoring"
        }
      }
      return false
    }

    // The scrape is looked up once: that wrapper is both what the owner check reads and the owner the transfer records,
    // so a scrapeId that isn't tracked yet can't pass the check and then be opened for the agent that tracks it next.
    // A header for a scrape no longer tracked, usually one that hit Prometheus's timeout, is logged at DEBUG: its
    // handler has already recorded the outcome (November #3).
    private fun readHeader(response: ChunkedScrapeResponse) {
      val scrapeId = response.header.headerScrapeId
      val wrapper = proxy.scrapeRequestManager.getScrapeRequest(scrapeId)
      if (wrapper == null) {
        logger.debug { "Received chunked header for unknown scrapeId: $scrapeId" }
        proxy.metrics { lateScrapeResultCount.inc() }
        return
      }
      if (!isOwner(wrapper))
        return
      if (!hasRoomForTransfer()) {
        logger.warnThrottled(warnings[Warning.TRANSFER_LIMIT], warningKey) {
          "Agent stream has $maxTransfers chunked transfers under way, the most one stream may have " +
            "(twice proxy.internal.scrapeRequestBacklogUnhealthySize); refusing the header for scrapeId: $scrapeId"
        }
        proxy.scrapeRequestManager.failScrapeRequest(
          scrapeId,
          "Too many chunked transfers under way on one stream",
          ProxyFailure.INVALID_RESPONSE,
          isOwner,
        )
        return
      }
      logger.debug { "Reading header for scrapeId: $scrapeId" }
      val maxZippedSize = proxy.proxyConfigVals.internal.maxZippedContentSizeMBytes * 1024L * 1024L
      val context = ChunkedContext(boundedHeader(response), maxZippedSize, wrapper.agentContext, stream = this)
      when (contextManager.openTransfer(proxy.scrapeRequestManager, scrapeId, context)) {
        TransferOpening.OPENED -> {
          transfers += scrapeId
        }

        TransferOpening.ALREADY_OPEN -> {
          logger.warnThrottled(warnings[Warning.SECOND_HEADER], warningKey) {
            "Received a second chunked header for scrapeId: $scrapeId, keeping the transfer under way"
          }
        }

        TransferOpening.DROPPED -> {
          logger.debug { "Dropped the chunked header for scrapeId: $scrapeId, whose scrape ended as it arrived" }
          countAbandonedTransfer()
        }

        TransferOpening.REMOVED_BY_HANDLER -> {}
      }
    }

    // Whether this stream may open one more transfer: fewer than maxTransfers are under way, once the IDs whose
    // transfer has already gone, removed by its scrape's handler or by removeAgentContext, are let go.
    private fun hasRoomForTransfer(): Boolean {
      if (transfers.size >= maxTransfers)
        transfers.retainAll { ownTransfer(it) != null }
      return transfers.size < maxTransfers
    }

    // The transfer this stream opened for [scrapeId], or null once it's gone.
    private fun ownTransfer(scrapeId: Long): ChunkedContext? =
      contextManager.getChunkedContext(scrapeId)?.takeIf { it.stream === this }

    // Whether [scrapeId]'s scrape is still tracked and [bytes], a chunk of its result, fit the in-flight result
    // budgets (keepChunk); if not, [context], its transfer, is dropped.
    private fun isKept(
      scrapeId: Long,
      context: ChunkedContext,
      bytes: Int,
    ): Boolean {
      val keeping = contextManager.keepChunk(proxy.scrapeRequestManager, scrapeId, context, bytes)
      if (keeping == ChunkKeeping.KEPT)
        return true
      transfers -= scrapeId
      if (keeping == ChunkKeeping.SCRAPE_ENDED) {
        logger.debug { "Dropped the chunked transfer for scrapeId: $scrapeId, whose scrape has ended" }
        countAbandonedTransfer()
      }
      return false
    }

    // with(...) rather than apply { }: this block consumes the chunk, it doesn't configure it (finding 36).
    private fun readChunk(chunk: ChunkData) {
      with(chunk) {
        logger.debug { "Reading chunk $chunkCount for scrapeId: $chunkScrapeId" }
        val context = contextManager.getChunkedContext(chunkScrapeId)
        if (context == null) {
          // Gone with its scrape, or never opened. Logged at DEBUG, and for the first such chunk of a transfer only:
          // a late result of 5 MB at 32 KB a chunk logged 160 WARNs (November #3).
          transfers -= chunkScrapeId
          if (chunkScrapeId != lastMissingChunkScrapeId) {
            lastMissingChunkScrapeId = chunkScrapeId
            logger.debug { "Missing chunked context for chunk with scrapeId: $chunkScrapeId, skipping" }
          }
          return
        }
        if (!owns(context, chunkScrapeId))
          return
        if (!isKept(chunkScrapeId, context, chunkBytes.size())) {
          // The rest of this transfer's chunks will find no transfer; that needn't be logged too.
          lastMissingChunkScrapeId = chunkScrapeId
          return
        }
        try {
          context.applyChunk(chunkBytes.toByteArray(), chunkByteCount, chunkCount, chunkChecksum)
        } catch (e: ChunkValidationException) {
          // No stack trace: the message, the proxy's own text of numbers, says what failed.
          logger.warnThrottled(warnings[Warning.CHUNK_VALIDATION], warningKey) {
            "Chunk validation failed for scrapeId: $chunkScrapeId, discarding context: ${e.message}"
          }
          contextManager.removeChunkedContext(chunkScrapeId, context)
          transfers -= chunkScrapeId
          proxy.scrapeRequestManager.failScrapeRequest(
            chunkScrapeId,
            "Chunk validation failed: ${e.message}",
            ProxyFailure.INVALID_RESPONSE,
          )
          proxy.metrics { chunkValidationFailures.labelValues(ProxyMetrics.STAGE_CHUNK).inc() }
        }
      }
    }

    // with(...) rather than apply { }: this block consumes the summary (finding 36).
    private fun readSummary(summary: SummaryData) {
      with(summary) {
        val context = contextManager.getChunkedContext(summaryScrapeId)
        if (context != null && !owns(context, summaryScrapeId))
          return
        transfers -= summaryScrapeId
        // Removes only the transfer just checked, which a concurrent removeAgentContext may already have reclaimed. A
        // summary for a transfer that went with its scrape is routine, so it's logged at DEBUG (November #3).
        if (context == null || !contextManager.removeChunkedContext(summaryScrapeId, context)) {
          logger.debug { "Missing chunked context for summary with scrapeId: $summaryScrapeId, skipping" }
          return
        }
        // Nobody awaits a scrape no longer tracked, so its transfer, now removed, isn't checked or assigned
        // (November #13).
        if (!proxy.scrapeRequestManager.containsScrapeRequest(summaryScrapeId)) {
          logger.debug { "Dropped the chunked transfer for scrapeId: $summaryScrapeId, whose scrape has ended" }
          countAbandonedTransfer()
          return
        }
        logger.debug {
          val ccnt = context.totalChunkCount
          val bcnt = context.totalByteCount
          "Reading summary chunkCount: $ccnt byteCount: $bcnt for scrapeId: $summaryScrapeId"
        }
        try {
          val scrapeResults = context.applySummary(summaryChunkCount, summaryByteCount, summaryChecksum)
          // The scrape can end between the check above and here; its transfer, already removed, was then abandoned.
          if (!proxy.scrapeRequestManager.assignScrapeResults(scrapeResults, isOwner))
            countAbandonedTransfer()
        } catch (e: ChunkValidationException) {
          logger.warnThrottled(warnings[Warning.SUMMARY_VALIDATION], warningKey) {
            "Summary validation failed for scrapeId: $summaryScrapeId: ${e.message}"
          }
          proxy.scrapeRequestManager.failScrapeRequest(
            summaryScrapeId,
            "Summary validation failed: ${e.message}",
            ProxyFailure.INVALID_RESPONSE,
          )
          proxy.metrics { chunkValidationFailures.labelValues(ProxyMetrics.STAGE_SUMMARY).inc() }
        }
      }
    }

    // Cleans up the chunked contexts the stream left without a summary (e.g., due to stream cancellation or agent
    // disconnect mid-transfer). Runs in writeChunkedResponsesToProxy's finally, so it must not suspend. It removes only
    // the transfers this stream opened, each if it's still the one for its scrapeId, so it never removes another
    // stream's or another agent's.
    //
    // This sweep can race Proxy.removeAgentContext() (from the transport-terminated or cleanup-service
    // thread), Proxy.removeAgentContextIfCurrent() (as a scrape-request stream ends, with the transport
    // filter disabled), and the scrape's HTTP handler, which removes the transfer as it returns, for the same
    // scrapeId. Double-handling is prevented by two invariants that future edits must preserve:
    // (a) contextManager.removeChunkedContext() is a ConcurrentHashMap.remove(), so only one caller removes
    // the context and the block below (warn + failScrapeRequest + metric) runs at most once,
    // and either removal, which counts the transfers it reclaims in the same metric, never counts one
    // this sweep removed; and (b) failScrapeRequest() -> ScrapeRequestWrapper.complete() is idempotent
    // via an AtomicBoolean compareAndSet, so even a double-fail has no observable effect.
    fun abandonUnfinished() {
      transfers.forEach { scrapeId ->
        val context = ownTransfer(scrapeId)
        if (context != null && contextManager.removeChunkedContext(scrapeId, context)) {
          logger.warnThrottled(warnings[Warning.ORPHANED_TRANSFER], warningKey) {
            "Cleaned up orphaned ChunkedContext for scrapeId: $scrapeId"
          }
          proxy.scrapeRequestManager.failScrapeRequest(
            scrapeId,
            "Chunked transfer abandoned: stream terminated before summary received",
            ProxyFailure.AGENT_DISCONNECTED,
          )
          countAbandonedTransfer()
        }
      }
    }
  }

  companion object {
    private val logger = logger {}
    private val PATH_ID_GENERATOR = AtomicLong(0L)
    private const val RPC_NAME = "writeChunkedResponsesToProxy"

    // How many agents connectedLines remembers; one it has forgotten logs "Connected to" at INFO again.
    private const val MAX_CONNECTED_AGENTS = 1_000

    private val KEEPALIVE_NOTICE: PathNotice = PathNotice.getDefaultInstance()
    private val KEEPALIVE_REQUEST: ScrapeRequest = scrapeRequest { keepalive = true }
    internal const val UNKNOWN_ADDRESS = "Unknown"

    // What an agent on another's connection is told (sharedConnectionReason), short enough that the Go and Rust agents,
    // which cut a reason they log at 256 characters, show it whole.
    private const val SHARED_CONNECTION_REASON =
      "Another agent already has this connection, which a reverse proxy or service mesh shares among agents: " +
        "set transportFilterDisabled on the proxy and its agents"

    // [agentId] as a log line or a reason shows it, cut as a rejected path is. The proxy assigns agentIds, so a real
    // one is short, but request.agentId is caller-supplied, up to gRPC's 4 MiB message limit, until it's matched to a
    // context (October #4).
    private fun shownAgentId(agentId: String): String = ProxyPathManager.shownPath(agentId)
  }
}

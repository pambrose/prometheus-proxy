package io.prometheus.proxy.relay

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.grpc.Status
import io.grpc.StatusException
import io.prometheus.Proxy
import io.prometheus.agent.relay.RelayCodec.MAX_MESSAGE_BYTES
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.KeyedThrottles
import io.prometheus.common.MetricBuilders.metricLabel
import io.prometheus.common.receiveCatchingWithin
import io.prometheus.common.warnThrottled
import io.prometheus.grpc.DashboardRequest
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.RegisterAgentRequest
import io.prometheus.grpc.dashboardRequest
import io.prometheus.proxy.AgentContext
import io.prometheus.proxy.ProxyPathManager
import io.prometheus.proxy.ProxyServerInterceptor
import io.prometheus.proxy.relay.AgentRelayRegistry.Refusal
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlin.time.Duration

private val KEEPALIVE_DASHBOARD_REQUEST: DashboardRequest = dashboardRequest { keepalive = true }

/**
 * The logic of the two relay RPCs and of the relay's grant at registration, which `ProxyServiceImpl` delegates to:
 * the agent's dashboard requests to it, and its dashboard updates from it, with [AgentRelayRegistry] holding the state.
 *
 * [readableAgent] is the service's lookup of the context a call may read (it throws when the call may not), and
 * [callerIdentity] the name of the auth identity the call presented.
 *
 * What the registry refuses, a launch or an update, and an update stream naming a second agent, is logged at WARN, at
 * most once a minute for each kind, refusal, and identity, and twenty a minute in all for each kind ([warnings]), since
 * an agent can cause one on every call it makes (December 4 audit, #23); a stream that ends routinely, superseded or
 * its agent gone, at DEBUG.
 */
internal class RelayStreams(
  private val proxy: Proxy,
  private val keepaliveIdle: Duration,
  private val readableAgent: (agentId: String, rpcName: String) -> AgentContext,
  private val callerIdentity: () -> String,
) {
  // Which of the relay's WARNs may be logged now, a throttle for each kind, so a flood of one can't use up the lines
  // another's get.
  private val warnings = KeyedThrottles(Warning::class)

  // The kinds of [warnings], each with what its key is.
  private enum class Warning {
    /** A launch the registry refused, or has wait, by the refusal and the caller identity. */
    LAUNCH,

    /** An update stream the registry ended, but for a routine end, by the refusal and the caller identity. */
    UPDATE,

    /** An update stream that named a second agent, by the caller identity. */
    SECOND_AGENT,
  }

  // Whether the proxy wants the dashboard of the agent that registered as [registration]: agent screens are on, the
  // agent offered it, and the relay registry accepts its launch, or has it wait for the launch's agent to go, with
  // agent auth off, as when the agent reconnects before the proxy has dropped the connection it lost: its relay's
  // streams then open again every few seconds until they take the launch (December 16 review, #16). The grant is
  // decided here alone, so a launch refused for good would leave the agent no relay for the whole connection.
  fun grantRelay(
    agentContext: AgentContext,
    registration: RegisterAgentRequest,
  ): Boolean {
    val agentId = agentContext.agentId
    val registered =
      proxy.options.dashboardAgentScreens &&
        registration.dashboardRelay &&
        accepted(agentId, registration)
    // A removal that ran between the lookup and the register invalidated the context first, and its removed() may have
    // come before the register: undo it here. One that runs after finds the entry and clears it itself.
    val current =
      registered && agentContext.isValid() && proxy.agentContextManager.getAgentContext(agentId) === agentContext
    if (registered && !current) proxy.relayRegistry.removed(agentId)
    return current
  }

  // Whether the registry takes [agentId]'s launch, or has it wait for the launch, logging why not, once for a wait,
  // which its streams' retries don't count or log again.
  private fun accepted(
    agentId: String,
    registration: RegisterAgentRequest,
  ): Boolean {
    val identity = callerIdentity()
    val refusal = proxy.relayRegistry.register(agentId, registration.launchId, registration.agentName, identity)
    if (refusal != null) {
      counted(refusal)
      val outcome = if (refusal.waits) "waits for its dashboard relay" else "gets no dashboard relay"
      warn(
        Warning.LAUNCH,
        identity,
        "Agent $agentId's launch ${shownValue(registration.launchId)} $outcome: ${refusal.reason}",
        refusal,
      )
    }
    return refusal == null || refusal.waits
  }

  // Counts [refusal] in proxy_agent_screens_refusals_total.
  private fun counted(refusal: Refusal) =
    proxy.metrics { agentScreensRefusalCount.labelValues(refusal.metricLabel).inc() }

  // Ends an update stream, of [agentId] once it's known, for [refusal], telling the agent why (statusOf): counted, and
  // logged at DEBUG for a routine end, a stream superseded or whose agent went, which a reconnect brings about, and at
  // WARN for any other.
  private fun refuse(
    refusal: Refusal,
    agentId: String?,
  ): Nothing {
    counted(refusal)
    val stream = agentId?.let { "Agent $it's dashboard update stream" } ?: "A dashboard update stream"
    val message = "$stream ended: ${refusal.reason}"
    if (refusal.routine)
      logger.debug { message }
    else
      warn(Warning.UPDATE, callerIdentity(), message, refusal)
    throw StatusException(statusOf(refusal))
  }

  // Logs [message] at WARN unless one of [kind] for [identity], and [refusal] when given, was logged within the minute,
  // then at DEBUG.
  private fun warn(
    kind: Warning,
    identity: String,
    message: String,
    refusal: Refusal? = null,
  ) {
    val key = if (refusal == null) identity else "${refusal.name}/$identity"
    logger.warnThrottled(warnings, kind, key) { "$message${identityOf(identity)}" }
  }

  // Sends the agent the requests of the proxy's screens page for its dashboard, with a keepalive after keepaliveIdle
  // with none (see Proxy.streamKeepalive), until the channel closes (the agent was removed, or a newer stream took its
  // place) or the proxy stops. Every agent that reads the stream ignores a keepalive, so no flag is needed. Its end
  // takes down the relay, not the agent's connection. An agent still waiting for its launch gets a stream that ends at
  // once, which its relay opens again after its pause.
  suspend fun readRequests(
    agentContext: AgentContext,
    emit: suspend (DashboardRequest) -> Unit,
  ) {
    val agentId = agentContext.agentId
    val requests = proxy.relayRegistry.openRequests(agentId) ?: return
    try {
      var open = true
      while (open && proxy.isStartingOrRunning) {
        val next = requests.receiveCatchingWithin(keepaliveIdle)
        when {
          next == null -> emit(KEEPALIVE_DASHBOARD_REQUEST)
          next.isClosed -> open = false
          else -> emit(next.getOrThrow())
        }
      }
    } finally {
      proxy.relayRegistry.requestsEnded(agentId, requests)
    }
  }

  // Applies the dashboard updates of one agent's stream to the relay registry, paced by the agent's pacer, which all
  // its streams share (AgentContext.relayPacer). The agent is the connection's; with the transport filter disabled, it
  // is the one the first update names, which the caller must be bound to, and no later update may name another. The
  // registry refusing an update (the stream was superseded, or the agent is gone) ends the stream. A stream's end takes
  // down the relay, not the agent's connection. The stream of an agent still waiting for its launch ends at once, as
  // its request stream does (readRequests), reading no more of it.
  suspend fun writeUpdates(requests: Flow<DashboardUpdate>) {
    val stream = openUpdates()
    try {
      if (!stream.waits) requests.takeWhile { stream.accept(it) }.collect()
    } finally {
      // The sweep doesn't suspend, so it is safe to run while cancelled.
      stream.end()
    }
  }

  // The update stream of the call's connection, refused at once when the proxy granted no relay: with agent screens
  // off, or to the connection's agent, when it's known (UpdateStream.bind), so the relay is up from the stream's start,
  // not from its first update. Refused before its first update is read, gRPC parses none (December 4 audit, #1).
  private suspend fun openUpdates(): UpdateStream {
    val connectionAgentId = ProxyServerInterceptor.CONNECTION_AGENT_ID_KEY.get()
    if (!proxy.options.dashboardAgentScreens) refuse(Refusal.NOT_GRANTED, connectionAgentId)
    return UpdateStream(connectionAgentId).apply { connectionAgentId?.let { bind(it) } }
  }

  // A new generation of [agentId]'s update stream, which the relay registry gives only an agent the proxy granted the
  // relay; a stream for any other is refused as NOT_GRANTED. An agent the proxy granted it that gets none, as it still
  // waits for its launch, or has just gone, gets 0, and its stream ends (endWaiting). The grant is read first, so an
  // agent that takes its launch in between gets its generation.
  private fun grantedGeneration(agentId: String): Long {
    val granted = proxy.relayRegistry.isGranted(agentId)
    val generation = proxy.relayRegistry.openUpdates(agentId)
    if (generation == 0L) {
      if (!granted) refuse(Refusal.NOT_GRANTED, agentId)
      endWaiting(agentId)
    }
    return generation
  }

  // Ends the update stream of [agentId], granted the relay but given no generation, as it waits for its launch,
  // normally, as its request stream ends (readRequests), never with a status: the agent's relay counts a status as a
  // failure, and logs one at WARN, which a reconnect that waits would bring about every few seconds until the proxy
  // drops the old connection. It's counted as the routine NOT_REGISTERED, and logged at DEBUG.
  private fun endWaiting(agentId: String) {
    counted(Refusal.NOT_REGISTERED)
    logger.debug { "Agent $agentId's dashboard update stream ended: it waits for its launch's connected agent to go" }
  }

  // One update stream's agent, generation, and pacer, each set once the stream is bound to its agent. Confined to the
  // one coroutine that collects the stream.
  private inner class UpdateStream(
    private val connectionAgentId: String?,
  ) {
    private var agentId: String? = null
    private var generation = 0L
    private var pacer: RelayPacer? = null

    // Whether the stream ended as it was bound, its agent still waiting for its launch (endWaiting): it reads no more.
    var waits = false
      private set

    // Applies [update], and says whether the stream reads on: not once it ended as it was bound, for a waiting agent.
    suspend fun accept(update: DashboardUpdate): Boolean {
      pacer?.admit()
      // An update past the relay's limit, which RelayUpdateLimit leaves unparsed, as its mark; never a stock agent's.
      if (update === RelayUpdateLimit.OVERSIZED) refuse(Refusal.TOO_LARGE, agentId)
      // Without the transport filter, the first message binds the stream to its agent, and the relay comes up then:
      // every agent's stream opens with a keepalive naming it. A later message naming another agent ends the stream.
      if (connectionAgentId == null) fixOrMatch(update)
      if (!waits && !update.keepalive)
        proxy.relayRegistry.apply(agentId.orEmpty(), generation, update)?.also { refuse(it, agentId) }
      return !waits
    }

    // Takes the relay down, if this stream brought it up: the registry ignores a generation that isn't current.
    fun end() {
      agentId?.let { proxy.relayRegistry.updatesEnded(it, generation) }
    }

    // Binds the stream to [boundAgentId], which the caller must be bound to and the proxy must have granted the relay,
    // as a new generation of its updates, paced by its agent's pacer: its opening counts as a message, so an agent
    // opening streams in a loop is held to its rate too. A stream that gets no generation, its agent still waiting for
    // its launch, ends, bound to none.
    suspend fun bind(boundAgentId: String) {
      val agentPacer = readableAgent(boundAgentId, WRITE_UPDATES).relayPacer
      agentPacer.admit()
      generation = grantedGeneration(boundAgentId)
      waits = generation == 0L
      if (waits) return
      agentId = boundAgentId
      pacer = agentPacer
    }

    // Binds the stream to its agent at its first message; a later one naming another ends the stream.
    private suspend fun fixOrMatch(update: DashboardUpdate) {
      if (agentId == null) {
        fixAgent(update.agentId)
      } else if (update.agentId.isNotEmpty() && update.agentId != agentId) {
        warn(
          Warning.SECOND_AGENT,
          callerIdentity(),
          "Agent $agentId's dashboard update stream named agentId ${ProxyPathManager.shownPath(update.agentId)}; " +
            "rejecting",
        )
        proxy.metrics { bindingMismatchCount.labelValues(WRITE_UPDATES).inc() }
        throw StatusException(Status.PERMISSION_DENIED.withDescription("$WRITE_UPDATES() named a second agent"))
      }
    }

    // Binds the stream to the agent [named]. A first message naming none is refused, a keepalive too, so no stream goes
    // on unbound to a granted agent, its messages parsed for nothing (December 4 audit, #1).
    private suspend fun fixAgent(named: String) {
      if (named.isEmpty()) refuse(Refusal.NO_AGENT, null)
      bind(named)
    }
  }

  private companion object {
    private val logger = logger {}

    const val WRITE_UPDATES = "writeDashboardUpdatesToProxy"

    fun identityOf(identity: String) = if (identity.isEmpty()) "" else " (identity '${shownValue(identity)}')"

    // What an update stream's agent is told of [refusal].
    fun statusOf(refusal: Refusal): Status =
      when (refusal) {
        Refusal.NOT_GRANTED -> {
          Status.FAILED_PRECONDITION.withDescription("The proxy granted this agent no dashboard relay")
        }

        Refusal.TOO_LARGE -> {
          Status.RESOURCE_EXHAUSTED.withDescription("A dashboard update was larger than $MAX_MESSAGE_BYTES bytes")
        }

        Refusal.NO_AGENT -> {
          Status.INVALID_ARGUMENT.withDescription("The first dashboard update named no agent")
        }

        else -> {
          Status.INVALID_ARGUMENT.withDescription("The dashboard relay refused the update")
        }
      }
  }
}

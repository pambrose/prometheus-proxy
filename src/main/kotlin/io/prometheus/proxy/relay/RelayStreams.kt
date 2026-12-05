package io.prometheus.proxy.relay

import io.grpc.Status
import io.grpc.StatusException
import io.prometheus.Proxy
import io.prometheus.agent.relay.RelayCodec
import io.prometheus.common.receiveCatchingWithin
import io.prometheus.grpc.DashboardRequest
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.RegisterAgentRequest
import io.prometheus.grpc.dashboardRequest
import io.prometheus.proxy.AgentContext
import io.prometheus.proxy.ProxyServerInterceptor
import kotlinx.coroutines.flow.Flow
import kotlin.time.Duration

private val KEEPALIVE_DASHBOARD_REQUEST: DashboardRequest = dashboardRequest { keepalive = true }

/**
 * The logic of the two relay RPCs and of the relay's grant at registration, which `ProxyServiceImpl` delegates to:
 * the agent's dashboard requests to it, and its dashboard updates from it, with [AgentRelayRegistry] holding the state.
 *
 * [readableAgent] is the service's lookup of the context a call may read (it throws when the call may not), and
 * [callerIdentity] the name of the auth identity the call presented.
 */
internal class RelayStreams(
  private val proxy: Proxy,
  private val keepaliveIdle: Duration,
  private val readableAgent: (agentId: String, rpcName: String) -> AgentContext,
  private val callerIdentity: () -> String,
) {
  // Whether the proxy wants the dashboard of the agent that registered as [registration]: agent screens are on, the
  // agent offered it, and the relay registry accepts its launch.
  fun grantRelay(
    agentContext: AgentContext,
    registration: RegisterAgentRequest,
  ): Boolean {
    val agentId = agentContext.agentId
    val registered =
      proxy.options.dashboardAgentScreens &&
        registration.dashboardRelay &&
        proxy.relayRegistry.register(agentId, registration.launchId, registration.agentName, callerIdentity())
    // A removal that ran between the lookup and the register invalidated the context first, and its removed() may have
    // come before the register: undo it here. One that runs after finds the entry and clears it itself.
    val current =
      registered && agentContext.isValid() && proxy.agentContextManager.getAgentContext(agentId) === agentContext
    if (registered && !current) proxy.relayRegistry.removed(agentId)
    return current
  }

  // Sends the agent the requests of the proxy's screens page for its dashboard, with a keepalive after keepaliveIdle
  // with none (see Proxy.streamKeepalive), until the channel closes (the agent was removed, or a newer stream took its
  // place) or the proxy stops. Every agent that reads the stream ignores a keepalive, so no flag is needed. Its end
  // takes down the relay, not the agent's connection.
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

  // Applies the dashboard updates of one agent's stream to the relay registry. The agent is the connection's; with the
  // transport filter disabled, it is the one the first update names, which the caller must be bound to, and no later
  // update may name another. The registry refusing an update (the stream was superseded, or the agent is gone) ends the
  // stream. A stream's end takes down the relay, not the agent's connection.
  suspend fun writeUpdates(requests: Flow<DashboardUpdate>) {
    val stream = openUpdates()
    try {
      requests.collect { stream.accept(it) }
    } finally {
      // The sweep doesn't suspend, so it is safe to run while cancelled.
      stream.end()
    }
  }

  // The update stream of the call's connection, refused at once when the proxy granted no relay: with agent screens
  // off, or to the connection's agent, when it's known (UpdateStream.generation). Refused before its first update is
  // read, gRPC parses none (December 4 audit, #1).
  private fun openUpdates(): UpdateStream {
    if (!proxy.options.dashboardAgentScreens) throw relayNotGranted()
    return UpdateStream(ProxyServerInterceptor.CONNECTION_AGENT_ID_KEY.get())
  }

  // A new generation of [agentId]'s update stream, which the relay registry gives only an agent the proxy granted the
  // relay; a stream for any other is refused.
  private fun grantedGeneration(agentId: String): Long =
    proxy.relayRegistry.openUpdates(agentId).also { if (it == 0L) throw relayNotGranted() }

  // One update stream's agent and generation. Confined to the one coroutine that collects the stream.
  private inner class UpdateStream(
    private val connectionAgentId: String?,
  ) {
    private var agentId: String? = connectionAgentId

    // With the connection's agent known, the relay is up from the stream's start, not from its first update.
    private var generation: Long = connectionAgentId?.let { grantedGeneration(it) } ?: 0L

    fun accept(update: DashboardUpdate) {
      // An update past the relay's limit, which RelayUpdateLimit parses to its mark, unparsed.
      if (update === RelayUpdateLimit.OVERSIZED) {
        throw StatusException(
          Status.RESOURCE_EXHAUSTED.withDescription(
            "A dashboard update was larger than ${RelayCodec.MAX_MESSAGE_BYTES} bytes",
          ),
        )
      }
      // Without the transport filter, the first message fixes the agent, and the relay comes up then: every agent's
      // stream opens with a keepalive naming it. A later message naming another agent ends the stream.
      if (connectionAgentId == null) fixOrMatch(update)
      if (update.keepalive) return
      if (!proxy.relayRegistry.apply(agentId.orEmpty(), generation, update)) {
        throw StatusException(Status.INVALID_ARGUMENT.withDescription("The dashboard relay refused the update"))
      }
    }

    // Takes the relay down, if this stream brought it up: the registry ignores a generation that isn't current.
    fun end() {
      agentId?.let { proxy.relayRegistry.updatesEnded(it, generation) }
    }

    // Fixes the stream's agent at its first message; a later one naming another ends the stream.
    private fun fixOrMatch(update: DashboardUpdate) {
      if (agentId == null) {
        fixAgent(update.agentId)
      } else if (update.agentId.isNotEmpty() && update.agentId != agentId) {
        throw StatusException(
          Status.PERMISSION_DENIED.withDescription("writeDashboardUpdatesToProxy() named a second agent"),
        )
      }
    }

    // Fixes the agent [named], which the caller must be bound to and the proxy must have granted the relay. A first
    // message naming none is refused, a keepalive too, so no stream goes on unbound to a granted agent, its messages
    // parsed for nothing (December 4 audit, #1).
    private fun fixAgent(named: String) {
      if (named.isEmpty())
        throw StatusException(Status.INVALID_ARGUMENT.withDescription("The first dashboard update named no agent"))
      readableAgent(named, "writeDashboardUpdatesToProxy")
      agentId = named
      generation = grantedGeneration(named)
    }
  }

  private companion object {
    fun relayNotGranted() =
      StatusException(Status.FAILED_PRECONDITION.withDescription("The proxy granted this agent no dashboard relay"))
  }
}

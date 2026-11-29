/*
 * Copyright © 2026 Paul Ambrose
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.prometheus.proxy.relay

import io.grpc.Status
import io.grpc.StatusException
import io.prometheus.Proxy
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
  // transport filter disabled, it is the first update's, which the caller must be bound to, and no later update may
  // name another. The registry refusing an update (the stream was superseded, or the agent is gone) ends the stream. A
  // stream's end takes down the relay, not the agent's connection.
  suspend fun writeUpdates(requests: Flow<DashboardUpdate>) {
    val stream = UpdateStream(ProxyServerInterceptor.CONNECTION_AGENT_ID_KEY.get())
    try {
      requests.collect { stream.accept(it) }
    } finally {
      // The sweep doesn't suspend, so it is safe to run while cancelled.
      stream.agentId?.takeIf {
        stream.generation != 0L
      }?.also { proxy.relayRegistry.updatesEnded(it, stream.generation) }
    }
  }

  // One update stream's agent and generation. Confined to the one coroutine that collects the stream.
  private inner class UpdateStream(
    private val connectionAgentId: String?,
  ) {
    var agentId: String? = connectionAgentId
      private set

    // With the connection's agent known, the relay is up from the stream's start, not from its first update.
    var generation: Long = connectionAgentId?.let { proxy.relayRegistry.openUpdates(it) } ?: 0L
      private set

    fun accept(update: DashboardUpdate) {
      // Without the transport filter, the first message naming an agent, a keepalive too, fixes it, and the relay
      // comes up then. A keepalive naming none is skipped; a later message naming another agent ends the stream.
      if (connectionAgentId == null && namesAgent(update)) fixOrMatch(update)
      if (update.keepalive) return
      val agent = agentId.orEmpty()
      if (generation == 0L) generation = proxy.relayRegistry.openUpdates(agent)
      if (!proxy.relayRegistry.apply(agent, generation, update)) {
        throw StatusException(Status.INVALID_ARGUMENT.withDescription("The dashboard relay refused the update"))
      }
    }

    // Whether [update] fixes the stream's agent (none is fixed yet) or must match it; a keepalive naming none does
    // neither.
    private fun namesAgent(update: DashboardUpdate): Boolean =
      if (update.keepalive && update.agentId.isEmpty()) false else agentId == null || update.agentId.isNotEmpty()

    private fun fixOrMatch(update: DashboardUpdate) {
      if (agentId == null) {
        readableAgent(update.agentId, "writeDashboardUpdatesToProxy").also { agentId = update.agentId }
        generation = proxy.relayRegistry.openUpdates(update.agentId)
      } else if (update.agentId != agentId) {
        throw StatusException(
          Status.PERMISSION_DENIED.withDescription("writeDashboardUpdatesToProxy() named a second agent"),
        )
      }
    }
  }
}

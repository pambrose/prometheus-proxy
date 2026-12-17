package io.prometheus.agent

import io.prometheus.common.AgentValues

/**
 * Checks the agentId the proxy assigns this agent before the agent keeps it: the connect call's `agent-id` header
 * ([AgentClientInterceptor]), or, with the transport filter disabled, the connect call's answer
 * ([AgentGrpcService.connectAgent]). The agent logs the ID, sends it on every call, and shows it on its debug page, so
 * one holding a line break let a hostile proxy, or anyone on a plaintext connection, forge lines in the agent's log,
 * and one of any length made each line naming it as long (December 16 #28). An ID the agent can't take fails the
 * connect, and the agent tries again after its pause, as for any other failed connect.
 */
internal object AssignedAgentId {
  /**
   * The most characters of an agentId the agent takes. A proxy assigns a counter's decimal digits, at most 19, and the
   * agent shows a value whole up to this many ([AgentValues.shownValue]).
   */
  const val MAX_CHARS = 64

  /**
   * Why the agent can't take [agentId] as its ID, worded to follow "the proxy's agentId", or null when it can: a blank
   * one, one longer than [MAX_CHARS], or one holding a character a log line escapes ([AgentValues.escaped]), a control
   * character, a line or paragraph separator, or an invisible formatting character.
   */
  fun problem(agentId: String): String? =
    when {
      agentId.isBlank() -> "is missing or blank"
      agentId.length > MAX_CHARS -> "is longer than $MAX_CHARS characters"
      AgentValues.escaped(agentId) != agentId -> "holds a control or formatting character"
      else -> null
    }

  /**
   * [agentId], the proxy's answer to `connectAgentWithTransportFilterDisabled`, when the agent can take it. Throws a
   * [RequestFailureException] saying why when it can't, which fails the connect, so the agent never keeps it.
   */
  fun fromAnswer(agentId: String): String {
    val problem = problem(agentId) ?: return agentId
    throw RequestFailureException("connectAgentWithTransportFilterDisabled() - the proxy's agentId $problem")
  }
}

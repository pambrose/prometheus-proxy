package io.prometheus.proxy

import io.prometheus.grpc.pathNotice

/**
 * The agents that wait on a path another agent holds, and what they're told of it. Each is told once no agent serves
 * the path, so it can take it back at once, whatever kept it from the path meanwhile: another agent of its identity,
 * one of another identity, or consolidated agents.
 *
 * [ProxyPathManager] calls these under its path map's lock.
 */
internal object PathWaiters {
  /** How many agents one path keeps waiting to be told it's free; see `AgentContextInfo.waiting`. */
  const val MAX_PER_PATH = 16

  /**
   * Of [candidates], oldest first, the agents to tell once no agent serves a path [holder] serves: the last
   * [MAX_PER_PATH] of the holder's identity, and, where they leave room, the first of each other identity. One is
   * enough to take the path back for its identity, and the list counts against the holder's identity, whose budget
   * another's agents could otherwise fill. The holder's come last, as `PathEntries.store` cuts a list from its start.
   */
  fun of(
    candidates: List<AgentContext>,
    holder: AgentContext,
  ): List<AgentContext> {
    val (own, others) =
      candidates.filter { it.canBeToldOf(holder) }
        .distinctBy { it.agentId }
        .partition { it.isOfIdentity(holder) }
    return (others.distinctBy { it.identityName } + own).takeLast(MAX_PER_PATH)
  }

  /**
   * Tells each of [contexts] of the holder's identity that [holder] holds [path], and returns those it told. An agent
   * of another identity isn't told which agent holds the path, as its refusal doesn't say either (December 4 audit,
   * #30), only once no agent does.
   */
  fun tellHolder(
    path: String,
    holder: AgentContext,
    contexts: List<AgentContext>,
  ): List<AgentContext> {
    val told = contexts.filter { it.canBeToldOf(holder) && it.isOfIdentity(holder) }.distinctBy { it.agentId }
    if (told.isEmpty())
      return told
    val notice =
      pathNotice {
        this.path = path
        heldByAgentId = holder.agentId
        heldByAgentName = holder.agentName
      }
    told.forEach { it.queuePathNotice(notice) }
    return told
  }

  // Whether this agent can be sent notices of a path [holder] serves: a valid one that reads them. A context of the
  // holder's own launch is a stale copy of it, which needs no telling.
  private fun AgentContext.canBeToldOf(holder: AgentContext) =
    isValid() && acceptsPathNotices && launchId != holder.launchId

  private fun AgentContext.isOfIdentity(holder: AgentContext) = identityName == holder.identityName
}

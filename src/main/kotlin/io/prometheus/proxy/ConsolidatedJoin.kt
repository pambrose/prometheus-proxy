package io.prometheus.proxy

import io.prometheus.proxy.ProxyPathManager.AgentContextInfo

/**
 * A consolidated path's agents as an agent's registration of it found them, each one's validity read once: [gone],
 * those invalidated but not yet swept, and [stale], the registering agent's own connections it has left, which the
 * registration takes off the path, and [kept], [held], the path's entry, without them, or null when none is left.
 *
 * The labels the registration is charged for, the limits it is checked against, and the entry it stores all come from
 * it. Validity changes without the path map's lock, so it is read once: a registration charged for the path's labels on
 * one read, which found the path served, was stored with its own on a second, which found the path's last agent gone,
 * and the path budgets understated what the path held (December 16 #7).
 *
 * A gone agent is taken off since `removeAgentContext` invalidates an agent before it sweeps its paths, so a
 * registration can come in between: joined to the entry as it was, the gone agent stayed first, so scrapes still went
 * to it and the path showed its target, and the path kept its labels, another identity's perhaps, after its sweep,
 * which then finds the path no longer its own. A stale connection is taken off as `takeOverPath` takes one off an
 * exclusive path: an agent that reconnected before the proxy saw its old connection close, as when a NAT drops it,
 * joined the path beside it, and each scrape of the path waited on the old one, which never answered, until it was
 * evicted, while it held a `maxAgentsPerPath` slot and counted against its identity a second time (December 16 #1).
 * With none left, the registration's own entry is the path's, labels and all.
 *
 * Built by [ProxyPathManager] under its path map's lock.
 */
internal class ConsolidatedJoin private constructor(
  val held: AgentContextInfo,
  val gone: List<AgentContext>,
  val stale: List<AgentContext>,
  val kept: AgentContextInfo?,
) {
  /** The agents the registration takes off the path. */
  val dropped: List<AgentContext> get() = gone + stale

  companion object {
    /** [held], a consolidated path's entry, as [agentContext]'s registration of it finds it. */
    fun of(
      held: AgentContextInfo,
      agentContext: AgentContext,
    ): ConsolidatedJoin {
      val gone = mutableListOf<AgentContext>()
      val stale = mutableListOf<AgentContext>()
      val live = mutableListOf<AgentContext>()
      held.agentContexts.forEach {
        when {
          it.isNotValid() -> gone += it
          it.isStaleCopyOf(agentContext) -> stale += it
          else -> live += it
        }
      }
      val kept =
        when {
          gone.isEmpty() && stale.isEmpty() -> {
            held
          }

          live.isEmpty() -> {
            null
          }

          else -> {
            val droppedIds = (gone + stale).mapTo(HashSet()) { it.agentId }
            held.copy(agentContexts = live, agentTargets = held.agentTargets - droppedIds).showingFirstAgent()
          }
        }
      return ConsolidatedJoin(held, gone, stale, kept)
    }

    // Whether this agent, on a consolidated path, is a connection [agentContext]'s agent has left: another of its
    // launch, as an agent keeps its launch ID across reconnects. A blank launch ID, which agents don't send, names no
    // launch, so two agents without one aren't taken for one agent's connections, which would have consolidated
    // replicas take each other off their paths.
    private fun AgentContext.isStaleCopyOf(agentContext: AgentContext) =
      agentId != agentContext.agentId && agentContext.launchId.isNotEmpty() && launchId == agentContext.launchId
  }
}

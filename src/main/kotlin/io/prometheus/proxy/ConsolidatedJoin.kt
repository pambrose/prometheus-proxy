package io.prometheus.proxy

import io.prometheus.proxy.ProxyPathManager.AgentContextInfo

/**
 * A consolidated path's agents as an agent's registration of it found them, each one's validity read once: [gone],
 * those invalidated but not yet swept, [stale], the registering agent's own older connections, which it has left and
 * the registration takes off the path, [present], every agent but the gone, and [newer], a live connection of the
 * registering agent's launch opened after it, while the path has one. [kept] is [held], the path's entry, without the
 * gone and the stale, or null when none is left.
 *
 * The identity check, the labels the registration is charged for, the limits it is checked against, and the entry it
 * stores all come from it. Validity changes without the path map's lock, so it is read once: a registration charged
 * for the path's labels on one read, which found the path served, was stored with its own on a second, which found the
 * path's last agent gone, and the path budgets understated what the path held (December 16 #7). And an identity check
 * that read it again, after this one found the path's agent live, could find it gone, so another identity's agent
 * joined the path and kept its labels.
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
 * Only an older connection is stale: agentIds rise as the proxy makes contexts, and an agent opens a connection only
 * once it has left the one before. A registration of the older connection, sent before the agent left it and handled
 * after the newer one registered, is refused while [newer] serves the path: taking the newer one off would have left
 * the path to a connection that never answers, and gone with it, while the agent served it, unaware, on the newer one.
 * An exclusive path has no join, and [supersededReason] finds its newer connection for the same refusal: there the
 * registration took the path from it, and orphaned it, so scrapes went to the connection the agent had left until its
 * eviction.
 *
 * Built by [ProxyPathManager] under its path map's lock.
 */
internal class ConsolidatedJoin private constructor(
  val held: AgentContextInfo,
  val gone: List<AgentContext>,
  val stale: List<AgentContext>,
  val present: List<AgentContext>,
  val newer: AgentContext?,
  val kept: AgentContextInfo?,
) {
  /** The agents the registration takes off the path. */
  val dropped: List<AgentContext> get() = gone + stale

  companion object {
    /**
     * Why [agentContext]'s registration of [path], which [held] holds, is refused while a newer connection of its
     * launch serves the path, or null: the agent has left the connection it came on, which no longer reads its answers.
     * [join] is [held] as a consolidated registration found it, which gives that connection as [newer]; an exclusive
     * path has no join, so its newer connection is read here, compared as [of] compares a consolidated path's.
     */
    fun supersededReason(
      held: AgentContextInfo,
      join: ConsolidatedJoin?,
      agentContext: AgentContext,
      path: String,
    ): String? {
      val newer =
        if (join != null)
          join.newer
        else
          held.agentContexts.firstOrNull { it.isValid() && it.isNewerOf(agentContext) }
      return newer?.let {
        "agentId ${agentContext.agentId} refused path /$path, which agentId ${it.agentId}, a newer connection of its " +
          "launch, serves"
      }
    }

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
          it.isOfLaunch(agentContext) && it.openedBefore(agentContext) -> stale += it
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
      return ConsolidatedJoin(held, gone, stale, stale + live, live.firstOrNull { it.isOfLaunch(agentContext) }, kept)
    }

    // Whether this agent, on a path, is another connection of [agentContext]'s agent: of its launch, as an agent keeps
    // its launch ID across reconnects. A blank launch ID, which agents don't send, names no launch, so two agents
    // without one aren't taken for one agent's connections, which would have consolidated replicas take each other off
    // their paths, and an exclusive path's older agent refused it.
    private fun AgentContext.isOfLaunch(agentContext: AgentContext) =
      agentId != agentContext.agentId && agentContext.launchId.isNotEmpty() && launchId == agentContext.launchId

    // Whether the proxy made this context before [agentContext]'s: agentIds count up from AgentContext's generator.
    private fun AgentContext.openedBefore(agentContext: AgentContext) = agentId.toLong() < agentContext.agentId.toLong()

    // Whether this agent is a connection of [agentContext]'s agent that the proxy made after [agentContext]'s.
    private fun AgentContext.isNewerOf(agentContext: AgentContext) =
      isOfLaunch(agentContext) && !openedBefore(agentContext)
  }
}

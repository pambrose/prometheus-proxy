package io.prometheus.agent

import io.prometheus.grpc.PathNotice
import java.util.concurrent.ConcurrentHashMap

/**
 * The paths this agent lost to another agent, each with the proxies it lost the path at, by their endpoints as the
 * agent's list has them, and who has the path at each.
 *
 * The agent asks for a lost path only as a reclaim, which a proxy refuses while another agent serves the path, so it
 * never takes the path from that agent. It asks so at every proxy, until each one it lost the path at has accepted it:
 * what one proxy says of a path says nothing of another, where the agent that took the path may still serve it. So this
 * outlasts [AgentPathManager]'s entry of the path, which starts afresh once any proxy accepts the path, and goes once
 * one refuses it for good. A mark that outlives its reason, as of a proxy that restarted, costs only a reclaim, which
 * is accepted at once where the path is free.
 *
 * It holds a path the proxy refused this agent, and then said was free, too, since the proxy tells several agents so.
 */
internal class LostPaths {
  // By normalized path, then by proxy
  private val holders = ConcurrentHashMap<String, Map<String, Holder>>()

  /** Whether [path] is lost at any proxy. */
  operator fun contains(path: String): Boolean = holders.containsKey(path)

  /**
   * Notes that [holder] has [path] at [proxy], which gave it the path, refused this agent the path because of it, or
   * said the path is free. A refusal, whose holder is [Holder.Unnamed], leaves the agent the proxy last named. Returns
   * who had the path there until now, as far as this agent knew, or null if it wasn't lost there.
   */
  fun lose(
    path: String,
    proxy: String,
    holder: Holder,
  ): Holder? {
    var prior: Holder? = null
    holders.compute(path) { _, known ->
      prior = known?.get(proxy)
      val now = prior.takeIf { holder == Holder.Unnamed && it is Holder.Agent } ?: holder
      known.orEmpty() + (proxy to now)
    }
    return prior
  }

  /** Notes that [proxy] accepted [path] from this agent, whatever the other proxies last said of it. */
  fun accepted(
    path: String,
    proxy: String,
  ) {
    holders.computeIfPresent(path) { _, known -> (known - proxy).ifEmpty { null } }
  }

  /** Forgets [path] at every proxy, as the agent no longer has it to serve. */
  fun forget(path: String) {
    holders -= path
  }

  /** Forgets every path but those [isKept] keeps. */
  fun retain(isKept: (path: String) -> Boolean) {
    holders.keys.retainAll { isKept(it) }
  }

  /** Who holds a path another agent took from this one, as the proxy said. */
  sealed interface Holder {
    /** An agent, by the name it gave, or its agentId without one. */
    data class Agent(
      val name: String,
    ) : Holder

    /** No agent: the one that took the path left, so it's free. */
    data object Nobody : Holder

    /** An agent the proxy hasn't named yet: it refused a registration because one holds the path. */
    data object Unnamed : Holder

    companion object {
      /** The agent [notice] names as the path's holder, or [Nobody] when it says no agent serves the path. */
      fun of(notice: PathNotice): Holder =
        if (notice.heldByAgentId.isEmpty() && notice.heldByAgentName.isEmpty())
          Nobody
        else
          Agent(notice.heldByAgentName.ifEmpty { "agentId ${notice.heldByAgentId}" })
    }
  }
}

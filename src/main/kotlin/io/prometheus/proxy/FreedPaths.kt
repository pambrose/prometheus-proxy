package io.prometheus.proxy

import io.prometheus.proxy.PathWaiters.servesAs
import io.prometheus.proxy.ProxyPathManager.AgentContextInfo
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The paths no agent serves since the last one left them, each with the agents waiting to serve other metrics there:
 * those of another auth identity than the agent that left, or of the other mode, consolidated or not. They're told the
 * path is free only once it has stayed so for [delay], `proxy.internal.freedPathNoticeDelaySecs`, so an agent that
 * restarts, or loses its connection, finds the path still free when it's back. Told at once, one of them nearly always
 * had it first, and scrapes got that agent's metrics, with a 200, for as long as it stayed (December 27 #1).
 *
 * An agent of the identity and mode of the one that left is told at once: it serves the same metrics, as an old version
 * does once the new one stops, and gives the path back to that agent as it registers it again.
 *
 * A path is here only until an agent serves it, when [ProxyPathManager] puts its agents back on its waiting list
 * ([takeBack]). What it keeps is charged to [pathBytes], as [PathFootprint.freed] estimates it, against the identity it
 * was served for, as its waiting list was. No budget is asked whether it fits, since it's less than the path held as an
 * agent served it, which has gone back by then: asked while the agent's registration still counted, a budget nearly
 * full had the waiting agents told nothing, and the path stayed down until their next paced try. The registration that
 * takes the path off here is checked as giving it back ([chargeOf]). An agent that disconnects meanwhile is told
 * nothing, and isn't put back on the list.
 *
 * Not thread-safe: [ProxyPathManager] uses it only while it holds the path map's lock.
 */
internal class FreedPaths(
  private val delay: Duration,
  private val pathBytes: PathBytes,
  private val clock: TimeSource,
) {
  // [bytes] is what the path was charged to [identity], which its removal gives back.
  private data class Freed(
    val waiting: List<AgentContext>,
    val identity: String,
    val bytes: Long,
    val since: TimeMark,
  )

  // Oldest first, so the ones due come first: a path is added as it's freed, and each waits as long as any other.
  private val freed = LinkedHashMap<String, Freed>()

  /**
   * Tells the agents waiting on [path] that no agent serves it any more, now that the last one has left [info], its
   * entry: those that would serve the same metrics at once, and the others later, if it's still free then. Called once
   * what the entry's agents and its waiting list were charged has gone back.
   */
  fun add(
    path: String,
    info: AgentContextInfo,
  ) {
    val left = info.agentContexts.first()
    val (now, later) = info.waiting.partition { delay == Duration.ZERO || it.servesAs(left) }
    PathWaiters.tellFree(path, now)
    if (later.isEmpty())
      return
    val bytes = PathFootprint.freed(path, later.size)
    pathBytes.add(info.identityName, bytes)
    freed[path] = Freed(later, info.identityName, bytes, clock.markNow())
  }

  /**
   * What [path] is charged while no agent serves it, after the identity it's charged to, or null for a path not kept
   * here: what [takeBack] gives back as an agent registers it.
   */
  fun chargeOf(path: String): Pair<String, Long>? = freed[path]?.let { it.identity to it.bytes }

  /** Takes [path], which an agent serves again, off the freed paths, and returns the agents still waiting on it. */
  fun takeBack(path: String): List<AgentContext> {
    val entry = freed.remove(path) ?: return []
    pathBytes.release(entry.identity, entry.bytes)
    return entry.waiting
  }

  /** Stops keeping [agentId], which has given [path] up, waiting on it. */
  fun forgetWaiter(
    path: String,
    agentId: String,
  ) {
    freed.computeIfPresent(path) { _, entry -> entry.copy(waiting = entry.waiting.filterNot { it.agentId == agentId }) }
  }

  /** Tells the agents waiting on each path that has stayed free for [delay]. */
  fun tellDue() {
    val due = freed.entries.takeWhile { it.value.since.elapsedNow() >= delay }.map { it.key }
    due.forEach { path -> PathWaiters.tellFree(path, takeBack(path)) }
  }
}

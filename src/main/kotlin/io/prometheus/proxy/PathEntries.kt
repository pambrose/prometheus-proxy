package io.prometheus.proxy

import io.prometheus.proxy.ProxyPathManager.AgentContextInfo

/**
 * The proxy's path map: each path's [AgentContextInfo], by its key, and the paths each agent waits on, by agentId,
 * which are the paths whose entry's waiting list names it.
 *
 * [store] is the only way to change an entry, and it keeps the index in step with the waiting lists, so taking an agent
 * off the lists it is on ([forgetWaiter]) visits only those paths. Without the index, every disconnect read every entry
 * under the path map's lock, a port scanner's and a bad token's included, which stalled every scrape's lookup on a
 * proxy with many paths.
 *
 * It also charges each waiting list, and the index's part of it, to [pathBytes], as [PathFootprint.waiting] estimates
 * them, against the identity of the path, of whose agents the list is, but for one of each other identity: [store] sees
 * every change to a list, so what a list was charged is given back whatever changes it, and a list keeps only the
 * agents the path budgets have room for.
 * A full list holds about twice what a path with no labels does, and was charged nothing (December 16 #8).
 *
 * Not thread-safe: [ProxyPathManager] reads and changes it only while it holds it as its monitor.
 *
 * @param pathBytes what the paths hold, against the path budgets, which the waiting lists add to
 */
internal class PathEntries(
  private val pathBytes: PathBytes,
) {
  private val entries = HashMap<String, AgentContextInfo>()

  // The paths each agent waits on, by agentId; an agent waiting on none has no set.
  private val waited = HashMap<String, MutableSet<String>>()

  val size: Int
    get() = entries.size

  val keys: Set<String>
    get() = entries.keys

  /**
   * How many times the map has changed, or an agent on it has: service discovery builds its response again only once
   * this has moved since it last built it. Changed under the path map's lock, and read without it.
   */
  @Volatile
  var version: Long = 0L
    private set

  /** Notes a change to what the entries show that [store] didn't make: an agent's name or host name. */
  fun touch() {
    version += 1
  }

  operator fun get(path: String): AgentContextInfo? = entries[path]

  operator fun contains(path: String): Boolean = path in entries

  /** A copy of the map; the entries are immutable, so they can be shared. */
  fun toMap(): Map<String, AgentContextInfo> = entries.toMap()

  /** The number of agents on each consolidated path, copying only the path and the count. */
  fun consolidatedAgentCounts(): Map<String, Int> {
    val counts = HashMap<String, Int>()
    entries.forEach { (path, info) -> if (info.isConsolidated) counts[path] = info.agentContexts.size }
    return counts
  }

  /** The entries of the paths [agentId] serves. */
  fun servedBy(agentId: String): Map<String, AgentContextInfo> =
    entries.filterValues { info -> info.agentContexts.any { it.agentId == agentId } }

  /** The paths [agentId] waits on. */
  fun waitedOnBy(agentId: String): Set<String> = waited[agentId].orEmpty().toSet()

  /**
   * Stores [info] as [path]'s entry, or removes the entry when [info] is null, indexes its waiting list, and charges
   * the list in place of the one it replaces; returns what it stored: [info], or [info] with only the latest of its
   * waiting agents that the path budgets have room for.
   */
  fun store(
    path: String,
    info: AgentContextInfo?,
  ): AgentContextInfo? {
    touch()
    val old = entries[path]
    val stored = info?.let { withinBudget(path, old, it) }
    if (stored == null) entries.remove(path) else entries[path] = stored
    val before = old?.waiting.orEmpty()
    val after = stored?.waiting.orEmpty()
    // A copy of an entry keeps its list, so most changes leave the index, and what the list was charged, as they are.
    if (before === after && old?.identityName == stored?.identityName)
      return stored
    charge(path, old, stored)
    before.forEach { waiter ->
      waited[waiter.agentId]?.also { paths ->
        paths.remove(path)
        if (paths.isEmpty())
          waited.remove(waiter.agentId)
      }
    }
    after.forEach { waiter -> waited.getOrPut(waiter.agentId) { HashSet() }.add(path) }
    return stored
  }

  // [info], [path]'s next entry, with only the latest of its waiting agents that the path budgets have room for, given
  // what the list of [old], its entry now, gives back. A list that holds no more than the one it replaces always fits.
  // ProxyPathManager stores a registration's entry once it has counted what the registration holds and gives back, so
  // the budgets are as the change leaves them, but for the list.
  // An agent left off is told nothing once the path is free, as one past PathWaiters.MAX_PER_PATH isn't; its reclaim
  // loop still takes the path back, without the notice to bring it forward.
  private fun withinBudget(
    path: String,
    old: AgentContextInfo?,
    info: AgentContextInfo,
  ): AgentContextInfo {
    val waiting = info.waiting
    val freed = listBytes(path, old)
    val identityFreed = if (old?.identityName == info.identityName) freed else 0L

    fun fits(count: Int): Boolean {
      val bytes = PathFootprint.waiting(path, count)
      return bytes <= identityFreed ||
        pathBytes.rejection(info.identityName, bytes, identityFreed = identityFreed, totalFreed = freed) == null
    }
    if (fits(waiting.size))
      return info
    val count = (waiting.size - 1 downTo 1).firstOrNull { fits(it) } ?: 0
    return info.copy(waiting = waiting.takeLast(count))
  }

  // Gives back what [old]'s waiting list was charged, and charges [stored]'s, each to its path's identity: [path]'s
  // entry before and after a change. An identity that keeps the path is charged the difference alone, so its paths
  // never seem to fall and rise again, which would warn of its budget anew.
  private fun charge(
    path: String,
    old: AgentContextInfo?,
    stored: AgentContextInfo?,
  ) {
    val kept = old?.identityName?.takeIf { it == stored?.identityName }
    if (kept != null) {
      adjust(kept, listBytes(path, stored) - listBytes(path, old))
    } else {
      old?.let { adjust(it.identityName, -listBytes(path, it)) }
      stored?.let { adjust(it.identityName, listBytes(path, it)) }
    }
  }

  // What [info]'s waiting list, as [path]'s entry, is charged; nothing for no entry.
  private fun listBytes(
    path: String,
    info: AgentContextInfo?,
  ): Long = info?.let { PathFootprint.waiting(path, it.waiting.size) } ?: 0L

  // Charges [delta] to [identity]'s paths, or gives back what a negative one says.
  private fun adjust(
    identity: String,
    delta: Long,
  ) {
    when {
      delta > 0 -> pathBytes.add(identity, delta)
      delta < 0 -> pathBytes.release(identity, -delta)
    }
  }

  /** Takes [agentId] off every waiting list it is on, visiting only those paths. */
  fun forgetWaiter(agentId: String) {
    waited.remove(agentId)?.forEach { path ->
      entries[path]?.also { store(path, it.withoutWaiter(agentId)) }
    }
  }
}

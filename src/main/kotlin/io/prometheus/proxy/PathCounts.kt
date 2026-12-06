package io.prometheus.proxy

import io.github.oshai.kotlinlogging.KLogger
import io.prometheus.Proxy

/**
 * How many paths each agent serves, by agentId, and the agents of each auth identity together, for
 * `proxy.internal.maxPathsPerAgent` and `maxPathsPerIdentity`, and the warnings as either count nears its limit; and,
 * in [bytes], what the paths of each identity hold, as each agent's registrations add to it and give it back.
 *
 * [ProxyPathManager] keeps the counts in step with every change to its path map, so enforcing the limits, and finding
 * an agent left with no paths, needs no scan of the map. An agent's paths count against the identity its first one
 * registered as, so each path it gives up comes off the identity it was counted against, even when a later call
 * presented another identity's token.
 *
 * Not thread-safe: the path manager reads and changes it only under its path map's lock, and changes it only through
 * its `countPaths`, so the counts and the warnings change in the map's order.
 *
 * @param proxy where the limits are read, as each count changes
 * @param logger the path manager's, which the warnings go to
 * @param bytes what the paths hold, which each agent's registrations add to and give back against the identity its
 *   paths count against
 */
internal class PathCounts(
  private val proxy: Proxy,
  private val logger: KLogger,
  private val bytes: PathBytes,
) {
  private val agentCounts = HashMap<String, Int>()

  // The identity each agent's paths count against, by agentId, while it serves any.
  private val countedIdentities = HashMap<String, String>()
  private val identityCounts = HashMap<String, Int>()

  // When to warn that an agent nears maxPathsPerAgent, and the agents of an identity maxPathsPerIdentity.
  private val agentsNearLimit = NearLimitWarnings<String>()
  private val identitiesNearLimit = NearLimitWarnings<String>()

  /** The number of paths [agentId] serves. */
  fun of(agentId: String): Int = agentCounts[agentId] ?: 0

  /** The number of paths the agents of [identity] serve together, empty for agents with no auth identity. */
  fun ofIdentity(identity: String): Int = identityCounts[identity] ?: 0

  /** The identity [agentId]'s paths count against, or null while it serves none. */
  fun identityOf(agentId: String): String? = countedIdentities[agentId]

  /** A copy of the counts, for the gauges that report them; see [Snapshot]. */
  fun snapshot(): Snapshot = Snapshot(identityCounts.toMap(), agentCounts.values.maxOrNull() ?: 0)

  /**
   * The counts at one moment: the paths the agents of each identity serve together, empty for agents with no auth
   * identity, each identity with none left out, and the most paths any one agent serves, 0 with none.
   */
  data class Snapshot(
    val byIdentity: Map<String, Int>,
    val mostByAgent: Int,
  )

  /**
   * Adds [delta] to the paths [agentId] serves, and to its identity's: [identity], the identity of the registration,
   * when the agent serves none yet; and [heldDelta] to what that identity's paths hold. Warns as either count reaches
   * 80% of its limit, once, until it falls below 70%.
   */
  fun add(
    agentId: String,
    delta: Int,
    identity: String,
    heldDelta: Long,
  ) {
    val counted = countedIdentities[agentId] ?: identity
    if (heldDelta > 0) bytes.add(counted, heldDelta) else bytes.release(counted, -heldDelta)
    val agentCount = agentCounts.addTo(agentId, delta)
    if (agentCount > 0)
      countedIdentities[agentId] = counted
    else
      countedIdentities.remove(agentId)
    val identityCount = identityCounts.addTo(counted, delta)
    if (delta > 0) {
      warnNearLimit(agentsNearLimit, agentId, agentCount, proxy.maxPathsPerAgent) { max ->
        "Agent $agentId serves $agentCount of $max paths allowed by proxy.internal.maxPathsPerAgent"
      }
      warnNearLimit(identitiesNearLimit, counted, identityCount, proxy.maxPathsPerIdentity) { max ->
        "The agents ${identityDesc(counted)} serve $identityCount of $max paths allowed by " +
          "proxy.internal.maxPathsPerIdentity"
      }
    } else {
      agentsNearLimit.fell(agentId, agentCount.toLong())
      identitiesNearLimit.fell(counted, identityCount.toLong())
    }
  }

  // Warns as [key]'s count, now [count], reaches 80% of [max], so an operator hears about it before the registrations
  // start failing: an agent's for maxPathsPerAgent, an identity's agents' for maxPathsPerIdentity. [warning] is the
  // line, given the limit.
  private fun warnNearLimit(
    warnings: NearLimitWarnings<String>,
    key: String,
    count: Int,
    max: Int,
    warning: (Int) -> String,
  ) {
    if (warnings.rose(key, count.toLong(), max.toLong()))
      logger.warn { warning(max) }
  }

  companion object {
    // Adds [delta] to [key]'s count, which goes once it reaches 0, and returns the new count.
    private fun HashMap<String, Int>.addTo(
      key: String,
      delta: Int,
    ): Int = ((this[key] ?: 0) + delta).also { if (it > 0) this[key] = it else remove(key) }

    /**
     * [identity] as a log line or a rejection names the agents of an identity. Identity names are the proxy's own,
     * from proxy.auth, never an agent's.
     */
    internal fun identityDesc(identity: String) =
      if (identity.isEmpty()) "with no auth identity" else "of identity '$identity'"
  }
}

package io.prometheus.proxy

import java.util.concurrent.ConcurrentHashMap

/**
 * When to warn that a count nears its limit, as each `proxy.internal` limit on what agents hold is warned of before it
 * refuses anything: as the count reaches 80% of the limit, and again only once it has fallen below 70%. A count that
 * hovers at the threshold, as an agent's paths do while its discovery file churns or a fleet's agents do as they
 * reconnect one at a time, is warned of once rather than on each climb back.
 *
 * Each call is thread-safe on its own. A caller that changes a count and then reports it here does both under one lock,
 * or in one compute on the key, so the reports for a key come in the order its count changed.
 *
 * @param K what is counted: an agent, or an auth identity
 */
internal class NearLimitWarnings<K : Any> {
  // The keys warned of, each with the limit it was warned of, until its count falls below 70% of that limit.
  private val warned = ConcurrentHashMap<K, Long>()

  /**
   * Notes that [key]'s count rose to [count], of a limit of [max] (0 or less for none), and returns whether to warn of
   * it now: when it has reached 80% of [max] and hasn't been warned of since it was last below 70%.
   */
  fun rose(
    key: K,
    count: Long,
    max: Long,
  ): Boolean = max > 0 && count >= eightyPercent(max) && warned.putIfAbsent(key, max) == null

  /** Notes that [key]'s count fell to [count]: below 70% of the limit it was warned of, it may be warned of again. */
  fun fell(
    key: K,
    count: Long,
  ) {
    warned.computeIfPresent(key) { _, max -> max.takeUnless { count < seventyPercent(max) } }
  }

  // The least count that is 80% of [max] or more, worked out without a product, which a byte budget would overflow.
  private fun eightyPercent(max: Long) = max - max / 5

  // The least count that is 70% of [max] or more, likewise.
  private fun seventyPercent(max: Long) = max - (max / 10 * 3 + max % 10 * 3 / 10)
}

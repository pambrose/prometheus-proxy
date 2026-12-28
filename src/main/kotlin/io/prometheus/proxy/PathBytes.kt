package io.prometheus.proxy

import io.github.oshai.kotlinlogging.KLogger

/**
 * The memory the proxy's paths hold, as [PathFootprint] estimates it, for each auth identity and for all of them,
 * against the path budgets: [maxPerIdentity], `proxy.internal.maxPathMBytesPerIdentity`, and [maxTotal],
 * `maxPathMBytes`. The path limits count paths, and a path's labels alone can take 18 KiB, so 20,000 paths of one agent
 * held more than the chart's whole heap (December 4 audit, #4).
 *
 * A registration is checked with [rejection] and then added with [add], under the path map's lock, by
 * [ProxyPathManager], whose `PathCounts` add and release each agent's, and whose `PathEntries` add and release each
 * path's waiting list as it changes, once the registration that changes it is counted. What a path no agent serves is
 * charged ([FreedPaths]) is added unchecked, since the path held more, which goes back first. A metric series is added
 * with [tryAdd] as a scrape of its path first records it ([ProxyMetrics]), and refused once a budget is full: past it,
 * a path's new series aren't recorded, rather than the proxy holding more than its budgets allow, since an agent can
 * have a scrape of each of its paths end in each outcome there is. [release] gives any of them back.
 *
 * With one identity, the agents with no auth identity, or a per-identity budget no smaller than the whole, the whole is
 * the only budget checked and warned of. The proxy warns as an identity's paths, or all of them, reach 80% of a budget,
 * and again only once they've fallen below 70%, as for the path limits.
 *
 * Thread-safe: every call takes its own monitor, a leaf, so the path map's lock and a metric series' may be held around
 * it.
 *
 * @param maxTotal the most every path may hold together, in bytes
 * @param maxPerIdentity the most the paths of one identity may hold, in bytes
 * @param logger the path manager's, which the warnings go to
 */
internal class PathBytes(
  maxTotal: Long,
  maxPerIdentity: Long,
  logger: KLogger,
) : IdentityBytes(
    maxTotal = maxTotal,
    maxPerIdentity = maxPerIdentity,
    logger = logger,
    identityHolder = "the paths of",
    totalHolder = "the proxy's paths",
    setting = "maxPathMBytes",
  ) {
  private val identitiesNearLimit = NearLimitWarnings<String>()
  private val totalNearLimit = NearLimitWarnings<Unit>()

  /**
   * Why [bytes] more for the paths of [identity] would take them past [maxPerIdentity], or every path past [maxTotal],
   * when the same change gives back [identityFreed] of the identity's and [totalFreed] in all; or null when it fits.
   */
  fun rejection(
    identity: String,
    bytes: Long,
    identityFreed: Long = 0L,
    totalFreed: Long = 0L,
  ): Refusal? =
    synchronized(this) {
      fullBudget(identity, bytes, identityFreed, totalFreed)?.let { full ->
        val reason = holds(full, identity)
        Refusal(reason, if (full == Budget.TOTAL) totalFullToAgent else reason)
      }
    }

  /** Why a registration is refused: [reason], for the proxy's log, and [toAgent], without the whole's figures. */
  class Refusal(
    val reason: String,
    val toAgent: String,
  )

  /** Adds [bytes] to what the paths of [identity] hold, whatever the budgets: a registration asks [rejection] first. */
  fun add(
    identity: String,
    bytes: Long,
  ): Unit = synchronized(this) { change(identity, bytes) }

  /**
   * Adds [bytes] for the paths of [identity] if they fit both budgets, and returns whether they did; when they don't,
   * warns, at most once a minute for each identity, with [refused], the line's start, and the budget that is full. A
   * scrape of a full identity's path calls this each time, so the line is built only when it is logged.
   */
  fun tryAdd(
    identity: String,
    bytes: Long,
    refused: () -> String,
  ): Boolean = tryCharge(identity, bytes, refused) == null

  // Warns as [identity]'s paths, or every path, reach 80% of a budget, and again once they've fallen below 70%.
  override fun changed(
    identity: String,
    identityHeld: Long,
    delta: Long,
  ) {
    if (delta < 0) {
      identitiesNearLimit.fell(identity, identityHeld)
      totalNearLimit.fell(Unit, total)
      return
    }
    if (perIdentity && identitiesNearLimit.rose(identity, identityHeld, maxPerIdentity))
      logger.warn { holds(Budget.IDENTITY, identity).replaceFirstChar(Char::uppercaseChar) }
    if (totalNearLimit.rose(Unit, total, maxTotal))
      logger.warn { holds(Budget.TOTAL, identity).replaceFirstChar(Char::uppercaseChar) }
  }

  companion object {
    // Half the heap for the paths, beside the quarter ResultBytes gives the results in flight.
    private const val HEAP_SHARE = 2

    /**
     * The path budgets, in bytes, every path's and one identity's, from [totalMBytes] and [identityMBytes],
     * `maxPathMBytes` and `maxPathMBytesPerIdentity`, when positive, and else from half of [maxHeap], the JVM's max
     * heap, as [IdentityBytes.budgets] works them out for [identityCount] identities.
     */
    fun budgets(
      totalMBytes: Int,
      identityMBytes: Int,
      identityCount: Int,
      maxHeap: Long,
    ): IdentityBytes.Budgets = IdentityBytes.budgets(totalMBytes, identityMBytes, identityCount, maxHeap, HEAP_SHARE)
  }
}

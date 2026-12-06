package io.prometheus.proxy

/**
 * What the results of the scrapes in flight hold, for each auth identity's agents and for all of them, against the
 * in-flight result budgets: [maxPerIdentity], `proxy.internal.maxInFlightResultMBytesPerIdentity`, and [maxTotal],
 * `maxInFlightResultMBytes`. Each in-flight scrape may hold up to `maxZippedContentSizeMBytes` of its result, so the
 * in-flight limit alone let the scrapes hold gigabytes, and one identity's agents, sending their chunks slowly, all of
 * it (December 4 audit, #11).
 *
 * A result is charged as it reaches the proxy, each chunk of a chunked transfer and each whole result, by
 * [ScrapeRequestManager.chargeResult], and given back when its scrape ends. With one identity, the agents with no auth
 * identity, or a per-identity budget no smaller than the whole, the whole is the only budget checked.
 *
 * Thread-safe: every call takes its own monitor, a leaf.
 *
 * @param maxTotal the most every in-flight result may hold together, in bytes
 * @param maxPerIdentity the most the in-flight results from the agents of one identity may hold, in bytes
 */
internal class ResultBytes(
  val maxTotal: Long,
  val maxPerIdentity: Long,
) {
  private val byIdentity = HashMap<String, Long>()
  private var total = 0L

  // Whether an identity's budget is checked at all: not when it is no smaller than the whole's.
  private val perIdentity = maxPerIdentity < maxTotal

  /** What every in-flight result holds. */
  val held: Long get() = synchronized(this) { total }

  /** What the in-flight results from the agents of [identity] hold, empty for agents with no auth identity. */
  fun heldBy(identity: String): Long = synchronized(this) { byIdentity[identity] ?: 0L }

  /**
   * Adds [bytes] for the in-flight results of [identity] if they fit both budgets, and returns null; or, adding
   * nothing, why they don't.
   */
  fun tryAdd(
    identity: String,
    bytes: Long,
  ): String? =
    synchronized(this) {
      val identityHeld = byIdentity[identity] ?: 0L
      when {
        perIdentity && identityHeld + bytes > maxPerIdentity -> {
          "the in-flight results from the agents ${PathCounts.identityDesc(identity)} hold " +
            "${PathBytes.shown(identityHeld)} of the ${PathBytes.shown(maxPerIdentity)} " +
            "proxy.internal.maxInFlightResultMBytesPerIdentity allows"
        }

        total + bytes > maxTotal -> {
          "the in-flight results hold ${PathBytes.shown(total)} of the ${PathBytes.shown(maxTotal)} " +
            "proxy.internal.maxInFlightResultMBytes allows"
        }

        else -> {
          byIdentity[identity] = identityHeld + bytes
          total += bytes
          null
        }
      }
    }

  /** Takes [bytes] off what the in-flight results of [identity] hold. */
  fun release(
    identity: String,
    bytes: Long,
  ) {
    if (bytes == 0L)
      return
    synchronized(this) {
      val identityHeld = (byIdentity[identity] ?: 0L) - bytes
      if (identityHeld > 0) byIdentity[identity] = identityHeld else byIdentity.remove(identity)
      total -= bytes
    }
  }

  companion object {
    // A quarter of the heap for the results in flight, beside the half PathBytes.budgets gives the paths.
    private const val HEAP_SHARE = 4

    /**
     * The budgets from [totalMBytes] and [identityMBytes], `maxInFlightResultMBytes` and
     * `maxInFlightResultMBytesPerIdentity`, when positive; at 0, a quarter of [maxHeap] for every result, and for one
     * identity's, half that with [identityCount] identities, two or more, and else all of it, as for the paths.
     */
    fun of(
      totalMBytes: Int,
      identityMBytes: Int,
      identityCount: Int,
      maxHeap: Long,
    ): ResultBytes =
      PathBytes.budgets(totalMBytes, identityMBytes, identityCount, maxHeap, HEAP_SHARE)
        .let { (total, perIdentity) -> ResultBytes(total, perIdentity) }
  }
}

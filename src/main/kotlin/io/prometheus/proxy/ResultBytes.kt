package io.prometheus.proxy

import io.github.oshai.kotlinlogging.KotlinLogging.logger

/**
 * What the results of the scrapes in flight and their bodies hold, for the paths of each auth identity and for all of
 * them, against the in-flight result budgets: [maxPerIdentity], `proxy.internal.maxInFlightResultMBytesPerIdentity`,
 * and [maxTotal], `maxInFlightResultMBytes`. Each in-flight scrape may hold up to `maxZippedContentSizeMBytes` of its
 * result, so the in-flight limit alone let the scrapes hold gigabytes, and one identity's agents, sending their chunks
 * slowly, all of it (December 4 audit, #11).
 *
 * A result is charged through its scrape's [ScrapeRequestWrapper] as it reaches the proxy, each chunk of a chunked
 * transfer and then the whole result, and given back when its agent's part of the scrape ends. Its body, once decoded,
 * is charged through the scrape's [ScrapeBodies], as it's unzipped, and given back only once the scrape has been
 * answered. Unlike [PathBytes], it doesn't warn as a budget fills, since what the results hold comes and goes with each
 * scrape.
 *
 * Thread-safe: every call takes its own monitor, a leaf.
 *
 * @param maxTotal the most every in-flight result may hold together, in bytes
 * @param maxPerIdentity the most the in-flight results and bodies for the paths of one identity may hold, in bytes
 */
internal class ResultBytes(
  maxTotal: Long,
  maxPerIdentity: Long,
) : IdentityBytes(
    maxTotal = maxTotal,
    maxPerIdentity = maxPerIdentity,
    logger = logger,
    identityHolder = "the in-flight results from",
    totalHolder = "the in-flight results",
    setting = "maxInFlightResultMBytes",
  ) {
  /**
   * Adds [bytes] for the in-flight results of [identity] if they fit both budgets, and returns null; or, adding
   * nothing, why they don't, warning of it at most once a minute for each identity with [refused], the line's start.
   */
  fun tryAdd(
    identity: String,
    bytes: Long,
    refused: () -> String,
  ): String? = synchronized(this) { tryCharge(identity, bytes, refused)?.let { holds(it, identity) } }

  companion object {
    private val logger = logger {}

    // A quarter of the heap for the results in flight, beside the half PathBytes gives the paths.
    private const val HEAP_SHARE = 4

    /**
     * The in-flight result budgets from [totalMBytes] and [identityMBytes], `maxInFlightResultMBytes` and
     * `maxInFlightResultMBytesPerIdentity`, when positive, and else from a quarter of [maxHeap], the JVM's max heap, as
     * [IdentityBytes.budgets] works them out for [identityCount] identities.
     */
    fun of(
      totalMBytes: Int,
      identityMBytes: Int,
      identityCount: Int,
      maxHeap: Long,
    ): ResultBytes =
      budgets(totalMBytes, identityMBytes, identityCount, maxHeap, HEAP_SHARE).let { (total, perIdentity) ->
        ResultBytes(total, perIdentity)
      }
  }
}

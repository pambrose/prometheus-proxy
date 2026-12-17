package io.prometheus.proxy

import io.prometheus.Proxy
import io.prometheus.common.ScrapeResults
import io.prometheus.proxy.ProxyUtils.DecodedContent
import io.prometheus.proxy.ProxyUtils.toDecodedContent
import io.prometheus.proxy.ProxyUtils.unzip

/**
 * What one scrape's bodies hold once decoded, each of its agents' results unzipped, or as the agent sent it plain:
 * charged against the in-flight result budgets, [budget], and held to [maxBytes],
 * `proxy.internal.maxUnzippedContentSizeMBytes`, together, until the scrape has been answered.
 *
 * A result counts against the budgets through its [ScrapeRequestWrapper] while it arrives, at the size it's sent in,
 * gzipped but for a small one, and goes back once its agent's part of the scrape is done. Its body, up to about a
 * thousand times larger once unzipped, is held until the scrape route has merged the agents' bodies and sent the
 * answer, and was held outside every budget, every agent's of a consolidated path (December 16 review, #3). Each body
 * is charged here instead, as it's decoded, to the identity its path was registered under, and given back only once the
 * scrape is answered ([close]), whatever ends it. The merged body and the response's bytes, which the bodies bound,
 * aren't charged again.
 *
 * Thread-safe: every call takes the object's monitor, and then the budget's, a leaf.
 *
 * @param budget the in-flight result budgets, the ones the scrape's results are charged to, since a plain body takes
 *   over its result's charge
 * @param maxBytes the most the scrape's bodies may hold together once decoded
 */
internal class ScrapeBodies(
  private val budget: ResultBytes,
  val maxBytes: Long,
) : AutoCloseable {
  // What the bodies hold, by the identity each was charged to, and together; and whether the scrape has been answered,
  // after which nothing is charged or given back, since close gave it all back. Guarded by this.
  private val held = HashMap<String, Long>()
  private var total = 0L
  private var closed = false

  /**
   * Decodes the body of [results], the result of [scrapeRequest]'s scrape, charging it to the scrape's identity as it
   * grows. A gzipped body is unzipped with its result still charged, as both are held until the scrape's part ends;
   * a plain one is the result's own text, so the result's charge goes back before the body's is taken, rather than
   * counting it twice. Throws [ProxyUtils.ContentTooLargeException] for a body past [maxBytes], alone or with the
   * scrape's others, [RefusedException] for one the budgets refuse, and an [java.io.IOException] for a corrupt one.
   */
  fun decode(
    scrapeRequest: ScrapeRequestWrapper,
    results: ScrapeResults,
  ): DecodedContent =
    decoding(scrapeRequest.identity, scrapeRequest::notKept) { take ->
      if (results.srZipped) {
        results.srContentAsZipped.unzip(maxBytes, take)
      } else {
        scrapeRequest.releaseResult(budget)
        results.srContentAsText.toDecodedContent(maxBytes).also { take(it.byteCount) }
      }
    }

  /**
   * Runs [decode], the decoding of one body, with a function it calls with each part of the body as it decodes it,
   * which charges the part to [identity], and returns what [decode] returns. A part that would take the scrape's bodies
   * past [maxBytes] together throws [ProxyUtils.ContentTooLargeException], and one the budgets refuse throws
   * [RefusedException], saying why; the budgets' warning of it begins with [notKept]. A body whose decoding throws is
   * kept by no one, so what it was charged goes back.
   */
  private fun <T> decoding(
    identity: String,
    notKept: () -> String,
    decode: (take: (Long) -> Unit) -> T,
  ): T {
    var taken = 0L
    var decoded = false
    try {
      return decode { bytes ->
        charge(identity, bytes, notKept)
        taken += bytes
      }.also { decoded = true }
    } finally {
      if (!decoded)
        giveBack(identity, taken)
    }
  }

  // Charges [bytes] more of a body to [identity], unless the scrape has been answered; throws, charging nothing, when
  // they don't fit.
  private fun charge(
    identity: String,
    bytes: Long,
    notKept: () -> String,
  ) {
    synchronized(this) {
      if (closed || bytes <= 0)
        return
      if (total + bytes > maxBytes)
        throw ProxyUtils.ContentTooLargeException(
          "Content size of the path's agents together exceeds limit of $maxBytes bytes",
        )
      budget.tryAdd(identity, bytes, notKept)?.also { throw RefusedException(it) }
      held[identity] = (held[identity] ?: 0L) + bytes
      total += bytes
    }
  }

  // Gives back [bytes] of what [identity]'s bodies hold, unless the scrape has been answered.
  private fun giveBack(
    identity: String,
    bytes: Long,
  ) {
    synchronized(this) {
      if (closed || bytes <= 0)
        return
      budget.release(identity, bytes)
      val left = (held[identity] ?: 0L) - bytes
      if (left > 0) held[identity] = left else held.remove(identity)
      total -= bytes
    }
  }

  /** Gives back what the scrape's bodies hold, once, as it's answered; nothing is charged after. */
  override fun close() {
    synchronized(this) {
      if (closed)
        return
      closed = true
      held.forEach { (identity, bytes) -> budget.release(identity, bytes) }
      held.clear()
      total = 0L
    }
  }

  /** A body the in-flight result budgets refuse, for [reason], what they hold of the budget that is full. */
  class RefusedException(
    reason: String,
  ) : RuntimeException(reason)

  companion object {
    private const val BYTES_PER_MIB = 1024L * 1024L

    /** The bodies of a scrape [proxy] makes, held to its `maxUnzippedContentSizeMBytes`, against its result budgets. */
    fun of(proxy: Proxy): ScrapeBodies =
      ScrapeBodies(
        budget = proxy.scrapeRequestManager.resultBytes,
        maxBytes = proxy.proxyConfigVals.internal.maxUnzippedContentSizeMBytes * BYTES_PER_MIB,
      )
  }
}

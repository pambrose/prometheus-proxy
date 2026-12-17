package io.prometheus.proxy

import io.prometheus.Proxy
import io.prometheus.common.ScrapeResults
import io.prometheus.proxy.ProxyUtils.DecodedContent
import io.prometheus.proxy.ProxyUtils.toDecodedContent
import io.prometheus.proxy.ProxyUtils.unzip
import io.prometheus.proxy.relay.RelayFootprint

/**
 * What one scrape's bodies hold once decoded, each of its agents' results unzipped, or as the agent sent it plain:
 * charged against the in-flight result budgets, [budget], and held to [maxBytes],
 * `proxy.internal.maxUnzippedContentSizeMBytes`, together, until the scrape has been answered.
 *
 * A result counts against the budgets through its [ScrapeRequestWrapper] while it arrives, at the size it's sent in,
 * gzipped but for a small one, and goes back once its agent's part of the scrape is done. Its body, up to about a
 * thousand times larger once unzipped, is held until the scrape route has merged the agents' bodies and sent the
 * answer, and was held outside every budget, every agent's of a consolidated path (December 16 review, #3). Each body
 * is charged here instead, as it's decoded, to the identity its path was registered under, for what its text holds as
 * [RelayFootprint.text] counts it, two bytes a character past Latin-1, and given back only once the scrape is answered
 * ([close]), whatever ends it. [maxBytes] counts the bodies' bytes, as the setting always has. The merged body and the
 * response's bytes, which the bodies bound, aren't charged again, nor is the buffer a body is unzipped into, up to
 * twice the body until its text is made.
 *
 * Thread-safe: every call takes the object's monitor, and then the budget's, a leaf; a plain body's handover takes its
 * result's lock first ([ScrapeRequestWrapper.handOverResult]).
 *
 * @param budget the in-flight result budgets, the ones the scrape's results are charged to, since a plain body takes
 *   over its result's charge
 * @param maxBytes the most bytes the scrape's bodies may hold together once decoded
 */
internal class ScrapeBodies(
  private val budget: ResultBytes,
  val maxBytes: Long,
) : AutoCloseable {
  // What the bodies hold of the budgets, by the identity each was charged to; their bytes together, which maxBytes
  // bounds; and whether the scrape has been answered, after which nothing is charged or given back, since close gave it
  // all back. Guarded by this.
  private val held = HashMap<String, Long>()
  private var totalBytes = 0L
  private var closed = false

  /**
   * Decodes the body of [results], the result of [scrapeRequest]'s scrape, charging it to the scrape's identity as it
   * grows. A gzipped body is unzipped with its result still charged, as both are held until the scrape's part ends;
   * a plain one is the result's own text, so it takes over the result's charge ([ScrapeRequestWrapper.handOverResult])
   * rather than counting it twice. Throws [ProxyUtils.ContentTooLargeException] for a body past [maxBytes], alone or
   * with the scrape's others, [RefusedException] for one the budgets refuse, and an [java.io.IOException] for a corrupt
   * one.
   */
  fun decode(
    scrapeRequest: ScrapeRequestWrapper,
    results: ScrapeResults,
  ): DecodedContent =
    if (results.srZipped)
      unzipped(scrapeRequest, results.srContentAsZipped)
    else
      plain(scrapeRequest, results.srContentAsText)

  // Unzips [zipped], charging each part as it's decoded, and then what its text holds past its bytes, which a string
  // past Latin-1 does, holding two bytes a character; a body whose decoding throws is kept by no one, so what it was
  // charged goes back.
  private fun unzipped(
    scrapeRequest: ScrapeRequestWrapper,
    zipped: ByteArray,
  ): DecodedContent {
    val identity = scrapeRequest.identity
    var takenBytes = 0L
    var takenHeld = 0L
    var kept = false
    try {
      val decoded =
        zipped.unzip(maxBytes) { bytes ->
          charge(identity, bytes = bytes, held = bytes, notKept = scrapeRequest::notKept)
          takenBytes += bytes
          takenHeld += bytes
        }
      val more = (RelayFootprint.text(decoded.text) - takenHeld).coerceAtLeast(0L)
      charge(identity, bytes = 0L, held = more, notKept = scrapeRequest::notKept)
      takenHeld += more
      kept = true
      return decoded
    } finally {
      if (!kept)
        giveBack(identity, takenBytes, takenHeld)
    }
  }

  // [text], a plain body, which takes over what its result holds of the budgets, in one change to them.
  private fun plain(
    scrapeRequest: ScrapeRequestWrapper,
    text: String,
  ): DecodedContent {
    val decoded = text.toDecodedContent(maxBytes)
    scrapeRequest.handOverResult { resultHeld ->
      charge(
        identity = scrapeRequest.identity,
        bytes = decoded.byteCount,
        held = RelayFootprint.text(text),
        notKept = scrapeRequest::notKept,
        handedOver = resultHeld,
      )
    }
    return decoded
  }

  // Charges [identity] for [held] more of the budgets, less [handedOver], what a result held of them for the same text
  // and now hands over, and counts [bytes] more against maxBytes; returns whether it did, not once the scrape has been
  // answered. Throws, changing nothing, when they don't fit.
  private fun charge(
    identity: String,
    bytes: Long,
    held: Long,
    notKept: () -> String,
    handedOver: Long = 0L,
  ): Boolean {
    synchronized(this) {
      if (closed)
        return false
      if (totalBytes + bytes > maxBytes)
        throw ProxyUtils.ContentTooLargeException(
          "Content size of the path's agents together exceeds limit of $maxBytes bytes",
        )
      val more = held - handedOver
      if (more > 0)
        budget.tryAdd(identity, more, notKept)?.also { throw RefusedException(it) }
      else if (more < 0)
        budget.release(identity, -more)
      this.held[identity] = (this.held[identity] ?: 0L) + held
      totalBytes += bytes
      return true
    }
  }

  // Gives back [bytes] and [held] of what [identity]'s bodies hold, unless the scrape has been answered.
  private fun giveBack(
    identity: String,
    bytes: Long,
    held: Long,
  ) {
    synchronized(this) {
      if (closed)
        return
      budget.release(identity, held)
      val left = (this.held[identity] ?: 0L) - held
      if (left > 0) this.held[identity] = left else this.held.remove(identity)
      totalBytes -= bytes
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
      totalBytes = 0L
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

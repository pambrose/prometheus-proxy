package io.prometheus.proxy

import io.prometheus.Proxy
import io.prometheus.common.ScrapeResults
import io.prometheus.common.Utils.BYTES_PER_MIB
import io.prometheus.proxy.ProxyUtils.DecodedContent
import io.prometheus.proxy.ProxyUtils.toDecodedContent
import io.prometheus.proxy.ProxyUtils.unzip
import io.prometheus.proxy.relay.RelayFootprint
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
 * [RelayFootprint.text] counts it, two bytes a character past Latin-1, or, for a protobuf body, for its bytes, and
 * given back only once the scrape is answered ([close]), whatever ends it. [maxBytes] counts the bodies' bytes, as the
 * setting always has. The merged body and the response's bytes, which the bodies bound, aren't charged again, nor is
 * the buffer a body is unzipped into, up to twice the body until its text is made.
 *
 * The bodies are decoded one at a time, in the order they come, so each is held to what those before it left, and one
 * that's refused has given back what it took before the next begins. Decoded at once, each took room from the others
 * while it grew, and a body that fits was refused for one that didn't.
 *
 * Thread-safe: every call takes the object's monitor, and then the budget's, a leaf; a plain body's handover takes its
 * result's lock first ([ScrapeRequestWrapper.handOverResult]). A body waits for its turn without holding its thread.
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

  // Held by the body being decoded; see the class.
  private val decoding = Mutex()

  /**
   * Decodes the body of [results], the result of [scrapeRequest]'s scrape, once those before it have been, charging it
   * to the scrape's identity as it grows. A gzipped body is unzipped with its result still charged, as both are held
   * until the scrape's part ends; a plain one is the result's own text, so it takes over the result's charge
   * ([ScrapeRequestWrapper.handOverResult]) rather than counting it twice. A gzipped body that is [binary], protobuf,
   * is decoded to its bytes, not to text; an agent sends one gzipped whatever its size. Throws
   * [ProxyUtils.ContentTooLargeException] for a body past [maxBytes], alone or with the scrape's others,
   * [RefusedException] for one the budgets refuse, and an [java.io.IOException] for a corrupt one.
   */
  suspend fun decode(
    scrapeRequest: ScrapeRequestWrapper,
    results: ScrapeResults,
    binary: Boolean,
  ): DecodedContent =
    decoding.withLock {
      if (results.srZipped)
        unzipped(scrapeRequest, results.srContentAsZipped, binary)
      else
        plain(scrapeRequest, results.srContentAsText)
    }

  // Unzips [zipped], charging each part as it's decoded, and then what its text holds past its bytes, which a string
  // past Latin-1 does, holding two bytes a character, and a [binary] body, with no text, never does; a body whose
  // decoding throws is kept by no one, so what it was charged goes back: its parts, since the charge for the rest
  // either fits or changes nothing.
  private fun unzipped(
    scrapeRequest: ScrapeRequestWrapper,
    zipped: ByteArray,
    binary: Boolean,
  ): DecodedContent {
    var taken = 0L
    var kept = false
    try {
      val decoded =
        zipped.unzip(maxBytes, binary) { bytes ->
          charge(scrapeRequest, bytes = bytes, held = bytes)
          taken += bytes
        }
      charge(scrapeRequest, bytes = 0L, held = (RelayFootprint.text(decoded.text) - taken).coerceAtLeast(0L))
      kept = true
      return decoded
    } finally {
      if (!kept)
        giveBack(scrapeRequest.identity, taken)
    }
  }

  // [text], a plain body, which takes over what its result holds of the budgets, in one change to them.
  private fun plain(
    scrapeRequest: ScrapeRequestWrapper,
    text: String,
  ): DecodedContent {
    val decoded = text.toDecodedContent(maxBytes)
    // Measured before the result's lock is taken, so the lock isn't held for a pass over the whole body
    val held = RelayFootprint.text(text)
    scrapeRequest.handOverResult { resultHeld ->
      charge(scrapeRequest, bytes = decoded.byteCount, held = held, handedOver = resultHeld)
    }
    return decoded
  }

  // Charges [scrapeRequest]'s identity for [held] more of the budgets, less [handedOver], what a result held of them
  // for the same text and now hands over, and counts [bytes] more against maxBytes; returns whether it did, not once
  // the scrape has been answered. Throws, changing nothing, when they don't fit.
  private fun charge(
    scrapeRequest: ScrapeRequestWrapper,
    bytes: Long,
    held: Long,
    handedOver: Long = 0L,
  ): Boolean {
    val identity = scrapeRequest.identity
    synchronized(this) {
      if (closed)
        return false
      if (totalBytes + bytes > maxBytes)
        throw ProxyUtils.ContentTooLargeException(
          "Content size of the path's agents together exceeds limit of $maxBytes bytes",
        )
      val more = held - handedOver
      if (more > 0)
        budget.tryAdd(identity, more, scrapeRequest::notKept)?.also { throw RefusedException(it) }
      else if (more < 0)
        budget.release(identity, -more)
      this.held[identity] = (this.held[identity] ?: 0L) + held
      totalBytes += bytes
      return true
    }
  }

  // Gives back [bytes] of what [identity]'s bodies hold, of the budgets and against maxBytes alike, unless the scrape
  // has been answered.
  private fun giveBack(
    identity: String,
    bytes: Long,
  ) {
    synchronized(this) {
      if (closed)
        return
      budget.release(identity, bytes)
      val left = (held[identity] ?: 0L) - bytes
      if (left > 0) held[identity] = left else held.remove(identity)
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
    /** The bodies of a scrape [proxy] makes, held to its `maxUnzippedContentSizeMBytes`, against its result budgets. */
    fun of(proxy: Proxy): ScrapeBodies =
      ScrapeBodies(
        budget = proxy.scrapeRequestManager.resultBytes,
        maxBytes = proxy.proxyConfigVals.internal.maxUnzippedContentSizeMBytes * BYTES_PER_MIB,
      )
  }
}

package io.prometheus.proxy

// The two steps of a chunked transfer that race its scrape's handler, which stops tracking the scrape and then removes
// its transfer. Neither side takes a lock, so the order of each step is what keeps a transfer from outliving its scrape
// (November #13). Top-level, so ProxyServiceImpl's chunked-response reader and ChunkedTransferLifetimeLincheckTest,
// which model-checks them against the handler's removal, run the same code.

/** What became of the transfer a chunked header opened ([openTransfer]). */
internal enum class TransferOpening {
  /** Stored, its scrape still tracked once it was. */
  OPENED,

  /** Not stored: a transfer for the scrape was already under way, and is kept. */
  ALREADY_OPEN,

  /** Stored as the scrape's handler returned, and removed again here. */
  DROPPED,

  /** Stored as the scrape's handler returned, and removed by the handler. */
  REMOVED_BY_HANDLER,
}

/** What became of a chunk of a transfer under way ([keepChunk]). */
internal enum class ChunkKeeping {
  /** Its scrape is tracked, and the chunk was charged to the in-flight result budgets, to be kept. */
  KEPT,

  /** Its scrape has ended, and its transfer was removed here. */
  SCRAPE_ENDED,

  /** Not kept: the budgets refused it, which failed the scrape, or the scrape's handler removed the transfer first. */
  REFUSED,
}

/**
 * Stores [context], the transfer a chunked header opens for [scrapeId], and then checks that [scrapes] still tracks the
 * scrape. The handler stops tracking it before removing its transfer, so if it returned in between, one of the two
 * removes the transfer.
 */
internal fun AgentContextManager.openTransfer(
  scrapes: ScrapeRequestManager,
  scrapeId: Long,
  context: ChunkedContext,
): TransferOpening =
  when {
    !putChunkedContext(scrapeId, context) -> TransferOpening.ALREADY_OPEN
    scrapes.containsScrapeRequest(scrapeId) -> TransferOpening.OPENED
    removeChunkedContext(scrapeId, context) -> TransferOpening.DROPPED
    else -> TransferOpening.REMOVED_BY_HANDLER
  }

/**
 * Charges [bytes], a chunk of [context], [scrapeId]'s transfer, before it's kept, if [scrapes] still tracks the scrape.
 * When it doesn't, its handler has returned and nobody awaits the result; when the chunk doesn't fit the budgets, the
 * scrape has failed (December 4 audit, #11). Either way the transfer is removed, unless the handler got to it first.
 */
internal fun AgentContextManager.keepChunk(
  scrapes: ScrapeRequestManager,
  scrapeId: Long,
  context: ChunkedContext,
  bytes: Int,
): ChunkKeeping {
  val wrapper = scrapes.getScrapeRequest(scrapeId)
  return when {
    wrapper != null && scrapes.chargeChunk(wrapper, bytes.toLong()) -> ChunkKeeping.KEPT
    removeChunkedContext(scrapeId, context) && wrapper == null -> ChunkKeeping.SCRAPE_ENDED
    else -> ChunkKeeping.REFUSED
  }
}

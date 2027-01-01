package io.prometheus.proxy

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.common.AgentValues.truncate
import io.prometheus.common.Utils.sanitizeUrl
import io.prometheus.common.Utils.sanitizeUrlsInText
import io.prometheus.grpc.ChunkedScrapeResponse
import io.prometheus.grpc.ScrapeResponse

/**
 * Cuts the strings of a scrape result an agent sends, whole or as a chunked transfer's header, to
 * [MAX_RESULT_FIELD_LENGTH] characters each: its agent ID, URL, failure reason, and content type. gRPC's 4 MiB message
 * limit was their only bound, so an agent's content type of megabytes reached the scrape's response header (November 26
 * #38), and each transfer could hold up to 4 MiB of header besides its chunks while it lasted (November #13). A real
 * one is far shorter, so they are cut rather than refused.
 *
 * The login and query values are masked in the URL, and in any the failure reason quotes, as they are in a target's URL
 * as its path registers: the agent masked them too, but an older one leaves some logins as they are.
 */
internal object ResultFields {
  private val logger = logger {}

  /**
   * The most characters the proxy keeps of each string in a scrape result. A fixed bound, not
   * `proxy.internal.maxTargetUrlLength`: it caps what a transfer holds while it lasts, so a limit an operator can turn
   * off mustn't lift it. A result's strings are cut again where they're shown; see [ScrapeDispatch].
   */
  const val MAX_RESULT_FIELD_LENGTH = 4096

  // A result's strings, whether it's sent whole or its header leads its chunks
  private data class Strings(
    val agentId: String,
    val url: String,
    val failureReason: String,
    val contentType: String,
  ) {
    // These as the proxy keeps them: masked first, since a cut can leave the start of a login without the "@" that
    // tells it is one.
    fun bounded() =
      Strings(
        agentId = cut(agentId),
        url = cut(sanitizeUrl(url)),
        failureReason = cut(sanitizeUrlsInText(failureReason)),
        contentType = cut(contentType),
      )
  }

  /** [response] with each of its strings but its body bounded: cut, and the logins in it masked. */
  fun boundedResponse(response: ScrapeResponse): ScrapeResponse {
    val sent = with(response) { Strings(agentId, url, failureReason, contentType) }
    val kept = sent.bounded()
    if (kept == sent) return response
    logger.debug { "Cut or masked the strings of the scrape result for scrapeId: ${response.scrapeId}" }
    return response.toBuilder()
      .setAgentId(kept.agentId)
      .setUrl(kept.url)
      .setFailureReason(kept.failureReason)
      .setContentType(kept.contentType)
      .build()
  }

  /** [response] with each string in its header bounded, as [boundedResponse] bounds a result's. */
  fun boundedHeader(response: ChunkedScrapeResponse): ChunkedScrapeResponse {
    val header = response.header
    val sent = with(header) { Strings(headerAgentId, headerUrl, headerFailureReason, headerContentType) }
    val kept = sent.bounded()
    if (kept == sent) return response
    logger.debug { "Cut or masked the strings of the chunked header for scrapeId: ${header.headerScrapeId}" }
    return response.toBuilder()
      .setHeader(
        header.toBuilder()
          .setHeaderAgentId(kept.agentId)
          .setHeaderUrl(kept.url)
          .setHeaderFailureReason(kept.failureReason)
          .setHeaderContentType(kept.contentType),
      ).build()
  }

  private fun cut(value: String) = truncate(value, MAX_RESULT_FIELD_LENGTH)
}

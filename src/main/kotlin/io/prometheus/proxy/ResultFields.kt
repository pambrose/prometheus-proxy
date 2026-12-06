package io.prometheus.proxy

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.common.AgentValues.truncate
import io.prometheus.grpc.ChunkedScrapeResponse
import io.prometheus.grpc.ScrapeResponse

/**
 * Cuts the strings of a scrape result an agent sends, whole or as a chunked transfer's header, to
 * [MAX_RESULT_FIELD_LENGTH] characters each: its agent ID, URL, failure reason, and content type. gRPC's 4 MiB message
 * limit was their only bound, so an agent's content type of megabytes reached the scrape's response header (November 26
 * #38), and each transfer could hold up to 4 MiB of header besides its chunks while it lasted (November #13). A real
 * one is far shorter, so they are cut rather than refused.
 */
internal object ResultFields {
  private val logger = logger {}

  /**
   * The most characters the proxy keeps of each string in a scrape result. A fixed bound, not
   * `proxy.internal.maxTargetUrlLength`: it caps what a transfer holds while it lasts, so a limit an operator can turn
   * off mustn't lift it. A result's strings are cut again where they're shown; see [ScrapeDispatch].
   */
  const val MAX_RESULT_FIELD_LENGTH = 4096

  /** [response] with each of its strings but its body cut to [MAX_RESULT_FIELD_LENGTH] characters. */
  fun boundedResponse(response: ScrapeResponse): ScrapeResponse {
    if (!anyTooLong(response.agentId, response.url, response.failureReason, response.contentType))
      return response
    logger.debug {
      "Cut the scrape result for scrapeId: ${response.scrapeId} to $MAX_RESULT_FIELD_LENGTH characters a field"
    }
    return response.toBuilder()
      .setAgentId(cut(response.agentId))
      .setUrl(cut(response.url))
      .setFailureReason(cut(response.failureReason))
      .setContentType(cut(response.contentType))
      .build()
  }

  /** [response] with each string in its header cut to [MAX_RESULT_FIELD_LENGTH] characters. */
  fun boundedHeader(response: ChunkedScrapeResponse): ChunkedScrapeResponse {
    val header = response.header
    if (!anyTooLong(header.headerAgentId, header.headerUrl, header.headerFailureReason, header.headerContentType))
      return response
    logger.debug {
      "Cut the chunked header for scrapeId: ${header.headerScrapeId} to $MAX_RESULT_FIELD_LENGTH characters a field"
    }
    return response.toBuilder()
      .setHeader(
        header.toBuilder()
          .setHeaderAgentId(cut(header.headerAgentId))
          .setHeaderUrl(cut(header.headerUrl))
          .setHeaderFailureReason(cut(header.headerFailureReason))
          .setHeaderContentType(cut(header.headerContentType)),
      ).build()
  }

  // Whether any of [fields] is longer than MAX_RESULT_FIELD_LENGTH characters.
  private fun anyTooLong(vararg fields: String) = fields.any { it.length > MAX_RESULT_FIELD_LENGTH }

  private fun cut(value: String) = truncate(value, MAX_RESULT_FIELD_LENGTH)
}

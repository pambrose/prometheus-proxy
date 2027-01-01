package io.prometheus.proxy

import io.prometheus.common.AgentValues.truncate
import io.prometheus.common.Utils.sanitizeUrl
import io.prometheus.common.Utils.sanitizeUrlsInText
import io.prometheus.grpc.ChunkedScrapeResponse
import io.prometheus.grpc.ScrapeResponse
import io.prometheus.grpc.copy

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
  /**
   * The most characters the proxy keeps of each string in a scrape result. A fixed bound, not
   * `proxy.internal.maxTargetUrlLength`: it caps what a transfer holds while it lasts, so a limit an operator can turn
   * off mustn't lift it. A result's strings are cut again where they're shown; see [ScrapeDispatch].
   */
  const val MAX_RESULT_FIELD_LENGTH = 4096

  // Masked first, since a cut can leave the start of a login without the "@" that tells it is one
  private fun boundedUrl(url: String) = cut(sanitizeUrl(url))

  private fun boundedReason(reason: String) = cut(sanitizeUrlsInText(reason))

  /** [response] with each of its strings but its body bounded: cut, and the logins in it masked. */
  fun boundedResponse(response: ScrapeResponse): ScrapeResponse =
    response.copy {
      agentId = cut(agentId)
      url = boundedUrl(url)
      failureReason = boundedReason(failureReason)
      contentType = cut(contentType)
    }

  /** [response] with each string in its header bounded, as [boundedResponse] bounds a result's. */
  fun boundedHeader(response: ChunkedScrapeResponse): ChunkedScrapeResponse =
    response.copy {
      header =
        header.copy {
          headerAgentId = cut(headerAgentId)
          headerUrl = boundedUrl(headerUrl)
          headerFailureReason = boundedReason(headerFailureReason)
          headerContentType = cut(headerContentType)
        }
    }

  private fun cut(value: String) = truncate(value, MAX_RESULT_FIELD_LENGTH)
}

package io.prometheus.proxy

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.ktor.http.isSuccess
import io.prometheus.Proxy
import io.prometheus.Proxy.ScrapeWarning
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.Exposition
import io.prometheus.common.warnThrottled

/**
 * Keeps an answer that would spoil the others out of a consolidated path's merge.
 *
 * A web page or JSON would be joined as text, and Prometheus could parse none of the path's metrics. An OpenMetrics
 * body that was cut short would pass for whole, since the merge ends with a `# EOF` line if any body did, and
 * Prometheus would store the number it was cut in.
 *
 * Such an answer fails its agent's part of the scrape, as any the proxy can't use does
 * ([ProxyFailure.INVALID_RESPONSE]), so the metrics, the dashboard, and the trace say which agent's it was, and why.
 * The path serves the other agents' metrics, or fails when none has any. Its body, decoded by then, still takes its
 * share of what the scrape's bodies may hold together ([ScrapeBodies]).
 *
 * A path's only agent is never checked: its answer goes to Prometheus as it is, which refuses a page or a cut body
 * itself.
 *
 * @see ScrapeDispatch.mergeResponseResults
 */
internal object MergeCheck {
  private val logger = logger {}

  /**
   * [response], an agent's answer to [scrapeRequest] for [path], when it can be merged, or already failed, and
   * otherwise the failure in its place, warned of once a minute for the path and agent, since the path's `up` stays 1.
   */
  fun checked(
    proxy: Proxy,
    path: String,
    scrapeRequest: ScrapeRequestWrapper,
    response: ScrapeRequestResponse,
  ): ScrapeRequestResponse {
    val problem = problemOf(response, scrapeRequest.scrapeResults?.srContentType.orEmpty()) ?: return response
    val agentContext = scrapeRequest.agentContext
    logger.warnThrottled(proxy.scrapeWarnings[ScrapeWarning.LEFT_OUT], "$path ${agentContext.agentId}") {
      "Leaving the answer of agentId ${agentContext.agentId} (${shownValue(agentContext.agentName)}) out of " +
        "/${ProxyPathManager.shownPath(path)}: it's $problem"
    }
    return ScrapeRequestResponse(
      statusCode = ProxyFailure.INVALID_RESPONSE.statusCode,
      failureReason = "Left out of the path's answer: it's $problem",
      url = response.url,
      updateMsg = ProxyFailure.INVALID_RESPONSE.label,
      fetchDuration = response.fetchDuration,
    )
  }

  // What keeps [response] out of the merge, as a log line says it, or null for nothing. A page is known by the type its
  // target gave it, [sentContentType], since the proxy serves any but the exposition formats as text/plain.
  private fun problemOf(
    response: ScrapeRequestResponse,
    sentContentType: String,
  ): String? =
    when {
      !response.statusCode.isSuccess() -> {
        null
      }

      Exposition.isPage(sentContentType, response.contentText) -> {
        "a page (${shownValue(sentContentType.substringBefore(';').trim())}), not metrics"
      }

      response.isIn(ScrapeDispatch.OPEN_METRICS) && !Exposition.hasEofLine(response.contentText) -> {
        "OpenMetrics without the ${Exposition.EOF_MARKER} line that ends it, as an answer cut short is"
      }

      else -> {
        null
      }
    }
}

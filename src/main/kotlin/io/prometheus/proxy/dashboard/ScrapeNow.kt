package io.prometheus.proxy.dashboard

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.ktor.http.HttpStatusCode
import io.prometheus.Proxy
import io.prometheus.common.AgentValues.segmentProblem
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.dashboard.RawScrape
import io.prometheus.common.dashboard.ScrapeNowLimits
import io.prometheus.common.dashboard.ScrapeNowResult
import io.prometheus.common.dashboard.ScrapeNowResult.Done
import io.prometheus.common.dashboard.ScrapeNowResult.Refused
import io.prometheus.common.dashboard.ScrapeSummary
import io.prometheus.proxy.ActivityKind
import io.prometheus.proxy.ProxyPathManager
import io.prometheus.proxy.ProxyPathManager.AgentContextInfo
import io.prometheus.proxy.ScrapeBodies
import io.prometheus.proxy.ScrapeDispatch
import io.prometheus.proxy.ScrapeHeaders
import io.prometheus.proxy.ScrapeOrigin
import io.prometheus.proxy.ScrapeRequestResponse
import io.prometheus.proxy.ScrapeSpec
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The dashboard's scrape-now: one scrape of a path, made at once through the code a Prometheus scrape takes, so its
 * result is what Prometheus would get. A consolidated path is scraped from every agent and merged, as Prometheus sees
 * it.
 *
 * A scrape-now leaves no trace in what the proxy reports: not in its scrape metrics, the path's History, or the agent's
 * recent scrapes, which stay a record of Prometheus's own scrapes. It goes in the activity feed and the log instead,
 * with the address it came from, so a scrape no one at Prometheus asked for can be traced to a browser. The agent is
 * told the dashboard asked for it ([ScrapeOrigin.DASHBOARD]), so it counts it in `agent_dashboard_scrapes_total` rather
 * than its own scrape metrics; an agent older than that field can't tell, and counts it as Prometheus's.
 *
 * Bounded, so clicks can't take the in-flight slots Prometheus's scrapes need: within [ScrapeNowLimits], and each agent
 * is waited on for at most [TIMEOUT] and a grace, the timeout the agent is told too.
 *
 * @param submit how a path's agents are scraped, and their answers summarized; the real scrape unless a test stands in
 *   for it, whose bodies count against the in-flight result budgets until they've been merged and summarized
 *   ([summarized]), the limits bounding how many it holds
 */
internal class ScrapeNow(
  private val proxy: Proxy,
  timeSource: TimeSource = TimeSource.Monotonic,
  private val submit: suspend (AgentContextInfo, String) -> ScrapeSummary = { info, key ->
    summarized(key, ScrapeBodies.of(proxy)) { ScrapeDispatch.submitScrapeRequests(info, proxy, scrapeOf(key), it) }
  },
) {
  private val limits = ScrapeNowLimits(timeSource)

  /** Scrapes [path] for a browser at [client], unless the path or the limits refuse it. */
  suspend fun scrape(
    path: String,
    client: String,
  ): ScrapeNowResult {
    // One leading slash dropped, as the agent drops it. No path the proxy registers has a slash left after that
    // (AgentValues.segmentProblem), so one that does is refused before the path manager's lookup, which drops another:
    // "//orders" scraped orders, outside its cooldown, and named //orders in the feed and the panel.
    val key = ProxyPathManager.pathKey(path)
    val shown = ProxyPathManager.shownPath(key)
    val info = if (segmentProblem(key) == null) proxy.pathManager.getAgentContextInfo(key) else null
    return when {
      !proxy.isRunning -> Refused(HttpStatusCode.ServiceUnavailable, "The proxy isn't running")
      info == null -> Refused(HttpStatusCode.NotFound, "/$shown isn't registered")
      info.isNotValid() -> Refused(HttpStatusCode.ServiceUnavailable, "/$shown has no agent connected")
      else -> limits.within(key, shown) { scraped(Request(info, key, client)) }
    }
  }

  // One scrape-now under way: the path's agents, its key, and the browser that asked for it.
  private class Request(
    val info: AgentContextInfo,
    val key: String,
    val client: String,
  )

  private suspend fun scraped(request: Request): ScrapeNowResult =
    Done(submit(request.info, request.key)).also { record(request, it.summary) }

  private fun record(
    request: Request,
    summary: ScrapeSummary,
  ) {
    val status = summary.statusCode.value
    // As the agent's dashboard logs its own, and no more than the limits let through.
    logger.info {
      "Dashboard scrape of /${ProxyPathManager.shownPath(request.key)} from ${request.client}: " +
        "$status ${shownValue(summary.outcome)} in ${summary.durationMillis} ms"
    }
    proxy.activityLog?.record(
      ActivityKind.SCRAPED_NOW,
      request.info.agentContexts.firstOrNull(),
      request.key,
      "$status ${summary.outcome} in ${summary.durationMillis} ms, from ${request.client}",
      // A burst of a browser's scrapes is one line only while they end alike: a failure never folds into a success.
      group = "$status ${request.client}",
    )
  }

  companion object {
    private val logger = logger {}

    // How long a scrape-now waits for its target, which the agent is told; the grace covers the agent's answer.
    private val TIMEOUT = 10.seconds
    private val TIMEOUT_GRACE = 5.seconds

    // Text, whatever Prometheus negotiates, since the panel shows the body.
    private val HEADERS = ScrapeHeaders(accept = "text/plain", scrapeTimeout = TIMEOUT)

    // The scrape a scrape-now of [path] makes: no query, and marked as the dashboard's, so the agent leaves it out of
    // the scrape metrics it reports to Prometheus.
    internal fun scrapeOf(path: String) =
      ScrapeSpec(path, headers = HEADERS, timeout = TIMEOUT + TIMEOUT_GRACE, origin = ScrapeOrigin.DASHBOARD)

    // The summary of a scrape-now of [key] whose agents [scrape] asks, holding their bodies in [bodies], which counts
    // them against the in-flight result budgets until the merge that summarizes them is done, as the scrape route holds
    // them until it has answered.
    internal suspend fun summarized(
      key: String,
      bodies: ScrapeBodies,
      scrape: suspend (ScrapeBodies) -> List<ScrapeRequestResponse>,
    ): ScrapeSummary = bodies.use { ScrapeSummary.of(key, scrape(it)) }
  }
}

/**
 * What a scrape-now of [path] found, from its [responses], one per agent of the path, merged as the scrape route merges
 * them for Prometheus, so the panel shows what Prometheus would have got: the slowest agent's duration, the agents'
 * bytes together, and the first agent's failure reason.
 */
internal fun ScrapeSummary.Companion.of(
  path: String,
  responses: List<ScrapeRequestResponse>,
): ScrapeSummary {
  val merged = ScrapeDispatch.mergeResponseResults(responses)
  return ScrapeSummary.of(
    RawScrape(
      path = path,
      statusCode = merged.statusCode,
      outcome = merged.updateMsgs.distinct().joinToString(", "),
      duration = responses.maxOf { it.fetchDuration },
      bytes = responses.sumOf { it.byteCount },
      contentType = merged.contentType.withoutParameters().toString(),
      text = merged.contentText,
      failure = responses.firstOrNull { it.failureReason.isNotEmpty() }?.failureReason.orEmpty(),
    ),
  )
}

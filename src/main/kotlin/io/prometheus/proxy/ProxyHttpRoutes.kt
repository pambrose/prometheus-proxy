package io.prometheus.proxy

import brave.Span
import com.pambrose.common.util.ensureLeadingSlash
import com.pambrose.common.util.runCatchingCancellable
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.ktor.http.ContentType
import io.ktor.http.ContentType.Text
import io.ktor.http.HttpStatusCode
import io.ktor.http.RequestConnectionPoint
import io.ktor.http.URLDecodeException
import io.ktor.http.decodeURLPart
import io.ktor.http.formUrlEncode
import io.ktor.http.isSuccess
import io.ktor.http.withCharset
import io.ktor.server.plugins.origin
import io.ktor.server.request.path
import io.ktor.server.routing.Routing
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.prometheus.Proxy
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.ScrapeTracing.Companion.SCRAPE_SPAN
import io.prometheus.common.ScrapeTracing.Companion.TAG_PATH
import io.prometheus.common.ScrapeTracing.Companion.endedAs
import io.prometheus.common.ScrapeTracing.Companion.traced
import io.prometheus.common.Utils.sanitizeQueryParams
import io.prometheus.proxy.ProxyConstants.FAVICON_FILENAME
import io.prometheus.proxy.ProxyUtils.incrementScrapeRequestCount
import io.prometheus.proxy.ProxyUtils.respondWith
import io.prometheus.proxy.ScrapeDispatch.MAX_SHOWN_RESULT_CHARS
import kotlin.time.TimeMark
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

/**
 * HTTP routing logic for the proxy's Ktor server.
 *
 * Defines the routes that handle incoming Prometheus scrape requests and service discovery.
 * For each scrape request, resolves the path to one or more [AgentContext] instances, scrapes them
 * through [ScrapeDispatch], which sends the scrape through each agent's gRPC stream and merges the
 * answers of consolidated agents, and records the outcome: the scrape metrics, the `/debug` activity
 * line, and the dashboard's scrape record and event. Only the route records, so the dashboard's
 * scrape-now, which scrapes through [ScrapeDispatch] too, leaves no trace in what the proxy reports.
 *
 * @see ProxyHttpService
 * @see ProxyPathManager
 * @see ScrapeDispatch
 * @see AgentContext
 */
internal object ProxyHttpRoutes {
  private val logger = logger {}

  // Prometheus hung up before the agent answered, usually because its scrape timeout is shorter than the proxy's.
  internal const val CLIENT_CANCELLED_LABEL = "client_cancelled"

  // The scrape threw, and the client got a 500.
  internal const val INTERNAL_ERROR_LABEL = "internal_error"

  // nginx's non-standard 499 (Client Closed Request): the client left, so no status ever reached it.
  private val CLIENT_CLOSED_REQUEST = HttpStatusCode(499, "Client Closed Request")

  fun Routing.handleRequests(proxy: Proxy) {
    handleServiceDiscoveryEndpoint(proxy)
    handleClientRequests(proxy)
  }

  private fun Routing.handleServiceDiscoveryEndpoint(proxy: Proxy) {
    if (proxy.options.sdEnabled) {
      val sdPath = proxy.options.sdPath.ensureLeadingSlash()
      logger.info { "Adding $sdPath service discovery endpoint" }
      get(sdPath) {
        call.respondWith(proxy.serviceDiscoveryText(), ContentType.Application.Json.withCharset(Charsets.UTF_8))
      }
    } else {
      logger.info { "Not adding ${proxy.options.sdPath.ensureLeadingSlash()} service discovery endpoint" }
    }
  }

  private fun Routing.handleClientRequests(proxy: Proxy) {
    get("/*") {
      // Cache-Control is set once, by respondWith() (the single response site); setting it here too
      // would make Ktor append a second identical header (finding 29).
      // Ktor skips empty segments when it matches a route, so "//orders_metrics" reaches this one-segment route as
      // "/orders_metrics" does. Every leading slash goes, not only the first, so all that uses the path -- the favicon
      // and blitz checks, the path map, the agent, the per-path metrics, /debug, the dashboard, and the logs -- sees
      // the key it registered under. With one left, the agent, which keys its paths without a slash, answered 404, and
      // the per-path histograms, which record only a registered key, missed the scrape. Registration refuses a key with
      // a slash in it, so stripping them all can't match another path.
      val path = call.request.path().trimStart('/')
      val queryParams = call.request.queryParameters.formUrlEncode()

      // Both are the client's, from the unauthenticated scrape port, and the path isn't yet checked against the path
      // map, so both are logged cut and escaped, as every value a client or agent supplies is: CIO passes control
      // characters other than whitespace in a request target, so a client could otherwise forge lines in the log.
      logger.debug {
        val shownParams = shownValue(sanitizeQueryParams(queryParams))
        val withParams = if (queryParams.isNotEmpty()) " with query params $shownParams" else ""
        "Servicing request for path: ${ProxyPathManager.shownPath(path)}$withParams"
      }

      // The bodies the scrape's agents answered with are held against the in-flight result budgets until the answer
      // has been sent, whatever ends the scrape (December 16 review, #3).
      ScrapeBodies.of(proxy).use { bodies -> respondTo(proxy, path, queryParams, bodies) }
    }
  }

  // Answers the scrape of [path], its agents' bodies held in [bodies]. A scrape that throws ends as StatusPages' 500,
  // which no outcome would otherwise count. Cancellation, a client hanging up, is rethrown uncounted here: the scrape's
  // own handling counts it as client_cancelled.
  private suspend fun RoutingContext.respondTo(
    proxy: Proxy,
    path: String,
    queryParams: String,
    bodies: ScrapeBodies,
  ) {
    val responseResults =
      runCatchingCancellable {
        when {
          !proxy.isRunning -> ProxyUtils.proxyNotRunningResponse()
          path.isBlank() -> ProxyUtils.emptyPathResponse(proxy)
          path == FAVICON_FILENAME -> ProxyUtils.invalidPathResponse(path, proxy)
          proxy.isBlitzRequest(path) -> ResponseResults(contentText = "42")
          else -> processRequestsBasedOnPath(proxy, path, queryParams, bodies)
        }
      }.onFailure { incrementScrapeRequestCount(proxy, INTERNAL_ERROR_LABEL) }.getOrThrow()

    responseResults.updateMsgs.forEach { incrementScrapeRequestCount(proxy, it) }
    call.respondWith(responseResults.contentText, responseResults.contentType, responseResults.statusCode)
  }

  private suspend fun RoutingContext.processRequestsBasedOnPath(
    proxy: Proxy,
    path: String,
    queryParams: String,
    bodies: ScrapeBodies,
  ): ResponseResults {
    val (key, agentContextInfo) =
      registeredPath(proxy.pathManager, path) ?: return ProxyUtils.invalidPathResponse(path, proxy)
    return if (agentContextInfo.isNotValid())
      ProxyUtils.invalidAgentContextResponse(key, proxy)
    else
      processRequests(agentContextInfo, proxy, key, queryParams, bodies)
  }

  // The registered key a scrape's [path] names, with what the path map holds for it, or null when it names none. The
  // path is looked up as the client sent it, and then decoded once: Prometheus percent-encodes a path's every non-ASCII
  // character, its '%', and such characters as '!' and '*', which a path may hold, so it asks for métriques as
  // /m%C3%A9triques, and for a path service discovery advertises as registered, m%C3%A9triques, as /m%25C3%25A9triques.
  // Looked up as sent alone, each was a 404. The scrape then goes by the key, so the agent, the per-path metrics,
  // /debug, and the dashboard see the path as it registered.
  private fun registeredPath(
    pathManager: ProxyPathManager,
    path: String,
  ): Pair<String, ProxyPathManager.AgentContextInfo>? =
    pathManager.getAgentContextInfo(path)?.let { path to it }
      ?: decodedKey(path)?.let { key -> pathManager.getAgentContextInfo(key)?.let { key to it } }

  /**
   * [path] with its percent-escapes decoded once, or null when it has none, has a malformed one, or decodes to a path
   * with a `/`. Registration refuses a key with a `/`, encoded or not, and the path map's lookup drops a leading one,
   * so `%2Fmetrics` would otherwise reach `metrics`. Registration refuses a dot segment too, encoded or not, so no
   * decoded path reaches a path other than the one the client named.
   */
  internal fun decodedKey(path: String): String? =
    try {
      path.decodeURLPart().takeIf { it != path && '/' !in it }
    } catch (_: URLDecodeException) {
      null
    }

  private suspend fun RoutingContext.processRequests(
    agentContextInfo: ProxyPathManager.AgentContextInfo,
    proxy: Proxy,
    path: String,
    queryParams: String,
    bodies: ScrapeBodies,
  ): ResponseResults {
    // One response per agent. The path map never holds an empty agent list, and the caller has already answered
    // invalid_agent_context for one (isNotValid() is true for it), so there is always at least one. The scrape is
    // Prometheus's, ScrapeSpec's default origin, so the agent counts it in its own scrape metrics too.
    val scrape = ScrapeSpec(path, queryParams, ScrapeHeaders.of(call.request))
    val results: List<ScrapeRequestResponse> =
      executeScrapeRequests(agentContextInfo, proxy, scrape, call.request.origin, bodies)
    return ScrapeDispatch.mergeResponseResults(results)
  }

  private suspend fun executeScrapeRequests(
    agentContextInfo: ProxyPathManager.AgentContextInfo,
    proxy: Proxy,
    scrape: ScrapeSpec,
    client: RequestConnectionPoint,
    bodies: ScrapeBodies,
  ): List<ScrapeRequestResponse> {
    val path = scrape.path
    val started = TimeSource.Monotonic.markNow()
    val span = scrapeSpan(proxy, path, agentContextInfo.agentContexts.size, client)
    return span.traced(CLIENT_CANCELLED_LABEL, { responses -> endedAs(responses.map { it.updateMsg }) }) {
      submitAndRecord(agentContextInfo, proxy, scrape.copy(trace = span?.context()), started, bodies)
    }
  }

  private suspend fun submitAndRecord(
    agentContextInfo: ProxyPathManager.AgentContextInfo,
    proxy: Proxy,
    scrape: ScrapeSpec,
    started: TimeMark,
    bodies: ScrapeBodies,
  ): List<ScrapeRequestResponse> {
    val path = scrape.path
    return try {
      // submitScrapeRequests answers in the agents' order, so zipping recovers which agent produced which response.
      // That keeps provenance at the one site that needs it, rather than as a field on the response.
      ScrapeDispatch.submitScrapeRequests(agentContextInfo, proxy, scrape, bodies)
          .also { responses ->
            agentContextInfo.agentContexts.zip(responses).forEach { (agentContext, response) ->
              recordScrapeOutcome(path, agentContext, agentContextInfo.identityName, response, proxy)
            }
          }
          .onEach { response ->
            // Record latency labeled with the request outcome. This single site covers every outcome
            // — including the timeout and agent-disconnected early returns the old per-request timer
            // missed — since each branch yields a ScrapeRequestResponse with updateMsg + fetchDuration.
            proxy.metrics {
              val elapsedSecs = response.fetchDuration.toDouble(DurationUnit.SECONDS)
              observeLatency(path, response.updateMsg, elapsedSecs)
              // Here rather than where the body is decoded, so a scrape made from the dashboard, which submits through
              // the same code, adds nothing to the metrics Prometheus reads.
              response.encoding?.also { observeResponseBytes(path, it, response.byteCount.toDouble()) }
            }
          }
    } catch (e: CancellationException) {
      // Ktor cancels the call when Prometheus hangs up, usually at a scrape timeout shorter than the proxy's. The
      // bookkeeping above runs only after awaitAll() returns, so without this the most common real failure -- a
      // target slower than Prometheus but faster than the proxy -- would vanish from the scrape metrics, /debug,
      // and the dashboard. Nothing in it suspends, so it runs to completion in the cancelled coroutine.
      recordClientCancelled(agentContextInfo, proxy, path, started.elapsedNow())
      throw e
    }
  }

  // A Prometheus scrape's span, which begins its trace: Prometheus sends no trace of its own, and the propagation
  // headers a client can send the unauthenticated scrape port aren't joined, so a client can't make the proxy keep
  // every trace. Null with Zipkin off.
  private fun scrapeSpan(
    proxy: Proxy,
    path: String,
    agentCount: Int,
    client: RequestConnectionPoint,
  ): Span? =
    proxy.tracing?.newTrace(SCRAPE_SPAN)?.apply {
      kind(Span.Kind.SERVER)
      // Who scraped, which Zipkin shows as a server span's client: the address the connection came from, as the
      // access log has it. Brave keeps only an IP address, so a client the server names by host is left out.
      remoteIpAndPort(client.remoteAddress, client.remotePort)
      tag(TAG_PATH, path)
      tag("agents", agentCount.toString())
    }

  private fun recordClientCancelled(
    agentContextInfo: ProxyPathManager.AgentContextInfo,
    proxy: Proxy,
    path: String,
    elapsed: Duration,
  ) {
    val response =
      ScrapeRequestResponse(
        statusCode = CLIENT_CLOSED_REQUEST,
        updateMsg = CLIENT_CANCELLED_LABEL,
        failureReason = "client closed the connection before the agent answered",
        fetchDuration = elapsed,
      )
    agentContextInfo.agentContexts.forEach { agentContext ->
      recordScrapeOutcome(path, agentContext, agentContextInfo.identityName, response, proxy)
      incrementScrapeRequestCount(proxy, CLIENT_CANCELLED_LABEL)
      proxy.metrics {
        observeLatency(path, CLIENT_CANCELLED_LABEL, elapsed.toDouble(DurationUnit.SECONDS))
      }
    }
  }

  // Named for what it now does: this is where a completed scrape becomes observable -- as a text line
  // on /debug, as a structured record for the dashboard, and as an event on the bus. Takes the agent's context, not
  // its id and name, so the record carries all the dashboard shows of the agent after it has gone, and [identity], the
  // auth identity the path was registered under, which the scrape counted against: the record carried the agent's,
  // which an agent that never called registerAgent left empty (December 16 review, #2).
  internal fun recordScrapeOutcome(
    path: String,
    agentContext: AgentContext,
    identity: String,
    response: ScrapeRequestResponse,
    proxy: Proxy,
  ) {
    // Each consumer is optional and off by default: the activity line feeds only /debug, and the scrape record and
    // ScrapeCompleted event feed only the dashboard. Without these checks every agent on every scrape paid for a
    // formatted status string, two process-wide locks, and an event that nothing reads.
    if (proxy.options.debugEnabled) {
      // The agent's failure reason and URL are cut, and escaped so each entry stays one line (November #12, #16).
      val status =
        buildString {
          append("/$path - ${response.updateMsg} - ${response.statusCode}")
          if (!response.statusCode.isSuccess())
            append(" reason: [${shownValue(response.failureReason, MAX_SHOWN_RESULT_CHARS)}]")
          append(" time: ${response.fetchDuration} url: ${shownValue(response.url, MAX_SHOWN_RESULT_CHARS)}")
        }
      proxy.logActivity(status)
    }
    if (proxy.options.dashboardEnabled) {
      proxy.recordScrape(
        ScrapeRecord(
          agentId = agentContext.agentId,
          agentName = agentContext.agentName,
          identity = identity,
          path = path,
          statusCode = response.statusCode.value,
          outcome = response.updateMsg,
          durationMillis = response.fetchDuration.inWholeMilliseconds,
          contentLength = response.contentText.length,
        ),
      )
      proxy.eventBus.emit(
        ProxyEvent.ScrapeCompleted(agentContext.agentId, path, response.statusCode.isSuccess()),
      )
    }
  }
}

internal data class ResponseResults(
  val statusCode: HttpStatusCode = HttpStatusCode.OK,
  val contentType: ContentType = Text.Plain.withCharset(Charsets.UTF_8),
  val contentText: String = "",
  val updateMsgs: List<String> = [],
)

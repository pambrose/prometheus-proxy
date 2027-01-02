package io.prometheus.proxy

import brave.Span
import com.pambrose.common.util.ensureLeadingSlash
import com.pambrose.common.util.runCatchingCancellable
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.ktor.http.ContentType
import io.ktor.http.ContentType.Text
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.RequestConnectionPoint
import io.ktor.http.formUrlEncode
import io.ktor.http.isSuccess
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.isHandled
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.routing.Routing
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.application
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.util.pipeline.PipelinePhase
import io.prometheus.Proxy
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.ScrapeTracing.Companion.SCRAPE_SPAN
import io.prometheus.common.ScrapeTracing.Companion.TAG_PATH
import io.prometheus.common.ScrapeTracing.Companion.endedAs
import io.prometheus.common.ScrapeTracing.Companion.traced
import io.prometheus.common.Utils.sanitizeQueryParams
import io.prometheus.common.Utils.sanitizeUrlsInText
import io.prometheus.proxy.ProxyConstants.FAVICON_FILENAME
import io.prometheus.proxy.ProxyUtils.incrementScrapeRequestCount
import io.prometheus.proxy.ProxyUtils.respondWith
import io.prometheus.proxy.ScrapeDispatch.MAX_SHOWN_RESULT_CHARS
import kotlin.time.TimeMark
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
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
    handleUnroutedGets(proxy)
  }

  private fun Routing.handleServiceDiscoveryEndpoint(proxy: Proxy) {
    if (proxy.options.sdEnabled) {
      val sdPath = proxy.options.sdPath.ensureLeadingSlash()
      logger.info { "Adding $sdPath service discovery endpoint" }
      get(sdPath) {
        call.respondWith(proxy.serviceDiscoveryText(), ContentType.Application.Json.withCharset(Charsets.UTF_8))
      }
      head(sdPath) { respondGetOnly() }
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

    // A HEAD, as curl -I and some uptime monitors send, is told whether an agent serves the path, and asks no agent: a
    // 404 said that a path Prometheus scrapes well wasn't there. It's no scrape, so it counts as none, and only the
    // call log has it.
    head("/*") {
      val registered = proxy.pathManager.registeredPath(call.request.path().trimStart('/'))
      if (registered == null || registered.info.isNotValid())
        call.respondWith("", status = HttpStatusCode.NotFound)
      else
        respondGetOnly()
    }
  }

  // A GET no route takes: of /, or of a path no agent can register, with a slash in it or at its end, as a metrics_path
  // of /my_app/metrics or /my_app/ is. Ktor answered each with a bare 404, which nothing counted or showed. Here,
  // between the routes and Ktor's 404, rather than in a route for any path, which would rank against service
  // discovery's, and answer a POST of these paths with a 405. Any other method is left to Ktor: none is a scrape.
  // The path can be a whole URL, which a client sends to what it takes for an HTTP proxy, with a login in it, so it's
  // shown without one.
  private fun Routing.handleUnroutedGets(proxy: Proxy) {
    val unrouted = PipelinePhase("UnroutedGets")
    application.insertPhaseAfter(ApplicationCallPipeline.Call, unrouted)
    application.intercept(unrouted) {
      if (call.isHandled || call.request.httpMethod != HttpMethod.Get)
        return@intercept
      val path = call.request.path().trimStart('/')
      val results =
        if (path.isBlank())
          ProxyUtils.emptyPathResponse(proxy)
        else
          ProxyUtils.invalidPathResponse(sanitizeUrlsInText(path), proxy)
      call.respondCounted(proxy, results)
    }
  }

  // Answers a HEAD of a path that only a GET gets, as Prometheus answers one of its own /metrics
  private suspend fun RoutingContext.respondGetOnly() {
    call.response.header(HttpHeaders.Allow, HttpMethod.Get.value)
    call.respondWith("", status = HttpStatusCode.MethodNotAllowed)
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

    call.respondCounted(proxy, responseResults)
  }

  // Counts each of the outcomes [results] holds, then answers with them
  private suspend fun ApplicationCall.respondCounted(
    proxy: Proxy,
    results: ResponseResults,
  ) {
    results.updateMsgs.forEach { incrementScrapeRequestCount(proxy, it) }
    results.apply { respondWith(contentText, contentType, statusCode, binary) }
  }

  private suspend fun RoutingContext.processRequestsBasedOnPath(
    proxy: Proxy,
    path: String,
    queryParams: String,
    bodies: ScrapeBodies,
  ): ResponseResults {
    val (key, agentContextInfo) =
      proxy.pathManager.registeredPath(path) ?: return ProxyUtils.invalidPathResponse(path, proxy)
    if (agentContextInfo.isNotValid())
      return ProxyUtils.invalidAgentContextResponse(key, proxy)
    // One response per agent. The path map never holds an empty agent list, and isNotValid() is true for one, so there
    // is always at least one. The scrape is Prometheus's, ScrapeSpec's default origin, so the agent counts it in its
    // own scrape metrics too.
    val scrape =
      ScrapeSpec.forClient(
        path = key,
        queryParams = queryParams,
        headers = ScrapeHeaders.of(call.request),
        isConsolidated = agentContextInfo.isConsolidated,
        limit = proxy.proxyConfigVals.internal.scrapeRequestTimeoutSecs.seconds,
      )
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
      // Ktor cancels the call when Prometheus hangs up, as it does at its scrape timeout, which comes before the proxy
      // stops waiting for an exclusive path's agent (ScrapeSpec.forClient says when Ktor doesn't). The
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
          contentLength = response.byteCount,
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
  // A protobuf body; see BinaryBody
  val binary: BinaryBody? = null,
)

package io.prometheus.proxy

import brave.Span
import brave.propagation.TraceContext
import com.pambrose.common.util.simpleClassName
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.ktor.http.ContentType
import io.ktor.http.ContentType.Text
import io.ktor.http.HeaderValueParam
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.http.withCharset
import io.ktor.server.request.ApplicationRequest
import io.ktor.server.request.header
import io.prometheus.Proxy
import io.prometheus.Proxy.ScrapeWarning
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.Exposition
import io.prometheus.common.MetricBuilders.SUCCESS_LABEL
import io.prometheus.common.ScrapeResults
import io.prometheus.common.ScrapeTracing.Companion.FORWARD_SPAN
import io.prometheus.common.ScrapeTracing.Companion.endedAs
import io.prometheus.common.ScrapeTracing.Companion.traced
import io.prometheus.common.backlogCapacity
import io.prometheus.common.warnThrottled
import io.prometheus.proxy.ScrapeRequestManager.Admission
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.coroutineScope
import java.io.IOException
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Sends a scrape of a path to its agents through their gRPC streams, awaits their answers, and merges them: what the
 * scrape route and the dashboard's scrape-now share, so a scrape-now gets what Prometheus would. Handles OpenMetrics
 * `# EOF` deduplication when merging the answers of consolidated agents.
 *
 * Records no scrape: no scrape metric, `/debug` line, scrape record, or event. The scrape route ([ProxyHttpRoutes])
 * records Prometheus's scrapes around [submitScrapeRequests], and the scrape-now records only in the activity feed, so
 * a scrape no one at Prometheus asked for leaves no trace in what the proxy reports. Each scrape tells the agent who
 * asked for it ([ScrapeSpec.origin]), so the agent's own scrape metrics leave a scrape-now out too.
 *
 * A scrape counts against the auth identity its path was registered under: its in-flight slot, its result as it
 * arrives, and its body once decoded, which [ScrapeBodies] holds against the in-flight result budgets, and to
 * `maxUnzippedContentSizeMBytes` for all the path's agents together, until the scrape has been answered.
 *
 * @see ProxyHttpRoutes
 * @see AgentContext
 * @see ScrapeRequestManager
 */
internal object ScrapeDispatch {
  private val logger = logger {}
  private val authHeaderWithoutTlsWarned = AtomicBoolean(false)

  // The proxy waited as long as the scrape gave it (ScrapeSpec.timeout) without the agent answering. Distinct from
  // upstream_timed_out, which is the agent answering promptly to report that its own fetch of the
  // target took too long -- see upstreamErrorLabel.
  internal const val PROXY_TIMEOUT_LABEL = "timed_out"
  internal const val IN_FLIGHT_LIMIT_LABEL = "proxy_in_flight_limit"
  internal const val IDENTITY_IN_FLIGHT_LIMIT_LABEL = "proxy_identity_in_flight_limit"
  internal const val BACKLOG_FULL_LABEL = "agent_backlog_full"
  internal const val MISSING_RESULTS_LABEL = "missing_results"
  internal const val PAYLOAD_TOO_LARGE_LABEL = "payload_too_large"
  internal const val INVALID_GZIP_LABEL = "invalid_gzip"

  // The labels upstreamErrorLabel gives a target's non-2xx status.
  internal const val PATH_NOT_FOUND_LABEL = "path_not_found"
  internal const val UPSTREAM_TIMED_OUT_LABEL = "upstream_timed_out"
  internal const val CONTENT_TOO_LARGE_LABEL = "content_too_large"
  internal const val UPSTREAM_ERROR_LABEL = "upstream_error"

  // The one exposition format that isn't text, whose bodies are carried as bytes (BinaryBody).
  private val PROTOBUF = ContentType.parse(Exposition.PROTOBUF_MEDIA_TYPE)

  internal val OPEN_METRICS = ContentType.parse(Exposition.OPEN_METRICS_MEDIA_TYPE)

  // The content types a scrape response is served with; see parseContentType. Matched without parameters.
  private val EXPOSITION_CONTENT_TYPES = [Text.Plain, OPEN_METRICS, PROTOBUF]

  // The parameters an exposition content type keeps: those the text, OpenMetrics, and protobuf formats define. Any
  // other is dropped, as is one whose value isn't a token (RFC 9110) of at most MAX_PARAMETER_VALUE_LENGTH characters.
  // The longest real value, the protobuf format's io.prometheus.client.MetricFamily, is 33.
  private val EXPOSITION_PARAMETERS: Set<String> = ["version", "charset", "escaping", "proto", "encoding"]
  private const val MAX_PARAMETER_VALUE_LENGTH = 64
  private val TOKEN_REGEX = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")

  // The statuses a result may be served with, but for NO_CONTENT_STATUSES: the final ones, 2xx to 5xx.
  private val SERVABLE_STATUSES = 200..599

  // The statuses whose response has no content (RFC 9110). The proxy always answers with a body, if an empty one, so
  // it can't serve them.
  private val NO_CONTENT_STATUSES: Set<Int> = [204, 205, 304]

  // The most characters /debug keeps, or a log line shows, of an agent's per-scrape failure reason, URL, or content
  // type: what the proxy keeps of each as a result arrives, sent whole or in chunks (November #12). The scrape route's
  // /debug line uses it too.
  internal const val MAX_SHOWN_RESULT_CHARS = ResultFields.MAX_RESULT_FIELD_LENGTH

  // The most scrape requests one agent's queue holds. One chunked stream's transfers under way are capped at the same
  // number (ProxyServiceImpl's readHeader).
  internal fun maxAgentBacklog(proxy: Proxy): Int =
    backlogCapacity(proxy.proxyConfigVals.internal.scrapeRequestBacklogUnhealthySize)

  // Combines the per-agent responses for a (possibly consolidated) path into a single HTTP response:
  // overall OK if any agent returned OK (otherwise the first distinct status code), the servedContentType, and the
  // merged bodies of the responses in its format, its type and subtype. A body in another format is left out: joined,
  // the two formats made a body that Prometheus's parser for either refuses, failing the path's every series
  // (December 16 review, #4); submitScrapeRequests warns of it. A page, or a body cut short, isn't among them, since it
  // has failed its agent's part of the scrape (MergeCheck). Extracted as an internal seam so the status/contentType
  // selection is unit-testable without driving real scrapes.
  internal fun mergeResponseResults(results: List<ScrapeRequestResponse>): ResponseResults {
    val statusCodes = results.map { it.statusCode }.distinct()
    val contentType = results.servedContentType
    val served = results.filter { it.isIn(contentType) }
    return ResponseResults(
      statusCode = if (statusCodes.contains(HttpStatusCode.OK)) HttpStatusCode.OK else statusCodes[0],
      contentType = contentType,
      contentText = mergeContentTexts(served),
      updateMsgs = results.map { it.updateMsg },
      binary = BinaryBody.joined(served.mapNotNull { it.binary }),
    )
  }

  // The content type a path's merged response is served with: the first OK result's whose body holds anything,
  // otherwise the first OK result's, otherwise the first result's. A body that holds nothing, from an empty registry or
  // a filter that dropped every family, loses nothing when it's left out, so it doesn't decide the format: when it did,
  // the path was served as that empty body, and every other agent's series were left out.
  private val List<ScrapeRequestResponse>.servedContentType: ContentType
    get() {
      val ok = filter { it.statusCode == HttpStatusCode.OK }
      return (ok.firstOrNull { it.holdsAnything } ?: ok.firstOrNull() ?: this[0]).contentType
    }

  // Bug #13: When consolidated paths have multiple agents returning OpenMetrics format,
  // each agent's response ends with "# EOF". Naively joining with "\n" produces
  // "# EOF" markers in the middle of the stream, which is invalid OpenMetrics.
  // This function strips trailing "# EOF" lines from each result and appends a
  // single "# EOF" at the end if any result contained one.
  internal fun mergeContentTexts(results: List<ScrapeRequestResponse>): String {
    // Filter out results with empty content (e.g., failed agents) to avoid
    // extra newlines in the merged output.
    val nonEmpty = results.filter { it.contentText.isNotEmpty() }
    if (nonEmpty.isEmpty()) return ""
    if (nonEmpty.size == 1) return nonEmpty[0].contentText

    val trimmed = nonEmpty.map { it.contentText.trimEnd() }
    val hasEof = trimmed.any { Exposition.endsWithEofLine(it) }
    // A body that is "# EOF" alone, from an empty registry or a filter that dropped every family, or whitespace alone,
    // is empty here, and joining it would leave a blank line, which OpenMetrics forbids (November 26 #7).
    val stripped = trimmed.map { it.withoutEofLine().trimEnd() }.filter { it.isNotEmpty() }
    val joined = stripped.joinToString("\n")
    return when {
      !hasEof -> joined
      stripped.isEmpty() -> Exposition.EOF_MARKER
      else -> "$joined\n${Exposition.EOF_MARKER}"
    }
  }

  /**
   * Sends [scrape] to every agent of [agentContextInfo] at once, as [submitScrapeRequest] does to one, and returns
   * their responses in the agents' order, each body held in [bodies], which the caller closes once it has answered with
   * them. The scrape route and the dashboard's scrape-now both scrape through here, so a scrape-now gets what
   * Prometheus would; neither records anything here.
   *
   * Only an exclusive path's agent is told it may answer in protobuf. A consolidated path's
   * agents have to answer in one format, or [mergeResponseResults] leaves some out, and an older agent, or a target
   * with no protobuf, answers in text. It's the path's kind that decides, not how many agents it has at the moment, so
   * its histograms don't turn from classic to native and back as agents come and go.
   */
  internal suspend fun submitScrapeRequests(
    agentContextInfo: ProxyPathManager.AgentContextInfo,
    proxy: Proxy,
    scrape: ScrapeSpec,
    bodies: ScrapeBodies,
  ): List<ScrapeRequestResponse> =
    coroutineScope {
      agentContextInfo.agentContexts
        .map { agentContext ->
          async { submitScrapeRequest(agentContext, proxy, scrape, agentContextInfo, bodies) }
        }.awaitAll()
    }.also { warnOfOtherFormats(proxy, scrape.path, agentContextInfo.agentContexts, it) }

  // Warns, at most once a minute for the line, of the bodies of [responses] that mergeResponseResults leaves out, in
  // another format than the one it serves, naming each one's agent and format: the path's series from those agents go
  // missing, though their part of the scrape counts as a success. An exposition type, as parseContentType keeps it, is
  // safe to log. A path with one agent leaves nothing out, so its scrape isn't looked at.
  private fun warnOfOtherFormats(
    proxy: Proxy,
    path: String,
    agentContexts: List<AgentContext>,
    responses: List<ScrapeRequestResponse>,
  ) {
    if (responses.size < 2)
      return
    val served = responses.servedContentType.withoutParameters()
    val leftOut =
      agentContexts
        .zip(responses)
        .filter { (_, response) -> !response.isIn(served) && response.holdsAnything }
    if (leftOut.isNotEmpty()) {
      val agents =
        leftOut.joinToString { (agentContext, response) ->
          "agentId ${agentContext.agentId} (${shownValue(agentContext.agentName)}, " +
            "${response.contentType.withoutParameters()})"
        }
      val line =
        "The agents of /${ProxyPathManager.shownPath(path)} answered in more than one format: serving $served, " +
          "and leaving out the bodies of $agents"
      logger.warnThrottled(proxy.scrapeWarnings[ScrapeWarning.LEFT_OUT], line) { line }
    }
  }

  /**
   * Sends [scrape] to [agentContext], one of the agents of [pathInfo]'s path, and waits for its result, for at most the
   * scrape's timeout, counting it against the auth identity the path was registered under, and holding its body in
   * [bodies]. Records nothing: the scrape route records what Prometheus sees, and the dashboard's scrape-now records
   * only in its activity feed.
   */
  internal suspend fun submitScrapeRequest(
    agentContext: AgentContext,
    proxy: Proxy,
    scrape: ScrapeSpec,
    pathInfo: ProxyPathManager.AgentContextInfo,
    bodies: ScrapeBodies,
  ): ScrapeRequestResponse {
    val span = forwardSpan(agentContext, proxy, scrape)
    return span.traced(ended = { endedAs([it.updateMsg], it.statusCode.value) }) {
      val scrapeRequest = createScrapeRequest(agentContext, proxy, scrape, pathInfo, span)
      val timeoutTime = scrape.timeout ?: proxy.proxyConfigVals.internal.scrapeRequestTimeoutSecs.seconds
      // The response is made while the request is still tracked, so its result counts against the in-flight result
      // budgets until the body it decodes does (December 16 review, #3).
      dispatchScrapeRequest(agentContext, proxy, scrapeRequest, timeoutTime) {
        logger.debug { "Results returned from $agentContext for $scrapeRequest" }
        val response = responseTo(proxy, scrape.path, scrapeRequest, bodies)
        if (pathInfo.agentContexts.size > 1)
          MergeCheck.checked(proxy, scrape.path, scrapeRequest, response)
        else
          response
      }
    }
  }

  // The span of [scrape]'s request to [agentContext], in the trace the scrape route began for it; null for a scrape
  // that isn't traced, a dashboard's among them. The agent's identity is its own to report, so it's cut and escaped.
  private fun forwardSpan(
    agentContext: AgentContext,
    proxy: Proxy,
    scrape: ScrapeSpec,
  ): Span? =
    scrape.trace?.let { parent ->
      proxy.tracing?.newChild(parent, FORWARD_SPAN)?.apply {
        tag("agentId", shownValue(agentContext.agentId))
        tag("agentName", shownValue(agentContext.agentName))
      }
    }

  // The response to a scrape of [path] that completed, its agent answering it or the proxy failing it itself, its body
  // held in [bodies]; a 503, missing_results, should it have no results. What [proxy] can't serve as the agent sent it
  // is warned of through the proxy's throttle for its kind, a WARN once a minute for the path, the repeats at DEBUG: a
  // target answering so repeats it every scrape, and any client of the port can scrape the path in a loop
  // (December 16 review, #9).
  private suspend fun responseTo(
    proxy: Proxy,
    path: String,
    scrapeRequest: ScrapeRequestWrapper,
    bodies: ScrapeBodies,
  ): ScrapeRequestResponse {
    val scrapeResults =
      scrapeRequest.scrapeResults
        ?: return ScrapeRequestResponse(
          statusCode = HttpStatusCode.ServiceUnavailable,
          updateMsg = MISSING_RESULTS_LABEL,
          fetchDuration = scrapeRequest.ageDuration(),
        )
    val statusCode =
      servableStatus(scrapeResults.srStatusCode) ?: return unservableStatus(proxy, path, scrapeRequest, scrapeResults)
    val contentType = parseContentType(proxy, scrapeResults.srContentType, path)

    // Do not return content on error status codes.
    return if (!statusCode.isSuccess())
      ScrapeRequestResponse(
        statusCode = statusCode,
        contentType = contentType,
        failureReason = scrapeResults.srFailureReason,
        url = scrapeResults.srUrl,
        // A failure the proxy made itself names its own cause; only the agent's own results describe the target.
        updateMsg = scrapeRequest.proxyFailure?.label ?: upstreamErrorLabel(statusCode),
        fetchDuration = scrapeRequest.ageDuration(),
      )
    else
      buildSuccessResponse(proxy, path, scrapeRequest, scrapeResults, statusCode, contentType, bodies)
  }

  // The status [status] is served as, or null when the proxy can't serve it: an interim 1xx, after which the client
  // waits for the real response; a number outside 100..599, which isn't an HTTP status; or one of NO_CONTENT_STATUSES.
  // The agent sends a status as an Int, and Ktor writes whatever number it's given (November 26 #38).
  private fun servableStatus(status: Int): HttpStatusCode? =
    if (status in SERVABLE_STATUSES && status !in NO_CONTENT_STATUSES) HttpStatusCode.fromValue(status) else null

  // The response to a scrape of [path] whose agent answered with a status the proxy can't serve: a 502,
  // invalid_response, as for a chunked result the proxy can't use.
  private fun unservableStatus(
    proxy: Proxy,
    path: String,
    scrapeRequest: ScrapeRequestWrapper,
    scrapeResults: ScrapeResults,
  ): ScrapeRequestResponse {
    val status = scrapeResults.srStatusCode
    logger.warnThrottled(proxy.scrapeWarnings[ScrapeWarning.STATUS], path) {
      "Agent ${scrapeRequest.agentContext.agentId} answered /${ProxyPathManager.shownPath(path)} with HTTP status " +
        "$status, which the proxy can't serve; answering ${ProxyFailure.INVALID_RESPONSE.statusCode.value}"
    }
    return ScrapeRequestResponse(
      statusCode = ProxyFailure.INVALID_RESPONSE.statusCode,
      failureReason = "Agent answered with HTTP status $status, which the proxy can't serve",
      url = scrapeResults.srUrl,
      updateMsg = ProxyFailure.INVALID_RESPONSE.label,
      fetchDuration = scrapeRequest.ageDuration(),
    )
  }

  // Registers the request, sends it to the agent, and awaits completion, cleaning up the request map, and any chunked
  // transfer still open for the request, in a finally. Returns a terminal ScrapeRequestResponse when the in-flight
  // limit, its identity's share of it, or the agent's backlog is full, the agent disconnected before the request was
  // queued, or the request timed out, or else what [answered] makes of the completed request, before the finally gives
  // back its slot and its result's charge.
  private suspend fun dispatchScrapeRequest(
    agentContext: AgentContext,
    proxy: Proxy,
    scrapeRequest: ScrapeRequestWrapper,
    timeoutTime: Duration,
    answered: suspend () -> ScrapeRequestResponse,
  ): ScrapeRequestResponse {
    // Checked before the try: a refused request was never tracked, so the finally must not try to remove it.
    val maxInFlight = proxy.proxyConfigVals.internal.maxInFlightScrapeRequests
    val refused =
      when (proxy.scrapeRequestManager.admit(scrapeRequest, maxInFlight)) {
        Admission.ADMITTED -> null
        Admission.IN_FLIGHT_LIMIT -> IN_FLIGHT_LIMIT_LABEL
        Admission.IDENTITY_LIMIT -> IDENTITY_IN_FLIGHT_LIMIT_LABEL
      }
    if (refused != null)
      return unavailable(scrapeRequest, refused)
    return try {
      queueAndAwait(agentContext, proxy, scrapeRequest, timeoutTime) ?: answered()
    } finally {
      val scrapeId = scrapeRequest.scrapeId
      proxy.scrapeRequestManager.removeFromScrapeRequestMap(scrapeId)
        ?: logger.error { "Scrape request $scrapeId missing in map" }
      // Nobody awaits this scrape's chunked transfer anymore, so it goes too, rather than lasting as long as the agent
      // keeps its stream open (November #13). It must go after the request: readHeader stores a transfer and then
      // checks that its request is still tracked, so whichever of the two runs second sees the other's change.
      proxy.agentContextManager.removeChunkedContext(scrapeId)
        ?.also {
          logger.debug { "Dropped the unfinished chunked transfer for scrapeId: $scrapeId" }
          proxy.metrics { chunkedTransfersAbandoned.inc() }
        }
    }
  }

  // Queues an already-tracked request for the agent and waits for its result. Returns a terminal 503 response, or
  // null once the request has completed.
  private suspend fun queueAndAwait(
    agentContext: AgentContext,
    proxy: Proxy,
    scrapeRequest: ScrapeRequestWrapper,
    timeoutTime: Duration,
  ): ScrapeRequestResponse? {
    val queued =
      try {
        agentContext.writeScrapeRequest(scrapeRequest, maxAgentBacklog(proxy))
      } catch (_: ClosedSendChannelException) {
        return unavailable(scrapeRequest, ProxyFailure.AGENT_DISCONNECTED.label)
      }
    // awaitCompleted suspends until the request completes, the agent disconnects, or the timeout expires.
    return when {
      !queued -> unavailable(scrapeRequest, BACKLOG_FULL_LABEL)
      !scrapeRequest.awaitCompleted(timeoutTime) -> unavailable(scrapeRequest, PROXY_TIMEOUT_LABEL)
      else -> null
    }
  }

  private fun unavailable(
    scrapeRequest: ScrapeRequestWrapper,
    updateMsg: String,
  ) = ScrapeRequestResponse(
    statusCode = HttpStatusCode.ServiceUnavailable,
    updateMsg = updateMsg,
    fetchDuration = scrapeRequest.ageDuration(),
  )

  // Parses the agent-reported Content-Type, falling back to text/plain (the correct default for the
  // Prometheus exposition format) with a warning when it is malformed. Only the exposition types pass through: the
  // body is served from the proxy's own origin, so a target answering text/html could otherwise run a script there in
  // an operator's browser. Any other type is served as text/plain, logged at DEBUG since it repeats every scrape. Both
  // log lines show the agent's value cut and escaped (November #12, #16).
  private fun parseContentType(
    proxy: Proxy,
    rawContentType: String,
    path: String,
  ): ContentType =
    runCatching { ContentType.parse(rawContentType) }
      .getOrElse { e ->
        logger.warnThrottled(proxy.scrapeWarnings[ScrapeWarning.CONTENT_TYPE], path) {
          "Error parsing content type for /${ProxyPathManager.shownPath(path)}: " +
            "'${shownValue(rawContentType, MAX_SHOWN_RESULT_CHARS)}' (${e.simpleClassName}); falling back to text/plain"
        }
        Text.Plain.withCharset(Charsets.UTF_8)
      }.let { parsed ->
        val exposition = EXPOSITION_CONTENT_TYPES.firstOrNull { parsed.match(it) }
        if (exposition != null) {
          servedAs(exposition, parsed)
        } else {
          logger.debug {
            "Serving /${ProxyPathManager.shownPath(path)}'s content type " +
              "'${shownValue(rawContentType, MAX_SHOWN_RESULT_CHARS)}' as text/plain"
          }
          Text.Plain.withCharset(Charsets.UTF_8)
        }
      }

  // [parsed], an [exposition] type, as it's served: the exposition type with only EXPOSITION_PARAMETERS, the first of
  // each, named in lowercase, with a short token for its value. Ktor matches a type without parameters and kept every
  // one, so an agent could make the header megabytes long, past what Prometheus and a reverse proxy take, or give a
  // parameter a name with CR/LF in it, which Ktor refused only as it wrote the header, answering 500 (November 26 #38).
  //
  // A charset is served as utf-8, whatever the target named. The formats are always UTF-8, whatever a server adds to
  // the type, as Perl's CGI module adds ISO-8859-1, and Prometheus reads them so, as the body was decoded. But Ktor
  // encodes the answer in the charset its type names, which changed the labels, or gave bytes Prometheus refuses.
  private fun servedAs(
    exposition: ContentType,
    parsed: ContentType,
  ): ContentType {
    val kept =
      parsed.parameters
        .filter { it.name.lowercase() in EXPOSITION_PARAMETERS && isShortToken(it.value) }
        .distinctBy { it.name.lowercase() }
        .map { HeaderValueParam(it.name.lowercase(), it.value) }
        .map { if (it.name == "charset") HeaderValueParam(it.name, "utf-8") else it }
    return ContentType(exposition.contentType, exposition.contentSubtype, kept)
  }

  private fun isShortToken(value: String) = value.length <= MAX_PARAMETER_VALUE_LENGTH && TOKEN_REGEX.matches(value)

  // Decodes (and size-guards) a successful scrape body of [path] into [bodies] and assembles the response, returning a
  // terminal response instead when the body is past maxUnzippedContentSizeMBytes, gzipped or plain, alone or with the
  // path's other agents' (413), past what the in-flight result budgets leave (503), or a corrupt gzipped payload (502).
  // A plain body is unzipped content already, so the limit bounds it too (November 26 #38).
  private suspend fun buildSuccessResponse(
    proxy: Proxy,
    path: String,
    scrapeRequest: ScrapeRequestWrapper,
    scrapeResults: ScrapeResults,
    statusCode: HttpStatusCode,
    contentType: ContentType,
    bodies: ScrapeBodies,
  ): ScrapeRequestResponse {
    fun failed(
      status: HttpStatusCode,
      updateMsg: String,
      reason: String,
    ) = ScrapeRequestResponse(
      statusCode = status,
      contentType = Text.Plain.withCharset(Charsets.UTF_8),
      failureReason = reason,
      url = scrapeResults.srUrl,
      updateMsg = updateMsg,
      fetchDuration = scrapeRequest.ageDuration(),
    )

    return try {
      // By the type it's served as, so the body and its content type agree on what it is
      val decoded = bodies.decode(scrapeRequest, scrapeResults, binary = contentType.match(PROTOBUF))
      ScrapeRequestResponse(
        statusCode = statusCode,
        contentType = contentType,
        contentText = decoded.text,
        binary = decoded.binary,
        failureReason = scrapeResults.srFailureReason,
        url = scrapeResults.srUrl,
        updateMsg = SUCCESS_LABEL,
        fetchDuration = scrapeRequest.ageDuration(),
        // The byte count already computed during unzip (gzipped) or the size check (plain), so the size need not be
        // measured again by re-encoding the decoded text.
        byteCount = decoded.byteCount,
        encoding = if (scrapeResults.srZipped) ProxyMetrics.ENCODING_GZIPPED else ProxyMetrics.ENCODING_PLAIN,
      )
    } catch (e: ProxyUtils.ContentTooLargeException) {
      val reason = e.message ?: "Unzipped content too large"
      logger.warnThrottled(proxy.scrapeWarnings[ScrapeWarning.BODY_SIZE], path) {
        "Agent ${scrapeRequest.agentContext.agentId} answered /${ProxyPathManager.shownPath(path)} with a body past " +
          "proxy.internal.maxUnzippedContentSizeMBytes: $reason; answering ${HttpStatusCode.PayloadTooLarge.value}"
      }
      failed(HttpStatusCode.PayloadTooLarge, PAYLOAD_TOO_LARGE_LABEL, reason)
    } catch (e: ScrapeBodies.RefusedException) {
      ProxyFailure.RESULT_BYTES_LIMIT.let { failed(it.statusCode, it.label, "The result isn't kept: ${e.message}") }
    } catch (e: IOException) {
      val reason = "The agent's gzipped result can't be unzipped: ${e.message}"
      failed(HttpStatusCode.BadGateway, INVALID_GZIP_LABEL, reason)
    }
  }

  // Maps a non-success upstream status code (returned by the agent for an already-resolved path) to a
  // metric/activity label, so operators can tell a down target (5xx), a scrape timeout (408/504), an
  // oversized payload (413), and a path not registered on the agent (404) apart -- instead of every
  // failure reading as path_not_found (finding 10).
  //
  // Each label names the agent-side leg, distinct from the proxy-side label for the same fault:
  // upstream_timed_out vs PROXY_TIMEOUT_LABEL (the agent said the target took too long, versus the
  // proxy's own wait over with no answer at all), and content_too_large vs
  // payload_too_large (the agent's maxContentLengthMBytes, versus the proxy's unzip limit). The first
  // timeout is a slow target and the second a silent agent, so collapsing the two would have hidden
  // one behind the other (finding 4).
  internal fun upstreamErrorLabel(statusCode: HttpStatusCode): String =
    when (statusCode) {
      HttpStatusCode.NotFound -> PATH_NOT_FOUND_LABEL
      HttpStatusCode.RequestTimeout, HttpStatusCode.GatewayTimeout -> UPSTREAM_TIMED_OUT_LABEL
      HttpStatusCode.PayloadTooLarge -> CONTENT_TOO_LARGE_LABEL
      else -> UPSTREAM_ERROR_LABEL
    }

  private fun createScrapeRequest(
    agentContext: AgentContext,
    proxy: Proxy,
    scrape: ScrapeSpec,
    pathInfo: ProxyPathManager.AgentContextInfo,
    span: Span?,
  ): ScrapeRequestWrapper {
    val headers = scrape.headers
    val authHeader = headers.authorization

    if (authHeader.isNotEmpty() && !proxy.options.isTlsEnabled)
      warnOfAuthHeaderWithoutTls()

    return ScrapeRequestWrapper(
      agentContext = agentContext,
      pathVal = scrape.path,
      encodedQueryParamsVal = scrape.queryParams,
      authHeaderVal = authHeader,
      acceptVal = headers.accept,
      debugEnabledVal = proxy.options.debugEnabled,
      scrapeTimeoutVal = headers.scrapeTimeout,
      dashboardScrapeVal = scrape.origin == ScrapeOrigin.DASHBOARD,
      protobufVal = !pathInfo.isConsolidated,
      traceSpan = span,
      traceContextVal = span?.let { proxy.tracing?.contextOf(it) }.orEmpty(),
      identity = pathInfo.identityName,
    )
  }

  // The Authorization header is forwarded to the agent, so over a gRPC connection without TLS the credentials may be
  // exposed in transit. Said once, not on every scrape.
  private fun warnOfAuthHeaderWithoutTls() {
    if (authHeaderWithoutTlsWarned.compareAndSet(expectedValue = false, newValue = true))
      logger.warn {
        "Authorization header is being forwarded to agent over a non-TLS gRPC connection. " +
          "Credentials may be exposed in transit. Configure TLS (--cert, --key) to secure the proxy-agent channel."
      }
  }
}

// This body without its last line when that line is "# EOF" alone, for ScrapeDispatch.mergeContentTexts; a line that
// only ends in it, as a HELP text may, is no end, and the merge once cut it off.
private fun String.withoutEofLine(): String =
  if (Exposition.endsWithEofLine(this)) dropLast(Exposition.EOF_MARKER.length) else this

/**
 * Who asked for a scrape, which the agent is told: Prometheus, through the scrape route, or someone at the dashboard,
 * through its scrape-now. The agent counts a dashboard scrape apart from its own scrape metrics, so they stay a record
 * of Prometheus's scrapes, as the proxy's do.
 */
internal enum class ScrapeOrigin {
  PROMETHEUS,
  DASHBOARD,
}

/**
 * One scrape of a path, as [ScrapeDispatch.submitScrapeRequests] sends it to each of the path's agents.
 *
 * @param path the path, as the path map keys it
 * @param queryParams the scrape's query parameters, already encoded, which the agent adds to the target's URL; empty
 *   for none
 * @param headers what the request that started the scrape asks for
 * @param timeout how long the proxy waits for each agent's answer; null for `proxy.internal.scrapeRequestTimeoutSecs`
 * @param origin who asked for the scrape, which the agent is told
 * @param trace the trace the scrape route began for the scrape, which each agent's forward span joins; null for a
 *   scrape that isn't traced
 */
internal data class ScrapeSpec(
  val path: String,
  val queryParams: String = "",
  val headers: ScrapeHeaders = ScrapeHeaders(),
  val timeout: Duration? = null,
  val origin: ScrapeOrigin = ScrapeOrigin.PROMETHEUS,
  val trace: TraceContext? = null,
) {
  companion object {
    /**
     * The scrape of [path] that a client of the scrape port asks for with [headers], its waits set by the timeout the
     * client sent, and at most [limit], `proxy.internal.scrapeRequestTimeoutSecs`, which is also the wait for a client
     * that sent none.
     *
     * An exclusive path's agent is told the client's whole timeout, and the proxy waits a second longer. A client that
     * hangs up has its call cancelled by Ktor before that, but Ktor doesn't see one go whose request is HTTP/1.0 or
     * says `Connection: close`, or whose reverse proxy keeps its connection open, and the scrape kept its place among
     * those in flight for the whole [limit].
     *
     * A consolidated path's scrape is answered with what every one of its agents has, so one that never answers has to
     * be given up on while the client still waits, or it costs the path the others' metrics too. So its agents are told
     * half a second less than the client's timeout, or a fifth less for a short one, and the proxy stops waiting for
     * them halfway between the two. As with protobuf, the path's kind decides, not how many agents it has at the
     * moment.
     */
    fun forClient(
      path: String,
      queryParams: String,
      headers: ScrapeHeaders,
      isConsolidated: Boolean,
      limit: Duration,
    ): ScrapeSpec {
      val spec = ScrapeSpec(path, queryParams, headers, timeout = limit)
      val client = headers.scrapeTimeout ?: return spec
      if (!isConsolidated)
        return spec.copy(timeout = minOf(client + 1.seconds, limit))
      val margin = minOf(client / 5, 500.milliseconds)
      return spec.copy(
        headers = headers.copy(scrapeTimeout = client - margin),
        timeout = minOf(client - margin / 2, limit),
      )
    }
  }
}

/**
 * What a scrape asks the agent for, from the request that started it: the Prometheus scrape's headers on the scrape
 * route, or the dashboard's own for a scrape-now, which has no request of its own to forward.
 *
 * @param authorization the Authorization header, forwarded to the target; empty for none
 * @param accept the Accept header, which picks the exposition format
 * @param scrapeTimeout how long the agent may take, which it stops the target's fetch at: as long as the client waits,
 *   or a little less for a consolidated path ([ScrapeSpec.forClient]); null for no limit
 */
internal data class ScrapeHeaders(
  val authorization: String = "",
  val accept: String? = null,
  val scrapeTimeout: Duration? = null,
) {
  companion object {
    // Prometheus's scrape timeout. The proxy forwards it to the agent, which stops a scrape no one is still waiting
    // for.
    internal const val SCRAPE_TIMEOUT_HEADER = "X-Prometheus-Scrape-Timeout-Seconds"

    fun of(request: ApplicationRequest) =
      ScrapeHeaders(
        authorization = request.header(HttpHeaders.Authorization).orEmpty(),
        accept = request.header(HttpHeaders.Accept),
        scrapeTimeout = scrapeTimeoutFromHeader(request.header(SCRAPE_TIMEOUT_HEADER)),
      )

    // Prometheus sends its scrape timeout as a decimal number of seconds. A missing, malformed, or non-positive value
    // means the client set no limit.
    internal fun scrapeTimeoutFromHeader(value: String?): Duration? =
      value?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.seconds
  }
}

internal data class ScrapeRequestResponse(
  val statusCode: HttpStatusCode,
  val updateMsg: String,
  val contentType: ContentType = Text.Plain.withCharset(Charsets.UTF_8),
  val contentText: String = "",
  val failureReason: String = "",
  val url: String = "",
  val fetchDuration: Duration,
  // For a body that was decoded: its size, and whether it came gzipped (ProxyMetrics.ENCODING_GZIPPED) or plain.
  val byteCount: Long = 0,
  val encoding: String? = null,
  // A protobuf body; see BinaryBody
  val binary: BinaryBody? = null,
) {
  /** Whether the body is in the format of [format]: of its type and subtype, whatever either's parameters. */
  fun isIn(format: ContentType): Boolean = contentType.match(format.withoutParameters())

  /**
   * Whether the body holds anything but whitespace and OpenMetrics' `# EOF`, which a merge strips, or, a protobuf one,
   * any bytes. Read in place, since each scrape asks it of each body, and a copy of the body, as trimming it makes, is
   * as large as the body.
   */
  val holdsAnything: Boolean
    get() {
      if (binary != null)
        return binary.bytes.isNotEmpty()
      val text = contentText
      val end = text.indexOfLast { !it.isWhitespace() } + 1
      val bodyEnd = if (Exposition.endsWithEofLine(text, end)) end - Exposition.EOF_MARKER.length else end
      return (0 until bodyEnd).any { !text[it].isWhitespace() }
    }
}

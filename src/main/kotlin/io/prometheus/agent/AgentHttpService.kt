@file:Suppress(
  "TooGenericExceptionCaught",
  "InstanceOfCheckForException",
)

package io.prometheus.agent

import brave.Span
import io.prometheus.common.AgentValues.shownMessage
import io.prometheus.common.AgentValues.shownTargetUrl
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.MetricBuilders.SUCCESS_LABEL
import io.ktor.util.AttributeKey
import com.google.common.net.HttpHeaders.ACCEPT
import com.google.common.net.HttpHeaders.CONTENT_TYPE
import com.pambrose.common.util.runCatchingCancellable
import com.pambrose.common.util.simpleClassName
import com.pambrose.common.util.zip
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.ktor.client.HttpClient
import io.ktor.client.call.HttpClientCall
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.Sender
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.auth.Auth
import io.ktor.client.plugins.auth.providers.BasicAuthCredentials
import io.ktor.client.plugins.auth.providers.basic
import io.ktor.client.plugins.plugin
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.takeFrom
import io.ktor.http.isSuccess
import io.ktor.http.parseQueryString
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.readBuffer
import io.prometheus.Agent
import io.prometheus.agent.HttpClientCache.ClientKey
import io.prometheus.agent.filter.FilterOutcome
import io.prometheus.agent.filter.MetricFilter
import io.prometheus.common.Exposition
import io.prometheus.common.ScrapeResults
import io.prometheus.common.ScrapeResults.Companion.errorCode
import io.prometheus.common.ScrapeTracing.Companion.FETCH_SPAN
import io.prometheus.common.ScrapeTracing.Companion.TAG_LINES_DROPPED
import io.prometheus.common.ScrapeTracing.Companion.TAG_PATH
import io.prometheus.common.ScrapeTracing.Companion.TAG_RETRIES
import io.prometheus.common.ScrapeTracing.Companion.endedAs
import io.prometheus.common.ScrapeTracing.Companion.traced
import io.prometheus.common.UrlLogin
import io.prometheus.common.Utils.EMPTY_BYTE_ARRAY
import io.prometheus.common.Utils.appendQueryParams
import io.prometheus.common.Utils.causeChain
import io.prometheus.common.Utils.sanitizeUrl
import io.prometheus.common.Utils.sanitizeUrlsInText
import io.prometheus.common.hasTimeoutCause
import io.prometheus.common.summary
import io.prometheus.common.warnThrottled
import io.prometheus.common.KeyedThrottle
import io.prometheus.grpc.ScrapeRequest
import io.prometheus.grpc.copy
import io.prometheus.grpc.scrapeRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import java.io.IOException
import java.io.OutputStream
import java.math.BigDecimal
import java.util.Objects
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.X509TrustManager
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Scrapes actual metrics endpoints via HTTP and builds [ScrapeResults].
 *
 * When the proxy dispatches a scrape request, this service fetches the target URL using
 * a Ktor [HttpClient] obtained from [HttpClientCache]. Handles response parsing, gzip
 * compression for large payloads, content-length limits, timeout/retry logic, and
 * authentication header forwarding. Returns [ScrapeResults] that are sent back to the
 * proxy over gRPC.
 *
 * @param agent the parent [Agent] instance
 * @see AgentGrpcService
 * @see EachAddressEngine
 * @see HttpClientCache
 * @see AgentPathManager
 */
internal class AgentHttpService(
  val agent: Agent,
  // Finds the addresses of a target's name; injectable so a test can give a name any addresses.
  lookup: (String) -> List<String> = TargetAddresses::lookUp,
) {
  /** The addresses of the targets' names, which every client shares. */
  val targetAddresses = TargetAddresses(find = lookup)

  internal val httpClientCache =
    agent.run {
      HttpClientCache(
        maxCacheSize = options.maxCacheSize,
        maxAge = options.maxCacheAgeMins.minutes,
        maxIdleTime = options.maxCacheIdleMins.minutes,
        cleanupInterval = options.cacheCleanupIntervalMins.minutes,
      )
    }

  // Resolved once, as the agent is built: the HTTPS-scrape trust manager is fixed for the agent's lifetime, so it must
  // not be rebuilt (re-reading the trust store from disk) on every cached-client recreation. Resolved on first use, a
  // trust store that can't be loaded let the agent connect, then failed every scrape, HTTP targets included, with an
  // error that named the target; it now fails the agent's startup, naming the setting.
  private val httpsTrustManager: X509TrustManager? =
    agent.options.run {
      runCatching {
        resolveHttpsTrustManager(
          trustAllX509Certificates = trustAllX509Certificates,
          trustStorePath = httpsTrustStorePath,
          trustStorePassword = httpsTrustStorePassword,
        )
      }.getOrElse { e ->
        throw IllegalArgumentException(
          "Unable to load agent.http.trustStorePath '$httpsTrustStorePath': ${e.message ?: e.simpleClassName}",
          e,
        )
      }
    }

  // Where a MetricsSource is called, apart from the scrape that asks, so a call that won't return holds only its own
  // thread (see callSource); cancelled by close().
  private val sourceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  // The sources with calls that outlasted their scrapes and haven't returned, and how many, which aren't called again
  // until all have. A source called by overlapping scrapes can have more than one: kept as a set, the mark went with
  // the first to return, though another was still stuck (November 26 #14).
  private val stuckSources = ConcurrentHashMap<MetricsSource, Int>()

  // Which paths a scrape request named that the agent doesn't serve may be logged at WARN now; the rest go to DEBUG,
  // since a proxy can send such requests in a loop (December 4 audit, #12).
  private val invalidPathWarnings = KeyedThrottle.forWarnings<String>()

  /** How many sources have a call that outlived its scrape's timeout and hasn't returned, which fails their scrapes. */
  val stuckSourceCount: Int get() = stuckSources.size

  /**
   * The results of the scrape [scrapeRequest] asks for, which [waited] for its turn since the request came, in all of
   * which the scraping client was waiting too: see [fetchInTimeLeft].
   */
  suspend fun fetchScrapeUrl(
    scrapeRequest: ScrapeRequest,
    waited: Duration = Duration.ZERO,
  ): ScrapeResults {
    val pathContext = agent.pathManager[scrapeRequest.path]
    val span = fetchSpan(scrapeRequest, pathContext)
    return span.traced(ended = { tagged(it) }) {
      fetchAndRecord(scrapeRequest, waited, pathContext, span)
    }
  }

  // The span of a fetch the proxy asked for, in the trace the proxy began for the scrape, or in one of its own from a
  // proxy that traces nothing. None for a scrape the proxy's dashboard asked for, which the metrics leave out too, or
  // one whose trace isn't kept: nothing propagates from it, so it's left out, and its tags aren't made.
  private fun fetchSpan(
    request: ScrapeRequest,
    pathContext: AgentPathManager.PathContext?,
  ): Span? =
    if (request.dashboardScrape)
      null
    else
      agent.tracing?.joined(request.traceContextMap, FETCH_SPAN)?.takeUnless { it.isNoop }?.apply {
        kind(Span.Kind.CLIENT)
        tag(TAG_PATH, request.path)
        pathContext?.also { tag("http.url", sanitizeUrl(it.url)) }
      }

  // Tags a fetch span with what the fetch got: its outcome, the target's status, the payload's size before and after
  // the path's filter, as it went to the proxy, and the lines the filter dropped. Its retries are tagged as each is
  // made (see newHttpClient), so a fetch that failed after them has them too.
  private fun Span.tagged(results: ScrapeResults) {
    endedAs([results.scrapeCounterMsg], results.srStatusCode)
    tag("gzipped", results.srZipped.toString())
    tag("chunked", results.isChunked(agent.options.chunkContentSizeBytes).toString())
    tag("bytes.raw", results.rawSize.toString())
    tag("bytes.filtered", results.filteredSize.toString())
    results.filterLinesDropped?.also { tag(TAG_LINES_DROPPED, it.toString()) }
  }

  // Fetches the scrape of [pathContext], null for a path the agent doesn't serve, and records it, in the metrics and
  // the path's history.
  private suspend fun fetchAndRecord(
    scrapeRequest: ScrapeRequest,
    waited: Duration,
    pathContext: AgentPathManager.PathContext?,
    span: Span?,
  ): ScrapeResults {
    val started = TimeSource.Monotonic.markNow()
    val fetched =
      if (pathContext != null)
        fetchInTimeLeft(scrapeRequest, waited, pathContext, span)
      else
        handleInvalidPath(scrapeRequest, invalidPathWarnings)
    // Counted here, so every scrape the proxy asks for is counted under its type, however it ends. A scrape the proxy's
    // dashboard asked for is counted only as one, and its results are marked so the agent doesn't count them either:
    // the agent_scrape_* metrics count only Prometheus's scrapes, whose rates they report.
    val results =
      if (scrapeRequest.dashboardScrape) {
        agent.updateDashboardScrapeCounter()
        fetched.asDashboardScrape()
      } else {
        agent.updateScrapeCounter(fetched.scrapeCounterMsg)
        fetched
      }
    // Recorded for the agent's dashboard, marked when the proxy's dashboard asked for it, and only for a path the agent
    // serves: a ring for each path a proxy names would grow without end. Only while the history is recording, so an
    // agent nothing reads it for builds no record either.
    val history = agent.scrapeHistory?.takeIf { it.recording }
    if (pathContext != null && history != null)
      history.record(
        pathContext.path,
        AgentScrapeRecord.of(results, started.elapsedNow(), agent.options.chunkContentSizeBytes),
      )
    return results
  }

  /**
   * One scrape of [url], filtered by [filter], for the agent's dashboard (its Scrape now), through the code a scrape
   * the proxy asks for takes, so its result is what Prometheus would get. Counted and recorded nowhere: not in the
   * `agent_scrape_*` metrics, `agent_dashboard_scrapes_total`, the filter's counts, or the path's history, which stay a
   * record of the scrapes the proxy asked for. It waits at most [timeout] for the target, which is told so, asks it for
   * text, since the dashboard shows the body, and fills in the failure reason, as a scrape with debug on does. A path
   * served in-process is read from its [source], in place of [url].
   */
  internal suspend fun fetchForDashboard(
    url: String,
    filter: MetricFilter?,
    timeout: Duration,
    source: MetricsSource? = null,
  ): ScrapeResults {
    // Marked as a dashboard's, so the filter counts nothing; the request goes to no proxy, so nothing else reads it.
    val request =
      scrapeRequest {
        accept = DASHBOARD_ACCEPT
        scrapeTimeoutMillis = timeout.inWholeMilliseconds
        debugEnabled = true
        dashboardScrape = true
      }
    return fetchGuarded(ScrapeTarget(url, source), request, filter)
  }

  // Fetches the scrape in what's left of the timeout the client sent, after the time it [waited] for its turn. The
  // target is told, and gets, only that, and with none left it isn't asked: nobody is waiting for the answer, and
  // fetching it anyway held up the scrapes behind it, which ran out of time in turn. A request that carries no timeout,
  // from a client that sent none or an older proxy, has the agent's whole scrapeTimeoutSecs from here.
  private suspend fun fetchInTimeLeft(
    scrapeRequest: ScrapeRequest,
    waited: Duration,
    pathContext: AgentPathManager.PathContext,
    span: Span?,
  ): ScrapeResults {
    val timeout = scrapeRequest.scrapeTimeoutMillis
    val left = timeout - waited.inWholeMilliseconds
    return when {
      timeout <= 0 -> fetchContentFromUrl(scrapeRequest, pathContext, span)
      left <= 0 -> ranOutOfTime(scrapeRequest, waited, sanitizeUrl(pathContext.target.url))
      else -> fetchContentFromUrl(scrapeRequest.copy { scrapeTimeoutMillis = left }, pathContext, span)
    }
  }

  // The results of a scrape of [logUrl] whose timeout passed while it [waited] for its turn: a timeout, as one whose
  // target is too slow is.
  private fun ranOutOfTime(
    req: ScrapeRequest,
    waited: Duration,
    logUrl: String,
  ): ScrapeResults {
    val msg =
      "The scrape waited ${waited.inWholeMilliseconds.milliseconds} for its turn, " +
        "past its timeout of ${req.scrapeTimeoutMillis.milliseconds}"
    logger.warn { "Scrape of ${shownMessage(logUrl)} timed out [$msg]" }
    return ScrapeResults(
      srAgentId = req.agentId,
      srScrapeId = req.scrapeId,
      srStatusCode = HttpStatusCode.RequestTimeout.value,
      srFailureReason = msg,
      srUrl = if (req.debugEnabled) logUrl else "",
      scrapeCounterMsg = AgentMetrics.TIMED_OUT,
    )
  }

  private suspend fun fetchContentFromUrl(
    scrapeRequest: ScrapeRequest,
    pathContext: AgentPathManager.PathContext,
    span: Span?,
  ): ScrapeResults {
    // Add the incoming query params to the url, only those a path's QueryFilter lets through if it has one; a source
    // gets those it takes from the request (see fetchFromSource). Query params no proxy encodes fail the scrape before
    // the target is asked (appendQueryParams).
    val target = pathContext.target
    val req =
      when (val queryFilter = pathContext.queryFilter) {
        null -> scrapeRequest
        else -> scrapeRequest.copy { encodedQueryParams = queryFilter.sentTo(target.url, encodedQueryParams) }
      }
    val url =
      try {
        if (target.source == null) appendQueryParams(target.url, req.encodedQueryParams) else target.url
      } catch (e: IllegalArgumentException) {
        return failedResults(e, req, target.url)
      }
    // Timed for agent_scrape_request_latency_seconds, unless the proxy's dashboard asked for the scrape.
    val requestTimer = if (req.dashboardScrape) null else agent.startTimer()
    logger.debug { "Fetching $pathContext" + if (url.isNotBlank()) " URL: ${shownTargetUrl(url)}" else "" }
    return try {
      fetchGuarded(target.copy(url = url), req, pathContext.filter, span)
    } finally {
      requestTimer?.observeDuration()
    }
  }

  // Fetches [target], its URL or its source, within the scrape's timeout, a failure becoming results that say why.
  private suspend fun fetchGuarded(
    target: ScrapeTarget,
    req: ScrapeRequest,
    filter: MetricFilter?,
    span: Span? = null,
  ): ScrapeResults =
    try {
      withTimeout(scrapeTimeout(req)) {
        val source = target.source
        if (source == null)
          fetchContent(target.url, req, filter, span)
        else
          fetchFromSource(source, target.url, req, filter)
      }
    } catch (e: Throwable) {
      failedResults(e, req, target.url)
    }

  // Reads [source], a path served in-process, whose target shows as [label], as a target's body is read: on a thread
  // it may block, which the scrape's timeout interrupts, in a format targetAccept allows, up to maxContentLength, and
  // through [filter]. A source that fails fails the scrape, as a target that can't be reached does, unless it
  // throws a VirtualMachineError.
  private suspend fun fetchFromSource(
    source: MetricsSource,
    label: String,
    req: ScrapeRequest,
    filter: MetricFilter?,
  ): ScrapeResults {
    val out = CappedBytes(maxContentLength)
    val written = runCatchingCancellable { callSource(source, req, targetAccept(req, filter), out) }
    // Checked first, so a source that caught the cap's exception, or wrapped it in its own, is refused all the same.
    if (out.exceeded) {
      val msg = pastLimit(isUnzipped = false)
      logger.warn { "$msg for $label (scrapeId: ${req.scrapeId})" }
      return tooLarge(req, label, msg)
    }
    // A source in Java can return null, which Kotlin doesn't check a call's result for. It names no content type, as an
    // empty one does, so it's taken for the text format; it failed every scrape with a NullPointerException from the
    // stdlib (December 16 review, #32).
    val contentType = written.getOrThrow().takeUnless { it.isNullOrBlank() } ?: TEXT_FORMAT
    return scrapedResults(ScrapedBody(out.toByteArray(), contentType, HttpStatusCode.OK.value), label, req, filter)
  }

  // Calls [source] for [req], in a format [accept] allows, writing to [out], apart from the scrape, so a source stuck
  // in a call that ignores interrupts, such as a socket read, holds a thread of its own, but not the scrape, the
  // agent's other scrapes, or its shutdown (see awaitSource). Until every such call returns, the source isn't called
  // again, so stuck calls don't pile up. What the source throws, short of a VirtualMachineError, fails only the scrape
  // (see sourceFailure). Returns what the source returned, its content type, null from a source in Java that returns
  // it, though the interface's type says it can't.
  private suspend fun callSource(
    source: MetricsSource,
    req: ScrapeRequest,
    accept: String,
    out: CappedBytes,
  ): String? {
    if (stuckSources.containsKey(source))
      throw IOException("A call to the source that outlasted its scrape's timeout hasn't returned")
    val call =
      sourceScope.async {
        try {
          runInterruptible<String?> {
            source.write(accept, requestedNames(req.encodedQueryParams), out)
          }
        } catch (e: Throwable) {
          throw sourceFailure(e, cancelled = !isActive)
        }
      }
    return awaitSource(source, call)
  }

  // What a [call] to [source] returns. One whose scrape times out, or is cancelled, is interrupted, and counts as stuck
  // until it returns. At a timeout it has SOURCE_STOP_TIME to return first, since the next scrape may be waiting for
  // its turn to read this source, and one that stops at the interrupt isn't stuck. One whose scrape is cancelled, as
  // its connection ends, has none: no scrape of that connection waits behind it, and the connection's end, which waits
  // for its scrapes, would come later.
  private suspend fun awaitSource(
    source: MetricsSource,
    call: Deferred<String?>,
  ): String? =
    try {
      call.await()
    } catch (e: CancellationException) {
      call.cancel()
      // NonCancellable, since the scrape's own coroutine has been cancelled, which would end the wait at once
      if (e is TimeoutCancellationException)
        withContext(NonCancellable) { withTimeoutOrNull(SOURCE_STOP_TIME) { call.join() } }
      // Counted before the handler is added, which runs at once for a call that has just completed.
      if (!call.isCompleted) {
        stuckSources.merge(source, 1) { stuck, added -> stuck + added }
        call.invokeOnCompletion { stuckSources.computeIfPresent(source) { _, calls -> (calls - 1).takeIf { it > 0 } } }
      }
      throw e
    }

  // The results of a fetch of [url] that failed with [e], unless [e] must propagate.
  private fun failedResults(
    e: Throwable,
    req: ScrapeRequest,
    url: String,
  ): ScrapeResults {
    // Catch regular exceptions, Ktor's HttpRequestTimeoutException (an IOException) among them, and the scrape
    // timeout's TimeoutCancellationException, but let other CancellationExceptions propagate (like system shutdown).
    // Uses the shared cause-walk predicate so the catch branch and the status-code mapping agree (finding 34).
    if (e is CancellationException && !e.hasTimeoutCause())
      throw e

    // Re-throw JVM Errors (OutOfMemoryError, StackOverflowError, etc.) so the agent terminates
    // instead of swallowing them into a routine 503 result and running in a corrupted state.
    // Mirrors the Error-rethrow policy at Agent.handleConnectionFailure() and connectAgent().
    if (e is Error)
      throw e

    val logUrl = sanitizeUrl(url)
    val redact = { message: String -> UrlLogin.withoutLogin(message, url) }
    return ScrapeResults(
      srAgentId = req.agentId,
      srScrapeId = req.scrapeId,
      srStatusCode = errorCode(e, logUrl, redact),
      srFailureReason = scrapeFailureReason(e, req.debugEnabled, redact),
      srUrl = if (req.debugEnabled) logUrl else "",
      // A fetch that got no answer: the agent's own timeout, or a refused connection, DNS failure, and the like.
      scrapeCounterMsg = if (e.hasTimeoutCause()) AgentMetrics.TIMED_OUT else AgentMetrics.FAILURE,
    )
  }

  // A scrape stops at the agent's scrapeTimeoutSecs, or sooner when the proxy forwards a shorter timeout from the
  // scraping client (Prometheus's X-Prometheus-Scrape-Timeout-Seconds), so the agent does not finish a scrape nobody is
  // still waiting for. A request here carries what fetchInTimeLeft found left of that one. 0 means the client sent
  // none, or the proxy predates the field.
  internal fun scrapeTimeout(request: ScrapeRequest): Duration {
    val configured = agent.options.scrapeTimeoutSecs.seconds
    return if (request.scrapeTimeoutMillis > 0)
      minOf(configured, request.scrapeTimeoutMillis.milliseconds)
    else
      configured
  }

  internal suspend fun fetchContent(
    url: String,
    scrapeRequest: ScrapeRequest,
    filter: MetricFilter? = null,
    span: Span? = null,
  ): ScrapeResults {
    val clientKey = ClientKey(Url(url))
    val entry = httpClientCache.getOrCreateClient(clientKey) { newHttpClient(clientKey) }
    try {
      // A streaming request, so the body is read only by buildScrapeResults, which stops at the size limit. A plain
      // request reads the whole body into the heap before its response block runs, however large it is.
      val headers = prepareRequestHeaders(scrapeRequest, targetAccept(scrapeRequest, filter), span)
      return entry.client.prepareGet(url, headers).execute { response ->
        buildScrapeResults(response, url, scrapeRequest, filter)
      }
    } finally {
      httpClientCache.onFinishedWithClient(entry)
    }
  }

  private fun prepareRequestHeaders(
    request: ScrapeRequest,
    accept: String,
    span: Span?,
  ): HttpRequestBuilder.() -> Unit =
    {
      url.dropLogin()

      val limit = scrapeTimeout(request)
      logger.debug { "Setting scrape timeout = $limit" }
      timeout { requestTimeoutMillis = limit.inWholeMilliseconds }
      attributes.put(EachAddressEngine.DEADLINE, TimeSource.Monotonic.markNow() + limit)
      // Exporters such as blackbox_exporter and snmp_exporter size their work by this header, as they do when
      // Prometheus scrapes them directly.
      header(SCRAPE_TIMEOUT_HEADER, limit.toHeaderSeconds())
      if (!request.dashboardScrape)
        attributes.put(PROMETHEUS_SCRAPE, Unit)
      span?.also { attributes.put(FETCH_TRACE_SPAN, it) }

      // Set non-default headers
      if (accept.isNotEmpty())
        header(ACCEPT, accept)
      val authHeader = request.authHeader.ifBlank { null }
      authHeader?.also { header(HttpHeaders.Authorization, it) }
    }

  private suspend fun buildScrapeResults(
    response: HttpResponse,
    url: String,
    scrapeRequest: ScrapeRequest,
    filter: MetricFilter? = null,
  ): ScrapeResults {
    val statusCode = response.status.value
    val safeUrl = sanitizeUrl(url)
    return if (response.status.isSuccess()) {
      val contentLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
      if (contentLength != null && contentLength > maxContentLength) {
        val msg = "Content length $contentLength exceeds maximum allowed size $maxContentLength"
        // Only the log line names the target and scrape; msg is also the failure reason returned to the proxy.
        logger.warn { "$msg for ${shownTargetUrl(url)} (scrapeId: ${scrapeRequest.scrapeId})" }
        // The body is never read, so cancel the call: a streaming request's cleanup otherwise waits for the body to
        // finish arriving, which a target that stalls after its headers drags out to the scrape timeout.
        response.cancel()
        return tooLarge(scrapeRequest, safeUrl, msg)
      }

      val contentType = response.headers[CONTENT_TYPE].orEmpty()
      val sent = readBody(response, contentLength)
      val contentBytes = decoded(sent, response, contentType)
      if (contentBytes.size > maxContentLength) {
        val msg = pastLimit(isUnzipped = contentBytes !== sent)
        logger.warn { "$msg for ${shownTargetUrl(url)} (scrapeId: ${scrapeRequest.scrapeId})" }
        return tooLarge(scrapeRequest, safeUrl, msg)
      }
      scrapedResults(ScrapedBody(contentBytes, contentType, statusCode), safeUrl, scrapeRequest, filter)
    } else {
      ScrapeResults(
        srAgentId = scrapeRequest.agentId,
        srScrapeId = scrapeRequest.scrapeId,
        srStatusCode = statusCode,
        srUrl = if (scrapeRequest.debugEnabled) safeUrl else "",
        srFailureReason = if (scrapeRequest.debugEnabled) "Unsuccessful response code $statusCode" else "",
        scrapeCounterMsg = AgentMetrics.UNSUCCESSFUL,
      )
    }
  }

  // The target's body, read straight from the response channel, up to maxContentLength + 1 bytes, which the caller
  // refuses. A response with no Content-Length header (e.g. chunked transfer encoding) or an understated one bypasses
  // the caller's header guard, and bodyAsText() would buffer the entire body into the heap before the size check -- a
  // memory-exhaustion vector. readBuffer caps the read; fetchContent's request streams, so nothing read the body before
  // this. The bytes are reused for both the size check and gzip; ByteArray.zip() avoids the second UTF-8 encode that
  // String.zip() would do.
  //
  // A body the target cut short, as a target that crashes, restarts, or has its connection reset partway through its
  // answer does, throws, failing the scrape as an unreachable target fails it. Neither the client nor the bounded read
  // always says so: the read stops at a channel closed with a cause without rethrowing it, and the engine stops a body
  // at the connection's end however much of its Content-Length is still to come. So the read is checked as Ktor's own
  // checkContentLength checks a body it reads whole, against the Content-Length the engine read it by (December 16
  // review, #24).
  private suspend fun readBody(
    response: HttpResponse,
    contentLength: Long?,
  ): ByteArray {
    val channel = response.bodyAsChannel()
    val bytes =
      try {
        channel.readBuffer(maxContentLength + 1).readByteArray()
      } catch (e: CancellationException) {
        throw endedEarly(e)
      } catch (e: IOException) {
        // The read itself can throw for a cut body too, as a ClosedByteChannelException for a chunked one, depending
        // on when the connection's end reaches the channel.
        throw endedEarly(e)
      }
    if (bytes.size <= maxContentLength)
      requireWhole(channel, bytes.size, framingLength(response, contentLength))
    return bytes
  }

  // [bytes], [response]'s body, with its Content-Encoding undone, which is what every size shown is of. The limit holds
  // for the body as it was sent too, so one past it, which the caller refuses, comes back as it is.
  private suspend fun decoded(
    bytes: ByteArray,
    response: HttpResponse,
    contentType: String,
  ): ByteArray {
    if (bytes.size > maxContentLength)
      return bytes
    val encoding = response.headers.getAll(HttpHeaders.ContentEncoding)?.joinToString().orEmpty()
    val ensureActive = currentCoroutineContext()::ensureActive
    return TargetEncoding.decoded(bytes, encoding, contentType, maxContentLength, ensureActive)
  }

  private fun pastLimit(isUnzipped: Boolean): String {
    val content = if (isUnzipped) "Unzipped content" else "Content"
    return "$content size exceeds maximum allowed size of $maxContentLength bytes"
  }

  // Throws when the body read from [channel], [size] bytes of it, ended before the target had sent all of it: the
  // channel was closed with a cause, or the size isn't the [framingLength] the engine read it by.
  private suspend fun requireWhole(
    channel: ByteReadChannel,
    size: Int,
    framingLength: Long?,
  ) {
    channel.closedCause?.also { throw endedEarly(it) }
    if (framingLength != null && size.toLong() != framingLength)
      throw IOException("Content-Length mismatch: expected $framingLength bytes, received $size")
  }

  // The Content-Length the engine read [response]'s body by, or null where it read the body otherwise: CIO reads a
  // chunked body by its chunks, whatever a Content-Length beside them says (RFC 9112, section 6.3), reads no body for a
  // 204, and reads a body whose Content-Length is negative as one with none, to the connection's close. Ktor's
  // checkContentLength skips a negative one too.
  private fun framingLength(
    response: HttpResponse,
    contentLength: Long?,
  ): Long? {
    val chunked =
      response.headers[HttpHeaders.TransferEncoding]
        ?.split(',')
        ?.any { it.trim().equals("chunked", ignoreCase = true) } == true
    return contentLength?.takeIf { it >= 0 && !chunked && response.status != HttpStatusCode.NoContent }
  }

  // What a target's body that ended with [cause] fails its scrape with. The scrape's own cancellation, its timeout
  // among the causes, closes the body too, and goes on as it is. Anything else is the body's failure, a cancellation of
  // the response included, which Ktor gives when the body's connection drops: as it is, it would pass for the scrape's
  // own cancellation, which failedResults lets through, and end the scrape with no results.
  private suspend fun endedEarly(cause: Throwable): IOException {
    currentCoroutineContext().ensureActive()
    // A cancellation's message, Ktor's "Receive failed", says nothing: why the body failed is in its causes.
    val why = cause.causeChain().firstOrNull { it !is CancellationException } ?: cause
    return IOException("The target's body ended early: ${why.message ?: why.simpleClassName}", cause)
  }

  // agent.http.maxContentLengthMBytes, in bytes: the most of a target's body, or of what a source writes, that's read.
  private val maxContentLength: Long get() = agent.options.maxContentLengthMBytes * 1024L * 1024L

  // The results of a scrape that got [body] from the target at [safeUrl].
  private suspend fun scrapedResults(
    body: ScrapedBody,
    safeUrl: String,
    scrapeRequest: ScrapeRequest,
    filter: MetricFilter?,
  ): ScrapeResults {
    val contentBytes = body.bytes
    // Filter before the gzip decision so gzip and chunking both see the reduced payload. The
    // maxContentLength guard deliberately runs against the RAW bytes: it is a memory bound,
    // and filtering must not become a way around it. A null outcome means the filter deliberately
    // passed the payload through (an unfilterable content type), so no metrics are recorded and the
    // raw bytes are used verbatim.
    val outcome = filter?.let { filtered(it, contentBytes, body.contentType, scrapeRequest) }
    val filteredBytes = outcome?.bytes ?: contentBytes

    // A protobuf body goes gzipped whatever its size: a result's plain form is a string, which can't hold its bytes.
    val zipped =
      filteredBytes.size > agent.options.minGzipSizeBytes || Exposition.isProtobufContentType(body.contentType)
    return ScrapeResults(
      srAgentId = scrapeRequest.agentId,
      srScrapeId = scrapeRequest.scrapeId,
      srValidResponse = true,
      srStatusCode = body.statusCode,
      srContentType = body.contentType,
      srZipped = zipped,
      // A filtered payload is already in hand as text -- don't decode the bytes it was just encoded to.
      srContentAsText = if (zipped) "" else (outcome?.text ?: filteredBytes.decodeToString()),
      srContentAsZipped = if (zipped) filteredBytes.zip() else EMPTY_BYTE_ARRAY,
      srUrl = if (scrapeRequest.debugEnabled) safeUrl else "",
      scrapeCounterMsg = SUCCESS_LABEL,
      rawSize = contentBytes.size,
      filteredSize = filteredBytes.size,
      filterLinesDropped = outcome?.linesDropped,
    )
  }

  // A scrape refused for a body over agent.http.maxContentLengthMBytes, as [msg] says; only debug sends the proxy why.
  private fun tooLarge(
    scrapeRequest: ScrapeRequest,
    safeUrl: String,
    msg: String,
  ) = ScrapeResults(
    srAgentId = scrapeRequest.agentId,
    srScrapeId = scrapeRequest.scrapeId,
    srStatusCode = HttpStatusCode.PayloadTooLarge.value,
    srUrl = if (scrapeRequest.debugEnabled) safeUrl else "",
    srFailureReason = if (scrapeRequest.debugEnabled) msg else "",
    scrapeCounterMsg = AgentMetrics.UNSUCCESSFUL,
  )

  // [bytes] filtered by [filter]. What it drops is counted in the filter's counts and agent_filter_* only for a scrape
  // Prometheus asked for: a dashboard's, the proxy's or the agent's own, counts nothing, as it counts in no
  // agent_scrape_* metric. The filter stops when the scrape is cancelled, its timeout passing among the causes.
  private suspend fun filtered(
    filter: MetricFilter,
    bytes: ByteArray,
    contentType: String,
    scrapeRequest: ScrapeRequest,
  ): FilterOutcome? {
    val ensureActive = currentCoroutineContext()::ensureActive
    if (scrapeRequest.dashboardScrape)
      return filter.previewBytes(bytes, contentType, ensureActive)
    // Only paths with a filter ever create series here, so cardinality stays bounded. Labeled by the path's key, which
    // fetchScrapeUrl looked the path up by, so a path's series is the same whichever proxy asked.
    val path = AgentPathManager.requestedPathKey(scrapeRequest.path)
    val outcome =
      filter.filterBytes(bytes, contentType, ensureActive) {
        agent.metrics { filterFailOpenCount.labelValues(agent.launchId, path, MetricFilter.NON_TEXT).inc() }
      }
    outcome?.also {
      agent.metrics {
        // None for a protobuf body, which has no lines
        it.linesDropped?.also { lines ->
          filterLinesDropped.labelValues(agent.launchId, path).inc(lines.toDouble())
        }
        filterBytesSaved.labelValues(agent.launchId, path).inc(it.bytesSaved.toDouble())
      }
    }
    return outcome
  }

  // The client for the targets of one ClientKey, Ktor's CIO engine. CIO limits each response header line to 8 KiB but
  // not how many there are (December 4 audit, #6). The JDK's HTTP client, which limits them, refuses a host name with
  // an underscore, such as a Compose service's, which java.net.URI can't parse, so the agent stays on CIO until an
  // engine with both comes.
  private fun newHttpClient(clientKey: ClientKey): HttpClient =
    HttpClient(EachAddressEngine) {
      expectSuccess = false
      // Redirects are followed by followSameOriginRedirects, installed below, rather than by Ktor.
      followRedirects = false
      engine {
        // Threads beside Dispatchers.IO's, which a view of it isn't held to. The engine's selector blocks a thread
        // while it waits on its sockets, between scrapes too, so on Dispatchers.IO itself, whose 64 threads the JVM's
        // agents share with the app around them, more than 64 clients took turns with them, half a second at a time,
        // and their scrapes timed out. Each client has a view of its own: sharing one, they'd take turns again.
        // Ktor's socket reads and writes run on Dispatchers.IO whatever this is, but never block a thread there.
        val threads = Dispatchers.IO.limitedParallelism(CLIENT_PARALLELISM)
        dispatcher = threads
        // Trust-all (insecure, all-or-nothing) takes precedence; otherwise a custom JKS/PKCS12 trust store (e.g. a
        // private CA); otherwise the JDK default trust store. Resolved once (see the httpsTrustManager field) rather
        // than re-read from disk on every client (re)creation. Any but trust-all checks what the certificate names too.
        val name = clientKey.certificateName
        https {
          trustManager = httpsTrustManager as? TrustAllX509TrustManager ?: TargetTrustManager(httpsTrustManager, name)
        }
        // With a resolver, a target dialed at an IPv4 address needs no reverse DNS lookup, and its certificate is
        // compared with the address. Behind an HTTP proxy of the JVM's, the address is looked up all the same, so the
        // client is told what to compare. An IPv6 address gets neither, since its brackets would count as part of it
        // there, and no certificate would name it.
        if (name.kind != CertificateName.Kind.IPV6) {
          https.serverName = name.host
          dnsResolver =
            EachAddressEngine.resolver { host ->
              withContext(threads) { runInterruptible { targetAddresses.of(host) } }
            }
        }
      }

      // Each scrape sets its own timeout (prepareRequestHeaders). With the plugin installed, CIO ignores its engine's
      // requestTimeout, so no other limit applies.
      install(HttpTimeout)

      install(HttpRequestRetry) {
        agent.options.scrapeMaxRetries.also { maxRetries ->
          if (maxRetries <= 0) {
            noRetry()
          } else {
            retryOnException(maxRetries)
            retryIf(maxRetries) { _, response ->
              response.status.value in 500..599
            }
            modifyRequest { request ->
              request.headers.append("x-retry-count", retryCount.toString())
              if (request.attributes.contains(PROMETHEUS_SCRAPE))
                agent.metrics { scrapeRetryCount.labelValues(agent.launchId).inc() }
              // Each retry's count replaces the last's, so the fetch's span ends with how many there were.
              request.attributes.getOrNull(FETCH_TRACE_SPAN)?.tag(TAG_RETRIES, retryCount.toString())
            }
            exponentialDelay(maxDelayMs = MAX_RETRY_DELAY_MS)
          }
        }
      }

      // Setup authentication if username and password are specified. The credentials go with the first request rather
      // than in answer to a 401, since a target that answers an unauthenticated request with 403 or a login redirect
      // never sends one. An Authorization header forwarded from Prometheus is sent instead, as it always was, and the
      // URL's credentials answer a 401 to it. Only same-origin redirects are followed, so they reach only the target.
      clientKey.credentials?.let { creds ->
        install(Auth) {
          basic {
            sendWithoutRequest { request -> !request.headers.contains(HttpHeaders.Authorization) }
            credentials {
              BasicAuthCredentials(creds.username, creds.password)
            }
          }
        }
      }
    }.apply { plugin(HttpSend).intercept { request -> followSameOriginRedirects(request) } }

  // Follows a redirect only to the request's own origin: the same scheme, host, and port. Ktor's HttpRedirect followed
  // any redirect and sent every hop back through the Auth plugin, whose Basic provider answers a 401 challenge from
  // whatever host sent it -- so a target, or an open redirect reached through query parameters any HTTP caller can
  // forward, could collect the credentials configured for the target, or point the agent at an internal address
  // whose body came back through the proxy's scrape port. With no other origin reachable, the Auth plugin only ever
  // answers the target itself. A redirect elsewhere is returned as it is, so the scrape reports its 3xx status.
  // Opts in to Ktor's internal takeFromWithExecutionContext, which Ktor's own HttpRedirect uses to build each hop; if
  // Ktor changes it, the upgrade fails to compile here rather than silently losing the request timeout.
  @OptIn(InternalAPI::class)
  private suspend fun Sender.followSameOriginRedirects(request: HttpRequestBuilder): HttpClientCall {
    var call = execute(request)
    repeat(MAX_REDIRECTS) {
      val location = call.response.headers[HttpHeaders.Location]
      if (call.response.status !in REDIRECT_STATUSES || location == null)
        return call
      val from = call.request.url
      val to = URLBuilder(from).apply { parameters.clear() }.takeFrom(location).build()
      if (!from.hasSameOrigin(to)) {
        logger.warn {
          "Not following redirect from ${shownTargetUrl(from.toString())} to another origin: " +
            shownTargetUrl(to.toString())
        }
        return call
      }
      // WithExecutionContext: HttpTimeout arms its request timeout on the original request's execution context, and
      // closing the client cancels through it; a plain takeFrom gave each hop a fresh one that neither reached.
      val next =
        HttpRequestBuilder().takeFromWithExecutionContext(request).apply {
          url.takeFrom(to)
          url.dropLogin()
        }
      call = execute(next)
    }
    return call
  }

  // A request's URL goes without a login, its target's or one a redirect names, since Ktor quotes the URL in its
  // exceptions and, at TRACE, its log lines, and sends an HTTP proxy the whole of it. The client has the target's login
  // in its key, and sends it as a header (newHttpClient).
  private fun URLBuilder.dropLogin() {
    user = null
    password = null
  }

  private fun Url.hasSameOrigin(other: Url) =
    protocol == other.protocol && host.equals(other.host, ignoreCase = true) && port == other.port

  suspend fun close() {
    sourceScope.cancel()
    httpClientCache.close()
  }

  companion object {
    private val logger = logger {}

    // On a request for Prometheus's scrape, not a dashboard's: agent_scrape_retries_total counts its retries.
    private val PROMETHEUS_SCRAPE = AttributeKey<Unit>("PrometheusScrape")

    // On a request for a traced fetch: its span, which each retry tags. A retry's request copies its attributes.
    private val FETCH_TRACE_SPAN = AttributeKey<Span>("FetchTraceSpan")

    // The failure reason is sent to the proxy -- which writes it to its activity log -- even with debug off,
    // and HTTP client exception messages embed the request URL, the tokens in its query included. [redact] masks first
    // what only a caller that knows the target's URL can find, as errorCode's does.
    internal fun scrapeFailureReason(
      e: Throwable,
      debugEnabled: Boolean,
      redact: (String) -> String = { it },
    ): String {
      val safeMessage = e.message?.takeIf { it.isNotBlank() }?.let { sanitizeUrlsInText(redact(it)) }
      return when {
        safeMessage == null -> e.simpleClassName
        debugEnabled -> "${e.simpleClassName} - $safeMessage"
        else -> safeMessage
      }
    }

    /**
     * Selects the [X509TrustManager] for the HTTPS scrape client, or `null` to use the JDK default
     * trust store. [trustAllX509Certificates] (insecure, all-or-nothing) takes precedence over a
     * custom [trustStorePath]; an empty path with trust-all disabled yields `null`.
     */
    internal fun resolveHttpsTrustManager(
      trustAllX509Certificates: Boolean,
      trustStorePath: String,
      trustStorePassword: String,
    ): X509TrustManager? =
      when {
        trustAllX509Certificates -> TrustAllX509TrustManager
        trustStorePath.isNotEmpty() -> SslSettings.getTrustManager(trustStorePath, trustStorePassword)
        else -> null
      }

    // The threads an HTTP client's engine may use at once, started only as it needs them: one for its selector, and one
    // for each host name lookup in progress, which blocks. As many as Dispatchers.IO has by default.
    private const val CLIENT_PARALLELISM = 64

    // Cap on each retry's backoff delay; the scrape timeout bounds the retries' total time (finding 28).
    private const val MAX_RETRY_DELAY_MS = 5000L

    // How long a source whose scrape has timed out has to return, once interrupted, before it counts as stuck. As the
    // Go agent's handlerStopTime.
    private val SOURCE_STOP_TIME = 100.milliseconds

    // What the agent dashboard's Scrape now asks a target for: text, which the dashboard shows, as the proxy's does.
    private const val DASHBOARD_ACCEPT = "text/plain"

    // Prometheus's scrape timeout, which the proxy also reads from the scrape request.
    private const val SCRAPE_TIMEOUT_HEADER = "X-Prometheus-Scrape-Timeout-Seconds"

    // Seconds in the format Prometheus sends them: "10", "2.5".
    private fun Duration.toHeaderSeconds(): String =
      BigDecimal(inWholeMilliseconds).movePointLeft(3).stripTrailingZeros().toPlainString()

    // The Accept header a scrape's target, or its source, is asked with: Prometheus's own, protobuf included, which it
    // asks for first with native histograms enabled, when the proxy can carry protobuf for the path, and only its text
    // formats otherwise. A path with a [filter] is asked only for what the filter can read and match (see
    // [filterableAccept]).
    private fun targetAccept(
      request: ScrapeRequest,
      filter: MetricFilter?,
    ): String {
      val accept = if (request.protobuf) request.accept else textOnlyAccept(request.accept)
      return if (filter == null) accept else filterableAccept(accept)
    }

    /**
     * What [accept], a scrape's `Accept` header, asks for that a target answers in text, for a scrape whose body has to
     * be (see [targetAccept]): its entries for the text formats, and for any type, which gets a target's default. Empty
     * when it has none, in which case no `Accept` header is sent and the target uses its default.
     *
     * Any client that reaches the proxy writes the header, so the entries to keep are named, not protobuf's to drop:
     * Spring Boot answers a wildcard for `application` types in protobuf. An entry that names protobuf in a parameter
     * goes too, since the Prometheus Java client looks for the type anywhere in the header.
     */
    internal fun textOnlyAccept(accept: String): String =
      entriesOf(accept) {
        (Exposition.isTextContentType(it) || isAnyType(it)) && !it.contains("protobuf", ignoreCase = true)
      }.joinToString(",")

    /**
     * What [accept], a scrape's `Accept` header, asks for that a path's filter can read and match: its entries for the
     * text formats, for protobuf, and for any type, in UTF-8, with metric names only as they are or with underscores.
     *
     * The entries to keep are named, as [textOnlyAccept]'s are, since a target asked for anything else it can write,
     * such as JSON, would answer in a body the filter lets through whole. An entry for another of protobuf's encodings
     * stays, and an answer in it fails the scrape.
     *
     * A filter matches a name as the target spells it, which the header's `escaping` parameter chooses: with `dots`,
     * the Prometheus Java client writes internal_secret as internal__secret, which a rule for it doesn't match. Targets
     * differ in how they read a crafted header, such as whether a quoted value hides the parameters inside it, so each
     * entry is written afresh from the parameters the formats define, never edited. One that names no escaping still
     * names none, for its target's default.
     *
     * Nor does a `charset` but UTF-8, the only one a filter reads text in, reach the target: Spring writes a handler's
     * String in the charset the entry asks for, and read as UTF-8, a name written in UTF-16 is one no rule matches.
     */
    internal fun filterableAccept(accept: String): String =
      entriesOf(accept) { MetricFilter.isFilterableContentType(it) || isAnyType(it) }
        .joinToString(",") { entry ->
          val parts = entry.split(';')
          (listOf(parts.first()) + parts.drop(1).mapNotNull { filterableParameter(it) }).joinToString(";") { it.trim() }
        }

    // The entries of [accept] that [keep] keeps, in their order
    private fun entriesOf(
      accept: String,
      keep: (String) -> Boolean,
    ): List<String> = accept.split(',').map { it.trim() }.filter(keep)

    // An Accept entry's [parameter] as [filterableAccept] writes it, or null to leave it out
    private fun filterableParameter(parameter: String): String? {
      val name = parameter.substringBefore('=').trim().lowercase()
      val value = parameter.substringAfter('=', "").trim()
      return when {
        name == "escaping" -> "$name=${if (value == "allow-utf-8") value else "underscores"}"
        name == "charset" -> "$name=utf-8".takeIf { value.equals("utf-8", ignoreCase = true) }
        name in ACCEPT_PARAMETERS && PLAIN_VALUE.matches(value) -> "$name=$value"
        else -> null
      }
    }

    // The parameters of an Accept entry a filtered path's target is asked with, beside escaping and charset, and what
    // each one's value is made of, which holds no quote or separator
    private val ACCEPT_PARAMETERS: Set<String> = ["version", "proto", "encoding", "q"]
    private val PLAIN_VALUE = Regex("[0-9A-Za-z._-]+")

    // Whether [entry], one of an Accept header's, is for any type
    private fun isAnyType(entry: String): Boolean = entry.substringBefore(';').trim() == ANY_TYPE

    // The media type of an Accept entry that takes any
    private const val ANY_TYPE = "*/*"

    // The content type of a source that names none: the Prometheus text format, which a scrape always accepts.
    private const val TEXT_FORMAT = "text/plain; version=0.0.4; charset=utf-8"

    // What the agent makes of [e], which a source's call threw: the call's own cancellation, when it was [cancelled],
    // or a VirtualMachineError, as they are, and an exception as it is; but an Error, or a CancellationException or
    // InterruptedException the source threw itself, as an IOException, so it fails the scrape and not the agent.
    private fun sourceFailure(
      e: Throwable,
      cancelled: Boolean,
    ): Throwable {
      // runInterruptible gives an InterruptedException as a CancellationException caused by it, which the coroutines'
      // stack trace recovery can wrap again
      val interrupted = (e as? CancellationException)?.causeChain()?.firstOrNull { it is InterruptedException }
      val thrown = interrupted ?: e
      return when {
        e is CancellationException && cancelled -> {
          e
        }

        thrown is VirtualMachineError -> {
          thrown
        }

        thrown is Error || thrown is CancellationException || thrown is InterruptedException -> {
          // Its message as it is: scrapeFailureReason redacts the failure reason it becomes.
          IOException("The source threw ${thrown.summary { it }}", thrown)
        }

        else -> {
          thrown
        }
      }
    }

    // The metric families a scrape asks for with name[] parameters, as the Prometheus client libraries read them; empty
    // for all of them.
    private fun requestedNames(encodedQueryParams: String): Set<String> =
      if (encodedQueryParams.isBlank())
        emptySet()
      else
        parseQueryString(encodedQueryParams).getAll("name[]").orEmpty().toSet()

    // Ktor's own default is 20; a metrics endpoint needs a hop or two at most.
    private const val MAX_REDIRECTS = 5

    private val REDIRECT_STATUSES =
      setOf(
        HttpStatusCode.MovedPermanently,
        HttpStatusCode.Found,
        HttpStatusCode.SeeOther,
        HttpStatusCode.TemporaryRedirect,
        HttpStatusCode.PermanentRedirect,
      )

    private fun handleInvalidPath(
      scrapeRequest: ScrapeRequest,
      warnings: KeyedThrottle<String>,
    ): ScrapeResults {
      val shown = shownValue(scrapeRequest.path)
      logger.warnThrottled(warnings, shown) { "Invalid path in fetchScrapeUrl(): $shown" }
      return ScrapeResults(
        srAgentId = scrapeRequest.agentId,
        srScrapeId = scrapeRequest.scrapeId,
        srStatusCode = HttpStatusCode.NotFound.value,
        scrapeCounterMsg = AgentMetrics.INVALID_PATH,
        srUrl = if (scrapeRequest.debugEnabled) "None" else "",
        srFailureReason = if (scrapeRequest.debugEnabled) "Invalid path: ${scrapeRequest.path}" else "",
      )
    }
  }
}

// A successful scrape's body, within maxContentLength: its [bytes], their [contentType], and the [statusCode] the
// target answered with.
private class ScrapedBody(
  val bytes: ByteArray,
  val contentType: String,
  val statusCode: Int,
)

// What a MetricsSource writes, up to [limit] bytes, as a target's body is read only up to the limit: a write past it
// throws, and [exceeded] records it, so a source that catches the exception is refused all the same. The bytes go into
// a segmented buffer, as a target's body does, not an array that doubles as it grows, so a body near the limit takes
// about twice the limit with its copy into toByteArray()'s, not three times. Each write is atomic, so a source writing
// from several threads at once neither loses bytes nor passes the limit between one write's check and its bytes.
private class CappedBytes(
  private val limit: Long,
) : OutputStream() {
  private val buffer = Buffer()

  // Read on the scrape's thread, set on whichever thread the source wrote from
  @Volatile
  var exceeded = false
    private set

  @Synchronized
  override fun write(b: Int) {
    reserve(1)
    buffer.writeByte(b.toByte())
  }

  @Synchronized
  override fun write(
    b: ByteArray,
    off: Int,
    len: Int,
  ) {
    Objects.checkFromIndexSize(off, len, b.size)
    reserve(len)
    buffer.write(b, off, off + len)
  }

  // The bytes written, which this takes out
  @Synchronized
  fun toByteArray(): ByteArray = buffer.readByteArray()

  private fun reserve(len: Int) {
    if (buffer.size + len > limit) {
      exceeded = true
      throw IOException("Metrics exceed the maximum allowed size of $limit bytes")
    }
  }
}

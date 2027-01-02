@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import brave.handler.MutableSpan
import com.pambrose.common.dsl.KtorDsl.newHttpClient
import com.pambrose.common.util.zip
import io.kotest.core.spec.style.StringSpec
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.contentType
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.path
import io.ktor.server.routing.routing
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import io.prometheus.common.rawRequest
import io.prometheus.common.sendGet
import io.prometheus.Proxy
import io.prometheus.common.CountingProxyMetrics
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.ScrapeResults
import io.prometheus.common.ScrapeTracing
import io.prometheus.common.TestPorts.PROXY_HTTP_PORT
import io.prometheus.common.captureLogs
import io.prometheus.common.collectingScrapeTracing
import io.prometheus.common.proxyOptions
import io.prometheus.common.startAndAwaitReady
import ch.qos.logback.classic.Level
import io.prometheus.grpc.ScrapeRequest
import io.prometheus.grpc.registerAgentRequest
import io.prometheus.metrics.core.metrics.Counter
import io.prometheus.proxy.ProxyHttpConfig.configureKtorServer
import io.prometheus.proxy.ScrapeHeaders.Companion.SCRAPE_TIMEOUT_HEADER
import io.prometheus.proxy.relay.RelayFootprint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import io.ktor.server.cio.CIO as ServerCIO
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout

@Suppress("LargeClass")
class ProxyHttpRoutesTest : StringSpec() {
  private val testProxies: MutableList<Proxy> = []

  // A mock proxy with debug and the dashboard switched as given, plus its event bus, for the bookkeeping tests.
  private fun bookkeepingProxy(
    debugEnabled: Boolean,
    dashboardEnabled: Boolean,
  ): Pair<Proxy, ProxyEventBus> {
    val options = mockk<ProxyOptions>(relaxed = true)
    every { options.debugEnabled } returns debugEnabled
    every { options.dashboardEnabled } returns dashboardEnabled
    val bus = mockk<ProxyEventBus>(relaxed = true)
    val proxy = mockk<Proxy>(relaxed = true)
    every { proxy.options } returns options
    every { proxy.eventBus } returns bus
    return proxy to bus
  }

  private fun scrapedResponse() =
    ScrapeRequestResponse(statusCode = HttpStatusCode.OK, updateMsg = "success", fetchDuration = 10.milliseconds)

  // The agent a bookkeeping test's scrape went to
  private fun scrapingAgent(): AgentContext =
    mockk {
      every { agentId } returns "agent-1"
      every { agentName } returns "agent"
    }

  // Calls recordScrapeOutcome on [proxy] with debug switched on, so the /debug activity line these tests assert is
  // written.
  private fun callRecordScrapeOutcome(
    path: String,
    response: ScrapeRequestResponse,
    proxy: Proxy,
  ) {
    val options = mockk<ProxyOptions>(relaxed = true)
    every { options.debugEnabled } returns true
    every { proxy.options } returns options
    ProxyHttpRoutes.recordScrapeOutcome(path, scrapingAgent(), PATH_IDENTITY, response, proxy)
  }

  private fun createSpyProxyForRoutes(vararg extraArgs: String): Proxy {
    val proxy = spyk(
      Proxy(
        options = proxyOptions(extraArgs.asList()),
        inProcessServerName = "proxy-routes-test-${System.nanoTime()}",
        testMode = true,
      ),
    )
    every { proxy.isRunning } returns true
    testProxies += proxy
    return proxy
  }

  // Serves [proxy]'s routes on a loopback port the OS picks, for [block], which gets the port and a client. [onRespond]
  // is called with each call as a route responds to it, inside the route, before the response is sent. [configured]
  // installs the scrape server's plugins too, as ProxyHttpService does, but for its call log.
  private suspend fun <T> withScrapeRoutes(
    proxy: Proxy,
    onRespond: (ApplicationCall) -> Unit = {},
    configured: Boolean = false,
    block: suspend (port: Int, client: HttpClient) -> T,
  ): T {
    val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
      if (configured) configureKtorServer(proxy, isTestMode = true)
      install(createApplicationPlugin("RespondProbe") { onCallRespond { call -> onRespond(call) } })
      routing {
        val r = this
        with(ProxyHttpRoutes) { r.handleRequests(proxy) }
      }
    }
    return try {
      val port = server.startAndAwaitReady()
      newHttpClient().use { client -> block(port, client) }
    } finally {
      server.stop(0, 0)
    }
  }

  // Turns on every consumer of a scrape's path on [proxy]: debug and the dashboard, so a scrape writes its /debug line,
  // its dashboard record, and its event, which goes to the returned bus; and the metrics, whose proxy.metrics { }
  // blocks run against the returned mock, so a test can verify the per-path labels.
  private fun recordEverything(proxy: Proxy): Pair<ProxyMetrics, ProxyEventBus> {
    val options = spyk(proxy.options)
    every { options.debugEnabled } returns true
    every { options.dashboardEnabled } returns true
    every { proxy.options } returns options
    val bus = mockk<ProxyEventBus>(relaxed = true)
    every { proxy.eventBus } returns bus
    val metrics = mockk<ProxyMetrics>(relaxed = true)
    // A relaxed counter's labelValues() answers a plain DataPoint, which the route's count can't cast to a counter's; a
    // real counter, never registered, takes the counts instead.
    every { metrics.scrapeRequestCount } returns
      Counter.builder().name("test_requests_total").labelNames("type").build()
    every { proxy.metrics(any<ProxyMetrics.() -> Unit>()) } answers { firstArg<ProxyMetrics.() -> Unit>()(metrics) }
    return metrics to bus
  }

  // Plays [agentContext]'s agent for [count] scrapes, answering each with a small plain-text body, or with [zipped], a
  // gzipped one, and returns the scrape requests it was sent, in order.
  private fun CoroutineScope.answerScrapes(
    proxy: Proxy,
    agentContext: AgentContext,
    count: Int,
    zipped: ByteArray? = null,
  ): Deferred<List<ScrapeRequest>> =
    async {
      List(count) {
        val wrapper = agentContext.readScrapeRequest()!!
        proxy.scrapeRequestManager.assignScrapeResults(
          ScrapeResults(
            srAgentId = agentContext.agentId,
            srScrapeId = wrapper.scrapeId,
            srValidResponse = true,
            srStatusCode = 200,
            srContentType = "text/plain; charset=utf-8",
            srZipped = zipped != null,
            srContentAsText = if (zipped == null) "metric_value 1.0" else "",
            srContentAsZipped = zipped ?: byteArrayOf(),
          ),
        ) { true }
        wrapper.scrapeRequest
      }
    }

  init {
    afterTest {
      testProxies.forEach { proxy ->
        proxy.scrapeRequestManager.failAllInFlightScrapeRequests("test cleanup", ProxyFailure.PROXY_STOPPED)
        proxy.agentContextManager.invalidateAllAgentContexts()
      }
      testProxies.clear()
    }

    // ==================== Per-scrape bookkeeping ====================

    // The activity log feeds only /debug, and the scrape record and ScrapeCompleted event feed only the dashboard.
    // Both are off by default, so a scrape must not pay for either one unless it is on.
    "recordScrapeOutcome should skip all bookkeeping when debug and the dashboard are both off" {
      val (proxy, bus) = bookkeepingProxy(debugEnabled = false, dashboardEnabled = false)

      ProxyHttpRoutes.recordScrapeOutcome("metrics", scrapingAgent(), PATH_IDENTITY, scrapedResponse(), proxy)

      verify(exactly = 0) { proxy.logActivity(any()) }
      verify(exactly = 0) { proxy.recordScrape(any()) }
      verify(exactly = 0) { bus.emit(any()) }
    }

    "recordScrapeOutcome should write only the activity log when only debug is on" {
      val (proxy, bus) = bookkeepingProxy(debugEnabled = true, dashboardEnabled = false)

      ProxyHttpRoutes.recordScrapeOutcome("metrics", scrapingAgent(), PATH_IDENTITY, scrapedResponse(), proxy)

      verify(exactly = 1) { proxy.logActivity(match { it.contains("/metrics - success - 200") }) }
      verify(exactly = 0) { proxy.recordScrape(any()) }
      verify(exactly = 0) { bus.emit(any()) }
    }

    "recordScrapeOutcome should record the scrape and emit its event when only the dashboard is on" {
      val (proxy, bus) = bookkeepingProxy(debugEnabled = false, dashboardEnabled = true)

      ProxyHttpRoutes.recordScrapeOutcome("metrics", scrapingAgent(), PATH_IDENTITY, scrapedResponse(), proxy)

      verify(exactly = 0) { proxy.logActivity(any()) }
      verify(exactly = 1) { proxy.recordScrape(match { it.path == "metrics" && it.outcome == "success" }) }
      verify(exactly = 1) { bus.emit(ofType<ProxyEvent.ScrapeCompleted>()) }
    }

    // A departed path's row is attributed by its last scrape when the proxy no longer holds its departure, so the
    // record carries what the row and the search show: the agent's name, and the identity the path was registered
    // under. December 16 review #2: the record carried the identity the agent registered as, which an agent that
    // registered its paths without calling registerAgent left empty, so the dashboard showed its scrapes under no
    // identity while they counted against the path's. The agent's mock has no identity to read, so reading it fails.
    "recordScrapeOutcome should record the agent's id and name, and the identity the path was registered under" {
      val (proxy, _) = bookkeepingProxy(debugEnabled = false, dashboardEnabled = true)

      ProxyHttpRoutes.recordScrapeOutcome("metrics", scrapingAgent(), PATH_IDENTITY, scrapedResponse(), proxy)

      verify(exactly = 1) {
        proxy.recordScrape(match { it.agentId == "agent-1" && it.agentName == "agent" && it.identity == "team-a" })
      }
    }

    // ==================== recordScrapeOutcome Tests ====================
    // recordScrapeOutcome is the single point where a completed scrape becomes observable: the /debug text line
    // asserted here (written only while debug is on), plus a structured record for the dashboard and an event on the
    // bus (only while the dashboard is on).
    // It formats: "/$path - $updateMsg - $statusCode [reason: [$failureReason]] time: $fetchDuration url: $url"

    "recordScrapeOutcome should format success status without failure reason" {
      val capturedActivity = slot<String>()
      val mockProxy = mockk<Proxy>(relaxed = true)
      every { mockProxy.logActivity(capture(capturedActivity)) } returns Unit

      val response = ScrapeRequestResponse(
        statusCode = HttpStatusCode.OK,
        updateMsg = "success",
        contentText = "metric 1.0",
        url = "http://localhost:$PROXY_HTTP_PORT/metrics",
        fetchDuration = 150.milliseconds,
      )

      callRecordScrapeOutcome("metrics", response, mockProxy)

      capturedActivity.captured shouldContain "/metrics - success - 200 OK"
      capturedActivity.captured shouldContain "time: 150ms"
      capturedActivity.captured shouldContain "url: http://localhost:$PROXY_HTTP_PORT/metrics"
      // Success should NOT include "reason:" text
      capturedActivity.captured shouldNotContain "reason:"
    }

    "recordScrapeOutcome should include failure reason for non-success status" {
      val capturedActivity = slot<String>()
      val mockProxy = mockk<Proxy>(relaxed = true)
      every { mockProxy.logActivity(capture(capturedActivity)) } returns Unit

      val response = ScrapeRequestResponse(
        statusCode = HttpStatusCode.NotFound,
        updateMsg = "path_not_found",
        failureReason = "Agent not found for path",
        url = "http://localhost:$PROXY_HTTP_PORT/missing",
        fetchDuration = 50.milliseconds,
      )

      callRecordScrapeOutcome("missing", response, mockProxy)

      capturedActivity.captured shouldContain "/missing - path_not_found - 404 Not Found"
      capturedActivity.captured shouldContain "reason: [Agent not found for path]"
      capturedActivity.captured shouldContain "url: http://localhost:$PROXY_HTTP_PORT/missing"
    }

    "recordScrapeOutcome should include failure reason for ServiceUnavailable" {
      val capturedActivity = slot<String>()
      val mockProxy = mockk<Proxy>(relaxed = true)
      every { mockProxy.logActivity(capture(capturedActivity)) } returns Unit

      val response = ScrapeRequestResponse(
        statusCode = HttpStatusCode.ServiceUnavailable,
        updateMsg = "timed_out",
        failureReason = "",
        url = "",
        fetchDuration = 5000.milliseconds,
      )

      callRecordScrapeOutcome("slow-endpoint", response, mockProxy)

      capturedActivity.captured shouldContain "/slow-endpoint - timed_out - 503 Service Unavailable"
      capturedActivity.captured shouldContain "reason:"
    }

    // November #12: /debug's activity queue kept an agent's failure reason and URL whole, bounded only by gRPC's 4 MiB
    // message limit, 50 entries deep. Each is now cut, and escaped, so an entry stays one bounded line (November #16).
    "recordScrapeOutcome should keep a huge failure reason and URL cut, on one line" {
      val capturedActivity = slot<String>()
      val mockProxy = mockk<Proxy>(relaxed = true)
      every { mockProxy.logActivity(capture(capturedActivity)) } returns Unit
      val response =
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.BadGateway,
          updateMsg = "upstream_error",
          failureReason = "reason\r\nforged " + "r".repeat(1 shl 20),
          url = "http://target/" + "u".repeat(1 shl 20),
          fetchDuration = 5.milliseconds,
        )

      callRecordScrapeOutcome("metrics", response, mockProxy)

      val activity = capturedActivity.captured
      activity shouldContain "reason: [reason\\r\\nforged rrr"
      activity shouldContain "url: http://target/uuu"
      activity.length shouldBeLessThan 10_000
      activity.none { it == '\r' || it == '\n' }.shouldBeTrue()
    }

    // Defense in depth for the scrape port: a browser mustn't sniff a response into a runnable type, and a response
    // opened directly runs in a sandbox with no access to the proxy's origin.
    "scrape port responses should forbid content sniffing and sandbox the page" {
      val proxy = createSpyProxyForRoutes()
      val agentContext = AgentContext("test-remote")
      proxy.pathManager.addPath("test-metrics", "", agentContext)
      agentContext.invalidate()

      withScrapeRoutes(proxy) { port, client ->
        val response = client.get("http://localhost:$port/test-metrics")
        response.headers["X-Content-Type-Options"] shouldBe "nosniff"
        response.headers["Content-Security-Policy"] shouldBe "sandbox"
      }
    }

    // ==================== handleClientRequests Integration Tests ====================
    // These tests exercise the full request dispatch logic through embedded HTTP servers
    // with ProxyHttpRoutes.handleRequests() installed as the routing handler.

    "handleClientRequests should return ServiceUnavailable when proxy is not running" {
      val proxy = createSpyProxyForRoutes()
      every { proxy.isRunning } returns false

      withScrapeRoutes(proxy) { port, client ->
        client.get("http://localhost:$port/metrics").status shouldBe HttpStatusCode.ServiceUnavailable
      }
    }

    "handleClientRequests should return NotFound for favicon request" {
      withScrapeRoutes(createSpyProxyForRoutes()) { port, client ->
        client.get("http://localhost:$port/favicon.ico").status shouldBe HttpStatusCode.NotFound
      }
    }

    // A scrape that threw ended as a 500 that no outcome counted, so proxy_scrape_requests_total never showed it.
    "a scrape that throws should count as internal_error" {
      val proxy = createSpyProxyForRoutes()
      val counts = CountingProxyMetrics().also { it.installOn(proxy) }
      val pathManager = spyk(proxy.pathManager)
      // Only this path: the readiness probe that starts the server reaches the scrape route too.
      every { pathManager.registeredPath("orders_metrics") } throws IllegalStateException("broken path map")
      every { proxy.pathManager } returns pathManager

      withScrapeRoutes(proxy) { port, client ->
        client.get("http://localhost:$port/orders_metrics").status shouldBe HttpStatusCode.InternalServerError
      }

      counts.scrapeRequests.labelValues(ProxyHttpRoutes.INTERNAL_ERROR_LABEL).get() shouldBe 1.0
    }

    "handleClientRequests should return NotFound for unregistered path" {
      withScrapeRoutes(createSpyProxyForRoutes()) { port, client ->
        client.get("http://localhost:$port/unknown-metrics").status shouldBe HttpStatusCode.NotFound
      }
    }

    // A HEAD, as curl -I and some uptime monitors send, of a path that Prometheus scrapes well was a 404, as though no
    // agent had it. It asks no agent for the metrics, and no scrape is counted, recorded, or told to /debug.
    "a HEAD should tell a path an agent serves from one none does, without a scrape or a body" {
      val proxy =
        createSpyProxyForRoutes(
          "--sd_enabled",
          "--sd_path",
          "discovery",
          "--sd_target_prefix",
          "proxy.example.com:$PROXY_HTTP_PORT",
        )
      val counts = CountingProxyMetrics().also { it.installOn(proxy) }
      val served = AgentContext("test-remote")
      val gone = AgentContext("test-remote")
      proxy.pathManager.addPath("métriques", "", served)
      proxy.pathManager.addPath("gone-metrics", "", gone)
      gone.invalidate()

      withScrapeRoutes(proxy, configured = true) { port, client ->
        for (path in ["/m%C3%A9triques", "//m%C3%A9triques?debug=1", "/discovery"]) {
          withClue(path) {
            val answer = rawRequest(port, path, method = "HEAD")
            answer shouldStartWith "HTTP/1.1 405 Method Not Allowed\r\n"
            answer shouldContain "\r\nAllow: GET\r\n"
            answer shouldEndWith "\r\n\r\n"
          }
        }
        for (path in ["/gone-metrics", "/unknown", "/", "/a/b", "/favicon.ico"]) {
          withClue(path) {
            val answer = rawRequest(port, path, method = "HEAD")
            answer shouldStartWith "HTTP/1.1 404 Not Found\r\n"
            answer shouldNotContain "Allow:"
            answer shouldEndWith "\r\n\r\n"
          }
        }
        // Any other method is answered as it was
        for ((method, path, status) in [
          Triple("POST", "/m%C3%A9triques", "404 Not Found"),
          Triple("OPTIONS", "/unknown", "404 Not Found"),
          Triple("DELETE", "/discovery", "405 Method Not Allowed"),
        ]) {
          withClue("$method $path") { rawRequest(port, path, method) shouldStartWith "HTTP/1.1 $status\r\n" }
        }
        client.get("http://localhost:$port/discovery").status shouldBe HttpStatusCode.OK
      }

      served.scrapeRequestBacklogSize shouldBe 0
      // The probes that find the server ready are scrapes of a path no agent has, and the only ones
      verify(exactly = 0) { proxy.logActivity(match { "/__readiness__" !in it }) }
      counts.scrapeRequests.collect().dataPoints.map { it.labels.get("type") }.distinct() shouldBe
        [ProxyUtils.INVALID_PATH_LABEL]
    }

    // No route takes a path of several segments, one with a slash at its end, or /, so Ktor answered each with a 404
    // that nothing counted or showed: a metrics_path such as /my_app/metrics failed for good with no sign of it at the
    // proxy. A load balancer's /, which names no path, counts apart from a scrape of a path that isn't there.
    "a GET of a path no route takes should be counted and shown as one of an unknown path is" {
      val proxy =
        createSpyProxyForRoutes(
          "--sd_enabled",
          "--sd_path",
          "discovery",
          "--sd_target_prefix",
          "proxy.example.com:$PROXY_HTTP_PORT",
          "-Dproxy.internal.blitz.enabled=true",
          "-Dproxy.internal.blitz.path=blitz-test",
        )
      val counts = CountingProxyMetrics().also { it.installOn(proxy) }
      val served = AgentContext("test-remote")
      proxy.pathManager.addPath("my_app", "", served)

      fun counted(type: String) = counts.scrapeRequests.labelValues(type).get()

      withScrapeRoutes(proxy, configured = true) { port, _ ->
        for (path in [
          "/my_app/metrics",
          "/my_app/",
          "/my_app//",
          "/a/b?debug=1",
          "/nobody/",
          "/a%2Fb/c",
          "/discovery/",
          "/discovery/more",
          "/blitz-test/",
          "/favicon.ico/",
        ]) {
          withClue(path) {
            val before = counted(ProxyUtils.INVALID_PATH_LABEL)
            val answer = rawRequest(port, path)
            answer shouldStartWith "HTTP/1.1 404 Not Found\r\n"
            answer shouldEndWith "\r\n\r\n404 Not Found"
            counted(ProxyUtils.INVALID_PATH_LABEL) shouldBe before + 1.0
            verify(exactly = 1) { proxy.logActivity("Invalid path request ${path.substringBefore('?')}") }
          }
        }

        // What a client that takes the proxy for an HTTP proxy asks for: a whole URL, whose login isn't shown
        rawRequest(port, "http://user:s3cret@other.example/metrics") shouldStartWith "HTTP/1.1 404 Not Found\r\n"
        verify(exactly = 1) { proxy.logActivity("Invalid path request /http://***@other.example/metrics") }
        verify(exactly = 0) { proxy.logActivity(match { "s3cret" in it }) }

        val invalid = counted(ProxyUtils.INVALID_PATH_LABEL)
        for (path in ["/", "//", "/?debug=1"]) {
          withClue(path) { rawRequest(port, path) shouldEndWith "\r\n\r\n404 Not Found" }
        }
        counted(ProxyUtils.MISSING_PATH_LABEL) shouldBe 3.0

        // Not scrapes, or answered by a route: none counts as a path that isn't there
        for ((method, path, status) in [
          Triple("HEAD", "/", "404 Not Found"),
          Triple("HEAD", "/my_app/metrics", "404 Not Found"),
          Triple("POST", "/", "404 Not Found"),
          Triple("POST", "/my_app/metrics", "404 Not Found"),
          Triple("GET", "/my_app/%zz", "400 Bad Request"),
          Triple("GET", "/discovery", "200 OK"),
          Triple("GET", "/blitz-test", "200 OK"),
        ]) {
          withClue("$method $path") { rawRequest(port, path, method) shouldStartWith "HTTP/1.1 $status\r\n" }
        }
        counted(ProxyUtils.INVALID_PATH_LABEL) shouldBe invalid
        counted(ProxyUtils.MISSING_PATH_LABEL) shouldBe 3.0
      }

      served.scrapeRequestBacklogSize shouldBe 0
    }

    "handleClientRequests should return 42 for blitz request" {
      val proxy = createSpyProxyForRoutes(
        "-Dproxy.internal.blitz.enabled=true",
        "-Dproxy.internal.blitz.path=blitz-test",
      )

      withScrapeRoutes(proxy) { port, client ->
        val response = client.get("http://localhost:$port/blitz-test")
        response.status shouldBe HttpStatusCode.OK
        response.bodyAsText() shouldBe "42"
      }
    }

    "handleClientRequests should return NotFound for invalidated agent context" {
      val proxy = createSpyProxyForRoutes()
      val agentContext = AgentContext("test-remote")
      proxy.pathManager.addPath("test-metrics", "", agentContext)
      agentContext.invalidate()

      withScrapeRoutes(proxy) { port, client ->
        client.get("http://localhost:$port/test-metrics").status shouldBe HttpStatusCode.NotFound
      }
    }

    // Ktor cancels the call of a client that hangs up, as Prometheus does at a scrape timeout shorter than the proxy's
    // (the server's HttpRequestLifecycle, which configureKtorServer installs). The route then counts the scrape as
    // client_cancelled and records its latency and its outcome under that label, though no response is sent.
    "a scrape whose client hangs up before the agent answers should be counted and timed as client_cancelled" {
      val proxy = createSpyProxyForRoutes()
      val (metrics, _) = recordEverything(proxy)
      val agentContext = AgentContext("test-remote")
      proxy.pathManager.addPath("test-metrics", "", agentContext)
      val cancelled = metrics.scrapeRequestCount.labelValues(ProxyHttpRoutes.CLIENT_CANCELLED_LABEL)

      withScrapeRoutes(proxy, configured = true) { port, _ ->
        Socket(LOOPBACK_HOST, port).use { socket ->
          socket.sendGet("/test-metrics")
          // The agent never answers, so the scrape waits, queued, until the client hangs up.
          eventually(5.seconds) { agentContext.scrapeRequestBacklogSize shouldBe 1 }
        }
        eventually(5.seconds) { cancelled.get() shouldBe 1.0 }
      }

      // The route records the latency just after the count.
      eventually(5.seconds) {
        verify(exactly = 1) { metrics.observeLatency("test-metrics", ProxyHttpRoutes.CLIENT_CANCELLED_LABEL, any()) }
      }
      verify(exactly = 1) {
        proxy.recordScrape(match { it.path == "test-metrics" && it.outcome == ProxyHttpRoutes.CLIENT_CANCELLED_LABEL })
      }
    }

    // Ktor doesn't watch a request that says Connection: close, as nginx sent every one until 1.29.7, for its client
    // hanging up, so the scrape kept its place among those in flight for as long as the proxy waits for an agent, 90
    // seconds. It ends a second after the timeout the client sent instead, as one the agent never answered.
    "a scrape whose client's hanging up Ktor doesn't see should end a second after that client's timeout" {
      val proxy = createSpyProxyForRoutes()
      val (metrics, _) = recordEverything(proxy)
      val agentContext = AgentContext("test-remote")
      proxy.pathManager.addPath("test-metrics", "", agentContext)
      val timedOut = metrics.scrapeRequestCount.labelValues(ScrapeDispatch.PROXY_TIMEOUT_LABEL)

      withScrapeRoutes(proxy, configured = true) { port, _ ->
        Socket(LOOPBACK_HOST, port).use { socket ->
          socket.sendGet("/test-metrics", "Connection: close\r\n$SCRAPE_TIMEOUT_HEADER: 1\r\n")
          eventually(5.seconds) { proxy.scrapeRequestManager.scrapeMapSize shouldBe 1 }
        }
        eventually(10.seconds) { timedOut.get() shouldBe 1.0 }
      }

      proxy.scrapeRequestManager.scrapeMapSize shouldBe 0
      // Not before the client's timeout, with time for one Ktor does watch to hang up first
      agentContext.readScrapeRequest()!!.scrapeRequest.scrapeTimeoutMillis shouldBe 1_000L
      verify(exactly = 1) {
        metrics.observeLatency("test-metrics", ScrapeDispatch.PROXY_TIMEOUT_LABEL, match { it >= 2.0 })
      }
    }

    // The path's answer waits for each of its agents, so one that never answers has to be given up on while Prometheus
    // still waits, or its timeout costs the path every agent's metrics.
    "a consolidated path should answer with its other agents' metrics in time, though one never answers" {
      val proxy = createSpyProxyForRoutes()
      val counts = CountingProxyMetrics().also { it.installOn(proxy) }
      val (silent, answering) =
        List(2) { number ->
          val registration =
            registerAgentRequest {
              launchId = "launch-$number"
              consolidated = true
            }
          AgentContext("remote-$number").apply { assignProperties(registration) }
        }
      [silent, answering].forEach { proxy.pathManager.addPath("test-metrics", "", it) }
      val sent = answerScrapes(proxy, answering, 1)

      withScrapeRoutes(proxy) { port, client ->
        // Far less than the proxy's own limit; ScrapeDispatchTest has the wait itself
        withTimeout(10.seconds) {
          val response = client.get("http://localhost:$port/test-metrics") { header(SCRAPE_TIMEOUT_HEADER, 1) }
          response.status shouldBe HttpStatusCode.OK
          response.bodyAsText() shouldBe "metric_value 1.0"
        }
      }

      // Less than the client's second, as only a consolidated path's agents are told, so the answer can be in time
      sent.await().single().scrapeTimeoutMillis shouldBe 800L
      counts.scrapeRequests.labelValues("success").get() shouldBe 1.0
      counts.scrapeRequests.labelValues(ScrapeDispatch.PROXY_TIMEOUT_LABEL).get() shouldBe 1.0
    }

    // Ktor skips empty segments when it matches a route, so "//test-metrics" reaches the one-segment scrape route just
    // as "/test-metrics" does, and the path map found it. But the route dropped only the first slash, so the rest of
    // the scrape saw "/test-metrics": the agent, whose paths are keyed without a slash, was sent it and answered 404;
    // the per-path histograms, which keep series only for a registered key, recorded nothing; and /debug and the
    // dashboard showed the scrape under "//test-metrics". "///test-metrics" missed the path map altogether.
    "a scrape of //path should be sent, recorded, and labeled under the path's registered key" {
      val proxy = createSpyProxyForRoutes()
      val (metrics, bus) = recordEverything(proxy)
      val agentContext = AgentContext("test-remote")
      proxy.pathManager.addPath("test-metrics", "", agentContext)
      val spellings = ["//test-metrics", "///test-metrics"]
      val sent = answerScrapes(proxy, agentContext, spellings.size)

      withScrapeRoutes(proxy) { port, client ->
        spellings.forEach { spelling ->
          val response = client.get("http://localhost:$port$spelling?collect=a")
          withClue(spelling) {
            response.status shouldBe HttpStatusCode.OK
            response.bodyAsText() shouldBe "metric_value 1.0"
          }
        }
      }

      // The query is passed on as before, and the agent is told the scrape is Prometheus's, which it counts.
      val requests = sent.await()
      requests.map { it.path to it.encodedQueryParams } shouldBe spellings.map { "test-metrics" to "collect=a" }
      requests.map { it.dashboardScrape } shouldBe [false, false]
      verify(exactly = 2) { metrics.observeLatency("test-metrics", "success", any()) }
      verify(exactly = 2) { metrics.observeResponseBytes("test-metrics", ProxyMetrics.ENCODING_PLAIN, any()) }
      verify(exactly = 2) { proxy.logActivity(match { it.startsWith("/test-metrics - success - 200") }) }
      verify(exactly = 2) { bus.emit(ProxyEvent.ScrapeCompleted(agentContext.agentId, "test-metrics", true)) }
      // The dashboard's record of each, which its path history keys and shows by path.
      verify(exactly = 2) { proxy.recordScrape(match { it.path == "test-metrics" }) }
    }

    // December 16 review #3: a result counted against the in-flight result budgets only until its agent's part of the
    // scrape ended, so the bodies the route then merged and answered with were held outside them. They count until the
    // route has answered with them, and go back then. The probe reads what the budgets hold as the route responds,
    // which a route that gave the bodies back before it answered, or never charged them, shows as nothing.
    "the scrape route should hold a scrape's bodies against the budgets while it answers, and give them back after" {
      val proxy = createSpyProxyForRoutes()
      val agentContext = AgentContext("test-remote")
      proxy.pathManager.addPath("test-metrics", "", agentContext)
      val sent = answerScrapes(proxy, agentContext, 1)
      val budget = proxy.scrapeRequestManager.resultBytes
      val heldWhileAnswering = CopyOnWriteArrayList<Long>()

      // Only this path: the readiness probe that starts the server reaches the scrape route too.
      val onRespond = { call: ApplicationCall ->
        if (call.request.path() == "/test-metrics") heldWhileAnswering += budget.held
      }
      withScrapeRoutes(proxy, onRespond) { port, client ->
        val response = client.get("http://localhost:$port/test-metrics")
        response.status shouldBe HttpStatusCode.OK
        response.bodyAsText() shouldBe "metric_value 1.0"
      }

      sent.await()
      heldWhileAnswering shouldBe [RelayFootprint.text("metric_value 1.0")]
      budget.held shouldBe 0L
      proxy.scrapeRequestManager.scrapeMapSize shouldBe 0
    }

    // December 16 review #3, as Prometheus sees it: a body of one character repeated, a few KiB gzipped, unzipped past
    // the in-flight result budget outside it, and the path answered 200. It now fails the scrape as the budget refuses
    // it, and the route counts the outcome.
    "a scrape whose body unzips past the in-flight result budget should answer 503, proxy_result_bytes_limit" {
      val proxy = createSpyProxyForRoutes("-Dproxy.internal.maxInFlightResultMBytes=1")
      val counts = CountingProxyMetrics().also { it.installOn(proxy) }
      val agentContext = AgentContext("test-remote")
      proxy.pathManager.addPath("test-metrics", "", agentContext)
      val zipped = "a".repeat(2 shl 20).zip()
      val answered = answerScrapes(proxy, agentContext, 1, zipped)

      withScrapeRoutes(proxy) { port, client ->
        client.get("http://localhost:$port/test-metrics").status shouldBe HttpStatusCode.ServiceUnavailable
      }

      answered.await()
      zipped.size shouldBeLessThan (64 * 1024)
      counts.scrapeRequests.labelValues(ProxyFailure.RESULT_BYTES_LIMIT.label).get() shouldBe 1.0
      proxy.scrapeRequestManager.resultBytes.held shouldBe 0L
    }

    // Prometheus percent-encodes a path's every non-ASCII character, '%', and such characters as '!' and '*', which a
    // path may hold, and the route looked the path up as sent, so every Prometheus scrape of métriques, which it sends
    // as /m%C3%A9triques, was a 404. A path no key has is looked up again decoded once, and the scrape is then sent,
    // recorded, and labeled under the key it found.
    "a scrape of a path Prometheus percent-encodes should be sent, recorded, and labeled under its registered key" {
      val proxy = createSpyProxyForRoutes()
      val (metrics, bus) = recordEverything(proxy)
      val agentContext = AgentContext("test-remote")
      // Each path as an agent registers it, and as a client asks for it.
      val spellings =
        mapOf("métriques" to "/m%C3%A9triques", "a!b*c" to "/a%21b%2Ac", "app_metrics" to "/app%5Fmetrics")
      spellings.keys.forEach { proxy.pathManager.addPath(it, "", agentContext) }
      val sent = answerScrapes(proxy, agentContext, spellings.size)

      withScrapeRoutes(proxy) { port, client ->
        spellings.values.forEach { spelling ->
          val response = client.get("http://localhost:$port$spelling")
          withClue(spelling) {
            response.status shouldBe HttpStatusCode.OK
            response.bodyAsText() shouldBe "metric_value 1.0"
          }
        }
      }

      sent.await().map { it.path } shouldBe spellings.keys.toList()
      spellings.keys.forEach { key ->
        verify(exactly = 1) { metrics.observeLatency(key, "success", any()) }
        verify(exactly = 1) { proxy.logActivity(match { it.startsWith("/$key - success - 200") }) }
        verify(exactly = 1) { proxy.recordScrape(match { it.path == key }) }
        verify(exactly = 1) { bus.emit(ProxyEvent.ScrapeCompleted(agentContext.agentId, key, true)) }
      }
    }

    // Service discovery advertises each path as registered, so Prometheus encodes a path registered encoded again: the
    // route's one decoding gives back the key, which a client that sends the path as registered still reaches as is.
    "a path registered percent-encoded should be reached as sent, and as Prometheus encodes it again" {
      val proxy = createSpyProxyForRoutes()
      val agentContext = AgentContext("test-remote")
      proxy.pathManager.addPath("m%C3%A9triques", "", agentContext)
      val spellings = ["/m%C3%A9triques", "/m%25C3%25A9triques"]
      val sent = answerScrapes(proxy, agentContext, spellings.size)

      withScrapeRoutes(proxy) { port, client ->
        spellings.forEach { spelling ->
          withClue(spelling) { client.get("http://localhost:$port$spelling").status shouldBe HttpStatusCode.OK }
        }
      }

      sent.await().map { it.path } shouldBe ["m%C3%A9triques", "m%C3%A9triques"]
    }

    // Registration refuses a path with a '/', encoded or not, so a path decoded to one names no key: /%2Fmetrics
    // doesn't reach metrics, as the path map's lookup, which drops a leading slash, would have it. Ktor's routing
    // refuses a malformed escape itself, with a 400, before the route sees it.
    "a path that decodes to no key should get a 404, and a malformed escape Ktor's 400" {
      val proxy = createSpyProxyForRoutes()
      proxy.pathManager.addPath("metrics", "", AgentContext("test-remote"))

      withScrapeRoutes(proxy) { port, _ ->
        ["/%2Fmetrics", "/%2fmetrics", "/%2Emetrics"].forEach { target ->
          withClue(target) { rawRequest(port, target) shouldStartWith "HTTP/1.1 404" }
        }
        ["/metrics%zz", "/metrics%"].forEach { target ->
          withClue(target) { rawRequest(port, target) shouldStartWith "HTTP/1.1 400" }
        }
      }
    }

    // The scrape port takes requests from anyone, so a scrape's span begins a trace of its own, decided at the proxy's
    // sample rate, and never joins one a request's propagation headers name: a client that marked its trace sampled
    // could otherwise make the proxy keep every one, and put the proxy's spans in a trace of its choosing.
    "a scrape's span should begin a trace of its own, whatever trace headers the request carries" {
      val clientTraceId = "463ac35c9f6413ad48485a3953bb6124"
      val clientSpanId = "a2fb4a1d1a96d312"
      val traceHeaders =
        mapOf(
          "X-B3-TraceId" to clientTraceId,
          "X-B3-SpanId" to clientSpanId,
          "X-B3-Sampled" to "1",
          "X-B3-Flags" to "1",
          "b3" to "$clientTraceId-$clientSpanId-d",
          "traceparent" to "00-$clientTraceId-$clientSpanId-01",
        )

      // The spans one scrape sent with [traceHeaders] leaves, with the proxy sampling at [sampleRate].
      suspend fun spansOfScrape(sampleRate: Double): List<MutableSpan> {
        val spans = CopyOnWriteArrayList<MutableSpan>()
        collectingScrapeTracing(spans, sampleRate).use { tracing ->
          val proxy = createSpyProxyForRoutes()
          every { proxy.tracing } returns tracing
          val agentContext = AgentContext("test-remote")
          proxy.pathManager.addPath("test-metrics", "", agentContext)
          val sent = answerScrapes(proxy, agentContext, 1)
          withScrapeRoutes(proxy) { port, client ->
            client.get("http://localhost:$port/test-metrics") {
              traceHeaders.forEach { (name, value) -> header(name, value) }
            }.status shouldBe HttpStatusCode.OK
          }
          sent.await().single().traceContextMap.values.joinToString() shouldNotContain clientTraceId
        }
        return spans
      }

      val spans = spansOfScrape(sampleRate = 1.0)
      val scrape = spans.single { it.name() == ScrapeTracing.SCRAPE_SPAN }
      scrape.parentId().shouldBeNull()
      scrape.traceId() shouldNotBe clientTraceId
      scrape.debug() shouldBe false
      spans.single { it.name() == ScrapeTracing.FORWARD_SPAN }.parentId() shouldBe scrape.id()

      // Sampled by the proxy's rate alone.
      spansOfScrape(sampleRate = 0.0).shouldBeEmpty()
    }

    // The route's own answers compare the path as well, so they see it without its extra slashes too: "//blitz-test" is
    // the blitz path, which no agent can register, and "//favicon.ico" and an unregistered path are logged with one.
    "the route's own answers should see a //path without its extra slashes" {
      val proxy = createSpyProxyForRoutes(
        "-Dproxy.internal.blitz.enabled=true",
        "-Dproxy.internal.blitz.path=blitz-test",
      )

      withScrapeRoutes(proxy) { port, client ->
        client.get("http://localhost:$port//blitz-test").bodyAsText() shouldBe "42"
        client.get("http://localhost:$port//favicon.ico").status shouldBe HttpStatusCode.NotFound
        client.get("http://localhost:$port//unknown-metrics").status shouldBe HttpStatusCode.NotFound
      }

      verify(exactly = 1) { proxy.logActivity("Invalid path request /favicon.ico") }
      verify(exactly = 1) { proxy.logActivity("Invalid path request /unknown-metrics") }
    }

    // Since the route drops every leading slash (#416), a blitz path configured with one, compared as configured, was
    // answered at no spelling at all, and an agent could register it. ProxyOptions keeps it without its slashes, so the
    // route answers it however the request spells it, and registration reserves it.
    "a blitz path configured with a leading slash should be answered and reserved" {
      val proxy = createSpyProxyForRoutes(
        "-Dproxy.internal.blitz.enabled=true",
        "-Dproxy.internal.blitz.path=/blitz-test",
      )

      withScrapeRoutes(proxy) { port, client ->
        ["/blitz-test", "//blitz-test"].forEach { spelling ->
          withClue(spelling) {
            val response = client.get("http://localhost:$port$spelling")
            response.status shouldBe HttpStatusCode.OK
            response.bodyAsText() shouldBe "42"
          }
        }
      }

      ["blitz-test", "/blitz-test"].forEach { path ->
        withClue(path) {
          proxy.pathManager.addPath(path, "", AgentContext("test-remote"))?.reason.orEmpty() shouldContain "blitz path"
        }
      }
      proxy.pathManager.pathMapSize shouldBe 0
    }

    // The route logged the client's path and query whole and unescaped at DEBUG, before the path map had checked the
    // path. CIO passes control characters other than whitespace in a request target, so any client of the
    // unauthenticated scrape port could forge or flood log lines. Both are now cut and escaped, as every value a client
    // or agent supplies is.
    "the route should log a client's path and query cut and escaped" {
      val proxy = createSpyProxyForRoutes()
      val path = "x" + Char(0x1b) + "[2J" + "p".repeat(1000)
      val query = "q".repeat(1000) + "=1"

      val messages =
        captureLogs<ProxyHttpRoutes>(Level.DEBUG) {
          withScrapeRoutes(proxy) { port, _ -> rawRequest(port, "/$path?$query") }
        }.map { it.formattedMessage }
          .filter { "Servicing request" in it && "[2J" in it }

      val message = messages.single()
      message shouldStartWith "Servicing request for path: x\\u001b[2Jppp"
      message shouldContain " with query params qqq"
      message shouldNotContain "p".repeat(100)
      message shouldNotContain "q".repeat(100)
      message.none { it.isISOControl() }.shouldBeTrue()
    }

    // Prometheus's http_sd_config reads only an application/json body of target groups, each a path's target and
    // labels. The route is served at sdPath given as its default is, with no leading slash, and given with one.
    "the service discovery route should serve each path's target and labels as JSON at sdPath" {
      ["test-sd", "/test-sd"].forEach { sdPath ->
        val proxy =
          createSpyProxyForRoutes(
            "--sd_enabled",
            "--sd_path",
            sdPath,
            "--sd_target_prefix",
            "proxy.example.com:$PROXY_HTTP_PORT",
          )
        proxy.pathManager.addPath("app_metrics", """{"env":"prod"}""", AgentContext("test-remote"))

        withScrapeRoutes(proxy) { port, client ->
          withClue(sdPath) {
            val response = client.get("http://localhost:$port/test-sd")
            response.status shouldBe HttpStatusCode.OK
            response.contentType()?.withoutParameters() shouldBe ContentType.Application.Json

            val entry = Json.parseToJsonElement(response.bodyAsText()).jsonArray.single().jsonObject
            val targets = entry["targets"]!!.jsonArray.map { it.jsonPrimitive.content }
            targets shouldBe ["proxy.example.com:$PROXY_HTTP_PORT"]
            val labels = entry["labels"]!!.jsonObject
            labels["__metrics_path__"]!!.jsonPrimitive.content shouldBe "/app_metrics"
            labels["env"]!!.jsonPrimitive.content shouldBe "prod"
          }
        }
      }
    }

    "handleServiceDiscoveryEndpoint should not register when sdEnabled is false" {
      // SD is disabled by default, so /discovery is handled by get("/*") as an unknown path
      withScrapeRoutes(createSpyProxyForRoutes()) { port, client ->
        client.get("http://localhost:$port/discovery").status shouldBe HttpStatusCode.NotFound
      }
    }
  }

  companion object {
    // The identity a bookkeeping test's path was registered under
    private const val PATH_IDENTITY = "team-a"
  }
}

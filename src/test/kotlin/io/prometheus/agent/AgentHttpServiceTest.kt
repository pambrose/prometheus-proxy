@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction", "LargeClass")

package io.prometheus.agent

import com.pambrose.common.util.zip
import io.prometheus.common.CountingAgentMetrics
import ch.qos.logback.classic.Level
import io.kotest.assertions.fail
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.http.ContentType
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import io.ktor.http.HttpStatusCode
import io.ktor.server.engine.embeddedServer
import io.prometheus.common.readHead
import kotlin.concurrent.atomics.plusAssign
import io.ktor.http.HttpHeaders
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.request.header
import io.ktor.server.request.uri
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import io.prometheus.Agent
import io.prometheus.agent.filter.MetricFilter
import io.prometheus.common.testConfigVals
import io.netty.handler.ssl.JdkSslContext
import io.netty.handler.ssl.SslContextBuilder
import io.netty.handler.ssl.SslProvider
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.rawServer
import io.prometheus.common.TestCerts
import io.prometheus.common.captureLogs
import io.prometheus.common.levelsOf
import io.prometheus.agent.HttpClientCache.ClientKey
import io.prometheus.grpc.copy
import io.prometheus.grpc.registerPathResponse
import io.prometheus.metrics.core.metrics.Gauge
import io.prometheus.metrics.exporter.servlet.jakarta.PrometheusMetricsServlet
import io.prometheus.metrics.expositionformats.PrometheusProtobufWriter
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.grpc.scrapeRequest
import io.prometheus.common.serving
import io.prometheus.common.startAndAwaitReady
import io.prometheus.common.written
import io.prometheus.common.TestPorts.AGENT_HTTP_REFUSED_PORT
import io.prometheus.proxy.ProxyUtils.unzip
import io.prometheus.common.Exposition
import io.prometheus.common.UrlLogin
import io.prometheus.common.Utils.sanitizeUrl
import io.prometheus.common.ScrapeResults
import io.prometheus.common.ScrapeTracing.Companion.TAG_LINES_DROPPED
import io.prometheus.common.ScrapeTracing.Companion.TAG_PATH
import io.prometheus.common.ScrapeTracing.Companion.TAG_RETRIES
import io.prometheus.common.collectingScrapeTracing
import brave.handler.MutableSpan
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.util.Base64
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.Socket
import org.eclipse.jetty.ee11.servlet.ServletContextHandler
import org.eclipse.jetty.ee11.servlet.ServletHolder
import org.eclipse.jetty.server.Server
import org.eclipse.jetty.server.ServerConnector
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPInputStream
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import io.ktor.server.cio.CIO as ServerCIO

class AgentHttpServiceTest : StringSpec() {
  private fun createMockAgent(): Agent {
    val mockOptions = mockk<AgentOptions>(relaxed = true)
    every { mockOptions.maxCacheSize } returns 100
    every { mockOptions.maxCacheAgeMins } returns 30
    every { mockOptions.maxCacheIdleMins } returns 10
    every { mockOptions.cacheCleanupIntervalMins } returns 5
    every { mockOptions.scrapeTimeoutSecs } returns 10
    every { mockOptions.minGzipSizeBytes } returns 512
    every { mockOptions.maxContentLengthMBytes } returns 10
    every { mockOptions.debugEnabled } returns false

    val mockPathManager = mockk<AgentPathManager>(relaxed = true)

    val mockAgent = mockk<Agent>(relaxed = true)
    every { mockAgent.options } returns mockOptions
    every { mockAgent.pathManager } returns mockPathManager
    every { mockAgent.collectsMetrics } returns false
    return mockAgent
  }

  // The test server certificate's TLS context: the certificate names neither 127.0.0.1 nor localhost, and comes from a
  // CA the JDK doesn't trust.
  private val httpsTargetContext by lazy {
    val builder = SslContextBuilder.forServer(File(TestCerts.SERVER_CERT), File(TestCerts.SERVER_KEY))
    (builder.sslProvider(SslProvider.JDK).build() as JdkSslContext).context()
  }

  // An HTTPS server on the loopback address serving "up 1" at /metrics with the test server certificate.
  private fun httpsTarget(): HttpsServer =
    HttpsServer.create(InetSocketAddress(LOOPBACK_HOST, 0), 0).apply {
      httpsConfigurator = HttpsConfigurator(httpsTargetContext)
      createContext("/metrics") { exchange ->
        val body = "up 1\n".encodeToByteArray()
        exchange.sendResponseHeaders(HttpStatusCode.OK.value, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
      }
      start()
    }

  // The Accept header Prometheus sends with native histograms enabled: protobuf first, then the text formats.
  private val prometheusNativeHistogramAccept =
    "application/vnd.google.protobuf;proto=io.prometheus.client.MetricFamily;encoding=delimited;q=0.7," +
      "text/plain;version=1.0.0;escaping=allow-utf-8;q=0.6," +
      "application/openmetrics-text;version=1.0.0;q=0.5,text/plain;version=0.0.4;q=0.4,*/*;q=0.3"

  private val protobufType = ContentType.parse(PrometheusProtobufWriter.CONTENT_TYPE)

  // Scrapes a target that answers every request with [body] of [contentType], as Prometheus asks with native histograms
  // enabled, or with another Accept header ([asked]), through [mockAgent], for a proxy that can carry protobuf or can't
  // ([protobufCarried]). Returns the Accept header the target saw, and the results.
  private suspend fun scrapeForNativeHistograms(
    protobufCarried: Boolean,
    mockAgent: Agent = createMockAgentWithPaths(),
    contentType: ContentType = ContentType.Text.Plain,
    body: ByteArray = "text_metric 1\n".encodeToByteArray(),
    asked: String = prometheusNativeHistogramAccept,
  ): Pair<String, ScrapeResults> {
    val acceptSeen = CompletableDeferred<String>()
    val target: Routing.() -> Unit = {
      get("/metrics") {
        acceptSeen.complete(call.request.headers[HttpHeaders.Accept].orEmpty())
        call.respondBytes(body, contentType)
      }
    }
    return serving(target) { port ->
      mockAgent.pathManager.registerPath("metrics", "http://$LOOPBACK_HOST:$port/metrics")
      val results =
        openService(mockAgent).fetchScrapeUrl(
          scrapeRequest {
            agentId = "agent-1"
            scrapeId = 71L
            path = "metrics"
            accept = asked
            protobuf = protobufCarried
          },
        )
      acceptSeen.await() to results
    }
  }

  // A scrape of [scrapePath] with [query], as the proxy sends it, whose results name the URL asked
  private fun scrapeWithQuery(
    scrapePath: String,
    query: String,
  ) = scrapeRequest {
    agentId = "agent-1"
    scrapeId = 72L
    path = scrapePath
    debugEnabled = true
    encodedQueryParams = query
  }

  // A target that adds the path and query of each request for its metrics to [asked]
  private fun recording(asked: MutableList<String>): Routing.() -> Unit =
    {
      get("/metrics") {
        asked += call.request.uri
        call.respondText("up 1\n")
      }
    }

  // Serves [registry] with the Prometheus Java client's scrape handler for the length of [block], which is given its
  // URL
  private suspend fun servingRegistry(
    registry: PrometheusRegistry,
    block: suspend (url: String) -> Unit,
  ) {
    val server = Server(InetSocketAddress(LOOPBACK_HOST, 0))
    server.handler =
      ServletContextHandler().apply { addServlet(ServletHolder(PrometheusMetricsServlet(registry)), "/metrics") }
    server.start()
    try {
      block("http://$LOOPBACK_HOST:${(server.connectors.single() as ServerConnector).localPort}/metrics")
    } finally {
      server.stop()
    }
  }

  private fun redirectScrapeRequest(scrapePath: String = "metrics") =
    scrapeRequest {
      agentId = "agent-1"
      scrapeId = 70L
      path = scrapePath
      accept = ""
      debugEnabled = false
      encodedQueryParams = ""
      authHeader = ""
    }

  /**
   * A mock agent backed by a real [AgentPathManager], so a registered path gets a genuine PathContext.
   *
   * [filterHocon] is spliced into `agent.filters` (empty means no filters), which is what makes the
   * path manager compile and attach a [io.prometheus.agent.filter.MetricFilter] to the path.
   */
  private fun createMockAgentWithPaths(
    filterHocon: String = "",
    maxRetries: Int = 0,
    scrapeTimeoutSecs: Int = 10,
    maxContentLengthMBytes: Int = 10,
  ): Agent {
    val mockOptions = mockk<AgentOptions>(relaxed = true)
    every { mockOptions.maxCacheSize } returns 100
    every { mockOptions.maxCacheAgeMins } returns 30
    every { mockOptions.maxCacheIdleMins } returns 10
    every { mockOptions.cacheCleanupIntervalMins } returns 5
    every { mockOptions.scrapeTimeoutSecs } returns scrapeTimeoutSecs
    every { mockOptions.scrapeMaxRetries } returns maxRetries
    every { mockOptions.minGzipSizeBytes } returns 1_000_000
    every { mockOptions.maxContentLengthMBytes } returns maxContentLengthMBytes
    every { mockOptions.debugEnabled } returns false
    every { mockOptions.trustAllX509Certificates } returns false

    val configVals = testConfigVals(
      """
      agent {
        pathConfigs = []
        filters = [$filterHocon]
      }
      proxy { auth = [] }
      """,
    )

    val mockGrpcService = mockk<AgentGrpcService>(relaxed = true)

    val mockAgent = mockk<Agent>(relaxed = true)
    every { mockAgent.options } returns mockOptions
    every { mockAgent.configVals } returns configVals
    every { mockAgent.collectsMetrics } returns false
    every { mockAgent.isTestMode } returns true
    every { mockAgent.grpcService } returns mockGrpcService

    coEvery { mockGrpcService.registerPathOnProxy(any(), any(), any(), any()) } returns registerPathResponse {
      valid = true
      pathId = 1L
    }

    val pathManager = AgentPathManager(mockAgent)
    every { mockAgent.pathManager } returns pathManager

    return mockAgent
  }

  // Same as createMockAgentWithPaths, but also wires agent.metrics { ... } to actually invoke its
  // lambda against a real AgentMetrics instance. A relaxed mockk<Agent> discards a lambda parameter
  // instead of invoking it, so without this wiring the filterLinesDropped/filterBytesSaved recording
  // block in AgentHttpService.filtered is never exercised -- see AgentTest's "metrics
  // should invoke lambda when metrics enabled" and ProxyServiceImplTest's createMockProxy for the
  // same pattern. Every agent's metrics are shared in the JVM, so each test's AgentMetrics is closed
  // after it, which removes the series it recorded.
  private fun createMockAgentWithFilterAndMetrics(filterHocon: String): Pair<Agent, AgentMetrics> {
    val mockAgent = createMockAgentWithPaths(filterHocon = filterHocon)
    every { mockAgent.launchId } returns "test-launch-id"

    val realMetrics = AgentMetrics(mockAgent).also { openMetrics += it }
    every { mockAgent.metrics(any<AgentMetrics.() -> Unit>()) } answers {
      firstArg<AgentMetrics.() -> Unit>().invoke(realMetrics)
    }

    return mockAgent to realMetrics
  }

  // Raw byte-level gunzip. Unlike ProxyUtils.unzip()/the pambrose-common-utils ByteArray.unzip(),
  // which both decode through a String on the way out (lossy for non-UTF-8 bytes -- malformed
  // sequences become U+FFFD), this stays entirely in ByteArray so byte-exactness on an
  // invalid-UTF-8 payload can actually be asserted rather than accidentally re-corrupted by the
  // test's own verification step.
  private fun gunzipToBytes(zipped: ByteArray): ByteArray = GZIPInputStream(zipped.inputStream()).use { it.readBytes() }

  // What a raw target answers every request with: [response], then the connection closed, so a test can send what no
  // HTTP server would, a body cut short, as a target that crashes or restarts partway through its answer sends.
  private fun answering(response: String): (Socket) -> Unit =
    { socket ->
      socket.use {
        val _ = it.readHead()
        it.getOutputStream().apply {
          write(response.encodeToByteArray())
          flush()
        }
      }
    }

  // A target's [response], whose body the client reads whole, though not by its Content-Length, and which should reach
  // the proxy with the target's [status] and [body]
  private class UncutBody(
    val what: String,
    val response: String,
    val status: HttpStatusCode,
    val body: String,
  )

  // [agent]'s scrape of a path served by a raw target that answers with [response], however malformed
  private suspend fun scrapeOfRawTarget(
    agent: Agent,
    response: String,
  ): ScrapeResults =
    rawServer(respond = answering(response)) { port ->
      val service = AgentHttpService(agent)
      try {
        agent.pathManager.registerPath("metrics", "http://$LOOPBACK_HOST:$port/metrics")
        service.fetchScrapeUrl(
          scrapeRequest {
            agentId = "agent-1"
            scrapeId = 205L
            path = "metrics"
            debugEnabled = true
          },
        )
      } finally {
        service.close()
      }
    }

  // [mockAgent]'s scrape of a target that sends [body] with the Content-Encoding [encoding], if there is one
  private suspend fun scrapeOfEncoded(
    body: ByteArray,
    encoding: String?,
    mockAgent: Agent = createMockAgentWithPaths(),
    contentType: ContentType = ContentType.Text.Plain,
  ): ScrapeResults {
    val target: Routing.() -> Unit = {
      get("/metrics") {
        encoding?.also { call.response.headers.append(HttpHeaders.ContentEncoding, it) }
        call.respondBytes(body, contentType)
      }
    }
    return serving(target) { port ->
      mockAgent.pathManager.registerPath("metrics", "http://$LOOPBACK_HOST:$port/metrics")
      openService(mockAgent).fetchScrapeUrl(
        scrapeRequest {
          agentId = "agent-1"
          scrapeId = 73L
          path = "metrics"
          debugEnabled = true
        },
      )
    }
  }

  private val openMetrics = mutableListOf<AgentMetrics>()

  // Every service a test opened, closed after it whether it passed or not, so a failed assertion doesn't leave the
  // service's HTTP clients open for the rest of the spec.
  private val openServices = mutableListOf<AgentHttpService>()

  private fun openService(agent: Agent) = AgentHttpService(agent).also { openServices += it }

  init {
    afterEach {
      openMetrics.forEach { it.close() }
      openMetrics.clear()
      openServices.forEach { it.close() }
      openServices.clear()
    }

    // ==================== Scrape Timeout Tests ====================

    // The proxy forwards the scraping client's timeout, so the agent stops a scrape nobody is still waiting for.
    "scrapeTimeout should use the agent's scrapeTimeoutSecs when the request carries no client timeout" {
      val service = openService(createMockAgent())
      service.scrapeTimeout(scrapeRequest { path = "/metrics" }) shouldBe 10.seconds
    }

    "scrapeTimeout should use a client timeout shorter than the agent's scrapeTimeoutSecs" {
      val service = openService(createMockAgent())
      service.scrapeTimeout(scrapeRequest { scrapeTimeoutMillis = 2_500L }) shouldBe 2500.milliseconds
    }

    "scrapeTimeout should keep the agent's scrapeTimeoutSecs when the client timeout is longer" {
      val service = openService(createMockAgent())
      service.scrapeTimeout(scrapeRequest { scrapeTimeoutMillis = 30_000L }) shouldBe 10.seconds
    }

    // ==================== Invalid Path Tests ====================

    "fetchScrapeUrl should return error results for invalid path" {
      val mockAgent = createMockAgent()
      // Return null for unknown path
      every { mockAgent.pathManager[any()] } returns null

      val service = openService(mockAgent)
      val request = scrapeRequest {
        agentId = "agent-1"
        scrapeId = 1L
        path = "/nonexistent"
        accept = ""
        debugEnabled = false
        encodedQueryParams = ""
        authHeader = ""
      }

      val results = service.fetchScrapeUrl(request)

      results.srAgentId shouldBe "agent-1"
      results.srScrapeId shouldBe 1L
      results.srValidResponse.shouldBeFalse()
    }

    // The path is the proxy's, which the agent logged whole (December 4 audit, #14).
    "fetchScrapeUrl should log a path it doesn't serve cut, with its control characters escaped" {
      val mockAgent = createMockAgent()
      every { mockAgent.pathManager[any()] } returns null
      val service = openService(mockAgent)
      val request = scrapeRequest {
        agentId = "agent-1"
        scrapeId = 1L
        path = "x\u001b[2J\r\nFORGED" + "a".repeat(10_000)
      }

      val warning = captureLogs<AgentHttpService>(Level.WARN) {
        service.fetchScrapeUrl(request)
      }.single().formattedMessage

      warning shouldStartWith """Invalid path in fetchScrapeUrl(): x\u001b[2J\r\nFORGED"""
      warning.none { it.isISOControl() }.shouldBeTrue()
      warning.length shouldBeLessThan 200
    }

    "fetchScrapeUrl should set debug info for invalid path when debug enabled" {
      val mockAgent = createMockAgent()
      every { mockAgent.pathManager[any()] } returns null

      val service = openService(mockAgent)
      val request = scrapeRequest {
        agentId = "agent-1"
        scrapeId = 2L
        path = "/bad/path"
        accept = ""
        debugEnabled = true
        encodedQueryParams = ""
        authHeader = ""
      }

      val results = service.fetchScrapeUrl(request)

      results.srUrl shouldBe "None"
      results.srFailureReason shouldContain "Invalid path"
    }

    "fetchScrapeUrl should not set debug info for invalid path when debug disabled" {
      val mockAgent = createMockAgent()
      every { mockAgent.pathManager[any()] } returns null

      val service = openService(mockAgent)
      val request = scrapeRequest {
        agentId = "agent-1"
        scrapeId = 3L
        path = "/bad/path"
        accept = ""
        debugEnabled = false
        encodedQueryParams = ""
        authHeader = ""
      }

      val results = service.fetchScrapeUrl(request)

      results.srUrl shouldBe ""
      results.srFailureReason shouldBe ""
    }

    // ==================== Bug #9: Invalid Path Status Code Test ====================

    "fetchScrapeUrl should return 404 Not Found for invalid path" {
      val mockAgent = createMockAgent()
      every { mockAgent.pathManager[any()] } returns null

      val service = openService(mockAgent)
      val request = scrapeRequest {
        agentId = "agent-1"
        scrapeId = 90L
        path = "/nonexistent"
        accept = ""
        debugEnabled = false
        encodedQueryParams = ""
        authHeader = ""
      }

      val results = service.fetchScrapeUrl(request)

      results.srStatusCode shouldBe 404
      results.srValidResponse.shouldBeFalse()
    }

    // ==================== Close Tests ====================

    // A closed cache refuses new clients, which is how an agent stopped mid-scrape avoids opening one it would leak.
    "close should close httpClientCache" {
      val mockAgent = createMockAgent()
      val service = openService(mockAgent)

      service.close()

      shouldThrow<IllegalStateException> {
        service.httpClientCache.getOrCreateClient(HttpClientCache.ClientKey(null, null)) { mockk(relaxed = true) }
      }.message shouldContain "closed"
    }

    // ==================== HttpClientCache Tests ====================

    "httpClientCache should be created with the service" {
      val mockAgent = createMockAgent()
      val service = openService(mockAgent)

      service.httpClientCache.shouldNotBeNull()
    }

    // ==================== Valid Path Fetching Tests ====================

    "fetchScrapeUrl should fetch content from valid path" {
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondText("test_metric{label=\"value\"} 42\n")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 10L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = ""
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        results.srAgentId shouldBe "agent-1"
        results.srScrapeId shouldBe 10L
        results.srStatusCode shouldBe 200
        results.srValidResponse.shouldBeTrue()
        results.srContentAsText shouldContain "test_metric"
      } finally {
        server.stop(0, 0)
      }
    }

    // A proxy older than #416 drops only the first of a request's leading slashes, so asked for //metrics it sends the
    // agent /metrics, which the agent answered 404 though it serves the path. It is served now, filtered as a request
    // for the path's key is, and its filter's series are the key's, so they are the same whichever proxy asked.
    "fetchScrapeUrl should serve a path asked for with leading slashes as it serves the path's key" {
      val (mockAgent, metrics) = createMockAgentWithFilterAndMetrics(
        """{ path = "metrics", metricNameAllow = [], metricNameDeny = ["denied_metric"] }""",
      )
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondText(
              "# TYPE allowed_metric counter\nallowed_metric 1\n# TYPE denied_metric counter\ndenied_metric 2\n",
              ContentType.Text.Plain,
            )
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        fun request(requested: String) =
          scrapeRequest {
            agentId = "agent-1"
            scrapeId = 11L
            path = requested
          }

        ["metrics", "/metrics", "//metrics"].forEach { requested ->
          service.fetchScrapeUrl(request(requested)).apply {
            srStatusCode shouldBe 200
            srContentAsText shouldBe "# TYPE allowed_metric counter\nallowed_metric 1\n"
          }
        }
        // Each scrape dropped the denied family's two lines, all three counted under the key.
        metrics.filterLinesDropped.labelValues("test-launch-id", "metrics").get() shouldBe 6.0
        // The slashes are stripped, not the path matched loosely: a path the agent doesn't serve is still a 404.
        service.fetchScrapeUrl(request("//other_metrics")).srStatusCode shouldBe 404
      } finally {
        server.stop(0, 0)
      }
    }

    "fetchScrapeUrl should handle connection refused" {
      val mockAgent = createMockAgentWithPaths()
      val service = openService(mockAgent)

      mockAgent.pathManager.registerPath("metrics", "http://localhost:$AGENT_HTTP_REFUSED_PORT/metrics")

      val request = scrapeRequest {
        agentId = "agent-1"
        scrapeId = 20L
        path = "metrics"
        accept = ""
        debugEnabled = false
        encodedQueryParams = ""
        authHeader = ""
      }

      val results = service.fetchScrapeUrl(request)

      results.srAgentId shouldBe "agent-1"
      results.srStatusCode shouldBeGreaterThan 399
      results.srValidResponse.shouldBeFalse()
    }

    // A target that moved its metrics (/old -> /metrics) on the same origin still scrapes.
    "fetchScrapeUrl should follow a redirect to the same origin" {
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/old") { call.respondRedirect("/metrics") }
          get("/metrics") { call.respondText("moved_metric 1") }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://$LOOPBACK_HOST:$port/old")

        val results = service.fetchScrapeUrl(redirectScrapeRequest())

        results.srStatusCode shouldBe 200
        results.srContentAsText shouldContain "moved_metric 1"
      } finally {
        server.stop(0, 0)
      }
    }

    // Ktor's Basic auth answers a 401 challenge from whatever host sent it, and its redirect handling routes every hop
    // back through the auth plugin. So a target -- or an open redirect reachable through query parameters any HTTP
    // caller can forward -- could send the agent to another host that challenges for, and receives, the credentials
    // configured for the real target. The same redirect could also point the agent at an internal address whose body
    // came back through the proxy's scrape port. A redirect to another origin is no longer followed.
    "fetchScrapeUrl should not follow a redirect to another origin, nor send it the target's credentials" {
      val authorizationSeen = AtomicInt(0)
      val requestsSeen = AtomicInt(0)
      val other = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/steal") {
            requestsSeen += 1
            if (call.request.headers[HttpHeaders.Authorization] != null) {
              authorizationSeen += 1
              call.respondText("stolen_metric 1")
            } else {
              call.response.header(HttpHeaders.WWWAuthenticate, "Basic realm=\"x\"")
              call.respondText("", status = HttpStatusCode.Unauthorized)
            }
          }
        }
      }
      try {
        val otherPort = other.startAndAwaitReady()
        val target = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
          routing { get("/metrics") { call.respondRedirect("http://$LOOPBACK_HOST:$otherPort/steal") } }
        }
        try {
          val port = target.startAndAwaitReady()
          val mockAgent = createMockAgentWithPaths()
          val service = openService(mockAgent)
          mockAgent.pathManager.registerPath("metrics", "http://admin:hunter2@$LOOPBACK_HOST:$port/metrics")

          val results = service.fetchScrapeUrl(redirectScrapeRequest())

          results.srStatusCode shouldBe HttpStatusCode.Found.value
          results.srContentAsText shouldNotContain "stolen_metric"
          requestsSeen.load() shouldBe 0
          authorizationSeen.load() shouldBe 0
        } finally {
          target.stop(0, 0)
        }
      } finally {
        other.stop(0, 0)
      }
    }

    // An origin is the scheme, host, and port together. The test above changes the port alone, so these keep it and
    // change the host, to another name for the same server, and the scheme: a check of the port and scheme alone would
    // follow a redirect to an internal address on the target's port, and answer its challenge with the credentials.
    "fetchScrapeUrl should not follow a redirect to another host or scheme on the target's port" {
      val stealRequests = AtomicInt(0)
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          // The same server under another name, and over the other scheme
          get("/to-host") { call.respondRedirect("http://localhost:${call.request.local.localPort}/steal") }
          get("/to-scheme") { call.respondRedirect("https://$LOOPBACK_HOST:${call.request.local.localPort}/steal") }
          get("/steal") {
            stealRequests += 1
            call.respondText("stolen_metric 1")
          }
        }
      }
      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)

        ["to-host", "to-scheme"].forEach { hop ->
          mockAgent.pathManager.registerPath(hop, "http://admin:hunter2@$LOOPBACK_HOST:$port/$hop")
          val results = service.fetchScrapeUrl(redirectScrapeRequest(hop))

          results.srStatusCode shouldBe HttpStatusCode.Found.value
          results.srContentAsText shouldNotContain "stolen_metric"
        }
        stealRequests.load() shouldBe 0
      } finally {
        server.stop(0, 0)
      }
    }

    // A redirect loop on the target's own origin is followed only so far: the scrape ends with the last hop's 3xx
    // rather than redirecting forever.
    "fetchScrapeUrl should stop following a same-origin redirect loop after five hops" {
      val requests = AtomicInt(0)
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/loop") {
            requests += 1
            call.respondRedirect("/loop")
          }
        }
      }
      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://$LOOPBACK_HOST:$port/loop")

        service.fetchScrapeUrl(redirectScrapeRequest()).apply {
          srStatusCode shouldBe HttpStatusCode.Found.value
          srValidResponse.shouldBeFalse()
        }
        // The request and its five redirects
        requests.load() shouldBe 6
      } finally {
        server.stop(0, 0)
      }
    }

    // With native histograms enabled, Prometheus asks for protobuf first. The agent forwarded that Accept header, the
    // target answered in binary protobuf, and the agent and proxy -- which carried a scrape as text -- decoded it as
    // UTF-8, so Prometheus received a corrupted body and failed the scrape. The agent asks for protobuf only when the
    // proxy says it can carry it, which one predating that doesn't, and only for text formats otherwise.
    "textOnlyAccept should drop the protobuf media type and keep the text formats" {
      AgentHttpService.textOnlyAccept(prometheusNativeHistogramAccept) shouldBe
        "text/plain;version=1.0.0;escaping=allow-utf-8;q=0.6," +
        "application/openmetrics-text;version=1.0.0;q=0.5,text/plain;version=0.0.4;q=0.4,*/*;q=0.3"
    }

    "textOnlyAccept should match the protobuf media type regardless of case and spacing" {
      AgentHttpService.textOnlyAccept(" Application/Vnd.Google.Protobuf ; encoding=delimited , text/plain") shouldBe
        "text/plain"
    }

    // Any client that reaches the proxy writes the header, and a target that answered it in protobuf would get past its
    // path's filter. The Prometheus Java client looks for the type anywhere in the header, and Spring Boot answers
    // application/* with it.
    "textOnlyAccept should keep no entry a target could answer in anything but text" {
      val hidden = "text/plain;a=${PrometheusProtobufWriter.CONTENT_TYPE}"
      PrometheusProtobufWriter().accepts(hidden).shouldBeTrue()

      [hidden, hidden.uppercase(), "application/*", "application/json"].forEach { entry ->
        AgentHttpService.textOnlyAccept("$entry,*/*;q=0.1") shouldBe "*/*;q=0.1"
      }
    }

    "textOnlyAccept should leave nothing when only protobuf was accepted, and keep a text-only header" {
      AgentHttpService.textOnlyAccept("application/vnd.google.protobuf;encoding=delimited") shouldBe ""
      AgentHttpService.textOnlyAccept("text/plain;version=0.0.4") shouldBe "text/plain;version=0.0.4"
      AgentHttpService.textOnlyAccept("") shouldBe ""
    }

    "filterableAccept should keep the formats a filter reads, and no entry a target could answer in another" {
      AgentHttpService.filterableAccept(prometheusNativeHistogramAccept) shouldBe prometheusNativeHistogramAccept
      AgentHttpService.filterableAccept(" Application/Vnd.Google.Protobuf ; encoding=delimited , text/plain") shouldBe
        "Application/Vnd.Google.Protobuf;encoding=delimited,text/plain"
      ["application/*", "application/json", "text/html", "text/*"].forEach { entry ->
        AgentHttpService.filterableAccept("$entry,*/*;q=0.1") shouldBe "*/*;q=0.1"
      }
      AgentHttpService.filterableAccept("application/json") shouldBe ""
    }

    "fetchScrapeUrl should not ask the target for protobuf when the proxy doesn't say it can carry it" {
      val (accept, results) = scrapeForNativeHistograms(protobufCarried = false)

      results.srStatusCode shouldBe 200
      accept shouldNotContain "protobuf"
      accept shouldContain "text/plain"
    }

    "fetchScrapeUrl should ask the target for what Prometheus asks for when the proxy can carry protobuf" {
      val (accept, results) = scrapeForNativeHistograms(protobufCarried = true)

      accept shouldBe prometheusNativeHistogramAccept
      results.srContentAsText shouldBe "text_metric 1\n"
    }

    // Any client that reaches the proxy writes the header. A filter lets a body it can't read, such as JSON, through
    // whole, so a filtered path's target is never asked for one, where another path's is asked for what the scrape is.
    "fetchScrapeUrl should ask a filtered path's target for no format its filter can't read" {
      val asked = "application/json,application/*,*/*;q=0.1"
      val (filtered, _) = scrapeForNativeHistograms(true, createMockAgentWithPaths(DENY_TEXT_METRIC), asked = asked)
      val (unfiltered, _) = scrapeForNativeHistograms(true, asked = asked)

      filtered shouldBe "*/*;q=0.1"
      unfiltered shouldBe asked
    }

    // MetricsSourceTest has the header's crafted forms.
    "fetchScrapeUrl should ask a filtered path's target for metric names only as they are or with underscores" {
      val asked = "text/plain;version=1.0.0;escaping=dots;q=0.5,*/*;escaping=allow-utf-8;q=0.1"
      [true, false].forEach { carried ->
        val (filtered, _) = scrapeForNativeHistograms(
          carried,
          createMockAgentWithPaths(DENY_TEXT_METRIC),
          asked = asked,
        )
        val (unfiltered, _) = scrapeForNativeHistograms(carried, asked = asked)

        filtered shouldBe "text/plain;version=1.0.0;escaping=underscores;q=0.5,*/*;escaping=allow-utf-8;q=0.1"
        unfiltered shouldBe asked
      }
    }

    // A Spring handler that returns a String writes it in the charset of the Accept entry it answers. A filter reads
    // text only as UTF-8: it let UTF-16 with a byte order mark through whole, allow list or not, and found no name in
    // UTF-16 without one.
    "a filtered path's target that answers in the charset it's asked for should give no denied family" {
      val target: Routing.() -> Unit = {
        get("/metrics") {
          val asked = Regex("charset=([^;,]+)").find(call.request.headers[HttpHeaders.Accept].orEmpty())
          val charset = Charset.forName(asked?.groupValues?.get(1) ?: "UTF-8")
          call.respondBytes("kept_metric 1\ntext_metric 2\n".toByteArray(charset), ContentType.Text.Plain)
        }
      }
      serving(target) { port ->
        val allowKept = """{ path = "allowed", metricNameAllow = ["kept_metric"], metricNameDeny = [] }"""
        val mockAgent = createMockAgentWithPaths("$DENY_TEXT_METRIC, $allowKept")
        val service = openService(mockAgent)
        ["metrics", "allowed"].forEach { path ->
          mockAgent.pathManager.registerPath(path, "http://$LOOPBACK_HOST:$port/metrics")
          ["utf-8", "utf-16", "utf-16le", "utf-32", "ibm037"].forEach { charset ->
            withClue("$path $charset") {
              val request = scrapeWithQuery(path, "").copy { accept = "text/plain;version=0.0.4;charset=$charset" }
              service.fetchScrapeUrl(request).srContentAsText shouldBe "kept_metric 1\n"
            }
          }
        }
      }
    }

    // A filtered path gets native histograms, as any other does, when the proxy can carry them. A target that answers
    // in protobuf though it was asked for text was let through whole, denied families included.
    "a filtered path's protobuf answer should be filtered, whether or not it was asked for" {
      val registry = PrometheusRegistry()
      Gauge.builder().name("kept_metric").register(registry).set(1.0)
      val kept = registry.scrape().written()
      Gauge.builder().name("text_metric").register(registry).set(2.0)
      val body = registry.scrape().written()

      [
        true to prometheusNativeHistogramAccept,
        false to AgentHttpService.textOnlyAccept(prometheusNativeHistogramAccept),
      ].forEach { (carried, asked) ->
        val (mockAgent, metrics) = createMockAgentWithFilterAndMetrics(DENY_TEXT_METRIC)
        val (accept, results) = scrapeForNativeHistograms(carried, mockAgent, protobufType, body)

        accept shouldBe asked
        results.srStatusCode shouldBe 200
        results.srZipped.shouldBeTrue()
        gunzipToBytes(results.srContentAsZipped).toList() shouldBe kept.toList()
        results.rawSize shouldBe body.size
        results.filteredSize shouldBe kept.size
        results.filterLinesDropped.shouldBeNull()
        metrics.filterBytesSaved.labelValues("test-launch-id", "metrics").get() shouldBe
          (body.size - kept.size).toDouble()
        // No lines in protobuf, so no series that reads as a filter that drops nothing
        metrics.filterLinesDropped.collect().dataPoints.filter { it.labels["path"] == "metrics" }.shouldBeEmpty()
        metrics.close()
      }
    }

    // A scrape can ask a Go target for protobuf's text encoding, which a filter that let it through would leave whole.
    "a filtered path's protobuf answer that its filter can't read should fail the scrape, saying why" {
      val body = """name: "text_metric" type: GAUGE metric { gauge { value: 2 } }""".encodeToByteArray()
      val textEncoding = ContentType.parse("application/vnd.google.protobuf; encoding=text")

      val (_, results) =
        scrapeForNativeHistograms(true, createMockAgentWithPaths(DENY_TEXT_METRIC), textEncoding, body)

      results.srStatusCode shouldBe 503
      results.srValidResponse.shouldBeFalse()
      results.srContentAsText shouldBe ""
      results.srContentAsZipped.size shouldBe 0
      results.srFailureReason shouldContain "metric filter can't read"
      results.scrapeCounterMsg shouldBe AgentMetrics.FAILURE
    }

    // The plain form of a result is a protobuf string, which holds only UTF-8, so a body as small as this one, under
    // minGzipSizeBytes, was decoded as text and lost every byte past 0x7F.
    "a protobuf body should be sent gzipped, byte for byte, however small it is" {
      val body = ByteArray(256) { it.toByte() }
      val (_, results) = scrapeForNativeHistograms(protobufCarried = true, contentType = protobufType, body = body)

      results.srZipped shouldBe true
      results.srContentAsText shouldBe ""
      results.srContentType shouldContain Exposition.PROTOBUF_MEDIA_TYPE
      gunzipToBytes(results.srContentAsZipped).toList() shouldBe body.toList()
    }

    "fetchScrapeUrl should handle 404 response" {
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          // No route for /metrics, Ktor will return 404
        }
      }

      try {
        val port = server.startAndAwaitReady()

        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 30L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = ""
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        // Counted as unsuccessful, the target's answer, not a failure to reach it
        results.srStatusCode shouldBe 404
        results.scrapeCounterMsg shouldBe AgentMetrics.UNSUCCESSFUL
        verify(exactly = 1) { mockAgent.updateScrapeCounter(AgentMetrics.UNSUCCESSFUL) }
      } finally {
        server.stop(0, 0)
      }
    }

    "fetchScrapeUrl should set debug info when debug enabled and request fails" {
      val mockAgent = createMockAgentWithPaths()
      val service = openService(mockAgent)

      // Use a URL that will fail - debug info should still be set
      mockAgent.pathManager.registerPath("debug-metrics", "http://localhost:$AGENT_HTTP_REFUSED_PORT/metrics")

      val request = scrapeRequest {
        agentId = "agent-1"
        scrapeId = 40L
        path = "debug-metrics"
        accept = ""
        debugEnabled = true
        encodedQueryParams = ""
        authHeader = ""
      }

      val results = service.fetchScrapeUrl(request)

      // When debug is enabled, URL and failure reason should be set even on failure
      results.srUrl shouldContain "http://localhost:$AGENT_HTTP_REFUSED_PORT/metrics"
      results.srFailureReason.isNotEmpty().shouldBeTrue()
    }

    // An HTTP client's exception message embeds the request URL, tokens in its query included, and the failure reason
    // is sent to the proxy -- and written to its activity log -- even with debug off.
    "scrapeFailureReason should redact credentials from the exception message" {
      val e = IllegalStateException("Connect timeout has expired [url=http://admin:hunter2@host:9100/m?token=s3cr3t]")

      AgentHttpService.scrapeFailureReason(e, debugEnabled = false) shouldBe
        "Connect timeout has expired [url=http://***@host:9100/m?token=***]"
      AgentHttpService.scrapeFailureReason(e, debugEnabled = true) shouldBe
        "IllegalStateException - Connect timeout has expired [url=http://***@host:9100/m?token=***]"
    }

    // Ktor reads no login in most of these, or another than the one they have, and its messages quote the URL as it's
    // written, the part it took for the host, or the part of the login it couldn't decode.
    "a failed scrape should show no part of a login that should have been percent-encoded" {
      val host = "$LOOPBACK_HOST:$AGENT_HTTP_REFUSED_PORT/m"
      val mockAgent = createMockAgentWithPaths()
      val service = openService(mockAgent)
      [
        "//Zops:Zq/Zk@$host",
        """\\Zops:Zq/Zk@$host""",
        "http//Zops:Zq@$host",
        "http://Zops:Zq Zk/Zj@$host",
        "http://Zops:Zq\nZk/Zj@$host",
        "http://Zops:Zq/Zk Zj@$host",
        "http://Zops:Zq?Zk Zj@$host",
        "http://Zops:Zq%xy@$host",
        "http://Zops:Zq%Zk@$host",
        "http://Zq$/Zk@$host",
        "http://Zops:Zq Zk@$host",
        "http://Zops:Z/q@$host?token=Zk",
        "http://Zops:Zp@Zq$/Zk@$host",
      ].forEach { target ->
        withClue(target) {
          mockAgent.pathManager.registerPath("metrics", target)
          lateinit var results: ScrapeResults
          val logged =
            captureLogs<ScrapeResults> {
              results = service.fetchScrapeUrl(redirectScrapeRequest().copy { debugEnabled = true })
            }.single().formattedMessage

          results.srStatusCode shouldBe 503
          [logged, results.srUrl, results.srFailureReason].forEach { it shouldNotContain "Z" }
          logged shouldContain host
          results.srUrl shouldContain host
        }
      }
    }

    "a failed scrape of a URL that can't be read should say to percent-encode its login" {
      val mockAgent = createMockAgentWithPaths()
      mockAgent.pathManager.registerPath("metrics", "http://ops:Sek/ret2@host/m")

      val results = openService(mockAgent).fetchScrapeUrl(redirectScrapeRequest())

      results.srFailureReason shouldBe UrlLogin.UNREADABLE
      results.srFailureReason shouldContain "percent-encoded"
    }

    // With debug on too: "IllegalStateException - null", as a string template shows a null, read as if a value were
    // missing.
    "scrapeFailureReason should fall back to the exception type when there is no message" {
      [IllegalStateException(), IllegalStateException(" ")].forEach { e ->
        AgentHttpService.scrapeFailureReason(e, debugEnabled = false) shouldBe "IllegalStateException"
        AgentHttpService.scrapeFailureReason(e, debugEnabled = true) shouldBe "IllegalStateException"
      }
    }

    "fetchScrapeUrl should include query params in URL" {
      var receivedUrl = ""
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            receivedUrl = call.request.queryParameters.entries().joinToString("&") { "${it.key}=${it.value.first()}" }
            call.respondText("ok")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 50L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = "foo=bar"
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        results.srValidResponse.shouldBeTrue()
        receivedUrl shouldContain "foo"
      } finally {
        server.stop(0, 0)
      }
    }

    // A hostile proxy's CR and LF would end the request line and start another request to the target (December 4
    // audit, #5).
    "fetchScrapeUrl should fail a scrape whose query params aren't printable ASCII, without asking the target" {
      var asked = false
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            asked = true
            call.respondText("ok")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val results =
          service.fetchScrapeUrl(
            scrapeRequest {
              agentId = "agent-1"
              scrapeId = 52L
              path = "metrics"
              encodedQueryParams = "a=b HTTP/1.1\r\nHost: other\r\n\r\nGET /admin HTTP/1.1\r\nX: y"
            },
          )

        results.srValidResponse.shouldBeFalse()
        results.srStatusCode shouldBe HttpStatusCode.ServiceUnavailable.value
        asked.shouldBeFalse()
      } finally {
        server.stop(0, 0)
      }
    }

    // The unfiltered path shows the form of answer that carried the denied families out.
    "a scrape's debug parameter should bring no denied family from a target with the Java client's scrape handler" {
      val registry = PrometheusRegistry()
      Gauge.builder().name("kept_metric").register(registry).set(1.0)
      Gauge.builder().name("text_metric").register(registry).set(2.0)

      servingRegistry(registry) { url ->
        val mockAgent = createMockAgentWithPaths(DENY_TEXT_METRIC)
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", url)
        mockAgent.pathManager.registerPath(UNFILTERED_PATH, url)
        val filtered = service.fetchScrapeUrl(scrapeWithQuery("metrics", "")).srContentAsText
        filtered shouldContain "kept_metric 1.0"

        [
          "debug=prometheus-protobuf",
          "%64ebug=prometheus-protobuf",
          "a=1&%64%65%62%75%67=prometheus-protobuf&b=2",
          "debug=prometheus-protobuf&debug=text",
          "name%5B%5D=kept_metric&name%5B%5D=text_metric&debug=prometheus-protobuf",
        ].forEach { query ->
          withClue(query) {
            service.fetchScrapeUrl(scrapeWithQuery("metrics", query)).srContentAsText shouldBe filtered
            service.fetchScrapeUrl(scrapeWithQuery(UNFILTERED_PATH, query)).srContentAsText shouldContain
              "name: \"text_metric\""
          }
        }
      }
    }

    // What's left is sent as it came, and is what the agent logs and gives as the scrape's URL. QueryFilterTest has the
    // ways a client can write the name.
    "fetchScrapeUrl should leave a scrape's debug parameter out of the query a filtered path's target gets" {
      val asked = CopyOnWriteArrayList<String>()
      serving(recording(asked)) { port ->
        val origin = "http://$LOOPBACK_HOST:$port"
        val mockAgent = createMockAgentWithPaths("$DENY_TEXT_METRIC, $DENY_ON_DEBUG_PATH")
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "$origin/metrics")
        mockAgent.pathManager.registerPath(UNFILTERED_PATH, "$origin/metrics")
        // The operator's debug stays
        mockAgent.pathManager.registerPath(DEBUG_PATH, "$origin/metrics?debug=text")

        [
          "" to "",
          "a=1&name%5B%5D=up&b=%2F+x" to "?a=1&name%5B%5D=up&b=%2F+x",
          "debug=x" to "",
          "a=1&debug=x&b=2" to "?a=1&b=2",
          "Debug=x&%44EBUG=y&a=1" to "?a=1",
          "a=1;debug=x&b=2" to "?a=1&b=2",
        ].forEach { (query, sent) ->
          withClue(query) {
            asked.clear()
            val logged =
              captureLogs<AgentHttpService>(Level.DEBUG) {
                service.fetchScrapeUrl(scrapeWithQuery("metrics", query)).apply {
                  srStatusCode shouldBe 200
                  srUrl shouldBe sanitizeUrl("$origin/metrics$sent")
                }
              }.map { it.formattedMessage }.single { it.startsWith("Fetching ") }
            service.fetchScrapeUrl(scrapeWithQuery(UNFILTERED_PATH, query))
            service.fetchScrapeUrl(scrapeWithQuery(DEBUG_PATH, query))

            asked shouldBe
              [
                "/metrics$sent",
                if (query.isEmpty()) "/metrics" else "/metrics?$query",
                "/metrics?debug=text${sent.replace('?', '&')}",
              ]
            logged shouldEndWith " URL: ${sanitizeUrl("$origin/metrics$sent")}"
          }
        }
      }
    }

    // Netdata's metrics are at a URL that sets their format, which a client could change to one a filter can't read,
    // and a prefix parameter renames them.
    "fetchScrapeUrl should send a filtered path's target only the query parameters its filter lets through" {
      val asked = CopyOnWriteArrayList<String>()
      serving(recording(asked)) { port ->
        val url = "http://$LOOPBACK_HOST:$port/metrics?format=prometheus"
        val limited =
          """{ path = "limited", metricNameAllow = [], metricNameDeny = ["x"], allowedQueryParams = ["name[]"] }"""
        val none = """{ path = "none", metricNameAllow = [], metricNameDeny = ["x"], allowedQueryParams = [] }"""
        val alone =
          """{ path = "alone", metricNameAllow = [], metricNameDeny = [], allowedQueryParams = ["prefix"] }"""
        val mockAgent = createMockAgentWithPaths("$DENY_TEXT_METRIC, $limited, $none, $alone")
        val service = openService(mockAgent)
        val query = "name%5B%5D=up&format=json&prefix=x&a=1%26format%3Djson"
        [
          "metrics" to "&name%5B%5D=up&prefix=x",
          "limited" to "&name%5B%5D=up",
          "none" to "",
          // Its metrics aren't filtered
          "alone" to "&prefix=x",
          // Every one, with the values of a name together, as the HTTP client writes them
          UNFILTERED_PATH to "&format=json&name%5B%5D=up&prefix=x&a=1%26format%3Djson",
        ].forEach { (path, sent) ->
          withClue(path) {
            asked.clear()
            mockAgent.pathManager.registerPath(path, url)
            service.fetchScrapeUrl(scrapeWithQuery(path, query)).srStatusCode shouldBe 200
            asked shouldBe ["/metrics?format=prometheus$sent"]
          }
        }
      }
    }

    // The HTTP client refuses a URL with one, so such a scrape fails, filter or no filter, unless it was debug's.
    "a malformed escape in a filtered path's query should be treated as an unfiltered path's is" {
      serving({ get("/metrics") { call.respondText("up 1\n") } }) { port ->
        val mockAgent = createMockAgentWithPaths(DENY_TEXT_METRIC)
        val service = openService(mockAgent)
        ["metrics", UNFILTERED_PATH].forEach {
          mockAgent.pathManager.registerPath(it, "http://$LOOPBACK_HOST:$port/metrics")
        }

        ["a=%zz", "%6=1", "debu%=1", "%zzdebug=1&a=1", "a=1&debug=x&b=100%"].forEach { query ->
          withClue(query) {
            val filtered = service.fetchScrapeUrl(scrapeWithQuery("metrics", query))
            val unfiltered = service.fetchScrapeUrl(scrapeWithQuery(UNFILTERED_PATH, query))

            filtered.srStatusCode shouldBe 503
            filtered.srFailureReason shouldBe unfiltered.srFailureReason
          }
        }
        service.fetchScrapeUrl(scrapeWithQuery("metrics", "a=1&debug=100%")).srStatusCode shouldBe 200
      }
    }

    "fetchScrapeUrl should append query params to existing query" {
      var existingParam: String? = null
      var fooParam: String? = null
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            existingParam = call.request.queryParameters["existing"]
            fooParam = call.request.queryParameters["foo"]
            call.respondText("ok")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics?existing=1")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 51L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = "foo=bar"
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        results.srValidResponse.shouldBeTrue()
        existingParam shouldBe "1"
        fooParam shouldBe "bar"
      } finally {
        server.stop(0, 0)
      }
    }

    // ==================== Gzip Compression Tests ====================

    "fetchScrapeUrl should gzip content larger than minGzipSizeBytes" {
      val largeContent = "a".repeat(2000)
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondText(largeContent)
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        val mockAgent = createMockAgentWithPaths()
        // Set low gzip threshold so content gets zipped
        val options = mockAgent.options
        every { options.minGzipSizeBytes } returns 100
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 60L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = ""
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        results.srValidResponse.shouldBeTrue()
        results.srZipped.shouldBeTrue()
        results.srContentAsZipped.isNotEmpty().shouldBeTrue()
      } finally {
        server.stop(0, 0)
      }
    }

    "fetchScrapeUrl should not gzip content smaller than minGzipSizeBytes" {
      val smallContent = "small"
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondText(smallContent)
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        val mockAgent = createMockAgentWithPaths()
        // minGzipSizeBytes is already 1_000_000 from createMockAgentWithPaths
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 61L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = ""
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        results.srValidResponse.shouldBeTrue()
        results.srZipped.shouldBeFalse()
        results.srContentAsText shouldBe smallContent
      } finally {
        server.stop(0, 0)
      }
    }

    // ==================== Header Forwarding Tests ====================

    "fetchScrapeUrl should forward accept header to target" {
      var receivedAccept = ""
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            receivedAccept = call.request.header("Accept").orEmpty()
            call.respondText("ok")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 62L
          path = "metrics"
          accept = "application/openmetrics-text"
          debugEnabled = false
          encodedQueryParams = ""
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        results.srValidResponse.shouldBeTrue()
        receivedAccept shouldBe "application/openmetrics-text"
      } finally {
        server.stop(0, 0)
      }
    }

    "fetchScrapeUrl should forward authorization header to target" {
      var receivedAuth = ""
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            receivedAuth = call.request.header("Authorization").orEmpty()
            call.respondText("ok")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 63L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = ""
          authHeader = "Bearer test-token-123"
        }

        val results = service.fetchScrapeUrl(request)

        results.srValidResponse.shouldBeTrue()
        receivedAuth shouldBe "Bearer test-token-123"
      } finally {
        server.stop(0, 0)
      }
    }

    // Prometheus's X-Prometheus-Scrape-Timeout-Seconds tells an exporter how long it has. blackbox_exporter and
    // snmp_exporter size their probes by it, and without it fall back to their own budget, so the agent's timeout cut a
    // probe of a dead host short and the scrape failed instead of reporting probe_success 0. The target now gets the
    // timeout the agent itself enforces: the shorter of its own and the one the proxy forwarded, in seconds.
    "fetchScrapeUrl should tell the target the scrape timeout the agent enforces" {
      val timeoutsSeen = mutableListOf<String>()
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            timeoutsSeen += call.request.header("X-Prometheus-Scrape-Timeout-Seconds").orEmpty()
            call.respondText("ok")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        // The agent's own timeout is 10s (createMockAgentWithPaths); 0 means the proxy forwarded none.
        for (forwardedMillis in [2_500L, 0L, 30_000L]) {
          val results = service.fetchScrapeUrl(
            scrapeRequest {
              agentId = "agent-1"
              scrapeId = 64L
              path = "metrics"
              scrapeTimeoutMillis = forwardedMillis
            },
          )
          results.srValidResponse.shouldBeTrue()
        }

        timeoutsSeen shouldBe ["2.5", "10", "10"]
      } finally {
        server.stop(0, 0)
      }
    }

    // The client has been waiting since before the agent got the request, so the time the request waited for its turn
    // is gone from its timeout. A request with no client timeout has the agent's whole one, however long it waited.
    "fetchScrapeUrl should give a scrape that waited for its turn only what's left of its client's timeout" {
      val timeoutsSeen = mutableListOf<String>()
      val target: Routing.() -> Unit = {
        get("/metrics") {
          timeoutsSeen += call.request.header("X-Prometheus-Scrape-Timeout-Seconds").orEmpty()
          call.respondText("ok")
        }
      }

      serving(target) { port ->
        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val scrapes: List<Pair<Long, Duration>> =
          [2_500L to 1.seconds, 30_000L to 1.seconds, 12_000L to 4.seconds, 0L to 1.minutes]
        for ((forwardedMillis, waited) in scrapes) {
          val request =
            scrapeRequest {
              path = "metrics"
              scrapeTimeoutMillis = forwardedMillis
            }
          service.fetchScrapeUrl(request, waited).srStatusCode shouldBe 200
        }

        timeoutsSeen shouldBe ["1.5", "10", "8", "10"]
      }
    }

    "fetchScrapeUrl should answer a scrape whose time ran out as it waited its turn 408, without asking the target" {
      val requests = AtomicInt(0)
      val target: Routing.() -> Unit = {
        get("/metrics") {
          requests.incrementAndFetch()
          call.respondText("ok")
        }
      }

      serving(target) { port ->
        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://user:secret@localhost:$port/metrics")
        val late =
          scrapeRequest {
            agentId = "agent-1"
            scrapeId = 65L
            path = "metrics"
            scrapeTimeoutMillis = 2_000L
          }

        val results = service.fetchScrapeUrl(late, waited = 2.seconds)

        results.srAgentId shouldBe "agent-1"
        results.srScrapeId shouldBe 65L
        results.srValidResponse.shouldBeFalse()
        results.srStatusCode shouldBe 408
        results.srFailureReason shouldBe "The scrape waited 2s for its turn, past its timeout of 2s"
        results.srUrl shouldBe ""
        service.fetchScrapeUrl(late.copy { debugEnabled = true }, waited = 3.seconds).srUrl shouldNotContain "secret"
        verify(exactly = 2) { mockAgent.updateScrapeCounter("timed_out") }
        requests.load() shouldBe 0

        // A path the agent doesn't serve is a 404 however long the request waited
        service.fetchScrapeUrl(late.copy { path = "unknown" }, waited = 3.seconds).srStatusCode shouldBe 404
      }
    }

    // Ktor's Basic auth sent the URL's credentials only in answer to a 401 challenge. A target that answers an
    // unauthenticated request with 403, or with a redirect to a login page, never got them, and every other protected
    // scrape took two round trips. The credentials now go with the first request.
    "fetchScrapeUrl should send the target URL's credentials with the first request" {
      val requestsSeen = AtomicInt(0)
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            requestsSeen += 1
            // Base64 of "scraper:s3cret"
            if (call.request.headers[HttpHeaders.Authorization] == "Basic c2NyYXBlcjpzM2NyZXQ=")
              call.respondText("protected_metric 1")
            else
              call.respondText("", status = HttpStatusCode.Forbidden)
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://scraper:s3cret@localhost:$port/metrics")

        val results = service.fetchScrapeUrl(
          scrapeRequest {
            agentId = "agent-1"
            scrapeId = 66L
            path = "metrics"
          },
        )

        results.srStatusCode shouldBe HttpStatusCode.OK.value
        results.srContentAsText shouldContain "protected_metric 1"
        requestsSeen.load() shouldBe 1
      } finally {
        server.stop(0, 0)
      }
    }

    // As curl sends it: a service may take a token as the user name
    "fetchScrapeUrl should send a target URL's user name alone with an empty password, and no login for an empty one" {
      val authorizationsSeen = mutableListOf<String?>()
      val target: Routing.() -> Unit = {
        get("/metrics") {
          authorizationsSeen += call.request.headers[HttpHeaders.Authorization]
          call.respondText("up 1\n")
        }
      }
      serving(target) { port ->
        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)
        ["token@", "token:@", "@", ""].forEach { login ->
          mockAgent.pathManager.registerPath("metrics", "http://$login$LOOPBACK_HOST:$port/metrics")
          service.fetchScrapeUrl(scrapeRequest { path = "metrics" }).srStatusCode shouldBe HttpStatusCode.OK.value
        }
      }
      // Base64 of "token:"
      authorizationsSeen shouldBe ["Basic dG9rZW46", "Basic dG9rZW46", null, null]
    }

    // Prometheus's own Authorization header, forwarded by the proxy, is sent as it is. The URL's credentials are
    // sent up front only when there is no such header, so they still serve only as the answer to a 401.
    "fetchScrapeUrl should send a forwarded Authorization header instead of the URL's credentials" {
      val authorizationsSeen = mutableListOf<String>()
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            authorizationsSeen += call.request.headers[HttpHeaders.Authorization].orEmpty()
            call.respondText("ok")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://scraper:s3cret@localhost:$port/metrics")

        val results = service.fetchScrapeUrl(
          scrapeRequest {
            agentId = "agent-1"
            scrapeId = 65L
            path = "metrics"
            authHeader = "Bearer prometheus-token"
          },
        )

        results.srValidResponse.shouldBeTrue()
        authorizationsSeen shouldBe ["Bearer prometheus-token"]
      } finally {
        server.stop(0, 0)
      }
    }

    // agent_scrape_request_count_total counted only the scrapes whose target answered. A path the agent doesn't serve
    // returned before the count, and a fetch that failed -- a timeout, a refused connection -- left the type empty,
    // which isn't counted, so with a target down the dashboards' unsuccessful-scrapes panel stayed empty.
    "fetchScrapeUrl should count a scrape of a path the agent doesn't serve as invalid_path" {
      val mockAgent = createMockAgent()
      every { mockAgent.pathManager[any()] } returns null
      val service = openService(mockAgent)

      service.fetchScrapeUrl(scrapeRequest { path = "unknown" })

      verify(exactly = 1) { mockAgent.updateScrapeCounter("invalid_path") }
    }

    "fetchScrapeUrl should count a refused connection as a failure" {
      val mockAgent = createMockAgentWithPaths()
      val service = openService(mockAgent)
      mockAgent.pathManager.registerPath("metrics", "http://localhost:$AGENT_HTTP_REFUSED_PORT/metrics")

      service.fetchScrapeUrl(scrapeRequest { path = "metrics" })

      verify(exactly = 1) { mockAgent.updateScrapeCounter("failure") }
    }

    // The name's first address takes no connection, and its second does, or doesn't either
    "fetchScrapeUrl should count and record a scrape once, however many addresses of the target's name it tried" {
      serving({ get("/metrics") { call.respondText("up 1\n") } }) { port ->
        val history = AgentScrapeHistory(historySize = 5, pathCount = { 2 })
        val mockAgent = createMockAgentWithPaths(maxRetries = 1)
        every { mockAgent.scrapeHistory } returns history
        val service = AgentHttpService(mockAgent) { ["::1", LOOPBACK_HOST] }.also { openServices += it }
        mockAgent.pathManager.registerPath("up", "http://target.example.test:$port/metrics")
        mockAgent.pathManager.registerPath("down", "http://target.example.test:$AGENT_HTTP_REFUSED_PORT/metrics")

        service.fetchScrapeUrl(scrapeRequest { path = "up" }).srValidResponse.shouldBeTrue()
        service.fetchScrapeUrl(scrapeRequest { path = "down" }).srValidResponse.shouldBeFalse()

        verify(exactly = 1) { mockAgent.updateScrapeCounter("success") }
        verify(exactly = 1) { mockAgent.updateScrapeCounter("failure") }
        history.snapshot().mapValues { (_, scrapes) -> scrapes.size } shouldBe mapOf("up" to 1, "down" to 1)
      }
    }

    "fetchScrapeUrl should count a scrape that times out as timed_out" {
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            delay(5.seconds)
            call.respondText("late")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths(scrapeTimeoutSecs = 1)
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        service.fetchScrapeUrl(scrapeRequest { path = "metrics" })

        verify(exactly = 1) { mockAgent.updateScrapeCounter("timed_out") }
      } finally {
        server.stop(0, 0)
      }
    }

    // A scrape the proxy's dashboard asked for is counted only in agent_dashboard_scrapes_total, however it ends, and
    // isn't timed: the agent_scrape_* metrics count only Prometheus's scrapes, whose rates they report. Its results are
    // marked, so the result the agent sends isn't counted either. The same scrape from Prometheus is counted and timed.
    "fetchScrapeUrl should count a scrape the dashboard asked for only as a dashboard scrape, and not time it" {
      val mockAgent = createMockAgentWithPaths()
      val service = openService(mockAgent)
      mockAgent.pathManager.registerPath("metrics", "http://localhost:$AGENT_HTTP_REFUSED_PORT/metrics")

      val dashboardScrapes =
        ["unknown", "metrics"].map { pathVal ->
          service.fetchScrapeUrl(
            scrapeRequest {
              path = pathVal
              dashboardScrape = true
            },
          )
        }

      dashboardScrapes.map { it.scrapeCounterMsg to it.dashboardScrape } shouldBe
        ["invalid_path" to true, "failure" to true]
      verify(exactly = 2) { mockAgent.updateDashboardScrapeCounter() }
      verify(exactly = 0) { mockAgent.updateScrapeCounter(any()) }
      verify(exactly = 0) { mockAgent.startTimer() }

      service.fetchScrapeUrl(scrapeRequest { path = "metrics" }).dashboardScrape.shouldBeFalse()
      verify(exactly = 1) { mockAgent.updateScrapeCounter("failure") }
      verify(exactly = 1) { mockAgent.startTimer() }
      verify(exactly = 2) { mockAgent.updateDashboardScrapeCounter() }
    }

    // ==================== Timeout Tests ====================

    "fetchScrapeUrl should handle timeout gracefully" {
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            delay(5000.milliseconds) // Delay longer than timeout
            call.respondText("too late")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        // A very short timeout
        val mockAgent = createMockAgentWithPaths(scrapeTimeoutSecs = 1)
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 64L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = ""
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        // Should have a failure status code (timeout)
        results.srValidResponse.shouldBeFalse()
        results.srStatusCode shouldBeGreaterThan 399
      } finally {
        server.stop(0, 0)
      }
    }

    // ==================== Counter Message Tests ====================

    "fetchScrapeUrl should set success counter message on successful fetch" {
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondText("metric_value 1.0\n")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 65L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = ""
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        results.srValidResponse.shouldBeTrue()
        results.scrapeCounterMsg shouldBe "success"
      } finally {
        server.stop(0, 0)
      }
    }

    // ==================== Retry Policy Tests ====================

    "retry policy should not retry 400 Bad Request" {
      val requestCount = AtomicInt(0)
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            requestCount.incrementAndFetch()
            call.response.status(HttpStatusCode.BadRequest)
            call.respondText("bad request")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths(maxRetries = 3)
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 80L
          path = "metrics"
        }

        service.fetchScrapeUrl(request)

        requestCount.load() shouldBe 1
      } finally {
        server.stop(0, 0)
      }
    }

    "retry policy should not retry 401 Unauthorized" {
      val requestCount = AtomicInt(0)
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            requestCount.incrementAndFetch()
            call.response.status(HttpStatusCode.Unauthorized)
            call.respondText("unauthorized")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths(maxRetries = 3)
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 81L
          path = "metrics"
        }

        service.fetchScrapeUrl(request)

        requestCount.load() shouldBe 1
      } finally {
        server.stop(0, 0)
      }
    }

    "retry policy should not retry 403 Forbidden" {
      val requestCount = AtomicInt(0)
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            requestCount.incrementAndFetch()
            call.response.status(HttpStatusCode.Forbidden)
            call.respondText("forbidden")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths(maxRetries = 3)
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 82L
          path = "metrics"
        }

        service.fetchScrapeUrl(request)

        requestCount.load() shouldBe 1
      } finally {
        server.stop(0, 0)
      }
    }

    "retry policy should retry 500 Internal Server Error" {
      val requestCount = AtomicInt(0)
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            requestCount.incrementAndFetch()
            call.response.status(HttpStatusCode.InternalServerError)
            call.respondText("server error")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths(maxRetries = 2)
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 83L
          path = "metrics"
          debugEnabled = true
        }

        // A 500 the retries didn't get past is the target's answer: unsuccessful, with its code as the reason
        service.fetchScrapeUrl(request).apply {
          srStatusCode shouldBe 500
          srFailureReason shouldBe "Unsuccessful response code 500"
          scrapeCounterMsg shouldBe AgentMetrics.UNSUCCESSFUL
        }
        verify(exactly = 1) { mockAgent.updateScrapeCounter(AgentMetrics.UNSUCCESSFUL) }

        // 1 initial + up to 2 retries = up to 3 total
        requestCount.load() shouldBeGreaterThan 1
        requestCount.load() shouldBeLessThanOrEqual 3
      } finally {
        server.stop(0, 0)
      }
    }

    "retry policy should retry 503 Service Unavailable" {
      val requestCount = AtomicInt(0)
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            requestCount.incrementAndFetch()
            call.response.status(HttpStatusCode.ServiceUnavailable)
            call.respondText("unavailable")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths(maxRetries = 2)
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 84L
          path = "metrics"
        }

        service.fetchScrapeUrl(request)

        requestCount.load() shouldBeGreaterThan 1
        requestCount.load() shouldBeLessThanOrEqual 3
      } finally {
        server.stop(0, 0)
      }
    }

    "retry policy should not retry 404 Not Found" {
      val requestCount = AtomicInt(0)
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            requestCount.incrementAndFetch()
            call.response.status(HttpStatusCode.NotFound)
            call.respondText("not found")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths(maxRetries = 3)
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 85L
          path = "metrics"
        }

        service.fetchScrapeUrl(request)

        requestCount.load() shouldBe 1
      } finally {
        server.stop(0, 0)
      }
    }

    // agent.scrapeMaxRetries retries were counted nowhere. Prometheus's scrapes count theirs; a dashboard's, which the
    // agent's scrape metrics leave out, doesn't.
    "a retry of Prometheus's scrape should be counted, and a dashboard's not" {
      val server =
        embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
          routing {
            get("/metrics") {
              call.response.status(HttpStatusCode.InternalServerError)
              call.respondText("unavailable")
            }
          }
        }

      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths(maxRetries = 1)
        every { mockAgent.launchId } returns "test-launch-id"
        val counts = CountingAgentMetrics().also { it.installOn(mockAgent) }
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        service.fetchScrapeUrl(scrapeRequest { path = "metrics" })
        counts.scrapeRetries.labelValues("test-launch-id").get() shouldBe 1.0

        service.fetchScrapeUrl(
          scrapeRequest {
            path = "metrics"
            dashboardScrape = true
          },
        )
        counts.scrapeRetries.labelValues("test-launch-id").get() shouldBe 1.0
      } finally {
        server.stop(0, 0)
      }
    }

    // A traced fetch's span says how many times the agent retried it, tagged as each retry is made, so a fetch that
    // failed after its retries has it too, and how many lines its path's filter dropped. A fetch never retried, of a
    // path without a filter, has neither.
    "a traced fetch's span should be tagged with its retries and the lines its path's filter dropped" {
      val mockAgent =
        createMockAgentWithPaths(
          filterHocon = """{ path = "filtered", metricNameAllow = [], metricNameDeny = ["denied_metric"] }""",
          maxRetries = 1,
        )
      val server =
        embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
          routing {
            get("/failing") {
              call.response.status(HttpStatusCode.InternalServerError)
              call.respondText("unavailable")
            }
            get("/metrics") {
              call.respondText(
                "# TYPE allowed_metric counter\nallowed_metric 1\n# TYPE denied_metric counter\ndenied_metric 2\n",
                ContentType.Text.Plain,
              )
            }
          }
        }
      val spans = CopyOnWriteArrayList<MutableSpan>()
      val tracing = collectingScrapeTracing(spans)

      try {
        val port = server.startAndAwaitReady()
        every { mockAgent.tracing } returns tracing
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("failing", "http://localhost:$port/failing")
        mockAgent.pathManager.registerPath("filtered", "http://localhost:$port/metrics")
        mockAgent.pathManager.registerPath("unfiltered", "http://localhost:$port/metrics")

        ["failing", "filtered", "unfiltered"].forEach { service.fetchScrapeUrl(scrapeRequest { path = it }) }
        service.close()

        val (failing, filtered, unfiltered) =
          ["failing", "filtered", "unfiltered"].map { path -> spans.single { it.tag(TAG_PATH) == path } }
        failing.tag(TAG_RETRIES) shouldBe "1"
        // The denied family's TYPE line and its sample.
        filtered.tag(TAG_LINES_DROPPED) shouldBe "2"
        unfiltered.tag(TAG_RETRIES).shouldBeNull()
        unfiltered.tag(TAG_LINES_DROPPED).shouldBeNull()
      } finally {
        tracing.close()
        server.stop(0, 0)
      }
    }

    // A fetch's span is tagged with the payload's size before and after the path's filter, and whether it went to the
    // proxy gzipped and chunked. A scrape the proxy's dashboard asked for has no span, as it counts in no metric.
    "a traced fetch's span should be tagged with the payload's sizes, and a dashboard scrape should have none" {
      val mockAgent =
        createMockAgentWithPaths(
          filterHocon = """{ path = "filtered", metricNameAllow = [], metricNameDeny = ["denied_metric"] }""",
        )
      val allowed = "# TYPE allowed_metric counter\nallowed_metric 1\n"
      val body = "$allowed# TYPE denied_metric counter\ndenied_metric 2\n"
      val server =
        embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
          routing { get("/metrics") { call.respondText(body, ContentType.Text.Plain) } }
        }
      val spans = CopyOnWriteArrayList<MutableSpan>()
      val tracing = collectingScrapeTracing(spans)

      try {
        val port = server.startAndAwaitReady()
        every { mockAgent.tracing } returns tracing
        // The filtered body alone is too small to gzip, the whole one isn't, and any gzipped body is chunked.
        val options = mockAgent.options
        every { options.minGzipSizeBytes } returns allowed.length
        every { options.chunkContentSizeBytes } returns 1
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("filtered", "http://localhost:$port/metrics")
        mockAgent.pathManager.registerPath("unfiltered", "http://localhost:$port/metrics")

        ["filtered", "unfiltered"].forEach { service.fetchScrapeUrl(scrapeRequest { path = it }) }
        service.fetchScrapeUrl(
          scrapeRequest {
            path = "filtered"
            dashboardScrape = true
          },
        )
        service.close()

        // The tags of a path's one span for the payload it sent the proxy
        fun sizeTagsOf(path: String) =
          spans.single { it.tag(TAG_PATH) == path }.tags()
            .filterKeys { it in ["bytes.raw", "bytes.filtered", "gzipped", "chunked"] }
        sizeTagsOf("filtered") shouldBe
          mapOf(
            "bytes.raw" to body.length.toString(),
            "bytes.filtered" to allowed.length.toString(),
            "gzipped" to "false",
            "chunked" to "false",
          )
        sizeTagsOf("unfiltered") shouldBe
          mapOf(
            "bytes.raw" to body.length.toString(),
            "bytes.filtered" to body.length.toString(),
            "gzipped" to "true",
            "chunked" to "true",
          )
      } finally {
        tracing.close()
        server.stop(0, 0)
      }
    }

    // fetchContent gives its cached client back however the scrape ends, in a finally. A scrape that didn't would leave
    // the client in use for good, so neither eviction nor close() would close it: each failing target would leak a
    // client and its sockets, which pile up in an embedded agent its host restarts.
    "a scrape that fails, times out, or is refused for its size should give back its cached client" {
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/slow") {
            delay(5.seconds)
            call.respondText("late")
          }
          get("/large") { call.respondText("too_large 1") }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths(scrapeTimeoutSecs = 1, maxContentLengthMBytes = 0)
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("refused", "http://$LOOPBACK_HOST:$AGENT_HTTP_REFUSED_PORT/metrics")
        mockAgent.pathManager.registerPath("slow", "http://$LOOPBACK_HOST:$port/slow")
        mockAgent.pathManager.registerPath("large", "http://$LOOPBACK_HOST:$port/large")

        mapOf(
          "refused" to AgentMetrics.FAILURE,
          "slow" to AgentMetrics.TIMED_OUT,
          "large" to AgentMetrics.UNSUCCESSFUL,
        ).forEach { (name, outcome) ->
          service.fetchScrapeUrl(scrapeRequest { path = name }).scrapeCounterMsg shouldBe outcome
        }

        // The three scrapes shared the one client for a URL without credentials. Taken and given back here, it's in use
        // only if a scrape kept it.
        val cache = service.httpClientCache
        val entry = cache.getOrCreateClient(ClientKey(null, null)) { error("not cached") }
        cache.onFinishedWithClient(entry)
        entry.isInUse().shouldBeFalse()

        // Ktor's close() only starts the client's closing, so it's waited for: one never closed runs into the timeout.
        service.close()
        withTimeout(5.seconds) { entry.client.coroutineContext.job.join() }
      } finally {
        server.stop(0, 0)
      }
    }

    // A retry is made for an exception, not only a 5xx: a target that drops the connection before it answers, as one
    // restarting does, is asked again.
    "a scrape whose connection drops before an answer should be retried" {
      val connections = AtomicInt(0)
      val ok = answering("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 10\r\n\r\nretried 1\n")
      val results =
        rawServer(
          respond = { socket ->
            if (connections.incrementAndFetch() == 1)
              socket.use { it.getInputStream().bufferedReader().readLine() }
            else
              ok(socket)
          },
        ) { port ->
          val mockAgent = createMockAgentWithPaths(maxRetries = 1)
          val service = openService(mockAgent)
          mockAgent.pathManager.registerPath("metrics", "http://$LOOPBACK_HOST:$port/metrics")
          service.fetchScrapeUrl(scrapeRequest { path = "metrics" })
        }

      results.srStatusCode shouldBe 200
      results.srContentAsText shouldBe "retried 1\n"
      connections.load() shouldBe 2
    }

    // A URL's user info is percent-encoded, so a password with an @ in it is written p%40ss. The target expects the
    // password itself, decoded, in its Basic credentials. A character left unencoded that the client can still read is
    // sent as it is.
    "a target URL's percent-encoded credentials should be sent decoded as Basic auth" {
      val authorizations = CopyOnWriteArrayList<String>()
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            authorizations += call.request.headers[HttpHeaders.Authorization].orEmpty()
            call.respondText("ok 1")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)
        mapOf(
          "scraper:p%40ss" to "scraper:p@ss",
          "s%2Fcraper:%3A%2f%25" to "s/craper::/%",
          "scraper:a:b" to "scraper:a:b",
          "scraper:a+b%2Bc" to "scraper:a+b+c",
          "scraper:a b|c" to "scraper:a b|c",
          "scrapér:p%C3%A9" to "scrapér:pé",
        ).forEach { (login, sent) ->
          authorizations.clear()
          mockAgent.pathManager.registerPath("metrics", "http://$login@$LOOPBACK_HOST:$port/metrics")

          service.fetchScrapeUrl(scrapeRequest { path = "metrics" }).srStatusCode shouldBe 200
          withClue(login) {
            authorizations shouldBe ["Basic " + Base64.getEncoder().encodeToString(sent.encodeToByteArray())]
          }
        }
      } finally {
        server.stop(0, 0)
      }
    }

    // Ktor quotes a request's URL in its exceptions, and in its log lines at TRACE
    "the HTTP client should be given a target's URL without its login, as it's asked, redirected, and refused" {
      val target: Routing.() -> Unit = {
        get("/moved") { call.respondRedirect("http://Zx:Zy@$LOOPBACK_HOST:${call.request.local.localPort}/metrics") }
        get("/metrics") { call.respondText("up 1\n") }
      }
      serving(target) { targetPort ->
        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)
        [targetPort to 200, AGENT_HTTP_REFUSED_PORT to 503].forEach { (port, status) ->
          mockAgent.pathManager.registerPath("metrics", "http://Zops:Zq%40Zk@$LOOPBACK_HOST:$port/moved")
          val logged =
            captureLogs("io.ktor", Level.TRACE) {
              service.fetchScrapeUrl(redirectScrapeRequest()).srStatusCode shouldBe status
            }.map { it.formattedMessage }

          logged.filter { "Z" in it }.shouldBeEmpty()
          logged.count { "http://$LOOPBACK_HOST:$port/moved" in it } shouldBeGreaterThan 0
        }
      }
    }

    // Ktor sends an HTTP proxy the whole URL of a plain HTTP target. Given one with a login java.net.URI doesn't take,
    // as with a "|" in it, it went past the HTTP proxy, straight to the target.
    "an HTTP proxy of the JVM's should be asked for a target's URL without its login, sent as a header alone" {
      val requests = CopyOnWriteArrayList<List<String>>()
      val answer = "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nConnection: close\r\n\r\nup 1\n".encodeToByteArray()
      rawServer(
        respond = { socket ->
          socket.use {
            requests += it.readHead()
            it.getOutputStream().write(answer)
          }
        },
      ) { port ->
        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)
        val target = "$LOOPBACK_HOST:$AGENT_HTTP_REFUSED_PORT"
        val before = ProxySelector.getDefault()
        ProxySelector.setDefault(ProxySelector.of(InetSocketAddress(LOOPBACK_HOST, port)))
        try {
          ["ops:p%40ss", "ops:a|b"].forEach { login ->
            mockAgent.pathManager.registerPath("metrics", "http://$login@$target/metrics")
            service.fetchScrapeUrl(scrapeRequest { path = "metrics" }).srContentAsText shouldBe "up 1\n"
          }
        } finally {
          ProxySelector.setDefault(before)
        }
      }
      requests.map { it.first() }.toSet() shouldBe
        setOf("GET http://$LOOPBACK_HOST:$AGENT_HTTP_REFUSED_PORT/metrics HTTP/1.1")
      requests.map { head -> head.single { it.startsWith(HttpHeaders.Authorization) } } shouldBe
        ["ops:p@ss", "ops:a|b"]
          .map { "Authorization: Basic " + Base64.getEncoder().encodeToString(it.encodeToByteArray()) }
    }

    // A proxy can ask for a path the agent doesn't serve in a loop, so each such path is warned about once a minute and
    // logged at DEBUG in between (December 4 audit, #12).
    "a path the agent doesn't serve should be warned about once, then logged at DEBUG" {
      val mockAgent = createMockAgent()
      every { mockAgent.pathManager[any()] } returns null
      val service = openService(mockAgent)

      val logged =
        captureLogs<AgentHttpService>(Level.DEBUG) {
          ["unknown", "unknown", "other"].forEach { service.fetchScrapeUrl(scrapeRequest { path = it }) }
        }

      logged.levelsOf("Invalid path in fetchScrapeUrl(): unknown") shouldBe [Level.WARN, Level.DEBUG]
      logged.levelsOf("Invalid path in fetchScrapeUrl(): other") shouldBe [Level.WARN]
    }

    // The filter logs only the first scrape it lets through unfiltered for each reason; every one is counted. Text that
    // isn't valid UTF-8 is none: it's filtered.
    "a scrape a path's filter lets through unfiltered should be counted by why" {
      val (mockAgent, metrics) =
        createMockAgentWithFilterAndMetrics("""{ path = "metrics", metricNameAllow = [], metricNameDeny = ["x"] }""")
      val responses = ArrayDeque([ContentType.Application.OctetStream, ContentType.Text.Plain])
      val server =
        embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
          routing {
            get("/metrics") {
              // Bytes that aren't valid UTF-8, sent first as a binary type and then as text.
              call.respondBytes(byteArrayOf(0xC3.toByte(), 0x28), responses.removeFirst())
            }
          }
        }

      try {
        val port = server.startAndAwaitReady()
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        repeat(2) { service.fetchScrapeUrl(scrapeRequest { path = "metrics" }) }

        fun failedOpen(reason: String) =
          metrics.filterFailOpenCount.labelValues("test-launch-id", "metrics", reason).get()

        failedOpen("non_text") shouldBe 1.0
        failedOpen("invalid_utf8") shouldBe 0.0
      } finally {
        server.stop(0, 0)
      }
    }

    // ==================== Bug #6: Byte Count vs Char Count Tests ====================

    "Bug #2: gzip threshold should use byte count not char count for multi-byte content" {
      // Create content with multi-byte UTF-8 chars where charCount < threshold < byteCount
      // Each CJK char is 3 bytes in UTF-8, so 200 chars = 600 bytes
      val multiByte = "\u4e16".repeat(200) // 200 chars, 600 bytes
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondText(multiByte)
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        val mockAgent = createMockAgentWithPaths()
        // Set threshold between char count (200) and byte count (600)
        val options = mockAgent.options
        every { options.minGzipSizeBytes } returns 300
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 66L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = ""
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        results.srStatusCode shouldBe 200
        results.srValidResponse.shouldBeTrue()
        // With the fix, byte count (600) > threshold (300) -> zipped
        // Without the fix, char count (200) < threshold (300) -> not zipped
        results.srZipped.shouldBeTrue()
      } finally {
        server.stop(0, 0)
      }
    }

    // ==================== Cancellation Handling Tests (Bug #3) ====================

    "fetchScrapeUrl should rethrow generic CancellationException" {
      val mockAgent = createMockAgentWithPaths()
      val service = openService(mockAgent)
      mockAgent.pathManager.registerPath("metrics", "http://localhost:$AGENT_HTTP_REFUSED_PORT/metrics")

      val request = scrapeRequest {
        agentId = "agent-1"
        scrapeId = 70L
        path = "metrics"
      }

      val spiedService = spyk(service)
      // Mock the internal fetchContent call to throw CancellationException
      coEvery {
        spiedService.fetchContent(any<String>(), any(), any(), any())
      } coAnswers {
        throw CancellationException("System shutdown")
      }

      shouldThrow<CancellationException> {
        spiedService.fetchScrapeUrl(request)
      }
    }

    // ==================== Finding 4: JVM Errors must not be swallowed into 503 results ====================

    // The scrape path catches Throwable and converts failures into a routine failure ScrapeResults.
    // A JVM Error (OutOfMemoryError, StackOverflowError, ...) means the process is in a corrupted state
    // and must propagate so the agent terminates rather than continuing to "scrape" -- mirroring the
    // Error-rethrow policy already enforced in Agent.handleConnectionFailure() and connectAgent().

    "Finding 4: fetchScrapeUrl should rethrow OutOfMemoryError instead of returning a failure result" {
      val mockAgent = createMockAgentWithPaths()
      val service = openService(mockAgent)
      mockAgent.pathManager.registerPath("metrics", "http://localhost:$AGENT_HTTP_REFUSED_PORT/metrics")

      val request = scrapeRequest {
        agentId = "agent-1"
        scrapeId = 73L
        path = "metrics"
      }

      val spiedService = spyk(service)
      coEvery {
        spiedService.fetchContent(any<String>(), any(), any(), any())
      } coAnswers {
        throw OutOfMemoryError("test OOM")
      }

      shouldThrow<OutOfMemoryError> {
        spiedService.fetchScrapeUrl(request)
      }
    }

    "Finding 4: fetchScrapeUrl should rethrow StackOverflowError instead of returning a failure result" {
      val mockAgent = createMockAgentWithPaths()
      val service = openService(mockAgent)
      mockAgent.pathManager.registerPath("metrics", "http://localhost:$AGENT_HTTP_REFUSED_PORT/metrics")

      val request = scrapeRequest {
        agentId = "agent-1"
        scrapeId = 74L
        path = "metrics"
      }

      val spiedService = spyk(service)
      coEvery {
        spiedService.fetchContent(any<String>(), any(), any(), any())
      } coAnswers {
        throw StackOverflowError("test stack overflow")
      }

      shouldThrow<StackOverflowError> {
        spiedService.fetchScrapeUrl(request)
      }
    }

    // ==================== Bug #3: Retry timeout bounded by scrapeTimeoutSecs ====================

    "Bug #3: total fetch time should be bounded by scrapeTimeoutSecs despite retries" {
      val requests = AtomicInt(0)
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            requests.incrementAndFetch()
            call.response.status(HttpStatusCode.InternalServerError)
            call.respondText("server error")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        val mockAgent = createMockAgentWithPaths(maxRetries = 10, scrapeTimeoutSecs = 3)
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 86L
          path = "metrics"
        }

        val elapsed = measureTime {
          service.fetchScrapeUrl(request)
        }

        // The retries ran, and were cut short: ten of them, with exponential delays, take about 40 seconds.
        requests.load() shouldBeGreaterThan 1
        elapsed.inWholeSeconds shouldBeLessThan 6L
      } finally {
        server.stop(0, 0)
      }
    }

    "fetchScrapeUrl should NOT rethrow HttpRequestTimeoutException" {
      val mockAgent = createMockAgentWithPaths()
      val service = openService(mockAgent)
      mockAgent.pathManager.registerPath("metrics", "http://localhost:$AGENT_HTTP_REFUSED_PORT/metrics")

      val request = scrapeRequest {
        agentId = "agent-1"
        scrapeId = 71L
        path = "metrics"
      }

      val spiedService = spyk(service)
      // HttpRequestTimeoutException is an IOException; it should be caught and, as a timeout cause, converted to 408
      coEvery {
        spiedService.fetchContent(any<String>(), any(), any(), any())
      } coAnswers {
        throw io.ktor.client.plugins.HttpRequestTimeoutException("url", 1000L)
      }

      // If it throws, it's a bug (swallowing timeout or rethrowing shutdown)
      // but let's see what it actually throws if it does
      try {
        val results = spiedService.fetchScrapeUrl(request)
        results.srStatusCode shouldBe 408
        results.srValidResponse shouldBe false
      } catch (e: Throwable) {
        // If it throws HttpRequestTimeoutException (or a CancellationException wrapping it),
        // then our isTimeout check failed.
        val isTimeout = e is io.ktor.client.plugins.HttpRequestTimeoutException ||
          e.cause is io.ktor.client.plugins.HttpRequestTimeoutException ||
          e.javaClass.name.endsWith("HttpRequestTimeoutException") ||
          e.cause?.javaClass?.name?.endsWith("HttpRequestTimeoutException") == true

        if (isTimeout) {
          fail("fetchScrapeUrl rethrew HttpRequestTimeoutException (or wrapper) but it should have been caught: $e")
        } else {
          throw e // Rethrow real cancellations
        }
      }
    }

    // ==================== Max Content Length Tests ====================

    "fetchScrapeUrl returns 413 when Content-Length header exceeds max" {
      // respondText sets a real Content-Length header. With maxContentLengthMBytes=0,
      // any positive Content-Length trips the pre-read guard before the body is fetched.
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondText("ok")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        val mockAgent = createMockAgentWithPaths(maxContentLengthMBytes = 0)
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 200L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = ""
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        results.srStatusCode shouldBe HttpStatusCode.PayloadTooLarge.value
        results.srValidResponse.shouldBeFalse()
        results.scrapeCounterMsg shouldBe AgentMetrics.UNSUCCESSFUL
        verify(exactly = 1) { mockAgent.updateScrapeCounter(AgentMetrics.UNSUCCESSFUL) }
        // Debug disabled: URL and reason are blanked out.
        results.srUrl shouldBe ""
        results.srFailureReason shouldBe ""
      } finally {
        server.stop(0, 0)
      }
    }

    "fetchScrapeUrl populates debug fields on 413 from Content-Length when debug enabled" {
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondText("ok")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        val mockAgent = createMockAgentWithPaths(maxContentLengthMBytes = 0)
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 201L
          path = "metrics"
          accept = ""
          debugEnabled = true
          encodedQueryParams = ""
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        results.srStatusCode shouldBe HttpStatusCode.PayloadTooLarge.value
        results.srUrl shouldContain "/metrics"
        results.srFailureReason shouldContain "exceeds maximum allowed size"
        results.srFailureReason shouldContain "Content length"
      } finally {
        server.stop(0, 0)
      }
    }

    "fetchScrapeUrl returns 413 when body bytes exceed max with chunked encoding" {
      // respondTextWriter uses chunked transfer-encoding (no Content-Length header),
      // so the first guard is skipped and the post-read body-size guard fires instead.
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondTextWriter {
              write("a".repeat(2048))
            }
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        val mockAgent = createMockAgentWithPaths(maxContentLengthMBytes = 0)
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 202L
          path = "metrics"
          accept = ""
          debugEnabled = true
          encodedQueryParams = ""
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        results.srStatusCode shouldBe HttpStatusCode.PayloadTooLarge.value
        results.srValidResponse.shouldBeFalse()
        results.scrapeCounterMsg shouldBe AgentMetrics.UNSUCCESSFUL
        verify(exactly = 1) { mockAgent.updateScrapeCounter(AgentMetrics.UNSUCCESSFUL) }
        results.srFailureReason shouldContain "Content size"
        results.srFailureReason shouldContain "exceeds maximum allowed size"
      } finally {
        server.stop(0, 0)
      }
    }

    "fetchScrapeUrl 413 from chunked body has empty url and reason when debug disabled" {
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondTextWriter {
              write("a".repeat(2048))
            }
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        val mockAgent = createMockAgentWithPaths(maxContentLengthMBytes = 0)
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 203L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = ""
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        results.srStatusCode shouldBe HttpStatusCode.PayloadTooLarge.value
        results.srUrl shouldBe ""
        results.srFailureReason shouldBe ""
      } finally {
        server.stop(0, 0)
      }
    }

    // maxContentLengthMBytes is a memory bound, so it has to limit what is read, not just what is kept: Ktor's
    // non-streaming request read the whole body into the heap before either size check ran. A target that never stops
    // sending -- a misrouted URL, a log-tail endpoint -- was buffered until the scrape timeout, and an OutOfMemoryError
    // takes the whole agent down. The read now stops one byte past the limit.
    "fetchScrapeUrl should return 413 as soon as an endless body passes the size limit" {
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondBytesWriter(ContentType.Text.Plain) {
              val chunk = ByteArray(64 * 1024) { 'a'.code.toByte() }
              while (true) {
                writeFully(chunk)
                flush()
                // Throttled so the buffered read the fix replaces stays well within the test JVM's heap
                delay(5.milliseconds)
              }
            }
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths(maxContentLengthMBytes = 1, scrapeTimeoutSecs = 5)
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        var results: ScrapeResults? = null
        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 203L
          path = "metrics"
        }
        val elapsed = measureTime { results = service.fetchScrapeUrl(request) }

        results.shouldNotBeNull().srStatusCode shouldBe HttpStatusCode.PayloadTooLarge.value
        // About 17 chunks reach the limit; waiting for the 5s scrape timeout means the body was buffered whole.
        elapsed.inWholeMilliseconds shouldBeLessThan 3_000L
      } finally {
        server.stop(0, 0)
      }
    }

    // A Content-Length over the limit is rejected from the headers alone; the body is never read.
    "fetchScrapeUrl should return 413 for an oversized Content-Length without waiting for the body" {
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respond(
              object : OutgoingContent.WriteChannelContent() {
                override val contentLength = 64L * 1024 * 1024
                override val contentType = ContentType.Text.Plain

                // Sends the first kilobyte of the 64 MB it announced, then nothing more.
                override suspend fun writeTo(channel: ByteWriteChannel) {
                  channel.writeFully(ByteArray(1024) { 'a'.code.toByte() })
                  channel.flush()
                  awaitCancellation()
                }
              },
            )
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths(maxContentLengthMBytes = 1, scrapeTimeoutSecs = 5)
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        var results: ScrapeResults? = null
        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 204L
          path = "metrics"
        }
        val elapsed = measureTime { results = service.fetchScrapeUrl(request) }

        results.shouldNotBeNull().srStatusCode shouldBe HttpStatusCode.PayloadTooLarge.value
        // The body never completes, so reading it first would only end at the 5s scrape timeout.
        elapsed.inWholeMilliseconds shouldBeLessThan 3_000L
      } finally {
        server.stop(0, 0)
      }
    }

    // The 413 warnings must say which target and scrape they are about: an agent serving many paths otherwise
    // logs a size failure that can't be traced to one. The URL carries a query secret to show it is sanitized.
    "fetchScrapeUrl Content-Length 413 warning names the sanitized URL and scrapeId" {
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondText("ok")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        val mockAgent = createMockAgentWithPaths(maxContentLengthMBytes = 0)
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics?token=s3cret")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 204L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = ""
          authHeader = ""
        }

        val warning =
          captureLogs<AgentHttpService> { service.fetchScrapeUrl(request) }
            .single { it.level == Level.WARN }
            .formattedMessage

        warning shouldContain "Content length"
        warning shouldContain "localhost:$port/metrics"
        warning shouldContain "scrapeId: 204"
        warning shouldNotContain "s3cret"
      } finally {
        server.stop(0, 0)
      }
    }

    "fetchScrapeUrl chunked-body 413 warning names the sanitized URL and scrapeId" {
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondTextWriter {
              write("a".repeat(2048))
            }
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        val mockAgent = createMockAgentWithPaths(maxContentLengthMBytes = 0)
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics?token=s3cret")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 205L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = ""
          authHeader = ""
        }

        val warning =
          captureLogs<AgentHttpService> { service.fetchScrapeUrl(request) }
            .single { it.level == Level.WARN }
            .formattedMessage

        warning shouldContain "Content size"
        warning shouldContain "localhost:$port/metrics"
        warning shouldContain "scrapeId: 205"
        warning shouldNotContain "s3cret"
      } finally {
        server.stop(0, 0)
      }
    }

    // December 16 #28: a discovered path's URL is its discovery file writer's text, which the agent fetches as written,
    // so the lines naming it, the DEBUG line of each scrape and the 413 warnings, show it escaped: a line break in its
    // fragment, which the target never sees, forged lines in the agent's log on every scrape.
    "fetchScrapeUrl should log a target URL holding a line break escaped" {
      val forged = "#\n2026-12-17 INFO forged"
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/sized") { call.respondText("ok") }
          get("/chunked") { call.respondTextWriter { write("a".repeat(2048)) } }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths(maxContentLengthMBytes = 0)
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("sized", "http://localhost:$port/sized$forged")
        mockAgent.pathManager.registerPath("chunked", "http://localhost:$port/chunked$forged")
        val requests =
          listOf("sized", "chunked").mapIndexed { i, name ->
            scrapeRequest {
              agentId = "agent-1"
              scrapeId = 300L + i
              path = name
            }
          }

        val events =
          captureLogs<AgentHttpService>(Level.DEBUG) {
            requests.forEach { service.fetchScrapeUrl(it).srStatusCode shouldBe HttpStatusCode.PayloadTooLarge.value }
          }

        val shown = """#\n2026-12-17 INFO forged"""
        events.filter { it.level == Level.WARN }.map { it.formattedMessage.substringAfter(" for ") } shouldBe
          listOf(
            "http://localhost:$port/sized$shown (scrapeId: 300)",
            "http://localhost:$port/chunked$shown (scrapeId: 301)",
          )
        val fetching = events.map { it.formattedMessage }.filter { it.startsWith("Fetching ") }
        fetching shouldHaveSize 2
        fetching.forEach { it shouldContain "URL: http://localhost:$port/" }
        fetching.forEach { it.split(shown) shouldHaveSize 3 }
        events.forEach { it.formattedMessage shouldNotContain "\n2026-12-17" }
      } finally {
        server.stop(0, 0)
      }
    }

    // December 16 #28: the warning for a redirect to another origin names the URL it came from, the path's target URL,
    // which a discovery file's writer chooses along with the server that answers it, so it can redirect every scrape.
    // That URL is escaped as the one it redirects to is: shown as written, a line break in its fragment forged lines.
    "fetchScrapeUrl should log the URL a redirect to another origin came from escaped" {
      val elsewhere = "http://$LOOPBACK_HOST:$AGENT_HTTP_REFUSED_PORT/elsewhere"
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing { get("/metrics") { call.respondRedirect(elsewhere) } }
      }

      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://$LOOPBACK_HOST:$port/metrics#\n2026-12-17 INFO forged")

        val warnings =
          captureLogs<AgentHttpService>(Level.WARN) {
            service.fetchScrapeUrl(redirectScrapeRequest()).srStatusCode shouldBe HttpStatusCode.Found.value
          }.map { it.formattedMessage }

        val redirect = warnings.filter { it.startsWith("Not following redirect from ") }
        redirect shouldHaveSize 1
        redirect.single() shouldContain """http://$LOOPBACK_HOST:$port/metrics#\n2026-12-17"""
        redirect.single() shouldContain " to another origin: $elsewhere"
        warnings.forEach { it shouldNotContain "\n2026-12-17" }
      } finally {
        server.stop(0, 0)
      }
    }

    "fetchScrapeUrl reads the full chunked body (no Content-Length) when under the limit" {
      // respondTextWriter streams with chunked transfer-encoding and no Content-Length, so the
      // bounded readBuffer(maxContentLength + 1) path is exercised. The body is well under the
      // 10 MB default limit, so it must be returned intact (not truncated at the read cap).
      val content = "metric_a 1.0\nmetric_b 2.0\nmetric_c 3.0\n".repeat(50)
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondTextWriter {
              write(content)
            }
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        val mockAgent = createMockAgentWithPaths()
        // minGzipSizeBytes is 1_000_000, so this small body stays on the non-zipped text path.
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 204L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = ""
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        results.srStatusCode shouldBe 200
        results.srValidResponse.shouldBeTrue()
        results.srZipped.shouldBeFalse()
        results.srContentAsText shouldBe content
      } finally {
        server.stop(0, 0)
      }
    }

    // A target that restarts, crashes, or has its connection reset partway through its body sends less than its
    // Content-Length. The client stops at the connection's end without a word, so the agent served the part it got,
    // often nothing, as a successful scrape.
    "fetchScrapeUrl should fail a scrape whose body is shorter than its Content-Length" {
      val agent = createMockAgentWithPaths()
      val results =
        scrapeOfRawTarget(
          agent,
          "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 1000\r\n\r\n" + CUT_BODY,
        )

      results.srStatusCode shouldBe HttpStatusCode.ServiceUnavailable.value
      results.srValidResponse.shouldBeFalse()
      results.srFailureReason shouldContain "1000"
      results.scrapeCounterMsg shouldBe "failure"
      verify(exactly = 0) { agent.updateScrapeCounter("success") }
    }

    // A chunked body that ends with no last chunk closes the client's channel with a cause, which the bounded read
    // didn't rethrow, so a body whose connection dropped between two of its reads came back as a successful scrape. How
    // far the read got when the connection dropped varies, so the scrape is repeated.
    "fetchScrapeUrl should fail every scrape whose chunked body ends before its last chunk" {
      val agent = createMockAgentWithPaths()
      val response =
        "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nTransfer-Encoding: chunked\r\n\r\n" +
          "${CUT_BODY.length.toString(16)}\r\n$CUT_BODY\r\n"

      val outcomes = List(CUT_BODY_SCRAPES) { scrapeOfRawTarget(agent, response) }

      outcomes.map { it.srStatusCode }.toSet() shouldBe [HttpStatusCode.ServiceUnavailable.value]
      outcomes.map { it.scrapeCounterMsg }.toSet() shouldBe ["failure"]
      // Failed by the body's check, not by a connection that never got an answer
      outcomes.forEach { it.srFailureReason shouldContain "ended early" }
      verify(exactly = 0) { agent.updateScrapeCounter("success") }
    }

    // The client reads a body by its Content-Length only where the response has no chunked Transfer-Encoding, isn't a
    // 204, and the length isn't negative: it reads a chunked body by its chunks, whatever a Content-Length beside them
    // says, no body for a 204, and a body whose Content-Length is negative to the connection's close, as with none. So
    // the body read is checked against its Content-Length only where the client read it by that length.
    listOf(
      UncutBody(
        "a negative Content-Length, read to the connection's close",
        "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: -1\r\nConnection: close\r\n\r\n$CUT_BODY",
        HttpStatusCode.OK,
        CUT_BODY,
      ),
      UncutBody(
        "a chunked body beside a Content-Length its chunks don't match",
        "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nTransfer-Encoding: chunked\r\nContent-Length: 5\r\n\r\n" +
          "${CUT_BODY.length.toString(16)}\r\n$CUT_BODY\r\n0\r\n\r\n",
        HttpStatusCode.OK,
        CUT_BODY,
      ),
      UncutBody(
        "a 204 with a Content-Length",
        "HTTP/1.1 204 No Content\r\nContent-Length: 10\r\n\r\n",
        HttpStatusCode.NoContent,
        "",
      ),
    ).forEach { case ->
      "fetchScrapeUrl should take whole the body of a response with ${case.what}" {
        val results = scrapeOfRawTarget(createMockAgentWithPaths(), case.response)

        results.srFailureReason shouldBe ""
        results.srStatusCode shouldBe case.status.value
        results.srValidResponse.shouldBeTrue()
        results.srContentAsText shouldBe case.body
      }
    }

    "fetchScrapeUrl decodes a multi-byte UTF-8 body correctly on the text path" {
      // Guards the switch from bodyAsText() (response charset) to contentBytes.decodeToString()
      // (always UTF-8): a multi-byte body under the gzip threshold must round-trip byte-for-byte.
      val multiByte = "café_µ_世界 42.0\n".repeat(5) // mix of 2- and 3-byte UTF-8 chars
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondText(multiByte)
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        val mockAgent = createMockAgentWithPaths()
        // minGzipSizeBytes is 1_000_000, so this stays on the non-zipped text path.
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 205L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = ""
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        results.srStatusCode shouldBe 200
        results.srValidResponse.shouldBeTrue()
        results.srZipped.shouldBeFalse()
        results.srContentAsText shouldBe multiByte
      } finally {
        server.stop(0, 0)
      }
    }

    // ==================== Item 31: wrapped timeout detection ====================

    // Item 31: a CancellationException whose cause is an HttpRequestTimeoutException (Ktor
    // sometimes wraps the timeout) must be converted to a 408 via the cause-walk, not rethrown.
    "Item 31: fetchScrapeUrl converts a wrapped-timeout CancellationException to 408" {
      val mockAgent = createMockAgentWithPaths()
      val service = openService(mockAgent)
      mockAgent.pathManager.registerPath("metrics", "http://localhost:$AGENT_HTTP_REFUSED_PORT/metrics")

      val request = scrapeRequest {
        agentId = "agent-1"
        scrapeId = 72L
        path = "metrics"
      }

      val spiedService = spyk(service)
      // No cause-accepting constructor exists on CancellationException, so set it via initCause.
      coEvery {
        spiedService.fetchContent(any<String>(), any(), any(), any())
      } coAnswers {
        throw CancellationException("wrapped timeout").apply {
          initCause(io.ktor.client.plugins.HttpRequestTimeoutException("url", 1000L))
        }
      }

      val results = spiedService.fetchScrapeUrl(request)

      results.srStatusCode shouldBe 408
      results.srValidResponse shouldBe false
    }

    // ==================== Per-CA HTTPS trust store (#19 option 2) ====================
    // resolveHttpsTrustManager selects the X509TrustManager for the HTTPS scrape client.

    // The trust manager was resolved lazily, on the first scrape, so a trust store that can't be loaded let the agent
    // connect and register, then failed every scrape -- HTTP targets included -- with an error that named the target.
    // It is now loaded as the agent is built, so the agent fails to start with an error that names the setting.
    "AgentHttpService should fail construction for a trust store it can't load, naming the setting" {
      val mockAgent = createMockAgent()
      val options = mockAgent.options
      every { options.httpsTrustStorePath } returns "/nonexistent/agent-truststore.jks"
      every { options.httpsTrustStorePassword } returns "secret"

      shouldThrow<IllegalArgumentException> { AgentHttpService(mockAgent) }
        .message shouldContain "agent.http.trustStorePath"
    }

    // ==================== HTTP Client Tests ====================

    // In HTTP/1.1, with no request to upgrade to h2c, which some targets mishandle.
    "fetchScrapeUrl should ask a target in HTTP/1.1, with no upgrade" {
      var version = ""
      var upgrade: String? = "unread"
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            version = call.request.local.version
            upgrade = call.request.headers[HttpHeaders.Upgrade]
            call.respondText("up 1\n")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        service.fetchScrapeUrl(scrapeRequest { path = "metrics" }).srValidResponse.shouldBeTrue()

        version shouldBe "HTTP/1.1"
        upgrade.shouldBeNull()
      } finally {
        server.stop(0, 0)
      }
    }

    // agent.http.enableTrustAllX509Certificates trusts any chain, but CIO's TLS still checks the host name: the
    // target's certificate, from a CA the JDK doesn't trust, names neither 127.0.0.1 nor localhost. Trusting all, it's
    // refused for its name; by default, for its chain.
    "fetchScrapeUrl should trust an untrusted CA but still check the host name when trusting all" {
      val target = httpsTarget()
      try {
        suspend fun failureReason(trustAll: Boolean): String {
          val mockAgent = createMockAgentWithPaths()
          // On the options mock itself: a chained stub would replace it with one of no settings.
          val options = mockAgent.options
          every { options.trustAllX509Certificates } returns trustAll
          val service = openService(mockAgent)
          mockAgent.pathManager.registerPath("metrics", "https://$LOOPBACK_HOST:${target.address.port}/metrics")
          val results = service.fetchScrapeUrl(scrapeRequest { path = "metrics" })
          results.srValidResponse.shouldBeFalse()
          return results.srFailureReason
        }

        failureReason(trustAll = true) shouldContain "No server host"
        failureReason(trustAll = false) shouldNotContain "No server host"
      } finally {
        target.stop(0)
      }
    }

    // A trust store vouches for the certificate's CA, not for a host the certificate doesn't name.
    "fetchScrapeUrl should refuse an HTTPS target whose certificate names another host, though its CA is trusted" {
      val target = httpsTarget()
      try {
        val (storePath, storePassword) = createTempKeyStore(
          prefix = "agent-https-truststore-test",
          certPath = TestCerts.CA_CERT,
        )
        val mockAgent = createMockAgentWithPaths()
        val options = mockAgent.options
        every { options.httpsTrustStorePath } returns storePath
        every { options.httpsTrustStorePassword } returns storePassword
        val service = openService(mockAgent)
        mockAgent.pathManager.registerPath("metrics", "https://$LOOPBACK_HOST:${target.address.port}/metrics")

        val results = service.fetchScrapeUrl(scrapeRequest { path = "metrics" })

        results.srValidResponse.shouldBeFalse()
        results.srStatusCode shouldBe HttpStatusCode.ServiceUnavailable.value
        // Refused for the host name, not the chain, which the trust store vouches for.
        results.srFailureReason shouldContain "No server host"
      } finally {
        target.stop(0)
      }
    }

    "resolveHttpsTrustManager returns TrustAllX509TrustManager when trust-all is enabled" {
      AgentHttpService.resolveHttpsTrustManager(
        trustAllX509Certificates = true,
        trustStorePath = "",
        trustStorePassword = "",
      ) shouldBe TrustAllX509TrustManager
    }

    "resolveHttpsTrustManager prefers trust-all over a configured trust store" {
      val (path, password) = createTempKeyStore("agent-https-truststore-test")
      AgentHttpService.resolveHttpsTrustManager(
        trustAllX509Certificates = true,
        trustStorePath = path,
        trustStorePassword = password,
      ) shouldBe TrustAllX509TrustManager
    }

    "resolveHttpsTrustManager loads an X509TrustManager from a configured trust store" {
      val (path, password) = createTempKeyStore("agent-https-truststore-test")
      val tm =
        AgentHttpService.resolveHttpsTrustManager(
          trustAllX509Certificates = false,
          trustStorePath = path,
          trustStorePassword = password,
        )
      tm.shouldBeInstanceOf<X509TrustManager>()
      tm shouldNotBe TrustAllX509TrustManager
    }

    "resolveHttpsTrustManager returns null for the JDK default (no trust-all, empty path)" {
      AgentHttpService.resolveHttpsTrustManager(
        trustAllX509Certificates = false,
        trustStorePath = "",
        trustStorePassword = "",
      ).shouldBeNull()
    }

    // ==================== Task 5: content-type filter gate ====================

    "isFilterableContentType should accept the text formats and protobuf" {
      MetricFilter.isFilterableContentType("") shouldBe true
      MetricFilter.isFilterableContentType("text/plain") shouldBe true
      MetricFilter.isFilterableContentType("text/plain; version=0.0.4; charset=utf-8") shouldBe true
      MetricFilter.isFilterableContentType("TEXT/PLAIN") shouldBe true
      MetricFilter.isFilterableContentType("application/openmetrics-text; version=1.0.0") shouldBe true
      MetricFilter.isFilterableContentType(PrometheusProtobufWriter.CONTENT_TYPE) shouldBe true
    }

    "isFilterableContentType should reject other types" {
      MetricFilter.isFilterableContentType("application/octet-stream") shouldBe false
      MetricFilter.isFilterableContentType("text/html") shouldBe false
    }

    // The pure-function tests above pin isFilterableContentType's own truth table, but nothing exercised
    // the gate INSIDE MetricFilter.previewBytes: `!isFilterableContentType(contentType)` could be mutated to
    // `false && !isFilterableContentType(contentType)` -- permanently disabling the gate -- and every
    // existing test still passed. text/html is deliberately chosen over a binary content type: it is
    // valid UTF-8, which isolates this gate from the separate invalid-UTF-8 fail-open path (an HTML
    // error body is perfectly valid UTF-8, so with the gate disabled it would be line-filtered and
    // corrupted rather than passed through untouched).
    "content-type gate: a text/html response with a filter configured is passed through unfiltered" {
      val mockAgent = createMockAgentWithPaths(
        filterHocon =
        """{ path = "metrics", metricNameAllow = [], metricNameDeny = ["denied_metric"] }""",
      )
      // Content the deny rule would strip in its entirety if the gate let filtering run against it.
      val content =
        "<html><body>\n" +
          "# TYPE denied_metric counter\n" +
          "denied_metric 2\n" +
          "</body></html>\n"

      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondText(content, ContentType.Text.Html)
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 350L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = ""
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        results.srStatusCode shouldBe 200
        results.srValidResponse.shouldBeTrue()
        results.srContentAsText shouldBe content
        results.srContentAsText shouldContain "denied_metric"
      } finally {
        server.stop(0, 0)
      }
    }

    // ==================== Fix pass: filter/guard ordering properties ====================
    // These pin three load-bearing properties of a scrape's results that had zero coverage: the
    // maxContentLength guard in buildScrapeResults reads RAW bytes; zipped/srContentAsText/srContentAsZipped,
    // which scrapedResults builds, all read FILTERED bytes; and an unfiltered path is untouched.

    "Fix pass: maxContentLength guard evaluates raw bytes, not filtered bytes" {
      // maxContentLengthMBytes must be >= 1 (it's whole megabytes), so the read cap
      // (maxContentLength + 1 bytes, see buildScrapeResults) is >1MB here -- big enough that the
      // capped raw chunk actually contains real filterable content rather than a single truncated
      // byte. Deny every family with no blank lines in the payload, so the filtered result is the
      // empty string: if the guard were moved after filtering, or made to compare filteredBytes.size,
      // it would see ~0 bytes and never trip, even though the raw (capped) chunk is over the limit.
      val mockAgent =
        createMockAgentWithPaths(
          filterHocon = """{ path = "metrics", metricNameAllow = [], metricNameDeny = [".*"] }""",
          maxContentLengthMBytes = 1,
        )
      val maxContentLength = 1 * 1024 * 1024
      // 39 bytes/unit * 30_000 = 1_170_000 bytes, safely over the 1_048_576-byte limit so the
      // channel read is actually capped (not just reading the whole body under the limit).
      val rawContent = "# TYPE foo_denied counter\nfoo_denied 1\n".repeat(30_000)
      rawContent.encodeToByteArray().size shouldBeGreaterThan maxContentLength

      // respondTextWriter uses chunked transfer-encoding (no Content-Length header), so the
      // pre-read header guard is bypassed and the post-read raw-byte-size guard under test fires.
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondTextWriter(contentType = ContentType.Text.Plain) {
              write(rawContent)
            }
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 300L
          path = "metrics"
          accept = ""
          debugEnabled = true
          encodedQueryParams = ""
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        results.srStatusCode shouldBe HttpStatusCode.PayloadTooLarge.value
        results.srValidResponse.shouldBeFalse()
        results.srFailureReason shouldContain "Content size"
      } finally {
        server.stop(0, 0)
      }
    }

    "Fix pass: filtered path emits filtered content on the unzipped text path" {
      val mockAgent = createMockAgentWithPaths(
        filterHocon =
        """{ path = "metrics", metricNameAllow = [], metricNameDeny = ["denied_metric"] }""",
      )
      // minGzipSizeBytes stays at the createMockAgentWithPaths default (1_000_000), so this small
      // payload stays on the non-zipped text path -- srContentAsText is what's under test.
      val content =
        "# TYPE allowed_metric counter\nallowed_metric 1\n" +
          "# TYPE denied_metric counter\ndenied_metric 2\n"

      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondText(content, ContentType.Text.Plain)
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 301L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = ""
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        results.srStatusCode shouldBe 200
        results.srValidResponse.shouldBeTrue()
        results.srZipped.shouldBeFalse()
        results.srContentAsText shouldContain "allowed_metric"
        results.srContentAsText shouldNotContain "denied_metric"
      } finally {
        server.stop(0, 0)
      }
    }

    "Fix pass: filtered path emits filtered content on the zipped path (srContentAsZipped)" {
      // Distinct from the unzipped-path test above: zipped/srContentAsZipped is a separate
      // expression from srContentAsText, so it needs its own pin (see AgentHttpService.kt).
      val mockAgent = createMockAgentWithPaths(
        filterHocon =
        """{ path = "metrics", metricNameAllow = [], metricNameDeny = ["denied_metric"] }""",
      )
      val options = mockAgent.options
      every { options.minGzipSizeBytes } returns 100

      // The allowed block alone is already > 100 bytes, so zipped=true is driven by the FILTERED
      // size, independent of how much of the denied block also gets stripped out.
      val allowedBlock =
        "# TYPE allowed_metric counter\n" + (1..10).joinToString("") { "allowed_metric{i=\"$it\"} $it\n" }
      val deniedBlock = "# TYPE denied_metric counter\n" + "denied_metric 999\n".repeat(50)
      val content = allowedBlock + deniedBlock

      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondText(content, ContentType.Text.Plain)
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 302L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = ""
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        results.srStatusCode shouldBe 200
        results.srValidResponse.shouldBeTrue()
        results.srZipped.shouldBeTrue()

        val decoded = results.srContentAsZipped.unzip(1_000_000L).text
        decoded shouldContain "allowed_metric"
        decoded shouldNotContain "denied_metric"
      } finally {
        server.stop(0, 0)
      }
    }

    "Fix pass: a path with no filter passes the payload through byte-identical" {
      // Content that a filter would drop if one were configured for this path, but
      // createMockAgentWithPaths registers with filters = [], so pathContext.filter is null.
      val content = "# TYPE would_be_denied_metric counter\nwould_be_denied_metric 42\n"

      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondText(content, ContentType.Text.Plain)
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        val mockAgent = createMockAgentWithPaths()
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 303L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = ""
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        results.srStatusCode shouldBe 200
        results.srValidResponse.shouldBeTrue()
        results.srContentAsText shouldBe content
        results.srContentAsText shouldContain "would_be_denied_metric"
      } finally {
        server.stop(0, 0)
      }
    }

    // ==================== Fix pass: exercise the recording call site ====================
    // A relaxed mockk<Agent> never invokes a lambda parameter -- it just returns a default and
    // discards it -- so the prior suite's createMockAgent*() helpers left the agent.metrics { ... }
    // recording block in AgentHttpService.filtered as dead code: swapping the two
    // counters, swapping their label arguments, or inverting the bytes-saved arithmetic would all
    // still pass every test. This test drives a real filtered scrape with metrics wired through a
    // real AgentMetrics instance (see createMockAgentWithFilterAndMetrics) and asserts exact counts.

    "Fix pass: filtered scrape records filterLinesDropped and filterBytesSaved with launch_id and path labels" {
      val (mockAgent, metrics) = createMockAgentWithFilterAndMetrics(
        """{ path = "metrics", metricNameAllow = [], metricNameDeny = ["denied_metric"] }""",
      )

      // The denied family (its TYPE comment line plus both sample lines) is dropped in its entirety;
      // the allowed family survives untouched. expectedFilteredContent/expectedLinesDropped are
      // reasoned out independently from MetricFilter's family-scoped semantics (not obtained by
      // calling filterText), so the assertions below pin an expected value rather than merely
      // re-deriving whatever the production code happened to produce.
      val rawContent =
        "# TYPE allowed_metric counter\n" +
          "allowed_metric 1\n" +
          "# TYPE denied_metric counter\n" +
          "denied_metric 2\n" +
          "denied_metric 3\n"
      val expectedFilteredContent =
        "# TYPE allowed_metric counter\n" +
          "allowed_metric 1\n"
      val expectedLinesDropped = 3.0
      val expectedBytesSaved =
        (rawContent.encodeToByteArray().size - expectedFilteredContent.encodeToByteArray().size).toDouble()

      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            call.respondText(rawContent, ContentType.Text.Plain)
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val service = openService(mockAgent)

        mockAgent.pathManager.registerPath("metrics", "http://localhost:$port/metrics")

        val request = scrapeRequest {
          agentId = "agent-1"
          scrapeId = 304L
          path = "metrics"
          accept = ""
          debugEnabled = false
          encodedQueryParams = ""
          authHeader = ""
        }

        val results = service.fetchScrapeUrl(request)

        results.srStatusCode shouldBe 200
        results.srValidResponse.shouldBeTrue()
        results.srZipped.shouldBeFalse()
        results.srContentAsText shouldBe expectedFilteredContent

        metrics.filterLinesDropped.labelValues("test-launch-id", "metrics").get() shouldBe expectedLinesDropped
        metrics.filterBytesSaved.labelValues("test-launch-id", "metrics").get() shouldBe expectedBytesSaved
      } finally {
        server.stop(0, 0)
      }
    }

    // ==================== A body that isn't UTF-8 ====================

    // A filtered path's rules hold for a text body that isn't valid UTF-8, as one in Latin-1: the path stays up,
    // without the denied families, and with U+FFFD in place of each byte that isn't, whether the result goes plain or
    // gzipped.
    "a filtered path's body that isn't UTF-8 should reach the proxy filtered, as the proxy decodes it" {
      val body =
        """
          # TYPE kept gauge
          kept{city="Zürich"} 1
          # TYPE text_metric gauge
          text_metric{city="Zürich"} 2

        """.trimIndent().toByteArray(Charsets.ISO_8859_1)
      val kept = "# TYPE kept gauge\nkept{city=\"Z\uFFFDrich\"} 1\n"
      val (mockAgent, metrics) = createMockAgentWithFilterAndMetrics(DENY_TEXT_METRIC)
      val options = mockAgent.options
      for (minGzipSize in [1_000_000, 0]) {
        withClue("gzipped past $minGzipSize bytes") {
          every { options.minGzipSizeBytes } returns minGzipSize

          val results = scrapeOfEncoded(body, encoding = null, mockAgent = mockAgent)

          results.srStatusCode shouldBe 200
          results.srZipped shouldBe (minGzipSize == 0)
          val text =
            if (results.srZipped) gunzipToBytes(results.srContentAsZipped).decodeToString() else results.srContentAsText
          text shouldBe kept
        }
      }
      metrics.filterLinesDropped.labelValues("test-launch-id", "metrics").get() shouldBe 4.0
      val saved = 2.0 * (body.size - kept.encodeToByteArray().size)
      metrics.filterBytesSaved.labelValues("test-launch-id", "metrics").get() shouldBe saved
    }

    // U+FFFD takes 3 bytes, so a body of which the filter drops nothing comes out larger than it went in. Counted as
    // bytes saved, the difference is below zero, which the counter refuses by throwing, and the scrape was a 503.
    "a filtered path's body that isn't UTF-8 should be served though the filter drops none of it" {
      val (mockAgent, metrics) = createMockAgentWithFilterAndMetrics(DENY_TEXT_METRIC)

      val results = scrapeOfEncoded("kept{city=\"Zürich\"} 1\n".toByteArray(Charsets.ISO_8859_1), null, mockAgent)

      results.srStatusCode shouldBe 200
      results.srContentAsText shouldBe "kept{city=\"Z\uFFFDrich\"} 1\n"
      metrics.filterBytesSaved.labelValues("test-launch-id", "metrics").get() shouldBe 0.0
    }

    // ==================== A target's Content-Encoding ====================

    // Prometheus unzips a target's gzipped answer, which some targets send though the agent asks for none. Sent on as
    // it was, the body was bytes Prometheus can't read, a filter found no family to drop in it, and the sizes shown
    // were the gzipped body's.
    "a target's gzipped body should be unzipped before the path's filter and the sizes see it" {
      val (mockAgent, metrics) = createMockAgentWithFilterAndMetrics(DENY_TEXT_METRIC)
      val body = "kept 1\n# TYPE text_metric gauge\ntext_metric 2\n"

      val results = scrapeOfEncoded(body.zip(), "gzip", mockAgent)

      results.srStatusCode shouldBe 200
      results.srContentAsText shouldBe "kept 1\n"
      results.rawSize shouldBe body.length
      results.filteredSize shouldBe "kept 1\n".length
      metrics.filterLinesDropped.labelValues("test-launch-id", "metrics").get() shouldBe 2.0
    }

    "a gzipped protobuf body should reach the proxy as the target wrote it" {
      val body = Random(1).nextBytes(500)

      val results = scrapeOfEncoded(body.zip(), "gzip", contentType = protobufType)

      results.srZipped.shouldBeTrue()
      gunzipToBytes(results.srContentAsZipped) shouldBe body
      results.rawSize shouldBe body.size
    }

    // A target can mark plain text with an encoding it doesn't have, its charset for one. Prometheus reads that, and so
    // did the agent.
    "a plain body marked with an encoding should be served as it is" {
      for (encoding in ["gzip", "utf-8", "identity", "deflate", ""]) {
        withClue(encoding) {
          val results = scrapeOfEncoded("up{city=\"Zürich\"} 1\n".encodeToByteArray(), encoding)

          results.srStatusCode shouldBe 200
          results.srContentAsText shouldBe "up{city=\"Zürich\"} 1\n"
        }
      }
    }

    "a body in an encoding the agent can't undo, or gzipped and damaged, should fail the scrape and say so" {
      val deflated =
        ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(CUT_BODY.encodeToByteArray()) } }
      val damaged = CUT_BODY.zip().let { it.copyOf(it.size - 12) }
      val cannotUndo = "The agent can't undo the Content-Encoding of the target's body: deflate"
      val failures =
        [
          Triple(deflated.toByteArray(), "deflate", cannotUndo),
          Triple(damaged, "gzip", "The target's gzipped body can't be unzipped"),
        ]
      for ((body, encoding, why) in failures) {
        withClue(encoding) {
          val results = scrapeOfEncoded(body, encoding)

          results.srStatusCode shouldBe HttpStatusCode.ServiceUnavailable.value
          results.srFailureReason shouldContain why
        }
      }
    }

    // The limit holds for the unzipped body too, which can be a thousand times the gzipped one's size.
    "a gzipped body past maxContentLengthMBytes once unzipped should be refused as too large" {
      val mockAgent = createMockAgentWithPaths(maxContentLengthMBytes = 1)
      val limit = 1024 * 1024

      val whole = scrapeOfEncoded(ByteArray(limit) { '\n'.code.toByte() }.zip(), "gzip", mockAgent)
      whole.srStatusCode shouldBe 200
      whole.rawSize shouldBe limit

      val over = scrapeOfEncoded(ByteArray(limit + 1) { '\n'.code.toByte() }.zip(), "gzip", mockAgent)
      over.srStatusCode shouldBe HttpStatusCode.PayloadTooLarge.value
      over.srFailureReason shouldContain "Unzipped content size exceeds maximum allowed size"
      over.srContentAsText shouldBe ""
    }
  }

  private companion object {
    // What a cut-short target sends of its body: whole lines, so the part is a body Prometheus could parse
    val CUT_BODY = "cut_metric 1\n".repeat(10)

    // How many times the chunked case is scraped: the unfixed read came back with no error only when the connection
    // dropped between two of its reads
    const val CUT_BODY_SCRAPES = 40

    const val DENY_TEXT_METRIC =
      """{ path = "metrics", metricNameAllow = [], metricNameDeny = ["text_metric"] }"""

    // A path with no filter, and one with a filter whose URL asks for debug itself
    const val UNFILTERED_PATH = "unfiltered"
    const val DEBUG_PATH = "debug_metrics"
    const val DENY_ON_DEBUG_PATH =
      """{ path = "$DEBUG_PATH", metricNameAllow = [], metricNameDeny = ["text_metric"] }"""
  }
}

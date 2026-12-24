@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import io.kotest.assertions.nondeterministic.continually
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.nondeterministic.eventuallyConfig
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldNotContainAnyOf
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.prometheus.Proxy
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.TestCerts.CA_CERT
import io.prometheus.common.TestCerts.CLIENT_CERT
import io.prometheus.common.TestCerts.CLIENT_KEY
import io.prometheus.common.TestCerts.SERVER_AUTHORITY
import io.prometheus.common.TestCerts.SERVER_CERT
import io.prometheus.common.TestCerts.SERVER_KEY
import io.prometheus.common.TestCerts.base64
import io.prometheus.common.TestCerts.read
import io.prometheus.common.TestPorts
import io.prometheus.common.captureLogs
import io.prometheus.harness.support.AgentEndedException
import io.prometheus.harness.support.AgentSettings
import io.prometheus.harness.support.AgentUnderTest
import io.prometheus.harness.support.ReverseProxyStandIn
import io.prometheus.harness.support.TestUtils.ownerOf
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.TestUtils.stopAll
import io.prometheus.harness.support.TestUtils.withTeardown
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.proxy.ProxyServiceImpl
import io.prometheus.proxy.RemovalReason
import io.prometheus.proxy.ScrapeHeaders.Companion.SCRAPE_TIMEOUT_HEADER
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

// What docs/AGENT_PROTOCOL.md asks of an agent, whatever its language, checked against a real proxy over Netty. It runs
// the JVM's agent, which proves the suite, unless -PconformanceAgent names a program that wraps another
// (AgentUnderTest). A case therefore sees the agent only as the proxy and Prometheus do, and waits long enough for one
// that keeps the agent's default timings: 3 seconds before a reconnect, 5 of quiet before a heartbeat, and 10 before
// a refused path's first retry.
class AgentConformanceTest : StringSpec() {
  init {
    "an agent should register itself and its paths, and answer a scrape with what the path serves" {
      conformance {
        val proxy = proxy()
        agent(AgentSettings(PROXY, name = "orders", bodies = SMALL_METRICS, labels = mapOf("team" to """a "b" é""")))

        scrapeEventually(SMALL) shouldBe SMALL_BODY
        val path = proxy.pathManager.getAgentContextInfo(SMALL).shouldNotBeNull()
        path.labels.toString() shouldBe """{"team":"a \"b\" é"}"""
        path.isConsolidated shouldBe false
        val context = path.agentContexts.single()
        context.agentName shouldBe "orders"
        context.launchId.shouldNotBeBlank()
        context.hostName.shouldNotBeBlank()
        context.proxyEndpoints shouldBe [PROXY]
        context.currentEndpointIndex shouldBe 0

        val response = scrape(SMALL)
        response.headers[HttpHeaders.ContentType].shouldNotBeNull() shouldContain "text/plain"
      }
    }

    // Sizes on each side of the two thresholds: 512 bytes, over which a body is gzipped, and 32 KB gzipped, from which
    // it's sent in chunks. The proxy checks each chunk's count and checksum, and the summary's, and answers a 502 to a
    // transfer that fails one.
    "a body of any size should arrive byte for byte, one large once gzipped in chunks" {
      conformance {
        val bodies =
          [
            "empty" to "",
            "plain" to metricsOf(300),
            "zipped" to metricsOf(20_000),
            "chunked" to metricsOf(400_000),
            "many_chunks" to metricsOf(3_000_000),
          ]
        proxy()
        val transfers =
          captureLogs<ProxyServiceImpl>(Level.DEBUG) {
            agent(AgentSettings(PROXY, bodies = bodies.toMap()))
            bodies.forEach { (path, body) ->
              withClue(path) { scrapeEventually(path) shouldBe body }
            }
          }.mapNotNull { SUMMARY.find(it.formattedMessage)?.groupValues?.get(1)?.toInt() }

        val expected = bodies.map { (_, body) -> gzippedSize(body) }.filter { it >= CHUNK_BYTES }
        expected.size shouldBe 2
        // An agent may cut its chunks smaller than 32 KB, and each implementation's gzip gives its own size, so the
        // counts are checked only to be several
        transfers.size shouldBe expected.size
        transfers.forEach { it shouldBeGreaterThan 2 }
      }
    }

    "scrapes in flight at once should each get their own path's body" {
      conformance {
        val bodies = (1..4).associate { "path_$it" to metricsOf(300_000, seed = it) }
        proxy()
        agent(AgentSettings(PROXY, bodies = bodies))
        bodies.forEach { (path, body) -> scrapeEventually(path) shouldBe body }

        coroutineScope {
          val answers = (1..5).flatMap { bodies.keys }.map { path -> async { path to scrape(path).bodyAsText() } }
          answers.awaitAll().forEach { (path, body) -> withClue(path) { (body == bodies[path]) shouldBe true } }
        }
      }
    }

    "a path should be told which metrics the scrape names, and never offered protobuf, which can't be merged" {
      conformance {
        proxy()
        agent(AgentSettings(PROXY, echoPath = "echo"))
        scrapeEventually("echo")

        val accept = "application/vnd.google.protobuf;proto=io.prometheus.client.MetricFamily;q=0.6,$TEXT_ACCEPT"
        val asked = scrape("echo", accept, names = ["b_metric", "a metric&c"]).bodyAsText()
        asked shouldContain "names=\"a metric&c,b_metric\""
        asked shouldContain "text/plain"
        asked shouldContain "application/openmetrics-text"
        asked shouldNotContain "protobuf"
      }
    }

    "a path too slow for its scrape should time out alone, at the scrape's deadline" {
      conformance {
        val proxy = proxy()
        agent(AgentSettings(PROXY, bodies = SMALL_METRICS, slowPath = "slow"))
        scrapeEventually(SMALL)
        val agentId = proxy.ownerOf(SMALL)

        coroutineScope {
          val started = TimeSource.Monotonic.markNow()
          val slow = async { scrape("slow", timeoutSecs = 2) }
          delay(0.5.seconds)
          scrape(SMALL).bodyAsText() shouldBe SMALL_BODY
          slow.isCompleted shouldBe false
          slow.await().status shouldBe HttpStatusCode.RequestTimeout
          started.elapsedNow() shouldBeLessThan 5.seconds
        }

        // The abandoned call may still be under way: the path goes on failing, but holds nothing up, however many
        // scrapes an agent runs at once
        repeat(5) { scrape("slow", timeoutSecs = 1).status.value shouldBeGreaterThan 399 }
        scrape(SMALL).bodyAsText() shouldBe SMALL_BODY
        proxy.ownerOf(SMALL) shouldBe agentId
      }
    }

    "a path that can't be collected, or is too large, should fail its own scrape and leave the agent connected" {
      conformance {
        val proxy = proxy()
        val huge = "# ${"x".repeat(98)}\n".repeat(110_000)
        agent(AgentSettings(PROXY, bodies = SMALL_METRICS + ("huge" to huge), failingPath = "failing"))
        scrapeEventually(SMALL)
        val agentId = proxy.ownerOf(SMALL)

        scrape("failing").status shouldBe HttpStatusCode.ServiceUnavailable
        scrape("huge").status shouldBe HttpStatusCode.PayloadTooLarge
        scrape(SMALL).bodyAsText() shouldBe SMALL_BODY
        proxy.ownerOf(SMALL) shouldBe agentId
      }
    }

    "an agent should connect again to a proxy that restarts" {
      conformance {
        val first = proxy()
        agent(AgentSettings(PROXY, bodies = SMALL_METRICS))
        scrapeEventually(SMALL)

        stopAll(first)
        // Long enough for an attempt to fail
        delay(4.seconds)
        proxy()
        scrapeEventually(SMALL) shouldBe SMALL_BODY
      }
    }

    "an agent the proxy evicts should connect again, and serve its paths" {
      conformance {
        val proxy = proxy()
        agent(AgentSettings(PROXY, bodies = SMALL_METRICS))
        scrapeEventually(SMALL)

        val evicted = proxy.ownerOf(SMALL).shouldNotBeNull()
        proxy.removeAgentContext(evicted, RemovalReason.EVICTION)
        scrapeEventually(SMALL) shouldBe SMALL_BODY
        proxy.ownerOf(SMALL) shouldNotBe evicted
      }
    }

    // No stream keepalives, so only its heartbeats keep the proxy from evicting the agent
    "an idle agent should send heartbeats, which keep it from being evicted" {
      conformance {
        val proxy =
          proxy(
            "-Dproxy.internal.streamKeepAliveSecs=0",
            "-Dproxy.internal.staleAgentCheckEnabled=true",
            "-Dproxy.internal.staleAgentCheckPauseSecs=1",
            "-Dproxy.internal.maxAgentInactivitySecs=7",
          )
        agent(AgentSettings(PROXY, bodies = SMALL_METRICS))
        scrapeEventually(SMALL)

        val agentId = proxy.ownerOf(SMALL).shouldNotBeNull()
        continually(12.seconds) { proxy.ownerOf(SMALL) shouldBe agentId }
      }
    }

    "an agent should fail over through its proxies in order, and start from the first when a connection drops" {
      conformance {
        val first = proxy()
        val second = proxy(httpPort = BACKUP_HTTP_PORT, grpcPort = BACKUP_GRPC_PORT)
        agent(AgentSettings("$PROXY,$BACKUP_PROXY", bodies = SMALL_METRICS))
        scrapeEventually(SMALL) shouldBe SMALL_BODY
        second.pathManager.getAgentContextInfo(SMALL).shouldBeNull()

        stopAll(first)
        scrapeEventually(SMALL, httpPort = BACKUP_HTTP_PORT) shouldBe SMALL_BODY
        val onBackup = second.pathManager.getAgentContextInfo(SMALL).shouldNotBeNull().agentContexts.single()
        onBackup.currentEndpointIndex shouldBe 1
        onBackup.proxyEndpoints shouldBe [PROXY, BACKUP_PROXY]

        // The first is back, and the agent goes to it only once it loses the second
        val firstAgain = proxy()
        continually(4.seconds) { firstAgain.ownerOf(SMALL).shouldBeNull() }
        val dropped = second.ownerOf(SMALL).shouldNotBeNull()
        second.removeAgentContext(dropped, RemovalReason.EVICTION)
        scrapeEventually(SMALL) shouldBe SMALL_BODY
      }
    }

    "an agent should send its token, and one whose token is refused should keep trying until it's taken" {
      conformance {
        val refusing = proxy("--agent_token", "another-token")
        agent(AgentSettings(PROXY, bodies = SMALL_METRICS, token = "the-token"))
        continually(5.seconds) { refusing.ownerOf(SMALL).shouldBeNull() }

        stopAll(refusing)
        proxy("--agent_token", "the-token")
        scrapeEventually(SMALL) shouldBe SMALL_BODY
      }
    }

    "an agent should connect over TLS, checking the proxy's certificate" {
      conformance {
        proxy(*SERVER_TLS)
        val settings =
          AgentSettings(PROXY, bodies = SMALL_METRICS, trustPem = read(CA_CERT), authority = SERVER_AUTHORITY)
        agent(settings)
        scrapeEventually(SMALL) shouldBe SMALL_BODY
      }
    }

    "an agent should refuse a proxy whose certificate names another host" {
      conformance {
        val proxy = proxy(*SERVER_TLS)
        agent(
          AgentSettings(
            PROXY,
            bodies = SMALL_METRICS,
            trustPem = read(CA_CERT),
            authority = "proxy.example.org",
          ),
        )
        continually(5.seconds) { proxy.ownerOf(SMALL).shouldBeNull() }
      }
    }

    "an agent should present its certificate to a proxy that asks for one" {
      conformance {
        proxy(*SERVER_TLS, "-Dproxy.tls.trustCertCollectionPem=${base64(CA_CERT)}")
        agent(
          AgentSettings(
            PROXY,
            bodies = SMALL_METRICS,
            trustPem = read(CA_CERT),
            authority = SERVER_AUTHORITY,
            clientCert = File(CLIENT_CERT),
            clientKey = File(CLIENT_KEY),
          ),
        )
        scrapeEventually(SMALL) shouldBe SMALL_BODY
      }
    }

    // path-retry.conf's identities: team_a may register shared_* and a_*, team_b shared_* and b_*
    "a path another agent holds should be retried until it's free, and one the agent may not register tried once" {
      conformance {
        val proxy = proxy(configArgs = ["--config", "config/test-configs/path-retry.conf"])
        // The proxy logs a denial at WARN once a minute, and each other at DEBUG
        val proxyLog =
          captureLogs<ProxyServiceImpl>(Level.DEBUG) {
            val holder =
              agent(AgentSettings(PROXY, name = "holder", bodies = mapOf(SHARED to "held 1\n"), token = "team-a-token"))
            scrapeEventually(SHARED) shouldBe "held 1\n"

            val waiting = mapOf(SHARED to "freed 1\n", "b_metrics" to SMALL_BODY, DENIED to SMALL_BODY)
            agent(AgentSettings(PROXY, name = "waiting", bodies = waiting, token = "team-b-token"))
            scrapeEventually("b_metrics") shouldBe SMALL_BODY
            scrape(SHARED).bodyAsText() shouldBe "held 1\n"
            val agentId = proxy.ownerOf("b_metrics")

            withContext(Dispatchers.IO) { holder.stop() }
            scrapeEventually(SHARED) shouldBe "freed 1\n"
            // Registered by the retry, on the connection that was refused it, which goes on
            continually(3.seconds) { proxy.ownerOf(SHARED) shouldBe agentId }
          }
        proxyLog.countOf("denied registration of path /$DENIED") shouldBe 1
      }
    }

    "agents in consolidated mode should share a path, which the one left goes on serving" {
      conformance {
        val proxy = proxy()
        val settings = AgentSettings(PROXY, consolidated = true)
        agent(settings.copy(name = "one", bodies = mapOf(SMALL to "from_one 1\n")))
        val two = agent(settings.copy(name = "two", bodies = mapOf(SMALL to "from_two 1\n")))
        awaiting {
          val body = scrape(SMALL).bodyAsText()
          body shouldContain "from_one 1"
          body shouldContain "from_two 1"
        }
        proxy.pathManager.getAgentContextInfo(SMALL).shouldNotBeNull().isConsolidated shouldBe true

        withContext(Dispatchers.IO) { two.stop() }
        eventually(PROMPTLY) { scrape(SMALL).bodyAsText().trim() shouldBe "from_one 1" }
      }
    }

    "an agent that stops should leave the proxy at once, and one with no proxy to reach should stop as promptly" {
      conformance {
        val proxy = proxy()
        val agent = agent(AgentSettings(PROXY, bodies = SMALL_METRICS))
        scrapeEventually(SMALL)
        withContext(Dispatchers.IO) { agent.stop() }
        eventually(PROMPTLY) { scrape(SMALL).status shouldBe HttpStatusCode.NotFound }

        stopAll(proxy)
        val alone = agent(AgentSettings(PROXY, bodies = SMALL_METRICS))
        delay(2.seconds)
        val stopping = TimeSource.Monotonic.markNow()
        withContext(Dispatchers.IO) { alone.stop() }
        stopping.elapsedNow() shouldBeLessThan PROMPTLY
      }
    }

    "an agent should connect with the transport filter disabled, taking its ID from the answer" {
      conformance {
        val proxy = proxy("--tf_disabled")
        val large = metricsOf(400_000)
        agent(
          AgentSettings(PROXY, bodies = SMALL_METRICS + ("large" to large), transportFilterDisabled = true),
        )
        scrapeEventually(SMALL) shouldBe SMALL_BODY
        scrapeEventually("large") shouldBe large

        val evicted = proxy.ownerOf(SMALL).shouldNotBeNull()
        proxy.removeAgentContext(evicted, RemovalReason.EVICTION)
        scrapeEventually(SMALL) shouldBe SMALL_BODY
      }
    }

    // The proxy's keepalives keep the request stream open, and the agent's its two response streams
    "an idle agent should keep its streams open through a reverse proxy that ends quiet ones" {
      conformance {
        val proxy = proxy("--tf_disabled", "-Dproxy.internal.streamKeepAliveSecs=1")
        ReverseProxyStandIn(REVERSE_PROXY_PORT, GRPC_PORT, idleTimeout = 3.seconds).use { reverseProxy ->
          val large = metricsOf(400_000)
          agent(
            AgentSettings(
              "localhost:$REVERSE_PROXY_PORT",
              bodies = SMALL_METRICS + ("large" to large),
              transportFilterDisabled = true,
            ),
          )
          scrapeEventually(SMALL) shouldBe SMALL_BODY
          val agentId = proxy.ownerOf(SMALL).shouldNotBeNull()

          continually(10.seconds) { proxy.ownerOf(SMALL) shouldBe agentId }
          reverseProxy.endedForQuiet shouldNotContainAnyOf STREAMS
          RESPONSE_STREAMS.forEach { withClue(it) { reverseProxy.sentByAgent(it) shouldBeGreaterThan 3 } }
          scrape(SMALL).bodyAsText() shouldBe SMALL_BODY
          scrape("large").bodyAsText() shouldBe large
          proxy.ownerOf(SMALL) shouldBe agentId
        }
      }
    }

    "an agent should connect again when any of its streams ends" {
      conformance {
        val proxy = proxy("--tf_disabled")
        ReverseProxyStandIn(REVERSE_PROXY_PORT, GRPC_PORT).use { reverseProxy ->
          agent(
            AgentSettings(
              "localhost:$REVERSE_PROXY_PORT",
              bodies = SMALL_METRICS,
              transportFilterDisabled = true,
            ),
          )
          STREAMS.forEach { stream ->
            withClue(stream) {
              scrapeEventually(SMALL) shouldBe SMALL_BODY
              val agentId = proxy.ownerOf(SMALL).shouldNotBeNull()
              eventually(PROMPTLY) { reverseProxy.end(stream) shouldBe 1 }
              awaiting { proxy.ownerOf(SMALL).shouldNotBeNull() shouldNotBe agentId }
            }
          }
          scrapeEventually(SMALL) shouldBe SMALL_BODY
        }
      }
    }
  }

  // Runs [block] with a fresh case, then stops the agents and proxies it started. A failure names the agents' logs.
  private suspend fun conformance(block: suspend Case.() -> Unit) {
    PrometheusRegistry.defaultRegistry.clear()
    HttpClient(CIO).use { client ->
      val case = Case(client)
      withTeardown({ case.stop() }) {
        withClue({ "The agents' logs: ${case.logs}" }) { case.block() }
      }
    }
  }

  private class Case(
    private val client: HttpClient,
  ) {
    private val proxies = mutableListOf<Proxy>()
    private val agents = mutableListOf<AgentUnderTest>()

    val logs: List<String> get() = agents.map { it.log }

    fun proxy(
      vararg args: String,
      httpPort: Int = HTTP_PORT,
      grpcPort: Int = GRPC_PORT,
      configArgs: List<String> = HarnessConstants.CONFIG_ARG,
    ): Proxy =
      startProxy(args = ["--agent_port", "$grpcPort"] + args, proxyPort = httpPort, configArgs = configArgs)
        .also { proxies += it }

    fun agent(settings: AgentSettings): AgentUnderTest = AgentUnderTest.start(settings).also { agents += it }

    suspend fun scrape(
      path: String,
      accept: String = TEXT_ACCEPT,
      names: List<String> = [],
      timeoutSecs: Int? = null,
      httpPort: Int = HTTP_PORT,
    ): HttpResponse =
      client.get("http://$LOOPBACK_HOST:$httpPort/$path") {
        header(HttpHeaders.Accept, accept)
        names.forEach { parameter("name[]", it) }
        timeoutSecs?.also { header(SCRAPE_TIMEOUT_HEADER, it) }
      }

    // Waits for [block] to pass, as long as an agent at its default timings may take, or until one has ended
    suspend fun <T> awaiting(block: suspend () -> T): T =
      eventually(UNLESS_ENDED) {
        agents.forEach { it.checkRunning() }
        block()
      }

    // The body of the first scrape of [path] that succeeds, as UTF-8
    suspend fun scrapeEventually(
      path: String,
      httpPort: Int = HTTP_PORT,
    ): String =
      awaiting {
        val response = scrape(path, httpPort = httpPort)
        response.status shouldBe HttpStatusCode.OK
        response.bodyAsBytes().decodeToString()
      }

    // Each agent's stop is tried, then the proxies', whatever another's did; the first failure is thrown
    suspend fun stop() {
      val failures = withContext(Dispatchers.IO) { agents.mapNotNull { runCatching { it.stop() }.exceptionOrNull() } }
      stopAll(*proxies.toTypedArray())
      failures.firstOrNull()?.let { throw it }
    }
  }

  private fun List<ILoggingEvent>.countOf(text: String): Int = count { text in it.formattedMessage }

  companion object {
    private const val HTTP_PORT = TestPorts.CONFORMANCE_HTTP_PORT
    private const val GRPC_PORT = TestPorts.CONFORMANCE_GRPC_PORT
    private const val BACKUP_HTTP_PORT = TestPorts.CONFORMANCE_BACKUP_HTTP_PORT
    private const val BACKUP_GRPC_PORT = TestPorts.CONFORMANCE_BACKUP_GRPC_PORT
    private const val REVERSE_PROXY_PORT = TestPorts.CONFORMANCE_REVERSE_PROXY_PORT

    private const val PROXY = "localhost:$GRPC_PORT"
    private const val BACKUP_PROXY = "localhost:$BACKUP_GRPC_PORT"

    private const val SMALL = "small_metrics"
    private const val SMALL_BODY = "# TYPE small_metric gauge\nsmall_metric{city=\"Zürich\"} 1\n"
    private val SMALL_METRICS = mapOf(SMALL to SMALL_BODY)
    private const val SHARED = "shared_metrics"
    private const val DENIED = "a_metrics"
    private const val TEXT_ACCEPT = "application/openmetrics-text;version=1.0.0;q=0.5,text/plain;version=0.0.4;q=0.3"

    private val SERVER_TLS =
      arrayOf(
        "-Dproxy.tls.certChainPem=${base64(SERVER_CERT)}",
        "-Dproxy.tls.privateKeyPem=${base64(SERVER_KEY)}",
      )

    private val RESPONSE_STREAMS = ["writeResponsesToProxy", "writeChunkedResponsesToProxy"]
    private val STREAMS = ["readRequestsFromProxy"] + RESPONSE_STREAMS

    private val PROMPTLY = 5.seconds

    // Long enough for an agent at its default timings to reconnect, or to retry a refused path three times
    private val UNLESS_ENDED =
      eventuallyConfig {
        duration = 60.seconds
        shortCircuit = { it is AgentEndedException }
      }

    private const val CHUNK_BYTES = 32 * 1024
    private val SUMMARY = Regex("Reading summary chunkCount: (\\d+)")

    // About [bytes] of metrics whose values are random, so gzip leaves about a third of them
    private fun metricsOf(
      bytes: Int,
      seed: Int = 1,
    ): String {
      val random = Random(seed)
      return buildString {
        append("# TYPE load_metric gauge\n")
        while (length < bytes) append("load_metric{id=\"").append(random.nextLong()).append("\"} 1\n")
      }
    }

    private fun gzippedSize(text: String): Int {
      val out = ByteArrayOutputStream()
      GZIPOutputStream(out).use { it.write(text.toByteArray()) }
      return out.size()
    }
  }
}

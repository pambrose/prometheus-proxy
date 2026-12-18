@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness.support

import com.pambrose.common.dsl.KtorDsl
import com.pambrose.common.dsl.blockingGet
import com.pambrose.common.dsl.KtorDsl.get
import com.pambrose.common.dsl.KtorDsl.httpClient
import com.pambrose.common.dsl.KtorDsl.withHttpClient
import ch.qos.logback.classic.Level
import com.pambrose.common.util.random
import com.pambrose.common.util.zip
import com.google.common.collect.Maps.newConcurrentMap
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType.Text
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.util.getOrFail
import io.prometheus.common.TestPorts.HARNESS_CHUNKED_TARGET_PORT
import io.prometheus.common.TestPorts.HARNESS_TIMEOUT_TARGET_PORT
import io.prometheus.Agent
import io.prometheus.agent.AgentPathManager
import io.prometheus.agent.RequestFailureException
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.TestPorts
import io.prometheus.common.captureLogs
import io.prometheus.common.startAndAwaitReady
import io.prometheus.proxy.ProxyServiceImpl
import io.prometheus.proxy.ScrapeHeaders
import io.prometheus.harness.HarnessConstants.HARNESS_CONFIG
import io.prometheus.harness.HarnessConstants.MAX_DELAY_MILLIS
import io.prometheus.harness.HarnessConstants.MIN_DELAY_MILLIS
import io.prometheus.harness.support.TestUtils.withTeardown
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.newFixedThreadPoolContext
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.concurrent.atomics.plusAssign
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

data class ProxyCallTestArgs(
  val agent: Agent,
  val proxyPort: Int,
  val httpServerCount: Int = HARNESS_CONFIG.httpServerCount,
  val pathCount: Int = HARNESS_CONFIG.pathCount,
  val sequentialQueryCount: Int = HARNESS_CONFIG.sequentialQueryCount,
  val parallelQueryCount: Int = HARNESS_CONFIG.parallelQueryCount,
  val proxyCallTimeoutSecs: Int = HARNESS_CONFIG.proxyCallTimeoutSecs,
  val startPort: Int = TestPorts.HARNESS_DEFAULT_START_PORT,
  val caller: String,
)

internal object HarnessTests {
  private val logger = logger {}
  private val contentMap = java.util.concurrent.ConcurrentHashMap<Int, String>()

  private val SERVER_STOP_GRACE_MS = 250.milliseconds.inWholeMilliseconds
  private val SERVER_STOP_TIMEOUT_MS = 1.seconds.inWholeMilliseconds

  // chunkedScrapeTest's target: 1,000 lines, about 39 KB, which gzip to about 6 KB.
  private const val CHUNKED_LINE_COUNT = 1_000
  private const val CHUNKED = "chunked"
  private const val SUMMARY_PREFIX = "Reading summary "

  // concurrentScrapeTest's scrapes, all in flight at once, which the agent's concurrentClients must allow, and the
  // lines of each target's body, about 9 KB, which gzip to several of the specs' 1 KB chunks.
  internal const val CONCURRENT_SCRAPES = 4
  private const val CONCURRENT_LINE_COUNT = 200
  private val CONCURRENT_ARRIVAL_TIMEOUT = 10.seconds

  // Poll the loopback port until it accepts a TCP connection. CIO's embeddedServer.start() returns once the port is
  // bound, so this is a check rather than a wait: a server that never answers fails here, naming the port, as
  // awaitPortFree does, rather than letting the test fail later on a refused scrape.
  internal suspend fun awaitPortReady(
    port: Int,
    timeout: kotlin.time.Duration = 5.seconds,
  ) {
    val deadline = TimeSource.Monotonic.markNow() + timeout
    while (deadline.hasNotPassedNow()) {
      try {
        java.net.Socket().use { socket ->
          socket.connect(java.net.InetSocketAddress("localhost", port), 250)
          return
        }
      } catch (_: Exception) {
        delay(25.milliseconds)
      }
    }
    error("Port $port not ready after $timeout")
  }

  suspend fun timeoutTest(
    pathManager: AgentPathManager,
    caller: String,
    proxyPort: Int,
    agentPort: Int = HARNESS_TIMEOUT_TARGET_PORT,
    agentPath: String = "agent-timeout",
    proxyPath: String = "proxy-timeout",
  ) {
    logger.debug { "Calling timeoutTest() from $caller" }

    val httpServer =
      embeddedServer(CIO, port = agentPort) {
        routing {
          get("/$agentPath") {
            delay(60.seconds)
            call.respondText("This is never reached", Text.Plain.withCharset(Charsets.UTF_8))
            error("This should not be reached")
          }
        }
      }

    logger.info { "Starting httpServer" }
    httpServer.start()

    // Inside the try: awaitPortReady fails when the server never answers, and the finally must still stop it, or it
    // holds the port for the rest of the JVM.
    try {
      awaitPortReady(agentPort)
      pathManager.registerPath("/$proxyPath", "$agentPort/$agentPath".withPrefix())

      // Unregistered however the scrape ends, so a failed assertion doesn't leave the path for the cases after it.
      withTeardown({ pathManager.unregisterPath("/$proxyPath") }) {
        // The client's scrape timeout stops the scrape at a second, where the agent's own scrapeTimeoutSecs took three.
        KtorDsl.blockingGet(
          url = "$proxyPort/$proxyPath".withPrefix(),
          setUp = { header(ScrapeHeaders.SCRAPE_TIMEOUT_HEADER, "1") },
        ) { response ->
          response.status shouldBe HttpStatusCode.RequestTimeout
        }
      }
    } finally {
      logger.info { "Stopping httpServer" }
      httpServer.stop(SERVER_STOP_GRACE_MS, SERVER_STOP_TIMEOUT_MS)
    }
  }

  // November #41: startAgent's chunk size never took effect, so the specs that set one ran at the default 32 KB, and
  // only proxyCallTest's largest target, about 250 KB gzipped, was ever chunked. This target gzips to about 6 KB:
  // several chunks at the 1 KB those specs set, and none at the default. The proxy must reassemble it from as many
  // chunks as the agent's chunk size cuts it into, and the client must get it intact; with metrics on, the agent must
  // count one chunked result.
  suspend fun chunkedScrapeTest(
    agent: Agent,
    proxyPort: Int,
    caller: String,
    agentPort: Int = HARNESS_CHUNKED_TARGET_PORT,
    agentPath: String = "agent-chunked",
    proxyPath: String = "proxy-chunked",
  ) {
    logger.debug { "Calling chunkedScrapeTest() from $caller" }

    // Each line differs, so gzip leaves several chunks' worth.
    val content =
      buildString { repeat(CHUNKED_LINE_COUNT) { append("chunked_test_metric{index=\"$it\"} ${it * it}\n") } }
    // What the agent sends: the body gzipped as AgentHttpService gzips it, cut into chunks of chunkContentSizeBytes.
    val zippedSize = content.encodeToByteArray().zip().size
    val chunkSize = agent.options.chunkContentSizeBytes
    val chunkCount = (zippedSize + chunkSize - 1) / chunkSize
    val chunkedCount = { agent.metrics.scrapeResultCount.labelValues(agent.launchId, CHUNKED).get() }

    val httpServer =
      embeddedServer(CIO, port = agentPort) {
        routing {
          get("/$agentPath") {
            call.respondText(content, Text.Plain.withCharset(Charsets.UTF_8))
          }
        }
      }

    httpServer.start()

    try {
      awaitPortReady(agentPort)
      agent.pathManager.registerPath("/$proxyPath", "$agentPort/$agentPath".withPrefix())
      withTeardown({ agent.pathManager.unregisterPath("/$proxyPath") }) {
        val chunkedBefore = if (agent.isMetricsEnabled) chunkedCount() else 0.0

        // The proxy logs the summary of each chunked transfer it reassembles, with its chunk and byte counts, at DEBUG.
        val events =
          captureLogs<ProxyServiceImpl>(Level.DEBUG) {
            withHttpClient {
              get("$proxyPort/$proxyPath".withPrefix()) { response ->
                response.status shouldBe HttpStatusCode.OK
                response.bodyAsText() shouldBe content
              }
            }
          }

        // One chunked transfer, of the chunks the agent's chunk size cuts the target into. A chunk size the gzipped
        // target fits in leaves none.
        withClue("The chunked transfers of a target $zippedSize bytes gzipped, at a chunk size of $chunkSize bytes") {
          events
            .map { it.formattedMessage }
            .filter { it.startsWith(SUMMARY_PREFIX) }
            .map { it.substringBefore(" for scrapeId") } shouldBe
            ["${SUMMARY_PREFIX}chunkCount: $chunkCount byteCount: $zippedSize"]
        }
        // The agent counts the result as its stream hands the summary to gRPC, before the proxy has it; eventually is
        // only a margin.
        if (agent.isMetricsEnabled)
          eventually(5.seconds) { chunkedCount() - chunkedBefore shouldBe 1.0 }
      }
    } finally {
      httpServer.stop(SERVER_STOP_GRACE_MS, SERVER_STOP_TIMEOUT_MS)
    }
  }

  // December 16 tests review, #14: CI's MINI profile never had two scrapes in flight at once, so a result matched to
  // the wrong waiting scrape, or chunks of two results mixed up, passed it. Each of CONCURRENT_SCRAPES paths has a
  // target of its own, with a body of its own, several chunks long at the specs' chunk size, and each target answers
  // only once every scrape has reached its target, so all of them are in flight at the proxy and the agent at once,
  // and their results come back together. Each client must get its own target's body.
  suspend fun concurrentScrapeTest(
    agent: Agent,
    proxyPort: Int,
    caller: String,
  ) {
    logger.debug { "Calling concurrentScrapeTest() from $caller" }

    val bodies =
      List(CONCURRENT_SCRAPES) { target ->
        buildString {
          repeat(CONCURRENT_LINE_COUNT) { appendLine("""concurrent_metric{target="$target",line="$it"} $it""") }
        }
      }
    val arrived = AtomicInt(0)
    val allArrived = CompletableDeferred<Unit>()
    val httpServer =
      embeddedServer(CIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/concurrent-{target}") {
            if (arrived.incrementAndFetch() == CONCURRENT_SCRAPES)
              allArrived.complete(Unit)
            // A scrape that waits here past the bound was never joined by the others: the agent or the proxy ran them
            // one at a time.
            if (withTimeoutOrNull(CONCURRENT_ARRIVAL_TIMEOUT) { allArrived.await() } == null)
              call.respondText(
                "${arrived.load()} of $CONCURRENT_SCRAPES scrapes reached their targets at once",
                status = HttpStatusCode.ServiceUnavailable,
              )
            else
              call.respondText(
                bodies[call.parameters.getOrFail("target").toInt()],
                Text.Plain.withCharset(Charsets.UTF_8),
              )
          }
        }
      }
    val targetPort = httpServer.startAndAwaitReady()
    val paths = List(CONCURRENT_SCRAPES) { "proxy-concurrent-$it" }

    try {
      paths.forEachIndexed { target, path ->
        agent.pathManager.registerPath(path, "$targetPort/concurrent-$target".withPrefix())
      }
      withTeardown({
        paths.forEach { agent.pathManager.unregisterPath(it) }
      }) { scrapeConcurrently(proxyPort, paths, bodies) }
    } finally {
      httpServer.stop(SERVER_STOP_GRACE_MS, SERVER_STOP_TIMEOUT_MS)
    }
  }

  // Scrapes [paths] through the proxy at once, and checks each answer is its target's body, in [bodies].
  private suspend fun scrapeConcurrently(
    proxyPort: Int,
    paths: List<String>,
    bodies: List<String>,
  ) {
      withHttpClient {
        coroutineScope {
          paths
            .map { path ->
              async {
                var answer: Pair<HttpStatusCode, String>? = null
                get("$proxyPort/$path".withPrefix()) { answer = it.status to it.bodyAsText() }
                answer
              }
            }.awaitAll()
        }.forEachIndexed { target, answer ->
          withClue("The scrape of target $target") {
            answer.shouldNotBeNull().second shouldBe bodies[target]
            answer.first shouldBe HttpStatusCode.OK
          }
        }
      }
  }

  private class HttpServerWrapper(
    val port: Int,
    val server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>,
  )

  suspend fun proxyCallTest(args: ProxyCallTestArgs) {
    logger.info { "Calling proxyCallTest() from ${args.caller}" }

    val pathMap = newConcurrentMap<Int, Int>()

    // Take into account pre-existing paths already registered
    val originalSize = args.agent.grpcService.pathMapSize()

    // Create the endpoints
    logger.info { "Creating ${args.httpServerCount} httpServers" }
    val httpServers =
      List(args.httpServerCount) { i ->
        val port = args.startPort + i

        // Create fake content
        val s = "This is the content for an endpoint for server# $i on $port\n"
        val len =
          when (i % 3) {
            0 -> 100_000
            1 -> 1_000
            else -> 1
          }
        val content = buildString { repeat(len) { append("$s$it\n") } }.also { contentMap[i] = it }

        HttpServerWrapper(
          port = port,
          server = embeddedServer(factory = CIO, port = port) {
            routing {
              get("/agent-$i") {
                call.respondText(content, Text.Plain.withCharset(Charsets.UTF_8))
              }
            }
          },
        )
      }

    logger.debug { "Starting ${args.httpServerCount} httpServers" }

    // The servers are stopped in a finally: a failed assertion or a timeout below used to skip the shutdown, leaving
    // every server bound for the rest of the JVM and its ports taken from the specs that follow.
    try {
      coroutineScope {
        httpServers.forEach { wrapper ->
          launch(Dispatchers.IO) {
            logger.info { "Starting httpServer listening on ${wrapper.port}" }
            wrapper.server.start()
            awaitPortReady(wrapper.port)
          }
        }
      }

      logger.debug { "Finished starting ${args.httpServerCount} httpServers" }

      // Create the paths
      logger.debug { "Registering paths" }
      repeat(args.pathCount) { i ->
        // Each server gets a path, then the rest go to any of them, so every server's body is scraped.
        val index = if (i < httpServers.size) i else httpServers.size.random()
        args.agent.pathManager.registerPath("proxy-$i", "${args.startPort + index}/agent-$index".withPrefix())
        pathMap[i] = index
      }

      args.agent.grpcService.pathMapSize() shouldBe originalSize + args.pathCount

      val proxyCallTimeout = args.proxyCallTimeoutSecs.seconds

      // Call the proxy sequentially
      logger.info { "Calling proxy sequentially ${args.sequentialQueryCount} times (timeout=$proxyCallTimeout)" }
      newSingleThreadContext("test-single")
        .use { dispatcher ->
          withTimeout(proxyCallTimeout) {
            httpClient { client ->
              val counter = AtomicInt(0)
              repeat(args.sequentialQueryCount) { cnt ->
                val job =
                  this@withTimeout.launch(dispatcher) {
                    callRandomProxyPath(client, args.proxyPort, pathMap, "Sequential $cnt")
                    counter += 1
                  }

                job.join()
                job.getCancellationException().cause.shouldBeNull()
              }

              counter.load() shouldBe args.sequentialQueryCount
            }
          }
        }

      // Call the proxy in parallel
      logger.info { "Calling proxy in parallel ${args.parallelQueryCount} times (timeout=$proxyCallTimeout)" }
      newFixedThreadPoolContext(5, "test-multi")
        .use { dispatcher ->
          withTimeout(proxyCallTimeout) {
            httpClient { client ->
              val counter = AtomicInt(0)
              val jobs =
                List(args.parallelQueryCount) { cnt ->
                  this@withTimeout.launch(dispatcher) {
                    delay((MIN_DELAY_MILLIS..MAX_DELAY_MILLIS).random().milliseconds)
                    callRandomProxyPath(client, args.proxyPort, pathMap, "Parallel $cnt")
                    counter += 1
                  }
                }

              jobs.forEach { job ->
                job.join()
                job.getCancellationException().cause.shouldBeNull()
              }

              counter.load() shouldBe args.parallelQueryCount
            }
          }
        }

      logger.debug { "Unregistering paths" }
      val counter = AtomicInt(0)
      val errorCnt = AtomicInt(0)
      pathMap.forEach { path ->
        try {
          args.agent.pathManager.unregisterPath("proxy-${path.key}")
          counter += 1
        } catch (_: RequestFailureException) {
          errorCnt += 1
        }
      }

      counter.load() shouldBe pathMap.size
      errorCnt.load() shouldBe 0
      args.agent.grpcService.pathMapSize() shouldBe originalSize
    } finally {
      logger.info { "Shutting down ${httpServers.size} httpServers" }
      // NonCancellable: a withTimeout expiry is one of the failures this cleanup has to survive.
      withContext(NonCancellable) {
        httpServers.forEach { httpServer ->
          launch(Dispatchers.IO) {
            logger.info { "Shutting down httpServer listening on ${httpServer.port}" }
            // A failed stop is logged, not thrown: thrown from this finally it would replace the failure that brought
            // the test here.
            runCatching { httpServer.server.stop(SERVER_STOP_GRACE_MS, SERVER_STOP_TIMEOUT_MS) }
              .onFailure { e -> logger.warn(e) { "Failed to stop httpServer on ${httpServer.port}" } }
          }
        }
      }
      logger.info { "Finished shutting down ${httpServers.size} httpServers" }
    }
  }

  private suspend fun callRandomProxyPath(
    httpClient: HttpClient,
    proxyPort: Int,
    pathMap: Map<Int, Int>,
    msg: String,
  ) {
    logger.debug { "Launched $msg" }

    // Randomly choose one of the pathMap values
    val index = pathMap.size.random()
    val httpIndex = pathMap[index]
    httpIndex.shouldNotBeNull()

    withHttpClient(httpClient) {
      get("$proxyPort/proxy-$index".withPrefix()) { response ->
        val body = response.bodyAsText()
        body shouldBe contentMap[httpIndex]
        response.status shouldBe HttpStatusCode.OK
      }
    }
  }
}

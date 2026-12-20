@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import com.sun.net.httpserver.HttpServer
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.http.HttpStatusCode
import io.mockk.every
import io.mockk.mockk
import io.prometheus.Agent
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.agentOptions
import io.prometheus.grpc.scrapeRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.time.Duration.Companion.seconds

// An HTTP client's selector blocks a thread between scrapes too (see AgentHttpService.newHttpClient). When those were
// Dispatchers.IO's 64, shared by every agent in the JVM, most scrapes failed with 200 agents in one.
class AgentHttpServiceThreadsTest : StringSpec() {
  // An agent at the default settings
  private val agent =
    mockk<Agent>(relaxed = true) {
      every { options } returns agentOptions([], exitOnMissingConfig = false)
    }

  init {
    "a scrape should not wait for the threads that other agents' idle HTTP clients hold" {
      // The JDK's server, since Ktor's runs on Dispatchers.IO, which this fills
      val threads = Executors.newCachedThreadPool()
      val server = HttpServer.create(InetSocketAddress(LOOPBACK_HOST, 0), 2 * CLIENTS)
      server.executor = threads
      server.createContext("/metrics") { exchange ->
        val body = "test_metric 1\n".toByteArray()
        exchange.sendResponseHeaders(HttpStatusCode.OK.value, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
      }
      server.start()

      val services = List(CLIENTS) { AgentHttpService(agent) }
      // A scope of its own, since a scrape that waits for a thread can't end when it's cancelled either
      val scope = CoroutineScope(threads.asCoroutineDispatcher())
      val url = "http://$LOOPBACK_HOST:${server.address.port}/metrics"
      val scraped = CountDownLatch(1)
      try {
        // Makes each service's client, which then holds a thread though it has nothing to scrape
        services.map { scope.async { it.fetchContent(url, scrapeRequest {}) } }.awaitAll()
        // Leaves Dispatchers.IO a few threads, enough for Ktor's reads and writes, which use it but never block it
        repeat(maxOf(64, Runtime.getRuntime().availableProcessors()) - FREE_THREADS) {
          Dispatchers.IO.asExecutor().execute { scraped.await() }
        }
        // Takes some milliseconds, but many seconds if the idle clients take turns with those few threads
        val scrape = scope.async { services.first().fetchContent(url, scrapeRequest {}).srStatusCode }
        withTimeoutOrNull(2.seconds) { scrape.await() } shouldBe HttpStatusCode.OK.value
      } finally {
        scraped.countDown()
        services.forEach { it.close() }
        server.stop(0)
        threads.shutdownNow()
      }
    }
  }

  companion object {
    private const val CLIENTS = 128
    private const val FREE_THREADS = 4
  }
}

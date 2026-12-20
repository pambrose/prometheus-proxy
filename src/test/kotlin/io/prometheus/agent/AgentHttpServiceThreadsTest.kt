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

// Each of an agent's HTTP clients holds a thread for its selector, between scrapes too. On Dispatchers.IO, whose 64
// threads every agent in the JVM shares, more clients than that took turns with them, half a second at a time, and most
// scrapes failed with 200 agents in one JVM.
class AgentHttpServiceThreadsTest : StringSpec() {
  // A mock agent with the settings a scrape reads
  private fun agent(): Agent {
    val options = mockk<AgentOptions>(relaxed = true)
    every { options.maxCacheSize } returns 100
    every { options.maxCacheAgeMins } returns 30
    every { options.maxCacheIdleMins } returns 10
    every { options.cacheCleanupIntervalMins } returns 5
    every { options.scrapeTimeoutSecs } returns 15
    every { options.minGzipSizeBytes } returns 1_000_000
    every { options.maxContentLengthMBytes } returns 10
    return mockk<Agent>(relaxed = true).also { every { it.options } returns options }
  }

  init {
    "a scrape should not wait for the threads that other agents' idle HTTP clients hold" {
      val threads = Executors.newCachedThreadPool()
      val server = HttpServer.create(InetSocketAddress(LOOPBACK_HOST, 0), 2 * CLIENTS)
      server.executor = threads
      server.createContext("/metrics") { exchange ->
        val body = "test_metric 1\n".toByteArray()
        exchange.sendResponseHeaders(HttpStatusCode.OK.value, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
      }
      server.start()

      val agent = agent()
      val services = List(CLIENTS) { AgentHttpService(agent) }
      // A scope of its own, since a scrape that waits for a thread can't end when it's cancelled either
      val scope = CoroutineScope(threads.asCoroutineDispatcher())
      val url = "http://$LOOPBACK_HOST:${server.address.port}/metrics"
      val scraped = CountDownLatch(1)
      try {
        // Makes each service's client, which then holds a thread though it has nothing to scrape
        services.map { scope.async { it.fetchContent(url, scrapeRequest {}).srStatusCode } }.awaitAll()
        // Leaves Dispatchers.IO a few threads, enough for Ktor's reads and writes, which use it but never block it
        repeat(maxOf(64, Runtime.getRuntime().availableProcessors()) - FREE_THREADS) {
          Dispatchers.IO.asExecutor().execute { scraped.await() }
        }
        // Takes some milliseconds, but many seconds if the idle clients take turns with those few, half a second each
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

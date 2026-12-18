@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.http.HttpHeaders
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.mockk.every
import io.mockk.mockk
import io.prometheus.Agent
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.startAndAwaitReady
import io.prometheus.grpc.scrapeRequest
import java.util.Collections
import io.ktor.server.cio.CIO as ServerCIO

// Bug #11: the Accept header was set in the cached HttpClient's defaultRequest block, so the first scrape's header went
// with every later scrape that shared the client. Each scrape's Accept and Authorization are now its own request's
// (AgentHttpService.prepareRequestHeaders). Baked into the client, a bearer token Prometheus forwarded for one scrape
// would go with every later scrape that shares it.
class AgentHttpServiceHeaderTest : StringSpec() {
  // A mock agent with the settings a scrape reads
  private fun agent(): Agent {
    val options = mockk<AgentOptions>(relaxed = true)
    every { options.maxCacheSize } returns 100
    every { options.maxCacheAgeMins } returns 30
    every { options.maxCacheIdleMins } returns 10
    every { options.cacheCleanupIntervalMins } returns 5
    every { options.scrapeTimeoutSecs } returns 10
    every { options.minGzipSizeBytes } returns 1_000_000
    every { options.maxContentLengthMBytes } returns 10
    return mockk<Agent>(relaxed = true).also { every { it.options } returns options }
  }

  init {
    "each scrape through a cached client should send its own Accept and Authorization headers" {
      val seen: MutableList<Pair<String?, String?>> = Collections.synchronizedList([])
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            seen += call.request.header(HttpHeaders.Accept) to call.request.header(HttpHeaders.Authorization)
            call.respondText("test_metric 1")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val service = AgentHttpService(agent())
        try {
          val url = "http://$LOOPBACK_HOST:$port/metrics"
          [
            scrapeRequest {
              accept = "application/openmetrics-text"
              authHeader = "Bearer first-scrape-token"
            },
            scrapeRequest { accept = "text/plain" },
            scrapeRequest {},
          ].forEach { service.fetchContent(url, it).srStatusCode shouldBe 200 }

          // One client, with no credentials in the URL, served all three
          service.httpClientCache.currentCacheSize() shouldBe 1
          seen shouldBe
            [
              "application/openmetrics-text" to "Bearer first-scrape-token",
              "text/plain" to null,
              // With no Accept of its own, a scrape sends Ktor's default
              "*/*" to null,
            ]
        } finally {
          service.close()
        }
      } finally {
        server.stop(0, 0)
      }
    }
  }
}

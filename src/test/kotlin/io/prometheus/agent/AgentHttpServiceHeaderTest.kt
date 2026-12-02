@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import com.pambrose.common.dsl.KtorDsl.newHttpClient
import com.google.common.net.HttpHeaders.ACCEPT
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.startAndAwaitReady
import java.util.*
import io.ktor.server.cio.CIO as ServerCIO

// Bug #11: The Accept header was set in the HttpClient's defaultRequest block when the client
// was created. Since HttpClient instances are cached and reused, a stale Accept header from
// the first request persisted for all subsequent requests using that cached client.
// The fix moves the Accept header to per-request headers (prepareRequestHeaders).
// These tests verify that per-request headers produce the correct Accept value for each
// request, and that baking headers into defaultRequest causes staleness.
class AgentHttpServiceHeaderTest : StringSpec() {
  init {
    "per-request Accept header should vary independently of cached client" {
      val capturedHeaders: MutableList<String?> = Collections.synchronizedList([])
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            capturedHeaders.add(call.request.header(HttpHeaders.Accept))
            call.respondText("test_metric 1")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        // Create a client WITHOUT defaultRequest Accept header (the fix pattern)
        val client = newHttpClient()

        // Request 1: openmetrics Accept
        client.get("http://localhost:$port/metrics") {
          header(ACCEPT, "application/openmetrics-text")
        }
        // Request 2: text/plain Accept
        client.get("http://localhost:$port/metrics") {
          header(ACCEPT, "text/plain")
        }
        // Request 3: no Accept header
        client.get("http://localhost:$port/metrics")

        capturedHeaders[0] shouldBe "application/openmetrics-text"
        capturedHeaders[1] shouldBe "text/plain"
        // With no explicit Accept header, Ktor sends the default */*
        capturedHeaders[2] shouldBe "*/*"

        client.close()
      } finally {
        server.stop(0, 0)
      }
    }

    "defaultRequest Accept header should persist across requests demonstrating old bug" {
      val capturedHeaders: MutableList<String?> = Collections.synchronizedList([])
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/metrics") {
            capturedHeaders.add(call.request.header(HttpHeaders.Accept))
            call.respondText("test_metric 1")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()

        // Create a client WITH defaultRequest Accept header (the OLD buggy pattern)
        val staleClient = HttpClient(CIO) {
          expectSuccess = false
          defaultRequest {
            header(ACCEPT, "application/openmetrics-text")
          }
        }

        // Request 1: uses default Accept (matches)
        staleClient.get("http://localhost:$port/metrics")
        // Request 2: tries to override with text/plain per-request
        staleClient.get("http://localhost:$port/metrics") {
          header(ACCEPT, "text/plain")
        }

        // The default Accept from client creation persists in BOTH requests
        // Request 2 has BOTH headers merged (default + per-request)
        capturedHeaders[0] shouldBe "application/openmetrics-text"
        // Request 2: the stale default is still present alongside the per-request header
        capturedHeaders[1]!!.contains("application/openmetrics-text") shouldBe true

        staleClient.close()
      } finally {
        server.stop(0, 0)
      }
    }
  }
}

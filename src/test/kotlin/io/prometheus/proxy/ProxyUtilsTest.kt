@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import com.pambrose.common.dsl.KtorDsl.newHttpClient
import com.pambrose.common.util.zip
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.contentType
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import ch.qos.logback.classic.Level
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.prometheus.Proxy
import io.prometheus.common.CountingProxyMetrics
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.serving
import io.prometheus.common.startAndAwaitReady
import io.prometheus.metrics.expositionformats.PrometheusProtobufWriter
import io.prometheus.proxy.ProxyUtils.respondWith
import io.prometheus.common.KeyedThrottles
import io.prometheus.common.captureLogs
import io.prometheus.proxy.ProxyUtils.toDecodedContent
import io.prometheus.proxy.ProxyUtils.unzip
import java.io.IOException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import io.ktor.server.cio.CIO as ServerCIO

class ProxyUtilsTest : StringSpec() {
  init {
    "invalidAgentContextResponse should return correct status and message" {
      val mockProxy = mockk<Proxy>(relaxed = true)

      val result = ProxyUtils.invalidAgentContextResponse("test-path", mockProxy)

      result.statusCode shouldBe HttpStatusCode.NotFound
      result.updateMsgs shouldBe ["invalid_agent_context"]
      verify { mockProxy.logActivity("Invalid AgentContext for /test-path") }
    }

    "invalidPathResponse should return correct status and message" {
      val mockProxy = mockk<Proxy>(relaxed = true)

      val result = ProxyUtils.invalidPathResponse("invalid-path", mockProxy)

      result.statusCode shouldBe HttpStatusCode.NotFound
      result.updateMsgs shouldBe ["invalid_path"]
      verify { mockProxy.logActivity("Invalid path request /invalid-path") }
    }

    // The path comes from any client of the unauthenticated scrape port. CIO ends a request target at whitespace, but
    // passes other control characters, such as a terminal escape, and a target as long as its line limit
    // (November #40).
    "invalidPathResponse should show a request path cut, with its control characters escaped" {
      val mockProxy = mockk<Proxy>(relaxed = true)
      val messages = mutableListOf<String>()
      every { mockProxy.logActivity(capture(messages)) } returns Unit

      ProxyUtils.invalidPathResponse("x\u001b[2J" + "a".repeat(10_000), mockProxy)

      val message = messages.single()
      message shouldStartWith "Invalid path request /x\\u001b[2J"
      message.none { it.isISOControl() }.shouldBeTrue()
      message.length shouldBeLessThan 100
    }

    // Any client of the scrape port names the path, so one asking for unknown paths in a loop, the same path or a new
    // one each time, logged a WARN for each (December 4 audit, #12). The activity feed still records every one.
    "invalid path WARNs should be throttled by the line and in all, with the repeats at DEBUG" {
      val mockProxy = mockk<Proxy>(relaxed = true)
      every { mockProxy.scrapeWarnings } returns
        KeyedThrottles(Proxy.ScrapeWarning::class, TestTimeSource())

      val events =
        captureLogs<ProxyUtils>(Level.DEBUG) {
          repeat(3) { ProxyUtils.invalidPathResponse("unknown", mockProxy) }
          ProxyUtils.invalidAgentContextResponse("unknown", mockProxy)
          (1..30).forEach { ProxyUtils.invalidPathResponse("rotating-$it", mockProxy) }
        }

      val warnings = events.filter { it.level == Level.WARN }.map { it.formattedMessage }
      warnings.take(2) shouldBe ["Invalid path request /unknown", "Invalid AgentContext for /unknown"]
      // Twenty pass, and the first the cap refuses says that the rest go to DEBUG.
      warnings.size shouldBe 21
      warnings.last() shouldStartWith "Invalid path request /rotating-19 (more such lines than the log takes"
      events.size shouldBe 34
      verify(exactly = 34) { mockProxy.logActivity(any()) }
    }

    // A load balancer or an uptime monitor asks for / every few seconds, which would leave nothing else in /debug's
    // list of recent requests, or in the log.
    "emptyPathResponse should answer and count each request, and log and show it once a minute" {
      val mockProxy = mockk<Proxy>(relaxed = true)
      val time = TestTimeSource()
      every { mockProxy.scrapeWarnings } returns KeyedThrottles(Proxy.ScrapeWarning::class, time)

      val events =
        captureLogs<ProxyUtils>(Level.DEBUG) {
          repeat(5) {
            val result = ProxyUtils.emptyPathResponse(mockProxy)
            result.statusCode shouldBe HttpStatusCode.NotFound
            result.updateMsgs shouldBe ["missing_path"]
          }
          verify(exactly = 1) { mockProxy.logActivity("Request missing path") }
          time += 1.minutes
          ProxyUtils.emptyPathResponse(mockProxy)
        }

      verify(exactly = 2) { mockProxy.logActivity("Request missing path") }
      events.count { it.level == Level.INFO } shouldBe 2
      events.count { it.level == Level.DEBUG } shouldBe 4
    }

    "proxyNotRunningResponse should return ServiceUnavailable status" {
      val result = ProxyUtils.proxyNotRunningResponse()

      result.statusCode shouldBe HttpStatusCode.ServiceUnavailable
      result.updateMsgs shouldBe ["proxy_stopped"]
    }

    "incrementScrapeRequestCount should count a non-empty type under its label" {
      val mockProxy = mockk<Proxy>(relaxed = true)
      val counts = CountingProxyMetrics().also { it.installOn(mockProxy) }

      ProxyUtils.incrementScrapeRequestCount(mockProxy, "test-type")

      counts.scrapeRequests.labelValues("test-type").get() shouldBe 1.0
      counts.scrapeRequests.labelValues("other-type").get() shouldBe 0.0
    }

    "incrementScrapeRequestCount should not call metrics for empty type" {
      val mockProxy = mockk<Proxy>(relaxed = true)

      ProxyUtils.incrementScrapeRequestCount(mockProxy, "")

      verify(exactly = 0) { mockProxy.metrics(any<ProxyMetrics.() -> Unit>()) }
    }

    "invalidPathResponse should handle various path formats" {
      val mockProxy = mockk<Proxy>(relaxed = true)

      // Test with empty path
      val result1 = ProxyUtils.invalidPathResponse("", mockProxy)
      result1.statusCode shouldBe HttpStatusCode.NotFound
      verify { mockProxy.logActivity("Invalid path request /") }

      // Test with path containing special characters
      val result2 = ProxyUtils.invalidPathResponse("metrics/test", mockProxy)
      result2.statusCode shouldBe HttpStatusCode.NotFound
      verify { mockProxy.logActivity("Invalid path request /metrics/test") }
    }

    // ==================== Bug #14: respondWith no longer sets status redundantly ====================

    "respondWith should respond with text and status OK" {
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/test-respond") {
            call.respondWith("test content")
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val client = newHttpClient()

        val response = client.get("http://localhost:$port/test-respond")
        response.status shouldBe HttpStatusCode.OK
        response.bodyAsText() shouldBe "test content"

        client.close()
      } finally {
        server.stop(0, 0)
      }
    }

    "respondWith should use custom content type" {
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/test-json") {
            call.respondWith(
              """{"key":"value"}""",
              ContentType.Application.Json.withCharset(Charsets.UTF_8),
            )
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val client = newHttpClient()

        val response = client.get("http://localhost:$port/test-json")
        response.status shouldBe HttpStatusCode.OK
        response.contentType() shouldBe ContentType.Application.Json.withCharset(Charsets.UTF_8)
        response.bodyAsText() shouldBe """{"key":"value"}"""

        client.close()
      } finally {
        server.stop(0, 0)
      }
    }

    "respondWith should use custom status code" {
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/test-error") {
            call.respondWith("error", status = HttpStatusCode.ServiceUnavailable)
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val client = newHttpClient()

        val response = client.get("http://localhost:$port/test-error")
        response.status shouldBe HttpStatusCode.ServiceUnavailable
        response.bodyAsText() shouldBe "error"

        client.close()
      } finally {
        server.stop(0, 0)
      }
    }

    "respondWith should set CacheControl header and correct status without redundant status call" {
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing {
          get("/test-bug14") {
            call.respondWith("content", status = HttpStatusCode.NotFound)
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val client = newHttpClient()

        val response = client.get("http://localhost:$port/test-bug14")
        response.status shouldBe HttpStatusCode.NotFound
        response.bodyAsText() shouldBe "content"
        response.headers["Cache-Control"] shouldBe "must-revalidate,no-store"

        client.close()
      } finally {
        server.stop(0, 0)
      }
    }

    // A protobuf body served as text lost every byte that isn't UTF-8. It goes out as it came, under the headers that
    // keep a browser from running an agent's body as the proxy's.
    "respondWith should answer with a binary body's own bytes, under the headers a text body gets" {
      val protobuf = ContentType.parse(PrometheusProtobufWriter.CONTENT_TYPE)
      val body = ByteArray(256) { it.toByte() }

      serving({ get("/test-binary") { call.respondWith("", protobuf, binary = BinaryBody(body)) } }) { port ->
        newHttpClient().use { client ->
          val response = client.get("http://localhost:$port/test-binary")
          response.status shouldBe HttpStatusCode.OK
          response.contentType() shouldBe protobuf
          response.bodyAsBytes().toList() shouldBe body.toList()
          response.headers["Cache-Control"] shouldBe "must-revalidate,no-store"
          response.headers["X-Content-Type-Options"] shouldBe "nosniff"
          response.headers["Content-Security-Policy"] shouldBe "sandbox"
        }
      }
    }

    // ==================== Item 11: unzip returns decoded text + byte count ====================

    "unzip should round-trip content and report its UTF-8 byte count" {
      val original = "metric_value 42\n# EOF"
      val decoded = original.zip().unzip(1_000_000)

      decoded.text shouldBe original
      decoded.byteCount shouldBe original.toByteArray().size.toLong()
    }

    "unzip should report the byte count for multi-byte UTF-8 content" {
      // "世界" is 2 chars but 6 UTF-8 bytes; byteCount must reflect bytes, not char length.
      val original = "世界"
      val decoded = original.zip().unzip(1_000_000)

      decoded.text shouldBe original
      decoded.byteCount shouldBe 6L
    }

    "unzip should return empty text and zero byte count for empty input" {
      val decoded = ByteArray(0).unzip(1_000_000)

      decoded.text shouldBe ""
      decoded.byteCount shouldBe 0L
    }

    "unzip should throw ContentTooLargeException when the decoded size exceeds the limit" {
      val zipped = "a".repeat(1000).zip()
      shouldThrow<ProxyUtils.ContentTooLargeException> { zipped.unzip(100) }
    }

    // An agent writes one gzip member, but the proxy reads whatever it's sent, and takes a result only whole
    "unzip should read every member of a body, however many hold nothing, and refuse one damaged past its start" {
      val empty = "".zip()
      val body = ByteArray(200_000 * empty.size) { empty[it % empty.size] } + "up 1\n".zip() + "up 2\n".zip()
      val damaged = "up 1\n".zip() + "up 2\n".zip().also { it[0] = 0 }

      body.unzip(1_000_000).text shouldBe "up 1\nup 2\n"
      shouldThrow<IOException> { damaged.unzip(1_000_000) }.message shouldBe "it's damaged"
    }

    // The limit is a body's most bytes, so a body of exactly that many is kept, and one a byte longer refused.
    "unzip should keep a body of exactly the limit, and refuse one a byte longer" {
      val limit = 4096L

      "a".repeat(limit.toInt()).zip().unzip(limit).byteCount shouldBe limit
      shouldThrow<ProxyUtils.ContentTooLargeException> { "a".repeat(limit.toInt() + 1).zip().unzip(limit) }
    }

    // ScrapeBodies charges a body to the in-flight result budgets as it's decoded, so unzip gives each part of it to
    // the caller before keeping it, in steps of tens of KiB rather than once at the end: a body the budgets can't hold
    // is stopped as it grows past them, not after it has been held whole.
    "unzip should give the caller each part of the body before keeping it, and stop when the caller throws" {
      val body = "a".repeat(1 shl 20)
      val parts = mutableListOf<Long>()

      val decoded = body.zip().unzip(2L shl 20) { parts += it }
      val stopped =
        runCatching {
          body.zip().unzip(2L shl 20) { if (it > 0) throw IllegalStateException("refused") }
        }.exceptionOrNull()

      decoded.text shouldBe body
      parts.sum() shouldBe decoded.byteCount
      (parts.size > 1).shouldBeTrue()
      parts.max() shouldBeLessThan (80L * 1024)
      stopped.shouldBeInstanceOf<IllegalStateException>().message shouldBe "refused"
    }

    // A plain body is unzipped content already, so the unzipped limit holds it too, in UTF-8 bytes, not characters.
    "toDecodedContent should report a plain body's UTF-8 byte count, and throw past the limit" {
      val decoded = "世界".toDecodedContent(6)
      val pastLimit = runCatching { "世界".toDecodedContent(5) }.exceptionOrNull()
      val emptyAtZero = "".toDecodedContent(0)

      decoded.text shouldBe "世界"
      decoded.byteCount shouldBe 6L
      pastLimit.shouldBeInstanceOf<ProxyUtils.ContentTooLargeException>().message shouldContain "exceeds limit of 5"
      emptyAtZero.byteCount shouldBe 0L
    }
  }
}

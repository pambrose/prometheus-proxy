@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import ch.qos.logback.classic.Level
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldBeEmpty
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.string.shouldContain
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.HttpStatusCode
import io.ktor.network.sockets.SocketTimeoutException
import io.prometheus.common.ScrapeResults.Companion.errorCode
import io.prometheus.common.ScrapeResults.Companion.toScrapeResults
import io.prometheus.common.TestPorts.PROMETHEUS_PORT
import io.prometheus.common.TestPorts.PROXY_HTTP_PORT
import io.prometheus.grpc.scrapeResponse
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.http.HttpConnectTimeoutException
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.primaryConstructor
import kotlin.time.Duration.Companion.milliseconds

class ScrapeResultsTest : StringSpec() {
  init {
    // ==================== Constructor Tests ====================

    "constructor should set required fields" {
      val results = ScrapeResults(
        srAgentId = "test-agent",
        srScrapeId = 12345L,
      )

      results.srAgentId shouldBe "test-agent"
      results.srScrapeId shouldBe 12345L
    }

    "constructor should use default values" {
      val results = ScrapeResults(
        srAgentId = "test-agent",
        srScrapeId = 12345L,
      )

      results.srValidResponse.shouldBeFalse()
      results.srStatusCode shouldBe HttpStatusCode.ServiceUnavailable.value
      results.srContentType.shouldBeEmpty()
      results.srZipped.shouldBeFalse()
      results.srContentAsText.shouldBeEmpty()
      results.srContentAsZipped.isEmpty().shouldBeTrue()
      results.srFailureReason.shouldBeEmpty()
      results.srUrl.shouldBeEmpty()
    }

    "constructor should accept all parameters" {
      val zippedContent = "compressed data".toByteArray()
      val results = ScrapeResults(
        srAgentId = "agent-123",
        srScrapeId = 999L,
        srValidResponse = true,
        srStatusCode = 200,
        srContentType = "text/plain",
        srZipped = true,
        srContentAsText = "",
        srContentAsZipped = zippedContent,
        srFailureReason = "",
        srUrl = "http://localhost:$PROXY_HTTP_PORT/metrics",
      )

      results.srValidResponse.shouldBeTrue()
      results.srStatusCode shouldBe 200
      results.srContentType shouldBe "text/plain"
      results.srZipped.shouldBeTrue()
      results.srContentAsZipped shouldBe zippedContent
      results.srUrl shouldBe "http://localhost:$PROXY_HTTP_PORT/metrics"
    }

    // ==================== Debug Info Constructor Tests ====================

    "constructor should accept url and failure reason" {
      val results = ScrapeResults(
        srAgentId = "agent",
        srScrapeId = 123L,
        srUrl = "http://test.com/metrics",
        srFailureReason = "Connection refused",
      )

      results.srUrl shouldBe "http://test.com/metrics"
      results.srFailureReason shouldBe "Connection refused"
    }

    "constructor should default to empty url and failure reason" {
      val results = ScrapeResults("agent", 123L)

      results.srUrl.shouldBeEmpty()
      results.srFailureReason.shouldBeEmpty()
    }

    // ==================== toScrapeResponse Tests ====================

    "toScrapeResponse should create response with text content" {
      val results = ScrapeResults(
        srAgentId = "agent-1",
        srScrapeId = 100L,
        srValidResponse = true,
        srStatusCode = 200,
        srContentType = "text/plain",
        srZipped = false,
        srContentAsText = "metrics content here",
      )

      val response = results.toScrapeResponse()

      response.agentId shouldBe "agent-1"
      response.scrapeId shouldBe 100L
      response.validResponse.shouldBeTrue()
      response.statusCode shouldBe 200
      response.contentType shouldBe "text/plain"
      response.zipped.shouldBeFalse()
      response.contentAsText shouldBe "metrics content here"
    }

    "toScrapeResponse should create response with zipped content" {
      val zippedContent = byteArrayOf(1, 2, 3, 4, 5)
      val results = ScrapeResults(
        srAgentId = "agent-2",
        srScrapeId = 200L,
        srValidResponse = true,
        srStatusCode = 200,
        srZipped = true,
        srContentAsZipped = zippedContent,
      )

      val response = results.toScrapeResponse()

      response.zipped.shouldBeTrue()
      response.contentAsZipped.toByteArray() shouldBe zippedContent
    }

    "toScrapeResponse should include failure reason" {
      val results = ScrapeResults(
        srAgentId = "agent-3",
        srScrapeId = 300L,
        srValidResponse = false,
        srFailureReason = "Connection timeout",
      )

      val response = results.toScrapeResponse()

      response.validResponse.shouldBeFalse()
      response.failureReason shouldBe "Connection timeout"
    }

    // ==================== toScrapeResponseHeader Tests ====================

    "toScrapeResponseHeader should create chunked response header" {
      val results = ScrapeResults(
        srAgentId = "agent-chunk",
        srScrapeId = 400L,
        srValidResponse = true,
        srStatusCode = 200,
        srContentType = "text/plain",
        srZipped = true,
        srUrl = "http://localhost/metrics",
      )

      val response = results.toScrapeResponseHeader()

      response.header.headerAgentId shouldBe "agent-chunk"
      response.header.headerScrapeId shouldBe 400L
      response.header.headerValidResponse.shouldBeTrue()
      response.header.headerStatusCode shouldBe 200
      response.header.headerContentType shouldBe "text/plain"
      response.header.headerUrl shouldBe "http://localhost/metrics"
      response.header.headerZipped.shouldBeTrue()
    }

    // Bug #10: toScrapeResponseHeader now propagates srZipped to headerZipped
    "Bug #10: toScrapeResponseHeader should propagate srZipped=false" {
      val results = ScrapeResults(
        srAgentId = "agent-chunk",
        srScrapeId = 401L,
        srValidResponse = true,
        srStatusCode = 200,
        srZipped = false,
      )

      val response = results.toScrapeResponseHeader()

      response.header.headerZipped.shouldBeFalse()
    }

    "toScrapeResponseHeader should include failure reason" {
      val results = ScrapeResults(
        srAgentId = "agent-fail",
        srScrapeId = 500L,
        srValidResponse = false,
        srFailureReason = "Service unavailable",
      )

      val response = results.toScrapeResponseHeader()

      response.header.headerValidResponse.shouldBeFalse()
      response.header.headerFailureReason shouldBe "Service unavailable"
    }

    // ==================== toScrapeResults Extension Tests ====================

    "toScrapeResults should convert ScrapeResponse to ScrapeResults" {
      val response = scrapeResponse {
        agentId = "converted-agent"
        scrapeId = 600L
        validResponse = true
        statusCode = 200
        contentType = "application/json"
        zipped = false
        contentAsText = """{"metrics": "data"}"""
        failureReason = ""
        url = "http://test/api"
      }

      val results = response.toScrapeResults()

      results.srAgentId shouldBe "converted-agent"
      results.srScrapeId shouldBe 600L
      results.srValidResponse.shouldBeTrue()
      results.srStatusCode shouldBe 200
      results.srContentType shouldBe "application/json"
      results.srZipped.shouldBeFalse()
      results.srContentAsText shouldBe """{"metrics": "data"}"""
      results.srUrl shouldBe "http://test/api"
    }

    "toScrapeResults should handle zipped content" {
      val zippedData = byteArrayOf(10, 20, 30)
      val response = scrapeResponse {
        agentId = "zipped-agent"
        scrapeId = 700L
        zipped = true
        contentAsZipped = com.google.protobuf.ByteString.copyFrom(zippedData)
      }

      val results = response.toScrapeResults()

      results.srZipped.shouldBeTrue()
      results.srContentAsZipped shouldBe zippedData
    }

    // ==================== errorCode Tests ====================

    "errorCode should return RequestTimeout for TimeoutCancellationException" {
      // TimeoutCancellationException constructor is internal, so we generate it via withTimeout
      val exception =
        shouldThrow<TimeoutCancellationException> {
          withTimeout(1.milliseconds) {
            // Use delay instead of Thread.sleep to properly suspend and timeout
            delay(1000.milliseconds)
          }
        }
      val code = errorCode(exception, "http://test.com")

      code shouldBe HttpStatusCode.RequestTimeout.value
    }

    "errorCode should return RequestTimeout for SocketTimeoutException" {
      val exception = SocketTimeoutException("socket timeout")
      val code = errorCode(exception, "http://test.com")

      code shouldBe HttpStatusCode.RequestTimeout.value
    }

    "errorCode should return ServiceUnavailable for IOException" {
      val exception = IOException("connection refused")
      val code = errorCode(exception, "http://test.com")

      code shouldBe HttpStatusCode.ServiceUnavailable.value
    }

    "errorCode should return ServiceUnavailable for IOException subclasses" {
      val connectException = java.net.ConnectException("Connection refused")
      errorCode(connectException, "http://test.com") shouldBe HttpStatusCode.ServiceUnavailable.value

      val unknownHostException = java.net.UnknownHostException("unknown-host.local")
      errorCode(unknownHostException, "http://test.com") shouldBe HttpStatusCode.ServiceUnavailable.value

      val noRouteException = java.net.NoRouteToHostException("No route to host")
      errorCode(noRouteException, "http://test.com") shouldBe HttpStatusCode.ServiceUnavailable.value
    }

    "errorCode should return RequestTimeout for HttpConnectTimeoutException" {
      val exception = HttpConnectTimeoutException("connect timeout")
      val code = errorCode(exception, "http://test.com")

      code shouldBe HttpStatusCode.RequestTimeout.value
    }

    "errorCode should return RequestTimeout for HttpRequestTimeoutException" {
      val exception = HttpRequestTimeoutException("http://test.com", 5000L)
      val code = errorCode(exception, "http://test.com")

      code shouldBe HttpStatusCode.RequestTimeout.value
    }

    "errorCode should return ServiceUnavailable for other exceptions" {
      val exception = RuntimeException("unexpected error")
      val code = errorCode(exception, "http://test.com")

      code shouldBe HttpStatusCode.ServiceUnavailable.value
    }

    // Ktor's CIO engine raises its own ConnectTimeoutException (a java.net.ConnectException) when a connect
    // times out. It is a timeout, so it must map to 408 like the other timeout types rather than 503.
    "errorCode should return RequestTimeout for Ktor's ConnectTimeoutException" {
      val exception = ConnectTimeoutException("Connect timeout has expired [url=http://host/metrics]")
      errorCode(exception, "http://host/metrics") shouldBe HttpStatusCode.RequestTimeout.value
    }

    // CIO's parser errors quote what a target sent, a hostile one's bare CRs included, and a message can run on: the
    // WARN carried both whole (December 4 audit, #14).
    "errorCode should log an exception's message escaped and cut" {
      val events =
        captureLogs<ScrapeResults>(Level.WARN) {
          errorCode(IOException("Invalid header: X-Bad: \u001b[2J\r\nFORGED" + "x".repeat(10_000)), "http://host/m")
        }

      val warning = events.single().formattedMessage
      warning shouldContain """[IOException: Invalid header: X-Bad: \u001b[2J\r\nFORGED"""
      warning.none { it.isISOControl() }.shouldBeTrue()
      warning.length shouldBeLessThan 700
    }

    // December 16 #28: the URL is a discovered path's as its discovery file's writer wrote it, so a line break in it
    // forged lines in the agent's log on every failed scrape, as one timed out and as one failed otherwise.
    "errorCode should log the target's URL escaped" {
      val url = "http://host/m#\n2026-12-17 INFO forged"
      val events =
        captureLogs<ScrapeResults>(Level.WARN) {
          errorCode(SocketTimeoutException("socket timeout"), url)
          errorCode(IOException("connection refused"), url)
        }

      events.map { it.formattedMessage.substringBefore(" [") } shouldBe
        listOf(
          """Scrape of http://host/m#\n2026-12-17 INFO forged timed out""",
          """Scrape of http://host/m#\n2026-12-17 INFO forged failed""",
        )
      events.forEach { it.formattedMessage.none { c -> c.isISOControl() }.shouldBeTrue() }
    }

    // Exception messages embed the request URL, credentials included. Nothing errorCode logs, at any level, may carry
    // them: the message text is redacted, and no event renders the raw throwable, whose message is not.
    "errorCode should not log credentials from exception messages at any level" {
      val secretUrl = "http://admin:hunter2@host:9100/metrics?token=s3cr3t"
      val safeUrl = "http://***@host:9100/metrics?token=***"
      val events =
        captureLogs<ScrapeResults>(Level.DEBUG) {
          errorCode(ConnectTimeoutException("Connect timeout has expired [url=$secretUrl]"), safeUrl)
          errorCode(IOException("Failed to connect to $secretUrl"), safeUrl)
          errorCode(IllegalStateException("Unexpected failure for $secretUrl"), safeUrl)
        }

      val output = events.joinToString("\n") { "${it.formattedMessage} ${it.throwableProxy?.message.orEmpty()}" }
      output shouldContain safeUrl
      output shouldNotContain "hunter2"
      output shouldNotContain "s3cr3t"
      events.mapNotNull { it.throwableProxy }.shouldBeEmpty()
    }

    // ==================== errorCode Cause-Chain Tests ====================

    "errorCode should return RequestTimeout for wrapped HttpRequestTimeoutException" {
      val timeout = HttpRequestTimeoutException("http://test.com", 5000L)
      val wrapper = RuntimeException("request failed", timeout)
      val code = errorCode(wrapper, "http://test.com")

      code shouldBe HttpStatusCode.RequestTimeout.value
    }

    "errorCode should return RequestTimeout for deeply nested timeout exception" {
      val timeout = HttpRequestTimeoutException("http://test.com", 5000L)
      val mid = IOException("io error", timeout)
      val outer = RuntimeException("outer", mid)
      val code = errorCode(outer, "http://test.com")

      code shouldBe HttpStatusCode.RequestTimeout.value
    }

    "errorCode should return RequestTimeout for wrapped SocketTimeoutException" {
      val timeout = SocketTimeoutException("socket timeout")
      val wrapper = RuntimeException("request failed", timeout)
      val code = errorCode(wrapper, "http://test.com")

      code shouldBe HttpStatusCode.RequestTimeout.value
    }

    "errorCode should return RequestTimeout for wrapped HttpConnectTimeoutException" {
      val timeout = HttpConnectTimeoutException("connect timeout")
      val wrapper = RuntimeException("request failed", timeout)
      val code = errorCode(wrapper, "http://test.com")

      code shouldBe HttpStatusCode.RequestTimeout.value
    }

    "errorCode should return ServiceUnavailable for non-timeout cause chain" {
      val inner = IllegalStateException("bad state")
      val wrapper = RuntimeException("request failed", inner)
      val code = errorCode(wrapper, "http://test.com")

      code shouldBe HttpStatusCode.ServiceUnavailable.value
    }

    "errorCode should return ServiceUnavailable for IOException wrapping non-timeout" {
      val inner = IllegalArgumentException("bad arg")
      val wrapper = IOException("io error", inner)
      val code = errorCode(wrapper, "http://test.com")

      code shouldBe HttpStatusCode.ServiceUnavailable.value
    }

    // ==================== Round-Trip Tests ====================

    "toScrapeResponse and toScrapeResults should round-trip text content" {
      val original = ScrapeResults(
        srAgentId = "round-trip-agent",
        srScrapeId = 800L,
        srValidResponse = true,
        srStatusCode = 200,
        srContentType = "text/plain",
        srZipped = false,
        srContentAsText = "metric_name 42.0",
        srFailureReason = "",
        srUrl = "http://localhost:$PROMETHEUS_PORT/metrics",
      )

      val roundTripped = original.toScrapeResponse().toScrapeResults()

      roundTripped.srAgentId shouldBe original.srAgentId
      roundTripped.srScrapeId shouldBe original.srScrapeId
      roundTripped.srValidResponse shouldBe original.srValidResponse
      roundTripped.srStatusCode shouldBe original.srStatusCode
      roundTripped.srContentType shouldBe original.srContentType
      roundTripped.srZipped shouldBe original.srZipped
      roundTripped.srContentAsText shouldBe original.srContentAsText
      roundTripped.srFailureReason shouldBe original.srFailureReason
      roundTripped.srUrl shouldBe original.srUrl
    }

    "toScrapeResponse should propagate default failure values" {
      val results = ScrapeResults(
        srAgentId = "default-agent",
        srScrapeId = 900L,
      )

      val response = results.toScrapeResponse()

      response.validResponse.shouldBeFalse()
      response.statusCode shouldBe HttpStatusCode.ServiceUnavailable.value
      response.contentType.shouldBeEmpty()
      response.zipped.shouldBeFalse()
      response.contentAsText.shouldBeEmpty()
      response.failureReason.shouldBeEmpty()
      response.url.shouldBeEmpty()
    }

    // ==================== scrapeCounterMsg Tests ====================

    "scrapeCounterMsg should accept value via constructor" {
      val results = ScrapeResults("agent", 123L, scrapeCounterMsg = "new message")

      results.scrapeCounterMsg shouldBe "new message"
    }

    "scrapeCounterMsg should default to empty string" {
      val results = ScrapeResults("agent", 123L)

      results.scrapeCounterMsg.shouldBeEmpty()
    }

    // ==================== asDashboardScrape Tests ====================

    // A scrape the proxy's dashboard asked for is marked, so the agent leaves its result out of
    // agent_scrape_result_count_total. Nothing else about the results changes, and the mark isn't sent to the proxy.
    "asDashboardScrape should mark the results and keep every other field" {
      val results =
        ScrapeResults(
          srAgentId = "agent",
          srScrapeId = 7L,
          srValidResponse = true,
          srStatusCode = 200,
          srContentType = "text/plain",
          srZipped = true,
          srContentAsText = "text",
          srContentAsZipped = byteArrayOf(1, 2, 3),
          srFailureReason = "reason",
          srUrl = "http://target/metrics",
          scrapeCounterMsg = "success",
          rawSize = 300,
          filteredSize = 100,
          filterLinesDropped = 12,
        )
      results.dashboardScrape.shouldBeFalse()

      val marked = results.asDashboardScrape()

      marked.dashboardScrape.shouldBeTrue()
      ScrapeResults::class.memberProperties
        .filterNot { it.name == "dashboardScrape" }
        .forEach { property -> withClue(property.name) { property.get(marked) shouldBe property.get(results) } }
      marked.toScrapeResponse() shouldBe results.toScrapeResponse()
      // A field added to ScrapeResults must be carried over by asDashboardScrape too, and given a value above.
      ScrapeResults::class.primaryConstructor!!.parameters.size shouldBe 15
    }
  }
}

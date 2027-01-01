@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import ch.qos.logback.classic.spi.ILoggingEvent
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.withClue
import io.ktor.server.application.pluginOrNull
import io.ktor.server.plugins.calllogging.CallLogging
import com.pambrose.common.dsl.KtorDsl.newHttpClient
import com.pambrose.common.util.runCatchingCancellable
import io.kotest.core.spec.style.StringSpec
import io.prometheus.common.sendGet
import java.net.Socket
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import io.mockk.verify
import io.mockk.Called
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.ContentType.Text
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.calllogging.CallLoggingConfig
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.path
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.mockk.every
import io.mockk.mockk
import io.prometheus.Proxy
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.rawRequest
import io.prometheus.common.startAndAwaitReady
import io.ktor.util.cio.ChannelWriteException
import io.ktor.utils.io.ClosedByteChannelException
import io.ktor.utils.io.ClosedWriteChannelException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.time.Duration.Companion.seconds
import org.slf4j.event.Level
import ch.qos.logback.classic.Level as LogbackLevel
import io.ktor.server.cio.CIO as ServerCIO
import io.prometheus.common.proxyOptions
import io.prometheus.common.captureLogs
import io.prometheus.common.watchLogs
import io.prometheus.proxy.ProxyHttpConfig.configureKtorServer
import io.prometheus.proxy.ProxyUtils.respondWith
import io.prometheus.common.Exposition
import io.prometheus.common.dashboard.gunzip

// Tests for ProxyHttpConfig which configures Ktor server plugins for the proxy HTTP service.
// A few build Ktor's config objects directly; most run an embedded CIO server with the proxy's plugins installed.
class ProxyHttpConfigTest : StringSpec() {
  // ==================== Helper Methods ====================

  private fun callLogClientGone(
    call: ApplicationCall,
    cause: Throwable,
  ) {
    val method =
      ProxyHttpConfig::class.java.getDeclaredMethod("logClientGone", ApplicationCall::class.java, Throwable::class.java)
    method.isAccessible = true
    method.invoke(ProxyHttpConfig, call, cause)
  }

  private fun createTestProxy(args: List<String> = []): Proxy =
    Proxy(
      options = proxyOptions(args),
      inProcessServerName = "config-test-${System.nanoTime()}",
      testMode = true,
    )

  init {
    // ==================== Compression Priority Tests ====================

    "gzip should be preferred over deflate for large responses" {
      val proxy = createTestProxy()
      val largeContent = "a".repeat(2000)
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        configureKtorServer(proxy, isTestMode = true)
        routing {
          get("/large") { call.respondText(largeContent) }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val client = newHttpClient()

        val response = client.get("http://localhost:$port/large") {
          headers.append(HttpHeaders.AcceptEncoding, "gzip, deflate")
        }
        response.status shouldBe HttpStatusCode.OK
        response.headers[HttpHeaders.ContentEncoding] shouldBe "gzip"

        client.close()
      } finally {
        server.stop(0, 0)
      }
    }

    // Prometheus takes a protobuf scrape gzipped as it does a text one; served as bytes, it goes through the same
    // compression.
    "a large protobuf body should be gzipped too, and unzip to its own bytes" {
      val proxy = createTestProxy()
      val body = ByteArray(4096) { it.toByte() }
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        configureKtorServer(proxy, isTestMode = true)
        routing {
          get("/protobuf") {
            call.respondWith("", ContentType.parse(Exposition.PROTOBUF_MEDIA_TYPE), binary = BinaryBody(body))
          }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val client = newHttpClient()

        val response = client.get("http://localhost:$port/protobuf") {
          headers.append(HttpHeaders.AcceptEncoding, "gzip")
        }
        response.headers[HttpHeaders.ContentEncoding] shouldBe "gzip"
        gunzip(response.bodyAsBytes()).toList() shouldBe body.toList()

        client.close()
      } finally {
        server.stop(0, 0)
      }
    }

    "small responses should not be deflate-compressed" {
      val proxy = createTestProxy()
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        configureKtorServer(proxy, isTestMode = true)
        routing {
          get("/small") { call.respondText("tiny") }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val client = newHttpClient()

        val response = client.get("http://localhost:$port/small") {
          headers.append(HttpHeaders.AcceptEncoding, "deflate")
        }
        response.status shouldBe HttpStatusCode.OK
        response.headers[HttpHeaders.ContentEncoding] shouldBe null

        client.close()
      } finally {
        server.stop(0, 0)
      }
    }

    // Bug #6: gzip was missing minimumSize(1024), causing tiny responses
    // (even a few bytes) to be gzip-compressed with unnecessary overhead.
    // Both gzip and deflate should now skip compression for small responses.
    "Bug #6: small responses should not be gzip-compressed" {
      val proxy = createTestProxy()
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        configureKtorServer(proxy, isTestMode = true)
        routing {
          get("/small") { call.respondText("tiny") }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val client = newHttpClient()

        val response = client.get("http://localhost:$port/small") {
          headers.append(HttpHeaders.AcceptEncoding, "gzip")
        }
        response.status shouldBe HttpStatusCode.OK
        // Response should NOT be gzip-encoded because "tiny" is
        // well below the 1024-byte minimumSize threshold
        val encoding = response.headers[HttpHeaders.ContentEncoding]
        encoding shouldBe null

        client.close()
      } finally {
        server.stop(0, 0)
      }
    }

    // ==================== StatusPages Integration Tests ====================

    // Ktor can't read a request with a malformed percent-escape, and its exception quotes the raw request target, which
    // CIO passes with its control characters: the catch-all logged it whole, stack and all, and answered a 500, before
    // any login (December 4 audit, #13).
    "a request Ktor can't read should get a 400, logged only at DEBUG and with its text escaped" {
      val server =
        embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
          install(StatusPages) { with(ProxyHttpConfig) { configureStatusPages() } }
          routing { get("/x") { call.respondText(call.request.queryParameters["a"].orEmpty()) } }
        }

      try {
        val port = server.startAndAwaitReady()
        var statusLine = ""
        val events =
          captureLogs<ProxyHttpConfig>(LogbackLevel.DEBUG) { statusLine = rawStatusLine(port, "/x?a=%zz\u0001\u0007") }

        statusLine shouldStartWith "HTTP/1.1 400"
        events.filter { it.level.isGreaterOrEqual(LogbackLevel.WARN) }.shouldBeEmpty()
        val refusal = events.single { it.formattedMessage.startsWith("Refused a bad request") }
        refusal.formattedMessage shouldContain """\u0001\u0007"""
        refusal.formattedMessage.none { it.isISOControl() }.shouldBeTrue()
        refusal.throwableProxy.shouldBeNull()
      } finally {
        server.stop(0, 0)
      }
    }

    "an uncaught throwable should be a 500, logged with its message escaped" {
      val server =
        embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
          install(StatusPages) { with(ProxyHttpConfig) { configureStatusPages() } }
          routing { get("/throw") { throw IllegalStateException("bad\u001b[2J\r\nFORGED") } }
        }

      try {
        val port = server.startAndAwaitReady()
        val client = newHttpClient()
        val events =
          captureLogs<ProxyHttpConfig>(LogbackLevel.WARN) {
            client.get("http://localhost:$port/throw").status shouldBe HttpStatusCode.InternalServerError
          }
        client.close()

        val warning = events.single()
        warning.formattedMessage shouldBe "Throwable caught: IllegalStateException"
        val shown = warning.throwableProxy.shouldNotBeNull().message
        shown shouldBe """java.lang.IllegalStateException: bad\u001b[2J\r\nFORGED"""
      } finally {
        server.stop(0, 0)
      }
    }

    // A process that ran out of memory may no longer work, so it isn't answered as a 500 and kept serving; the agent
    // rethrows a JVM Error too (December 4 audit, #38).
    "a JVM Error should be rethrown, neither logged nor answered" {
      val call = mockk<ApplicationCall>(relaxed = true)

      val events =
        captureLogs<ProxyHttpConfig> {
          shouldThrow<OutOfMemoryError> { ProxyHttpConfig.respondToUncaught(call, OutOfMemoryError("test")) }
        }

      events.shouldBeEmpty()
      verify { call wasNot Called }
    }

    // The status line as plain text for a 404 with nothing to say: an unknown route, or a scrape of an unregistered
    // path, whose results carry no body. A 404 a route wrote a body for keeps it: the dashboards' Scrape now says there
    // why it refused, which the status line replaced.
    "the 404 handler should give a body only to a 404 without one" {
      val server =
        embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
          install(StatusPages) { with(ProxyHttpConfig) { configureStatusPages() } }
          routing {
            get("/explained") { call.respondText("/x isn't registered", Text.Plain, HttpStatusCode.NotFound) }
            get("/empty") { call.respondText("", Text.Plain, HttpStatusCode.NotFound) }
          }
        }

      try {
        val port = server.startAndAwaitReady()
        val client = newHttpClient()

        client.get("http://localhost:$port/explained").apply {
          status shouldBe HttpStatusCode.NotFound
          bodyAsText() shouldBe "/x isn't registered"
        }
        ["/empty", "/nonexistent"].forEach { path ->
          client.get("http://localhost:$port$path").apply {
            status shouldBe HttpStatusCode.NotFound
            bodyAsText() shouldBe "404 Not Found"
          }
        }

        client.close()
      } finally {
        server.stop(0, 0)
      }
    }

    // HTTP allows a HEAD's answer no body, and a client that reads none takes the text for the start of the next
    // answer.
    "the 404 handler should give a HEAD no body" {
      val server =
        embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
          install(StatusPages) { with(ProxyHttpConfig) { configureStatusPages() } }
          routing { get("/found") { call.respondText("found") } }
        }

      try {
        rawRequest(server.startAndAwaitReady(), "/nonexistent", method = "HEAD").also {
          it shouldStartWith "HTTP/1.1 404 Not Found\r\n"
          it shouldEndWith "\r\n\r\n"
        }
      } finally {
        server.stop(0, 0)
      }
    }

    // ==================== getFormattedLog Tests ====================
    // getFormattedLog, a member of the internal ProxyHttpConfig object, has two branches:
    // - Found (302): includes Location header in the log
    // - All other statuses: standard log format without Location

    "getFormattedLog should include Location header for Found status" {
      val mockCall = mockk<ApplicationCall>(relaxed = true)

      every { mockCall.response.status() } returns HttpStatusCode.Found
      every { mockCall.response.headers[HttpHeaders.Location] } returns "/new-path"
      every { mockCall.request.origin.remoteAddress } returns "192.168.1.1"

      val result = ProxyHttpConfig.getFormattedLog(mockCall)

      result shouldContain "302 Found"
      result shouldContain "/new-path"
      result shouldContain "192.168.1.1"
      result shouldContain "->"
    }

    "getFormattedLog should not include Location for non-Found status" {
      val mockCall = mockk<ApplicationCall>(relaxed = true)

      every { mockCall.response.status() } returns HttpStatusCode.OK
      every { mockCall.request.origin.remoteAddress } returns "10.0.0.1"

      val result = ProxyHttpConfig.getFormattedLog(mockCall)

      result shouldContain "200 OK"
      result shouldContain "10.0.0.1"
      result shouldNotContain "->"
    }

    "getFormattedLog should handle null status gracefully" {
      val mockCall = mockk<ApplicationCall>(relaxed = true)

      every { mockCall.response.status() } returns null
      every { mockCall.request.origin.remoteAddress } returns "127.0.0.1"

      val result = ProxyHttpConfig.getFormattedLog(mockCall)

      // Null status hits the else branch
      result shouldContain "null"
      result shouldContain "127.0.0.1"
    }

    // November 26 #42: CIO passes control characters other than whitespace in a request's method and target, so the
    // call log shows both escaped, and a long path cut, as the scrape route logs a path; raw, a client could forge
    // lines in the log.
    "getFormattedLog should show the request's method and path escaped" {
      val mockCall = mockk<ApplicationCall>(relaxed = true)

      every { mockCall.response.status() } returns HttpStatusCode.NotFound
      every { mockCall.request.origin.method } returns HttpMethod("GET\r\nX")
      every { mockCall.request.origin.uri } returns "/metrics\r\n200 OK: GET - /forged?token=abc"
      every { mockCall.request.origin.remoteAddress } returns "10.0.0.1"

      ProxyHttpConfig.getFormattedLog(mockCall) shouldBe
        """404 Not Found: GET\r\nX - /metrics\r\n200 OK: GET - /forged - 10.0.0.1"""

      every { mockCall.request.origin.uri } returns "/" + "a".repeat(200)

      ProxyHttpConfig.getFormattedLog(mockCall) shouldBe "404 Not Found: GET\\r\\nX - /${"a".repeat(63)}... - 10.0.0.1"
    }

    // The call log named the client by request.origin.remoteHost, which on CIO is the socket address's host name: a
    // reverse DNS lookup, on the call's own thread, for every connection a client opens, as long as the resolver takes,
    // with the proxy's log at DEBUG. It names the address the socket gives, escaped (December 16 review, #13).
    "getFormattedLog should name the client by its address, never looking its host name up" {
      val mockCall = mockk<ApplicationCall>(relaxed = true)

      every { mockCall.response.status() } returns HttpStatusCode.OK
      every { mockCall.request.origin.method } returns HttpMethod.Get
      every { mockCall.request.origin.uri } returns "/metrics"
      every { mockCall.request.origin.remoteAddress } returns "203.0.113.7\r\nforged"
      every { mockCall.request.origin.remoteHost } throws IllegalStateException("a reverse DNS lookup")

      ProxyHttpConfig.getFormattedLog(mockCall) shouldBe """200 OK: GET - /metrics - 203.0.113.7\r\nforged"""
    }

    // The StatusPages handler for a client that hung up, which the dashboards' servers install too
    "a call its client ended should be logged with its path escaped" {
      val mockCall = mockk<ApplicationCall>(relaxed = true)
      every { mockCall.request.origin.uri } returns "/metrics\r\nforged"

      val events =
        captureLogs<ProxyHttpConfig>(LogbackLevel.DEBUG) {
          callLogClientGone(mockCall, CancellationException("gone"))
          // One with no message read "CancellationException - null"
          callLogClientGone(mockCall, java.io.IOException())
        }

      events.map { it.formattedMessage } shouldBe
        [
          "Call to /metrics\\r\\nforged ended by the client: CancellationException - gone",
          "Call to /metrics\\r\\nforged ended by the client: IOException",
        ]
    }

    // Item 26: per-request call logging is emitted at DEBUG (not INFO) so that, at the default
    // INFO root level, the continuous scrape-rate stream does not bury real WARN/ERROR events.
    "Item 26: configureCallLogging should set the call-logging level to DEBUG" {
      val config = CallLoggingConfig()
      with(ProxyHttpConfig) { config.configureCallLogging() }

      config.level shouldBe Level.DEBUG
    }

    // The scrape server's call log: Ktor's CallLogging, with the proxy's filter and format, installed outside test mode
    // only while proxy.http.requestLoggingEnabled is on. A scrape and an unknown path are each logged once, at DEBUG,
    // as getFormattedLog formats it. CallLogging writes a call's line once its response is sent, which can be after the
    // client has read it and made its next request, so the two lines come in either order. HttpRequestLifecycle cancels
    // a call whose client has closed the connection by then, so the line is never written. Ktor's client closes each
    // connection as it reads the response, which lost a line now and then in CI, so the requests send Connection: close
    // (rawStatusLine), after which CIO stops watching for one. The spec sets the level as --log_level does, on the
    // io.prometheus loggers: the lines went to Ktor's own logger, which it doesn't set, so it never showed them.
    "the call log should log a scrape and another request at DEBUG, under the proxy's log level" {
      val proxy = createTestProxy(["-Dproxy.http.requestLoggingEnabled=true"])
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        configureKtorServer(proxy, isTestMode = false)
        routing { get("/metrics") { call.respondText("metric_value 1.0") } }
      }

      try {
        val port = server.startAndAwaitReady()

        // Only the two requests' lines: the readiness probe's can be written late too
        val requested = ["GET - /metrics - ", "GET - /unknown - "]

        fun isRequestLine(event: ILoggingEvent) = requested.any { it in event.formattedMessage }
        val logged =
          watchLogs(PROJECT_LOGGER, LogbackLevel.DEBUG) { events ->
            rawStatusLine(port, "/metrics") shouldBe "HTTP/1.1 200 OK"
            rawStatusLine(port, "/unknown") shouldBe "HTTP/1.1 404 Not Found"
            eventually(5.seconds) { events().count(::isRequestLine) shouldBe 2 }
          }.filter(::isRequestLine)

        logged.map { it.level } shouldBe [LogbackLevel.DEBUG, LogbackLevel.DEBUG]
        logged.map { it.loggerName }.toSet() shouldBe setOf("io.prometheus.proxy.RequestLog")
        logged.map { it.formattedMessage } shouldContainExactlyInAnyOrder
          ["200 OK: GET - /metrics - $LOOPBACK_HOST", "404 Not Found: GET - /unknown - $LOOPBACK_HOST"]
      } finally {
        server.stop(0, 0)
      }
    }

    "the call log should be installed only with requestLoggingEnabled on, and never in test mode" {
      // The setting, whether the server is in test mode, and whether CallLogging should be installed
      [Triple(true, false, true), Triple(true, true, false), Triple(false, false, false)].forEach { row ->
        val (loggingEnabled, isTestMode, installed) = row
        val proxy = createTestProxy(["-Dproxy.http.requestLoggingEnabled=$loggingEnabled"])
        val server =
          embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) { configureKtorServer(proxy, isTestMode) }

        try {
          // Returns once the module is installed, which is all pluginOrNull reads.
          server.startSuspend(wait = false)
          withClue(row) { (server.application.pluginOrNull(CallLogging) != null) shouldBe installed }
        } finally {
          server.stop(0, 0)
        }
      }
    }

    // ==================== configureKtorServer Integration Tests ====================
    // These tests verify the full configureKtorServer() function by running an embedded server
    // with every plugin but CallLogging, which test mode leaves out, then making HTTP requests to verify behavior.

    // Ktor's DefaultHeaders named Ktor and its version in a Server header, and the proxy added X-Engine: Ktor, on every
    // response, which told a scanner which server and version answered. Only the Date stays.
    "configureKtorServer should send a Date header, and no Server or X-Engine header" {
      val proxy = createTestProxy()
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        configureKtorServer(proxy, isTestMode = true)
        routing {
          get("/test") { call.respondText("hello") }
        }
      }

      try {
        val port = server.startAndAwaitReady()
        val client = newHttpClient()

        val response = client.get("http://localhost:$port/test")
        response.status shouldBe HttpStatusCode.OK
        response.headers[HttpHeaders.Date].shouldNotBeNull()
        response.headers[HttpHeaders.Server].shouldBeNull()
        response.headers["X-Engine"].shouldBeNull()
        response.bodyAsText() shouldBe "hello"

        client.close()
      } finally {
        server.stop(0, 0)
      }
    }

    "configureKtorServer should handle NotFound via StatusPages" {
      val proxy = createTestProxy()
      val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        configureKtorServer(proxy, isTestMode = true)
        routing { }
      }

      try {
        val port = server.startAndAwaitReady()
        val client = newHttpClient()

        val response = client.get("http://localhost:$port/nonexistent")
        response.status shouldBe HttpStatusCode.NotFound
        response.bodyAsText() shouldContain "404"
        response.bodyAsText() shouldContain "Not Found"
        response.headers[HttpHeaders.Server].shouldBeNull()

        client.close()
      } finally {
        server.stop(0, 0)
      }
    }

    // A client that disconnects while its response is being written makes the write fail with a ChannelIOException
    // (ChannelWriteException caused by a closed channel). Like a cancellation, that is routine, not a server error.
    "configureKtorServer should log a write to a disconnected client at DEBUG, not WARN" {
      val events =
        captureProxyHttpConfigLogs { client, baseUrl ->
          // The server sends nothing once its write has failed, so the request would wait out the client's 15s
          // request timeout; the handler has logged long before this one.
          withTimeoutOrNull(2.seconds) { runCatchingCancellable { client.get("$baseUrl/write-failed") } }
        }

      events.map { it.formattedMessage }.filter { "ChannelWriteException" in it }.shouldNotBeEmpty()
      events.filter { it.level == LogbackLevel.WARN }.shouldBeEmpty()
    }

    "configureKtorServer should handle exceptions via StatusPages and log them at WARN" {
      val events =
        captureProxyHttpConfigLogs { client, baseUrl ->
          val response = client.get("$baseUrl/throw")
          response.status shouldBe HttpStatusCode.InternalServerError
          response.headers[HttpHeaders.Server].shouldBeNull()
        }

      events.filter { it.level == LogbackLevel.WARN }.map { it.throwableProxy?.className } shouldContain
        IllegalStateException::class.java.name
    }

    // Ktor's HttpRequestLifecycle cancels a call when its client disconnects, which happens on every scrape Prometheus
    // abandons at its own timeout. The catch-all handler logged each one at WARN with a stack trace.
    "configureKtorServer should log a call cancelled by a client disconnect at DEBUG, not WARN" {
      val events =
        captureProxyHttpConfigLogs { client, baseUrl ->
          runCatchingCancellable { client.get("$baseUrl/cancelled") }
        }

      events.map { it.formattedMessage }.filter { "CancellationException" in it }.shouldNotBeEmpty()
      events.filter { it.level == LogbackLevel.WARN }.shouldBeEmpty()
    }

    // The same, on a real connection, with the call log on, as it is by default, or off, as the dashboards have it, and
    // what Ktor logs too: it answered a call its client had left, which failed, and logged an ERROR with a stack trace
    // for each scrape Prometheus gave up on.
    "a call whose client hangs up should leave one line, at DEBUG, and none of Ktor's" {
      [true, false].forEach { isLoggingEnabled ->
        withClue("with the call log ${if (isLoggingEnabled) "on" else "off"}") {
          val events = logsOfHangUp(isLoggingEnabled) { awaitCancellation() }

          events.single().apply {
            loggerName shouldBe ProxyHttpConfig::class.java.name
            level shouldBe LogbackLevel.DEBUG
            formattedMessage shouldStartWith "Call to /gone ended by the client: CancellationException"
          }
        }
      }
    }

    // Ktor logged the call's cancellation in the failure's place, which said nothing of what had gone wrong.
    "a failure thrown as its client hangs up should be logged, a JVM Error at ERROR" {
      suspend fun logged(failure: Throwable): List<Pair<LogbackLevel, String?>> =
        logsOfHangUp {
          try {
            awaitCancellation()
          } catch (_: CancellationException) {
            throw failure
          }
        }.filter { it.level.isGreaterOrEqual(LogbackLevel.WARN) }
          .map { it.level to it.throwableProxy?.className }

      logged(IllegalStateException("Test error")) shouldBe
        [LogbackLevel.WARN to IllegalStateException::class.java.name]
      logged(OutOfMemoryError("Test error")) shouldBe [LogbackLevel.ERROR to OutOfMemoryError::class.java.name]
      // The client's fault, which any client can repeat at will, so at DEBUG, as when it waits for the answer
      logged(BadRequestException("Test error")).shouldBeEmpty()
    }

    "a call cancelled while its client still waits should be answered with a 500" {
      captureProxyHttpConfigLogs { client, baseUrl ->
        client.get("$baseUrl/cancelled").status shouldBe HttpStatusCode.InternalServerError
      }
    }

    // A compressed response is written through a channel of Ktor's own, which is closed, not failed, once the client's
    // connection is, and so logged a WARN with a stack trace. A failure of the response's own closes it too.
    "a compressed write to a disconnected client should be logged at DEBUG, and a failed response still at WARN" {
      suspend fun levelsFor(route: String): Set<LogbackLevel> =
        captureProxyHttpConfigLogs { client, baseUrl -> client.get("$baseUrl$route") }.map { it.level }.toSet()

      levelsFor("/compressed-write-failed") shouldBe setOf(LogbackLevel.DEBUG)
      levelsFor("/response-failed") shouldBe setOf(LogbackLevel.WARN)
    }
  }

  // The routes captureProxyHttpConfigLogs serves, each failing with the exception built here.
  private val failingRoutes: Map<String, () -> Throwable> =
    mapOf(
      "/cancelled" to { CancellationException("Call context was cancelled by `HttpRequestLifecycle` plugin") },
      "/write-failed" to { ChannelWriteException(exception = ClosedWriteChannelException(IOException("Broken pipe"))) },
      "/compressed-write-failed" to { ClosedByteChannelException(IOException("Broken pipe")) },
      "/response-failed" to { ClosedByteChannelException(IllegalStateException("Test error")) },
      "/throw" to { IllegalStateException("Test error") },
    )

  // Serves [route] at /gone with the scrape port's plugins, hangs up on it as it runs, and returns what the call left
  // in Ktor's log, the call log, and ProxyHttpConfig's, DEBUG and up, once it has ended.
  private suspend fun logsOfHangUp(
    isLoggingEnabled: Boolean = true,
    route: suspend RoutingContext.() -> Unit,
  ): List<ILoggingEvent> {
    // The whole call's job, which ends after all that handles its failure; the route's own ends before
    val called = CompletableDeferred<Job>()
    val running = CompletableDeferred<Unit>()
    val probe =
      createApplicationPlugin("CallProbe") {
        onCall { call -> if (call.request.path() == "/gone") called.complete(call.coroutineContext.job) }
      }
    val server =
      embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        configureKtorServer(isLoggingEnabled)
        install(probe)
        routing {
          get("/gone") {
            running.complete(Unit)
            route()
          }
        }
      }

    return try {
      val port = server.startAndAwaitReady()
      var events: List<ILoggingEvent> = []
      var requestLines: List<ILoggingEvent> = []
      val byKtor =
        captureLogs(KTOR_LOGGER, LogbackLevel.DEBUG) {
          requestLines =
            captureLogs(ProxyHttpConfig.REQUEST_LOGGER, LogbackLevel.DEBUG) {
              events =
                captureLogs<ProxyHttpConfig>(LogbackLevel.DEBUG) {
                  withContext(Dispatchers.IO) {
                    Socket(LOOPBACK_HOST, port).use { socket ->
                      socket.sendGet("/gone")
                      running.await()
                    }
                  }
                  called.await().join()
                }
            }
        }
      // Less the readiness probe's, whose line can be written late
      (events + requestLines + byKtor).filter { "/__readiness__" !in it.formattedMessage }
    } finally {
      server.stop(0, 0)
    }
  }

  // Runs [block] with a client and the base URL of a proxy-configured server that serves [failingRoutes], and returns
  // what ProxyHttpConfig logged at DEBUG and above. The server's handlers finish before the response is sent, so the
  // events are complete once [block] returns.
  private suspend fun captureProxyHttpConfigLogs(
    block: suspend (client: HttpClient, baseUrl: String) -> Unit,
  ): List<ILoggingEvent> {
    val proxy = createTestProxy()
    val server =
      embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        configureKtorServer(proxy, isTestMode = true)
        routing {
          failingRoutes.forEach { (route, failure) -> get(route) { throw failure() } }
        }
      }

    return try {
      val port = server.startAndAwaitReady()
      captureLogs<ProxyHttpConfig>(LogbackLevel.DEBUG) {
        val client = newHttpClient()
        client.use { client ->
          block(client, "http://localhost:$port")
        }
      }
    } finally {
      server.stop(0, 0)
    }
  }

  // The status line of a GET of [target], sent as is, which a client library would encode first.
  private suspend fun rawStatusLine(
    port: Int,
    target: String,
  ): String =
    withContext(Dispatchers.IO) {
      Socket(LOOPBACK_HOST, port).use { socket ->
        socket.soTimeout = 5_000
        socket.sendGet(target, "Connection: close\r\n")
        socket.getInputStream().bufferedReader(Charsets.ISO_8859_1).readLine().orEmpty()
      }
    }

  private companion object {
    // Ktor's own, the application's, to which it logs a failure that nothing handles
    const val KTOR_LOGGER = "io.ktor.server.Application"

    // The logger --log_level sets, which those of the proxy's classes follow
    const val PROJECT_LOGGER = "io.prometheus"
  }
}

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeEmpty
import io.kotest.matchers.string.shouldNotContain
import io.prometheus.common.Utils.HostPort
import io.prometheus.common.Utils.appendQueryParams
import io.prometheus.common.Utils.defaultEmptyJsonObject
import io.prometheus.common.Utils.exceptionDetails
import io.prometheus.common.Utils.failureKey
import io.prometheus.common.Utils.logStreamFailure
import io.prometheus.common.Utils.parseEndpointList
import io.prometheus.common.Utils.parseHostPort
import io.prometheus.common.Utils.sanitizeQueryParams
import io.prometheus.common.Utils.sanitizeUrl
import io.prometheus.common.Utils.setLogLevel
import io.prometheus.common.Utils.suppressKotlinLoggingStartupMessage
import io.prometheus.common.Utils.toJsonElement
import io.prometheus.common.Utils.sanitizeUrlsInText
import io.prometheus.common.TestPorts.PROMETHEUS_PORT
import io.prometheus.common.TestPorts.PROXY_AGENT_PORT
import io.prometheus.common.TestPorts.PROXY_HTTP_PORT
import io.prometheus.BuildConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Paths

class UtilsTest : StringSpec() {
  // ==================== Type Check Helper ====================

  private inline fun <reified T> Any.shouldBeInstanceOf() {
    (this is T).shouldBeTrue()
  }

  // The setLogLevel tests set the root logger's level, which is JVM-wide, so each test puts back the level the spec
  // found, not a fixed INFO, which changed the level for every later spec in the JVM that had set another.
  private val rootLogger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
  private lateinit var originalLogLevel: Level

  // The names setLogLevel takes, each with the level it sets, which differs from the one before it.
  private val levelsByName =
    [
      "trace" to Level.TRACE,
      "debug" to Level.DEBUG,
      "info" to Level.INFO,
      "warn" to Level.WARN,
      "error" to Level.ERROR,
      "off" to Level.OFF,
    ]

  // Runs block with kotlin-logging's process-wide startup-message flag set to value, then restores it.
  private inline fun withStartupMessage(
    value: Boolean,
    block: () -> Unit,
  ) {
    val previous = KotlinLoggingConfiguration.logStartupMessage
    KotlinLoggingConfiguration.logStartupMessage = value
    try {
      block()
    } finally {
      KotlinLoggingConfiguration.logStartupMessage = previous
    }
  }

  init {
    beforeSpec {
      originalLogLevel = rootLogger.level
    }

    afterTest {
      rootLogger.level = originalLogLevel
    }

    // ==================== appendQueryParams Tests ====================
    // The input is an already-encoded query string (formUrlEncode output): raw =/& delimiters with
    // percent-encoded keys/values. appendQueryParams appends it verbatim, preserving the encoding.

    "appendQueryParams should append an encoded query string to a base url without query" {
      val url = appendQueryParams("http://localhost:$PROXY_HTTP_PORT/metrics", "foo=bar&baz=qux")

      url shouldBe "http://localhost:$PROXY_HTTP_PORT/metrics?foo=bar&baz=qux"
    }

    "appendQueryParams should append to a base url with an existing query using &" {
      val url = appendQueryParams("http://localhost:$PROXY_HTTP_PORT/metrics?existing=1", "foo=bar")

      url shouldBe "http://localhost:$PROXY_HTTP_PORT/metrics?existing=1&foo=bar"
    }

    "appendQueryParams should not add a separator when the base url already ends with ? or &" {
      appendQueryParams("http://localhost:$PROXY_HTTP_PORT/metrics?", "foo=bar") shouldBe
        "http://localhost:$PROXY_HTTP_PORT/metrics?foo=bar"
    }

    // The HTTP client writes the URL into the request line as it is, so CR and LF would start a second request to the
    // target (December 4 audit, #5); no encoded query has a character outside printable ASCII.
    "appendQueryParams should refuse a query with a character outside printable ASCII" {
      listOf("a=b HTTP/1.1\r\nHost: other\r\n\r\nGET /admin", "a=b\nc", "a=b c", "a=\u007F", "a=\u00e9").forEach {
        shouldThrow<IllegalArgumentException> {
          appendQueryParams("http://localhost:$PROXY_HTTP_PORT/metrics", it)
        }.message.shouldNotBeNull() shouldNotContain "a="
      }
    }

    "appendQueryParams should take every printable ASCII character" {
      val printable = ('!'..'~').joinToString("")
      appendQueryParams("http://localhost:$PROXY_HTTP_PORT/metrics", printable) shouldBe
        "http://localhost:$PROXY_HTTP_PORT/metrics?$printable"
    }

    "appendQueryParams should return the base url unchanged for blank params" {
      appendQueryParams(
        "http://localhost:$PROXY_HTTP_PORT/metrics",
        "",
      ) shouldBe "http://localhost:$PROXY_HTTP_PORT/metrics"
    }

    // The fix: an encoded delimiter inside a value must stay encoded, not be decoded into a real
    // & (which would split one param into two) or # (which would start a URL fragment).
    "appendQueryParams should preserve encoded delimiters inside a value" {
      appendQueryParams("http://localhost:$PROXY_HTTP_PORT/metrics", "q=a%26b%23c") shouldBe
        "http://localhost:$PROXY_HTTP_PORT/metrics?q=a%26b%23c"
    }

    // ==================== lowercase Tests ====================

    "lowercase should convert string to lowercase" {
      "HELLO".lowercase() shouldBe "hello"
      "Hello World".lowercase() shouldBe "hello world"
      "MixedCase123".lowercase() shouldBe "mixedcase123"
    }

    "lowercase should handle empty string" {
      "".lowercase() shouldBe ""
    }

    "lowercase should handle already lowercase string" {
      "already lowercase".lowercase() shouldBe "already lowercase"
    }

    // ==================== defaultEmptyJsonObject Tests ====================

    "defaultEmptyJsonObject should return original string if not empty" {
      """{"key":"value"}""".defaultEmptyJsonObject() shouldBe """{"key":"value"}"""
      "some content".defaultEmptyJsonObject() shouldBe "some content"
    }

    "defaultEmptyJsonObject should return empty JSON object for empty string" {
      "".defaultEmptyJsonObject() shouldBe "{}"
    }

    // ==================== toJsonElement Tests ====================

    "toJsonElement should parse valid JSON object" {
      val json = """{"key":"value"}"""
      val element = json.toJsonElement()

      element.shouldBeInstanceOf<JsonObject>()
    }

    "toJsonElement should parse empty JSON object" {
      val json = "{}"
      val element = json.toJsonElement()

      element.shouldBeInstanceOf<JsonObject>()
    }

    "toJsonElement should throw for invalid JSON" {
      shouldThrow<Exception> {
        "not valid json".toJsonElement()
      }
    }

    // ==================== setLogLevel Tests ====================

    // Each name sets its own level on the root logger, the default, and each differs from the one before it, so a name
    // that set nothing, or another name's level, fails; not throwing was all these checked.
    "setLogLevel should set the level each name names" {
      levelsByName.forEach { (name, level) ->
        setLogLevel("test", name)
        rootLogger.level shouldBe level
      }
    }

    "setLogLevel should be case insensitive" {
      levelsByName.forEach { (name, level) ->
        setLogLevel("test", name.uppercase())
        rootLogger.level shouldBe level
        setLogLevel("test", name.replaceFirstChar { it.uppercase() })
        rootLogger.level shouldBe level
      }
    }

    // "all" is no longer a valid level: ch.qos.logback.classic.Level.ALL is deprecated, so the
    // "all" branch was removed from setLogLevel(). It now throws like any other unknown level.
    "setLogLevel should reject all (Level.ALL is deprecated)" {
      shouldThrow<IllegalArgumentException> { setLogLevel("test", "all") }
      shouldThrow<IllegalArgumentException> { setLogLevel("test", "ALL") }
    }

    "setLogLevel should throw for invalid log level" {
      val exception = shouldThrow<IllegalArgumentException> {
        setLogLevel("test", "invalid")
      }

      exception.message shouldContain "Invalid"
      exception.message shouldContain "log level"
    }

    // Without Logback, as in an app that embeds the agent and logs with another SLF4J provider, a level is checked,
    // and set no further, with a warning
    "setLogLevel without Logback should warn and leave the level, and still refuse an invalid one" {
      val logger = LoggerFactory.getLogger("io.prometheus.no.logback") as Logger
      logger.level = Level.INFO

      val logged = captureLogs("io.prometheus.no.logback") { setLogLevel("test", "trace", logger.name, false) }

      logger.level shouldBe Level.INFO
      logged.map { it.formattedMessage } shouldBe ["Cannot set log level: SLF4J binding is not Logback"]
      shouldThrow<IllegalArgumentException> { setLogLevel("test", "invalid", logger.name, false) }
    }

    "setLogLevel with Logback should set the logger's level" {
      val logger = LoggerFactory.getLogger("io.prometheus.with.logback") as Logger

      Utils.isLogbackPresent.shouldBeTrue()
      setLogLevel("test", "WARN", logger.name)

      logger.level shouldBe Level.WARN
    }

    // The library leaves Logback to the app that embeds it, so no class of the agent's but the one setLogLevel calls
    // once it has found Logback may link against it: one that did would fail to load without it
    "no main class but LogbackLevels should name a Logback class" {
      val classes = Paths.get(Utils::class.java.protectionDomain.codeSource.location.toURI())
      val naming =
        Files.walk(classes).use { paths ->
          paths
            .filter { it.toString().endsWith(".class") }
            .filter { "ch/qos/logback".toByteArray().let { needle -> Files.readAllBytes(it).contains(needle) } }
            .map { classes.relativize(it).toString() }
            .toList()
        }

      naming shouldBe ["io/prometheus/common/LogbackLevels.class"]
    }

    // ==================== suppressKotlinLoggingStartupMessage Tests ====================

    "suppressKotlinLoggingStartupMessage should turn the startup message off when nothing configures it" {
      withStartupMessage(true) {
        suppressKotlinLoggingStartupMessage(property = null, envVar = null)
        KotlinLoggingConfiguration.logStartupMessage.shouldBeFalse()
      }
    }

    "suppressKotlinLoggingStartupMessage should leave an explicit system property in charge" {
      withStartupMessage(true) {
        suppressKotlinLoggingStartupMessage(property = "true", envVar = null)
        KotlinLoggingConfiguration.logStartupMessage.shouldBeTrue()
      }
    }

    "suppressKotlinLoggingStartupMessage should leave an explicit env var in charge" {
      withStartupMessage(true) {
        suppressKotlinLoggingStartupMessage(property = null, envVar = "true")
        KotlinLoggingConfiguration.logStartupMessage.shouldBeTrue()
      }
    }

    // ==================== getVersionDesc Tests ====================

    "getVersionDesc should return non-empty string" {
      val versionDesc = Utils.getVersionDesc(false)

      versionDesc.shouldNotBeEmpty()
    }

    // --version's JSON form, which a script reads, so it must parse, and give the version the plain form gives
    "getVersionDesc should return JSON when requested" {
      val versionDesc = Json.parseToJsonElement(Utils.getVersionDesc(true)).jsonObject

      versionDesc.keys shouldBe ["version", "release_date", "build_time"]
      versionDesc.getValue("version").jsonPrimitive.content shouldBe BuildConfig.APP_VERSION
      Utils.getVersionDesc(false) shouldContain "Version: ${BuildConfig.APP_VERSION}"
    }

    // Bug #19: VersionValidator was removed — version printing now happens after parsing
    // in BaseOptions, not inside a JCommander validator that calls exitProcess.
    "getVersionDesc should be callable without triggering exitProcess" {
      // Before the fix, calling VersionValidator.validate() would call exitProcess(0).
      // Now getVersionDesc is a standalone utility — calling it must not exit the JVM.
      val plainDesc = Utils.getVersionDesc(false)
      val jsonDesc = Utils.getVersionDesc(true)

      plainDesc.shouldNotBeEmpty()
      jsonDesc.shouldNotBeEmpty()
    }

    // ==================== parseHostPort Tests ====================

    "parseHostPort should parse simple host and port" {
      val result = parseHostPort("localhost:$PROXY_HTTP_PORT", PROXY_AGENT_PORT)

      result shouldBe HostPort("localhost", PROXY_HTTP_PORT)
    }

    "parseHostPort should use default port when no port specified" {
      val result = parseHostPort("example.com", PROXY_AGENT_PORT)

      result shouldBe HostPort("example.com", PROXY_AGENT_PORT)
    }

    "parseHostPort should handle bracketed IPv6 with port" {
      val result = parseHostPort("[::1]:$PROXY_AGENT_PORT", PROMETHEUS_PORT)

      result shouldBe HostPort("::1", PROXY_AGENT_PORT)
    }

    "parseHostPort should handle bracketed IPv6 without port" {
      val result = parseHostPort("[::1]", PROXY_AGENT_PORT)

      result shouldBe HostPort("::1", PROXY_AGENT_PORT)
    }

    "parseHostPort should handle unbracketed IPv6 without port" {
      val result = parseHostPort("::1", PROXY_AGENT_PORT)

      result shouldBe HostPort("::1", PROXY_AGENT_PORT)
    }

    "parseHostPort should handle full IPv6 address without brackets" {
      val result = parseHostPort("2001:db8::1", PROXY_AGENT_PORT)

      result shouldBe HostPort("2001:db8::1", PROXY_AGENT_PORT)
    }

    "parseHostPort should handle IPv4 address with port" {
      val result = parseHostPort("192.168.1.100:5000", PROXY_AGENT_PORT)

      result shouldBe HostPort("192.168.1.100", 5000)
    }

    "parseHostPort should handle IPv4 address without port" {
      val result = parseHostPort("192.168.1.100", PROXY_AGENT_PORT)

      result shouldBe HostPort("192.168.1.100", PROXY_AGENT_PORT)
    }

    "parseHostPort should handle hostname with custom port" {
      val result = parseHostPort("proxy.example.org:$PROMETHEUS_PORT", PROXY_AGENT_PORT)

      result shouldBe HostPort("proxy.example.org", PROMETHEUS_PORT)
    }

    "parseHostPort should throw for malformed IPv6 with missing close bracket" {
      val exception = shouldThrow<IllegalArgumentException> {
        parseHostPort("[::1", PROXY_AGENT_PORT)
      }
      exception.message shouldContain "missing closing bracket"
    }

    "parseHostPort should throw for malformed IPv6 with content after unclosed bracket" {
      val exception = shouldThrow<IllegalArgumentException> {
        parseHostPort("[2001:db8::1", PROXY_AGENT_PORT)
      }
      exception.message shouldContain "missing closing bracket"
    }

    "parseHostPort should handle bracketed full IPv6 with port" {
      val result = parseHostPort("[2001:db8::1]:8443", PROXY_AGENT_PORT)

      result shouldBe HostPort("2001:db8::1", 8443)
    }

    // An endpoint with no host parsed to HostPort("", port), which passed startup and failed later: as the first
    // endpoint, with a message about a Netty channel, and as a failover entry, on each connect attempt that reached it.
    "parseHostPort should throw for an endpoint with no host" {
      [":$PROXY_AGENT_PORT", "[]:$PROXY_AGENT_PORT", "[]", "[ ]:$PROXY_AGENT_PORT"].forEach { hostPort ->
        val exception = shouldThrow<IllegalArgumentException> { parseHostPort(hostPort, PROXY_AGENT_PORT) }
        exception.message shouldBe "No host in '$hostPort'"
      }
    }

    // A port written without its colon after a bracketed IPv6 address was dropped, and the default port dialed.
    "parseHostPort should throw for text after a bracketed IPv6 address that isn't a port" {
      ["[::1]$PROXY_AGENT_PORT", "[::1]x", "[::1] :$PROXY_AGENT_PORT"].forEach { hostPort ->
        val exception = shouldThrow<IllegalArgumentException> { parseHostPort(hostPort, PROXY_AGENT_PORT) }
        exception.message shouldContain "after the closing bracket"
        exception.message shouldContain "'$hostPort'"
      }
    }

    // M4: parseHostPort now validates port values with descriptive error messages
    // instead of throwing raw NumberFormatException.
    "parseHostPort should throw IllegalArgumentException for non-numeric port" {
      val exception = shouldThrow<IllegalArgumentException> {
        parseHostPort("host:abc", PROXY_AGENT_PORT)
      }
      exception.message shouldContain "host:abc"
      exception.message shouldContain "abc"
    }

    "parseHostPort should throw IllegalArgumentException for port above 65535" {
      val exception = shouldThrow<IllegalArgumentException> {
        parseHostPort("host:99999", PROXY_AGENT_PORT)
      }
      exception.message shouldContain "host:99999"
    }

    "parseHostPort should throw IllegalArgumentException for negative port" {
      val exception = shouldThrow<IllegalArgumentException> {
        parseHostPort("host:-1", PROXY_AGENT_PORT)
      }
      exception.message shouldContain "host:-1"
    }

    "parseHostPort should throw IllegalArgumentException for non-numeric port in bracketed IPv6" {
      val exception = shouldThrow<IllegalArgumentException> {
        parseHostPort("[::1]:abc", PROXY_AGENT_PORT)
      }
      exception.message shouldContain "abc"
    }

    "parseHostPort should throw IllegalArgumentException for out-of-range port in bracketed IPv6" {
      val exception = shouldThrow<IllegalArgumentException> {
        parseHostPort("[::1]:70000", PROXY_AGENT_PORT)
      }
      exception.message shouldContain "70000"
    }

    "parseHostPort should handle port 0" {
      val result = parseHostPort("host:0", PROXY_AGENT_PORT)

      result shouldBe HostPort("host", 0)
    }

    "parseHostPort should handle maximum port number" {
      val result = parseHostPort("host:65535", PROXY_AGENT_PORT)

      result shouldBe HostPort("host", 65535)
    }

    // ==================== HostPort Data Class Tests ====================

    "HostPort should support equality" {
      val hp1 = HostPort("localhost", PROXY_HTTP_PORT)
      val hp2 = HostPort("localhost", PROXY_HTTP_PORT)
      val hp3 = HostPort("localhost", PROMETHEUS_PORT)

      (hp1 == hp2) shouldBe true
      (hp1 == hp3) shouldBe false
    }

    "HostPort should support copy" {
      val hp = HostPort("localhost", PROXY_HTTP_PORT)
      val copied = hp.copy(port = PROMETHEUS_PORT)

      copied.host shouldBe "localhost"
      copied.port shouldBe PROMETHEUS_PORT
    }

    // ==================== logStreamFailure Tests ====================

    // A stream ending UNAVAILABLE is the proxy going away, routine during an outage, and each disconnect wrote one to
    // three ERROR stack traces (October #17).
    "logStreamFailure should log an UNAVAILABLE stream end at WARN without a stack trace, and others at ERROR" {
      val loggerName = "io.prometheus.common.LogStreamFailureTest"
      val streamLogger = KotlinLogging.logger(loggerName)

      val unavailable =
        captureLogs(loggerName) {
          streamLogger.logStreamFailure("readRequestsFromProxy", StatusRuntimeException(Status.UNAVAILABLE))
        }
      val internal =
        captureLogs(loggerName) {
          streamLogger.logStreamFailure("readRequestsFromProxy", StatusRuntimeException(Status.INTERNAL))
        }

      unavailable.single().level shouldBe Level.WARN
      unavailable.single().throwableProxy.shouldBeNull()
      unavailable.single().formattedMessage shouldContain "readRequestsFromProxy"
      internal.single().level shouldBe Level.ERROR
      internal.single().throwableProxy.shouldNotBeNull()
    }

    // ==================== exceptionDetails Tests ====================

    "exceptionDetails should include status code" {
      val status = Status.UNAVAILABLE.withDescription("service down")
      val exception = RuntimeException("connection lost")

      val details = status.exceptionDetails(exception)

      details shouldContain "UNAVAILABLE"
    }

    "exceptionDetails should include description" {
      val status = Status.NOT_FOUND.withDescription("agent not found")
      val exception = RuntimeException("missing")

      val details = status.exceptionDetails(exception)

      details shouldContain "agent not found"
    }

    "exceptionDetails should include exception message" {
      val status = Status.INTERNAL
      val exception = IllegalStateException("something broke")

      val details = status.exceptionDetails(exception)

      details shouldContain "something broke"
    }

    "exceptionDetails should include exception class name" {
      val status = Status.CANCELLED
      val exception = java.io.IOException("timeout")

      val details = status.exceptionDetails(exception)

      details shouldContain "IOException"
    }

    // An exception with no message left a dangling " - " after its class.
    "exceptionDetails should name an exception with no message by its class alone" {
      val details = Status.CANCELLED.withDescription("gone").exceptionDetails(java.io.IOException())

      details shouldBe "CANCELLED gone IOException"
    }

    // ==================== failureKey Tests ====================

    // gRPC's DEADLINE_EXCEEDED description carries the call's elapsed time, so keyed by message, a call that kept
    // timing out read as a new failure every time (November #9, #39). Status.fromThrowable finds a wrapped status.
    "failureKey should key a gRPC failure by its status code, whatever its description, wrapped or not" {
      failureKey(deadlineExceeded("29.999954000")) shouldBe "DEADLINE_EXCEEDED"
      failureKey(deadlineExceeded("29.999961000"), withMessage = true) shouldBe "DEADLINE_EXCEEDED"
      val wrapped = java.io.IOException("stream ended", StatusRuntimeException(Status.UNAVAILABLE))
      failureKey(wrapped) shouldBe "UNAVAILABLE"
      failureKey(StatusRuntimeException(Status.UNAVAILABLE)) shouldNotBe failureKey(deadlineExceeded("1.0"))
    }

    "failureKey should key a failure without a gRPC status by its class, and by its message only when asked" {
      failureKey(IllegalStateException("attempt 1")) shouldBe failureKey(IllegalStateException("attempt 2"))
      failureKey(IllegalStateException("x")) shouldNotBe failureKey(IllegalArgumentException("x"))
      failureKey(java.io.IOException("parse error at line 3"), withMessage = true) shouldBe
        "IOException: parse error at line 3"
      failureKey(java.io.IOException("line 3"), withMessage = true) shouldNotBe
        failureKey(java.io.IOException("line 7"), withMessage = true)
    }

    // ==================== toJsonElement Edge Case Tests ====================

    "toJsonElement should parse JSON array" {
      val json = "[1, 2, 3]"
      val element = json.toJsonElement()

      (element is JsonArray).shouldBeTrue()
    }

    "toJsonElement should parse JSON primitives" {
      "42".toJsonElement().shouldBeInstanceOf<JsonPrimitive>()
      "true".toJsonElement().shouldBeInstanceOf<JsonPrimitive>()
      "\"hello\"".toJsonElement().shouldBeInstanceOf<JsonPrimitive>()
    }

    // ==================== Bug #12: parseHostPort blank input validation ====================

    "parseHostPort should throw for empty string" {
      val exception = shouldThrow<IllegalArgumentException> {
        parseHostPort("", PROXY_AGENT_PORT)
      }
      exception.message shouldContain "must not be blank"
    }

    "parseHostPort should throw for blank string" {
      val exception = shouldThrow<IllegalArgumentException> {
        parseHostPort("   ", PROXY_AGENT_PORT)
      }
      exception.message shouldContain "must not be blank"
    }

    // ==================== Bug #5: sanitizeUrl Tests ====================

    "sanitizeUrl should strip user and password from URL" {
      sanitizeUrl(
        "http://admin:secret@host:$PROXY_HTTP_PORT/metrics",
      ) shouldBe "http://***@host:$PROXY_HTTP_PORT/metrics"
    }

    "sanitizeUrl should strip user-only credentials from URL" {
      sanitizeUrl("http://admin@host/metrics") shouldBe "http://***@host/metrics"
    }

    // November 26 #37: a user name that's an email address, or a password with an "@" in it, runs to the last "@"
    // before the host, where Ktor's URL parser reads the host from. Stopping at the first "@" showed the rest of it.
    "sanitizeUrl should strip user info up to the last @ before the host" {
      sanitizeUrl("https://alice@corp.com:s3cr3t@metrics.internal/metrics") shouldBe
        "https://***@metrics.internal/metrics"
      sanitizeUrl("https://admin:p@ssword@metrics.internal/metrics") shouldBe "https://***@metrics.internal/metrics"
      sanitizeUrl("http://user:p@ss@host:$PROXY_HTTP_PORT") shouldBe "http://***@host:$PROXY_HTTP_PORT"
      sanitizeUrl("http://user:p@ss@[::1]:$PROXY_HTTP_PORT/m?k=v") shouldBe "http://***@[::1]:$PROXY_HTTP_PORT/m?k=***"
      // A URL alone has no text after it, so a quote or a space in a password is the password's, as Ktor reads it
      sanitizeUrl("http://user:p\"a ss@host/m") shouldBe "http://***@host/m"
    }

    // The authority ends at "/", "?", "#", or "\", so an "@" after it is the path's, the query's, or the fragment's
    "sanitizeUrl should leave an @ after the host alone" {
      sanitizeUrl("https://host/@alice") shouldBe "https://host/@alice"
      sanitizeUrl("https://host#@alice") shouldBe "https://host#@alice"
      sanitizeUrl("https://host\\@alice") shouldBe "https://host\\@alice"
      sanitizeUrl("https://user:pw@host/@alice") shouldBe "https://***@host/@alice"
    }

    "sanitizeUrl should not modify URL without credentials" {
      sanitizeUrl("http://host:$PROXY_HTTP_PORT/metrics") shouldBe "http://host:$PROXY_HTTP_PORT/metrics"
    }

    "sanitizeUrl should redact both credentials and query values" {
      sanitizeUrl("https://user:pass@example.com/path?q=1") shouldBe "https://***@example.com/path?q=***"
    }

    "sanitizeUrl should redact query value even when value contains @" {
      sanitizeUrl("http://host/path?email=user@example.com") shouldBe "http://host/path?email=***"
    }

    "sanitizeUrl should handle empty string" {
      sanitizeUrl("") shouldBe ""
    }

    "sanitizeUrl should handle URL without scheme" {
      sanitizeUrl("host:$PROXY_HTTP_PORT/metrics") shouldBe "host:$PROXY_HTTP_PORT/metrics"
    }

    // Item 1: query-string secrets (?token=…, ?api_key=…) must be redacted before logging/echoing.
    "sanitizeUrl should redact a single query-parameter value" {
      sanitizeUrl(
        "http://host:$PROXY_HTTP_PORT/metrics?token=secret123",
      ) shouldBe "http://host:$PROXY_HTTP_PORT/metrics?token=***"
    }

    "sanitizeUrl should redact every query-parameter value while preserving keys" {
      sanitizeUrl("https://host/m?api_key=abc&job=node&access_token=xyz") shouldBe
        "https://host/m?api_key=***&job=***&access_token=***"
    }

    "sanitizeUrl should redact both userinfo and query values together" {
      sanitizeUrl(
        "http://admin:hunter2@host:$PROXY_HTTP_PORT/m?token=s3cr3t",
      ) shouldBe "http://***@host:$PROXY_HTTP_PORT/m?token=***"
    }

    "sanitizeUrl should preserve the fragment after redacting query values" {
      sanitizeUrl("http://host/m?token=s#section") shouldBe "http://host/m?token=***#section"
    }

    // A '#' ahead of the first '?' makes everything after it fragment text per RFC 3986, so "?a=1" here
    // is not really a query. Redacting it anyway is the safe direction: over-redaction cannot leak a
    // secret, whereas splitting on '#' first would let a '#' in the path hide one from the redactor.
    "sanitizeUrl should redact query-looking text that follows a fragment marker" {
      sanitizeUrl("http://host/m#frag?a=1") shouldBe "http://host/m#frag?a=***"
    }

    "sanitizeUrl should leave a valueless query token untouched" {
      sanitizeUrl("http://host/m?debug&token=s") shouldBe "http://host/m?debug&token=***"
    }

    // Only the first '=' separates key from value, so a value containing its own '=' (base64 padding,
    // a signature blob) is replaced whole rather than having its tail survive as a second "key".
    "sanitizeUrl should redact the entire value when the value itself contains an equals sign" {
      sanitizeUrl("http://host/m?sig=YWJj=&job=node") shouldBe "http://host/m?sig=***&job=***"
    }

    "sanitizeUrl should not modify a URL with no query string" {
      sanitizeUrl("http://host:$PROXY_HTTP_PORT/metrics") shouldBe "http://host:$PROXY_HTTP_PORT/metrics"
    }

    // ==================== sanitizeQueryParams Tests ====================

    "sanitizeQueryParams should return blank input unchanged" {
      sanitizeQueryParams("") shouldBe ""
      sanitizeQueryParams("   ") shouldBe "   "
    }

    "sanitizeQueryParams should redact values while preserving keys" {
      sanitizeQueryParams("token=abc&job=node") shouldBe "token=***&job=***"
    }

    "sanitizeQueryParams should leave a valueless key untouched" {
      sanitizeQueryParams("debug&token=abc") shouldBe "debug&token=***"
    }

    // ==================== sanitizeUrlsInText Tests ====================

    // HTTP client exception messages embed the request URL verbatim (Ktor's timeout messages use
    // "[url=..., ...]"), so every URL inside free text must be redacted before the text is logged or sent to
    // the proxy.
    "sanitizeUrlsInText should redact a URL embedded in an exception message" {
      sanitizeUrlsInText(
        "Connect timeout has expired [url=http://user:pass@host:9100/metrics?token=abc, connect_timeout=unknown ms]",
      ) shouldBe "Connect timeout has expired [url=http://***@host:9100/metrics?token=***, connect_timeout=unknown ms]"
    }

    "sanitizeUrlsInText should redact every URL in the text" {
      sanitizeUrlsInText("from https://a:b@one/x?k=1 to http://two/y?s=2") shouldBe
        "from https://***@one/x?k=*** to http://two/y?s=***"
    }

    // November 26 #37: as for a URL alone, the user info runs to the last "@" before the host
    "sanitizeUrlsInText should redact user info up to the last @ before the host" {
      sanitizeUrlsInText("timed out [url=https://alice@corp.com:s3cr3t@host:9100/m, connect_timeout=1 ms]") shouldBe
        "timed out [url=https://***@host:9100/m, connect_timeout=1 ms]"
      sanitizeUrlsInText("from http://a:p@ss@one/x to http://b@corp.com:pw@two/y") shouldBe
        "from http://***@one/x to http://***@two/y"
      sanitizeUrlsInText("Key 'url \"http://user:p@ss@host/metrics\"' may not be followed by token: '}'") shouldBe
        "Key 'url \"http://***@host/metrics\"' may not be followed by token: '}'"
    }

    // Whitespace ends a URL in text, so a URL with no user info doesn't run on to an "@" in a later word
    "sanitizeUrlsInText should leave an @ in a later word alone" {
      [
        "failed to load http://host:80/x, contact ops@example.com",
        "failed to load http://host:80, contact ops@example.com",
        "failed to load http://host:80 (ops@example.com)",
      ].forEach { text -> sanitizeUrlsInText(text) shouldBe text }
    }

    // Only whitespace ends a URL in text: user info may hold any punctuation, even right after digits that look like a
    // port, so a password with a quote, a comma, or a bracket in it is redacted whole
    "sanitizeUrlsInText should redact a password with punctuation in it" {
      sanitizeUrlsInText("[url=http://user:pa\"ss@host/m, x]") shouldBe "[url=http://***@host/m, x]"
      sanitizeUrlsInText("[url=http://user:p,a@ss@host/m]") shouldBe "[url=http://***@host/m]"
      sanitizeUrlsInText("[url=http://user:p'w>@host/m]") shouldBe "[url=http://***@host/m]"
      sanitizeUrlsInText("load 'http://bob:2024'pw@host/m' failed") shouldBe "load 'http://***@host/m' failed"
      sanitizeUrlsInText("[url=http://admin:1234,x@host/m]") shouldBe "[url=http://***@host/m]"
    }

    // A path-less URL followed, in the same word, by text with an "@" is masked up to that "@": redaction errs toward
    // masking too much rather than leaving a password whole
    "sanitizeUrlsInText should mask too much rather than too little" {
      sanitizeUrlsInText("""{"url":"http://host:9100","owner":"ops@example.com"}""") shouldNotContain "host:9100"
    }

    // A URL ends at whitespace, not at a comma: a comma is legal inside a query value, and stopping there
    // would leave the rest of the query unredacted.
    "sanitizeUrlsInText should redact query values that contain a comma" {
      sanitizeUrlsInText("failed: http://host/m?ids=1,2&token=abc") shouldBe "failed: http://host/m?ids=***&token=***"
    }

    "sanitizeUrlsInText should leave text without URLs unchanged" {
      sanitizeUrlsInText("Connection refused") shouldBe "Connection refused"
    }

    // ==================== parseEndpointList Tests ====================

    // A single entry must behave exactly as parseHostPort did before failover existed: this is what
    // makes the whole feature non-breaking for every existing single-proxy deployment.
    "parseEndpointList should parse a single endpoint as a one-element list" {
      parseEndpointList("localhost:$PROXY_AGENT_PORT", PROXY_AGENT_PORT) shouldBe
        [HostPort("localhost", PROXY_AGENT_PORT)]
    }

    "parseEndpointList should preserve the configured order" {
      parseEndpointList("a:$PROXY_AGENT_PORT,b:$PROXY_HTTP_PORT", PROXY_AGENT_PORT) shouldBe
        [HostPort("a", PROXY_AGENT_PORT), HostPort("b", PROXY_HTTP_PORT)]
    }

    "parseEndpointList should apply the default port per entry" {
      parseEndpointList("a,b:$PROXY_HTTP_PORT,c", PROXY_AGENT_PORT) shouldBe
        [
          HostPort("a", PROXY_AGENT_PORT),
          HostPort("b", PROXY_HTTP_PORT),
          HostPort("c", PROXY_AGENT_PORT),
        ]
    }

    "parseEndpointList should trim whitespace around entries" {
      parseEndpointList("  a:$PROXY_AGENT_PORT ,\tb:$PROXY_HTTP_PORT  ", PROXY_AGENT_PORT) shouldBe
        [HostPort("a", PROXY_AGENT_PORT), HostPort("b", PROXY_HTTP_PORT)]
    }

    // A trailing comma is the most likely hand-edit slip; it must not yield a blank endpoint.
    "parseEndpointList should ignore empty entries from stray commas" {
      parseEndpointList("a:$PROXY_AGENT_PORT,,b:$PROXY_HTTP_PORT,", PROXY_AGENT_PORT) shouldBe
        [HostPort("a", PROXY_AGENT_PORT), HostPort("b", PROXY_HTTP_PORT)]
    }

    "parseEndpointList should strip scheme prefixes per entry" {
      parseEndpointList(
        "http://a:$PROXY_AGENT_PORT,HTTPS://b:$PROXY_HTTP_PORT",
        PROXY_AGENT_PORT,
      ) shouldBe [HostPort("a", PROXY_AGENT_PORT), HostPort("b", PROXY_HTTP_PORT)]
    }

    "parseEndpointList should handle bracketed IPv6 entries" {
      parseEndpointList("[::1]:$PROXY_AGENT_PORT,[fe80::1]", PROXY_HTTP_PORT) shouldBe
        [HostPort("::1", PROXY_AGENT_PORT), HostPort("fe80::1", PROXY_HTTP_PORT)]
    }

    // Duplicates are preserved rather than collapsed: the list is a faithful record of what the
    // operator configured, and rotation through a repeated endpoint is wasteful but harmless.
    "parseEndpointList should preserve duplicate entries" {
      parseEndpointList("a:$PROXY_AGENT_PORT,a:$PROXY_AGENT_PORT", PROXY_AGENT_PORT) shouldBe
        [HostPort("a", PROXY_AGENT_PORT), HostPort("a", PROXY_AGENT_PORT)]
    }

    "parseEndpointList should reject a spec with no usable entries" {
      shouldThrow<IllegalArgumentException> { parseEndpointList("", PROXY_AGENT_PORT) }
      shouldThrow<IllegalArgumentException> { parseEndpointList("   ", PROXY_AGENT_PORT) }
      shouldThrow<IllegalArgumentException> { parseEndpointList(",,", PROXY_AGENT_PORT) }
    }

    // Fail fast at startup on a bad entry rather than surfacing it as a mysterious connect failure
    // that rotation would otherwise paper over by moving to the next endpoint.
    "parseEndpointList should reject a malformed entry rather than skipping it" {
      val e =
        shouldThrow<IllegalArgumentException> {
          parseEndpointList("good:$PROXY_AGENT_PORT,bad:notaport", PROXY_AGENT_PORT)
        }
      e.message.orEmpty() shouldContain "notaport"
    }

    // A scheme-only entry survives the blank filter (the raw text is non-empty) but strips to nothing.
    // The message must name the offending entry, or an operator gets "must not be blank" with no clue
    // which of five endpoints is at fault.
    "parseEndpointList should name a scheme-only entry it rejects" {
      val e =
        shouldThrow<IllegalArgumentException> {
          parseEndpointList("good:$PROXY_AGENT_PORT,http://", PROXY_AGENT_PORT)
        }
      e.message.orEmpty() shouldContain "http://"
    }

    // A failover entry with no host passed startup, and failed each connect attempt that rotated to it.
    "parseEndpointList should reject an entry with no host" {
      val e =
        shouldThrow<IllegalArgumentException> {
          parseEndpointList("good:$PROXY_AGENT_PORT,http://:$PROXY_HTTP_PORT", PROXY_AGENT_PORT)
        }
      e.message shouldBe "No host in ':$PROXY_HTTP_PORT'"
    }

    // ==================== HostPort.spec Round-Trip ====================

    // parseHostPort strips the brackets off an IPv6 literal, so rendering it back as "$host:$port"
    // produces a string that re-parses as a BARE IPv6 address with no port -- silently dialing a
    // garbage authority on the default port. AgentOptions normalizes every configured endpoint through
    // exactly this render-then-reparse cycle, so the round trip has to be lossless.
    "HostPort.spec should round-trip a bracketed IPv6 endpoint through parseEndpointList" {
      val parsed = parseHostPort("[2001:db8::1]:$PROXY_HTTP_PORT", PROXY_AGENT_PORT)
      parsed shouldBe HostPort("2001:db8::1", PROXY_HTTP_PORT)

      parsed.spec shouldBe "[2001:db8::1]:$PROXY_HTTP_PORT"
      parseEndpointList(parsed.spec, PROXY_AGENT_PORT) shouldBe [parsed]
    }

    "HostPort.spec should round-trip a bare IPv6 host that took the default port" {
      val parsed = parseHostPort("fe80::1", PROXY_HTTP_PORT)
      parsed shouldBe HostPort("fe80::1", PROXY_HTTP_PORT)

      parsed.spec shouldBe "[fe80::1]:$PROXY_HTTP_PORT"
      parseEndpointList(parsed.spec, PROXY_AGENT_PORT) shouldBe [parsed]
    }

    // The IPv4/DNS render must stay byte-identical to the old "$host:$port" form -- that string is what
    // every existing deployment's resolved proxyHostname looks like.
    "HostPort.spec should render an IPv4 or DNS host unchanged" {
      HostPort("localhost", PROXY_AGENT_PORT).spec shouldBe "localhost:$PROXY_AGENT_PORT"
      HostPort("10.0.0.1", PROXY_HTTP_PORT).spec shouldBe "10.0.0.1:$PROXY_HTTP_PORT"
    }

    "HostPort.spec should round-trip a multi-endpoint list including IPv6" {
      val specs =
        ["proxy-a", "[2001:db8::1]:$PROXY_HTTP_PORT", "10.0.0.5:$PROXY_HTTP_PORT"]
          .map { parseHostPort(it, PROXY_AGENT_PORT) }

      parseEndpointList(specs.joinToString(",") { it.spec }, PROXY_AGENT_PORT) shouldBe specs
    }
  }
}

// Whether [needle]'s bytes occur in these, in order
private fun ByteArray.contains(needle: ByteArray): Boolean =
  (0..size - needle.size).any { start -> needle.indices.all { this[start + it] == needle[it] } }

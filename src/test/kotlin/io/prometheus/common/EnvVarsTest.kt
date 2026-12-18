@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeEmpty
import io.prometheus.common.TestPorts.PROXY_HTTP_PORT

class EnvVarsTest : StringSpec() {
  init {
    // ==================== Default Value Fallback Tests ====================

    "getEnv should return default string when env var not set" {
      // Use an env var that is very unlikely to be set
      val defaultVal = "default-value"
      val result = EnvVars.PROXY_CONFIG.getEnv(defaultVal)

      // If PROXY_CONFIG env var is not set, should return default
      // If it is set, result will be non-empty
      if (System.getenv("PROXY_CONFIG") == null) {
        result shouldBe defaultVal
      } else {
        result.shouldNotBeEmpty()
      }
    }

    "getEnv should return default boolean when env var not set" {
      val defaultVal = false
      val result = EnvVars.SD_ENABLED.getEnv(defaultVal)

      // If SD_ENABLED env var is not set, should return default false
      if (System.getenv("SD_ENABLED") == null) {
        result.shouldBeFalse()
      }
    }

    "getEnv should return default true boolean when specified" {
      val defaultVal = true
      val result = EnvVars.DEBUG_ENABLED.getEnv(defaultVal)

      // If DEBUG_ENABLED env var is not set, should return default true
      if (System.getenv("DEBUG_ENABLED") == null) {
        result.shouldBeTrue()
      }
    }

    "getEnv should return default int when env var not set" {
      val defaultVal = PROXY_HTTP_PORT
      val result = EnvVars.PROXY_PORT.getEnv(defaultVal)

      // If PROXY_PORT env var is not set, should return default
      if (System.getenv("PROXY_PORT") == null) {
        result shouldBe defaultVal
      }
    }

    "getEnv should return default long when env var not set" {
      val defaultVal = 120L
      val result = EnvVars.HANDSHAKE_TIMEOUT_SECS.getEnv(defaultVal)

      // If HANDSHAKE_TIMEOUT_SECS env var is not set, should return default
      if (System.getenv("HANDSHAKE_TIMEOUT_SECS") == null) {
        result shouldBe defaultVal
      }
    }

    // ==================== Enum Name Tests ====================

    "EnvVars enum should have correct names for proxy variables" {
      EnvVars.PROXY_CONFIG.name shouldBe "PROXY_CONFIG"
      EnvVars.PROXY_PORT.name shouldBe "PROXY_PORT"
      EnvVars.AGENT_PORT.name shouldBe "AGENT_PORT"
      EnvVars.SD_ENABLED.name shouldBe "SD_ENABLED"
      EnvVars.SD_PATH.name shouldBe "SD_PATH"
      EnvVars.SD_TARGET_PREFIX.name shouldBe "SD_TARGET_PREFIX"
    }

    "EnvVars enum should have correct names for agent variables" {
      EnvVars.AGENT_CONFIG.name shouldBe "AGENT_CONFIG"
      EnvVars.PROXY_HOSTNAME.name shouldBe "PROXY_HOSTNAME"
      EnvVars.AGENT_NAME.name shouldBe "AGENT_NAME"
      EnvVars.CONSOLIDATED.name shouldBe "CONSOLIDATED"
      EnvVars.SCRAPE_TIMEOUT_SECS.name shouldBe "SCRAPE_TIMEOUT_SECS"
    }

    "EnvVars enum should have correct names for common variables" {
      EnvVars.DEBUG_ENABLED.name shouldBe "DEBUG_ENABLED"
      EnvVars.METRICS_ENABLED.name shouldBe "METRICS_ENABLED"
      EnvVars.METRICS_PORT.name shouldBe "METRICS_PORT"
      EnvVars.ADMIN_ENABLED.name shouldBe "ADMIN_ENABLED"
      EnvVars.ADMIN_PORT.name shouldBe "ADMIN_PORT"
      EnvVars.METRICS_HOST.name shouldBe "METRICS_HOST"
      EnvVars.ADMIN_HOST.name shouldBe "ADMIN_HOST"
    }

    "EnvVars enum should have correct names for TLS variables" {
      EnvVars.CERT_CHAIN_FILE_PATH.name shouldBe "CERT_CHAIN_FILE_PATH"
      EnvVars.PRIVATE_KEY_FILE_PATH.name shouldBe "PRIVATE_KEY_FILE_PATH"
      EnvVars.TRUST_CERT_COLLECTION_FILE_PATH.name shouldBe "TRUST_CERT_COLLECTION_FILE_PATH"
      EnvVars.CERT_CHAIN_PEM.name shouldBe "CERT_CHAIN_PEM"
      EnvVars.PRIVATE_KEY_PEM.name shouldBe "PRIVATE_KEY_PEM"
      EnvVars.TRUST_CERT_COLLECTION_PEM.name shouldBe "TRUST_CERT_COLLECTION_PEM"
    }

    "EnvVars enum should have correct names for gRPC keepalive variables" {
      EnvVars.KEEPALIVE_TIME_SECS.name shouldBe "KEEPALIVE_TIME_SECS"
      EnvVars.KEEPALIVE_TIMEOUT_SECS.name shouldBe "KEEPALIVE_TIMEOUT_SECS"
      EnvVars.KEEPALIVE_WITHOUT_CALLS.name shouldBe "KEEPALIVE_WITHOUT_CALLS"
      EnvVars.UNARY_DEADLINE_SECS.name shouldBe "UNARY_DEADLINE_SECS"
    }

    "EnvVars enum should have correct names for HTTP client cache variables" {
      EnvVars.MAX_CLIENT_CACHE_SIZE.name shouldBe "MAX_CLIENT_CACHE_SIZE"
      EnvVars.MAX_CLIENT_CACHE_AGE_MINS.name shouldBe "MAX_CLIENT_CACHE_AGE_MINS"
      EnvVars.MAX_CLIENT_CACHE_IDLE_MINS.name shouldBe "MAX_CLIENT_CACHE_IDLE_MINS"
      EnvVars.CLIENT_CACHE_CLEANUP_INTERVAL_MINS.name shouldBe "CLIENT_CACHE_CLEANUP_INTERVAL_MINS"
    }

    // ==================== Type Conversion Tests ====================

    "getEnv with different default types should work correctly" {
      // Test that different overloads work without confusion
      val stringDefault = "test"
      val boolDefault = true
      val intDefault = 42
      val longDefault = 100L

      // These should all use defaults since env vars are unlikely to be set
      val stringResult = EnvVars.OVERRIDE_AUTHORITY.getEnv(stringDefault)
      val boolResult = EnvVars.REFLECTION_DISABLED.getEnv(boolDefault)
      val intResult = EnvVars.MIN_GZIP_SIZE_BYTES.getEnv(intDefault)
      val longResult = EnvVars.PERMIT_KEEPALIVE_TIME_SECS.getEnv(longDefault)

      // Verify defaults are returned when env vars are not set
      if (System.getenv("OVERRIDE_AUTHORITY") == null) {
        stringResult shouldBe stringDefault
      }
      if (System.getenv("REFLECTION_DISABLED") == null) {
        boolResult shouldBe boolDefault
      }
      if (System.getenv("MIN_GZIP_SIZE_BYTES") == null) {
        intResult shouldBe intDefault
      }
      if (System.getenv("PERMIT_KEEPALIVE_TIME_SECS") == null) {
        longResult shouldBe longDefault
      }
    }

    // ==================== Enum Completeness Tests ====================

    "EnvVars enum should contain all expected proxy variables" {
      val proxyVars = [
        EnvVars.PROXY_CONFIG,
        EnvVars.PROXY_PORT,
        EnvVars.AGENT_PORT,
        EnvVars.SD_ENABLED,
        EnvVars.SD_PATH,
        EnvVars.SD_TARGET_PREFIX,
        EnvVars.REFLECTION_DISABLED,
        EnvVars.HANDSHAKE_TIMEOUT_SECS,
        EnvVars.PERMIT_KEEPALIVE_WITHOUT_CALLS,
        EnvVars.PERMIT_KEEPALIVE_TIME_SECS,
        EnvVars.MAX_CONNECTION_IDLE_SECS,
        EnvVars.MAX_CONNECTION_AGE_SECS,
        EnvVars.MAX_CONNECTION_AGE_GRACE_SECS,
        EnvVars.PROXY_LOG_LEVEL,
      ]

      proxyVars.forEach { envVar ->
        // Verify each enum constant exists and has a name
        envVar.name.shouldNotBeEmpty()
      }
    }

    "EnvVars enum should have exactly 60 entries" {
      EnvVars.entries.size shouldBe 60
    }

    // A subset; the test below checks the whole set.
    "EnvVars entries should contain the listed constants" {
      val allNames = EnvVars.entries.map { it.name }

      allNames shouldContainAll [
        "PROXY_CONFIG",
        "PROXY_PORT",
        "AGENT_PORT",
        "SD_ENABLED",
        "SD_PATH",
        "SD_TARGET_PREFIX",
        "DASHBOARD_ENABLED",
        "DASHBOARD_PORT",
        "DASHBOARD_PATH",
        "DASHBOARD_HOST",
        "DASHBOARD_USERNAME",
        "DASHBOARD_PASSWORD",
        "REFLECTION_DISABLED",
        "HANDSHAKE_TIMEOUT_SECS",
        "PERMIT_KEEPALIVE_WITHOUT_CALLS",
        "PERMIT_KEEPALIVE_TIME_SECS",
        "MAX_CONNECTION_IDLE_SECS",
        "MAX_CONNECTION_AGE_SECS",
        "MAX_CONNECTION_AGE_GRACE_SECS",
        "PROXY_LOG_LEVEL",
        "AGENT_CONFIG",
        "PROXY_HOSTNAME",
        "AGENT_NAME",
        "CONSOLIDATED",
        "SCRAPE_TIMEOUT_SECS",
        "SCRAPE_MAX_RETRIES",
        "CHUNK_CONTENT_SIZE_KBS",
        "MIN_GZIP_SIZE_BYTES",
        "TRUST_ALL_X509_CERTIFICATES",
        "HTTPS_TRUST_STORE_PATH",
        "HTTPS_TRUST_STORE_PASSWORD",
        "MAX_CONCURRENT_CLIENTS",
        "CLIENT_TIMEOUT_SECS",
        "MAX_CLIENT_CACHE_SIZE",
        "MAX_CLIENT_CACHE_AGE_MINS",
        "MAX_CLIENT_CACHE_IDLE_MINS",
        "CLIENT_CACHE_CLEANUP_INTERVAL_MINS",
        "KEEPALIVE_WITHOUT_CALLS",
        "AGENT_LOG_LEVEL",
        "AGENT_TOKEN",
        "DEBUG_ENABLED",
        "METRICS_ENABLED",
        "METRICS_PORT",
        "METRICS_HOST",
        "ADMIN_ENABLED",
        "ADMIN_PORT",
        "ADMIN_HOST",
        "TRANSPORT_FILTER_DISABLED",
        "CERT_CHAIN_FILE_PATH",
        "PRIVATE_KEY_FILE_PATH",
        "TRUST_CERT_COLLECTION_FILE_PATH",
        "OVERRIDE_AUTHORITY",
        "KEEPALIVE_TIME_SECS",
        "KEEPALIVE_TIMEOUT_SECS",
        "UNARY_DEADLINE_SECS",
      ]
    }

    "entry count should match completeness list size to prevent drift" {
      // Guard against M11-style bugs: if someone adds an enum entry but forgets to
      // update the count test or the completeness list, this test will catch it.
      val allExpected = [
        "PROXY_CONFIG",
        "PROXY_PORT",
        "AGENT_PORT",
        "SD_ENABLED",
        "SD_PATH",
        "SD_TARGET_PREFIX",
        "DASHBOARD_ENABLED",
        "DASHBOARD_PORT",
        "DASHBOARD_PATH",
        "DASHBOARD_HOST",
        "DASHBOARD_USERNAME",
        "DASHBOARD_PASSWORD",
        "REFLECTION_DISABLED",
        "HANDSHAKE_TIMEOUT_SECS",
        "PERMIT_KEEPALIVE_WITHOUT_CALLS",
        "PERMIT_KEEPALIVE_TIME_SECS",
        "MAX_CONNECTION_IDLE_SECS",
        "MAX_CONNECTION_AGE_SECS",
        "MAX_CONNECTION_AGE_GRACE_SECS",
        "PROXY_LOG_LEVEL",
        "AGENT_CONFIG",
        "PROXY_HOSTNAME",
        "AGENT_NAME",
        "CONSOLIDATED",
        "SCRAPE_TIMEOUT_SECS",
        "SCRAPE_MAX_RETRIES",
        "CHUNK_CONTENT_SIZE_KBS",
        "MIN_GZIP_SIZE_BYTES",
        "TRUST_ALL_X509_CERTIFICATES",
        "HTTPS_TRUST_STORE_PATH",
        "HTTPS_TRUST_STORE_PASSWORD",
        "MAX_CONCURRENT_CLIENTS",
        "CLIENT_TIMEOUT_SECS",
        "MAX_CLIENT_CACHE_SIZE",
        "MAX_CLIENT_CACHE_AGE_MINS",
        "MAX_CLIENT_CACHE_IDLE_MINS",
        "CLIENT_CACHE_CLEANUP_INTERVAL_MINS",
        "KEEPALIVE_WITHOUT_CALLS",
        "UNARY_DEADLINE_SECS",
        "METRICS_PROXY_PATH",
        "AGENT_LOG_LEVEL",
        "AGENT_TOKEN",
        "DEBUG_ENABLED",
        "METRICS_ENABLED",
        "METRICS_PORT",
        "METRICS_HOST",
        "ADMIN_ENABLED",
        "ADMIN_PORT",
        "ADMIN_HOST",
        "TRANSPORT_FILTER_DISABLED",
        "CERT_CHAIN_FILE_PATH",
        "PRIVATE_KEY_FILE_PATH",
        "TRUST_CERT_COLLECTION_FILE_PATH",
        "CERT_CHAIN_PEM",
        "PRIVATE_KEY_PEM",
        "TRUST_CERT_COLLECTION_PEM",
        "TLS_ENABLED",
        "OVERRIDE_AUTHORITY",
        "KEEPALIVE_TIME_SECS",
        "KEEPALIVE_TIMEOUT_SECS",
      ]
      val actualNames = EnvVars.entries.map { it.name }.sorted()
      val expectedNames = allExpected.sorted()

      actualNames shouldBe expectedNames
    }

    // ==================== valueIn ====================
    // A variable can't be set in-process, so valueIn takes the lookup, which the options pass as System::getenv.

    // A blank PROXY_HOSTNAME or DASHBOARD_USERNAME, as Compose's ${VAR} or ${VAR:-} gives with nothing exported, or a
    // Kubernetes env entry with an empty value, counts as unset, so the config's value stays. As a value, a blank
    // PROXY_HOSTNAME was an empty list of endpoints, and a blank DASHBOARD_USERNAME replaced admin, so with a password
    // set the proxy and the agent refused to start on an empty username (December 16 review, #46).
    "valueIn should read a blank PROXY_HOSTNAME or DASHBOARD_USERNAME as unset" {
      assertSoftly {
        UNSET_WHEN_BLANK.forEach { variable ->
          ["", " ", "\t"].forEach { blank -> variable.valueIn(mapOf(variable.name to blank)::get).shouldBeNull() }
          variable.valueIn(emptyMap<String, String>()::get).shouldBeNull()
          variable.valueIn(mapOf(variable.name to "viewer")::get) shouldBe "viewer"
          // A value is given as it's set, not trimmed
          variable.valueIn(mapOf(variable.name to " viewer ")::get) shouldBe " viewer "
          variable.valueIn(mapOf("OTHER" to "viewer")::get).shouldBeNull()
        }
      }
    }

    // Every other variable keeps an empty value, as a ${?VAR} substitution in the config reads it: an empty
    // DASHBOARD_PASSWORD turns the login off, and an empty AGENT_TOKEN sets no token
    "valueIn should keep any other variable's empty or blank value" {
      val others = EnvVars.entries.filterNot { it in UNSET_WHEN_BLANK }
      others.size shouldBe EnvVars.entries.size - UNSET_WHEN_BLANK.size

      assertSoftly {
        others.forEach { variable ->
          ["", " "].forEach { blank -> variable.valueIn(mapOf(variable.name to blank)::get) shouldBe blank }
          variable.valueIn(mapOf(variable.name to "set")::get) shouldBe "set"
          variable.valueIn(emptyMap<String, String>()::get).shouldBeNull()
        }
      }
    }

    // ==================== parseIntStrict validation ====================
    // getEnv(Int)'s default branch (unset env var) is covered above by "getEnv should return default
    // int when env var not set". Its parse-and-throw branch is reached only when a real env var holds
    // a non-numeric value — not settable in-process — so the extracted helper is tested directly here.

    "parseIntStrict should parse valid integers including boundaries and signs" {
      EnvVars.parseIntStrict("TEST", "0") shouldBe 0
      EnvVars.parseIntStrict("TEST", "$PROXY_HTTP_PORT") shouldBe PROXY_HTTP_PORT
      EnvVars.parseIntStrict("TEST", "-1") shouldBe -1
      EnvVars.parseIntStrict("TEST", "${Int.MAX_VALUE}") shouldBe Int.MAX_VALUE
      EnvVars.parseIntStrict("TEST", "${Int.MIN_VALUE}") shouldBe Int.MIN_VALUE
    }

    "parseIntStrict should throw with the env var name for a non-numeric value" {
      val exception = shouldThrow<IllegalArgumentException> {
        EnvVars.parseIntStrict("PROXY_PORT", "not-a-number")
      }
      exception.message shouldContain "PROXY_PORT"
      exception.message shouldContain "invalid integer value"
      exception.message shouldContain "not-a-number"
    }

    "parseIntStrict should throw for a value that overflows Int" {
      // Valid as a Long but out of Int range — toIntOrNull() returns null, so this must throw.
      val tooBig = "${Int.MAX_VALUE.toLong() + 1}"
      val exception = shouldThrow<IllegalArgumentException> {
        EnvVars.parseIntStrict("MAX_CONCURRENT_CLIENTS", tooBig)
      }
      exception.message shouldContain "MAX_CONCURRENT_CLIENTS"
      exception.message shouldContain tooBig
    }

    "parseIntStrict should throw for an empty or whitespace-padded value" {
      shouldThrow<IllegalArgumentException> { EnvVars.parseIntStrict("TEST", "") }
      // toIntOrNull() does not trim, so surrounding whitespace is rejected rather than silently parsed.
      shouldThrow<IllegalArgumentException> { EnvVars.parseIntStrict("TEST", " $PROXY_HTTP_PORT ") }
    }

    // ==================== parseLongStrict validation ====================
    // Covers the throw branch of getEnv(Long) for the same reason as parseIntStrict above.

    "parseLongStrict should parse valid longs including boundaries and signs" {
      EnvVars.parseLongStrict("TEST", "0") shouldBe 0L
      EnvVars.parseLongStrict("TEST", "120") shouldBe 120L
      EnvVars.parseLongStrict("TEST", "-1") shouldBe -1L
      EnvVars.parseLongStrict("TEST", "${Long.MAX_VALUE}") shouldBe Long.MAX_VALUE
      EnvVars.parseLongStrict("TEST", "${Long.MIN_VALUE}") shouldBe Long.MIN_VALUE
    }

    "parseLongStrict should accept a value that overflows Int but fits in Long" {
      // Guards the Int-vs-Long distinction: this would fail parseIntStrict but is valid here.
      val beyondInt = Int.MAX_VALUE.toLong() + 1
      EnvVars.parseLongStrict("KEEPALIVE_TIME_SECS", "$beyondInt") shouldBe beyondInt
    }

    "parseLongStrict should throw with the env var name for a non-numeric value" {
      val exception = shouldThrow<IllegalArgumentException> {
        EnvVars.parseLongStrict("HANDSHAKE_TIMEOUT_SECS", "abc")
      }
      exception.message shouldContain "HANDSHAKE_TIMEOUT_SECS"
      exception.message shouldContain "invalid long value"
      exception.message shouldContain "abc"
    }

    "parseLongStrict should throw for an empty or whitespace-padded value" {
      shouldThrow<IllegalArgumentException> { EnvVars.parseLongStrict("TEST", "") }
      shouldThrow<IllegalArgumentException> { EnvVars.parseLongStrict("TEST", " 120 ") }
    }

    // ==================== Bug #16: parseBooleanStrict validation ====================

    "parseBooleanStrict should return true for true (case insensitive)" {
      EnvVars.parseBooleanStrict("TEST", "true").shouldBeTrue()
      EnvVars.parseBooleanStrict("TEST", "TRUE").shouldBeTrue()
      EnvVars.parseBooleanStrict("TEST", "True").shouldBeTrue()
      EnvVars.parseBooleanStrict("TEST", "tRuE").shouldBeTrue()
    }

    "parseBooleanStrict should return false for false (case insensitive)" {
      EnvVars.parseBooleanStrict("TEST", "false").shouldBeFalse()
      EnvVars.parseBooleanStrict("TEST", "FALSE").shouldBeFalse()
      EnvVars.parseBooleanStrict("TEST", "False").shouldBeFalse()
      EnvVars.parseBooleanStrict("TEST", "fAlSe").shouldBeFalse()
    }

    "parseBooleanStrict should throw for yes" {
      val exception = shouldThrow<IllegalArgumentException> {
        EnvVars.parseBooleanStrict("ADMIN_ENABLED", "yes")
      }
      exception.message shouldContain "ADMIN_ENABLED"
      exception.message shouldContain "yes"
      exception.message shouldContain "expected 'true' or 'false'"
    }

    "parseBooleanStrict should throw for numeric 1" {
      val exception = shouldThrow<IllegalArgumentException> {
        EnvVars.parseBooleanStrict("METRICS_ENABLED", "1")
      }
      exception.message shouldContain "METRICS_ENABLED"
      exception.message shouldContain "'1'"
    }

    "parseBooleanStrict should throw for typo ture" {
      val exception = shouldThrow<IllegalArgumentException> {
        EnvVars.parseBooleanStrict("DEBUG_ENABLED", "ture")
      }
      exception.message shouldContain "DEBUG_ENABLED"
      exception.message shouldContain "ture"
    }

    "parseBooleanStrict should throw for empty string" {
      shouldThrow<IllegalArgumentException> {
        EnvVars.parseBooleanStrict("TEST", "")
      }
    }

    // ==================== Agent Variables ====================

    "EnvVars enum should contain all expected agent variables" {
      @Suppress("DEPRECATION") // CLIENT_TIMEOUT_SECS, deprecated but still read
      val agentVars = [
        EnvVars.AGENT_CONFIG,
        EnvVars.PROXY_HOSTNAME,
        EnvVars.AGENT_NAME,
        EnvVars.CONSOLIDATED,
        EnvVars.SCRAPE_TIMEOUT_SECS,
        EnvVars.SCRAPE_MAX_RETRIES,
        EnvVars.CHUNK_CONTENT_SIZE_KBS,
        EnvVars.MIN_GZIP_SIZE_BYTES,
        EnvVars.TRUST_ALL_X509_CERTIFICATES,
        EnvVars.HTTPS_TRUST_STORE_PATH,
        EnvVars.HTTPS_TRUST_STORE_PASSWORD,
        EnvVars.MAX_CONCURRENT_CLIENTS,
        EnvVars.CLIENT_TIMEOUT_SECS,
        EnvVars.UNARY_DEADLINE_SECS,
        EnvVars.METRICS_PROXY_PATH,
        EnvVars.AGENT_LOG_LEVEL,
        EnvVars.TLS_ENABLED,
      ]

      agentVars.forEach { envVar ->
        envVar.name.shouldNotBeEmpty()
      }
    }
  }

  companion object {
    // The variables that read a blank value as unset
    private val UNSET_WHEN_BLANK: Set<EnvVars> = [EnvVars.PROXY_HOSTNAME, EnvVars.DASHBOARD_USERNAME]
  }
}

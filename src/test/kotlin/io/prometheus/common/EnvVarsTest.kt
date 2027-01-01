@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import ch.qos.logback.classic.Level
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.prometheus.agent.EnvironmentSetting
import io.prometheus.agent.HttpProxyVariable
import io.prometheus.common.TestPorts.PROXY_HTTP_PORT
import java.io.File

class EnvVarsTest : StringSpec() {
  init {
    // ==================== getEnv ====================
    // A test can't set a variable in-process, so these read through the typed reads' lookup overloads, which the
    // public reads call with System::getenv and the options' resolution with a test's lookup.

    "getEnv should give the default for an unset variable, whatever its type" {
      val unset = emptyMap<String, String>()::get

      assertSoftly {
        EnvVars.PROXY_CONFIG.getEnv("default-value", unset) shouldBe "default-value"
        EnvVars.SD_ENABLED.getEnv(false, unset).shouldBeFalse()
        EnvVars.DEBUG_ENABLED.getEnv(true, unset).shouldBeTrue()
        EnvVars.PROXY_PORT.getEnv(PROXY_HTTP_PORT, unset) shouldBe PROXY_HTTP_PORT
        EnvVars.HANDSHAKE_TIMEOUT_SECS.getEnv(120L, unset) shouldBe 120L
      }
    }

    "getEnv should give a set variable's value, read as its default's type" {
      val env =
        mapOf(
          EnvVars.OVERRIDE_AUTHORITY.name to "proxy.example",
          EnvVars.REFLECTION_DISABLED.name to "TRUE",
          EnvVars.MIN_GZIP_SIZE_BYTES.name to "512",
          EnvVars.PERMIT_KEEPALIVE_TIME_SECS.name to "${Long.MAX_VALUE}",
        )::get

      assertSoftly {
        EnvVars.OVERRIDE_AUTHORITY.getEnv("test", env) shouldBe "proxy.example"
        EnvVars.REFLECTION_DISABLED.getEnv(false, env).shouldBeTrue()
        EnvVars.MIN_GZIP_SIZE_BYTES.getEnv(42, env) shouldBe 512
        EnvVars.PERMIT_KEEPALIVE_TIME_SECS.getEnv(100L, env) shouldBe Long.MAX_VALUE
        // Another variable's value isn't this one's
        EnvVars.PROXY_PORT.getEnv(PROXY_HTTP_PORT, env) shouldBe PROXY_HTTP_PORT
      }
    }

    // Each typed read parses with the strict parsers below, so a value they refuse fails the read, naming the variable
    "getEnv should refuse a value its default's type can't read, naming the variable" {
      val env =
        mapOf(
          EnvVars.SD_ENABLED.name to "yes",
          EnvVars.PROXY_PORT.name to "80a",
          EnvVars.HANDSHAKE_TIMEOUT_SECS.name to "1.5",
        )::get

      shouldThrow<IllegalArgumentException> { EnvVars.SD_ENABLED.getEnv(false, env) }.message shouldContain "SD_ENABLED"
      shouldThrow<IllegalArgumentException> { EnvVars.PROXY_PORT.getEnv(0, env) }.message shouldContain "PROXY_PORT"
      shouldThrow<IllegalArgumentException> {
        EnvVars.HANDSHAKE_TIMEOUT_SECS.getEnv(0L, env)
      }.message shouldContain "HANDSHAKE_TIMEOUT_SECS"
    }

    // The same whether or not the environment sets PROXY_CONFIG, as it can where an IDE, not Gradle, runs the spec
    "getEnv without a lookup should read the process's environment" {
      EnvVars.PROXY_CONFIG.getEnv("default-value") shouldBe (System.getenv("PROXY_CONFIG") ?: "default-value")
    }

    // The build reads the names from the enums' sources and the Makefile (configureTestEnvironment in
    // build.gradle.kts), so this fails on an entry written in a form it doesn't match, whose variable a developer's
    // .env or shell, or the command line of a make the tests run under, as in make release RELEASE_BRANCH=master,
    // would give the specs.
    "the build should leave every variable the options, fromEnvironment, and make read out of the specs' environment" {
      val makeVariables = MAKE_VARIABLE.findAll(File("Makefile").readText()).map { it.groupValues[1] }.toList()
      makeVariables shouldContainAll ["RELEASE_BRANCH", "RELEASE_COMMIT"]
      val read =
        EnvVars.entries.map { it.name } +
          EnvironmentSetting.entries.map { it.variable } +
          HttpProxyVariable.entries.flatMap { it.names } +
          makeVariables +
          MAKE_FLAGS

      withClue("The variables the build removed, which only a run through Gradle has") {
        System.getProperty("removedEnvVars").orEmpty().split(",") shouldContainExactlyInAnyOrder read
      }
      read.filter { System.getenv(it) != null }.shouldBeEmpty()
    }

    // ==================== The Variables ====================

    // Every variable, by name, so adding, removing, or renaming one changes this list as well
    "EnvVars should hold exactly the listed variables" {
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

      assertSoftly {
        others.forEach { variable ->
          ["", " "].forEach { blank -> variable.valueIn(mapOf(variable.name to blank)::get) shouldBe blank }
          variable.valueIn(mapOf(variable.name to "set")::get) shouldBe "set"
          variable.valueIn(emptyMap<String, String>()::get).shouldBeNull()
        }
      }
    }

    // Kubernetes sets <SERVICE>_PORT to the address of each Service of a pod's namespace, so one named metrics gave
    // every pod METRICS_PORT=tcp://10.96.31.119:80, and the proxy and the agent refused to start on it, metrics on or
    // not.
    "a port variable should ignore a Service's address, and say why in the log" {
      PORTS.forEach { (variable, service) ->
        withClue(variable) {
          SERVICE_ADDRESSES.forEach { address ->
            var port = 0
            val logs =
              captureLogs<EnvVars> { port = variable.getEnv(PROXY_HTTP_PORT, mapOf(variable.name to address)::get) }

            port shouldBe PROXY_HTTP_PORT
            logs.map { it.level } shouldBe [Level.INFO]
            logs.single().formattedMessage.also { line ->
              line shouldContain "Ignoring ${variable.name}=$address"
              line shouldContain "a Service named $service,"
              line shouldContain "enableServiceLinks: false"
            }
          }
        }
      }
    }

    // No port is written that way, so ignoring one can't hide a setting, as ignoring any other value could
    "a port variable should still refuse any other value that isn't a number" {
      PORTS.keys.forEach { variable ->
        ["http://10.96.31.119:80", "10.96.31.119:80", "tcp", "TCP://10.96.31.119:80", "", " "].forEach { value ->
          withClue("$variable='$value'") {
            shouldThrow<IllegalArgumentException> {
              variable.getEnv(PROXY_HTTP_PORT, mapOf(variable.name to value)::get)
            }.message shouldContain "${variable.name} has invalid integer value: '$value'"
          }
        }
      }
    }

    // No Service sets one of these, as none ends in _PORT, so such a value was given on purpose
    "every other variable should keep a Service's address as its value" {
      val others = EnvVars.entries - PORTS.keys

      others.filter { it.name.endsWith("_PORT") }.shouldBeEmpty()
      assertSoftly {
        others.forEach { variable ->
          SERVICE_ADDRESSES.forEach { variable.valueIn(mapOf(variable.name to it)::get) shouldBe it }
        }
      }
    }

    // ==================== parseIntStrict validation ====================
    // The parser getEnv(Int) reads with, at its boundaries and on each value it refuses.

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
  }

  companion object {
    // The variables that read a blank value as unset
    private val UNSET_WHEN_BLANK: Set<EnvVars> = [EnvVars.PROXY_HOSTNAME, EnvVars.DASHBOARD_USERNAME]

    // The port variables, each with the name of the Service whose address Kubernetes puts in it
    private val PORTS: Map<EnvVars, String> =
      mapOf(
        EnvVars.PROXY_PORT to "proxy",
        EnvVars.AGENT_PORT to "agent",
        EnvVars.DASHBOARD_PORT to "dashboard",
        EnvVars.METRICS_PORT to "metrics",
        EnvVars.ADMIN_PORT to "admin",
      )
    private val SERVICE_ADDRESSES: List<String> =
      ["tcp://10.96.31.119:80", "udp://10.96.31.119:53", "sctp://10.96.31.119:9999", "tcp://[fd00:10:96::1f]:80"]

    // A variable the Makefile sets only when the environment doesn't
    private val MAKE_VARIABLE = Regex("""(?m)^\s*([^\s#]+)\s*\?=""")

    // The variables make passes its command line on in, its variables included
    private val MAKE_FLAGS: List<String> = ["MAKEFLAGS", "MAKELEVEL", "MFLAGS"]
  }
}

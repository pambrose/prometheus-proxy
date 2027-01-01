package io.prometheus.agent.ktor

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.typesafe.config.ConfigFactory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.server.config.ApplicationConfig
import io.ktor.server.config.ApplicationConfigurationException
import io.ktor.server.config.HoconApplicationConfig
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.config.yaml.YamlConfig
import io.prometheus.agent.EmbeddedAgentConfig
import io.prometheus.common.ConfigLoadException
import io.prometheus.metrics.model.registry.PrometheusRegistry
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.seconds

class PrometheusProxyAgentConfigTest : StringSpec() {
  // The warnings FileSettings logs while [block] runs
  private fun warnings(block: () -> Unit): List<String> {
    val logger = LoggerFactory.getLogger(FileSettings::class.java) as Logger
    val events = ListAppender<ILoggingEvent>().apply { start() }
    logger.addAppender(events)
    try {
      block()
    } finally {
      logger.detachAppender(events)
    }
    return events.list.map { it.formattedMessage }
  }

  init {
    "a key of the plugin's section it doesn't read should warn, naming the nearest" {
      warnings { PrometheusProxyAgentConfig(hocon("stop-timout = 5")) } shouldBe
        listOf(
          "prometheus-proxy.agent.stop-timout isn't a setting, so it has no effect; " +
            "did you mean prometheus-proxy.agent.stop-timeout?",
        )
    }

    // FULL_SECTION sets every name the plugin reads, and keys under labels, metrics-proxy-path-labels, and settings
    "a section of every name the plugin reads should warn about nothing, in HOCON, YAML, or text" {
      warnings {
        PrometheusProxyAgentConfig(hocon(FULL_SECTION))
        PrometheusProxyAgentConfig(yaml("full-section.yaml"))
        PrometheusProxyAgentConfig(MapApplicationConfig(*FULL_TEXT_SECTION))
      } shouldBe emptyList()
    }

    "a paths entry's key the plugin doesn't read should warn with the entry's index" {
      val section = """paths = [{ path = jobs_metrics, urll = "http://localhost:9000/metrics" }]"""
      warnings { PrometheusProxyAgentConfig(hocon(section)) } shouldBe
        listOf(
          "prometheus-proxy.agent.paths[0].urll isn't a setting, so it has no effect; " +
            "did you mean prometheus-proxy.agent.paths[0].url?",
        )
    }

    // HOCON reads an object of numbered keys as a list, as -D gives one: it takes the keys that are indices, a number
    // of 0 or more, and drops the others
    "a paths object's keys that aren't indices should be reported" {
      val section = """paths { 0 { path = jobs_metrics, url = "http://x" }, url = "http://y", "-1" { url = z } }"""
      hocon(section).configList("paths").map { it.property("url").getString() } shouldBe listOf("http://x")
      FileSettings(hocon(section)).unknownKeys() shouldContainExactlyInAnyOrder listOf("paths.url", "paths.-1.url")
    }

    // The plugin's names are listed in FileSettings, apart from the calls that read them, so a new setting read in one
    // place and not listed in the other would be warned about as unknown
    "every name the plugin's sources read should be one it knows" {
      val reads = sourceReads()
      reads.size shouldBeGreaterThan 20

      // A paths entry's names are read through target
      val (entryReads, sectionReads) = reads.partition { it.inEntry }

      FileSettings(MapApplicationConfig(*sectionReads.map { it.key to "1" }.toTypedArray())).unknownKeys() shouldBe
        emptyList()
      val entry = arrayOf("paths.size" to "1") + entryReads.map { "paths.0.${it.key}" to "1" }
      FileSettings(MapApplicationConfig(*entry)).unknownKeys() shouldBe emptyList()
    }

    "a misspelled section of keys should warn, naming the section it's near" {
      val section =
        """
        lables { team = web }
        setting { scrapeTimeoutSecs = 5 }
        paths = [{ url = "http://x", lables { a = b } }]
        """.trimIndent()
      warnings { PrometheusProxyAgentConfig(hocon(section)) } shouldBe
        listOf(
          "prometheus-proxy.agent.lables.team isn't a setting, so it has no effect; " +
            "did you mean prometheus-proxy.agent.labels.team?",
          "prometheus-proxy.agent.setting.scrapeTimeoutSecs isn't a setting, so it has no effect; " +
            "did you mean prometheus-proxy.agent.settings.scrapeTimeoutSecs?",
          "prometheus-proxy.agent.paths[0].lables.a isn't a setting, so it has no effect; " +
            "did you mean prometheus-proxy.agent.paths[0].labels.a?",
        )
    }

    "a key near no name the plugin reads should warn without a suggestion" {
      warnings { PrometheusProxyAgentConfig(MapApplicationConfig("zzzzzz" to "1")) } shouldBe
        listOf("prometheus-proxy.agent.zzzzzz isn't a setting, so it has no effect")
    }

    "an empty section sets nothing, and leaves the agent enabled and not required" {
      val config = PrometheusProxyAgentConfig(MapApplicationConfig())

      config.enabled shouldBe true
      config.required shouldBe false
      config.path.shouldBeNull()
      config.labels.shouldBeEmpty()
      config.builder().stopTimeout shouldBe 30.seconds
      config.builder().build().toConfig() shouldBe EmbeddedAgentConfig.builder().build().toConfig()
    }

    "a HOCON section sets what the same builder calls would" {
      val config = PrometheusProxyAgentConfig(hocon(FULL_SECTION))

      config.enabled shouldBe true
      config.required shouldBe true
      config.path shouldBe "my_app_metrics"
      config.labels shouldBe mapOf("team" to "web")
      config.builder().stopTimeout shouldBe 5.seconds
      config.builder().build().toConfig() shouldBe expectedTree(timeout = 5, clientTimeout = 10)
    }

    "a YAML section sets the same" {
      val config = PrometheusProxyAgentConfig(yaml("full-section.yaml"))

      config.required shouldBe true
      config.path shouldBe "my_app_metrics"
      config.labels shouldBe mapOf("team" to "web")
      config.builder().stopTimeout shouldBe 5.seconds
      config.builder().build().toConfig() shouldBe expectedTree(timeout = "5", clientTimeout = "10")
    }

    // As a YAML value from an environment variable that isn't set gives one; in a HOCON or YAML file, [] is a list
    "an empty settings value should be an empty list where the agent takes a list" {
      val config =
        PrometheusProxyAgentConfig(
          MapApplicationConfig(
            "settings.dashboard.allowedHosts" to "",
            "settings.filters.0.metricNameAllow" to "",
            "settings.filters.0.path" to "",
          ),
        )

      config.builder().build().toString() shouldContain
        "dashboard={allowedHosts=[]}, filters={0={metricNameAllow=[], path=}}"
    }

    // The plugin logs these settings as it starts the agent. Its names have hyphens, where the settings' have none, so
    // a settings key may have one by mistake, or be misspelled
    "the settings shown should leave out a secret under a settings key with hyphens, or one that isn't a setting" {
      val section =
        """
        settings {
          agentTokn = s3cret
          agent-token = s3cret
          client-key = s3cret
          proxy.http-proxy = "http://user:s3cret@127.0.0.1:9"
          scrapeTimeoutSecs = 5
        }
        """.trimIndent()

      val shown = PrometheusProxyAgentConfig(hocon(section)).builder().build().toString()

      shown shouldContain "agentTokn=(set)"
      shown shouldContain "agent-token=(set)"
      shown shouldContain "client-key=(set)"
      shown shouldContain "http-proxy=***@127.0.0.1:9"
      shown shouldContain "scrapeTimeoutSecs=5"
      shown shouldNotContain "s3cret"
    }

    "a YAML value from an environment variable that isn't set counts as unset" {
      PrometheusProxyAgentConfig(yaml("unset-proxy.yaml")).builder().proxy.shouldBeNull()
    }

    // A MapApplicationConfig holds every value as text, and a list as numbered keys
    "a section of text values sets the same" {
      val config = PrometheusProxyAgentConfig(MapApplicationConfig(*FULL_TEXT_SECTION))

      config.required shouldBe true
      config.path shouldBe "my_app_metrics"
      config.labels shouldBe mapOf("team" to "web")
      config.builder().build().toConfig() shouldBe expectedTree(timeout = "5", clientTimeout = "10")
    }

    // A blank dashboard username keeps admin, as the starter reads one, since the agent refuses it with a password
    "a blank value counts as unset, as an unset environment variable gives" {
      val config =
        PrometheusProxyAgentConfig(
          MapApplicationConfig(
            "proxy" to "",
            "token" to " ",
            "path" to "",
            "dashboard.username" to " ",
            "dashboard.password" to "pw",
          ),
        )

      config.path.shouldBeNull()
      config.builder().proxy.shouldBeNull()
      config.builder().token.shouldBeNull()
      config.builder().build().toString() shouldContain "username=admin"
    }

    "a client key alone still sets the client certificate, for the agent to reject" {
      val config = PrometheusProxyAgentConfig(MapApplicationConfig("client-key" to "KEY"))

      config.builder().build().toString() shouldContain "certChainPem=(none), privateKeyPem=(set)"
    }

    "the dashboard's login defaults to admin" {
      val config = PrometheusProxyAgentConfig(MapApplicationConfig("dashboard.password" to "pw"))

      config.builder().build().toString() shouldContain "username=admin"
    }

    // Labels with no path would do nothing, so the plugin says so rather than drop them unseen
    "metrics proxy path labels without a path are warned of" {
      warnings {
        val config = PrometheusProxyAgentConfig(MapApplicationConfig("metrics-proxy-path-labels.team" to "agents"))
        config.builder().build().toString() shouldNotContain "proxyPath"
      } shouldBe
        listOf("prometheus-proxy.agent.metrics-proxy-path-labels is set without metrics-proxy-path, so it does nothing")
    }

    // Each alone, with the other valid, so a check of one doesn't pass for the other's
    "enabled and required that aren't a boolean fail at once, naming the words they take" {
      listOf("enabled", "required").forEach { key ->
        shouldThrow<ConfigLoadException> {
          PrometheusProxyAgentConfig(MapApplicationConfig(key to "maybe"))
        }.message shouldBe "prometheus-proxy.agent.$key must be true, false, yes, no, on, or off: maybe"
      }
    }

    // As Typesafe Config's getBoolean reads them, the agent's own settings among them, and as Spring Boot's relaxed
    // binding does, ignoring case: in HOCON, yes and on are strings, so enabled = yes, or AGENT_ENABLED=on through
    // ${?AGENT_ENABLED}, failed the app's install (December 16 review, #41)
    "a boolean should take HOCON's yes, on, no, and off, in any case" {
      val section =
        """
        enabled = yes
        required = ON
        consolidated = off
        tls = On
        """
      val config = PrometheusProxyAgentConfig(hocon(section))
      val builder = config.builder()

      config.enabled shouldBe true
      config.required shouldBe true
      builder.build().toString() shouldContain "consolidated=false"
      builder.tls shouldBe true
      PrometheusProxyAgentConfig(MapApplicationConfig("enabled" to "No")).enabled shouldBe false
    }

    // The builder's stopTimeout, in Kotlin's duration format, or ISO 8601's
    "the file's stop-timeout sets how long the app's disposal waits for the agent's stop" {
      PrometheusProxyAgentConfig(MapApplicationConfig("stop-timeout" to "1m 30s")).builder().stopTimeout shouldBe
        90.seconds
      PrometheusProxyAgentConfig(MapApplicationConfig("stop-timeout" to "PT5S")).builder().stopTimeout shouldBe
        5.seconds
    }

    // As the Spring Boot starter's stop-timeout property reads one
    "a stop-timeout of a number alone is in seconds" {
      PrometheusProxyAgentConfig(MapApplicationConfig("stop-timeout" to "10")).builder().stopTimeout shouldBe
        10.seconds
    }

    // A zero timeout would give up on every stop at once
    "a stop-timeout that isn't a duration of more than zero fails the settings" {
      listOf("ten", "0", "0s", "-5s").forEach { value ->
        shouldThrow<ConfigLoadException> {
          PrometheusProxyAgentConfig(MapApplicationConfig("stop-timeout" to value)).builder()
        }.message shouldBe
          "prometheus-proxy.agent.stop-timeout must be a duration of more than zero, such as 10s: $value"
      }
    }

    "an agent block's stop timeout takes precedence over the file's, and null leaves it to the agent's stop" {
      val config = PrometheusProxyAgentConfig(MapApplicationConfig("stop-timeout" to "10s"))
      config.agent { stopTimeout = 5.seconds }

      config.builder().stopTimeout shouldBe 5.seconds

      config.agent { stopTimeout = null }

      config.builder().stopTimeout shouldBe null
    }

    "a port that isn't a number fails the settings" {
      val config = PrometheusProxyAgentConfig(MapApplicationConfig("metrics-port" to "ninety"))

      shouldThrow<ConfigLoadException> { config.builder() }.message shouldBe
        "prometheus-proxy.agent.metrics-port must be a number: ninety"
    }

    // A paths entry is handed to the builder's path(), which refuses a blank path, and now a blank URL too, where the
    // agent dropped the target at startup with a warning (November 26 review, #22)
    "a paths entry without a url, or with a blank one, fails the settings" {
      for (file in listOf(
        MapApplicationConfig("paths.size" to "1", "paths.0.path" to "jobs_metrics"),
        MapApplicationConfig("paths.size" to "1", "paths.0.path" to "jobs_metrics", "paths.0.url" to " "),
      )) {
        shouldThrow<ConfigLoadException> { PrometheusProxyAgentConfig(file).builder() }.message shouldBe
          "A URL is required for path jobs_metrics"
      }
    }

    // Read as the plugin is installed, these threw out of install(), before the install block ran, whether or not the
    // agent was enabled or required, and told no onFailure handler. A value the plugin can't read now fails the agent's
    // start, as any other value in the file does (November 26 review, #24).
    "a path or labels the plugin can't read fail the settings, not the install" {
      for (section in listOf("path { a = b }", "labels = \"team=web\"")) {
        val config = PrometheusProxyAgentConfig(hocon(section))

        config.path.shouldBeNull()
        config.labels.shouldBeEmpty()
        shouldThrow<ApplicationConfigurationException> { config.builder() }
      }
    }

    "the registry is served in-process at the path" {
      val config = PrometheusProxyAgentConfig(MapApplicationConfig("path" to "my_app_metrics", "labels.team" to "web"))
      config.registry = PrometheusRegistry()

      val shown = config.builder().build().toString()

      shown shouldContain "sources={my_app_metrics=in-process}"
    }

    "a registry without a path fails the settings" {
      val config = PrometheusProxyAgentConfig(MapApplicationConfig())
      config.registry = PrometheusRegistry()

      shouldThrow<ConfigLoadException> { config.builder() }.message shouldBe
        "prometheus-proxy.agent.path is required to serve a registry"
    }

    "the install block's settings take precedence over the file's" {
      val config = PrometheusProxyAgentConfig(MapApplicationConfig("proxy" to "from-file:50051", "path" to "file_path"))
      config.path = "code_path"
      config.registry = PrometheusRegistry()
      config.agent { proxy = "from-code:50051" }

      val builder = config.builder()

      builder.proxy shouldBe "from-code:50051"
      builder.build().toString() shouldContain "code_path=in-process"
      builder.build().toString() shouldNotContain "file_path"
    }

    // So each block's onFailure handler is added whatever failed, for the plugin to tell them of the failure
    "every agent block runs after a step that fails, and the first failure is then thrown" {
      val config = PrometheusProxyAgentConfig(MapApplicationConfig("metrics-port" to "ninety"))
      config.agent { name = "first" }
      config.agent { error("the secret store is down") }
      config.agent { token = "s3cret" }
      val builder = EmbeddedAgentConfig.builder()

      shouldThrow<ConfigLoadException> { config.applyTo(builder) }.message shouldBe
        "prometheus-proxy.agent.metrics-port must be a number: ninety"
      builder.name shouldBe "first"
      builder.token shouldBe "s3cret"
    }

    "every agent block runs, in turn" {
      val config = PrometheusProxyAgentConfig(MapApplicationConfig())
      config.agent { name = "first" }
      config.agent { token = "s3cret" }
      config.agent { name = "second" }

      val builder = config.builder()

      builder.name shouldBe "second"
      builder.token shouldBe "s3cret"
    }
  }

  private companion object {
    // FULL_SECTION as a MapApplicationConfig holds it: every value as text, and a list as numbered keys
    val FULL_TEXT_SECTION =
      arrayOf(
        "required" to "true",
        "name" to "my-app",
        "proxy" to "proxy-a:50051,proxy-b",
        "token" to "s3cret",
        "tls" to "true",
        "trust-certificate" to "TRUSTED",
        "authority" to "prometheus-proxy",
        "client-certificate" to "CHAIN",
        "client-key" to "KEY",
        "consolidated" to "true",
        "metrics-port" to "9101",
        "metrics-proxy-path" to "my_app_agent_metrics",
        "metrics-proxy-path-labels.team" to "agents",
        "dashboard.port" to "9102",
        "dashboard.host" to "127.0.0.1",
        "dashboard.username" to "ops",
        "dashboard.password" to "pw",
        "paths.size" to "1",
        "paths.0.path" to "jobs_metrics",
        "paths.0.url" to "http://localhost:9000/metrics",
        "paths.0.username" to "scraper",
        "paths.0.password" to "secret",
        "paths.0.labels.team" to "jobs",
        "settings.scrapeTimeoutSecs" to "5",
        "settings.http.clientTimeoutSecs" to "10",
        "path" to "my_app_metrics",
        "labels.team" to "web",
      )

    val FULL_SECTION =
      """
      enabled = true
      required = true
      name = my-app
      proxy = "proxy-a:50051,proxy-b"
      token = s3cret
      tls = true
      trust-certificate = TRUSTED
      authority = prometheus-proxy
      client-certificate = CHAIN
      client-key = KEY
      consolidated = true
      metrics-port = 9101
      metrics-proxy-path = my_app_agent_metrics
      metrics-proxy-path-labels { team = agents }
      dashboard { port = 9102, host = "127.0.0.1", username = ops, password = pw }
      paths = [
        {
          path = jobs_metrics
          url = "http://localhost:9000/metrics"
          username = scraper
          password = secret
          labels { team = jobs }
        }
      ]
      settings { scrapeTimeoutSecs = 5, http.clientTimeoutSecs = 10 }
      path = my_app_metrics
      labels { team = web }
      stop-timeout = 5s
      """.trimIndent()

    fun hocon(section: String): ApplicationConfig = HoconApplicationConfig(ConfigFactory.parseString(section))

    // The plugin's section of a YAML resource, as Ktor hands it to the plugin
    fun yaml(resource: String): ApplicationConfig =
      requireNotNull(YamlConfig(resource)) { "no $resource" }.config("prometheus-proxy.agent")

    // The tree the builder calls give that a FULL_SECTION file does; settings keep the type the file gives them
    fun expectedTree(
      timeout: Any,
      clientTimeout: Any,
    ) = EmbeddedAgentConfig
      .builder()
      .apply {
        name = "my-app"
        proxy = "proxy-a:50051,proxy-b"
        token = "s3cret"
        tls = true
        trustCertificatePem(pem = "TRUSTED", authority = "prometheus-proxy")
        clientCertificatePem(certChainPem = "CHAIN", privateKeyPem = "KEY")
        consolidated = true
        agentMetricsPort = 9101
        agentMetricsAt(path = "my_app_agent_metrics", labels = mapOf("team" to "agents"))
        dashboard(port = 9102, host = "127.0.0.1")
        dashboardLogin(password = "pw", username = "ops")
        path(
          path = "jobs_metrics",
          url = "http://localhost:9000/metrics",
          username = "scraper",
          password = "secret",
          labels = mapOf("team" to "jobs"),
        )
        setting(key = "scrapeTimeoutSecs", value = timeout)
        setting(key = "http.clientTimeoutSecs", value = clientTimeout)
      }.build()
      .toConfig()
  }
}

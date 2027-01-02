@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import com.pambrose.common.metrics.SystemMetrics
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigRenderOptions
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.prometheus.Agent
import io.prometheus.common.thrownByStart
import io.prometheus.common.ConfigLoadException
import io.prometheus.common.TestCerts.CA_CERT
import io.prometheus.common.TestCerts.CLIENT_CERT
import io.prometheus.common.TestCerts.CLIENT_KEY
import io.prometheus.common.TestCerts.read
import io.prometheus.metrics.model.registry.PrometheusRegistry
import java.io.File
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempFile
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

// The settings as one line, the form FromEnvironmentMain prints them in.
private fun EmbeddedAgentConfig.rendered() = toConfig().root().render(ConfigRenderOptions.concise())

// The typed builder for an embedded agent's in-memory config, and its Kotlin DSL: each method's setting reaches the
// agent's options as a config file's would, credentials are percent-encoded into a path's URL so they survive any
// character, and the built settings print without their secrets.
@Suppress("LargeClass")
class EmbeddedAgentConfigTest : StringSpec() {
  // The options an agent started from the config would resolve.
  private fun EmbeddedAgentConfig.options() = AgentOptions(toConfig())

  // The pathConfigs the agent would register.
  private fun EmbeddedAgentConfig.pathConfigs() = options().configVals.agent.pathConfigs

  // Why the agent refused to start with [config]; an agent that starts anyway is stopped, and fails the test.
  private fun startFailure(config: EmbeddedAgentConfig): String =
    thrownByStart { config.start(logBanner = false) }.shouldBeInstanceOf<ConfigLoadException>().message.orEmpty()

  // Clears the default registry, and has SystemMetrics, which registers each JVM metric group once per registry,
  // forget it, as HarnessSetup does, so an agent can register the groups again.
  private fun clearDefaultRegistry() {
    PrometheusRegistry.defaultRegistry.clear()
    SystemMetrics.forget(PrometheusRegistry.defaultRegistry)
  }

  // The settings FromEnvironmentMain prints, run in a JVM of its own on the test runtime classpath, whose
  // environment has [env] as its only fromEnvironment() variables. The output goes to a file rather than a pipe, as
  // BaseOptionsTest's forked mains' does, so a JVM that never exits fails the test at the timeout instead of blocking
  // the read.
  private fun fromEnvironmentInJvmOfItsOwn(env: Map<String, String>): String {
    val javaBin =
      ProcessHandle.current().info().command()
        .orElse(File(File(System.getProperty("java.home"), "bin"), "java").path)
    val outputFile = createTempFile("from-environment", ".log").toFile()
    try {
      val process =
        ProcessBuilder(javaBin, "-cp", System.getProperty("java.class.path"), FromEnvironmentMain::class.java.name)
          .redirectErrorStream(true)
          .redirectOutput(outputFile)
          .apply {
            environment().apply {
              keys.removeAll(EnvironmentSetting.entries.map { it.variable }.toSet())
              putAll(env)
            }
          }.start()
      val exited = process.waitFor(FORKED_JVM_TIMEOUT_SECS, TimeUnit.SECONDS)
      if (!exited)
        process.destroyForcibly().waitFor()
      val output = outputFile.readText()
      withClue(output) {
        exited.shouldBeTrue()
        process.exitValue() shouldBe 0
      }
      return output.lines().single { it.startsWith(SETTINGS_PREFIX) }.removePrefix(SETTINGS_PREFIX)
    } finally {
      outputFile.delete()
    }
  }

  init {
    "each builder method's setting reaches the agent's options" {
      val options =
        EmbeddedAgentConfig
          .builder()
          .name("my-app-1.0")
          .proxy("proxy-a.example.com:50443", "proxy-b.example.com")
          .token(TOKEN)
          .trustCertificatePem(read(CA_CERT), authority = "prometheus-proxy")
          .clientCertificatePem(read(CLIENT_CERT), read(CLIENT_KEY))
          .tls()
          .consolidated()
          .agentMetrics(9183)
          .build()
          .options()

      options.agentName shouldBe "my-app-1.0"
      options.proxyHostname shouldBe "proxy-a.example.com:50443,proxy-b.example.com:50051"
      options.agentToken shouldBe TOKEN
      options.overrideAuthority shouldBe "prometheus-proxy"
      options.hasTrustCertCollection.shouldBeTrue()
      options.isTlsEnabled.shouldBeTrue()
      options.tlsEnabled.shouldBeTrue()
      options.consolidated.shouldBeTrue()
      options.metricsEnabled.shouldBeTrue()
      options.metricsPort shouldBe 9183
    }

    // December 4 audit, #19: a proxy whose certificate the JVM trusts, as a public CA's, needs no certificate given.
    "tls alone should have the agent use TLS, trusting the JVM's trust store" {
      embeddedAgent { tls() }.options().apply {
        usesTls.shouldBeTrue()
        hasTrustCertCollection.shouldBeFalse()
      }
      embeddedAgent {
        tls()
        tls(false)
      }.options().usesTls.shouldBeFalse()
    }

    // In Kotlin, the settings that take one value are properties too.
    "each property sets what its method sets, and reads it back" {
      val byProperty =
        embeddedAgent {
          name = "my-app"
          proxy = "proxy.example.com:50443"
          token = TOKEN
          tls = true
          consolidated = true
          agentMetricsPort = 9183

          name shouldBe "my-app"
          proxy shouldBe "proxy.example.com:50443"
          token shouldBe TOKEN
          tls.shouldBeTrue()
          consolidated.shouldBeTrue()
          agentMetricsPort shouldBe 9183
        }
      val byMethod =
        embeddedAgent {
          name("my-app")
          proxy("proxy.example.com:50443")
          token(TOKEN)
          tls()
          consolidated()
          agentMetrics(9183)
        }

      byProperty.toConfig() shouldBe byMethod.toConfig()
    }

    // As PROXY_HOSTNAME does, the proxy property takes several endpoints, separated by commas, and reads them back so.
    "the proxy property takes a comma-separated failover list, as the vararg method does" {
      val config = embeddedAgent { proxy = "proxy-a.example.com:50443, proxy-b.example.com" }
      config.options().proxyHostname shouldBe "proxy-a.example.com:50443,proxy-b.example.com:50051"
      config.toConfig() shouldBe
        embeddedAgent { proxy("proxy-a.example.com:50443", "proxy-b.example.com") }.toConfig()
      val endpoints = embeddedAgent { proxy("a:1", "b:2") }.toConfig().getStringList("agent.proxy.endpoints")
      endpoints shouldBe ["a:1", "b:2"]
    }

    "a property set to null takes its setting out" {
      val options =
        embeddedAgent {
          name = "my-app"
          token = TOKEN
          agentMetricsPort = 9183
          name = null
          token = null
          agentMetricsPort = null
        }.options()

      options.agentName shouldBe ""
      options.agentToken shouldBe ""
      options.metricsEnabled.shouldBeFalse()
    }

    // The agent's dashboard, off unless a port is given; its host and login are the builder's too.
    "dashboard turns on the agent's dashboard, on its port and host, with a login when one is set" {
      val options =
        EmbeddedAgentConfig
          .builder()
          .dashboard(9195, "127.0.0.1")
          .dashboardLogin(password = DASHBOARD_PASSWORD, username = "ops")
          .build()
          .options()

      options.dashboardEnabled.shouldBeTrue()
      options.dashboardPort shouldBe 9195
      options.dashboardHost shouldBe "127.0.0.1"
      options.dashboardUsername shouldBe "ops"
      options.dashboardPassword shouldBe DASHBOARD_PASSWORD
      EmbeddedAgentConfig.builder().build().options().dashboardEnabled.shouldBeFalse()
    }

    "the dashboard port is a property too, and its password stays out of toString" {
      val config =
        embeddedAgent {
          dashboardPort = 9195
          dashboardPort shouldBe 9195
          dashboardLogin(password = DASHBOARD_PASSWORD)
        }

      config.options().dashboardUsername shouldBe "admin"
      config.toString() shouldNotContain DASHBOARD_PASSWORD
      embeddedAgent {
        dashboardPort = 9195
        dashboardPort = null
      }.options().dashboardEnabled.shouldBeFalse()
    }

    "a builder with nothing set gives the built-in defaults" {
      val options = EmbeddedAgentConfig.builder().build().options()
      options.proxyHostname shouldBe "localhost:50051"
      options.agentToken shouldBe ""
      options.hasTrustCertCollection.shouldBeFalse()
      options.usesTls.shouldBeFalse()
      options.consolidated.shouldBeFalse()
      options.metricsEnabled.shouldBeFalse()
    }

    // The agent sends a URL's user info as Basic Auth, so every character a password can hold has to survive it.
    "scrapeSelf percent-encodes the credentials into the app's URL, so any character survives" {
      val pathConfig =
        embeddedAgent { scrapeSelf(path = "my_app_metrics", port = 8080, username = "agent", password = PASSWORD) }
          .pathConfigs()
          .single()

      pathConfig.path shouldBe "my_app_metrics"
      val url = URI(pathConfig.url)
      url.userInfo shouldBe "agent:$PASSWORD"
      url.host shouldBe "127.0.0.1"
      url.port shouldBe 8080
      url.path shouldBe "/metrics"
    }

    "scrapeSelf takes another metrics path, with or without its slash, and no credentials" {
      val urls =
        embeddedAgent {
          scrapeSelf(path = "a", port = 9000, metricsPath = "/actuator/prometheus")
          scrapeSelf(path = "/b", port = 9001, metricsPath = "stats")
        }.pathConfigs().map { it.path to it.url }

      urls shouldBe ["a" to "http://127.0.0.1:9000/actuator/prometheus", "b" to "http://127.0.0.1:9001/stats"]
    }

    // An app reads its settings from env vars, which give an empty string when unset.
    "an empty username and password, or an empty certificate, count as none" {
      val config = embeddedAgent { scrapeSelf("app", 8080, username = "", password = "").trustCertificatePem("") }
      config.pathConfigs().single().url shouldBe "http://127.0.0.1:8080/metrics"
      config.toString() shouldContain "trustCertCollectionPem=(none)"
      config.options().hasTrustCertCollection.shouldBeFalse()
    }

    "path splices a username and password into any URL, encoded" {
      val config = embeddedAgent { path("x", "https://sidecar:9443/metrics", "user", "pass word") }
      val url = URI(config.pathConfigs().single().url)
      url.scheme shouldBe "https"
      url.userInfo shouldBe "user:pass word"
      url.host shouldBe "sidecar"
    }

    // Read as the agent reads it: a Compose service name such as my_sidecar isn't a host java.net.URI accepts.
    "path refuses separate credentials for a URL that already has its own" {
      ["http://u:p@sidecar:9100/metrics", "http://u:p@my_sidecar:9100/metrics"].forEach { url ->
        val e = shouldThrow<ConfigLoadException> { embeddedAgent { path("x", url, "user", "password") } }
        e.message shouldContain "already has credentials"
      }
    }

    "a path's labels are written as the JSON pathConfigs takes" {
      embeddedAgent { scrapeSelf("app", 8080, labels = mapOf("job" to "my-app", "team" to "a b")) }
        .pathConfigs()
        .single()
        .labels shouldBe """{"job":"my-app","team":"a b"}"""
    }

    // A source is code, which no config tree can hold, so the agent gets it apart from the tree, as a static path.
    "source adds a path the agent serves in-process, which the config tree leaves out" {
      val source = MetricsSource { _, _, _ -> "" }
      val config = embeddedAgent { source(path = "/app_metrics", source = source, labels = mapOf("job" to "app")) }

      config.agentOptions().metricsSources.single().apply {
        path shouldBe "app_metrics"
        url shouldBe IN_PROCESS_TARGET
        labels shouldBe """{"job":"app"}"""
        metricsSource shouldBeSameInstanceAs source
      }
      config.toConfig().hasPath("agent.pathConfigs").shouldBeFalse()
      config.options().metricsSources.shouldBeEmpty()
    }

    "a source path without labels gets the empty JSON object pathConfigs gives" {
      embeddedAgent { source("app_metrics") { _, _, _ -> "" } }
        .agentOptions()
        .metricsSources
        .single()
        .labels shouldBe "{}"
    }

    // A source in hand, as from Java, goes after the path, with labels between them or not.
    "source takes a source value after the path, with or without labels" {
      val source = MetricsSource { _, _, _ -> "" }
      val sources =
        embeddedAgent {
          source("a", source)
          source("b", mapOf("job" to "b"), source)
        }.agentOptions().metricsSources

      sources.map { it.path to it.labels } shouldBe ["a" to "{}", "b" to """{"job":"b"}"""]
      sources.forEach { it.metricsSource shouldBeSameInstanceAs source }
    }

    "toString shows a source path as in-process" {
      embeddedAgent { source("app_metrics") { _, _, _ -> "" } }.toString() shouldContain "app_metrics=in-process"
    }

    // The agent checks a source path as it checks a pathConfigs entry, at startup, where it can be fixed, and names it
    // as what added it, since no pathConfigs entry holds it. Only a duplicate and a character the proxy refuses are
    // checked there: a path the proxy refuses for another reason, such as one with two segments, fails as it registers.
    "a source path that a pathConfigs entry also names, or with a character the proxy refuses, fails the start" {
      val duplicate =
        startFailure(
          embeddedAgent {
            path("app_metrics", "http://127.0.0.1:9100/metrics")
            source("/app_metrics") { _, _, _ -> "" }
          },
        )
      duplicate shouldContain "Path /app_metrics is given by agent.pathConfigs entry \"app_metrics\" and source()"

      val refused = startFailure(embeddedAgent { source("app metrics") { _, _, _ -> "" } })
      refused shouldContain "Path 'app metrics', given by source(), is one the proxy refuses"
      refused shouldNotContain "pathConfigs"
    }

    // The path agentMetricsAt gives the agent's own metrics is checked with the others, under the setting it sets
    "an agent metrics path that another path also names, or with a character the proxy refuses, fails the start" {
      val duplicate =
        startFailure(
          embeddedAgent {
            source("app_metrics") { _, _, _ -> "" }
            agentMetricsAt(path = "app_metrics")
          },
        )
      duplicate shouldContain "Path /app_metrics is given by source() and agent.metrics.proxyPath"

      val refused = startFailure(embeddedAgent { agentMetricsAt(path = "agent metrics") })
      refused shouldContain "Path 'agent metrics', given by agent.metrics.proxyPath, is one the proxy refuses"
    }

    "setting sets any agent setting by its key, ahead of a builder method's" {
      val options =
        embeddedAgent {
          name("from-the-builder")
          setting("name", "from-a-setting")
          setting("scrapeTimeoutSecs", 7)
          setting("http.maxContentLengthMBytes", 33)
        }.options()

      options.agentName shouldBe "from-a-setting"
      options.scrapeTimeoutSecs shouldBe 7
      options.maxContentLengthMBytes shouldBe 33
    }

    // An app may log its settings; the token, the private key, and a path's credentials stay out.
    "toString leaves out the token, the private key, and a path's credentials" {
      val shown =
        embeddedAgent {
          name("app")
          token(TOKEN)
          clientCertificatePem(read(CLIENT_CERT), read(CLIENT_KEY))
          trustCertificatePem(read(CA_CERT))
          scrapeSelf("app_metrics", 8080, "user", PASSWORD)
        }.toString()

      shown shouldContain "name=app"
      shown shouldContain "agentToken=(set)"
      shown shouldContain "privateKeyPem=(set)"
      shown shouldContain "url=http://***@127.0.0.1:8080/metrics"
      [TOKEN, "user", "p%40ss", read(CLIENT_KEY).lines()[1]].forEach { shown shouldNotContain it }
    }

    "toString leaves out a login in a proxy's address" {
      fun shown(block: EmbeddedAgentConfig.Builder.() -> Unit) = embeddedAgent(block).toString()

      shown { proxy("proxy-a:50051", "bob:$PASSWORD@proxy-b") } shouldContain "endpoints=[proxy-a:50051, ***@proxy-b]"
      shown { setting("proxy.hostname", "http://a/$PASSWORD@proxy-b") } shouldContain "hostname=http://***@proxy-b"
      shown { proxy("https://proxy-a:443") } shouldContain "endpoints=[https://proxy-a:443]"
      // A comma in a password splits the address, as the builder takes a list of them
      shown { proxy("bob:$PASSWORD,x@proxy-b") } shouldContain "endpoints=[***, ***@proxy-b]"
      // As Spring Boot gives a list in the starter's settings
      shown { setting("proxy.endpoints.0", "bob:$PASSWORD@proxy-b") } shouldContain "endpoints={0=***@proxy-b}"
      shown { proxy("https://proxy-a/?token=hunter2") } shouldContain "endpoints=[https://proxy-a/?token=***]"
    }

    // It's read from the built tree, so what setting() overrides shows too, and a secret set that way stays out.
    "toString shows what setting sets, with its secrets left out" {
      val shown =
        embeddedAgent {
          name("from-the-builder")
          setting("name", "from-a-setting")
          setting("agentToken", TOKEN)
          setting("http.trustStorePassword", PASSWORD)
        }.toString()

      shown shouldContain "name=from-a-setting"
      shown shouldContain "agentToken=(set)"
      shown shouldContain "trustStorePassword=(set)"
      ["from-the-builder", TOKEN, PASSWORD].forEach { shown shouldNotContain it }
    }

    // Spring Boot lowercases a map key read from an environment variable, as the starter's settings.* gives them: a
    // secret's key in any case stays out, as the toString an app logs mustn't show a token or a PEM.
    "toString leaves out a secret whose key is in another case" {
      val shown =
        embeddedAgent {
          setting("agenttoken", TOKEN)
          setting("tls.privatekeypem", PEM)
          setting("dashboard.PASSWORD", PASSWORD)
        }.toString()

      shown shouldContain "agenttoken=(set)"
      shown shouldContain "privatekeypem=(set)"
      shown shouldContain "PASSWORD=(set)"
      [TOKEN, PEM, PASSWORD].forEach { shown shouldNotContain it }
    }

    // As an app writes its own properties: such a key isn't a setting, but what it holds is the secret all the same.
    // The starter and the Ktor plugin log these settings as they start the agent.
    "toString leaves out a secret whose key has hyphens or underscores, or is only like a setting's" {
      val shown =
        embeddedAgent {
          setting("agent-token", TOKEN)
          setting("agent_token", TOKEN)
          setting("token", TOKEN)
          setting("proxy.http-proxy", "http://user:$PASSWORD@127.0.0.1:9")
          setting("proxy.http_proxy", "http://user:$PASSWORD@127.0.0.1:9")
          setting("tls.private-key-pem", PEM)
          setting("tls.private-key", PEM)
          setting("http.trust-store-password", PASSWORD)
        }.toString()

      ["agent-token", "agent_token", "token", "private-key-pem", "private-key", "trust-store-password"].forEach {
        shown shouldContain "$it=(set)"
      }
      ["http-proxy", "http_proxy"].forEach { shown shouldContain "$it=***@127.0.0.1:9" }
      [TOKEN, PEM, PASSWORD].forEach { shown shouldNotContain it }
    }

    // Under a setting's own key, however it's spelled, and where a setting takes a host and was given a URL
    "toString masks the login in a URL whatever setting it's given to" {
      val url = "http://user:$PASSWORD@127.0.0.1:9"
      val shown =
        embeddedAgent {
          setting("proxy.httpProxy", url)
          setting("proxy.HTTP-PROXY", url)
          setting("proxy.hostname", url)
          setting("proxy.endpoints", [url])
          setting("dashboard.allowedOrigins.0", url)
          setting("pathConfigs", [mapOf("path" to "app", "url" to url)])
        }.toString()

      [
        "httpProxy=***", "HTTP-PROXY=***", "hostname=http://***", "endpoints=[http://***", "0=http://***",
        "url=http://***",
      ].forEach { shown shouldContain "$it@127.0.0.1:9" }
      shown shouldNotContain PASSWORD
    }

    // What a misspelled key holds may be a secret its right spelling would have hidden, so no rule on the key's name is
    // enough. The key is shown, for the one who misspelled it.
    "toString shows what a key that isn't a setting holds only as set or not" {
      val secrets =
        mapOf(
          "agentTokn" to TOKEN,
          "tls.privateKeyPerm" to PEM,
          "dashbord.password" to PASSWORD,
          "https-proxy" to "http://user:$PASSWORD@127.0.0.1:9",
          "credentials" to [TOKEN, PASSWORD],
          "login" to mapOf("user" to TOKEN, "pass" to mapOf("first" to PASSWORD)),
          // A section given as a value, and a setting given as a section
          "http" to PASSWORD,
          "proxy.hostname.pass" to PASSWORD,
          // In a path's entry and a filter's, given as a list and by number, and under a list's key that's no index
          "pathConfigs" to [mapOf("path" to "app", "passwd" to PASSWORD)],
          "filters.0.passwd" to PASSWORD,
          "filters.first.path" to PASSWORD,
        )
      val shown = embeddedAgent { secrets.forEach { (key, value) -> setting(key, value) } }.toString()

      [
        "agentTokn=(set)", "privateKeyPerm=(set)", "dashbord={password=(set)}", "https-proxy=(set)",
        "credentials=[(set), (set)]", "login={pass={first=(set)}, user=(set)}", "http=(set)", "hostname={pass=(set)}",
        "pathConfigs=[{passwd=(set), path=app}]", "filters={0={passwd=(set)}, first={path=(set)}}",
      ].forEach { shown shouldContain it }
      [TOKEN, PEM, PASSWORD].forEach { shown shouldNotContain it }
    }

    // As an environment variable that's set but empty gives one
    "toString shows a blank value of a key that isn't a setting as not set" {
      embeddedAgent { ["agentTokn", "login.user"].forEach { setting(it, " ") } }.toString() shouldBe
        "EmbeddedAgentConfig({agentTokn=(none), login={user=(none)}})"
    }

    "toString shows a setting that isn't a secret" {
      val shown =
        embeddedAgent {
          scrapeSelf("app_metrics", 8080)
          setting("scrapeTimeoutSecs", 7)
          setting("tls.privateKeyFilePath", "/etc/agent.key")
          setting("http.trustStorePath", "/etc/trust.jks")
          setting("dashboard.username", "ops")
          setting("dashboard.showOnProxy", false)
          setting("proxy.endpoints", ["proxy.example.com:50051"])
          setting("metrics.proxyPathLabels", """{"runbook":"https://wiki.example.com/?page=7"}""")
        }.toString()

      [
        "url=http://127.0.0.1:8080/metrics", "scrapeTimeoutSecs=7", "privateKeyFilePath=/etc/agent.key",
        "trustStorePath=/etc/trust.jks", "username=ops", "showOnProxy=false", "endpoints=[proxy.example.com:50051]",
        """proxyPathLabels={"runbook":"https://wiki.example.com/?page=7"}""",
      ].forEach { shown shouldContain it }
    }

    // A section as a map, a list's entries as maps or by number, as Spring Boot gives a YAML list's, and a key in
    // another case or with hyphens
    "toString shows a setting however it's given" {
      val filter = mapOf("path" to "app", "metricNameAllow" to ["app_.*"], "metricNameDeny" to emptyList<String>())
      val shown =
        embeddedAgent {
          setting("http", mapOf("maxConcurrentClients" to 4, "clientCache" to mapOf("maxSize" to 9)))
          setting("pathConfigs", [mapOf("name" to "App", "path" to "app", "url" to "http://app/m", "labels" to "{}")])
          setting("filters", [filter])
          setting("proxy.endpoints.0", "proxy.example.com")
          setting("scrape-timeout-secs", 7)
          setting("DASHBOARD.show_on_proxy", false)
        }.toString()

      shown shouldBe
        "EmbeddedAgentConfig({DASHBOARD={show_on_proxy=false}, " +
        "filters=[{metricNameAllow=[app_.*], metricNameDeny=[], path=app}], " +
        "http={clientCache={maxSize=9}, maxConcurrentClients=4}, " +
        "pathConfigs=[{labels={}, name=App, path=app, url=http://app/m}], " +
        "proxy={endpoints={0=proxy.example.com}}, scrape-timeout-secs=7})"
    }

    // Spring Boot reads a YAML file's [] as an empty string, and gives a list's entries by number, so a filter that
    // only denies, which has to write metricNameAllow: [], kept the starter's agent off
    "setting reads an empty string as an empty list where a setting takes a list" {
      val numbered =
        embeddedAgent {
          ["proxy.endpoints", "dashboard.allowedOrigins", "dashboard.allowedHosts", "dashboard.trustedProxies"]
            .forEach { setting(it, "") }
          setting("filters.0.path", "app")
          setting("filters.0.metricNameAllow", "")
          setting("filters.0.metricNameDeny.0", "go_.*")
          setting("filters.0.allowedQueryParams", "")
        }
      numbered.options().configVals.agent.run {
        [proxy.endpoints, dashboard.allowedOrigins, dashboard.allowedHosts, dashboard.trustedProxies]
          .forEach { it shouldBe emptyList() }
        filters.single().run {
          [metricNameAllow, metricNameDeny, allowedQueryParams] shouldBe [[], ["go_.*"], []]
        }
      }

      // The list itself, and an entry given as a map
      embeddedAgent { ["filters", "pathConfigs"].forEach { setting(it, "") } }.options().configVals.agent.run {
        filters shouldBe emptyList()
        pathConfigs shouldBe emptyList()
      }
      val entry = mapOf("path" to "app", "metricNameAllow" to "", "metricNameDeny" to "")
      for (given in [mapOf("filters" to [entry]), mapOf("filters.0" to entry)]) {
        embeddedAgent { given.forEach { (key, value) -> setting(key, value) } }.options().configVals.agent.filters
          .single().run { [metricNameAllow, metricNameDeny, allowedQueryParams] shouldBe [[], [], null] }
      }
    }

    // Only an empty string, and only for a list: a setting that takes text keeps one, and the agent still refuses a
    // string that isn't empty, blank or not, where it wants a list, and an empty one where it wants a number
    "setting leaves every other string as it is" {
      embeddedAgent { ["name", "dashboard.path"].forEach { setting(it, "") } }.options().configVals.agent.run {
        name shouldBe ""
        dashboard.path shouldBe ""
      }
      embeddedAgent { setting("dashboard.allowedHosts", [""]) }.toConfig()
        .getStringList("agent.dashboard.allowedHosts") shouldBe [""]
      val refused = ["filters" to " ", "proxy.endpoints" to "proxy:50051", "scrapeTimeoutSecs" to "", "http" to ""]
      for ((key, value) in refused) {
        val reason = startFailure(embeddedAgent { setting(key, value) })
        reason shouldContain "${key.substringAfterLast('.')} has type STRING"
      }
    }

    // The agent resolves a substitution as it loads the config, until when nothing of a value with one can be read: a
    // build that looked for empty strings there threw
    "setting leaves a substitution for the agent to resolve" {
      fun given(hocon: String) = ConfigFactory.parseString(hocon).root().getValue("given")

      fun agentWith(
        key: String,
        hocon: String,
      ) = embeddedAgent {
        setting(key, given(hocon))
        setting("dashboard.allowedOrigins", "")
      }.options().configVals.agent.apply { dashboard.allowedOrigins shouldBe emptyList() }

      val path = System.getenv("PATH")
      agentWith("name", $$"given = ${PATH}").name shouldBe path
      agentWith("name", $$"given = x-${PATH}").name shouldBe "x-$path"
      agentWith("dashboard.allowedHosts", $$"given = [${PATH}]").dashboard.allowedHosts shouldBe [path]
      agentWith("dashboard.allowedHosts", $$"given = ${?NOT_SET_HERE}").dashboard.allowedHosts shouldBe emptyList()
      agentWith("http", $$"given { maxContentLengthMBytes = ${?NOT_SET_HERE}, clientTimeoutSecs = 33 }")
        .http.clientTimeoutSecs shouldBe 33
      agentWith("http", $$"given = ${?NOT_SET_HERE}, given = { clientTimeoutSecs = 33 }")
        .http.clientTimeoutSecs shouldBe 33
      // With no empty string beside it
      embeddedAgent { setting("name", given($$"given = ${PATH}")) }.options().configVals.agent.name shouldBe path
    }

    "fromEnvironment sets the proxy, the token, and the certificate from the PROMETHEUS_ variables" {
      val env =
        mapOf(
          "PROMETHEUS_PROXY" to " proxy-a.example.com:50443,proxy-b.example.com ",
          "PROMETHEUS_AGENT_TOKEN" to "$TOKEN\n",
          "PROMETHEUS_PROXY_CERT" to read(CA_CERT),
          "PROMETHEUS_PROXY_AUTHORITY" to "proxy.internal",
        )

      val options = EmbeddedAgentConfig.builder().fromEnvironment(env::get).build().options()

      options.proxyHostname shouldBe "proxy-a.example.com:50443,proxy-b.example.com:50051"
      options.agentToken shouldBe TOKEN
      options.hasTrustCertCollection.shouldBeTrue()
      options.overrideAuthority shouldBe "proxy.internal"
    }

    // The Cloud Platforms page issues the proxy's certificate to prometheus-proxy, as the demos' apps default it
    "fromEnvironment checks the certificate against prometheus-proxy without PROMETHEUS_PROXY_AUTHORITY" {
      val env = mapOf("PROMETHEUS_PROXY_CERT" to read(CA_CERT), "PROMETHEUS_PROXY_AUTHORITY" to " ")

      embeddedAgent { fromEnvironment(env::get) }.options().overrideAuthority shouldBe "prometheus-proxy"
    }

    "fromEnvironment leaves a setting alone when its variable is unset or blank" {
      val env = mapOf("PROMETHEUS_PROXY" to "", "PROMETHEUS_AGENT_TOKEN" to "  ", "PROMETHEUS_PROXY_AUTHORITY" to "x")

      val config =
        embeddedAgent {
          proxy = "proxy.example.com"
          token = TOKEN
          fromEnvironment(env::get)
        }

      config.options().proxyHostname shouldBe "proxy.example.com:50051"
      config.options().agentToken shouldBe TOKEN
      // The authority goes with a certificate, and there is none
      config.options().isTlsEnabled.shouldBeFalse()
      config.toString() shouldNotContain "overrideAuthority"
    }

    "a builder method called after fromEnvironment takes precedence" {
      val env = mapOf("PROMETHEUS_PROXY" to "from-the-environment:50051")

      embeddedAgent {
        fromEnvironment(env::get)
        proxy = "from-the-code:50051"
      }.options().proxyHostname shouldBe "from-the-code:50051"
    }

    // fromEnvironment() is the lookup's overload reading the process's environment, which a test can't set in its own
    // JVM. Where the tests run, none of the variables is set, so comparing the two there passed for a fromEnvironment()
    // that read nothing. A JVM of its own, given all four, builds the settings the lookup builds from them.
    "fromEnvironment reads the process's environment" {
      val env =
        mapOf(
          "PROMETHEUS_PROXY" to "proxy.example.com:50443",
          "PROMETHEUS_AGENT_TOKEN" to TOKEN,
          "PROMETHEUS_PROXY_CERT" to read(CA_CERT),
          "PROMETHEUS_PROXY_AUTHORITY" to "proxy.internal",
        )

      val fromProcess = fromEnvironmentInJvmOfItsOwn(env)

      fromProcess shouldBe embeddedAgent { fromEnvironment(env::get) }.rendered()
      fromProcess shouldContain "proxy.example.com:50443"
      fromProcess shouldContain TOKEN
      fromProcess shouldContain "proxy.internal"
    }

    "agentMetricsAt adds an in-process path for the agent's own metrics, which turns on its metrics but no port" {
      val config =
        embeddedAgent {
          agentMetricsAt(path = "/my_app_agent_metrics", labels = mapOf("team" to "web"))
        }
      // An agent built from the settings, never started
      val agent =
        Agent(
          options = config.agentOptions(),
          inProcessServerName = "embedded-config-${System.nanoTime()}",
          testMode = true,
        )
      try {
        val path = agent.pathManager.pathConfigs.single()
        path.path shouldBe "my_app_agent_metrics"
        path.url shouldBe "in-process"
        path.labels shouldBe """{"team":"web"}"""
        path.metricsSource.shouldBeInstanceOf<AgentMetricsSource>()
        // A startup message names the setting that added it
        path.origin shouldBe "agent.metrics.proxyPath"
        agent.collectsMetrics.shouldBeTrue()
        agent.isMetricsEnabled.shouldBeFalse()
      } finally {
        agent.grpcService.shutDown()
        agent.agentHttpService.close()
      }
      // It's a setting, so the tree a config file holds carries it, and an agent started from that tree serves it
      config.toString() shouldContain "proxyPath=my_app_agent_metrics"
      config.toConfig().getString("agent.metrics.proxyPath") shouldBe "my_app_agent_metrics"
      config.toConfig().getString("agent.metrics.proxyPathLabels") shouldBe """{"team":"web"}"""
      AgentOptions(config.toConfig()).metricsProxyPath shouldBe "my_app_agent_metrics"
      config.toConfig().hasPath("agent.pathConfigs").shouldBeFalse()
    }

    "agentMetricsAt called again moves the agent's metrics to the new path" {
      val config =
        embeddedAgent {
          agentMetricsAt(path = "first_agent_metrics")
          agentMetricsAt(path = "second_agent_metrics")
        }

      config.agentOptions().metricsProxyPath shouldBe "second_agent_metrics"
      config.agentOptions().metricsProxyPathLabels shouldBe "{}"
    }

    // AGENTS.md: an embedded agent's path serves only its agent_* series, the JVM's being its host's. A standalone
    // agent with its metrics port off registers the JVM metric groups its agent.metrics settings turn on, for its path
    // to serve (AgentMetricsProxyPathTest); one started embedded registers none of them in the host's default
    // registry, where they could collide with the host's own JVM collectors, even with those settings on. An agent
    // built from the same settings directly, as the standalone agent is, registers them, so the check can fail.
    "an embedded agent with its own metrics path leaves the JVM metric groups to its host, even with them turned on" {
      val config =
        embeddedAgent {
          // Nothing listens there: the agent connects to no proxy, and retries until it stops
          proxy = "localhost:1"
          agentMetricsAt(path = "embedded_agent_metrics")
          setting("metrics.standardExportsEnabled", true)
          setting("metrics.threadExportsEnabled", true)
        }

      fun jvmFamilies() =
        PrometheusRegistry.defaultRegistry
          .scrape()
          .map { it.metadata.prometheusName }
          .filter { it.startsWith("jvm_") || it.startsWith("process_") }

      clearDefaultRegistry()
      try {
        config.start(logBanner = false).use { jvmFamilies().shouldBeEmpty() }

        val standalone =
          Agent(
            options = config.agentOptions(),
            inProcessServerName = "embedded-config-${System.nanoTime()}",
            testMode = true,
          )
        standalone.startSync()
        try {
          jvmFamilies() shouldContainAll ["process_cpu_seconds", "jvm_threads_current"]
        } finally {
          standalone.stopSync()
        }
      } finally {
        clearDefaultRegistry()
      }
    }

    "source with a registry serves it in-process, with or without labels" {
      val registry = PrometheusRegistry()
      val sources =
        embeddedAgent {
          source(path = "app_metrics", registry = registry)
          source(path = "jobs_metrics", labels = mapOf("team" to "batch"), registry = registry)
        }.agentOptions().metricsSources

      sources.map { it.path } shouldBe ["app_metrics", "jobs_metrics"]
      sources.map { it.labels } shouldBe ["{}", """{"team":"batch"}"""]
      sources.forEach { it.metricsSource.shouldBeInstanceOf<RegistryMetricsSource>() }
    }

    // The handle's, not the agent's: a standalone agent has no use for it, so the tree a file would hold leaves it out
    "the stop timeout is unset unless set, from Kotlin or Java, and isn't in the tree" {
      embeddedAgent {}.stopTimeout shouldBe null

      val fromKotlin = embeddedAgent { stopTimeout = 5.seconds }
      val fromJava = EmbeddedAgentConfig.builder().stopTimeout(5.seconds.toJavaDuration()).build()

      fromKotlin.stopTimeout shouldBe 5.seconds
      fromJava.stopTimeout shouldBe 5.seconds
      fromKotlin.toConfig() shouldBe embeddedAgent {}.toConfig()
      fromKotlin.toString() shouldContain "stopTimeout=5s"
      embeddedAgent { stopTimeout = null }.stopTimeout shouldBe null
    }

    // A zero timeout would give up on every stop at once
    "a stop timeout of zero or less throws ConfigLoadException" {
      shouldThrow<ConfigLoadException> { embeddedAgent { stopTimeout = 0.seconds } }.message shouldBe
        "A stop timeout must be more than zero: 0s"
      shouldThrow<ConfigLoadException> {
        EmbeddedAgentConfig.builder().stopTimeout(java.time.Duration.ofSeconds(-1))
      }.message shouldBe "A stop timeout must be more than zero: -1s"
    }

    // As a setting the agent rejects throws ConfigLoadException when it starts, so does a value the builder rejects.
    "a blank path, a port out of range, or a URL with no scheme throws ConfigLoadException" {
      shouldThrow<ConfigLoadException> { embeddedAgent { agentMetricsAt(path = "/") } }
      shouldThrow<ConfigLoadException> { embeddedAgent { agentMetricsAt(path = " / ") } }
      shouldThrow<ConfigLoadException> { embeddedAgent { scrapeSelf(" ", 8080) } }
      shouldThrow<ConfigLoadException> { embeddedAgent { scrapeSelf("app", 0) } }
      shouldThrow<ConfigLoadException> { embeddedAgent { path("", "http://host/metrics") } }
      shouldThrow<ConfigLoadException> { embeddedAgent { source("/") { _, _, _ -> "" } } }
      shouldThrow<ConfigLoadException> { embeddedAgent { path("app", "sidecar:9100/metrics", "user", "pw") } }
      shouldThrow<ConfigLoadException> { embeddedAgent { agentMetrics(70000) }.options() }
    }

    // A path of only a slash is blank once the slash is dropped, and a blank URL can't be scraped: the agent dropped
    // either target at startup with a warning, as a config's placeholder, so the app's start, a required one's
    // included, and its onFailure handlers never heard of it (November 26 review, #22)
    "a path of only a slash, or a blank URL, throws ConfigLoadException" {
      for (path in ["/", " / "]) {
        withClue(path) {
          shouldThrow<ConfigLoadException> { embeddedAgent { path(path, "http://host/metrics") } }
            .message shouldBe "A path is required"
          shouldThrow<ConfigLoadException> { embeddedAgent { scrapeSelf(path, 8080) } }
            .message shouldBe "A path is required"
          shouldThrow<ConfigLoadException> { embeddedAgent { source(path) { _, _, _ -> "" } } }
            .message shouldBe "A path is required"
        }
      }
      for (url in ["", "  "]) {
        withClue("'$url'") {
          shouldThrow<ConfigLoadException> { embeddedAgent { path("app", url) } }
            .message shouldBe "A URL is required for path app"
          shouldThrow<ConfigLoadException> { embeddedAgent { path("app", url, "user", "pw") } }
            .message shouldBe "A URL is required for path app"
        }
      }
    }

    // The builder drops a leading slash and the agent another, so "//foo" served "foo", where a config's "//foo" fails
    // at startup (November 26 #11).
    "a path of more than one segment throws ConfigLoadException" {
      for (path in ["//foo", "app/metrics"]) {
        withClue(path) {
          shouldThrow<ConfigLoadException> { embeddedAgent { path(path, "http://host/metrics") } }
            .message shouldContain "one segment"
          shouldThrow<ConfigLoadException> { embeddedAgent { scrapeSelf(path, 8080) } }
          shouldThrow<ConfigLoadException> { embeddedAgent { source(path) { _, _, _ -> "" } } }
          shouldThrow<ConfigLoadException> { embeddedAgent { agentMetricsAt(path) } }
        }
      }
    }
  }

  companion object {
    // What FromEnvironmentMain prints before the settings, so its line stands out from any log line.
    internal const val SETTINGS_PREFIX = "settings: "
    private const val FORKED_JVM_TIMEOUT_SECS = 60L
    private const val DASHBOARD_PASSWORD = "dash-Passw0rd-9"
    private const val TOKEN = "0123456789abcdef0123456789abcdef"

    // Every character a URL's user info must escape, and some it need not
    private const val PASSWORD = "p@ss:w/rd%#+ ?&é"

    // Shaped like a private key, so a key that isn't masked shows it
    private const val PEM = "-----BEGIN PRIVATE KEY-----MIIEvQIBADANBg-----END PRIVATE KEY-----"
  }
}

// Run in a JVM of its own by "fromEnvironment reads the process's environment": prints the settings fromEnvironment()
// reads from that JVM's environment.
internal object FromEnvironmentMain {
  @JvmStatic
  fun main(args: Array<String>) {
    println("${EmbeddedAgentConfigTest.SETTINGS_PREFIX}${embeddedAgent { fromEnvironment() }.rendered()}")
  }
}

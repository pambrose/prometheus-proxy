@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import com.typesafe.config.ConfigFactory
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldHaveLength
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.prometheus.Agent
import io.prometheus.agent.EmbeddedAgentInfo
import io.prometheus.agent.embeddedAgent
import io.prometheus.metrics.config.EscapingScheme
import io.prometheus.metrics.core.metrics.Counter
import io.prometheus.metrics.core.metrics.Histogram
import io.prometheus.metrics.expositionformats.ExpositionFormats
import io.prometheus.metrics.expositionformats.PrometheusProtobufWriter
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.common.ConfigLoadException
import io.prometheus.common.Exposition
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.TestPorts
import io.prometheus.common.Utils.causeChain
import io.prometheus.common.captureLogs
import io.prometheus.common.startAndAwaitReady
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.withEmbeddedAgentScraped
import java.io.ByteArrayOutputStream
import kotlin.io.path.createTempFile
import kotlin.time.Duration.Companion.seconds
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.server.cio.CIO as ServerCIO

// The public embedded entry point, end to end. AgentTest pins the failure contract for a config that can't
// be loaded (it surfaces as ConfigLoadException instead of exiting the host JVM). This pins the success
// contract: an agent built from a config file, or from one built in memory, connects to a real proxy over Netty, the
// returned handle reports the configured name, and shutdown() tears the connection down so the proxy forgets the agent.
// The config-file case leaves the banner on (the default), because that is what an embedding host gets unless it opts
// out. It also pins the failure contract for a config that loads but holds a setting the agent can't use.
class EmbeddedAgentApiTest : StringSpec() {
  init {
    "startAsyncAgent should connect the agent from a config file and shutdown() should disconnect it" {
      PrometheusRegistry.defaultRegistry.clear()

      val proxy = startProxy(args = ["--agent_port", "$GRPC_PORT"], proxyPort = HTTP_PORT)
      val configFile =
        createTempFile("embedded-agent", ".conf").toFile().apply {
          writeText(
            """
            agent {
              name = "$AGENT_NAME"
              proxy {
                hostname = "$LOOPBACK_HOST"
                port = $GRPC_PORT
              }
              pathConfigs = []
              internal.reconnectPauseSecs = 1
            }
            """.trimIndent(),
          )
        }

      var info: EmbeddedAgentInfo? = null
      try {
        // exitOnMissingConfig = false is the embedded mode: startup failures throw rather than exit.
        info = Agent.startAsyncAgent(configFile.absolutePath, exitOnMissingConfig = false)
        info.agentName shouldBe AGENT_NAME
        info.launchId shouldHaveLength 15

        // The handle hides the Agent, so the proxy is the only witness that it actually connected.
        eventually(30.seconds) {
          proxy.agentContextManager.agentContextEntries
            .any { it.value.agentName == AGENT_NAME }
            .shouldBeTrue()
        }

        info.shutdown()

        eventually(30.seconds) {
          proxy.agentContextManager.agentContextSize shouldBe 0
        }
      } finally {
        runCatching { info?.shutdown() }
        runCatching { proxy.stopSync(10.seconds) }
        configFile.delete()
      }
    }

    // EmbeddedAgentConfig.start(), which starts the agent as startAsyncAgent(Config) does, both through
    // Agent.startEmbedded: a host that holds the agent's settings itself builds them in memory, so no config file holds
    // them on disk. The proxy serves the path the agent registered, from the target the settings name.
    "EmbeddedAgentConfig.start() should start the agent from in-memory settings, and the proxy should serve its path" {
      withEmbeddedAgentScraped(
        httpPort = HTTP_PORT,
        agentPort = GRPC_PORT,
        agentName = AGENT_NAME,
      ) { proxy, agent ->
        agent.agentName shouldBe AGENT_NAME
        agent.isConnected shouldBe true
        agent.proxyEndpoint shouldBe "localhost:$GRPC_PORT"
        agent.shutdown()
        agent.isConnected shouldBe false
        agent.proxyEndpoint shouldBe null
        eventually(30.seconds) {
          proxy.agentContextManager.agentContextSize shouldBe 0
        }
      }
    }

    // A host's health check reads isConnected: it goes false when the proxy goes away, while the agent retries.
    "isConnected goes false when the proxy goes away" {
      withEmbeddedAgentScraped(httpPort = HTTP_PORT, agentPort = GRPC_PORT) { proxy, agent ->
        agent.isConnected shouldBe true
        proxy.stopSync(10.seconds)
        eventually(30.seconds) {
          agent.isConnected shouldBe false
          agent.proxyEndpoint shouldBe null
        }
      }
    }

    "isConnected is false before the agent first connects" {
      // No proxy listens on the spec's agent port in this test, so the agent keeps retrying.
      val agent = embeddedAgent { proxy = "localhost:$GRPC_PORT" }.start(logBanner = false)
      try {
        agent.isConnected shouldBe false
        agent.proxyEndpoint shouldBe null
      } finally {
        agent.shutdown()
      }
    }

    // The builder percent-encodes a path's credentials into its URL, and the agent sends them as Basic Auth, so a
    // password with any character reaches the target intact: the scrape gets through only if it does.
    "an agent built with the builder sends a path's credentials, whatever their characters, as Basic Auth" {
      withEmbeddedAgentScraped(
        httpPort = HTTP_PORT,
        agentPort = GRPC_PORT,
        targetCredentials = "agent" to "p@ss:w/rd%#+ ?&é",
      )
    }

    // A host hands the agent its metrics in code, with no URL and no port of its own: the proxy serves what the source
    // writes, in the content type it names, beside a path the agent scrapes over HTTP.
    "an agent built with a source serves the host's metrics in-process, through the proxy" {
      withEmbeddedAgentScraped(
        httpPort = HTTP_PORT,
        agentPort = GRPC_PORT,
        configure = {
          source("in_process_metrics") { _, _, out ->
            out.write("in_process_metric 42.0\n".toByteArray())
            "text/plain; version=0.0.4; charset=utf-8"
          }
        },
      ) { _, _ ->
        HttpClient(ClientCIO).use { client ->
          val response = client.get("http://$LOOPBACK_HOST:$HTTP_PORT/in_process_metrics")
          response.status shouldBe HttpStatusCode.OK
          response.bodyAsText() shouldContain "in_process_metric 42.0"
          response.headers[HttpHeaders.ContentType].orEmpty() shouldContain "version=0.0.4"
        }
      }
    }

    // Prometheus reads native histograms only in protobuf, which it asks for first when a job scrapes them. The body
    // has to reach it as the registry's writer wrote it, through both hops, whose text path lost every byte that isn't
    // UTF-8; a scrape that doesn't ask for protobuf still gets text.
    "a source's native histogram reaches a scrape that asks for protobuf, byte for byte" {
      val registry = PrometheusRegistry()
      Histogram.builder().name("order_seconds").help("Order times").register(registry).apply {
        [0.003, 0.2, 0.3, 45.0].forEach { observe(it) }
      }
      val written = ByteArrayOutputStream()
      ExpositionFormats.init().prometheusProtobufWriter.write(written, registry.scrape(), EscapingScheme.DEFAULT)

      withEmbeddedAgentScraped(
        httpPort = HTTP_PORT,
        agentPort = GRPC_PORT,
        configure = { source(path = "order_metrics", registry = registry) },
      ) { _, _ ->
        HttpClient(ClientCIO).use { client ->
          val url = "http://$LOOPBACK_HOST:$HTTP_PORT/order_metrics"
          val accept = "${PrometheusProtobufWriter.CONTENT_TYPE};q=0.6,text/plain;version=0.0.4;q=0.5"
          val native = client.get(url) { header(HttpHeaders.Accept, accept) }
          val text = client.get(url) { header(HttpHeaders.Accept, "text/plain;version=0.0.4") }

          native.status shouldBe HttpStatusCode.OK
          native.headers[HttpHeaders.ContentType].orEmpty() shouldContain Exposition.PROTOBUF_MEDIA_TYPE
          native.bodyAsBytes().toList() shouldBe written.toByteArray().toList()
          text.headers[HttpHeaders.ContentType].orEmpty() shouldContain "text/plain"
          text.bodyAsText() shouldContain "order_seconds_bucket"
        }
      }
    }

    // A plain program whose metrics are in the default registry, beside the agent's own: the proxy serves each once,
    // the app's at their path and the agent's at agentMetricsAt's, with the agent's connection among them, and no JVM
    // metrics. EmbeddedAgentConfigTest shows the metrics port stays off.
    "an agent serves the default registry and its own metrics in-process, each series at one path" {
      withEmbeddedAgentScraped(
        httpPort = HTTP_PORT,
        agentPort = GRPC_PORT,
        configure = {
          // After the helper clears the default registry
          Counter.builder().name("worker_jobs").help("Jobs the worker ran").register().inc()
          source(path = "worker_metrics", registry = PrometheusRegistry.defaultRegistry)
          agentMetricsAt(path = "worker_agent_metrics")
        },
      ) { _, agent ->
        HttpClient(ClientCIO).use { client ->
          suspend fun scraped(path: String) = client.get("http://$LOOPBACK_HOST:$HTTP_PORT/$path").bodyAsText()

          scraped("worker_metrics").apply {
            this shouldContain "worker_jobs_total 1.0"
            this shouldNotContain "agent_"
          }
          eventually(10.seconds) {
            scraped("worker_agent_metrics").apply {
              this shouldContain """agent_connected{launch_id="${agent.launchId}"} 1.0"""
              this shouldContain "agent_scrape_request_count_total"
              this shouldNotContain "worker_jobs"
              this shouldNotContain "jvm_"
            }
          }
        }
      }
    }

    // The in-memory overload is always embedded: a setting the agent can't use throws, and never exits the JVM.
    "startAsyncAgent should throw ConfigLoadException for an in-memory config with a setting it can't use" {
      val config = ConfigFactory.parseString("agent.scrapeTimeoutSecs = 0")
      val exception =
        runCatching { Agent.startAsyncAgent(config, logBanner = false) }
          .onSuccess { it.shutdown() }
          .exceptionOrNull()
      exception.shouldBeInstanceOf<ConfigLoadException>().message.orEmpty() shouldContain "scrapeTimeoutSecs"
    }

    // November #8: the failure contract covers a config the agent loads but can't use, not only one it can't load. Each
    // of these escaped as an IllegalArgumentException or a Typesafe ConfigException, and the Typesafe messages began
    // with the config URL, credentials and all. The first four are the review's inputs. The trust store and the four
    // after it fail as the Agent is built, rather than as its options are resolved.
    [
      InvalidConfig("an out-of-range value", "scrapeTimeoutSecs = 0", "scrapeTimeoutSecs"),
      InvalidConfig("a wrong-typed value", "scrapeTimeoutSecs = \"abc\"", "scrapeTimeoutSecs"),
      InvalidConfig("an unresolved substitution", $$"name = ${missing.value}", "missing.value"),
      InvalidConfig("a trust store that can't be loaded", "http.trustStorePath = \"$MISSING_FILE\"", "trustStorePath"),
      InvalidConfig(
        "a TLS trust file that doesn't exist",
        "tls.trustCertCollectionFilePath = \"$MISSING_FILE\"",
        MISSING_FILE,
      ),
      InvalidConfig(
        "a duplicate pathConfigs entry",
        """pathConfigs = [{ name = a, path = m, url = "$TARGET_URL" }, { name = b, path = m, url = "$TARGET_URL" }]""",
        "pathConfigs",
      ),
      // November #16: the proxy refuses such a path, so the agent refuses it at startup.
      InvalidConfig(
        "a pathConfigs path no scrape can carry",
        """pathConfigs = [{ name = a, path = "app metrics", url = "$TARGET_URL" }]""",
        "pathConfigs",
      ),
      InvalidConfig(
        "a filter regex that doesn't compile",
        """filters = [{ path = m, metricNameAllow = ["("], metricNameDeny = [] }]""",
        "regex",
      ),
    ].forEach { (description, setting, named) ->
      "startAsyncAgent should throw ConfigLoadException for $description, without the config URL's credentials" {
        val failure = startFromCredentialedUrl("agent {\n  $setting\n}")

        val exception = failure.exception.shouldBeInstanceOf<ConfigLoadException>()
        exception.message.orEmpty() shouldContain named
        // An embedded host that logs the exception prints its whole cause chain.
        exception.causeChain().forEach { it.message.orEmpty() shouldNotContain SECRET }
        exception.stackTraceToString() shouldNotContain SECRET
        // The reason is logged too, so the log check below can't pass for want of lines.
        failure.logs.any { it.startsWith("Invalid configuration: ") && named in it }.shouldBeTrue()
        failure.logs.forEach { it shouldNotContain SECRET }
      }
    }
  }

  // A setting the agent rejects, and a word the exception's message should contain to name it.
  private data class InvalidConfig(
    val description: String,
    val setting: String,
    val named: String,
  )

  private class StartFailure(
    val exception: Throwable?,
    val logs: List<String>,
  )

  // Serves [config] at a URL that carries credentials, starts an embedded agent from it, and returns what startup threw
  // and every io.prometheus log line it wrote. An agent that starts anyway is shut down, and the test then fails on the
  // missing exception.
  private suspend fun startFromCredentialedUrl(config: String): StartFailure {
    val server =
      embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing { get("/agent.conf") { call.respondText(config) } }
      }
    try {
      val port = server.startAndAwaitReady()
      var exception: Throwable? = null
      val events =
        captureLogs("io.prometheus") {
          runCatching { Agent.startAsyncAgent(configUrl(port), exitOnMissingConfig = false, logBanner = false) }
            .onSuccess { it.shutdown() }
            .onFailure { exception = it }
        }
      val logs =
        events.flatMap { event ->
          [event.formattedMessage] +
            generateSequence(event.throwableProxy) { it.cause }.map { it.message.orEmpty() }
        }
      return StartFailure(exception, logs)
    } finally {
      server.stop(0, 0)
    }
  }

  companion object {
    private const val SECRET = "secret"
    private const val MISSING_FILE = "/no/such/dir/missing.pem"
    private const val TARGET_URL = "http://$LOOPBACK_HOST:1/metrics"

    private fun configUrl(port: Int) = "http://user:$SECRET@$LOOPBACK_HOST:$port/agent.conf"

    private const val AGENT_NAME = "embedded-api-agent"

    // Dedicated ports, following the one-off convention the other standalone harness specs use.
    private const val HTTP_PORT = TestPorts.EMBEDDED_API_HTTP_PORT
    private const val GRPC_PORT = TestPorts.EMBEDDED_API_GRPC_PORT
  }
}

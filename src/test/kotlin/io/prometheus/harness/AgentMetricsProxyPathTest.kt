@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import com.pambrose.common.metrics.SystemMetrics
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.prometheus.Agent
import io.prometheus.Proxy
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.agent.discovery.DiscoveryTestSupport.discoveryPathsHocon
import io.prometheus.common.TestPorts
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.TestUtils.stopAll
import io.prometheus.harness.support.TestUtils.withTeardown
import io.prometheus.metrics.model.registry.PrometheusRegistry
import kotlin.io.path.createTempFile
import kotlin.time.Duration.Companion.seconds
import io.ktor.client.engine.cio.CIO as ClientCIO

// A standalone agent's own metrics, served through the proxy at agent.metrics.proxyPath, read in-process, with its
// metrics port off: its agent_* series, and the JVM metric groups its agent.metrics settings turn on, which only its
// port served before. The port's service registers those groups only while the port is on, so the agent registers them
// itself. RegistryMetricsSourceTest covers what the path serves; this covers the whole way, from a config file.
// EmbeddedAgentConfigTest shows that an embedded agent, whose JVM metrics are its host's, registers none of the groups.
class AgentMetricsProxyPathTest : StringSpec() {
  init {
    "a standalone agent serves its own and its JVM's metrics at its proxy path, with no metrics port" {
      PrometheusRegistry.defaultRegistry.clear()
      SystemMetrics.forget(PrometheusRegistry.defaultRegistry)
      val configFile =
        createTempFile("metrics-proxy-path", ".conf").toFile().apply {
          writeText(
            """
            agent {
              name = "standalone-metrics"
              pathConfigs = []
              metrics {
                proxyPath = "/$PROXY_PATH"
                standardExportsEnabled = true
                threadExportsEnabled = true
              }
              internal.reconnectPauseSecs = 1
            }
            """.trimIndent(),
          )
          deleteOnExit()
        }

      var proxy: Proxy? = null
      var agent: Agent? = null
      withTeardown({
        stopAll(*listOfNotNull(agent, proxy).toTypedArray())
        // The JVM metric groups stay registered once the agent stops, as they do for the metrics port's
        PrometheusRegistry.defaultRegistry.clear()
        SystemMetrics.forget(PrometheusRegistry.defaultRegistry)
      }) {
        // Inside the block, so a proxy that started is stopped when the agent fails to
        proxy = startProxy(args = ["--agent_port", "$GRPC_PORT"], proxyPort = HTTP_PORT)
        agent =
          startAgent(
            configArgs = ["--config", configFile.absolutePath],
            args = ["--proxy", "$LOOPBACK_HOST:$GRPC_PORT"],
          )
        agent.isMetricsEnabled.shouldBeFalse()
        agent.collectsMetrics.shouldBeTrue()
        agent.toString() shouldContain "metricsProxyPath=$PROXY_PATH"

        HttpClient(ClientCIO).use { client ->
          eventually(20.seconds) {
            val response = client.get("http://$LOOPBACK_HOST:$HTTP_PORT/$PROXY_PATH")
            response.status shouldBe HttpStatusCode.OK
            response.bodyAsText().apply {
              this shouldContain """agent_connected{launch_id="${agent.launchId}"} 1.0"""
              // standardExportsEnabled and threadExportsEnabled
              this shouldContain "process_cpu_seconds_total"
              this shouldContain "jvm_threads_current"
            }
          }
        }
      }
    }

    // The gauges and counters of an agent's unserved paths, its discovery, its dashboard relay, and its in-process
    // sources, as Prometheus reads them through the proxy: each reason's waiting paths and the takeovers at zero, the
    // discovery file's one unusable entry, and the relay's failures at zero, its proxy having agent screens off, so
    // there's no relay to report up or down, and no in-process source to report stuck.
    "a standalone agent's proxy path serves its waiting paths, skipped discovery entries, and relay failures" {
      PrometheusRegistry.defaultRegistry.clear()
      val discoveryFile =
        createTempFile("skipped-discovery", ".conf").toFile().apply {
          writeText(discoveryPathsHocon("no_url_metrics", ""))
          deleteOnExit()
        }
      val configFile =
        createTempFile("unserved-metrics", ".conf").toFile().apply {
          writeText(
            """
            agent {
              name = "unserved-metrics"
              pathConfigs = []
              metrics.proxyPath = "/$PROXY_PATH"
              discovery {
                enabled = true
                file.path = "${discoveryFile.absolutePath}"
                reconcileIntervalSecs = 1
              }
              internal.reconnectPauseSecs = 1
            }
            """.trimIndent(),
          )
          deleteOnExit()
        }

      var proxy: Proxy? = null
      var agent: Agent? = null
      withTeardown({
        stopAll(*listOfNotNull(agent, proxy).toTypedArray())
        PrometheusRegistry.defaultRegistry.clear()
      }) {
        proxy = startProxy(args = ["--agent_port", "$GRPC_PORT"], proxyPort = HTTP_PORT)
        agent =
          startAgent(
            configArgs = ["--config", configFile.absolutePath],
            args = ["--proxy", "$LOOPBACK_HOST:$GRPC_PORT"],
          )
        val launch = """launch_id="${agent.launchId}""""

        HttpClient(ClientCIO).use { client ->
          eventually(20.seconds) {
            val response = client.get("http://$LOOPBACK_HOST:$HTTP_PORT/$PROXY_PATH")
            response.status shouldBe HttpStatusCode.OK
            response.bodyAsText().apply {
              this shouldContain """agent_paths_waiting{$launch,reason="taken_over"} 0.0"""
              this shouldContain """agent_paths_waiting{$launch,reason="retrying"} 0.0"""
              this shouldContain "agent_path_takeovers_total{$launch} 0.0"
              this shouldContain "agent_discovery_skipped_entries{$launch} 1.0"
              this shouldContain "agent_dashboard_relay_failures_total{$launch} 0.0"
              this shouldNotContain "agent_dashboard_relay_up{"
              this shouldNotContain "agent_stuck_sources{"
            }
          }
        }
      }
    }
  }

  companion object {
    private const val HTTP_PORT = TestPorts.METRICS_PROXY_PATH_HTTP_PORT
    private const val GRPC_PORT = TestPorts.METRICS_PROXY_PATH_GRPC_PORT
    private const val PROXY_PATH = "standalone_agent_metrics"
  }
}

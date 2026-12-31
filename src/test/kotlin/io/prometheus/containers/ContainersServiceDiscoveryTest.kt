@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.containers

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.http.encodeURLParameter
import io.prometheus.common.TestPorts.PROMETHEUS_PORT
import io.prometheus.common.TestPorts.PROXY_AGENT_PORT
import io.prometheus.containers.support.ContainerTestSupport.agentContainer
import io.prometheus.containers.support.ContainerTestSupport.containerTestsEnabled
import io.prometheus.containers.support.ContainerTestSupport.httpClient
import io.prometheus.containers.support.ContainerTestSupport.metricsStub
import io.prometheus.containers.support.ContainerTestSupport.prometheusContainer
import io.prometheus.containers.support.ContainerTestSupport.proxyContainer
import io.prometheus.containers.support.baseUrl
import io.prometheus.containers.support.bodyOf
import io.prometheus.containers.support.closeQuietly
import io.prometheus.containers.support.startOrTearDown
import io.prometheus.containers.support.stopQuietly
import io.prometheus.misc.WebsitePages
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import kotlin.time.Duration.Companion.seconds

// Service discovery as documented gave Prometheus no targets: the proxy advertised sdTargetPrefix, a URL, as each
// target, and Prometheus refuses a target address that contains "/". The unit tests passed with a bare host:port, and
// no other spec runs service discovery against a real Prometheus. Here Prometheus finds the agent's paths only through
// http_sd_configs, with the prefix given as the URL the docs used and the job as the docs give it, and has to scrape
// them. The paths have no labels, so only the job's relabeling keeps their series apart.
class ContainersServiceDiscoveryTest : StringSpec() {
  init {
    if (!containerTestsEnabled()) {
      "Prometheus scrapes the paths it found through http_sd_configs (set RUN_CONTAINER_TESTS=true to enable)"
        .config(enabled = false) { }
    } else {
      val network = Network.newNetwork()
      val metricsStub = metricsStub(network)
      val proxy =
        proxyContainer(
          network,
          env = mapOf("SD_ENABLED" to "true", "SD_TARGET_PREFIX" to "http://proxy-host:8080/"),
        )
      val agent =
        agentContainer(
          network,
          configText = AGENT_CONFIG,
          waitTimes = 2,
        )
      val prometheus = prometheusContainer(network, ymlText = prometheusConfig())
      val httpClient = httpClient()

      // Run by afterSpec, and by beforeSpec when a container doesn't start, as Kotest then skips afterSpec
      fun teardown() {
        httpClient.close()
        stopQuietly(prometheus, agent, proxy, metricsStub)
        closeQuietly(network)
      }

      beforeSpec {
        startOrTearDown(metricsStub, proxy, agent, prometheus, teardown = ::teardown)
      }

      afterSpec {
        teardown()
      }

      "Prometheus reports each path it discovered through the proxy as up, in a series of its own" {
        eventually(60.seconds) {
          httpClient.valuesByPath(prometheus, """up{job="$JOB"}""") shouldBe PATHS.associateWith { "1" }
        }
      }

      "Prometheus scrapes metric_under_test from each discovered path" {
        eventually(60.seconds) {
          httpClient.valuesByPath(prometheus, """metric_under_test{job="$JOB"}""") shouldBe
            PATHS.associateWith { "42" }
        }
      }
    }
  }

  // The value of each series [query] gives, by its metrics_path label, null for a series without one.
  private suspend fun HttpClient.valuesByPath(
    prometheus: GenericContainer<*>,
    query: String,
  ): Map<String?, String> {
    val body = bodyOf(prometheus.baseUrl(PROMETHEUS_PORT) + "/api/v1/query?query=" + query.encodeURLParameter())
    return Json.parseToJsonElement(body).jsonObject.getValue("data").jsonObject.getValue("result").jsonArray
      .map { it.jsonObject }
      .associate { series ->
        val path = series.getValue("metric").jsonObject["metrics_path"]?.jsonPrimitive?.content
        path to series.getValue("value").jsonArray[1].jsonPrimitive.content
      }
  }

  companion object {
    // The job of the docs' config
    private const val JOB = "prometheus-proxy-sd"
    private val PATHS: List<String?> = ["/first_metrics", "/second_metrics"]

    private val AGENT_CONFIG =
      """
      agent {
        name = sd-agent
        proxy { hostname = proxy-host, port = $PROXY_AGENT_PORT }
        pathConfigs = [
          { name = first, path = first_metrics, url = "http://metrics-stub/metrics" }
          { name = second, path = second_metrics, url = "http://metrics-stub/metrics" }
        ]
        internal.reconnectPauseSecs = 1
      }
      """.trimIndent()

    // The Service Discovery page's Prometheus config, at this proxy and with a short wait, and with a format for the
    // stub, which gives its metrics no Content-Type Prometheus knows.
    private fun prometheusConfig(): String {
      val config =
        checkNotNull(WebsitePages.snippet("ServiceDiscoveryExamples.txt:sd-prometheus-config"))
          .replace("proxy-host.example.com", "proxy-host")
          .replace("refresh_interval: 30s", "refresh_interval: 2s")
          .replace("    http_sd_configs:", "    fallback_scrape_protocol: PrometheusText0.0.4\n    http_sd_configs:")
      return "global:\n  scrape_interval: 2s\n\n$config\n"
    }
  }
}

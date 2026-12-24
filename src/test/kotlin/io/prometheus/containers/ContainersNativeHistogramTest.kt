@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.containers

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.http.encodeURLParameter
import io.prometheus.common.TestPorts.PROMETHEUS_PORT
import io.prometheus.common.TestPorts.PROXY_AGENT_PORT
import io.prometheus.containers.support.ContainerTestSupport.LEGACY_AGENT_IMAGE
import io.prometheus.containers.support.ContainerTestSupport.agentContainer
import io.prometheus.containers.support.ContainerTestSupport.containerTestsEnabled
import io.prometheus.containers.support.ContainerTestSupport.httpClient
import io.prometheus.containers.support.ContainerTestSupport.prometheusContainer
import io.prometheus.containers.support.ContainerTestSupport.proxyContainer
import io.prometheus.containers.support.baseUrl
import io.prometheus.containers.support.bodyOf
import io.prometheus.containers.support.closeQuietly
import io.prometheus.containers.support.startOrTearDown
import io.prometheus.containers.support.stopQuietly
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import java.util.concurrent.CompletableFuture
import kotlin.time.Duration.Companion.seconds

/**
 * A real Prometheus, told to scrape native histograms, scrapes itself through the proxy: its
 * `prometheus_http_request_duration_seconds` is native and classic at once. Prometheus's own parser and storage are the
 * check, as no other test has them: that it takes the protobuf body the agent and proxy carried, which form of the
 * histogram it keeps, and that a filtered path, and release 4.6.0's agent, which knows nothing of protobuf, still give
 * it the classic one.
 */
class ContainersNativeHistogramTest : StringSpec() {
  init {
    if (!containerTestsEnabled()) {
      "Native histograms through the proxy (set RUN_CONTAINER_TESTS=true to enable)"
        .config(enabled = false) { }
    } else {
      val network = Network.newNetwork()
      val proxy = proxyContainer(network)
      val agent =
        agentContainer(
          network,
          configText = agentConfig("native_metrics", "filtered_metrics", filtered = "filtered_metrics"),
          waitTimes = 2,
        )
      val legacyAgent =
        agentContainer(
          network,
          image = CompletableFuture.completedFuture(LEGACY_AGENT_IMAGE),
          alias = "legacy-agent",
          configText = agentConfig("legacy_metrics"),
        )
      val prometheus = prometheusContainer(network, "containers/prometheus-native-histograms.yml")
      val httpClient = httpClient()

      // Run by afterSpec, and by beforeSpec when a container doesn't start, as Kotest then skips afterSpec
      fun teardown() {
        httpClient.close()
        stopQuietly(prometheus, legacyAgent, agent, proxy)
        closeQuietly(network)
      }

      beforeSpec {
        startOrTearDown(proxy, agent, legacyAgent, prometheus, teardown = ::teardown)
      }

      afterSpec {
        teardown()
      }

      "a job that scrapes native histograms gets them, and no classic buckets" {
        eventually(30.seconds) { httpClient.formsKept(prometheus, "native") shouldBe Forms(native = true) }
      }

      "a job that also always scrapes classic histograms gets both" {
        eventually(30.seconds) {
          httpClient.formsKept(prometheus, "native-and-classic") shouldBe Forms(native = true, classic = true)
        }
      }

      "a filtered path gives the classic histogram, and none of the families its filter drops" {
        eventually(30.seconds) { httpClient.formsKept(prometheus, "filtered") shouldBe Forms(classic = true) }
        httpClient.hasSeries(prometheus, """prometheus_build_info{job="filtered"}""") shouldBe false
        httpClient.hasSeries(prometheus, """prometheus_build_info{job="native"}""") shouldBe true
      }

      "a 4.6.0 agent behind the proxy still gives the classic histogram" {
        eventually(30.seconds) { httpClient.formsKept(prometheus, "legacy-agent") shouldBe Forms(classic = true) }
      }
    }
  }

  // Which forms of the histogram Prometheus stored for a job.
  private data class Forms(
    val native: Boolean = false,
    val classic: Boolean = false,
  )

  // The native form is a series of the histogram's own name, which no classic one has.
  private suspend fun HttpClient.formsKept(
    prometheus: GenericContainer<*>,
    job: String,
  ) = Forms(
    native = hasSeries(prometheus, """histogram_count($HISTOGRAM{job="$job"}) > 0"""),
    classic = hasSeries(prometheus, """${HISTOGRAM}_bucket{job="$job"}"""),
  )

  private suspend fun HttpClient.hasSeries(
    prometheus: GenericContainer<*>,
    query: String,
  ): Boolean {
    val body = bodyOf(prometheus.baseUrl(PROMETHEUS_PORT) + "/api/v1/query?query=" + query.encodeURLParameter())
    check(""""status":"success"""" in body) { "Query $query failed: $body" }
    return """"result":[]""" !in body
  }

  companion object {
    private const val HISTOGRAM = "prometheus_http_request_duration_seconds"

    // An agent whose [paths] all scrape Prometheus's own metrics, keeping only the histogram at [filtered]. The page is
    // over 1 KB gzipped, so each result goes in chunks, as a large one does at the default 32.
    private fun agentConfig(
      vararg paths: String,
      filtered: String? = null,
    ): String {
      val target = "http://prometheus:$PROMETHEUS_PORT/metrics"
      val pathConfigs = paths.joinToString { """{ name = $it, path = $it, url = "$target" }""" }
      val filters =
        filtered?.let { """{ path = $it, metricNameAllow = ["$HISTOGRAM"], metricNameDeny = [] }""" }.orEmpty()
      return """
        agent {
          name = native-histogram-agent
          proxy { hostname = proxy-host, port = $PROXY_AGENT_PORT }
          pathConfigs = [$pathConfigs]
          filters = [$filters]
          chunkContentSizeKbs = 1
          internal.reconnectPauseSecs = 1
        }
        """.trimIndent()
    }
  }
}

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.containers

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.prometheus.common.TestPorts.PROMETHEUS_PORT
import io.prometheus.common.TestPorts.PROXY_HTTP_PORT
import io.prometheus.containers.support.ContainerTestSupport.METRICS_STUB_ALIAS
import io.prometheus.containers.support.ContainerTestSupport.NGINX_METRICS_DEST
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
import org.testcontainers.containers.Network
import kotlin.time.Duration.Companion.seconds

class ContainersSmokeTest : StringSpec() {
  init {
    if (!containerTestsEnabled()) {
      "Prometheus scrapes metric_under_test through the proxy and agent (set RUN_CONTAINER_TESTS=true to enable)"
        .config(enabled = false) { }
    } else {
      val network = Network.newNetwork()
      // Also answering to a host name with an underscore, as a Compose service's can have, which the JDK's HTTP client
      // refuses (java.net.URI parses no host from it) and the agent's CIO client scrapes.
      val metricsStub =
        metricsStub(
          network,
          files =
            mapOf(
              "containers/metrics.txt" to NGINX_METRICS_DEST,
              "containers/openmetrics.txt" to "/usr/share/nginx/html/openmetrics",
              "containers/nginx/nginx-openmetrics.conf" to "/etc/nginx/conf.d/default.conf",
            ),
        ).apply { withNetworkAliases(UNDERSCORE_ALIAS) }
      val proxy = proxyContainer(network)
      val agent =
        agentContainer(
          network,
          configText = AGENT_CONFIG,
          // Every path: the stub's by its plain alias and by its underscore alias, and its OpenMetrics file.
          waitLogRegex = ".*Registered http://metrics[-_]stub/(open)?metrics as /[a-z]+_metrics.*",
          waitTimes = 3,
        )
      val prometheus = prometheusContainer(network)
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

      "Prometheus scrapes metric_under_test through the proxy and agent" {
        val queryUrl = prometheus.baseUrl(PROMETHEUS_PORT) + "/api/v1/query?query=metric_under_test"
        eventually(30.seconds) {
          val body = httpClient.bodyOf(queryUrl)
          body shouldContain "\"metric_under_test\""
          body shouldContain "\"42\""
        }
      }

      "the agent scrapes a target whose host name has an underscore" {
        eventually(30.seconds) {
          val body = httpClient.bodyOf(proxy.baseUrl(PROXY_HTTP_PORT) + "/underscore_metrics")
          body shouldContain "metric_under_test 42"
        }
      }

      "Prometheus reports the proxy scrape target as up" {
        val queryUrl = prometheus.baseUrl(PROMETHEUS_PORT) + "/api/v1/query?query=up%7Bjob%3D%22proxy%22%7D"
        eventually(30.seconds) {
          val body = httpClient.bodyOf(queryUrl)
          // up{job="proxy"} resolves to a value of "1" once the scrape loop succeeds.
          body shouldContain "\"up\""
          body shouldContain "\"1\""
        }
      }

      // Every other job falls back to the text format 0.0.4, as the stub serves its files as application/octet-stream,
      // so no spec had Prometheus 3 negotiate OpenMetrics through the agent and the proxy. This one has no fallback:
      // a Content-Type lost or mangled on the way fails its scrapes (December 16 tests review, #71).
      "Prometheus scrapes an OpenMetrics target through the proxy and agent with no fallback protocol" {
        val openMetrics = proxy.baseUrl(PROXY_HTTP_PORT) + "/openmetrics_metrics"
        eventually(30.seconds) {
          val response = httpClient.get(openMetrics) { header(HttpHeaders.Accept, OPENMETRICS_ACCEPT) }
          response.headers[HttpHeaders.ContentType] shouldBe
            "application/openmetrics-text; version=1.0.0; charset=utf-8"
          response.bodyAsText() shouldEndWith "# EOF\n"
        }
        val upUrl = prometheus.baseUrl(PROMETHEUS_PORT) + "/api/v1/query?query=up%7Bjob%3D%22openmetrics%22%7D"
        val infoUrl =
          prometheus.baseUrl(PROMETHEUS_PORT) + "/api/v1/query?query=build_info%7Bjob%3D%22openmetrics%22%7D"
        eventually(30.seconds) {
          // up's sample, its time and then its value, 1 once a scrape has succeeded.
          httpClient.bodyOf(upUrl) shouldContain ""","1"]"""
          httpClient.bodyOf(infoUrl) shouldContain """"version":"1.2.3""""
        }
      }

      "Prometheus targets API marks the proxy endpoint healthy" {
        val targetsUrl = prometheus.baseUrl(PROMETHEUS_PORT) + "/api/v1/targets"
        eventually(30.seconds) {
          val body = httpClient.bodyOf(targetsUrl)
          body shouldContain """"job":"proxy""""
          body shouldContain """"health":"up""""
        }
      }
    }
  }
}

private const val UNDERSCORE_ALIAS = "metrics_stub"

// containers/agent.conf, which the other container specs run, with a second path whose target is the stub by its
// underscore alias, appended to its list (HOCON's +=, which the agent resolves), so a change to the shared config
// reaches this spec too.
private val AGENT_CONFIG =
  checkNotNull(ContainersSmokeTest::class.java.classLoader.getResource("containers/agent.conf")).readText() +
    """

    agent.pathConfigs += {
      name: "Underscore host", path: underscore_metrics, url: "http://$UNDERSCORE_ALIAS/metrics"
    }
    agent.pathConfigs += {
      name: "OpenMetrics", path: openmetrics_metrics, url: "http://$METRICS_STUB_ALIAS/openmetrics"
    }
    """.trimIndent()

// What Prometheus 3 asks a target for, OpenMetrics first, as its scrape does with no fallback_scrape_protocol.
private const val OPENMETRICS_ACCEPT =
  "application/openmetrics-text;version=1.0.0;escaping=allow-utf-8;q=0.6," +
    "application/openmetrics-text;version=0.0.1;q=0.5,text/plain;version=1.0.0;escaping=allow-utf-8;q=0.4," +
    "text/plain;version=0.0.4;q=0.3,*/*;q=0.2"

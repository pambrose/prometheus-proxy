@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.containers

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.prometheus.common.TestPorts.AGENT_ADMIN_PORT
import io.prometheus.common.TestPorts.AGENT_METRICS_PORT
import io.prometheus.containers.support.ContainerTestSupport.NGINX_METRICS_DEST
import io.prometheus.common.TestPorts.PROXY_ADMIN_PORT
import io.prometheus.common.TestPorts.PROXY_HTTP_PORT
import io.prometheus.common.TestPorts.PROXY_METRICS_PORT
import io.prometheus.containers.support.ContainerTestSupport.agentContainer
import io.prometheus.containers.support.ContainerTestSupport.containerTestsEnabled
import io.prometheus.containers.support.ContainerTestSupport.httpClient
import io.prometheus.containers.support.ContainerTestSupport.metricsStub
import io.prometheus.containers.support.ContainerTestSupport.proxyContainer
import io.prometheus.containers.support.baseUrl
import io.prometheus.containers.support.bodyOf
import io.prometheus.containers.support.closeQuietly
import io.prometheus.containers.support.sampleValue
import io.prometheus.containers.support.startOrTearDown
import io.prometheus.containers.support.stopQuietly
import io.prometheus.containers.support.statusOf
import org.testcontainers.containers.Network
import kotlin.time.Duration.Companion.seconds

/**
 * Exercises the proxy's and agent's HTTP surfaces directly (no Prometheus): registered-path scrapes,
 * 404 / 503 / upstream-status passthrough, the Prometheus self-metrics endpoints, the admin servlets
 * (ping / version / healthcheck / threaddump), and the service-discovery document. Runs against a single
 * shared stack with admin, metrics, and service-discovery all enabled via env vars.
 */
class ContainersProxyHttpTest : StringSpec() {
  init {
    if (!containerTestsEnabled()) {
      "Proxy and agent expose their HTTP surfaces (set RUN_CONTAINER_TESTS=true to enable)"
        .config(enabled = false) { }
    } else {
      val network = Network.newNetwork()
      val metricsStub =
        metricsStub(
          network,
          files =
            mapOf(
              "containers/metrics.txt" to NGINX_METRICS_DEST,
              "containers/metrics2.txt" to "/usr/share/nginx/html/metrics2",
            ),
        )
      val proxy =
        proxyContainer(
          network,
          env = mapOf("ADMIN_ENABLED" to "true", "METRICS_ENABLED" to "true", "SD_ENABLED" to "true"),
          exposedPorts = [PROXY_HTTP_PORT, PROXY_METRICS_PORT, PROXY_ADMIN_PORT],
        )
      val agent =
        agentContainer(
          network,
          configResource = "containers/agent-http.conf",
          env = mapOf("ADMIN_ENABLED" to "true", "METRICS_ENABLED" to "true"),
          exposedPorts = [AGENT_METRICS_PORT, AGENT_ADMIN_PORT],
        )
      val httpClient = httpClient()

      fun proxyHttp(path: String) = proxy.baseUrl(PROXY_HTTP_PORT) + path

      fun proxyAdmin(path: String) = proxy.baseUrl(PROXY_ADMIN_PORT) + path

      fun proxyMetrics(path: String) = proxy.baseUrl(PROXY_METRICS_PORT) + path

      fun agentAdmin(path: String) = agent.baseUrl(AGENT_ADMIN_PORT) + path

      fun agentMetrics(path: String) = agent.baseUrl(AGENT_METRICS_PORT) + path

      // Run by afterSpec, and by beforeSpec when a container doesn't start, as Kotest then skips afterSpec
      fun teardown() {
        httpClient.close()
        stopQuietly(agent, proxy, metricsStub)
        closeQuietly(network)
      }

      beforeSpec {
        startOrTearDown(metricsStub, proxy, agent, teardown = ::teardown)
      }

      afterSpec {
        teardown()
      }

      "proxy serves a registered path and preserves the exposition format" {
        eventually(30.seconds) {
          val body = httpClient.bodyOf(proxyHttp("/test_metrics"))
          body shouldContain "metric_under_test 42"
          body shouldContain "# HELP metric_under_test"
          body shouldContain "# TYPE metric_under_test gauge"
        }
      }

      "proxy serves a second registered path" {
        eventually(30.seconds) {
          httpClient.bodyOf(proxyHttp("/test_metrics2")) shouldContain "metric_two 7"
        }
      }

      "proxy returns 404 for an unregistered path" {
        httpClient.statusOf(proxyHttp("/no_such_path")) shouldBe 404
      }

      "proxy returns 404 for the root path" {
        httpClient.statusOf(proxyHttp("/")) shouldBe 404
      }

      "proxy returns 404 for favicon.ico" {
        httpClient.statusOf(proxyHttp("/favicon.ico")) shouldBe 404
      }

      // The proxy answers 404 for a path it doesn't know too, and the agent's container waits only for its first path's
      // registration, so the 404 counts only once the proxy lists missing_target, and only as the target's answer:
      // path_not_found, where a path the proxy doesn't know is invalid_path (December 16 tests review, #54).
      "proxy passes through an upstream 404" {
        eventually(30.seconds) {
          httpClient.bodyOf(proxyHttp("/discovery")) shouldContain "\"/missing_target\""
        }
        val notFound = """proxy_scrape_requests_total{type="path_not_found"}"""
        val invalidPath = """proxy_scrape_requests_total{type="invalid_path"}"""
        val before = httpClient.bodyOf(proxyMetrics("/metrics"))

        httpClient.statusOf(proxyHttp("/missing_target")) shouldBe 404

        val after = httpClient.bodyOf(proxyMetrics("/metrics"))
        after.sampleValue(notFound) shouldBe before.sampleValue(notFound) + 1
        after.sampleValue(invalidPath) shouldBe before.sampleValue(invalidPath)
      }

      "proxy returns 503 when the upstream target is unreachable" {
        eventually(30.seconds) {
          httpClient.statusOf(proxyHttp("/bad_target")) shouldBe 503
        }
      }

      "proxy exposes its own Prometheus metrics" {
        eventually(20.seconds) {
          val body = httpClient.bodyOf(proxyMetrics("/metrics"))
          body shouldContain "proxy_scrape_requests_total{"
        }
      }

      "proxy admin ping responds" {
        eventually(20.seconds) {
          httpClient.bodyOf(proxyAdmin("/ping")) shouldContain "pong"
        }
      }

      "proxy admin version responds" {
        eventually(20.seconds) {
          httpClient.statusOf(proxyAdmin("/version")) shouldBe 200
        }
      }

      "proxy admin healthcheck reports healthy" {
        eventually(20.seconds) {
          httpClient.statusOf(proxyAdmin("/healthcheck")) shouldBe 200
        }
      }

      "proxy admin threaddump responds" {
        eventually(20.seconds) {
          val body = httpClient.bodyOf(proxyAdmin("/threaddump"))
          body.length shouldBeGreaterThan 100
        }
      }

      "agent exposes its own Prometheus metrics" {
        eventually(20.seconds) {
          httpClient.bodyOf(agentMetrics("/metrics")) shouldContain "agent_scrape_request_count_total{"
        }
      }

      "agent admin ping responds" {
        eventually(20.seconds) {
          httpClient.bodyOf(agentAdmin("/ping")) shouldContain "pong"
        }
      }

      "service discovery lists the registered path" {
        eventually(20.seconds) {
          val body = httpClient.bodyOf(proxyHttp("/discovery"))
          body shouldContain "__metrics_path__"
          body shouldContain "test_metrics"
        }
      }
    }
  }
}

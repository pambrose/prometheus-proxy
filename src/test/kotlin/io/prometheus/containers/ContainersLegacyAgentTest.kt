@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.containers

import io.kotest.assertions.nondeterministic.continually
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.prometheus.common.TestPorts.PROXY_HTTP_PORT
import io.prometheus.common.TestPorts.PROXY_METRICS_PORT
import io.prometheus.containers.support.ContainerTestSupport.LEGACY_AGENT_IMAGE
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
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import java.util.concurrent.CompletableFuture
import kotlin.time.Duration.Companion.seconds

/**
 * Release 4.6.0's agent, [LEGACY_AGENT_IMAGE], the nginx demo's, against the checkout's proxy, as an agent in the field
 * meets a proxy upgraded under it. The registration flags that gate the proxy's newer streams are otherwise tested
 * only with mocks (December 16 tests review, #52).
 *
 * 4.6.0 predates the stream keepalives, the path notices stream, and the agent screens relay, so it says at
 * registration that it takes no keepalives, and the proxy must send it none: a keepalive on its stream of scrape
 * requests reads to it as a scrape of no path, whose failed result the proxy counts as late. The proxy here sends
 * keepalives after [KEEPALIVE_SECS] of quiet, and the agent stays idle for several of those intervals: it must stay on
 * its first connection, with no stream ended and no late result, and its path must still scrape.
 */
class ContainersLegacyAgentTest : StringSpec() {
  init {
    if (!containerTestsEnabled()) {
      "A released agent against the checkout's proxy (set RUN_CONTAINER_TESTS=true to enable)"
        .config(enabled = false) { }
    } else {
      val network = Network.newNetwork()
      val metricsStub = metricsStub(network)
      val proxy =
        proxyContainer(
          network,
          env = mapOf("METRICS_ENABLED" to "true"),
          exposedPorts = [PROXY_HTTP_PORT, PROXY_METRICS_PORT],
        ).apply {
          // The interval has no environment variable; the image passes its arguments to the proxy.
          withCommand("-Dproxy.internal.streamKeepAliveSecs=$KEEPALIVE_SECS")
        }
      // containers/agent.conf, whose keys 4.6.0 reads too.
      val agent =
        agentContainer(
          network,
          image = CompletableFuture.completedFuture(LEGACY_AGENT_IMAGE),
          waitLogRegex = ".*Registered http://metrics-stub/metrics as /test_metrics.*",
        )
      val httpClient = httpClient()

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

      "a 4.6.0 agent stays on its first connection, idle past the proxy's keepalive interval, and its path scrapes" {
        eventually(30.seconds) { httpClient.scrape(proxy) shouldContain METRIC }
        continually(IDLE_WAIT) {
          val metrics = httpClient.bodyOf(proxy.baseUrl(PROXY_METRICS_PORT) + "/metrics")
          metrics.sampleValue(CONNECTS) shouldBe 1.0
          metrics.sampleValue(STREAMS_ENDED) shouldBe 0.0
          metrics.sampleValue(LATE_RESULTS) shouldBe 0.0
        }
        httpClient.scrape(proxy) shouldContain METRIC
      }
    }
  }

  companion object {
    private const val KEEPALIVE_SECS = 2

    // Several keepalive intervals, each of which would send the agent one were the proxy to ignore its flag.
    private val IDLE_WAIT = (KEEPALIVE_SECS * 5).seconds

    private const val METRIC = "metric_under_test 42"
    private const val CONNECTS = "proxy_connect_count_total"
    private const val STREAMS_ENDED = """proxy_agent_disconnects_total{reason="stream_terminated"}"""
    private const val LATE_RESULTS = "proxy_late_scrape_results_total"

    private suspend fun HttpClient.scrape(proxy: GenericContainer<*>): String =
      bodyOf(proxy.baseUrl(PROXY_HTTP_PORT) + "/test_metrics")
  }
}

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.containers

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.prometheus.common.TestPorts.PROXY_AGENT_PORT
import io.prometheus.common.TestPorts.PROXY_HTTP_PORT
import io.prometheus.containers.support.ContainerTestSupport.agentContainer
import io.prometheus.containers.support.ContainerTestSupport.containerTestsEnabled
import io.prometheus.containers.support.ContainerTestSupport.httpClient
import io.prometheus.containers.support.ContainerTestSupport.metricsStub
import io.prometheus.containers.support.ContainerTestSupport.proxyContainer
import io.prometheus.containers.support.baseUrl
import io.prometheus.containers.support.bodyOf
import io.prometheus.containers.support.closeQuietly
import io.prometheus.containers.support.stopQuietly
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import kotlin.time.Duration.Companion.seconds

/**
 * Agent-side proxy failover (Feature 2, Phase 1) end to end.
 *
 * Two proxies run simultaneously on **distinct network aliases**, and the agent is configured with an
 * ordered endpoint list naming both. When the active proxy is stopped, or stops answering, the agent must land on the
 * standby and resume serving.
 *
 * The distinct aliases are what make this a failover test rather than a reconnect test.
 * [ContainersReconnectTest] replaces a proxy at one alias and so proves DNS re-resolution; a spec
 * copied from it would pass even if endpoint rotation were never implemented. Here proxy B is only
 * reachable at its own alias, so serving through B is only possible if the agent selected B's endpoint.
 */
class ContainersProxyFailoverTest : StringSpec() {
  init {
    if (!containerTestsEnabled()) {
      "Agent fails over to a second proxy endpoint (set RUN_CONTAINER_TESTS=true to enable)"
        .config(enabled = false) { }
    } else {
      val httpClient = httpClient()
      afterSpec { httpClient.close() }

      "agent fails over to the standby proxy endpoint and scrapes resume" {
        withProxyPair(httpClient) { proxyA, proxyB ->
          // Stop the active proxy. The agent re-probes A (the deliberate failback), fails, then advances.
          proxyA.stop()

          // Serving through B's own alias is the assertion: B only knows this path if the agent
          // connected to B and re-registered there.
          eventually(90.seconds) { httpClient.scrape(proxyB) shouldContain METRIC }
        }
      }

      // A stopped proxy resets the agent's connection at once. A crashed or partitioned one, the usual reason to fail
      // over, sends nothing: a paused container keeps its sockets open and never answers, so only the agent's
      // heartbeat and its calls' deadlines find it gone (December 16 tests review, #53).
      "agent fails over from a proxy that stops answering, within its heartbeat's and deadlines' bound" {
        withProxyPair(httpClient) { proxyA, proxyB ->
          val docker = DockerClientFactory.instance().client()
          docker.pauseContainerCmd(proxyA.containerId).exec()
          try {
            eventually(PAUSED_FAILOVER_BOUND) { httpClient.scrape(proxyB) shouldContain METRIC }
          } finally {
            // Unpaused before it's stopped, which Docker refuses a paused container.
            runCatching { docker.unpauseContainerCmd(proxyA.containerId).exec() }
          }
        }
      }
    }
  }

  /**
   * Starts a metrics stub, proxies A and B, and an agent naming both, A first, runs [block] with the proxies once the
   * agent serves its path through A, and stops them all.
   */
  private suspend fun withProxyPair(
    httpClient: HttpClient,
    block: suspend (proxyA: GenericContainer<*>, proxyB: GenericContainer<*>) -> Unit,
  ) {
    val network = Network.newNetwork()
    val metricsStub = metricsStub(network)
    val proxyA = proxyContainer(network, alias = PROXY_A_ALIAS)
    val proxyB = proxyContainer(network, alias = PROXY_B_ALIAS)
    val agent =
      agentContainer(
        network,
        configText = AGENT_CONFIG,
        waitLogRegex = ".*Registered http://metrics-stub/metrics as /test_metrics.*",
      )

    try {
      metricsStub.start()
      proxyA.start()
      proxyB.start()
      agent.start()

      // The list is a priority order, so the agent must come up on A while both are healthy.
      eventually(30.seconds) { httpClient.scrape(proxyA) shouldContain METRIC }
      block(proxyA, proxyB)
    } finally {
      stopQuietly(agent, proxyB, proxyA, metricsStub)
      closeQuietly(network)
    }
  }

  companion object {
    // Deliberately not the default proxy alias -- neither proxy may answer to it, so nothing can
    // accidentally resolve to "whichever proxy is up". The alias doubles as the container log prefix.
    private const val PROXY_A_ALIAS = "proxy-a"
    private const val PROXY_B_ALIAS = "proxy-b"

    private const val METRIC = "metric_under_test 42"

    private const val RECONNECT_PAUSE_SECS = 1
    private const val HEARTBEAT_INACTIVITY_SECS = 2

    // Once A is gone, the agent's re-probe of it hangs, resolving A's alias or connecting to an address that never
    // answers, until the connect's deadline, which at the default 30s was most of this spec's run.
    private const val UNARY_DEADLINE_SECS = 3

    // The agent's: a heartbeat's deadline is its interval, capped at the unary deadline (Agent.heartbeatDeadlineSecs),
    // and it gives up on a connection after MAX_HEARTBEAT_FAILURES heartbeats fail in a row, each about a second apart.
    private const val HEARTBEAT_DEADLINE_SECS = HEARTBEAT_INACTIVITY_SECS
    private const val MAX_HEARTBEAT_FAILURES = 3

    // How long the agent takes to fail over from a proxy that never answers: the quiet that starts its heartbeats,
    // three that fail, then, since a connection that had registered retries from the head of the list, a pause, a
    // connect to A that waits out its deadline, and a pause before B. About 17 seconds, held to twice that.
    private val PAUSED_FAILOVER_BOUND =
      (
        2 * (
          HEARTBEAT_INACTIVITY_SECS + MAX_HEARTBEAT_FAILURES * (HEARTBEAT_DEADLINE_SECS + 1) +
            RECONNECT_PAUSE_SECS + UNARY_DEADLINE_SECS + RECONNECT_PAUSE_SECS + 1
        )
      ).seconds

    // The endpoint list is config-file-only in this fixture rather than a -D override: a -D value is a
    // string, never a HOCON list, so the list goes in the file.
    private val AGENT_CONFIG =
      """
      agent {
        name = "failover-agent"
        proxy {
          endpoints = [ "$PROXY_A_ALIAS:$PROXY_AGENT_PORT", "$PROXY_B_ALIAS:$PROXY_AGENT_PORT" ]
        }
        pathConfigs: [
          {
            name: "Test metrics"
            path: test_metrics
            url: "http://metrics-stub/metrics"
          }
        ]
        scrapeTimeoutSecs = 5
        internal {
          reconnectPauseSecs = $RECONNECT_PAUSE_SECS
          heartbeatMaxInactivitySecs = $HEARTBEAT_INACTIVITY_SECS
        }
        grpc {
          unaryDeadlineSecs = $UNARY_DEADLINE_SECS
        }
      }
      """.trimIndent()

    private suspend fun HttpClient.scrape(proxy: GenericContainer<*>): String =
      bodyOf(proxy.baseUrl(PROXY_HTTP_PORT) + "/test_metrics")
  }
}

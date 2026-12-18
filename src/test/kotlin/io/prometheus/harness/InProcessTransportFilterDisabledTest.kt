@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeEmpty
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.TestPorts
import io.prometheus.common.startAndAwaitReady
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.TestUtils.withServices
import io.prometheus.harness.support.TestUtils.withTeardown
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import io.ktor.server.cio.CIO as ServerCIO

// The transport-filter-disabled mode is what an agent uses behind an L7 reverse proxy that strips
// transport identity. The unit tests mock each side of it; this runs both sides together. Three things
// only the real pairing can show: the agent takes its id from the connectAgentWithTransportFilterDisabled
// response rather than a header, a scrape flows through that connection, and with no transport filter to
// notice a disconnect the request stream's own termination is what removes the agent and its paths.
class InProcessTransportFilterDisabledTest : StringSpec() {
  init {
    "with the transport filter disabled on both sides a scrape succeeds and a disconnect still cleans up" {
      PrometheusRegistry.defaultRegistry.clear()

      val serverName = "tf-disabled-${System.nanoTime()}"

      // The metrics endpoint the agent will scrape.
      val stub =
        embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
          routing {
            get("/metrics") { call.respondText("tf_metric 7\n") }
          }
        }
      val stubPort = stub.startAndAwaitReady()

      val client = HttpClient(CIO)
      withTeardown({
        client.close()
        stub.stop(0, 0)
      }) {
        withServices { started ->
          val proxy =
            startProxy(
              serverName = serverName,
              proxyPort = HTTP_PORT,
              args = [
                "--tf_disabled",
                // Off in config so startUp() has to force the eviction thread on: with no transport filter it is
                // the only thing that can reclaim a context whose agent died before opening its stream.
                "-Dproxy.internal.staleAgentCheckEnabled=false",
              ],
            ).also { started += it }
          val agent = startAgent(serverName = serverName, args = ["--tf_disabled"]).also { started += it }
          agent.awaitInitialConnection(10.seconds).shouldBeTrue()

          // No client interceptor runs in this mode, so the id can only have come from the RPC response.
          val agentId = agent.agentId
          agentId.shouldNotBeEmpty()
          proxy.agentContextManager.getAgentContext(agentId).shouldNotBeNull()

          agent.pathManager.registerPath("tfpath", "http://localhost:$stubPort/metrics")
          eventually(10.seconds) {
            val response = client.get("http://localhost:$HTTP_PORT/tfpath")
            response.status shouldBe HttpStatusCode.OK
            response.bodyAsText() shouldContain "tf_metric"
          }

          // No transportTerminated() callback exists to run here, so the cleanup in
          // readRequestsFromProxy's finally is the only thing that can drop the context and its path.
          agent.stopSync(15.seconds)
          eventually(10.seconds) {
            proxy.agentContextManager.getAgentContext(agentId).shouldBeNull()
            proxy.pathManager.getAgentContextInfo("tfpath").shouldBeNull()
          }
        }
      }
    }

    // Past proxy.internal.maxAgentsPerIdentity a connect is refused with RESOURCE_EXHAUSTED (November #17). The agent
    // has to take that as a failed connect and retry after its reconnect pause, rather than stop, so it gets in once
    // a slot frees. With agent auth off every agent has the same, empty, identity, so the limit is a total.
    "an agent refused by maxAgentsPerIdentity should keep retrying, and connect once another agent leaves" {
      PrometheusRegistry.defaultRegistry.clear()

      val serverName = "tf-disabled-limit-${System.nanoTime()}"
      val agentArgs = ["--tf_disabled", "-Dagent.internal.reconnectPauseSecs=1"]
      withServices { started ->
        val proxy =
          startProxy(
            serverName = serverName,
            proxyPort = LIMIT_HTTP_PORT,
            args = ["--tf_disabled", "-Dproxy.internal.maxAgentsPerIdentity=1"],
          ).also { started += it }
        val first = startAgent(serverName = serverName, args = agentArgs).also { started += it }
        first.awaitInitialConnection(10.seconds).shouldBeTrue()
        val second = startAgent(serverName = serverName, args = agentArgs).also { started += it }

        // Refused on each attempt, about one a second, while the first agent holds the only slot: the proxy's refusal,
        // not a connect that is merely slow (December 16 tests review, #71).
        eventually(10.seconds) {
          second.grpcService.connectFailuresByEndpoint.values.single().message shouldContain "RESOURCE_EXHAUSTED"
        }
        second.awaitInitialConnection(Duration.ZERO).shouldBeFalse()
        second.isRunning.shouldBeTrue()
        proxy.agentContextManager.agentContextSize shouldBe 1

        first.stopSync(15.seconds)

        second.awaitInitialConnection(15.seconds).shouldBeTrue()
        eventually(10.seconds) {
          proxy.agentContextManager.agentContextEntries.map { it.key } shouldBe [second.agentId]
        }
      }
    }
  }

  companion object {
    private const val HTTP_PORT = TestPorts.TF_DISABLED_HTTP_PORT
    private const val LIMIT_HTTP_PORT = TestPorts.TF_DISABLED_LIMIT_HTTP_PORT
  }
}

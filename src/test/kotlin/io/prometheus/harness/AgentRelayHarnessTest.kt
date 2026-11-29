/*
 * Copyright © 2026 Paul Ambrose
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import io.kotest.assertions.nondeterministic.continually
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.prometheus.Agent
import io.prometheus.Proxy
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.TestPorts.AGENT_RELAY_DASHBOARD_PORT
import io.prometheus.common.TestPorts.AGENT_RELAY_HTTP_PORT
import io.prometheus.common.startAndAwaitReady
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.TestUtils.stopAll
import io.prometheus.metrics.model.registry.PrometheusRegistry
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import io.ktor.server.cio.CIO as ServerCIO

// The agent screens relay with a real proxy and agent: the proxy asks a connected agent for its dashboard's state
// through the gRPC connection, only while a page of it is open, and a failure of the relay never ends the connection.
class AgentRelayHarnessTest : StringSpec() {
  init {
    "a watched agent's paths should reach the proxy's registry, and its state go once unwatched" {
      withRelay { proxy, agent, _ ->
        val registry = proxy.relayRegistry
        val launch = agent.launchId
        agent.grpcService.proxyWantsRelay.shouldBeTrue()
        eventually(10.seconds) { registry.isRelayed(launch).shouldBeTrue() }
        registry.tabs().map { it.launch } shouldBe listOf(launch)

        registry.viewers(mapOf(launch to 1))
        eventually(10.seconds) {
          registry.page(launch).shouldNotBeNull().snapshot.shouldNotBeNull().paths.map { it.path } shouldBe
            listOf(PATH)
        }

        // The copy goes at once, and an update still in flight, or a tick's, doesn't bring it back.
        registry.viewers(mapOf(launch to 0))
        registry.page(launch).shouldNotBeNull().snapshot.shouldBeNull()
        continually(2.seconds) { registry.page(launch).shouldNotBeNull().snapshot.shouldBeNull() }
      }
    }

    // A tab is made only as the proxy answers the registration, so the connection having come up settles it.
    // showOnProxy off leaves dashboard_relay false in the registration, as an agent from before the relay does;
    // withRelay has scraped through it.
    "an agent with showOnProxy off, as one predating the relay, should get no tab" {
      withRelay(agentArgs = listOf("-Dagent.dashboard.showOnProxy=false")) { proxy, agent, _ ->
        agent.isConnectedToProxy.shouldBeTrue()
        agent.grpcService.proxyWantsRelay.shouldBeFalse()
        proxy.relayRegistry.tabs().shouldBeEmpty()
      }
    }

    "a proxy with agent screens off should ask the agent for nothing" {
      withRelay(agentScreens = false) { proxy, agent, _ ->
        agent.isConnectedToProxy.shouldBeTrue()
        agent.grpcService.proxyWantsRelay.shouldBeFalse()
        proxy.relayRegistry.tabs().shouldBeEmpty()
      }
    }

    "the agent should keep scraping while its relay stream fails" {
      withRelay { proxy, agent, client ->
        val registry = proxy.relayRegistry
        val launch = agent.launchId
        val agentId = agent.agentId
        eventually(10.seconds) { registry.isRelayed(launch).shouldBeTrue() }
        registry.viewers(mapOf(launch to 1))
        eventually(10.seconds) { registry.page(launch).shouldNotBeNull().snapshot.shouldNotBeNull() }

        // Closes the channel of the proxy's read stream, so the stream ends.
        registry.openRequests(agentId).shouldNotBeNull()

        client.get("http://$LOOPBACK_HOST:$AGENT_RELAY_HTTP_PORT/$PATH").status shouldBe HttpStatusCode.OK
        agent.agentId shouldBe agentId
        agent.isConnectedToProxy.shouldBeTrue()

        // The agent's streams end, which takes the relay down, then it opens them again, and the shown page gets a
        // state from the new ones: none can come from the old ones once the relay is down.
        eventually(10.seconds) { registry.page(launch).shouldNotBeNull().relayUp.shouldBeFalse() }
        val downAt = Clock.System.now()
        eventually(15.seconds) {
          val page = registry.page(launch).shouldNotBeNull()
          page.relayUp.shouldBeTrue()
          page.stateAt.shouldNotBeNull() shouldBeGreaterThan downAt
        }
        agent.agentId shouldBe agentId
      }
    }

    "stopping a relayed agent should mark its launch disconnected and drop its tab" {
      withRelay { proxy, agent, _ ->
        val registry = proxy.relayRegistry
        val launch = agent.launchId
        eventually(10.seconds) { registry.tabs().map { it.launch } shouldBe listOf(launch) }

        agent.stopSync(10.seconds)

        eventually(10.seconds) {
          registry.tabs().shouldBeEmpty()
          (registry.page(launch)?.connected ?: false).shouldBeFalse()
        }
      }
    }
  }

  // A proxy with its dashboard on (agent screens as asked), a target that answers, and an agent that registers the
  // target's path, connected in-process; all stopped after.
  private suspend fun withRelay(
    agentScreens: Boolean = true,
    agentArgs: List<String> = emptyList(),
    block: suspend (Proxy, Agent, HttpClient) -> Unit,
  ) {
    PrometheusRegistry.defaultRegistry.clear()
    val serverName = "agent-relay-${System.nanoTime()}"
    val target =
      embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing { get("/metrics") { call.respondText("up 1\n") } }
      }
    val targetPort = target.startAndAwaitReady()
    val proxy =
      startProxy(
        serverName,
        proxyPort = AGENT_RELAY_HTTP_PORT,
        args =
          buildList {
            add("--dashboard")
            add("--dashboard_port")
            add("$AGENT_RELAY_DASHBOARD_PORT")
            if (agentScreens) add("-Dproxy.dashboard.agentScreens=true")
          },
        configArgs = CONFIG_ARG,
      )
    val agent =
      startAgent(
        serverName,
        args = listOf("-Dagent.name=relay-agent", "-Dagent.dashboard.refreshIntervalSecs=1") + agentArgs,
        configArgs = CONFIG_ARG,
      )
    val client = HttpClient(CIO)
    try {
      agent.awaitInitialConnection(10.seconds).shouldBeTrue()
      agent.pathManager.registerPath(PATH, "http://$LOOPBACK_HOST:$targetPort/metrics")
      eventually(10.seconds) {
        client.get("http://$LOOPBACK_HOST:$AGENT_RELAY_HTTP_PORT/$PATH").status shouldBe HttpStatusCode.OK
      }
      block(proxy, agent, client)
    } finally {
      client.close()
      stopAll(agent, proxy)
      target.stop(0, 0)
    }
  }

  companion object {
    private const val PATH = "relay_metrics"
    private val CONFIG_ARG = listOf("--config", "config/test-configs/path-takeover.conf")
  }
}

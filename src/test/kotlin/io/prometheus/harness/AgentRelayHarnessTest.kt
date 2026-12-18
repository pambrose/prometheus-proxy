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
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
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
import io.prometheus.common.TestPorts.AGENT_RELAY_NETTY_DASHBOARD_PORT
import io.prometheus.common.TestPorts.AGENT_RELAY_NETTY_GRPC_PORT
import io.prometheus.common.TestPorts.AGENT_RELAY_NETTY_HTTP_PORT
import io.prometheus.common.startAndAwaitReady
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.TestUtils.withServices
import io.prometheus.harness.support.TestUtils.withTeardown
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
        registry.tabs().map { it.launch } shouldBe [launch]

        registry.viewers(mapOf(launch to 1))
        eventually(10.seconds) {
          registry.page(launch).shouldNotBeNull().snapshot.shouldNotBeNull().paths.map { it.path } shouldBe
            [PATH]
        }

        // The copy goes at once, and an update still in flight, or a tick's, doesn't bring it back.
        registry.viewers(mapOf(launch to 0))
        registry.page(launch).shouldNotBeNull().snapshot.shouldBeNull()
        continually(2.seconds) { registry.page(launch).shouldNotBeNull().snapshot.shouldBeNull() }
      }
    }

    // In-process alone, the relay's streams never crossed a real transport, nor ran with the transport filter off, as
    // behind a reverse proxy, where the proxy takes the update stream's agent from its first message: every demo turns
    // agent screens on (December 16 tests review, #71).
    "a watched agent's paths should reach the proxy's registry over Netty, with the transport filter on and off" {
      for (transportFilterDisabled in [false, true]) {
        withRelay(overNetty = true, transportFilterDisabled = transportFilterDisabled) { proxy, agent, _ ->
          val registry = proxy.relayRegistry
          val launch = agent.launchId
          eventually(10.seconds) { registry.isRelayed(launch).shouldBeTrue() }

          registry.viewers(mapOf(launch to 1))
          eventually(10.seconds) {
            registry.page(launch).shouldNotBeNull().snapshot.shouldNotBeNull().paths.map { it.path } shouldBe [PATH]
          }
        }
      }
    }

    // A tab is made only as the proxy answers the registration, so the connection having come up settles it.
    // showOnProxy off leaves dashboard_relay false in the registration, as an agent from before the relay does;
    // withRelay has scraped through it.
    "an agent with showOnProxy off, as one predating the relay, should get no tab" {
      withRelay(agentArgs = ["-Dagent.dashboard.showOnProxy=false"]) { proxy, agent, _ ->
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

    // What Prometheus reads through the proxy at the agent's metrics path: the relay up and no failure while the
    // proxy shows the agent, and no relay to report with agent screens off, so nothing an alert would read as down.
    "the agent's metrics should report its relay up while the proxy shows it, and no relay while it doesn't" {
      for (agentScreens in [true, false]) {
        withRelay(agentScreens = agentScreens, agentArgs = ["-Dagent.metrics.proxyPath=$AGENT_METRICS_PATH"]) {
          _,
          agent,
          client,
          ->
          val launch = """launch_id="${agent.launchId}""""
          eventually(10.seconds) {
            client.get("http://$LOOPBACK_HOST:$AGENT_RELAY_HTTP_PORT/$AGENT_METRICS_PATH").bodyAsText().apply {
              this shouldContain "agent_dashboard_relay_failures_total{$launch} 0.0"
              if (agentScreens)
                this shouldContain "agent_dashboard_relay_up{$launch} 1.0"
              else
                this shouldNotContain "agent_dashboard_relay_up{"
            }
          }
        }
      }
    }

    "stopping a relayed agent should mark its launch disconnected and drop its tab" {
      withRelay { proxy, agent, _ ->
        val registry = proxy.relayRegistry
        val launch = agent.launchId
        eventually(10.seconds) { registry.tabs().map { it.launch } shouldBe [launch] }

        agent.stopSync(10.seconds)

        eventually(10.seconds) {
          registry.tabs().shouldBeEmpty()
          (registry.page(launch)?.connected ?: false).shouldBeFalse()
        }
      }
    }
  }

  // A proxy with its dashboard on (agent screens as asked), a target that answers, and an agent that registers the
  // target's path, connected in-process, or over Netty, with the transport filter off on both sides as asked; all
  // stopped after.
  private suspend fun withRelay(
    agentScreens: Boolean = true,
    agentArgs: List<String> = [],
    overNetty: Boolean = false,
    transportFilterDisabled: Boolean = false,
    block: suspend (Proxy, Agent, HttpClient) -> Unit,
  ) {
    PrometheusRegistry.defaultRegistry.clear()
    // An empty server name is Netty.
    val serverName = if (overNetty) "" else "agent-relay-${System.nanoTime()}"
    val httpPort = if (overNetty) AGENT_RELAY_NETTY_HTTP_PORT else AGENT_RELAY_HTTP_PORT
    val tfArgs: List<String> = if (transportFilterDisabled) ["--tf_disabled"] else []
    val target =
      embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing { get("/metrics") { call.respondText("up 1\n") } }
      }
    val targetPort = target.startAndAwaitReady()
    val client = HttpClient(CIO)
    withTeardown({
      client.close()
      target.stop(0, 0)
    }) {
      withServices { started ->
        val proxy =
          startProxy(
            serverName,
            proxyPort = httpPort,
            args =
              buildList {
                add("--dashboard")
                add("--dashboard_port")
                add("${if (overNetty) AGENT_RELAY_NETTY_DASHBOARD_PORT else AGENT_RELAY_DASHBOARD_PORT}")
                if (overNetty) addAll(["--agent_port", "$AGENT_RELAY_NETTY_GRPC_PORT"])
                if (agentScreens) add("-Dproxy.dashboard.agentScreens=true")
                addAll(tfArgs)
              },
            configArgs = CONFIG_ARG,
          ).also { started += it }
        val agent =
          startAgent(
            serverName,
            args =
              buildList {
                addAll(["-Dagent.name=relay-agent", "-Dagent.dashboard.refreshIntervalSecs=1"])
                if (overNetty) addAll(["--proxy", "localhost:$AGENT_RELAY_NETTY_GRPC_PORT"])
                addAll(tfArgs)
                addAll(agentArgs)
              },
            configArgs = CONFIG_ARG,
          ).also { started += it }
        agent.awaitInitialConnection(10.seconds).shouldBeTrue()
        agent.pathManager.registerPath(PATH, "http://$LOOPBACK_HOST:$targetPort/metrics")
        eventually(10.seconds) {
          client.get("http://$LOOPBACK_HOST:$httpPort/$PATH").status shouldBe HttpStatusCode.OK
        }
        block(proxy, agent, client)
      }
    }
  }

  companion object {
    private const val PATH = "relay_metrics"
    private const val AGENT_METRICS_PATH = "relay_agent_metrics"
    private val CONFIG_ARG = ["--config", "config/test-configs/path-takeover.conf"]
  }
}

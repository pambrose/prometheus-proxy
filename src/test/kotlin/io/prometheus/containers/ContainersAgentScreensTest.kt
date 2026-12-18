@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.containers

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.prometheus.agent.dashboard.AgentDashboardHtml
import io.prometheus.common.TestPorts.PROXY_DASHBOARD_PORT
import io.prometheus.common.dashboard.DashboardServer.Companion.HX_REQUEST_HEADER
import io.prometheus.common.dashboard.shouldServePageScripts
import io.prometheus.containers.support.ContainerTestSupport.agentContainer
import io.prometheus.containers.support.ContainerTestSupport.containerTestsEnabled
import io.prometheus.containers.support.ContainerTestSupport.metricsStub
import io.prometheus.containers.support.ContainerTestSupport.proxyContainer
import io.prometheus.containers.support.baseUrl
import io.prometheus.containers.support.bodyOf
import io.prometheus.containers.support.closeQuietly
import io.prometheus.containers.support.startOrTearDown
import io.prometheus.containers.support.stopQuietly
import io.prometheus.proxy.dashboard.ProxyDashboardService.Companion.SCREENS_PATH
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withTimeout
import org.testcontainers.containers.Network
import kotlin.time.Duration.Companion.seconds

/**
 * An agent's dashboard shown through the proxy (`proxy.dashboard.agentScreens`), from the packaged JARs, as every demo
 * runs it: the agent serves no dashboard of its own and publishes no port, so all the proxy shows of it came over its
 * gRPC connection. The harness specs run the relay from the build's classes (December 16 tests review, #71).
 */
class ContainersAgentScreensTest : StringSpec() {
  init {
    if (!containerTestsEnabled()) {
      "An agent's dashboard through the proxy, from the packaged JARs (set RUN_CONTAINER_TESTS=true to enable)"
        .config(enabled = false) { }
    } else {
      val network = Network.newNetwork()
      val metricsStub = metricsStub(network)
      val proxy =
        proxyContainer(
          network,
          env = mapOf("DASHBOARD_ENABLED" to "true"),
          exposedPorts = [PROXY_DASHBOARD_PORT],
        ).apply {
          // The setting has no environment variable; the image passes its arguments to the proxy.
          withCommand("-Dproxy.dashboard.agentScreens=true")
        }
      val agent = agentContainer(network)
      val httpClient = HttpClient(CIO) { install(WebSockets) }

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

      "the proxy shows the agent's dashboard, its paths, and a Scrape now, over the agent's connection alone" {
        val base = proxy.baseUrl(PROXY_DASHBOARD_PORT)

        // The tab's page, as the screens page's script learns of it, at the agent's launch ID.
        val page =
          eventually(30.seconds) {
            val agents =
              httpClient.get("$base$AGENT_LIST_PATH") { header(HX_REQUEST_HEADER, "true") }.bodyAsText()
            agents shouldContain """"name":"test-agent""""
            AGENT_PAGE.find(agents)?.groupValues?.get(1).shouldNotBeNull()
          }
        httpClient.shouldServePageScripts(base, httpClient.bodyOf("$base$SCREENS_PATH"), ["bar.js", "screens.js"])
        httpClient.shouldServePageScripts(base, httpClient.bodyOf("$base$page"), ["bar.js", "dashboard.js"])

        // The open socket has the proxy ask the agent for its state, which the Paths view's frames then show.
        httpClient.webSocket("${base.replaceFirst("http", "ws")}$page/events") {
          send(Frame.Text("""{"select":null,"layout":"PATHS","seq":1,"search":""}"""))
          withClue("A frame of the agent's paths") {
            withTimeout(30.seconds) {
              incoming
                .receiveAsFlow()
                .filterIsInstance<Frame.Text>()
                .map { it.readText() }
                .first { """id="${AgentDashboardHtml.PATH_LIST_ID}"""" in it && "/test_metrics" in it }
            }
          }
        }

        httpClient.post("$base$page/scrape?path=test_metrics") { header(HX_REQUEST_HEADER, "true") }.apply {
          status shouldBe HttpStatusCode.OK
          bodyAsText() shouldContain "metric_under_test 42"
        }
      }
    }
  }

  companion object {
    private const val AGENT_LIST_PATH = "/dashboard/agent-screens"
    private val AGENT_PAGE = """"url":"(/dashboard/agent-dashboard/[^"]+)"""".toRegex()
  }
}

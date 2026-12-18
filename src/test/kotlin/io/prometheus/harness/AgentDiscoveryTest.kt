@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.prometheus.Proxy
import io.prometheus.agent.PathSource
import io.prometheus.agent.discovery.DiscoveryTestSupport.discoveryPathsHocon
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.TestPorts
import io.prometheus.common.startAndAwaitReady
import io.prometheus.harness.HarnessConstants.CONFIG_ARG
import io.prometheus.harness.support.TestUtils
import io.prometheus.harness.support.TestUtils.withServices
import io.prometheus.harness.support.TestUtils.withTeardown
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.proxy.ProxyOptions
import java.io.File
import kotlin.time.Duration.Companion.seconds
import io.ktor.server.cio.CIO as ServerCIO

// Dynamic target discovery (Feature 1). The agent polls a discovery file every second and reconciles the DISCOVERED
// path set with no restart. Each change is checked at the proxy too, by scraping the path through it: a regression
// that stopped reconciling, or reconciled the agent's map but not the proxy's, or kept scraping a path's old URL after
// an edit, would fail the assertions below (December 16 tests review, #71).
class AgentDiscoveryTest : StringSpec() {
  init {
    "agent adds, edits, replaces, and removes discovered paths from a watched file without restart" {
      PrometheusRegistry.defaultRegistry.clear()

      val discoveryFile = File.createTempFile("discovery", ".conf").apply { deleteOnExit() }
      val target =
        embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
          routing {
            get("/a") { call.respondText(BODY_A) }
            get("/b") { call.respondText(BODY_B) }
          }
        }
      val targetUrl = "http://$LOOPBACK_HOST:${target.startAndAwaitReady()}"
      discoveryFile.writeText(discoveryPathsHocon("disc_a", "$targetUrl/a"))

      val client = HttpClient(CIO)
      withTeardown({
        client.close()
        target.stop(0, 0)
      }) {
        withServices { started ->
          started += startProxy(HTTP_PORT, AGENT_PORT)
          val agent =
            TestUtils.startAgent(
              args =
                [
                  "--proxy",
                  "localhost:$AGENT_PORT",
                  "-Dagent.discovery.enabled=true",
                  "-Dagent.discovery.file.path=${discoveryFile.absolutePath}",
                  "-Dagent.discovery.reconcileIntervalSecs=1",
                ],
            ).also { started += it }

          // The proxy's answer for path: its status, and its body when it's served.
          suspend fun scrape(path: String): Pair<HttpStatusCode, String> =
            client.get("http://$LOOPBACK_HOST:$HTTP_PORT/$path").let { it.status to it.bodyAsText() }

          agent.awaitInitialConnection(10.seconds).shouldBeTrue()

          // disc_a is discovered and registered (tagged DISCOVERED) within a couple reconcile ticks.
          eventually(10.seconds) {
            agent.pathManager["disc_a"].shouldNotBeNull().source shouldBe PathSource.DISCOVERED
            scrape("disc_a") shouldBe (HttpStatusCode.OK to BODY_A)
          }

          // Edit disc_a's URL in place. The proxy serves the new target's body under the same path.
          discoveryFile.writeText(discoveryPathsHocon("disc_a", "$targetUrl/b"))
          eventually(10.seconds) { scrape("disc_a") shouldBe (HttpStatusCode.OK to BODY_B) }

          // Rewrite the file: remove disc_a and add disc_b. The reconcile picks up both changes.
          discoveryFile.writeText(discoveryPathsHocon("disc_b", "$targetUrl/a"))
          eventually(10.seconds) {
            agent.pathManager["disc_b"].shouldNotBeNull()
            agent.pathManager["disc_a"].shouldBeNull()
            scrape("disc_b") shouldBe (HttpStatusCode.OK to BODY_A)
            scrape("disc_a").first shouldBe HttpStatusCode.NotFound
          }

          // Emptying the file removes all discovered paths, from the proxy too.
          discoveryFile.writeText("paths = []\n")
          eventually(10.seconds) {
            agent.pathManager["disc_b"].shouldBeNull()
            scrape("disc_b").first shouldBe HttpStatusCode.NotFound
          }
        }
      }
    }
  }

  private fun startProxy(
    httpPort: Int,
    agentPort: Int,
  ): Proxy {
    val proxyOptions =
      ProxyOptions(
        buildList {
          addAll(CONFIG_ARG)
          addAll(["--agent_port", agentPort.toString()])
          add("-Dproxy.admin.enabled=false")
          add("-Dproxy.metrics.enabled=false")
        },
      )
    return Proxy(options = proxyOptions, proxyPort = httpPort, testMode = true) { startSync() }
  }

  companion object {
    // Dedicated ports to avoid clashing with the shared harness ports and the auth tests.
    private const val HTTP_PORT = TestPorts.DISCOVERY_HTTP_PORT
    private const val AGENT_PORT = TestPorts.DISCOVERY_AGENT_PORT

    private const val BODY_A = "discovered_metric{target=\"a\"} 1\n"
    private const val BODY_B = "discovered_metric{target=\"b\"} 2\n"
  }
}

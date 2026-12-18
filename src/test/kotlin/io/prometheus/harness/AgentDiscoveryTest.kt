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
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.prometheus.agent.PathSource
import io.prometheus.agent.discovery.DiscoveryTestSupport.discoveryPathsHocon
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.TestPorts
import io.prometheus.common.serving
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.TestUtils.withServices
import io.prometheus.metrics.model.registry.PrometheusRegistry
import java.io.File
import kotlin.time.Duration.Companion.seconds

// Dynamic target discovery (Feature 1). The agent polls a discovery file every second and reconciles the DISCOVERED
// path set with no restart. Each change is checked at the proxy too, by scraping the path through it: a regression
// that stopped reconciling, or reconciled the agent's map but not the proxy's, or kept scraping a path's old URL after
// an edit, would fail the assertions below (December 16 tests review, #71).
class AgentDiscoveryTest : StringSpec() {
  init {
    "agent adds, edits, replaces, and removes discovered paths from a watched file without restart" {
      PrometheusRegistry.defaultRegistry.clear()

      val discoveryFile = File.createTempFile("discovery", ".conf").apply { deleteOnExit() }
      val routes: Routing.() -> Unit = {
        get("/a") { call.respondText(BODY_A) }
        get("/b") { call.respondText(BODY_B) }
      }
      serving(routes) { targetPort ->
        val targetUrl = "http://$LOOPBACK_HOST:$targetPort"
        discoveryFile.writeText(discoveryPathsHocon("disc_a", "$targetUrl/a"))

        HttpClient(CIO).use { client ->
        withServices { stopAfter ->
          startProxy(proxyPort = HTTP_PORT, args = ["--agent_port", "$AGENT_PORT"]).also(stopAfter)
          val agent =
            startAgent(
              args =
                [
                  "--proxy",
                  "localhost:$AGENT_PORT",
                  "-Dagent.discovery.enabled=true",
                  "-Dagent.discovery.file.path=${discoveryFile.absolutePath}",
                  "-Dagent.discovery.reconcileIntervalSecs=1",
                ],
            ).also(stopAfter)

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
  }

  companion object {
    // Dedicated ports to avoid clashing with the shared harness ports and the auth tests.
    private const val HTTP_PORT = TestPorts.DISCOVERY_HTTP_PORT
    private const val AGENT_PORT = TestPorts.DISCOVERY_AGENT_PORT

    private const val BODY_A = "discovered_metric{target=\"a\"} 1\n"
    private const val BODY_B = "discovered_metric{target=\"b\"} 2\n"
  }
}

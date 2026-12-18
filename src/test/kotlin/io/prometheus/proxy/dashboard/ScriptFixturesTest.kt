@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.dashboard

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.prometheus.common.dashboard.scriptTags
import io.prometheus.proxy.dashboard.DashboardFixtures.PROXY_NAME
import io.prometheus.proxy.dashboard.DashboardFixtures.renderFullPage
import io.prometheus.proxy.dashboard.DashboardFixtures.snapshot
import io.prometheus.proxy.dashboard.ScreensHtml.renderScreens
import io.prometheus.proxy.relay.AgentRelayRegistry
import kotlinx.html.html
import kotlinx.html.stream.createHTML
import kotlinx.serialization.json.buildJsonObject
import java.io.File

/**
 * The fixtures the dashboards' script tests (`src/test/js`, `make js-tests`) run the scripts on, held to what the proxy
 * renders: the screens page's body, as [ScreensHtml] renders it, for each page they open, the agent list's JSON, and
 * the `data-config` each script reads. The JS tests can't render a page, as they run without the JVM, so they read
 * these files, and this spec fails once one is no longer what the proxy renders; `UPDATE_JS_FIXTURES=true` has it
 * write them instead.
 */
class ScriptFixturesTest : StringSpec() {
  // The screens a page lists, beside the proxy's: Grafana opening on a dashboard, and Kibana, which routes by its
  // fragment, at its url.
  private val screens =
    Screen.parseAll(
      [
        Screen.Entry(name = "Grafana", url = "http://grafana.example:3000/", start = "/d/abc"),
        Screen.Entry(name = "Kibana", url = "http://kibana.example/app"),
      ],
    )

  // The orders agent, connected as the page is asked for, of the identity team-a.
  private val orders =
    AgentRelayRegistry.Tab(launch = "L1", title = "orders", relayUp = true, name = "orders", identity = "team-a")

  // The body of the screens page at [routeBase], with agent screens on and [agents] connected.
  private fun screensBody(
    routeBase: String,
    agents: List<AgentRelayRegistry.Tab> = [],
  ): String {
    val page =
      createHTML().html { renderScreens(ScreensHtml.Page(PROXY_NAME, routeBase, screens, false, agents, true)) }
    return BODY.find(page)!!.value + "\n"
  }

  // Each fixture's text, by its file's name.
  private fun fixtures(): Map<String, String> =
    mapOf(
      "screens-root.html" to screensBody(""),
      "screens-base.html" to screensBody("/dashboard"),
      "screens-orders.html" to screensBody("", [orders]),
      "agent-list.json" to ScreensHtml.agentList([orders], "") + "\n",
      "configs.json" to
        buildJsonObject {
          put("screens", ScreensScript.config())
          put(
            "proxyDashboard",
            scriptTags(renderFullPage(snapshot())).single { it.first.endsWith("/dashboard.js") }.second!!,
          )
        }.toString() + "\n",
    )

  init {
    "the dashboards' script tests should run the scripts on what the proxy renders" {
      val update = System.getenv(UPDATE_VARIABLE) == "true"
      assertSoftly {
        fixtures().forEach { (name, text) ->
          val file = File(FIXTURES_DIR, name)
          if (update) file.writeText(text)
          withClue("$file isn't what the proxy renders: run $UPDATE_COMMAND") {
            file.takeIf { it.exists() }?.readText() shouldBe text
          }
        }
      }
    }
  }

  companion object {
    private const val FIXTURES_DIR = "src/test/js/fixtures"
    private const val UPDATE_VARIABLE = "UPDATE_JS_FIXTURES"
    private const val UPDATE_COMMAND =
      "$UPDATE_VARIABLE=true ./gradlew unitTest --tests 'io.prometheus.proxy.dashboard.ScriptFixturesTest' --rerun"
    private val BODY = Regex("""<body.*</body>""", RegexOption.DOT_MATCHES_ALL)
  }
}

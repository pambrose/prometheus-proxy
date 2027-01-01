package io.prometheus.common.dashboard

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * The Kotlin side of the dashboards' script, `dashboard.js` ([DashboardAssets]), which says what it does in the
 * browser: the per-page config each dashboard hands it in its tag ([config]) and the key of the message the screens
 * page sends it ([SCREENS_SHOWN]). The proxy's dashboard, the agent's, and a relayed agent's page on the proxy run the
 * same script. The ids and names it spells as literals are held to Kotlin's by `DashboardScriptContractTest`, and its
 * own sizes and times are literals in the file.
 */
internal object DashboardScript {
  /** The key of the screens page's message saying whether a frame's pane is shown, which a page's script reads. */
  const val SCREENS_SHOWN = "screensShown"

  /**
   * The key of a frame's message asking the screens page to follow a link into it, which the proxy's dashboard sends
   * for a Paths row's link into a tool the page lists, and the page's script reads.
   */
  const val SCREENS_LINK = "screensLink"

  /**
   * The key of a frame's message telling the screens page that the frame's page leaves for another, which each
   * dashboard's page sends as it goes, and the page's script reads, since the next may be the browser's error page.
   */
  const val SCREENS_LEAVING = "screensLeaving"

  /**
   * The page's values the script reads, as JSON in its tag's `data-config`:
   *
   * @param subject the process the page reports on, `proxy` or `agent`, as the connection's announcements name it,
   *   which also keeps the script's tab-focus key apart by dashboard; `subject`
   * @param homeBase the base, normalized, of the dashboard that serves the page, whose `/session` the script asks
   *   whether the dashboard is up: the page's own, but for a relayed agent's page, whose is the proxy's; `home`
   * @param views the dashboard's views: the one served at its base, also shown with a row selected, its
   *   `defaultLayout`, and the others, each at its own route, by that route's segment, its `layouts`
   *   (`{"paths":"PATH",...}`)
   * @param selectionSegment the route segment a selected row's id follows, as in `<base>/agents/<id>`;
   *   `selectionSegment`
   */
  fun config(
    subject: String,
    homeBase: String,
    views: List<DashboardView>,
    selectionSegment: String,
  ): JsonObject =
    buildJsonObject {
      put("subject", subject)
      put("home", homeBase)
      putJsonObject("layouts") {
        views.filter { it.segment.isNotEmpty() }.forEach { put(it.segment, it.name) }
      }
      put("defaultLayout", views.first { it.segment.isEmpty() }.name)
      put("selectionSegment", selectionSegment)
    }
}

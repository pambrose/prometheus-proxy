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
   * The page's values the script reads, as JSON in its tag's `data-config`:
   *
   * @param subject the process the page reports on, `proxy` or `agent`, as the connection's announcements name it,
   *   which also keeps the script's tab-focus key apart by dashboard; `subject`
   * @param views the dashboard's views: the one served at its base, also shown with a row selected, its
   *   `defaultLayout`, and the others, each at its own route, by that route's segment, its `layouts`
   *   (`{"paths":"PATH",...}`)
   * @param selectionSegment the route segment a selected row's id follows, as in `<base>/agents/<id>`;
   *   `selectionSegment`
   */
  fun config(
    subject: String,
    views: List<DashboardView>,
    selectionSegment: String,
  ): JsonObject =
    buildJsonObject {
      put("subject", subject)
      putJsonObject("layouts") {
        views.filter { it.segment.isNotEmpty() }.forEach { put(it.segment, it.name) }
      }
      put("defaultLayout", views.first { it.segment.isEmpty() }.name)
      put("selectionSegment", selectionSegment)
    }
}

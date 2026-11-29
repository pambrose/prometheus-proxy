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

package io.prometheus.proxy.dashboard

import io.prometheus.common.dashboard.DashboardAssets
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The Kotlin side of the screens page's script, `screens.js` ([DashboardAssets]), which [ScreensHtml] loads after the
 * bar's, `bar.js`, and whose head says what it does in the browser: the layouts, the links, the handoff, the row and
 * the More menu, the dots, the agents' screens, and telling each frame whether its pane is shown. The script reads one
 * value from Kotlin, [FRAME_WIDTH], handed to it in its tag ([config]), since the stylesheet ([ScreensCss]) lays the
 * All grid out at it too; the ids and names it spells as literals are held to Kotlin's by
 * `DashboardScriptContractTest`, and its own sizes and times are literals in the file.
 */
internal object ScreensScript {
  /** The width and height a screen lays out at in the All grid, a desktop's, before it is scaled to its tile. */
  const val FRAME_WIDTH = 1280
  const val FRAME_HEIGHT = 800

  /** The page's values the script reads, as JSON in its tag's `data-config`: [FRAME_WIDTH], as `frameWidth`. */
  fun config(): JsonObject = buildJsonObject { put("frameWidth", FRAME_WIDTH) }
}

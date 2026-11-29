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

/**
 * The bar's theme button's part of a page's script, `bar.js` ([DashboardAssets]), which the dashboards'
 * ([DashboardScript]) and the proxy's screens page's carry ahead of their own, so the button works the same on every
 * page that has it. It defines `say`, which speaks into the page's live region ([DashboardPage.announcer]), and
 * `showTheme`, offered as `window.dashboardBar`, and owns the button's click.
 */
internal object ThemeScript {
  /** `bar.js`'s text. */
  val JS: String = DashboardAssets.text("bar.js")
}

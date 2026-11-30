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

package io.prometheus.common.dashboard

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.prometheus.common.dashboard.DashboardPage.ANNOUNCER_ID
import io.prometheus.common.dashboard.DashboardPage.COLUMN_GUIDE_ID
import io.prometheus.common.dashboard.DashboardPage.COLUMN_GUIDE_TOGGLE_ID
import io.prometheus.common.dashboard.DashboardPage.COPY_ATTR
import io.prometheus.common.dashboard.DashboardPage.FILTER_PROBLEMS_ID
import io.prometheus.common.dashboard.DashboardPage.FILTER_QUERY_ID
import io.prometheus.common.dashboard.DashboardPage.LOGOUT_ID
import io.prometheus.common.dashboard.DashboardPage.MATCH_COUNT_ATTR
import io.prometheus.common.dashboard.DashboardPage.PROBLEMS_ON
import io.prometheus.common.dashboard.DashboardPage.PROBLEMS_PARAM
import io.prometheus.common.dashboard.DashboardPage.PROXY_PATH_ATTR
import io.prometheus.common.dashboard.DashboardPage.QUERY_PARAM
import io.prometheus.common.dashboard.DashboardPage.SAY_ATTR
import io.prometheus.common.dashboard.DashboardPage.SCRAPE_ID_PREFIX
import io.prometheus.common.dashboard.DashboardPage.SCRAPE_PORT_ATTR
import io.prometheus.common.dashboard.DashboardPage.SCRAPE_RESULT_ID
import io.prometheus.common.dashboard.DashboardPage.SCRAPE_URL_ATTR
import io.prometheus.common.dashboard.DashboardPage.STATUS_ID
import io.prometheus.common.dashboard.DashboardPage.THEME_BUTTON_ID
import io.prometheus.common.dashboard.DashboardPage.THEME_KEY
import io.prometheus.common.dashboard.DashboardPage.TITLE_ATTR
import io.prometheus.common.dashboard.DashboardPage.VIEW_ATTR
import io.prometheus.common.dashboard.DashboardScript.SCREENS_LINK
import io.prometheus.common.dashboard.DashboardScript.SCREENS_SHOWN
import io.prometheus.common.dashboard.DashboardServer.Companion.HX_REQUEST_HEADER
import io.prometheus.proxy.dashboard.ProxyDashboardHtml.SCREENS_LINK_ATTR
import io.prometheus.proxy.dashboard.Screen.Companion.AGENT_ID_PREFIX
import io.prometheus.proxy.dashboard.Screen.Companion.ALL_ID
import io.prometheus.proxy.dashboard.Screen.Companion.PROXY_ID
import io.prometheus.proxy.dashboard.ScreensHtml
import io.prometheus.proxy.dashboard.ScreensHtml.HANDOFF_ID
import io.prometheus.proxy.dashboard.ScreensHtml.MENU_ID
import io.prometheus.proxy.dashboard.ScreensHtml.MORE_ID
import io.prometheus.proxy.dashboard.ScreensHtml.NAV_ID
import io.prometheus.proxy.dashboard.ScreensHtml.NO_MATCH_ID
import io.prometheus.proxy.dashboard.ScreensHtml.SEARCH_ID
import io.prometheus.proxy.dashboard.ScreensHtml.STAGE_ID

/**
 * The Kotlin constants each dashboard script ([DashboardAssets]) spells as a literal: the ids and attributes of the
 * elements its page renders, the header the server reads, a message key, the search's parameters, the scrape-now
 * result's close button's name, the theme's storage key. A script is a file no Kotlin value
 * reaches, so each is listed as the snippet its file spells it in, built from the constant, and a constant renamed in
 * Kotlin alone fails here rather than in a browser.
 */
class DashboardScriptContractTest : StringSpec() {
  // Each script's snippets, every spelling it uses of each constant.
  private val contracts: Map<String, List<String>> =
    mapOf(
      "bar.js" to
        listOf(
          "getElementById('$THEME_BUTTON_ID')",
          "'#$THEME_BUTTON_ID'",
          "getElementById('$ANNOUNCER_ID')",
          "var THEME_KEY = '$THEME_KEY';",
          "{ '$HX_REQUEST_HEADER': 'true' }",
        ),
      "screens.js" to
        listOf(
          "getElementById('$STAGE_ID')",
          "getElementById('$NAV_ID')",
          "'#$NAV_ID a'",
          "getElementById('$HANDOFF_ID')",
          "'#$HANDOFF_ID button'",
          "getElementById('$MORE_ID')",
          "getElementById('$MENU_ID')",
          "'#$MENU_ID'",
          "getElementById('$SEARCH_ID')",
          "getElementById('$NO_MATCH_ID')",
          "var PROXY_ID = '$PROXY_ID';",
          "text === '$ALL_ID'",
          "? '$ALL_ID' :",
          "var AGENT_ID_PREFIX = '$AGENT_ID_PREFIX';",
          "var RELAYED_WORDS = '${ScreensHtml.THROUGH_PROXY}';",
          "var RELAYED_GROUP = '${ScreensHtml.THROUGH_PROXY_GROUP}';",
          "element('span', '${ScreensHtml.RELAY_GLYPH_CLASS}')",
          "$SCREENS_SHOWN:",
          "e.data.$SCREENS_LINK",
        ),
      "dashboard.js" to
        listOf(
          "getElementById('$STATUS_ID')",
          "var TABS = '#${DashboardPage.NAV_ID} a';",
          "\\s$VIEW_ATTR=\"(\\d+)\"",
          "getAttribute('$VIEW_ATTR')",
          "getAttribute('$TITLE_ATTR')",
          "getElementById('$LOGOUT_ID')",
          "e.data.$SCREENS_SHOWN",
          "{ $SCREENS_LINK: screensLink }",
          "closest('a[$SCREENS_LINK_ATTR]')",
          "getAttribute('$SCREENS_LINK_ATTR')",
          "getElementById('$FILTER_QUERY_ID')",
          "evt.target.id !== '$FILTER_QUERY_ID'",
          "getElementById('$FILTER_PROBLEMS_ID')",
          "evt.target.id !== '$FILTER_PROBLEMS_ID'",
          "params.set('$QUERY_PARAM', ",
          "params.set('$PROBLEMS_PARAM', '$PROBLEMS_ON')",
          "querySelector('[$MATCH_COUNT_ATTR]')",
          "getAttribute('$MATCH_COUNT_ATTR')",
          "getAttribute('$PROXY_PATH_ATTR')",
          "getAttribute('$COPY_ATTR')",
          "getElementById('$SCRAPE_RESULT_ID')",
          "closest('#$SCRAPE_RESULT_ID')",
          "'$SCRAPE_ID_PREFIX'.length",
          "getAttribute('$SCRAPE_URL_ATTR')",
          "'div.sr-head[$SAY_ATTR]'",
          "querySelector('[$SAY_ATTR]').getAttribute('$SAY_ATTR')",
          "setAttribute('aria-label', '${ScrapeNowHtml.CLOSE_LABEL}')",
          "close.title = '${ScrapeNowHtml.CLOSE_TITLE}'",
          "var GUIDE_ID = '$COLUMN_GUIDE_ID';",
          "var GUIDE_TOGGLE_ID = '$COLUMN_GUIDE_TOGGLE_ID';",
          "getAttribute('$SCRAPE_PORT_ATTR')",
        ),
    )

  init {
    "every script should have its contract" {
      contracts.keys shouldBe DashboardAssets.FILES.toSet()
    }

    contracts.forEach { (file, snippets) ->
      "$file should spell each Kotlin constant it relies on as Kotlin does" {
        val text = scriptText(file)
        snippets.filterNot { it in text } shouldBe emptyList()
      }
    }
  }
}

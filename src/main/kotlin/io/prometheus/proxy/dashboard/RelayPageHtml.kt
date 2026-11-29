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

import io.prometheus.agent.dashboard.AgentActivityHtml
import io.prometheus.agent.dashboard.AgentDashboardHtml
import io.prometheus.agent.dashboard.AgentDashboardHtml.relayNoticeInner
import io.prometheus.agent.dashboard.AgentLayout
import io.prometheus.agent.dashboard.AgentPathListHtml
import io.prometheus.agent.dashboard.RelayChrome
import io.prometheus.common.dashboard.DashboardLogo.brand
import io.prometheus.common.dashboard.DashboardPage.STATUS_ID
import io.prometheus.common.dashboard.DashboardPage.TITLE_ATTR
import io.prometheus.common.dashboard.DashboardPage.VIEW_ATTR
import io.prometheus.common.dashboard.DashboardPage.announcer
import io.prometheus.common.dashboard.DashboardPage.barEnd
import io.prometheus.common.dashboard.DashboardPage.barTail
import io.prometheus.common.dashboard.DashboardPage.connectionIndicator
import io.prometheus.common.dashboard.DashboardPage.dashboardHead
import io.prometheus.common.dashboard.DashboardPage.renderFilters
import io.prometheus.common.dashboard.DashboardPage.scrapeResultPanel
import io.prometheus.common.dashboard.DashboardPage.tabs
import io.prometheus.common.dashboard.SettingsHtml.SETTINGS_ID
import kotlinx.html.FlowContent
import kotlinx.html.HTML
import kotlinx.html.SPAN
import kotlinx.html.body
import kotlinx.html.div
import kotlinx.html.head
import kotlinx.html.main
import kotlinx.html.script
import kotlinx.html.span
import kotlinx.html.stream.createHTML
import kotlinx.html.unsafe
import io.prometheus.agent.dashboard.AgentView as AgentPageView

/**
 * The markup of a relayed agent's page while the proxy holds none of its state: the page the agent's renderers draw
 * ([AgentDashboardHtml.renderPage]), with each region a push fills left empty, and the frames for such a page.
 *
 * A connected agent's state is kept only while a page of it is open, so the page a reader opens is drawn before its
 * socket has asked the agent for its state: it is this one, and the first frame with a state fills it, region by
 * region, as a push does any page. So it holds every region the view's frames replace, in the same places, and what no
 * push replaces, the search, the column guide, and the Scrape now panel, so they work once the state comes. The live
 * region and the relay's notice sit outside every pushed region, as on the agent's own page.
 */
internal object RelayPageHtml {
  /** The notice of a page whose agent's state hasn't come yet. */
  const val WAITING = "Waiting for the agent's state…"

  /** The notice of a page whose agent's connection to the proxy has ended. */
  const val DISCONNECTED = "The agent is disconnected."

  /** The notice of a page whose agent is connected, but its dashboard relay down. */
  const val UNAVAILABLE = "The agent's dashboard is unavailable."

  /** The notice of a page whose agent's state is larger than the proxy keeps of it. */
  const val TRUNCATED = "Showing part of this agent's state: it's larger than the proxy keeps."

  /** The notice of a page whose launch the proxy no longer holds. */
  const val GONE = "This agent is no longer connected to this proxy."

  /**
   * The page before the agent's state comes: titled and branded with [relay]'s title, saying its notice, its links and
   * socket at [relayBase], and its assets and Log out at [homeBase], the proxy's. With [scrapeNow], the proxy's Scrape
   * now is on, and the panel its results show in is there for a button the state brings.
   */
  fun HTML.renderWaiting(
    relay: RelayChrome,
    view: AgentPageView,
    relayBase: String,
    loginEnabled: Boolean,
    homeBase: String,
    scrapeNow: Boolean,
  ) {
    attributes["lang"] = "en"
    head { dashboardHead(relay.title, homeBase) }
    body {
      attributes["hx-ws:connect"] = "$relayBase/events"
      div("bar") {
        brand(relay.title)
        tabs(AgentLayout.entries, view.layout, relayBase)
        barTail {
          span("bar-right") { emptyStatus(relay.title, oob = false) }
          barEnd(loginEnabled, homeBase)
        }
      }
      announcer()
      div { relayNoticeInner(relay, oob = false) }
      emptyRegions(view, relayBase, scrapeNow)
      script { unsafe { raw(AgentDashboardHtml.RELAY_SCRIPT) } }
    }
  }

  /**
   * A frame for a page with no state to show, stamped with the page's message count, [seq], as every frame is: the
   * status bar, empty but for the socket's indicator, and [relay]'s notice. An empty title, for a launch the proxy no
   * longer holds, leaves the page's own.
   */
  fun statelessFrame(
    relay: RelayChrome,
    seq: Long,
  ): String =
    createHTML().span("bar-right") { emptyStatus(relay.title.ifEmpty { null }, oob = true, seq) } +
      AgentDashboardHtml.relayNoticeMarkup(relay)

  // The status bar with no state: the socket's indicator alone, as the agent's renderers draw it, so a push replaces
  // it in place.
  private fun SPAN.emptyStatus(
    title: String?,
    oob: Boolean,
    seq: Long = 0L,
  ) {
    attributes["id"] = STATUS_ID
    if (oob) {
      attributes["hx-swap-oob"] = "true"
      attributes[VIEW_ATTR] = "$seq"
    }
    title?.also { attributes[TITLE_ATTR] = it }
    connectionIndicator()
  }

  // The view's regions, empty, where AgentDashboardHtml.renderPage draws them, with what no push replaces around them.
  private fun FlowContent.emptyRegions(
    view: AgentPageView,
    relayBase: String,
    scrapeNow: Boolean,
  ) {
    when (view.layout) {
      AgentLayout.PATHS -> {
        if (scrapeNow) scrapeResultPanel(relayBase)
        renderFilters(relayBase, AgentLayout.PATHS, view.filter, AgentPathListHtml.PATH_COLUMNS)
        main("md") {
          div("md-list") { attributes["id"] = AgentDashboardHtml.PATH_LIST_ID }
          div("md-detail") { attributes["id"] = AgentDashboardHtml.DETAIL_ID }
        }
      }

      AgentLayout.CONNECTION -> {
        main { div { attributes["id"] = AgentDashboardHtml.CONNECTION_ID } }
      }

      AgentLayout.ACTIVITY -> {
        main {
          renderFilters(relayBase, AgentLayout.ACTIVITY, view.filter, AgentActivityHtml.COLUMNS)
          div("scroller") { div { attributes["id"] = AgentDashboardHtml.ACTIVITY_ID } }
        }
      }

      AgentLayout.SETTINGS -> {
        main { div { attributes["id"] = SETTINGS_ID } }
      }
    }
  }
}

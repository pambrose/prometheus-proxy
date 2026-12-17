package io.prometheus.proxy.dashboard

import io.prometheus.agent.dashboard.AgentActivityHtml
import io.prometheus.agent.dashboard.AgentDashboardHtml
import io.prometheus.agent.dashboard.AgentLayout
import io.prometheus.agent.dashboard.AgentPathListHtml
import io.prometheus.agent.dashboard.RelayChrome
import io.prometheus.common.dashboard.DashboardPage.STATUS_ID
import io.prometheus.common.dashboard.DashboardPage.TITLE_ATTR
import io.prometheus.common.dashboard.DashboardPage.VIEW_ATTR
import io.prometheus.common.dashboard.DashboardPage.connectionIndicator
import io.prometheus.common.dashboard.DashboardPage.renderFilters
import io.prometheus.common.dashboard.DashboardPage.scrapeResultPanel
import io.prometheus.common.dashboard.SettingsHtml.SETTINGS_ID
import io.prometheus.proxy.relay.RelayCopy
import kotlinx.html.FlowContent
import kotlinx.html.HTML
import kotlinx.html.SPAN
import kotlinx.html.div
import kotlinx.html.main
import kotlinx.html.span
import kotlinx.html.stream.createHTML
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

  /**
   * The notice of a page whose agent's connection has ended, and whose state the proxy let go of to make room for other
   * agents' within `proxy.dashboard.agentScreensMaxMBytes`.
   */
  const val RELEASED = "The agent is disconnected, and the proxy let go of its state to make room for other agents'."

  /** The notice of a page whose agent is connected, but its dashboard relay down. */
  const val UNAVAILABLE = "The agent's dashboard is unavailable."

  /**
   * The notice of a page whose agent's state is larger than the proxy keeps of one agent's, or holds a path the proxy
   * refuses, as one past `proxy.internal.maxPathLength`, which the notice names too, since a path too long is no state
   * too large.
   */
  const val TRUNCATED =
    "Showing part of this agent's state: it's larger than the proxy keeps, or names a path the proxy refuses."

  /**
   * The notice of a page whose agent's state is held in part because the proxy's room for every agent's state,
   * `proxy.dashboard.agentScreensMaxMBytes`, is full, though the proxy would keep the whole of this one's.
   */
  const val ROOM_FULL = "Showing part of this agent's state: the proxy's room for agents' states is full."

  /**
   * The notice of a page whose agent is sending its whole state again, shown as it comes in place of the state the
   * proxy let go of for its room, which may be whole once the agent has sent all of it.
   */
  const val RESENDING = "Showing part of this agent's state while the agent sends all of it again."

  /** The notice of a page whose launch the proxy no longer holds. */
  const val GONE = "This agent is no longer connected to this proxy."

  /** The notice of a page whose agent's state the proxy holds only part of, for the reason [partial] gives. */
  fun noticeOf(partial: RelayCopy.Partial): String =
    when (partial) {
      RelayCopy.Partial.TOO_LARGE -> TRUNCATED
      RelayCopy.Partial.TOTAL_FULL -> ROOM_FULL
      RelayCopy.Partial.RESENDING -> RESENDING
    }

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
    with(AgentDashboardHtml) {
      pageShell(
        name = relay.title,
        title = relay.title,
        layout = view.layout,
        routeBase = relayBase,
        loginEnabled = loginEnabled,
        homeBase = homeBase,
        relay = relay,
        status = { emptyStatus(relay.title, oob = false) },
      ) { emptyRegions(view, relayBase, scrapeNow) }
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

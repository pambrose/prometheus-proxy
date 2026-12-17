package io.prometheus.agent.dashboard

import io.prometheus.agent.AgentActivityEntry
import io.prometheus.agent.dashboard.AgentDashboardHtml.renderPage
import io.prometheus.common.dashboard.RowFilter
import io.prometheus.common.dashboard.Setting
import io.prometheus.common.dashboard.SettingsGroup
import kotlinx.html.html
import kotlinx.html.stream.createHTML
import kotlin.time.Duration.Companion.minutes

/**
 * Shared builders for the agent dashboard's markup specs, `AgentDashboardHtmlTest` and `AgentPathListHtmlTest`, and
 * for the proxy's `DashboardScriptTest`: an agent's snapshot, and the page a view of one renders. Every parameter has
 * a plausible default, so a spec names only what it checks.
 */
internal object AgentDashboardFixtures {
  /** A snapshot of agent-7, connected to one proxy, with [paths], its [activity], and a group of settings. */
  fun snapshot(
    paths: List<AgentPathView> = [],
    connection: ConnectionView = ConnectionView(ConnectionState.CONNECTED, [EndpointView("proxy:50051", true)]),
    scrapeNow: Boolean = true,
    activity: List<AgentActivityEntry> = [],
  ) = AgentSnapshot(
    agentName = "agent-7",
    agentId = "12",
    launchId = "launch-1",
    uptime = 5.minutes,
    backlog = 0,
    connection = connection,
    paths = paths,
    discovery = null,
    settings = [SettingsGroup("Scraping", [Setting("Scrape timeout", "15s"), Setting("Trust store", "<JDK default>")])],
    pathHistorySize = 5,
    scrapeNowEnabled = scrapeNow,
    activity = activity,
    activityChangeCount = activity.size.toLong(),
  )

  /**
   * The agent's own page of [snapshot] at `/dashboard`, showing [layout] with [selected] selected, its list or table
   * filtered by [filter].
   */
  fun page(
    snapshot: AgentSnapshot,
    selected: String? = null,
    layout: AgentLayout = AgentLayout.PATHS,
    filter: RowFilter = RowFilter.NONE,
  ) = createHTML().html { renderPage(snapshot, AgentView(layout, selected, filter = filter), "/dashboard") }
}

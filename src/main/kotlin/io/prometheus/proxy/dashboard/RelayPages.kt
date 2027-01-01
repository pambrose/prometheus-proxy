package io.prometheus.proxy.dashboard

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.html.respondHtml
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.prometheus.agent.dashboard.AgentDashboardHtml
import io.prometheus.agent.dashboard.AgentDashboardHtml.SELECTION_SEGMENT
import io.prometheus.agent.dashboard.AgentFrameSent
import io.prometheus.agent.dashboard.AgentLayout
import io.prometheus.agent.dashboard.AgentSnapshot
import io.prometheus.agent.dashboard.RelayChrome
import io.prometheus.agent.dashboard.agentViewOf
import io.prometheus.common.AgentValues.segmentProblem
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.dashboard.DashboardFrame
import io.prometheus.common.dashboard.DashboardServer
import io.prometheus.common.dashboard.DashboardServer.Companion.SESSION_SEGMENT
import io.prometheus.common.dashboard.RowFilter
import io.prometheus.common.dashboard.ScrapeNowLimits
import io.prometheus.common.dashboard.ScrapeNowResult
import io.prometheus.common.dashboard.href
import io.prometheus.common.dashboard.scrapeNowRoute
import io.prometheus.proxy.ProxyPathManager
import io.prometheus.proxy.relay.AgentRelayRegistry
import io.prometheus.proxy.relay.LAUNCH_ID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.html.HTML
import io.prometheus.agent.dashboard.AgentView as AgentPageView

/**
 * The relayed agents' pages on the proxy's dashboard, at `<base>/agent-dashboard/<launch>`: each agent's four views, a
 * selected path's, the session check, Scrape now, and the page's socket, drawn from what [registry] holds of the agent
 * with the agent dashboard's renderers. They share what the proxy's dashboard server gives its own pages: the login,
 * the Origin and Host checks, `pageGuard` on every action, framing, the session cap, and the versioned assets, which,
 * with Log out, are at the proxy's base, while the links and the socket are at the agent's.
 *
 * A page says when the agent is disconnected or its relay down, and when the state it shows is from, and before the
 * first state comes, that it's waiting for it ([RelayPageHtml]). An agent's change pushes only to its own pages
 * ([targetedChanges]), and a page's socket is what has the agent send its state ([viewsChanged]).
 *
 * @param scrapeNowEnabled `proxy.dashboard.scrapeNowEnabled`: off, the scrape route isn't served, and no page has the
 *   button, whatever the agent allows
 */
internal class RelayPages(
  private val registry: AgentRelayRegistry,
  private val scrapeNowEnabled: Boolean,
) {
  // Apart from the proxy's own button's, so a slow agent can't starve that, each agent's scrapes counted on their own,
  // so one agent's never refuse another's, and keyed by launch and path, so one agent's cooldown never holds another's.
  private val limits = ScrapeNowLimits()

  /**
   * The agents that changed, each picking its own pages alone ([LaunchPages]), equal for the same agent, so the server,
   * which gathers a burst's changes, pushes an agent sending changes in a loop to its pages no more often than the
   * proxy's own are (December 4 audit, #2).
   */
  val targetedChanges: Flow<(ProxyPageView) -> Boolean> = registry.changes.map(::LaunchPages)

  /** The page a socket of [parameters]' route shows before it says: an agent's, on a relayed page's route. */
  fun initialView(parameters: Parameters): RelayView? = socketLaunch(parameters)?.let { RelayView(it, null) }

  /** What a browser's [message] on a relayed page's socket, of [parameters]' route, says the page shows. */
  fun parseView(
    message: String,
    parameters: Parameters,
  ): RelayView? = socketLaunch(parameters)?.let { RelayView(it, agentViewOf(message)) }

  /** Has the registry watch each agent whose page has an open socket, as many times as it has, and no other. */
  fun viewsChanged(views: List<ProxyPageView?>) =
    registry.viewers(views.filterIsInstance<RelayView>().groupingBy { it.launch }.eachCount())

  /** The relayed pages' routes, under [server]'s base; the socket's is the site's event path ([eventPath]). */
  fun Route.relayRoutes(server: DashboardServer<ProxyPageView, ProxySnapshot, ProxyFrameSent>) {
    val routeBase = server.routeBase
    val loginEnabled = server.loginEnabled
    val relayRoute = relayBase(routeBase, "{$LAUNCH_PARAM}")
    for (layout in AgentLayout.entries) {
      // The filter is in the URL, so a filtered view can be bookmarked or shared, as on the agent's own dashboard.
      get(layout.href(relayRoute)) {
        val view = AgentPageView(layout, filter = RowFilter.of(call.request.queryParameters))
        call.respondPage(view, routeBase, loginEnabled)
      }
    }
    // As on the agent's own: a row click is an htmx swap and wants the detail pane alone, and a full navigation to the
    // same URL, a reload or a shared link, the whole page with the path selected.
    get("$relayRoute/$SELECTION_SEGMENT/{path}") {
      val path = call.pathParameters["path"]
      if (DashboardServer.isHtmxSwap(call.request)) {
        call.respondDetail(path)
      } else {
        val view = AgentPageView(selectedPath = path, filter = RowFilter.of(call.request.queryParameters))
        call.respondPage(view, routeBase, loginEnabled)
      }
    }
    // Whether the page may still use the dashboard, asked as its socket closes: the login check answers first.
    get("$relayRoute/$SESSION_SEGMENT") { call.respond(HttpStatusCode.NoContent) }
    if (scrapeNowEnabled) {
      scrapeNowRoute(server, "$relayRoute/scrape") { call, path, client ->
        scrape(call.pathParameters[LAUNCH_PARAM].orEmpty(), path, client)
      }
    }
  }

  /** The route of a relayed page's socket, under [routeBase]. */
  fun eventPath(routeBase: String) = "${relayBase(routeBase, "{$LAUNCH_PARAM}")}/events"

  /**
   * The frame for a relayed page showing [view], or none, an empty one, when neither the agent's state, its title, nor
   * the page's view has changed since the frame [sent] records: an agent's frames come from the registry's version of
   * its page, so the proxy's own pushes, at their cadence, redraw no agent page whose agent sent nothing. The title is
   * compared too, since another agent of the same name connecting changes it, with the tiebreaker, without a new
   * version of this one's page.
   */
  fun frame(
    view: RelayView,
    sent: ProxyFrameSent?,
    routeBase: String,
  ): DashboardFrame<ProxyFrameSent> {
    val page = registry.page(view.launch)
    val before = sent as? RelaySent
    if (before?.shows(page, view.agent) == true)
      return DashboardFrame("", sent)
    val seq = view.agent?.seq ?: 0L
    val snapshot = page?.snapshot
    val relayBase = relayBase(routeBase, view.launch)
    val frame: DashboardFrame<AgentFrameSent> =
      when {
        page == null -> DashboardFrame(RelayPageHtml.statelessFrame(RelayChrome("", RelayPageHtml.GONE), seq))
        snapshot == null -> DashboardFrame(RelayPageHtml.statelessFrame(chromeOf(page), seq))
        else -> AgentDashboardHtml.agentFrame(shown(snapshot), view.agent, before?.agent, relayBase, chromeOf(page))
      }
    return DashboardFrame(frame.text, RelaySent(page?.version, page?.title, view.agent, frame.sent))
  }

  /**
   * [launch]'s [page], showing [view], with its links and socket at its relay base under [routeBase], and its assets
   * and Log out at [routeBase]: the agent's renderers draw it, or, before the agent's state comes, [RelayPageHtml].
   */
  fun HTML.renderRelayPage(
    page: AgentRelayRegistry.Page,
    launch: String,
    view: AgentPageView,
    routeBase: String,
    loginEnabled: Boolean,
  ) {
    val relayBase = relayBase(routeBase, launch)
    val snapshot = page.snapshot
    if (snapshot == null)
      with(RelayPageHtml) { renderWaiting(chromeOf(page), view, relayBase, loginEnabled, routeBase, scrapeNowEnabled) }
    else
      with(AgentDashboardHtml) { renderPage(shown(snapshot), view, relayBase, loginEnabled, routeBase, chromeOf(page)) }
  }

  /**
   * Has [launch]'s agent scrape [path] for a browser at [client], within this dashboard's limits for relayed scrapes,
   * each agent's counted on their own. A launch ID that can't be one is refused as unknown, and one whose agent the
   * registry can't ask now is refused by it, saying why, without spending the path's cooldown.
   *
   * The registry says why it can't ask the agent without sending anything ([AgentRelayRegistry.scrapeNowRefusal]), so
   * a relay that comes up after it says so leaves the viewer one refusal to retry: every scrape that reaches the agent
   * goes through the limits and the log. Had the registry been asked to send the scrape, as it was, the relay coming up
   * in between had it sent past both (December 16 review, #21).
   */
  suspend fun scrape(
    launch: String,
    path: String,
    client: String,
  ): ScrapeNowResult {
    // One leading slash dropped, as the agent drops it, so "/orders" and "orders" share a cooldown. No path an agent
    // knows has a slash left after that (AgentValues.segmentProblem), so one that does is refused as the agent refuses
    // it, before the limits and the log: "//orders" had a cooldown apart from orders', and the log named it.
    val key = ProxyPathManager.pathKey(path)
    if (!LAUNCH_ID.matches(launch))
      return ScrapeNowResult.Refused(HttpStatusCode.NotFound, "No such agent")
    if (segmentProblem(key) != null)
      return ScrapeNowResult.Refused(
        HttpStatusCode.NotFound,
        "/${ProxyPathManager.shownPath(key)} isn't configured, discovered, or registered",
      )
    return registry.scrapeNowRefusal(launch)
      ?: scrapeWithinLimits(launch, key, client).also { logScrape(launch, key, client, it) }
  }

  // The proxy's record of a scrape it relayed, beside the agent's own, which a hostile agent could leave out or forge
  // (December 4 audit, #23).
  private fun logScrape(
    launch: String,
    key: String,
    client: String,
    result: ScrapeNowResult,
  ) {
    logger.info {
      val outcome =
        when (result) {
          is ScrapeNowResult.Done -> {
            val summary = result.summary
            "${summary.statusCode.value} ${shownValue(summary.outcome)} in ${summary.durationMillis} ms"
          }

          is ScrapeNowResult.Refused -> {
            "refused, ${result.status.value} ${shownValue(result.reason)}"
          }
        }
      "Relayed dashboard scrape of /${ProxyPathManager.shownPath(key)} on launch $launch from $client: $outcome"
    }
  }

  // Has [launch]'s agent scrape the path keyed [key], unless the agent has the most at once running from these pages,
  // or the path was scraped from them under its launch within the cooldown. A request the registry refuses unsent, as
  // when the relay went down since the page asked, gives the cooldown back, which only a scrape that happened spends.
  private suspend fun scrapeWithinLimits(
    launch: String,
    key: String,
    client: String,
  ): ScrapeNowResult {
    val limited = "$launch/$key"
    return limits.within(limited, ProxyPathManager.shownPath(key), group = launch) {
      registry.scrapeNow(launch, key, client, unsent = { limits.giveBack(limited) })
    }
  }

  // What a relayed page's last frame recorded: the registry's version of its agent's page and the page's title, both
  // null for a launch it no longer held, the page's view, and what the agent's renderers kept of the frame
  // (AgentDashboardHtml.agentFrame).
  private class RelaySent(
    val version: Long?,
    val title: String?,
    val view: AgentPageView?,
    val agent: AgentFrameSent?,
  ) : ProxyFrameSent {
    // Whether the page already shows the registry's [page], as its title was then, as [view] has it.
    fun shows(
      page: AgentRelayRegistry.Page?,
      view: AgentPageView?,
    ) = version == page?.version && title == page?.title && this.view == view
  }

  // The page of the launch the call's route names, or a 404 for one the registry doesn't hold or that can't be one.
  private suspend fun RoutingCall.respondPage(
    view: AgentPageView,
    routeBase: String,
    loginEnabled: Boolean,
  ) {
    val launch = routeLaunch() ?: return respondNotFound()
    val page = registry.page(launch) ?: return respondNotFound()
    respondHtml { renderRelayPage(page, launch, view, routeBase, loginEnabled) }
  }

  // The detail pane of [path] for a row click, or, with no state to draw it from, a 204, which htmx swaps nothing for.
  private suspend fun RoutingCall.respondDetail(path: String?) {
    val page = routeLaunch()?.let(registry::page) ?: return respondNotFound()
    val snapshot = page.snapshot
    if (snapshot == null)
      respond(HttpStatusCode.NoContent)
    else
      respondText(AgentDashboardHtml.detailFragment(shown(snapshot), path), ContentType.Text.Html)
  }

  // The launch the call's route names, or null for one that can't be a launch ID, which no request takes further.
  private fun RoutingCall.routeLaunch(): String? = pathParameters[LAUNCH_PARAM]?.takeIf { LAUNCH_ID.matches(it) }

  private suspend fun RoutingCall.respondNotFound() =
    respondText("Not found", ContentType.Text.Plain, HttpStatusCode.NotFound)

  // The agent's state as the proxy shows it: its Scrape now buttons only while the proxy's Scrape now is on too.
  private fun shown(snapshot: AgentSnapshot): AgentSnapshot =
    if (scrapeNowEnabled) snapshot else snapshot.copy(scrapeNowEnabled = false)

  // The page's title, the tab's, and what the relay has to say: that the agent is disconnected, and its state let go
  // of for room, or its relay down, and when the state shown is from, that its state hasn't come yet, or that it shows
  // only part of the state, and why.
  private fun chromeOf(page: AgentRelayRegistry.Page): RelayChrome {
    // A relay that's up has its agent connected.
    val stale = !page.relayUp
    val notice =
      when {
        !page.connected && page.released -> RelayPageHtml.RELEASED
        !page.connected -> RelayPageHtml.DISCONNECTED
        !page.relayUp -> RelayPageHtml.UNAVAILABLE
        page.snapshot == null -> RelayPageHtml.WAITING
        else -> page.partial?.let(RelayPageHtml::noticeOf)
      }
    val since = page.stateAt.takeIf { stale && page.snapshot != null }
    return RelayChrome(page.title, notice, since)
  }

  // The launch a relayed page's socket names in its route, or empty for one that can't be a launch ID, which names no
  // agent the registry holds; null for a socket of the proxy's own pages.
  private fun socketLaunch(parameters: Parameters): String? =
    parameters[LAUNCH_PARAM]?.let { if (LAUNCH_ID.matches(it)) it else "" }

  // Picks the relayed pages of [launch]'s agent. Equal for the same launch, so a burst of its changes pushes once.
  private data class LaunchPages(
    val launch: String,
  ) : (ProxyPageView) -> Boolean {
    override fun invoke(view: ProxyPageView) = view is RelayView && view.launch == launch
  }

  companion object {
    private val logger = logger {}

    /** The base of [launch]'s pages under [routeBase], the dashboard's. */
    fun relayBase(
      routeBase: String,
      launch: String,
    ) = "$routeBase/$RELAY_SEGMENT/$launch"

    /** The route segment the relayed agents' pages follow: `<base>/agent-dashboard/<launch>`. */
    const val RELAY_SEGMENT = "agent-dashboard"

    /** The route parameter that names a relayed page's agent, by its launch ID. */
    const val LAUNCH_PARAM = "launch"
  }
}

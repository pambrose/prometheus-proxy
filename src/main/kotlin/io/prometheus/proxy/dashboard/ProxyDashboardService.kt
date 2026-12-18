package io.prometheus.proxy.dashboard

import com.pambrose.common.util.hostInfo
import io.prometheus.common.MetricBuilders.metricLabel
import io.ktor.http.CacheControl
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.content.CachingOptions
import io.ktor.server.html.respondHtml
import io.ktor.server.plugins.cachingheaders.caching
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.prometheus.Proxy
import io.prometheus.common.dashboard.DashboardFrame
import io.prometheus.common.dashboard.DashboardLogin
import io.prometheus.common.dashboard.DashboardMessage
import io.prometheus.common.dashboard.DashboardServer
import io.prometheus.common.dashboard.DashboardService
import io.prometheus.common.dashboard.DashboardSettings
import io.prometheus.common.dashboard.DashboardSite
import io.prometheus.common.dashboard.href
import io.prometheus.proxy.ProxyEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlin.time.Duration.Companion.seconds
import io.prometheus.common.dashboard.RowFilter
import io.prometheus.common.dashboard.ActivityTable
import io.prometheus.common.dashboard.SettingsShown
import io.prometheus.common.dashboard.PathTableShown
import io.prometheus.common.dashboard.RegionShown
import io.prometheus.common.dashboard.scrapeNowRoute

/**
 * Operational dashboard, served from its own Ktor server on its own port ([DashboardServer], which every dashboard's
 * login, guards, assets, sessions, and push loop come from). It reads the proxy's state and changes none of it; its one
 * action, scrape-now ([ScrapeNow]), scrapes a path as Prometheus would.
 *
 * Deliberately **not** the admin port: that one is a Jetty servlet container created inside
 * `common-utils`, whose only extension point is a `path -> Servlet` map — Ktor routing, the HTML DSL,
 * and WebSockets cannot attach to it. Deliberately **not** the scrape port either: that is
 * Prometheus-facing, and mixing an operator surface into it would put the dashboard on a listener that must
 * stay predictable.
 *
 * A separate port also means the dashboard can be firewalled independently of `/ping` and `/healthcheck`,
 * which Kubernetes probes target on the admin port.
 *
 * ### How updates reach the browser
 *
 * The server's one shared push loop wakes on either a topology [io.prometheus.proxy.ProxyEvent] or a timer tick,
 * collects a single [ProxySnapshot], and fans the same rendered fragments out to every connected session. An Activity
 * page is sent its table only when the feed or the page's filter has changed since the last one it was sent (see
 * [ActivityTable]).
 *
 * **Scrape completions deliberately do not wake it.** They arrive at scrape rate — tens per second on a
 * busy proxy — and waking on each would run a snapshot collect that often, taking the same path-map
 * monitor every scrape request takes and defeating the decoupling this service is built around. Scrape
 * history is a drifting value, so the timer covers it, for the same reason backlog depths and eviction
 * countdowns are timer-driven.
 *
 * ### Relayed agents' pages
 *
 * With `proxy.dashboard.agentScreens` on, it also serves each relayed agent's dashboard at
 * `<base>/agent-dashboard/<launch>` ([RelayPages]), drawn from what the proxy holds of the agent's state with the agent
 * dashboard's renderers, behind the same login and guards. An agent's change pushes at once to that agent's pages
 * alone, and the proxy's own pushes send a relayed page nothing unless its agent's state or its view changed. A
 * relayed page's open socket is what has the agent send its state.
 *
 * ### Exposure
 *
 * With `proxy.dashboard.password` set, every request needs a session from the login page, or, from a script, the
 * login, `proxy.dashboard.username` (default `admin`) and that password, as HTTP Basic Auth. Without a password, the
 * default, the port has no authentication. See [DashboardServer] for what is bounded either way. The listen address is
 * `proxy.dashboard.host`; binding it to a private address is what keeps the page private.
 */
internal class ProxyDashboardService(
  private val proxy: Proxy,
  dashboardHost: String,
  dashboardPort: Int,
  dashboardPath: String,
  // The login every request must carry, from proxy.dashboard.username and password, once a password is set; null, the
  // default, leaves the dashboard open.
  login: DashboardLogin? = null,
) : DashboardService<ProxyPageView, ProxySnapshot>() {
  private val dashboardConfig = proxy.proxyConfigVals.dashboard

  // Null unless proxy.dashboard.scrapeNowEnabled, which leaves the route unregistered, so it answers 404.
  private val scrapeNow = if (dashboardConfig.scrapeNowEnabled) ScrapeNow(proxy) else null

  // Read at the first collect, once the proxy's services are built, and kept: no setting changes while it runs.
  private val settings by lazy { ProxySettings.of(proxy) }

  // The screens /screens shows beside the dashboard, proxy.dashboard.screens, checked at startup.
  private val screens = proxy.options.dashboardScreens

  // Whether the agents' dashboards are served through their connections, proxy.dashboard.agentScreens: off, none of
  // their pages, nor their sockets, nor the screens page's agent list, is routed, so each answers 404.
  private val agentScreens = proxy.options.dashboardAgentScreens

  // Whether /screens is served, with screens listed or agent screens on. Without it, /screens answers 404 and the bar
  // has no link to it.
  private val hasScreensPage = proxy.options.hasScreensPage

  // The relayed agents' pages, at <base>/agent-dashboard/<launch>, with Scrape now while the proxy's is on.
  private val relayPages = RelayPages(proxy.relayRegistry, dashboardConfig.scrapeNowEnabled)

  private val site =
    object : DashboardSite<ProxyPageView, ProxySnapshot, ProxyFrameSent> {
      // Topology changes wake the loop; scrape completions do not -- see the class KDoc.
      override val changes: Flow<Any?> = proxy.eventBus.flow.filter { it !is ProxyEvent.ScrapeCompleted }

      override val outsidePages: Set<String> = if (hasScreensPage) [SCREENS_PATH] else []

      // The screens page holds the dashboard as well as the other screens, so the root leads there while it's served.
      override val home = if (hasScreensPage) SCREENS_PATH else null

      override suspend fun collect(): ProxySnapshot = ProxySnapshot.collect(proxy, settings)

      // The base's socket, the proxy's own pages', and with agent screens on, each relayed agent's page's. It reads
      // server, declared below, which works because DashboardServer reads eventPaths only at start(), once built.
      override val eventPaths: List<String>
        get() = if (agentScreens) [relayPages.eventPath(server.routeBase)] else []

      // The screens page's poll of its agent list, which its script sends every few seconds while the page is open, so
      // a page left open doesn't keep its login from going idle. It reads server, as eventPaths does, once built.
      override val quietPaths: Set<String> by lazy {
        if (agentScreens) [ScreensHtml.agentListPath(server.routeBase)] else []
      }

      // A page of the proxy's own shows nothing until its first message says what; a relayed agent's page shows its
      // agent's, named by its route.
      override fun initialView(parameters: Parameters): ProxyPageView? = relayPages.initialView(parameters)

      override fun parseView(
        message: String,
        parameters: Parameters,
      ): ProxyPageView =
        relayPages.parseView(message, parameters)
          ?: ProxyView(
            parseLayout(message),
            DashboardMessage.selection(message),
            DashboardMessage.seq(message),
            RowFilter.fromMessage(message),
          )

      override fun unstamped(view: ProxyPageView): Any = view.unstamped()

      override fun frame(
        snapshot: ProxySnapshot,
        view: ProxyPageView?,
        sent: ProxyFrameSent?,
        routeBase: String,
      ): DashboardFrame<ProxyFrameSent> =
        when (view) {
          is RelayView -> relayPages.frame(view, sent, routeBase)
          is ProxyView, null -> proxyFrame(snapshot, view, sent, routeBase)
        }

      // Every push of the proxy's own goes to every page; an agent's change goes at once to that agent's pages alone.
      override val targetedChanges: Flow<(ProxyPageView) -> Boolean> = relayPages.targetedChanges

      // The relayed pages with an open socket are what has their agents send their state.
      override fun viewsChanged(views: List<ProxyPageView?>) = relayPages.viewsChanged(views)

      override fun Route.pages(server: DashboardServer<ProxyPageView, ProxySnapshot, ProxyFrameSent>) {
        pageRoutes(server)
        if (agentScreens) with(relayPages) { relayRoutes(server) }
      }
    }

  // Typed, since the site's event paths read its route base.
  override val server: DashboardServer<ProxyPageView, ProxySnapshot, ProxyFrameSent> =
    DashboardServer(
      DashboardSettings(
        role = "proxy",
        host = dashboardHost,
        port = dashboardPort,
        path = dashboardPath,
        refreshInterval = dashboardConfig.refreshIntervalSecs.seconds,
        maxSessions = dashboardConfig.maxSessions,
        allowedOrigins = dashboardConfig.allowedOrigins,
        allowedHosts = proxy.options.dashboardAllowedHosts,
        framing = proxy.options.dashboardFraming,
        login = login,
        loginHeading = LOGIN_HEADING,
        icons = LinkIcon.entries.associate { it.fileName to it.resource },
        trustedProxies = proxy.options.dashboardTrustedProxies,
      ),
      site,
      onRefusal = { refusal -> proxy.metrics { dashboardRefusalCount.labelValues(refusal.metricLabel).inc() } },
    ) { outcome -> proxy.metrics { dashboardLoginCount.labelValues(outcome.metricLabel).inc() } }

  // The proxy's pages: the four layouts, an agent's detail, scrape-now, and the screens page.
  private fun Route.pageRoutes(server: DashboardServer<ProxyPageView, ProxySnapshot, ProxyFrameSent>) {
    val routeBase = server.routeBase
    val loginEnabled = server.loginEnabled
    if (hasScreensPage)
      screensRoutes(server)
    get(server.basePath) {
      val snapshot = server.snapshots.recent()
      call.respondHtml {
        with(ProxyDashboardHtml) {
          renderPage(snapshot, null, routeBase, DashboardLayout.AGENT, loginEnabled = loginEnabled)
        }
      }
    }

    // A real page rather than a fragment: switching layout is a navigation, so the browser gets a
    // fresh document whose region ids match the layout it is now showing.
    // The filter is in the URL, so a filtered view can be bookmarked or shared; the page sends it back over the
    // socket, which is what keeps the pushed table filtered.
    for (layout in DashboardLayout.entries.filter { it.segment.isNotEmpty() }) {
      get(layout.href(routeBase)) {
        val snapshot = server.snapshots.recent()
        val filter = RowFilter.of(call.request.queryParameters)
        call.respondHtml {
          with(ProxyDashboardHtml) { renderPage(snapshot, null, routeBase, layout, filter, loginEnabled) }
        }
      }
    }

    get("$routeBase/agents/{agentId}") {
      // The route's, never a query's: call.parameters gives a query's value of the same name first.
      val agentId = call.pathParameters["agentId"]
      val snapshot = server.snapshots.recent()
      // hx-push-url makes this URL the address bar's, so it must survive a reload or a shared link.
      // A row click is an htmx swap and wants just the detail fragment; a full navigation to the same
      // URL wants the whole dashboard with the agent selected. htmx marks its own requests with
      // HX-Request -- except a history-restore, which fetches the full URL expecting a full page.
      if (DashboardServer.isHtmxSwap(call.request))
        call.respondText(
          ProxyDashboardHtml.detailFragment(snapshot, agentId),
          ContentType.Text.Html,
          HttpStatusCode.OK,
        )
      else
        call.respondHtml {
          with(ProxyDashboardHtml) {
            renderPage(snapshot, agentId, routeBase, DashboardLayout.AGENT, loginEnabled = loginEnabled)
          }
        }
    }

    scrapeNow?.also { scrapes ->
      scrapeNowRoute(server, "$routeBase/scrape") { _, path, client -> scrapes.scrape(path, client) }
    }
  }

  // The screens page, outside the base, while it's served; otherwise left unrouted, so it answers 404. A page of its
  // own, which nothing pushes to, rendered from what startup settled, the screens and the proxy's name, as its bar
  // gives it, without collecting a snapshot, and with agent screens on, the agents connected now. With agent screens
  // on, the agent list its script polls for agents that connect later, and for the gone agents' launches the proxy
  // still keeps, whose tabs a page may keep, behind the login, which doesn't count it as a request (quietPaths), and
  // never cached, so each poll reads the registry.
  private fun Route.screensRoutes(server: DashboardServer<ProxyPageView, ProxySnapshot, ProxyFrameSent>) {
    val routeBase = server.routeBase
    val proxyName by lazy { ProxySnapshot.dashboardName(hostInfo.hostName, proxy.scrapePort) }
    get(SCREENS_PATH) {
      val agents = if (agentScreens) proxy.relayRegistry.tabs() else []
      val page = ScreensHtml.Page(proxyName, routeBase, screens, server.loginEnabled, agents, agentScreens)
      call.respondHtml { with(ScreensHtml) { renderScreens(page) } }
    }
    if (agentScreens)
      route(ScreensHtml.agentListPath(routeBase)) {
        install(server.pageGuard)
        get {
          call.caching = CachingOptions(CacheControl.NoStore(null))
          val tabs = proxy.relayRegistry.tabs(withKept = true)
          call.respondText(ScreensHtml.agentList(tabs, routeBase), ContentType.Application.Json)
        }
      }
  }

  companion object {
    /** The login page's heading, under the logo and the product's name. */
    internal const val LOGIN_HEADING = "Proxy Dashboard"

    /**
     * The path of the screens page, outside the dashboard's base, served while `proxy.dashboard.screens` lists any or
     * `proxy.dashboard.agentScreens` is on.
     */
    internal const val SCREENS_PATH = "/screens"

    /**
     * Reads `{"layout": "PATH"}` from a session message, defaulting to [DashboardLayout.AGENT], what the page served
     * before layouts existed (see [DashboardMessage.layout]).
     */
    internal fun parseLayout(text: String): DashboardLayout =
      DashboardMessage.layout(text, DashboardLayout.entries, DashboardLayout.AGENT)

    /**
     * The frame for a page of the proxy's own showing [view], or nothing yet when it is null, given what the last frame
     * sent to the page kept, [sent].
     */
    internal fun proxyFrame(
      snapshot: ProxySnapshot,
      view: ProxyView?,
      sent: ProxyFrameSent?,
      routeBase: String,
    ): DashboardFrame<ProxyFrameSent> {
      val seq = view?.seq ?: 0L
      val filter = view?.filter ?: RowFilter.NONE
      // The Paths table goes only when it differs from the one the page shows, or the page has sent a message since,
      // see PathTableShown; the Activity table likewise, see ActivityTable; and the settings only to a page not yet
      // sent them, see SettingsShown. For another layout the flag changes nothing.
      val pathTable =
        if (view?.layout == DashboardLayout.PATH) PathTableHtml.pathTableMarkup(snapshot, filter) else null
      val shown =
        pathTable?.let { ProxyFrameSent.PathTable(PathTableShown.of(seq, it)) }
          ?: shownRegion(snapshot, view?.layout, seq, filter)?.let { ProxyFrameSent.Region(it) }
      val text =
        ProxyDashboardHtml.pushFragment(
          snapshot,
          view?.selectedId,
          routeBase,
          view?.layout,
          seq,
          filter,
          changed = shown != sent,
          pathTable = pathTable,
        )
      return DashboardFrame(text, shown)
    }

    /**
     * What a push for [layout] keeps for the next to compare with (DashboardFrame.sent): the Activity table it renders
     * from [snapshot], that the Settings view was sent its settings, or null for a layout with neither. The Paths view
     * keeps its table itself ([PathTableShown]), which proxyFrame renders once, to compare and to send.
     */
    internal fun shownRegion(
      snapshot: ProxySnapshot,
      layout: DashboardLayout?,
      seq: Long,
      filter: RowFilter,
    ): RegionShown? =
      when (layout) {
        DashboardLayout.ACTIVITY -> ActivityTable(snapshot.activityChangeCount, seq, filter)
        DashboardLayout.SETTINGS -> SettingsShown(seq)
        else -> null
      }
  }
}

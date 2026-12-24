package io.prometheus.agent.dashboard

import io.ktor.http.encodeURLPathPart
import io.prometheus.agent.AgentPathManager.RegistrationFailure
import io.prometheus.agent.dashboard.AgentActivityHtml.activityTable
import io.prometheus.agent.dashboard.AgentActivityHtml.renderActivity
import io.prometheus.agent.dashboard.AgentScrapesHtml.recentScrapes
import io.prometheus.common.dashboard.ActivityTable
import io.prometheus.common.dashboard.DashboardFrame
import io.prometheus.common.dashboard.DashboardLogo.brand
import io.prometheus.common.dashboard.DashboardPage
import io.prometheus.common.dashboard.DashboardPage.DASH
import io.prometheus.common.dashboard.DashboardPage.STATUS_ID
import io.prometheus.common.dashboard.DashboardPage.TITLE_ATTR
import io.prometheus.common.dashboard.DashboardPage.VIEW_ATTR
import io.prometheus.common.dashboard.DashboardPage.announcer
import io.prometheus.common.dashboard.DashboardPage.barEnd
import io.prometheus.common.dashboard.DashboardPage.barTail
import io.prometheus.common.dashboard.DashboardPage.connectionIndicator
import io.prometheus.common.dashboard.DashboardPage.dashboardHead
import io.prometheus.common.dashboard.DashboardPage.humanize
import io.prometheus.common.dashboard.DashboardPage.pageTitle
import io.prometheus.common.dashboard.DashboardPage.renderFilters
import io.prometheus.common.dashboard.DashboardPage.scrapeNowButton
import io.prometheus.common.dashboard.DashboardPage.scrapeResultPanel
import io.prometheus.common.dashboard.DashboardPage.size
import io.prometheus.common.dashboard.DashboardPage.tabs
import io.prometheus.common.dashboard.DashboardPage.timeOfDay
import io.prometheus.common.dashboard.DashboardScript
import io.prometheus.common.dashboard.DashboardView
import io.prometheus.common.dashboard.PathTableShown
import io.prometheus.common.dashboard.RegionShown
import io.prometheus.common.dashboard.RowFilter
import io.prometheus.common.dashboard.SettingsHtml.settingsInner
import io.prometheus.common.dashboard.SettingsShown
import io.prometheus.common.dashboard.TabIcon
import io.prometheus.common.dashboard.kv
import kotlin.time.Instant
import kotlinx.html.BODY
import kotlinx.html.DIV
import kotlinx.html.FlowContent
import kotlinx.html.HTML
import kotlinx.html.SPAN
import kotlinx.html.body
import kotlinx.html.div
import kotlinx.html.head
import kotlinx.html.main
import kotlinx.html.span
import kotlinx.html.stream.createHTML

/**
 * Which view of the agent's dashboard a session is looking at: its paths, where each stands with the proxy; its
 * connection to the proxy; its activity, what happened to them; or its settings, as it resolved them.
 *
 * @param segment the view's route below the dashboard's base, which the Paths view is served at itself
 * @param title the view's name in the tabs
 * @param icon the view's icon in the tabs, before its name
 * @param searchFields what the view's search matches, for the Activity view's filtered table
 */
internal enum class AgentLayout(
  override val segment: String,
  override val title: String,
  override val icon: TabIcon,
  override val searchFields: String = "",
) : DashboardView {
  PATHS("", "Paths", TabIcon.PATHS, "path, target, or name"),
  CONNECTION("connection", "Connection", TabIcon.CONNECTION),
  ACTIVITY("activity", "Activity", TabIcon.ACTIVITY, "event, path, or detail"),
  SETTINGS("settings", "Settings", TabIcon.SETTINGS),
}

/**
 * What a page of the agent's dashboard shows: its [layout], the path selected in it, the count of messages its browser
 * has sent, [seq], which every frame is stamped with, as on the proxy's dashboard, and the Activity view's [filter].
 * One value, so a push reads all of it at once.
 */
internal data class AgentView(
  val layout: AgentLayout = AgentLayout.PATHS,
  val selectedPath: String? = null,
  val seq: Long = 0L,
  val filter: RowFilter = RowFilter.NONE,
) {
  /** The view without [seq], which the server compares (DashboardSite.unstamped). */
  fun unstamped() = copy(seq = 0L)
}

/**
 * What a page of the agent's dashboard shows when the proxy serves it for the agent (the agent screens relay): the
 * page's [title] and brand, in place of the agent's own, and the [notice] the relay has for it, if any, such as that
 * the agent has gone, followed, when [since] is given, by the time of the state the page shows, as a `<time>` the
 * page's script shows in the viewer's zone.
 */
internal data class RelayChrome(
  val title: String,
  val notice: String?,
  val since: Instant? = null,
)

/**
 * What [AgentDashboardHtml.agentFrame] keeps of a pushed frame for the next: [shown] is the Activity table's or the
 * Settings view's settings, and [pathList] the Paths view's list as last rendered, a digest of it and the page's
 * message count, as the proxy keeps its Paths table, so a push whose list is the same, for a page that has sent no
 * message since, leaves it out.
 */
internal data class AgentFrameSent(
  val shown: RegionShown?,
  val pathList: PathTableShown?,
)

/**
 * Server-rendered markup for the agent's dashboard, on the design system the proxy's shares ([DashboardPage]).
 *
 * It shows what only the agent knows: its connection when the proxy can't see it, each path the proxy refused, and
 * why, its filters and discovery, and its settings. As on the proxy's, every update is a WebSocket frame of out-of-band
 * regions, rendered here.
 */
internal object AgentDashboardHtml {
  const val PATH_LIST_ID = "path-list"
  const val DETAIL_ID = "detail"
  const val CONNECTION_ID = "connection-pane"
  const val ACTIVITY_ID = "activity"

  // A row's id is this and its path, so a keyboard user keeps their place in the list across the push that replaces it.
  // No region id starts with it, so no path can give a row the id of a region.
  const val PATH_ROW_ID_PREFIX = "path-row-"

  // On each path row, its path and its state, as data, for scripts that read the page.
  const val PATH_ATTR = "data-path"
  const val STATE_ATTR = "data-state"

  /** The route segment a selected path follows: `<base>/paths/<path>`. */
  const val SELECTION_SEGMENT = "paths"

  // The values the page's script (dashboard.js, DashboardScript) reads, for the agent's views: Paths at the base, a
  // path selected at paths/<path>.
  private val SCRIPT_CONFIG =
    DashboardScript.config(subject = "agent", views = AgentLayout.entries, selectionSegment = SELECTION_SEGMENT)

  // The same for a page the proxy serves, whose socket is the proxy's, so a lost one says so.
  private val RELAY_SCRIPT_CONFIG =
    DashboardScript.config(subject = "proxy", views = AgentLayout.entries, selectionSegment = SELECTION_SEGMENT)

  /** The region a relay's notice is in, outside the live region and every pushed region but its own. */
  const val RELAY_NOTICE_ID = "relay-notice"

  /**
   * A selected path's URL, under [routeBase], with the Paths view's [filter] as its query: a row's `hx-push-url` puts
   * this URL in the address bar, and the page sends its query back, so selecting a row of a filtered list keeps the
   * filter, in the pushed list, a reload, and a copied link. No default, so a new link to a selection says which filter
   * it keeps ([RowFilter.NONE] for none). The page's script gives a row's request the page's current filter in place
   * of this one (dashboard.js's `htmx:config:request` listener), for a row drawn before the search last changed.
   */
  fun selectionHref(
    routeBase: String,
    path: String,
    filter: RowFilter,
  ) = "$routeBase/$SELECTION_SEGMENT/${path.encodeURLPathPart()}${filter.urlQuery()}"

  /**
   * The full page. Only served on a real navigation; every later update arrives over the socket. With [loginEnabled],
   * the bar ends in a Log out button. The proxy serves it for an agent with a [relay], where [routeBase] is the agent's
   * pages and [homeBase] the proxy's, which the assets and Log out are at.
   */
  fun HTML.renderPage(
    snapshot: AgentSnapshot,
    view: AgentView,
    routeBase: String,
    loginEnabled: Boolean = false,
    homeBase: String = routeBase,
    relay: RelayChrome? = null,
  ) {
    val layout = view.layout
    val selectedPath = view.selectedPath
    val name = snapshot.shownAs(relay)
    pageShell(
      name = name,
      title = pageTitle(snapshot, name),
      layout = layout,
      routeBase = routeBase,
      loginEnabled = loginEnabled,
      homeBase = homeBase,
      relay = relay,
      status = { statusInner(snapshot, oob = false, brand = name) },
    ) {
      when (layout) {
        AgentLayout.PATHS -> {
          if (snapshot.scrapeNowEnabled) scrapeResultPanel(routeBase)
          // Outside the list, which a push replaces, so the search keeps what is typed in it.
          renderFilters(routeBase, AgentLayout.PATHS, view.filter, AgentPathListHtml.PATH_COLUMNS)
          main("md") {
            div("md-list") {
              with(AgentPathListHtml) { pathListInner(snapshot, selectedPath, routeBase, view.filter, oob = false) }
            }
            div("md-detail") { detailInner(snapshot, selectedPath, oob = false) }
          }
        }

        AgentLayout.CONNECTION -> {
          main { div { connectionInner(snapshot, oob = false) } }
        }

        AgentLayout.ACTIVITY -> {
          main { renderActivity(snapshot, routeBase, view.filter) }
        }

        AgentLayout.SETTINGS -> {
          main { div { settingsInner(snapshot.settings, oob = false) } }
        }
      }
    }
  }

  /**
   * The page around a layout's [regions], which [renderPage] shares with the proxy's page for a relayed agent whose
   * state hasn't come: titled [title] and branded [name], its links and socket at [routeBase], its assets and Log out
   * at [homeBase], with [status] in the bar, and for a [relay], its notice and the script's values for the proxy's
   * socket.
   */
  internal fun HTML.pageShell(
    name: String,
    title: String,
    layout: AgentLayout,
    routeBase: String,
    loginEnabled: Boolean,
    homeBase: String,
    relay: RelayChrome?,
    status: SPAN.() -> Unit,
    regions: BODY.() -> Unit,
  ) {
    // Declared so assistive tech pronounces paths and status text as English.
    attributes["lang"] = "en"
    // The bar's script, then the page's own, with its values. At [homeBase], the proxy's for a relayed page, since no
    // asset is served under the agent's pages.
    head { dashboardHead(title, homeBase, "dashboard.js", if (relay == null) SCRIPT_CONFIG else RELAY_SCRIPT_CONFIG) }
    body {
      // Loading hx-ws.min.js is what enables the extension; htmx 4 has no hx-ext.
      attributes["hx-ws:connect"] = "$routeBase/events"
      div("bar") {
        brand(name)
        tabs(AgentLayout.entries, layout, routeBase)
        barTail {
          span("bar-right") { status() }
          barEnd(loginEnabled, homeBase)
        }
      }
      announcer()
      if (relay != null) {
        div { relayNoticeInner(relay, oob = false) }
      }
      regions()
    }
  }

  /**
   * One WebSocket frame carrying the regions [view] shows, as top-level siblings, the status bar first, stamped with
   * the view's message count, as the proxy's are (see ProxyDashboardHtml.pushFragment). A null [view], before the page
   * says which it shows, carries the status bar alone. [changed] false leaves out the Paths view's list, the Activity
   * view's table, or the Settings view's settings, for a page that already shows them (see [agentFrame]); [pathList] is
   * the list as [pathListMarkup] renders it, when the caller has it already. A [relay] titles the page as the
   * proxy shows it and adds its notice, empty when null, so a cleared one goes.
   */
  fun pushFragment(
    snapshot: AgentSnapshot,
    view: AgentView?,
    routeBase: String,
    changed: Boolean = true,
    relay: RelayChrome? = null,
    pathList: String? = null,
  ): String =
    buildString {
      append(
        createHTML().span("bar-right") {
          statusInner(snapshot, oob = true, brand = snapshot.shownAs(relay), viewSeq = view?.seq ?: 0L)
        },
      )
      val selectedPath = view?.selectedPath
      when (view?.layout) {
        AgentLayout.PATHS -> {
          if (changed) append(pathList ?: AgentPathListHtml.pathListMarkup(snapshot, view, routeBase))
          append(createHTML().div("md-detail") { detailInner(snapshot, selectedPath, oob = true) })
        }

        AgentLayout.CONNECTION -> {
          append(createHTML().div { connectionInner(snapshot, oob = true) })
        }

        AgentLayout.ACTIVITY -> {
          if (changed) append(createHTML().div { activityTable(snapshot, view.filter, oob = true) })
        }

        AgentLayout.SETTINGS -> {
          if (changed) append(createHTML().div { settingsInner(snapshot.settings, oob = true) })
        }

        null -> {}
      }
      append(relayNoticeMarkup(relay))
    }

  /**
   * The frame for [view] and what it keeps for the next: the Activity table goes only when it differs from the one the
   * page shows (see [ActivityTable]), the settings only to a page not yet sent them (see [SettingsShown]), and the
   * Paths view's list only when it differs from the one the last frame carried, or the page has sent a message since
   * (see [PathTableShown]), which [sent], what the last frame kept, holds. Both dashboards' sites call it, the agent's
   * own and the proxy's for a relayed agent.
   */
  fun agentFrame(
    snapshot: AgentSnapshot,
    view: AgentView?,
    sent: AgentFrameSent?,
    routeBase: String,
    relay: RelayChrome? = null,
  ): DashboardFrame<AgentFrameSent> {
    val seq = view?.seq ?: 0L
    val shown: RegionShown? =
      when (view?.layout) {
        AgentLayout.ACTIVITY -> ActivityTable(snapshot.activityChangeCount, seq, view.filter)
        AgentLayout.SETTINGS -> SettingsShown(seq)
        else -> null
      }
    val pathList =
      if (view?.layout == AgentLayout.PATHS) AgentPathListHtml.pathListMarkup(snapshot, view, routeBase) else null
    val listShown = pathList?.let { PathTableShown.of(seq, it) }
    val changed = if (listShown != null) listShown != sent?.pathList else shown != sent?.shown
    val text = pushFragment(snapshot, view, routeBase, changed, relay, pathList)
    return DashboardFrame(text, AgentFrameSent(shown, listShown))
  }

  /**
   * The pushed notice region of a relayed page, empty when there is no notice, so a cleared one goes; none for the
   * agent's own page.
   */
  internal fun relayNoticeMarkup(relay: RelayChrome?): String =
    relay?.let { createHTML().div { relayNoticeInner(it, oob = true) } }.orEmpty()

  /** The relay's notice, in a region of its own outside the live region, which a push replaces whole. */
  internal fun DIV.relayNoticeInner(
    relay: RelayChrome,
    oob: Boolean,
  ) {
    attributes["id"] = RELAY_NOTICE_ID
    if (oob) attributes["hx-swap-oob"] = "true"
    val notice = relay.notice ?: return
    +notice
    relay.since?.also {
      +" Showing its state from "
      timeOfDay(it)
      +"."
    }
  }

  /** The detail pane alone, for the `hx-get` a row click issues, which swaps it with `outerHTML`. */
  fun detailFragment(
    snapshot: AgentSnapshot,
    selectedPath: String?,
  ): String = createHTML().div("md-detail") { detailInner(snapshot, selectedPath, oob = false) }

  // The status bar: the dashboard's own socket, then the agent's connection, its paths, and its backlog.
  private fun SPAN.statusInner(
    snapshot: AgentSnapshot,
    oob: Boolean,
    brand: String,
    viewSeq: Long = 0L,
  ) {
    attributes["id"] = STATUS_ID
    if (oob) {
      attributes["hx-swap-oob"] = "true"
      attributes[VIEW_ATTR] = "$viewSeq"
    }
    attributes[TITLE_ATTR] = pageTitle(snapshot, brand)
    connectionIndicator()
    val connection = snapshot.connection
    span(connectionText(connection.state)) { +"${connection.state.label} · ${connection.endpoint}" }
    span { +"${snapshot.paths.size} paths" }
    val unregistered = snapshot.unregistered.size
    if (unregistered > 0)
      span("crit") { +"$unregistered not registered" }
    span { +"backlog ${snapshot.backlog}" }
  }

  private fun DIV.detailInner(
    snapshot: AgentSnapshot,
    selectedPath: String?,
    oob: Boolean,
  ) {
    attributes["id"] = DETAIL_ID
    if (oob) attributes["hx-swap-oob"] = "true"
    if (selectedPath == null) {
      div("empty pad") { +"Select a path to see where it stands with the proxy" }
      return
    }
    val path = snapshot.paths.firstOrNull { it.path == selectedPath }
    if (path == null) {
      // Say so rather than leave a stale pane: the path left the config, the discovery file, or the proxy.
      div("empty pad gone") { +"/$selectedPath is no longer configured, discovered, or registered" }
      return
    }
    div("hero") {
      div("hero-title") {
        span(led(path.state == PathState.REGISTERED)) {}
        +"/${path.path}"
        stateTag(path.state, always = true)
        if (snapshot.scrapeNowEnabled) scrapeNowButton(path.path)
      }
      div("hero-meta") {
        +listOfNotNull(path.name.ifEmpty { null }, path.source.name.lowercase(), path.url.ifEmpty { null })
          .joinToString(" · ")
      }
    }
    path.failure?.also { failureSection(it) }
    div("section") { span { +"Target" } }
    kv("URL", path.url.ifEmpty { DASH })
    kv("Labels", path.labels.ifEmpty { DASH })
    path.filter?.also { filterSection(it) }
    recentScrapes(path.history)
  }

  // Why the path isn't registered: the proxy's reason, or what kept it from answering, when, and when it's next tried.
  private fun DIV.failureSection(failure: RegistrationFailure) {
    val heading =
      when {
        failure.takenOver -> "Taken over by another agent"
        failure.refused -> "Refused by the proxy"
        else -> "Couldn't reach the proxy"
      }
    div("section") { span { +heading } }
    div("kv") {
      span("t") { timeOfDay(failure.reason.at) }
      span("v") { +failure.reason.message.ifEmpty { DASH } }
    }
    kv("Next try", nextTry(failure))
  }

  // When a path is next tried, as a person reads it.
  internal fun nextTry(failure: RegistrationFailure): String {
    if (!failure.retrying)
      return "not until the agent reconnects"
    val left = failure.retryAt?.let { -it.elapsedNow() }
    return if (left == null || !left.isPositive()) "at the next retry" else "in ${humanize(left)}"
  }

  private fun DIV.filterSection(filter: FilterView) {
    div("section") { span { +"Metric filter" } }
    kv("Keeps", filter.allow.joinToString(", ").ifEmpty { "every name the deny list doesn't drop" })
    kv("Drops", filter.deny.joinToString(", ").ifEmpty { DASH })
    // Lines are a text body's: a filter that has only read protobuf has dropped none
    val lines = if (filter.linesDropped > 0) "${filter.linesDropped} lines, " else ""
    kv("Dropped so far", lines + size(filter.bytesSaved))
    filter.failedOpen?.also { kv("Let through unfiltered", "once or more: $it") }
  }

  private fun DIV.connectionInner(
    snapshot: AgentSnapshot,
    oob: Boolean,
  ) {
    attributes["id"] = CONNECTION_ID
    if (oob) attributes["hx-swap-oob"] = "true"
    val connection = snapshot.connection
    div("hero") {
      div("hero-title") {
        span(led(connection.state == ConnectionState.CONNECTED)) {}
        +"${connection.state.label} · ${connection.endpoint}"
        if (connection.failedOver) span("tag warn") { +"failed over" }
      }
      div("hero-meta") { +heroMeta(snapshot) }
    }
    div("section") {
      span { +"Proxy endpoints" }
      span { +"${connection.endpoints.size}" }
    }
    // The endpoint the agent is on, or is trying.
    val currentTag = if (connection.state == ConnectionState.CONNECTED) "in use" else "trying"
    connection.endpoints.forEach { endpoint ->
      div("kv") {
        span("k") {
          +endpoint.spec
          if (endpoint.current) span("tag") { +currentTag }
        }
        span("v") {
          val failure = endpoint.failure
          if (failure == null) {
            +DASH
          } else {
            timeOfDay(failure.at)
            +" ${failure.message}"
          }
        }
      }
    }
    snapshot.discovery?.also { discoverySection(it) }
  }

  private fun heroMeta(snapshot: AgentSnapshot): String {
    val connection = snapshot.connection
    return listOfNotNull(
      "agent ${snapshot.agentName}",
      snapshot.agentId.ifEmpty { null }?.let { "id $it" },
      "launch ${snapshot.launchId}",
      "up ${humanize(snapshot.uptime)}",
      connection.connectedFor?.let { "connected ${humanize(it)}" },
      "${connection.connects} ${if (connection.connects == 1) "connect" else "connects"}",
      "backlog ${snapshot.backlog}",
      connection.transport,
      if (connection.tokenSet) "token set" else "no token",
    ).joinToString(" · ")
  }

  private fun DIV.discoverySection(discovery: DiscoveryView) {
    div("section") {
      span { +"Discovery" }
      span { +"${discovery.entries}" }
    }
    kv("File", discovery.file)
    kv("Read every", "${discovery.intervalSecs}s")
    val failure = discovery.failure
    div("kv") {
      span("k") { +"Last read" }
      span("v") {
        if (failure == null) {
          +"ok"
        } else {
          timeOfDay(failure.at)
          +" failed, keeping the paths last read: ${failure.message}"
        }
      }
    }
    kv(
      "Skipped, missing a path or URL",
      discovery.skipped.joinToString(", ") { (path, url) ->
      "'$path' '$url'"
    }.ifEmpty { DASH },
    )
    kv("Colliding with static paths", discovery.collisions.joinToString(", ") { "/$it" }.ifEmpty { DASH })
    kv("Listed twice", discovery.duplicates.joinToString(", ") { "/$it" }.ifEmpty { DASH })
  }

  // A path's state as a tag, which says what its LED can't: a lamp is binary (docs/DESIGN.md, The No Amber Dot Rule),
  // so retrying is an amber tag beside a red LED, and pending a neutral one. A registered path's green LED says it all,
  // so its tag shows only where the state is the heading, [always].
  internal fun FlowContent.stateTag(
    state: PathState,
    always: Boolean = false,
  ) {
    when (state) {
      PathState.REGISTERED -> if (always) span("tag") { +state.label }
      PathState.RETRYING -> span("tag warn") { +state.label }
      PathState.REFUSED -> span("tag crit") { +state.label }
      PathState.PENDING -> span("tag") { +state.label }
    }
  }

  // An LED's classes, binary as every LED is: a path green while the proxy routes its scrapes here, a connection green
  // while connected, and either red otherwise.
  internal fun led(ok: Boolean): String = if (ok) "led ok" else "led crit"

  // A connection's state in the status bar, as text, where amber may say what is true but not yet a failure: still
  // connecting, which no failure has interrupted.
  private fun connectionText(state: ConnectionState): String =
    when (state) {
      ConnectionState.CONNECTED -> "ok"
      ConnectionState.CONNECTING -> "warn"
      ConnectionState.FAILING -> "crit"
    }

  /**
   * The page's title: the dashboard's name, after a count of the problems while there are any, so a dashboard in a
   * background tab still says when something is wrong: each path refused or retrying, and a connection failing.
   */
  internal fun pageTitle(
    snapshot: AgentSnapshot,
    // The name a page shows the agent as: its own, or the proxy's name for it on a relayed page.
    brand: String = snapshot.dashboardName,
  ): String {
    val paths = snapshot.paths.count { it.isProblem }
    return pageTitle(brand, paths + if (snapshot.connection.state == ConnectionState.FAILING) 1 else 0)
  }
}

// What a page calls the agent: the proxy's name for it on a relayed page, else the agent's own.
private fun AgentSnapshot.shownAs(relay: RelayChrome?): String = relay?.title ?: dashboardName

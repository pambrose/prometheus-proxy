package io.prometheus.proxy.dashboard

import com.pambrose.common.util.hostInfo
import io.prometheus.Proxy
import io.prometheus.common.dashboard.DashboardPage
import io.prometheus.common.dashboard.DashboardPage.HistoryRun
import io.prometheus.common.dashboard.SettingsGroup
import io.prometheus.proxy.ActivityEntry
import io.prometheus.proxy.ActivityLog
import io.prometheus.proxy.AgentAuthManager.Companion.LEGACY_IDENTITY_NAME
import io.prometheus.proxy.AgentContext.Companion.UNASSIGNED
import io.prometheus.proxy.PathHistory
import io.prometheus.proxy.ScrapeRecord
import io.prometheus.proxy.relay.LAUNCH_ID
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * One path as the dashboard shows it, joined with the recent scrapes that ran against it.
 *
 * A view may be **departed** — a path that is no longer registered but that the proxy still remembers,
 * by its departure, its scrapes, or both. Those exist because the proxy deletes a path the moment its
 * last agent goes ([io.prometheus.proxy.ProxyPathManager.removeFromPathManager]), so an agent-backed view
 * of state can only ever show what is currently live. A path that stopped serving is the single most
 * useful thing an operator can be shown, and without this it is the one thing that silently disappears.
 *
 * A row is about **one agent**, though several may share its path: the first whose last scrape failed, or else the
 * first. Its name, target, source, and last scrape are all that agent's, and so is whether the path is failing. They
 * once came from two agents, the first one's name and target beside the newest scrape, whichever agent's it was: a
 * failure read as another agent's, or went unseen behind another's success.
 *
 * @param agents the agents backing the path, in the order they joined it; for a departed path, the one its departure
 *   tells of, which has no ID, or none, when the proxy kept only its scrapes
 * @param labels the labels the path registered with, as the proxy keeps them (see [Proxy.pathLabels]); none for a
 *   departed path, whose labels went with its entry
 * @param history the path's recent scrapes, newest first, at most `proxy.dashboard.pathHistorySize` of them
 * @param identity the auth identity of the path's first registrant, which any agent joining it must share; empty with
 *   agent auth off. A departed path keeps the identity it left with, or failing that its last scrape's
 */
internal data class PathView(
  val path: String,
  val agents: List<PathAgent>,
  val labels: JsonObject,
  val isDeparted: Boolean = false,
  val history: List<ScrapeRecord> = [],
  val identity: String = "",
) {
  /**
   * The last scrape of the agent the row is about, or null for a path not yet scraped.
   *
   * Each agent's is its newest record, by its ID, so one that left, or that has joined since the path was last scraped,
   * has no say in which agent the row is about. Computed once per snapshot, as the two at the end are.
   */
  val lastScrape: ScrapeRecord? by lazy(LazyThreadSafetyMode.PUBLICATION) {
    val latest = agents.mapNotNull { agent -> history.firstOrNull { it.agentId == agent.id } }
    latest.firstOrNull { !it.isSuccess } ?: latest.firstOrNull() ?: earlierScrape()
  }

  // The scrape a path shows when none of its agents has one by its ID, as a departed path's, which keeps only a name,
  // and a reconnected agent's, whose ID is new: the newest by the name the row gives, never another agent's, such as
  // the one the path was taken over from. With no name to go by, the newest, whose agent names the row.
  private fun earlierScrape(): ScrapeRecord? {
    val name = agents.firstOrNull()?.name ?: return history.firstOrNull()
    return history.firstOrNull { it.agentName == name }
  }

  // The agent the row is about: its last scrape's, or the first.
  private val shownAgent: PathAgent?
    get() = agents.firstOrNull { it.id != null && it.id == lastScrape?.agentId } ?: agents.firstOrNull()

  /** The URL the row's agent scrapes, or empty when the agent, or a departed path's departure, gave none. */
  val targetUrl: String get() = shownAgent?.targetUrl.orEmpty()

  /** Where the row's agent got the path, its config or its discovery, as it names it; empty when unknown. */
  val pathSource: String get() = shownAgent?.pathSource.orEmpty()

  /** Whether this registered path's last scrape failed for any of its agents. A departed path counts separately. */
  val isFailing: Boolean get() = !isDeparted && lastScrape?.isSuccess == false

  /** What the "problems only" filter keeps: a path whose last scrape failed, or whose agent has gone. */
  val isProblem: Boolean get() = isFailing || isDeparted

  /**
   * The agent the row is about, named the way the agent list names it; a departed path's is the one that last served
   * it.
   *
   * Deliberately a name and not a [PathAgent.id]: the two layouts are read together — an operator
   * finds a failing path here and then looks that agent up in the agent view — and an internal id would
   * force them to translate between the two by hand. For a departed path the name comes from its
   * departure, or, when the proxy kept only its scrapes, from the last scrape, both of which outlive the agent.
   */
  val servingAgent: String? get() = shownAgent?.name ?: lastScrape?.agentName

  /** How many agents beyond the one the row names back this path, for the `+N` marker on a consolidated row. */
  val additionalAgents: Int get() = (agents.size - 1).coerceAtLeast(0)

  // The two below are computed once per snapshot, not on every read: a snapshot is rendered for every session and
  // page that shows it.

  /**
   * [history] as runs of consecutive like results, **oldest first**: what the path table's history strip draws, one
   * element per run.
   */
  val historyRuns: List<HistoryRun> by lazy(LazyThreadSafetyMode.PUBLICATION) {
    DashboardPage.historyRuns(history.map { it.isSuccess })
  }

  /**
   * The labels the path registered with, by name, which fill a dashboard link's `{label.<name>}` placeholders (see
   * [PathLink]); none for a departed path. Read from [labels], which the proxy parsed once, as the path registered:
   * each collect once parsed every path's labels again. Built only when a link uses a label.
   */
  val labelValues: Map<String, String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
    labels
      .mapNotNull { (name, value) ->
        (value as? JsonPrimitive)?.takeUnless { it is JsonNull }?.let { name to it.content }
      }.toMap()
  }
}

/**
 * One of a path's agents, as its row shows it. A departed path's is what its departure kept: no [id], and no [name]
 * when the departure had none.
 *
 * @param id its agent ID
 * @param targetUrl what it scrapes for the path, or empty when it didn't say
 * @param pathSource where it got the path, its config or its discovery, as it names it; empty when it didn't say
 */
internal data class PathAgent(
  val id: String?,
  val name: String?,
  val targetUrl: String,
  val pathSource: String,
)

/** One connected agent as the dashboard shows it. */
internal data class AgentView(
  val agentId: String,
  val agentName: String,
  val hostName: String,
  val remoteAddr: String,
  val launchId: String,
  val consolidated: Boolean,
  val isValid: Boolean,
  // How long the agent has been connected, by the monotonic clock (AgentContext.connectedFor), for the detail's uptime.
  val connectedFor: Duration,
  val inactivity: Duration,
  val backlogSize: Int,
  val paths: List<PathView>,
  val proxyEndpoints: List<String> = [],
  val currentEndpointIndex: Int = 0,
  val identity: String = "",
  // Whether the agent's own dashboard is a tab on /screens, through its connection (agent screens on, the agent's
  // relay up).
  val relayed: Boolean = false,
) {
  /**
   * How this agent reached this proxy, when it has failover configured — for example
   * `"proxy-b:50051 (2 of 2)"`. Null when the agent reported no endpoints, which covers both a
   * single-endpoint agent and one predating the fields.
   *
   * An index above the first is the visible signal that an agent failed over to this proxy, which the
   * dashboard otherwise cannot show: each proxy sees only its own agents, so a failover looks like a
   * disappearance on one and an appearance on the other.
   */
  val failoverPosition: String?
    get() =
      proxyEndpoints
        .getOrNull(currentEndpointIndex)
        ?.takeIf { proxyEndpoints.size > 1 }
        ?.let { "$it (${currentEndpointIndex + 1} of ${proxyEndpoints.size})" }

  /** Seconds until the stale-agent cleanup would evict this agent, floored at zero once overdue. */
  fun evictionCountdownSecs(maxInactivitySecs: Long): Long =
    (maxInactivitySecs - inactivity.inWholeSeconds).coerceAtLeast(0)
}

/**
 * An auth identity as the dashboard names it, or null when there is none to show, which is when agent auth is off. The
 * legacy `proxy.agentToken` is an identity in name only, one token every agent shares, so it reads as that rather than
 * as its internal name, which [io.prometheus.proxy.AgentAuthManager.create] keeps any `proxy.auth` identity from
 * taking.
 */
internal fun identityLabel(identity: String): String? =
  when (identity) {
    "" -> null
    LEGACY_IDENTITY_NAME -> "shared token"
    else -> identity
  }

/**
 * The status bar's counters, read at each collect: the agent and path counts, which change as agents come and go, and
 * the map sizes, which drift between changes.
 */
internal data class HealthView(
  val agentCount: Int,
  val pathCount: Int,
  val chunkContextSize: Int,
  val chunkContextThreshold: Int,
  val scrapeMapSize: Int,
  val scrapeMapThreshold: Int,
) {
  val chunkContextHealthy: Boolean get() = chunkContextSize < chunkContextThreshold
  val scrapeMapHealthy: Boolean get() = scrapeMapSize < scrapeMapThreshold
}

/**
 * An immutable point-in-time view of everything the dashboard renders.
 *
 * Materialized rather than referencing live state: [io.prometheus.proxy.AgentContextManager.agentContextEntries]
 * copies the entry set, but each **`AgentContext`** in it is live, so two reads of one can disagree.
 * Reading each once here means every WebSocket session renders the same consistent picture.
 */
internal data class ProxySnapshot(
  val agents: List<AgentView>,
  val paths: List<PathView>,
  val health: HealthView,
  // How long an agent may go unheard before the stale-agent check evicts it, proxy.internal.maxAgentInactivitySecs, or
  // null when the check doesn't run (Proxy.isStaleAgentCheckRunning), so no agent is evicted, however long it's idle.
  val evictAfterSecs: Long?,
  // The port Prometheus scrapes, from which the page builds each path's proxy URL.
  val scrapePort: Int,
  // Whether agent auth is on, which is when a path has an identity to show.
  val authEnabled: Boolean = false,
  // The activity feed, newest first; empty with the dashboard off, when nothing records.
  val activity: List<ActivityEntry> = [],
  // The activity log's change count as [activity] was read with it: equal counts mean equal feeds, which is how the
  // push loop knows a session's page already shows this feed (see io.prometheus.common.dashboard.ActivityTable).
  val activityChangeCount: Long = 0L,
  // Whether each live path has a Scrape button, proxy.dashboard.scrapeNowEnabled.
  val scrapeNowEnabled: Boolean = false,
  // Each path's links into other tools, proxy.dashboard.links, parsed at startup; none hides the Links column.
  val links: List<PathLink> = [],
  // The scrapes a path's history holds when full, proxy.dashboard.pathHistorySize, which each row's History strip
  // keeps a place for; 0 keeps none.
  val pathHistorySize: Int = 0,
  // The proxy's settings, by group, none of them a secret, which the Settings view shows (see ProxySettings).
  val settings: List<SettingsGroup> = [],
  // The name of the proxy's host, as the machine gives it, which agents report theirs by too.
  val hostName: String = "",
  // Whether the proxy serves its screens page, proxy.dashboard.screens listing any or agent screens on, which the bar
  // then links to.
  val screensPage: Boolean = false,
) {
  /** Which proxy this is, in the bar and the tab's title: its host and the port Prometheus scrapes. */
  val dashboardName: String get() = dashboardName(hostName, scrapePort)

  /**
   * The launch IDs that agents of more than one auth identity have sent, whether connected or in the [activity]. An
   * agent chooses its launch ID, and no process has two identities, so one of these names no agent: it would give one
   * agent's links to another that sent its launch ID.
   */
  private val sharedLaunches: Set<String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
    (agents.asSequence().map { it.launchId to it.identity } + activity.asSequence().map { it.launchId to it.identity })
      .distinct()
      .groupingBy { (launchId) -> launchId }
      .eachCount()
      .filterValues { it > 1 }
      .keys
  }

  /**
   * Each connected agent by both the IDs a link can name it by: its launch ID, and its agent ID, which the proxy makes,
   * so one agent's launch ID can't take a link from another's agent ID, nor from another identity's launch ID
   * ([sharedLaunches]). A launch ID names the newest of its agent's connections, while an earlier one is still closing,
   * and only one a URL can hold as it is ([LAUNCH_ID]) does, and not the one every agent has until it registers. Worked
   * out once per snapshot, at the first read.
   */
  private val agentsByLink: Map<String, AgentView> by lazy(LazyThreadSafetyMode.PUBLICATION) {
    val byLaunch =
      agents
        .filter { it.launchId != UNASSIGNED && LAUNCH_ID.matches(it.launchId) && it.launchId !in sharedLaunches }
        .groupingBy { it.launchId }
        .reduce { _, newest, next -> if (next.connectedFor < newest.connectedFor) next else newest }
    byLaunch + agents.associateBy { it.agentId }
  }

  /**
   * The ID a link to [agent]'s detail names it by: its launch ID, which the agent makes as its process starts and keeps
   * for as long as it runs, or its agent ID where its launch ID doesn't name it ([agent]).
   *
   * The proxy gives an agent a new agent ID each time it connects, so a link by that one, bookmarked or in an open
   * page, named no agent once the agent had reconnected or the proxy restarted.
   */
  fun linkIdOf(agent: AgentView): String = if (agentsByLink[agent.launchId] === agent) agent.launchId else agent.agentId

  /** The connected agent a link names by [id], its launch ID ([linkIdOf]) or its agent ID, or null when it has gone. */
  fun agent(id: String): AgentView? = agentsByLink[id]

  /**
   * Each connected agent's latest scrapes, newest first, at most [MAX_DETAIL_SCRAPES] of each, which its detail's
   * Recent scrapes shows.
   *
   * Read from the paths' histories, every one the snapshot holds, live or gone. A path's history keeps each scrape of
   * it, whichever agent served it, so a consolidated path's holds several agents' scrapes, and an agent's scrapes of a
   * path another agent has since taken are still its own. They came from one queue every path shared, which on a busy
   * proxy held only seconds of history, so an agent's panel could be nearly empty.
   *
   * Computed once per snapshot, at the first read, never per session or page: every session renders the same snapshot,
   * and this walks every scrape it holds, at most the paths it shows times `proxy.dashboard.pathHistorySize`, then
   * sorts each agent's. Lazily, so a snapshot no session shows an agent's detail from costs nothing more. It takes no
   * lock: the histories are the copies [PathHistory.snapshot] made.
   */
  private val agentScrapes: Map<String, List<ScrapeRecord>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
    // Only the agents still here: the detail of one that has gone says so rather than listing its scrapes.
    val connected = agents.mapTo(HashSet()) { it.agentId }
    paths
      .asSequence()
      .flatMap { it.history }
      .filter { it.agentId in connected }
      .groupBy { it.agentId }
      .mapValues { (_, records) -> records.sortedByDescending { it.at }.take(MAX_DETAIL_SCRAPES) }
  }

  /** [agentId]'s latest scrapes, newest first, at most [MAX_DETAIL_SCRAPES]; none for an agent not connected. */
  fun scrapesOf(agentId: String): List<ScrapeRecord> = agentScrapes[agentId].orEmpty()

  /**
   * The name of each agent the snapshot still remembers but that is no longer connected, by its agent ID and, from the
   * [activity] lines, its launch ID, the two a link names it by ([agent]), as its newest line or scrape in a path's
   * history names it, which is usually the line recording its departure.
   *
   * For the gone agent's detail, which named it by its id, a counter no view shows, so an operator couldn't tell
   * which agent the Agents, Paths, and Activity views had named. Worked out once per snapshot, at the first read, as
   * [agentScrapes] is, and only when a session's selected agent has gone.
   */
  private val goneAgentNames: Map<String, String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
    val connected = agents.flatMapTo(HashSet()) { [it.agentId, it.launchId] }
    val sightings =
      activity.asSequence().flatMap { entry ->
        [entry.agentId, entry.launchId].map { Sighting(it, entry.agentName, entry.at) }
      } +
        paths.asSequence().flatMap { it.history }.map { Sighting(it.agentId, it.agentName, it.at) }
    sightings
      .filter { it.id !in connected && it.id !in sharedLaunches && it.id.isNotEmpty() && it.agentName.isNotEmpty() }
      .groupingBy { it.id }
      // The newest, and of those at one time, the first.
      .reduce { _, newest, next -> if (next.at > newest.at) next else newest }
      .mapValues { (_, newest) -> newest.agentName }
  }

  // An agent, by one of its ids and its name, as an activity line or a scrape named it at a time.
  private class Sighting(
    val id: String,
    val agentName: String,
    val at: Instant,
  )

  /**
   * The name of the agent a link named by [id], no longer connected, if the snapshot holds an activity line or scrape
   * of it.
   */
  fun goneAgentName(id: String): String? = goneAgentNames[id]

  companion object {
    /** A proxy's name, in the bar and the tab's title, and the screens page's proxy tab: its host and scrape port. */
    fun dashboardName(
      hostName: String,
      scrapePort: Int,
    ) = "Proxy: $hostName:$scrapePort"

    /** The most scrapes an agent's detail lists, its latest. */
    const val MAX_DETAIL_SCRAPES = 25

    /**
     * Joins each registered path to its recent scrapes, then adds a row for every path the history
     * remembers, by a departure or by scrapes, but the path map no longer holds.
     *
     * Those extra rows are the point of the path-centric layout. `ProxyPathManager` deletes a path the
     * instant its last agent goes, so a view built only from live registrations cannot show a target
     * that *stopped* working — the moment an operator most needs to see it. The history outlives the
     * agent, and [PathHistory] bounds it, by `proxy.dashboard.departedPathRetentionSecs`
     * and a cap on gone paths, so this cannot grow without limit.
     *
     * Pure and separated from [collect] so it is testable without standing up a proxy.
     *
     * @param registered live path registrations, without their scrape join
     * @param history each path's recent scrapes, **newest first**, and each departure — as [PathHistory.snapshot]
     *   returns them
     */
    internal fun buildPathViews(
      registered: List<PathView>,
      history: PathHistory.Snapshot,
    ): List<PathView> {
      val registeredPaths = registered.mapTo(mutableSetOf()) { it.path }

      val live = registered.map { it.copy(history = history.scrapes[it.path].orEmpty()) }
      // A path the path map held as it was read is live, though it may have departed before the history was read; the
      // next refresh shows it gone.
      val departed =
        (history.scrapes.keys + history.departures.keys)
          .filterNot { it in registeredPaths }
          .map { departedView(it, history.scrapes[it].orEmpty(), history.departures[it]) }

      // One sorted list rather than two sections, so a departed path sits where the eye expects to find
      // it instead of somewhere an operator has to think to look.
      return (live + departed).sortedBy { it.path }
    }

    /**
     * The row for [path], whose agent has gone, with its [records], newest first, and its [departure], if the history
     * still holds it. The departure, what the path's entry showed as it left, names the agent, the identity, the
     * target, and the source; without one, the row names the agent and identity its last scrape recorded while the
     * agent was still here, and has no target. A path that left before its first scrape has no records, so its History
     * and last-scrape cells show the en dash.
     */
    private fun departedView(
      path: String,
      records: List<ScrapeRecord>,
      departure: PathHistory.Departure?,
    ): PathView {
      val lastScrape = records.firstOrNull()
      return PathView(
        path = path,
        // Without a departure's name, servingAgent falls through to the last scrape's.
        agents =
          listOfNotNull(departure?.let { PathAgent(null, it.agentName.ifEmpty { null }, it.targetUrl, it.pathSource) }),
        labels = Proxy.NO_LABELS,
        isDeparted = true,
        history = records,
        identity = departure?.identity ?: lastScrape?.identity.orEmpty(),
      )
    }

    /**
     * Collects a snapshot from live proxy state.
     *
     * **Must not run on a Ktor CIO thread.** `ProxyPathManager` guards its map with `synchronized`, and
     * Kotlin's `synchronized` parks the underlying *carrier* thread rather than suspending the
     * coroutine — so collecting on the event loop would couple the operator dashboard to scrape latency.
     *
     * Deliberately avoids two accessors that look useful and are not:
     * - `ProxyPathManager.toPlainText()` holds the path monitor across a full sort plus a `toString()`
     *   per entry.
     * - `AgentContextManager.totalAgentScrapeRequestBacklogSize`, which recomputes an aggregate the
     *   `proxy_cumulative_agent_backlog_size` gauge already samples.
     *
     * One cost is paid rather than avoided: per-agent `scrapeRequestBacklogSize` is
     * `ConcurrentLinkedQueue.size()`, an O(depth) traversal, so a collect is O(agents × backlog depth).
     * That is acceptable only because collects are bounded by the refresh interval — which is why
     * scrape completions deliberately do not wake the push loop.
     *
     * Cost is three monitor acquisitions per call (the path map, the path history, the activity log),
     * taken one after another and never nested, regardless of how many sessions are connected, which is
     * why the caller collects once and fans out rather than collecting per session.
     *
     * [settings] are the proxy's, which the dashboard reads once ([ProxySettings]), since they don't change while the
     * proxy runs, and passes to each collect. A default that read them would run inside every mock's matcher too.
     */
    fun collect(
      proxy: Proxy,
      settings: List<SettingsGroup> = [],
    ): ProxySnapshot {
      val internal = proxy.proxyConfigVals.internal

      // One monitor acquire; values are immutable so they are safe to hold onto.
      val pathInfos = proxy.pathManager.allPathContextInfos()

      val registered =
        pathInfos
          .map { (path, info) ->
            PathView(
              path = path,
              agents =
                info.agentContexts.map { context ->
                  // Every agent on the path has its target there
                  val target = info.agentTargets[context.agentId]
                  PathAgent(
                    id = context.agentId,
                    name = context.agentName,
                    targetUrl = target?.targetUrl.orEmpty(),
                    pathSource = target?.pathSource.orEmpty(),
                  )
                },
              labels = info.labels,
              identity = info.identityName,
            )
          }
          .sortedBy { it.path }

      // Taken after the path map, so a path registered in between reads as gone for one refresh rather than a path
      // that went reading as live.
      // Null only with the dashboard off, when nothing collects.
      val history = proxy.pathHistory?.snapshot(pathInfos.keys) ?: PathHistory.Snapshot()
      val paths = buildPathViews(registered, history)

      val agents = agentViews(proxy, paths)

      // The lines and their change count in one read, so the count never claims lines the snapshot doesn't hold.
      val activity = proxy.activityLog?.snapshot() ?: ActivityLog.Snapshot()

      return ProxySnapshot(
        agents = agents,
        paths = paths,
        health =
          HealthView(
            agentCount = agents.size,
            // Live registrations only. A departed path is shown in the table but is not something the
            // proxy is currently serving, so counting it here would overstate the proxy's state.
            pathCount = registered.size,
            chunkContextSize = proxy.agentContextManager.chunkedContextSize,
            chunkContextThreshold = proxy.options.chunkContextMapUnhealthySize,
            scrapeMapSize = proxy.scrapeRequestManager.scrapeMapSize,
            scrapeMapThreshold = proxy.options.scrapeRequestMapUnhealthySize,
          ),
        evictAfterSecs = internal.maxAgentInactivitySecs.toLong().takeIf { proxy.isStaleAgentCheckRunning },
        scrapePort = proxy.scrapePort,
        authEnabled = proxy.agentAuthManager.isEnabled,
        activity = activity.entries,
        activityChangeCount = activity.changeCount,
        scrapeNowEnabled = proxy.proxyConfigVals.dashboard.scrapeNowEnabled,
        links = proxy.options.dashboardLinks,
        pathHistorySize = proxy.proxyConfigVals.dashboard.pathHistorySize,
        settings = settings,
        hostName = hostInfo.hostName,
        screensPage = proxy.options.hasScreensPage,
      )
    }

    // Each connected agent, by name, with the live paths it serves.
    private fun agentViews(
      proxy: Proxy,
      paths: List<PathView>,
    ): List<AgentView> {
      // Derived from the registered list only: a departed path has no agent to attribute it to, and the
      // agent-centric layout is by definition showing agents that are still here.
      val pathsByAgent =
        paths
          .filterNot { it.isDeparted }
          .flatMap { view -> view.agents.mapNotNull { agent -> agent.id?.let { it to view } } }
          .groupBy({ it.first }, { it.second })

      val agentScreens = proxy.options.dashboardAgentScreens

      // A copy of the entry set, whose contexts are live: each one's fields are read once, into its view.
      return proxy.agentContextManager.agentContextEntries
        .map { (agentId, context) ->
          // A registration again can change it between two reads, so the launch the Dashboard link names is the one
          // isRelayed checked.
          val launch = context.launchId
          AgentView(
            agentId = agentId,
            agentName = context.agentName,
            hostName = context.hostName,
            remoteAddr = context.remoteAddr,
            launchId = launch,
            consolidated = context.consolidated,
            isValid = context.isValid(),
            connectedFor = context.connectedFor,
            inactivity = context.inactivityDuration,
            backlogSize = context.scrapeRequestBacklogSize,
            paths = pathsByAgent[agentId].orEmpty(),
            proxyEndpoints = context.proxyEndpoints,
            currentEndpointIndex = context.currentEndpointIndex,
            identity = context.identityName,
            relayed = agentScreens && proxy.relayRegistry.isRelayed(launch),
          )
        }
        .sortedBy { it.agentName }
    }
  }
}

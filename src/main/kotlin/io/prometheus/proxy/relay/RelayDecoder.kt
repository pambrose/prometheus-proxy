package io.prometheus.proxy.relay

import io.ktor.http.HttpStatusCode
import io.prometheus.agent.AgentActivityEntry
import io.prometheus.agent.AgentActivityKind
import io.prometheus.agent.AgentActivityLog
import io.prometheus.agent.AgentPathManager.RegistrationFailure
import io.prometheus.agent.AgentScrapeRecord
import io.prometheus.agent.PathSource
import io.prometheus.agent.ShownFailure
import io.prometheus.agent.dashboard.AgentPathView
import io.prometheus.agent.dashboard.AgentSettings
import io.prometheus.agent.dashboard.AgentSnapshot
import io.prometheus.agent.dashboard.ConnectionState
import io.prometheus.agent.dashboard.ConnectionView
import io.prometheus.agent.dashboard.DiscoveryView
import io.prometheus.agent.dashboard.EndpointView
import io.prometheus.agent.dashboard.FilterView
import io.prometheus.agent.dashboard.PathState
import io.prometheus.agent.dashboard.SkippedEntry
import io.prometheus.agent.relay.RelayCodec
import io.prometheus.common.dashboard.ScrapeSummary
import io.prometheus.common.dashboard.Setting
import io.prometheus.common.dashboard.SettingsGroup
import io.prometheus.grpc.RelayActivityEntry
import io.prometheus.grpc.RelayConnection
import io.prometheus.grpc.RelayDiscovery
import io.prometheus.grpc.RelayEndpoint
import io.prometheus.grpc.RelayFailure
import io.prometheus.grpc.RelayHeader
import io.prometheus.grpc.RelayPath
import io.prometheus.grpc.RelayRegistrationFailure
import io.prometheus.grpc.RelayScrape
import io.prometheus.grpc.RelayScrapeSummary
import io.prometheus.grpc.RelaySkipped
import io.prometheus.grpc.RelaySettingsGroup
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.time.TimeSource

/** What the proxy keeps of what an agent relays, however much it sends. */
internal object RelayLimits {
  /** The scrape records kept for a path, as many as the agent sends. */
  const val HISTORY = RelayCodec.MAX_HISTORY

  /** The activity feed's entries, as many as the agent sends. */
  const val FEED = RelayCodec.MAX_FEED

  /** The settings groups. */
  const val SETTINGS_GROUPS = 50

  /** The rows of a settings group. */
  const val SETTINGS_ROWS = 200

  /**
   * The paths a held activity entry names, as many as the agent's own feed names of one, so a hostile agent's feed is
   * no larger than an honest one's; its `path_count` stays as sent.
   */
  const val ENTRY_PATHS = AgentActivityLog.MAX_SAMPLE_PATHS

  /** The endpoints and discovery lists, each, as many as the agent sends. */
  const val LIST = RelayCodec.MAX_LIST

  /**
   * The characters kept of free text, and the most kept of any other string ([RelayFieldLimits]), whatever the proxy's
   * settings: as many as the agent sends of any string.
   */
  const val TEXT = RelayCodec.MAX_FIELD_CHARS

  /** The patterns kept of each of a filter's lists. */
  const val FILTER_PATTERNS = 100

  /**
   * The most a copy holds of an agent's state, its header, settings, activity feed, and rows, as [RelayFootprint]
   * estimates the memory they take: the heap they hold stays under 1.6 times the estimate.
   */
  const val MAX_COPY_BYTES: Long = 64L * 1024 * 1024

  /**
   * The messages an update stream sends at once before [RelayPacer] paces it: more than the batches of an honest
   * agent's full state at the defaults, 20,000 paths of 20 scrapes, each batch at most `RelayCodec.MAX_MESSAGE_BYTES`.
   */
  const val UPDATE_BURST = 200

  /**
   * The messages a second an update stream sends past its burst: an honest agent sends a change a few times a second,
   * spaced at least 250 ms apart, with its rows in as few batches as fit.
   */
  const val UPDATES_PER_SECOND = 50
}

/**
 * Decodes the relay's protocol messages into the dashboard's views, bounding each as the proxy must for values an agent
 * supplies: strings cut, each kind to its own limit ([RelayCut]), lists capped, unknown names given a neutral value,
 * and URLs, and the addresses of the agent's proxies, redacted again.
 */
internal object RelayDecoder {
  // A retry further off than this is clamped to it, so a hostile value can't overflow a time mark.
  private const val MAX_RETRY_MILLIS = 366L * 24 * 60 * 60 * 1000

  // The kinds of feed entry whose detail names the agent's proxy.
  private val CONNECTION_KINDS: Set<String> =
    [
      AgentActivityKind.CONNECTED,
      AgentActivityKind.DISCONNECTED,
      AgentActivityKind.CONNECT_FAILED,
      AgentActivityKind.FAILED_OVER,
      AgentActivityKind.FAILED_BACK,
    ].map { it.name }.toSet()

  /** The snapshot of the agent's state: [header] already through [headerOf], with the rest as decoded. */
  fun snapshotOf(
    header: RelayHeader,
    paths: Collection<AgentPathView>,
    settings: List<SettingsGroup>,
    activity: List<AgentActivityEntry>,
    activityChangeCount: Long,
  ): AgentSnapshot =
    AgentSnapshot(
      agentName = header.agentName,
      agentId = header.agentId,
      launchId = header.launchId,
      uptime = header.uptimeMillis.milliseconds,
      backlog = header.backlog,
      connection = connectionOf(header.connection),
      // As AgentSnapshot.collect orders them.
      paths = paths.sortedBy { it.path },
      discovery = if (header.hasDiscovery()) discoveryOf(header.discovery) else null,
      settings = settings,
      pathHistorySize = header.pathHistorySize,
      scrapeNowEnabled = header.scrapeNowEnabled,
      activity = activity,
      activityChangeCount = activityChangeCount,
    )

  /**
   * The path row, with at most [maxHistory] of its scrapes, or null for one the proxy refuses: empty, too long, or with
   * a character a path can't have.
   */
  fun pathOf(
    proto: RelayPath,
    cut: RelayCut,
    maxHistory: Int = RelayLimits.HISTORY,
  ): AgentPathView? {
    val path = proto.path
    if (!cut.keepsPath(path)) return null
    return AgentPathView(
      path = path,
      source = PathSource.entries.firstOrNull { it.name == proto.source } ?: PathSource.STATIC,
      url = cut.url(proto.url),
      state = PathState.entries.firstOrNull { it.name == proto.state } ?: PathState.PENDING,
      name = cut.field(proto.name),
      labels = cut.labels(proto.labels),
      failure = if (proto.hasFailure()) registrationFailureOf(proto.failure, cut) else null,
      filter = if (proto.hasFilter()) filterOf(proto, cut) else null,
      history = proto.historyList.take(maxHistory.coerceIn(0, RelayLimits.HISTORY)).map { scrapeOf(it, cut) },
    )
  }

  fun settingsOf(
    protos: List<RelaySettingsGroup>,
    cut: RelayCut,
  ): List<SettingsGroup> =
    protos.take(RelayLimits.SETTINGS_GROUPS).map { group ->
      SettingsGroup(
        cut.field(group.title),
        group.rowsList.take(RelayLimits.SETTINGS_ROWS).map {
          val value = if (it.name == AgentSettings.PROXY_ENDPOINTS) cut.endpointText(it.value) else cut.text(it.value)
          Setting(cut.field(it.name), value, if (it.atMillis == 0L) null else cut.instant(it.atMillis))
        },
      )
    }

  fun activityOf(
    protos: List<RelayActivityEntry>,
    cut: RelayCut,
  ): List<AgentActivityEntry> =
    protos.take(RelayLimits.FEED).mapNotNull { proto ->
      val kind = AgentActivityKind.entries.firstOrNull { it.name == proto.kind } ?: return@mapNotNull null
      AgentActivityEntry(
        at = cut.instant(proto.atMillis),
        kind = kind,
        paths = proto.pathsList.take(RelayLimits.LIST).map(cut::path),
        count = proto.count,
        detail = cut.text(proto.detail),
        group = cut.field(proto.group),
        pathCount = proto.pathCount,
      )
    }

  /**
   * The feed as received, cut, capped, and shifted, unknown kinds included: the agent's `tail_from` indexes the feed it
   * sent, so the copy holds every entry its budget leaves room for, from the newest, and [activityOf] drops what the
   * proxy can't show only when it renders.
   */
  fun heldActivityOf(
    protos: List<RelayActivityEntry>,
    cut: RelayCut,
  ): List<RelayActivityEntry> =
    protos.take(RelayLimits.FEED).map {
      // A fresh message, never the agent's, so a field this proxy doesn't know can't be held.
      RelayActivityEntry.newBuilder()
        .setAtMillis(cut.instant(it.atMillis).toEpochMilliseconds())
        .setKind(cut.field(it.kind))
        .addAllPaths(it.pathsList.take(RelayLimits.ENTRY_PATHS).map(cut::path))
        .setCount(it.count)
        .setDetail(if (it.kind in CONNECTION_KINDS) cut.endpointText(it.detail) else cut.text(it.detail))
        .setGroup(cut.field(it.group))
        .setPathCount(it.pathCount)
        .build()
    }

  /**
   * A new header of what [proto] holds that this proxy knows, its strings cut, its lists capped, its URLs redacted, and
   * its times shifted. Never a copy of the agent's message, which could hold fields the proxy doesn't know.
   */
  fun headerOf(
    proto: RelayHeader,
    cut: RelayCut,
  ): RelayHeader {
    val b =
      RelayHeader.newBuilder()
        .setAgentName(cut.field(proto.agentName))
        .setAgentId(cut.field(proto.agentId))
        .setLaunchId(cut.field(proto.launchId))
        .setUptimeMillis(proto.uptimeMillis)
        .setBacklog(proto.backlog)
        .setConnection(connectionHeaderOf(proto.connection, cut))
        // As many scrapes as a row keeps, at most.
        .setPathHistorySize(proto.pathHistorySize.coerceIn(0, RelayLimits.HISTORY))
        .setScrapeNowEnabled(proto.scrapeNowEnabled)
        .setSentAtMillis(proto.sentAtMillis)
    if (proto.hasDiscovery()) b.discovery = discoveryHeaderOf(proto.discovery, cut)
    return b.build()
  }

  private fun connectionHeaderOf(
    connection: RelayConnection,
    cut: RelayCut,
  ): RelayConnection {
    val b =
      RelayConnection.newBuilder()
        .setState(cut.field(connection.state))
        .setConnects(connection.connects)
        .setTransport(cut.field(connection.transport))
        .setTokenSet(connection.tokenSet)
    if (connection.sinceMillis != 0L) b.sinceMillis = cut.instant(connection.sinceMillis).toEpochMilliseconds()
    connection.endpointsList.take(RelayLimits.LIST).forEach { endpoint ->
      val eb = RelayEndpoint.newBuilder().setSpec(cut.endpoint(endpoint.spec)).setCurrent(endpoint.current)
      if (endpoint.hasFailure()) eb.failure = failureOf(endpoint.failure, cut, cut::endpointText)
      b.addEndpoints(eb)
    }
    return b.build()
  }

  /** The summary of a Scrape now, whose excerpt isn't whole once the proxy cut it, whatever the agent said. */
  fun summaryOf(
    proto: RelayScrapeSummary,
    cut: RelayCut,
  ): ScrapeSummary {
    val excerpt = cut.excerpt(proto.excerpt)
    return ScrapeSummary(
      path = cut.path(proto.path),
      statusCode = HttpStatusCode.fromValue(proto.statusCode),
      outcome = cut.field(proto.outcome),
      duration = proto.durationMillis.milliseconds,
      bytes = proto.bytes,
      contentType = cut.field(proto.contentType),
      families = proto.families,
      samples = proto.samples,
      hasEof = proto.hasEof,
      failure = cut.scrapeFailure(proto.failure),
      excerpt = excerpt,
      isWhole = proto.isWhole && excerpt.length == proto.excerpt.length,
      filteredBytes = if (proto.hasFilteredBytes()) proto.filteredBytes else null,
    )
  }

  private fun discoveryHeaderOf(
    proto: RelayDiscovery,
    cut: RelayCut,
  ): RelayDiscovery {
    val b =
      RelayDiscovery.newBuilder()
        .setFile(cut.text(proto.file))
        .setIntervalSecs(proto.intervalSecs)
        .setEntries(proto.entries)
    if (proto.hasFailure()) b.failure = failureOf(proto.failure, cut)
    proto.skippedList.take(RelayLimits.LIST).forEach {
      b.addSkipped(RelaySkipped.newBuilder().setPath(cut.text(it.path)).setUrl(cut.url(it.url)))
    }
    b.addAllCollisions(proto.collisionsList.take(RelayLimits.LIST).map(cut::text))
    b.addAllDuplicates(proto.duplicatesList.take(RelayLimits.LIST).map(cut::text))
    return b.build()
  }

  private fun failureOf(
    proto: RelayFailure,
    cut: RelayCut,
    message: (String) -> String = cut::text,
  ): RelayFailure =
    RelayFailure.newBuilder()
      .setMessage(message(proto.message))
      .setAtMillis(cut.instant(proto.atMillis).toEpochMilliseconds())
      .build()

  private fun shownFailureOf(
    proto: RelayFailure,
    cut: RelayCut,
  ): ShownFailure = ShownFailure(cut.text(proto.message), cut.instant(proto.atMillis))

  // The header has been through headerOf, which cut and shifted what it holds.
  private fun connectionOf(proto: RelayConnection): ConnectionView =
    ConnectionView(
      state = ConnectionState.entries.firstOrNull { it.name == proto.state } ?: ConnectionState.CONNECTING,
      endpoints = proto.endpointsList.map { EndpointView(it.spec, it.current, headerFailureOf(it)) },
      since = if (proto.sinceMillis == 0L) null else instantOf(proto.sinceMillis),
      connects = proto.connects,
      transport = proto.transport,
      tokenSet = proto.tokenSet,
    )

  private fun discoveryOf(proto: RelayDiscovery): DiscoveryView =
    DiscoveryView(
      file = proto.file,
      intervalSecs = proto.intervalSecs,
      failure = if (proto.hasFailure()) shownOf(proto.failure) else null,
      entries = proto.entries,
      skipped = proto.skippedList.map { SkippedEntry(it.path, it.url) },
      collisions = proto.collisionsList,
      duplicates = proto.duplicatesList,
    )

  private fun headerFailureOf(endpoint: RelayEndpoint): ShownFailure? =
    if (endpoint.hasFailure()) shownOf(endpoint.failure) else null

  private fun shownOf(failure: RelayFailure): ShownFailure = ShownFailure(failure.message, instantOf(failure.atMillis))

  private fun instantOf(epochMillis: Long): Instant = Instant.fromEpochMilliseconds(epochMillis)

  private fun registrationFailureOf(
    proto: RelayRegistrationFailure,
    cut: RelayCut,
  ): RegistrationFailure =
    RegistrationFailure(
      reason = shownFailureOf(proto.reason, cut),
      refused = proto.refused,
      retrying = proto.retrying,
      retryAt =
        if (proto.retryInMillis >= 0L) {
          TimeSource.Monotonic.markNow() + proto.retryInMillis.coerceAtMost(MAX_RETRY_MILLIS).milliseconds
        } else {
          null
        },
      takenOver = proto.takenOver,
    )

  private fun filterOf(
    path: RelayPath,
    cut: RelayCut,
  ): FilterView {
    val proto = path.filter
    return FilterView(
      allow = proto.allowList.take(RelayLimits.FILTER_PATTERNS).map(cut::text),
      deny = proto.denyList.take(RelayLimits.FILTER_PATTERNS).map(cut::text),
      linesDropped = proto.linesDropped,
      bytesSaved = proto.bytesSaved,
      failedOpen = proto.failedOpen.takeIf { it.isNotEmpty() }?.let(cut::text),
    )
  }

  private fun scrapeOf(
    proto: RelayScrape,
    cut: RelayCut,
  ): AgentScrapeRecord =
    AgentScrapeRecord(
      statusCode = proto.statusCode,
      outcome = cut.field(proto.outcome),
      durationMillis = proto.durationMillis,
      bytes = proto.bytes,
      filteredBytes = proto.filteredBytes,
      gzipped = proto.gzipped,
      chunked = proto.chunked,
      failure = cut.scrapeFailure(proto.failure),
      fromProxyDashboard = proto.fromProxyDashboard,
      at = cut.instant(proto.atMillis),
    )
}

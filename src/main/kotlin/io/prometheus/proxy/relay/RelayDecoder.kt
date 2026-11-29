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

package io.prometheus.proxy.relay

import io.ktor.http.HttpStatusCode
import io.prometheus.agent.AgentActivityEntry
import io.prometheus.agent.AgentActivityKind
import io.prometheus.agent.AgentPathManager.RegistrationFailure
import io.prometheus.agent.AgentScrapeRecord
import io.prometheus.agent.PathSource
import io.prometheus.agent.ShownFailure
import io.prometheus.agent.dashboard.AgentPathView
import io.prometheus.agent.dashboard.AgentSnapshot
import io.prometheus.agent.dashboard.ConnectionState
import io.prometheus.agent.dashboard.ConnectionView
import io.prometheus.agent.dashboard.DiscoveryView
import io.prometheus.agent.dashboard.EndpointView
import io.prometheus.agent.dashboard.FilterView
import io.prometheus.agent.dashboard.PathState
import io.prometheus.common.AgentValues
import io.prometheus.common.Utils.sanitizeUrl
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
  /** The scrape records kept for a path. */
  const val HISTORY = 100

  /** The activity feed's entries. */
  const val FEED = 1_000

  /** The settings groups. */
  const val SETTINGS_GROUPS = 50

  /** The rows of a settings group. */
  const val SETTINGS_ROWS = 200

  /** The paths a held activity entry names; its `path_count` stays as sent. */
  const val ENTRY_PATHS = 100

  /** The endpoints, filter patterns, and discovery lists, each. */
  const val LIST = 1_000
}

/**
 * Cuts the strings the proxy keeps of an agent's, to [maxFieldLength], and shifts the agent's wall-clock times by
 * [skewMillis], the proxy's clock less the agent's, so they read in the proxy's time.
 */
internal class RelayCut(
  val maxFieldLength: Int,
  val skewMillis: Long = 0L,
) {
  /** [value], cut to [maxFieldLength], never in the middle of a surrogate pair. */
  fun text(value: String): String =
    when {
      value.length <= maxFieldLength -> value
      maxFieldLength > 0 && value[maxFieldLength - 1].isHighSurrogate() -> value.take(maxFieldLength - 1)
      else -> value.take(maxFieldLength)
    }

  /** The agent's [epochMillis] in the proxy's time. */
  fun instant(epochMillis: Long): Instant {
    val shifted = epochMillis + skewMillis
    // A sum that wrapped around is clamped to the end it overflowed.
    val safe = if (((epochMillis xor shifted) and (skewMillis xor shifted)) < 0L) {
      if (skewMillis < 0L) Long.MIN_VALUE else Long.MAX_VALUE
    } else {
      shifted
    }
    return Instant.fromEpochMilliseconds(safe)
  }

  /** This cut with the clock skew [millis]. */
  fun withSkew(millis: Long): RelayCut = RelayCut(maxFieldLength, millis)
}

/**
 * Decodes the relay's protocol messages into the dashboard's views, bounding each as the proxy must for values an agent
 * supplies: strings cut, lists capped, unknown names given a neutral value, and URLs redacted again.
 */
internal object RelayDecoder {
  // A retry further off than this is clamped to it, so a hostile value can't overflow a time mark.
  private const val MAX_RETRY_MILLIS = 366L * 24 * 60 * 60 * 1000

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

  /** The path row, or null for one the proxy refuses: empty, too long, or with a character a path can't have. */
  fun pathOf(
    proto: RelayPath,
    cut: RelayCut,
  ): AgentPathView? {
    val path = proto.path
    if (!isAcceptablePath(path, cut)) return null
    return AgentPathView(
      path = path,
      source = PathSource.entries.firstOrNull { it.name == proto.source } ?: PathSource.STATIC,
      url = cut.text(sanitizeUrl(proto.url)),
      state = PathState.entries.firstOrNull { it.name == proto.state } ?: PathState.PENDING,
      name = cut.text(proto.name),
      labels = cut.text(proto.labels),
      failure = if (proto.hasFailure()) registrationFailureOf(proto.failure, cut) else null,
      filter = if (proto.hasFilter()) filterOf(proto, cut) else null,
      history = proto.historyList.take(RelayLimits.HISTORY).map { scrapeOf(it, cut) },
    )
  }

  private fun isAcceptablePath(
    path: String,
    cut: RelayCut,
  ): Boolean = path.isNotEmpty() && path.length <= cut.maxFieldLength && AgentValues.pathCharacterProblem(path) == null

  fun settingsOf(
    protos: List<RelaySettingsGroup>,
    cut: RelayCut,
  ): List<SettingsGroup> =
    protos.take(RelayLimits.SETTINGS_GROUPS).map { group ->
      SettingsGroup(
        cut.text(group.title),
        group.rowsList.take(RelayLimits.SETTINGS_ROWS).map {
          Setting(cut.text(it.name), cut.text(it.value), if (it.atMillis == 0L) null else cut.instant(it.atMillis))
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
        paths = proto.pathsList.take(RelayLimits.LIST).map(cut::text),
        count = proto.count,
        detail = cut.text(proto.detail),
        group = cut.text(proto.group),
        pathCount = proto.pathCount,
      )
    }

  /**
   * The feed as received, cut, capped, and shifted, unknown kinds included: the agent's `tail_from` indexes the feed it
   * sent, so the copy holds it whole, and [activityOf] drops what the proxy can't show only when it renders.
   */
  fun heldActivityOf(
    protos: List<RelayActivityEntry>,
    cut: RelayCut,
  ): List<RelayActivityEntry> =
    protos.take(RelayLimits.FEED).map {
      // A fresh message, never the agent's, so a field this proxy doesn't know can't be held.
      RelayActivityEntry.newBuilder()
        .setAtMillis(cut.instant(it.atMillis).toEpochMilliseconds())
        .setKind(cut.text(it.kind))
        .addAllPaths(it.pathsList.take(RelayLimits.ENTRY_PATHS).map(cut::text))
        .setCount(it.count)
        .setDetail(cut.text(it.detail))
        .setGroup(cut.text(it.group))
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
        .setAgentName(cut.text(proto.agentName))
        .setAgentId(cut.text(proto.agentId))
        .setLaunchId(cut.text(proto.launchId))
        .setUptimeMillis(proto.uptimeMillis)
        .setBacklog(proto.backlog)
        .setConnection(connectionHeaderOf(proto.connection, cut))
        .setPathHistorySize(proto.pathHistorySize)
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
        .setState(cut.text(connection.state))
        .setConnects(connection.connects)
        .setTransport(cut.text(connection.transport))
        .setTokenSet(connection.tokenSet)
    if (connection.sinceMillis != 0L) b.sinceMillis = cut.instant(connection.sinceMillis).toEpochMilliseconds()
    connection.endpointsList.take(RelayLimits.LIST).forEach { endpoint ->
      val eb = RelayEndpoint.newBuilder().setSpec(cut.text(endpoint.spec)).setCurrent(endpoint.current)
      if (endpoint.hasFailure()) eb.failure = failureOf(endpoint.failure, cut)
      b.addEndpoints(eb)
    }
    return b.build()
  }

  fun summaryOf(
    proto: RelayScrapeSummary,
    cut: RelayCut,
  ): ScrapeSummary =
    ScrapeSummary(
      path = cut.text(proto.path),
      statusCode = HttpStatusCode.fromValue(proto.statusCode),
      outcome = cut.text(proto.outcome),
      duration = proto.durationMillis.milliseconds,
      bytes = proto.bytes,
      contentType = cut.text(proto.contentType),
      families = proto.families,
      samples = proto.samples,
      hasEof = proto.hasEof,
      failure = cut.text(proto.failure),
      excerpt = cut.text(proto.excerpt),
      isWhole = proto.isWhole,
      filteredBytes = if (proto.hasFilteredBytes()) proto.filteredBytes else null,
    )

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
      b.addSkipped(RelaySkipped.newBuilder().setPath(cut.text(it.path)).setUrl(cut.text(sanitizeUrl(it.url))))
    }
    b.addAllCollisions(proto.collisionsList.take(RelayLimits.LIST).map(cut::text))
    b.addAllDuplicates(proto.duplicatesList.take(RelayLimits.LIST).map(cut::text))
    return b.build()
  }

  private fun failureOf(
    proto: RelayFailure,
    cut: RelayCut,
  ): RelayFailure =
    RelayFailure.newBuilder()
      .setMessage(cut.text(proto.message))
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
      skipped = proto.skippedList.map { it.path to it.url },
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
        if (proto.retryInMillis >=
          0L
        )
          TimeSource.Monotonic.markNow() + proto.retryInMillis.coerceAtMost(MAX_RETRY_MILLIS).milliseconds
          else
          null,
      takenOver = proto.takenOver,
    )

  private fun filterOf(
    path: RelayPath,
    cut: RelayCut,
  ): FilterView {
    val proto = path.filter
    return FilterView(
      allow = proto.allowList.take(RelayLimits.LIST).map(cut::text),
      deny = proto.denyList.take(RelayLimits.LIST).map(cut::text),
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
      outcome = cut.text(proto.outcome),
      durationMillis = proto.durationMillis,
      bytes = proto.bytes,
      filteredBytes = proto.filteredBytes,
      gzipped = proto.gzipped,
      chunked = proto.chunked,
      failure = cut.text(proto.failure),
      fromProxyDashboard = proto.fromProxyDashboard,
      at = cut.instant(proto.atMillis),
    )
}

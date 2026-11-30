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

package io.prometheus.proxy.relay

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
import io.prometheus.common.dashboard.Setting
import io.prometheus.common.dashboard.SettingsGroup
import com.google.protobuf.Empty
import io.prometheus.agent.relay.RelayCodec
import io.prometheus.agent.relay.RelayDiffer
import io.prometheus.grpc.DashboardRequest
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.RelayHeader
import io.prometheus.grpc.RelayPath
import io.prometheus.grpc.dashboardUpdate
import io.prometheus.grpc.relayPaths
import io.prometheus.grpc.relayStart
import kotlinx.coroutines.channels.ReceiveChannel
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull

internal val relayAt: Instant = Instant.fromEpochMilliseconds(1_700_000_000_000L)

/** Every kind of relayed value's limit at [max], at most [RelayLimits.TEXT], which 0 gives too. */
internal fun relayLimits(max: Int): RelayFieldLimits = RelayFieldLimits.of(max, max, max, max)

/** A cut of every kind of relayed value at [max], shifting times by [skewMillis]. */
internal fun relayCut(
  max: Int,
  skewMillis: Long = 0L,
): RelayCut = RelayCut(relayLimits(max), skewMillis)

internal fun relayScrape(n: Int = 0) =
  AgentScrapeRecord(200, "success", 12L + n, 100L, 90L, true, false, "", false, relayAt)

internal fun relayView(
  path: String,
  url: String = "http://localhost:9100/metrics",
  history: Int = 0,
) = AgentPathView(
  path,
  PathSource.STATIC,
  url,
  PathState.REGISTERED,
  history = List(history) { relayScrape(it) },
)

internal fun relayDiscovery() =
  DiscoveryView(
    "/etc/targets.json",
    30,
    ShownFailure("unreadable", relayAt),
    4,
    listOf("bad" to "http://x/m"),
    listOf("c1"),
    listOf("d1"),
  )

internal fun relaySettings() =
  listOf(SettingsGroup("Agent", listOf(Setting("name", "a1"), Setting("since", "", relayAt))))

internal fun relayActivity(n: Int) =
  (n downTo 1).map { AgentActivityEntry(relayAt, AgentActivityKind.entries.first(), listOf("p$it"), detail = "e$it") }

internal fun relaySnapshot(
  paths: List<AgentPathView> = emptyList(),
  discovery: DiscoveryView? = null,
  settings: List<SettingsGroup> = emptyList(),
  activity: List<AgentActivityEntry> = emptyList(),
  agentName: String = "agent-1",
  changeCount: Long = activity.size.toLong(),
) = AgentSnapshot(
  agentName,
  "A1",
  "L1",
  90.seconds,
  3,
  ConnectionView(
    ConnectionState.CONNECTED,
    listOf(EndpointView("proxy:50051", true, ShownFailure("down", relayAt))),
    relayAt,
    2,
    "TLS",
    true,
  ),
  paths,
  discovery,
  settings,
  50,
  true,
  activity,
  changeCount,
)

/**
 * An honest agent at the defaults: 20,000 paths (`proxy.internal.maxPathsPerAgent`), each with 20 scrapes
 * (`agent.dashboard.pathHistorySize`), a full activity feed of entries naming three paths each, and its settings.
 */
internal fun honestSnapshot(): AgentSnapshot {
  val paths =
    (1..20_000).map { i ->
      AgentPathView(
        "service-$i/metrics",
        PathSource.STATIC,
        "http://host-$i.example.internal:9100/metrics",
        PathState.REGISTERED,
        name = "node exporter $i",
        labels = """{"job":"node","instance":"host-$i"}""",
        history = List(20) {
          AgentScrapeRecord(200, "success", 12L + it, 123_456L, 0L, true, false, "", false, relayAt)
        },
      )
    }
  val activity =
    (1..RelayLimits.FEED).map { i ->
      AgentActivityEntry(
        relayAt,
        AgentActivityKind.PATH_REGISTERED,
        (i..i + 2).map { "service-$it/metrics" },
        count = 40,
        detail = "registered on proxy.example.internal:50051",
        group = "proxy.example.internal:50051",
        pathCount = 40,
      )
    }
  val settings = List(6) { g -> SettingsGroup("Group $g", List(15) { Setting("agent.setting.$it", "value $it") }) }
  return relaySnapshot(paths, settings = settings, activity = activity).copy(pathHistorySize = 20)
}

/** What a copy holds of [snapshot] but its rows, as [RelayFootprint] estimates it: its header, settings, and feed. */
internal fun relayBaseBytes(snapshot: AgentSnapshot = relaySnapshot()): Long =
  relayCopyBytes(snapshot.copy(paths = emptyList()))

/** What a copy with no budget to keep it from any of [snapshot] holds of it, as [RelayFootprint] estimates it. */
internal fun relayCopyBytes(snapshot: AgentSnapshot): Long =
  RelayCopy(relayCut(1_000), 0, maxBytes = Long.MAX_VALUE)
    .apply { feed(RelayDiffer("a1").full(snapshot)) }
    .bytes

/** A header that keeps as many scrapes of a row as the proxy does. */
internal fun fullHistoryHeader(): RelayHeader =
  RelayCodec.header(relaySnapshot()).toBuilder().setPathHistorySize(RelayLimits.HISTORY).build()

/**
 * A copy of [rows], sent after [header] by a hostile agent, in messages as full as the relay allows, to a proxy whose
 * limits are at 0: every string at most 4,096 characters, and no limit on the paths.
 */
internal fun hostileCopy(
  rows: List<RelayPath>,
  maxBytes: Long = RelayLimits.MAX_COPY_BYTES,
  header: RelayHeader = fullHistoryHeader(),
): RelayCopy {
  // Each row with its tag and length.
  val perMessage = (RelayCodec.MAX_MESSAGE_BYTES - 1_024) / (rows.maxOf { it.serializedSize } + 8)
  val copy = RelayCopy(relayCut(0), maxPaths = 0, maxBytes = maxBytes)
  copy.feed(fullStateUpdates(header, rows, perMessage))
  return copy
}

/** A full state of [rows] after [header], [rowsPerMessage] rows a message, as an honest or a hostile agent sends it. */
internal fun fullStateUpdates(
  header: RelayHeader,
  rows: List<RelayPath>,
  rowsPerMessage: Int = 1,
): List<DashboardUpdate> =
  listOf(dashboardUpdate { start = relayStart { this.header = header } }) +
    rows.chunked(rowsPerMessage).map { batch -> dashboardUpdate { paths = relayPaths { paths.addAll(batch) } } } +
    dashboardUpdate { end = Empty.getDefaultInstance() }

/** A snapshot without its retry marks, which are a clock's and so never equal. */
internal fun AgentSnapshot.withoutRetryMarks(): AgentSnapshot =
  copy(
    paths = paths.map { p -> p.copy(failure = p.failure?.let { f -> f.copy(retryAt = null) }) },
  )

internal fun retryingView(
  path: String,
  retryAt: TimeSource.Monotonic.ValueTimeMark? = TimeSource.Monotonic.markNow() + 5.seconds,
) = relayView(path).copy(
  state = PathState.RETRYING,
  failure = RegistrationFailure(ShownFailure("busy", relayAt), false, true, retryAt),
  filter = FilterView(listOf("a"), listOf("b"), 1, 2, "oops"),
)

/** A clock that reads [at], which a test moves. */
internal class TestClock(
  var at: Instant = relayAt,
) : Clock {
  override fun now(): Instant = at
}

/** Applies each of [updates], each accepted, [clock] seeing each first when given. */
internal fun RelayCopy.feed(
  updates: List<DashboardUpdate>,
  clock: UpdateClock? = null,
) = updates.forAll {
  clock?.see(it)
  apply(it).shouldBeTrue()
}

/** Applies each of [updates], each accepted, as they come on agent [agentId]'s update stream of [generation]. */
internal fun AgentRelayRegistry.feed(
  agentId: String,
  generation: Long,
  updates: List<DashboardUpdate>,
) = updates.forEach { apply(agentId, generation, it).shouldBeTrue() }

/** The streams an agent opened to relay its dashboard: the requests the registry sends, and its updates' generation. */
internal class AgentStreams(
  val requests: ReceiveChannel<DashboardRequest>,
  val generation: Long,
)

/**
 * The launches of [registry] a page is open on, as the dashboard tells it. [AgentRelayRegistry.viewers] takes every
 * launch's open pages at once, so a spec keeps one of these for all the pages it opens.
 */
internal class OpenPages(
  val registry: AgentRelayRegistry,
) {
  private val open = mutableMapOf<String, Int>()

  fun open(launch: String) {
    open[launch] = 1
    registry.viewers(open)
  }

  fun close(launch: String) {
    open.remove(launch)
    registry.viewers(open)
  }

  /**
   * Agent [agentId] registering to serve [launch] under [snapshot]'s name, its relay up and a page of [launch] open,
   * sends [updates], the whole of [snapshot] unless given; the streams it opened.
   */
  fun connect(
    agentId: String,
    launch: String,
    snapshot: AgentSnapshot,
    updates: List<DashboardUpdate> = RelayDiffer(agentId).full(snapshot),
  ): AgentStreams {
    registry.register(agentId, launch, snapshot.agentName, "").shouldBeTrue()
    val requests = registry.openRequests(agentId).shouldNotBeNull()
    val generation = registry.openUpdates(agentId)
    open(launch)
    registry.feed(agentId, generation, updates)
    return AgentStreams(requests, generation)
  }
}

/** A clock that reads the send time of the next update, so the copy sees no skew, unless [skewMillis] is set. */
internal class UpdateClock(
  var skewMillis: Long = 0L,
) : Clock {
  private var sentAt = 0L

  fun see(update: DashboardUpdate) {
    val header =
      when {
        update.hasStart() -> update.start.header
        update.hasChange() -> update.change.header
        else -> return
      }
    sentAt = header.sentAtMillis
  }

  override fun now(): Instant = Instant.fromEpochMilliseconds(sentAt + skewMillis)
}

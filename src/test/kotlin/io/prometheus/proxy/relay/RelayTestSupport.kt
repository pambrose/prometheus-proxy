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
import io.prometheus.grpc.DashboardUpdate
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeTrue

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

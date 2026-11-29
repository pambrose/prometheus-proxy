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

package io.prometheus.agent.relay

import io.prometheus.agent.AgentActivityEntry
import io.prometheus.agent.AgentPathManager.RegistrationFailure
import io.prometheus.agent.AgentScrapeRecord
import io.prometheus.agent.ShownFailure
import io.prometheus.agent.dashboard.AgentPathView
import io.prometheus.agent.dashboard.AgentSnapshot
import io.prometheus.agent.dashboard.ConnectionView
import io.prometheus.agent.dashboard.DiscoveryView
import io.prometheus.agent.dashboard.EndpointView
import io.prometheus.agent.dashboard.FilterView
import io.prometheus.common.AgentValues
import io.prometheus.common.dashboard.ScrapeSummary
import io.prometheus.common.dashboard.SettingsGroup
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.DashboardUpdateKt
import io.prometheus.grpc.RelayActivityEntry
import io.prometheus.grpc.RelayConnection
import io.prometheus.grpc.RelayDiscovery
import io.prometheus.grpc.RelayEndpoint
import io.prometheus.grpc.RelayFailure
import io.prometheus.grpc.RelayFilter
import io.prometheus.grpc.RelayHeader
import io.prometheus.grpc.RelayPath
import io.prometheus.grpc.RelayRegistrationFailure
import io.prometheus.grpc.RelayScrape
import io.prometheus.grpc.RelayScrapeSummary
import io.prometheus.grpc.RelaySettingsGroup
import io.prometheus.grpc.dashboardUpdate
import io.prometheus.grpc.relayActivityEntry
import io.prometheus.grpc.relayConnection
import io.prometheus.grpc.relayDiscovery
import io.prometheus.grpc.relayEndpoint
import io.prometheus.grpc.relayFailure
import io.prometheus.grpc.relayFilter
import io.prometheus.grpc.relayHeader
import io.prometheus.grpc.relayPath
import io.prometheus.grpc.relayRegistrationFailure
import io.prometheus.grpc.relayScrape
import io.prometheus.grpc.relayScrapeSummary
import io.prometheus.grpc.relaySetting
import io.prometheus.grpc.relaySettingsGroup
import io.prometheus.grpc.relaySkipped
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Encodes the agent's dashboard views as the relay's protocol messages. Encode only: the proxy decodes them its own
 * way, bounding each value as it does (see `proxy.internal.maxAgentFieldLength`).
 *
 * Enums travel as their names, an [Instant] as epoch milliseconds (0 for none), and a retry's time mark as the
 * milliseconds left, floored at 0.
 */
internal object RelayCodec {
  /** The largest a relay message may serialize to, which the encoders' callers keep each message within. */
  const val MAX_MESSAGE_BYTES = 1_048_576

  /** The most characters any string of a message keeps, so a message's size is bounded by its row counts. */
  const val MAX_FIELD_CHARS = 4_096

  /** The most entries of a list in the header or a filter, the first ones. */
  const val MAX_LIST = 1_000

  /** The most scrape records a path sends, the newest. */
  const val MAX_HISTORY = 100

  /** An update of [agentId]'s, which every update names, as [block] fills it. */
  fun update(
    agentId: String,
    block: DashboardUpdateKt.Dsl.() -> Unit,
  ): DashboardUpdate {
    val id = agentId
    return dashboardUpdate {
      this.agentId = id
      block()
    }
  }

  /** The agent-level parts of [snapshot]: everything but its paths, settings, and activity. */
  fun header(
    snapshot: AgentSnapshot,
    clock: Clock = Clock.System,
  ): RelayHeader =
    relayHeader {
      agentName = cut(snapshot.agentName)
      agentId = cut(snapshot.agentId)
      launchId = cut(snapshot.launchId)
      uptimeMillis = snapshot.uptime.inWholeMilliseconds
      backlog = snapshot.backlog
      connection = connection(snapshot.connection)
      snapshot.discovery?.also { discovery = discovery(it) }
      pathHistorySize = snapshot.pathHistorySize
      scrapeNowEnabled = snapshot.scrapeNowEnabled
      sentAtMillis = clock.now().toEpochMilliseconds()
    }

  /** [path] as its row carries it, which is what the row is known by: cut, as every string is. */
  fun pathKey(path: String): String = cut(path)

  /** One path row, with its failure, filter, and scrape history. */
  fun path(view: AgentPathView): RelayPath =
    relayPath {
      path = pathKey(view.path)
      source = view.source.name
      url = cut(view.url)
      state = view.state.name
      name = cut(view.name)
      labels = cut(view.labels)
      view.failure?.also { failure = registrationFailure(it) }
      view.filter?.also { filter = filter(it) }
      history.addAll(view.history.take(MAX_HISTORY).map(::scrape))
    }

  fun settings(groups: List<SettingsGroup>): List<RelaySettingsGroup> =
    groups.map { group ->
      relaySettingsGroup {
        title = cut(group.title)
        rows.addAll(
          group.rows.map { row ->
            relaySetting {
              name = cut(row.name)
              value = cut(row.value)
              atMillis = millis(row.at)
            }
          },
        )
      }
    }

  fun activity(entries: List<AgentActivityEntry>): List<RelayActivityEntry> =
    entries.map { entry ->
      relayActivityEntry {
        atMillis = entry.at.toEpochMilliseconds()
        kind = entry.kind.name
        paths.addAll(entry.paths.map(::cut))
        count = entry.count
        detail = cut(entry.detail)
        group = cut(entry.group)
        pathCount = entry.pathCount
      }
    }

  fun summary(summary: ScrapeSummary): RelayScrapeSummary =
    relayScrapeSummary {
      path = cut(summary.path)
      statusCode = summary.statusCode.value
      outcome = cut(summary.outcome)
      durationMillis = summary.durationMillis
      bytes = summary.bytes
      contentType = cut(summary.contentType)
      families = summary.families
      samples = summary.samples
      hasEof = summary.hasEof
      failure = cut(summary.failure)
      excerpt = cut(summary.excerpt)
      isWhole = summary.isWhole
      summary.filteredBytes?.also { filteredBytes = it }
    }

  // A string cut to MAX_FIELD_CHARS, never in the middle of a surrogate pair.
  private fun cut(text: String): String = AgentValues.truncate(text, MAX_FIELD_CHARS)

  private fun millis(at: Instant?): Long = at?.toEpochMilliseconds() ?: 0L

  private fun failure(shown: ShownFailure): RelayFailure =
    relayFailure {
      message = cut(shown.message)
      atMillis = shown.at.toEpochMilliseconds()
    }

  private fun connection(view: ConnectionView): RelayConnection =
    relayConnection {
      state = view.state.name
      endpoints.addAll(view.endpoints.take(MAX_LIST).map(::endpoint))
      sinceMillis = millis(view.since)
      connects = view.connects
      transport = cut(view.transport)
      tokenSet = view.tokenSet
    }

  private fun endpoint(view: EndpointView): RelayEndpoint =
    relayEndpoint {
      spec = cut(view.spec)
      current = view.current
      view.failure?.also { failure = failure(it) }
    }

  private fun discovery(view: DiscoveryView): RelayDiscovery =
    relayDiscovery {
      file = cut(view.file)
      intervalSecs = view.intervalSecs
      view.failure?.also { failure = failure(it) }
      entries = view.entries
      skipped.addAll(
        view.skipped.take(MAX_LIST).map { (skippedPath, skippedUrl) ->
          relaySkipped {
            path = cut(skippedPath)
            url = cut(skippedUrl)
          }
        },
      )
      collisions.addAll(view.collisions.take(MAX_LIST).map(::cut))
      duplicates.addAll(view.duplicates.take(MAX_LIST).map(::cut))
    }

  private fun registrationFailure(view: RegistrationFailure): RelayRegistrationFailure =
    relayRegistrationFailure {
      reason = failure(view.reason)
      refused = view.refused
      retrying = view.retrying
      retryInMillis = view.retryAt?.let { (-it.elapsedNow()).inWholeMilliseconds.coerceAtLeast(0L) } ?: -1L
      takenOver = view.takenOver
    }

  private fun filter(view: FilterView): RelayFilter =
    relayFilter {
      allow.addAll(view.allow.take(MAX_LIST).map(::cut))
      deny.addAll(view.deny.take(MAX_LIST).map(::cut))
      linesDropped = view.linesDropped
      bytesSaved = view.bytesSaved
      failedOpen = cut(view.failedOpen.orEmpty())
    }

  private fun scrape(record: AgentScrapeRecord): RelayScrape =
    relayScrape {
      statusCode = record.statusCode
      outcome = cut(record.outcome)
      durationMillis = record.durationMillis
      bytes = record.bytes
      filteredBytes = record.filteredBytes
      gzipped = record.gzipped
      chunked = record.chunked
      failure = cut(record.failure)
      fromProxyDashboard = record.fromProxyDashboard
      atMillis = record.at.toEpochMilliseconds()
    }
}

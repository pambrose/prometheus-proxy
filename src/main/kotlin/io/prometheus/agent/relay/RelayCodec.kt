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
import io.prometheus.common.dashboard.ScrapeSummary
import io.prometheus.common.dashboard.SettingsGroup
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

  /** The agent-level parts of [snapshot]: everything but its paths, settings, and activity. */
  fun header(snapshot: AgentSnapshot): RelayHeader =
    relayHeader {
      agentName = snapshot.agentName
      agentId = snapshot.agentId
      launchId = snapshot.launchId
      uptimeMillis = snapshot.uptime.inWholeMilliseconds
      backlog = snapshot.backlog
      connection = connection(snapshot.connection)
      snapshot.discovery?.also { discovery = discovery(it) }
      pathHistorySize = snapshot.pathHistorySize
      scrapeNowEnabled = snapshot.scrapeNowEnabled
    }

  /** One path row, with its failure, filter, and scrape history. */
  fun path(view: AgentPathView): RelayPath =
    relayPath {
      path = view.path
      source = view.source.name
      url = view.url
      state = view.state.name
      name = view.name
      labels = view.labels
      view.failure?.also { failure = registrationFailure(it) }
      view.filter?.also { filter = filter(it) }
      history.addAll(view.history.map(::scrape))
    }

  fun settings(groups: List<SettingsGroup>): List<RelaySettingsGroup> =
    groups.map { group ->
      relaySettingsGroup {
        title = group.title
        rows.addAll(
          group.rows.map { row ->
            relaySetting {
              name = row.name
              value = row.value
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
        paths.addAll(entry.paths)
        count = entry.count
        detail = entry.detail
        group = entry.group
        pathCount = entry.pathCount
      }
    }

  fun summary(summary: ScrapeSummary): RelayScrapeSummary =
    relayScrapeSummary {
      path = summary.path
      statusCode = summary.statusCode.value
      outcome = summary.outcome
      durationMillis = summary.durationMillis
      bytes = summary.bytes
      contentType = summary.contentType
      families = summary.families
      samples = summary.samples
      hasEof = summary.hasEof
      failure = summary.failure
      excerpt = summary.excerpt
      isWhole = summary.isWhole
      summary.filteredBytes?.also { filteredBytes = it }
    }

  private fun millis(at: Instant?): Long = at?.toEpochMilliseconds() ?: 0L

  private fun failure(shown: ShownFailure): RelayFailure =
    relayFailure {
      message = shown.message
      atMillis = shown.at.toEpochMilliseconds()
    }

  private fun connection(view: ConnectionView): RelayConnection =
    relayConnection {
      state = view.state.name
      endpoints.addAll(view.endpoints.map(::endpoint))
      sinceMillis = millis(view.since)
      connects = view.connects
      transport = view.transport
      tokenSet = view.tokenSet
    }

  private fun endpoint(view: EndpointView): RelayEndpoint =
    relayEndpoint {
      spec = view.spec
      current = view.current
      view.failure?.also { failure = failure(it) }
    }

  private fun discovery(view: DiscoveryView): RelayDiscovery =
    relayDiscovery {
      file = view.file
      intervalSecs = view.intervalSecs
      view.failure?.also { failure = failure(it) }
      entries = view.entries
      skipped.addAll(
        view.skipped.map { (skippedPath, skippedUrl) ->
          relaySkipped {
            path = skippedPath
            url = skippedUrl
          }
        },
      )
      collisions.addAll(view.collisions)
      duplicates.addAll(view.duplicates)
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
      allow.addAll(view.allow)
      deny.addAll(view.deny)
      linesDropped = view.linesDropped
      bytesSaved = view.bytesSaved
      failedOpen = view.failedOpen.orEmpty()
    }

  private fun scrape(record: AgentScrapeRecord): RelayScrape =
    relayScrape {
      statusCode = record.statusCode
      outcome = record.outcome
      durationMillis = record.durationMillis
      bytes = record.bytes
      filteredBytes = record.filteredBytes
      gzipped = record.gzipped
      chunked = record.chunked
      failure = record.failure
      fromProxyDashboard = record.fromProxyDashboard
      atMillis = record.at.toEpochMilliseconds()
    }
}

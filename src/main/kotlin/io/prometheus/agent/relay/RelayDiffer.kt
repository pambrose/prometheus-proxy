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

import com.google.protobuf.CodedOutputStream
import com.google.protobuf.Empty
import com.google.protobuf.MessageLite
import io.prometheus.agent.AgentActivityEntry
import io.prometheus.agent.dashboard.AgentPathView
import io.prometheus.agent.dashboard.AgentSnapshot
import io.prometheus.common.AgentValues
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.DashboardUpdateKt
import io.prometheus.grpc.RelayActivityChange
import io.prometheus.grpc.RelayChange
import io.prometheus.grpc.RelayConnection
import io.prometheus.grpc.RelayDiscovery
import io.prometheus.grpc.RelayFilter
import io.prometheus.grpc.RelayHeader
import io.prometheus.grpc.RelayPath
import io.prometheus.grpc.RelayPaths
import io.prometheus.grpc.RelaySettingsGroup
import io.prometheus.grpc.RelayStart
import io.prometheus.grpc.relayActivityChange
import io.prometheus.grpc.relayChange
import io.prometheus.grpc.relayPaths
import io.prometheus.grpc.relayStart

/**
 * Turns the agent's snapshots into the relay's updates: a full state, in messages of at most [maxMessageBytes], then
 * only what changed since the last one sent. Not thread safe: the one relay task that sends owns it.
 *
 * Every update carries [agentId]. A path is changed when its [RelayPath] differs from the one last sent; one whose view
 * equals the one last sent isn't encoded again, since only a retry's countdown, which isn't compared, could differ.
 */
internal class RelayDiffer(
  private val agentId: String,
  private val maxMessageBytes: Int = RelayCodec.MAX_MESSAGE_BYTES,
) {
  // What was last sent, each row as compared, and the view each was encoded from, both by its row's path
  // (RelayCodec.pathKey). The views are the last snapshot's, held while the proxy watches, so an unchanged one isn't
  // encoded again.
  private var sentPaths: Map<String, RelayPath>? = null
  private var sentViews: Map<String, AgentPathView> = emptyMap()
  private var sentActivity: List<AgentActivityEntry> = emptyList()
  private var sentChangeCount = 0L

  // How many entries of the feed are sent, fewer once a message couldn't hold them all.
  private var feedLimit = Int.MAX_VALUE

  // What an update adds around its message: the agent ID, and the oneof field's tag and length prefix.
  private val envelopeBytes =
    CodedOutputStream.computeStringSize(DashboardUpdate.AGENT_ID_FIELD_NUMBER, agentId) + ENVELOPE_SLACK_BYTES

  /** A full state of [snapshot]: `start`, the paths in batches, then `end`. */
  fun full(snapshot: AgentSnapshot): List<DashboardUpdate> {
    val rows = snapshot.paths.map { fitRow(RelayCodec.path(it)) }
    feedLimit = Int.MAX_VALUE
    val startHeader = fitHeader(RelayCodec.header(snapshot))
    val headerOnly =
      relayStart {
        header = startHeader
        activityChangeCount = snapshot.activityChangeCount
      }
    // Settings go in whole while they fit beside the header, and lose rows from the end when they don't.
    val settings =
      fitSettings(
        RelayCodec.settings(snapshot.settings),
        maxMessageBytes - envelopeBytes - headerOnly.serializedSize - 16,
      )
    val bare = headerOnly.toBuilder().addAllSettings(settings).build()
    // The newest entries that fit; the feed the proxy holds is exactly what is sent.
    val encoded = RelayCodec.activity(snapshot.activity)
    val kept =
      fitCount(
        encoded,
        encoded.size,
        maxMessageBytes - envelopeBytes - bare.serializedSize,
        RelayStart.ACTIVITY_FIELD_NUMBER,
      )
    if (kept < encoded.size) feedLimit = kept
    val start = bare.toBuilder().addAllActivity(encoded.take(kept)).build()
    val updates = mutableListOf(update { this.start = start })
    updates += batches(rows)
    updates += update { end = Empty.getDefaultInstance() }
    remember(snapshot.activity.take(kept), snapshot.activityChangeCount, rows.associate { it.path to normalized(it) })
    sentViews = viewsByKey(snapshot)
    return updates
  }

  /** What changed in [snapshot] since the last update this sent; only after [full], and not after [reset]. */
  fun changes(snapshot: AgentSnapshot): List<DashboardUpdate> {
    val before = checkNotNull(sentPaths) { "changes() needs a full() first" }
    val now = HashMap<String, RelayPath>(snapshot.paths.size)
    val changed = snapshot.paths.mapNotNull { changedRow(it, before, now) }
    val removed = before.keys.filter { it !in now }
    val header = fitHeader(RelayCodec.header(snapshot))
    var feed = sentActivity
    var activityChange: RelayActivityChange? = null
    if (snapshot.activityChangeCount != sentChangeCount) {
      val fixed =
        CodedOutputStream.computeMessageSize(RelayChange.HEADER_FIELD_NUMBER, header) +
          removed.sumOf { CodedOutputStream.computeStringSize(RelayChange.REMOVED_PATHS_FIELD_NUMBER, it) }
      val result = activityChange(snapshot, maxMessageBytes - envelopeBytes - fixed - ACTIVITY_SLACK_BYTES)
      activityChange = result.change
      feed = result.sent
    }
    val head =
      relayChange {
        this.header = header
        removedPaths.addAll(removed)
        activityChange?.also { activity = it }
      }
    // A mass removal that no change can hold goes as a full state, which always fits.
    if (head.serializedSize + envelopeBytes > maxMessageBytes) return full(snapshot)
    val fitting =
      fitCount(
        changed,
        changed.size,
        maxMessageBytes - envelopeBytes - head.serializedSize,
        RelayChange.PATHS_FIELD_NUMBER,
      )
    val first = update { change = head.toBuilder().addAllPaths(changed.take(fitting)).build() }
    val updates = mutableListOf(first)
    updates += batches(changed.drop(fitting))
    remember(feed, snapshot.activityChangeCount, now)
    sentViews = viewsByKey(snapshot)
    return updates
  }

  private fun viewsByKey(snapshot: AgentSnapshot): Map<String, AgentPathView> =
    snapshot.paths.associateBy { RelayCodec.pathKey(it.path) }

  // The row of [view] when it differs from the one last sent, in [before], else null; either way put in [now] as
  // compared. A view that is the one last sent keeps its row unencoded.
  private fun changedRow(
    view: AgentPathView,
    before: Map<String, RelayPath>,
    now: MutableMap<String, RelayPath>,
  ): RelayPath? {
    val key = RelayCodec.pathKey(view.path)
    val sent = before[key]
    if (sent != null && sentViews[key] == view) {
      now[key] = sent
      return null
    }
    val row = fitRow(RelayCodec.path(view))
    val compared = normalized(row)
    now[row.path] = compared
    return row.takeIf { sent != compared }
  }

  /** Forgets what was sent, so the next call must be [full]. */
  fun reset() {
    sentPaths = null
    sentViews = emptyMap()
    sentActivity = emptyList()
    sentChangeCount = 0L
    feedLimit = Int.MAX_VALUE
  }

  // What was sent, each row [compared] as normalized.
  private fun remember(
    feed: List<AgentActivityEntry>,
    changeCount: Long,
    compared: Map<String, RelayPath>,
  ) {
    sentPaths = compared
    sentActivity = feed
    sentChangeCount = changeCount
  }

  // A row as compared: any scheduled retry equals any other, since the proxy counts the time down itself.
  private fun normalized(row: RelayPath): RelayPath =
    if (row.hasFailure() && row.failure.retryInMillis >= 0L) {
      row.toBuilder().apply { failureBuilder.retryInMillis = 0L }.build()
    } else {
      row
    }

  private class FeedChange(
    val change: RelayActivityChange,
    val sent: List<AgentActivityEntry>,
  )

  // The feed's change within [budget] bytes: new head lines over a kept tail, else the whole feed, cut to fit.
  private fun activityChange(
    snapshot: AgentSnapshot,
    budget: Int,
  ): FeedChange {
    val feed = snapshot.activity.take(feedLimit)
    val headSize = feed.indexOfFirst { it in sentActivity }.let { if (it < 0) feed.size else it }
    val tailFrom = if (headSize < feed.size) sentActivity.indexOf(feed[headSize]) else -1
    val rest = feed.subList(headSize, feed.size)
    val keepsTail = tailFrom >= 0 && rest == sentActivity.drop(tailFrom).take(rest.size)
    val natural = if (keepsTail) headSize else feed.size
    // The new lines alone, usually, and the whole feed only when they don't fit.
    val naturalHead = RelayCodec.activity(feed.take(natural))
    val field = RelayActivityChange.HEAD_FIELD_NUMBER
    val fits = fitCount(naturalHead, natural, budget, field) == natural
    val encoded = if (fits) naturalHead else RelayCodec.activity(feed)
    val sentHead = if (fits) natural else fitCount(encoded, feed.size, budget, field)
    if (!fits) feedLimit = sentHead
    val tail = if (fits && keepsTail) tailFrom else -1
    return FeedChange(
      relayActivityChange {
        head.addAll(encoded.take(sentHead))
        this.tailFrom = tail
        changeCount = snapshot.activityChangeCount
      },
      if (fits) feed else feed.take(sentHead),
    )
  }

  // How many of the first [upTo] [entries] fit in [budget] bytes as repeated field [field].
  private fun fitCount(
    entries: List<MessageLite>,
    upTo: Int,
    budget: Int,
    field: Int,
  ): Int {
    var used = 0
    var count = 0
    while (count < upTo) {
      used += CodedOutputStream.computeMessageSize(field, entries[count])
      if (used > budget) break
      count++
    }
    return count
  }

  // The rows in `paths` updates, each as full as the limit allows, tracking the running size.
  private fun batches(rows: List<RelayPath>): List<DashboardUpdate> {
    val updates = mutableListOf<DashboardUpdate>()
    var batch = mutableListOf<RelayPath>()
    var size = envelopeBytes
    for (row in rows) {
      val added = CodedOutputStream.computeMessageSize(RelayPaths.PATHS_FIELD_NUMBER, row)
      if (batch.isNotEmpty() && size + added > maxMessageBytes) {
        updates += pathsUpdate(batch)
        batch = mutableListOf()
        size = envelopeBytes
      }
      batch += row
      size += added
    }
    if (batch.isNotEmpty()) updates += pathsUpdate(batch)
    return updates
  }

  private fun pathsUpdate(rows: List<RelayPath>): DashboardUpdate =
    update {
      paths = relayPaths { this.paths.addAll(rows) }
    }

  // The row, shrunk until a `paths` message can hold it alone: its history from the oldest, then its filter's patterns
  // from the end, then its url, labels, and name cut short.
  private fun fitRow(row: RelayPath): RelayPath {
    val limit = maxMessageBytes - envelopeBytes - ROW_SLACK_BYTES
    if (row.serializedSize <= limit) return row
    val b = row.toBuilder()

    fun excess() = b.build().serializedSize - limit
    val history = b.historyList
    val keepHistory = kept(history, excess(), RelayPath.HISTORY_FIELD_NUMBER)
    b.clearHistory().addAllHistory(history.take(keepHistory))
    if (excess() > 0 && b.hasFilter()) {
      val allow = b.filter.allowList
      val keepAllow = keptStrings(allow, excess(), RelayFilter.ALLOW_FIELD_NUMBER)
      b.filterBuilder.clearAllow().addAllAllow(allow.take(keepAllow))
      val deny = b.filter.denyList
      if (excess() > 0) {
        val keepDeny = keptStrings(deny, excess(), RelayFilter.DENY_FIELD_NUMBER)
        b.filterBuilder.clearDeny().addAllDeny(deny.take(keepDeny))
      }
    }
    if (excess() > 0) {
      b.url = AgentValues.truncate(b.url, SHORT_FIELD_CHARS)
      b.labels = AgentValues.truncate(b.labels, SHORT_FIELD_CHARS)
      b.name = AgentValues.truncate(b.name, SHORT_FIELD_CHARS)
    }
    return b.build()
  }

  // The header, shrunk until a `start` or `change` can hold it alone: its discovery's lists from the end, then its
  // endpoints but the current one.
  private fun fitHeader(header: RelayHeader): RelayHeader {
    val limit = maxMessageBytes - envelopeBytes - HEADER_SLACK_BYTES
    if (header.serializedSize <= limit) return header
    val b = header.toBuilder()

    repeat(2) {
      if (b.hasDiscovery() && b.excessOver(limit) > 0) trimDiscovery(b, limit)
      if (b.excessOver(limit) > 0) dropEndpoints(b, b.excessOver(limit))
    }
    return b.build()
  }

  private fun RelayHeader.Builder.excessOver(limit: Int): Int = build().serializedSize - limit

  // The discovery's skipped entries, then its collisions, then its duplicates, from the end.
  private fun trimDiscovery(
    b: RelayHeader.Builder,
    limit: Int,
  ) {
    val skipped = b.discovery.skippedList
    val keepSkipped = kept(skipped, b.excessOver(limit), RelayDiscovery.SKIPPED_FIELD_NUMBER)
    b.discoveryBuilder.clearSkipped().addAllSkipped(skipped.take(keepSkipped))
    val collisions = b.discovery.collisionsList
    if (b.excessOver(limit) > 0) {
      val keepCollisions = keptStrings(collisions, b.excessOver(limit), RelayDiscovery.COLLISIONS_FIELD_NUMBER)
      b.discoveryBuilder.clearCollisions().addAllCollisions(collisions.take(keepCollisions))
    }
    val duplicates = b.discovery.duplicatesList
    if (b.excessOver(limit) > 0) {
      val keepDuplicates = keptStrings(duplicates, b.excessOver(limit), RelayDiscovery.DUPLICATES_FIELD_NUMBER)
      b.discoveryBuilder.clearDuplicates().addAllDuplicates(duplicates.take(keepDuplicates))
    }
  }

  // The endpoints but the current one, from the end, until [excess] bytes are gone.
  private fun dropEndpoints(
    b: RelayHeader.Builder,
    excess: Int,
  ) {
    val endpoints = b.connection.endpointsList
    var over = excess
    val dropped = mutableSetOf<Int>()
    for (i in endpoints.indices.reversed()) {
      if (over <= 0) break
      if (!endpoints[i].current) {
        dropped += i
        over -= CodedOutputStream.computeMessageSize(RelayConnection.ENDPOINTS_FIELD_NUMBER, endpoints[i])
      }
    }
    b.connectionBuilder.clearEndpoints().addAllEndpoints(endpoints.filterIndexed { i, _ -> i !in dropped })
  }

  // The settings groups that fit in [budget] bytes, the last of them losing rows from the end.
  private fun fitSettings(
    groups: List<RelaySettingsGroup>,
    budget: Int,
  ): List<RelaySettingsGroup> {
    var used = 0
    val whole =
      groups.takeWhile {
        val size = CodedOutputStream.computeMessageSize(RelayStart.SETTINGS_FIELD_NUMBER, it)
        (used + size <= budget).also { fits -> if (fits) used += size }
      }
    val next = groups.getOrNull(whole.size) ?: return whole
    val bareGroup = next.toBuilder().clearRows().build()
    var rowsBudget = budget - used - CodedOutputStream.computeMessageSize(RelayStart.SETTINGS_FIELD_NUMBER, bareGroup)
    val rows =
      next.rowsList.takeWhile {
        rowsBudget -= CodedOutputStream.computeMessageSize(RelaySettingsGroup.ROWS_FIELD_NUMBER, it)
        rowsBudget >= 0
      }
    return if (rows.isEmpty()) whole else whole + next.toBuilder().clearRows().addAllRows(rows).build()
  }

  // How many of [items] to keep, dropping from the end until at least [excess] bytes are gone.
  private fun kept(
    items: List<MessageLite>,
    excess: Int,
    field: Int,
  ): Int = keptBy(items.size, excess) { CodedOutputStream.computeMessageSize(field, items[it]) }

  private fun keptStrings(
    items: List<String>,
    excess: Int,
    field: Int,
  ): Int = keptBy(items.size, excess) { CodedOutputStream.computeStringSize(field, items[it]) }

  private inline fun keptBy(
    size: Int,
    excess: Int,
    sizeOf: (Int) -> Int,
  ): Int {
    var dropped = 0
    var keep = size
    while (keep > 0 && dropped < excess) {
      keep--
      dropped += sizeOf(keep)
    }
    return keep
  }

  private fun update(block: DashboardUpdateKt.Dsl.() -> Unit): DashboardUpdate = RelayCodec.update(agentId, block)

  private companion object {
    const val ROW_SLACK_BYTES = 16
    const val HEADER_SLACK_BYTES = 64
    const val SHORT_FIELD_CHARS = 256

    // The activity field's tag and length prefix, and its tail_from and change_count.
    const val ACTIVITY_SLACK_BYTES = 32

    // The oneof field's tag (1 byte) and its length prefix (at most 5).
    const val ENVELOPE_SLACK_BYTES = 6
  }
}

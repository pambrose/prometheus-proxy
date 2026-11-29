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
import io.prometheus.agent.dashboard.AgentSnapshot
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.DashboardUpdateKt
import io.prometheus.grpc.RelayActivityChange
import io.prometheus.grpc.RelayActivityEntry
import io.prometheus.grpc.RelayHeader
import io.prometheus.grpc.RelayPath
import io.prometheus.grpc.RelaySettingsGroup
import io.prometheus.grpc.dashboardUpdate
import io.prometheus.grpc.relayActivityChange
import io.prometheus.grpc.relayChange
import io.prometheus.grpc.relayPaths
import io.prometheus.grpc.relayStart

/**
 * Turns the agent's snapshots into the relay's updates: a full state, in messages of at most [maxMessageBytes], then
 * only what changed since the last one sent. Not thread safe: the one relay task that sends owns it.
 *
 * Every update carries [agentId]. A path is changed when its [RelayPath] differs from the one last sent.
 */
internal class RelayDiffer(
  private val agentId: String,
  private val maxMessageBytes: Int = RelayCodec.MAX_MESSAGE_BYTES,
) {
  private var sentPaths: Map<String, RelayPath>? = null
  private var sentActivity: List<AgentActivityEntry> = emptyList()
  private var sentChangeCount = 0L

  // How many entries of the feed are sent, fewer once a message couldn't hold them all.
  private var feedLimit = Int.MAX_VALUE

  // What an update adds around its message: the agent ID, and the oneof field's tag and length prefix.
  private val envelopeBytes = CodedOutputStream.computeStringSize(1, agentId) + ENVELOPE_SLACK_BYTES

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
      fitCount(encoded, encoded.size, maxMessageBytes - envelopeBytes - bare.serializedSize, START_ACTIVITY_FIELD)
    if (kept < encoded.size) feedLimit = kept
    val start = bare.toBuilder().addAllActivity(encoded.take(kept)).build()
    val updates = mutableListOf(update { this.start = start })
    updates += batches(rows)
    updates += update { end = Empty.getDefaultInstance() }
    remember(snapshot.activity.take(kept), snapshot.activityChangeCount, rows)
    return updates
  }

  /** What changed in [snapshot] since the last update this sent; only after [full], and not after [reset]. */
  fun changes(snapshot: AgentSnapshot): List<DashboardUpdate> {
    val before = checkNotNull(sentPaths) { "changes() needs a full() first" }
    val rows = snapshot.paths.map { fitRow(RelayCodec.path(it)) }
    val now = rows.associateBy { it.path }
    val changed = rows.filter { before[it.path] != normalized(it) }
    val removed = before.keys.filter { it !in now }
    val header = fitHeader(RelayCodec.header(snapshot))
    var feed = sentActivity
    var activityChange: RelayActivityChange? = null
    if (snapshot.activityChangeCount != sentChangeCount) {
      val fixed =
        CodedOutputStream.computeMessageSize(1, header) + removed.sumOf { CodedOutputStream.computeStringSize(2, it) }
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
    var size = head.serializedSize + envelopeBytes
    var fitting = 0
    while (fitting < changed.size) {
      val added = rowBytes(CHANGE_PATHS_FIELD, changed[fitting])
      if (size + added > maxMessageBytes) break
      size += added
      fitting++
    }
    val first = update { change = head.toBuilder().addAllPaths(changed.take(fitting)).build() }
    val updates = mutableListOf(first)
    updates += batches(changed.drop(fitting))
    remember(feed, snapshot.activityChangeCount, rows)
    return updates
  }

  /** Forgets what was sent, so the next call must be [full]. */
  fun reset() {
    sentPaths = null
    sentActivity = emptyList()
    sentChangeCount = 0L
    feedLimit = Int.MAX_VALUE
  }

  private fun remember(
    feed: List<AgentActivityEntry>,
    changeCount: Long,
    rows: List<RelayPath>,
  ) {
    sentPaths = rows.associate { it.path to normalized(it) }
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
    val encoded = RelayCodec.activity(feed)
    val headSize = feed.indexOfFirst { it in sentActivity }.let { if (it < 0) feed.size else it }
    val tailFrom = if (headSize < feed.size) sentActivity.indexOf(feed[headSize]) else -1
    val rest = feed.subList(headSize, feed.size)
    val keepsTail = tailFrom >= 0 && rest == sentActivity.drop(tailFrom).take(rest.size)
    val natural = if (keepsTail) headSize else feed.size
    val fits = fitCount(encoded, natural, budget, CHANGE_ACTIVITY_FIELD) == natural
    val sentHead = if (fits) natural else fitCount(encoded, feed.size, budget, CHANGE_ACTIVITY_FIELD)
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
    entries: List<RelayActivityEntry>,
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
      val added = rowBytes(PATHS_FIELD, row)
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
    paths =
    relayPaths { this.paths.addAll(rows) }
  }

  // The row, shrunk until a `paths` message can hold it alone: its history from the oldest, then its filter's patterns
  // from the end, then its url, labels, and name cut short.
  private fun fitRow(row: RelayPath): RelayPath {
    val limit = maxMessageBytes - envelopeBytes - ROW_SLACK_BYTES
    if (row.serializedSize <= limit) return row
    val b = row.toBuilder()

    fun excess() = b.build().serializedSize - limit
    val history = b.historyList
    val keepHistory = kept(history, excess(), HISTORY_FIELD)
    b.clearHistory().addAllHistory(history.take(keepHistory))
    if (excess() > 0 && b.hasFilter()) {
      val allow = b.filter.allowList
      val keepAllow = keptStrings(allow, excess(), 1)
      b.filterBuilder.clearAllow().addAllAllow(allow.take(keepAllow))
      val deny = b.filter.denyList
      if (excess() > 0) {
        val keepDeny = keptStrings(deny, excess(), 2)
        b.filterBuilder.clearDeny().addAllDeny(deny.take(keepDeny))
      }
    }
    if (excess() > 0) {
      b.url = b.url.take(SHORT_FIELD_CHARS)
      b.labels = b.labels.take(SHORT_FIELD_CHARS)
      b.name = b.name.take(SHORT_FIELD_CHARS)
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
    val keepSkipped = kept(skipped, b.excessOver(limit), SKIPPED_FIELD)
    b.discoveryBuilder.clearSkipped().addAllSkipped(skipped.take(keepSkipped))
    val collisions = b.discovery.collisionsList
    if (b.excessOver(limit) > 0) {
      val keepCollisions = keptStrings(collisions, b.excessOver(limit), 6)
      b.discoveryBuilder.clearCollisions().addAllCollisions(collisions.take(keepCollisions))
    }
    val duplicates = b.discovery.duplicatesList
    if (b.excessOver(limit) > 0) {
      val keepDuplicates = keptStrings(duplicates, b.excessOver(limit), 7)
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
        over -= CodedOutputStream.computeMessageSize(ENDPOINTS_FIELD, endpoints[i])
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
        val size = CodedOutputStream.computeMessageSize(START_SETTINGS_FIELD, it)
        (used + size <= budget).also { fits -> if (fits) used += size }
      }
    val next = groups.getOrNull(whole.size) ?: return whole
    var rowsBudget = budget - used - computeMessageSize(next.toBuilder().clearRows().build())
    val rows =
      next.rowsList.takeWhile {
        rowsBudget -= CodedOutputStream.computeMessageSize(GROUP_ROWS_FIELD, it)
        rowsBudget >= 0
      }
    return if (rows.isEmpty()) whole else whole + next.toBuilder().clearRows().addAllRows(rows).build()
  }

  private fun computeMessageSize(group: RelaySettingsGroup): Int =
    CodedOutputStream.computeMessageSize(START_SETTINGS_FIELD, group)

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

  private fun rowBytes(
    field: Int,
    row: RelayPath,
  ): Int = CodedOutputStream.computeMessageSize(field, row)

  private fun update(block: DashboardUpdateKt.Dsl.() -> Unit): DashboardUpdate {
    val agent = agentId
    return dashboardUpdate {
      agentId = agent
      block()
    }
  }

  private companion object {
    const val PATHS_FIELD = 1
    const val CHANGE_PATHS_FIELD = 4
    const val START_ACTIVITY_FIELD = 3
    const val START_SETTINGS_FIELD = 2
    const val GROUP_ROWS_FIELD = 2
    const val HISTORY_FIELD = 9
    const val SKIPPED_FIELD = 5
    const val ENDPOINTS_FIELD = 2
    const val ROW_SLACK_BYTES = 16
    const val HEADER_SLACK_BYTES = 64
    const val SHORT_FIELD_CHARS = 256
    const val CHANGE_ACTIVITY_FIELD = 1

    // The activity field's tag and length prefix, and its tail_from and change_count.
    const val ACTIVITY_SLACK_BYTES = 32

    // The oneof field's tag (1 byte) and its length prefix (at most 5).
    const val ENVELOPE_SLACK_BYTES = 6
  }
}

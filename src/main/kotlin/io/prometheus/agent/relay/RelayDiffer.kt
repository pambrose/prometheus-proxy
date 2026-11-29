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
import io.prometheus.agent.AgentActivityEntry
import io.prometheus.agent.dashboard.AgentSnapshot
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.DashboardUpdateKt
import io.prometheus.grpc.RelayActivityChange
import io.prometheus.grpc.RelayPath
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

  // What an update adds around its message: the agent ID, and the oneof field's tag and length prefix.
  private val envelopeBytes = CodedOutputStream.computeStringSize(1, agentId) + ENVELOPE_SLACK_BYTES

  /** A full state of [snapshot]: `start`, the paths in batches, then `end`. */
  fun full(snapshot: AgentSnapshot): List<DashboardUpdate> {
    val rows = snapshot.paths.map(RelayCodec::path)
    val start =
      relayStart {
        header = RelayCodec.header(snapshot)
        settings.addAll(RelayCodec.settings(snapshot.settings))
        activity.addAll(RelayCodec.activity(snapshot.activity))
        activityChangeCount = snapshot.activityChangeCount
      }
    val updates = mutableListOf(update { this.start = start })
    updates += batches(rows)
    updates += update { end = Empty.getDefaultInstance() }
    remember(snapshot, rows)
    return updates
  }

  /** What changed in [snapshot] since the last update this sent; only after [full], and not after [reset]. */
  fun changes(snapshot: AgentSnapshot): List<DashboardUpdate> {
    val before = checkNotNull(sentPaths) { "changes() needs a full() first" }
    val rows = snapshot.paths.map(RelayCodec::path)
    val now = rows.associateBy { it.path }
    val changed = rows.filter { before[it.path] != it }
    val head =
      relayChange {
        header = RelayCodec.header(snapshot)
        removedPaths.addAll(before.keys.filter { it !in now })
        if (snapshot.activityChangeCount != sentChangeCount) {
          activity = activityChange(snapshot)
        }
      }
    var size = head.serializedSize + envelopeBytes
    var fitting = 0
    while (fitting < changed.size) {
      val added = rowBytes(CHANGE_PATHS_FIELD, changed[fitting])
      if (size + added > maxMessageBytes && fitting > 0) break
      size += added
      fitting++
    }
    val first = update { change = head.toBuilder().addAllPaths(changed.take(fitting)).build() }
    val updates = mutableListOf(first)
    updates += batches(changed.drop(fitting))
    remember(snapshot, rows)
    return updates
  }

  /** Forgets what was sent, so the next call must be [full]. */
  fun reset() {
    sentPaths = null
    sentActivity = emptyList()
    sentChangeCount = 0L
  }

  private fun remember(
    snapshot: AgentSnapshot,
    rows: List<RelayPath>,
  ) {
    sentPaths = rows.associateBy { it.path }
    sentActivity = snapshot.activity
    sentChangeCount = snapshot.activityChangeCount
  }

  private fun activityChange(snapshot: AgentSnapshot): RelayActivityChange {
    val feed = snapshot.activity
    val headSize = feed.indexOfFirst { it in sentActivity }.let { if (it < 0) feed.size else it }
    val tailFrom = if (headSize < feed.size) sentActivity.indexOf(feed[headSize]) else -1
    val rest = feed.subList(headSize, feed.size)
    val keepsTail = tailFrom >= 0 && rest == sentActivity.drop(tailFrom).take(rest.size)
    val sent = if (keepsTail) feed.subList(0, headSize) else feed
    return relayActivityChange {
      head.addAll(RelayCodec.activity(sent))
      this.tailFrom = if (keepsTail) tailFrom else -1
      changeCount = snapshot.activityChangeCount
    }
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

    // The oneof field's tag (1 byte) and its length prefix (at most 5).
    const val ENVELOPE_SLACK_BYTES = 6
  }
}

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

import io.prometheus.agent.dashboard.AgentPathView
import io.prometheus.agent.dashboard.AgentSnapshot
import io.prometheus.agent.relay.RelayCodec
import io.prometheus.common.dashboard.SettingsGroup
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.RelayActivityEntry
import io.prometheus.grpc.RelayChange
import io.prometheus.grpc.RelayHeader
import io.prometheus.grpc.RelayPath
import io.prometheus.grpc.RelayPaths
import io.prometheus.grpc.RelayStart
import kotlin.time.Clock

/**
 * The proxy's copy of one agent's dashboard state, built from the [DashboardUpdate]s it relays: a full state (`start`,
 * `paths`, `end`), then changes. Everything is bounded as [RelayDecoder] says, and at most [maxPaths] paths are held.
 * Not thread safe for writes: the one task reading the agent's stream applies updates; [snapshot] and [version] are
 * safe to read from another thread.
 *
 * @param maxPaths the most paths held, `proxy.internal.maxPathsPerAgent`, where 0 is unlimited
 * @param clock the proxy's clock, which the agent's send time is compared to for the skew between them
 */
internal class RelayCopy(
  private val cut: RelayCut,
  maxPaths: Int,
  private val clock: Clock = Clock.System,
) {
  private val maxPaths = unlimitedAtZero(maxPaths)

  // The agent's state as the copy holds it, [cut] being the one its rows were decoded with.
  private class State(
    var header: RelayHeader,
    val settings: List<SettingsGroup>,
    var activity: List<RelayActivityEntry>,
    var changeCount: Long,
    val rowCut: RelayCut,
  ) {
    val paths = HashMap<String, AgentPathView>()
  }

  // A full state that hasn't ended, and the state the copy shows.
  private var building: State? = null
  private var current: State? = null

  /** What the copy shows: null until a full state ends. */
  @Volatile
  var snapshot: AgentSnapshot? = null
    private set

  /** Bumped on every visible change. */
  @Volatile
  var version: Long = 0L
    private set

  /** Applies [update]; false when it is invalid, and the stream should end. Never throws on a hostile update. */
  fun apply(update: DashboardUpdate): Boolean =
    when {
      update.serializedSize > RelayCodec.MAX_MESSAGE_BYTES -> {
        false
      }

      else -> {
        when (update.updateOneOfCase) {
          DashboardUpdate.UpdateOneOfCase.START -> start(update.start)

          DashboardUpdate.UpdateOneOfCase.PATHS -> paths(update.paths)

          DashboardUpdate.UpdateOneOfCase.END -> end()

          DashboardUpdate.UpdateOneOfCase.CHANGE -> change(update.change)

          // A reply to a Scrape now, or no update, which others read.
          else -> true
        }
      }
    }

  private fun skewOf(header: RelayHeader): RelayCut {
    val sent = header.sentAtMillis
    return cut.withSkew(if (sent == 0L) 0L else clock.now().toEpochMilliseconds() - sent)
  }

  private fun start(start: RelayStart): Boolean {
    if (!start.hasHeader()) return false
    val rowCut = skewOf(start.header)
    building =
      State(
        RelayDecoder.headerOf(start.header, rowCut),
        RelayDecoder.settingsOf(start.settingsList, rowCut),
        RelayDecoder.heldActivityOf(start.activityList, rowCut),
        start.activityChangeCount,
        rowCut,
      )
    return true
  }

  private fun paths(paths: RelayPaths): Boolean {
    val state = building ?: current ?: return false
    put(state, paths.pathsList)
    if (state === current) publish(state)
    return true
  }

  private fun end(): Boolean {
    val state = building ?: return false
    building = null
    current = state
    publish(state)
    return true
  }

  private fun change(change: RelayChange): Boolean {
    val state = current
    val feed = change.takeIf { it.hasActivity() }?.activity
    // A change needs a finished full state, and a feed tail that exists.
    if (state == null || building != null) return false
    if (feed != null && feed.tailFrom > state.activity.size) return false
    val rowCut = skewOf(change.header)
    state.header = RelayDecoder.headerOf(change.header, rowCut)
    if (feed != null) {
      val head = RelayDecoder.heldActivityOf(feed.headList, rowCut)
      val tail = if (feed.tailFrom >= 0) state.activity.drop(feed.tailFrom) else emptyList()
      state.activity = (head + tail).take(RelayLimits.FEED)
      state.changeCount = feed.changeCount
    }
    change.removedPathsList.forEach { state.paths.remove(it) }
    put(state, change.pathsList, rowCut)
    publish(state)
    return true
  }

  private fun put(
    state: State,
    rows: List<RelayPath>,
    rowCut: RelayCut = state.rowCut,
  ) {
    for (row in rows) {
      val view = RelayDecoder.pathOf(row, rowCut) ?: continue
      if (view.path in state.paths || state.paths.size < maxPaths) state.paths[view.path] = view
    }
  }

  private fun publish(state: State) {
    snapshot =
      RelayDecoder.snapshotOf(
        state.header,
        state.paths.values,
        state.settings,
        // Already cut and shifted when held.
        RelayDecoder.activityOf(state.activity, cut.withSkew(0L)),
        state.changeCount,
      )
    version++
  }
}

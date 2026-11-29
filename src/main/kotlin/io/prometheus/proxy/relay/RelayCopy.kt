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
 * `paths`, `end`), then changes. Everything is bounded as [RelayDecoder] says, at most [maxPaths] paths are held, and
 * the rows in what the activity feed and the settings leave of [maxBytes], each counted at the size it was received
 * at. A row past either is dropped, and the copy says it's [truncated], rather than the stream ended, which would have
 * the agent send its whole state again, and again. The feed, which the agent's changes index, is held whole, within its
 * own caps: [RelayLimits.FEED] entries, each naming at most [RelayLimits.ENTRY_PATHS] paths. Not thread safe for
 * writes: the one task reading the agent's stream applies updates; [snapshot], [truncated], and [version] are safe to
 * read from another thread.
 *
 * @param maxPaths the most paths held, `proxy.internal.maxPathsPerAgent`, where 0 is unlimited
 * @param clock the proxy's clock, which the agent's send time is compared to for the skew between them
 * @param maxBytes the most bytes held, [RelayLimits.MAX_COPY_BYTES]
 */
internal class RelayCopy(
  private val cut: RelayCut,
  maxPaths: Int,
  private val clock: Clock = Clock.System,
  private val maxBytes: Long = RelayLimits.MAX_COPY_BYTES,
) {
  private val maxPaths = unlimitedAtZero(maxPaths)

  // The agent's state as the copy holds it, [rowCut] being the cut its rows were decoded with, and its size: each held
  // row's, feed entry's, and settings group's.
  private class State(
    var header: RelayHeader,
    val settings: List<SettingsGroup>,
    private val settingsBytes: Long,
    activity: List<RelayActivityEntry>,
    var changeCount: Long,
    val rowCut: RelayCut,
  ) {
    val paths = HashMap<String, AgentPathView>()
    private val rowBytes = HashMap<String, Int>()
    private var pathBytes = 0L

    // Whether a row was dropped: the state is shown in part until the next full state, as a dropped row is sent again
    // only when it changes.
    var truncated = false

    var activity: List<RelayActivityEntry> = activity
      set(value) {
        field = value
        feedBytes = bytesOf(value)
      }
    private var feedBytes = bytesOf(activity)

    // Holds [view], of [size] bytes as received, when there's room for it, and otherwise lets go of the row it would
    // replace, which no longer shows the agent's state.
    fun hold(
      view: AgentPathView,
      size: Int,
      maxPaths: Int,
      maxBytes: Long,
    ): Boolean {
      val held = rowBytes[view.path]
      val replaced = held ?: 0
      val bytesAfter = settingsBytes + feedBytes + pathBytes - replaced + size
      val room = (held != null || paths.size < maxPaths) && bytesAfter <= maxBytes
      if (room) {
        paths[view.path] = view
        rowBytes[view.path] = size
        pathBytes += size - replaced
      } else {
        remove(view.path)
      }
      return room
    }

    fun remove(path: String) {
      paths.remove(path)
      rowBytes.remove(path)?.also { pathBytes -= it }
    }
  }

  // A full state that hasn't ended, and the state the copy shows.
  private var building: State? = null
  private var current: State? = null

  /** What the copy shows: null until a full state ends. */
  @Volatile
  var snapshot: AgentSnapshot? = null
    private set

  /** Whether the copy shows only part of the agent's state: a row was dropped, past [maxPaths] or [maxBytes]. */
  @Volatile
  var truncated: Boolean = false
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
    val settings = start.settingsList.take(RelayLimits.SETTINGS_GROUPS)
    building =
      State(
        RelayDecoder.headerOf(start.header, rowCut),
        RelayDecoder.settingsOf(settings, rowCut),
        settings.sumOf { it.serializedSize.toLong() },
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
    change.removedPathsList.forEach { state.remove(it) }
    put(state, change.pathsList, rowCut)
    publish(state)
    return true
  }

  // Holds each row there's room for, with at most the header's history size of its scrapes.
  private fun put(
    state: State,
    rows: List<RelayPath>,
    rowCut: RelayCut = state.rowCut,
  ) {
    for (row in rows) {
      val view = RelayDecoder.pathOf(row, rowCut, state.header.pathHistorySize) ?: continue
      if (!state.hold(view, row.serializedSize, maxPaths, maxBytes)) state.truncated = true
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
    truncated = state.truncated
    version++
  }
}

private fun bytesOf(entries: List<RelayActivityEntry>): Long = entries.sumOf { it.serializedSize.toLong() }

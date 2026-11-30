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

import com.google.common.math.LongMath
import io.prometheus.agent.AgentActivityEntry
import io.prometheus.agent.dashboard.AgentPathView
import io.prometheus.agent.dashboard.AgentSnapshot
import io.prometheus.agent.relay.RelayCodec
import io.prometheus.common.dashboard.SettingsGroup
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.RelayActivityChange
import io.prometheus.grpc.RelayActivityEntry
import io.prometheus.grpc.RelayChange
import io.prometheus.grpc.RelayHeader
import io.prometheus.grpc.RelayPath
import io.prometheus.grpc.RelayPaths
import io.prometheus.grpc.RelayStart
import kotlin.time.Clock
import java.util.TreeMap
import kotlin.time.Instant

/**
 * The proxy's copy of one agent's dashboard state, built from the [DashboardUpdate]s it relays: a full state (`start`,
 * `paths`, `end`), then changes. Everything is bounded as [RelayDecoder] says, at most [maxPaths] paths are held, and
 * what the copy holds, its header, settings, activity feed, and rows, as [RelayFootprint] estimates the memory they
 * take, at most [maxBytes]. A row past either is dropped, as are the feed's oldest entries past [maxBytes], checked
 * whenever the feed changes, and the copy then says it's [truncated], rather than the stream ended, which would have
 * the agent send its whole state again, and again. The feed gets what the held rows leave, since a held row is kept,
 * and holds its newest entries: the agent's changes index its feed from the newest, so the copy holds the start of it,
 * counts the whole of it ([RelayLimits.FEED] entries at most, each naming at most [RelayLimits.ENTRY_PATHS] paths),
 * and still applies a change that keeps entries it doesn't hold. A header that grows past what's left lets go of the
 * feed's oldest entries, then of the last rows. The header and the settings, a message's worth each at most, are
 * always held. Each string is at most [RelayLimits.TEXT] characters, whatever the proxy's settings
 * ([RelayFieldLimits]). Not thread safe: its owner, [AgentRelayRegistry], reads and writes it under its lock.
 *
 * @param maxPaths the most paths held, `proxy.internal.maxPathsPerAgent`, where 0 is unlimited
 * @param clock the proxy's clock, which the agent's send time is compared to for the skew between them
 * @param maxBytes the most the copy holds, as [RelayFootprint] estimates it: [RelayLimits.MAX_COPY_BYTES]
 */
internal class RelayCopy(
  private val cut: RelayCut,
  maxPaths: Int,
  private val clock: Clock = Clock.System,
  private val maxBytes: Long = RelayLimits.MAX_COPY_BYTES,
) {
  private val maxPaths = unlimitedAtZero(maxPaths)

  // The agent's state as the copy holds it, [rowCut] being the cut its rows were decoded with, and what it holds as
  // [RelayFootprint] estimates it: the header's, the settings', the feed's, and each held row's, within [maxBytes] but
  // for a header and settings past it alone, a message's worth each at most.
  private class State(
    header: RelayHeader,
    val settings: List<SettingsGroup>,
    var changeCount: Long,
    val rowCut: RelayCut,
    private val maxPaths: Int,
    private val maxBytes: Long,
  ) {
    // By path, as the snapshot lists them, so the snapshot's sort finds them in order, a single pass.
    val paths = TreeMap<String, AgentPathView>()
    private val settingsBytes = RelayFootprint.settings(settings)
    private var headerBytes = RelayFootprint.header(header)
    private var feedBytes = 0L
    private var pathBytes = 0L

    val bytes: Long get() = headerBytes + settingsBytes + feedBytes + pathBytes

    var header: RelayHeader = header
      private set

    // How many entries the agent's feed has, as many as the proxy keeps of it ([RelayLimits.FEED]): what a change's
    // tail_from indexes.
    var sentFeed = 0
      private set

    // The newest of those entries that fit beside the rest: every one, unless the copy is past its budget.
    var activity: List<RelayActivityEntry> = emptyList()
      private set

    // The feed as the snapshot shows it, decoded once for each feed held rather than on every change.
    var shownActivity: List<AgentActivityEntry>? = null

    // Whether a row was dropped: the state is shown in part until the next full state, as a dropped row is sent again
    // only when it changes.
    private var rowsDropped = false

    // Whether the state is shown in part: a row dropped, or the oldest of the feed's entries.
    val truncated: Boolean get() = rowsDropped || activity.size < sentFeed

    fun takeHeader(value: RelayHeader) {
      header = value
      headerBytes = RelayFootprint.header(value)
      if (bytes > maxBytes) fit()
    }

    // Holds as many of [entries], the agent's feed of [sent] entries, newest first, as fit beside the rest. The held
    // feed stays the start of the agent's, which a change's tail_from still indexes.
    fun holdFeed(
      entries: List<RelayActivityEntry>,
      sent: Int,
    ) {
      val room = maxBytes - (bytes - feedBytes)
      var used = 0L
      var kept = 0
      for (entry in entries) {
        val size = RelayFootprint.entry(entry)
        if (used + size > room) break
        used += size
        kept += 1
      }
      activity = if (kept == entries.size) entries else entries.take(kept)
      feedBytes = used
      sentFeed = sent
      shownActivity = null
    }

    // Holds [view] when there's room for it, and otherwise lets go of the row it would replace, which no longer shows
    // the agent's state.
    fun hold(view: AgentPathView) {
      val held = paths[view.path]
      val size = RelayFootprint.row(view)
      val replaced = held?.let(RelayFootprint::row) ?: 0L
      val counted = held != null || paths.size < maxPaths
      if (counted && bytes - replaced + size <= maxBytes) {
        paths[view.path] = view
        pathBytes += size - replaced
      } else {
        remove(view.path)
        rowsDropped = true
      }
    }

    fun remove(path: String) {
      paths.remove(path)?.also { pathBytes -= RelayFootprint.row(it) }
    }

    // Lets go of the feed's oldest entries, then of the last rows, until what's held is within [maxBytes] again, as
    // after the header grew.
    private fun fit() {
      holdFeed(activity, sentFeed)
      while (bytes > maxBytes && paths.isNotEmpty()) {
        remove(paths.lastKey())
        rowsDropped = true
      }
    }
  }

  // A full state that hasn't ended, and the state the copy shows.
  private var building: State? = null
  private var current: State? = null

  /** What the copy shows: null until a full state ends, and a new one on every change it shows. */
  var snapshot: AgentSnapshot? = null
    private set

  /** When [snapshot] last changed, by the proxy's clock. */
  var stateAt: Instant? = null
    private set

  /**
   * Whether the copy shows only part of the agent's state: a row was dropped, past [maxPaths] or [maxBytes], or the
   * oldest of the feed's entries, past [maxBytes].
   */
  var truncated: Boolean = false
    private set

  /** What the state the copy shows holds, as [RelayFootprint] estimates it: at most [maxBytes]. */
  val bytes: Long get() = current?.bytes ?: 0L

  /** Applies [update]; false when it is invalid, and the stream should end. Never throws on a hostile update. */
  fun apply(update: DashboardUpdate): Boolean {
    if (update.serializedSize > RelayCodec.MAX_MESSAGE_BYTES) return false
    return when (update.updateOneOfCase) {
      DashboardUpdate.UpdateOneOfCase.START -> start(update.start)

      DashboardUpdate.UpdateOneOfCase.PATHS -> paths(update.paths)

      DashboardUpdate.UpdateOneOfCase.END -> end()

      DashboardUpdate.UpdateOneOfCase.CHANGE -> change(update.change)

      // A reply to a Scrape now, or no update, which others read.
      else -> true
    }
  }

  // The skew from the agent's send time, saturated, so a hostile time can't wrap it around to the other end.
  private fun skewOf(header: RelayHeader): RelayCut {
    val sent = header.sentAtMillis
    return cut.withSkew(if (sent == 0L) 0L else LongMath.saturatedSubtract(clock.now().toEpochMilliseconds(), sent))
  }

  private fun start(start: RelayStart): Boolean {
    if (!start.hasHeader()) return false
    val rowCut = skewOf(start.header)
    val activity = RelayDecoder.heldActivityOf(start.activityList, rowCut)
    building =
      State(
        RelayDecoder.headerOf(start.header, rowCut),
        RelayDecoder.settingsOf(start.settingsList, rowCut),
        start.activityChangeCount,
        rowCut,
        maxPaths,
        maxBytes,
      ).apply { holdFeed(activity, activity.size) }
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
    if (feed != null && feed.tailFrom > state.sentFeed) return false
    // The paths it removes first, so their room is there for the rest.
    change.removedPathsList.forEach { state.remove(it) }
    val rowCut = takeHeader(state, change)
    feed?.also { takeFeed(state, it, rowCut) }
    put(state, change.pathsList, rowCut)
    publish(state)
    return true
  }

  // Holds the change's header, and returns the cut its rows are shifted with. A change without a header keeps the last
  // one, and the full state's skew, rather than blanking the agent's name and connection.
  private fun takeHeader(
    state: State,
    change: RelayChange,
  ): RelayCut {
    if (!change.hasHeader()) return state.rowCut
    val rowCut = skewOf(change.header)
    state.takeHeader(RelayDecoder.headerOf(change.header, rowCut))
    return rowCut
  }

  // Holds the feed's new head lines over the tail of the one held that [feed] keeps, if any, and counts the agent's
  // feed as the same head over the tail of its own, whether or not the copy holds all of it.
  private fun takeFeed(
    state: State,
    feed: RelayActivityChange,
    rowCut: RelayCut,
  ) {
    val head = RelayDecoder.heldActivityOf(feed.headList, rowCut)
    val keeps = feed.tailFrom >= 0
    val tail = if (keeps) state.activity.drop(feed.tailFrom) else emptyList()
    val sentTail = if (keeps) state.sentFeed - feed.tailFrom else 0
    state.holdFeed((head + tail).take(RelayLimits.FEED), (head.size + sentTail).coerceAtMost(RelayLimits.FEED))
    state.changeCount = feed.changeCount
  }

  // Holds each row there's room for, with at most the header's history size of its scrapes.
  private fun put(
    state: State,
    rows: List<RelayPath>,
    rowCut: RelayCut = state.rowCut,
  ) {
    for (row in rows) {
      val view = RelayDecoder.pathOf(row, rowCut, state.header.pathHistorySize) ?: continue
      state.hold(view)
    }
  }

  private fun publish(state: State) {
    // Already cut and shifted when held.
    val activity = state.shownActivity ?: RelayDecoder.activityOf(state.activity, cut.withSkew(0L))
    state.shownActivity = activity
    snapshot = RelayDecoder.snapshotOf(state.header, state.paths.values, state.settings, activity, state.changeCount)
    truncated = state.truncated
    stateAt = clock.now()
  }
}

// [limit], `proxy.internal.maxPathsPerAgent`, or [Int.MAX_VALUE] for its 0, unlimited, or less.
private fun unlimitedAtZero(limit: Int): Int = if (limit <= 0) Int.MAX_VALUE else limit

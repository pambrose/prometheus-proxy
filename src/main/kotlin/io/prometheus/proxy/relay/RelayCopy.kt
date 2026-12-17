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
 * take, at most [maxBytes], and at most what the proxy's total for every copy leaves it ([RelayAllowance]). A row past
 * any of them is dropped, as is one whose path the proxy refuses ([RelayDecoder.pathOf]), and the feed's oldest entries
 * are too, checked whenever the feed changes, and the copy then says it's [truncated], and why ([partial]), rather than
 * the stream ended, which would have the agent send its whole state again, and again. The feed gets what the held rows
 * leave, since a held row is kept, and holds its newest entries: the agent's changes index its feed from the newest,
 * each change's new lines over the run of the last feed it keeps (`tail_count` from `tail_from`), so the copy holds the
 * start of it, counts the whole of it ([RelayLimits.FEED] entries at most, each naming at most
 * [RelayLimits.ENTRY_PATHS] paths), and still applies a change that keeps entries it doesn't hold. A header that grows
 * past what's left lets go of the feed's oldest entries, then of the last rows. The header and the settings, a
 * message's worth each at most, are always held. Each string is at most [RelayLimits.TEXT] characters, whatever the
 * proxy's settings ([RelayFieldLimits]).
 *
 * A full state is built beside the one the copy shows, so a page never blanks while the agent sends it again, and the
 * two share the copy's one budget: the new one takes only what the shown one leaves, of [maxBytes] and of the proxy's
 * total. When it needs more, the copy lets go of the shown state and shows the new one in its place, in part, until its
 * `end`, rather than dropping the new state's rows. So the copy never holds more than its budget, however long an
 * agent leaves a full state unended, and an honest agent sending a large state again shows part of it only until its
 * end. Not thread safe: its owner, [AgentRelayRegistry], reads and writes it under its lock.
 *
 * What it shows is published on each change that changes it, and its [snapshot] built from that only when it's read,
 * once for each publish: a change that changes nothing, as a `change {}` with nothing in it, publishes nothing, and a
 * burst of changes with no page reading in between builds no snapshot (December 4 audit, #2).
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
  // `proxy.internal.maxPathsPerAgent`, or [Int.MAX_VALUE] for its 0, unlimited, or less.
  private val maxPaths = if (maxPaths <= 0) Int.MAX_VALUE else maxPaths

  // The agent's state as the copy holds it, [rowCut] being the cut its rows were decoded with, and what it holds as
  // [RelayFootprint] estimates it: the header's, the settings', the feed's, and each held row's, within the room the
  // copy gives it ([roomFor]) but for a header and settings past it alone, a message's worth each at most.
  private inner class State(
    header: RelayHeader,
    val settings: List<SettingsGroup>,
    var changeCount: Long,
    val rowCut: RelayCut,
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
    var activity: List<RelayActivityEntry> = []
      private set

    // Each of [activity]'s entries' size, as [RelayFootprint] estimates it, so a change sizes only the head it brings.
    private var activitySizes = LongArray(0)

    // The feed as the snapshot shows it, decoded once for each feed held rather than on every change.
    var shownActivity: List<AgentActivityEntry>? = null

    // Why a row was dropped, if one was: the state is shown in part until the next full state, as a dropped row is sent
    // again only when it changes.
    private var rowsCut: Partial? = null

    // Why the feed's oldest entries aren't held, if any aren't.
    private var feedCut: Partial? = null

    // Why the state is shown in part, if it is: a row dropped, or the oldest of the feed's entries, the copy's own
    // limits named before the proxy's total when both dropped some.
    val partial: Partial? get() = worse(rowsCut, feedCut)

    fun takeHeader(value: RelayHeader) {
      header = value
      headerBytes = RelayFootprint.header(value)
      if (!fits(this, bytes)) fit()
    }

    // Holds as many of [entries], the agent's feed of [sent] entries, newest first, as fit beside the rest. The held
    // feed stays the start of the agent's, which a change's tail_from still indexes.
    fun holdFeed(
      entries: List<RelayActivityEntry>,
      sent: Int,
      sizes: LongArray = sizesOf(entries),
    ) {
      val rest = bytes - feedBytes
      val wanted = rest + sizes.sum()
      val room = roomFor(this, wanted) - rest
      var used = 0L
      var kept = 0
      while (kept < sizes.size && used + sizes[kept] <= room) {
        used += sizes[kept]
        kept += 1
      }
      activity = if (kept == entries.size) entries else entries.take(kept)
      activitySizes = if (kept == sizes.size) sizes else sizes.copyOf(kept)
      feedBytes = used
      sentFeed = sent
      shownActivity = null
      // A feed held whole but still short of the agent's was cut before, for the reason it was cut then.
      feedCut =
        when {
          kept < sizes.size -> causeOf(this, wanted)
          activity.size < sent -> feedCut ?: Partial.TOO_LARGE
          else -> null
        }
    }

    // Holds [head], a change's new lines, over the held feed's [tailCount] entries from [tailFrom], or the rest of it
    // for a [tailCount] of 0, or over none when [tailFrom] is negative, as the agent's feed of [sent] entries: the
    // tail's sizes are the ones already held.
    fun holdFeedChange(
      head: List<RelayActivityEntry>,
      tailFrom: Int,
      tailCount: Int,
      sent: Int,
    ) {
      val from = if (tailFrom < 0) activity.size else minOf(tailFrom, activity.size)
      val until = from + keptTail(activity.size - from, tailCount)
      val entries = (head + activity.subList(from, until)).take(RelayLimits.FEED)
      val sizes = (sizesOf(head) + activitySizes.copyOfRange(from, until)).copyOf(entries.size)
      holdFeed(entries, sent, sizes)
    }

    // Holds [view] when there's room for it, and otherwise lets go of the row it would replace, which no longer shows
    // the agent's state; false when the row held is [view] already, which changes nothing.
    fun hold(view: AgentPathView): Boolean {
      val held = paths[view.path]
      if (held == view) return false
      val size = RelayFootprint.row(view)
      val replaced = held?.let(RelayFootprint::row) ?: 0L
      val counted = held != null || paths.size < maxPaths
      val wanted = bytes - replaced + size
      if (counted && fits(this, wanted)) {
        paths[view.path] = view
        pathBytes += size - replaced
      } else {
        remove(view.path)
        dropRow(if (counted) causeOf(this, wanted) else Partial.TOO_LARGE)
      }
      return true
    }

    // Counts a row the proxy refuses, as one whose path is past `proxy.internal.maxPathLength`, as dropped, so the
    // state says it's shown in part; false when it said so already, which changes nothing.
    fun refuseRow(): Boolean {
      val before = rowsCut
      dropRow(Partial.TOO_LARGE)
      return rowsCut != before
    }

    // False when no row of [path] was held.
    fun remove(path: String): Boolean = paths.remove(path)?.also { pathBytes -= RelayFootprint.row(it) } != null

    // Lets go of the feed's oldest entries, then of the last rows, until what's held is within its room again, as
    // after the header grew.
    private fun fit() {
      holdFeed(activity, sentFeed, activitySizes)
      val limit = room(this)
      val cause = causeOf(this, bytes)
      while (bytes > limit && paths.isNotEmpty()) {
        remove(paths.lastKey())
        dropRow(cause)
      }
    }

    private fun dropRow(cause: Partial) {
      rowsCut = worse(rowsCut, cause)
    }
  }

  /** Why a copy shows only part of its agent's state ([partial]); of two, the later one is said. */
  enum class Partial {
    /**
     * Rows, or the feed's oldest entries, were dropped for the proxy's total for every agent's copy,
     * `proxy.dashboard.agentScreensMaxMBytes`, though the copy's own budget had room for them.
     */
    TOTAL_FULL,

    /**
     * Rows, or the feed's oldest entries, were dropped past what the proxy keeps of one agent's state: the copy's
     * budget, [RelayLimits.MAX_COPY_BYTES], or `proxy.internal.maxPathsPerAgent`; or a row whose path the proxy refuses
     * ([RelayCut.keepsPath]), as one past `proxy.internal.maxPathLength`.
     */
    TOO_LARGE,

    /**
     * The copy shows a full state the agent is sending again, as it comes, having let go of the state it showed for its
     * room: it may be whole once the agent ends it.
     */
    RESENDING,
  }

  // A full state that hasn't ended, and the state the copy shows, but for while it shows the one being built.
  private var building: State? = null
  private var current: State? = null

  // The state the copy shows, as last published: null until a full state ends, or it shows one still being sent.
  private var published: State? = null

  // [snapshot], built from [published] when it's first read after a publish.
  private var built: AgentSnapshot? = null

  // Whether the copy shows [building], in part, having let go of [current] for its room, until its end: only that lets
  // go of a state once one was shown.
  private val showsBuilding: Boolean get() = current == null && published != null

  // What the proxy's total leaves the copy, for the update it applies; none for a copy on its own.
  private var allowance: RelayAllowance? = null

  // The most the copy may hold, its states together, as the proxy's total leaves it.
  private val totalRoom: Long get() = allowance?.room() ?: Long.MAX_VALUE

  private val shown: State? get() = if (showsBuilding) building else current

  /**
   * What the copy shows: null until a full state ends, or it shows one still being sent in place of the state it let
   * go of, and a new one after every change it shows, built as it's read.
   */
  val snapshot: AgentSnapshot?
    get() = built ?: published?.let(::snapshotOf)?.also { built = it }

  /** How many times what the copy shows has changed: the same until the next change [snapshot] shows. */
  var revision = 0L
    private set

  /** When [snapshot] last changed, by the proxy's clock. */
  var stateAt: Instant? = null
    private set

  /**
   * Why the copy shows only part of the agent's state, or null when it shows the whole of it: a row was dropped, past
   * [maxPaths] or the room its budget leaves, or for a path the proxy refuses ([Partial.TOO_LARGE]), or past the room
   * the proxy's total leaves ([Partial.TOTAL_FULL]), or the oldest of the feed's entries, or it shows a full state
   * still being sent, which took the room of the state it showed ([Partial.RESENDING]).
   */
  var partial: Partial? = null
    private set

  /** Whether the copy shows only part of the agent's state, for the reason [partial] gives. */
  val truncated: Boolean get() = partial != null

  /**
   * What the copy holds, the state it shows and one being built beside it, as [RelayFootprint] estimates it: at most
   * [maxBytes], but for a header and settings past it alone.
   */
  val bytes: Long get() = (building?.bytes ?: 0L) + (current?.bytes ?: 0L)

  /**
   * Applies [update], within what [allowance] leaves the copy of the proxy's total, if any; false when it is invalid,
   * and the stream should end. Never throws on a hostile update.
   */
  fun apply(
    update: DashboardUpdate,
    allowance: RelayAllowance? = null,
  ): Boolean {
    if (update.serializedSize > RelayCodec.MAX_MESSAGE_BYTES) return false
    this.allowance = allowance
    return try {
      applyPart(update)
    } finally {
      this.allowance = null
    }
  }

  /**
   * Lets go of a full state its stream can no longer end, as when the agent disconnects, but for one the copy shows in
   * place of the state it let go of, which it goes on showing, in part.
   */
  fun dropUnfinished() {
    if (!showsBuilding) building = null
  }

  private fun applyPart(update: DashboardUpdate): Boolean =
    when (update.updateOneOfCase) {
      DashboardUpdate.UpdateOneOfCase.START -> start(update.start)

      DashboardUpdate.UpdateOneOfCase.PATHS -> paths(update.paths)

      DashboardUpdate.UpdateOneOfCase.END -> end()

      DashboardUpdate.UpdateOneOfCase.CHANGE -> change(update.change)

      // A reply to a Scrape now, or no update, which others read.
      else -> true
    }

  // The most [state] may hold, once room is made for [wanted]: a full state being built takes the shown one's room
  // when the copy's budget can't hold both, then the registry lets go of copies it can spare when the proxy's total
  // can't, and then the state being built takes the shown one's room for the total too.
  private fun roomFor(
    state: State,
    wanted: Long,
  ): Long {
    if (wanted + otherBytes(state) > maxBytes) letGoOfShown(state)
    val need = wanted + otherBytes(state)
    // Only a need the copy's budget can meet: the registry lets go of nothing for a row that won't fit anyway.
    if (need > totalRoom && need <= maxBytes) allowance?.makeRoom(need)
    if (need > totalRoom) letGoOfShown(state)
    return room(state)
  }

  private fun fits(
    state: State,
    wanted: Long,
  ): Boolean = roomFor(state, wanted) >= wanted

  // The most [state] may hold now: what the copy's budget and the proxy's total leave beside the copy's other state.
  private fun room(state: State): Long = minOf(maxBytes, totalRoom) - otherBytes(state)

  private fun otherBytes(state: State): Long = (if (state === building) current else building)?.bytes ?: 0L

  // Why [state] can't hold [wanted]: the copy's own budget, when that alone can't hold it, and otherwise the proxy's
  // total.
  private fun causeOf(
    state: State,
    wanted: Long,
  ): Partial = if (wanted + otherBytes(state) > maxBytes) Partial.TOO_LARGE else Partial.TOTAL_FULL

  // Lets go of the state the copy shows for [state], a full state being built that needs its room, and shows [state] in
  // its place, in part, until its end, so the shown state's rows go now, not after the new state is held whole.
  private fun letGoOfShown(state: State) {
    if (state !== building || current == null) return
    current = null
    publish(state)
  }

  // The skew from the agent's send time, saturated, so a hostile time can't wrap it around to the other end.
  private fun skewOf(header: RelayHeader): RelayCut {
    val sent = header.sentAtMillis
    return cut.withSkew(if (sent == 0L) 0L else LongMath.saturatedSubtract(clock.now().toEpochMilliseconds(), sent))
  }

  // A new full state lets go of one that didn't end, and takes its place on the page if the copy showed that one.
  private fun start(start: RelayStart): Boolean {
    if (!start.hasHeader()) return false
    val rowCut = skewOf(start.header)
    val activity = RelayDecoder.heldActivityOf(start.activityList, rowCut)
    val state =
      State(
        RelayDecoder.headerOf(start.header, rowCut),
        RelayDecoder.settingsOf(start.settingsList, rowCut),
        start.activityChangeCount,
        rowCut,
      )
    building = state
    state.holdFeed(activity, activity.size)
    if (showsBuilding) publish(state)
    return true
  }

  private fun paths(paths: RelayPaths): Boolean {
    val state = building ?: current ?: return false
    put(state, paths.pathsList)
    if (state === shown) publish(state)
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
    if (takeChange(state, change, feed)) publish(state)
    return true
  }

  // Takes every part of [change] into [state], the paths it removes first, so their room is there for the rest; whether
  // any changed what the state holds, as a header or a feed always does.
  private fun takeChange(
    state: State,
    change: RelayChange,
    feed: RelayActivityChange?,
  ): Boolean {
    var removed = false
    for (path in change.removedPathsList) {
      if (state.remove(path)) removed = true
    }
    val rowCut = takeHeader(state, change)
    feed?.also { takeFeed(state, it, rowCut) }
    val held = put(state, change.pathsList, rowCut)
    return removed || held || change.hasHeader() || feed != null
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
    val sentTail = if (feed.tailFrom >= 0) keptTail(state.sentFeed - feed.tailFrom, feed.tailCount) else 0
    state.holdFeedChange(head, feed.tailFrom, feed.tailCount, (head.size + sentTail).coerceAtMost(RelayLimits.FEED))
    state.changeCount = feed.changeCount
  }

  // Holds each row there's room for, with at most the header's history size of its scrapes, and counts a row the proxy
  // refuses as dropped; whether any changed what the state holds, or says of it.
  private fun put(
    state: State,
    rows: List<RelayPath>,
    rowCut: RelayCut = state.rowCut,
  ): Boolean {
    var changed = false
    for (row in rows) {
      val view = RelayDecoder.pathOf(row, rowCut, state.header.pathHistorySize)
      val held = if (view == null) state.refuseRow() else state.hold(view)
      if (held) changed = true
    }
    return changed
  }

  // Shows [state] as it is now; its snapshot is built when it's next read.
  private fun publish(state: State) {
    published = state
    built = null
    revision += 1
    partial = if (showsBuilding) Partial.RESENDING else state.partial
    stateAt = clock.now()
  }

  private fun snapshotOf(state: State): AgentSnapshot {
    // Already cut and shifted when held.
    val activity = state.shownActivity ?: RelayDecoder.activityOf(state.activity, cut.withSkew(0L))
    state.shownActivity = activity
    return RelayDecoder.snapshotOf(state.header, state.paths.values, state.settings, activity, state.changeCount)
  }
}

// The later of [a] and [b], either of which may be none.
private fun worse(
  a: RelayCopy.Partial?,
  b: RelayCopy.Partial?,
): RelayCopy.Partial? =
  when {
    a == null -> b
    b == null -> a
    else -> maxOf(a, b)
  }

// Each of [entries]' size, as [RelayFootprint] estimates it.
private fun sizesOf(entries: List<RelayActivityEntry>): LongArray =
  LongArray(entries.size) { RelayFootprint.entry(entries[it]) }

// How many of the [rest] entries of a feed from a change's tail_from it keeps: its [tailCount] of them, or all for a
// tail_count of 0 (or less), as an agent before tail_count sends. An agent whose feed is full keeps a run short of the
// end, its oldest entry dropped for the new one, which a copy holding the rest of the feed grew by an entry each time.
private fun keptTail(
  rest: Int,
  tailCount: Int,
): Int = if (tailCount > 0) minOf(rest, tailCount) else rest.coerceAtLeast(0)

/**
 * What the proxy's total for the agents' copies leaves one [RelayCopy] as it applies an update: the room the other
 * copies leave it within `proxy.dashboard.agentScreensMaxMBytes`, as [RelayFootprint] estimates what each holds.
 * [AgentRelayRegistry] gives a copy one for each update it applies, under its lock.
 */
internal interface RelayAllowance {
  /** The most the copy may hold, its states together, beside what the other copies hold. */
  fun room(): Long

  /**
   * Lets go of other copies the registry can spare, in its order, until the copy may hold [wanted], or none is left to
   * let go of. A connected agent's copy that a page shows is never let go of for another's.
   */
  fun makeRoom(wanted: Long)
}

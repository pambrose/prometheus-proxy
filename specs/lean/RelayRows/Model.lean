import RelayBatches.Model

/-!
# The relayed path rows

An agent showing its dashboard on the proxy sends a row for each of its paths: every one in a full state, `start`, the
rows in `paths` messages, then `end`; and then, in each `change`, the paths it no longer has, and the rows that differ
from the ones it last sent, those that don't fit in `paths` messages after it. `RelayDiffer` builds those on the agent
and `RelayCopy` applies them on the proxy, which holds the rows it has room for, whose paths it takes, and says it's
shown in part once it has dropped one.

The model follows the rows alone; the feed, and a change refused for it, is `RelayFeed`'s. A view, a row, and a row as
the proxy holds it are values of any types, and a `Codec` is the functions between them: `row` is `fitRow` of
`RelayCodec.path`, `norm` is `normalized`, `keeps` is `RelayCut.keepsPath`, and `decode` is the rest of
`RelayDecoder.pathOf`. The theorems ask of it only that a row is known by its view's key (`RelayCodec.pathKey`), which
`fitRow` doesn't change (`Codec.Keyed`).

What the budgets decide is any answer (`Room`), for each message: which of its rows fit, which held rows a header that
grew lets go of, whether a full state being built takes the shown one's room, and the cut its rows are decoded with,
which `skewOf` works out from the header's time and which the header's history size bounds. So is how many rows a
change has room for, and whether its head is too large for a message, which sends a full state. A map the agent keeps
is a list of its entries, and one the proxy keeps is a function.
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/relay/RelayDiffer.kt full
fun full(snapshot: AgentSnapshot): List<DashboardUpdate> {
  val rows = snapshot.paths.map { fitRow(RelayCodec.path(it)) }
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
  val feed = snapshot.activity.take(RelayCodec.MAX_FEED)
  val encoded = RelayCodec.activity(feed)
  val kept =
    fitCount(
      encoded,
      encoded.size,
      maxMessageBytes - envelopeBytes - bare.serializedSize,
      RelayStart.ACTIVITY_FIELD_NUMBER,
    )
  feedLimit = if (kept < encoded.size) kept else RelayCodec.MAX_FEED
  val start = bare.toBuilder().addAllActivity(encoded.take(kept)).build()
  val updates = mutableListOf(update { this.start = start })
  updates += batches(rows)
  updates += update { end = Empty.getDefaultInstance() }
  remember(feed.take(kept), snapshot.activityChangeCount, rows.associate { it.path to normalized(it) })
  sentViews = viewsByKey(snapshot)
  return updates
}
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/relay/RelayDiffer.kt changes
fun changes(snapshot: AgentSnapshot): List<DashboardUpdate> {
  val before = checkNotNull(sentPaths) { "changes() needs a full() first" }
  val now = HashMap<String, RelayPath>(snapshot.paths.size)
  val changed = snapshot.paths.mapNotNull { changedRow(it, before, now) }
  val removed = before.keys.filter { it !in now }
  val header = fitHeader(RelayCodec.header(snapshot))
  val feedChange = feedChange(snapshot, header, removed)
  val head =
    relayChange {
      this.header = header
      removedPaths.addAll(removed)
      feedChange?.also { activity = it.change }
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
  // A feed the change left out is sent again, by its change count, as it was last sent.
  if (feedChange == null)
    remember(sentActivity, sentChangeCount, now)
  else
    remember(feedChange.sent, snapshot.activityChangeCount, now)
  sentViews = viewsByKey(snapshot)
  return updates
}
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/relay/RelayDiffer.kt viewsByKey
private fun viewsByKey(snapshot: AgentSnapshot): Map<String, AgentPathView> =
  snapshot.paths.associateBy { RelayCodec.pathKey(it.path) }
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/relay/RelayDiffer.kt changedRow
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
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/relay/RelayDiffer.kt remember
private fun remember(
  feed: List<AgentActivityEntry>,
  changeCount: Long,
  compared: Map<String, RelayPath>,
) {
  sentPaths = compared
  sentActivity = feed
  sentChangeCount = changeCount
}
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/relay/RelayDiffer.kt fitRow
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
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/relay/RelayDiffer.kt normalized
private fun normalized(row: RelayPath): RelayPath =
  if (row.hasFailure() && row.failure.retryInMillis >= 0L) {
    row.toBuilder().apply { failureBuilder.retryInMillis = 0L }.build()
  } else {
    row
  }
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/relay/RelayCodec.kt pathKey
fun pathKey(path: String): String = cut(path)
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/relay/RelayCodec.kt path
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
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt applyPart
private fun applyPart(update: DashboardUpdate): Boolean =
  when (update.updateOneOfCase) {
    DashboardUpdate.UpdateOneOfCase.START -> start(update.start)

    DashboardUpdate.UpdateOneOfCase.PATHS -> paths(update.paths)

    DashboardUpdate.UpdateOneOfCase.END -> end()

    DashboardUpdate.UpdateOneOfCase.CHANGE -> change(update.change)

    // A reply to a Scrape now, or no update, which others read.
    else -> true
  }
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt start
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
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt paths
private fun paths(paths: RelayPaths): Boolean {
  val state = building ?: current ?: return false
  put(state, paths.pathsList)
  if (state === shown) publish(state)
  return true
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt end
private fun end(): Boolean {
  val state = building ?: return false
  building = null
  current = state
  publish(state)
  return true
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt change
private fun change(change: RelayChange): Boolean {
  val state = current
  val feed = change.takeIf { it.hasActivity() }?.activity
  // A change needs a finished full state, and a feed tail that exists.
  if (state == null || building != null) return false
  if (feed != null && feed.tailFrom > state.sentFeed) return false
  if (takeChange(state, change, feed)) publish(state)
  return true
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt takeChange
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
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt takeHeader
fun takeHeader(value: RelayHeader) {
  header = value
  headerBytes = RelayFootprint.header(value)
  if (!fits(this, bytes)) fit()
}

private fun takeHeader(
  state: State,
  change: RelayChange,
): RelayCut {
  if (!change.hasHeader()) return state.rowCut
  val rowCut = skewOf(change.header)
  state.takeHeader(RelayDecoder.headerOf(change.header, rowCut))
  return rowCut
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt put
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
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt hold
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
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt refuseRow
fun refuseRow(): Boolean {
  val before = rowsCut
  dropRow(Partial.TOO_LARGE)
  return rowsCut != before
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt remove
fun remove(path: String): Boolean = paths.remove(path)?.also { pathBytes -= RelayFootprint.row(it) } != null
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt fit
private fun fit() {
  holdFeed(activity, sentFeed, activitySizes)
  val limit = room(this)
  val cause = causeOf(this, bytes)
  while (bytes > limit && paths.isNotEmpty()) {
    remove(paths.lastKey())
    dropRow(cause)
  }
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt dropRow
private fun dropRow(cause: Partial) {
  rowsCut = worse(rowsCut, cause)
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt worse
private fun worse(
  a: RelayCopy.Partial?,
  b: RelayCopy.Partial?,
): RelayCopy.Partial? =
  when {
    a == null -> b
    b == null -> a
    else -> maxOf(a, b)
  }
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt letGoOfShown
private fun letGoOfShown(state: State) {
  if (state !== building || current == null) return
  current = null
  publish(state)
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayDecoder.kt pathOf
fun pathOf(
  proto: RelayPath,
  cut: RelayCut,
  maxHistory: Int = RelayLimits.HISTORY,
): AgentPathView? {
  val path = proto.path
  if (!cut.keepsPath(path)) return null
  return AgentPathView(
    path = path,
    source = PathSource.entries.firstOrNull { it.name == proto.source } ?: PathSource.STATIC,
    url = cut.url(proto.url),
    state = PathState.entries.firstOrNull { it.name == proto.state } ?: PathState.PENDING,
    name = cut.field(proto.name),
    labels = cut.labels(proto.labels),
    failure = if (proto.hasFailure()) registrationFailureOf(proto.failure, cut) else null,
    filter = if (proto.hasFilter()) filterOf(proto, cut) else null,
    history = proto.historyList.take(maxHistory.coerceIn(0, RelayLimits.HISTORY)).map { scrapeOf(it, cut) },
  )
}
-/

namespace RelayRows

/-! ## The agent's maps -/

section Entries

variable {K β : Type} [DecidableEq K]

def get (es : List (K × β)) (k : K) : Option β := es.lookup k

def put (es : List (K × β)) (k : K) (b : β) : List (K × β) := (k, b) :: es.filter fun e => decide (e.1 ≠ k)

end Entries

/-- What the rows pass through: `V` an agent's view of a path, `R` its row, `W` the proxy's view, `C` a cut. -/
structure Codec (K V R W C : Type) where
  viewKey : V → K
  row : V → R
  rowKey : R → K
  norm : R → R
  keeps : K → Bool
  decode : C → R → W

variable {K V R W C : Type} [DecidableEq K] [DecidableEq V] [DecidableEq R] [DecidableEq W]

/-- A row is known by its view's key. -/
structure Codec.Keyed (x : Codec K V R W C) : Prop where
  row_key : ∀ v, x.rowKey (x.row v) = x.viewKey v

/-! ## The agent -/

/-- `RelayDiffer`'s `sentPaths` and `sentViews`. -/
structure Differ (K V R : Type) where
  sentPaths : List (K × R)
  sentViews : List (K × V)

/-- An update, as far as the rows go. `end` is a word of Lean's. -/
inductive Update (K R : Type) where
  | start
  | paths (rows : List R)
  | finish
  | change (removed : List K) (rows : List R)

/-- How `batches` splits rows into messages: its envelope, its limit, and each row's size. -/
structure Sizes (R : Type) where
  envelope : Nat
  max : Nat
  size : R → Nat

def batches (z : Sizes R) (rows : List R) : List (Update K R) :=
  (RelayBatches.batches z.envelope z.max z.size rows).map .paths

def viewsByKey (x : Codec K V R W C) (snapshot : List V) : List (K × V) :=
  snapshot.foldl (fun es v => put es (x.viewKey v) v) []

def full (x : Codec K V R W C) (z : Sizes R) (snapshot : List V) : Differ K V R × List (Update K R) :=
  let rows := snapshot.map x.row
  (⟨rows.foldl (fun es r => put es (x.rowKey r) (x.norm r)) [], viewsByKey x snapshot⟩,
    [.start] ++ batches z rows ++ [.finish])

/-- `changedRow`: `now` with the row put in it, and the row when it differs from the one last sent. -/
def changedRow (x : Codec K V R W C) (d : Differ K V R) (now : List (K × R)) (view : V) : List (K × R) × Option R :=
  let key := x.viewKey view
  let sent := get d.sentPaths key
  match sent, decide (get d.sentViews key = some view) with
  | some sent, true => (put now key sent, none)
  | _, _ =>
    let row := x.row view
    let compared := x.norm row
    (put now (x.rowKey row) compared, if sent ≠ some compared then some row else none)

/-- `changes`' `mapNotNull` over the snapshot's paths: `now`, and the rows that changed. -/
def changedRows (x : Codec K V R W C) (d : Differ K V R) : List (K × R) → List V → List (K × R) × List R
  | now, [] => (now, [])
  | now, v :: vs =>
    let (now, row) := changedRow x d now v
    let (now, rows) := changedRows x d now vs
    (now, row.toList ++ rows)

/-- `changes`, `fitting` of its rows fitting in the change itself. -/
def changes (x : Codec K V R W C) (z : Sizes R) (d : Differ K V R) (snapshot : List V) (fitting : Nat)
    (tooLarge : Bool) : Differ K V R × List (Update K R) :=
  let (now, changed) := changedRows x d [] snapshot
  let removed := (d.sentPaths.map (·.1)).filter fun k => (get now k).isNone
  if tooLarge then full x z snapshot
  else (⟨now, viewsByKey x snapshot⟩, [.change removed (changed.take fitting)] ++ batches z (changed.drop fitting))

/-! ## The proxy -/

/-- `RelayCopy.State`'s `paths`, and whether it says a row was dropped (`rowsCut`). -/
structure State (K W : Type) where
  held : K → Option W
  rowsCut : Bool

/-- `RelayCopy`'s `building` and `current`. -/
structure Copy (K W : Type) where
  building : Option (State K W)
  current : Option (State K W)

/-- What the budgets decide as a message is applied: the cut of its rows, whether its `i`-th row fits, the rows a
header that grew lets go of, and whether a state being built takes the shown one's room. -/
structure Room (K C : Type) where
  cut : C
  fits : Nat → Bool
  dropped : List K
  letGo : Bool

def State.empty : State K W := ⟨fun _ => none, false⟩

def remove (s : State K W) (key : K) : State K W := { s with held := fun k => if k = key then none else s.held k }

/-- `hold(view)`, of path `key`. -/
def hold (s : State K W) (key : K) (view : W) (fits : Bool) : State K W :=
  if s.held key = some view then s
  else if fits then { s with held := fun k => if k = key then some view else s.held k }
  else { remove s key with rowsCut := true }

/-- `pathOf`: none for a row whose path the proxy refuses. -/
def pathOf (x : Codec K V R W C) (cut : C) (row : R) : Option W :=
  if x.keeps (x.rowKey row) then some (x.decode cut row) else none

/-- One turn of `put`'s loop. -/
def putRow (x : Codec K V R W C) (cut : C) (s : State K W) (row : R) (fits : Bool) : State K W :=
  match pathOf x cut row with
  | none => { s with rowsCut := true }
  | some view => hold s (x.rowKey row) view fits

/-- `RelayCopy.put`. -/
def putRows (x : Codec K V R W C) (cut : C) : State K W → List R → (Nat → Bool) → State K W
  | s, [], _ => s
  | s, row :: rows, fits => putRows x cut (putRow x cut s row (fits 0)) rows fun i => fits (i + 1)

/-- `fit`, after the header grew: each row let go of marks the state cut. -/
def letGoOf (s : State K W) (dropped : List K) : State K W :=
  dropped.foldl (fun s k => if (s.held k).isSome then { remove s k with rowsCut := true } else s) s

/-- `applyPart`: none when the update is refused, which ends the stream. -/
def apply (x : Codec K V R W C) (c : Copy K W) (room : Room K C) : Update K R → Option (Copy K W)
  | .start => some ⟨some .empty, if room.letGo then none else c.current⟩
  | .paths rows =>
    match c.building, c.current with
    | some s, current =>
      some ⟨some (putRows x room.cut s rows room.fits), if room.letGo then none else current⟩
    | none, some s => some ⟨none, some (putRows x room.cut s rows room.fits)⟩
    | none, none => none
  | .finish => c.building.map fun s => ⟨none, some s⟩
  | .change removed rows =>
    match c.current, c.building with
    | some s, none =>
      let s := removed.foldl remove s
      let s := letGoOf s room.dropped
      some ⟨none, some (putRows x room.cut s rows room.fits)⟩
    | _, _ => none

/-- A stream's updates applied in turn, `rooms i` the `i`-th one's. -/
def applyAll (x : Codec K V R W C) : Copy K W → (Nat → Room K C) → List (Update K R) → Option (Copy K W)
  | c, _, [] => some c
  | c, rooms, u :: us => (apply x c (rooms 0) u).bind fun c => applyAll x c (fun i => rooms (i + 1)) us

/-- One `changes` of the agent's: its snapshot, and what the budgets on either side decide. -/
structure Round (K V C : Type) where
  snapshot : List V
  fitting : Nat
  tooLarge : Bool
  rooms : Nat → Room K C

/-- Rounds of changes from what the two sides hold; none once the proxy refuses an update. -/
def rounds (x : Codec K V R W C) (z : Sizes R) :
    Differ K V R × Copy K W → List (Round K V C) → Option (Differ K V R × Copy K W)
  | dc, [] => some dc
  | (d, c), r :: rs =>
    let (d, us) := changes x z d r.snapshot r.fitting r.tooLarge
    (applyAll x c r.rooms us).bind fun c => rounds x z (d, c) rs

/-- A stream: a full state of `first`, whatever the copy held before, then rounds of changes. -/
def stream (x : Codec K V R W C) (z : Sizes R) (c : Copy K W) (first : List V) (rooms : Nat → Room K C)
    (rs : List (Round K V C)) : Option (Differ K V R × Copy K W) :=
  let (d, us) := full x z first
  (applyAll x c rooms us).bind fun c => rounds x z (d, c) rs

/-! Cases over views `(path, state, retry countdown)`, whose countdown isn't compared, on a proxy that refuses path 9.
-/

def pairs : Codec Nat (Nat × Nat × Nat) (Nat × Nat × Nat) (Nat × Nat × Nat) Unit :=
  ⟨(·.1), id, (·.1), fun r => (r.1, r.2.1, 0), (· ≠ 9), fun _ r => r⟩

def z2 : Sizes (Nat × Nat × Nat) := ⟨0, 2, fun _ => 1⟩
def roomy : Nat → Room Nat Unit := fun _ => ⟨(), fun _ => true, [], false⟩
def blank : Copy Nat (Nat × Nat × Nat) := ⟨none, none⟩

/-- What the copy holds of paths 1, 2, 3, and 9, and whether it's cut. -/
def shown (dc : Option (Differ Nat (Nat × Nat × Nat) (Nat × Nat × Nat) × Copy Nat (Nat × Nat × Nat))) :
    Option (List (Option (Nat × Nat × Nat)) × Bool) :=
  dc.bind fun dc => dc.2.current.map fun s => ([1, 2, 3, 9].map s.held, s.rowsCut)

#guard shown (stream pairs z2 blank [(1, 5, 0), (2, 5, 0), (3, 5, 0)] roomy []) ==
  some ([some (1, 5, 0), some (2, 5, 0), some (3, 5, 0), none], false)
-- Path 1 changes, 2 goes, and 3's countdown alone moves, so the proxy keeps the one it was sent.
#guard shown (stream pairs z2 blank [(1, 5, 0), (2, 5, 0), (3, 5, 8)] roomy
    [⟨[(1, 6, 0), (3, 5, 7)], 0, false, roomy⟩]) ==
  some ([some (1, 6, 0), none, some (3, 5, 8), none], false)
-- A path the proxy refuses, and a row there's no room for, leave the copy cut.
#guard shown (stream pairs z2 blank [(1, 5, 0), (9, 5, 0)] roomy []) ==
  some ([some (1, 5, 0), none, none, none], true)
#guard shown (stream pairs z2 blank [(1, 5, 0), (2, 5, 0)] (fun _ => ⟨(), (· ≠ 1), [], true⟩) []) ==
  some ([some (1, 5, 0), none, none, none], true)
-- A change with no full state before it is refused.
#guard (applyAll pairs blank roomy [.change [] [(1, 5, 0)]]).isNone

end RelayRows

import RelayBatches.Model

/-!
# The relayed activity feed

An agent showing its dashboard on the proxy sends its activity feed, newest entry first, in its full state's `start`,
then in each `change` only the new lines at its head, over the run of the feed it last sent that the new feed keeps
(`tail_from`, where the run starts in that feed, and `tail_count`, how long it is), or the whole feed when no run is
kept or the new lines don't fit. `RelayDiffer` builds those on the agent and `RelayCopy` applies them on the proxy,
which holds the newest of the entries its budgets have room for.

The model follows the feed alone. An entry is a value of any type with equality, as `AgentActivityEntry`, a data class,
is compared; the proxy's copy of an entry, which `RelayDecoder.heldActivityOf` cuts to the proxy's limits, is the entry
it came from. `fitCount` and an entry's encoded size are `RelayBatches`', and the byte budgets, which the header, the
removed paths, and the settings set, are any numbers. `holdFeed` keeps as many of its entries as the copy's budgets have
room for, which the model takes as any number. `RelayCodec.MAX_FEED`, the most `full` sends, and `RelayLimits.FEED`, the
most the proxy keeps, are both `cap`, as the second is defined as the first. The feed's change count, which `feedChange`
compares, is whether the feed changed; the head too large for a change, which sends a full state, is any test.

It copies too the functions whose work it builds in: `remember`, which makes the feed sent the one the next change is
compared with; `RelayCodec.activity`, which encodes each entry, and `heldActivityOf`, which holds one for each of the
first `RelayLimits.FEED`; `applyPart`, which hands a full state's start to `start` and a change to `change`; `end`,
which shows the state the start built; and `takeChange`, which takes a change's feed, which only `holdFeed` writes. It
leaves out `apply`'s refusal of an update past `RelayCodec.MAX_MESSAGE_BYTES`, which the agent keeps its messages
within, so the refusals it follows are the feed's own.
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

/- kotlin: src/main/kotlin/io/prometheus/agent/relay/RelayDiffer.kt feedChange
private fun feedChange(
  snapshot: AgentSnapshot,
  header: RelayHeader,
  removed: List<String>,
): FeedChange? {
  if (snapshot.activityChangeCount == sentChangeCount) return null
  val alone =
    maxMessageBytes - envelopeBytes - ACTIVITY_SLACK_BYTES -
      CodedOutputStream.computeMessageSize(RelayChange.HEADER_FIELD_NUMBER, header)
  val removedBytes = removed.sumOf { CodedOutputStream.computeStringSize(RelayChange.REMOVED_PATHS_FIELD_NUMBER, it) }
  return activityChange(snapshot, alone, alone - removedBytes)
}
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/relay/RelayDiffer.kt activityChange
private fun activityChange(
  snapshot: AgentSnapshot,
  alone: Int,
  budget: Int,
): FeedChange? {
  val feed = snapshot.activity.take(feedLimit)
  val headSize = feed.indexOfFirst { it in sentActivity }.let { if (it < 0) feed.size else it }
  val tailFrom = if (headSize < feed.size) sentActivity.indexOf(feed[headSize]) else -1
  // Never empty when tailFrom isn't negative, so a tail_count of 0 is left for the rest of the feed.
  val rest = feed.subList(headSize, feed.size)
  // A run of the last feed sent, which needn't reach its end: a full feed drops its oldest entry with each new one.
  val keepsTail = tailFrom >= 0 && rest == sentActivity.drop(tailFrom).take(rest.size)
  val natural = if (keepsTail) headSize else feed.size
  // The new lines alone, usually, and the whole feed only when they don't fit.
  val naturalHead = RelayCodec.activity(feed.take(natural))
  val field = RelayActivityChange.HEAD_FIELD_NUMBER
  val fits = fitCount(naturalHead, natural, alone, field) == natural
  val encoded = if (fits) naturalHead else RelayCodec.activity(feed)
  val sentHead = if (fits) natural else fitCount(encoded, feed.size, alone, field)
  if (!fits) feedLimit = sentHead
  if (fitCount(encoded, sentHead, budget, field) < sentHead) return null
  val tail = if (fits && keepsTail) tailFrom else -1
  return FeedChange(
    relayActivityChange {
      head.addAll(encoded.take(sentHead))
      this.tailFrom = tail
      if (tail >= 0) tailCount = rest.size
      changeCount = snapshot.activityChangeCount
    },
    if (fits) feed else feed.take(sentHead),
  )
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

/- kotlin: src/main/kotlin/io/prometheus/agent/relay/RelayCodec.kt activity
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

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt takeFeed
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
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt holdFeedChange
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
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt keptTail
private fun keptTail(
  rest: Int,
  tailCount: Int,
): Int = if (tailCount > 0) minOf(rest, tailCount) else rest
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt holdFeed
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
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayDecoder.kt const val FEED
const val FEED = RelayCodec.MAX_FEED
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/relay/RelayDecoder.kt heldActivityOf
fun heldActivityOf(
  protos: List<RelayActivityEntry>,
  cut: RelayCut,
): List<RelayActivityEntry> =
  protos.take(RelayLimits.FEED).map {
    // A fresh message, never the agent's, so a field this proxy doesn't know can't be held.
    RelayActivityEntry.newBuilder()
      .setAtMillis(cut.instant(it.atMillis).toEpochMilliseconds())
      .setKind(cut.field(it.kind))
      .addAllPaths(it.pathsList.take(RelayLimits.ENTRY_PATHS).map(cut::path))
      .setCount(it.count)
      .setDetail(if (it.kind in CONNECTION_KINDS) cut.endpointText(it.detail) else cut.text(it.detail))
      .setGroup(cut.field(it.group))
      .setPathCount(it.pathCount)
      .build()
  }
-/

namespace RelayFeed

open RelayBatches (fitCount)

variable {α : Type} [DecidableEq α]

/-! ## The agent -/

/-- `RelayDiffer`'s feed: `sentActivity` and `feedLimit`. -/
structure Differ (α : Type) where
  sent : List α
  limit : Nat

/-- What a change says of the feed: `RelayActivityChange`'s head, `tail_from`, and `tail_count`. -/
structure Change (α : Type) where
  head : List α
  tailFrom : Int
  tailCount : Nat

/-- `full`'s feed: the newest entries the proxy keeps, `cap`, that fit beside the header and settings, `budget`
bytes. -/
def full (cap : Nat) (size : α → Nat) (snapshot : List α) (budget : Nat) : Differ α × List α :=
  let feed := snapshot.take cap
  let kept := fitCount (feed.map size) feed.length budget
  let limit := if kept < feed.length then kept else cap
  (⟨feed.take kept, limit⟩, feed.take kept)

/-- `activityChange`: the change, and the feed it sends, or none when the removed paths leave the new lines no room;
and the feed limit after it. -/
def activityChange (size : α → Nat) (d : Differ α) (snapshot : List α) (alone budget : Nat) :
    Option (Change α × List α) × Nat :=
  let feed := snapshot.take d.limit
  let headSize := feed.findIdx (· ∈ d.sent)
  let tailFrom : Int := if h : headSize < feed.length then (d.sent.idxOf feed[headSize]) else -1
  let rest := feed.drop headSize
  let keepsTail := decide (tailFrom ≥ 0) && rest == (d.sent.drop tailFrom.toNat).take rest.length
  let natural := if keepsTail then headSize else feed.length
  let fits := fitCount ((feed.take natural).map size) natural alone == natural
  let encoded := if fits then feed.take natural else feed
  let sentHead := if fits then natural else fitCount (feed.map size) feed.length alone
  let limit := if fits then d.limit else sentHead
  if fitCount (encoded.map size) sentHead budget < sentHead then (none, limit)
  else
    let tail : Int := if fits && keepsTail then tailFrom else -1
    (some (⟨encoded.take sentHead, tail, if tail ≥ 0 then rest.length else 0⟩,
        if fits then feed else feed.take sentHead),
      limit)

/-- What the agent sends of its feed: a full state's, or a change's, perhaps none. -/
inductive Sent (α : Type)
  | start (activity : List α)
  | change (feed : Option (Change α))

/-- `changes`, as far as the feed goes: none when it didn't change (`feedChange`'s change count) or the removed paths
leave it no room; a full state when the change's head is too large for a message. -/
def changes (cap : Nat) (size : α → Nat) (d : Differ α) (snapshot : List α) (changed : Bool)
    (alone budget fullBudget : Nat) (tooLarge : Bool) : Differ α × Sent α :=
  let (feedChange, limit) :=
    if changed then activityChange size d snapshot alone budget else (none, d.limit)
  if tooLarge then
    let (d, activity) := full cap size snapshot fullBudget
    (d, .start activity)
  else
    match feedChange with
    | none => (⟨d.sent, limit⟩, .change none)
    | some (change, sent) => (⟨sent, limit⟩, .change (some change))

/-! ## The proxy -/

/-- The feed of `RelayCopy.State`: `activity` and `sentFeed`. -/
structure Copy (α : Type) where
  activity : List α
  sentFeed : Nat

/-- `holdFeed`: the newest `room` of the entries, as many as the budgets have room for. -/
def holdFeed (entries : List α) (sent room : Nat) : Copy α := ⟨entries.take room, sent⟩

def keptTail (rest tailCount : Nat) : Nat := if tailCount > 0 then min rest tailCount else rest

/-- `holdFeedChange`, its `from` and `until` named `start` and `stop`, as Lean has the two words. -/
def holdFeedChange (cap : Nat) (c : Copy α) (head : List α) (tailFrom : Int) (tailCount sent room : Nat) : Copy α :=
  let start := if tailFrom < 0 then c.activity.length else min tailFrom.toNat c.activity.length
  let stop := start + keptTail (c.activity.length - start) tailCount
  let entries := (head ++ (c.activity.drop start).take (stop - start)).take cap
  holdFeed entries sent room

def takeFeed (cap : Nat) (c : Copy α) (feed : Change α) (room : Nat) : Copy α :=
  let head := feed.head.take cap
  let sentTail := if feed.tailFrom ≥ 0 then keptTail (c.sentFeed - feed.tailFrom.toNat) feed.tailCount else 0
  holdFeedChange cap c head feed.tailFrom feed.tailCount (min (head.length + sentTail) cap) room

/-- `start`'s feed. -/
def start (cap : Nat) (activity : List α) (room : Nat) : Copy α :=
  let activity := activity.take cap
  holdFeed activity activity.length room

/-- `change`'s feed: none when the change is refused, as one whose tail starts past the agent's feed is, which ends
the stream. -/
def change (cap : Nat) (c : Copy α) (feed : Option (Change α)) (room : Nat) : Option (Copy α) :=
  match feed with
  | none => some c
  | some f => if f.tailFrom > c.sentFeed then none else some (takeFeed cap c f room)

/-- What the proxy does with what the agent sent. -/
def receive (cap : Nat) (c : Copy α) (sent : Sent α) (room : Nat) : Option (Copy α) :=
  match sent with
  | .start activity => some (start cap activity room)
  | .change feed => change cap c feed room

/-! ## A stream -/

/-- What a dashboard update brings to the feed: the agent's snapshot and the budgets it's sent within, and the room
the copy has as it applies it. -/
structure Input (α : Type) where
  snapshot : List α
  changed : Bool
  alone : Nat
  budget : Nat
  fullBudget : Nat
  tooLarge : Bool
  room : Nat

/-- The agent sends an update, and the proxy applies it, or refuses it, ending the stream. -/
def step (size : α → Nat) (cap : Nat) (s : Differ α × Copy α) (i : Input α) : Option (Differ α × Copy α) :=
  let r := changes cap size s.1 i.snapshot i.changed i.alone i.budget i.fullBudget i.tooLarge
  (receive cap s.2 r.2 i.room).map fun c => (r.1, c)

/-- A stream opens with a full state. -/
def connect (size : α → Nat) (cap : Nat) (snapshot : List α) (budget room : Nat) : Differ α × Copy α :=
  ((full cap size snapshot budget).1, start cap (full cap size snapshot budget).2 room)

def run (size : α → Nat) (cap : Nat) : Differ α × Copy α → List (Input α) → Option (Differ α × Copy α)
  | s, [] => some s
  | s, i :: is => (step size cap s i).bind fun s => run size cap s is

/-! Cases over entries that are their own sizes. -/

def d0 := (full 1000 id [4, 3, 2, 1] 100).1
def c0 := start 1000 (full 1000 id [4, 3, 2, 1] 100).2 1000

#guard d0.sent == [4, 3, 2, 1] && c0.activity == [4, 3, 2, 1] && c0.sentFeed == 4

-- Two new lines over the feed sent, its oldest dropped: the change sends them alone, over the run it keeps.
def s1 := changes 1000 id d0 [6, 5, 4, 3, 2] true 100 100 100 false
#guard s1.1.sent == [6, 5, 4, 3, 2]
#guard (match s1.2 with | .change (some ch) => ch.head == [6, 5] && ch.tailFrom == 0 && ch.tailCount == 3 | _ => false)
#guard (receive 1000 c0 s1.2 1000).map (·.activity) == some [6, 5, 4, 3, 2]

-- Its newest line joined, so changed: the run starts at the line after it.
def s2 := changes 1000 id s1.1 [7, 9, 5, 4, 3] true 100 100 100 false
#guard (match s2.2 with | .change (some ch) => ch.head == [7, 9] && ch.tailFrom == 1 && ch.tailCount == 3 | _ => false)
#guard ((receive 1000 c0 s1.2 1000).bind fun c => receive 1000 c s2.2 1000).map (·.activity) == some [7, 9, 5, 4, 3]

-- New lines too large for a change: the whole feed, as much as fits, and the limit lowered to it.
def s3 := changes 1000 id s1.1 [50, 40, 30, 6, 5] true 100 100 100 false
#guard s3.1.sent == [50, 40] && s3.1.limit == 2
#guard (match s3.2 with | .change (some ch) => ch.head == [50, 40] && ch.tailFrom == -1 | _ => false)

-- A copy past its budgets holds the newest entries it has room for.
#guard ((receive 1000 c0 s1.2 2).map (·.activity)) == some [6, 5]

-- A feed longer than the copy keeps, here two entries, is sent as its newest two, so a change whose newest lines all
-- changed is sent whole, and taken.
def long := full 2 id [1, 2, 3, 4] 100
def s4 := changes 2 id long.1 [7, 8, 9, 4] true 100 100 100 false
#guard long.2 == [1, 2] && long.1.limit == 2
#guard (match s4.2 with | .change (some ch) => ch.head == [7, 8] && ch.tailFrom == -1 | _ => false)
#guard (receive 2 (start 2 long.2 1000) s4.2 1000).map (·.activity) == some [7, 8]

end RelayFeed

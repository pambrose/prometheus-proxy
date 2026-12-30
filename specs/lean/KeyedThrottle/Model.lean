/-!
# The keyed throttle

`KeyedThrottle` lets each key pass at most once an `interval`, and at most `maxPassesPerInterval` keys, all together,
pass in one window: the window opens at the first pass after it was last reset, and resets at the first call that reads
the clock an `interval` or more after it opened. `warnThrottled` asks it before every WARN a caller could cause on each
call it makes (December 4 audit, #12).

The model takes a time as a natural number, a `TimeMark` as the time it was made, and `elapsedNow()` as the time read
less the mark's. `admit` reads the clock up to three times, for the window, for the key, and for the pass's mark, at
`t1 ≤ t2 ≤ t3`; the calls take the throttle's monitor in turn and the `TimeSource` is monotonic, so each call reads no
earlier than the one before it last read (`Event.inOrder`). The map of when each key last passed is a function, and
the `LinkedHashMap`'s eviction of its eldest key, past `maxKeys`, and `forget` are each an event that drops any key at
any time (`Event.drop`): more than the map does, which the theorems hold of all the same. A run, `Reach`, is any
sequence of such calls and drops from the throttle as it's built, and records what each did (`Record`).
-/

/- kotlin: src/main/kotlin/io/prometheus/common/KeyedThrottle.kt admit
fun admit(key: K): Admission =
  synchronized(lastPassed) {
    if (windowStart?.let { it.elapsedNow() >= interval } == true) {
      windowStart = null
      windowPasses = 0
      windowCapped = false
    }
    val last = lastPassed[key]
    when {
      last != null && last.elapsedNow() < interval -> {
        Admission.REFUSED
      }

      windowPasses < maxPassesPerInterval -> {
        // One mark for both, so a pass reads the clock once
        val now = timeSource.markNow()
        if (windowPasses++ == 0) windowStart = now
        lastPassed[key] = now
        Admission.PASSED
      }

      windowCapped -> {
        Admission.REFUSED
      }

      else -> {
        Admission.CAPPED.also { windowCapped = true }
      }
    }
  }
-/

/- kotlin: src/main/kotlin/io/prometheus/common/KeyedThrottle.kt forget
fun forget(key: K) {
  synchronized(lastPassed) { lastPassed.remove(key) }
}
-/

/- kotlin: src/main/kotlin/io/prometheus/common/KeyedThrottle.kt private const val MAX_WARNINGS_PER_WINDOW
private const val MAX_WARNINGS_PER_WINDOW = 20
-/

/- kotlin: src/main/kotlin/io/prometheus/common/KeyedThrottle.kt <K : Any> forWarnings
fun <K : Any> forWarnings(timeSource: TimeSource = TimeSource.Monotonic): KeyedThrottle<K> =
  KeyedThrottle(1.minutes, MAX_WARNED_KEYS, timeSource, MAX_WARNINGS_PER_WINDOW)
-/

namespace KeyedThrottle

/-- The throttle's `interval` and `maxPassesPerInterval`, each positive as its `init` requires. -/
structure Config where
  interval : Nat
  maxPasses : Nat
  interval_pos : 0 < interval
  maxPasses_pos : 0 < maxPasses

/-- `forWarnings`: twenty keys a minute, the minute taken as 60 of the model's time units. -/
def forWarnings : Config := ⟨60, 20, by decide, by decide⟩

/-- `Admission` -/
inductive Admission where
  | passed
  | refused
  | capped
deriving DecidableEq, Repr

/-- `windowStart`, `windowPasses`, `windowCapped`, and `lastPassed`. -/
structure State (K : Type) where
  windowStart : Option Nat
  windowPasses : Nat
  windowCapped : Bool
  lastPassed : K → Option Nat

variable {K : Type} [DecidableEq K]

/-- The throttle as it's built: no window, and no key remembered. -/
def State.init : State K := ⟨none, 0, false, fun _ => none⟩

/-- A map's entry for `a` set to `b`. -/
def set {α β : Type} [DecidableEq α] (f : α → β) (a : α) (b : β) : α → β :=
  fun x => if x = a then b else f x

/-- `admit(key)`, reading the clock at `t1` for the window, `t2` for the key, and `t3` for the mark. -/
def admit (cfg : Config) (s : State K) (key : K) (t1 t2 t3 : Nat) : State K × Admission :=
  let s :=
    if (s.windowStart.map fun start => decide (t1 - start ≥ cfg.interval)) = some true then
      { s with windowStart := none, windowPasses := 0, windowCapped := false }
    else s
  let last := s.lastPassed key
  if (last.map fun last => decide (t2 - last < cfg.interval)) = some true then
    (s, .refused)
  else if s.windowPasses < cfg.maxPasses then
    let now := t3
    ({ s with
        windowStart := if s.windowPasses = 0 then some now else s.windowStart
        windowPasses := s.windowPasses + 1
        lastPassed := set s.lastPassed key (some now) }, .passed)
  else if s.windowCapped then
    (s, .refused)
  else
    ({ s with windowCapped := true }, .capped)

/-- `forget(key)`, which the map's eviction of a key does too. -/
def forget (s : State K) (key : K) : State K :=
  { s with lastPassed := set s.lastPassed key none }

/-- What happens to the throttle: a call of `admit`, with its reads of the clock, or a key dropped from the map. -/
inductive Event (K : Type) where
  | call (key : K) (t1 t2 t3 : Nat)
  | drop (key : K)
deriving DecidableEq

def Event.key : Event K → K
  | .call key .. => key
  | .drop key => key

/-- A call's first read of the clock. -/
def Event.first : Event K → Nat
  | .call _ t1 _ _ => t1
  | .drop _ => 0

/-- A call's mark, its last read, the time a pass is remembered by. -/
def Event.mark : Event K → Nat
  | .call _ _ _ t3 => t3
  | .drop _ => 0

/-- Whether an event's reads come in order, none before `c`, the last time read. -/
def Event.inOrder (c : Nat) : Event K → Bool
  | .call _ t1 t2 t3 => decide (c ≤ t1 ∧ t1 ≤ t2 ∧ t2 ≤ t3)
  | .drop _ => true

/-- The last time read once the event is done. -/
def Event.clock (c : Nat) : Event K → Nat
  | .call _ _ _ t3 => t3
  | .drop _ => c

/-- An event, what `admit` said of it (none for a drop), and the window once it's done. -/
structure Record (K : Type) where
  event : Event K
  result : Option Admission
  window : Option Nat
deriving DecidableEq

def step (cfg : Config) (s : State K) : Event K → State K × Record K
  | .call key t1 t2 t3 =>
    let (s', a) := admit cfg s key t1 t2 t3
    (s', ⟨.call key t1 t2 t3, some a, s'.windowStart⟩)
  | .drop key => (forget s key, ⟨.drop key, none, s.windowStart⟩)

/-- A run from the throttle as it's built: its state, what each event did, oldest first, and the last time read. -/
inductive Reach (cfg : Config) : State K → List (Record K) → Nat → Prop
  | init : Reach cfg State.init [] 0
  | next {s : State K} {rs : List (Record K)} {c : Nat} (e : Event K) :
    Reach cfg s rs c → e.inOrder c = true → Reach cfg (step cfg s e).1 (rs ++ [(step cfg s e).2]) (e.clock c)

/-- A run of `events` from `s`, the events taken in order. -/
def run (cfg : Config) (s : State K) : List (Event K) → State K × List (Record K)
  | [] => (s, [])
  | e :: es =>
    let (s', r) := step cfg s e
    let (s'', rs) := run cfg s' es
    (s'', r :: rs)

/-- Whether `events`' reads come in order from `c`. -/
def inOrder (c : Nat) : List (Event K) → Bool
  | [] => true
  | e :: es => e.inOrder c && inOrder (e.clock c) es

/-- The last time `events` read, from `c`. -/
def clockAfter (c : Nat) : List (Event K) → Nat
  | [] => c
  | e :: es => clockAfter (e.clock c) es

/-- A pass's mark. -/
def Record.passMark (r : Record K) : Option Nat :=
  if r.result = some .passed then some r.event.mark else none

/-- The marks of a run's passes. -/
def marks (rs : List (Record K)) : List Nat := rs.filterMap Record.passMark

/-- Whether `m` lies in the span of `length` from `t`, `[t, t + length)`. -/
def within (t length m : Nat) : Bool := decide (t ≤ m ∧ m < t + length)

/-- How many of a run's passes were counted in the window that opened at `w`. -/
def passesIn (w : Nat) (rs : List (Record K)) : Nat :=
  rs.countP fun r => decide (r.result = some .passed ∧ r.window = some w)

/-- How many of a run's calls the cap refused first in the window that opened at `w`. -/
def cappedIn (w : Nat) (rs : List (Record K)) : Nat :=
  rs.countP fun r => decide (r.result = some .capped ∧ r.window = some w)

/-- The record is of a pass of `key`. -/
def Record.passes (r : Record K) (key : K) : Prop := r.result = some .passed ∧ r.event.key = key

/-! Cases at an interval of 10 and two keys a window. -/

def small : Config := ⟨10, 2, by decide, by decide⟩

def results (es : List (Event Nat)) : List (Option Admission) := (run small State.init es).2.map (·.result)

-- A key passes once an interval, however often it's asked about.
#guard results [.call 1 0 0 0, .call 1 5 5 5, .call 1 10 10 10] == [some .passed, some .refused, some .passed]
-- Two keys fill the window; the third is capped, and the fourth refused, until the window resets.
#guard results [.call 1 0 0 0, .call 2 1 1 1, .call 3 2 2 2, .call 4 3 3 3, .call 3 10 10 10] ==
  [some .passed, some .passed, some .capped, some .refused, some .passed]
-- A key forgotten passes at once, and still counts against the cap.
#guard results [.call 1 0 0 0, .drop 1, .call 1 1 1 1, .call 2 2 2 2] ==
  [some .passed, none, some .passed, some .capped]
-- The window opens at its first pass, not at the call that reset it: key 2, refused for its own interval at 10,
-- closes the window, which opens at 15, so 21 is capped.
#guard results [.call 1 0 0 0, .call 2 1 1 1, .call 2 10 10 10, .call 3 15 15 15, .call 4 20 20 20, .call 5 21 21 21] ==
  [some .passed, some .passed, some .refused, some .passed, some .passed, some .capped]

end KeyedThrottle

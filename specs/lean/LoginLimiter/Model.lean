/-!
# The dashboards' limit on wrong logins

`LoginLimiter` refuses a login before its password is looked at once its address has made `perAddress` wrong ones within
`window`, or every address together `overall`, but for an address that logged in rightly within `knownFor`, which the
overall limit lets through (December 4 audit, #20).

The model takes a time as a natural number, a `TimeMark` as the time it was made, and `elapsedNow()` as the time read
less the mark's. A call reads the clock once for each mark it looks at, so each call has a `Reads`: a time for each,
all between `lo` and `hi`, when it took the monitor and when it let go. The calls take the monitor in turn and the
`TimeSource` is monotonic, so each call's `lo` is no earlier than the `hi` of the one before. Each map is a function
from an address's key (`TrustedProxies.clientKey`'s, any value here), and a `LinkedHashMap`'s eviction of its eldest
key, past `maxAddresses`, is an event that drops any key at any time, more than the map does.

`Reach` is any sequence of such calls, a login's check and the record of its result being calls of their own, as they
are in `DashboardServer`, with other logins' between them. `Logins` is the runs in which each login is checked and
recorded before the next is checked.
-/

/- kotlin: src/main/kotlin/io/prometheus/common/dashboard/LoginLimiter.kt isBlocked
fun isBlocked(address: String): Boolean {
  val key = TrustedProxies.clientKey(address)
  val addressFull = byAddress[key]?.let { isFull(it, perAddress) } == true
  val knownOfLate = known[key]?.let { it.elapsedNow() < knownFor } == true
  return addressFull || (isFull(all, overall) && !knownOfLate)
}
-/

/- kotlin: src/main/kotlin/io/prometheus/common/dashboard/LoginLimiter.kt recordFailure
fun recordFailure(address: String): Boolean {
  val now = timeSource.markNow()
  val reachedOverall = add(all, now, overall)
  val reachedAddress = add(byAddress.getOrPut(TrustedProxies.clientKey(address)) { ArrayDeque() }, now, perAddress)
  return reachedOverall || reachedAddress
}
-/

/- kotlin: src/main/kotlin/io/prometheus/common/dashboard/LoginLimiter.kt recordSuccess
fun recordSuccess(address: String) {
  known[TrustedProxies.clientKey(address)] = timeSource.markNow()
}
-/

/- kotlin: src/main/kotlin/io/prometheus/common/dashboard/LoginLimiter.kt isFull
private fun isFull(
  marks: ArrayDeque<TimeMark>,
  limit: Int,
): Boolean {
  while (marks.isNotEmpty() && marks.first().elapsedNow() >= window) {
    marks.removeFirst()
  }
  return marks.size >= limit
}
-/

/- kotlin: src/main/kotlin/io/prometheus/common/dashboard/LoginLimiter.kt add
private fun add(
  marks: ArrayDeque<TimeMark>,
  now: TimeMark,
  limit: Int,
): Boolean {
  val wasFull = isFull(marks, limit)
  marks.addLast(now)
  while (marks.size > limit) {
    marks.removeFirst()
  }
  return !wasFull && marks.size >= limit
}
-/

namespace LoginLimiter

/-- The limiter's settings. -/
structure Config where
  perAddress : Nat
  overall : Nat
  window : Nat
  knownFor : Nat

/-- `byAddress`, an address with no entry having no marks, `known`, and `all`. -/
structure State (K : Type) where
  byAddress : K → List Nat
  known : K → Option Nat
  all : List Nat

/-- One call's reads of the clock: for each mark of the address's list, of `all`, and for the address's right login. -/
structure Reads where
  lo : Nat
  hi : Nat
  address : Nat → Nat
  overall : Nat → Nat
  known : Nat
  address_in : ∀ i, lo ≤ address i ∧ address i ≤ hi
  overall_in : ∀ i, lo ≤ overall i ∧ overall i ≤ hi
  known_in : lo ≤ known ∧ known ≤ hi

/-- Every read at `t`. -/
def Reads.at (t : Nat) : Reads :=
  ⟨t, t, fun _ => t, fun _ => t, t, fun _ => ⟨Nat.le_refl _, Nat.le_refl _⟩, fun _ => ⟨Nat.le_refl _, Nat.le_refl _⟩,
    Nat.le_refl _, Nat.le_refl _⟩

variable {K : Type} [DecidableEq K]

def State.init : State K := ⟨fun _ => [], fun _ => none, []⟩

/-- A map's entry for `a` set to `b`. -/
def set {β : Type} (f : K → β) (a : K) (b : β) : K → β := fun x => if x = a then b else f x

/-- `isFull`'s loop: the marks left, the clock read for the `i`-th mark at `clock i`. -/
def prune (window : Nat) (clock : Nat → Nat) : List Nat → List Nat
  | [] => []
  | m :: ms => if clock 0 - m ≥ window then prune window (fun i => clock (i + 1)) ms else m :: ms

/-- `isFull(marks, limit)`, given the marks its loop leaves. -/
def isFull (marks : List Nat) (limit : Nat) : Bool := decide (marks.length ≥ limit)

/-- `add(marks, now, limit)`: the marks kept, the latest `limit`, and whether that made them full. -/
def add (window : Nat) (clock : Nat → Nat) (marks : List Nat) (now limit : Nat) : List Nat × Bool :=
  let marks := prune window clock marks
  let wasFull := isFull marks limit
  let marks := marks ++ [now]
  let marks := marks.drop (marks.length - limit)
  (marks, !wasFull && decide (marks.length ≥ limit))

/-- `isBlocked(address)`. An address past its own limit leaves `all` unread. -/
def isBlocked (cfg : Config) (s : State K) (key : K) (r : Reads) : State K × Bool :=
  let mine := prune cfg.window r.address (s.byAddress key)
  let s := { s with byAddress := set s.byAddress key mine }
  let addressFull := isFull mine cfg.perAddress
  let knownOfLate := (s.known key).any fun m => decide (r.known - m < cfg.knownFor)
  if addressFull then (s, true)
  else
    let all := prune cfg.window r.overall s.all
    ({ s with all := all }, isFull all cfg.overall && !knownOfLate)

/-- `recordFailure(address)`, its mark made at `r.lo`, before its other reads. -/
def recordFailure (cfg : Config) (s : State K) (key : K) (r : Reads) : State K × Bool :=
  let (all, reachedOverall) := add cfg.window r.overall s.all r.lo cfg.overall
  let (mine, reachedAddress) := add cfg.window r.address (s.byAddress key) r.lo cfg.perAddress
  ({ s with all := all, byAddress := set s.byAddress key mine }, reachedOverall || reachedAddress)

/-- `recordSuccess(address)`, its mark made at `now`. -/
def recordSuccess (s : State K) (key : K) (now : Nat) : State K :=
  { s with known := set s.known key (some now) }

/-- What has happened to the limiter: `spared` says of a wrong login that the overall limit let it through because its
address was known (`knownLate`), which only a run's `Logins` gives a meaning. -/
inductive Entry (K : Type) where
  | wrong (key : K) (mark : Nat) (spared : Bool)
  | right (key : K) (mark : Nat)
  | dropMarks (key : K)
  | dropKnown (key : K)

/-- Every wrong login's mark, oldest first. -/
def wrongs (log : List (Entry K)) : List Nat :=
  log.filterMap fun | .wrong _ m _ => some m | _ => none

/-- The marks of the wrong logins the overall limit didn't spare. -/
def unspared (log : List (Entry K)) : List Nat :=
  log.filterMap fun | .wrong _ m false => some m | _ => none

/-- The marks of `key`'s wrong logins since its entry was last dropped. -/
def wrongsOf (key : K) (log : List (Entry K)) : List Nat :=
  log.foldl (init := []) fun ms e =>
    match e with
    | .wrong k m _ => if key = k then ms ++ [m] else ms
    | .dropMarks k => if key = k then [] else ms
    | _ => ms

/-- When `key` last logged in rightly, unless that has been dropped since. -/
def lastRight (key : K) (log : List (Entry K)) : Option Nat :=
  log.foldl (init := none) fun last e =>
    match e with
    | .right k m => if key = k then some m else last
    | .dropKnown k => if key = k then none else last
    | _ => last

/-- How many of `marks` are less than `window` old at `t`. -/
def recent (window t : Nat) (marks : List Nat) : Nat := marks.countP fun m => decide (t < m + window)

/-- How many of `marks` lie in `[t, t + window)`. -/
def inSpan (window t : Nat) (marks : List Nat) : Nat := marks.countP fun m => decide (t ≤ m ∧ m < t + window)

/-- Whether `key` logged in rightly less than `knownFor` before `t`. -/
def knownLate (cfg : Config) (key : K) (log : List (Entry K)) (t : Nat) : Bool :=
  (lastRight key log).any fun m => decide (t - m < cfg.knownFor)

/-- Any run of calls from the limiter as it's built: its state, what happened, oldest first, and the last time read. -/
inductive Reach (cfg : Config) : State K → List (Entry K) → Nat → Prop
  | init : Reach cfg State.init [] 0
  | check {s : State K} {log : List (Entry K)} {c : Nat} (key : K) (r : Reads) :
    Reach cfg s log c → c ≤ r.lo → Reach cfg (isBlocked cfg s key r).1 log r.hi
  | wrong {s : State K} {log : List (Entry K)} {c : Nat} (key : K) (r : Reads) (spared : Bool) :
    Reach cfg s log c → c ≤ r.lo → Reach cfg (recordFailure cfg s key r).1 (log ++ [.wrong key r.lo spared]) r.hi
  | right {s : State K} {log : List (Entry K)} {c : Nat} (key : K) (now : Nat) :
    Reach cfg s log c → c ≤ now → Reach cfg (recordSuccess s key now) (log ++ [.right key now]) now
  | dropMarks {s : State K} {log : List (Entry K)} {c : Nat} (key : K) :
    Reach cfg s log c → Reach cfg { s with byAddress := set s.byAddress key [] } (log ++ [.dropMarks key]) c
  | dropKnown {s : State K} {log : List (Entry K)} {c : Nat} (key : K) :
    Reach cfg s log c → Reach cfg { s with known := set s.known key none } (log ++ [.dropKnown key]) c

/-- A run of logins taken one at a time: a refused one records nothing, and one let through is recorded, wrong or right,
before the next is checked. -/
inductive Logins (cfg : Config) : State K → List (Entry K) → Nat → Prop
  | init : Logins cfg State.init [] 0
  | refused {s : State K} {log : List (Entry K)} {c : Nat} (key : K) (r : Reads) :
    Logins cfg s log c → c ≤ r.lo → (isBlocked cfg s key r).2 = true → Logins cfg (isBlocked cfg s key r).1 log r.hi
  | wrong {s : State K} {log : List (Entry K)} {c : Nat} (key : K) (r r' : Reads) :
    Logins cfg s log c → c ≤ r.lo → (isBlocked cfg s key r).2 = false → r.hi ≤ r'.lo →
      Logins cfg (recordFailure cfg (isBlocked cfg s key r).1 key r').1
        (log ++ [.wrong key r'.lo (knownLate cfg key log r.known)]) r'.hi
  | right {s : State K} {log : List (Entry K)} {c : Nat} (key : K) (r : Reads) (now : Nat) :
    Logins cfg s log c → c ≤ r.lo → (isBlocked cfg s key r).2 = false → r.hi ≤ now →
      Logins cfg (recordSuccess (isBlocked cfg s key r).1 key now) (log ++ [.right key now]) now
  | dropMarks {s : State K} {log : List (Entry K)} {c : Nat} (key : K) :
    Logins cfg s log c → Logins cfg { s with byAddress := set s.byAddress key [] } (log ++ [.dropMarks key]) c
  | dropKnown {s : State K} {log : List (Entry K)} {c : Nat} (key : K) :
    Logins cfg s log c → Logins cfg { s with known := set s.known key none } (log ++ [.dropKnown key]) c

/-! Cases at two wrong logins an address and three in all, a window of 10, and a right login known for 100. -/

def small : Config := ⟨2, 3, 10, 100⟩

/-- A call, for a case: a check, or a wrong or right login recorded unchecked. -/
inductive Call where
  | check (key t : Nat)
  | wrong (key t : Nat)
  | right (key t : Nat)

/-- What each call answered: whether the login is refused, or whether the wrong one reached a limit. -/
def answers (s : State Nat) : List Call → List Bool
  | [] => []
  | .check k t :: cs => let (s, b) := isBlocked small s k (.at t); b :: answers s cs
  | .wrong k t :: cs => let (s, b) := recordFailure small s k (.at t); b :: answers s cs
  | .right k t :: cs => answers (recordSuccess s k t) cs

-- The second wrong login reaches the address's limit, which refuses it, and no other, until the first is 10 old.
#guard answers .init [.wrong 1 0, .wrong 1 5, .check 1 9, .check 2 9, .check 1 10] == [false, true, true, false, false]
-- The third in all refuses an address that hasn't logged in rightly, and lets one that has through, for 100.
#guard answers .init [.right 9 0, .wrong 1 1, .wrong 2 2, .wrong 3 3, .check 4 4, .check 9 4] ==
  [false, false, true, true, false]
#guard answers .init [.right 9 0, .wrong 1 98, .wrong 2 98, .wrong 3 98, .check 9 99, .check 9 100] ==
  [false, false, true, false, true]
-- Logins checked before any is recorded all pass, so more than the limit are.
#guard answers .init [.check 1 0, .check 1 0, .check 1 0, .wrong 1 1, .wrong 1 1, .wrong 1 1] ==
  [false, false, false, false, true, true]

end LoginLimiter

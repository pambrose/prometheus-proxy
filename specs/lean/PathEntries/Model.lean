/-!
# The proxy's path map

`PathEntries` holds each path's entry and, for each agent, the paths whose waiting list names it, so that taking an
agent off the lists it's on (`forgetWaiter`) visits only those paths. `store` is the only way to change an entry: it
keeps that index in step with the lists, and charges each list to the path budgets of the path's identity, giving back
what it charged whatever changes the list.

The model takes an entry, `AgentContextInfo`, as a value with an identity and a waiting list, each waiter as its
agentId, and a list's charge, `PathFootprint.waiting(path, count)`, as a function of the path and the list's length.
`PathBytes` is a count for each identity, of which the model keeps the part the lists add; its other charges, the paths'
registrations, don't change while `PathEntries`' caller holds it. `add` and `release` change the count through
`IdentityBytes.change`, which drops a count that falls to zero or below, and the model takes them as exact, which they
are: neither what the lists charge an identity (`charged_nonneg`) nor what its registrations do (`PathLedger`)
falls below zero.
Kotlin's `===`, which `store` asks of the waiting lists, is any test that holds only of equal lists. `withinBudget`'s
`fits`, which asks the path budgets, is any test, given the map as it is. A Kotlin set is a list without repeats, read
only for what it holds.
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/PathEntries.kt touch
fun touch() {
  version += 1
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/PathEntries.kt store
fun store(
  path: String,
  info: AgentContextInfo?,
): AgentContextInfo? {
  touch()
  val old = entries[path]
  val stored = info?.let { withinBudget(path, old, it) }
  if (stored == null) entries.remove(path) else entries[path] = stored
  val before = old?.waiting.orEmpty()
  val after = stored?.waiting.orEmpty()
  // A copy of an entry keeps its list, so most changes leave the index, and what the list was charged, as they are.
  if (before === after && old?.identityName == stored?.identityName)
    return stored
  charge(path, old, stored)
  before.forEach { waiter ->
    waited[waiter.agentId]?.also { paths ->
      paths.remove(path)
      if (paths.isEmpty())
        waited.remove(waiter.agentId)
    }
  }
  after.forEach { waiter -> waited.getOrPut(waiter.agentId) { HashSet() }.add(path) }
  return stored
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/PathEntries.kt withinBudget
private fun withinBudget(
  path: String,
  old: AgentContextInfo?,
  info: AgentContextInfo,
): AgentContextInfo {
  val waiting = info.waiting
  val freed = listBytes(path, old)
  val identityFreed = if (old?.identityName == info.identityName) freed else 0L

  fun fits(count: Int): Boolean {
    val bytes = PathFootprint.waiting(path, count)
    return bytes <= identityFreed ||
      pathBytes.rejection(info.identityName, bytes, identityFreed = identityFreed, totalFreed = freed) == null
  }
  if (fits(waiting.size))
    return info
  val count = (waiting.size - 1 downTo 1).firstOrNull { fits(it) } ?: 0
  return info.copy(waiting = waiting.takeLast(count))
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/PathEntries.kt charge
private fun charge(
  path: String,
  old: AgentContextInfo?,
  stored: AgentContextInfo?,
) {
  val kept = old?.identityName?.takeIf { it == stored?.identityName }
  if (kept != null) {
    adjust(kept, listBytes(path, stored) - listBytes(path, old))
  } else {
    old?.let { adjust(it.identityName, -listBytes(path, it)) }
    stored?.let { adjust(it.identityName, listBytes(path, it)) }
  }
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/PathEntries.kt listBytes
private fun listBytes(
  path: String,
  info: AgentContextInfo?,
): Long = info?.let { PathFootprint.waiting(path, it.waiting.size) } ?: 0L
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/PathEntries.kt adjust
private fun adjust(
  identity: String,
  delta: Long,
) {
  when {
    delta > 0 -> pathBytes.add(identity, delta)
    delta < 0 -> pathBytes.release(identity, -delta)
  }
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/PathBytes.kt add
fun add(
  identity: String,
  bytes: Long,
): Unit = synchronized(this) { change(identity, bytes) }
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/IdentityBytes.kt release
fun release(
  identity: String,
  bytes: Long,
): Unit = synchronized(this) { change(identity, -bytes) }
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/IdentityBytes.kt change
protected fun change(
  identity: String,
  delta: Long,
) {
  if (delta == 0L)
    return
  val identityHeld = (byIdentity[identity] ?: 0L) + delta
  if (identityHeld > 0) byIdentity[identity] = identityHeld else byIdentity.remove(identity)
  total += delta
  changed(identity, identityHeld, delta)
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/PathEntries.kt forgetWaiter
fun forgetWaiter(agentId: String) {
  waited.remove(agentId)?.forEach { path ->
    entries[path]?.also { store(path, it.withoutWaiter(agentId)) }
  }
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt withoutWaiter
fun withoutWaiter(agentId: String): AgentContextInfo {
  if (waiting.none { it.agentId == agentId })
    return this
  return copy(waiting = waiting.filterNot { it.agentId == agentId }.ifEmpty { emptyList() })
}
-/

namespace PathEntries

/-- What the model leaves to the rest of the proxy: `κ` a path, `A` an agentId, `I` an identity, `W` a waiter, and
`E` an entry. -/
structure Env (κ A I W E : Type) where
  /-- `info.identityName` -/
  identity : E → I
  /-- `info.waiting` -/
  waiting : E → List W
  /-- `waiter.agentId` -/
  agentId : W → A
  /-- `info.copy(waiting = list)` -/
  withWaiting : E → List W → E
  waiting_withWaiting : ∀ e l, waiting (withWaiting e l) = l
  identity_withWaiting : ∀ e l, identity (withWaiting e l) = identity e
  /-- `PathFootprint.waiting(path, count)` -/
  cost : κ → Nat → Nat
  /-- `===` on two waiting lists -/
  same : List W → List W → Bool
  same_eq : ∀ a b, same a b = true → a = b

variable {κ A I W E : Type} [DecidableEq κ] [DecidableEq A] [DecidableEq I]

/-- The map: `entries`, `waited`, the part of `pathBytes` the lists add, and `version`. -/
structure State (κ A I E : Type) where
  entries : κ → Option E
  waited : A → Option (List κ)
  charged : I → Int
  version : Nat

def State.empty : State κ A I E := ⟨fun _ => none, fun _ => none, fun _ => 0, 0⟩

/-- A map's entry for `a` set to `b`. -/
def set {α β : Type} [DecidableEq α] (f : α → β) (a : α) (b : β) : α → β :=
  fun x => if x = a then b else f x

/-- `withinBudget`'s `fits(count)`: whether a list of `count` waiters, as `path`'s entry in place of `old`, fits the
path budgets, as the map now stands. -/
abbrev Fits (κ A I E : Type) := State κ A I E → κ → Option E → E → Nat → Bool

def listBytes (env : Env κ A I W E) (path : κ) : Option E → Nat
  | none => 0
  | some e => env.cost path (env.waiting e).length

/-- `adjust`, `pathBytes.add` and `release` each changing the identity's count by what they're given. -/
def adjust (charged : I → Int) (identity : I) (delta : Int) : I → Int :=
  if delta > 0 then set charged identity (charged identity + delta)
  else if delta < 0 then set charged identity (charged identity - -delta)
  else charged

def charge (env : Env κ A I W E) (charged : I → Int) (path : κ) (old stored : Option E) : I → Int :=
  let kept := match old with
    | some o => if stored.map env.identity = some (env.identity o) then some (env.identity o) else none
    | none => none
  match kept with
  | some k => adjust charged k ((listBytes env path stored : Int) - listBytes env path old)
  | none =>
    let charged := match old with
      | some o => adjust charged (env.identity o) (-(listBytes env path (some o) : Int))
      | none => charged
    match stored with
    | some st => adjust charged (env.identity st) (listBytes env path (some st))
    | none => charged

/-- `withinBudget`: the entry, or, when its list doesn't fit, a copy keeping the newest of its waiters that do:
`(waiting.size - 1 downTo 1).firstOrNull { fits(it) } ?: 0` of them, `takeLast(count)` being `drop(size - count)`. -/
def withinBudget (env : Env κ A I W E) (fits : Nat → Bool) (info : E) : E :=
  let waiting := env.waiting info
  if fits waiting.length then info
  else
    let count := ((List.range' 1 (waiting.length - 1)).reverse.find? fits).getD 0
    env.withWaiting info (waiting.drop (waiting.length - count))

/-- `waited[agent]?.also { paths -> paths.remove(path); if (paths.isEmpty()) waited.remove(agent) }` -/
def removeWaiter (waited : A → Option (List κ)) (agent : A) (path : κ) : A → Option (List κ) :=
  match waited agent with
  | none => waited
  | some paths =>
    let paths := paths.erase path
    if paths.isEmpty then set waited agent none else set waited agent (some paths)

/-- `waited.getOrPut(agent) { HashSet() }.add(path)` -/
def addWaiter (waited : A → Option (List κ)) (agent : A) (path : κ) : A → Option (List κ) :=
  set waited agent (some (((waited agent).getD []).insert path))

def store (env : Env κ A I W E) (fits : Fits κ A I E) (s : State κ A I E) (path : κ) (info : Option E) :
    State κ A I E × Option E :=
  let s := { s with version := s.version + 1 }
  let old := s.entries path
  let stored := info.map fun i => withinBudget env (fits s path old i) i
  let entries := set s.entries path stored
  let before := (old.map env.waiting).getD []
  let after := (stored.map env.waiting).getD []
  if env.same before after && old.map env.identity == stored.map env.identity then
    ({ s with entries }, stored)
  else
    let charged := charge env s.charged path old stored
    let waited := before.foldl (fun w waiter => removeWaiter w (env.agentId waiter) path) s.waited
    let waited := after.foldl (fun w waiter => addWaiter w (env.agentId waiter) path) waited
    ({ s with entries, waited, charged }, stored)

/-- `info.withoutWaiter(agentId)` -/
def withoutWaiter (env : Env κ A I W E) (e : E) (agent : A) : E :=
  if (env.waiting e).all (fun w => env.agentId w != agent) then e
  else env.withWaiting e ((env.waiting e).filter (fun w => env.agentId w != agent))

/-- `forgetWaiter(agentId)` -/
def forgetWaiter (env : Env κ A I W E) (fits : Fits κ A I E) (s : State κ A I E) (agent : A) : State κ A I E :=
  match s.waited agent with
  | none => s
  | some paths =>
    paths.foldl
      (fun s path =>
        match s.entries path with
        | some e => (store env fits s path (some (withoutWaiter env e agent))).1
        | none => s)
      { s with waited := set s.waited agent none }

/-- Stores, one after another. -/
def run (env : Env κ A I W E) (fits : Fits κ A I E) (s : State κ A I E) (ops : List (κ × Option E)) :
    State κ A I E :=
  ops.foldl (fun s op => (store env fits s op.1 op.2).1) s

/-! Cases over entries that are an identity and a list of agentIds, each list charged ten bytes a waiter. -/

def sample : Env String String String String (String × List String) where
  identity e := e.1
  waiting e := e.2
  agentId w := w
  withWaiting e l := (e.1, l)
  waiting_withWaiting _ _ := rfl
  identity_withWaiting _ _ := rfl
  cost _ n := 10 * n
  same _ _ := false
  same_eq _ _ h := by cases h

def roomy : Fits String String String (String × List String) := fun _ _ _ _ _ => true

def s1 := (store sample roomy State.empty "p1" (some ("alice", ["a1", "a2"]))).1
def s2 := (store sample roomy s1 "p2" (some ("bob", ["a1"]))).1
def s3 := forgetWaiter sample roomy s2 "a1"

#guard s1.waited "a1" == some ["p1"] && s1.waited "a2" == some ["p1"] && s1.charged "alice" == 20
#guard s2.waited "a1" == some ["p2", "p1"] && s2.charged "bob" == 10 && s2.version == 2
-- Forgetting an agent takes it off both lists, gives back its share of each, and leaves it no set.
#guard s3.waited "a1" == none && s3.waited "a2" == some ["p1"]
#guard s3.entries "p1" == some ("alice", ["a2"]) && s3.entries "p2" == some ("bob", [])
#guard s3.charged "alice" == 10 && s3.charged "bob" == 0
-- Removing an entry gives back its list's charge and empties its waiters' sets.
#guard ((store sample roomy s1 "p1" none).1.charged "alice") == 0
#guard ((store sample roomy s1 "p1" none).1.waited "a2") == none
-- A list past the budgets keeps the newest waiters that fit, or none.
#guard (store sample (fun _ _ _ _ count => count ≤ 1) State.empty "p1" (some ("alice", ["a1", "a2", "a3"]))).2 ==
  some ("alice", ["a3"])
#guard (store sample (fun _ _ _ _ count => count == 0) State.empty "p1" (some ("alice", ["a1", "a2"]))).2 ==
  some ("alice", [])

end PathEntries

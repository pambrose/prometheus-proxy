import PathLedger.Model

/-!
# What exact counts are

What the theorems say the counts and charges are (`Exact`), and that they're what the path map says (`Inv`).
-/

namespace PathLedger

variable {κ A I : Type} [DecidableEq I] [DecidableEq A]

/-- What `i`'s agents add up to of `f`, each counted against `i` -/
def share (agents : List A) (counted : A → Option I) (f : A → Int) (i : I) : Int :=
  (agents.map fun a => if counted a = some i then f a else 0).sum

/-- The counts are exact: each agent serves `serves` paths, which hold `holds`, and the lists and series of each
identity's paths hold `other`. -/
structure Exact (agents : List A) (ids : List I) (s : State κ A I) (serves holds : A → Int) (other : I → Int) :
    Prop where
  agentCounts : ∀ a, s.agentCounts a = serves a
  counted : ∀ a, s.counted a = none ↔ serves a = 0
  identityCounts : ∀ i, s.identityCounts i = share agents s.counted serves i
  byIdentity : ∀ i, s.byIdentity i = share agents s.counted holds i + other i
  total : s.total = (ids.map s.byIdentity).sum
  serves_nonneg : ∀ a, 0 ≤ serves a
  holds_nonneg : ∀ a, 0 ≤ holds a
  holds_none : ∀ a, serves a = 0 → holds a = 0
  other_nonneg : ∀ i, 0 ≤ other i
  ids : ∀ a i, s.counted a = some i → i ∈ ids

/-- How many times `a` serves the path of an entry, once or not at all -/
def servesIn (e : Option (Entry A I)) (a : A) : Int :=
  match e with
  | some e => if a ∈ e.agents then 1 else 0
  | none => 0

/-- What `a`'s registration of the path of an entry holds -/
def holdsIn (e : Option (Entry A I)) (a : A) : Int :=
  match e with
  | some e => if a ∈ e.agents then (e.bytesOf a : Int) else 0
  | none => 0

/-- How many of the paths `keys` `a` serves -/
def servesOf (keys : List κ) (entries : κ → Option (Entry A I)) (a : A) : Int :=
  (keys.map fun p => servesIn (entries p) a).sum

/-- What `a`'s registrations of the paths `keys` hold -/
def holdsOf (keys : List κ) (entries : κ → Option (Entry A I)) (a : A) : Int :=
  (keys.map fun p => holdsIn (entries p) a).sum

/-- An entry has an agent, each once, and says what an agent's registration holds only of those it has. -/
structure Entry.Good (agents : List A) (e : Entry A I) : Prop where
  nodup : e.agents.Nodup
  known : ∀ a ∈ e.agents, a ∈ agents
  targets : ∀ a, a ∉ e.agents → e.targets a = none

/-- The map, the counts, and `other`, what the lists and series hold: every entry is of one of `keys`, and the counts
are what the entries add up to. -/
structure Inv (keys : List κ) (agents : List A) (ids : List I) (s : State κ A I) (other : I → Int) : Prop where
  exact : Exact agents ids s (servesOf keys s.entries) (holdsOf keys s.entries) other
  covers : ∀ p e, s.entries p = some e → p ∈ keys
  entry : ∀ p e, s.entries p = some e → e.Good agents

end PathLedger

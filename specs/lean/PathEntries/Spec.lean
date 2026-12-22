import PathEntries.Model

/-!
# What an exact path map is

What the theorems say the map is after any stores (`Inv`).
-/

namespace PathEntries

variable {κ A I W E : Type} [DecidableEq κ] [DecidableEq A] [DecidableEq I]

/-- `agent`'s set holds `path`. -/
def WaitsIn (waited : A → Option (List κ)) (agent : A) (path : κ) : Prop :=
  ∃ ps, waited agent = some ps ∧ path ∈ ps

/-- No set is empty, and none repeats a path. -/
def NoEmptyIn (waited : A → Option (List κ)) : Prop := ∀ a ps, waited a = some ps → ps ≠ [] ∧ ps.Nodup

/-- The agentIds an entry's list names; none for no entry. -/
def namesOf (env : Env κ A I W E) (entry : Option E) : List A := ((entry.map env.waiting).getD []).map env.agentId

/-- `path`'s entry names `agent`. -/
def Lists (env : Env κ A I W E) (s : State κ A I E) (agent : A) (path : κ) : Prop :=
  agent ∈ namesOf env (s.entries path)

/-- `agent`'s set holds exactly the paths whose lists name it. -/
def IndexedAt (env : Env κ A I W E) (s : State κ A I E) (agent : A) : Prop :=
  ∀ p, WaitsIn s.waited agent p ↔ Lists env s agent p

/-- What `path`'s list charges `i`: its footprint, when it's an entry of `i`'s. -/
def contribOf (env : Env κ A I W E) (path : κ) (entry : Option E) (i : I) : Int :=
  match entry with
  | some e => if i = env.identity e then (env.cost path (env.waiting e).length : Int) else 0
  | none => 0

/-- What the lists of the paths `ps` charge `i`. -/
def held (env : Env κ A I W E) (s : State κ A I E) (ps : List κ) (i : I) : Int :=
  (ps.map fun p => contribOf env p (s.entries p) i).sum

/-- The charges exact: every entry's path among `ps`, and each identity charged what its lists' footprints add up
to. -/
structure Charged (env : Env κ A I W E) (ps : List κ) (s : State κ A I E) : Prop where
  nodup : ps.Nodup
  covers : ∀ p e, s.entries p = some e → p ∈ ps
  balanced : ∀ i, s.charged i = held env s ps i

/-- The map as `PathEntries` keeps it: every set exact and none empty, and the charges exact. -/
structure Inv (env : Env κ A I W E) (ps : List κ) (s : State κ A I E) : Prop where
  indexed : ∀ a, IndexedAt env s a
  noEmpty : NoEmptyIn s.waited
  charged : Charged env ps s

end PathEntries

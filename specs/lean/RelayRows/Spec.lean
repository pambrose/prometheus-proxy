import RelayRows.Model

/-!
# What the proxy shows

What `relay_rows` says a copy shows of the agent's paths (`Shows`), and what it assumes of the snapshots and the
budgets.
-/

namespace RelayRows

variable {K V R W C : Type}

/-- The views have distinct keys. -/
def Distinct (x : Codec K V R W C) (vs : List V) : Prop := (vs.map x.viewKey).Nodup

/-- Room for every row, and none let go of. -/
def Roomy (rooms : Nat → Room K C) : Prop := ∀ i, (∀ j, (rooms i).fits j = true) ∧ (rooms i).dropped = []

/-- Room for every row of `vs`, whose paths the proxy takes. -/
def Takes (x : Codec K V R W C) (rooms : Nat → Room K C) (vs : List V) : Prop :=
  Roomy rooms ∧ ∀ v ∈ vs, x.keeps (x.viewKey v) = true

/-- What a copy shows of the agent's paths `vs`. -/
structure Shows (x : Codec K V R W C) (s : State K W) (vs : List V) : Prop where
  held : ∀ k w, s.held k = some w → x.keeps k = true ∧
    ∃ v ∈ vs, x.viewKey v = k ∧ ∃ r cut, x.norm r = x.norm (x.row v) ∧ w = x.decode cut r
  missing : ∀ v ∈ vs, s.held (x.viewKey v) = none → s.rowsCut = true

/-- The agent's paths after its rounds: the last one's snapshot. -/
def latest (first : List V) (rs : List (Round K V C)) : List V := rs.foldl (fun _ r => r.snapshot) first

/-- Every row had room, and the proxy takes every path. -/
def Whole (x : Codec K V R W C) (first : List V) (rooms : Nat → Room K C) (rs : List (Round K V C)) : Prop :=
  Takes x rooms first ∧ ∀ r ∈ rs, Takes x r.rooms r.snapshot

end RelayRows

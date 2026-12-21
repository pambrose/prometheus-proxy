import PathEntries.Model

/-!
# The path map's index and charges stay exact

* `Inv.store`: from a map whose index is exact, each agent's set holding the paths whose lists name it and no set
  empty, and whose identities are charged what their lists' footprints add up to, a `store` leaves a map of which all
  of that holds.
* `run_inv`: so does any run of stores from the empty map, and so `charged_nonneg`: a release never takes an identity
  below what its other charges hold.
* `forgetWaiter_inv`: `forgetWaiter` takes the agent off every list, changes only the entries of the paths its set
  held, and leaves the index and the charges exact.
* `withinBudget_spec`: a list the path budgets have no room for keeps its newest waiters, as many as they have room
  for.
-/

namespace PathEntries

variable {κ A I W E : Type} [DecidableEq κ] [DecidableEq A] [DecidableEq I]

@[simp] theorem set_same {α β : Type} [DecidableEq α] {f : α → β} {a : α} {b : β} : set f a b a = b := by
  simp [set]

@[simp] theorem set_other {α β : Type} [DecidableEq α] {f : α → β} {a x : α} {b : β} (h : x ≠ a) :
    set f a b x = f x := by
  simp [set, h]

/-! ## The sets of `waited` -/

/-- `agent`'s set holds `path`. -/
def WaitsIn (waited : A → Option (List κ)) (agent : A) (path : κ) : Prop :=
  ∃ ps, waited agent = some ps ∧ path ∈ ps

/-- No set is empty, and none repeats a path. -/
def NoEmptyIn (waited : A → Option (List κ)) : Prop := ∀ a ps, waited a = some ps → ps ≠ [] ∧ ps.Nodup

theorem removeWaiter_waits {w : A → Option (List κ)} {agent : A} {path : κ} (hn : NoEmptyIn w) (b : A) (p : κ) :
    WaitsIn (removeWaiter w agent path) b p ↔ WaitsIn w b p ∧ ¬(b = agent ∧ p = path) := by
  unfold removeWaiter
  cases hw : w agent with
  | none =>
    simp only
    constructor
    · rintro h
      refine ⟨h, ?_⟩
      rintro ⟨rfl, -⟩
      obtain ⟨ps, hps, -⟩ := h
      rw [hw] at hps
      cases hps
    · exact fun h => h.1
  | some ps =>
    have hnd := (hn agent ps hw).2
    simp only
    split
    · rename_i hempty
      by_cases hb : b = agent
      · subst hb
        simp only [WaitsIn, set_same, reduceCtorEq, false_and, exists_false, false_iff, not_and, true_and, hw,
          Option.some.injEq, exists_eq_left']
        intro hp hpath
        have : p ∈ ps.erase path := (List.Nodup.mem_erase_iff hnd).mpr ⟨hpath, hp⟩
        simp [List.isEmpty_iff.mp hempty] at this
      · simp [WaitsIn, hb]
    · by_cases hb : b = agent
      · subst hb
        simp [WaitsIn, hw, List.Nodup.mem_erase_iff hnd, and_comm]
      · simp [WaitsIn, hb]

theorem removeWaiter_noEmpty {w : A → Option (List κ)} {agent : A} {path : κ} (hn : NoEmptyIn w) :
    NoEmptyIn (removeWaiter w agent path) := by
  unfold removeWaiter
  cases hw : w agent with
  | none => exact hn
  | some ps =>
    simp only
    intro b qs hqs
    split at hqs
    · by_cases hb : b = agent
      · subst hb; simp at hqs
      · rw [set_other hb] at hqs; exact hn b qs hqs
    · rename_i hempty
      by_cases hb : b = agent
      · subst hb
        simp only [set_same, Option.some.injEq] at hqs
        subst hqs
        exact ⟨by simpa using hempty, (hn b ps hw).2.erase path⟩
      · rw [set_other hb] at hqs; exact hn b qs hqs

theorem addWaiter_waits {w : A → Option (List κ)} {agent : A} {path : κ} (b : A) (p : κ) :
    WaitsIn (addWaiter w agent path) b p ↔ WaitsIn w b p ∨ (b = agent ∧ p = path) := by
  unfold addWaiter
  by_cases hb : b = agent
  · subst hb
    cases hw : w b with
    | none => simp [WaitsIn, hw]
    | some ps => simp [WaitsIn, hw, List.mem_insert_iff, or_comm]
  · simp [WaitsIn, hb]

theorem nodup_insert {l : List κ} {a : κ} (h : l.Nodup) : (l.insert a).Nodup := by
  unfold List.insert
  split
  · exact h
  · rename_i ha
    exact List.nodup_cons.mpr ⟨by simpa using ha, h⟩

theorem addWaiter_noEmpty {w : A → Option (List κ)} {agent : A} {path : κ} (hn : NoEmptyIn w) :
    NoEmptyIn (addWaiter w agent path) := by
  intro b qs hqs
  unfold addWaiter at hqs
  by_cases hb : b = agent
  · subst hb
    simp only [set_same, Option.some.injEq] at hqs
    subst hqs
    refine ⟨List.ne_nil_of_mem List.mem_insert_self, ?_⟩
    cases hw : w b with
    | none => simp
    | some ps => exact nodup_insert (hn b ps hw).2
  · rw [set_other hb] at hqs; exact hn b qs hqs

theorem removeAll_spec {path : κ} (agentId : W → A) :
    ∀ (ws : List W) (w : A → Option (List κ)), NoEmptyIn w →
      NoEmptyIn (ws.foldl (fun w waiter => removeWaiter w (agentId waiter) path) w) ∧
      ∀ b p, WaitsIn (ws.foldl (fun w waiter => removeWaiter w (agentId waiter) path) w) b p ↔
        WaitsIn w b p ∧ ¬(p = path ∧ b ∈ ws.map agentId) := by
  intro ws
  induction ws with
  | nil => intro w hn; simp [hn]
  | cons x xs ih =>
    intro w hn
    obtain ⟨h1, h2⟩ := ih _ (removeWaiter_noEmpty (agent := agentId x) (path := path) hn)
    refine ⟨by rw [List.foldl_cons]; exact h1, fun b p => ?_⟩
    rw [List.foldl_cons, h2, removeWaiter_waits hn]
    simp only [List.map_cons, List.mem_cons]
    constructor
    · rintro ⟨⟨h, h'⟩, h''⟩
      exact ⟨h, fun ⟨hp, hb⟩ => hb.elim (fun hb => h' ⟨hb, hp⟩) (fun hb => h'' ⟨hp, hb⟩)⟩
    · rintro ⟨h, h'⟩
      exact ⟨⟨h, fun ⟨hb, hp⟩ => h' ⟨hp, .inl hb⟩⟩, fun ⟨hp, hb⟩ => h' ⟨hp, .inr hb⟩⟩

theorem addAll_spec {path : κ} (agentId : W → A) :
    ∀ (ws : List W) (w : A → Option (List κ)), NoEmptyIn w →
      NoEmptyIn (ws.foldl (fun w waiter => addWaiter w (agentId waiter) path) w) ∧
      ∀ b p, WaitsIn (ws.foldl (fun w waiter => addWaiter w (agentId waiter) path) w) b p ↔
        WaitsIn w b p ∨ (p = path ∧ b ∈ ws.map agentId) := by
  intro ws
  induction ws with
  | nil => intro w hn; simp [hn]
  | cons x xs ih =>
    intro w hn
    obtain ⟨h1, h2⟩ := ih _ (addWaiter_noEmpty (agent := agentId x) (path := path) hn)
    refine ⟨by rw [List.foldl_cons]; exact h1, fun b p => ?_⟩
    rw [List.foldl_cons, h2, addWaiter_waits]
    simp only [List.map_cons, List.mem_cons]
    constructor
    · rintro ((h | ⟨hb, hp⟩) | ⟨hp, hb⟩)
      · exact .inl h
      · exact .inr ⟨hp, .inl hb⟩
      · exact .inr ⟨hp, .inr hb⟩
    · rintro (h | ⟨hp, hb | hb⟩)
      · exact .inl (.inl h)
      · exact .inl (.inr ⟨hb, hp⟩)
      · exact .inr ⟨hp, hb⟩


/-! ## `store` -/

variable {env : Env κ A I W E} {fits : Fits κ A I E}

/-- The agentIds an entry's list names; none for no entry. -/
def namesOf (env : Env κ A I W E) (entry : Option E) : List A := ((entry.map env.waiting).getD []).map env.agentId

/-- `path`'s entry names `agent`. -/
def Lists (env : Env κ A I W E) (s : State κ A I E) (agent : A) (path : κ) : Prop :=
  agent ∈ namesOf env (s.entries path)

/-- `agent`'s set holds exactly the paths whose lists name it. -/
def IndexedAt (env : Env κ A I W E) (s : State κ A I E) (agent : A) : Prop :=
  ∀ p, WaitsIn s.waited agent p ↔ Lists env s agent p

theorem store_entries (s : State κ A I E) (path : κ) (info : Option E) :
    (store env fits s path info).1.entries = set s.entries path (store env fits s path info).2 := by
  unfold store
  dsimp only
  split <;> rfl

theorem store_cases (s : State κ A I E) (path : κ) (info : Option E) :
    ((store env fits s path info).1.waited = s.waited ∧ (store env fits s path info).1.charged = s.charged ∧
        ((s.entries path).map env.waiting).getD [] = ((store env fits s path info).2.map env.waiting).getD [] ∧
        (s.entries path).map env.identity = (store env fits s path info).2.map env.identity) ∨
      ((store env fits s path info).1.waited =
          (((store env fits s path info).2.map env.waiting).getD []).foldl
            (fun w waiter => addWaiter w (env.agentId waiter) path)
            ((((s.entries path).map env.waiting).getD []).foldl
              (fun w waiter => removeWaiter w (env.agentId waiter) path) s.waited) ∧
        (store env fits s path info).1.charged = charge env s.charged path (s.entries path)
          (store env fits s path info).2) := by
  unfold store
  dsimp only
  split
  · rename_i h
    simp only [Bool.and_eq_true, beq_iff_eq] at h
    exact .inl ⟨rfl, rfl, env.same_eq _ _ h.1, h.2⟩
  · exact .inr ⟨rfl, rfl⟩

theorem store_noEmpty {s : State κ A I E} {path : κ} {info : Option E} (hn : NoEmptyIn s.waited) :
    NoEmptyIn (store env fits s path info).1.waited := by
  rcases store_cases (env := env) (fits := fits) s path info with ⟨hw, -⟩ | ⟨hw, -⟩
  · rw [hw]; exact hn
  · rw [hw]
    exact (addAll_spec env.agentId _ _ (removeAll_spec env.agentId _ _ hn).1).1

/-- A store leaves each agent's set exact that was. -/
theorem store_indexedAt {s : State κ A I E} {path : κ} {info : Option E} {a : A} (hn : NoEmptyIn s.waited)
    (hi : IndexedAt env s a) : IndexedAt env (store env fits s path info).1 a := by
  intro p
  unfold Lists
  rw [store_entries]
  rcases store_cases (env := env) (fits := fits) s path info with ⟨hw, -, hba, -⟩ | ⟨hw, -⟩
  · rw [hw]
    by_cases hp : p = path
    · subst hp
      rw [set_same, hi p]
      unfold Lists namesOf
      rw [hba]
    · rw [set_other hp]
      exact hi p
  · rw [hw, (addAll_spec env.agentId _ _ (removeAll_spec env.agentId _ _ hn).1).2,
      (removeAll_spec env.agentId _ _ hn).2]
    by_cases hp : p = path
    · subst hp
      rw [set_same, hi p]
      unfold Lists namesOf
      simp only [true_and]
      constructor
      · rintro (⟨h, h'⟩ | h)
        · exact absurd h h'
        · exact h
      · exact .inr
    · rw [set_other hp]
      simp only [hp, false_and, not_false_eq_true, and_true, or_false]
      exact hi p

/-- An agent whose set holds nothing, and whom the stored entry doesn't name, still has a set that holds nothing. -/
theorem store_not_waits {s : State κ A I E} {path : κ} {info : Option E} {a : A} (hn : NoEmptyIn s.waited)
    (hw0 : ∀ p, ¬WaitsIn s.waited a p) (ha : a ∉ namesOf env (store env fits s path info).2) :
    ∀ p, ¬WaitsIn (store env fits s path info).1.waited a p := by
  intro p
  rcases store_cases (env := env) (fits := fits) s path info with ⟨hw, -⟩ | ⟨hw, -⟩
  · rw [hw]; exact hw0 p
  · rw [hw, (addAll_spec env.agentId _ _ (removeAll_spec env.agentId _ _ hn).1).2,
      (removeAll_spec env.agentId _ _ hn).2]
    rintro (⟨h, -⟩ | ⟨-, h⟩)
    · exact hw0 p h
    · exact ha h

/-! ## The charges -/

theorem adjust_apply (c : I → Int) (k : I) (d : Int) (j : I) : adjust c k d j = c j + if j = k then d else 0 := by
  unfold adjust
  by_cases hj : j = k
  · subst hj
    by_cases h1 : d > 0
    · simp [h1]
    · by_cases h2 : d < 0
      · simp [h1, h2]
      · simp [h1, h2]; omega
  · by_cases h1 : d > 0
    · simp [h1, hj]
    · by_cases h2 : d < 0 <;> simp [h1, h2, hj]

/-- What `path`'s list charges `i`: its footprint, when it's an entry of `i`'s. -/
def contribOf (env : Env κ A I W E) (path : κ) (entry : Option E) (i : I) : Int :=
  match entry with
  | some e => if i = env.identity e then (env.cost path (env.waiting e).length : Int) else 0
  | none => 0

omit [DecidableEq κ] [DecidableEq A] in
theorem charge_apply (c : I → Int) (path : κ) (old stored : Option E) (i : I) :
    charge env c path old stored i = c i + contribOf env path stored i - contribOf env path old i := by
  cases old with
  | none =>
    cases stored with
    | none => simp [charge, contribOf]
    | some st => simp [charge, adjust_apply, listBytes, contribOf]
  | some o =>
    cases stored with
    | none =>
      simp only [charge, Option.map_none, reduceCtorEq, ↓reduceIte, adjust_apply, listBytes, contribOf]
      by_cases h : i = env.identity o <;> simp [h] <;> omega
    | some st =>
      by_cases hk : env.identity st = env.identity o
      · simp only [charge, Option.map_some, hk, ↓reduceIte, adjust_apply, listBytes, contribOf]
        by_cases h : i = env.identity o <;> simp [h] <;> omega
      · simp only [charge, Option.map_some, Option.some.injEq, hk, ↓reduceIte, adjust_apply, listBytes,
          contribOf]
        by_cases h : i = env.identity o
        · subst h
          have hk' : ¬env.identity o = env.identity st := fun e => hk e.symm
          simp [hk']
          omega
        · by_cases h' : i = env.identity st
          · subst h'
            simp [hk]
          · simp [h, h']

/-- A store changes what the lists charge an identity only by what `path`'s list charged it before and after. -/
theorem store_charged (s : State κ A I E) (path : κ) (info : Option E) (i : I) :
    (store env fits s path info).1.charged i =
      s.charged i + contribOf env path (store env fits s path info).2 i - contribOf env path (s.entries path) i := by
  rcases store_cases (env := env) (fits := fits) s path info with ⟨-, hc, hba, hid⟩ | ⟨-, hc⟩
  · rw [hc]
    cases ho : s.entries path with
    | none =>
      rw [ho] at hid
      cases hs : (store env fits s path info).2 with
      | none => simp [contribOf]
      | some st => rw [hs] at hid; simp at hid
    | some o =>
      rw [ho] at hid hba
      cases hs : (store env fits s path info).2 with
      | none => rw [hs] at hid; simp at hid
      | some st =>
        rw [hs] at hid hba
        simp only [Option.map_some, Option.some.injEq, Option.getD_some] at hid hba
        simp [contribOf, hid, hba]
  · rw [hc, charge_apply]

/-- What the lists of the paths `ps` charge `i`. -/
def held (env : Env κ A I W E) (s : State κ A I E) (ps : List κ) (i : I) : Int :=
  (ps.map fun p => contribOf env p (s.entries p) i).sum

theorem sum_change {f g : κ → Int} {x : κ} :
    ∀ {ps : List κ}, ps.Nodup → x ∈ ps → (∀ p, p ≠ x → g p = f p) →
      (ps.map g).sum = (ps.map f).sum + g x - f x := by
  intro ps
  induction ps with
  | nil => intro _ h; simp at h
  | cons q qs ih =>
    intro hnd hx hfg
    have hq : q ∉ qs := (List.nodup_cons.mp hnd).1
    simp only [List.map_cons, List.sum_cons]
    by_cases hqx : q = x
    · subst hqx
      have : (qs.map g).sum = (qs.map f).sum := by
        congr 1
        exact List.map_congr_left fun p hp => hfg p (fun h => hq (h ▸ hp))
      omega
    · have := ih (List.nodup_cons.mp hnd).2 ((List.mem_cons.mp hx).resolve_left (Ne.symm hqx)) hfg
      rw [hfg q hqx]
      omega

theorem held_store {s : State κ A I E} {path : κ} {info : Option E} {ps : List κ} (hnd : ps.Nodup)
    (hp : path ∈ ps) (i : I) :
    held env (store env fits s path info).1 ps i =
      held env s ps i + contribOf env path (store env fits s path info).2 i -
        contribOf env path (s.entries path) i := by
  unfold held
  rw [sum_change hnd hp]
  · rw [store_entries, set_same]
  · intro p hpp
    rw [store_entries, set_other hpp]

/-! ## The invariant -/

/-- The map as `PathEntries` keeps it: every set exact and none empty, every entry's path among `ps`, and each
identity charged what its lists' footprints add up to. -/
structure Inv (env : Env κ A I W E) (ps : List κ) (s : State κ A I E) : Prop where
  indexed : ∀ a, IndexedAt env s a
  noEmpty : NoEmptyIn s.waited
  nodup : ps.Nodup
  covers : ∀ p e, s.entries p = some e → p ∈ ps
  balanced : ∀ i, s.charged i = held env s ps i

omit [DecidableEq κ] [DecidableEq A] in
theorem Inv.empty {ps : List κ} (hnd : ps.Nodup) : Inv env ps (State.empty : State κ A I E) where
  indexed := by
    intro a p
    simp [WaitsIn, Lists, namesOf, State.empty]
  noEmpty := by intro a qs h; simp [State.empty] at h
  nodup := hnd
  covers := by intro p e h; simp [State.empty] at h
  balanced := by
    intro i
    simp only [held, State.empty, contribOf]
    clear hnd
    induction ps with
    | nil => rfl
    | cons q qs ih => simp only [List.map_cons, List.sum_cons]; omega

theorem charges_store {s : State κ A I E} {ps : List κ} {path : κ} {info : Option E} (hnd : ps.Nodup)
    (hcov : ∀ p e, s.entries p = some e → p ∈ ps) (hbal : ∀ i, s.charged i = held env s ps i)
    (hp : path ∈ ps) :
    (∀ p e, (store env fits s path info).1.entries p = some e → p ∈ ps) ∧
      ∀ i, (store env fits s path info).1.charged i = held env (store env fits s path info).1 ps i := by
  refine ⟨fun p e he => ?_, fun i => ?_⟩
  · rw [store_entries] at he
    by_cases hpp : p = path
    · exact hpp ▸ hp
    · rw [set_other hpp] at he
      exact hcov p e he
  · rw [store_charged, held_store hnd hp, hbal i]

theorem Inv.charges {s : State κ A I E} {ps : List κ} {path : κ} {info : Option E} (h : Inv env ps s)
    (hp : path ∈ ps) :
    (∀ p e, (store env fits s path info).1.entries p = some e → p ∈ ps) ∧
      ∀ i, (store env fits s path info).1.charged i = held env (store env fits s path info).1 ps i :=
  charges_store h.nodup h.covers h.balanced hp

/-- A store to one of the paths keeps the map as `PathEntries` keeps it. -/
theorem Inv.store {s : State κ A I E} {ps : List κ} {path : κ} {info : Option E} (h : Inv env ps s)
    (hp : path ∈ ps) : Inv env ps (store env fits s path info).1 where
  indexed a := store_indexedAt h.noEmpty (h.indexed a)
  noEmpty := store_noEmpty h.noEmpty
  nodup := h.nodup
  covers := (h.charges hp).1
  balanced := (h.charges hp).2

/-- Stores, one after another. -/
def run (env : Env κ A I W E) (fits : Fits κ A I E) (s : State κ A I E) (ops : List (κ × Option E)) :
    State κ A I E :=
  ops.foldl (fun s op => (store env fits s op.1 op.2).1) s

theorem run_inv {ps : List κ} :
    ∀ (ops : List (κ × Option E)) (s : State κ A I E), (∀ op ∈ ops, op.1 ∈ ps) → Inv env ps s →
      Inv env ps (run env fits s ops) := by
  intro ops
  induction ops with
  | nil => intro s _ h; exact h
  | cons op ops ih =>
    intro s hops h
    exact ih _ (fun o ho => hops o (by simp [ho])) (h.store (hops op (by simp)))

/-- From the empty map, any stores to the paths `ps` leave it as `PathEntries` keeps it. -/
theorem run_from_empty {ps : List κ} (hnd : ps.Nodup) (ops : List (κ × Option E))
    (hops : ∀ op ∈ ops, op.1 ∈ ps) :
    Inv env ps (run env fits State.empty ops) :=
  run_inv ops _ hops (Inv.empty hnd)

omit [DecidableEq κ] [DecidableEq A] in
theorem held_nonneg (s : State κ A I E) (ps : List κ) (i : I) : 0 ≤ held env s ps i := by
  unfold held
  induction ps with
  | nil => simp
  | cons q qs ih =>
    simp only [List.map_cons, List.sum_cons]
    have : 0 ≤ contribOf env q (s.entries q) i := by
      unfold contribOf
      split
      · split <;> omega
      · exact Int.le_refl 0
    omega

omit [DecidableEq κ] [DecidableEq A] in
/-- So the lists never charge an identity less than nothing: every release gives back what a charge added, and
`IdentityBytes.change`, which drops a count that falls to zero or below, never drops one the lists still hold. -/
theorem charged_nonneg {s : State κ A I E} {ps : List κ} (h : Inv env ps s) (i : I) : 0 ≤ s.charged i := by
  rw [h.balanced i]
  exact held_nonneg s ps i


/-! ## `forgetWaiter` -/

theorem store_snd (s : State κ A I E) (path : κ) (info : Option E) :
    (store env fits s path info).2 =
      info.map fun i => withinBudget env (fits { s with version := s.version + 1 } path (s.entries path) i) i := by
  unfold store
  dsimp only
  split <;> rfl

omit [DecidableEq κ] [DecidableEq A] [DecidableEq I] in
/-- `withinBudget` keeps only waiters the entry had. -/
theorem waiting_withinBudget (f : Nat → Bool) (x : E) :
    ∀ w ∈ env.waiting (withinBudget env f x), w ∈ env.waiting x := by
  intro w hw
  unfold withinBudget at hw
  dsimp only at hw
  split at hw
  · exact hw
  · rw [env.waiting_withWaiting] at hw
    exact List.mem_of_mem_drop hw

omit [DecidableEq κ] [DecidableEq I] in
theorem not_names_withoutWaiter (e : E) (agent : A) :
    agent ∉ (env.waiting (withoutWaiter env e agent)).map env.agentId := by
  unfold withoutWaiter
  split
  · rename_i h
    simp only [List.all_eq_true, bne_iff_ne, ne_eq] at h
    simp only [List.mem_map, not_exists, not_and]
    exact h
  · rw [env.waiting_withWaiting]
    simp [List.mem_filter]

theorem not_names_forgotten (s : State κ A I E) (path : κ) (e : E) (agent : A) :
    agent ∉ namesOf env (store env fits s path (some (withoutWaiter env e agent))).2 := by
  rw [store_snd]
  simp only [namesOf, Option.map_some, Option.getD_some, List.mem_map, not_exists, not_and]
  intro w hw hwa
  exact not_names_withoutWaiter (env := env) e agent
    (List.mem_map.mpr ⟨w, waiting_withinBudget _ _ w hw, hwa⟩)

/-- One path of `forgetWaiter`'s loop. -/
def forgetStep (env : Env κ A I W E) (fits : Fits κ A I E) (agent : A) (s : State κ A I E) (path : κ) :
    State κ A I E :=
  match s.entries path with
  | some e => (store env fits s path (some (withoutWaiter env e agent))).1
  | none => s

theorem forgetWaiter_eq (s : State κ A I E) (agent : A) :
    forgetWaiter env fits s agent =
      match s.waited agent with
      | none => s
      | some paths => paths.foldl (forgetStep env fits agent) { s with waited := set s.waited agent none } := rfl

/-- `forgetWaiter`'s loop, the paths `rest` still to visit of the `paths` that `agent`'s set held in `orig`: every
other agent's set exact, `agent`'s gone, and every list that names `agent` a path still to visit. -/
structure Pending (env : Env κ A I W E) (ps : List κ) (orig : State κ A I E) (agent : A) (paths : List κ)
    (s : State κ A I E) (rest : List κ) : Prop where
  others : ∀ b, b ≠ agent → IndexedAt env s b
  gone : ∀ p, ¬WaitsIn s.waited agent p
  noEmpty : NoEmptyIn s.waited
  nodup : ps.Nodup
  covers : ∀ p e, s.entries p = some e → p ∈ ps
  balanced : ∀ i, s.charged i = held env s ps i
  pending : ∀ p, Lists env s agent p → p ∈ rest
  changed : ∀ p, s.entries p ≠ orig.entries p → p ∈ paths
  sub : ∀ p ∈ rest, p ∈ paths

theorem Pending.step {ps : List κ} {orig s : State κ A I E} {agent : A} {paths : List κ} {path : κ} {rest : List κ}
    (h : Pending env ps orig agent paths s (path :: rest)) :
    Pending env ps orig agent paths (forgetStep env fits agent s path) rest := by
  unfold forgetStep
  cases he : s.entries path with
  | none =>
    refine { h with pending := fun q hq => ?_, sub := fun q hq => h.sub q (by simp [hq]) }
    rcases List.mem_cons.mp (h.pending q hq) with rfl | hq'
    · simp [Lists, namesOf, he] at hq
    · exact hq'
  | some e =>
    have hp : path ∈ ps := h.covers path e he
    obtain ⟨hcov, hbal⟩ := charges_store (fits := fits) (info := some (withoutWaiter env e agent)) h.nodup h.covers
      h.balanced hp
    refine
      { others := fun b hb => store_indexedAt h.noEmpty (h.others b hb)
        gone := store_not_waits h.noEmpty h.gone (not_names_forgotten s path e agent)
        noEmpty := store_noEmpty h.noEmpty
        nodup := h.nodup
        covers := hcov
        balanced := hbal
        pending := fun q hq => ?_
        changed := fun q hq => ?_
        sub := fun q hq => h.sub q (by simp [hq]) }
    · unfold Lists at hq
      rw [store_entries] at hq
      by_cases hqp : q = path
      · subst hqp
        rw [set_same] at hq
        exact absurd hq (not_names_forgotten s q e agent)
      · rw [set_other hqp] at hq
        exact (List.mem_cons.mp (h.pending q hq)).resolve_left hqp
    · rw [store_entries] at hq
      by_cases hqp : q = path
      · subst hqp
        exact h.sub q (by simp)
      · rw [set_other hqp] at hq
        exact h.changed q hq

theorem Pending.fold {ps : List κ} {orig : State κ A I E} {agent : A} {paths : List κ} :
    ∀ (rest : List κ) (s : State κ A I E), Pending env ps orig agent paths s rest →
      Pending env ps orig agent paths (rest.foldl (forgetStep env fits agent) s) [] := by
  intro rest
  induction rest with
  | nil => intro s h; exact h
  | cons path rest ih => intro s h; exact ih _ h.step

omit [DecidableEq κ] in
theorem Pending.done {ps : List κ} {orig s : State κ A I E} {agent : A} {paths : List κ}
    (h : Pending env ps orig agent paths s []) : Inv env ps s where
  indexed b := by
    by_cases hb : b = agent
    · subst hb
      intro p
      exact ⟨fun hw => absurd hw (h.gone p), fun hl => absurd (h.pending p hl) (List.not_mem_nil)⟩
    · exact h.others b hb
  noEmpty := h.noEmpty
  nodup := h.nodup
  covers := h.covers
  balanced := h.balanced

/-- `forgetWaiter` takes `agent` off every list, changes only the entries of the paths its set held, and leaves the
map as `PathEntries` keeps it. -/
theorem forgetWaiter_inv {s : State κ A I E} {ps : List κ} (h : Inv env ps s) (agent : A) :
    Inv env ps (forgetWaiter env fits s agent) ∧
      (∀ p e, (forgetWaiter env fits s agent).entries p = some e → agent ∉ (env.waiting e).map env.agentId) ∧
      ∀ p, (forgetWaiter env fits s agent).entries p ≠ s.entries p → WaitsIn s.waited agent p := by
  rw [forgetWaiter_eq]
  cases hw : s.waited agent with
  | none =>
    refine ⟨h, fun p e he ha => ?_, fun p hp => absurd rfl hp⟩
    have : Lists env s agent p := by simp [Lists, namesOf, he, ha]
    obtain ⟨qs, hqs, -⟩ := (h.indexed agent p).mpr this
    rw [hw] at hqs
    cases hqs
  | some paths =>
    dsimp only
    have h0 : Pending env ps s agent paths { s with waited := set s.waited agent none } paths :=
      { others := fun b hb p => by
          simp only [WaitsIn, set_other hb]
          exact h.indexed b p
        gone := fun p ⟨qs, hqs, _⟩ => by simp at hqs
        noEmpty := fun b qs hqs => by
          by_cases hb : b = agent
          · subst hb; simp at hqs
          · simp only [set_other hb] at hqs; exact h.noEmpty b qs hqs
        nodup := h.nodup
        covers := h.covers
        balanced := h.balanced
        pending := fun p hp => by
          obtain ⟨qs, hqs, hpq⟩ := (h.indexed agent p).mpr hp
          rw [hw] at hqs
          cases hqs
          exact hpq
        changed := fun p hp => absurd rfl hp
        sub := fun p hp => hp }
    have hf := Pending.fold (fits := fits) paths _ h0
    refine ⟨hf.done, fun p e he ha => ?_, fun p hp => ⟨paths, hw, hf.changed p hp⟩⟩
    have : Lists env
        (paths.foldl (forgetStep env fits agent) { s with waited := set s.waited agent none }) agent p := by
      simp [Lists, namesOf, he, ha]
    exact absurd (hf.pending p this) List.not_mem_nil


/-! ## `withinBudget` -/

/-- The first of `n - 1` down to 1 that `f` holds of is the largest below `n` that it does. -/
theorem find_downTo (f : Nat → Bool) (n : Nat) :
    let c := ((List.range' 1 (n - 1)).reverse.find? f).getD 0
    c < n ∨ n = 0 ∧ c = 0 → (0 < c → f c = true) ∧ ∀ k, c < k → k < n → f k = false := by
  intro c _
  cases hf : (List.range' 1 (n - 1)).reverse.find? f with
  | none =>
    have hc : c = 0 := by simp [c, hf]
    rw [List.find?_eq_none] at hf
    refine ⟨fun h => absurd hc (Nat.ne_of_gt h), fun k hk hkn => ?_⟩
    have := hf k (List.mem_reverse.mpr (List.mem_range'_1.mpr ⟨by omega, by omega⟩))
    simpa using this
  | some b =>
    have hc : c = b := by simp [c, hf]
    obtain ⟨hb, as, bs, hl, has⟩ := List.find?_eq_some_iff_append.mp hf
    have hmem : b ∈ (List.range' 1 (n - 1)).reverse := by rw [hl]; simp
    have hbr := List.mem_range'_1.mp (List.mem_reverse.mp hmem)
    refine ⟨fun _ => hc ▸ hb, fun k hk hkn => ?_⟩
    rw [hc] at hk
    have hpw : List.Pairwise (fun x y => x > y) (as ++ b :: bs) := by
      rw [← hl, List.pairwise_reverse]
      exact List.pairwise_lt_range' 1
    have hkmem : k ∈ as ++ b :: bs := by
      rw [← hl]
      exact List.mem_reverse.mpr (List.mem_range'_1.mpr ⟨by omega, by omega⟩)
    rcases List.mem_append.mp hkmem with hka | hkb
    · simpa using has k hka
    · rcases List.mem_cons.mp hkb with rfl | hkbs
      · omega
      · have := (List.pairwise_cons.mp (List.pairwise_append.mp hpw).2.1).1 k hkbs
        omega

omit [DecidableEq κ] [DecidableEq A] [DecidableEq I] in
/-- `withinBudget` keeps the newest `c` of the list's waiters: all of them when they fit, or else the most of them
below that `fits` allows, and none when it allows none. -/
theorem withinBudget_spec (f : Nat → Bool) (info : E) :
    ∃ c ≤ (env.waiting info).length,
      env.waiting (withinBudget env f info) = (env.waiting info).drop ((env.waiting info).length - c) ∧
        env.identity (withinBudget env f info) = env.identity info ∧
        (0 < c → f c = true) ∧ ∀ k, c < k → k ≤ (env.waiting info).length → f k = false := by
  unfold withinBudget
  dsimp only
  split
  · rename_i h
    exact ⟨_, Nat.le_refl _, by simp, rfl, fun _ => h, fun k hk hkn => absurd hkn (Nat.not_le.mpr hk)⟩
  · rename_i h
    have hlt : ((List.range' 1 ((env.waiting info).length - 1)).reverse.find? f).getD 0 <
        (env.waiting info).length ∨
        (env.waiting info).length = 0 ∧
          ((List.range' 1 ((env.waiting info).length - 1)).reverse.find? f).getD 0 = 0 := by
      cases hf : (List.range' 1 ((env.waiting info).length - 1)).reverse.find? f with
      | none => by_cases hn : (env.waiting info).length = 0 <;> simp [hn] <;> omega
      | some b =>
        obtain ⟨-, as, bs, hl, -⟩ := List.find?_eq_some_iff_append.mp hf
        have hmem : b ∈ (List.range' 1 ((env.waiting info).length - 1)).reverse := by rw [hl]; simp
        have := List.mem_range'_1.mp (List.mem_reverse.mp hmem)
        left
        simp only [Option.getD_some]
        omega
    obtain ⟨hpos, hmax⟩ := find_downTo f (env.waiting info).length hlt
    refine ⟨_, by omega, by rw [env.waiting_withWaiting], env.identity_withWaiting _ _, hpos, fun k hk hkn => ?_⟩
    by_cases hkn' : k = (env.waiting info).length
    · subst hkn'; simpa using h
    · exact hmax k hk (by omega)

end PathEntries

import PathEntries.Model

/-!
# The path map's index and charges stay exact

* `Inv.store`: from a map whose index is exact, each agent's set holding the paths whose lists name it and no set
  empty, and whose identities are charged what their lists' footprints add up to, a `store` leaves a map of which all
  of that holds.
* `run_from_empty`: so does any run of stores from the empty map, and so `charged_nonneg`: a release never takes an
  identity below what its other charges hold.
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

theorem set_apply {α β : Type} [DecidableEq α] (f : α → β) (a : α) (b : β) (x : α) :
    set f a b x = if x = a then b else f x := rfl

/-! ## The sets of `waited` -/

/-- `agent`'s set holds `path`. -/
def WaitsIn (waited : A → Option (List κ)) (agent : A) (path : κ) : Prop :=
  ∃ ps, waited agent = some ps ∧ path ∈ ps

/-- No set is empty, and none repeats a path. -/
def NoEmptyIn (waited : A → Option (List κ)) : Prop := ∀ a ps, waited a = some ps → ps ≠ [] ∧ ps.Nodup

theorem removeWaiter_waits {w : A → Option (List κ)} {agent : A} {path : κ} (hn : NoEmptyIn w) (b : A) (p : κ) :
    WaitsIn (removeWaiter w agent path) b p ↔ WaitsIn w b p ∧ ¬(b = agent ∧ p = path) := by
  unfold removeWaiter
  cases hw : w agent <;> grind [WaitsIn, NoEmptyIn, set_apply, List.Nodup.mem_erase_iff, List.isEmpty_iff]

theorem removeWaiter_noEmpty {w : A → Option (List κ)} {agent : A} {path : κ} (hn : NoEmptyIn w) :
    NoEmptyIn (removeWaiter w agent path) := by
  unfold removeWaiter
  cases hw : w agent <;> grind [NoEmptyIn, set_apply, List.Nodup.erase, List.isEmpty_iff]

theorem addWaiter_waits {w : A → Option (List κ)} {agent : A} {path : κ} (b : A) (p : κ) :
    WaitsIn (addWaiter w agent path) b p ↔ WaitsIn w b p ∨ (b = agent ∧ p = path) := by
  unfold addWaiter
  cases hw : w agent <;> grind [WaitsIn, set_apply]

theorem nodup_insert {l : List κ} {a : κ} (h : l.Nodup) : (l.insert a).Nodup := by
  by_cases ha : a ∈ l <;> simp [ha, h, List.nodup_cons]

theorem addWaiter_noEmpty {w : A → Option (List κ)} {agent : A} {path : κ} (hn : NoEmptyIn w) :
    NoEmptyIn (addWaiter w agent path) := by
  unfold addWaiter
  cases hw : w agent <;> grind [NoEmptyIn, set_apply, nodup_insert, List.mem_insert_self]

theorem removeAll_spec {path : κ} (agentId : W → A) (ws : List W) (w : A → Option (List κ)) (hn : NoEmptyIn w) :
    NoEmptyIn (ws.foldl (fun w waiter => removeWaiter w (agentId waiter) path) w) ∧
      ∀ b p, WaitsIn (ws.foldl (fun w waiter => removeWaiter w (agentId waiter) path) w) b p ↔
        WaitsIn w b p ∧ ¬(p = path ∧ b ∈ ws.map agentId) := by
  induction ws generalizing w with
  | nil => simp [hn]
  | cons x xs ih => grind [removeWaiter_noEmpty, removeWaiter_waits]

theorem addAll_spec {path : κ} (agentId : W → A) (ws : List W) (w : A → Option (List κ)) (hn : NoEmptyIn w) :
    NoEmptyIn (ws.foldl (fun w waiter => addWaiter w (agentId waiter) path) w) ∧
      ∀ b p, WaitsIn (ws.foldl (fun w waiter => addWaiter w (agentId waiter) path) w) b p ↔
        WaitsIn w b p ∨ (p = path ∧ b ∈ ws.map agentId) := by
  induction ws generalizing w with
  | nil => simp [hn]
  | cons x xs ih => grind [addWaiter_noEmpty, addWaiter_waits]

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
  have := hi p
  unfold Lists namesOf at *
  rw [store_entries]
  rcases store_cases (env := env) (fits := fits) s path info with ⟨hw, -, hba, -⟩ | ⟨hw, -⟩
  · grind [set_apply]
  · rw [hw, (addAll_spec env.agentId _ _ (removeAll_spec env.agentId _ _ hn).1).2,
      (removeAll_spec env.agentId _ _ hn).2]
    grind [set_apply]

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
  unfold adjust set
  by_cases hj : j = k <;> split <;> (try split) <;> simp [hj] <;> omega

/-- What `path`'s list charges `i`: its footprint, when it's an entry of `i`'s. -/
def contribOf (env : Env κ A I W E) (path : κ) (entry : Option E) (i : I) : Int :=
  match entry with
  | some e => if i = env.identity e then (env.cost path (env.waiting e).length : Int) else 0
  | none => 0

omit [DecidableEq κ] [DecidableEq A] in
theorem charge_apply (c : I → Int) (path : κ) (old stored : Option E) (i : I) :
    charge env c path old stored i = c i + contribOf env path stored i - contribOf env path old i := by
  cases old with
  | none => cases stored <;> simp [charge, contribOf, adjust_apply, listBytes]
  | some o =>
    cases stored with
    | none =>
      simp only [charge, Option.map_none, reduceCtorEq, ↓reduceIte, adjust_apply, listBytes, contribOf]
      grind
    | some st =>
      by_cases hk : env.identity st = env.identity o <;>
        simp only [charge, Option.map_some, Option.some.injEq, hk, ↓reduceIte, adjust_apply, listBytes, contribOf] <;>
        grind

/-- A store changes what the lists charge an identity only by what `path`'s list charged it before and after. -/
theorem store_charged (s : State κ A I E) (path : κ) (info : Option E) (i : I) :
    (store env fits s path info).1.charged i =
      s.charged i + contribOf env path (store env fits s path info).2 i - contribOf env path (s.entries path) i := by
  rcases store_cases (env := env) (fits := fits) s path info with ⟨-, hc, hba, hid⟩ | ⟨-, hc⟩
  · cases ho : s.entries path <;> cases hs : (store env fits s path info).2 <;> simp_all [contribOf]
  · rw [hc, charge_apply]

/-- What the lists of the paths `ps` charge `i`. -/
def held (env : Env κ A I W E) (s : State κ A I E) (ps : List κ) (i : I) : Int :=
  (ps.map fun p => contribOf env p (s.entries p) i).sum

theorem sum_nonneg {α : Type} {f : α → Int} {l : List α} (h : ∀ x ∈ l, 0 ≤ f x) : 0 ≤ (l.map f).sum := by
  induction l <;> grind

theorem sum_change {f g : κ → Int} {x : κ} {ps : List κ} (hnd : ps.Nodup) (hx : x ∈ ps)
    (hfg : ∀ p, p ≠ x → g p = f p) : (ps.map g).sum = (ps.map f).sum + g x - f x := by
  induction ps with
  | nil => simp at hx
  | cons q qs ih =>
    have : x ∉ qs → qs.map g = qs.map f := fun hx => List.map_congr_left fun p hp => hfg p fun h => hx (h ▸ hp)
    simp only [List.map_cons, List.sum_cons, List.nodup_cons, List.mem_cons] at *
    by_cases hqx : q = x <;> grind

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

/-- The charges exact: every entry's path among `ps`, and each identity charged what its lists' footprints add up
to. -/
structure Charged (env : Env κ A I W E) (ps : List κ) (s : State κ A I E) : Prop where
  nodup : ps.Nodup
  covers : ∀ p e, s.entries p = some e → p ∈ ps
  balanced : ∀ i, s.charged i = held env s ps i

theorem Charged.store {s : State κ A I E} {ps : List κ} {path : κ} {info : Option E} (h : Charged env ps s)
    (hp : path ∈ ps) : Charged env ps (store env fits s path info).1 where
  nodup := h.nodup
  covers p e he := by
    rw [store_entries] at he
    by_cases hpp : p = path
    · exact hpp ▸ hp
    · rw [set_other hpp] at he
      exact h.covers p e he
  balanced i := by rw [store_charged, held_store h.nodup hp, h.balanced i]

/-- The map as `PathEntries` keeps it: every set exact and none empty, and the charges exact. -/
structure Inv (env : Env κ A I W E) (ps : List κ) (s : State κ A I E) : Prop where
  indexed : ∀ a, IndexedAt env s a
  noEmpty : NoEmptyIn s.waited
  charged : Charged env ps s

omit [DecidableEq κ] [DecidableEq A] in
theorem Inv.empty {ps : List κ} (hnd : ps.Nodup) : Inv env ps (State.empty : State κ A I E) where
  indexed := by
    intro a p
    simp [WaitsIn, Lists, namesOf, State.empty]
  noEmpty := by intro a qs h; simp [State.empty] at h
  charged :=
    { nodup := hnd
      covers := by intro p e h; simp [State.empty] at h
      balanced := by intro i; simp [held, State.empty, contribOf, List.map_const', List.sum_replicate_int] }

/-- A store to one of the paths keeps the map as `PathEntries` keeps it. -/
theorem Inv.store {s : State κ A I E} {ps : List κ} {path : κ} {info : Option E} (h : Inv env ps s)
    (hp : path ∈ ps) : Inv env ps (store env fits s path info).1 where
  indexed a := store_indexedAt h.noEmpty (h.indexed a)
  noEmpty := store_noEmpty h.noEmpty
  charged := h.charged.store hp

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
  exact sum_nonneg fun q _ => by unfold contribOf; grind

omit [DecidableEq κ] [DecidableEq A] in
/-- So the lists never charge an identity less than nothing: every release gives back what a charge added, and
`IdentityBytes.change`, which drops a count that falls to zero or below, never drops one the lists still hold. -/
theorem charged_nonneg {s : State κ A I E} {ps : List κ} (h : Inv env ps s) (i : I) : 0 ≤ s.charged i := by
  rw [h.charged.balanced i]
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
  charged : Charged env ps s
  pending : ∀ p, Lists env s agent p → p ∈ rest
  changed : ∀ p, s.entries p ≠ orig.entries p → p ∈ paths
  sub : ∀ p ∈ rest, p ∈ paths

theorem Pending.step {ps : List κ} {orig s : State κ A I E} {agent : A} {paths : List κ} {path : κ} {rest : List κ}
    (h : Pending env ps orig agent paths s (path :: rest)) :
    Pending env ps orig agent paths (forgetStep env fits agent s path) rest := by
  have hpend := h.pending
  have hch := h.changed
  have hsub := h.sub
  unfold forgetStep
  cases he : s.entries path with
  | none =>
    refine { h with pending := fun q hq => ?_, sub := by grind }
    grind [Lists, namesOf]
  | some e =>
    have hno := not_names_forgotten (env := env) (fits := fits) s path e agent
    exact
      { others := fun b hb => store_indexedAt h.noEmpty (h.others b hb)
        gone := store_not_waits h.noEmpty h.gone hno
        noEmpty := store_noEmpty h.noEmpty
        charged := h.charged.store (h.charged.covers path e he)
        pending := fun q hq => by rw [Lists, store_entries] at hq; grind [Lists, set_apply]
        changed := fun q hq => by rw [store_entries] at hq; grind [set_apply]
        sub := by grind }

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
      exact fun p => ⟨fun hw => absurd hw (h.gone p), fun hl => absurd (h.pending p hl) List.not_mem_nil⟩
    · exact h.others b hb
  noEmpty := h.noEmpty
  charged := h.charged

/-- `forgetWaiter` takes `agent` off every list, changes only the entries of the paths its set held, and leaves the
map as `PathEntries` keeps it. -/
theorem forgetWaiter_inv {s : State κ A I E} {ps : List κ} (h : Inv env ps s) (agent : A) :
    Inv env ps (forgetWaiter env fits s agent) ∧
      (∀ p e, (forgetWaiter env fits s agent).entries p = some e → agent ∉ (env.waiting e).map env.agentId) ∧
      ∀ p, (forgetWaiter env fits s agent).entries p ≠ s.entries p → WaitsIn s.waited agent p := by
  rw [forgetWaiter_eq]
  cases hw : s.waited agent with
  | none =>
    refine ⟨h, fun p e he ha => ?_, by simp⟩
    obtain ⟨qs, hqs, -⟩ := (h.indexed agent p).mpr (by simp [Lists, namesOf, he, ha])
    simp [hw] at hqs
  | some paths =>
    have h0 : Pending env ps s agent paths { s with waited := set s.waited agent none } paths :=
      { others := fun b hb p => by simpa [WaitsIn, Lists, hb] using h.indexed b p
        gone := by simp [WaitsIn]
        noEmpty := by have := h.noEmpty; grind [NoEmptyIn, set_apply]
        charged := { h.charged with }
        pending := fun p hp => by simpa [WaitsIn, hw] using (h.indexed agent p).mpr hp
        changed := by simp
        sub := by simp }
    have hf := Pending.fold (fits := fits) paths _ h0
    refine ⟨hf.done, fun p e he ha => ?_, fun p hp => ⟨paths, hw, hf.changed p hp⟩⟩
    exact List.not_mem_nil (hf.pending p (by simp [Lists, namesOf, he, ha]))

/-! ## `withinBudget` -/

/-- The first of `n - 1` down to 1 that `f` holds of is the largest below `n` that it does. -/
theorem find_downTo (f : Nat → Bool) (n : Nat) :
    let c := ((List.range' 1 (n - 1)).reverse.find? f).getD 0
    c ≤ n ∧ (0 < c → f c = true) ∧ ∀ k, c < k → k < n → f k = false := by
  induction n with
  | zero => simp
  | succ n ih =>
    cases n with
    | zero => simp; omega
    | succ n =>
      simp only [Nat.add_sub_cancel, List.range'_1_concat, List.reverse_append] at ih ⊢
      grind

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
    obtain ⟨hle, hpos, hmax⟩ := find_downTo f (env.waiting info).length
    refine ⟨_, hle, by rw [env.waiting_withWaiting], env.identity_withWaiting _ _, hpos, fun k hk hkn => ?_⟩
    by_cases hkn' : k = (env.waiting info).length
    · subst hkn'; simpa using h
    · exact hmax k hk (by omega)

end PathEntries

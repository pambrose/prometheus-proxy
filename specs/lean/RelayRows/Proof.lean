import RelayBatches.Proof
import RelayRows.Model

/-!
# The proxy shows the agent's paths

`relay_rows`: from the full state a stream opens with, through any rounds of changes, whatever the budgets decide, the
proxy refuses no update for its rows, and once each round's updates are in:

* a row it holds is one the agent has, as its row is now but for a retry's countdown (`Codec.norm`), decoded with some
  message's cut, and none is held of a path the agent no longer has (`Shows.held`);
* a path of the agent's it doesn't hold leaves the copy marked as shown in part (`Shows.missing`);
* and it isn't marked so when every row had room and the proxy takes every path, so it then shows them all.

Each snapshot's views have distinct keys, as an agent's paths do once cut to `RelayCodec.MAX_FIELD_CHARS`, far past the
longest path the proxy registers by default. With two of one key, the first could be sent as changed over the second,
which the agent then takes as sent.

The proof follows `sentPaths`: it's what the rows sent add up to (`over`), which is what the copy stands for (`Holds`).
-/

namespace RelayRows

-- Each theorem uses some of the four types' equality tests, and few the same ones.
set_option linter.unusedSectionVars false

variable {K V R W C : Type} [DecidableEq K] [DecidableEq V] [DecidableEq R] [DecidableEq W]
variable {x : Codec K V R W C} {z : Sizes R}

/-! ## The agent's maps -/

section Entries

variable {β : Type}

theorem get_filter {es : List (K × β)} {k k' : K} (h : k' ≠ k) :
    get (es.filter fun e => decide (e.1 ≠ k)) k' = get es k' := by
  induction es with
  | nil => rfl
  | cons e es ih =>
    obtain ⟨a, b⟩ := e
    by_cases ha : a = k
    · subst ha
      rw [List.filter_cons_of_neg (by simp), ih, get, ite_eq_right (Ne.symm h)]
    · rw [List.filter_cons_of_pos (by simp [ha]), get, get, ih]

theorem get_put {es : List (K × β)} {k k' : K} {b : β} :
    get (put es k b) k' = if k' = k then some b else get es k' := by
  by_cases h : k' = k
  · subst h; simp [put, get]
  · simp only [put, get, ite_eq_right h, ite_eq_right (Ne.symm h)]; exact get_filter h

theorem get_mem {es : List (K × β)} {k : K} {b : β} (h : get es k = some b) : k ∈ es.map (·.1) := by
  induction es with
  | nil => cases h
  | cons e es ih =>
    obtain ⟨a, c⟩ := e
    by_cases ha : a = k
    · simp [ha]
    · simp only [get, ite_eq_right ha] at h; simp [ih h]

end Entries

/-- What rows sent over `m` add up to, as compared. -/
def over (x : Codec K V R W C) (m : K → Option R) (rows : List R) : K → Option R :=
  rows.foldl (fun m r k => if k = x.rowKey r then some (x.norm r) else m k) m

theorem over_cons {m : K → Option R} {r : R} {rows : List R} :
    over x m (r :: rows) = over x (fun k => if k = x.rowKey r then some (x.norm r) else m k) rows := rfl

theorem over_append {m : K → Option R} {a b : List R} : over x m (a ++ b) = over x (over x m a) b := by
  simp [over, List.foldl_append]

theorem get_rows {rows : List R} : ∀ es : List (K × R),
    get (rows.foldl (fun es r => put es (x.rowKey r) (x.norm r)) es) = over x (get es) rows := by
  induction rows with
  | nil => intro es; rfl
  | cons r rows ih => intro es; rw [List.foldl_cons, ih, over_cons]; congr 1; funext k; exact get_put

theorem over_other {rows : List R} {k : K} : ∀ m : K → Option R, (∀ r ∈ rows, x.rowKey r ≠ k) →
    over x m rows k = m k := by
  induction rows with
  | nil => intro m _; rfl
  | cons r rows ih =>
    intro m h
    rw [over_cons, ih _ fun r hr => h r (by simp [hr])]
    simp [Ne.symm (h r (by simp))]

theorem viewsByKey_mem {vs : List V} {k : K} {v : V} (h : get (viewsByKey x vs) k = some v) :
    v ∈ vs ∧ x.viewKey v = k := by
  suffices ∀ es : List (K × V), get (vs.foldl (fun es v => put es (x.viewKey v) v) es) k = some v →
      get es k = some v ∨ v ∈ vs ∧ x.viewKey v = k from (this [] h).resolve_left (by simp [get])
  clear h
  induction vs with
  | nil => intro es h; exact .inl h
  | cons w vs ih =>
    intro es h
    rcases ih _ h with h | h
    · rw [get_put] at h
      split at h
      · rename_i hk; cases h; exact .inr ⟨by simp, hk.symm⟩
      · exact .inl h
    · exact .inr ⟨by simp [h.1], h.2⟩

/-! ## What the agent takes as sent is its snapshot -/

/-- The views have distinct keys. -/
def Distinct (x : Codec K V R W C) (vs : List V) : Prop := (vs.map x.viewKey).Nodup

structure Sent (x : Codec K V R W C) (d : Differ K V R) (vs : List V) : Prop where
  row : ∀ v ∈ vs, get d.sentPaths (x.viewKey v) = some (x.norm (x.row v))
  gone : ∀ k, (∀ v ∈ vs, x.viewKey v ≠ k) → get d.sentPaths k = none
  view : ∀ k v, get d.sentViews k = some v → v ∈ vs ∧ x.viewKey v = k

theorem over_views (hx : x.Keyed) {vs : List V} {v : V} (hv : v ∈ vs) (hd : Distinct x vs) :
    ∀ m : K → Option R, over x m (vs.map x.row) (x.viewKey v) = some (x.norm (x.row v)) := by
  induction vs with
  | nil => cases hv
  | cons w vs ih =>
    intro m
    obtain ⟨hw, hd⟩ := List.nodup_cons.mp hd
    rw [List.map_cons, over_cons]
    rcases List.mem_cons.mp hv with rfl | hv
    · rw [over_other]
      · simp [hx.row_key]
      · intro r hr he
        obtain ⟨u, hu, rfl⟩ := List.mem_map.mp hr
        rw [hx.row_key] at he
        exact hw (he ▸ List.mem_map_of_mem hu)
    · exact ih hv hd _

theorem full_sent (hx : x.Keyed) {vs : List V} (hd : Distinct x vs) : Sent x (full x z vs).1 vs := by
  refine ⟨fun v hv => ?_, fun k hk => ?_, fun k v h => viewsByKey_mem h⟩
  · simp only [full, get_rows]; exact over_views hx hv hd _
  · simp only [full, get_rows]
    rw [over_other]
    · rfl
    · intro r hr
      obtain ⟨u, hu, rfl⟩ := List.mem_map.mp hr
      rw [hx.row_key]; exact hk u hu

/-- A view's turn: its row put in `now`, and sent unless it's the one last sent. -/
theorem changedRow_spec (hx : x.Keyed) {d : Differ K V R} {old : List V} (hs : Sent x d old) (now : List (K × R))
    (v : V) :
    (changedRow x d now v).1 = put now (x.viewKey v) (x.norm (x.row v)) ∧
      ((changedRow x d now v).2 = some (x.row v) ∨
        (changedRow x d now v).2 = none ∧ get d.sentPaths (x.viewKey v) = some (x.norm (x.row v))) := by
  simp only [changedRow]
  split
  · rename_i sent hsent hview
    have := hs.view _ _ (of_decide_eq_true hview)
    have hr := hs.row v this.1
    rw [hsent] at hr
    cases hr
    exact ⟨rfl, .inr ⟨rfl, hsent⟩⟩
  · rw [hx.row_key]
    refine ⟨rfl, ?_⟩
    by_cases h : get d.sentPaths (x.viewKey v) = some (x.norm (x.row v))
    · exact .inr ⟨by simp [h], h⟩
    · exact .inl (by simp [h])

theorem changedRows_mem (hx : x.Keyed) {d : Differ K V R} {old vs : List V} (hs : Sent x d old) :
    ∀ now, ∀ r ∈ (changedRows x d now vs).2, ∃ v ∈ vs, r = x.row v := by
  induction vs with
  | nil => intro now r hr; cases hr
  | cons w vs ih =>
    intro now r hr
    simp only [changedRows, List.mem_append, Option.mem_toList] at hr
    rcases hr with hr | hr
    · rcases (changedRow_spec hx hs now w).2 with h | h
      · rw [h] at hr; cases hr; exact ⟨w, by simp, rfl⟩
      · rw [h.1] at hr; cases hr
    · obtain ⟨v, hv, he⟩ := ih _ r hr; exact ⟨v, by simp [hv], he⟩

theorem changedRows_other (hx : x.Keyed) {d : Differ K V R} {old vs : List V} (hs : Sent x d old) {k : K}
    (hk : ∀ v ∈ vs, x.viewKey v ≠ k) : ∀ now, get (changedRows x d now vs).1 k = get now k := by
  induction vs with
  | nil => intro now; rfl
  | cons w vs ih =>
    intro now
    simp only [changedRows]
    rw [ih fun v hv => hk v (by simp [hv]), (changedRow_spec hx hs now w).1, get_put,
      ite_eq_right (Ne.symm (hk w (by simp)))]

theorem changedRows_view (hx : x.Keyed) {d : Differ K V R} {old vs : List V} (hs : Sent x d old) (hd : Distinct x vs)
    {v : V} (hv : v ∈ vs) : ∀ now, get (changedRows x d now vs).1 (x.viewKey v) = some (x.norm (x.row v)) ∧
      ∀ m : K → Option R, m (x.viewKey v) = get d.sentPaths (x.viewKey v) →
        over x m (changedRows x d now vs).2 (x.viewKey v) = some (x.norm (x.row v)) := by
  induction vs with
  | nil => cases hv
  | cons w vs ih =>
    intro now
    obtain ⟨hw, hd⟩ := List.nodup_cons.mp hd
    have hkeys : ∀ u ∈ vs, x.viewKey u ≠ x.viewKey w := fun u hu he => hw (he ▸ List.mem_map_of_mem hu)
    have hrow := changedRow_spec hx hs now w
    simp only [changedRows, over_append]
    rcases List.mem_cons.mp hv with rfl | hv
    · refine ⟨by rw [changedRows_other hx hs hkeys, hrow.1, get_put, ite_eq_left rfl], fun m hm => ?_⟩
      rw [over_other]
      · rcases hrow.2 with h | h
        · rw [h]; simp [over, hx.row_key]
        · rw [h.1]; simpa [over, hm] using h.2
      · intro r hr
        obtain ⟨u, hu, rfl⟩ := changedRows_mem hx hs _ r hr
        rw [hx.row_key]; exact hkeys u hu
    · refine ⟨(ih hd hv _).1, fun m hm => (ih hd hv _).2 _ ?_⟩
      rcases hrow.2 with h | h
      · rw [h, ← hm]; simp [over, hx.row_key, hkeys v hv]
      · rw [h.1]; exact hm

/-- What `changes` leaves out of the paths it removes, and the rows it sends over them, add up to its snapshot. -/
theorem changed_adds_up (hx : x.Keyed) {d : Differ K V R} {old vs : List V} (hs : Sent x d old)
    (hd : Distinct x vs) :
    over x (fun k => if k ∈ (d.sentPaths.map (·.1)).filter (fun k => (get (changedRows x d [] vs).1 k).isNone)
        then none else get d.sentPaths k) (changedRows x d [] vs).2 = get (changedRows x d [] vs).1 := by
  funext k
  by_cases hk : ∃ v ∈ vs, x.viewKey v = k
  · obtain ⟨v, hv, rfl⟩ := hk
    have h := changedRows_view hx hs hd hv []
    rw [h.1]
    exact h.2 _ (by simp [h.1])
  · have hk : ∀ v ∈ vs, x.viewKey v ≠ k := fun v hv he => hk ⟨v, hv, he⟩
    have hnow := changedRows_other hx hs hk []
    rw [over_other]
    · rw [hnow]
      cases hg : get d.sentPaths k with
      | none => simp [get]
      | some b =>
        have := get_mem hg
        rw [ite_eq_left (List.mem_filter.mpr ⟨this, by simp [hnow, get]⟩)]
        rfl
    · intro r hr
      obtain ⟨u, hu, rfl⟩ := changedRows_mem hx hs _ r hr
      rw [hx.row_key]; exact hk u hu

/-! ## The copy stands for what was sent

`P` is any condition under which the copy isn't cut: the steps ask only that under it each row has room and a path the
proxy takes. -/

structure Holds (x : Codec K V R W C) (P : Prop) (s : State K W) (m : K → Option R) : Prop where
  held : ∀ k w, s.held k = some w →
    x.keeps k = true ∧ ∃ r cut, m k = some (x.norm r) ∧ x.rowKey r = k ∧ w = x.decode cut r
  missing : ∀ k, s.held k = none → m k = none ∨ s.rowsCut = true
  whole : P → s.rowsCut = false

variable {P : Prop}

theorem Holds.empty : Holds x P .empty fun _ => none :=
  ⟨fun _ _ h => by simp [State.empty] at h, fun _ _ => .inl rfl, fun _ => rfl⟩

theorem Holds.putRow {s : State K W} {m : K → Option R} (h : Holds x P s m) (cut : C) (r : R) (fits : Bool)
    (hP : P → fits = true ∧ x.keeps (x.rowKey r) = true) :
    Holds x P (putRow x cut s r fits) fun k => if k = x.rowKey r then some (x.norm r) else m k := by
  simp only [RelayRows.putRow, pathOf]
  by_cases hk : x.keeps (x.rowKey r) = true
  · simp only [hk, ite_true, hold]
    split
    · rename_i hsame
      refine ⟨fun k w hw => ?_, fun k hn => ?_, h.whole⟩
      · by_cases he : k = x.rowKey r
        · subst he; rw [hsame] at hw; cases hw
          exact ⟨hk, r, cut, by simp, rfl, rfl⟩
        · simpa [he] using h.held k w hw
      · by_cases he : k = x.rowKey r
        · subst he; rw [hsame] at hn; cases hn
        · simpa [he] using h.missing k hn
    · split
      · refine ⟨fun k w hw => ?_, fun k hn => ?_, h.whole⟩
        · by_cases he : k = x.rowKey r
          · subst he; simp only [ite_true, Option.some.injEq] at hw
            exact ⟨hk, r, cut, by simp, rfl, hw.symm⟩
          · simp only [ite_eq_right he] at hw ⊢; exact h.held k w hw
        · by_cases he : k = x.rowKey r
          · simp [he] at hn
          · simp only [ite_eq_right he] at hn ⊢; exact h.missing k hn
      · rename_i hf
        refine ⟨fun k w hw => ?_, fun _ _ => .inr rfl, fun p => absurd (hP p).1 hf⟩
        by_cases he : k = x.rowKey r
        · simp [remove, he] at hw
        · simp only [remove, ite_eq_right he] at hw ⊢; exact h.held k w hw
  · simp only [hk]
    refine ⟨fun k w hw => ?_, fun _ _ => .inr rfl, fun p => absurd (hP p).2 hk⟩
    have := h.held k w hw
    by_cases he : k = x.rowKey r
    · exact absurd (he ▸ this.1) hk
    · simpa [he] using this

theorem Holds.putRows {cut : C} {rows : List R} : ∀ {s : State K W} {m : K → Option R} {fits : Nat → Bool},
    Holds x P s m → (P → (∀ i, fits i = true) ∧ ∀ r ∈ rows, x.keeps (x.rowKey r) = true) →
      Holds x P (putRows x cut s rows fits) (over x m rows) := by
  induction rows with
  | nil => intro s m fits h _; exact h
  | cons r rows ih =>
    intro s m fits h hP
    exact ih (h.putRow cut r (fits 0) fun p => ⟨(hP p).1 0, (hP p).2 r (by simp)⟩)
      fun p => ⟨fun i => (hP p).1 (i + 1), fun r hr => (hP p).2 r (by simp [hr])⟩

theorem Holds.removeAll {removed : List K} : ∀ {s : State K W} {m : K → Option R}, Holds x P s m →
    Holds x P (removed.foldl remove s) fun k => if k ∈ removed then none else m k := by
  induction removed with
  | nil => intro s m h; simpa using h
  | cons a removed ih =>
    intro s m h
    have ha : Holds x P (remove s a) fun k => if k = a then none else m k := by
      refine ⟨fun k w hw => ?_, fun k hn => ?_, h.whole⟩ <;> by_cases he : k = a
      · simp [remove, he] at hw
      · simp only [remove, ite_eq_right he] at hw ⊢; exact h.held k w hw
      · simp [he]
      · simp only [remove, ite_eq_right he] at hn ⊢; exact h.missing k hn
    have he : (fun k => if k ∈ a :: removed then none else m k) =
        fun k => if k ∈ removed then none else if k = a then none else m k := by
      funext k; by_cases he : k = a <;> simp [he]
    rw [he]
    exact ih ha

theorem Holds.letGoOf {dropped : List K} : ∀ {s : State K W} {m : K → Option R}, Holds x P s m →
    (P → dropped = []) → Holds x P (letGoOf s dropped) m := by
  induction dropped with
  | nil => intro s m h _; exact h
  | cons a dropped ih =>
    intro s m h hP
    have hP : ¬P := fun p => by cases hP p
    refine ih (s := if (s.held a).isSome then { remove s a with rowsCut := true } else s) ?_ fun p => absurd p hP
    split
    · refine ⟨fun k w hw => ?_, fun _ _ => .inr rfl, fun p => absurd p hP⟩
      by_cases he : k = a
      · simp [remove, he] at hw
      · simp only [remove, ite_eq_right he] at hw; exact h.held k w hw
    · exact h

/-! ## A stream's updates -/

theorem applyAll_append {us ws : List (Update K R)} : ∀ {c : Copy K W} {rooms : Nat → Room K C},
    applyAll x c rooms (us ++ ws) =
      (applyAll x c rooms us).bind fun c => applyAll x c (fun i => rooms (i + us.length)) ws := by
  induction us with
  | nil => intro c rooms; simp [applyAll]
  | cons u us ih =>
    intro c rooms
    simp only [List.cons_append, applyAll]
    cases apply x c (rooms 0) u with
    | none => rfl
    | some c => simp only [Option.bind_some, ih, List.length_cons, Nat.add_assoc]

/-- Room for every row, and none let go of. -/
def Roomy (rooms : Nat → Room K C) : Prop := ∀ i, (∀ j, (rooms i).fits j = true) ∧ (rooms i).dropped = []

/-- `paths` messages over a full state being built, or over the state shown. -/
theorem apply_batches {parts : List (List R)} : ∀ {s : State K W} {m : K → Option R} {rooms : Nat → Room K C},
    Holds x P s m → (P → Roomy rooms ∧ ∀ r ∈ parts.flatten, x.keeps (x.rowKey r) = true) →
      (∀ cur, ∃ s' cur', applyAll x ⟨some s, cur⟩ rooms (parts.map .paths) = some ⟨some s', cur'⟩ ∧
        Holds x P s' (over x m parts.flatten)) ∧
      ∃ s', applyAll x ⟨none, some s⟩ rooms (parts.map .paths) = some ⟨none, some s'⟩ ∧
        Holds x P s' (over x m parts.flatten) := by
  induction parts with
  | nil => intro s m rooms h _; exact ⟨fun cur => ⟨s, cur, rfl, h⟩, s, rfl, h⟩
  | cons b parts ih =>
    intro s m rooms h hP
    have hb := h.putRows (cut := (rooms 0).cut) (rows := b) (fits := (rooms 0).fits)
      fun p => ⟨((hP p).1 0).1, fun r hr => (hP p).2 r (by simp [hr])⟩
    have := ih (rooms := fun i => rooms (i + 1)) hb
      fun p => ⟨fun i => (hP p).1 (i + 1), fun r hr => (hP p).2 r (by
        rw [List.flatten_cons]; exact List.mem_append_right _ hr)⟩
    simp only [List.flatten_cons, over_append]
    exact ⟨fun cur => this.1 _, this.2⟩

/-- A full state, whatever the copy held. -/
theorem full_applied (hx : x.Keyed) {vs : List V} {rooms : Nat → Room K C} (c : Copy K W)
    (hP : P → Roomy rooms ∧ ∀ v ∈ vs, x.keeps (x.viewKey v) = true) :
    ∃ s, applyAll x c rooms (full x z vs).2 = some ⟨none, some s⟩ ∧
      Holds x P s (get (full x z vs).1.sentPaths) := by
  obtain ⟨s, cur, ha, hs⟩ := (apply_batches
    (parts := RelayBatches.batches z.envelope z.max z.size (vs.map x.row)) (rooms := fun i => rooms (i + 1))
    (Holds.empty (x := x) (P := P)) (fun p => ⟨fun i => (hP p).1 (i + 1), fun r hr => by
      rw [RelayBatches.batches_flatten] at hr
      obtain ⟨v, hv, rfl⟩ := List.mem_map.mp hr
      rw [hx.row_key]; exact (hP p).2 v hv⟩)).1 (if (rooms 0).letGo then none else c.current)
  rw [RelayBatches.batches_flatten] at hs
  refine ⟨s, ?_, ?_⟩
  · simp only [full, batches, List.cons_append, List.nil_append, applyAll, apply, Option.bind_some]
    rw [applyAll_append, ha]
    rfl
  · simp only [full, get_rows]; exact hs

/-- A round of changes. -/
theorem changes_applied (hx : x.Keyed) {d : Differ K V R} {old : List V} {s : State K W} {r : Round K V C}
    (hd : Distinct x r.snapshot) (hsent : Sent x d old) (hs : Holds x P s (get d.sentPaths))
    (hP : P → Roomy r.rooms ∧ ∀ v ∈ r.snapshot, x.keeps (x.viewKey v) = true) :
    ∃ s', applyAll x ⟨none, some s⟩ r.rooms (changes x z d r.snapshot r.fitting r.tooLarge).2 =
        some ⟨none, some s'⟩ ∧
      Holds x P s' (get (changes x z d r.snapshot r.fitting r.tooLarge).1.sentPaths) ∧
      Sent x (changes x z d r.snapshot r.fitting r.tooLarge).1 r.snapshot := by
  simp only [changes]
  split
  · obtain ⟨s', ha, hs'⟩ := full_applied (z := z) hx ⟨none, some s⟩ hP
    exact ⟨s', ha, hs', full_sent hx hd⟩
  · have hsum := changed_adds_up hx hsent hd
    have hkeeps : P → ∀ r' ∈ (changedRows x d [] r.snapshot).2, x.keeps (x.rowKey r') = true := by
      intro p r' hr'
      obtain ⟨v, hv, rfl⟩ := changedRows_mem hx hsent _ r' hr'
      rw [hx.row_key]; exact (hP p).2 v hv
    have h1 := ((hs.removeAll (removed := (d.sentPaths.map (·.1)).filter
        fun k => (get (changedRows x d [] r.snapshot).1 k).isNone)).letGoOf
      (dropped := (r.rooms 0).dropped) fun p => ((hP p).1 0).2).putRows (cut := (r.rooms 0).cut)
      (rows := (changedRows x d [] r.snapshot).2.take r.fitting) (fits := (r.rooms 0).fits)
      fun p => ⟨((hP p).1 0).1, fun r' hr' => hkeeps p r' (List.mem_of_mem_take hr')⟩
    obtain ⟨s', ha, hs'⟩ := (apply_batches
      (parts := RelayBatches.batches z.envelope z.max z.size ((changedRows x d [] r.snapshot).2.drop r.fitting))
      (rooms := fun i => r.rooms (i + 1)) h1 (fun p => ⟨fun i => (hP p).1 (i + 1), fun r' hr' => by
        rw [RelayBatches.batches_flatten] at hr'
        exact hkeeps p r' (List.mem_of_mem_drop hr')⟩)).2
    rw [RelayBatches.batches_flatten, ← over_append, List.take_append_drop, hsum] at hs'
    refine ⟨s', ?_, hs', fun v hv => (changedRows_view hx hsent hd hv []).1,
      fun k hk => changedRows_other hx hsent hk [], fun k v h => viewsByKey_mem h⟩
    simp only [batches, List.cons_append, List.nil_append, applyAll, apply, Option.bind_some]
    exact ha

/-! ## The round trip -/

/-- What a copy shows of the agent's paths `vs`. -/
structure Shows (x : Codec K V R W C) (s : State K W) (vs : List V) : Prop where
  held : ∀ k w, s.held k = some w → x.keeps k = true ∧
    ∃ v ∈ vs, x.viewKey v = k ∧ ∃ r cut, x.norm r = x.norm (x.row v) ∧ w = x.decode cut r
  missing : ∀ v ∈ vs, s.held (x.viewKey v) = none → s.rowsCut = true

theorem Holds.shows {s : State K W} {d : Differ K V R} {vs : List V} (h : Holds x P s (get d.sentPaths))
    (hs : Sent x d vs) : Shows x s vs := by
  refine ⟨fun k w hw => ?_, fun v hv hn => ?_⟩
  · obtain ⟨hk, r, cut, hm, -, he⟩ := h.held k w hw
    by_cases hv : ∃ v ∈ vs, x.viewKey v = k
    · obtain ⟨v, hv, rfl⟩ := hv
      rw [hs.row v hv] at hm
      exact ⟨hk, v, hv, rfl, r, cut, (Option.some.inj hm).symm, he⟩
    · rw [hs.gone k fun v hv' he => hv ⟨v, hv', he⟩] at hm; cases hm
  · exact (h.missing _ hn).resolve_left (by simp [hs.row v hv])

/-- The agent's paths after its rounds: the last one's snapshot. -/
def latest (first : List V) (rs : List (Round K V C)) : List V := rs.foldl (fun _ r => r.snapshot) first

/-- Every row had room, and the proxy takes every path. -/
def Whole (x : Codec K V R W C) (first : List V) (rooms : Nat → Room K C) (rs : List (Round K V C)) : Prop :=
  (Roomy rooms ∧ ∀ v ∈ first, x.keeps (x.viewKey v) = true) ∧
    ∀ r ∈ rs, Roomy r.rooms ∧ ∀ v ∈ r.snapshot, x.keeps (x.viewKey v) = true

theorem rounds_applied (hx : x.Keyed) {rs : List (Round K V C)} (hrs : ∀ r ∈ rs, Distinct x r.snapshot)
    (hP : P → ∀ r ∈ rs, Roomy r.rooms ∧ ∀ v ∈ r.snapshot, x.keeps (x.viewKey v) = true) :
    ∀ {d : Differ K V R} {s : State K W} {vs : List V}, Sent x d vs → Holds x P s (get d.sentPaths) →
      ∃ d' s', rounds x z (d, ⟨none, some s⟩) rs = some (d', ⟨none, some s'⟩) ∧ Shows x s' (latest vs rs) ∧
        (P → s'.rowsCut = false) := by
  induction rs with
  | nil => intro d s vs hd hs; exact ⟨d, s, rfl, hs.shows hd, hs.whole⟩
  | cons r rs ih =>
    intro d s vs hd hs
    obtain ⟨s', ha, hs', hd'⟩ := changes_applied (z := z) hx (hrs r (by simp)) hd hs fun p => hP p r (by simp)
    obtain ⟨d'', s'', hr, h⟩ := ih (fun r hr => hrs r (by simp [hr])) (fun p r hr => hP p r (by simp [hr])) hd' hs'
    exact ⟨d'', s'', by simp only [rounds, ha, Option.bind_some, hr], h⟩

/-- Through a stream, whatever its budgets decide, the proxy refuses nothing, and what it shows is the agent's. -/
theorem relay_rows (hx : x.Keyed) (z : Sizes R) (c : Copy K W) {first : List V} (rooms : Nat → Room K C)
    {rs : List (Round K V C)} (hfirst : Distinct x first) (hrs : ∀ r ∈ rs, Distinct x r.snapshot) :
    ∃ d s, stream x z c first rooms rs = some (d, ⟨none, some s⟩) ∧ Shows x s (latest first rs) ∧
      (Whole x first rooms rs → s.rowsCut = false) := by
  obtain ⟨s, ha, hs⟩ := full_applied (z := z) (P := Whole x first rooms rs) hx c (rooms := rooms) (vs := first)
    fun p => p.1
  obtain ⟨d', s', hr, h⟩ := rounds_applied (z := z) hx hrs (fun p => p.2) (full_sent hx hfirst) hs
  exact ⟨d', s', by simp only [stream, ha, Option.bind_some, hr], h⟩

end RelayRows

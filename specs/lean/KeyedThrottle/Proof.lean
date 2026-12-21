import KeyedThrottle.Model

/-!
# What the throttle lets through

Over every run from the throttle as it's built (`Reach`):

* `window_passes`: at most `maxPassesPerInterval` passes are counted in each window, and `window_within`: each by a
  call that began less than an interval after the window opened, at a mark no earlier.
* `span_passes`: at most `2 · maxPassesPerInterval - 1` passes are made in any span of one interval,
  `[t, t + interval)`, however the windows fall; `span_attained`: at `forWarnings`' settings, a run makes 39 in one.
* `key_spaced`: a key's two passes with no drop of it between are an interval or more apart.
* `capped_once` and `capped_full`: the cap refuses first at most one call a window, and only once the window holds all
  its passes; `passes_unless_full`: a call whose key's interval is over passes unless its window holds them all.

Each follows from `Inv`, which every run keeps (`reach_inv`). The span bound is the subtle one: the window before the
open one made its passes no later than the open one opened, and the windows before that an interval or more before, so
the passes less than an interval before a pass are among the open window's and all but the first of the one before
(`recent_bound`).
-/

namespace KeyedThrottle

variable {K : Type} {cfg : Config}

@[simp] theorem set_same {α β : Type} [DecidableEq α] {f : α → β} {a : α} {b : β} : set f a b a = b := by
  simp [set]

@[simp] theorem set_other {α β : Type} [DecidableEq α] {f : α → β} {a x : α} {b : β} (h : x ≠ a) :
    set f a b x = f x := by
  simp [set, h]

/-! ## `admit` in two steps: the window's reset, then the choice -/

/-- The start of `admit`: the window reset once its interval is over. -/
def roll (cfg : Config) (s : State K) (t1 : Nat) : State K :=
  if (s.windowStart.map fun start => decide (t1 - start ≥ cfg.interval)) = some true then
    { s with windowStart := none, windowPasses := 0, windowCapped := false }
  else s

@[simp] theorem roll_lastPassed (s : State K) (t1 : Nat) : (roll cfg s t1).lastPassed = s.lastPassed := by
  unfold roll; split <;> rfl

/-- A window the reset leaves open began less than an interval before the call's first read. -/
theorem roll_start {s : State K} {t1 w : Nat} (h : (roll cfg s t1).windowStart = some w) :
    t1 < w + cfg.interval := by
  unfold roll at h
  split at h
  · simp at h
  · rename_i hn
    rw [h] at hn
    simp at hn
    omega

/-! ## Counting a run's passes -/

@[simp] theorem marks_nil : marks ([] : List (Record K)) = [] := rfl

@[simp] theorem marks_append (rs rs' : List (Record K)) : marks (rs ++ rs') = marks rs ++ marks rs' :=
  List.filterMap_append

theorem marks_single (r : Record K) :
    marks [r] = if r.result = some .passed then [r.event.mark] else [] := by
  simp only [marks, List.filterMap_cons, List.filterMap_nil, Record.passMark]
  split <;> simp_all

@[simp] theorem passesIn_append (w : Nat) (rs rs' : List (Record K)) :
    passesIn w (rs ++ rs') = passesIn w rs + passesIn w rs' :=
  List.countP_append

@[simp] theorem passesIn_single (w : Nat) (r : Record K) :
    passesIn w [r] = if r.result = some .passed ∧ r.window = some w then 1 else 0 := by
  simp [passesIn, List.countP_singleton]

@[simp] theorem cappedIn_append (w : Nat) (rs rs' : List (Record K)) :
    cappedIn w (rs ++ rs') = cappedIn w rs + cappedIn w rs' :=
  List.countP_append

@[simp] theorem cappedIn_single (w : Nat) (r : Record K) :
    cappedIn w [r] = if r.result = some .capped ∧ r.window = some w then 1 else 0 := by
  simp [cappedIn, List.countP_singleton]

/-- Whether a mark is less than `length` before `c`. -/
def recent (c length m : Nat) : Bool := decide (c < m + length)

/-- A split of a run with a record appended: at the new record, or within the run. -/
theorem split_snoc {α : Type} {rs pre post : List α} {r r0 : α} (h : rs ++ [r] = pre ++ r0 :: post) :
    (post = [] ∧ pre = rs ∧ r0 = r) ∨ ∃ post', post = post' ++ [r] ∧ rs = pre ++ r0 :: post' := by
  rcases List.eq_nil_or_concat post with rfl | ⟨post', b, rfl⟩
  · obtain ⟨h1, h2⟩ := List.append_inj' h rfl
    simp at h2
    exact Or.inl ⟨rfl, h1.symm, h2.symm⟩
  · rw [List.concat_eq_append, show pre ++ r0 :: (post' ++ [b]) = (pre ++ r0 :: post') ++ [b] by simp] at h
    obtain ⟨h1, h2⟩ := List.append_inj' h rfl
    simp at h2
    exact Or.inr ⟨post', by rw [h2, List.concat_eq_append], h1⟩

/-! ## What every run keeps -/

/-- What holds of a run's state `s`, records `rs`, and last time read `c`. -/
structure Inv (cfg : Config) (s : State K) (rs : List (Record K)) (c : Nat) : Prop where
  passes_le : s.windowPasses ≤ cfg.maxPasses
  start_none : s.windowStart = none ↔ s.windowPasses = 0
  capped_full : s.windowCapped = true → s.windowPasses = cfg.maxPasses
  start_le : ∀ w, s.windowStart = some w → w ≤ c
  marks_le : ∀ m ∈ marks rs, m ≤ c
  last_le : ∀ k m, s.lastPassed k = some m → m ≤ c
  /-- The open window's passes and first cap are the state's. -/
  current : ∀ w, s.windowStart = some w →
    passesIn w rs = s.windowPasses ∧ cappedIn w rs = if s.windowCapped then 1 else 0
  /-- Every window before the open one opened an interval or more before it, or before `c` when none is open. -/
  old : ∀ r ∈ rs, ∀ w, r.window = some w → s.windowStart ≠ some w → w + cfg.interval ≤ s.windowStart.getD c
  passes_cap : ∀ w, passesIn w rs ≤ cfg.maxPasses
  capped_once : ∀ w, cappedIn w rs ≤ 1
  /-- With no window open, all but at most `maxPasses - 1` passes are an interval or more before `c`. -/
  recent_closed : s.windowStart = none → (marks rs).countP (recent c cfg.interval) ≤ cfg.maxPasses - 1
  /-- With a window open at `w`, its passes are the last, and all but at most `maxPasses - 1` of those before it are
  an interval or more before `w`. -/
  recent_open : ∀ w, s.windowStart = some w → ∃ before cur, marks rs = before ++ w :: cur ∧
    cur.length + 1 = s.windowPasses ∧ (∀ x ∈ before, x ≤ w) ∧
    before.countP (recent w cfg.interval) ≤ cfg.maxPasses - 1
  spans : ∀ t, (marks rs).countP (within t cfg.interval) ≤ 2 * cfg.maxPasses - 1
  /-- A key's pass with no drop of it since is remembered, at a mark no earlier. -/
  keyed : ∀ k pre r post, rs = pre ++ r :: post → r.passes k → (∀ r' ∈ post, r'.event ≠ .drop k) →
    ∃ m, s.lastPassed k = some m ∧ r.event.mark ≤ m
  /-- A key remembered is remembered from a pass of it with no drop of it since. -/
  last_pass : ∀ k m, s.lastPassed k = some m → ∃ pre r post, rs = pre ++ r :: post ∧ r.passes k ∧
    r.event.mark = m ∧ ∀ r' ∈ post, r'.event ≠ .drop k

theorem Inv.init : Inv cfg (State.init : State K) [] 0 where
  passes_le := Nat.zero_le _
  start_none := by simp [State.init]
  capped_full := by simp [State.init]
  start_le := by simp [State.init]
  marks_le := by simp
  last_le := by simp [State.init]
  current := by simp [State.init]
  old := by simp
  passes_cap := by simp [passesIn]
  capped_once := by simp [cappedIn]
  recent_closed := by simp
  recent_open := by simp [State.init]
  spans := by simp
  keyed := by
    intro k pre r post h
    simp at h
  last_pass := by simp [State.init]

theorem Inv.mono {s : State K} {rs : List (Record K)} {c c' : Nat} (h : Inv cfg s rs c) (hc : c ≤ c') :
    Inv cfg s rs c' :=
  { h with
    start_le := fun w hw => Nat.le_trans (h.start_le w hw) hc
    marks_le := fun m hm => Nat.le_trans (h.marks_le m hm) hc
    last_le := fun k m hm => Nat.le_trans (h.last_le k m hm) hc
    old := by
      intro r hr w hw hne
      have := h.old r hr w hw hne
      cases hs : s.windowStart with
      | none => simp only [hs, Option.getD_none] at this ⊢; omega
      | some v => simpa [hs] using this
    recent_closed := fun hn =>
      Nat.le_trans (List.countP_mono_left fun x _ hx => by simp [recent] at hx ⊢; omega) (h.recent_closed hn) }

theorem Inv.rolled {s : State K} {rs : List (Record K)} {c t1 : Nat} (h : Inv cfg s rs c) (ht : c ≤ t1) :
    Inv cfg (roll cfg s t1) rs t1 := by
  unfold KeyedThrottle.roll
  split
  · rename_i hreset
    obtain ⟨ws, hws, hge⟩ : ∃ ws, s.windowStart = some ws ∧ ws + cfg.interval ≤ t1 := by
      cases hs : s.windowStart with
      | none => simp [hs] at hreset
      | some ws => simp [hs] at hreset; exact ⟨ws, rfl, by have := cfg.interval_pos; omega⟩
    obtain ⟨before, cur, hmarks, hlen, hbefore, -⟩ := h.recent_open ws hws
    exact {
      passes_le := Nat.zero_le _
      start_none := by simp
      capped_full := by simp
      start_le := by simp
      marks_le := fun m hm => Nat.le_trans (h.marks_le m hm) ht
      last_le := fun k m hm => Nat.le_trans (h.last_le k m hm) ht
      current := by simp
      old := by
        intro r hr w hw _
        simp only [Option.getD_none]
        by_cases hwe : w = ws
        · omega
        · have := h.old r hr w hw (by rw [hws]; simpa using fun h => hwe h.symm)
          rw [hws] at this
          simp at this
          omega
      passes_cap := h.passes_cap
      capped_once := h.capped_once
      recent_closed := by
        intro _
        have h1 : before.countP (recent t1 cfg.interval) = 0 :=
          List.countP_eq_zero.mpr fun x hx => by have := hbefore x hx; simp [recent]; omega
        have h2 := List.countP_le_length (p := recent t1 cfg.interval) (l := cur)
        have h3 : recent t1 cfg.interval ws = false := by simp [recent]; omega
        rw [hmarks, List.countP_append, List.countP_cons, h1, h3]
        have := h.passes_le
        simp
        omega
      recent_open := by simp
      spans := h.spans
      keyed := h.keyed
      last_pass := h.last_pass }
  · exact h.mono ht

/-! ## A step keeps it -/

/-- A call refused leaves the state as it was. -/
theorem Inv.refused {s : State K} {rs : List (Record K)} {c : Nat} (h : Inv cfg s rs c) {r : Record K}
    (hres : r.result = some .refused) (hwin : r.window = s.windowStart) (hcall : ∀ k, r.event ≠ .drop k) :
    Inv cfg s (rs ++ [r]) c := by
  have hm : marks (rs ++ [r]) = marks rs := by simp [marks_single, hres]
  have hp : ∀ w, passesIn w (rs ++ [r]) = passesIn w rs := by simp [hres]
  have hcp : ∀ w, cappedIn w (rs ++ [r]) = cappedIn w rs := by simp [hres]
  exact {
    passes_le := h.passes_le
    start_none := h.start_none
    capped_full := h.capped_full
    start_le := h.start_le
    marks_le := by rw [hm]; exact h.marks_le
    last_le := h.last_le
    current := by intro w hw; rw [hp, hcp]; exact h.current w hw
    old := by
      intro r' hr' w hw hne
      rcases List.mem_append.mp hr' with hr' | hr'
      · exact h.old r' hr' w hw hne
      · simp only [List.mem_singleton] at hr'
        subst hr'
        exact absurd (hwin ▸ hw) hne
    passes_cap := by intro w; rw [hp]; exact h.passes_cap w
    capped_once := by intro w; rw [hcp]; exact h.capped_once w
    recent_closed := by rw [hm]; exact h.recent_closed
    recent_open := by rw [hm]; exact h.recent_open
    spans := by rw [hm]; exact h.spans
    keyed := by
      intro k pre r0 post hsplit hpass hpost
      rcases split_snoc hsplit with ⟨rfl, rfl, rfl⟩ | ⟨post', rfl, hrs⟩
      · exact absurd hpass.1 (by simp [hres])
      · exact h.keyed k pre r0 post' hrs hpass fun r' hr' => hpost r' (by simp [hr'])
    last_pass := by
      intro k m hm'
      obtain ⟨pre, r0, post, hrs, hpass, hmark, hpost⟩ := h.last_pass k m hm'
      refine ⟨pre, r0, post ++ [r], by simp [hrs], hpass, hmark, ?_⟩
      intro r' hr'
      rcases List.mem_append.mp hr' with hr' | hr'
      · exact hpost r' hr'
      · simp only [List.mem_singleton] at hr'
        subst hr'
        exact hcall k }

/-- The cap's first refusal in a window marks the window capped. -/
theorem Inv.capped {s : State K} {rs : List (Record K)} {c : Nat} (h : Inv cfg s rs c) {r : Record K}
    (hfull : ¬s.windowPasses < cfg.maxPasses) (hnot : s.windowCapped = false) (hres : r.result = some .capped)
    (hwin : r.window = s.windowStart) (hcall : ∀ k, r.event ≠ .drop k) :
    Inv cfg { s with windowCapped := true } (rs ++ [r]) c := by
  have hN : s.windowPasses = cfg.maxPasses := by have := h.passes_le; omega
  obtain ⟨ws, hws⟩ : ∃ ws, s.windowStart = some ws := by
    cases hs : s.windowStart with
    | none => have := h.start_none.mp hs; have := cfg.maxPasses_pos; omega
    | some ws => exact ⟨ws, rfl⟩
  have hm : marks (rs ++ [r]) = marks rs := by simp [marks_single, hres]
  have hp : ∀ w, passesIn w (rs ++ [r]) = passesIn w rs := by simp [hres]
  have hcp : ∀ w, cappedIn w (rs ++ [r]) = cappedIn w rs + if w = ws then 1 else 0 := by
    intro w
    simp only [cappedIn_append, cappedIn_single, hres, hwin, hws, true_and, Option.some.injEq]
    by_cases hw : ws = w <;> simp [hw, eq_comm]
  have hcur := h.current ws hws
  rw [hnot] at hcur
  exact {
    passes_le := h.passes_le
    start_none := h.start_none
    capped_full := fun _ => hN
    start_le := h.start_le
    marks_le := by rw [hm]; exact h.marks_le
    last_le := h.last_le
    current := by
      intro w hw
      simp only at hw
      rw [hws] at hw
      cases hw
      rw [hp, hcp]
      simp [hcur.1, hcur.2]
    old := by
      intro r' hr' w hw hne
      rcases List.mem_append.mp hr' with hr' | hr'
      · exact h.old r' hr' w hw hne
      · simp only [List.mem_singleton] at hr'
        subst hr'
        exact absurd (hwin ▸ hw) hne
    passes_cap := by intro w; rw [hp]; exact h.passes_cap w
    capped_once := by
      intro w
      rw [hcp]
      by_cases hw : w = ws
      · subst hw; simp [hcur.2]
      · simp [hw, h.capped_once w]
    recent_closed := by intro hn; simp only at hn; rw [hws] at hn; cases hn
    recent_open := by rw [hm]; exact h.recent_open
    spans := by rw [hm]; exact h.spans
    keyed := by
      intro k pre r0 post hsplit hpass hpost
      rcases split_snoc hsplit with ⟨rfl, rfl, rfl⟩ | ⟨post', rfl, hrs⟩
      · exact absurd hpass.1 (by simp [hres])
      · exact h.keyed k pre r0 post' hrs hpass fun r' hr' => hpost r' (by simp [hr'])
    last_pass := by
      intro k m hm'
      obtain ⟨pre, r0, post, hrs, hpass, hmark, hpost⟩ := h.last_pass k m hm'
      refine ⟨pre, r0, post ++ [r], by simp [hrs], hpass, hmark, ?_⟩
      intro r' hr'
      rcases List.mem_append.mp hr' with hr' | hr'
      · exact hpost r' hr'
      · simp only [List.mem_singleton] at hr'
        subst hr'
        exact hcall k }


/-- A window that has all its passes is open, and the run counted them all in it. -/
theorem Inv.full {s : State K} {rs : List (Record K)} {c : Nat} (h : Inv cfg s rs c)
    (hp : ¬s.windowPasses < cfg.maxPasses) : ∃ w, s.windowStart = some w ∧ passesIn w rs = cfg.maxPasses := by
  have hN : s.windowPasses = cfg.maxPasses := by have := h.passes_le; omega
  cases hs : s.windowStart with
  | none => have := h.start_none.mp hs; have := cfg.maxPasses_pos; omega
  | some w => exact ⟨w, rfl, by rw [(h.current w hs).1, hN]⟩

variable [DecidableEq K]

/-- A pass, marked `now`. -/
def passState (s : State K) (key : K) (now : Nat) : State K :=
  { s with
    windowStart := if s.windowPasses = 0 then some now else s.windowStart
    windowPasses := s.windowPasses + 1
    lastPassed := set s.lastPassed key (some now) }

/-- The rest of `admit`. -/
def choose (cfg : Config) (s : State K) (key : K) (t2 t3 : Nat) : State K × Admission :=
  if ((s.lastPassed key).map fun last => decide (t2 - last < cfg.interval)) = some true then (s, .refused)
  else if s.windowPasses < cfg.maxPasses then (passState s key t3, .passed)
  else if s.windowCapped then (s, .refused)
  else ({ s with windowCapped := true }, .capped)

theorem admit_eq (s : State K) (key : K) (t1 t2 t3 : Nat) :
    admit cfg s key t1 t2 t3 = choose cfg (roll cfg s t1) key t2 t3 := rfl

theorem step_call (s : State K) (k : K) (t1 t2 t3 : Nat) :
    step cfg s (.call k t1 t2 t3) =
      ((choose cfg (roll cfg s t1) k t2 t3).1,
        ⟨.call k t1 t2 t3, some (choose cfg (roll cfg s t1) k t2 t3).2,
          (choose cfg (roll cfg s t1) k t2 t3).1.windowStart⟩) := rfl

theorem step_drop (s : State K) (k : K) :
    step cfg s (.drop k) = (forget s k, ⟨.drop k, none, s.windowStart⟩) := rfl

@[simp] theorem step_event (s : State K) (e : Event K) : (step cfg s e).2.event = e := by
  cases e <;> rfl

omit [DecidableEq K] in
/-- Before a pass, the passes less than an interval before it are at most the window's, `windowPasses`, and all but the
first of the window before's. -/
theorem recent_bound {s : State K} {rs : List (Record K)} {c : Nat} (h : Inv cfg s rs c)
    (hp : s.windowPasses < cfg.maxPasses) :
    (marks rs).countP (recent c cfg.interval) ≤ 2 * cfg.maxPasses - 2 := by
  cases hs : s.windowStart with
  | none => have := h.recent_closed hs; omega
  | some w =>
    obtain ⟨before, cur, hmarks, hlen, -, hrecent⟩ := h.recent_open w hs
    have hw := h.start_le w hs
    have h1 : before.countP (recent c cfg.interval) ≤ before.countP (recent w cfg.interval) :=
      List.countP_mono_left fun x _ hx => by simp [recent] at hx ⊢; omega
    have h2 := List.countP_le_length (p := recent c cfg.interval) (l := w :: cur)
    rw [hmarks, List.countP_append]
    simp only [List.length_cons] at h2
    omega

/-- A pass. -/
theorem Inv.pass {s : State K} {rs : List (Record K)} {c : Nat} (h : Inv cfg s rs c) {k : K} {t1 t2 : Nat}
    (hp : s.windowPasses < cfg.maxPasses) :
    Inv cfg (passState s k c) (rs ++ [⟨.call k t1 t2 c, some .passed, (passState s k c).windowStart⟩]) c := by
  have hI := cfg.interval_pos
  have hN := cfg.maxPasses_pos
  have hcapped : s.windowCapped = false := by
    cases hc : s.windowCapped
    · rfl
    · have := h.capped_full hc; omega
  -- The window the pass is counted in, and how many of the run's passes it held before.
  obtain ⟨w', hw', hbefore⟩ : ∃ w', (passState s k c).windowStart = some w' ∧
      passesIn w' rs = s.windowPasses ∧ cappedIn w' rs = 0 := by
    by_cases h0 : s.windowPasses = 0
    · have hnone := h.start_none.mpr h0
      have hfresh : ∀ r ∈ rs, r.window ≠ some c := by
        intro r hr hw
        have := h.old r hr c hw (by rw [hnone]; simp)
        rw [hnone] at this
        simp at this
        omega
      refine ⟨c, by simp [passState, h0], ?_, ?_⟩
      · rw [h0]
        exact List.countP_eq_zero.mpr fun r hr => by simp [hfresh r hr]
      · exact List.countP_eq_zero.mpr fun r hr => by simp [hfresh r hr]
    · obtain ⟨w, hw⟩ : ∃ w, s.windowStart = some w := by
        cases hs : s.windowStart with
        | none => exact absurd (h.start_none.mp hs) h0
        | some w => exact ⟨w, rfl⟩
      have := h.current w hw
      rw [hcapped] at this
      exact ⟨w, by simp [passState, h0, hw], this.1, by simpa using this.2⟩
  have hm : marks (rs ++ [⟨.call k t1 t2 c, some .passed, (passState s k c).windowStart⟩]) = marks rs ++ [c] := by
    simp [marks_single, Event.mark]
  have hpi : ∀ w, passesIn w (rs ++ [⟨.call k t1 t2 c, some .passed, (passState s k c).windowStart⟩]) =
      passesIn w rs + if w = w' then 1 else 0 := by
    intro w
    simp only [passesIn_append, passesIn_single, hw', true_and, Option.some.injEq]
    by_cases hw : w' = w <;> simp [hw, eq_comm]
  have hci : ∀ w, cappedIn w (rs ++ [⟨.call k t1 t2 c, some .passed, (passState s k c).windowStart⟩]) =
      cappedIn w rs := by
    simp
  exact {
    passes_le := by simp only [passState]; omega
    start_none := by simp [hw']; simp [passState]
    capped_full := by simp only [passState]; rw [hcapped]; simp
    start_le := by
      intro w hw
      rw [hw'] at hw
      cases hw
      by_cases h0 : s.windowPasses = 0
      · simp [passState, h0] at hw'; omega
      · simp only [passState, h0, ↓reduceIte] at hw'
        exact h.start_le w' hw'
    marks_le := by
      rw [hm]
      intro m hm'
      rcases List.mem_append.mp hm' with hm' | hm'
      · exact h.marks_le m hm'
      · simp at hm'; omega
    last_le := by
      intro k' m hk'
      by_cases hk : k' = k
      · subst hk; simp [passState] at hk'; omega
      · simp only [passState, set_other hk] at hk'; exact h.last_le k' m hk'
    current := by
      intro w hw
      rw [hw'] at hw
      cases hw
      rw [hpi, hci, hbefore.1, hbefore.2]
      simp [passState, hcapped]
    old := by
      intro r hr w hw hne
      rcases List.mem_append.mp hr with hr | hr
      · by_cases h0 : s.windowPasses = 0
        · have hnone := h.start_none.mpr h0
          have := h.old r hr w hw (by rw [hnone]; simp)
          rw [hnone] at this
          simp only [Option.getD_none] at this
          rw [hw']
          simp only [passState, h0, ↓reduceIte] at hw'
          simp at hw'
          simp
          omega
        · have hsame : (passState s k c).windowStart = s.windowStart := by simp [passState, h0]
          rw [hsame] at hne ⊢
          exact h.old r hr w hw hne
      · simp only [List.mem_singleton] at hr
        subst hr
        exact absurd hw hne
    passes_cap := by
      intro w
      rw [hpi]
      by_cases hw : w = w'
      · subst hw; simp [hbefore.1]; omega
      · simp [hw, h.passes_cap w]
    capped_once := by intro w; rw [hci]; exact h.capped_once w
    recent_closed := by intro hn; rw [hw'] at hn; cases hn
    recent_open := by
      intro w hw
      rw [hw'] at hw
      cases hw
      rw [hm]
      by_cases h0 : s.windowPasses = 0
      · have hc : w' = c := by simp [passState, h0] at hw'; omega
        subst hc
        refine ⟨marks rs, [], by simp, by simp [passState, h0], h.marks_le, ?_⟩
        exact h.recent_closed (h.start_none.mpr h0)
      · have hsame : s.windowStart = some w' := by simpa [passState, h0] using hw'
        obtain ⟨before, cur, hmarks, hlen, hle, hrecent⟩ := h.recent_open w' hsame
        refine ⟨before, cur ++ [c], by simp [hmarks], by simp [passState]; omega, hle, hrecent⟩
    spans := by
      intro t
      rw [hm, List.countP_append, List.countP_singleton]
      by_cases hin : within t cfg.interval c = true
      · have hsub : (marks rs).countP (within t cfg.interval) ≤ (marks rs).countP (recent c cfg.interval) :=
          List.countP_mono_left fun x _ hx => by simp [within, recent] at hx hin ⊢; omega
        have := recent_bound h hp
        simp only [hin, ↓reduceIte]
        omega
      · simp only [hin]
        have := h.spans t
        simpa using this
    keyed := by
      intro k' pre r0 post hsplit hpass hpost
      rcases split_snoc hsplit with ⟨rfl, rfl, rfl⟩ | ⟨post', rfl, hrs⟩
      · have hk : k' = k := by simpa [Record.passes, Event.key] using hpass.2.symm
        subst hk
        exact ⟨c, by simp [passState], by simp [Event.mark]⟩
      · obtain ⟨m, hm', hle⟩ := h.keyed k' pre r0 post' hrs hpass fun r' hr' => hpost r' (by simp [hr'])
        by_cases hk : k' = k
        · subst hk
          exact ⟨c, by simp [passState], Nat.le_trans hle (h.last_le _ m hm')⟩
        · exact ⟨m, by simp only [passState, set_other hk]; exact hm', hle⟩
    last_pass := by
      intro k' m hk'
      by_cases hk : k' = k
      · subst hk
        simp [passState] at hk'
        subst hk'
        exact ⟨rs, _, [], rfl, by simp [Record.passes, Event.key], by simp [Event.mark], by simp⟩
      · simp only [passState, set_other hk] at hk'
        obtain ⟨pre, r0, post, hrs, hpass, hmark, hpost⟩ := h.last_pass k' m hk'
        refine ⟨pre, r0, post ++ [⟨.call k t1 t2 c, some .passed, (passState s k c).windowStart⟩], by simp [hrs],
          hpass, hmark, ?_⟩
        intro r' hr'
        rcases List.mem_append.mp hr' with hr' | hr'
        · exact hpost r' hr'
        · simp only [List.mem_singleton] at hr'
          subst hr'
          simp }

/-- A key dropped from the map. -/
theorem Inv.drop {s : State K} {rs : List (Record K)} {c : Nat} (h : Inv cfg s rs c) (k : K) :
    Inv cfg (forget s k) (rs ++ [⟨.drop k, none, s.windowStart⟩]) c := by
  have hm : marks (rs ++ [(⟨.drop k, none, s.windowStart⟩ : Record K)]) = marks rs := by simp [marks_single]
  have hp : ∀ w, passesIn w (rs ++ [(⟨.drop k, none, s.windowStart⟩ : Record K)]) = passesIn w rs := by simp
  have hcp : ∀ w, cappedIn w (rs ++ [(⟨.drop k, none, s.windowStart⟩ : Record K)]) = cappedIn w rs := by simp
  exact {
    passes_le := h.passes_le
    start_none := h.start_none
    capped_full := h.capped_full
    start_le := h.start_le
    marks_le := by rw [hm]; exact h.marks_le
    last_le := by
      intro k' m hk'
      by_cases hk : k' = k
      · subst hk; simp [forget] at hk'
      · simp only [forget, set_other hk] at hk'; exact h.last_le k' m hk'
    current := by intro w hw; rw [hp, hcp]; exact h.current w hw
    old := by
      intro r' hr' w hw hne
      rcases List.mem_append.mp hr' with hr' | hr'
      · exact h.old r' hr' w hw hne
      · simp only [List.mem_singleton] at hr'
        subst hr'
        exact absurd hw hne
    passes_cap := by intro w; rw [hp]; exact h.passes_cap w
    capped_once := by intro w; rw [hcp]; exact h.capped_once w
    recent_closed := by rw [hm]; exact h.recent_closed
    recent_open := by rw [hm]; exact h.recent_open
    spans := by rw [hm]; exact h.spans
    keyed := by
      intro k' pre r0 post hsplit hpass hpost
      rcases split_snoc hsplit with ⟨rfl, rfl, rfl⟩ | ⟨post', rfl, hrs⟩
      · exact absurd hpass.1 (by simp)
      · by_cases hk : k' = k
        · subst hk; exact absurd rfl (hpost ⟨.drop k', none, s.windowStart⟩ (by simp))
        · obtain ⟨m, hm', hle⟩ := h.keyed k' pre r0 post' hrs hpass fun r' hr' => hpost r' (by simp [hr'])
          exact ⟨m, by simp only [forget, set_other hk]; exact hm', hle⟩
    last_pass := by
      intro k' m hk'
      by_cases hk : k' = k
      · subst hk; simp [forget] at hk'
      · simp only [forget, set_other hk] at hk'
        obtain ⟨pre, r0, post, hrs, hpass, hmark, hpost⟩ := h.last_pass k' m hk'
        refine ⟨pre, r0, post ++ [⟨.drop k, none, s.windowStart⟩], by simp [hrs], hpass, hmark, ?_⟩
        intro r' hr'
        rcases List.mem_append.mp hr' with hr' | hr'
        · exact hpost r' hr'
        · simp only [List.mem_singleton] at hr'
          subst hr'
          simpa using fun h => hk h.symm }

/-- What `choose` does, by the branch of its `when` it takes. -/
theorem choose_cases (s : State K) (k : K) (t2 t3 : Nat) :
    (choose cfg s k t2 t3 = (s, .refused) ∧ ∃ m, s.lastPassed k = some m ∧ t2 < m + cfg.interval) ∨
    (choose cfg s k t2 t3 = (passState s k t3, .passed) ∧
      (∀ m, s.lastPassed k = some m → m + cfg.interval ≤ t2) ∧ s.windowPasses < cfg.maxPasses) ∨
    (choose cfg s k t2 t3 = (s, .refused) ∧ ¬s.windowPasses < cfg.maxPasses ∧ s.windowCapped = true) ∨
    (choose cfg s k t2 t3 = ({ s with windowCapped := true }, .capped) ∧ ¬s.windowPasses < cfg.maxPasses ∧
      s.windowCapped = false) := by
  by_cases hk : ((s.lastPassed k).map fun last => decide (t2 - last < cfg.interval)) = some true
  · refine Or.inl ⟨by simp only [choose, hk, ↓reduceIte], ?_⟩
    cases hl : s.lastPassed k with
    | none => rw [hl] at hk; simp at hk
    | some m => rw [hl] at hk; simp at hk; exact ⟨m, rfl, by omega⟩
  · have hgap : ∀ m, s.lastPassed k = some m → m + cfg.interval ≤ t2 := by
      intro m hm
      rw [hm] at hk
      simp at hk
      have := cfg.interval_pos
      omega
    by_cases hp : s.windowPasses < cfg.maxPasses
    · exact Or.inr (Or.inl ⟨by simp only [choose, hk, hp, ↓reduceIte], hgap, hp⟩)
    · cases hc : s.windowCapped
      · exact Or.inr (Or.inr (Or.inr ⟨by simp only [choose, hk, hp, hc, ↓reduceIte, Bool.false_eq_true], hp, rfl⟩))
      · exact Or.inr (Or.inr (Or.inl ⟨by simp only [choose, hk, hp, hc, ↓reduceIte], hp, rfl⟩))

/-- Every step keeps `Inv`. -/
theorem Inv.step {s : State K} {rs : List (Record K)} {c : Nat} (h : Inv cfg s rs c) {e : Event K}
    (he : e.inOrder c = true) : Inv cfg (step cfg s e).1 (rs ++ [(step cfg s e).2]) (e.clock c) := by
  cases e with
  | drop k => exact h.drop k
  | call k t1 t2 t3 =>
    simp only [Event.inOrder, decide_eq_true_eq] at he
    obtain ⟨h1, h2, h3⟩ := he
    have h0 := (h.rolled h1).mono (Nat.le_trans h2 h3)
    rw [step_call]
    simp only [Event.clock]
    rcases choose_cases (cfg := cfg) (roll cfg s t1) k t2 t3 with ⟨hc, -⟩ | ⟨hc, -, hp⟩ | ⟨hc, -⟩ | ⟨hc, hp, hcap⟩ <;>
      rw [hc]
    · exact h0.refused rfl rfl fun _ h => by cases h
    · exact h0.pass hp
    · exact h0.refused rfl rfl fun _ h => by cases h
    · exact h0.capped hp hcap rfl rfl fun _ h => by cases h

theorem reach_inv {s : State K} {rs : List (Record K)} {c : Nat} (h : Reach cfg s rs c) : Inv cfg s rs c := by
  induction h with
  | init => exact Inv.init
  | next e _ he ih => exact ih.step he

/-- Each record of a run is what a step made of its event, from a state the run reached before it. -/
theorem reach_split {s : State K} {rs : List (Record K)} {c : Nat} (h : Reach cfg s rs c)
    {pre post : List (Record K)} {r : Record K} (hrs : rs = pre ++ r :: post) :
    ∃ s0 c0, Reach cfg s0 pre c0 ∧ r.event.inOrder c0 = true ∧ r = (step cfg s0 r.event).2 := by
  induction h generalizing post with
  | init => simp at hrs
  | next e h' he ih =>
    rcases split_snoc hrs with ⟨rfl, rfl, hr⟩ | ⟨post', rfl, hrs'⟩
    · subst hr
      exact ⟨_, _, h', by simpa using he, by simp⟩
    · exact ih hrs'

/-! ## The theorems -/

/-- At most `maxPassesPerInterval` passes are counted in each window. -/
theorem window_passes {s : State K} {rs : List (Record K)} {c : Nat} (h : Reach cfg s rs c) (w : Nat) :
    passesIn w rs ≤ cfg.maxPasses :=
  (reach_inv h).passes_cap w

theorem step_window {s : State K} {rs : List (Record K)} {c : Nat} (h : Inv cfg s rs c) {e : Event K}
    (he : e.inOrder c = true) {w : Nat} (hres : (step cfg s e).2.result = some .passed)
    (hwin : (step cfg s e).2.window = some w) : w ≤ e.mark ∧ e.first < w + cfg.interval := by
  cases e with
  | drop k => simp [step_drop] at hres
  | call k t1 t2 t3 =>
    simp only [Event.inOrder, decide_eq_true_eq] at he
    have h0 := h.rolled he.1
    rw [step_call] at hres hwin
    simp only [Event.mark, Event.first]
    rcases choose_cases (cfg := cfg) (roll cfg s t1) k t2 t3 with ⟨hc, -⟩ | ⟨hc, -⟩ | ⟨hc, -⟩ | ⟨hc, -⟩ <;>
      rw [hc] at hres hwin
    · simp at hres
    · simp only [passState] at hwin
      split at hwin
      · cases hwin
        have := cfg.interval_pos
        omega
      · exact ⟨Nat.le_trans (h0.start_le w hwin) (Nat.le_trans he.2.1 he.2.2), roll_start hwin⟩
    · simp at hres
    · simp at hres

/-- Each pass counted in a window was made by a call that began less than an interval after the window opened, at a
mark no earlier than its opening. -/
theorem window_within {s : State K} {rs : List (Record K)} {c : Nat} (h : Reach cfg s rs c) {r : Record K}
    (hr : r ∈ rs) (hres : r.result = some .passed) {w : Nat} (hwin : r.window = some w) :
    w ≤ r.event.mark ∧ r.event.first < w + cfg.interval := by
  obtain ⟨pre, post, hrs⟩ := List.append_of_mem hr
  obtain ⟨s0, c0, hreach, hin, hr'⟩ := reach_split h hrs
  rw [hr'] at hres hwin
  simpa using step_window (reach_inv hreach) hin hres hwin

/-- At most `2 · maxPassesPerInterval - 1` passes are made in any span of one interval. -/
theorem span_passes {s : State K} {rs : List (Record K)} {c : Nat} (h : Reach cfg s rs c) (t : Nat) :
    (marks rs).countP (within t cfg.interval) ≤ 2 * cfg.maxPasses - 1 :=
  (reach_inv h).spans t

theorem step_key {s : State K} {c : Nat} {e : Event K}
    (he : e.inOrder c = true) {k : K} {m : Nat} (hpass : (step cfg s e).2.passes k) (hm : s.lastPassed k = some m) :
    m + cfg.interval ≤ e.mark := by
  cases e with
  | drop k' => exact absurd hpass.1 (by simp [step_drop])
  | call k' t1 t2 t3 =>
    simp only [Event.inOrder, decide_eq_true_eq] at he
    have hk : k' = k := by simpa [Event.key] using hpass.2
    subst hk
    rw [step_call] at hpass
    simp only [Event.mark]
    rcases choose_cases (cfg := cfg) (roll cfg s t1) k' t2 t3 with ⟨hc, -⟩ | ⟨hc, hgap, -⟩ | ⟨hc, -⟩ | ⟨hc, -⟩
    · rw [hc] at hpass; exact absurd hpass.1 (by simp)
    · have := hgap m (by rw [roll_lastPassed]; exact hm)
      omega
    · rw [hc] at hpass; exact absurd hpass.1 (by simp)
    · rw [hc] at hpass; exact absurd hpass.1 (by simp)

/-- A key's two passes with no drop of it between are an interval or more apart. -/
theorem key_spaced {s : State K} {rs : List (Record K)} {c : Nat} (h : Reach cfg s rs c)
    {pre mid post : List (Record K)} {r1 r2 : Record K} {k : K} (hrs : rs = pre ++ r1 :: (mid ++ r2 :: post))
    (h1 : r1.passes k) (h2 : r2.passes k) (hmid : ∀ r ∈ mid, r.event ≠ .drop k) :
    r1.event.mark + cfg.interval ≤ r2.event.mark := by
  obtain ⟨s0, c0, hreach, hin, hr2⟩ := reach_split h (pre := pre ++ r1 :: mid) (post := post) (r := r2) (by simp [hrs])
  have hinv := reach_inv hreach
  obtain ⟨m, hm, hle⟩ := hinv.keyed k pre r1 mid rfl h1 hmid
  rw [hr2] at h2
  have := step_key hin h2 hm
  omega

/-- The cap refuses first at most one call a window. -/
theorem capped_once {s : State K} {rs : List (Record K)} {c : Nat} (h : Reach cfg s rs c) (w : Nat) :
    cappedIn w rs ≤ 1 :=
  (reach_inv h).capped_once w

theorem step_capped {s : State K} {rs : List (Record K)} {c : Nat} (h : Inv cfg s rs c) {e : Event K}
    (he : e.inOrder c = true) (hres : (step cfg s e).2.result = some .capped) :
    ∃ w, (step cfg s e).2.window = some w ∧ passesIn w rs = cfg.maxPasses := by
  cases e with
  | drop k => simp [step_drop] at hres
  | call k t1 t2 t3 =>
    simp only [Event.inOrder, decide_eq_true_eq] at he
    have h0 := h.rolled he.1
    rw [step_call] at hres ⊢
    rcases choose_cases (cfg := cfg) (roll cfg s t1) k t2 t3 with ⟨hc, -⟩ | ⟨hc, -⟩ | ⟨hc, -⟩ | ⟨hc, hp, -⟩
    · rw [hc] at hres; simp at hres
    · rw [hc] at hres; simp at hres
    · rw [hc] at hres; simp at hres
    · rw [hc]; exact h0.full hp

/-- The cap refuses a call first only once its window holds all its passes. -/
theorem capped_full {s : State K} {rs : List (Record K)} {c : Nat} (h : Reach cfg s rs c)
    {pre post : List (Record K)} {r : Record K} (hrs : rs = pre ++ r :: post) (hres : r.result = some .capped) :
    ∃ w, r.window = some w ∧ passesIn w pre = cfg.maxPasses := by
  obtain ⟨s0, c0, hreach, hin, hr⟩ := reach_split h hrs
  rw [hr] at hres ⊢
  exact step_capped (reach_inv hreach) hin hres

/-- A call whose key's interval is over, every pass of it since its last drop an interval or more before the call's
second read, passes unless its window already holds all its passes. -/
theorem passes_unless_full {s : State K} {rs : List (Record K)} {c : Nat} (h : Reach cfg s rs c) {k : K}
    {t1 t2 t3 : Nat} (he : (Event.call k t1 t2 t3).inOrder c = true)
    (hover : ∀ pre r post, rs = pre ++ r :: post → r.passes k → (∀ r' ∈ post, r'.event ≠ .drop k) →
      r.event.mark + cfg.interval ≤ t2) :
    (step cfg s (.call k t1 t2 t3)).2.result = some .passed ∨
      ∃ w, (step cfg s (.call k t1 t2 t3)).2.window = some w ∧ passesIn w rs = cfg.maxPasses := by
  have hinv := reach_inv h
  simp only [Event.inOrder, decide_eq_true_eq] at he
  have h0 := hinv.rolled he.1
  rw [step_call]
  rcases choose_cases (cfg := cfg) (roll cfg s t1) k t2 t3 with ⟨hc, m, hm, hlt⟩ | ⟨hc, -⟩ | ⟨hc, hp, -⟩ | ⟨hc, hp, -⟩
  · rw [roll_lastPassed] at hm
    obtain ⟨pre, r, post, hrs, hpass, hmark, hpost⟩ := hinv.last_pass k m hm
    have := hover pre r post hrs hpass hpost
    omega
  · rw [hc]; simp
  · rw [hc]; exact Or.inr (h0.full hp)
  · rw [hc]; exact Or.inr (h0.full hp)

/-! ## The span bound is attained -/

theorem reach_run {s : State K} {rs : List (Record K)} {c : Nat} (h : Reach cfg s rs c) (es : List (Event K))
    (hes : inOrder c es = true) : Reach cfg (run cfg s es).1 (rs ++ (run cfg s es).2) (clockAfter c es) := by
  induction es generalizing s rs c with
  | nil => simpa [run, clockAfter] using h
  | cons e es ih =>
    simp only [inOrder, Bool.and_eq_true] at hes
    have := ih (Reach.next e h hes.1) hes.2
    simpa [run, clockAfter] using this

/-- At `forWarnings`' settings: a window opens at 0, 19 more keys pass at 59, the window resets at 60, and 20 more
pass then, so 39 pass in `[1, 61)`. -/
def tight : List (Event Nat) :=
  .call 0 0 0 0 :: ((List.range 19).map fun i => .call (i + 1) 59 59 59) ++
    (List.range 20).map fun i => .call (i + 20) 60 60 60

/-- Some run of `forWarnings` makes `2 · 20 - 1 = 39` passes in one span of its interval. -/
theorem span_attained : ∃ (s : State Nat) (rs : List (Record Nat)) (c : Nat), Reach forWarnings s rs c ∧
    (marks rs).countP (within 1 forWarnings.interval) = 2 * forWarnings.maxPasses - 1 :=
  ⟨_, _, _, reach_run Reach.init tight (by decide), by decide⟩

end KeyedThrottle

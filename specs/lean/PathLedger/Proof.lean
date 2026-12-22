import PathLedger.Model

/-!
# The paths' counts and charges stay exact

`Exact` says the counts are what the agents serve and hold, each against the identity it's counted against. A call of
`countPaths` that takes off no more than that keeps them so (`Exact.count`), and so nothing is ever clamped. Each
operation then comes down to what it changes of one path's entry, or for a disconnect of every entry of its agent's,
beside the calls it makes (`Inv.step`).
-/

namespace PathLedger

open PathEntries (set set_same set_other sum_change)

variable {κ A I : Type}

/-! ## Sums -/

theorem sum_nonneg {α : Type} {f : α → Int} : ∀ {l : List α}, (∀ x ∈ l, 0 ≤ f x) → 0 ≤ (l.map f).sum := by
  intro l
  induction l with
  | nil => simp
  | cons x xs ih =>
    intro h
    have h1 := h x (by simp)
    have h2 := ih fun y hy => h y (by simp [hy])
    simp; omega

theorem sum_congr {α : Type} {f g : α → Int} {l : List α} (h : ∀ x ∈ l, f x = g x) :
    (l.map f).sum = (l.map g).sum := by rw [List.map_congr_left h]

theorem sum_zero {α : Type} {f : α → Int} {l : List α} (h : ∀ x ∈ l, f x = 0) : (l.map f).sum = 0 := by
  induction l with
  | nil => rfl
  | cons x xs ih => simp [h x (by simp), ih fun y hy => h y (by simp [hy])]

/-- A sum of what's never negative is nothing only when each part is. -/
theorem zero_of_sum {α : Type} {f : α → Int} : ∀ {l : List α}, (∀ x ∈ l, 0 ≤ f x) → (l.map f).sum = 0 →
    ∀ x ∈ l, f x = 0 := by
  intro l
  induction l with
  | nil => simp
  | cons y ys ih =>
    intro h h0 x hx
    have h1 := h y (by simp)
    have h2 := sum_nonneg fun z hz => h z (List.mem_cons_of_mem y hz)
    simp only [List.map_cons, List.sum_cons] at h0
    rcases List.mem_cons.mp hx with rfl | hx
    · omega
    · exact ih (fun z hz => h z (by simp [hz])) (by omega) x hx

theorem sum_filter {α : Type} {f : α → Int} {q : α → Bool} : ∀ {l : List α},
    ((l.filter q).map f).sum = (l.map fun x => if q x then f x else 0).sum := by
  intro l
  induction l with
  | nil => rfl
  | cons x xs ih => cases h : q x <;> simp [h, ih]

theorem sum_add {α : Type} {f g : α → Int} {l : List α} :
    (l.map fun x => f x + g x).sum = (l.map f).sum + (l.map g).sum := by
  induction l with
  | nil => rfl
  | cons x xs ih => simp only [List.map_cons, List.sum_cons, ih]; omega

/-- A sum over a list of one part's `v` is `v` when the list has the part. -/
theorem sum_single {α : Type} [DecidableEq α] {a : α} {v : Int} {l : List α} (hn : l.Nodup) :
    (l.map fun x => if x = a then v else 0).sum = if a ∈ l then v else 0 := by
  induction l with
  | nil => rfl
  | cons y ys ih =>
    obtain ⟨hy, hn⟩ := List.nodup_cons.mp hn
    simp only [List.map_cons, List.sum_cons, ih hn, List.mem_cons]
    by_cases h : y = a
    · subst h; simp [hy]
    · have h' : ¬a = y := fun e => h e.symm
      simp [h, h']

theorem sum_perm {l l' : List Int} (h : l.Perm l') : l.sum = l'.sum := by
  induction h with
  | nil => rfl
  | cons x _ ih => simp [ih]
  | swap x y l => simp only [List.sum_cons]; omega
  | trans _ _ h1 h2 => exact h1.trans h2

/-! ## `countPaths` -/

variable [DecidableEq I]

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

variable {agents : List A} {ids : List I} {s : State κ A I} {serves holds : A → Int} {other : I → Int}

theorem share_nonneg {counted : A → Option I} {f : A → Int} (h : ∀ a, 0 ≤ f a) (i : I) :
    0 ≤ share agents counted f i :=
  sum_nonneg fun a _ => by split <;> simp [h]

theorem Exact.byIdentity_nonneg (h : Exact agents ids s serves holds other) (i : I) : 0 ≤ s.byIdentity i := by
  have h1 := share_nonneg (agents := agents) (counted := s.counted) h.holds_nonneg i
  have h2 := h.other_nonneg i
  rw [h.byIdentity]; omega

/-- A change that leaves an identity no less than nothing isn't clamped. -/
theorem change_eq {s : State κ A I} {i : I} {d : Int} (h0 : 0 ≤ s.byIdentity i + d) :
    s.change i d = { s with byIdentity := set s.byIdentity i (s.byIdentity i + d), total := s.total + d } := by
  unfold State.change
  split
  · next h =>
    subst h
    have : set s.byIdentity i (s.byIdentity i + 0) = s.byIdentity := by
      funext x; by_cases hx : x = i <;> simp [hx]
    rw [this]; simp
  · next h =>
    have : (if s.byIdentity i + d > 0 then s.byIdentity i + d else 0) = s.byIdentity i + d := by split <;> omega
    simp only [this]

theorem addTo_eq {K : Type} [DecidableEq K] {c : K → Int} {k : K} {d : Int} (h : 0 ≤ c k + d) :
    addTo c k d = set c k (c k + d) := by
  unfold addTo
  have : (if c k + d > 0 then c k + d else 0) = c k + d := by split <;> omega
  simp only [this]

variable [DecidableEq A]

/-- The shares once `a`'s part is `v`, counted against `k` unless `z`, where it's nothing. -/
theorem share_set {counted : A → Option I} {f : A → Int} {a : A} {k i : I} {v : Int} {z : Prop} [Decidable z]
    (hn : agents.Nodup) (ha : a ∈ agents) (hk : (counted a).getD k = k) (hf : counted a = none → f a = 0)
    (hv : z → v = 0) :
    share agents (set counted a (if z then none else some k)) (set f a v) i =
      share agents counted f i + if i = k then v - f a else 0 := by
  unfold share
  rw [sum_change (f := fun x => if counted x = some i then f x else 0) hn ha (by intro p hp; simp [hp])]
  have h1 : (if set counted a (if z then none else some k) a = some i then set f a v a else 0) =
      if i = k then v else 0 := by
    by_cases hz : z <;> by_cases hi : k = i <;> simp [hz, hi, eq_comm (a := i)]
    exact (hv hz).symm
  have h2 : (if counted a = some i then f a else 0) = if i = k then f a else 0 := by
    cases hc : counted a with
    | none => simp [hf hc]
    | some j =>
      rw [hc] at hk
      simp only [Option.getD_some] at hk
      simp [hk, eq_comm (a := i)]
  rw [h1, h2]
  split <;> omega

/-- `countPaths`, when it takes off no more than the agent serves and holds -/
theorem Exact.count_eq (h : Exact agents ids s serves holds other) {a : A} {d held : Int} {id : I}
    (hn : agents.Nodup) (ha : a ∈ agents) (hs : 0 ≤ serves a + d) (hh : 0 ≤ holds a + held) :
    s.count a d held id =
      { s with
        agentCounts := set s.agentCounts a (serves a + d)
        counted := set s.counted a (if serves a + d = 0 then none else some ((s.counted a).getD id))
        identityCounts := set s.identityCounts ((s.counted a).getD id)
          (s.identityCounts ((s.counted a).getD id) + d)
        byIdentity := set s.byIdentity ((s.counted a).getD id) (s.byIdentity ((s.counted a).getD id) + held)
        total := s.total + held } := by
  generalize hk : (s.counted a).getD id = k
  have part : ∀ {f : A → Int}, (∀ a, 0 ≤ f a) → (serves a = 0 → f a = 0) → f a ≤ share agents s.counted f k := by
    intro f hf h0
    have := share_set (agents := agents) (counted := s.counted) (f := f) (k := k) (i := k) (v := 0) (z := True) hn ha
      (by cases hc : s.counted a <;> simp_all) (fun hc => h0 ((h.counted a).mp hc)) (fun _ => rfl)
    have h1 := share_nonneg (agents := agents) (counted := set s.counted a none) (f := set f a 0)
      (fun x => by by_cases hx : x = a <;> simp [hx, hf]) k
    simp only [ite_true] at this
    omega
  have hb : 0 ≤ s.byIdentity k + held := by
    have h1 := part h.holds_nonneg (h.holds_none a)
    have h2 := h.other_nonneg k
    rw [h.byIdentity]; omega
  have hc : 0 ≤ s.identityCounts k + d := by
    have h1 := part h.serves_nonneg (fun e => e)
    rw [h.identityCounts]; omega
  have ha' : 0 ≤ s.agentCounts a + d := by rw [h.agentCounts]; omega
  unfold State.count
  simp only [hk, Int.neg_neg, ite_self, change_eq hb, addTo_eq ha', addTo_eq hc, set_same, h.agentCounts]
  have : (if serves a + d > 0 then some k else none) = if serves a + d = 0 then none else some k := by
    by_cases h0 : serves a + d = 0
    · simp [h0]
    · rw [ite_eq_left (by omega), ite_eq_right h0]
  rw [this]

theorem Exact.count (h : Exact agents ids s serves holds other) {a : A} {d held : Int} {id : I}
    (hn : agents.Nodup) (hi : ids.Nodup) (ha : a ∈ agents) (hk : (s.counted a).getD id ∈ ids)
    (hs : 0 ≤ serves a + d) (hh : 0 ≤ holds a + held) (h0 : serves a + d = 0 → holds a + held = 0) :
    Exact agents ids (s.count a d held id) (set serves a (serves a + d)) (set holds a (holds a + held)) other := by
  rw [h.count_eq hn ha hs hh]
  have hkk : (s.counted a).getD ((s.counted a).getD id) = (s.counted a).getD id := by
    cases s.counted a <;> rfl
  constructor
  · intro x; by_cases hx : x = a <;> simp [hx, h.agentCounts]
  · intro x
    by_cases hx : x = a
    · subst hx; simp
    · simp [hx, h.counted]
  · intro i
    dsimp only
    rw [share_set hn ha hkk (fun hc => (h.counted a).mp hc) (fun e => e)]
    by_cases hx : i = (s.counted a).getD id
    · subst hx; simp only [set_same, ite_true, h.identityCounts]; omega
    · simp [hx, h.identityCounts]
  · intro i
    dsimp only
    rw [share_set hn ha hkk (fun hc => h.holds_none a ((h.counted a).mp hc)) h0]
    by_cases hx : i = (s.counted a).getD id
    · subst hx; simp only [set_same, ite_true, h.byIdentity]; omega
    · simp [hx, h.byIdentity]
  · dsimp only
    rw [sum_change (f := s.byIdentity) hi hk (fun p hp => set_other hp), set_same, h.total]; omega
  · intro x; by_cases hx : x = a <;> simp [hx, h.serves_nonneg, hs]
  · intro x; by_cases hx : x = a <;> simp [hx, h.holds_nonneg, hh]
  · intro x
    by_cases hx : x = a
    · subst hx; simpa using h0
    · simpa [hx] using h.holds_none x
  · exact h.other_nonneg
  · intro x i
    by_cases hx : x = a
    · subst hx
      dsimp only
      rw [set_same]
      split
      · simp
      · rintro ⟨⟩; exact hk
    · simpa [hx] using h.ids x i

omit [DecidableEq A] in
/-- The lists and the series an identity is charged for change its bytes, and the total, by what they change. -/
theorem Exact.change (h : Exact agents ids s serves holds other) {i : I} {d : Int} (hi : ids.Nodup) (hk : i ∈ ids)
    (h0 : 0 ≤ other i + d) : Exact agents ids (s.change i d) serves holds (set other i (other i + d)) := by
  have hs := share_nonneg (agents := agents) (counted := s.counted) h.holds_nonneg i
  rw [change_eq (by rw [h.byIdentity]; omega)]
  refine { h with byIdentity := fun j => ?_, total := ?_, other_nonneg := fun j => ?_ }
  · by_cases hj : j = i
    · subst hj; simp only [set_same, h.byIdentity]; omega
    · simp [hj, h.byIdentity]
  · dsimp only
    rw [sum_change (f := s.byIdentity) hi hk (fun p hp => set_other hp), set_same, h.total]; omega
  · by_cases hj : j = i <;> simp [hj, h0, h.other_nonneg]

/-! ## What the map says -/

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

omit [DecidableEq I] in
theorem servesIn_nonneg (e : Option (Entry A I)) (a : A) : 0 ≤ servesIn e a := by
  unfold servesIn; split
  · split <;> omega
  · omega

omit [DecidableEq I] in
theorem holdsIn_nonneg (e : Option (Entry A I)) (a : A) : 0 ≤ holdsIn e a := by
  unfold holdsIn; split
  · split <;> omega
  · omega

omit [DecidableEq I] in
theorem holdsIn_none {e : Option (Entry A I)} {a : A} (h : servesIn e a = 0) : holdsIn e a = 0 := by
  unfold servesIn at h; unfold holdsIn
  split
  · split
    · next h' => simp [h'] at h
    · rfl
  · rfl

omit [DecidableEq I] in
theorem holdsOf_none {keys : List κ} {entries : κ → Option (Entry A I)} {a : A}
    (h : servesOf keys entries a = 0) : holdsOf keys entries a = 0 :=
  sum_zero fun p hp => holdsIn_none (zero_of_sum (fun q _ => servesIn_nonneg (entries q) a) h p hp)

omit [DecidableEq I] in
theorem servesOf_nonneg (keys : List κ) (entries : κ → Option (Entry A I)) (a : A) : 0 ≤ servesOf keys entries a :=
  sum_nonneg fun p _ => servesIn_nonneg (entries p) a

omit [DecidableEq I] in
theorem holdsOf_nonneg (keys : List κ) (entries : κ → Option (Entry A I)) (a : A) : 0 ≤ holdsOf keys entries a :=
  sum_nonneg fun p _ => holdsIn_nonneg (entries p) a

variable [DecidableEq κ] {keys : List κ} {entries : κ → Option (Entry A I)}

omit [DecidableEq I] in
theorem servesOf_set {p : κ} (hn : keys.Nodup) (hp : p ∈ keys) (e : Option (Entry A I)) (a : A) :
    servesOf keys (set entries p e) a = servesOf keys entries a + (servesIn e a - servesIn (entries p) a) := by
  unfold servesOf
  rw [sum_change (f := fun p => servesIn (entries p) a) hn hp (by intro q hq; simp [hq])]
  simp only [set_same]; omega

omit [DecidableEq I] in
theorem holdsOf_set {p : κ} (hn : keys.Nodup) (hp : p ∈ keys) (e : Option (Entry A I)) (a : A) :
    holdsOf keys (set entries p e) a = holdsOf keys entries a + (holdsIn e a - holdsIn (entries p) a) := by
  unfold holdsOf
  rw [sum_change (f := fun p => holdsIn (entries p) a) hn hp (by intro q hq; simp [hq])]
  simp only [set_same]; omega

/-- A change of one agent on one path, counted as what it changes of what the agent serves and holds -/
theorem Exact.path (h : Exact agents ids s (servesOf keys entries) (holdsOf keys entries) other) {p : κ}
    {e : Option (Entry A I)} {a : A} {id : I} (hk : keys.Nodup) (hp : p ∈ keys) (hn : agents.Nodup) (hi : ids.Nodup)
    (ha : a ∈ agents) (hid : s.counted a = none → id ∈ ids)
    (hs : ∀ x, x ≠ a → servesIn e x = servesIn (entries p) x)
    (hh : ∀ x, x ≠ a → holdsIn e x = holdsIn (entries p) x) :
    Exact agents ids (s.count a (servesIn e a - servesIn (entries p) a) (holdsIn e a - holdsIn (entries p) a) id)
      (servesOf keys (set entries p e)) (holdsOf keys (set entries p e)) other := by
  have h1 := servesOf_set (entries := entries) hk hp e a
  have h2 := holdsOf_set (entries := entries) hk hp e a
  have h3 := servesOf_nonneg keys (set entries p e) a
  have h4 := holdsOf_nonneg keys (set entries p e) a
  have := h.count (d := servesIn e a - servesIn (entries p) a) (held := holdsIn e a - holdsIn (entries p) a)
    (id := id) hn hi ha
    (by
      cases hc : s.counted a with
      | none => exact hid hc
      | some i => exact h.ids a i hc)
    (by omega) (by omega) (by rw [← h1, ← h2]; exact holdsOf_none)
  rw [← h1, ← h2] at this
  have e1 : set (servesOf keys entries) a (servesOf keys (set entries p e) a) = servesOf keys (set entries p e) := by
    funext x
    by_cases hx : x = a
    · simp [hx]
    · rw [set_other hx, servesOf_set hk hp, hs x hx]; omega
  have e2 : set (holdsOf keys entries) a (holdsOf keys (set entries p e) a) = holdsOf keys (set entries p e) := by
    funext x
    by_cases hx : x = a
    · simp [hx]
    · rw [set_other hx, holdsOf_set hk hp, hh x hx]; omega
  rwa [e1, e2] at this

/-- An entry has an agent, each once, and says what an agent's registration holds only of those it has. -/
structure Entry.Good (agents : List A) (e : Entry A I) : Prop where
  served : e.agents ≠ []
  nodup : e.agents.Nodup
  known : ∀ a ∈ e.agents, a ∈ agents
  targets : ∀ a, a ∉ e.agents → e.targets a = none

/-- The map, the counts, and `other`, what the lists and series hold: every entry is of one of `keys`, and the counts
are what the entries add up to. -/
structure Inv (keys : List κ) (agents : List A) (ids : List I) (s : State κ A I) (other : I → Int) : Prop where
  exact : Exact agents ids s (servesOf keys s.entries) (holdsOf keys s.entries) other
  covers : ∀ p e, s.entries p = some e → p ∈ keys
  entry : ∀ p e, s.entries p = some e → e.Good agents

omit [DecidableEq I] [DecidableEq κ] in
theorem servesIn_mem {e : Entry A I} {a : A} : servesIn (some e) a = if a ∈ e.agents then 1 else 0 := rfl

omit [DecidableEq I] [DecidableEq κ] in
theorem holdsIn_mem {e : Entry A I} {a : A} :
    holdsIn (some e) a = if a ∈ e.agents then (e.bytesOf a : Int) else 0 := rfl

/-- What `i` is counted for of the agents `gone` -/
def bytesFor (counted : A → Option I) (e : Entry A I) (gone : List A) (i : I) : Int :=
  (gone.map fun a => if counted a = some i then (e.bytesOf a : Int) else 0).sum

/-- The agents `gone`, released one after another, come off the path, and off the identities they count against. -/
theorem release_exact {p : κ} {held : Entry A I} {noIdentity : I} (hk : keys.Nodup) (hp : p ∈ keys)
    (hn : agents.Nodup) (hi : ids.Nodup) :
    ∀ (gone on : List A) (s : State κ A I) (_ : Exact agents ids s
        (servesOf keys (set entries p (some { held with agents := on })))
        (holdsOf keys (set entries p (some { held with agents := on }))) other),
      gone.Nodup → (∀ a ∈ gone, a ∈ on) → (∀ a ∈ on, a ∈ agents) →
      let s' := s.release held noIdentity gone
      let left : Entry A I := { held with agents := on.filter fun a => decide (a ∉ gone) }
      Exact agents ids s' (servesOf keys (set entries p (some left))) (holdsOf keys (set entries p (some left))) other ∧
        (∀ a, a ∉ gone → s'.counted a = s.counted a) ∧
        s'.total = s.total - (gone.map fun a => (held.bytesOf a : Int)).sum ∧
        ∀ i, s'.byIdentity i = s.byIdentity i - bytesFor s.counted held gone i := by
  intro gone
  induction gone with
  | nil =>
    intro on s h _ _ _
    have : (on.filter fun a => decide (a ∉ ([] : List A))) = on := by simp
    dsimp only
    rw [this]
    exact ⟨h, fun _ _ => rfl, by simp [State.release], fun _ => by simp [State.release, bytesFor]⟩
  | cons x xs ih =>
    intro on s h hnd hon hka
    obtain ⟨hx, hnd⟩ := List.nodup_cons.mp hnd
    have hxo := hon x (by simp)
    let next : Entry A I := { held with agents := on.filter fun a => decide (a ≠ x) }
    have hserves : servesOf keys (set entries p (some { held with agents := on })) x ≠ 0 := by
      intro h0
      have := zero_of_sum (fun q _ => servesIn_nonneg _ x) h0 p hp
      simp [servesIn, hxo] at this
    have hc : s.counted x ≠ none := fun e => hserves ((h.counted x).mp e)
    have step := h.path (e := some next) (a := x) (id := noIdentity) hk hp hn hi (hka x hxo)
      (fun e => absurd e hc) (by intro y hy; simp [servesIn, next, hy]) (by
        intro y hy; simp [holdsIn, next, hy, Entry.bytesOf])
    have e1 : servesIn (some next) x -
        servesIn (set entries p (some { held with agents := on }) p) x = -1 := by
      simp [servesIn, next, hxo]
    have e2 : holdsIn (some next) x -
        holdsIn (set entries p (some { held with agents := on }) p) x = -(held.bytesOf x : Int) := by
      simp [holdsIn, next, hxo, Entry.bytesOf]
    have e3 : set (set entries p (some { held with agents := on })) p (some next) = set entries p (some next) := by
      funext q; by_cases hq : q = p <;> simp [hq]
    rw [e1, e2, e3] at step
    obtain ⟨h1, h2, h3, h4⟩ := ih (on.filter fun a => decide (a ≠ x)) _ step hnd
      (fun a ha => by
        have : a ≠ x := fun e => hx (e ▸ ha)
        simp [hon a (by simp [ha]), this])
      (fun a ha => hka a (List.mem_filter.mp ha).1)
    have hcount := h.count_eq (d := -1) (held := -(held.bytesOf x : Int)) (id := noIdentity) hn (hka x hxo)
      (by
        have := servesOf_set (entries := set entries p (some { held with agents := on })) hk hp (some next) x
        have h0 := servesOf_nonneg keys (set (set entries p (some { held with agents := on })) p (some next)) x
        omega)
      (by
        have := holdsOf_set (entries := set entries p (some { held with agents := on })) hk hp (some next) x
        have h0 := holdsOf_nonneg keys (set (set entries p (some { held with agents := on })) p (some next)) x
        omega)
    have hother : ∀ a, a ≠ x → (s.count x (-1) (-(held.bytesOf x : Int)) noIdentity).counted a = s.counted a := by
      intro a ha; rw [hcount]; simp [ha]
    have hrel : s.release held noIdentity (x :: xs) =
        (s.count x (-1) (-(held.bytesOf x : Int)) noIdentity).release held noIdentity xs := rfl
    have hleft : (on.filter fun a => decide (a ≠ x)).filter (fun a => decide (a ∉ xs)) =
        on.filter fun a => decide (a ∉ x :: xs) := by
      rw [List.filter_filter]
      congr 1; funext a
      by_cases h1 : a = x <;> by_cases h2 : a ∈ xs <;> simp [h1, h2]
    dsimp only at h1 ⊢
    rw [hrel]
    refine ⟨by rw [← hleft]; exact h1, fun a ha => ?_, ?_, fun i => ?_⟩
    · simp only [List.mem_cons, not_or] at ha
      rw [h2 a ha.2, hother a ha.1]
    · rw [h3, hcount]; simp only [List.map_cons, List.sum_cons]; omega
    · have hb : bytesFor (s.count x (-1) (-(held.bytesOf x : Int)) noIdentity).counted held xs i =
          bytesFor s.counted held xs i :=
        sum_congr fun a ha => by rw [hother a fun e => hx (e ▸ ha)]
      rw [h4, hb, hcount]
      obtain ⟨j, hj⟩ := Option.ne_none_iff_exists'.mp hc
      simp only [bytesFor, hj, Option.getD_some, List.map_cons, List.sum_cons, Option.some.injEq]
      by_cases hij : i = j
      · subst hij; simp only [set_same, ite_true]; omega
      · rw [set_other hij, ite_eq_right (fun e => hij e.symm)]; omega

/-! ## A registration -/

/-- What a registration takes off the path, and what it leaves there -/
structure Registers (agents : List A) (r : Registration A I) (held : Entry A I) (gone : List A) (stored : Entry A I)
    (bytes : Nat) : Prop where
  nodup : gone.Nodup
  onPath : ∀ a ∈ gone, a ∈ held.agents
  other : r.agent ∉ gone
  good : stored.Good agents
  agents : ∀ a, a ∈ stored.agents ↔ a = r.agent ∨ (a ∈ held.agents ∧ a ∉ gone)
  bytes : stored.bytesOf r.agent = bytes
  kept : ∀ a, a ≠ r.agent → a ∈ held.agents → a ∉ gone → stored.bytesOf a = held.bytesOf a

omit [DecidableEq I] in
theorem entry_good {r : Registration A I} {held : Option (Entry A I)} (ha : r.agent ∈ agents) :
    (r.entry held).Good agents where
  served := by simp [Registration.entry]
  nodup := by simp [Registration.entry]
  known := by simp [Registration.entry, ha]
  targets := by intro a h; simp [Registration.entry] at h; simp [Registration.entry, h]

omit [DecidableEq I] in
theorem mem_dropped {r : Registration A I} {held : Entry A I} {a : A} :
    a ∈ r.dropped held ↔ a ∈ held.agents ∧ (r.gone a = true ∨ (a ≠ r.agent ∧ r.older a = true)) := by
  cases h : r.gone a <;> simp [Registration.dropped, h]

omit [DecidableEq I] in
theorem registers {r : Registration A I} {held : Entry A I} (hg : held.Good agents) (ha : r.agent ∈ agents)
    (hself : r.gone r.agent = false) (hmode : held.consolidated = r.consolidated) :
    Registers agents r held (r.displaced (some held)) (r.stored (some held)) (r.charge (some held)) := by
  cases hc : r.consolidated with
  | false =>
    have hj : r.joins (some held) = none := by simp [Registration.joins, hc]
    have hs : r.stored (some held) = r.entry (some held) := by simp [Registration.stored, hj]
    have hd : r.displaced (some held) = held.agents.filter fun a => decide (a ≠ r.agent) := by
      simp [Registration.displaced, hc]
    rw [hs, hd]
    refine ⟨hg.nodup.filter _, by simp +contextual, by simp, entry_good ha, fun a => ?_, ?_, fun a h1 h2 h3 => ?_⟩
    · by_cases h : a = r.agent <;> simp [Registration.entry, h]
    · simp [Registration.entry, Entry.bytesOf]
    · simp [h1, h2] at h3
  | true =>
    rw [hc] at hmode
    have hj : r.joins (some held) = some held := by simp [Registration.joins, hc, hmode]
    have hd : r.displaced (some held) = r.dropped held := by simp [Registration.displaced, hc]
    have hnd : (r.dropped held).Nodup := by
      refine List.nodup_append.mpr ⟨hg.nodup.filter _, hg.nodup.filter _, ?_⟩
      intro a h1 b h2 e
      subst e
      simp only [List.mem_filter] at h1 h2
      simp [h1.2] at h2
    have hot : r.agent ∉ r.dropped held := by simp [mem_dropped, hself]
    have hent : (r.entry (some held)).bytesOf r.agent = r.charge (some held) := by
      simp [Registration.entry, Entry.bytesOf]
    rw [hd]
    cases hk : r.kept held with
    | none =>
      have hs : r.stored (some held) = r.entry (some held) := by simp [Registration.stored, hj, hk]
      have hall : ∀ a ∈ held.agents, a ∈ r.dropped held := by
        intro a hm
        unfold Registration.kept at hk
        dsimp only at hk
        split at hk
        · cases hk
        · split at hk
          · next h =>
            have := List.filter_eq_nil_iff.mp h a hm
            rw [mem_dropped]
            refine ⟨hm, ?_⟩
            by_cases hga : r.gone a <;> simp [hga] at this ⊢
            exact this
          · cases hk
      rw [hs]
      refine ⟨hnd, fun a h => (mem_dropped.mp h).1, hot, entry_good ha, fun a => ?_, hent, fun a _ h2 h3 =>
        absurd (hall a h2) h3⟩
      simp only [Registration.entry, List.mem_singleton]
      exact ⟨Or.inl, fun h => h.resolve_right fun h => h.2 (hall a h.1)⟩
    | some kept =>
      have hs : r.stored (some held) = kept.joinedBy r.agent (r.entry (some held)) := by
        simp [Registration.stored, hj, hk]
      have hspec : kept.agents.Nodup ∧ (∀ a, a ∈ kept.agents ↔ a ∈ held.agents ∧ a ∉ r.dropped held) ∧
          ∀ a, kept.targets a = if a ∈ r.dropped held then none else held.targets a := by
        unfold Registration.kept at hk
        dsimp only at hk
        split at hk
        · next h => cases hk; exact ⟨hg.nodup, by simp [h], by simp [h]⟩
        · split at hk
          · cases hk
          · cases hk
            refine ⟨hg.nodup.filter _, fun a => ?_, fun a => rfl⟩
            rw [mem_dropped]
            cases hga : r.gone a <;> by_cases h : a = r.agent <;> by_cases hm : a ∈ held.agents <;> simp_all
      obtain ⟨h1, h2, h3⟩ := hspec
      have hag : ∀ a, a ∈ (kept.joinedBy r.agent (r.entry (some held))).agents ↔
          a = r.agent ∨ (a ∈ held.agents ∧ a ∉ r.dropped held) := by
        intro a
        rw [← h2]
        unfold Entry.joinedBy
        dsimp only
        split
        · next h => exact ⟨Or.inr, fun e => e.elim (fun e => e ▸ h) id⟩
        · simp [or_comm]
      have ht : ∀ a, a ≠ r.agent → (kept.joinedBy r.agent (r.entry (some held))).targets a = kept.targets a := by
        intro a h; simp [Entry.joinedBy, Registration.entry, h]
      rw [hs]
      refine ⟨hnd, fun a h => (mem_dropped.mp h).1, hot, ⟨?_, ?_, ?_, ?_⟩, hag, ?_, ?_⟩
      · exact List.ne_nil_of_mem ((hag r.agent).mpr (Or.inl rfl))
      · unfold Entry.joinedBy
        dsimp only
        split
        · exact h1
        · next h =>
          refine List.nodup_append.mpr ⟨h1, by simp, ?_⟩
          intro a h4 b h5 e
          simp only [List.mem_singleton] at h5
          exact h (h5 ▸ e ▸ h4)
      · intro a h
        exact ((hag a).mp h).elim (fun e => e ▸ ha) fun h => hg.known a h.1
      · intro a h
        rw [hag, not_or] at h
        rw [ht a h.1, h3]
        split
        · rfl
        · next hd' => exact hg.targets a fun hm => h.2 ⟨hm, hd'⟩
      · simp [Entry.joinedBy, Registration.entry, Entry.bytesOf]
      · intro a h4 _ h6
        unfold Entry.bytesOf
        rw [ht a h4, h3, ite_eq_right h6]

omit [DecidableEq I] in
theorem stored_identity {r : Registration A I} {held : Option (Entry A I)} :
    (r.stored held).identity = r.identity := by
  unfold Registration.stored; split <;> rfl

omit [DecidableEq I] [DecidableEq A] in
theorem set_self (entries : κ → Option (Entry A I)) (p : κ) : set entries p (entries p) = entries := by
  funext q; by_cases hq : q = p <;> simp [hq]

/-- An accepted registration leaves the counts exact of the map with its entry stored. It adds its bytes to those of
the identity it counts against, and to the total, and takes off what it gives back, as the budgets were asked. -/
theorem counts_exact {r : Registration A I} {p : κ} {noIdentity : I} (hk : keys.Nodup) (hp : p ∈ keys)
    (hn : agents.Nodup) (hi : ids.Nodup) (h : Inv keys agents ids s other) (ha : r.agent ∈ agents)
    (hid : r.identity ∈ ids) (hself : r.gone r.agent = false)
    (hmode : ∀ e, s.entries p = some e → e.consolidated = r.consolidated) :
    let held := s.entries p
    let after := r.counts s noIdentity held
    let identity := (s.counted r.agent).getD r.identity
    let freed := r.freed s held
    Exact agents ids after (servesOf keys (set s.entries p (some (r.stored held))))
        (holdsOf keys (set s.entries p (some (r.stored held)))) other ∧
      (r.stored held).Good agents ∧
      after.total = s.total - (freed.map (·.2)).sum + r.charge held ∧
      after.byIdentity identity =
        s.byIdentity identity - ((freed.filter fun f => f.1 = some identity).map (·.2)).sum + r.charge held := by
  dsimp only
  cases he : s.entries p with
  | none =>
    have hb : r.stored none = r.entry none := rfl
    have hbytes : (r.entry none).bytesOf r.agent = r.charge none := by simp [Registration.entry, Entry.bytesOf]
    have hx := h.exact.path (e := some (r.stored none)) (p := p) (a := r.agent) (id := r.identity) hk hp hn hi ha
      (fun _ => hid) (by intro x hx; simp [he, servesIn, hb, Registration.entry, hx])
      (by intro x hx; simp [he, holdsIn, hb, Registration.entry, hx])
    have e1 : servesIn (some (r.stored none)) r.agent - servesIn (s.entries p) r.agent = 1 := by
      simp [he, servesIn, hb, Registration.entry]
    have e2 : holdsIn (some (r.stored none)) r.agent - holdsIn (s.entries p) r.agent = (r.charge none : Int) := by
      rw [he, hb, holdsIn_mem, hbytes]; simp [holdsIn, Registration.entry]
    rw [e1, e2] at hx
    have hc : r.counts s noIdentity none = s.count r.agent 1 (r.charge none) r.identity := by
      simp [Registration.counts, stored_identity]
    have hq := h.exact.count_eq (a := r.agent) (d := 1) (held := (r.charge none : Int)) (id := r.identity) hn ha
      (by have := h.exact.serves_nonneg r.agent; omega) (by have := h.exact.holds_nonneg r.agent; omega)
    rw [hc]
    refine ⟨hx, by rw [hb]; exact entry_good ha, ?_, ?_⟩
    · rw [hq]; simp [Registration.freed]
    · rw [hq]; simp [Registration.freed]
  | some held =>
    have hg := h.entry p held he
    have R := registers (r := r) hg ha hself (hmode held he)
    generalize hgone : r.displaced (some held) = gone at R
    generalize hst : r.stored (some held) = stored at R
    have hset : set s.entries p (some { held with agents := held.agents }) = s.entries := by
      rw [show some { held with agents := held.agents } = s.entries p by rw [he], set_self]
    obtain ⟨x1, x2, x3, x4⟩ := release_exact (held := held) (noIdentity := noIdentity) (entries := s.entries)
      (other := other) (p := p) hk hp hn hi gone held.agents s (by rw [hset]; exact h.exact) R.nodup R.onPath hg.known
    generalize hrel : s.release held noIdentity gone = released at x1 x2 x3 x4
    let left : Entry A I := { held with agents := held.agents.filter fun a => decide (a ∉ gone) }
    have hleft : ∀ x, x ∈ left.agents ↔ x ∈ held.agents ∧ x ∉ gone := by intro x; simp [left]
    have hx := x1.path (e := some stored) (p := p) (a := r.agent) (id := r.identity) hk hp hn hi ha (fun _ => hid)
      (by
        intro x hx
        rw [set_same]
        have h1 := R.agents x
        have h2 := hleft x
        rw [servesIn_mem, servesIn_mem]
        by_cases hm : x ∈ held.agents ∧ x ∉ gone
        · rw [ite_eq_left (h1.mpr (Or.inr hm)), ite_eq_left (h2.mpr hm)]
        · rw [ite_eq_right (fun e => hm ((h1.mp e).resolve_left hx)), ite_eq_right (fun e => hm (h2.mp e))])
      (by
        intro x hx
        rw [set_same]
        have h1 := R.agents x
        have h2 := hleft x
        rw [holdsIn_mem, holdsIn_mem]
        by_cases hm : x ∈ held.agents ∧ x ∉ gone
        · rw [ite_eq_left (h1.mpr (Or.inr hm)), ite_eq_left (h2.mpr hm), R.kept x hx hm.1 hm.2]; rfl
        · rw [ite_eq_right (fun e => hm ((h1.mp e).resolve_left hx)), ite_eq_right (fun e => hm (h2.mp e))])
    have hself' : r.agent ∈ left.agents ↔ r.agent ∈ held.agents := by
      rw [hleft]; exact ⟨And.left, fun e => ⟨e, R.other⟩⟩
    have hold : (if r.agent ∈ held.agents then (held.bytesOf r.agent : Int) else 0) = held.bytesOf r.agent := by
      split
      · rfl
      · next hm => simp [Entry.bytesOf, hg.targets _ hm]
    have e1 : servesIn (some stored) r.agent - servesIn (some left) r.agent =
        if r.agent ∈ held.agents then 0 else 1 := by
      rw [servesIn_mem, servesIn_mem, ite_eq_left ((R.agents _).mpr (Or.inl rfl))]
      by_cases hm : r.agent ∈ held.agents
      · rw [ite_eq_left (hself'.mpr hm), ite_eq_left hm]; rfl
      · rw [ite_eq_right (fun e => hm (hself'.mp e)), ite_eq_right hm]; rfl
    have e2 : holdsIn (some stored) r.agent - holdsIn (some left) r.agent =
        (r.charge (some held) : Int) - held.bytesOf r.agent := by
      rw [holdsIn_mem, holdsIn_mem, ite_eq_left ((R.agents _).mpr (Or.inl rfl)), R.bytes]
      have : (if r.agent ∈ left.agents then (left.bytesOf r.agent : Int) else 0) = held.bytesOf r.agent := by
        rw [← hold]
        by_cases hm : r.agent ∈ held.agents
        · rw [ite_eq_left (hself'.mpr hm), ite_eq_left hm]; rfl
        · rw [ite_eq_right (fun e => hm (hself'.mp e)), ite_eq_right hm]
      rw [this]
    have e3 : set (set s.entries p (some left)) p (some stored) = set s.entries p (some stored) := by
      funext q; by_cases hq : q = p <;> simp [hq]
    have hc : r.counts s noIdentity (some held) = released.count r.agent (if r.agent ∈ held.agents then 0 else 1)
        ((r.charge (some held) : Int) - held.bytesOf r.agent) r.identity := by
      simp [Registration.counts, stored_identity, hgone, hrel]
    have hd0 := servesOf_nonneg keys (set (set s.entries p (some left)) p (some stored)) r.agent
    have hh0 := holdsOf_nonneg keys (set (set s.entries p (some left)) p (some stored)) r.agent
    rw [servesOf_set hk hp, set_same, e1] at hd0
    rw [holdsOf_set hk hp, set_same, e2] at hh0
    have hq := x1.count_eq (id := r.identity) hn ha hd0 hh0
    rw [set_same, e1, e2, e3] at hx
    rw [hc]
    have hkey : released.counted r.agent = s.counted r.agent := x2 _ R.other
    have hmem : ∀ x ∈ held.agents, (!r.consolidated || (decide (x = r.agent) || decide (x ∈ r.dropped held))) =
        (decide (x = r.agent) || decide (x ∈ gone)) := by
      intro x hm
      rw [← hgone]
      cases hco : r.consolidated <;> by_cases hx : x = r.agent <;> simp [Registration.displaced, hco, hx, hm]
    have hfreed : ∀ f : A → Int,
        ((held.agents.filter fun x => !r.consolidated || (decide (x = r.agent) || decide (x ∈ r.dropped held))).map
          f).sum = (gone.map f).sum + if r.agent ∈ held.agents then f r.agent else 0 := by
      intro f
      have h1 : (gone.map f).sum = ((held.agents.filter fun x => decide (x ∈ gone)).map f).sum := by
        refine sum_perm (List.Perm.map f ?_)
        refine (List.perm_ext_iff_of_nodup R.nodup (hg.nodup.filter _)).mpr fun x => ?_
        simpa using R.onPath x
      rw [List.filter_congr hmem, h1, sum_filter, sum_filter, ← sum_single hg.nodup, ← sum_add]
      refine sum_congr fun x _ => ?_
      by_cases hx : x = r.agent
      · subst hx; simp [R.other]
      · simp [hx]
    refine ⟨hx, R.good, ?_, ?_⟩
    · rw [hq]
      dsimp only
      rw [x3]
      simp only [Registration.freed, List.map_map]
      have := hfreed fun x => (held.bytesOf x : Int)
      rw [hold] at this
      simp only [Function.comp_def]
      rw [this]; omega
    · rw [hq, hkey]
      dsimp only
      rw [set_same, x4]
      generalize hid' : (s.counted r.agent).getD r.identity = identity
      have := hfreed fun x => if s.counted x = some identity then (held.bytesOf x : Int) else 0
      have hown : (if r.agent ∈ held.agents then
          (if s.counted r.agent = some identity then (held.bytesOf r.agent : Int) else 0) else 0) =
          held.bytesOf r.agent := by
        rw [← hold]
        by_cases hm : r.agent ∈ held.agents
        · have hne : s.counted r.agent ≠ none := by
            intro e
            have := zero_of_sum (fun q _ => servesIn_nonneg _ r.agent) ((h.exact.counted r.agent).mp e) p hp
            simp [he, servesIn, hm] at this
          obtain ⟨j, hj⟩ := Option.ne_none_iff_exists'.mp hne
          rw [hj] at hid'
          simp only [Option.getD_some] at hid'
          simp [hm, hj, hid']
        · simp [hm]
      rw [hown] at this
      have hf : (((r.freed s (some held)).filter fun f => f.1 = some identity).map (·.2)).sum =
          ((held.agents.filter fun x => !r.consolidated || (decide (x = r.agent) || decide (x ∈ r.dropped held))).map
            fun x => if s.counted x = some identity then (held.bytesOf x : Int) else 0).sum := by
        simp only [Registration.freed, List.filter_map, List.map_map]
        rw [sum_filter]
        exact sum_congr fun x _ => by simp [Function.comp]
      rw [hf, this]
      unfold bytesFor
      omega

/-! ## The operations -/

omit [DecidableEq κ] in
theorem empty_inv (agents : List A) (ids : List I) :
    Inv keys agents ids (State.empty : State κ A I) (fun _ => 0) where
  exact :=
    { agentCounts := fun a => (sum_zero fun _ _ => rfl).symm
      counted := fun a => ⟨fun _ => sum_zero fun _ _ => rfl, fun _ => rfl⟩
      identityCounts := fun i => (sum_zero fun a _ => by simp [State.empty]).symm
      byIdentity := fun i => by
        have : share agents (State.empty : State κ A I).counted
            (holdsOf keys (State.empty : State κ A I).entries) i = 0 :=
          sum_zero fun a _ => by simp [State.empty]
        rw [this]; rfl
      total := (sum_zero fun _ _ => rfl).symm
      serves_nonneg := servesOf_nonneg keys _
      holds_nonneg := holdsOf_nonneg keys _
      holds_none := fun _ => holdsOf_none
      other_nonneg := fun _ => Int.le_refl 0
      ids := by intro a i h; cases h }
  covers := by intro p e h; cases h
  entry := by intro p e h; cases h

/-- A path's new entry, or none, and the counts to match -/
theorem Inv.store {after : State κ A I} {p : κ} {e : Option (Entry A I)} (h : Inv keys agents ids s other)
    (hp : p ∈ keys)
    (hx : Exact agents ids after (servesOf keys (set s.entries p e)) (holdsOf keys (set s.entries p e)) other)
    (hg : ∀ e', e = some e' → e'.Good agents) :
    Inv keys agents ids { after with entries := set s.entries p e } other where
  exact := { hx with }
  covers q e' he := by
    by_cases hq : q = p
    · exact hq ▸ hp
    · exact h.covers q e' (by simpa [hq] using he)
  entry q e' he := by
    by_cases hq : q = p
    · subst hq; exact hg e' (by simpa using he)
    · exact h.entry q e' (by simpa [hq] using he)

omit [DecidableEq κ] in
theorem accepted {max : Budgets} {r : Registration A I} {held : Option (Entry A I)}
    (h : r.isRefused s max held = false) :
    r.gone r.agent = false ∧ (∀ e, held = some e → e.consolidated = r.consolidated) ∧
      r.pastBudget s max held = false := by
  simp only [Registration.isRefused, Bool.or_eq_false_iff] at h
  refine ⟨h.1.1.2, ?_, h.2⟩
  rintro e rfl
  simpa using h.1.2

omit [DecidableEq I] in
theorem without_spec {e : Entry A I} {a : A} (hg : e.Good agents) :
    (∀ e', e.without a = some e' → e'.Good agents) ∧ servesIn (e.without a) a = 0 ∧
      holdsIn (e.without a) a = 0 ∧
      ∀ x, x ≠ a → servesIn (e.without a) x = servesIn (some e) x ∧ holdsIn (e.without a) x = holdsIn (some e) x := by
  unfold Entry.without
  dsimp only
  split
  · next h =>
    have hall := List.filter_eq_nil_iff.mp h
    refine ⟨by simp, rfl, rfl, fun x hx => ?_⟩
    have : x ∉ e.agents := fun hm => by simpa [hx] using hall x hm
    simp [servesIn, holdsIn, this]
  · next h =>
    refine ⟨?_, by simp [servesIn], by simp [holdsIn], fun x hx => ?_⟩
    · rintro e' ⟨⟩
      refine ⟨h, hg.nodup.filter _, fun x hm => hg.known x (List.mem_filter.mp hm).1, fun x hm => ?_⟩
      dsimp only at hm ⊢
      by_cases hx : x = a
      · simp [hx]
      · rw [ite_eq_right hx]
        exact hg.targets x (by simpa [hx] using hm)
    · simp [servesIn, holdsIn, hx, Entry.bytesOf]

theorem removePath_inv {p : κ} {a : A} {noIdentity : I} (hk : keys.Nodup) (hn : agents.Nodup) (hi : ids.Nodup)
    (h : Inv keys agents ids s other) : Inv keys agents ids (removePath noIdentity s p a) other := by
  unfold removePath
  cases he : s.entries p with
  | none => exact h
  | some e =>
    dsimp only
    split
    · next hm =>
      have hp := h.covers p e he
      have hg := h.entry p e he
      obtain ⟨g1, g2, g3, g4⟩ := without_spec (a := a) hg
      have hx := h.exact.path (e := e.without a) (id := noIdentity) hk hp hn hi (hg.known a hm)
        (fun hc => by
          have := zero_of_sum (fun q _ => servesIn_nonneg _ a) ((h.exact.counted a).mp hc) p hp
          simp [he, servesIn, hm] at this)
        (fun x hx => by rw [he]; exact (g4 x hx).1) (fun x hx => by rw [he]; exact (g4 x hx).2)
      have e1 : servesIn (e.without a) a - servesIn (s.entries p) a = -1 := by
        rw [g2, he, servesIn_mem, ite_eq_left hm]; rfl
      have e2 : holdsIn (e.without a) a - holdsIn (s.entries p) a = -(e.bytesOf a : Int) := by
        rw [g3, he, holdsIn_mem, ite_eq_left hm]; omega
      rw [e1, e2] at hx
      have hents : (s.count a (-1) (-(e.bytesOf a : Int)) noIdentity).entries = s.entries := by
        unfold State.count State.change; dsimp only; split <;> split <;> rfl
      rw [hents]
      exact h.store hp hx g1
    · exact h

omit [DecidableEq I] in
/-- The sweep's drops, one after another, of the paths of `ks` the agent served in `entries` -/
theorem drops_eq (entries : κ → Option (Entry A I)) (a : A) : ∀ (ks : List κ) (s : State κ A I),
    (ks.filterMap fun p => (entries p).bind fun e => if a ∈ e.agents then some (p, e) else none).foldl
        (fun s pe => { s with entries := set s.entries pe.1 (pe.2.without a) }) s =
      { s with entries := fun p => if p ∈ ks ∧ servesIn (entries p) a = 1 then (entries p).bind (·.without a)
          else s.entries p } := by
  intro ks
  induction ks with
  | nil => intro s; simp
  | cons k ks ih =>
    intro s
    cases hf : (entries k).bind fun e => if a ∈ e.agents then some (k, e) else none with
    | none =>
      rw [List.filterMap_cons, hf]
      dsimp only
      rw [ih]
      congr 1; funext p
      by_cases hpk : p = k
      · subst hpk
        have : servesIn (entries p) a ≠ 1 := by
          unfold servesIn
          cases he : entries p with
          | none => simp
          | some e => simp only [he, Option.bind_some] at hf; split at hf <;> simp_all
        simp [this]
      · simp [hpk]
    | some pe =>
      obtain ⟨e, he, hpe⟩ := Option.bind_eq_some_iff.mp hf
      split at hpe
      · next hm =>
        cases hpe
        rw [List.filterMap_cons, hf]
        dsimp only
        rw [List.foldl_cons, ih]
        dsimp only
        congr 1; funext p
        by_cases hpk : p = k
        · subst hpk; simp [he, servesIn, hm]
        · simp [hpk]
      · cases hpe

omit [DecidableEq κ] [DecidableEq I] in
/-- What the paths swept held of the agent's is all it held. -/
theorem swept_bytes (s : State κ A I) (a : A) :
    ((servedBy keys s a).map fun pe => (pe.2.bytesOf a : Int)).sum = holdsOf keys s.entries a := by
  unfold servedBy holdsOf
  have : ∀ ks : List κ, ((ks.filterMap fun p => (s.entries p).bind fun e =>
      if a ∈ e.agents then some (p, e) else none).map fun pe => (pe.2.bytesOf a : Int)).sum =
        (ks.map fun p => holdsIn (s.entries p) a).sum := by
    intro ks
    induction ks with
    | nil => rfl
    | cons k ks ih =>
      cases he : s.entries k with
      | none => simp [he, ih, holdsIn]
      | some e => by_cases hm : a ∈ e.agents <;> simp [he, hm, ih, holdsIn]
  exact this keys

theorem sweep_inv {a : A} {noIdentity : I} (hn : agents.Nodup) (hi : ids.Nodup)
    (h : Inv keys agents ids s other) :
    Inv keys agents ids (sweep keys noIdentity s a) other ∧
      ∀ p e, (sweep keys noIdentity s a).entries p = some e → a ∉ e.agents := by
  have hcount := h.exact.agentCounts a
  have hnn := h.exact.serves_nonneg a
  have hserved : ∀ p e, s.entries p = some e → a ∈ e.agents → 0 < servesOf keys s.entries a := by
    intro p e he hm
    have : servesOf keys s.entries a ≠ 0 := fun h0 => by
      have := zero_of_sum (fun q _ => servesIn_nonneg _ a) h0 p (h.covers p e he)
      simp [he, servesIn, hm] at this
    omega
  unfold sweep
  by_cases h0 : s.agentCounts a = 0
  · simp only [h0, ite_true, List.foldl_nil, gt_iff_lt, Int.lt_irrefl, ite_false]
    refine ⟨h, fun p e he hm => ?_⟩
    have := hserved p e he hm
    omega
  · have hpos : s.agentCounts a > 0 := by omega
    simp only [h0, ite_false, hpos, ite_true]
    rw [swept_bytes s a]
    unfold servedBy
    rw [drops_eq]
    generalize hE : (fun p => if p ∈ keys ∧ servesIn (s.entries p) a = 1 then (s.entries p).bind (·.without a)
      else s.entries p) = swept
    have hsw : ∀ p, (∀ e, swept p = some e → e.Good agents ∧ p ∈ keys) ∧ servesIn (swept p) a = 0 ∧
        holdsIn (swept p) a = 0 ∧
        ∀ x, x ≠ a → servesIn (swept p) x = servesIn (s.entries p) x ∧
          holdsIn (swept p) x = holdsIn (s.entries p) x := by
      intro p
      rw [← hE]
      dsimp only
      cases he : s.entries p with
      | none => simp [servesIn, holdsIn]
      | some e =>
        have hg := h.entry p e he
        have hp := h.covers p e he
        by_cases hm : a ∈ e.agents
        · obtain ⟨g1, g2, g3, g4⟩ := without_spec (a := a) hg
          simp only [hp, servesIn_mem, hm, ite_true, and_self, Option.bind_some]
          exact ⟨fun e' he' => ⟨g1 e' he', trivial⟩, g2, g3, g4⟩
        · simp only [hp, servesIn_mem, hm, ite_false, holdsIn_mem]
          refine ⟨?_, by simp [servesIn, hm], by simp [holdsIn, hm], fun x _ => by simp [servesIn, holdsIn]⟩
          rintro e' h'
          simp at h'
          exact ⟨h' ▸ hg, trivial⟩
    have e1 : set (servesOf keys s.entries) a (servesOf keys s.entries a + -s.agentCounts a) = servesOf keys swept := by
      funext x
      by_cases hx : x = a
      · subst hx
        have : servesOf keys swept x = 0 := sum_zero fun p _ => (hsw p).2.1
        rw [set_same, this]; omega
      · rw [set_other hx]
        exact sum_congr fun p _ => ((hsw p).2.2.2 x hx).1.symm
    have e2 : set (holdsOf keys s.entries) a (holdsOf keys s.entries a + -holdsOf keys s.entries a) =
        holdsOf keys swept := by
      funext x
      by_cases hx : x = a
      · subst hx
        have : holdsOf keys swept x = 0 := sum_zero fun p _ => (hsw p).2.2.1
        rw [set_same, this]; omega
      · rw [set_other hx]
        exact sum_congr fun p _ => ((hsw p).2.2.2 x hx).2.symm
    have hne : s.counted a ≠ none := fun e => by have := (h.exact.counted a).mp e; omega
    obtain ⟨j, hj⟩ := Option.ne_none_iff_exists'.mp hne
    have ha : a ∈ agents := by
      refine Classical.byContradiction fun hna => ?_
      have : servesOf keys s.entries a = 0 := by
        refine sum_zero fun p _ => ?_
        cases he : s.entries p with
        | none => rfl
        | some e =>
          have hm : a ∉ e.agents := fun hm => hna ((h.entry p e he).known a hm)
          simp [servesIn, hm]
      omega
    have hx := h.exact.count (a := a) (d := -s.agentCounts a) (held := -holdsOf keys s.entries a)
      (id := noIdentity) hn hi ha (by rw [hj]; exact h.exact.ids a j hj) (by omega) (by omega) (by omega)
    rw [e1, e2] at hx
    have hents : ∀ s' : State κ A I, (s'.count a (-s.agentCounts a) (-holdsOf keys s.entries a) noIdentity) =
        { s'.count a (-s.agentCounts a) (-holdsOf keys s.entries a) noIdentity with entries := s'.entries } := by
      intro s'; unfold State.count State.change; dsimp only; split <;> split <;> rfl
    have hcong : ({ s with entries := swept } : State κ A I).count a (-s.agentCounts a) (-holdsOf keys s.entries a)
        noIdentity = { s.count a (-s.agentCounts a) (-holdsOf keys s.entries a) noIdentity with entries := swept } := by
      unfold State.count State.change; dsimp only; split <;> split <;> rfl
    rw [hcong]
    refine ⟨⟨{ hx with }, fun p e he => ((hsw p).1 e he).2, fun p e he => ((hsw p).1 e he).1⟩, fun p e he hm => ?_⟩
    have := (hsw p).2.1
    rw [show swept p = some e from he, servesIn_mem, ite_eq_left hm] at this
    omega

theorem register_inv {max : Budgets} {r : Registration A I} {p : κ} {noIdentity : I} (hk : keys.Nodup)
    (hp : p ∈ keys) (hn : agents.Nodup) (hi : ids.Nodup) (h : Inv keys agents ids s other) (ha : r.agent ∈ agents)
    (hid : r.identity ∈ ids) : Inv keys agents ids (register max noIdentity s p r) other := by
  unfold register
  dsimp only
  split
  · exact h
  · next hr =>
    obtain ⟨h1, h2, -⟩ := accepted (by simpa using hr)
    obtain ⟨hx, hg, -, -⟩ := counts_exact (noIdentity := noIdentity) hk hp hn hi h ha hid h1 h2
    have hents : (r.counts s noIdentity (s.entries p)).entries = s.entries := by
      have hc : ∀ (s' : State κ A I) a d b i, (s'.count a d b i).entries = s'.entries := by
        intro s' a d b i; unfold State.count State.change; dsimp only; split <;> split <;> rfl
      have hrel : ∀ (l : List A) (e : Entry A I) (s' : State κ A I),
          (s'.release e noIdentity l).entries = s'.entries := by
        intro l e
        induction l with
        | nil => intro s'; rfl
        | cons x xs ih => intro s'; exact (ih _).trans (hc _ _ _ _ _)
      unfold Registration.counts
      dsimp only
      rw [hc]
      split
      · exact hrel _ _ _
      · rfl
    rw [hents]
    exact h.store hp hx fun e' he => by cases he; exact hg

/-! ## The theorems -/

/-- The proxy's path map and its counts, after any registrations, unregistrations, and disconnects, of the paths
`keys` by the agents `agents` under the identities `ids`, and any changes to what the lists and series hold, `other` -/
inductive Reach (keys : List κ) (agents : List A) (ids : List I) (max : Budgets) (noIdentity : I) :
    State κ A I → (I → Int) → Prop where
  | empty : Reach keys agents ids max noIdentity State.empty (fun _ => 0)
  | register {s : State κ A I} {other : I → Int} (path : κ) (r : Registration A I) :
    Reach keys agents ids max noIdentity s other → path ∈ keys → r.agent ∈ agents → r.identity ∈ ids →
      Reach keys agents ids max noIdentity (step keys max noIdentity s (.register path r)) other
  | removePath {s : State κ A I} {other : I → Int} (path : κ) (agent : A) :
    Reach keys agents ids max noIdentity s other →
      Reach keys agents ids max noIdentity (step keys max noIdentity s (.removePath path agent)) other
  | sweep {s : State κ A I} {other : I → Int} (agent : A) :
    Reach keys agents ids max noIdentity s other →
      Reach keys agents ids max noIdentity (step keys max noIdentity s (.sweep agent)) other
  | other {s : State κ A I} {other : I → Int} (i : I) (delta : Int) :
    Reach keys agents ids max noIdentity s other → i ∈ ids → 0 ≤ other i + delta →
      Reach keys agents ids max noIdentity (step keys max noIdentity s (.other i delta))
        (set other i (other i + delta))

/-- Whatever comes, every count and charge is what the map's entries say: an agent's count is the number of paths it
serves; an identity's, the paths its agents serve, and its bytes, what their registrations hold and what its lists and
series do; and the total, what every identity's bytes add up to. -/
theorem reach_inv {max : Budgets} {noIdentity : I} (hk : keys.Nodup) (hn : agents.Nodup) (hi : ids.Nodup)
    (h : Reach keys agents ids max noIdentity s other) : Inv keys agents ids s other := by
  induction h with
  | empty => exact empty_inv agents ids
  | register path r _ hp ha hid ih => exact register_inv hk hp hn hi ih ha hid
  | removePath path agent _ ih => exact removePath_inv hk hn hi ih
  | sweep agent _ ih => exact (sweep_inv hn hi ih).1
  | other i delta _ hid h0 ih =>
    have hents : ∀ s' : State κ A I, (s'.change i delta).entries = s'.entries := by
      intro s'; unfold State.change; split <;> rfl
    exact ⟨by simp only [step, hents]; exact ih.exact.change hi hid h0,
      fun p e he => ih.covers p e (by simpa [step, hents] using he),
      fun p e he => ih.entry p e (by simpa [step, hents] using he)⟩

omit [DecidableEq κ] in
/-- With no path left and nothing in the lists and series, nothing is counted: nothing charged is kept for good. -/
theorem nothing_left (h : Inv keys agents ids s other) (hnone : ∀ p, s.entries p = none)
    (h0 : ∀ i, other i = 0) :
    (∀ a, s.agentCounts a = 0) ∧ (∀ i, s.identityCounts i = 0) ∧ (∀ i, s.byIdentity i = 0) ∧ s.total = 0 := by
  have hs : ∀ a, servesOf keys s.entries a = 0 := fun a => sum_zero fun p _ => by rw [hnone p]; rfl
  have hc : ∀ (f : A → Int) i, share agents s.counted f i = 0 := fun f i =>
    sum_zero fun a _ => by rw [(h.exact.counted a).mpr (hs a)]; simp
  have hb : ∀ i, s.byIdentity i = 0 := fun i => by rw [h.exact.byIdentity, hc, h0]; rfl
  exact ⟨fun a => by rw [h.exact.agentCounts, hs], fun i => by rw [h.exact.identityCounts, hc], hb,
    by rw [h.exact.total]; exact sum_zero fun i _ => hb i⟩

/-- A registration the path budgets let through leaves the identity it counts against, where its budget is checked,
and every identity together, within them: what they were asked of is what it's charged, whatever it takes off the
path. -/
theorem register_within {max : Budgets} {r : Registration A I} {p : κ} {noIdentity : I} (hk : keys.Nodup)
    (hp : p ∈ keys) (hn : agents.Nodup) (hi : ids.Nodup) (h : Inv keys agents ids s other) (ha : r.agent ∈ agents)
    (hid : r.identity ∈ ids) (hr : r.isRefused s max (s.entries p) = false) :
    let after := register max noIdentity s p r
    after.total ≤ max.total ∧
      (max.perIdentity < max.total →
        after.byIdentity ((s.counted r.agent).getD r.identity) ≤ max.perIdentity) := by
  obtain ⟨h1, h2, h3⟩ := accepted hr
  obtain ⟨-, -, ht, hb⟩ := counts_exact (noIdentity := noIdentity) hk hp hn hi h ha hid h1 h2
  simp only [register, hr, Bool.false_eq_true, ite_false]
  simp only [Registration.pastBudget, State.full, Bool.or_eq_false_iff, Bool.and_eq_false_iff,
    decide_eq_false_iff_not] at h3
  rw [ht, hb]
  exact ⟨by omega, fun hlt => by have := h3.1; omega⟩

end PathLedger

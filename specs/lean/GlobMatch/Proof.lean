import GlobMatch.Model

/-!
# The matcher is correct, and finishes in (|text| + 1)·(|glob| + 1) passes

Two theorems about the model of `AgentAuthManager.globMatches`:

* `globMatches_iff`: it returns true exactly when the glob matches the text by the rules of `GlobMatch.Spec`, for every
  glob and text, not only the short ones `AgentAuthManagerTest` compares with the regex it replaced.
* `run_finishes`: its loop's body runs at most (|text| + 1)·(|glob| + 1) times, so its work is linear in the path for a
  given glob, where the regex's backtracking took about 9 seconds for `*_*_*_*_metrics` on a 512-character path
  (October #22).

The argument the KDoc gives is the invariant `Inv`: once the loop has passed a `*`, nothing before it needs another
look, since the glob matches the text exactly when the glob from its last `*` matches the text from where that star's
run ends (`starEnd`). A backtrack gives that star one more character, and the characters between the star and `g` have
matched the text's between `starEnd` and `t` one for one, with no `*` among them (`LitAt`). For the step count,
`starEnd` never falls and each backtrack raises it, and between backtracks `g` only rises (`measure`).

Both hold over any alphabet, `star` and `quest` being its `*` and `?` (`globMatchesOver_iff`), as `Model.lean` says.
-/

namespace GlobMatch

variable {α : Type} [DecidableEq α] {star quest : α}

/-- `Glob g t`: glob `g` matches all of text `t`. -/
local notation "Glob" => GlobOver star quest

/-! ## The rules, read off a glob's first character -/

theorem glob_nil_left {t : List α} : Glob [] t ↔ t = [] := by
  constructor
  · intro h; cases h; rfl
  · rintro rfl; exact .nil

theorem glob_star_iff {g t : List α} :
    Glob (star :: g) t ↔ Glob g t ∨ ∃ c t', t = c :: t' ∧ Glob (star :: g) t' := by
  constructor
  · intro h
    cases h with
    | starNone h => exact .inl h
    | starMore h => exact .inr ⟨_, _, rfl, h⟩
    | one hp => exact absurd rfl hp
  · rintro (h | ⟨c, t', rfl, h⟩)
    · exact .starNone h
    · exact .starMore h

theorem glob_char_iff {p : α} {g t : List α} (hp : p ≠ star) :
    Glob (p :: g) t ↔ ∃ c t', t = c :: t' ∧ charMatchesOver quest p c = true ∧ Glob g t' := by
  constructor
  · intro h
    cases h with
    | starNone => exact absurd rfl hp
    | starMore => exact absurd rfl hp
    | one _ hm h => exact ⟨_, _, rfl, hm, h⟩
  · rintro ⟨c, t', rfl, hm, h⟩
    exact .one hp hm h

/-- The empty text is matched by a glob of stars alone. -/
theorem glob_nil_right {g : List α} : Glob g [] ↔ g.all (· == star) = true := by
  induction g with
  | nil => simp [GlobOver.nil]
  | cons p g ih =>
    by_cases hp : p = star
    · subst hp
      rw [glob_star_iff]
      simp [ih]
    · rw [glob_char_iff hp]
      simp [hp]

/-- A `*` can take more of the text's start: what it matches, it matches with more characters before it. -/
theorem glob_star_absorb {g : List α} (pre : List α) {t : List α} (h : Glob (star :: g) t) :
    Glob (star :: g) (pre ++ t) := by
  induction pre with
  | nil => exact h
  | cons c pre ih => exact .starMore ih

/-- Whatever a glob starting with `*` matches, the rest of the glob matches a suffix of. -/
theorem glob_star_elim {g t : List α} (h : Glob (star :: g) t) : ∃ k, Glob g (t.drop k) := by
  induction t with
  | nil =>
    rcases glob_star_iff.mp h with h | ⟨_, _, h, _⟩
    · exact ⟨0, h⟩
    · cases h
  | cons c t ih =>
    rcases glob_star_iff.mp h with h | ⟨_, _, he, h⟩
    · exact ⟨0, h⟩
    · cases he
      obtain ⟨k, hk⟩ := ih h
      exact ⟨k + 1, hk⟩

section Lemmas

variable {G T : List α}

omit [DecidableEq α] in
theorem drop_of_getElem? {l : List α} {i : Nat} {x : α} (h : l[i]? = some x) :
    l.drop i = x :: l.drop (i + 1) := by
  obtain ⟨hi, rfl⟩ := List.getElem?_eq_some_iff.mp h
  exact List.drop_eq_getElem_cons hi

omit [DecidableEq α] in
theorem lt_of_getElem? {l : List α} {i : Nat} {x : α} (h : l[i]? = some x) : i < l.length :=
  (List.getElem?_eq_some_iff.mp h).1

/-- The glob's `len` characters from `a` match the text's from `b` one for one, and none of them is a `*`. -/
def LitAt (star quest : α) (G T : List α) (a b len : Nat) : Prop :=
  ∀ i < len, ∃ p c, G[a + i]? = some p ∧ T[b + i]? = some c ∧ p ≠ star ∧ charMatchesOver quest p c = true

theorem LitAt.zero {a b : Nat} : LitAt star quest G T a b 0 := fun i hi => absurd hi (Nat.not_lt_zero i)

theorem LitAt.tail {a b len : Nat} (h : LitAt star quest G T a b (len + 1)) :
    LitAt star quest G T (a + 1) (b + 1) len := by
  intro i hi
  obtain ⟨p, c, hp, hc, hne, hm⟩ := h (i + 1) (by omega)
  refine ⟨p, c, ?_, ?_, hne, hm⟩
  · rw [show a + 1 + i = a + (i + 1) by omega]; exact hp
  · rw [show b + 1 + i = b + (i + 1) by omega]; exact hc

theorem LitAt.head {a b len : Nat} (h : LitAt star quest G T a b (len + 1)) :
    ∃ p c, G[a]? = some p ∧ T[b]? = some c ∧ p ≠ star ∧ charMatchesOver quest p c = true := by
  simpa using h 0 (by omega)

theorem LitAt.snoc {a b len : Nat} {p c : α} (h : LitAt star quest G T a b len) (hp : G[a + len]? = some p)
    (hc : T[b + len]? = some c) (hne : p ≠ star) (hm : charMatchesOver quest p c = true) :
    LitAt star quest G T a b (len + 1) := by
  intro i hi
  by_cases hlt : i < len
  · exact h i hlt
  · obtain rfl : i = len := by omega
    exact ⟨p, c, hp, hc, hne, hm⟩

/-- A run of the glob with no `*` takes exactly as many of the text's characters. -/
theorem glob_drop_lit {a b len : Nat} {w : List α} (h : LitAt star quest G T a b len) (hg : Glob (G.drop a) w) :
    Glob (G.drop (a + len)) (w.drop len) := by
  induction len generalizing a b w with
  | zero => simpa using hg
  | succ len ih =>
    obtain ⟨p, c, hp, _, hne, _⟩ := h.head
    rw [drop_of_getElem? hp, glob_char_iff hne] at hg
    obtain ⟨c', w', rfl, _, hg⟩ := hg
    rw [show a + (len + 1) = a + 1 + len by omega]
    simpa using ih h.tail hg

/-- A run of the glob that matched the text one for one leaves the rest of each to match. -/
theorem glob_of_lit {a b len : Nat} (h : LitAt star quest G T a b len)
    (hg : Glob (G.drop (a + len)) (T.drop (b + len))) : Glob (G.drop a) (T.drop b) := by
  induction len generalizing a b with
  | zero => simpa using hg
  | succ len ih =>
    obtain ⟨p, c, hp, hc, hne, hm⟩ := h.head
    rw [drop_of_getElem? hp, drop_of_getElem? hc]
    refine .one hne hm (ih h.tail ?_)
    rw [show a + 1 + len = a + (len + 1) by omega, show b + 1 + len = b + (len + 1) by omega]
    exact hg

/-- A `*` at glob index `g` that matches the text from `j` matches it from any earlier `i` too. -/
theorem glob_star_drop {g i j : Nat} (hs : G[g]? = some star) (hij : i ≤ j) (h : Glob (G.drop g) (T.drop j)) :
    Glob (G.drop g) (T.drop i) := by
  rw [drop_of_getElem? hs] at h ⊢
  obtain ⟨pre, e⟩ := List.drop_suffix_drop_left T hij
  exact e ▸ glob_star_absorb pre h

/-- The attempt at `g` and `t` fails: the text has a character at `t`, and the glob has none at `g`, or one that isn't
a `*` and doesn't match it. -/
theorem attempt_fails {g t : Nat} {c : α} (hc : T[t]? = some c)
    (hg : G[g]? = none ∨ ∃ p, G[g]? = some p ∧ p ≠ star ∧ charMatchesOver quest p c = false) :
    ¬ Glob (G.drop g) (T.drop t) := by
  rw [drop_of_getElem? hc]
  rcases hg with hg | ⟨p, hp, hne, hm⟩
  · simp [List.drop_eq_nil_of_le (List.getElem?_eq_none_iff.mp hg), glob_nil_left]
  · simp [drop_of_getElem? hp, glob_char_iff hne, hm]

/-- Past a `*` at `st`: whatever the glob from the star matches from `starEnd`, the glob from `g` matches from `t` on,
some characters later perhaps. -/
theorem past_star_forward {st g t se : Nat} (hs : G[st]? = some star) (ha : t + st + 1 = se + g) (hse : se ≤ t)
    (hl : LitAt star quest G T (st + 1) se (t - se)) (h : Glob (G.drop st) (T.drop se)) :
    ∃ k, Glob (G.drop g) (T.drop (t + k)) := by
  rw [drop_of_getElem? hs] at h
  obtain ⟨k, hk⟩ := glob_star_elim h
  have := glob_drop_lit hl hk
  rw [List.drop_drop, List.drop_drop, show st + 1 + (t - se) = g by omega,
    show se + (k + (t - se)) = t + k by omega] at this
  exact ⟨k, this⟩

/-- Past a `*` at `st`: when the glob from `g` matches the text from `t`, the glob from the star matches it from
`starEnd`. -/
theorem past_star_backward {st g t se : Nat} (hs : G[st]? = some star) (ha : t + st + 1 = se + g) (hse : se ≤ t)
    (hl : LitAt star quest G T (st + 1) se (t - se)) (h : Glob (G.drop g) (T.drop t)) :
    Glob (G.drop st) (T.drop se) := by
  have := glob_of_lit hl (by rw [show st + 1 + (t - se) = g by omega, show se + (t - se) = t by omega]; exact h)
  rw [drop_of_getElem? hs]
  exact .starNone this

theorem skipStars_eq_length_iff {g : Nat} (hg : g ≤ G.length) :
    skipStars star G g = G.length ↔ (G.drop g).all (· == star) = true := by
  fun_induction skipStars star G g with
  | case1 g h _ ih =>
    rw [ih (lt_of_getElem? h), drop_of_getElem? h]
    simp
  | case2 g h =>
    cases hp : G[g]? with
    | none =>
      have := List.getElem?_eq_none_iff.mp hp
      rw [List.drop_eq_nil_of_le this]
      simp only [List.all_nil, iff_true]
      omega
    | some p =>
      have hlt := lt_of_getElem? hp
      have hne : p ≠ star := fun e => h (e ▸ hp)
      rw [drop_of_getElem? hp]
      simp [hne]
      omega

theorem finish_iff {g : Nat} (hg : g ≤ G.length) : finish star G g = true ↔ Glob (G.drop g) [] := by
  rw [finish, beq_iff_eq, skipStars_eq_length_iff hg, glob_nil_right]

end Lemmas

section Steps

variable {G T : List α}

/-- Bounds on the loop's variables. -/
structure Bounds (G T : List α) (s : State) : Prop where
  g_le : s.g ≤ G.length
  starEnd_le : s.starEnd ≤ s.t
  t_le : s.t ≤ T.length
  star_lt : ∀ st, s.star = some st → st < s.g

/-- What every pass of the loop's body lowers: `starEnd` never falls and each backtrack raises it, and between
backtracks `g` only rises. -/
def measure (G T : List α) (s : State) : Nat :=
  (T.length - s.starEnd) * (G.length + 1) + (G.length - s.g)

omit [DecidableEq α] in
theorem Bounds.init : Bounds G T State.init := by constructor <;> simp [State.init]

omit [DecidableEq α] in
theorem backtrack_bounds {s s' : State} (hb : Bounds G T s) (ht : s.t < T.length) (hs : backtrack s = .next s') :
    Bounds G T s' ∧ measure G T s' < measure G T s := by
  obtain ⟨g, t, last, se⟩ := s
  obtain ⟨hg, hse, htl, hst⟩ := hb
  cases last with
  | none => simp [backtrack] at hs
  | some st =>
    simp only [backtrack, Step.next.injEq] at hs
    subst hs
    have := hst st rfl
    simp only at hg hse htl this ht
    refine ⟨⟨by simp; omega, by simp, by simp; omega, by simp⟩, ?_⟩
    simp only [measure]
    have e : T.length - se = (T.length - (se + 1)) + 1 := by omega
    rw [e, Nat.succ_mul]
    omega

theorem step_bounds {s s' : State} {c : α} (hb : Bounds G T s) (hc : T[s.t]? = some c)
    (hs : step star quest G s c = .next s') : Bounds G T s' ∧ measure G T s' < measure G T s := by
  have ht := lt_of_getElem? hc
  unfold step at hs
  split at hs
  · exact backtrack_bounds hb ht hs
  · rename_i p hp
    have hgl := lt_of_getElem? hp
    split at hs
    · simp only [Step.next.injEq] at hs
      subst hs
      obtain ⟨g, t, last, se⟩ := s
      obtain ⟨hg, hse, htl, hst⟩ := hb
      simp only at hg hse htl hst hgl ht
      refine ⟨⟨by simp; omega, by simp, by simp; omega, by simp⟩, ?_⟩
      simp only [measure]
      have : (T.length - t) * (G.length + 1) ≤ (T.length - se) * (G.length + 1) :=
        Nat.mul_le_mul_right _ (by omega)
      omega
    · split at hs
      · simp only [Step.next.injEq] at hs
        subst hs
        obtain ⟨g, t, last, se⟩ := s
        obtain ⟨hg, hse, htl, hst⟩ := hb
        simp only at hg hse htl hst hgl ht
        refine ⟨⟨by simp; omega, by simp; omega, by simp; omega, ?_⟩, ?_⟩
        · intro st hst'
          have := hst st hst'
          simp only
          omega
        · simp only [measure]
          omega
      · exact backtrack_bounds hb ht hs

theorem run_isSome {fuel : Nat} {s : State} (hb : Bounds G T s) (hf : measure G T s < fuel) :
    (run star quest G T fuel s).isSome := by
  induction fuel generalizing s with
  | zero => omega
  | succ fuel ih =>
    unfold run
    split
    · rfl
    · rename_i c hc
      split
      · rename_i s' hs
        obtain ⟨hb', hlt⟩ := step_bounds hb hc hs
        exact ih hb' (by omega)
      · rfl

/-- The loop's body runs at most (|text| + 1)·(|glob| + 1) times: given that many tests of its condition, the loop
always ends, with an answer. -/
theorem run_finishes (G T : List α) : (run star quest G T (fuel G T) State.init).isSome := by
  apply run_isSome Bounds.init
  simp only [measure, fuel, State.init, Nat.sub_zero, Nat.succ_mul]
  omega

variable (star quest) in
/-- The loop invariant: before any `*`, the glob matches the text exactly when the glob from `g` matches the text from
`t`; past a `*` at `st`, exactly when the glob from that star matches the text from `starEnd`, and the glob's characters
between the star and `g` have matched the text's between `starEnd` and `t` one for one. -/
def Inv (G T : List α) (s : State) : Prop :=
  Bounds G T s ∧
    match s.star with
    | none => (Glob G T ↔ Glob (G.drop s.g) (T.drop s.t))
    | some st =>
      G[st]? = some star ∧ s.t + st + 1 = s.starEnd + s.g ∧ LitAt star quest G T (st + 1) s.starEnd (s.t - s.starEnd) ∧
        (Glob G T ↔ Glob (G.drop st) (T.drop s.starEnd))

theorem Inv.init : Inv star quest G T State.init := ⟨Bounds.init, by simp [State.init]⟩

theorem backtrack_inv {s s' : State} {c : α} (hi : Inv star quest G T s) (hc : T[s.t]? = some c)
    (hf : ¬ Glob (G.drop s.g) (T.drop s.t)) (hs : backtrack s = .next s') : Inv star quest G T s' := by
  have hb' := (backtrack_bounds hi.1 (lt_of_getElem? hc) hs).1
  obtain ⟨g, t, last, se⟩ := s
  obtain ⟨hb, hinv⟩ := hi
  cases last with
  | none => simp [backtrack] at hs
  | some st =>
    simp only [backtrack, Step.next.injEq] at hs
    subst hs
    obtain ⟨hstar, ha, hl, hiff⟩ := hinv
    have hse := hb.starEnd_le
    have ht := lt_of_getElem? hc
    simp only at hse ht ha hl hiff hf
    dsimp only [Inv]
    refine ⟨hb', hstar, by omega, by simpa using LitAt.zero, ?_⟩
    rw [hiff]
    obtain ⟨d, hd⟩ : ∃ d, T[se]? = some d := ⟨T[se], List.getElem?_eq_getElem (by omega)⟩
    have hne : ¬ Glob (G.drop (st + 1)) (T.drop se) := fun h => hf <| by
      have := glob_drop_lit hl h
      rwa [List.drop_drop, show st + 1 + (t - se) = g by omega, show se + (t - se) = t by omega] at this
    rw [drop_of_getElem? hd] at hne ⊢
    rw [drop_of_getElem? hstar, glob_star_iff]
    simp [hne, and_assoc]

theorem step_inv {s s' : State} {c : α} (hi : Inv star quest G T s) (hc : T[s.t]? = some c)
    (hs : step star quest G s c = .next s') : Inv star quest G T s' := by
  have hb' := (step_bounds hi.1 hc hs).1
  unfold step at hs
  split at hs
  · exact backtrack_inv hi hc (attempt_fails hc (.inl (by assumption))) hs
  · rename_i p hp
    split at hs
    · -- A `*`: the loop passes it, and the glob from it must match the text from t.
      rename_i hstar
      subst hstar
      simp only [Step.next.injEq] at hs
      subst hs
      obtain ⟨g, t, last, se⟩ := s
      obtain ⟨hb, hinv⟩ := hi
      have hse := hb.starEnd_le
      simp only at hp hse
      dsimp only [Inv]
      refine ⟨hb', hp, by omega, by simpa using LitAt.zero, ?_⟩
      cases last with
      | none => exact hinv
      | some st =>
        obtain ⟨hs, ha, hl, hiff⟩ := hinv
        simp only at ha hl hiff
        rw [hiff]
        constructor
        · intro h
          obtain ⟨k, hk⟩ := past_star_forward hs ha hse hl h
          exact glob_star_drop hp (by omega) hk
        · exact past_star_backward hs ha hse hl
    · split at hs
      · -- A character that matches: both move on.
        rename_i hne hm
        simp only [Step.next.injEq] at hs
        subst hs
        obtain ⟨g, t, last, se⟩ := s
        obtain ⟨hb, hinv⟩ := hi
        have hse := hb.starEnd_le
        simp only at hp hc hse
        dsimp only [Inv]
        refine ⟨hb', ?_⟩
        cases last with
        | none =>
          simp only at hinv ⊢
          rw [hinv, drop_of_getElem? hp, drop_of_getElem? hc, glob_char_iff hne]
          simp [hm, and_assoc]
        | some st =>
          obtain ⟨hs, ha, hl, hiff⟩ := hinv
          simp only at ha hl hiff ⊢
          refine ⟨hs, by omega, ?_, hiff⟩
          rw [show t + 1 - se = t - se + 1 by omega]
          exact hl.snoc (by rw [show st + 1 + (t - se) = g by omega]; exact hp)
            (by rw [show se + (t - se) = t by omega]; exact hc) hne hm
      · -- A character that doesn't match: back to the last `*`.
        rename_i hne hm
        exact backtrack_inv hi hc (attempt_fails hc (.inr ⟨p, hp, hne, by simpa using hm⟩)) hs

theorem step_fail {s : State} {c : α} (hi : Inv star quest G T s) (hc : T[s.t]? = some c)
    (hs : step star quest G s c = .fail) : ¬ Glob G T := by
  obtain ⟨g, t, last, se⟩ := s
  obtain ⟨hb, hinv⟩ := hi
  cases last with
  | some st =>
    exfalso
    simp only [step, backtrack] at hs
    split at hs <;> (try split at hs) <;> (try split at hs) <;> simp_all
  | none =>
    simp only at hinv hc
    rw [hinv]
    apply attempt_fails hc
    simp only [step, backtrack] at hs
    split at hs
    · left; assumption
    · rename_i p hp
      split at hs
      · simp at hs
      · split at hs
        · simp at hs
        · rename_i hne hm
          exact .inr ⟨p, hp, hne, by simpa using hm⟩

theorem exit_sound {s : State} (hi : Inv star quest G T s) (hc : T[s.t]? = none) :
    (finish star G s.g = true ↔ Glob G T) := by
  obtain ⟨g, t, last, se⟩ := s
  obtain ⟨hb, hinv⟩ := hi
  have hgl := hb.g_le
  have htl := hb.t_le
  have hse := hb.starEnd_le
  simp only at hc hgl htl hse
  have htn : t = T.length := by have := List.getElem?_eq_none_iff.mp hc; omega
  rw [finish_iff hgl]
  cases last with
  | none =>
    simp only at hinv
    rw [hinv, htn, List.drop_length]
  | some st =>
    obtain ⟨hs, ha, hl, hiff⟩ := hinv
    simp only at ha hl hiff
    rw [hiff]
    constructor
    · intro h
      exact past_star_backward hs ha hse hl (by rw [htn, List.drop_length]; exact h)
    · intro h
      obtain ⟨k, hk⟩ := past_star_forward hs ha hse hl h
      rwa [List.drop_eq_nil_of_le (as := T) (i := t + k) (by omega)] at hk

theorem run_sound {fuel : Nat} {s : State} {b : Bool} (hi : Inv star quest G T s)
    (hr : run star quest G T fuel s = some b) : (b = true ↔ Glob G T) := by
  induction fuel generalizing s with
  | zero => simp [run] at hr
  | succ fuel ih =>
    unfold run at hr
    split at hr
    · rename_i hc
      simp only [Option.some.injEq] at hr
      subst hr
      exact exit_sound hi hc
    · rename_i c hc
      split at hr
      · rename_i s' hs
        exact ih (step_inv hi hc hs) hr
      · rename_i hs
        simp only [Option.some.injEq] at hr
        subst hr
        simp only [Bool.false_eq_true, false_iff]
        exact step_fail hi hc hs

end Steps

/-- The matcher, over any alphabet, returns true exactly when the glob matches the text. -/
theorem globMatchesOver_iff (glob text : List α) : globMatchesOver star quest glob text = true ↔ Glob glob text := by
  unfold globMatchesOver
  obtain ⟨b, hb⟩ := Option.isSome_iff_exists.mp (run_finishes glob text)
  rw [hb, Option.getD_some]
  exact run_sound Inv.init hb

/-- The matcher, over code units as Kotlin runs it, returns true exactly when the glob matches the text. -/
theorem globMatches_iff (glob text : Text) :
    globMatches glob text = true ↔ GlobOver Units.star Units.quest glob text :=
  globMatchesOver_iff _ _

end GlobMatch

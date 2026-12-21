import PathGlobs.Model

/-!
# A pattern loads exactly when a path the proxy accepts can match it

* `pathGlob_refused`: a pattern `pathGlob` refuses matches no path the proxy accepts. A blank one matches only the blank
  path. Any other it refuses for what `pathProblem` finds once each `?` is an `x`, and that is in every path it
  matches: a character no path may hold is the pattern's own, a `*` and an `x` being ones a path may hold, as is a
  separator, encoded or not, and a dot segment is the pattern's own start, which no `*` or `?` is in.
* `pathGlob_loaded`: a pattern it loads is its key, and matches a path the proxy accepts: its key with an `x` for each
  `?`, after a slash.
* `pathGlob_loads_iff` and `pathGlobs_ok_iff`: so a pattern loads exactly when a path the proxy accepts matches it, and
  `pathGlobs` loads every pattern's key exactly when each does, and fails otherwise.

Every theorem takes Java's character classes as `Classes.Facts` has them.
-/

namespace PathGlobs

/-! ## What a pattern matches -/

theorem glob_nil_left {t : Text} : Glob [] t ↔ t = [] := by
  constructor
  · intro h; cases h; rfl
  · rintro rfl; exact .nil

theorem glob_star_iff {g t : Text} :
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

theorem glob_char_iff {p : UInt16} {g t : Text} (hp : p ≠ star) :
    Glob (p :: g) t ↔ ∃ c t', t = c :: t' ∧ charMatches p c = true ∧ Glob g t' := by
  constructor
  · intro h
    cases h with
    | starNone => exact absurd rfl hp
    | starMore => exact absurd rfl hp
    | one _ hm h => exact ⟨_, _, rfl, hm, h⟩
  · rintro ⟨c, t', rfl, hm, h⟩
    exact .one hp hm h

/-- What a pattern made of two parts matches is a text of two parts, each matched by its own. -/
theorem glob_append {a b t : Text} (h : Glob (a ++ b) t) : ∃ t₁ t₂, t = t₁ ++ t₂ ∧ Glob a t₁ ∧ Glob b t₂ := by
  induction a generalizing t with
  | nil => exact ⟨[], t, rfl, .nil, h⟩
  | cons p a ih =>
    by_cases hp : p = star
    · subst hp
      induction t with
      | nil =>
        rcases glob_star_iff.mp h with h | ⟨_, _, h, _⟩
        · obtain ⟨t₁, t₂, he, h₁, h₂⟩ := ih h
          exact ⟨t₁, t₂, he, .starNone h₁, h₂⟩
        · cases h
      | cons c t iht =>
        rcases glob_star_iff.mp h with h | ⟨_, _, he, h⟩
        · obtain ⟨t₁, t₂, he, h₁, h₂⟩ := ih h
          exact ⟨t₁, t₂, he, .starNone h₁, h₂⟩
        · cases he
          obtain ⟨t₁, t₂, rfl, h₁, h₂⟩ := iht h
          exact ⟨c :: t₁, t₂, rfl, .starMore h₁, h₂⟩
    · obtain ⟨c, t', rfl, hm, h⟩ := (glob_char_iff hp).mp h
      obtain ⟨t₁, t₂, rfl, h₁, h₂⟩ := ih h
      exact ⟨c :: t₁, t₂, rfl, .one hp hm h₁, h₂⟩

/-- A unit that is neither `*` nor `?` matches only itself. -/
def Literal (l : Text) : Prop := ∀ p ∈ l, p ≠ star ∧ p ≠ quest

instance (l : Text) : Decidable (Literal l) := inferInstanceAs (Decidable (∀ p ∈ l, p ≠ star ∧ p ≠ quest))

/-- What a pattern starting with literal units matches starts with them. -/
theorem glob_literal {l b t : Text} (hl : Literal l) (h : Glob (l ++ b) t) : ∃ t', t = l ++ t' ∧ Glob b t' := by
  induction l generalizing t with
  | nil => exact ⟨t, rfl, h⟩
  | cons p l ih =>
    have hp := hl p (List.mem_cons_self ..)
    obtain ⟨c, t', rfl, hm, h⟩ := (glob_char_iff hp.1).mp h
    have hc : c = p := by
      simp only [charMatches, Bool.or_eq_true, beq_iff_eq] at hm
      exact (hm.resolve_left hp.2).symm
    obtain ⟨t'', he, h'⟩ := ih (fun q hq => hl q (List.mem_cons_of_mem _ hq)) h
    exact ⟨t'', by rw [hc, he]; rfl, h'⟩

/-- Literal units within a pattern are within every text it matches. -/
theorem glob_infix {a l b t : Text} (hl : Literal l) (h : Glob (a ++ l ++ b) t) : ∃ t₁ t₂, t = t₁ ++ l ++ t₂ := by
  rw [List.append_assoc] at h
  obtain ⟨t₁, t₂, rfl, -, h⟩ := glob_append h
  obtain ⟨t', rfl, -⟩ := glob_literal hl h
  exact ⟨t₁, t', by simp⟩

/-- A pattern matches itself with an `x` for each `?`. -/
theorem glob_replaceQuestions (g : Text) : Glob g (replaceQuestions g) := by
  induction g with
  | nil => exact .nil
  | cons p g ih =>
    simp only [replaceQuestions, List.map_cons] at ih ⊢
    by_cases hs : p = star
    · subst hs
      have : (if star == quest then ex else star) = star := by decide
      rw [this]
      exact .starMore (.starNone ih)
    · refine .one hs ?_ ih
      by_cases hq : p = quest <;> simp [charMatches, hq]

/-! ## Code points -/

theorem low_of_high {c : UInt16} (h : isHigh c = true) : isLow c = false := by
  simp only [isHigh, isLow, Bool.and_eq_true, decide_eq_true_eq] at h ⊢
  simp only [Bool.and_eq_false_iff, decide_eq_false_iff_not]
  omega

theorem codePoints_append {a b : Text} (hb : ∀ c ∈ b.head?, isLow c = false) :
    codePoints (a ++ b) = codePoints a ++ codePoints b := by
  induction a using codePoints.induct with
  | case1 high low rest h ih => simp [codePoints, h, ih]
  | case2 high low rest h ih =>
    simp only [List.cons_append, codePoints, h, Bool.false_eq_true, ↓reduceIte] at ih ⊢
    rw [ih]
  | case3 c =>
    match b, hb with
    | [], _ => rfl
    | l :: b, hb => simp [codePoints, hb l rfl]
  | case4 => rfl

/-- A code point a string makes is one of its units, or a pair of them, a high surrogate and a low one. -/
theorem mem_codePoints {s : Text} {char : Nat} (h : char ∈ codePoints s) :
    (∃ c ∈ s, char = c.toNat) ∨
      ∃ a high low b, s = a ++ [high, low] ++ b ∧ isHigh high = true ∧ isLow low = true ∧
        char = toCodePoint high low := by
  induction s using codePoints.induct with
  | case1 high low rest hp ih =>
    simp only [codePoints, hp, ↓reduceIte, List.mem_cons] at h
    rcases h with rfl | h
    · simp only [Bool.and_eq_true] at hp
      exact .inr ⟨[], high, low, rest, rfl, hp.1, hp.2, rfl⟩
    · rcases ih h with ⟨c, hc, rfl⟩ | ⟨a, h', l', b, rfl, hh, hl, rfl⟩
      · exact .inl ⟨c, by simp [hc], rfl⟩
      · exact .inr ⟨high :: low :: a, h', l', b, rfl, hh, hl, rfl⟩
  | case2 high low rest hp ih =>
    simp only [codePoints, hp, Bool.false_eq_true, ↓reduceIte, List.mem_cons] at h
    rcases h with rfl | h
    · exact .inl ⟨high, by simp, rfl⟩
    · rcases ih h with ⟨c, hc, rfl⟩ | ⟨a, h', l', b, he, hh, hl, rfl⟩
      · exact .inl ⟨c, List.mem_cons_of_mem _ hc, rfl⟩
      · exact .inr ⟨high :: a, h', l', b, by rw [he]; rfl, hh, hl, rfl⟩
  | case3 c =>
    simp only [codePoints, List.mem_singleton] at h
    exact .inl ⟨c, by simp, h⟩
  | case4 => simp [codePoints] at h

/-- A unit that is no surrogate is a code point of every string it's in. -/
theorem unit_mem_codePoints {s : Text} {c : UInt16} (hc : c ∈ s) (hh : isHigh c = false) (hl : isLow c = false) :
    c.toNat ∈ codePoints s := by
  obtain ⟨a, b, rfl⟩ := List.append_of_mem hc
  rw [codePoints_append (by simp [hl])]
  match b with
  | [] => simp [codePoints]
  | l :: b => simp [codePoints, hh]

/-- A high surrogate followed by a low one is a code point of every string they're in. -/
theorem pair_mem_codePoints {a b : Text} {high low : UInt16} (hh : isHigh high = true) (hl : isLow low = true) :
    toCodePoint high low ∈ codePoints (a ++ [high, low] ++ b) := by
  rw [List.append_assoc, codePoints_append (by simp [low_of_high hh])]
  simp [codePoints, hh, hl]

/-- A string's code points are the one at its start and those after it. -/
theorem codePoints_step {t : Text} (ht : t ≠ []) :
    codePoints t = codePointAt t :: codePoints (t.drop (charCount (codePointAt t))) := by
  match t with
  | [c] =>
    have : ¬c.toNat ≥ 0x10000 := by have := UInt16.toNat_lt c; omega
    simp [codePoints, codePointAt, charCount, this]
  | high :: low :: rest =>
    by_cases hp : (isHigh high && isLow low) = true
    · have : toCodePoint high low ≥ 0x10000 := by simp only [toCodePoint]; omega
      simp [codePoints, codePointAt, hp, charCount, this]
    · have : ¬high.toNat ≥ 0x10000 := by have := UInt16.toNat_lt high; omega
      simp only [codePoints, codePointAt, hp, Bool.false_eq_true, ↓reduceIte, charCount, this]
      rfl

theorem loop_eq_none (test : Nat → Bool) (s : Text) (index : Nat) :
    indexOfCodePoint.loop test s index = none ↔ ∀ char ∈ codePoints (s.drop index), test char = false := by
  induction index using indexOfCodePoint.loop.induct test s with
  | case1 index hlt char htest =>
    have htest : test (codePointAt (s.drop index)) = true := htest
    have hne : s.drop index ≠ [] := by simp [List.drop_eq_nil_iff]; omega
    rw [indexOfCodePoint.loop, codePoints_step hne]
    simp [hlt, htest]
  | case2 index hlt char htest ih =>
    have htest : test (codePointAt (s.drop index)) = false := by simpa using htest
    have hne : s.drop index ≠ [] := by simp [List.drop_eq_nil_iff]; omega
    rw [indexOfCodePoint.loop, codePoints_step hne]
    simp only [hlt, htest, Bool.false_eq_true, ↓reduceIte, List.drop_drop, List.mem_cons, forall_eq_or_imp, true_and]
    exact ih
  | case3 index hlt =>
    rw [indexOfCodePoint.loop]
    simp only [hlt, ↓reduceIte]
    rw [List.drop_eq_nil_of_le (by omega)]
    simp [codePoints]

theorem indexOfCodePoint_eq_none {test : Nat → Bool} {s : Text} :
    indexOfCodePoint test s = none ↔ ∀ char ∈ codePoints s, test char = false := by
  simp [indexOfCodePoint, loop_eq_none]

theorem pathCharacterProblem_eq_none {j : Classes} {s : Text} :
    pathCharacterProblem j s = none ↔ ∀ char ∈ codePoints s, isUnusableInPath j char = false := by
  rw [← indexOfCodePoint_eq_none, pathCharacterProblem]
  split <;> simp_all

/-! ## The characters a path may hold -/

theorem ex_usable {j : Classes} (hj : j.Facts) : isUnusableInPath j ex.toNat = false := by
  obtain ⟨h₁, h₂, h₃⟩ := hj.ex
  simp only [isUnusableInPath, h₁, h₂, h₃]
  decide

theorem star_usable {j : Classes} (hj : j.Facts) : isUnusableInPath j star.toNat = false := by
  obtain ⟨h₁, h₂, h₃⟩ := hj.star
  simp only [isUnusableInPath, h₁, h₂, h₃]
  decide

theorem surrogate_usable {j : Classes} (hj : j.Facts) {char : Nat} (hlo : 0xD800 ≤ char)
    (hhi : char ≤ 0xDFFF) : isUnusableInPath j char = false := by
  obtain ⟨h₁, h₂, h₃⟩ := hj.surrogate char hlo hhi
  simp only [isUnusableInPath, isISOControl, h₁, h₂, h₃, quest, Bool.or_false, Bool.or_eq_false_iff,
    decide_eq_false_iff_not, Bool.and_eq_false_iff, beq_eq_false_iff_ne]
  refine ⟨⟨⟨by omega, by omega⟩, ?_⟩, ?_⟩ <;> simp <;> omega

/-- A unit whose code point a path may not hold is no surrogate. -/
theorem not_surrogate {j : Classes} (hj : j.Facts) {c : UInt16}
    (h : isUnusableInPath j c.toNat = true) : isHigh c = false ∧ isLow c = false := by
  have : ¬(0xD800 ≤ c.toNat ∧ c.toNat ≤ 0xDFFF) := fun ⟨hlo, hhi⟩ => by
    rw [surrogate_usable hj hlo hhi] at h; contradiction
  simp only [isHigh, isLow, Bool.and_eq_false_iff, decide_eq_false_iff_not]
  omega

/-! ## A pattern with an `x` for each `?` -/

theorem quest_not_mem (key : Text) : quest ∉ replaceQuestions key := by
  simp only [replaceQuestions, List.mem_map, not_exists, not_and]
  intro c _
  by_cases hc : c = quest <;> simp [hc] <;> decide

theorem mem_of_replaceQuestions {key : Text} {c : UInt16} (h : c ∈ replaceQuestions key) (hc : c ≠ ex) : c ∈ key := by
  simp only [replaceQuestions, List.mem_map] at h
  obtain ⟨v, hv, rfl⟩ := h
  by_cases hq : v = quest
  · simp [hq] at hc
  · simpa [hq] using hv

/-- Units with no `x` among them stand in a pattern as they stand in it with an `x` for each `?`. -/
theorem eq_of_replaceQuestions {l m : Text} (h : replaceQuestions l = m) (hm : ex ∉ m) : l = m := by
  induction l generalizing m with
  | nil => simpa [replaceQuestions] using h
  | cons c l ih =>
    have hcons : replaceQuestions (c :: l) = (if c == quest then ex else c) :: replaceQuestions l := rfl
    rw [hcons] at h
    subst h
    simp only [List.mem_cons, not_or] at hm
    have hc : c ≠ quest := fun hc => hm.1 (by simp [hc])
    have hif : (if c == quest then ex else c) = c := by simp [hc]
    rw [hif, ← ih rfl hm.2]

/-- Literal units with no `x` among them within the pattern with an `x` for each `?` are within every text the pattern
matches. -/
theorem reaches {key t : Text} (hm : Glob key t) {m : Text} (hl : Literal m) (hx : ex ∉ m)
    (h : ∃ a b, replaceQuestions key = a ++ m ++ b) : ∃ a b, t = a ++ m ++ b := by
  obtain ⟨a', b', h⟩ := h
  rw [List.append_assoc] at h
  obtain ⟨l₁, l₂, rfl, -, h⟩ := List.map_eq_append_iff.mp h
  obtain ⟨l₃, l₄, rfl, h, -⟩ := List.map_eq_append_iff.mp h
  have := eq_of_replaceQuestions h hx
  subst this
  exact glob_infix hl (by rwa [← List.append_assoc] at hm)

theorem reaches_mem {key t : Text} (hm : Glob key t) {c : UInt16} (hl : Literal [c]) (hx : c ≠ ex)
    (h : c ∈ replaceQuestions key) : c ∈ t := by
  obtain ⟨a, b, he⟩ := List.append_of_mem h
  obtain ⟨a, b, rfl⟩ := reaches hm hl (by simp [Ne.symm hx]) ⟨a, b, by simp [he]⟩
  simp

/-! ## Separators and dot segments -/

theorem containsEncoded_iff {digit lower upper : UInt16} {s : Text} :
    containsEncoded digit lower upper s = true ↔
      ∃ a b c, (c = lower ∨ c = upper) ∧ s = a ++ [pct, digit, c] ++ b := by
  induction s using containsEncoded.induct with
  | case1 p d c rest ih =>
    simp only [containsEncoded, Bool.or_eq_true, Bool.and_eq_true, beq_iff_eq, ih]
    constructor
    · rintro (⟨⟨rfl, rfl⟩, hc⟩ | ⟨a, b, c', hc', he⟩)
      · exact ⟨[], rest, c, hc, rfl⟩
      · exact ⟨p :: a, b, c', hc', by rw [he]; rfl⟩
    · rintro ⟨a, b, c', hc', he⟩
      match a, he with
      | [], he =>
        simp only [List.nil_append, List.cons_append, List.cons.injEq] at he
        obtain ⟨rfl, rfl, rfl, -⟩ := he
        exact .inl ⟨⟨rfl, rfl⟩, hc'⟩
      | q :: a, he =>
        simp only [List.cons_append, List.cons.injEq] at he
        exact .inr ⟨a, b, c', hc', by rw [he.2]⟩
  | case2 t ht =>
    have hf : containsEncoded digit lower upper t = false := by
      match t, ht with
      | [], _ => simp [containsEncoded]
      | [_], _ => simp [containsEncoded]
      | [_, _], _ => simp [containsEncoded]
      | p :: d :: c :: rest, ht => exact absurd rfl (ht p d c rest)
    simp only [hf, Bool.false_eq_true, false_iff, not_exists, not_and]
    intro a b c _ he
    have hlen := congrArg List.length he
    simp only [List.length_append, List.length_cons, List.length_nil] at hlen
    match t, ht with
    | [], _ => simp at hlen; omega
    | [_], _ => simp at hlen; omega
    | [_, _], _ => simp at hlen; omega
    | p :: d :: c :: rest, ht => exact ht p d c rest rfl

/-- Every unit of a segment is in it once `%2e` is a `.`, or is one of the units `%2e` is made of. -/
theorem mem_replaceDots {s : Text} {u : UInt16} (h : u ∈ s) :
    u ∈ replaceDots s ∨ u = pct ∨ u = two ∨ u = 0x65 ∨ u = 0x45 := by
  induction s using replaceDots.induct with
  | case1 p d c rest hc ih =>
    simp only [Bool.and_eq_true, Bool.or_eq_true, beq_iff_eq] at hc
    obtain ⟨⟨rfl, rfl⟩, hc⟩ := hc
    simp only [replaceDots, beq_self_eq_true, Bool.true_and, Bool.or_eq_true, beq_iff_eq, hc, ↓reduceIte,
      List.mem_cons] at h ⊢
    rcases h with rfl | rfl | rfl | h
    · simp
    · simp
    · rcases hc with rfl | rfl <;> simp
    · rcases ih h with h | h
      · exact .inl (.inr h)
      · exact .inr h
  | case2 p d c rest hc ih =>
    simp only [replaceDots, hc, Bool.false_eq_true, ↓reduceIte, List.mem_cons] at h ⊢
    rcases h with rfl | h
    · exact .inl (.inl rfl)
    · rcases ih (by simpa using h) with h | h
      · exact .inl (.inr h)
      · exact .inr h
  | case3 c rest hr ih =>
    match rest, hr with
    | [], _ => simp_all [replaceDots]
    | [d], _ => simp_all [replaceDots]
    | d :: c' :: r, hr => exact absurd rfl (hr d c' r)
  | case4 => simp at h

/-- A dot segment is made of `.` and the units `%2e` is made of. -/
theorem dot_units {s : Text} (h : isDotSegment s = true) :
    ∀ u ∈ s, u = dot ∨ u = pct ∨ u = two ∨ u = 0x65 ∨ u = 0x45 := by
  intro u hu
  have hr : replaceDots s = [dot] ∨ replaceDots s = [dot, dot] := by
    simpa [isDotSegment] using h
  rcases mem_replaceDots hu with h | h
  · left; rcases hr with hr | hr <;> simpa [hr] using h
  · right; exact h

theorem dots_literal {s : Text} (h : isDotSegment s = true) : Literal s ∧ ex ∉ s ∧ semi ∉ s := by
  have hu := dot_units h
  refine ⟨fun p hp => ?_, fun hx => ?_, fun hs => ?_⟩
  · rcases hu p hp with rfl | rfl | rfl | rfl | rfl <;> decide
  · rcases hu ex hx with h | h | h | h | h <;> simp [ex, dot, pct, two] at h
  · rcases hu semi hs with h | h | h | h | h <;> simp [semi, dot, pct, two] at h

theorem substringBefore_replaceQuestions (key : Text) :
    substringBefore semi (replaceQuestions key) = replaceQuestions (substringBefore semi key) := by
  simp only [substringBefore, replaceQuestions, List.takeWhile_map]
  congr 2
  funext c
  by_cases hc : c = quest <;> simp [hc] <;> decide

theorem takeWhile_semi {d t : Text} (hd : semi ∉ d) (ht : t = [] ∨ ∃ t', t = semi :: t') :
    substringBefore semi (d ++ t) = d := by
  induction d with
  | nil => rcases ht with rfl | ⟨t', rfl⟩ <;> simp [substringBefore]
  | cons c d ih =>
    simp only [List.mem_cons, not_or] at hd
    simp only [substringBefore, List.cons_append, List.takeWhile_cons, bne_iff_ne, ne_eq, Ne.symm hd.1,
      not_false_eq_true, ↓reduceIte, List.cons.injEq, true_and] at ih ⊢
    exact ih hd.2

/-! ## A pattern no path the proxy accepts matches -/

/-- A character a path may not hold, in the pattern with an `x` for each `?`, is in every text the pattern matches. -/
theorem character_reaches {j : Classes} (hj : j.Facts) {key t : Text} (hm : Glob key t) {char : Nat}
    (hmem : char ∈ codePoints (replaceQuestions key)) (hun : isUnusableInPath j char = true) :
    ∃ char ∈ codePoints t, isUnusableInPath j char = true := by
  rcases mem_codePoints hmem with ⟨c, hc, rfl⟩ | ⟨a, high, low, b, he, hh, hl, rfl⟩
  · have hx : c ≠ ex := by rintro rfl; rw [ex_usable hj] at hun; contradiction
    have hs : c ≠ star := by rintro rfl; rw [star_usable hj] at hun; contradiction
    have hq : c ≠ quest := by rintro rfl; exact quest_not_mem key hc
    have hlit : Literal [c] := by simp [Literal, hs, hq]
    obtain ⟨hnh, hnl⟩ := not_surrogate hj hun
    exact ⟨c.toNat, unit_mem_codePoints (reaches_mem hm hlit hx hc) hnh hnl, hun⟩
  · have hnot : ∀ {u : UInt16}, isHigh u = true ∨ isLow u = true → u ≠ star ∧ u ≠ quest ∧ u ≠ ex := by
      rintro u hu
      refine ⟨?_, ?_, ?_⟩ <;> (rintro rfl; revert hu; decide)
    have hh' := hnot (.inl hh)
    have hl' := hnot (.inr hl)
    have hlit : Literal [high, low] := by simp [Literal, hh'.1, hh'.2.1, hl'.1, hl'.2.1]
    have hx : ex ∉ [high, low] := by simp [Ne.symm hh'.2.2, Ne.symm hl'.2.2]
    obtain ⟨a, b, rfl⟩ := reaches hm hlit hx ⟨a, b, he⟩
    exact ⟨_, pair_mem_codePoints hh hl, hun⟩

/-- A separator, in the pattern with an `x` for each `?`, is in every text the pattern matches. -/
theorem separator_reaches {key t : Text} (hm : Glob key t) (h : hasSeparator (replaceQuestions key) = true) :
    hasSeparator t = true := by
  have encoded : ∀ {digit lower upper : UInt16}, Literal [pct, digit, lower] → Literal [pct, digit, upper] →
      ex ∉ [pct, digit, lower] → ex ∉ [pct, digit, upper] →
      containsEncoded digit lower upper (replaceQuestions key) = true → containsEncoded digit lower upper t = true := by
    intro digit lower upper hl₁ hl₂ hx₁ hx₂ h
    obtain ⟨a, b, c, hc, he⟩ := containsEncoded_iff.mp h
    rcases hc with rfl | rfl
    · obtain ⟨a, b, rfl⟩ := reaches hm hl₁ hx₁ ⟨a, b, he⟩
      exact containsEncoded_iff.mpr ⟨a, b, _, .inl rfl, rfl⟩
    · obtain ⟨a, b, rfl⟩ := reaches hm hl₂ hx₂ ⟨a, b, he⟩
      exact containsEncoded_iff.mpr ⟨a, b, _, .inr rfl, rfl⟩
  simp only [hasSeparator, Bool.or_eq_true, List.contains_iff_mem] at h ⊢
  have hl : ∀ {u : UInt16}, u ≠ star → u ≠ quest → Literal [u] := fun hs hq => by simp [Literal, hs, hq]
  rcases h with ((h | h) | h) | h
  · exact .inl (.inl (.inl (reaches_mem hm (hl (by simp [slash, star]) (by simp [slash, quest]))
      (by simp [slash, ex]) h)))
  · exact .inl (.inl (.inr (reaches_mem hm (hl (by simp [backslash, star]) (by simp [backslash, quest]))
      (by simp [backslash, ex]) h)))
  · exact .inl (.inr (encoded (by simp [Literal, pct, two, star, quest]) (by simp [Literal, pct, two, star, quest])
      (by simp [ex, pct, two]) (by simp [ex, pct, two]) h))
  · exact .inr (encoded (by simp [Literal, pct, five, star, quest]) (by simp [Literal, pct, five, star, quest])
      (by simp [ex, pct, five]) (by simp [ex, pct, five]) h)

/-- A dot segment, in the pattern with an `x` for each `?`, is every matched text's, before its first `;`. -/
theorem dotSegment_reaches {key t : Text} (hm : Glob key t)
    (h : isDotSegment (substringBefore semi (replaceQuestions key)) = true) :
    isDotSegment (substringBefore semi t) = true := by
  rw [substringBefore_replaceQuestions] at h
  have hd := dots_literal h
  have heq := eq_of_replaceQuestions rfl hd.2.1
  rw [← heq] at h hd
  have hsplit := (List.takeWhile_append_dropWhile (p := (· != semi)) (l := key)).symm
  rw [hsplit] at hm
  obtain ⟨t', rfl, hrest⟩ := glob_literal hd.1 hm
  rw [takeWhile_semi hd.2.2]
  · exact h
  · generalize hr : key.dropWhile (· != semi) = rest at hrest
    match rest, hr with
    | [], _ => exact .inl (glob_nil_left.mp hrest)
    | r :: rest, hr =>
      have hsemi : r = semi := by
        have := List.head_dropWhile_not (· != semi) (l := key) (by simp [hr])
        simpa [hr] using this
      subst hsemi
      obtain ⟨c, t'', rfl, hc, -⟩ := (glob_char_iff (by decide)).mp hrest
      simp only [charMatches, Bool.or_eq_true, beq_iff_eq] at hc
      rcases hc with hc | rfl
      · exact absurd hc (by decide)
      · exact .inr ⟨t'', rfl⟩

/-- What `pathProblem` finds in a pattern with an `x` for each `?` it finds in every text the pattern matches. -/
theorem problem_reaches {j : Classes} (hj : j.Facts) {key t : Text} (hm : Glob key t)
    (hp : pathProblem j (replaceQuestions key) ≠ none) : pathProblem j t ≠ none := by
  simp only [pathProblem, ne_eq, Option.or_eq_none_iff, Classical.not_and_iff_not_or_not] at hp ⊢
  rcases hp with hc | hs
  · left
    rw [pathCharacterProblem_eq_none] at hc ⊢
    simp only [Classical.not_forall, Bool.not_eq_false] at hc ⊢
    obtain ⟨char, hmem, hun⟩ := hc
    obtain ⟨char, hmem, hun⟩ := character_reaches hj hm hmem hun
    exact ⟨char, hmem, hun⟩
  · right
    simp only [segmentProblem] at hs ⊢
    by_cases hsep : hasSeparator (replaceQuestions key) = true
    · simp [separator_reaches hm hsep]
    · simp only [hsep, Bool.false_eq_true, ↓reduceIte] at hs
      by_cases hdot : isDotSegment (substringBefore semi (replaceQuestions key)) = true
      · simp only [dotSegment_reaches hm hdot, ↓reduceIte]
        split <;> simp
      · simp [hdot] at hs

/-! ## The patterns `pathGlobs` loads -/

theorem pathKey_slash (key : Text) : pathKey (slash :: key) = key := by
  simp [pathKey, removePrefix]

theorem accepts_eq_false {j : Classes} {path : Text} (h : pathProblem j (pathKey path) ≠ none) :
    accepts j path = false := by
  simp only [accepts, formRejection]
  split
  · rfl
  · cases hp : pathProblem j (pathKey path) with
    | none => exact absurd hp h
    | some _ => rfl

/-- A pattern `pathGlob` refuses matches no path the proxy accepts. -/
theorem pathGlob_refused {j : Classes} (hj : j.Facts) {glob : Text} {p : Problem} (h : pathGlob j glob = .error p)
    (path : Text) (hm : Glob (removePrefix glob) (pathKey path)) : accepts j path = false := by
  simp only [pathGlob] at h
  split at h
  · rename_i problem heq
    by_cases hk : (removePrefix glob).isEmpty = true
    · rw [List.isEmpty_iff.mp hk, glob_nil_left] at hm
      simp [accepts, formRejection, hm, isBlank]
    · simp only [hk, Bool.false_eq_true, ↓reduceIte] at heq
      exact accepts_eq_false (problem_reaches hj hm (by simp [heq]))
  · cases h

/-- A pattern `pathGlob` loads is its key, and matches a path the proxy accepts: the key with an `x` for each `?`,
after a slash. -/
theorem pathGlob_loaded {j : Classes} (hj : j.Facts) {glob key : Text} (h : pathGlob j glob = .ok key) :
    key = removePrefix glob ∧ accepts j (slash :: replaceQuestions key) = true ∧
      Glob key (pathKey (slash :: replaceQuestions key)) := by
  simp only [pathGlob] at h
  split at h
  · cases h
  · rename_i heq
    cases h
    by_cases hk : (removePrefix glob).isEmpty = true
    · simp [hk] at heq
    simp only [hk, Bool.false_eq_true, ↓reduceIte] at heq
    refine ⟨rfl, ?_, by rw [pathKey_slash]; exact glob_replaceQuestions _⟩
    have hchar := (Option.or_eq_none_iff.mp heq).1
    rw [pathCharacterProblem_eq_none] at hchar
    have hblank : isBlank j (replaceQuestions (removePrefix glob)) = false := by
      have hall : ∀ c ∈ replaceQuestions (removePrefix glob), j.isKotlinWhitespace c = false := by
        intro c hc
        cases hw : j.isKotlinWhitespace c with
        | false => rfl
        | true =>
          have hun : isUnusableInPath j c.toNat = true := by
            simp only [Classes.isKotlinWhitespace, Bool.or_eq_true] at hw
            rcases hw with hw | hw <;> simp [isUnusableInPath, hw]
          have := hchar _ (unit_mem_codePoints hc (not_surrogate hj hun).1 (not_surrogate hj hun).2)
          rw [hun] at this; contradiction
      cases hr : replaceQuestions (removePrefix glob) with
      | nil => simp [replaceQuestions, List.isEmpty_iff] at hr hk; exact absurd hr hk
      | cons c rest =>
        rw [hr] at hall
        simp [isBlank, hall c (by simp)]
    simp [accepts, formRejection, pathKey_slash, hblank, heq]

/-- A pattern loads exactly when a path the proxy accepts matches it. -/
theorem pathGlob_loads_iff {j : Classes} (hj : j.Facts) {glob : Text} :
    (∃ key, pathGlob j glob = .ok key) ↔ ∃ path, accepts j path = true ∧ Glob (removePrefix glob) (pathKey path) := by
  constructor
  · rintro ⟨key, h⟩
    obtain ⟨rfl, ha, hm⟩ := pathGlob_loaded hj h
    exact ⟨_, ha, hm⟩
  · rintro ⟨path, ha, hm⟩
    cases hg : pathGlob j glob with
    | error p => rw [pathGlob_refused hj hg path hm] at ha; contradiction
    | ok key => exact ⟨key, rfl⟩

/-- `pathGlobs` loads every pattern's key exactly when a path the proxy accepts matches each, and otherwise fails. -/
theorem pathGlobs_ok_iff {j : Classes} (hj : j.Facts) {globs keys : List Text} :
    pathGlobs j globs = .ok keys ↔
      keys = globs.map removePrefix ∧
        ∀ glob ∈ globs, ∃ path, accepts j path = true ∧ Glob (removePrefix glob) (pathKey path) := by
  induction globs generalizing keys with
  | nil =>
    simp only [pathGlobs, List.mapM_nil, List.map_nil, List.not_mem_nil, false_implies, implies_true, and_true]
    constructor
    · intro h; cases h; rfl
    · rintro rfl; rfl
  | cons glob globs ih =>
    have hcons : pathGlobs j (glob :: globs) =
        (pathGlob j glob).bind fun key => (pathGlobs j globs).bind fun keys => .ok (key :: keys) := by
      rw [pathGlobs, List.mapM_cons]; rfl
    rw [hcons]
    cases hg : pathGlob j glob with
    | error p =>
      simp only [Except.bind, reduceCtorEq, false_iff]
      rintro ⟨-, hall⟩
      obtain ⟨key, hk⟩ := (pathGlob_loads_iff hj).mpr (hall glob (List.mem_cons_self ..))
      rw [hk] at hg; cases hg
    | ok key =>
      have hkey := (pathGlob_loaded hj hg).1
      have hglob := (pathGlob_loads_iff hj).mp ⟨key, hg⟩
      cases hgs : pathGlobs j globs with
      | error p =>
        simp only [Except.bind, reduceCtorEq, false_iff]
        rintro ⟨-, hall⟩
        have := (ih (keys := globs.map removePrefix)).mpr ⟨rfl, fun g hg => hall g (List.mem_cons_of_mem _ hg)⟩
        rw [hgs] at this; cases this
      | ok rest =>
        have ⟨hrest, hall⟩ := (ih (keys := rest)).mp hgs
        simp only [Except.bind, Except.ok.injEq]
        constructor
        · rintro rfl
          refine ⟨by simp [hkey, hrest], fun g hg => ?_⟩
          rcases List.mem_cons.mp hg with rfl | hg
          · exact hglob
          · exact hall g hg
        · rintro ⟨rfl, -⟩
          simp [hkey, hrest]

end PathGlobs

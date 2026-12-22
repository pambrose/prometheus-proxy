import GlobMatch.Proof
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
* `isAuthorized_iff` and `pathGlobs_ok_iff_matches`: end to end, with `GlobMatch.globMatches_iff`, `isAuthorized` lets
  an identity register a path exactly when it has no patterns or one of them matches the path's key, and `pathGlobs`
  loads an identity's patterns exactly when the matcher matches each key it loads with a path the proxy accepts.

Every theorem takes Java's character classes as `Classes.Facts` has them.
-/

namespace PathGlobs

open GlobMatch (glob_nil_left glob_star_iff glob_char_iff charMatchesOver)

/-! ## What a pattern matches -/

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

/-- What a pattern starting with literal units matches starts with them. -/
theorem glob_literal {l b t : Text} (hl : Literal l) (h : Glob (l ++ b) t) : ∃ t', t = l ++ t' ∧ Glob b t' := by
  induction l generalizing t with
  | nil => exact ⟨t, rfl, h⟩
  | cons p l ih =>
    simp only [Literal, List.mem_cons, forall_eq_or_imp] at hl
    obtain ⟨c, t', rfl, hm, h⟩ := (glob_char_iff hl.1.1).mp h
    obtain ⟨t'', rfl, h'⟩ := ih hl.2 h
    exact ⟨t'', by simp_all [charMatchesOver], h'⟩

/-- Literal units within a pattern are within every text it matches. -/
theorem glob_infix {a l b t : Text} (hl : Literal l) (h : Glob (a ++ l ++ b) t) : l <:+: t := by
  rw [List.append_assoc] at h
  obtain ⟨t₁, t₂, rfl, -, h⟩ := glob_append h
  obtain ⟨t', rfl, -⟩ := glob_literal hl h
  exact List.infix_append' ..

/-- A pattern matches itself with an `x` for each `?`. -/
theorem glob_replaceQuestions (g : Text) : Glob g (replaceQuestions g) := by
  induction g with
  | nil => exact .nil
  | cons p g ih =>
    by_cases hs : p = star
    · subst hs
      exact .starMore (.starNone ih)
    · exact .one hs (by by_cases hq : p = quest <;> simp [charMatchesOver, hq]) ih

/-! ## Code points -/

theorem low_of_high {c : UInt16} (h : isHigh c = true) : isLow c = false := by
  simp only [isHigh, isLow, Bool.and_eq_true, decide_eq_true_eq] at h ⊢
  simp only [Bool.and_eq_false_iff, decide_eq_false_iff_not]
  omega

theorem codePoints_append {a b : Text} (hb : ∀ c ∈ b.head?, isLow c = false) :
    codePoints (a ++ b) = codePoints a ++ codePoints b := by
  fun_induction codePoints a with
  | case1 high low rest h ih => simp [codePoints, h, ih]
  | case2 high low rest h ih => simpa [codePoints, h] using ih
  | case3 c => cases b <;> simp_all [codePoints]
  | case4 => rfl

/-- A code point a string makes is one of its units, or a pair of them, a high surrogate and a low one. -/
theorem mem_codePoints {s : Text} {char : Nat} (h : char ∈ codePoints s) :
    (∃ c ∈ s, char = c.toNat) ∨
      ∃ high low, [high, low] <:+: s ∧ isHigh high = true ∧ isLow low = true ∧ char = toCodePoint high low := by
  fun_induction codePoints s with
  | case1 high low rest hp ih =>
    rcases List.mem_cons.mp h with rfl | h
    · exact .inr ⟨high, low, ⟨[], rest, rfl⟩, by simp_all⟩
    · rcases ih h with ⟨c, hc, rfl⟩ | ⟨h', l', hi, h⟩
      · exact .inl ⟨c, by simp [hc], rfl⟩
      · exact .inr ⟨h', l', List.infix_cons (List.infix_cons hi), h⟩
  | case2 high low rest hp ih =>
    rcases List.mem_cons.mp h with rfl | h
    · exact .inl ⟨high, by simp, rfl⟩
    · rcases ih h with ⟨c, hc, rfl⟩ | ⟨h', l', hi, h⟩
      · exact .inl ⟨c, List.mem_cons_of_mem _ hc, rfl⟩
      · exact .inr ⟨h', l', List.infix_cons hi, h⟩
  | case3 c => simp_all
  | case4 => simp at h

/-- A unit that is no surrogate is a code point of every string it's in. -/
theorem unit_mem_codePoints {s : Text} {c : UInt16} (hc : c ∈ s) (hh : isHigh c = false) (hl : isLow c = false) :
    c.toNat ∈ codePoints s := by
  obtain ⟨a, b, rfl⟩ := List.append_of_mem hc
  rw [codePoints_append (by simp [hl])]
  match b with
  | [] => simp [codePoints]
  | l :: b => simp [codePoints, hh]

/-- A high surrogate followed by a low one is a code point of every string they're in. -/
theorem pair_mem_codePoints {s : Text} {high low : UInt16} (hs : [high, low] <:+: s) (hh : isHigh high = true)
    (hl : isLow low = true) : toCodePoint high low ∈ codePoints s := by
  obtain ⟨a, b, rfl⟩ := hs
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
  fun_induction indexOfCodePoint.loop test s index with
  | case1 index hlt char htest =>
    rw [codePoints_step (by simp; omega)]
    simp_all [char]
  | case2 index hlt char htest ih =>
    rw [codePoints_step (by simp; omega)]
    simp_all [char]
  | case3 index hlt => simp [List.drop_eq_nil_of_le (Nat.le_of_not_lt hlt), codePoints]

theorem indexOfCodePoint_eq_none {test : Nat → Bool} {s : Text} :
    indexOfCodePoint test s = none ↔ ∀ char ∈ codePoints s, test char = false := by
  simp [indexOfCodePoint, loop_eq_none]

theorem pathCharacterProblem_eq_none {j : Classes} {s : Text} :
    pathCharacterProblem j s = none ↔ ∀ char ∈ codePoints s, isUnusableInPath j char = false := by
  rw [← indexOfCodePoint_eq_none, pathCharacterProblem]
  split <;> simp_all

/-! ## The characters a path may hold -/

theorem ex_usable {j : Classes} (hj : j.Facts) : isUnusableInPath j ex.toNat = false := by
  simp only [isUnusableInPath, hj.ex]; decide

theorem star_usable {j : Classes} (hj : j.Facts) : isUnusableInPath j star.toNat = false := by
  simp only [isUnusableInPath, hj.star]; decide

theorem surrogate_usable {j : Classes} (hj : j.Facts) {char : Nat} (hlo : 0xD800 ≤ char)
    (hhi : char ≤ 0xDFFF) : isUnusableInPath j char = false := by
  have h1 : char ≠ 63 := by omega
  have h2 : char ≠ 35 := by omega
  simp [isUnusableInPath, isISOControl, hj.surrogate char hlo hhi, quest, h1, h2]
  omega

/-- A unit whose code point a path may not hold is no surrogate. -/
theorem not_surrogate {j : Classes} (hj : j.Facts) {c : UInt16}
    (h : isUnusableInPath j c.toNat = true) : isHigh c = false ∧ isLow c = false := by
  have : ¬(0xD800 ≤ c.toNat ∧ c.toNat ≤ 0xDFFF) := fun ⟨hlo, hhi⟩ => by simp_all [surrogate_usable hj hlo hhi]
  simp only [isHigh, isLow, Bool.and_eq_false_iff, decide_eq_false_iff_not]
  omega

/-! ## A pattern with an `x` for each `?` -/

theorem quest_not_mem (key : Text) : quest ∉ replaceQuestions key := by
  simp only [replaceQuestions, List.mem_map, not_exists, not_and]
  intro c _
  by_cases hc : c = quest <;> simp [hc] <;> decide

/-- A pattern whose form with an `x` for each `?` has no `x` is that form. -/
theorem eq_of_replaceQuestions {l : Text} (hm : ex ∉ replaceQuestions l) : replaceQuestions l = l := by
  induction l <;> simp_all [replaceQuestions]

/-- Literal units with no `x` among them within the pattern with an `x` for each `?` are within every text the pattern
matches. -/
theorem reaches {key t : Text} (hm : Glob key t) {m : Text} (hl : Literal m) (hx : ex ∉ m)
    (h : m <:+: replaceQuestions key) : m <:+: t := by
  obtain ⟨l, ⟨a, b, rfl⟩, rfl⟩ := List.infix_map_iff.mp h
  have he : l.map _ = l := eq_of_replaceQuestions hx
  rw [he] at hl ⊢
  exact glob_infix hl hm

theorem reaches_mem {key t : Text} (hm : Glob key t) {c : UInt16} (hl : Literal [c]) (hx : c ≠ ex)
    (h : c ∈ replaceQuestions key) : c ∈ t := by
  obtain ⟨a, b, he⟩ := List.append_of_mem h
  exact (reaches hm hl (by simp [Ne.symm hx]) ⟨a, b, by simp [he]⟩).subset (List.mem_singleton_self c)

/-! ## Separators and dot segments -/

theorem containsEncoded_iff {digit lower upper : UInt16} {s : Text} :
    containsEncoded digit lower upper s = true ↔ ∃ c, (c = lower ∨ c = upper) ∧ [pct, digit, c] <:+: s := by
  fun_induction containsEncoded digit lower upper s with
  | case1 p d c rest ih =>
    simp only [Bool.or_eq_true, Bool.and_eq_true, beq_iff_eq, ih, List.infix_cons_iff (l₂ := d :: c :: rest),
      List.cons_prefix_cons, List.nil_prefix, and_true]
    grind
  | case2 t ht =>
    simp only [Bool.false_eq_true, false_iff, not_exists, not_and]
    rintro c _ ⟨_ | ⟨_, _ | ⟨_, _ | ⟨_, a⟩⟩⟩, b, rfl⟩ <;> exact ht _ _ _ _ rfl

/-- Every unit of a segment is in it once `%2e` is a `.`, or is one of the units `%2e` is made of. -/
theorem mem_replaceDots {s : Text} {u : UInt16} (h : u ∈ s) :
    u ∈ replaceDots s ∨ u = pct ∨ u = two ∨ u = 0x65 ∨ u = 0x45 := by
  fun_induction replaceDots s <;> grind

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
  · exact absurd (hu ex hx) (by decide)
  · exact absurd (hu semi hs) (by decide)

theorem substringBefore_replaceQuestions (key : Text) :
    substringBefore semi (replaceQuestions key) = replaceQuestions (substringBefore semi key) := by
  simp only [substringBefore, replaceQuestions, List.takeWhile_map]
  congr 2
  funext c
  by_cases hc : c = quest <;> simp [hc] <;> decide

theorem takeWhile_semi {d t : Text} (hd : semi ∉ d) (ht : t = [] ∨ ∃ t', t = semi :: t') :
    substringBefore semi (d ++ t) = d := by
  rw [substringBefore, List.takeWhile_append_of_pos fun c hc => by simpa using ne_of_mem_of_not_mem hc hd]
  rcases ht with rfl | ⟨t', rfl⟩ <;> simp

/-! ## A pattern no path the proxy accepts matches -/

/-- A character a path may not hold, in the pattern with an `x` for each `?`, is in every text the pattern matches. -/
theorem character_reaches {j : Classes} (hj : j.Facts) {key t : Text} (hm : Glob key t) {char : Nat}
    (hmem : char ∈ codePoints (replaceQuestions key)) (hun : isUnusableInPath j char = true) :
    ∃ char ∈ codePoints t, isUnusableInPath j char = true := by
  rcases mem_codePoints hmem with ⟨c, hc, rfl⟩ | ⟨high, low, hi, hh, hl, rfl⟩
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
    exact ⟨_, pair_mem_codePoints (reaches hm hlit hx hi) hh hl, hun⟩

/-- A separator, in the pattern with an `x` for each `?`, is in every text the pattern matches. -/
theorem separator_reaches {key t : Text} (hm : Glob key t) (h : hasSeparator (replaceQuestions key) = true) :
    hasSeparator t = true := by
  have encoded : ∀ {digit lower upper : UInt16},
      (∀ c, c = lower ∨ c = upper → Literal [pct, digit, c] ∧ ex ∉ [pct, digit, c]) →
      containsEncoded digit lower upper (replaceQuestions key) = true → containsEncoded digit lower upper t = true := by
    intro digit lower upper hl h
    obtain ⟨c, hc, he⟩ := containsEncoded_iff.mp h
    exact containsEncoded_iff.mpr ⟨c, hc, reaches hm (hl c hc).1 (hl c hc).2 he⟩
  simp only [hasSeparator, Bool.or_eq_true, List.contains_iff_mem] at h ⊢
  rcases h with ((h | h) | h) | h
  · exact .inl (.inl (.inl (reaches_mem hm (by simp [Literal, slash, star, quest]) (by decide) h)))
  · exact .inl (.inl (.inr (reaches_mem hm (by simp [Literal, backslash, star, quest]) (by decide) h)))
  · exact .inl (.inr (encoded (by rintro c (rfl | rfl) <;> simp [Literal, pct, two, star, quest, ex]) h))
  · exact .inr (encoded (by rintro c (rfl | rfl) <;> simp [Literal, pct, five, star, quest, ex]) h)

/-- A dot segment, in the pattern with an `x` for each `?`, is every matched text's, before its first `;`. -/
theorem dotSegment_reaches {key t : Text} (hm : Glob key t)
    (h : isDotSegment (substringBefore semi (replaceQuestions key)) = true) :
    isDotSegment (substringBefore semi t) = true := by
  rw [substringBefore_replaceQuestions] at h
  obtain ⟨hl, hx, hs⟩ := dots_literal h
  rw [eq_of_replaceQuestions hx] at h hl hs
  rw [← List.takeWhile_append_dropWhile (p := (· != semi)) (l := key)] at hm
  obtain ⟨t', rfl, hrest⟩ := glob_literal hl hm
  rw [takeWhile_semi hs]
  · exact h
  · cases hr : key.dropWhile (· != semi) with
    | nil => exact .inl (glob_nil_left.mp (hr ▸ hrest))
    | cons r rest =>
      have hsemi : r = semi := by
        simpa [hr] using List.head_dropWhile_not (· != semi) (l := key) (by simp [hr])
      subst hsemi
      rw [hr] at hrest
      obtain ⟨c, t'', rfl, hc, -⟩ := (glob_char_iff (by decide)).mp hrest
      simp only [charMatchesOver, show (semi == quest) = false by decide, Bool.false_or, beq_iff_eq] at hc
      exact .inr ⟨t'', by rw [hc]⟩

/-- What `pathProblem` finds in a pattern with an `x` for each `?` it finds in every text the pattern matches. -/
theorem problem_reaches {j : Classes} (hj : j.Facts) {key t : Text} (hm : Glob key t)
    (hp : pathProblem j (replaceQuestions key) ≠ none) : pathProblem j t ≠ none := by
  simp only [pathProblem, ne_eq, Option.or_eq_none_iff, Classical.not_and_iff_not_or_not] at hp ⊢
  refine hp.imp (fun hc => ?_) fun hs => ?_
  · simp only [pathCharacterProblem_eq_none, Classical.not_forall, Bool.not_eq_false, exists_prop] at hc ⊢
    obtain ⟨char, hmem, hun⟩ := hc
    exact character_reaches hj hm hmem hun
  · have := separator_reaches hm
    have := dotSegment_reaches hm
    simp only [segmentProblem] at hs ⊢
    grind

/-! ## The patterns `pathGlobs` loads -/

theorem pathKey_slash (key : Text) : pathKey (slash :: key) = key := by
  simp [pathKey, removePrefix]

theorem accepts_eq_false {j : Classes} {path : Text} (h : pathProblem j (pathKey path) ≠ none) :
    accepts j path = false := by
  simp only [accepts, formRejection]
  split <;> simp [Option.isSome_iff_ne_none, h]

/-- A pattern `pathGlob` refuses matches no path the proxy accepts. -/
theorem pathGlob_refused {j : Classes} (hj : j.Facts) {glob : Text} {p : Problem} (h : pathGlob j glob = .error p)
    (path : Text) (hm : Glob (removePrefix glob) (pathKey path)) : accepts j path = false := by
  simp only [pathGlob] at h
  by_cases hk : removePrefix glob = []
  · rw [hk, glob_nil_left] at hm
    simp [accepts, formRejection, hm, isBlank]
  · refine accepts_eq_false (problem_reaches hj hm fun hp => ?_)
    simp [hk, hp] at h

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
    have hchar := pathCharacterProblem_eq_none.mp (Option.or_eq_none_iff.mp heq).1
    have hblank : isBlank j (replaceQuestions (removePrefix glob)) = false := by
      obtain ⟨c, hc⟩ := List.exists_mem_of_ne_nil (replaceQuestions (removePrefix glob))
        (by simpa [replaceQuestions, List.isEmpty_iff] using hk)
      refine List.all_eq_false.mpr ⟨c, hc, fun hw => ?_⟩
      have hun : isUnusableInPath j c.toNat = true := by
        simp only [Classes.isKotlinWhitespace, Bool.or_eq_true] at hw
        rcases hw with hw | hw <;> simp [isUnusableInPath, hw]
      have ⟨hh, hl⟩ := not_surrogate hj hun
      simp [hchar _ (unit_mem_codePoints hc hh hl)] at hun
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
  simp only [← pathGlob_loads_iff hj]
  induction globs generalizing keys with
  | nil => simp [pathGlobs, pure, Except.pure, eq_comm]
  | cons glob globs ih =>
    have hcons : pathGlobs j (glob :: globs) =
        (pathGlob j glob).bind fun key => (pathGlobs j globs).bind fun keys => .ok (key :: keys) := by
      rw [pathGlobs, List.mapM_cons]; rfl
    rw [hcons]
    cases hg : pathGlob j glob with
    | error p => simp_all [Except.bind]
    | ok key =>
      obtain rfl := (pathGlob_loaded hj hg).1
      cases hgs : pathGlobs j globs with
      | error p =>
        have := (ih (keys := globs.map removePrefix)).mpr
        simp_all [Except.bind]
      | ok rest =>
        obtain ⟨rfl, hall⟩ := ih.mp hgs
        simp only [Except.bind, Except.ok.injEq, List.mem_cons, forall_eq_or_imp]
        exact ⟨fun h => ⟨h.symm, ⟨_, hg⟩, hall⟩, fun h => h.1.symm⟩

/-! ## The matcher, end to end -/

/-- An identity may register a path exactly when it has no patterns, or one of them matches the path's key. -/
theorem isAuthorized_iff (keys : List Text) (path : Text) :
    isAuthorized keys path = true ↔ keys = [] ∨ ∃ key ∈ keys, Glob key (pathKey path) := by
  simp [isAuthorized, pathKey, GlobMatch.globMatches_iff]

/-- `pathGlobs` loads an identity's patterns exactly when the proxy's matcher matches each key it loads with a path the
proxy accepts, so each lets the identity register such a path. -/
theorem pathGlobs_ok_iff_matches {j : Classes} (hj : j.Facts) {globs keys : List Text} :
    pathGlobs j globs = .ok keys ↔
      keys = globs.map removePrefix ∧
        ∀ key ∈ keys, ∃ path, accepts j path = true ∧ globMatches key (pathKey path) = true := by
  simp +contextual [pathGlobs_ok_iff hj, GlobMatch.globMatches_iff]

end PathGlobs

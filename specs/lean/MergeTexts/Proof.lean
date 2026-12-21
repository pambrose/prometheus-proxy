import MergeTexts.Model

/-!
# The merge loses no text, and ends with one `# EOF`

* `endsWithEofLine_iff`: a text ends with an `# EOF` line exactly when its last line is `# EOF`, the fix's statement.
* `merge_spec`: the merge of two bodies or more that aren't empty is what it keeps of each, the empty ones left out,
  joined by newlines, then an `# EOF` line exactly when some body's last line, once its whitespace at its end is off,
  is `# EOF`.
* `keep_spec`, `keep_prefix`, `keep_trimmed`: what it keeps of a body is the start of the body: the body without its
  whitespace at its end, and then, when that ends with an `# EOF` line, without that line and the whitespace before
  it.
* `merge_eofLast`: when no body has an `# EOF` line but its last, the merge has none but its last. A line counts as
  `# EOF` with whitespace at its end too, as the merge counts a body's last line: the whitespace before a body's last
  `# EOF` line goes with it, the end of the line before it included, so that line, if it's `# EOF `, becomes `# EOF`.
* `merge_noEmptyLine`: when no body has an empty line before its whitespace at its end, the merge has none, unless
  it's empty.
* `merge_one`, `merge_none`: a single body that isn't empty comes back as it is, and bodies that are all empty give an
  empty one.

Lines are what lies between a text's newlines (`lines`, Lean's `splitOn`).
-/

namespace MergeTexts

variable {ws : Char → Bool}

/-! ## Lines -/

theorem lines_append_nl (a b : Text) : lines (a ++ '\n' :: b) = lines a ++ lines b :=
  List.splitOn_append_cons_self a b

theorem lines_of_not_mem {s : Text} (h : '\n' ∉ s) : lines s = [s] := List.splitOn_eq_singleton h

theorem lines_ne_nil (s : Text) : lines s ≠ [] := List.splitOn_ne_nil _ _

theorem eof_eq : eof = ['#', ' ', 'E', 'O', 'F'] := rfl

theorem lines_eof : lines eof = [eof] := lines_of_not_mem (by decide)

/-- A text has no newline, or a last one. -/
theorem last_newline : ∀ s : Text, '\n' ∉ s ∨ ∃ p q, s = p ++ '\n' :: q ∧ '\n' ∉ q
  | [] => .inl (by simp)
  | c :: s => by
    rcases last_newline s with h | ⟨p, q, rfl, hq⟩
    · by_cases hc : c = '\n'
      · exact .inr ⟨[], s, by simp [hc], h⟩
      · exact .inl (by simp [Ne.symm hc, h])
    · exact .inr ⟨c :: p, q, rfl, hq⟩

/-- A text has no newline, or a first one. -/
theorem first_newline : ∀ s : Text, '\n' ∉ s ∨ ∃ p q, s = p ++ '\n' :: q ∧ '\n' ∉ p
  | [] => .inl (by simp)
  | c :: s => by
    by_cases hc : c = '\n'
    · exact .inr ⟨[], s, by simp [hc], by simp⟩
    · rcases first_newline s with h | ⟨p, q, rfl, hp⟩
      · exact .inl (by simp [Ne.symm hc, h])
      · exact .inr ⟨c :: p, q, rfl, by simp [Ne.symm hc, hp]⟩

/-- Text without a newline added to a text's end goes on its last line. -/
theorem lines_append_of_not_mem (k : Text) {u : Text} (hu : '\n' ∉ u) :
    ∃ init last, lines k = init ++ [last] ∧ lines (k ++ u) = init ++ [last ++ u] := by
  rcases last_newline k with hk | ⟨p, q, rfl, hq⟩
  · exact ⟨[], k, lines_of_not_mem hk, lines_of_not_mem (by simp [hk, hu])⟩
  · refine ⟨lines p, q, by rw [lines_append_nl, lines_of_not_mem hq], ?_⟩
    rw [List.append_assoc, List.cons_append, lines_append_nl, lines_of_not_mem (s := q ++ u) (by simp [hq, hu])]

theorem intercalate_append_single (c : Char) (y : Text) :
    ∀ {xs : List Text}, xs ≠ [] → [c].intercalate (xs ++ [y]) = [c].intercalate xs ++ c :: y
  | [], h => absurd rfl h
  | [x], _ => by simp [List.intercalate_cons_cons]
  | x :: x' :: xs, _ => by
    rw [List.cons_append, List.cons_append, List.intercalate_cons_cons, List.intercalate_cons_cons,
      ← List.cons_append, intercalate_append_single c y (List.cons_ne_nil x' xs)]
    simp

theorem lines_intercalate : ∀ {xs : List Text}, xs ≠ [] → lines (['\n'].intercalate xs) = xs.flatMap lines
  | [], h => absurd rfl h
  | [x], _ => by simp
  | x :: x' :: xs, _ => by
    rw [List.intercalate_cons_cons, List.append_assoc, List.singleton_append, lines_append_nl,
      lines_intercalate (List.cons_ne_nil x' xs)]
    simp [List.flatMap_cons]

/-! ## `endsWithEofLine` -/

/-- At a text's end, `Exposition.endsWithEofLine` finds `# EOF` alone or after a newline. -/
theorem endsWithEofLine_suffix (s : Text) : endsWithEofLine s = true ↔ s = eof ∨ '\n' :: eof <:+ s := by
  constructor
  · intro h
    simp only [endsWithEofLine, Bool.and_eq_true, decide_eq_true_eq, Bool.or_eq_true, beq_iff_eq,
      List.isPrefixOf_iff_prefix] at h
    obtain ⟨⟨hle, hp⟩, hn⟩ := h
    have hd : s.drop (s.length - eof.length) = eof := (hp.eq_of_length (by simp; omega)).symm
    have hs := List.take_append_drop (s.length - eof.length) s
    rw [hd] at hs
    by_cases h0 : s.length - eof.length = 0
    · rw [h0, List.take_zero, List.nil_append] at hs
      exact .inl hs.symm
    · have hc : s[s.length - eof.length - 1]? = some '\n' := by simpa [h0] using hn
      refine .inr ⟨s.take (s.length - eof.length - 1), ?_⟩
      rw [show s.length - eof.length = s.length - eof.length - 1 + 1 by omega, List.take_add_one, hc] at hs
      simpa using hs
  · rintro (rfl | ⟨p, rfl⟩)
    · decide
    · simp [endsWithEofLine, eof_eq]

theorem eof_cases {t : Text} (h : endsWithEofLine t = true) : t = eof ∨ ∃ p, t = p ++ '\n' :: eof :=
  ((endsWithEofLine_suffix t).mp h).imp id fun ⟨p, hp⟩ => ⟨p, hp.symm⟩

/-- **The fix.** A text ends with an `# EOF` line exactly when its last line is `# EOF`. -/
theorem endsWithEofLine_iff (s : Text) : endsWithEofLine s = true ↔ (lines s).getLast? = some eof := by
  constructor
  · intro h
    rcases eof_cases h with rfl | ⟨p, rfl⟩
    · simp [lines_eof]
    · simp [lines_append_nl, lines_eof]
  · intro h
    obtain ⟨init, hinit⟩ := List.getLast?_eq_some_iff.mp h
    have hs := List.intercalate_splitOn (xs := s) '\n'
    change ['\n'].intercalate (lines s) = s at hs
    rw [hinit] at hs
    rw [endsWithEofLine_suffix]
    by_cases hi : init = []
    · subst hi; simp at hs; exact .inl hs.symm
    · rw [intercalate_append_single _ _ hi] at hs
      exact .inr ⟨_, hs⟩

theorem withoutEofLine_eof : withoutEofLine eof = [] := by decide

theorem withoutEofLine_line (p : Text) : withoutEofLine (p ++ '\n' :: eof) = p ++ ['\n'] := by
  have : endsWithEofLine (p ++ '\n' :: eof) = true := (endsWithEofLine_suffix _).mpr (.inr ⟨p, rfl⟩)
  simp only [withoutEofLine, this, ↓reduceIte]
  rw [show p ++ '\n' :: eof = (p ++ ['\n']) ++ eof by simp]
  exact List.take_left' (by simp; omega)

/-! ## `trimEnd` -/

/-- A text is its trimmed text, then whitespace. -/
theorem trimEnd_append_ws (s : Text) : ∃ u, s = trimEnd ws s ++ u ∧ ∀ c ∈ u, ws c = true := by
  refine ⟨(s.reverse.takeWhile ws).reverse, ?_, ?_⟩
  · rw [trimEnd, ← List.reverse_append, List.takeWhile_append_dropWhile, List.reverse_reverse]
  · intro c hc
    exact List.all_eq_true.mp List.all_takeWhile c (List.mem_reverse.mp hc)

/-- A trimmed text ends in a character that isn't whitespace, or is empty. -/
theorem trimEnd_getLast? {s : Text} {c : Char} (h : (trimEnd ws s).getLast? = some c) : ws c = false := by
  have := List.head?_dropWhile_not ws s.reverse
  rw [trimEnd, List.getLast?_reverse] at h
  rw [h] at this
  exact this

theorem trimEnd_append_of_ws (s : Text) {u : Text} (hu : ∀ c ∈ u, ws c = true) :
    trimEnd ws (s ++ u) = trimEnd ws s := by
  rw [trimEnd, List.reverse_append, List.dropWhile_append_of_pos (by simpa using hu), ← trimEnd]

theorem dropWhile_dropWhile (p : Char → Bool) : ∀ l : Text, (l.dropWhile p).dropWhile p = l.dropWhile p
  | [] => rfl
  | x :: xs => by
    by_cases h : p x
    · simp [h, dropWhile_dropWhile p xs]
    · simp [h]

theorem trimEnd_trimEnd (s : Text) : trimEnd ws (trimEnd ws s) = trimEnd ws s := by
  simp [trimEnd, dropWhile_dropWhile]

theorem trimEnd_eof (hF : ws 'F' = false) : trimEnd ws eof = eof := by
  simp [trimEnd, eof_eq, hF]

/-- A trimmed text's lines: all but its last are the text's, and its last is one of the text's without whitespace at
its end. -/
theorem lines_trimEnd (s : Text) :
    ∃ init last, lines (trimEnd ws s) = init ++ [last] ∧ (∀ l ∈ init, l ∈ lines s) ∧
      ∃ u, last ++ u ∈ lines s ∧ ∀ c ∈ u, ws c = true := by
  obtain ⟨u, hs, hu⟩ := trimEnd_append_ws (ws := ws) s
  rcases first_newline u with hn | ⟨u1, u2, rfl, hu1⟩
  · obtain ⟨init, last, hk, hku⟩ := lines_append_of_not_mem (trimEnd ws s) hn
    have hl : lines s = init ++ [last ++ u] := by rw [← hku, ← hs]
    exact ⟨init, last, hk, fun l h => by simp [hl, h], u, by simp [hl], hu⟩
  · obtain ⟨init, last, hk, hku⟩ := lines_append_of_not_mem (trimEnd ws s) hu1
    have hl : lines s = init ++ [last ++ u1] ++ lines u2 := by
      rw [← hku, ← lines_append_nl, List.append_assoc, ← hs]
    exact ⟨init, last, hk, fun l h => by simp [hl, h], u1, by simp [hl], fun c hc => hu c (by simp [hc])⟩

/-- A text that doesn't end in a newline doesn't end in an empty line. -/
theorem lines_getLast?_ne_nil {k : Text} (hk : k ≠ []) (hl : k.getLast? ≠ some '\n') :
    (lines k).getLast? ≠ some [] := by
  rcases last_newline k with hn | ⟨p, q, rfl, hq⟩
  · simp [lines_of_not_mem hn, hk]
  · rw [lines_append_nl, lines_of_not_mem hq]
    intro h
    simp only [List.getLast?_append, List.getLast?_singleton, Option.some_or, Option.some.injEq] at h
    subst h
    simp at hl

/-! ## What the merge keeps of a body -/

theorem keep_nil : keep ws [] = [] := rfl

theorem keep_of_eof {b : Text} (ht : trimEnd ws b = eof) : keep ws b = [] := by
  simp only [keep, ht, withoutEofLine_eof]
  rfl

theorem keep_of_line (hnl : ws '\n' = true) {b p : Text} (ht : trimEnd ws b = p ++ '\n' :: eof) :
    keep ws b = trimEnd ws p := by
  simp only [keep, ht, withoutEofLine_line]
  exact trimEnd_append_of_ws p (by simp [hnl])

theorem keep_of_not {b : Text} (h : ¬endsWithEofLine (trimEnd ws b) = true) : keep ws b = trimEnd ws b := by
  simp only [keep, withoutEofLine, h]
  exact trimEnd_trimEnd b

/-- What the merge keeps of a body is the start of the body. -/
theorem keep_prefix (b : Text) : keep ws b <+: b := by
  have trimEnd_prefix (s : Text) : trimEnd ws s <+: s := by
    obtain ⟨u, hs, -⟩ := trimEnd_append_ws (ws := ws) s
    exact ⟨u, hs.symm⟩
  have without_prefix (s : Text) : withoutEofLine s <+: s := by
    unfold withoutEofLine
    split
    · exact List.take_prefix _ _
    · exact List.prefix_refl s
  exact (trimEnd_prefix _).trans ((without_prefix _).trans (trimEnd_prefix _))

/-- It has no whitespace at its end. -/
theorem keep_trimmed (b : Text) : trimEnd ws (keep ws b) = keep ws b := trimEnd_trimEnd _

/-- It's the body without whitespace at its end, unless that ends with an `# EOF` line: then it's that without the
line and the whitespace before it. -/
theorem keep_spec (hnl : ws '\n' = true) (b : Text) :
    ((lines (trimEnd ws b)).getLast? ≠ some eof ∧ keep ws b = trimEnd ws b) ∨
    ((lines (trimEnd ws b)).getLast? = some eof ∧
      ∃ w, (∀ c ∈ w, ws c = true) ∧ trimEnd ws b = keep ws b ++ w ++ eof) := by
  by_cases h : endsWithEofLine (trimEnd ws b) = true
  · refine .inr ⟨(endsWithEofLine_iff _).mp h, ?_⟩
    rcases eof_cases h with ht | ⟨p, ht⟩
    · exact ⟨[], by simp, by rw [keep_of_eof ht, ht]; rfl⟩
    · obtain ⟨u, hp, hu⟩ := trimEnd_append_ws (ws := ws) p
      refine ⟨u ++ ['\n'], ?_, ?_⟩
      · intro c hc
        rcases List.mem_append.mp hc with hc | hc
        · exact hu c hc
        · rw [List.mem_singleton.mp hc]; exact hnl
      · rw [keep_of_line hnl ht, ht]
        conv => lhs; rw [hp]
        simp
  · exact .inl ⟨fun h' => h ((endsWithEofLine_iff _).mpr h'), keep_of_not h⟩

/-- Every line of what the merge keeps of a body is a line of the body, or one without whitespace at its end, but for
its last `# EOF` line. -/
theorem keep_lines (hnl : ws '\n' = true) (hF : ws 'F' = false) (b : Text)
    (hb : ∀ l ∈ (lines (trimEnd ws b)).dropLast, trimEnd ws l ≠ eof) :
    ∀ l ∈ lines (keep ws b), l ≠ eof := by
  intro l hl hle
  subst hle
  by_cases h : endsWithEofLine (trimEnd ws b) = true
  · rcases eof_cases h with ht | ⟨p, ht⟩
    · rw [keep_of_eof ht] at hl
      simp [lines, eof_eq] at hl
    · rw [keep_of_line hnl ht] at hl
      rw [ht, lines_append_nl, lines_eof, List.dropLast_concat] at hb
      obtain ⟨init, last, hlk, hinit, u, hlast, hu⟩ := lines_trimEnd (ws := ws) p
      rw [hlk, List.mem_append, List.mem_singleton] at hl
      rcases hl with hl | hl
      · exact hb eof (hinit eof hl) (trimEnd_eof hF)
      · exact hb _ hlast (by rw [trimEnd_append_of_ws _ hu, ← hl, trimEnd_eof hF])
  · rw [keep_of_not h] at hl
    have hlast : (lines (trimEnd ws b)).getLast? ≠ some eof := fun h' => h ((endsWithEofLine_iff _).mpr h')
    rcases List.eq_nil_or_concat (lines (trimEnd ws b)) with hn | ⟨init, last, hil⟩
    · exact lines_ne_nil _ hn
    · rw [hil, List.concat_eq_append] at hl hb hlast
      rw [List.dropLast_concat] at hb
      rw [List.mem_append, List.mem_singleton] at hl
      rcases hl with hl | hl
      · exact hb eof hl (trimEnd_eof hF)
      · exact hlast (by simp [hl])

/-- What the merge keeps of a body has an empty line only where the body has one, before its whitespace at its end. -/
theorem keep_lines_ne_nil (hnl : ws '\n' = true) (b : Text)
    (hb : trimEnd ws b ≠ [] → [] ∉ lines (trimEnd ws b)) (hk : keep ws b ≠ []) : [] ∉ lines (keep ws b) := by
  by_cases h : endsWithEofLine (trimEnd ws b) = true
  · rcases eof_cases h with ht | ⟨p, ht⟩
    · exact absurd (keep_of_eof ht) hk
    · have hbl := hb (by simp [ht])
      rw [ht, lines_append_nl] at hbl
      rw [keep_of_line hnl ht] at hk ⊢
      obtain ⟨init, last, hlk, hinit, -⟩ := lines_trimEnd (ws := ws) p
      have hne := lines_getLast?_ne_nil hk fun h' => by
        have := trimEnd_getLast? h'
        rw [hnl] at this
        exact Bool.noConfusion this
      rw [hlk] at hne ⊢
      rw [List.mem_append, List.mem_singleton]
      rintro (hl | hl)
      · exact hbl (List.mem_append_left _ (hinit _ hl))
      · exact hne (by simp [hl])
  · rw [keep_of_not h] at hk ⊢
    exact hb hk

/-! ## The merge -/

theorem filter_map_filter (results : List Text) :
    ((results.filter (!·.isEmpty)).map (keep ws)).filter (!·.isEmpty) =
      (results.map (keep ws)).filter (!·.isEmpty) := by
  induction results with
  | nil => rfl
  | cons b bs ih =>
    cases b with
    | nil => simpa [keep_nil] using ih
    | cons c cs => simp [List.filter_cons, ih]

/-- **No text is lost.** The merge of two bodies or more that aren't empty is what it keeps of each, the empty ones
left out, joined by newlines, and then an `# EOF` line exactly when some body's last line, once its whitespace at its
end is off, is `# EOF`. -/
theorem merge_spec (results : List Text) (h2 : 2 ≤ (results.filter (!·.isEmpty)).length) :
    mergeContentTexts ws results =
      ['\n'].intercalate ((results.map (keep ws)).filter (!·.isEmpty) ++
        if ∃ b ∈ results, (lines (trimEnd ws b)).getLast? = some eof then [eof] else []) := by
  have hne : (results.filter (!·.isEmpty)).isEmpty = false :=
    List.isEmpty_eq_false_iff.mpr (List.ne_nil_of_length_pos (by omega))
  have hn1 : ((results.filter (!·.isEmpty)).length == 1) = false := by
    simp only [beq_eq_false_iff_ne]; omega
  have hstripped : (((results.filter (!·.isEmpty)).map (trimEnd ws)).map
      fun t => trimEnd ws (withoutEofLine t)).filter (!·.isEmpty) = (results.map (keep ws)).filter (!·.isEmpty) := by
    rw [List.map_map]
    exact filter_map_filter results
  have hhas : ((results.filter (!·.isEmpty)).map (trimEnd ws)).any endsWithEofLine =
      decide (∃ b ∈ results, (lines (trimEnd ws b)).getLast? = some eof) := by
    rw [Bool.eq_iff_iff, List.any_eq_true, decide_eq_true_iff]
    simp only [List.mem_map, List.mem_filter]
    constructor
    · rintro ⟨_, ⟨b, ⟨hb, -⟩, rfl⟩, h⟩
      exact ⟨b, hb, (endsWithEofLine_iff _).mp h⟩
    · rintro ⟨b, hb, h⟩
      refine ⟨_, ⟨b, ⟨hb, ?_⟩, rfl⟩, (endsWithEofLine_iff _).mpr h⟩
      cases b with
      | nil => simp [trimEnd, lines, eof_eq] at h
      | cons => rfl
  simp only [mergeContentTexts, hne, hn1, hstripped, hhas]
  generalize (results.map (keep ws)).filter (!·.isEmpty) = kept
  by_cases hP : ∃ b ∈ results, (lines (trimEnd ws b)).getLast? = some eof
  · simp only [hP, decide_true, Bool.not_true, Bool.false_eq_true, ↓reduceIte]
    cases kept with
    | nil => simp
    | cons x xs =>
      simp only [List.isEmpty_cons, Bool.false_eq_true, ↓reduceIte]
      rw [intercalate_append_single _ _ (List.cons_ne_nil x xs)]
  · simp [hP]

/-- A single body that isn't empty comes back as it is. -/
theorem merge_one (results : List Text) {b : Text} (h : results.filter (!·.isEmpty) = [b]) :
    mergeContentTexts ws results = b := by
  simp [mergeContentTexts, h]

/-- Bodies that are all empty give an empty body. -/
theorem merge_none (results : List Text) (h : ∀ b ∈ results, b = []) : mergeContentTexts ws results = [] := by
  have : results.filter (!·.isEmpty) = [] := List.filter_eq_nil_iff.mpr fun b hb => by simp [h b hb]
  simp [mergeContentTexts, this]

/-- **One `# EOF`, at the end.** When no body has an `# EOF` line but its last, the whitespace at each line's end
aside, the merge of two bodies or more has none but its last. -/
theorem merge_eofLast (hnl : ws '\n' = true) (hF : ws 'F' = false) (results : List Text)
    (h2 : 2 ≤ (results.filter (!·.isEmpty)).length)
    (hlines : ∀ b ∈ results, ∀ l ∈ (lines (trimEnd ws b)).dropLast, trimEnd ws l ≠ eof) :
    ∀ l ∈ (lines (mergeContentTexts ws results)).dropLast, l ≠ eof := by
  rw [merge_spec results h2]
  have hkept : ∀ x ∈ (results.map (keep ws)).filter (!·.isEmpty), ∀ l ∈ lines x, l ≠ eof := by
    intro x hx
    obtain ⟨⟨b, hb, rfl⟩, -⟩ := by simpa only [List.mem_filter, List.mem_map] using hx
    exact keep_lines hnl hF b (hlines b hb)
  generalize (results.map (keep ws)).filter (!·.isEmpty) = kept at hkept
  split
  · rw [lines_intercalate (by simp), List.flatMap_append]
    simp only [List.flatMap_cons, List.flatMap_nil, lines_eof, List.append_nil, List.dropLast_concat]
    intro l hl
    obtain ⟨x, hx, hl⟩ := List.mem_flatMap.mp hl
    exact hkept x hx l hl
  · rw [List.append_nil]
    by_cases hn : kept = []
    · subst hn
      simp [lines]
    · rw [lines_intercalate hn]
      intro l hl
      obtain ⟨x, hx, hl⟩ := List.mem_flatMap.mp (List.dropLast_subset _ hl)
      exact hkept x hx l hl

/-- **No empty line.** When no body has an empty line before its whitespace at its end, the merge of two bodies or
more has none, unless it's empty. -/
theorem merge_noEmptyLine (hnl : ws '\n' = true) (results : List Text)
    (h2 : 2 ≤ (results.filter (!·.isEmpty)).length)
    (hlines : ∀ b ∈ results, trimEnd ws b ≠ [] → [] ∉ lines (trimEnd ws b))
    (hm : mergeContentTexts ws results ≠ []) : [] ∉ lines (mergeContentTexts ws results) := by
  rw [merge_spec results h2] at hm ⊢
  have hkept : ∀ x ∈ (results.map (keep ws)).filter (!·.isEmpty), [] ∉ lines x := by
    intro x hx
    obtain ⟨⟨b, hb, rfl⟩, hk⟩ := by simpa only [List.mem_filter, List.mem_map] using hx
    exact keep_lines_ne_nil hnl b (hlines b hb) (by simpa using hk)
  have htail : ∀ x ∈ (if ∃ b ∈ results, (lines (trimEnd ws b)).getLast? = some eof then [eof] else []),
      [] ∉ lines x := by
    split
    · intro x hx
      rw [List.mem_singleton.mp hx, lines_eof]
      decide
    · simp
  generalize (results.map (keep ws)).filter (!·.isEmpty) = kept at hkept hm
  generalize (if ∃ b ∈ results, (lines (trimEnd ws b)).getLast? = some eof then [eof] else []) = tail
    at hm htail ⊢
  have hpieces : kept ++ tail ≠ [] := fun h => hm (by rw [h]; rfl)
  rw [lines_intercalate hpieces]
  intro h
  obtain ⟨x, hx, hl⟩ := List.mem_flatMap.mp h
  rcases List.mem_append.mp hx with hx | hx
  · exact hkept x hx hl
  · exact htail x hx hl

end MergeTexts

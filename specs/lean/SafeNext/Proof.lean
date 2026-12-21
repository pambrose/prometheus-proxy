import SafeNext.Model

/-!
# A login sends the browser only to a page of the site

* `safeNext_lands`: `safeNext` gives back the `next` it was given only when a browser would follow it to this site, to
  exactly the path before its query or fragment, and that path is one of the site's outside pages or a page of the
  dashboard that isn't its login page. Otherwise it gives the fallback.
* `fallback_lands`: the fallback, the site's home or the dashboard's base, is a page of this site, given a home and a
  base that are paths, as the dashboard's settings make them.
* `safeNext_onSite`: so a browser a login sends anywhere stays on this site.
-/

namespace SafeNext

/-! ## The characters of a plain path -/

theorem plain_chars {ws : Char → Bool} {path : Text} (h : isPlainPath ws path = true) :
    ∀ c ∈ path, c ≠ '\\' ∧ isISOControl c = false ∧ ws c = false := by
  intro c hc
  simp only [isPlainPath, Bool.and_eq_true, List.all_eq_true] at h
  have := h.2 c hc
  simp only [Bool.not_eq_true', Bool.or_eq_false_iff, beq_eq_false_iff_ne, ne_eq] at this
  exact ⟨this.1.1, this.1.2, this.2⟩

theorem not_c0 {ws : Char → Bool} (hws : ws ' ' = true) {c : Char}
    (hc : c ≠ '\\' ∧ isISOControl c = false ∧ ws c = false) :
    c0OrSpace c = false := by
  simp only [c0OrSpace, decide_eq_false_iff_not, Nat.not_le]
  refine Nat.lt_of_not_le fun hle => ?_
  by_cases h32 : c.toNat = 0x20
  · have : c = ' ' := Char.toNat_inj.mp h32
    subst this
    rw [hws] at hc
    exact absurd hc.2.2 (by decide)
  · have : isISOControl c = true := by simp [isISOControl]; omega
    rw [hc.2.1] at this
    cases this

theorem dropWhile_of_all {p : Char → Bool} : ∀ {l : Text}, (∀ c ∈ l, p c = false) → l.dropWhile p = l
  | [], _ => rfl
  | c :: rest, h => by simp [List.dropWhile, h c (by simp)]

theorem prepare_plain {ws : Char → Bool} (hws : ws ' ' = true) {path : Text} (h : isPlainPath ws path = true) :
    prepare path = path := by
  have hc : ∀ c ∈ path, c0OrSpace c = false := fun c hc => not_c0 hws (plain_chars h c hc)
  unfold prepare
  rw [dropWhile_of_all hc, dropWhile_of_all (fun c h => hc c (List.mem_reverse.mp h)), List.reverse_reverse]
  rw [List.filter_eq_self]
  intro c hcp
  have := hc c hcp
  simp only [c0OrSpace, decide_eq_false_iff_not, Nat.not_le] at this
  simp only [tabOrNewline, Bool.not_eq_true', Bool.or_eq_false_iff, beq_eq_false_iff_ne, ne_eq]
  refine ⟨⟨fun h => ?_, fun h => ?_⟩, fun h => ?_⟩ <;> (subst h; simp at this)

theorem plain_shape {ws : Char → Bool} {path : Text} (h : isPlainPath ws path = true) :
    ∃ rest, path = '/' :: rest ∧ ∀ b r, rest = b :: r → b ≠ '/' := by
  simp only [isPlainPath, startsWith, Bool.and_eq_true, Bool.not_eq_true'] at h
  obtain ⟨⟨⟨-, hs⟩, hss⟩, -⟩ := h
  cases path with
  | nil => simp [List.isPrefixOf] at hs
  | cons a rest =>
    simp only [List.isPrefixOf, beq_iff_eq, Bool.and_eq_true, and_true] at hs
    subst hs
    refine ⟨rest, rfl, fun b r hr hb => ?_⟩
    subst hr hb
    simp [List.isPrefixOf] at hss

theorem hasScheme_slash (rest : Text) : hasScheme ('/' :: rest) = false := by
  simp only [hasScheme, Bool.and_eq_false_iff]
  left
  decide

/-! ## Splitting and joining a path -/

theorem splitOn_ne_nil (sep : Char → Bool) : ∀ l : Text, splitOn sep l ≠ []
  | [] => by simp [splitOn]
  | c :: rest => by
    unfold splitOn
    split
    · simp
    · split <;> simp

theorem splitOn_congr {sep₁ sep₂ : Char → Bool} : ∀ {l : Text}, (∀ c ∈ l, sep₁ c = sep₂ c) →
    splitOn sep₁ l = splitOn sep₂ l
  | [], _ => rfl
  | c :: rest, h => by
    have ih := splitOn_congr (l := rest) fun c hc => h c (by simp [hc])
    simp only [splitOn, h c (by simp), ih]

theorem joinSlash_cons_head (c : Char) (s : Text) (ss : List Text) :
    joinSlash ((c :: s) :: ss) = c :: joinSlash (s :: ss) := by
  cases ss with
  | nil => rfl
  | cons t ts => simp [joinSlash]

theorem joinSlash_splitOn {sep : Char → Bool} : ∀ {l : Text}, (∀ c ∈ l, sep c = true → c = '/') →
    joinSlash (splitOn sep l) = l
  | [], _ => rfl
  | c :: rest, h => by
    have ih := joinSlash_splitOn (l := rest) fun c hc => h c (by simp [hc])
    unfold splitOn
    split
    · rename_i hsep
      have hc := h c (by simp) hsep
      subst hc
      obtain ⟨t, ts, hts⟩ : ∃ t ts, splitOn sep rest = t :: ts := by
        cases hs : splitOn sep rest with
        | nil => exact absurd hs (splitOn_ne_nil sep rest)
        | cons t ts => exact ⟨t, ts, rfl⟩
      rw [hts] at ih ⊢
      simp [joinSlash, ih]
    · split
      · rename_i s ss hs
        rw [hs] at ih
        rw [joinSlash_cons_head, ih]
      · rename_i hs
        exact absurd hs (splitOn_ne_nil sep rest)

/-- A browser resolves a path with no `.` or `..` segment to itself. -/
theorem resolve_plain : ∀ (segments out : List Text),
    (∀ s ∈ segments, isSingleDot s = false ∧ isDoubleDot s = false) →
    resolve out segments = out ++ segments
  | [], out, _ => by simp [resolve]
  | [s], out, h => by
    have := h s (by simp)
    simp [resolve, this.1, this.2]
  | s :: t :: rest, out, h => by
    have hs := h s (by simp)
    have ih := resolve_plain (t :: rest) (out ++ [s]) fun x hx => h x (List.mem_cons_of_mem s hx)
    simp only [resolve, hs.1, hs.2, Bool.false_eq_true, ↓reduceIte, ih]
    simp

/-- Every segment a browser takes for `.` or `..` is one `isDotSegment` refuses. -/
theorem dot_of_browser_dot {s : Text} (h : isSingleDot s = true ∨ isDoubleDot s = true) : isDotSegment s = true := by
  have hall : ∀ t ∈ dotPieces ++ dotPieces.flatMap (fun a => dotPieces.map (a ++ ·)), isDotSegment t = true := by
    decide
  apply hall
  rcases h with h | h
  · exact List.mem_append_left _ (List.contains_iff_mem.mp h)
  · exact List.mem_append_right _ (List.contains_iff_mem.mp h)


/-! ## Where the browser goes -/

theorem takeWhile_twice : ∀ l : Text,
    (l.takeWhile (· != '?')).takeWhile (· != '#') = l.takeWhile fun c => c != '?' && c != '#'
  | [] => rfl
  | c :: rest => by
    by_cases h1 : c = '?'
    · subst h1; simp [List.takeWhile]
    · by_cases h2 : c = '#'
      · subst h2; simp [List.takeWhile]
      · have e1 : (c != '?') = true := by simpa using h1
        have e2 : (c != '#') = true := by simpa using h2
        simp only [List.takeWhile, e1, e2, Bool.and_self, takeWhile_twice rest]

theorem pagePath_slash (rest : Text) :
    substringBefore '#' (substringBefore '?' ('/' :: rest)) = '/' :: pathPart rest := by
  simp [substringBefore, List.takeWhile, pathPart, takeWhile_twice]

theorem not_slash {ws : Char → Bool} {path : Text} (h : isPlainPath ws path = true) {b : Char} {r : Text}
    (hrest : path = '/' :: b :: r) (hb : ∀ b' r', b :: r = b' :: r' → b' ≠ '/') : isSlash b = false := by
  have hback := (plain_chars h b (by simp [hrest])).1
  have hns := hb b r rfl
  simp [isSlash, hns, hback]

/-- A plain path takes a browser to this site. -/
theorem navigate_plain {ws : Char → Bool} (hws : ws ' ' = true) {path : Text} (h : isPlainPath ws path = true) :
    ∃ p, navigate path = .page p := by
  obtain ⟨rest, hpath, hb⟩ := plain_shape h
  unfold navigate
  rw [prepare_plain hws h, hpath]
  dsimp only
  rw [hasScheme_slash]
  cases rest with
  | nil => exact ⟨_, rfl⟩
  | cons b r =>
    have hbs := not_slash h hpath hb
    have hs : isSlash '/' = true := by decide
    simp only [hs, hbs, ↓reduceIte, Bool.false_eq_true]
    exact ⟨_, rfl⟩

/-- A plain path none of whose segments `isDotSegment` refuses takes a browser to exactly that path, before its query
or fragment. -/
theorem navigate_page {ws : Char → Bool} (hws : ws ' ' = true) {path : Text} (h : isPlainPath ws path = true)
    (hdots : ∀ s ∈ splitOn (· == '/') (substringBefore '#' (substringBefore '?' path)), isDotSegment s = false) :
    navigate path = .page (substringBefore '#' (substringBefore '?' path)) := by
  obtain ⟨rest, hpath, hb⟩ := plain_shape h
  have hchars := plain_chars h
  rw [hpath, pagePath_slash] at hdots ⊢
  unfold navigate
  rw [← hpath, prepare_plain hws h, hpath]
  dsimp only
  rw [hasScheme_slash]
  cases rest with
  | nil => rfl
  | cons b r =>
    have hbs := not_slash h hpath hb
    have hpart : ∀ c ∈ pathPart (b :: r), c ≠ '\\' := fun c hc =>
      (hchars c (by rw [hpath]; exact List.mem_cons_of_mem _ ((List.takeWhile_sublist _).subset hc))).1
    have hsplit : splitOn isSlash (pathPart (b :: r)) = splitOn (· == '/') (pathPart (b :: r)) :=
      splitOn_congr fun c hc => by simp [isSlash, hpart c hc]
    have hsegs :
        ∀ s ∈ splitOn (· == '/') (pathPart (b :: r)), isSingleDot s = false ∧ isDoubleDot s = false := by
      intro s hs
      have hd : isDotSegment s = false := hdots s (by simp [splitOn, hs])
      constructor
      · cases hsd : isSingleDot s
        · rfl
        · rw [dot_of_browser_dot (.inl hsd)] at hd; cases hd
      · cases hdd : isDoubleDot s
        · rfl
        · rw [dot_of_browser_dot (.inr hdd)] at hd; cases hd
    have hs : isSlash '/' = true := by decide
    simp only [hs, hbs, ↓reduceIte, Bool.false_eq_true, Landing.page.injEq, List.cons.injEq, true_and]
    rw [hsplit, resolve_plain _ _ hsegs, List.nil_append, joinSlash_splitOn (fun c _ h => by simpa using h)]

/-- A page of the dashboard at `routeBase`, but its login page. -/
def DashboardPage (pagePath routeBase : Text) : Prop :=
  (routeBase = [] ∨ pagePath = routeBase ∨ routeBase ++ ['/'] <+: pagePath) ∧
    pagePath ≠ routeBase ++ "/login".toList

/-- `safeNext` gives back `next` only when a browser would follow it to this site, to exactly its path before the query
or fragment, which is one of the site's outside pages or a page of the dashboard but its login page; otherwise it gives
the fallback. The outside pages are the site's own, `/screens`, paths with no `.` or `..` segment. -/
theorem safeNext_lands {ws : Char → Bool} (hws : ws ' ' = true) (next : Option Text) (routeBase : Text)
    (outsidePages : List Text) (home : Option Text)
    (houtside : ∀ o ∈ outsidePages, ∀ s ∈ splitOn (· == '/') o, isDotSegment s = false) :
    let r := safeNext ws next routeBase outsidePages home
    let pagePath := substringBefore '#' (substringBefore '?' r)
    (r = next.getD [] ∧ navigate r = .page pagePath ∧
        (pagePath ∈ outsidePages ∨ DashboardPage pagePath routeBase)) ∨
      r = fallback routeBase home := by
  intro r pagePath
  by_cases hc : isPlainPath ws (next.getD []) = true ∧
    isReturnable (substringBefore '#' (substringBefore '?' (next.getD []))) routeBase outsidePages = true
  · have hr : r = next.getD [] := by
      simp only [r, safeNext, hc.1, hc.2, Bool.and_self, ↓reduceIte]
    left
    obtain ⟨hplain, hret⟩ := hc
    refine ⟨hr, ?_⟩
    simp only [pagePath, hr]
    simp only [isReturnable, Bool.or_eq_true, List.contains_iff_mem] at hret
    rcases hret with hout | hdash
    · exact ⟨navigate_page hws hplain (houtside _ hout), .inl hout⟩
    · simp only [isDashboardPage, Bool.and_eq_true, Bool.or_eq_true, List.isEmpty_iff, beq_iff_eq, startsWith,
        List.isPrefixOf_iff_prefix, bne_iff_ne, ne_eq, Bool.not_eq_true', List.any_eq_false] at hdash
      obtain ⟨⟨hunder, hlogin⟩, hdots⟩ := hdash
      refine ⟨navigate_page hws hplain fun s hs => by simpa using hdots s hs, .inr ⟨?_, hlogin⟩⟩
      rcases hunder with (h | h) | h
      · exact .inl h
      · exact .inr (.inl h)
      · exact .inr (.inr h)
  · right
    have hf : (isPlainPath ws (next.getD []) &&
        isReturnable (substringBefore '#' (substringBefore '?' (next.getD []))) routeBase outsidePages) = false := by
      simpa [Bool.and_eq_true] using hc
    simp only [r, safeNext, hf, Bool.false_eq_true, ↓reduceIte]

/-- The fallback is a page of this site, given a home and a base that are paths. -/
theorem fallback_lands {ws : Char → Bool} (hws : ws ' ' = true) {routeBase : Text} {home : Option Text}
    (hbase : routeBase = [] ∨ isPlainPath ws routeBase = true)
    (hhome : ∀ h, home = some h → isPlainPath ws h = true) :
    ∃ p, navigate (fallback routeBase home) = .page p := by
  unfold fallback
  by_cases hb : routeBase = []
  · subst hb
    have hf : (home.filter fun _ => !([] : Text).isEmpty).getD (if ([] : Text).isEmpty then ['/'] else []) = ['/'] := by
      cases home <;> rfl
    rw [hf]
    exact ⟨['/'], by decide⟩
  · have hb' : routeBase.isEmpty = false := by simpa using hb
    cases home with
    | none =>
      simp only [Option.filter_none, Option.getD_none, hb', Bool.false_eq_true, ↓reduceIte]
      exact navigate_plain hws (hbase.resolve_left hb)
    | some h =>
      simp only [Option.filter_some, hb', Bool.not_false, ↓reduceIte, Option.getD_some]
      exact navigate_plain hws (hhome h rfl)

/-- So a browser a login sends anywhere stays on this site. -/
theorem safeNext_onSite {ws : Char → Bool} (hws : ws ' ' = true) (next : Option Text) (routeBase : Text)
    (outsidePages : List Text) (home : Option Text)
    (houtside : ∀ o ∈ outsidePages, ∀ s ∈ splitOn (· == '/') o, isDotSegment s = false)
    (hbase : routeBase = [] ∨ isPlainPath ws routeBase = true)
    (hhome : ∀ h, home = some h → isPlainPath ws h = true) :
    ∃ p, navigate (safeNext ws next routeBase outsidePages home) = .page p := by
  rcases safeNext_lands hws next routeBase outsidePages home houtside with ⟨-, h, -⟩ | h
  · exact ⟨_, h⟩
  · rw [h]
    exact fallback_lands hws hbase hhome

end SafeNext

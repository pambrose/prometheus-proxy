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
  simp_all [isPlainPath, and_assoc]

theorem not_c0 {ws : Char → Bool} (hws : ws ' ' = true) {c : Char}
    (hc : c ≠ '\\' ∧ isISOControl c = false ∧ ws c = false) :
    c0OrSpace c = false := by
  have : c ≠ ' ' := by grind
  have : c.toNat ≠ 0x20 := fun h => this (Char.toNat_inj.mp h)
  simp [isISOControl, c0OrSpace] at hc ⊢
  omega

theorem dropWhile_of_all {p : Char → Bool} : ∀ {l : Text}, (∀ c ∈ l, p c = false) → l.dropWhile p = l
  | [], _ => rfl
  | c :: rest, h => by simp [List.dropWhile, h c (by simp)]

theorem prepare_plain {ws : Char → Bool} (hws : ws ' ' = true) {path : Text} (h : isPlainPath ws path = true) :
    prepare path = path := by
  have hc : ∀ c ∈ path, c0OrSpace c = false := fun c hc => not_c0 hws (plain_chars h c hc)
  unfold prepare
  rw [dropWhile_of_all hc, dropWhile_of_all (by simpa using hc), List.reverse_reverse, List.filter_eq_self]
  intro c hcp
  have := hc c hcp
  simp only [c0OrSpace, decide_eq_false_iff_not, Nat.not_le] at this
  simp only [tabOrNewline, Bool.not_eq_true', Bool.or_eq_false_iff, beq_eq_false_iff_ne, ne_eq]
  refine ⟨⟨?_, ?_⟩, ?_⟩ <;> (rintro rfl; simp at this)

theorem plain_shape {ws : Char → Bool} {path : Text} (h : isPlainPath ws path = true) :
    ∃ rest, path = '/' :: rest ∧ rest.head? ≠ some '/' := by
  simp only [isPlainPath, startsWith, Bool.and_eq_true, Bool.not_eq_true'] at h
  obtain ⟨⟨⟨-, hs⟩, hss⟩, -⟩ := h
  cases path with
  | nil => simp at hs
  | cons a rest => cases rest <;> grind [List.isPrefixOf]

theorem hasScheme_slash (rest : Text) : hasScheme ('/' :: rest) = false := rfl

/-! ## Splitting a path -/

theorem splitOnP_congr {sep₁ sep₂ : Char → Bool} : ∀ {l : Text}, (∀ c ∈ l, sep₁ c = sep₂ c) →
    l.splitOnP sep₁ = l.splitOnP sep₂
  | [], _ => rfl
  | c :: rest, h => by
    have ih := splitOnP_congr (l := rest) fun c hc => h c (by simp [hc])
    simp only [List.splitOnP_cons_eq_ite_modifyHead, h c (by simp), ih]

/-- A browser resolves a path with no `.` or `..` segment to itself. -/
theorem resolve_plain (segments out : List Text)
    (h : ∀ s ∈ segments, isSingleDot s = false ∧ isDoubleDot s = false) :
    resolve out segments = out ++ segments := by
  fun_induction resolve <;> simp_all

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
    simp only [List.takeWhile_cons]
    split <;> split <;> simp_all [takeWhile_twice rest]

theorem pagePath_slash (rest : Text) :
    substringBefore '#' (substringBefore '?' ('/' :: rest)) = '/' :: pathPart rest := by
  simp [substringBefore, List.takeWhile, pathPart, takeWhile_twice]

/-- A plain path takes a browser to this site, at the path it resolves what follows its first slash to. -/
theorem navigate_slash {ws : Char → Bool} (hws : ws ' ' = true) {path : Text} (h : isPlainPath ws path = true) :
    ∃ rest, path = '/' :: rest ∧
      navigate path = .page ('/' :: ['/'].intercalate (resolve [] ((pathPart rest).splitOnP isSlash))) := by
  obtain ⟨rest, hpath, hb⟩ := plain_shape h
  refine ⟨rest, hpath, ?_⟩
  unfold navigate
  rw [prepare_plain hws h, hpath]
  cases rest with
  | nil => rfl
  | cons b r =>
    have hback := (plain_chars h b (by simp [hpath])).1
    have hs : isSlash '/' = true := rfl
    have hbs : isSlash b = false := by simpa [isSlash, hback] using hb
    simp [hasScheme_slash, hs, hbs]

/-- A plain path takes a browser to this site. -/
theorem navigate_plain {ws : Char → Bool} (hws : ws ' ' = true) {path : Text} (h : isPlainPath ws path = true) :
    ∃ p, navigate path = .page p :=
  have ⟨_, _, hnav⟩ := navigate_slash hws h
  ⟨_, hnav⟩

/-- A plain path none of whose segments `isDotSegment` refuses takes a browser to exactly that path, before its query
or fragment. -/
theorem navigate_page {ws : Char → Bool} (hws : ws ' ' = true) {path : Text} (h : isPlainPath ws path = true)
    (hdots : ∀ s ∈ (substringBefore '#' (substringBefore '?' path)).splitOn '/', isDotSegment s = false) :
    navigate path = .page (substringBefore '#' (substringBefore '?' path)) := by
  obtain ⟨rest, hpath, hnav⟩ := navigate_slash hws h
  rw [hnav]
  rw [hpath, pagePath_slash] at hdots ⊢
  have hsplit : (pathPart rest).splitOnP isSlash = (pathPart rest).splitOn '/' := splitOnP_congr fun c hc => by
    have := (plain_chars h c (by rw [hpath]; exact List.mem_cons_of_mem _ ((List.takeWhile_sublist _).subset hc))).1
    simp [isSlash, this]
  have hsegs : ∀ s ∈ (pathPart rest).splitOn '/', isSingleDot s = false ∧ isDoubleDot s = false := by
    intro s hs
    have hd : isDotSegment s = false := hdots s (by simp [List.splitOn_cons_eq_ite_modifyHead, hs])
    grind [dot_of_browser_dot]
  rw [hsplit, resolve_plain _ _ hsegs, List.nil_append, List.intercalate_splitOn]

/-- A page of the dashboard at `routeBase`, but its login page. -/
def DashboardPage (pagePath routeBase : Text) : Prop :=
  (routeBase = [] ∨ pagePath = routeBase ∨ routeBase ++ ['/'] <+: pagePath) ∧
    pagePath ≠ routeBase ++ "/login".toList

/-- `safeNext` gives back `next` only when a browser would follow it to this site, to exactly its path before the query
or fragment, which is one of the site's outside pages or a page of the dashboard but its login page; otherwise it gives
the fallback. The outside pages are the site's own, `/screens`, paths with no `.` or `..` segment. -/
theorem safeNext_lands {ws : Char → Bool} (hws : ws ' ' = true) (next : Option Text) (routeBase : Text)
    (outsidePages : List Text) (home : Option Text)
    (houtside : ∀ o ∈ outsidePages, ∀ s ∈ o.splitOn '/', isDotSegment s = false) :
    let r := safeNext ws next routeBase outsidePages home
    let pagePath := substringBefore '#' (substringBefore '?' r)
    (r = next.getD [] ∧ navigate r = .page pagePath ∧
        (pagePath ∈ outsidePages ∨ DashboardPage pagePath routeBase)) ∨
      r = fallback routeBase home := by
  intro r pagePath
  have hr : r = safeNext ws next routeBase outsidePages home := rfl
  unfold safeNext at hr
  extract_lets path pagePath' at hr
  split at hr
  · rename_i hc
    left
    simp only [Bool.and_eq_true, isReturnable, Bool.or_eq_true, List.contains_iff_mem] at hc
    obtain ⟨hplain, hret⟩ := hc
    refine ⟨hr, ?_⟩
    simp only [pagePath, hr]
    rcases hret with hout | hdash
    · exact ⟨navigate_page hws hplain (houtside _ hout), .inl hout⟩
    · simp only [isDashboardPage, Bool.and_eq_true, Bool.or_eq_true, List.isEmpty_iff, beq_iff_eq, startsWith,
        List.isPrefixOf_iff_prefix, bne_iff_ne, ne_eq, Bool.not_eq_true', List.any_eq_false] at hdash
      obtain ⟨⟨hunder, hlogin⟩, hdots⟩ := hdash
      exact ⟨navigate_page hws hplain fun s hs => by simpa using hdots s hs, .inr ⟨or_assoc.mp hunder, hlogin⟩⟩
  · exact .inr hr

/-- The fallback is a page of this site, given a home and a base that are paths. -/
theorem fallback_lands {ws : Char → Bool} (hws : ws ' ' = true) {routeBase : Text} {home : Option Text}
    (hbase : routeBase = [] ∨ isPlainPath ws routeBase = true)
    (hhome : ∀ h, home = some h → isPlainPath ws h = true) :
    ∃ p, navigate (fallback routeBase home) = .page p := by
  cases routeBase with
  | nil => cases home <;> exact ⟨['/'], rfl⟩
  | cons c base =>
    cases home with
    | none => exact navigate_plain hws (hbase.resolve_left (List.cons_ne_nil _ _))
    | some h => exact navigate_plain hws (hhome h rfl)

/-- So a browser a login sends anywhere stays on this site. -/
theorem safeNext_onSite {ws : Char → Bool} (hws : ws ' ' = true) (next : Option Text) (routeBase : Text)
    (outsidePages : List Text) (home : Option Text)
    (houtside : ∀ o ∈ outsidePages, ∀ s ∈ o.splitOn '/', isDotSegment s = false)
    (hbase : routeBase = [] ∨ isPlainPath ws routeBase = true)
    (hhome : ∀ h, home = some h → isPlainPath ws h = true) :
    ∃ p, navigate (safeNext ws next routeBase outsidePages home) = .page p := by
  rcases safeNext_lands hws next routeBase outsidePages home houtside with ⟨-, h, -⟩ | h
  · exact ⟨_, h⟩
  · rw [h]
    exact fallback_lands hws hbase hhome

end SafeNext

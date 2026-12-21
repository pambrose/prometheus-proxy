/-!
# What a glob matches

The rules an identity's path glob (`proxy.auth`'s `paths`) follows, which `GlobMatch.Proof` proves the proxy's matcher
follows: `*` matches any run of characters, the empty run included; `?` matches any one character; and every other
character matches itself. These are the rules of the regex the matcher replaced (`*` as `.*`, `?` as `.`, anything else
literal), which `AgentAuthManagerTest` still compares it with on short inputs.

The lemmas after the rules are the facts about them that the proof uses.
-/

namespace GlobMatch

section Over

variable {α : Type} [DecidableEq α] {star quest : α}

/-- Whether glob character `p`, when it isn't the star, matches text character `c`: Kotlin's
`glob[g] == '?' || glob[g] == text[t]`. -/
def charMatchesOver (quest : α) (p c : α) : Bool := p == quest || p == c

/-- `GlobOver star quest g t`: glob `g` matches all of text `t`, over any alphabet with a star and a question mark:
`Glob` below over characters, and `PathGlobs`' over UTF-16 code units. -/
inductive GlobOver (star quest : α) : List α → List α → Prop
  /-- The empty glob matches the empty text. -/
  | nil : GlobOver star quest [] []
  /-- A `*` matches the empty run. -/
  | starNone {g t} : GlobOver star quest g t → GlobOver star quest (star :: g) t
  /-- A `*` takes one more character. -/
  | starMore {g t c} : GlobOver star quest (star :: g) t → GlobOver star quest (star :: g) (c :: t)
  /-- Any other character matches one of the text's: itself, or any for a `?`. -/
  | one {p g c t} : p ≠ star → charMatchesOver quest p c = true → GlobOver star quest g t →
      GlobOver star quest (p :: g) (c :: t)

theorem glob_nil_left {t : List α} : GlobOver star quest [] t ↔ t = [] := by
  constructor
  · intro h; cases h; rfl
  · rintro rfl; exact .nil

theorem glob_star_iff {g t : List α} :
    GlobOver star quest (star :: g) t ↔
      GlobOver star quest g t ∨ ∃ c t', t = c :: t' ∧ GlobOver star quest (star :: g) t' := by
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
    GlobOver star quest (p :: g) t ↔
      ∃ c t', t = c :: t' ∧ charMatchesOver quest p c = true ∧ GlobOver star quest g t' := by
  constructor
  · intro h
    cases h with
    | starNone => exact absurd rfl hp
    | starMore => exact absurd rfl hp
    | one _ hm h => exact ⟨_, _, rfl, hm, h⟩
  · rintro ⟨c, t', rfl, hm, h⟩
    exact .one hp hm h

end Over

/-- Whether glob character `p`, when it isn't a `*`, matches text character `c`. -/
scoped notation "charMatches" => charMatchesOver '?'

/-- `Glob g t`: glob `g` matches all of text `t`. -/
scoped notation "Glob" => GlobOver '*' '?'

/-- The empty text is matched by a glob of stars alone. -/
theorem glob_nil_right {g : List Char} : Glob g [] ↔ g.all (· == '*') = true := by
  induction g with
  | nil => simp [GlobOver.nil]
  | cons p g ih =>
    by_cases hp : p = '*'
    · subst hp
      rw [glob_star_iff]
      simp [ih]
    · rw [glob_char_iff hp]
      simp [hp]

/-- A `*` can take more of the text's start: what it matches, it matches with more characters before it. -/
theorem glob_star_absorb {g : List Char} (pre : List Char) {t : List Char} (h : Glob ('*' :: g) t) :
    Glob ('*' :: g) (pre ++ t) := by
  induction pre with
  | nil => exact h
  | cons c pre ih => exact .starMore ih

/-- Whatever a glob starting with `*` matches, the rest of the glob matches a suffix of. -/
theorem glob_star_elim {g t : List Char} (h : Glob ('*' :: g) t) : ∃ k, Glob g (t.drop k) := by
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

end GlobMatch

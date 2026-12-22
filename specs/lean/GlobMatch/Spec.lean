/-!
# What a glob matches

The rules an identity's path glob (`proxy.auth`'s `paths`) follows, which `GlobMatch.Proof` proves the proxy's matcher
follows: `*` matches any run of characters, the empty run included; `?` matches any one character; and every other
character matches itself. These are the rules of the regex the matcher replaced (`*` as `.*`, `?` as `.`, anything else
literal), which `AgentAuthManagerTest` still compares it with on short inputs.
-/

namespace GlobMatch

variable {α : Type} [DecidableEq α] {star quest : α}

/-- Whether glob character `p`, when it isn't the star, matches text character `c`: Kotlin's
`glob[g] == '?' || glob[g] == text[t]`. -/
def charMatchesOver (quest : α) (p c : α) : Bool := p == quest || p == c

/-- `GlobOver star quest g t`: glob `g` matches all of text `t`, over any alphabet with a star and a question mark. -/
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

end GlobMatch

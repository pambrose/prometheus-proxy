import GlobMatch.Spec

/-!
# The matcher, as the proxy runs it

`AgentAuthManager.globMatches`, step for step: the same four variables, the same three branches of its `when` in the
same order, and the same last loop over the glob's trailing stars. Kotlin's copy is below, as the source has it;
`LeanModelTest` fails when the two differ, so a change to the Kotlin needs this model, and then the proof, to follow it.

The model reads text as Kotlin indexes a `String`, as UTF-16 code units (`globMatches`), though it and the proof take
the alphabet, and its star and question mark, as parameters (`globMatchesOver`), since neither looks at what a character
is beyond whether it's one of those two.
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/AgentAuthManager.kt globMatches
internal fun globMatches(
  glob: String,
  text: String,
): Boolean {
  var g = 0
  var t = 0
  // The glob index of the last `*` passed, or -1, and the text index that star's run currently ends at.
  var star = -1
  var starEnd = 0
  while (t < text.length) {
    when {
      g < glob.length && glob[g] == '*' -> {
        star = g++
        starEnd = t
      }

      g < glob.length && (glob[g] == '?' || glob[g] == text[t]) -> {
        g++
        t++
      }

      star >= 0 -> {
        g = star + 1
        t = ++starEnd
      }

      else -> {
        return false
      }
    }
  }
  // The text is used up: only stars, which match nothing, may remain of the glob.
  while (g < glob.length && glob[g] == '*') {
    g++
  }
  return g == glob.length
}
-/

namespace GlobMatch

/-- The loop's variables. -/
structure State where
  g : Nat
  t : Nat
  /-- The glob index of the last `*` passed: Kotlin's `star`, whose -1 is `none`. -/
  star : Option Nat
  /-- The text index that star's run currently ends at. -/
  starEnd : Nat

/-- The variables as the loop starts. -/
def State.init : State := ⟨0, 0, none, 0⟩

/-- What a pass of the loop's body does: it goes on with new variables, or returns false. -/
inductive Step where
  | next (s : State)
  | fail

/-- The `when`'s last two branches: back to just after the last `*`, which takes one more character, or false when no
`*` has been passed. -/
def backtrack (s : State) : Step :=
  match s.star with
  | some star => .next { s with g := star + 1, t := s.starEnd + 1, starEnd := s.starEnd + 1 }
  | none => .fail

section Over

variable {α : Type} [DecidableEq α]

/-- One pass of the loop's body, `c` being `text[t]`. `glob[s.g]?` is `none` where Kotlin's `g < glob.length` is
false. -/
def step (star quest : α) (glob : List α) (s : State) (c : α) : Step :=
  match glob[s.g]? with
  | none => backtrack s
  | some p =>
    if p = star then .next { s with star := some s.g, g := s.g + 1, starEnd := s.t }
    else if charMatchesOver quest p c then .next { s with g := s.g + 1, t := s.t + 1 }
    else backtrack s

/-- The last loop: the glob index past the stars from `g` on. -/
def skipStars (star : α) (glob : List α) (g : Nat) : Nat :=
  if h : glob[g]? = some star then
    have : g < glob.length := (List.getElem?_eq_some_iff.mp h).1
    skipStars star glob (g + 1)
  else g
termination_by glob.length - g

/-- What the function returns once the text is used up. -/
def finish (star : α) (glob : List α) (g : Nat) : Bool := skipStars star glob g == glob.length

/-- The `while (t < text.length)` loop, given `fuel` tests of its condition: `none` when that isn't enough, which
`Proof.run_finishes` shows never happens with `fuel glob text`. -/
def run (star quest : α) (glob text : List α) : Nat → State → Option Bool
  | 0, _ => none
  | fuel + 1, s =>
    match text[s.t]? with
    | none => some (finish star glob s.g)
    | some c =>
      match step star quest glob s c with
      | .next s' => run star quest glob text fuel s'
      | .fail => some false

/-- Enough tests of the loop's condition for any glob and text: `Proof.run_finishes`. -/
def fuel (glob text : List α) : Nat := (text.length + 1) * (glob.length + 1)

/-- The matcher over any alphabet, with `star` and `quest` its `*` and `?`. -/
def globMatchesOver (star quest : α) (glob text : List α) : Bool :=
  (run star quest glob text (fuel glob text) State.init).getD false

end Over

/-- A Kotlin `String`, as its UTF-16 code units -/
abbrev Text := List UInt16

/-! The code units the matcher names -/
namespace Units
/-- `*` -/
def star : UInt16 := 0x2A
/-- `?` -/
def quest : UInt16 := 0x3F
end Units

/-- The model of `AgentAuthManager.globMatches`, over UTF-16 code units, as Kotlin indexes a `String`. -/
def globMatches (glob text : Text) : Bool := globMatchesOver Units.star Units.quest glob text

/-- A Lean string as Kotlin holds it, in UTF-16 -/
def utf16 (s : String) : Text :=
  s.toList.flatMap fun c =>
    if c.toNat < 0x10000 then [c.toNat.toUInt16]
    else [(0xD800 + (c.toNat - 0x10000) / 0x400).toUInt16, (0xDC00 + (c.toNat - 0x10000) % 0x400).toUInt16]

-- Cases `AgentAuthManagerTest` names, run on the model.
#guard globMatches (utf16 "team_a_*") (utf16 "team_a_metrics")
#guard globMatches (utf16 "team_a_*") (utf16 "team_a_")
#guard !globMatches (utf16 "team_a_*") (utf16 "team_b_metrics")
#guard globMatches (utf16 "metrics") (utf16 "metrics")
#guard !globMatches (utf16 "metrics") (utf16 "metrics2")
#guard !globMatches (utf16 "metrics") (utf16 "ametrics")
#guard globMatches (utf16 "team_?") (utf16 "team_a")
#guard !globMatches (utf16 "team_?") (utf16 "team_ab")
#guard !globMatches (utf16 "team_?") (utf16 "team_")
#guard globMatches (utf16 "ab**") (utf16 "ab")
#guard !globMatches (utf16 "a?*") (utf16 "a")
#guard globMatches (utf16 "a?c") (utf16 "a*c")
#guard !globMatches (utf16 "abc") (utf16 "a?c")
#guard !globMatches (utf16 "*_*_*_*_metrics") (List.replicate 512 0x61)

end GlobMatch

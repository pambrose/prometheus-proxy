import GlobMatch.Proof

/-!
The theorems rest on Lean's standard axioms alone: no `sorry`, which the lakefile's `warningAsError` fails the build on
too, no `native_decide`, and no axiom of this project's. A proof that takes on another fails the build here.
-/

/-- info: 'GlobMatch.globMatchesOver_iff' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms GlobMatch.globMatchesOver_iff

/-- info: 'GlobMatch.globMatches_iff' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms GlobMatch.globMatches_iff

/-- info: 'GlobMatch.run_finishes' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms GlobMatch.run_finishes

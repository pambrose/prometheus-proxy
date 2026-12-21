import PathGlobs.Proof

/-! The theorems rest on Lean's standard axioms alone, or fewer, as `GlobMatch.lean` says of its own. -/

/-- info: 'PathGlobs.pathGlob_refused' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms PathGlobs.pathGlob_refused

/-- info: 'PathGlobs.pathGlob_loaded' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms PathGlobs.pathGlob_loaded

/-- info: 'PathGlobs.pathGlob_loads_iff' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms PathGlobs.pathGlob_loads_iff

/-- info: 'PathGlobs.pathGlobs_ok_iff' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms PathGlobs.pathGlobs_ok_iff

/-- info: 'PathGlobs.globMatches_iff' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms PathGlobs.globMatches_iff

/-- info: 'PathGlobs.isAuthorized_iff' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms PathGlobs.isAuthorized_iff

/-- info: 'PathGlobs.pathGlobs_ok_iff_matches' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms PathGlobs.pathGlobs_ok_iff_matches

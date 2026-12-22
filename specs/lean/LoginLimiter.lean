import LoginLimiter.Proof

/-! The theorems rest on Lean's standard axioms alone, or fewer, as `GlobMatch.lean` says of its own. -/

/-- info: 'LoginLimiter.allowed_under' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms LoginLimiter.allowed_under

/-- info: 'LoginLimiter.refused_over' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms LoginLimiter.refused_over

/-- info: 'LoginLimiter.known_let_in' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms LoginLimiter.known_let_in

/-- info: 'LoginLimiter.span_overall' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms LoginLimiter.span_overall

/-- info: 'LoginLimiter.span_address' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms LoginLimiter.span_address

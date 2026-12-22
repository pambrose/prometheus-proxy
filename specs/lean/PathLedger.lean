import PathLedger.Proof

/-! The theorems rest on Lean's standard axioms alone, or fewer, as `GlobMatch.lean` says of its own. -/

/-- info: 'PathLedger.Exact.count_eq' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms PathLedger.Exact.count_eq

/-- info: 'PathLedger.reach_inv' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms PathLedger.reach_inv

/-- info: 'PathLedger.sweep_inv' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms PathLedger.sweep_inv

/-- info: 'PathLedger.nothing_left' depends on axioms: [propext] -/
#guard_msgs in
#print axioms PathLedger.nothing_left

/-- info: 'PathLedger.register_within' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms PathLedger.register_within

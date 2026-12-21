import PathEntries.Model
import PathEntries.Proof

/-! The theorems rest on Lean's standard axioms alone, or fewer, as `GlobMatch.lean` says of its own. -/

/-- info: 'PathEntries.Inv.store' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms PathEntries.Inv.store

/-- info: 'PathEntries.run_from_empty' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms PathEntries.run_from_empty

/-- info: 'PathEntries.charged_nonneg' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms PathEntries.charged_nonneg

/-- info: 'PathEntries.forgetWaiter_inv' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms PathEntries.forgetWaiter_inv

/-- info: 'PathEntries.withinBudget_spec' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms PathEntries.withinBudget_spec

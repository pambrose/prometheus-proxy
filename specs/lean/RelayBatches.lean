import RelayBatches.Model
import RelayBatches.Proof

/-! The theorems rest on Lean's standard axioms alone, or fewer, as `GlobMatch.lean` says of its own. -/

/-- info: 'RelayBatches.fitCount_spec' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms RelayBatches.fitCount_spec

/-- info: 'RelayBatches.fitCount_greatest' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms RelayBatches.fitCount_greatest

/-- info: 'RelayBatches.batches_flatten' depends on axioms: [propext] -/
#guard_msgs in
#print axioms RelayBatches.batches_flatten

/-- info: 'RelayBatches.batches_nonempty' depends on axioms: [propext] -/
#guard_msgs in
#print axioms RelayBatches.batches_nonempty

/-- info: 'RelayBatches.batches_fit' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms RelayBatches.batches_fit

/-- info: 'RelayBatches.batches_full' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms RelayBatches.batches_full

/-- info: 'RelayBatches.batches_fewest' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms RelayBatches.batches_fewest

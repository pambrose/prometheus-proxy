import MetricFilter.Proof

/-! The theorems rest on Lean's standard axioms alone, or fewer, as `GlobMatch.lean` says of its own. -/

/-- info: 'MetricFilter.filterText_spec' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms MetricFilter.filterText_spec

/-- info: 'MetricFilter.linesOf_flatten' depends on axioms: [propext] -/
#guard_msgs in
#print axioms MetricFilter.linesOf_flatten

/-- info: 'MetricFilter.keeps_length' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms MetricFilter.keeps_length

/-- info: 'MetricFilter.filterText_size' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms MetricFilter.filterText_size

/-- info: 'MetricFilter.family_together' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms MetricFilter.family_together

/-- info: 'MetricFilter.belongsToFamily_iff' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms MetricFilter.belongsToFamily_iff

/-- info: 'MetricFilter.keepFamily_eitherName' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms MetricFilter.keepFamily_eitherName

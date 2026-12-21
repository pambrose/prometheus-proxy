import KeyedThrottle.Proof

/-! The theorems rest on Lean's standard axioms alone, or fewer, as `GlobMatch.lean` says of its own. -/

/-- info: 'KeyedThrottle.window_passes' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms KeyedThrottle.window_passes

/-- info: 'KeyedThrottle.window_within' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms KeyedThrottle.window_within

/-- info: 'KeyedThrottle.span_passes' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms KeyedThrottle.span_passes

/-- info: 'KeyedThrottle.span_attained' depends on axioms: [propext, Quot.sound] -/
#guard_msgs in
#print axioms KeyedThrottle.span_attained

/-- info: 'KeyedThrottle.key_spaced' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms KeyedThrottle.key_spaced

/-- info: 'KeyedThrottle.capped_once' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms KeyedThrottle.capped_once

/-- info: 'KeyedThrottle.capped_full' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms KeyedThrottle.capped_full

/-- info: 'KeyedThrottle.passes_unless_full' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms KeyedThrottle.passes_unless_full

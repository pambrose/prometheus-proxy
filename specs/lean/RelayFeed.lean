import RelayFeed.Model
import RelayFeed.Proof

/-! The theorems rest on Lean's standard axioms alone, or fewer, as `GlobMatch.lean` says of its own. -/

/-- info: 'RelayFeed.activityChange_spec' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms RelayFeed.activityChange_spec

/-- info: 'RelayFeed.relay_roundTrip' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms RelayFeed.relay_roundTrip

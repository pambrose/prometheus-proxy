import TrustedProxies.Model
import TrustedProxies.Proof

/-! The theorems rest on Lean's standard axioms alone, as `GlobMatch.lean` says of its own. -/

/-- info: 'TrustedProxies.clientAddress_vouched' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms TrustedProxies.clientAddress_vouched

/-- info: 'TrustedProxies.clientAddress_furthest' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms TrustedProxies.clientAddress_furthest

/-- info: 'TrustedProxies.contains_iff' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms TrustedProxies.contains_iff

import SafeNext.Model
import SafeNext.Proof

/-! The theorems rest on Lean's standard axioms alone, or fewer, as `GlobMatch.lean` says of its own. -/

/-- info: 'SafeNext.safeNext_lands' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms SafeNext.safeNext_lands

/-- info: 'SafeNext.fallback_lands' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms SafeNext.fallback_lands

/-- info: 'SafeNext.safeNext_onSite' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms SafeNext.safeNext_onSite

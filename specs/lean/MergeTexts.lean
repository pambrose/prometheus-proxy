import MergeTexts.Proof

/-! The theorems rest on Lean's standard axioms alone, or fewer, as `GlobMatch.lean` says of its own. -/

/-- info: 'MergeTexts.endsWithEofLine_iff' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms MergeTexts.endsWithEofLine_iff

/-- info: 'MergeTexts.merge_spec' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms MergeTexts.merge_spec

/-- info: 'MergeTexts.keep_spec' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms MergeTexts.keep_spec

/-- info: 'MergeTexts.keep_prefix' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms MergeTexts.keep_prefix

/-- info: 'MergeTexts.keep_trimmed' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms MergeTexts.keep_trimmed

/-- info: 'MergeTexts.merge_eofLast' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms MergeTexts.merge_eofLast

/-- info: 'MergeTexts.merge_noEmptyLine' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms MergeTexts.merge_noEmptyLine

/-- info: 'MergeTexts.merge_one' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms MergeTexts.merge_one

/-- info: 'MergeTexts.merge_none' depends on axioms: [propext, Classical.choice, Quot.sound] -/
#guard_msgs in
#print axioms MergeTexts.merge_none

import Axioms
import MergeTexts.Proof

open MergeTexts in
#standard_axioms
  endsWithEofLine_iff merge_spec keep_spec keep_prefix keep_trimmed merge_eofLast merge_noEmptyLine merge_one merge_none

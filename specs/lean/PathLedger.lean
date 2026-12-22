import Axioms
import PathLedger.Proof

open PathLedger in
#standard_axioms
  Exact.count_eq reach_inv sweep_inv nothing_left register_within

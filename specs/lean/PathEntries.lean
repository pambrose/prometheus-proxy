import Axioms
import PathEntries.Proof

open PathEntries in
#standard_axioms
  Inv.store run_from_empty charged_nonneg forgetWaiter_inv withinBudget_spec

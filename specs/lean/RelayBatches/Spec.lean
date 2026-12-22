import RelayBatches.Model

/-!
# Any split of the rows into messages that fit

What `batches_fewest` compares `batches` with.
-/

namespace RelayBatches

variable {β : Type}

/-- Messages that each hold a row and fit in `max`. -/
def Fits (envelope max : Nat) (size : β → Nat) (parts : List (List β)) : Prop :=
  ∀ p ∈ parts, p ≠ [] ∧ envelope + total size p ≤ max

end RelayBatches

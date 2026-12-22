import TrustedProxies.Model

/-!
# The chain of listed proxies
-/

namespace TrustedProxies

variable {α : Type}

/-- Every hop before `k` is a listed proxy's address. -/
def TrustedUpTo (e : Env α) (hops : List String) (k : Nat) : Prop :=
  ∀ j < k, ∃ b, (hops[j]?.bind e.hopAddress) = some b ∧ e.trusted b = true

end TrustedProxies

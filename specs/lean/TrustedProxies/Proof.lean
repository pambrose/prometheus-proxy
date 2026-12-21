import TrustedProxies.Model

/-!
# A client can't choose its own address

* `clientAddress_vouched`: the address `clientAddress` gives is the TCP peer's, or one a listed proxy wrote. It reads
  an entry only once the peer is listed and every entry to its right is a listed proxy's address, so each entry it
  passes was written by a listed proxy, and so was the one it stops at.
* `clientAddress_furthest`: it reads as far left as that chain of listed proxies goes: the entry it stops at is the
  first that isn't a listed proxy's, or the leftmost.
* `contains_iff`: a CIDR range holds exactly the addresses of its family whose first `prefixLength` bits are its
  network's, so a range trusts no address outside the block it names.
-/

namespace TrustedProxies

variable {α : Type} {e : Env α}

/-- Every hop before `k` is a listed proxy's address. -/
def TrustedUpTo (e : Env α) (hops : List String) (k : Nat) : Prop :=
  ∀ j < k, ∃ b, (hops[j]?.bind e.hopAddress) = some b ∧ e.trusted b = true

theorem walk_spec {hops : List String} {c : Option α} {a : α} (h : walk e c hops = some a) :
    (hops = [] ∧ c = some a) ∨
      ∃ k < hops.length, (hops[k]?.bind e.hopAddress) = some a ∧ TrustedUpTo e hops k ∧
        (e.trusted a = false ∨ k + 1 = hops.length) := by
  induction hops generalizing c with
  | nil => exact .inl ⟨rfl, h⟩
  | cons hop rest ih =>
    right
    simp only [walk] at h
    split at h
    · cases h
    · rename_i b hb
      by_cases ht : e.trusted b = true
      · simp only [ht, ite_true] at h
        rcases ih h with ⟨rfl, hba⟩ | ⟨k, hk, hka, hup, hend⟩
        · cases hba
          exact ⟨0, by simp, by simp [hb], fun j hj => absurd hj (Nat.not_lt_zero j), .inr rfl⟩
        · refine ⟨k + 1, by simp; omega, by simpa using hka, ?_, ?_⟩
          · intro j hj
            cases j with
            | zero => exact ⟨b, by simp [hb], ht⟩
            | succ j => simpa using hup j (by omega)
          · rcases hend with hend | hend
            · exact .inl hend
            · exact .inr (by simp; omega)
      · simp only [ht] at h
        cases h
        exact ⟨0, by simp, by simp [hb], fun j hj => absurd hj (Nat.not_lt_zero j), .inl (by simpa using ht)⟩

theorem forwardedClient_spec {forwardedFor : List String} {a : α} (h : forwardedClient e forwardedFor = some a) :
    ∃ k < (e.hops forwardedFor).length, ((e.hops forwardedFor)[k]?.bind e.hopAddress) = some a ∧
      TrustedUpTo e (e.hops forwardedFor) k ∧ (e.trusted a = false ∨ k + 1 = (e.hops forwardedFor).length) := by
  rcases walk_spec h with ⟨_, h⟩ | h
  · cases h
  · exact h

/-- The address is the peer's, or the one at a hop that every hop to its right, and the peer, vouch for. -/
theorem clientAddress_vouched {peer r : String} {forwardedFor : List String}
    (h : requestClientAddress e peer forwardedFor = r) :
    r = peer ∨
      e.trustedText peer = true ∧
        ∃ k a, ((e.hops forwardedFor)[k]?.bind e.hopAddress) = some a ∧ r = e.format a ∧
        TrustedUpTo e (e.hops forwardedFor) k := by
  unfold requestClientAddress clientAddress at h
  split at h
  · exact .inl h.symm
  · split at h
    · rename_i hpeer
      cases hf : forwardedClient e forwardedFor with
      | none => simp [hf] at h; exact .inl h.symm
      | some a =>
        simp only [hf, Option.map_some, Option.getD_some] at h
        obtain ⟨k, -, hka, hup, -⟩ := forwardedClient_spec hf
        exact .inr ⟨hpeer, k, a, hka, h.symm, hup⟩
    · exact .inl h.symm

/-- The hop the address comes from is the first that isn't a listed proxy's, or the leftmost. -/
theorem clientAddress_furthest {forwardedFor : List String} {a : α} (h : forwardedClient e forwardedFor = some a) :
    ∃ k < (e.hops forwardedFor).length, ((e.hops forwardedFor)[k]?.bind e.hopAddress) = some a ∧
      (e.trusted a = false ∨ k + 1 = (e.hops forwardedFor).length) := by
  obtain ⟨k, hk, hka, -, hend⟩ := forwardedClient_spec h
  exact ⟨k, hk, hka, hend⟩

/-- `maskedByte`'s bits: those of the byte at positions `8 - kept` to 7, its `kept` most significant. -/
theorem testBit_maskedByte {b kept t : Nat} :
    (maskedByte b kept).testBit t = (decide (t < 8) && decide (8 - kept ≤ t) && b.testBit t) := by
  unfold maskedByte
  rw [show (256 : Nat) = 2 ^ 8 by rfl, Nat.testBit_mod_two_pow, Nat.testBit_and, Nat.testBit_shiftLeft,
    show (0xFF : Nat) = 2 ^ 8 - 1 by rfl, Nat.testBit_two_pow_sub_one]
  by_cases h1 : t < 8 <;> by_cases h2 : 8 - kept ≤ t <;> simp [h1, h2] <;> omega

theorem maskedByte_eq_iff {b c kept : Nat} (hk : kept ≤ 8) :
    maskedByte b kept = maskedByte c kept ↔ ∀ j < kept, b.testBit (7 - j) = c.testBit (7 - j) := by
  constructor
  · intro h j hj
    have := congrArg (·.testBit (7 - j)) h
    simp only [testBit_maskedByte] at this
    have h1 : 7 - j < 8 := by omega
    have h2 : 8 - kept ≤ 7 - j := by omega
    simpa [h1, h2] using this
  · intro h
    apply Nat.eq_of_testBit_eq
    intro t
    simp only [testBit_maskedByte]
    by_cases h1 : t < 8 <;> by_cases h2 : 8 - kept ≤ t <;> simp [h1, h2]
    have := h (7 - t) (by omega)
    rwa [show 7 - (7 - t) = t by omega] at this

theorem masked_eq_iff {x y : List Nat} {p : Nat} (hl : x.length = y.length) (hp : p ≤ 8 * x.length) :
    masked x p = masked y p ↔ ∀ i < p, bit x i = bit y i := by
  constructor
  · intro h i hi
    have hidx : i / 8 < x.length := by omega
    have := congrArg (·[i / 8]?) h
    simp only [masked, List.getElem?_mapIdx, List.getElem?_eq_getElem hidx,
      List.getElem?_eq_getElem (show i / 8 < y.length by omega), Option.map_some, Option.some.injEq] at this
    have hj := (maskedByte_eq_iff (Nat.min_le_right _ _)).mp this (i % 8) (by omega)
    simp only [bit, List.getD_eq_getElem?_getD, List.getElem?_eq_getElem hidx,
      List.getElem?_eq_getElem (show i / 8 < y.length by omega), Option.getD_some]
    exact hj
  · intro h
    apply List.ext_getElem (by simp [masked, hl])
    intro idx h1 h2
    simp only [masked, List.getElem_mapIdx]
    simp only [masked, List.length_mapIdx] at h1 h2
    apply (maskedByte_eq_iff (Nat.min_le_right _ _)).mpr
    intro j hj
    have := h (idx * 8 + j) (by omega)
    simp only [bit, List.getD_eq_getElem?_getD, show (idx * 8 + j) / 8 = idx by omega,
      show (idx * 8 + j) % 8 = j by omega, List.getElem?_eq_getElem h1, List.getElem?_eq_getElem h2,
      Option.getD_some] at this
    exact this

/-- A range holds exactly the addresses of its family whose first `prefixLength` bits are its network's: `rangeOf`
refuses a network with bits set past its prefix, or a prefix longer than the address. -/
theorem contains_iff {network address : List Nat} {p : Nat} (hn : masked network p = network)
    (hp : p ≤ 8 * network.length) :
    contains network p address = true ↔
      address.length = network.length ∧ ∀ i < p, bit address i = bit network i := by
  unfold contains
  simp only [Bool.and_eq_true, beq_iff_eq]
  constructor
  · rintro ⟨hl, hm⟩
    refine ⟨hl, (masked_eq_iff hl (by omega)).mp ?_⟩
    rw [hm, hn]
  · rintro ⟨hl, hb⟩
    refine ⟨hl, ?_⟩
    rw [(masked_eq_iff hl (by omega)).mpr hb, hn]

end TrustedProxies

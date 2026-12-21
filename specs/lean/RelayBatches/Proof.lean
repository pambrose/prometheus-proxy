import RelayBatches.Model

/-!
# The relay's messages hold every row, and each fits

* `fitCount_spec` / `fitCount_greatest`: `fitCount` is the longest run of the first `upTo` entries that fits the
  budget.
* `batches_flatten`: the messages hold the rows, each once, in order.
* `batches_nonempty`: no message is empty.
* `batches_fit`: each message fits in `maxMessageBytes`, given rows that each fit alone, as `fitRow` makes them.
* `batches_full`: each message but the last is as full as the limit allows: the next one's first row would have taken
  it past the limit.
* `batches_fewest`: no split of the rows into messages that each fit uses fewer.
-/

namespace RelayBatches

variable {β : Type}

theorem total_append {size : β → Nat} {a b : List β} : total size (a ++ b) = total size a + total size b := by
  simp [total]

theorem total_cons {size : β → Nat} {r : β} {a : List β} : total size (r :: a) = size r + total size a := by
  simp [total]

theorem total_nil {size : β → Nat} : total size [] = 0 := rfl

/-! ## `fitCount` -/

theorem take_succ_sum {sizes : List Nat} {k : Nat} (hk : k < sizes.length) :
    (sizes.take (k + 1)).sum = (sizes.take k).sum + sizes.getD k 0 := by
  rw [List.take_add_one, List.sum_append, List.getElem?_eq_getElem hk]
  simp [List.getD_eq_getElem?_getD, List.getElem?_eq_getElem hk]

theorem fitLoop_spec {sizes : List Nat} {upTo budget : Nat} (hup : upTo ≤ sizes.length) :
    ∀ d count used, upTo - count = d → count ≤ upTo → used = (sizes.take count).sum → used ≤ budget →
      count ≤ fitLoop sizes upTo budget used count ∧ fitLoop sizes upTo budget used count ≤ upTo ∧
        (sizes.take (fitLoop sizes upTo budget used count)).sum ≤ budget ∧
        (fitLoop sizes upTo budget used count = upTo ∨
          budget < (sizes.take (fitLoop sizes upTo budget used count + 1)).sum) := by
  intro d
  induction d with
  | zero =>
    intro count used hd hc hu hb
    have : count = upTo := by omega
    subst this
    rw [fitLoop]
    simp only [Nat.lt_irrefl, ↓reduceIte]
    refine ⟨?_, ?_, ?_, ?_⟩ <;> simp_all
  | succ d ih =>
    intro count used hd hc hu hb
    have hlt : count < upTo := by omega
    have hsum := take_succ_sum (sizes := sizes) (k := count) (by omega)
    rw [fitLoop]
    simp only [hlt, ↓reduceIte]
    split
    · rename_i hover
      exact ⟨Nat.le_refl _, Nat.le_of_lt hlt, hu ▸ hb, .inr (by omega)⟩
    · rename_i hfit
      obtain ⟨h1, h2, h3, h4⟩ :=
        ih (count + 1) (used + sizes.getD count 0) (by omega) (by omega) (by omega) (by omega)
      exact ⟨by omega, h2, h3, h4⟩

/-- `fitCount` takes entries while they fit, up to `upTo`: those it takes fit, and the next one wouldn't. -/
theorem fitCount_spec {sizes : List Nat} {upTo budget : Nat} (hup : upTo ≤ sizes.length) :
    fitCount sizes upTo budget ≤ upTo ∧ (sizes.take (fitCount sizes upTo budget)).sum ≤ budget ∧
      (fitCount sizes upTo budget = upTo ∨ budget < (sizes.take (fitCount sizes upTo budget + 1)).sum) := by
  obtain ⟨-, h⟩ := fitLoop_spec hup (upTo - 0) 0 0 rfl (Nat.zero_le _) (by simp) (Nat.zero_le _)
  exact h

theorem take_sum_mono {sizes : List Nat} {j k : Nat} (h : j ≤ k) : (sizes.take j).sum ≤ (sizes.take k).sum := by
  have : sizes.take j = (sizes.take k).take j := by rw [List.take_take, Nat.min_eq_left h]
  rw [this]
  conv => rhs; rw [← List.take_append_drop j (sizes.take k)]
  rw [List.sum_append]
  exact Nat.le_add_right _ _

/-- No longer run of the first `upTo` entries fits: `fitCount` is the most that do. -/
theorem fitCount_greatest {sizes : List Nat} {upTo budget k : Nat} (hup : upTo ≤ sizes.length) (hk : k ≤ upTo)
    (hfit : (sizes.take k).sum ≤ budget) : k ≤ fitCount sizes upTo budget := by
  obtain ⟨h1, -, h3⟩ := fitCount_spec (budget := budget) hup
  rcases h3 with h3 | h3
  · omega
  · refine Nat.le_of_not_lt fun hlt => ?_
    have := take_sum_mono (sizes := sizes) (show fitCount sizes upTo budget + 1 ≤ k by omega)
    omega

/-! ## `batches` -/

/-- `batches`' loop without the messages it made: the messages from its current one on. -/
def go (envelope max : Nat) (size : β → Nat) : List β → Nat → List β → List (List β)
  | batch, _, [] => if !batch.isEmpty then [batch] else []
  | batch, used, row :: rest =>
    if !batch.isEmpty && used + size row > max then batch :: go envelope max size [row] (envelope + size row) rest
    else go envelope max size (batch ++ [row]) (used + size row) rest

variable {envelope max : Nat} {size : β → Nat}

theorem loop_eq_go {rows : List β} :
    ∀ updates batch used, loop envelope max size updates batch used rows =
      updates ++ go envelope max size batch used rows := by
  induction rows with
  | nil => intro updates batch used; simp only [loop, go]; split <;> simp
  | cons row rest ih =>
    intro updates batch used
    simp only [loop, go]
    split
    · rw [ih]; simp
    · rw [ih]

theorem batches_eq_go {rows : List β} : batches envelope max size rows = go envelope max size [] envelope rows := by
  simp [batches, loop_eq_go]

theorem go_flatten {rows : List β} :
    ∀ batch used, (go envelope max size batch used rows).flatten = batch ++ rows := by
  induction rows with
  | nil =>
    intro batch used
    simp only [go]
    split
    · simp
    · rename_i h; simp at h; simp [h]
  | cons row rest ih =>
    intro batch used
    simp only [go]
    split
    · simp [ih]
    · simp [ih]

theorem go_nonempty {rows : List β} : ∀ batch used, ∀ b ∈ go envelope max size batch used rows, b ≠ [] := by
  induction rows with
  | nil =>
    intro batch used b hb
    simp only [go] at hb
    split at hb
    · rename_i h; simp at hb h; exact hb ▸ h
    · simp at hb
  | cons row rest ih =>
    intro batch used b hb
    simp only [go] at hb
    split at hb
    · rename_i h
      simp only [Bool.and_eq_true, Bool.not_eq_true', List.isEmpty_eq_false_iff, decide_eq_true_eq] at h
      rcases List.mem_cons.mp hb with rfl | hb
      · exact h.1
      · exact ih _ _ b hb
    · exact ih _ _ b hb

theorem go_fit {rows : List β} (hrow : ∀ r ∈ rows, envelope + size r ≤ max) :
    ∀ batch used, used = envelope + total size batch → (batch ≠ [] → used ≤ max) →
      ∀ b ∈ go envelope max size batch used rows, envelope + total size b ≤ max := by
  induction rows with
  | nil =>
    intro batch used hu hfit b hb
    simp only [go] at hb
    split at hb
    · rename_i h; simp at hb h; subst hb; have := hfit h; omega
    · simp at hb
  | cons row rest ih =>
    intro batch used hu hfit b hb
    have hr := hrow row (by simp)
    have hrest : ∀ r ∈ rest, envelope + size r ≤ max := fun r h => hrow r (by simp [h])
    simp only [go] at hb
    split at hb
    · rename_i h
      simp only [Bool.and_eq_true, Bool.not_eq_true', List.isEmpty_eq_false_iff, decide_eq_true_eq] at h
      rcases List.mem_cons.mp hb with rfl | hb
      · have := hfit h.1; omega
      · exact ih hrest [row] _ (by simp [total]) (fun _ => hr) b hb
    · rename_i h
      simp only [Bool.and_eq_true, Bool.not_eq_true', List.isEmpty_eq_false_iff, decide_eq_true_eq,
        not_and, Nat.not_lt] at h
      refine ih hrest (batch ++ [row]) _ (by simp [total_append, total_cons, total_nil]; omega) (fun _ => ?_) b hb
      by_cases hbatch : batch = []
      · subst hbatch; simp [total] at hu; omega
      · exact h hbatch

theorem go_head {rows : List β} :
    ∀ batch used, batch ≠ [] → ∃ more tail, go envelope max size batch used rows = (batch ++ more) :: tail := by
  induction rows with
  | nil =>
    intro batch used hb
    refine ⟨[], [], ?_⟩
    simp only [go]
    split
    · simp
    · rename_i h; simp at h; exact absurd h hb
  | cons row rest ih =>
    intro batch used hb
    simp only [go]
    split
    · exact ⟨[], go envelope max size [row] (envelope + size row) rest, by simp⟩
    · obtain ⟨more, tail, h⟩ := ih (batch ++ [row]) (used + size row) (by simp)
      exact ⟨row :: more, tail, by simpa using h⟩

/-- Each message but the last couldn't have taken the next one's first row. -/
def Full (envelope max : Nat) (size : β → Nat) : List (List β) → Prop
  | b :: c :: rest =>
    (∃ r cs, c = r :: cs ∧ max < envelope + total size b + size r) ∧ Full envelope max size (c :: rest)
  | _ => True

theorem go_full {rows : List β} :
    ∀ batch used, used = envelope + total size batch →
      Full envelope max size (go envelope max size batch used rows) := by
  induction rows with
  | nil =>
    intro batch used _
    simp only [go]
    split <;> simp [Full]
  | cons row rest ih =>
    intro batch used hu
    simp only [go]
    split
    · rename_i h
      simp only [Bool.and_eq_true, Bool.not_eq_true', List.isEmpty_eq_false_iff, decide_eq_true_eq] at h
      have hnext := ih [row] (envelope + size row) (by simp [total])
      obtain ⟨more, tail, hg⟩ := go_head (envelope := envelope) (max := max) (size := size) (rows := rest) [row]
        (envelope + size row) (by simp)
      rw [hg] at hnext ⊢
      exact ⟨⟨row, more, by simp, by omega⟩, hnext⟩
    · exact ih _ _ (by simp [total_append, total_cons, total_nil]; omega)

theorem Full.getElem {l : List (List β)} (h : Full envelope max size l) :
    ∀ i (hi : i + 1 < l.length), ∃ r cs, l[i + 1] = r :: cs ∧ max < envelope + total size l[i] + size r := by
  induction l with
  | nil => intro i hi; simp at hi
  | cons b l ih =>
    intro i hi
    match l, h, ih with
    | [], _, _ => simp at hi
    | c :: rest, ⟨hbc, hrest⟩, ih =>
      cases i with
      | zero => simpa using hbc
      | succ i => exact ih hrest i (by simp at hi ⊢; omega)

/-- The messages hold the rows, each once and in order. -/
theorem batches_flatten (rows : List β) : (batches envelope max size rows).flatten = rows := by
  simp [batches_eq_go, go_flatten]

/-- No message is empty. -/
theorem batches_nonempty (rows : List β) : ∀ b ∈ batches envelope max size rows, b ≠ [] := by
  rw [batches_eq_go]
  exact go_nonempty _ _

/-- Each message fits in `max`, given rows that each fit in a message alone. -/
theorem batches_fit {rows : List β} (hrow : ∀ r ∈ rows, envelope + size r ≤ max) :
    ∀ b ∈ batches envelope max size rows, envelope + total size b ≤ max := by
  rw [batches_eq_go]
  exact go_fit hrow [] envelope (by simp [total]) (fun h => absurd rfl h)

/-- Each message but the last is as full as `max` allows: the next one's first row would have taken it past. -/
theorem batches_full (rows : List β) :
    ∀ i (hi : i + 1 < (batches envelope max size rows).length), ∃ r cs,
      (batches envelope max size rows)[i + 1] = r :: cs ∧
        max < envelope + total size (batches envelope max size rows)[i] + size r := by
  apply Full.getElem
  rw [batches_eq_go]
  exact go_full [] envelope (by simp [total])


/-! ## No split uses fewer messages -/

/-- Messages that each hold a row and fit in `max`. -/
def Fits (envelope max : Nat) (size : β → Nat) (parts : List (List β)) : Prop :=
  ∀ p ∈ parts, p ≠ [] ∧ envelope + total size p ≤ max

theorem total_take_le {l : List β} {n : Nat} : total size (l.take n) ≤ total size l := by
  conv => rhs; rw [← List.take_append_drop n l]
  rw [total_append]
  exact Nat.le_add_right _ _

theorem total_drop_le {l : List β} {n : Nat} : total size (l.drop n) ≤ total size l := by
  conv => rhs; rw [← List.take_append_drop n l]
  rw [total_append]
  exact Nat.le_add_left _ _

/-- What's left of rows split into messages that fit, past any number of them, splits into as many messages or
fewer. -/
theorem Fits.drop {parts : List (List β)} (h : Fits envelope max size parts) :
    ∀ k, ∃ rest, rest.flatten = parts.flatten.drop k ∧ Fits envelope max size rest ∧
      rest.length ≤ parts.length := by
  induction parts with
  | nil => intro k; exact ⟨[], by simp, by simp [Fits], by simp⟩
  | cons p parts ih =>
    intro k
    have hp := h p (by simp)
    have hparts : Fits envelope max size parts := fun q hq => h q (by simp [hq])
    by_cases hk : p.length ≤ k
    · obtain ⟨rest, h1, h2, h3⟩ := ih hparts (k - p.length)
      refine ⟨rest, ?_, h2, by simp; omega⟩
      rw [h1, List.flatten_cons, List.drop_append, List.drop_eq_nil_of_le hk, List.nil_append]
    · refine ⟨p.drop k :: parts, ?_, ?_, by simp⟩
      · rw [List.flatten_cons, List.flatten_cons, List.drop_append, Nat.sub_eq_zero_of_le (by omega)]
        simp
      · intro q hq
        rcases List.mem_cons.mp hq with rfl | hq
        · refine ⟨by simp; omega, ?_⟩
          have := total_drop_le (size := size) (l := p) (n := k)
          omega
        · exact hparts q hq

theorem greedy_fewest {G : List (List β)} (hfull : Full envelope max size G) (hne : ∀ g ∈ G, g ≠ []) :
    ∀ P : List (List β), P.flatten = G.flatten → Fits envelope max size P → G.length ≤ P.length := by
  induction G with
  | nil => intro P _ _; simp
  | cons g G ih =>
    intro P hflat hP
    rcases G with _ | ⟨h, G'⟩
    · have : P ≠ [] := by
        rintro rfl
        have := hne g (by simp)
        simp at hflat
        exact this hflat
      cases P with
      | nil => exact absurd rfl this
      | cons _ _ => simp
    · obtain ⟨⟨r, cs, rfl, hover⟩, hfull'⟩ := hfull
      cases P with
      | nil => simp at hflat
      | cons p P' =>
        have hp := hP p (by simp)
        have hP' : Fits envelope max size P' := fun q hq => hP q (by simp [hq])
        -- The first message of the split holds no more rows than the greedy one: one more would hold `r` too.
        have hle : p.length ≤ g.length := by
          refine Nat.le_of_not_lt fun hlt => ?_
          have hpre : p.take (g.length + 1) = g ++ [r] := by
            have htake := congrArg (List.take (g.length + 1)) hflat
            simp only [List.flatten_cons] at htake
            rw [List.take_append_of_le_length (l₁ := p) (by omega)] at htake
            rw [htake, List.take_append, List.take_of_length_le (l := g) (by omega),
              show g.length + 1 - g.length = 1 by omega]
            simp
          have := total_take_le (size := size) (l := p) (n := g.length + 1)
          rw [hpre, total_append, total_cons, total_nil] at this
          omega
        have hdrop := congrArg (List.drop g.length) hflat
        simp only [List.flatten_cons] at hdrop
        rw [List.drop_append, List.drop_eq_nil_of_le hle, List.nil_append, List.drop_append,
          List.drop_eq_nil_of_le (Nat.le_refl _), List.nil_append, Nat.sub_self, List.drop_zero] at hdrop
        obtain ⟨rest, h1, h2, h3⟩ := hP'.drop (g.length - p.length)
        have := ih hfull' (fun q hq => hne q (by simp [hq])) rest (by rw [h1, hdrop]; simp) h2
        simp at this ⊢
        omega

/-- No split of the rows into messages that each fit uses fewer than `batches` does. -/
theorem batches_fewest {rows : List β} {parts : List (List β)} (hflat : parts.flatten = rows)
    (hfits : Fits envelope max size parts) : (batches envelope max size rows).length ≤ parts.length := by
  refine greedy_fewest ?_ (batches_nonempty rows) parts (by rw [hflat, batches_flatten]) hfits
  rw [batches_eq_go]
  exact go_full [] envelope (by simp [total])

end RelayBatches

import RelayBatches.Proof
import RelayFeed.Model

/-!
# The proxy's copy of the feed is the agent's

* `activityChange_spec`: a change sends either a feed whole, from its start, with no run, or its new lines over a run
  of the feed last sent, which starts inside that feed and is as long as the change says.
* `relay_roundTrip`: from the full state a stream opens with, through any updates, the proxy refuses no change, and
  the feed it holds is the agent's as the agent last sent it: as long as the proxy counts it, and as much of its start
  as the proxy's budgets have room for, all of it when they have room for that many entries.

Neither needs a bound on the agent's feed: the agent sends at most `RelayCodec.MAX_FEED` of its newest entries, as
many as the proxy keeps (`RelayLimits.FEED`), so its feed limit never passes what the proxy keeps (`changes_limit`).
-/

namespace RelayFeed

open RelayBatches (fitCount)

variable {α : Type} [DecidableEq α]

theorem activityChange_spec {size : α → Nat} {d : Differ α} {snapshot : List α} {alone budget : Nat}
    {ch : Change α} {sent : List α} {lim : Nat}
    (h : activityChange size d snapshot alone budget = (some (ch, sent), lim)) :
    sent.length ≤ (snapshot.take d.limit).length ∧
      ((ch.tailFrom = -1 ∧ ch.tailCount = 0 ∧ sent = ch.head) ∨
        (0 ≤ ch.tailFrom ∧ ch.tailFrom.toNat < d.sent.length ∧ 0 < ch.tailCount ∧
          ch.tailCount ≤ d.sent.length - ch.tailFrom.toNat ∧
          sent = ch.head ++ (d.sent.drop ch.tailFrom.toNat).take ch.tailCount)) := by
  unfold activityChange at h
  extract_lets feed headSize tailFrom rest keepsTail natural fits encoded sentHead limit at h
  by_cases hbudget : fitCount (encoded.map size) sentHead budget < sentHead
  · simp [hbudget] at h
  · simp only [hbudget, ↓reduceIte, Prod.mk.injEq, Option.some.injEq] at h
    obtain ⟨⟨hch, hsent⟩, -⟩ := h
    subst hch hsent
    rename_i tail
    have henc : encoded = if fits = true then feed.take natural else feed := rfl
    have hsh : sentHead = if fits = true then natural else fitCount (feed.map size) feed.length alone := rfl
    have htail : tail = if (fits && keepsTail) = true then tailFrom else -1 := rfl
    have hnat : natural = if keepsTail = true then headSize else feed.length := rfl
    have hrest : rest = feed.drop headSize := rfl
    have hkt : keepsTail = (decide (tailFrom ≥ 0) && rest == (d.sent.drop tailFrom.toNat).take rest.length) := rfl
    have htf : tailFrom = if h : headSize < feed.length then (d.sent.idxOf feed[headSize] : Int) else -1 := rfl
    have hhs : headSize = feed.findIdx (· ∈ d.sent) := rfl
    show _ ≤ feed.length ∧ _
    dsimp only
    cases hf : fits with
    | false =>
      simp only [hf, Bool.false_eq_true, ↓reduceIte, Bool.false_and] at henc hsh htail ⊢
      refine ⟨by rw [List.length_take]; exact Nat.min_le_right _ _, .inl ⟨htail, by simp [htail], by rw [henc]⟩⟩
    | true =>
      simp only [hf, ↓reduceIte, Bool.true_and] at henc hsh htail ⊢
      cases hk : keepsTail with
      | false =>
        simp only [hk, Bool.false_eq_true, ↓reduceIte] at hnat htail
        refine ⟨Nat.le_refl _, .inl ⟨htail, by simp [htail], ?_⟩⟩
        rw [henc, hsh, hnat, List.take_take, Nat.min_self, List.take_length]
      | true =>
        simp only [hk, ↓reduceIte] at hnat htail
        rw [hk] at hkt
        simp only [Bool.true_eq, Bool.and_eq_true, decide_eq_true_eq, beq_iff_eq] at hkt
        obtain ⟨hge, hrun⟩ := hkt
        have hlt : headSize < feed.length := by
          refine Nat.lt_of_not_le fun hn => ?_
          have hn' : ¬headSize < feed.length := Nat.not_lt.mpr hn
          rw [htf] at hge
          simp only [hn', ↓reduceDIte] at hge
          omega
        have hin : feed[headSize] ∈ d.sent := by
          have := List.findIdx_getElem (p := (· ∈ d.sent)) (xs := feed) (w := hhs ▸ hlt)
          simpa [← hhs] using this
        have hidx : d.sent.idxOf feed[headSize] < d.sent.length := List.idxOf_lt_length_iff.mpr hin
        have htn : tailFrom.toNat = d.sent.idxOf feed[headSize] := by rw [htf]; simp [hlt]
        rw [htail]
        refine ⟨Nat.le_refl _, .inr ⟨hge, by rw [htn]; exact hidx, ?_, ?_, ?_⟩⟩
        · simp only [hge, ↓reduceIte, hrest, List.length_drop]
          omega
        · simp only [hge, ↓reduceIte]
          have := congrArg List.length hrun
          simp only [List.length_take, List.length_drop] at this
          omega
        · simp only [hge, ↓reduceIte]
          rw [← hrun, henc, hsh, hnat, List.take_take, Nat.min_self, hrest, List.take_append_drop]


theorem activityChange_limit (size : α → Nat) (d : Differ α) (snapshot : List α) (alone budget : Nat) :
    (activityChange size d snapshot alone budget).2 ≤ d.limit := by
  unfold activityChange
  extract_lets feed headSize tailFrom rest keepsTail natural fits encoded sentHead limit
  have hlim : limit ≤ d.limit := by
    have hl : limit = if fits = true then d.limit else sentHead := rfl
    have hs : sentHead = if fits = true then natural else fitCount (feed.map size) feed.length alone := rfl
    have hfeed : feed.length ≤ d.limit := List.length_take_le _ _
    cases hf : fits
    · simp only [hf, Bool.false_eq_true, ↓reduceIte] at hl hs
      rw [hl, hs]
      exact Nat.le_trans (RelayBatches.fitCount_spec (by simp)).1 hfeed
    · simp only [hf, ↓reduceIte] at hl
      rw [hl]
      exact Nat.le_refl _
  split
  · exact hlim
  · exact hlim

omit [DecidableEq α] in
theorem full_limit (cap : Nat) (size : α → Nat) (snapshot : List α) (budget : Nat) :
    (full cap size snapshot budget).1.limit ≤ cap := by
  simp only [full]
  split
  · have := List.length_take_le cap snapshot
    omega
  · exact Nat.le_refl _

omit [DecidableEq α] in
theorem full_length (cap : Nat) (size : α → Nat) (snapshot : List α) (budget : Nat) :
    (full cap size snapshot budget).2.length ≤ cap := by
  simp only [full, List.length_take]
  omega

omit [DecidableEq α] in
theorem full_sent (cap : Nat) (size : α → Nat) (snapshot : List α) (budget : Nat) :
    (full cap size snapshot budget).1.sent = (full cap size snapshot budget).2 := rfl

/-- The agent's feed limit never passes what the proxy keeps. -/
theorem changes_limit {size : α → Nat} {cap : Nat} {d : Differ α} (hlim : d.limit ≤ cap) (snapshot : List α)
    (changed : Bool) (alone budget fullBudget : Nat) (tooLarge : Bool) :
    (changes cap size d snapshot changed alone budget fullBudget tooLarge).1.limit ≤ cap := by
  cases tooLarge with
  | true => exact full_limit cap size snapshot fullBudget
  | false =>
    cases changed with
    | false => exact hlim
    | true =>
      simp only [changes, ↓reduceIte, Bool.false_eq_true]
      have hac := activityChange_limit size d snapshot alone budget
      cases h : activityChange size d snapshot alone budget with
      | mk feedChange lim =>
        rw [h] at hac
        cases feedChange with
        | none => exact Nat.le_trans hac hlim
        | some p => exact Nat.le_trans hac hlim

/-! ## The proxy's copy -/

/-- The proxy's feed is the agent's as the agent last sent it: as long, and as much of its start as the copy had room
for. -/
def RoundTrip (d : Differ α) (c : Copy α) : Prop := c.sentFeed = d.sent.length ∧ c.activity <+: d.sent

omit [DecidableEq α] in
theorem start_roundTrip (cap : Nat) (size : α → Nat) (snapshot : List α) (budget room : Nat) :
    RoundTrip (full cap size snapshot budget).1 (start cap (full cap size snapshot budget).2 room) ∧
      (cap ≤ room →
        (start cap (full cap size snapshot budget).2 room).activity = (full cap size snapshot budget).1.sent) := by
  have hle := full_length cap size snapshot budget
  have hs := full_sent cap size snapshot budget
  refine ⟨⟨?_, ?_⟩, fun hroom => ?_⟩
  · simp only [start, holdFeed, List.take_of_length_le hle, hs]
  · simp only [start, holdFeed, List.take_of_length_le hle, hs]
    exact List.take_prefix _ _
  · simp only [start, holdFeed, List.take_of_length_le hle, hs]
    exact List.take_of_length_le (by omega)

omit [DecidableEq α] in
/-- A run of `l` past `start` that the copy holds, up to `count` of them, is the start of the agent's run there. -/
theorem held_run {sent held : List α} (h : held <+: sent) (t count : Nat) :
    (held.drop (min t held.length)).take (keptTail (held.length - min t held.length) count) <+:
      (sent.drop t).take count ∨ count = 0 := by
  by_cases hc : count = 0
  · exact .inr hc
  left
  have hk : keptTail (held.length - min t held.length) count = min (held.length - min t held.length) count := by
    simp [keptTail, Nat.pos_of_ne_zero hc]
  rw [hk]
  by_cases ht : t ≤ held.length
  · rw [Nat.min_eq_left ht]
    rw [List.prefix_iff_eq_take.mp h, List.drop_take, List.take_take]
    rw [List.prefix_iff_eq_take]
    simp only [List.length_take, List.length_drop, List.take_take]
    congr 1
    omega
  · rw [Nat.min_eq_right (Nat.le_of_lt (Nat.lt_of_not_le ht)), List.drop_length]
    simp

omit [DecidableEq α] in
theorem takeFeed_roundTrip {cap room : Nat} {d : Differ α} {c : Copy α} (hrt : RoundTrip d c) {ch : Change α}
    {sent : List α} (lim : Nat) (hlen : sent.length ≤ cap)
    (hspec : (ch.tailFrom = -1 ∧ ch.tailCount = 0 ∧ sent = ch.head) ∨
      (0 ≤ ch.tailFrom ∧ ch.tailFrom.toNat < d.sent.length ∧ 0 < ch.tailCount ∧
        ch.tailCount ≤ d.sent.length - ch.tailFrom.toNat ∧
        sent = ch.head ++ (d.sent.drop ch.tailFrom.toNat).take ch.tailCount)) :
    ¬ch.tailFrom > c.sentFeed ∧ RoundTrip ⟨sent, lim⟩ (takeFeed cap c ch room) ∧
      (c.activity = d.sent → cap ≤ room → (takeFeed cap c ch room).activity = sent) := by
  obtain ⟨hsf, hpre⟩ := hrt
  rcases hspec with ⟨htf, htc, rfl⟩ | ⟨hge, hlt, hpos, htcle, rfl⟩
  · have hhead : ch.head.take cap = ch.head := List.take_of_length_le hlen
    refine ⟨by omega, ?_, ?_⟩
    · simp only [RoundTrip, takeFeed, holdFeedChange, holdFeed, hhead, htf, htc, keptTail]
      simp only [Int.reduceNeg, ge_iff_le, Int.reduceLE, ↓reduceIte, Nat.add_zero, Nat.lt_irrefl,
        Int.reduceLT, Nat.sub_self, List.take_zero, List.append_nil, hhead]
      exact ⟨Nat.min_eq_left hlen, List.take_prefix _ _⟩
    · intro _ hroom
      simp only [takeFeed, holdFeedChange, holdFeed, hhead, htf, htc, keptTail, Int.reduceNeg, Int.reduceLT,
        ↓reduceIte, Nat.lt_irrefl, Nat.add_zero, Nat.sub_self, List.take_zero, List.append_nil]
      exact List.take_of_length_le (by omega)
  · have hcast : (ch.tailFrom.toNat : Int) = ch.tailFrom := Int.toNat_of_nonneg hge
    have hnneg : ¬ch.tailFrom < 0 := by omega
    have hheadlen : ch.head.length ≤ cap := by simp at hlen; omega
    have hhead : ch.head.take cap = ch.head := List.take_of_length_le hheadlen
    have hsentTail : keptTail (c.sentFeed - ch.tailFrom.toNat) ch.tailCount = ch.tailCount := by
      simp only [keptTail, hpos, ↓reduceIte, hsf]
      omega
    have hrunlen : ((d.sent.drop ch.tailFrom.toNat).take ch.tailCount).length = ch.tailCount := by
      simp only [List.length_take, List.length_drop]
      omega
    refine ⟨by omega, ⟨?_, ?_⟩, ?_⟩
    · simp only [takeFeed, holdFeedChange, holdFeed, hhead, ge_iff_le, hge, ↓reduceIte, hsentTail]
      simp only [List.length_append, hrunlen] at hlen ⊢
      omega
    · simp only [takeFeed, holdFeedChange, holdFeed, hhead, hnneg, ↓reduceIte]
      refine (List.take_prefix _ _).trans ((List.take_prefix _ _).trans ?_)
      rw [Nat.add_sub_cancel_left, List.prefix_append_right_inj]
      exact (held_run hpre ch.tailFrom.toNat ch.tailCount).resolve_right (by omega)
    · intro hexact hroom
      simp only [takeFeed, holdFeedChange, holdFeed, hhead, hnneg, ↓reduceIte, hexact, Nat.add_sub_cancel_left]
      have hmin : min ch.tailFrom.toNat d.sent.length = ch.tailFrom.toNat := Nat.min_eq_left (by omega)
      have hkept : keptTail (d.sent.length - ch.tailFrom.toNat) ch.tailCount = ch.tailCount := by
        simp only [keptTail, hpos, ↓reduceIte]
        omega
      rw [hmin, hkept, List.take_of_length_le hlen, List.take_of_length_le (by omega)]


/-! ## A run of changes -/

/-- A change keeps the copy's feed the agent's, and the copy never refuses it. -/
theorem changes_roundTrip {size : α → Nat} {cap : Nat} {d : Differ α} {c : Copy α} (hrt : RoundTrip d c)
    (hlim : d.limit ≤ cap) (snapshot : List α) (changed : Bool) (alone budget fullBudget : Nat) (tooLarge : Bool)
    (room : Nat) :
    ∃ c', receive cap c (changes cap size d snapshot changed alone budget fullBudget tooLarge).2 room = some c' ∧
      RoundTrip (changes cap size d snapshot changed alone budget fullBudget tooLarge).1 c' ∧
      (c.activity = d.sent → cap ≤ room →
        c'.activity = (changes cap size d snapshot changed alone budget fullBudget tooLarge).1.sent) := by
  cases tooLarge with
  | true =>
    obtain ⟨h1, h2⟩ := start_roundTrip cap size snapshot fullBudget room
    exact ⟨_, rfl, h1, fun _ => h2⟩
  | false =>
    have hnone : ∀ lim : Nat,
        ∃ c', receive cap c (Sent.change none) room = some c' ∧ RoundTrip ⟨d.sent, lim⟩ c' ∧
        (c.activity = d.sent → cap ≤ room → c'.activity = d.sent) :=
      fun _ => ⟨c, rfl, hrt, fun h _ => h⟩
    cases changed with
    | false => exact hnone d.limit
    | true =>
      simp only [changes, ↓reduceIte, Bool.false_eq_true]
      cases hac : activityChange size d snapshot alone budget with
      | mk feedChange lim =>
        cases feedChange with
        | none => exact hnone lim
        | some p =>
          obtain ⟨ch, sent⟩ := p
          obtain ⟨hlen, hspec⟩ := activityChange_spec hac
          obtain ⟨hok, hrt', hexact⟩ := takeFeed_roundTrip (cap := cap) (room := room) hrt lim
            (Nat.le_trans hlen (Nat.le_trans (List.length_take_le _ _) hlim)) hspec
          refine ⟨takeFeed cap c ch room, ?_, hrt', hexact⟩
          simp only [receive, change, hok, ↓reduceIte]

/-- What a dashboard update brings to the feed: the agent's snapshot and the budgets it's sent within, and the room
the copy has as it applies it. -/
structure Input (α : Type) where
  snapshot : List α
  changed : Bool
  alone : Nat
  budget : Nat
  fullBudget : Nat
  tooLarge : Bool
  room : Nat

/-- The agent sends an update, and the proxy applies it, or refuses it, ending the stream. -/
def step (size : α → Nat) (cap : Nat) (s : Differ α × Copy α) (i : Input α) : Option (Differ α × Copy α) :=
  let r := changes cap size s.1 i.snapshot i.changed i.alone i.budget i.fullBudget i.tooLarge
  (receive cap s.2 r.2 i.room).map fun c => (r.1, c)

/-- A stream opens with a full state. -/
def connect (size : α → Nat) (cap : Nat) (snapshot : List α) (budget room : Nat) : Differ α × Copy α :=
  ((full cap size snapshot budget).1, start cap (full cap size snapshot budget).2 room)

def run (size : α → Nat) (cap : Nat) : Differ α × Copy α → List (Input α) → Option (Differ α × Copy α)
  | s, [] => some s
  | s, i :: is => (step size cap s i).bind fun s => run size cap s is

theorem run_roundTrip {size : α → Nat} {cap : Nat} :
    ∀ (is : List (Input α)) (s : Differ α × Copy α), RoundTrip s.1 s.2 → s.1.limit ≤ cap →
      ∃ s', run size cap s is = some s' ∧ RoundTrip s'.1 s'.2 ∧
        (s.2.activity = s.1.sent → (∀ i ∈ is, cap ≤ i.room) → s'.2.activity = s'.1.sent) := by
  intro is
  induction is with
  | nil => intro s h _; exact ⟨s, rfl, h, fun h _ => h⟩
  | cons i is ih =>
    intro s h hlim
    obtain ⟨c', hc', hrt', hexact'⟩ :=
      changes_roundTrip (size := size) h hlim i.snapshot i.changed i.alone i.budget i.fullBudget i.tooLarge i.room
    obtain ⟨s'', hrun, hrt'', hexact''⟩ :=
      ih ((changes cap size s.1 i.snapshot i.changed i.alone i.budget i.fullBudget i.tooLarge).1, c') hrt'
        (changes_limit hlim i.snapshot i.changed i.alone i.budget i.fullBudget i.tooLarge)
    refine ⟨s'', ?_, hrt'', fun hex hroom => hexact'' (hexact' hex (hroom i (by simp))) fun j hj =>
      hroom j (by simp [hj])⟩
    simp only [run, step, hc', Option.map_some, Option.bind_some]
    exact hrun

/-- From the full state a stream opens with, through any updates, the proxy refuses no change, and its feed is the
agent's as the agent last sent it: as long, and as much of its start as its budgets have room for; all of it when they
have room for that many entries. -/
theorem relay_roundTrip (size : α → Nat) (cap : Nat) (snapshot : List α) (budget room : Nat)
    (is : List (Input α)) :
    ∃ s, run size cap (connect size cap snapshot budget room) is = some s ∧
      s.2.sentFeed = s.1.sent.length ∧ s.2.activity <+: s.1.sent ∧
      (cap ≤ room → (∀ i ∈ is, cap ≤ i.room) → s.2.activity = s.1.sent) := by
  obtain ⟨h1, h2⟩ := start_roundTrip cap size snapshot budget room
  obtain ⟨s, hrun, ⟨hsf, hpre⟩, hexact⟩ :=
    run_roundTrip (size := size) is (connect size cap snapshot budget room) h1 (full_limit cap size snapshot budget)
  exact ⟨s, hrun, hsf, hpre, fun hroom hrooms => hexact (h2 hroom) hrooms⟩

end RelayFeed

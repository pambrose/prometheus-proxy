import RelayBatches.Proof
import RelayFeed.Model

/-!
# The proxy's copy of the feed is the agent's

* `activityChange_spec`: a change sends either a feed whole, from its start, with no run, or its new lines over a run
  of the feed last sent, which starts inside that feed and is as long as the change says.
* `relay_roundTrip`: from the full state a stream opens with, through any updates, the proxy refuses no change for its
  feed, and the feed it holds is the agent's as the agent last sent it: as long as the proxy counts it, and as much of
  its start as the proxy's budgets have room for, all of it when they have room for that many entries.

Neither needs a bound on the agent's feed: the agent's feed limit never passes `RelayCodec.MAX_FEED`, the proxy's
`RelayLimits.FEED` (`full_limit`, `changes_limit`).
-/

namespace RelayFeed

open RelayBatches (fitCount)

variable {α : Type} [DecidableEq α]

omit [DecidableEq α] in
/-- What a change sends, given the feed `d` last sent: a feed whole, with no run, or its new lines over a run of the
feed last sent, which starts inside it and is as long as the change says. -/
def Sends (d : Differ α) (ch : Change α) (sent : List α) : Prop :=
  (ch.tailFrom = -1 ∧ ch.tailCount = 0 ∧ sent = ch.head) ∨
    (0 ≤ ch.tailFrom ∧ ch.tailFrom.toNat < d.sent.length ∧ 0 < ch.tailCount ∧
      ch.tailCount ≤ d.sent.length - ch.tailFrom.toNat ∧
      sent = ch.head ++ (d.sent.drop ch.tailFrom.toNat).take ch.tailCount)

theorem activityChange_spec {size : α → Nat} {d : Differ α} {snapshot : List α} {alone budget : Nat}
    {ch : Change α} {sent : List α} {lim : Nat}
    (h : activityChange size d snapshot alone budget = (some (ch, sent), lim)) :
    sent.length ≤ (snapshot.take d.limit).length ∧ Sends d ch sent := by
  unfold activityChange at h
  extract_lets feed headSize tailFrom rest keepsTail natural fits encoded sentHead limit at h
  split at h
  · simp at h
  · simp only [Prod.mk.injEq, Option.some.injEq] at h
    obtain ⟨⟨rfl, rfl⟩, -⟩ := h
    rename_i tail _
    show _ ≤ feed.length ∧ _
    dsimp only [Sends]
    cases hf : fits with
    | false => grind
    | true =>
      cases hk : keepsTail with
      | false => grind
      | true =>
        have ⟨hge, hrun⟩ : 0 ≤ tailFrom ∧ rest = (d.sent.drop tailFrom.toNat).take rest.length := by
          simpa [keepsTail] using hk
        have hlt : headSize < feed.length := by
          refine Nat.lt_of_not_le fun hn => ?_
          simp [tailFrom, Nat.not_lt.mpr hn] at hge
        have hin : feed[headSize] ∈ d.sent := by
          simpa using List.findIdx_getElem (p := (· ∈ d.sent)) (xs := feed) (w := hlt)
        have htn : tailFrom.toNat = d.sent.idxOf feed[headSize] := by simp [tailFrom, hlt]
        have hidx := List.idxOf_lt_length_iff.mpr hin
        have hlen := congrArg List.length hrun
        have hr : rest.length = feed.length - headSize := List.length_drop
        have ht : tail = tailFrom := by simp [tail, hf, hk]
        simp only [List.length_take, List.length_drop] at hlen
        simp only [↓reduceIte, ht, hge, ← hrun]
        refine ⟨Nat.le_refl _, .inr ⟨trivial, by omega, by omega, by omega, ?_⟩⟩
        simp [encoded, sentHead, natural, hf, hk, rest, List.take_take]

theorem activityChange_limit (size : α → Nat) (d : Differ α) (snapshot : List α) (alone budget : Nat) :
    (activityChange size d snapshot alone budget).2 ≤ d.limit := by
  unfold activityChange
  extract_lets feed headSize tailFrom rest keepsTail natural fits encoded sentHead limit
  have := (RelayBatches.fitCount_spec (sizes := feed.map size) (upTo := feed.length) (budget := alone) (by simp)).1
  have : feed.length ≤ d.limit := List.length_take_le _ _
  grind

omit [DecidableEq α] in
theorem full_limit (cap : Nat) (size : α → Nat) (snapshot : List α) (budget : Nat) :
    (full cap size snapshot budget).1.limit ≤ cap := by
  simp only [full, List.length_take]
  split <;> omega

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
  grind [changes, full_limit, activityChange_limit]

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
  simp only [RoundTrip, start, holdFeed, List.take_of_length_le hle, full_sent]
  exact ⟨⟨trivial, List.take_prefix _ _⟩, fun _ => List.take_of_length_le (by omega)⟩

omit [DecidableEq α] in
/-- Of a run of `count` entries from `t`, a copy holding the start of `sent` holds the start of `sent`'s. -/
theorem held_run {sent held : List α} (h : held <+: sent) (t : Nat) {count : Nat} (hc : 0 < count) :
    (held.drop (min t held.length)).take (keptTail (held.length - min t held.length) count) <+:
      (sent.drop t).take count := by
  rw [List.prefix_iff_getElem?] at h ⊢
  grind [keptTail]

omit [DecidableEq α] in
theorem takeFeed_roundTrip {cap room : Nat} {d : Differ α} {c : Copy α} (hrt : RoundTrip d c) {ch : Change α}
    {sent : List α} (lim : Nat) (hlen : sent.length ≤ cap)
    (hspec : Sends d ch sent) :
    ¬ch.tailFrom > c.sentFeed ∧ RoundTrip ⟨sent, lim⟩ (takeFeed cap c ch room) ∧
      (c.activity = d.sent → cap ≤ room → (takeFeed cap c ch room).activity = sent) := by
  obtain ⟨hsf, hpre⟩ := hrt
  rcases hspec with ⟨htf, htc, rfl⟩ | ⟨hge, hlt, hpos, htcle, rfl⟩
  · have hhead : ch.head.take cap = ch.head := List.take_of_length_le hlen
    have hT : takeFeed cap c ch room = ⟨ch.head.take room, min ch.head.length cap⟩ := by
      simp [takeFeed, holdFeedChange, holdFeed, hhead, htf, htc, keptTail]
    refine ⟨by omega, ?_, fun _ hroom => ?_⟩ <;> simp only [RoundTrip, hT]
    · exact ⟨Nat.min_eq_left hlen, List.take_prefix _ _⟩
    · exact List.take_of_length_le (by omega)
  · have hnneg : ¬ch.tailFrom < 0 := by omega
    have hhead : ch.head.take cap = ch.head := List.take_of_length_le (by simp at hlen; omega)
    have hkept : keptTail (d.sent.length - ch.tailFrom.toNat) ch.tailCount = ch.tailCount := by
      simp only [keptTail, hpos, ↓reduceIte]
      omega
    refine ⟨by omega, ⟨?_, ?_⟩, ?_⟩
    · simp only [takeFeed, holdFeedChange, holdFeed, hhead, ge_iff_le, hge, ↓reduceIte, hsf, hkept]
      simp only [List.length_append, List.length_take, List.length_drop] at hlen ⊢
      omega
    · simp only [takeFeed, holdFeedChange, holdFeed, hhead, hnneg, ↓reduceIte]
      refine (List.take_prefix _ _).trans ((List.take_prefix _ _).trans ?_)
      rw [Nat.add_sub_cancel_left, List.prefix_append_right_inj]
      exact held_run hpre ch.tailFrom.toNat hpos
    · intro hexact hroom
      simp only [takeFeed, holdFeedChange, holdFeed, hhead, hnneg, ↓reduceIte, hexact, Nat.add_sub_cancel_left]
      rw [Nat.min_eq_left (by omega), hkept, List.take_of_length_le hlen, List.take_of_length_le (by omega)]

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

/-- From the full state a stream opens with, through any updates, the proxy refuses no change for its feed, which is the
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

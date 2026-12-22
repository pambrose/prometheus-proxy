import LoginLimiter.Model

/-!
# What the limiter refuses, and what it lets through

Over every run of its calls (`Reach`), a login's check and its record with any others' between:

* `allowed_under`: a login let through finds fewer than `perAddress` wrong logins of its address within the window, and
  fewer than `overall` in all, unless its address logged in rightly within `knownFor`.
* `refused_over`: a login is refused only when one of those counts is reached, the overall one only for an address that
  isn't known. So `known_let_in`: an address that logged in rightly of late, with fewer than `perAddress` wrong logins
  within the window, is let in however many others' have been wrong.

Over every run of logins taken one at a time (`Logins`):

* `span_overall`: at most `overall` wrong logins, but for known addresses', are let through in any span of one window,
  and `span_address`: at most `perAddress` of one address's, since its entry was last dropped.

An address's wrong logins are those since its entry was last dropped, as `maxAddresses` other addresses can have it be.
The overall count is never dropped. Logins checked at once can pass a limit together, each before another's is recorded
(`Model.lean` has a case), so the spans' bounds need `Logins`, where the first two hold of every run.

Each follows from `Tracks`: a list of marks is the end of the history it stands for, short of the limit only when all
that it left out is a window old.
-/

namespace LoginLimiter

variable {K : Type} [DecidableEq K] {cfg : Config}

@[simp] theorem set_same {β : Type} {f : K → β} {a : K} {b : β} : set f a b a = b := by simp [set]

theorem set_other {β : Type} {f : K → β} {a x : K} {b : β} (h : x ≠ a) : set f a b x = f x := by simp [set, h]

/-! ## A list of marks, and the history it stands for -/

/-- `marks` is what's kept, at `c`, of `history`: its end, at most `limit` long, all but it a window old if shorter. -/
structure Tracks (window limit c : Nat) (history marks : List Nat) : Prop where
  sorted : history.Pairwise (· ≤ ·)
  past : ∀ m ∈ history, m ≤ c
  short : marks.length ≤ limit
  split : ∃ pre, history = pre ++ marks ∧ (marks.length = limit ∨ ∀ m ∈ pre, m + window ≤ c)

theorem Tracks.nil {window limit c : Nat} : Tracks window limit c [] [] :=
  ⟨.nil, by simp, by simp, [], by simp, .inr (by simp)⟩

theorem Tracks.later {window limit c c' : Nat} {history marks : List Nat} (h : Tracks window limit c history marks)
    (hc : c ≤ c') : Tracks window limit c' history marks := by
  obtain ⟨pre, he, hp⟩ := h.split
  exact ⟨h.sorted, fun m hm => Nat.le_trans (h.past m hm) hc, h.short, pre, he,
    hp.imp_right fun hp m hm => Nat.le_trans (hp m hm) hc⟩

/-- `prune` drops a run of marks from the front, each a window old at `hi`, and stops at one that wasn't at `lo`. -/
theorem prune_split {window lo hi : Nat} (marks : List Nat) {clock : Nat → Nat}
    (hr : ∀ i, lo ≤ clock i ∧ clock i ≤ hi) (hw : 0 < window) :
    ∃ old, marks = old ++ prune window clock marks ∧ (∀ m ∈ old, m + window ≤ hi) ∧
      ∀ m ∈ (prune window clock marks).head?, lo < m + window := by
  induction marks generalizing clock with
  | nil => exact ⟨[], by simp [prune]⟩
  | cons m ms ih =>
    have h0 := hr 0
    by_cases h : clock 0 - m ≥ window
    · obtain ⟨old, he, ho, hh⟩ := ih (clock := fun i => clock (i + 1)) fun i => hr (i + 1)
      refine ⟨m :: old, ?_, ?_, ?_⟩
      · simp only [prune, ite_eq_left h, List.cons_append]; rw [← he]
      · intro x hx
        rcases List.mem_cons.mp hx with rfl | hx
        · omega
        · exact ho x hx
      · simpa only [prune, ite_eq_left h] using hh
    · refine ⟨[], by simp [prune, h], by simp, ?_⟩
      simp only [prune, ite_eq_right h, List.head?_cons, Option.mem_some_iff]
      rintro x rfl
      omega

theorem Tracks.prune {window limit c lo hi : Nat} {history marks : List Nat} {clock : Nat → Nat}
    (h : Tracks window limit c history marks) (hw : 0 < window) (hc : c ≤ lo)
    (hr : ∀ i, lo ≤ clock i ∧ clock i ≤ hi) : Tracks window limit hi history (prune window clock marks) := by
  have hlh : lo ≤ hi := Nat.le_trans (hr 0).1 (hr 0).2
  obtain ⟨pre, he, hp⟩ := h.split
  obtain ⟨old, ho, hold, -⟩ := prune_split marks hr hw
  have hlen := congrArg List.length ho
  rw [List.length_append] at hlen
  have hs := h.short
  refine ⟨h.sorted, fun m hm => by have := h.past m hm; omega, by omega, pre ++ old, ?_, ?_⟩
  · rw [List.append_assoc, ← ho, he]
  · cases old with
    | nil =>
      simp only [List.nil_append] at ho
      rw [← ho, List.append_nil]
      exact hp.imp_right fun hp m hm => by have := hp m hm; omega
    | cons o os =>
      refine .inr fun m hm => ?_
      rcases List.mem_append.mp hm with hm | hm
      · have hso := h.sorted
        rw [he, ho] at hso
        have := (List.pairwise_append.mp hso).2.2 m hm o (by simp)
        have := hold o (by simp)
        omega
      · exact hold m hm

/-- A list that isn't full holds every mark of its history that's within the window. -/
theorem Tracks.recent_lt {window limit c : Nat} {history marks : List Nat} (h : Tracks window limit c history marks)
    (hs : marks.length < limit) : recent window c history < limit := by
  obtain ⟨pre, he, hp⟩ := h.split
  have hp := hp.resolve_left (by omega)
  have h0 : pre.countP (fun m => decide (c < m + window)) = 0 := by
    rw [List.countP_eq_zero]
    intro m hm
    have := hp m hm
    simp; omega
  have := List.countP_le_length (p := fun m => decide (c < m + window)) (l := marks)
  rw [recent, he, List.countP_append, h0]
  omega

/-- A list just pruned holds only marks within the window as the call began. -/
theorem Tracks.recent_ge {window limit c lo hi : Nat} {history marks : List Nat} {clock : Nat → Nat}
    (h : Tracks window limit c history marks) (hw : 0 < window) (hr : ∀ i, lo ≤ clock i ∧ clock i ≤ hi) :
    (LoginLimiter.prune window clock marks).length ≤ recent window lo history := by
  obtain ⟨pre, he, -⟩ := h.split
  obtain ⟨old, ho, -, hh⟩ := prune_split marks hr hw
  have hso := h.sorted
  rw [he, ho] at hso
  have hs := (List.pairwise_append.mp (List.pairwise_append.mp hso).2.1).2.1
  have hall : (LoginLimiter.prune window clock marks).countP (fun m => decide (lo < m + window)) =
      (LoginLimiter.prune window clock marks).length := by
    rw [List.countP_eq_length]
    revert hs hh
    cases LoginLimiter.prune window clock marks with
    | nil => simp
    | cons m ms =>
      intro hh hs x hx
      have hm := hh m (by simp)
      rcases List.mem_cons.mp hx with rfl | hx
      · simpa using hm
      · have := (List.pairwise_cons.mp hs).1 x hx
        simp; omega
  have hsplit := congrArg (List.countP fun m => decide (lo < m + window)) (he.trans (congrArg (pre ++ ·) ho))
  simp only [List.countP_append, hall] at hsplit
  simp only [recent, hsplit]
  omega

theorem Tracks.add {window limit c lo hi : Nat} {history marks : List Nat} {clock : Nat → Nat}
    (h : Tracks window limit c history marks) (hw : 0 < window) (hc : c ≤ lo)
    (hr : ∀ i, lo ≤ clock i ∧ clock i ≤ hi) :
    Tracks window limit hi (history ++ [lo]) (add window clock marks lo limit).1 := by
  have hlh : lo ≤ hi := Nat.le_trans (hr 0).1 (hr 0).2
  have h' := h.prune hw hc hr
  obtain ⟨pre, he, hp⟩ := h'.split
  have hs := h'.short
  simp only [LoginLimiter.add]
  generalize LoginLimiter.prune window clock marks = kept at he hp hs
  refine ⟨?_, ?_, by simp only [List.length_drop]; omega,
    pre ++ (kept ++ [lo]).take ((kept ++ [lo]).length - limit), ?_, ?_⟩
  · refine List.pairwise_append.mpr ⟨h.sorted, by simp, fun m hm x hx => ?_⟩
    have := h.past m hm
    simp only [List.mem_singleton] at hx
    omega
  · intro m hm
    rcases List.mem_append.mp hm with hm | hm
    · exact h'.past m hm
    · simp only [List.mem_singleton] at hm; omega
  · rw [List.append_assoc, List.take_append_drop, he, List.append_assoc]
  · by_cases hf : limit ≤ kept.length + 1
    · left; simp only [List.length_drop, List.length_append, List.length_singleton]; omega
    · have hz : (kept ++ [lo]).length - limit = 0 := by
        simp only [List.length_append, List.length_singleton]; omega
      rw [hz, List.take_zero, List.append_nil]
      exact .inr (hp.resolve_left (by omega))

/-! ## Every run keeps its lists in step with its history -/

structure Inv (cfg : Config) (s : State K) (log : List (Entry K)) (c : Nat) : Prop where
  all : Tracks cfg.window cfg.overall c (wrongs log) s.all
  address : ∀ key, Tracks cfg.window cfg.perAddress c (wrongsOf key log) (s.byAddress key)
  known : ∀ key, s.known key = lastRight key log

theorem Reads.le (r : Reads) : r.lo ≤ r.hi := Nat.le_trans r.known_in.1 r.known_in.2

theorem Inv.check {s : State K} {log : List (Entry K)} {c : Nat} (h : Inv cfg s log c) (hw : 0 < cfg.window) (key : K)
    (r : Reads) (hc : c ≤ r.lo) : Inv cfg (isBlocked cfg s key r).1 log r.hi := by
  have hle := Nat.le_trans hc r.le
  have ha : ∀ k, Tracks cfg.window cfg.perAddress r.hi (wrongsOf k log)
      (set s.byAddress key (prune cfg.window r.address (s.byAddress key)) k) := by
    intro k
    by_cases hk : k = key
    · subst hk; rw [set_same]; exact (h.address k).prune hw hc r.address_in
    · rw [set_other hk]; exact (h.address k).later hle
  simp only [isBlocked]
  split
  · exact ⟨h.all.later hle, ha, h.known⟩
  · exact ⟨h.all.prune hw hc r.overall_in, ha, h.known⟩

theorem reach_inv {s : State K} {log : List (Entry K)} {c : Nat} (hw : 0 < cfg.window) (h : Reach cfg s log c) :
    Inv cfg s log c := by
  induction h with
  | init => exact ⟨.nil, fun _ => .nil, fun _ => rfl⟩
  | check key r _ hc ih => exact ih.check hw key r hc
  | wrong key r spared _ hc ih =>
    refine ⟨by simpa [recordFailure, wrongs] using ih.all.add hw hc r.overall_in, fun k => ?_, fun k => ?_⟩
    · by_cases hk : k = key
      · subst hk; simpa [recordFailure, wrongsOf] using (ih.address k).add hw hc r.address_in
      · simpa [recordFailure, wrongsOf, set_other hk, hk] using (ih.address k).later (Nat.le_trans hc r.le)
    · simpa [recordFailure, lastRight] using ih.known k
  | right key now _ hc ih =>
    refine ⟨by simpa [recordSuccess, wrongs] using ih.all.later hc, fun k => ?_, fun k => ?_⟩
    · simpa [recordSuccess, wrongsOf] using (ih.address k).later hc
    · by_cases hk : k = key
      · subst hk; simp [recordSuccess, lastRight]
      · simpa [recordSuccess, lastRight, set_other hk, hk] using ih.known k
  | dropMarks key _ ih =>
    refine ⟨by simpa [wrongs] using ih.all, fun k => ?_, fun k => by simpa [lastRight] using ih.known k⟩
    by_cases hk : k = key
    · subst hk; simpa [wrongsOf] using Tracks.nil
    · simpa [wrongsOf, set_other hk, hk] using ih.address k
  | dropKnown key _ ih =>
    refine ⟨by simpa [wrongs] using ih.all, fun k => by simpa [wrongsOf] using ih.address k, fun k => ?_⟩
    by_cases hk : k = key
    · subst hk; simp [lastRight]
    · simpa [lastRight, set_other hk, hk] using ih.known k

/-! ## What a check says -/

/-- A login let through finds fewer than `perAddress` wrong logins of its address, less than a window old as the check
ends, and fewer than `overall` in all, unless its address is known. -/
theorem allowed_under {s : State K} {log : List (Entry K)} {c : Nat} (hw : 0 < cfg.window) (h : Reach cfg s log c)
    {key : K} {r : Reads} (hc : c ≤ r.lo) (ha : (isBlocked cfg s key r).2 = false) :
    recent cfg.window r.hi (wrongsOf key log) < cfg.perAddress ∧
      (knownLate cfg key log r.known = true ∨ recent cfg.window r.hi (wrongs log) < cfg.overall) := by
  have hi := reach_inv hw h
  simp only [isBlocked, hi.known key] at ha
  split at ha
  · cases ha
  · rename_i hf
    refine ⟨((hi.address key).prune hw hc r.address_in).recent_lt (by simpa [isFull] using hf), ?_⟩
    simp only [Bool.and_eq_false_iff, Bool.not_eq_false'] at ha
    exact ha.symm.imp_right fun ha =>
      (hi.all.prune hw hc r.overall_in).recent_lt (by simpa [isFull] using ha)

/-- A login is refused only when its address has made `perAddress` wrong logins less than a window old as the check
began, or every address `overall` and its own isn't known. -/
theorem refused_over {s : State K} {log : List (Entry K)} {c : Nat} (hw : 0 < cfg.window) (h : Reach cfg s log c)
    {key : K} {r : Reads} (hb : (isBlocked cfg s key r).2 = true) :
    cfg.perAddress ≤ recent cfg.window r.lo (wrongsOf key log) ∨
      cfg.overall ≤ recent cfg.window r.lo (wrongs log) ∧ knownLate cfg key log r.known = false := by
  have hi := reach_inv hw h
  simp only [isBlocked, hi.known key] at hb
  split at hb
  · rename_i hf
    exact .inl (Nat.le_trans (by simpa [isFull] using hf) ((hi.address key).recent_ge hw r.address_in))
  · simp only [Bool.and_eq_true, Bool.not_eq_true'] at hb
    exact .inr ⟨Nat.le_trans (by simpa [isFull] using hb.1) (hi.all.recent_ge hw r.overall_in), hb.2⟩

/-- An address that logged in rightly of late, short of its own limit, is let in, whatever the others have done. -/
theorem known_let_in {s : State K} {log : List (Entry K)} {c : Nat} (hw : 0 < cfg.window) (h : Reach cfg s log c)
    {key : K} {r : Reads} (hk : knownLate cfg key log r.known = true)
    (hu : recent cfg.window r.lo (wrongsOf key log) < cfg.perAddress) : (isBlocked cfg s key r).2 = false := by
  refine Bool.eq_false_iff.mpr fun hb => ?_
  rcases refused_over hw h hb with h | ⟨-, h⟩
  · omega
  · rw [hk] at h; cases h

/-! ## Logins one at a time -/

theorem Logins.reach {s : State K} {log : List (Entry K)} {c : Nat} (h : Logins cfg s log c) : Reach cfg s log c := by
  induction h with
  | init => exact .init
  | refused key r _ hc _ ih => exact .check key r ih hc
  | wrong key r r' _ hc _ hr ih => exact .wrong key r' _ (.check key r ih hc) hr
  | right key r now _ hc _ hr ih => exact .right key now (.check key r ih hc) hr
  | dropMarks key _ ih => exact .dropMarks key ih
  | dropKnown key _ ih => exact .dropKnown key ih

/-- Marks in a span that a time still in it, or before it, is no earlier than are all less than a window old then. -/
theorem inSpan_le_recent {window t now : Nat} (marks : List Nat) (hn : now < t + window) :
    inSpan window t marks ≤ recent window now marks := by
  refine List.countP_mono_left fun m _ hm => ?_
  simp only [decide_eq_true_eq] at hm ⊢
  omega

/-- One more mark leaves a span's count within a limit that the marks a window old before it are under. -/
theorem inSpan_snoc {window t now mark limit : Nat} {marks : List Nat} (hs : inSpan window t marks ≤ limit)
    (hr : recent window now marks < limit) (hn : now ≤ mark) : inSpan window t (marks ++ [mark]) ≤ limit := by
  have := inSpan_le_recent (window := window) (t := t) (now := now) marks
  simp only [inSpan, List.countP_append, List.countP_singleton] at *
  split
  · rename_i h; simp only [decide_eq_true_eq] at h; omega
  · omega

omit [DecidableEq K] in
theorem unspared_le (p : Nat → Bool) (log : List (Entry K)) : (unspared log).countP p ≤ (wrongs log).countP p := by
  induction log with
  | nil => simp [unspared, wrongs]
  | cons e es ih =>
    simp only [unspared, wrongs] at ih ⊢
    rcases e with ⟨k, m, _ | _⟩ | _ | _ | _ <;> simp [List.countP_cons] <;> omega

/-- At most `overall` wrong logins are let through in any span of one window, `[t, t + window)`, but for those of
addresses that had logged in rightly within `knownFor`. -/
theorem span_overall {s : State K} {log : List (Entry K)} {c : Nat} (hw : 0 < cfg.window) (h : Logins cfg s log c)
    (t : Nat) : inSpan cfg.window t (unspared log) ≤ cfg.overall := by
  induction h with
  | init => simp [unspared, inSpan]
  | refused _ _ _ _ _ ih => exact ih
  | @wrong s log c key r r' hl hc ha hr ih =>
    cases hk : knownLate cfg key log r.known with
    | true => simpa [unspared] using ih
    | false =>
      have hu := (allowed_under hw hl.reach hc ha).2.resolve_left (by simp [hk])
      have hu := Nat.lt_of_le_of_lt (unspared_le (fun m => decide (r.hi < m + cfg.window)) log) hu
      simpa [unspared] using inSpan_snoc ih hu hr
  | right _ _ _ _ _ _ _ ih | dropMarks _ _ ih | dropKnown _ _ ih => simpa [unspared] using ih

/-- At most `perAddress` wrong logins of one address are let through in any span of one window, since its entry was last
dropped. -/
theorem span_address {s : State K} {log : List (Entry K)} {c : Nat} (hw : 0 < cfg.window) (h : Logins cfg s log c)
    (key : K) (t : Nat) : inSpan cfg.window t (wrongsOf key log) ≤ cfg.perAddress := by
  induction h with
  | init => simp [wrongsOf, inSpan]
  | refused _ _ _ _ _ ih => exact ih
  | @wrong s log c k r r' hl hc ha hr ih =>
    by_cases hk : key = k
    · subst hk
      simpa [wrongsOf] using inSpan_snoc ih (allowed_under hw hl.reach hc ha).1 hr
    · simpa [wrongsOf, hk] using ih
  | right _ _ _ _ _ _ _ ih | dropKnown _ _ ih => simpa [wrongsOf] using ih
  | dropMarks k _ ih =>
    by_cases hk : key = k
    · simp [wrongsOf, hk, inSpan]
    · simpa [wrongsOf, hk] using ih

end LoginLimiter

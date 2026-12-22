import MetricFilter.Spec

/-!
# The metric filter's proofs

`value` is what a pass gives once it has read the lines left: what it has kept, the lines it holds if their family is
kept, and the lines left that `verdicts` keeps. Each line leaves it as it is (`value_line`), so what the filter gives at
the end is its value at the start, the rules' own answer (`filterText_spec`).
-/

namespace MetricFilter

/-! ## Lines -/

theorem linesOf_ne_nil (s : Text) : linesOf s ≠ [] := by
  cases s with
  | nil => simp [linesOf]
  | cons c cs => rw [linesOf]; split <;> (try split) <;> simp

/-- A text's lines, joined, are the text. -/
theorem linesOf_flatten (s : Text) : (linesOf s).flatten = s := by
  induction s with
  | nil => simp [linesOf]
  | cons c cs ih =>
    rw [linesOf]
    split
    · simp [ih]
    · split
      · next h => exact absurd h (linesOf_ne_nil cs)
      · next h => rw [h] at ih; simpa using ih

theorem linesOf_none {s : Text} (h : s.findIdx? (· == '\n') = none) : linesOf s = [s] := by
  induction s with
  | nil => rfl
  | cons c cs ih =>
    rw [List.findIdx?_cons] at h
    split at h
    · cases h
    · next hc =>
      have hc' : c ≠ '\n' := by simpa using hc
      rw [linesOf, ite_eq_right hc', ih (by simpa using h)]

theorem linesOf_some {s : Text} {i : Nat} (h : s.findIdx? (· == '\n') = some i) :
    linesOf s = s.take (i + 1) :: linesOf (s.drop (i + 1)) := by
  induction s generalizing i with
  | nil => simp at h
  | cons c cs ih =>
    rw [List.findIdx?_cons] at h
    split at h
    · next hc =>
      have hc' : c = '\n' := by simpa using hc
      cases h
      simp [linesOf, hc']
    · next hc =>
      have hc' : c ≠ '\n' := by simpa using hc
      obtain ⟨j, hj, rfl⟩ := Option.map_eq_some_iff.mp h
      rw [linesOf, ite_eq_right hc', ih hj]
      simp

/-! ## Slices -/

theorem slice_append {text : Text} {a b c : Nat} (hab : a ≤ b) (hbc : b ≤ c) :
    slice text a b ++ slice text b c = slice text a c := by
  unfold slice
  have h1 : c - a = (b - a) + (c - b) := by omega
  have h2 : b = a + (b - a) := by omega
  rw [h1, List.take_add, List.drop_drop, ← h2]

/-! ## One line -/

/-- `line`, once its kind is known -/
def Pass.lineOf (cfg : Config) (text : Text) (s : Pass) (start next : Nat) : Kind → Pass
  | .other => (s.settle cfg text).take text start next true
  | .sample name =>
    let r := (s.settle cfg text).keepSample cfg name
    r.1.take text start next r.2
  | .comment family type =>
    let s :=
      if some family ≠ s.family then
        { s.settle cfg text with family := some family, decided := false }
      else s
    if s.decided then s.take text start next s.verdict
    else
      match type with
      | none => s.hold start next
      | some type =>
        let s := s.decide text (keepFamily cfg family (some type))
        s.take text start next s.verdict

/-- The range `line` inspects is the line's `content`. -/
theorem inspect_eq {text line : Text} {start stop : Nat} (hstop : start ≤ stop) (hlen : stop ≤ text.length)
    (hbody : slice text start stop = if line.getLast? = some '\n' then line.dropLast else line) :
    slice text start (if stop > start ∧ text[stop - 1]? = some '\r' then stop - 1 else stop) = content line := by
  unfold content
  simp only [← hbody]
  have hl : (slice text start stop).length = stop - start := by simp [slice]; omega
  have hlast : (slice text start stop).getLast? = if stop > start then text[stop - 1]? else none := by
    rw [List.getLast?_eq_getElem?, hl]
    split
    · next h =>
      simp only [slice]
      rw [List.getElem?_take_of_lt (by omega), List.getElem?_drop]
      congr 1; omega
    · next h =>
      rw [List.getElem?_eq_none (by omega)]
  rw [hlast]
  by_cases h : stop > start
  · by_cases hr : text[stop - 1]? = some '\r'
    · rw [ite_eq_left ⟨h, hr⟩, ite_eq_left h, ite_eq_left hr, List.dropLast_eq_take, hl]
      simp only [slice, List.take_take]
      congr 1; omega
    · rw [ite_eq_right (by simp [hr]), ite_eq_left h, ite_eq_right hr]
  · rw [ite_eq_right (by simp [h]), ite_eq_right h, ite_eq_right (by simp)]

theorem line_eq (cfg : Config) (s : Pass) {text line : Text} {start stop next : Nat} (hstop : start ≤ stop)
    (hlen : stop ≤ text.length)
    (hbody : slice text start stop = if line.getLast? = some '\n' then line.dropLast else line) :
    s.line cfg text start stop next = s.lineOf cfg text start next (kindOf cfg line) := by
  unfold Pass.line kindOf
  simp only [inspect_eq hstop hlen hbody]
  generalize (content line).dropWhile cfg.isSpace = l
  by_cases hnil : l = []
  · subst hnil; simp [isComment, Pass.keepsLine, Pass.lineOf]
  · by_cases hc : isComment l
    · cases hf : cfg.familyComment l with
      | none => simp [hnil, hc, Pass.keepsLine, Pass.lineOf]
      | some comment => obtain ⟨f, _ | t⟩ := comment <;> simp [hnil, hc, Pass.lineOf]
    · simp [hnil, hc, Pass.keepsLine, Pass.lineOf]

/-! ## A pass's value -/

/-- The lines held, as the text holds them -/
def Pass.held (text : Text) (s : Pass) : Text := if s.heldLines = 0 then [] else slice text s.heldStart s.heldEnd

/-- The open family, with the verdict it has or will have once the lines `rest` come -/
def Pass.opened (cfg : Config) (s : Pass) (rest : List Kind) : Option (Text × Bool) :=
  s.family.map fun f => (f, if s.decided then s.verdict else keepFamily cfg f (typeAhead f rest))

/-- What the pass gives once it has read `lines` -/
def Pass.value (cfg : Config) (text : Text) (s : Pass) (lines : List Text) : Text × Nat :=
  let kinds := lines.map (kindOf cfg)
  let family := s.opened cfg kinds
  let keeps := verdicts cfg family kinds
  let keepHeld := (family.map (·.2)).getD true
  (s.kept ++ (if keepHeld then s.held text else []) ++ keptText lines keeps,
    s.linesDropped + (if keepHeld then 0 else s.heldLines) + keeps.count false)

/-- The lines held end where the next begins, and are a family's whose verdict isn't decided. -/
structure Pass.Inv (s : Pass) (start : Nat) : Prop where
  decided : s.decided = true → s.heldLines = 0
  closed : s.family = none → s.decided = true
  range : 0 < s.heldLines → s.heldStart ≤ s.heldEnd ∧ s.heldEnd = start

theorem keptText_cons (line : Text) (lines : List Text) (keep : Bool) (keeps : List Bool) :
    keptText (line :: lines) (keep :: keeps) = (if keep then line else []) ++ keptText lines keeps := by
  cases keep <;> simp [keptText]

theorem settle_inv {cfg : Config} {text : Text} {s : Pass} {start : Nat} (h : s.Inv start) :
    (s.settle cfg text).decided = true ∧ (s.settle cfg text).heldLines = 0 ∧
      (s.settle cfg text).family = s.family := by
  unfold Pass.settle
  cases hd : s.decided with
  | true => simp [hd, h.decided hd]
  | false =>
    cases hf : s.family with
    | none => simp [h.closed hf] at hd
    | some f =>
      simp only [Pass.decide]
      split
      · split <;> simp [hf]
      · simp [hf]; omega

/-- Settling changes nothing when no `TYPE` line of the open family is still to come. -/
theorem settle_value {cfg : Config} {text : Text} {s : Pass} {lines : List Text}
    (h : ∀ f, s.family = some f → typeAhead f (lines.map (kindOf cfg)) = none) :
    (s.settle cfg text).value cfg text lines = s.value cfg text lines := by
  unfold Pass.settle
  cases hd : s.decided with
  | true => rfl
  | false =>
    cases hf : s.family with
    | none => rfl
    | some f =>
      simp only [Pass.decide]
      cases hk : keepFamily cfg f none <;> by_cases h0 : 0 < s.heldLines <;>
        simp_all [Pass.value, Pass.opened, Pass.held, Nat.pos_iff_ne_zero]

theorem value_settled {cfg : Config} {text : Text} {s : Pass} {lines : List Text}
    (hd : s.decided = true) (h0 : s.heldLines = 0) :
    s.value cfg text lines =
      (s.kept ++ keptText lines (verdicts cfg (s.family.map (·, s.verdict)) (lines.map (kindOf cfg))),
        s.linesDropped +
          (verdicts cfg (s.family.map (·, s.verdict)) (lines.map (kindOf cfg))).count false) := by
  simp [Pass.value, Pass.opened, Pass.held, hd, h0]

/-- A comment of a family that isn't open opens it, with the verdict its `TYPE` line will give it. -/
theorem open_value {cfg : Config} {text line : Text} {s : Pass} {lines : List Text} {f : Text} {type : Option String}
    (hk : kindOf cfg line = .comment f type) (hd : s.decided = true) (h0 : s.heldLines = 0) (hf : some f ≠ s.family) :
    Pass.value cfg text { s with family := some f, decided := false } (line :: lines) =
      s.value cfg text (line :: lines) := by
  rw [value_settled hd h0]
  cases hg : s.family with
  | none => simp [Pass.value, Pass.opened, Pass.held, h0, hk, verdicts]
  | some g =>
    have : g ≠ f := fun h => hf (by rw [hg, h])
    simp [Pass.value, Pass.opened, Pass.held, h0, hk, verdicts, this]

theorem take_value {cfg : Config} {text line : Text} {s : Pass} {lines : List Text} {start next : Nat} {keep : Bool}
    (hline : slice text start next = line) (hd : s.decided = true) (h0 : s.heldLines = 0)
    {family : Option (Text × Bool)}
    (hv : verdicts cfg family ((line :: lines).map (kindOf cfg)) =
      keep :: verdicts cfg (s.family.map (·, s.verdict)) (lines.map (kindOf cfg))) :
    (s.take text start next keep).value cfg text lines =
      (s.kept ++ keptText (line :: lines) (verdicts cfg family ((line :: lines).map (kindOf cfg))),
        s.linesDropped + (verdicts cfg family ((line :: lines).map (kindOf cfg))).count false) := by
  rw [hv, keptText_cons]
  cases keep
  · rw [value_settled (by simpa [Pass.take] using hd) (by simpa [Pass.take] using h0)]
    simp [Pass.take]; omega
  · rw [value_settled (by simpa [Pass.take] using hd) (by simpa [Pass.take] using h0)]
    simp [Pass.take, hline]

theorem take_inv {text : Text} {s : Pass} {start next : Nat} {keep : Bool}
    (hd : s.decided = true) (h0 : s.heldLines = 0) : (s.take text start next keep).Inv next := by
  cases keep <;> exact ⟨fun _ => h0, fun _ => hd, fun h => absurd h (by simp [Pass.take, h0])⟩

theorem decide_settled {text : Text} {s : Pass} {keep : Bool} :
    (s.decide text keep).decided = true ∧ (s.decide text keep).heldLines = 0 ∧
      (s.decide text keep).family = s.family ∧ (s.decide text keep).verdict = keep := by
  unfold Pass.decide
  by_cases h : 0 < s.heldLines <;> cases keep <;> simp [h] <;> omega

/-- A comment of the family open, whether its verdict is decided, holds the comment, or decides it. -/
theorem comment_value {cfg : Config} {text line : Text} {s : Pass} {lines : List Text} {start next : Nat} {f : Text}
    {type : Option String} (hk : kindOf cfg line = .comment f type) (hs : s.Inv start) (hnext : start ≤ next)
    (hline : slice text start next = line) (hf : s.family = some f) :
    (s.lineOf cfg text start next (kindOf cfg line)).Inv next ∧
      (s.lineOf cfg text start next (kindOf cfg line)).value cfg text lines = s.value cfg text (line :: lines) := by
  rw [hk]
  unfold Pass.lineOf
  simp only [hf, ne_eq, not_true_eq_false, ite_false]
  cases hd : s.decided with
  | true =>
    simp only [ite_true]
    refine ⟨take_inv hd (hs.decided hd), ?_⟩
    rw [value_settled hd (hs.decided hd)]
    refine take_value hline hd (hs.decided hd) ?_
    simp [hk, hf, verdicts]
  | false =>
    simp only [Bool.false_eq_true, ite_false]
    cases type with
    | none =>
      have hrange : (s.hold start next).heldStart ≤ start := by
        simp only [Pass.hold]; split
        · exact Nat.le_refl _
        · have := hs.range (by omega); omega
      have hheld : (s.hold start next).held text = s.held text ++ line := by
        simp only [Pass.held, Pass.hold, Nat.add_one_ne_zero, ite_false]
        by_cases h0 : s.heldLines = 0
        · simp [h0, hline]
        · have := hs.range (by omega)
          simp only [h0, ite_false]
          rw [this.2, ← hline, slice_append (by omega) hnext]
      refine ⟨⟨by simp [Pass.hold, hd], by simp [Pass.hold, hf], fun _ => ⟨Nat.le_trans hrange hnext, rfl⟩⟩, ?_⟩
      have ho : (s.hold start next).opened cfg (lines.map (kindOf cfg)) =
          s.opened cfg ((line :: lines).map (kindOf cfg)) := by
        simp [Pass.opened, Pass.hold, hf, hd, hk, typeAhead]
      unfold Pass.value
      simp only [ho, hheld]
      simp only [Pass.opened, hf, hd, hk, List.map_cons, verdicts, Option.map_some, Option.getD_some, ite_true,
        Bool.false_eq_true, ite_false, keptText_cons]
      generalize keepFamily cfg f _ = v
      cases v <;> simp [Pass.hold] <;> omega
    | some t =>
      obtain ⟨h1, h2, h3, h4⟩ := decide_settled (text := text) (s := s) (keep := keepFamily cfg f (some t))
      refine ⟨take_inv h1 h2, ?_⟩
      rw [take_value (family := some (f, keepFamily cfg f (some t))) hline h1 h2 (by simp [hk, h3, h4, hf, verdicts])]
      unfold Pass.value
      simp only [Pass.opened, hf, hd, hk, List.map_cons, Option.map_some, Option.getD_some, typeAhead, ite_true,
        Bool.false_eq_true, ite_false]
      unfold Pass.decide Pass.held
      rcases Nat.eq_zero_or_pos s.heldLines with h0 | h0
      · cases keepFamily cfg f (some t) <;> simp [h0]
      · cases keepFamily cfg f (some t) <;> simp [h0, Nat.ne_of_gt h0]

/-- A line leaves the pass's value as it is. -/
theorem value_line {cfg : Config} {text line : Text} {s : Pass} {lines : List Text} {start next : Nat}
    (hs : s.Inv start) (hnext : start ≤ next) (hline : slice text start next = line) :
    (s.lineOf cfg text start next (kindOf cfg line)).Inv next ∧
      (s.lineOf cfg text start next (kindOf cfg line)).value cfg text lines = s.value cfg text (line :: lines) := by
  obtain ⟨hd, h0, hf⟩ := settle_inv (cfg := cfg) (text := text) hs
  cases hk : kindOf cfg line with
  | other =>
    refine ⟨take_inv hd h0, ?_⟩
    rw [← settle_value (lines := line :: lines) (by simp [hk, typeAhead]), value_settled hd h0]
    exact take_value hline hd h0 (by simp [hk, verdicts])
  | sample name =>
    rw [← settle_value (lines := line :: lines) (by simp [hk, typeAhead]), value_settled hd h0]
    simp only [Pass.lineOf, Pass.keepSample]
    cases hg : (s.settle cfg text).family with
    | none =>
      refine ⟨take_inv hd h0, ?_⟩
      exact take_value (family := none) (s := { s.settle cfg text with family := none }) hline hd h0
        (by simp [hk, verdicts])
    | some g =>
      by_cases hb : belongsToFamily cfg name g
      · simp only [hb, ite_true]
        exact ⟨take_inv hd h0, take_value hline hd h0 (by simp [hk, verdicts, hb, hg])⟩
      · simp only [hb, Bool.false_eq_true, ite_false]
        exact ⟨take_inv hd h0, take_value (s := { s.settle cfg text with family := none }) hline hd h0
          (by simp [hk, verdicts, hb])⟩
  | comment f type =>
    by_cases h : s.family = some f
    · rw [← hk]; exact comment_value hk hs hnext hline h
    · have h' : some f ≠ s.family := fun e => h e.symm
      have hopen := open_value (lines := lines) (text := text) hk hd h0 (by rw [hf]; exact h')
      rw [settle_value (by
        intro g hg
        have : f ≠ g := fun e => h (by rw [hg, e])
        simp [hk, typeAhead, this])] at hopen
      have := comment_value (s := { s.settle cfg text with family := some f, decided := false }) (lines := lines) hk
        ⟨by simp, by simp, by simp [h0]⟩ hnext hline rfl
      rw [hopen, hk] at this
      simpa [Pass.lineOf, h'] using this

/-! ## The loop -/

theorem loop_value {cfg : Config} {text : Text} (start : Nat) (s : Pass) (hs : s.Inv start)
    (hstart : start ≤ text.length) :
    (loop cfg text start s).Inv text.length ∧
      (loop cfg text start s).value cfg text [] = s.value cfg text (linesOf (text.drop start)) := by
  fun_induction loop cfg text start s with
  | case1 start s h =>
    have hslice : slice text start text.length = text.drop start := by simp [slice, List.take_of_length_le]
    have hlast : (text.drop start).getLast? ≠ some '\n' := fun e =>
      (by simpa using h : ∀ c ∈ text.drop start, ¬ c = '\n') _ (List.mem_of_getLast? e) rfl
    rw [line_eq cfg s hstart (Nat.le_refl _) (by rw [hslice, ite_eq_right hlast]), linesOf_none h]
    exact value_line hs hstart hslice
  | case2 start s i h ih =>
    obtain ⟨hi, hc, hb⟩ := List.findIdx?_eq_some_iff_getElem.mp h
    have hlen : start + i < text.length := by simp at hi; omega
    have hline : slice text start (start + i + 1) = (text.drop start).take (i + 1) := by
      simp only [slice]; congr 1; omega
    have hlast : ((text.drop start).take (i + 1)).getLast? = some '\n' := by
      rw [List.take_succ_eq_append_getElem hi, List.getLast?_concat]; simpa using hc
    have hbody : slice text start (start + i) = ((text.drop start).take (i + 1)).dropLast := by
      rw [List.take_succ_eq_append_getElem hi, List.dropLast_concat]; simp only [slice]; congr 1; omega
    rw [line_eq cfg s (by omega) (by omega) (by rw [ite_eq_left hlast, hbody])] at ih ⊢
    obtain ⟨hv, he⟩ := value_line (cfg := cfg) (lines := linesOf ((text.drop start).drop (i + 1))) hs (by omega) hline
    obtain ⟨h1, h2⟩ := ih hv (by omega)
    refine ⟨h1, ?_⟩
    rw [h2, linesOf_some h, ← he, List.drop_drop]
    rfl

/-! ## The theorems -/

/-- The verdict of each line of a text -/
def keeps (cfg : Config) (text : Text) : List Bool := verdicts cfg none ((linesOf text).map (kindOf cfg))

/-- The filter gives the lines the rules keep, whole and in order, and counts those they drop. -/
theorem filterText_spec (cfg : Config) (text : Text) :
    filterText cfg text = (keptText (linesOf text) (keeps cfg text), (keeps cfg text).count false) := by
  unfold filterText
  split
  · next h => subst h; simp [linesOf, keeps, kindOf, content, verdicts, keptText]
  · obtain ⟨hi, hv⟩ := loop_value (cfg := cfg) (text := text) 0 {} ⟨fun _ => rfl, fun _ => rfl, by simp⟩
      (Nat.zero_le _)
    obtain ⟨hd, h0, -⟩ := settle_inv (cfg := cfg) (text := text) hi
    rw [← settle_value (by simp [typeAhead]), value_settled hd h0, value_settled rfl rfl] at hv
    simpa [verdicts, keptText, keeps] using hv

theorem verdicts_length (cfg : Config) (family : Option (Text × Bool)) (kinds : List Kind) :
    (verdicts cfg family kinds).length = kinds.length := by
  induction kinds generalizing family with
  | nil => rfl
  | cons k ks ih =>
    cases k <;> cases family <;> simp only [verdicts] <;> (try split) <;> simp [ih]

/-- Every line has one verdict. -/
theorem keeps_length (cfg : Config) (text : Text) : (keeps cfg text).length = (linesOf text).length := by
  simp [keeps, verdicts_length]

theorem keptText_length : ∀ (lines : List Text) (keeps : List Bool) (size : Text → Nat),
    (∀ a b, size (a ++ b) = size a + size b) → size (keptText lines keeps) ≤ size lines.flatten := by
  intro lines keeps size h
  have h0 : size [] = 0 := by have := h [] []; simp at this; omega
  induction lines generalizing keeps with
  | nil => simp [keptText]
  | cons l ls ih =>
    cases keeps with
    | nil => simp [keptText, h0]
    | cons k ks =>
      have := ih ks
      rw [keptText_cons, h, List.flatten_cons, h]
      cases k <;> simp [h0] <;> omega

/-- The text it keeps encodes to no more bytes than the text did, so `bytesSaved` is never negative: `size` is the
bytes a text encodes to, the sum of what its parts do. -/
theorem filterText_size (cfg : Config) (text : Text) (size : Text → Nat)
    (h : ∀ a b, size (a ++ b) = size a + size b) : size (filterText cfg text).1 ≤ size text := by
  rw [filterText_spec]
  have := keptText_length (linesOf text) (keeps cfg text) size h
  rwa [linesOf_flatten] at this

/-- Whether a line leaves `family` open -/
def staysIn (cfg : Config) (family : Text) : Kind → Bool
  | .comment f _ => f = family
  | .sample name => belongsToFamily cfg name family
  | .other => true

/-- A line's verdict in an open family whose verdict is `v` -/
def verdictIn (v : Bool) : Kind → Bool
  | .other => true
  | _ => v

theorem verdicts_block (cfg : Config) (family : Text) (v : Bool) (block rest : List Kind)
    (h : ∀ k ∈ block, staysIn cfg family k = true) :
    verdicts cfg (some (family, v)) (block ++ rest) =
      block.map (verdictIn v) ++ verdicts cfg (some (family, v)) rest := by
  induction block with
  | nil => rfl
  | cons k ks ih =>
    have hk := h k (by simp)
    have := ih fun k hk => h k (by simp [hk])
    cases k <;> simp_all [verdicts, verdictIn, staysIn]

/-- A family goes whole. When a comment opens `family`, it and every line after it that leaves the family open, the
comments of it and the samples that belong to it, share one verdict: that of the family's name and of the type on the
first `TYPE` line among the comments that open it. Blank lines and other comments among them are kept. -/
theorem family_together (cfg : Config) (family : Text) (type : Option String) (before : Option (Text × Bool))
    (hopens : before.map (·.1) ≠ some family) (block rest : List Kind)
    (h : ∀ k ∈ block, staysIn cfg family k = true) :
    let v := keepFamily cfg family (typeAhead family (.comment family type :: (block ++ rest)))
    verdicts cfg before (.comment family type :: (block ++ rest)) =
      v :: block.map (verdictIn v) ++ verdicts cfg (some (family, v)) rest := by
  have hv : verdicts cfg before (.comment family type :: (block ++ rest)) =
      keepFamily cfg family (typeAhead family (.comment family type :: (block ++ rest))) ::
        verdicts cfg (some (family, keepFamily cfg family
          (typeAhead family (.comment family type :: (block ++ rest))))) (block ++ rest) := by
    cases before with
    | none => simp [verdicts]
    | some b =>
      have : b.1 ≠ family := by simpa using hopens
      simp [verdicts, this]
  simp only [hv, verdicts_block cfg family _ block rest h, List.cons_append]

/-- A sample belongs to a family when its name is the family's, or the family's and one of the suffixes. -/
theorem belongsToFamily_iff (cfg : Config) (name family : Text) :
    belongsToFamily cfg name family = true ↔
      name = family ∨ ∃ suffix ∈ cfg.suffixes, name = family ++ suffix := by
  unfold belongsToFamily
  constructor
  · intro h
    split at h
    · cases h
    · next hp =>
      obtain ⟨t, rfl⟩ : family <+: name := by
        simp only [Bool.or_eq_true, not_or, Bool.not_eq_true', Bool.not_eq_false] at hp
        exact List.isPrefixOf_iff_prefix.mp hp.2
      split at h
      · next hl => left; simp at hl; simp [hl]
      · right
        obtain ⟨s, hs, hl⟩ := List.any_eq_true.mp h
        simp only [List.drop_left, Bool.and_eq_true, decide_eq_true_eq, List.isPrefixOf_iff_prefix] at hl
        exact ⟨s, hs, by rw [hl.2.eq_of_length hl.1]⟩
  · rintro (rfl | ⟨s, hs, rfl⟩)
    · simp
    · by_cases h0 : s = []
      · simp [h0]
      · simp [h0]; exact ⟨s, hs, by simp⟩

theorem matchesEither_comm (patterns : List (Text → Bool)) (a b : Text) :
    matchesEither patterns a (some b) = matchesEither patterns b (some a) := by
  simp [matchesEither, Bool.or_comm]

/-- A counter, or an info family, is judged alike by either of its names, the one the Prometheus text format writes and
the one OpenMetrics does, whose lengths the limit takes. -/
theorem keepFamily_eitherName (cfg : Config) (family suffix : Text) (type : String)
    (htype : suffixOf (some type) = some suffix) (hne : family ≠ []) (hbare : ¬ suffix <:+ family)
    (hlen : (family ++ suffix).length ≤ cfg.maxName) :
    keepFamily cfg (family ++ suffix) (some type) = keepFamily cfg family (some type) := by
  have h1 : otherNameOf (family ++ suffix) (some type) = some family := by
    have := List.length_pos_iff.mpr hne
    simp [otherNameOf, htype, this]
  have h2 : otherNameOf family (some type) = some (family ++ suffix) := by
    simp [otherNameOf, htype, hbare]
  have h3 : family.length ≤ cfg.maxName := by simp at hlen; omega
  unfold keepFamily
  rw [h1, h2]
  simp only [Option.filter_some, h3, hlen, decide_true, ite_true, Nat.not_lt.mpr, ite_false,
    matchesEither_comm _ (family ++ suffix) family]

end MetricFilter

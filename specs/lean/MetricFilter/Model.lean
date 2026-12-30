/-!
# The metric filter

`MetricFilter.filterText` drops metric families from a scrape's text by name, a line at a time. A `# HELP`, `# TYPE`,
or `# UNIT` line opens a family, whose verdict, keep or drop, every line of the family takes. The verdict turns on the
family's type, which only its `TYPE` line gives and which may come after its `HELP` line, so the comment lines before it
are held, as one range of the text, until the verdict is decided (December 16 review, #25).

The model follows `FilterPass` step for step, over a text indexed as the Kotlin indexes it, the held lines a range of
it. It takes as any functions what reads a line and what the settings give (`Config`): the whitespace, the family and
type a comment gives (`Exposition.familyComment`), a sample's name (`quotedSampleName` and `sampleNameEnd`), the
patterns, the length limit, and the family suffixes. `ensureActive`, which only ends the filter by throwing, is left
out.

Text is a `List Char`. The filter looks for `\n`, `\r`, and `#`, one UTF-16 code unit each, and cuts the text only just
after a `\n`, so never inside a surrogate pair. A name's length against the limit is counted in code units (`units`), as
Kotlin counts it.
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/filter/MetricFilter.kt filterText
fun filterText(
  text: String,
  ensureActive: () -> Unit = {},
): FilterResult {
  if (text.isEmpty())
    return FilterResult(text, 0)

  // Scanned by index rather than text.split('\n'): a multi-megabyte payload would otherwise
  // materialize one String per line plus the backing List before a single line is judged.
  val pass = FilterPass(text)
  var start = 0
  while (start <= text.length) {
    ensureActive()
    val newline = text.indexOf('\n', start)
    if (newline < 0) {
      pass.line(start, text.length, text.length)
      break
    }
    pass.line(start, newline, newline + 1)
    start = newline + 1
  }
  return pass.result()
}
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/filter/MetricFilter.kt line
fun line(
  start: Int,
  end: Int,
  next: Int,
) {
  // Inspected without a trailing \r, but kept verbatim, so CRLF survives.
  val inspectEnd = if (end > start && text[end - 1] == '\r') end - 1 else end
  // The text format allows blanks before a line's first token.
  val first = Exposition.firstNonBlank(text, start, inspectEnd)
  val comment =
    if (isComment(first, inspectEnd))
      Exposition.familyComment(text.substring(first, inspectEnd))
    else
      null
  if (comment == null) {
    settle()
    take(start, next, keepsLine(first, inspectEnd))
    return
  }
  // A comment of another family opens it, its verdict left to its TYPE line or another line (see settle), so a
  // family's regexes are matched once, at the line that decides it, not at each of its HELP, TYPE, and UNIT lines.
  if (comment.family != family) {
    settle()
    family = comment.family
    decided = false
  }
  when {
    decided -> {
      take(start, next, verdict)
    }

    comment.type == null -> {
      hold(start, next)
    }

    // The open family's TYPE line: it decides the verdict, that of the HELP or UNIT lines held before it too.
    else -> {
      decide(keepFamily(comment.family, comment.type))
      take(start, next, verdict)
    }
  }
}
-/

/- kotlin: src/main/kotlin/io/prometheus/common/Exposition.kt firstNonBlank
fun firstNonBlank(
  text: String,
  start: Int,
  end: Int,
): Int {
  for (i in start until end) {
    if (!text[i].isWhitespace()) return i
  }
  return end
}
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/filter/MetricFilter.kt result
fun result(): FilterResult {
  settle()
  return FilterResult(kept.toString(), linesDropped)
}
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/filter/MetricFilter.kt take
private fun take(
  start: Int,
  next: Int,
  keep: Boolean,
) {
  if (keep)
    kept.append(text, start, next)
  else
    linesDropped++
}
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/filter/MetricFilter.kt hold
private fun hold(
  start: Int,
  next: Int,
) {
  if (heldLines == 0)
    heldStart = start
  heldEnd = next
  heldLines++
}
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/filter/MetricFilter.kt settle
private fun settle() {
  val open = family
  if (!decided && open != null)
    decide(keepFamily(open))
}
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/filter/MetricFilter.kt decide
private fun decide(keep: Boolean) {
  verdict = keep
  decided = true
  if (heldLines > 0) {
    if (verdict)
      kept.append(text, heldStart, heldEnd)
    else
      linesDropped += heldLines
    heldLines = 0
  }
}
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/filter/MetricFilter.kt isComment
private fun isComment(
  first: Int,
  inspectEnd: Int,
) = first < inspectEnd && text[first] == '#'
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/filter/MetricFilter.kt keepsLine
private fun keepsLine(
  first: Int,
  inspectEnd: Int,
): Boolean {
  if (first == inspectEnd || isComment(first, inspectEnd))
    return true
  // A quoted name, written as the first thing in the braces ({"a.b",...}), is unescaped first; a plain one is
  // compared in place.
  val quoted = quotedSampleName(text, first, inspectEnd)
  return if (quoted != null)
    keepSample(quoted, 0, quoted.length)
  else
    keepSample(text, first, sampleNameEnd(text, first, inspectEnd))
}
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/filter/MetricFilter.kt keepSample
private fun keepSample(
  name: String,
  nameStart: Int,
  nameEnd: Int,
): Boolean {
  val open = family
  if (open != null && belongsToFamily(name, nameStart, nameEnd, open))
    return verdict
  // Not part of the open family. This is the only branch that has to materialize the name, since keepFamily
  // matches regexes.
  family = null
  return keepFamily(name.substring(nameStart, nameEnd))
}
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/filter/MetricFilter.kt keepFamily
private fun keepFamily(
  family: String,
  type: String? = null,
): Boolean {
  if (family.length > MAX_MATCHED_NAME_LENGTH)
    return false
  val other = otherNameOf(family, type)?.takeIf { it.length <= MAX_MATCHED_NAME_LENGTH }
  return (allow.isEmpty() || allow.matchesEither(family, other)) && !deny.matchesEither(family, other)
}
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/filter/MetricFilter.kt private const val COUNTER_TYPE
private const val COUNTER_TYPE = "counter"
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/filter/MetricFilter.kt private const val INFO_TYPE
private const val INFO_TYPE = "info"
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/filter/MetricFilter.kt suffixOf
private fun suffixOf(type: String?): String? =
  when (type) {
    COUNTER_TYPE -> "_total"
    INFO_TYPE -> "_info"
    else -> null
  }
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/filter/MetricFilter.kt otherNameOf
private fun otherNameOf(
  family: String,
  type: String?,
): String? =
  suffixOf(type)?.let { suffix ->
    if (family.length > suffix.length && family.endsWith(suffix))
      family.dropLast(suffix.length)
    else
      family + suffix
  }
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/filter/MetricFilter.kt belongsToFamily
private fun belongsToFamily(
  text: String,
  start: Int,
  nameEnd: Int,
  family: String,
): Boolean {
  val nameLength = nameEnd - start
  if (nameLength < family.length || !text.regionMatches(start, family, 0, family.length))
    return false
  if (nameLength == family.length)
    return true
  val suffixStart = start + family.length
  val suffixLength = nameEnd - suffixStart
  return FAMILY_SUFFIXES.any { it.length == suffixLength && text.regionMatches(suffixStart, it, 0, it.length) }
}
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/filter/MetricFilter.kt List<Regex>.matchesEither
private fun List<Regex>.matchesEither(
  name: String,
  other: String?,
): Boolean = any { it.matches(name) || (other != null && it.matches(other)) }
-/

namespace MetricFilter

abbrev Text := List Char

/-- What a comment line that opens a family says of it: its name, and its type on a `TYPE` line. -/
structure FamilyComment where
  family : Text
  type : Option String

/-- What reads a line, and the filter's settings. -/
structure Config where
  /-- `Char.isWhitespace` -/
  isSpace : Char → Bool
  /-- `Exposition.familyComment`, of a line from its first non-blank character -/
  familyComment : Text → Option FamilyComment
  /-- The name of a sample line, from its first non-blank character, a quoted one unescaped -/
  sampleName : Text → Text
  /-- Each allow pattern, as whether it matches a name -/
  allow : List (Text → Bool)
  /-- Each deny pattern -/
  deny : List (Text → Bool)
  /-- `MAX_MATCHED_NAME_LENGTH` -/
  maxName : Nat
  /-- `FAMILY_SUFFIXES` -/
  suffixes : List Text

/-- `matchesEither(name, other)` -/
def matchesEither (patterns : List (Text → Bool)) (name : Text) (other : Option Text) : Bool :=
  patterns.any fun p => p name || (match other with | some o => p o | none => false)

/-- `suffixOf(type)` -/
def suffixOf (type : Option String) : Option Text :=
  if type = some "counter" then some "_total".toList
  else if type = some "info" then some "_info".toList
  else none

/-- `otherNameOf(family, type)` -/
def otherNameOf (family : Text) (type : Option String) : Option Text :=
  (suffixOf type).map fun suffix =>
    if family.length > suffix.length ∧ suffix.isSuffixOf family then
      family.take (family.length - suffix.length)
    else
      family ++ suffix

/-- A text's length as Kotlin counts it, in UTF-16 code units -/
def units (text : Text) : Nat := (text.map fun c => if c.toNat < 0x10000 then 1 else 2).sum

#guard units "a𝕏".toList = 3

/-- `keepFamily(family, type)` -/
def keepFamily (cfg : Config) (family : Text) (type : Option String) : Bool :=
  if units family > cfg.maxName then false
  else
    let other := (otherNameOf family type).filter fun o => decide (units o ≤ cfg.maxName)
    (cfg.allow.isEmpty || matchesEither cfg.allow family other) && !matchesEither cfg.deny family other

/-- `belongsToFamily`, of a whole name -/
def belongsToFamily (cfg : Config) (name family : Text) : Bool :=
  if name.length < family.length || !family.isPrefixOf name then false
  else if name.length = family.length then true
  else
    let suffix := name.drop family.length
    cfg.suffixes.any fun s => decide (s.length = suffix.length) && s.isPrefixOf suffix

/-- `text.substring(start, stop)` -/
def slice (text : Text) (start stop : Nat) : Text := (text.drop start).take (stop - start)

/-- `FilterPass`'s variables -/
structure Pass where
  kept : Text := []
  linesDropped : Nat := 0
  family : Option Text := none
  verdict : Bool := true
  decided : Bool := true
  heldStart : Nat := 0
  heldEnd : Nat := 0
  heldLines : Nat := 0

/-- `take(start, next, keep)` -/
def Pass.take (text : Text) (s : Pass) (start next : Nat) (keep : Bool) : Pass :=
  if keep then { s with kept := s.kept ++ slice text start next }
  else { s with linesDropped := s.linesDropped + 1 }

/-- `hold(start, next)` -/
def Pass.hold (s : Pass) (start next : Nat) : Pass :=
  { s with
    heldStart := if s.heldLines = 0 then start else s.heldStart
    heldEnd := next
    heldLines := s.heldLines + 1 }

/-- `decide(keep)` -/
def Pass.decide (text : Text) (s : Pass) (keep : Bool) : Pass :=
  let s := { s with verdict := keep, decided := true }
  if s.heldLines > 0 then
    if s.verdict then { s with kept := s.kept ++ slice text s.heldStart s.heldEnd, heldLines := 0 }
    else { s with linesDropped := s.linesDropped + s.heldLines, heldLines := 0 }
  else s

/-- `settle()` -/
def Pass.settle (cfg : Config) (text : Text) (s : Pass) : Pass :=
  match s.decided, s.family with
  | false, some family => s.decide text (keepFamily cfg family none)
  | _, _ => s

/-- `isComment`, of a line from its first non-blank character -/
def isComment (line : Text) : Bool := line.head? = some '#'

/-- `keepSample`: the verdict, and the pass, whose family a sample of no part of it closes -/
def Pass.keepSample (cfg : Config) (s : Pass) (name : Text) : Pass × Bool :=
  match s.family with
  | some family =>
    if belongsToFamily cfg name family then (s, s.verdict)
    else ({ s with family := none }, keepFamily cfg name none)
  | none => ({ s with family := none }, keepFamily cfg name none)

/-- `keepsLine`, of a line from its first non-blank character -/
def Pass.keepsLine (cfg : Config) (s : Pass) (line : Text) : Pass × Bool :=
  if line = [] ∨ isComment line then (s, true)
  else s.keepSample cfg (cfg.sampleName line)

/-- `line(start, end, next)`, whose `line` is the text from `firstNonBlank(text, start, inspectEnd)` on -/
def Pass.line (cfg : Config) (text : Text) (s : Pass) (start stop next : Nat) : Pass :=
  let inspectEnd := if stop > start ∧ text[stop - 1]? = some '\r' then stop - 1 else stop
  let line := (slice text start inspectEnd).dropWhile cfg.isSpace
  match (if isComment line then cfg.familyComment line else none) with
  | none =>
    let s := s.settle cfg text
    let (s, keep) := s.keepsLine cfg line
    s.take text start next keep
  | some comment =>
    let s :=
      if some comment.family ≠ s.family then
        { s.settle cfg text with family := some comment.family, decided := false }
      else s
    if s.decided then s.take text start next s.verdict
    else
      match comment.type with
      | none => s.hold start next
      | some type =>
        let s := s.decide text (keepFamily cfg comment.family (some type))
        s.take text start next s.verdict

/-- `filterText`'s loop from `start`: `text.indexOf('\n', start)` is `start + i`. -/
def loop (cfg : Config) (text : Text) (start : Nat) (s : Pass) : Pass :=
  match h : (text.drop start).findIdx? (· == '\n') with
  | none => s.line cfg text start text.length text.length
  | some i => loop cfg text (start + i + 1) (s.line cfg text start (start + i) (start + i + 1))
termination_by text.length - start
decreasing_by
  have := (List.findIdx?_eq_some_iff_findIdx_eq.mp h).1
  simp only [List.length_drop] at this
  omega

/-- `filterText(text)`: the text it keeps, and how many lines it drops -/
def filterText (cfg : Config) (text : Text) : Text × Nat :=
  if text = [] then (text, 0)
  else
    let s := (loop cfg text 0 {}).settle cfg text
    (s.kept, s.linesDropped)

/-! Cases from `MetricFilterTest`, with a small reader of comments and names, and exact names for patterns. -/

private def word (t : Text) : Text := t.takeWhile fun c => c ≠ ' ' ∧ c ≠ '{'

private def readComment (line : Text) : Option FamilyComment :=
  let rest := line.drop 7
  if "# HELP ".toList.isPrefixOf line then some ⟨word rest, none⟩
  else if "# TYPE ".toList.isPrefixOf line then
    some ⟨word rest, some (String.ofList (word (rest.drop ((word rest).length + 1))))⟩
  else none

private def cfgOf (allow deny : List String) : Config where
  isSpace c := c = ' ' || c = '\t'
  familyComment := readComment
  sampleName := word
  allow := allow.map fun a t => t = a.toList
  deny := deny.map fun d t => t = d.toList
  maxName := 1024
  suffixes := ["_bucket", "_sum", "_count", "_created", "_total", "_gsum", "_gcount", "_info"].map (·.toList)

private def check (allow deny : List String) (text : String) : String × Nat :=
  let (kept, dropped) := filterText (cfgOf allow deny) text.toList
  (String.ofList kept, dropped)

-- A histogram's lines go together, its HELP line, held until its TYPE line, too.
#guard check [] ["h"] "# HELP h x\n# TYPE h histogram\nh_bucket 1\nh_sum 2\nother 3\n" = ("other 3\n", 4)
-- A counter is judged by both its names, in either format, its HELP line with it.
#guard check [] ["r_total"] "# HELP r x\n# TYPE r counter\nr_total 1\n# EOF" = ("# EOF", 3)
#guard check ["r"] [] "# HELP r_total x\n# TYPE r_total counter\nr_total 1\nz 2" =
  ("# HELP r_total x\n# TYPE r_total counter\nr_total 1\n", 1)
-- A family with no TYPE line is judged by its name alone, and a sample outside the open family by its own.
#guard check [] ["a"] "# HELP a x\na 1\r\n\nab 2\r\n" = ("\nab 2\r\n", 2)
#guard check [] ["a"] "" = ("", 0)

end MetricFilter

/-!
# How the proxy joins a consolidated path's bodies

A consolidated path's scrape asks each of its agents, and `ScrapeDispatch.mergeContentTexts` joins the bodies in the
format it serves into one. An OpenMetrics body ends with a `# EOF` line, which may appear only once, at the end, and
has no empty line, so the merge takes each body's final `# EOF` line off, with the whitespace around it, joins what's
left, and ends the whole with one `# EOF` line when any body ended with one.

It once found a body's end with `endsWith("# EOF")` and took it off with `removeSuffix`, so a body whose last line only
ended in `# EOF`, as a text-format `# HELP` line can, lost that text, and the merge ended a text-format body with
`# EOF`. `endsWithEofLine` and `withoutEofLine` now look at the last line whole.

The model is over lists of characters, where Kotlin's strings are UTF-16: the only characters the code compares are
`\n` and those of `# EOF`, all in the Basic Multilingual Plane, one code unit each, so `dropLast(EOF_MARKER.length)`
drops the same characters here as there. Kotlin's `trimEnd()` drops the characters `Char.isWhitespace` holds of from
the end; `ws` is any test that holds of `\n` and not of `F`, as Kotlin's does.
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ScrapeDispatch.kt mergeContentTexts
internal fun mergeContentTexts(results: List<ScrapeRequestResponse>): String {
  // Filter out results with empty content (e.g., failed agents) to avoid
  // extra newlines in the merged output.
  val nonEmpty = results.filter { it.contentText.isNotEmpty() }
  if (nonEmpty.isEmpty()) return ""
  if (nonEmpty.size == 1) return nonEmpty[0].contentText

  val trimmed = nonEmpty.map { it.contentText.trimEnd() }
  val hasEof = trimmed.any { it.endsWithEofLine() }
  // A body that is "# EOF" alone, from an empty registry or a filter that dropped every family, or whitespace alone,
  // is empty here, and joining it would leave a blank line, which OpenMetrics forbids (November 26 #7).
  val stripped = trimmed.map { it.withoutEofLine().trimEnd() }.filter { it.isNotEmpty() }
  val joined = stripped.joinToString("\n")
  return when {
    !hasEof -> joined
    stripped.isEmpty() -> Exposition.EOF_MARKER
    else -> "$joined\n${Exposition.EOF_MARKER}"
  }
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ScrapeDispatch.kt String.endsWithEofLine
private fun String.endsWithEofLine(): Boolean = this == Exposition.EOF_MARKER || endsWith("\n${Exposition.EOF_MARKER}")
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ScrapeDispatch.kt String.withoutEofLine
private fun String.withoutEofLine(): String = if (endsWithEofLine()) dropLast(Exposition.EOF_MARKER.length) else this
-/

namespace MergeTexts

abbrev Text := List Char

/-! ## The Kotlin -/

/-- `Exposition.EOF_MARKER` -/
def eof : Text := "# EOF".toList

/-- `s.trimEnd()`, `ws` being `Char.isWhitespace` -/
def trimEnd (ws : Char → Bool) (s : Text) : Text := (s.reverse.dropWhile ws).reverse

def endsWithEofLine (s : Text) : Bool := s == eof || ('\n' :: eof).isSuffixOf s

/-- Kotlin's `dropLast(n)` is `take(length - n)`. -/
def withoutEofLine (s : Text) : Text := if endsWithEofLine s then s.take (s.length - eof.length) else s

/-- `nonEmpty[0]` is `headD []`, as `nonEmpty` holds one body there. -/
def mergeContentTexts (ws : Char → Bool) (results : List Text) : Text :=
  let nonEmpty := results.filter (!·.isEmpty)
  if nonEmpty.isEmpty then []
  else if nonEmpty.length == 1 then nonEmpty.headD []
  else
    let trimmed := nonEmpty.map (trimEnd ws)
    let hasEof := trimmed.any endsWithEofLine
    let stripped := (trimmed.map fun t => trimEnd ws (withoutEofLine t)).filter (!·.isEmpty)
    let joined := ['\n'].intercalate stripped
    if !hasEof then joined
    else if stripped.isEmpty then eof
    else joined ++ '\n' :: eof

/-! ## What the theorems say it of -/

/-- A text's lines: what lies between its newlines, `[[]]` for the empty text. -/
def lines (s : Text) : List Text := s.splitOn '\n'

/-- What the merge keeps of a body: the body without its trailing whitespace, and then without its last line, and the
whitespace before it, when that line is `# EOF`. -/
def keep (ws : Char → Bool) (b : Text) : Text := trimEnd ws (withoutEofLine (trimEnd ws b))

/-! Cases from `ScrapeDispatchTest`, over Kotlin's whitespace as far as these reach. -/

def kws (c : Char) : Bool := c == ' ' || c == '\t' || c == '\n' || c == '\r'

def merged (bodies : List String) : String := String.ofList (mergeContentTexts kws (bodies.map String.toList))

#guard merged ["metric_a 1.0\n# EOF", "metric_b 2.0\n# EOF"] == "metric_a 1.0\nmetric_b 2.0\n# EOF"
#guard merged ["metric_a 1.0\n", "metric_b 2.0\n"] == "metric_a 1.0\nmetric_b 2.0"
#guard merged ["metric_a 1.0\n# EOF"] == "metric_a 1.0\n# EOF"
#guard merged ["metric_a 1.0\n", ""] == "metric_a 1.0\n"
#guard merged ["", ""] == ""
#guard merged ["metric_a 1.0\n# EOF", "metric_b 2.0\n"] == "metric_a 1.0\nmetric_b 2.0\n# EOF"
#guard merged ["metric_a 1.0\n# EOF\n", "metric_b 2.0  \n  ", "metric_c 3.0\n# EOF\n"] ==
  "metric_a 1.0\nmetric_b 2.0\nmetric_c 3.0\n# EOF"
#guard merged ["metric_a 1.0\n# EOF\n\n", "metric_b 2.0\n\n\n"] == "metric_a 1.0\nmetric_b 2.0\n# EOF"
#guard merged ["# EOF", "  ", "metric_a 1.0\n# EOF"] == "metric_a 1.0\n# EOF"
#guard merged ["# EOF", "# EOF"] == "# EOF"

/-! The fix: a last line that only ends in `# EOF` is kept, and adds no `# EOF`; one after a CRLF is taken off. -/

#guard merged ["metric_a 1.0\n# HELP metric_b Jobs that read # EOF\n", "metric_c 2.0\n"] ==
  "metric_a 1.0\n# HELP metric_b Jobs that read # EOF\nmetric_c 2.0"
#guard merged ["metric_a 1.0\r\n# EOF\r\n", "metric_b 2.0\n# EOF\n"] == "metric_a 1.0\nmetric_b 2.0\n# EOF"

/-! The whitespace before a body's last `# EOF` line goes with it, the end of the line before it included, so a line
`# EOF ` before it is left as `# EOF`: `merge_eofLast` counts such a line as an `# EOF` line, as the merge does a body's
last line. -/

#guard merged ["a\n# EOF \n# EOF", "x"] == "a\n# EOF\nx\n# EOF"

end MergeTexts

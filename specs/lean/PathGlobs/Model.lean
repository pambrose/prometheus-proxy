import GlobMatch.Model

/-!
# The path patterns an auth identity loads

An identity's path patterns (`proxy.auth`'s `paths`) decide which paths its agents may register.
`AgentAuthManager.pathGlobs` loads each without one leading slash, as a path loses one before its patterns see it, and
fails startup on a pattern no path the proxy accepts can match: a blank one, or one whose characters or form the proxy
refuses in every path it could match. A pattern that loaded matching nothing left its identity's agents refused every
path the rest didn't match, with no word at startup of why (December 16 review, #10).

A path the proxy accepts is one `ProxyPathManager.formRejection` lets through: its key, the path without one leading
slash, isn't blank, and `AgentValues.pathProblem` finds no character or form in it to refuse. The model leaves out
`formRejection`'s size limits and the paths the proxy serves itself, as `pathGlobs` does, so a pattern that matches only
paths too long, or only the favicon's, still loads.

Unlike the other models, which read text as code points, this one reads it as Kotlin does, as UTF-16 code units, since
it's about what a code unit means: a glob's `?` matches one unit, while `pathCharacterProblem` decodes code points,
taking a high surrogate followed by a low one as one, as `String.codePointAt` does, and refuses some outside the Basic
Multilingual Plane, such as U+E0001, a format character. The JVM's character classes, `Character.isWhitespace`,
`isSpaceChar`, and `getType`'s `FORMAT`, are any tests of a code point (`Classes`) for which the facts in
`Classes.Facts` hold, as they do in Java; `Character.isISOControl` is modeled as Java defines it. Kotlin's
`Char.isWhitespace`, which `String.isBlank` asks of each unit, is `Character.isWhitespace(ch) ||
Character.isSpaceChar(ch)` on the JVM. Kotlin's `contains("%2f", ignoreCase = true)` matches `%`, `2`, and either case
of `f`, and likewise for `%5c` and `%2e`: the only characters whose case Kotlin folds to `f`'s, `c`'s, or `e`'s are
each letter's own two.

The patterns match by `GlobMatch`'s rules (`Glob` below), over code units. `AgentIdentity.isAuthorized` compares a
path's key with each pattern `pathGlobs` loaded through `AgentAuthManager.globMatches`, whose model `GlobMatch` gives,
and proves, over any alphabet; `globMatches` below runs it over code units, as Kotlin does.
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/AgentAuthManager.kt pathGlobs
private fun pathGlobs(entry: AuthEntry): List<String> =
  entry.paths.map { glob ->
    val key = glob.removePrefix("/")
    val problem = if (key.isEmpty()) "it's blank" else pathProblem(key.replace('?', 'x'))
    require(problem == null) {
      "proxy.auth identity '${entry.name}' has path pattern '${escaped(glob)}', which no path can match: $problem"
    }
    key
  }
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/AgentAuthManager.kt isAuthorized
fun isAuthorized(path: String): Boolean {
  val key = path.removePrefix("/")
  return pathGlobs.isEmpty() || pathGlobs.any { AgentAuthManager.globMatches(it, key) }
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt pathKey
internal fun pathKey(path: String) = path.removePrefix("/")
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt formRejection
fun formRejection(
  path: String,
  labels: String,
  agentContext: AgentContext,
): PathRejection? {
  val key = pathKey(path)
  val shown = shownPath(key)
  // A blank path, or "/", names no path the scrape route can reach.
  if (key.isBlank())
    return rejectPath(agentContext, shown, "Invalid path: /$shown (a path segment is required)", INVALID_PATH)
  return sizeRejection(key, shown, labels, agentContext)
    ?: characterOrSegmentRejection(key, shown, agentContext)
    ?: reservedPathRejection(key, shown, agentContext)
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt characterOrSegmentRejection
private fun characterOrSegmentRejection(
  key: String,
  shown: String,
  agentContext: AgentContext,
): PathRejection? =
  pathProblem(key)?.let { problem ->
    rejectPath(agentContext, shown, "Invalid path: /$shown ($problem)", INVALID_PATH)
  }
-/

/- kotlin: src/main/kotlin/io/prometheus/common/AgentValues.kt pathProblem
fun pathProblem(path: String): String? = pathCharacterProblem(path) ?: segmentProblem(path)
-/

/- kotlin: src/main/kotlin/io/prometheus/common/AgentValues.kt pathCharacterProblem
fun pathCharacterProblem(path: String): String? {
  val at = path.indexOfCodePoint { it.isUnusableInPath() }
  if (at < 0)
    return null
  val char = path.codePointAt(at)
  val shown = shownValue(Character.toString(char))
  return if (char.isFormatCharacter())
    "'$shown' is an invisible formatting character, which can make a path read as another"
  else
    "'$shown' can't appear in a scrape's request path"
}
-/

/- kotlin: src/main/kotlin/io/prometheus/common/AgentValues.kt Int.isUnusableInPath
private fun Int.isUnusableInPath() =
  Character.isISOControl(this) || Character.isWhitespace(this) || Character.isSpaceChar(this) ||
    this == '?'.code || this == '#'.code || isFormatCharacter()
-/

/- kotlin: src/main/kotlin/io/prometheus/common/AgentValues.kt Int.isFormatCharacter
private fun Int.isFormatCharacter() = Character.getType(this) == Character.FORMAT.toInt()
-/

/- kotlin: src/main/kotlin/io/prometheus/common/AgentValues.kt String.indexOfCodePoint
private inline fun String.indexOfCodePoint(test: (Int) -> Boolean): Int {
  var index = 0
  while (index < length) {
    val char = codePointAt(index)
    if (test(char))
      return index
    index += Character.charCount(char)
  }
  return -1
}
-/

/- kotlin: src/main/kotlin/io/prometheus/common/AgentValues.kt segmentProblem
fun segmentProblem(path: String): String? =
  when {
    path.hasSeparator() -> {
      "a path is one segment, with no '/' or '\\' after its leading one, encoded or not"
    }

    isDotSegment(path.substringBefore(';')) -> {
      "a path can't be '.' or '..', encoded or not, which a server resolves to another path"
    }

    else -> {
      null
    }
  }
-/

/- kotlin: src/main/kotlin/io/prometheus/common/AgentValues.kt String.hasSeparator
private fun String.hasSeparator() =
  '/' in this || '\\' in this || contains("%2f", ignoreCase = true) || contains("%5c", ignoreCase = true)
-/

/- kotlin: src/main/kotlin/io/prometheus/common/AgentValues.kt isDotSegment
fun isDotSegment(segment: String) = segment.replace("%2e", ".", ignoreCase = true).let { it == "." || it == ".." }
-/

namespace PathGlobs

/-- A Kotlin `String`, as its UTF-16 code units -/
abbrev Text := List UInt16

/-! ## The characters the code names -/

/-- `*` -/
def star : UInt16 := 0x2A
/-- `?` -/
def quest : UInt16 := 0x3F
/-- `x`, which `pathGlobs` puts in each `?`'s place -/
def ex : UInt16 := 0x78
/-- `/` -/
def slash : UInt16 := 0x2F
/-- `\` -/
def backslash : UInt16 := 0x5C
/-- `%` -/
def pct : UInt16 := 0x25
/-- `2` -/
def two : UInt16 := 0x32
/-- `5` -/
def five : UInt16 := 0x35
/-- `.` -/
def dot : UInt16 := 0x2E
/-- `;` -/
def semi : UInt16 := 0x3B

/-! ## Code points -/

/-- `Character.isHighSurrogate` -/
def isHigh (c : UInt16) : Bool := 0xD800 ≤ c.toNat && c.toNat ≤ 0xDBFF

/-- `Character.isLowSurrogate` -/
def isLow (c : UInt16) : Bool := 0xDC00 ≤ c.toNat && c.toNat ≤ 0xDFFF

/-- `Character.toCodePoint` -/
def toCodePoint (high low : UInt16) : Nat := (high.toNat - 0xD800) * 0x400 + (low.toNat - 0xDC00) + 0x10000

/-- `codePointAt(index)` of a string whose units from `index` on are `rest`: the pair a high surrogate and a low one
make, or the unit alone. -/
def codePointAt : Text → Nat
  | high :: low :: _ => if isHigh high && isLow low then toCodePoint high low else high.toNat
  | [c] => c.toNat
  | [] => 0

/-- `Character.charCount` -/
def charCount (char : Nat) : Nat := if char ≥ 0x10000 then 2 else 1

/-- The code points a string's units make, read from its start as `codePointAt` and `charCount` step through it. -/
def codePoints : Text → List Nat
  | high :: low :: rest =>
    if isHigh high && isLow low then toCodePoint high low :: codePoints rest else high.toNat :: codePoints (low :: rest)
  | [c] => [c.toNat]
  | [] => []

/-- `indexOfCodePoint`, its loop over `index` as the Kotlin's: the index of the first code point `test` holds for, or
none for its -1. -/
def indexOfCodePoint (test : Nat → Bool) (s : Text) : Option Nat := loop 0
where
  loop (index : Nat) : Option Nat :=
    if index < s.length then
      let char := codePointAt (s.drop index)
      if test char then some index else loop (index + charCount char)
    else none
  termination_by s.length - index
  decreasing_by simp only [charCount]; split <;> omega

/-! ## The JVM's character classes -/

/-- `Character.isWhitespace`, `Character.isSpaceChar`, and `Character.getType(it) == Character.FORMAT`, as tests of a
code point -/
structure Classes where
  isWhitespace : Nat → Bool
  isSpaceChar : Nat → Bool
  isFormat : Nat → Bool

/-- What Java's classes say of the characters the proof asks about: `x` and `*`, a letter and punctuation, are none of
the three, and nor is any surrogate code point, whose type is `SURROGATE`. -/
structure Classes.Facts (j : Classes) : Prop where
  ex : j.isWhitespace ex.toNat = false ∧ j.isSpaceChar ex.toNat = false ∧ j.isFormat ex.toNat = false
  star : j.isWhitespace star.toNat = false ∧ j.isSpaceChar star.toNat = false ∧ j.isFormat star.toNat = false
  surrogate : ∀ char, 0xD800 ≤ char → char ≤ 0xDFFF →
    j.isWhitespace char = false ∧ j.isSpaceChar char = false ∧ j.isFormat char = false

/-- `Character.isISOControl` -/
def isISOControl (char : Nat) : Bool := char ≤ 0x1F || (0x7F ≤ char && char ≤ 0x9F)

/-- Kotlin's `Char.isWhitespace` on the JVM -/
def Classes.isKotlinWhitespace (j : Classes) (c : UInt16) : Bool := j.isWhitespace c.toNat || j.isSpaceChar c.toNat

/-! ## The Kotlin -/

/-- Why the proxy refuses a path, or a pattern no path can match -/
inductive Problem
  /-- `"it's blank"`, or `formRejection`'s blank path -/
  | blank
  /-- A character no path may hold, saying whether it's a format character -/
  | character (char : Nat) (format : Bool)
  /-- A slash, or a backslash, encoded or not -/
  | separator
  /-- `.` or `..`, encoded or not -/
  | dotSegment
  deriving DecidableEq, Repr

def isUnusableInPath (j : Classes) (char : Nat) : Bool :=
  isISOControl char || j.isWhitespace char || j.isSpaceChar char ||
    char == quest.toNat || char == 0x23 || j.isFormat char

def pathCharacterProblem (j : Classes) (path : Text) : Option Problem :=
  match indexOfCodePoint (isUnusableInPath j) path with
  | none => none
  | some index =>
    let char := codePointAt (path.drop index)
    some (.character char (j.isFormat char))

/-- `contains("%<digit><letter>", ignoreCase = true)`, the letter's two cases `lower` and `upper` -/
def containsEncoded (digit lower upper : UInt16) : Text → Bool
  | p :: d :: c :: rest =>
    (p == pct && d == digit && (c == lower || c == upper)) || containsEncoded digit lower upper (d :: c :: rest)
  | _ => false

def hasSeparator (s : Text) : Bool :=
  s.contains slash || s.contains backslash || containsEncoded two 0x66 0x46 s || containsEncoded five 0x63 0x43 s

/-- `segment.replace("%2e", ".", ignoreCase = true)` -/
def replaceDots : Text → Text
  | p :: d :: c :: rest =>
    if p == pct && d == two && (c == 0x65 || c == 0x45) then dot :: replaceDots rest
    else p :: replaceDots (d :: c :: rest)
  | c :: rest => c :: replaceDots rest
  | [] => []

def isDotSegment (segment : Text) : Bool :=
  let replaced := replaceDots segment
  replaced == [dot] || replaced == [dot, dot]

/-- `s.substringBefore(c)` -/
def substringBefore (c : UInt16) (s : Text) : Text := s.takeWhile (· != c)

def segmentProblem (path : Text) : Option Problem :=
  if hasSeparator path then some .separator
  else if isDotSegment (substringBefore semi path) then some .dotSegment
  else none

def pathProblem (j : Classes) (path : Text) : Option Problem :=
  (pathCharacterProblem j path).or (segmentProblem path)

/-- `s.removePrefix("/")` -/
def removePrefix (s : Text) : Text :=
  match s with
  | c :: rest => if c == slash then rest else s
  | [] => []

def pathKey (path : Text) : Text := removePrefix path

/-- `isBlank()`: every unit is whitespace, as Kotlin's `Char.isWhitespace` has it. -/
def isBlank (j : Classes) (s : Text) : Bool := s.all j.isKotlinWhitespace

/-- `formRejection`, but for the size limits it checks after the blank path, and the paths the proxy serves itself,
which it checks last; `characterOrSegmentRejection` is `pathProblem` of the key. -/
def formRejection (j : Classes) (path : Text) : Option Problem :=
  let key := pathKey path
  if isBlank j key then some .blank else pathProblem j key

/-- Whether the proxy accepts `path`, as far as `formRejection` above checks it -/
def accepts (j : Classes) (path : Text) : Bool := (formRejection j path).isNone

/-- `key.replace('?', 'x')` -/
def replaceQuestions (key : Text) : Text := key.map fun c => if c == quest then ex else c

/-- What `pathGlobs` makes of one pattern: its key, or why no path can match it, which `require` throws. -/
def pathGlob (j : Classes) (glob : Text) : Except Problem Text :=
  let key := removePrefix glob
  let problem := if key.isEmpty then some .blank else pathProblem j (replaceQuestions key)
  match problem with
  | some p => .error p
  | none => .ok key

/-- `pathGlobs`: every pattern's key, or the first pattern's problem. -/
def pathGlobs (j : Classes) (globs : List Text) : Except Problem (List Text) := globs.mapM (pathGlob j)

/-! ## What a pattern matches -/

/-- `Glob g t`: pattern `g` matches all of text `t`, by `GlobMatch.GlobOver`'s four rules, the ones `GlobMatch`
proves the matcher follows, over code units. -/
scoped notation "Glob" => GlobMatch.GlobOver star quest

/-- `AgentAuthManager.globMatches` as Kotlin runs it, over code units: `GlobMatch`'s model, with `*` and `?` as units -/
def globMatches (glob text : Text) : Bool := GlobMatch.globMatchesOver star quest glob text

/-- `AgentIdentity.isAuthorized`, given the keys `pathGlobs` loaded -/
def isAuthorized (keys : List Text) (path : Text) : Bool :=
  let key := removePrefix path
  keys.isEmpty || keys.any (globMatches · key)

/-! Cases from `AgentAuthManagerTest`, over Java's character classes as far as these reach. -/

def jvm : Classes where
  isWhitespace char := (9 ≤ char && char ≤ 13) || (28 ≤ char && char ≤ 32) || char == 0x1680 ||
    (0x2000 ≤ char && char ≤ 0x2006) || (0x2008 ≤ char && char ≤ 0x200A) || char == 0x2028 || char == 0x2029 ||
    char == 0x205F || char == 0x3000
  isSpaceChar char := char == 0x20 || char == 0xA0 || char == 0x1680 || (0x2000 ≤ char && char ≤ 0x200A) ||
    char == 0x2028 || char == 0x2029 || char == 0x202F || char == 0x205F || char == 0x3000
  isFormat char := char == 0xAD || (0x200B ≤ char && char ≤ 0x200F) || (0x202A ≤ char && char ≤ 0x202E) ||
    (0x2060 ≤ char && char ≤ 0x2064) || char == 0xFEFF || (0x1D173 ≤ char && char ≤ 0x1D17A) || char == 0xE0001

/-- A Lean string as Kotlin holds it, in UTF-16 -/
def utf16 (s : String) : Text :=
  s.toList.flatMap fun c =>
    if c.toNat < 0x10000 then [c.toNat.toUInt16]
    else [(0xD800 + (c.toNat - 0x10000) / 0x400).toUInt16, (0xDC00 + (c.toNat - 0x10000) % 0x400).toUInt16]

#guard pathGlob jvm (utf16 "") matches .error .blank
#guard pathGlob jvm (utf16 "/") matches .error .blank
#guard pathGlob jvm (utf16 "team a_*") matches .error (.character 0x20 false)
#guard pathGlob jvm (utf16 "team_a#*") matches .error (.character 0x23 false)
#guard pathGlob jvm (utf16 "team_a\r\n*") matches .error (.character 0x0D false)
#guard pathGlob jvm (utf16 "team_a" ++ [0x202E] ++ utf16 "*") matches .error (.character 0x202E true)
-- U+E0001, a format character outside the Basic Multilingual Plane, is two units, refused as one code point
#guard pathGlob jvm (utf16 "team_a" ++ [0xDB40, 0xDC01] ++ utf16 "*") matches .error (.character 0xE0001 true)
#guard pathGlob jvm (utf16 "//team_a_*") matches .error .separator
#guard pathGlob jvm (utf16 "team_a/*") matches .error .separator
#guard pathGlob jvm (utf16 "/team_a/metrics") matches .error .separator
#guard pathGlob jvm (utf16 "team%2F*") matches .error .separator
#guard pathGlob jvm (utf16 "..;*") matches .error .dotSegment
#guard pathGlob jvm (utf16 "%2E%2e") matches .error .dotSegment
#guard (pathGlob jvm (utf16 "/team_a_*")).toOption == some (utf16 "team_a_*")
#guard (pathGlob jvm (utf16 "team_a_?")).toOption == some (utf16 "team_a_?")
#guard (pathGlob jvm (utf16 "?")).toOption == some (utf16 "?")
#guard (pathGlob jvm (utf16 ".*")).toOption == some (utf16 ".*")
#guard (pathGlob jvm (utf16 ".?")).toOption == some (utf16 ".?")
-- A `?` before a low surrogate takes one unit: `x` and the surrogate alone, which no class holds of, make a path the
-- proxy accepts, though a high surrogate in the `?`'s place would make U+E0001, a format character.
#guard (pathGlob jvm [quest, 0xDC01]).toOption == some [quest, 0xDC01]
#guard accepts jvm (ex :: [0xDC01]) && !accepts jvm [0xDB40, 0xDC01]
#guard !accepts jvm (utf16 "/") && !accepts jvm (utf16 "/ ") && accepts jvm (utf16 "/metrics")
#guard pathGlobs jvm [utf16 "/ok_*", utf16 "team a"] |>.toOption |>.isNone
#guard (pathGlobs jvm [utf16 "/ok_*", utf16 "metrics"]).toOption == some [utf16 "ok_*", utf16 "metrics"]
#guard isAuthorized [] (utf16 "/anything")
#guard isAuthorized [utf16 "team_a_*"] (utf16 "/team_a_metrics")
#guard !isAuthorized [utf16 "team_a_*"] (utf16 "/team_b_metrics")
#guard isAuthorized [utf16 "team_a_*", utf16 "metrics"] (utf16 "metrics")
#guard !isAuthorized [utf16 "team_?"] (utf16 "/team_ab")

end PathGlobs

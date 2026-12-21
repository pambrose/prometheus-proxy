/-!
# Where a login sends the browser

A dashboard's login form, and its login page's link, carry `next`, the page to return to, which anyone can write into
a link. `DashboardServer.safeNext` sends the browser there only when it's a page of the dashboard, or one of the
site's pages outside its base path, and otherwise to the site's home, so a link to the login page can't send a browser
off-site or to the login page again.

The model is over lists of characters, where Kotlin's strings are UTF-16: every character the code compares or splits
on is in the Basic Multilingual Plane, as is every one it refuses. Kotlin's `Char.isWhitespace` is any test that holds
of the space, as Kotlin's does; `String.length`, compared with `MAX_NEXT_LENGTH`, counts characters, which no theorem
reads. Kotlin's `replace("%2e", ".", ignoreCase = true)` matches `%`, `2`, and either case of `e`: the only characters
whose case Kotlin folds to `e`'s are `e` and `E`.

`navigate` is how a browser follows a `Location` header, as the WHATWG URL Standard parses a reference against the
dashboard page's `http` or `https` URL: it trims the C0 controls and spaces from either end, removes every tab and
newline, reads a scheme, reads `//`, or `\` in place of either `/`, as the start of another host, and resolves a path's
`.` and `..` segments, written out or percent-encoded.
-/

/- kotlin: src/main/kotlin/io/prometheus/common/dashboard/DashboardServer.kt safeNext
internal fun safeNext(
  next: String?,
  routeBase: String,
  outsidePages: Set<String> = [],
  home: String? = null,
): String {
  val path = next.orEmpty()
  val pagePath = path.substringBefore('?').substringBefore('#')
  return if (isPlainPath(path) && isReturnable(pagePath, routeBase, outsidePages))
    path
  else
    home?.takeIf { routeBase.isNotEmpty() } ?: routeBase.ifEmpty { "/" }
}
-/

/- kotlin: src/main/kotlin/io/prometheus/common/dashboard/DashboardServer.kt isPlainPath
private fun isPlainPath(path: String): Boolean {
  val shaped = path.length <= MAX_NEXT_LENGTH && path.startsWith("/") && !path.startsWith("//")
  return shaped && path.none { it == '\\' || it.isISOControl() || it.isWhitespace() }
}
-/

/- kotlin: src/main/kotlin/io/prometheus/common/dashboard/DashboardServer.kt isReturnable
private fun isReturnable(
  pagePath: String,
  routeBase: String,
  outsidePages: Set<String>,
) = pagePath in outsidePages || isDashboardPage(pagePath, routeBase)
-/

/- kotlin: src/main/kotlin/io/prometheus/common/dashboard/DashboardServer.kt isDashboardPage
private fun isDashboardPage(
  pagePath: String,
  routeBase: String,
): Boolean {
  val underBase = routeBase.isEmpty() || pagePath == routeBase || pagePath.startsWith("$routeBase/")
  return underBase && pagePath != "$routeBase/login" && pagePath.split('/').none(AgentValues::isDotSegment)
}
-/

/- kotlin: src/main/kotlin/io/prometheus/common/AgentValues.kt isDotSegment
fun isDotSegment(segment: String) = segment.replace("%2e", ".", ignoreCase = true).let { it == "." || it == ".." }
-/

namespace SafeNext

abbrev Text := List Char

/-! ## The Kotlin -/

/-- `s.substringBefore(c)` -/
def substringBefore (c : Char) (s : Text) : Text := s.takeWhile (· != c)

/-- `s.startsWith(prefix)` -/
def startsWith (s pre : Text) : Bool := pre.isPrefixOf s

/-- `c.isISOControl()` -/
def isISOControl (c : Char) : Bool := c.toNat ≤ 0x1F || (0x7F ≤ c.toNat && c.toNat ≤ 0x9F)

def maxNextLength : Nat := 2048

def isPlainPath (isWhitespace : Char → Bool) (path : Text) : Bool :=
  let shaped := path.length ≤ maxNextLength && startsWith path ['/'] && !startsWith path ['/', '/']
  shaped && path.all fun c => !(c == '\\' || isISOControl c || isWhitespace c)

/-- `s.split(c)`, where `sep` holds of `c`: every piece between two separators, the empty ones too. -/
def splitOn (sep : Char → Bool) : Text → List Text
  | [] => [[]]
  | c :: rest =>
    if sep c then [] :: splitOn sep rest
    else match splitOn sep rest with
      | s :: ss => (c :: s) :: ss
      | [] => [[c]]

/-- `segment.replace("%2e", ".", ignoreCase = true)` -/
def replaceDots : Text → Text
  | '%' :: '2' :: c :: rest =>
    if c == 'e' || c == 'E' then '.' :: replaceDots rest else '%' :: replaceDots ('2' :: c :: rest)
  | c :: rest => c :: replaceDots rest
  | [] => []

def isDotSegment (segment : Text) : Bool :=
  let replaced := replaceDots segment
  replaced == ['.'] || replaced == ['.', '.']

def isDashboardPage (pagePath routeBase : Text) : Bool :=
  let underBase := routeBase.isEmpty || pagePath == routeBase || startsWith pagePath (routeBase ++ ['/'])
  underBase && pagePath != routeBase ++ "/login".toList && !(splitOn (· == '/') pagePath).any isDotSegment

def isReturnable (pagePath routeBase : Text) (outsidePages : List Text) : Bool :=
  outsidePages.contains pagePath || isDashboardPage pagePath routeBase

/-- `home?.takeIf { routeBase.isNotEmpty() } ?: routeBase.ifEmpty { "/" }` -/
def fallback (routeBase : Text) (home : Option Text) : Text :=
  (home.filter fun _ => !routeBase.isEmpty).getD (if routeBase.isEmpty then ['/'] else routeBase)

def safeNext (isWhitespace : Char → Bool) (next : Option Text) (routeBase : Text) (outsidePages : List Text)
    (home : Option Text) : Text :=
  let path := next.getD []
  let pagePath := substringBefore '#' (substringBefore '?' path)
  if isPlainPath isWhitespace path && isReturnable pagePath routeBase outsidePages then path
  else fallback routeBase home

/-! ## The browser -/

/-- A C0 control or a space, which a browser trims from either end of a URL. -/
def c0OrSpace (c : Char) : Bool := c.toNat ≤ 0x20

/-- A tab or a newline, which a browser removes wherever it is in a URL. -/
def tabOrNewline (c : Char) : Bool := c == '\t' || c == '\n' || c == '\r'

def prepare (input : Text) : Text :=
  ((input.dropWhile c0OrSpace).reverse.dropWhile c0OrSpace).reverse.filter fun c => !tabOrNewline c

def schemeChar (c : Char) : Bool := c.isAlphanum || c == '+' || c == '-' || c == '.'

/-- Whether the URL starts with a scheme: a letter, then letters, digits, `+`, `-`, or `.`, then `:`. -/
def hasScheme : Text → Bool
  | c :: rest => c.isAlpha && (rest.dropWhile schemeChar).head? == some ':'
  | [] => false

/-- `/`, or `\`, which a browser reads as `/` in an `http` or `https` URL. -/
def isSlash (c : Char) : Bool := c == '/' || c == '\\'

/-- `.` or `%2e`: a single-dot segment. -/
def dotPieces : List Text := [['.'], ['%', '2', 'e'], ['%', '2', 'E']]

def isSingleDot (segment : Text) : Bool := dotPieces.contains segment

/-- `..`, `.%2e`, `%2e.`, or `%2e%2e`: a double-dot segment. -/
def isDoubleDot (segment : Text) : Bool := (dotPieces.flatMap fun a => dotPieces.map (a ++ ·)).contains segment

/-- The path's segments as a browser resolves them, `out` those it has kept. A `..` drops the last kept, and a `.` or
`..` that ends the path leaves it ending in `/`. -/
def resolve (out : List Text) : List Text → List Text
  | [] => out
  | [segment] =>
    if isDoubleDot segment then out.dropLast ++ [[]]
    else if isSingleDot segment then out ++ [[]]
    else out ++ [segment]
  | segment :: rest =>
    if isDoubleDot segment then resolve out.dropLast rest
    else if isSingleDot segment then resolve out rest
    else resolve (out ++ [segment]) rest

def joinSlash : List Text → Text
  | [] => []
  | [s] => s
  | s :: ss => s ++ '/' :: joinSlash ss

/-- The path part of what follows a URL's first `/`: up to its query or fragment. -/
def pathPart (rest : Text) : Text := rest.takeWhile fun c => c != '?' && c != '#'

/-- Where a browser on a dashboard page goes. -/
inductive Landing
  /-- Another scheme or another host, perhaps another site -/
  | offSite
  /-- This site, at a path relative to the page's -/
  | relative
  /-- This site, at this path -/
  | page (path : Text)
  deriving DecidableEq

def navigate (input : Text) : Landing :=
  let t := prepare input
  if hasScheme t then .offSite
  else match t with
    | a :: rest =>
      if isSlash a then
        match rest with
        | b :: _ =>
          if isSlash b then .offSite else .page ('/' :: joinSlash (resolve [] (splitOn isSlash (pathPart rest))))
        | [] => .page ['/']
      else .relative
    | [] => .relative

/-! Cases from `DashboardServerTest`, over Kotlin's whitespace as far as these reach. -/

def ws (c : Char) : Bool := c == ' ' || c == '\t' || c == '\n' || c == '\r'

def next (base : String) (s : String) : String :=
  String.ofList (safeNext ws (some s.toList) base.toList ["/screens".toList] (some "/screens".toList))

#guard next "/dashboard" "/dashboard/agents?x=1#top" == "/dashboard/agents?x=1#top"
#guard next "/dashboard" "/dashboard" == "/dashboard"
#guard next "/dashboard" "/screens#frame" == "/screens#frame"
#guard next "/dashboard" "/dashboard/login" == "/screens"
#guard next "/dashboard" "//evil.example/dashboard" == "/screens"
#guard next "/dashboard" "/\\evil.example" == "/screens"
#guard next "/dashboard" "/dashboard/../admin" == "/screens"
#guard next "/dashboard" "/dashboard/%2E%2e/admin" == "/screens"
#guard next "/dashboard" "/dashboard/x/.%2e?y" == "/screens"
#guard next "/dashboard" "/dashboardx" == "/screens"
#guard next "/dashboard" "/dash board" == "/screens"
#guard next "/dashboard" "https://evil.example" == "/screens"
#guard next "/dashboard" "/\t/evil.example" == "/screens"
#guard next "" "/anything/at/all" == "/anything/at/all"
#guard next "" "//evil.example" == "/"
#guard navigate "/\t/evil.example".toList == .offSite
#guard navigate "\\/evil.example".toList == .offSite
#guard navigate " //evil.example".toList == .offSite
#guard navigate "https:evil".toList == .offSite
#guard navigate "/a/b/../c/./d?q=/..#f".toList == .page "/a/c/d".toList
#guard navigate "/a/%2E%2e".toList == .page "/".toList
#guard navigate "/a/b/.".toList == .page "/a/b/".toList

end SafeNext

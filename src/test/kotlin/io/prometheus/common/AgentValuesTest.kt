@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldStartWith
import io.prometheus.common.AgentValues.isValidLabelName
import io.prometheus.common.AgentValues.labelsProblem
import io.prometheus.common.AgentValues.pathCharacterProblem
import io.prometheus.common.AgentValues.pathProblem
import io.prometheus.common.AgentValues.segmentProblem
import io.prometheus.common.AgentValues.shownMessage
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.AgentValues.truncate

class AgentValuesTest : StringSpec() {
  init {
    "truncate should cut a longer value, never inside a surrogate pair, and leave the rest whole" {
      truncate("abcdef", 4) shouldBe "abcd"
      truncate("abc😀def", 4) shouldBe "abc"
      truncate("abc", 4) shouldBe "abc"
      truncate("abcdef", 0) shouldBe "abcdef"
    }

    // November #16: an agent-supplied value logged with its CR/LF intact let the agent forge whole log lines.
    "shownValue should escape every control character and line separator" {
      shownValue("a\r\nb\tc\u0000d\u007fe\u0085f\u2028g\u2029h") shouldBe
        """a\r\nb\tc\u0000d\u007fe\u0085f\u2028g\u2029h"""
      shownValue("team_a.metrics-1~:@!") shouldBe "team_a.metrics-1~:@!"
      shownValue("métriques") shouldBe "métriques"
    }

    // An exception's message or a reason from outside the process, such as a client's Authorization header that Ktor
    // quotes in its exception, whose backspaces hid the token on a terminal (December 4 audit, #14).
    "shownMessage should redact a URL's credentials, escape control characters, and cut a long message" {
      val shown =
        shownMessage("Bearer s3cr3t\b\b*** at https://user:pass@host/m?token=abc\r\nFORGED" + "x".repeat(1_000))

      shown shouldStartWith """Bearer s3cr3t\u0008\u0008*** at https://***@host/m?token=***\r\nFORGEDxxx"""
      shown.none { it.isISOControl() }.shouldBeTrue()
      shown shouldEndWith "..."
      shown.length shouldBeLessThan 600
      shownMessage(null) shouldBe ""
    }

    "shownValue should cut a long value to its first characters, marked, before it escapes them" {
      shownValue("x".repeat(100)) shouldBe "x".repeat(64) + "..."
      shownValue("\n".repeat(100), 4) shouldBe """\n\n\n\n..."""
      shownValue("abc😀def", 4) shouldBe "abc..."
      shownValue("x".repeat(100), 0) shouldBe "x".repeat(100)
    }

    // A path with one of these could never be scraped: the scrape port's request line ends the request target at
    // whitespace, the target can't carry a control character, '?' starts its query, and a client never sends '#'.
    "pathCharacterProblem should name a character no scrape's request path can carry" {
      for (c in ['\n', '\r', '\t', ' ', '\u0000', '\u0001', '\u007f', '\u0085', '\u00a0', '\u2028', '?', '#']) {
        withClue(c.code) { pathCharacterProblem("app${c}metrics").shouldNotBeNull() }
      }
      pathCharacterProblem("app\nmetrics").shouldNotBeNull() shouldContain "'\\n'"
    }

    // Every other character is left to the scrape route, as before: RFC 3986's unreserved and sub-delims, and also
    // percent-encoded or non-ASCII paths, which a client that sends the path as registered can still scrape.
    "pathCharacterProblem should accept the characters a path could be scraped with before" {
      val paths = ["app1_metrics", "team-a.metrics~1", $$"a!b$c&d'e(f)g*h+i,j;k=l:m@n", "m%C3%A9triques", "métriques"]
      for (path in paths) {
        withClue(path) { pathCharacterProblem(path).shouldBeNull() }
      }
    }

    // December 4 audit, #31: U+202E shows the text after it reversed, so a path could read as another wherever it's
    // shown. A tag character (U+E0041, outside the Basic Multilingual Plane) is invisible.
    "pathCharacterProblem should refuse an invisible formatting character" {
      for (c in ["\u202e", "\u200b", "\u200e", "\u2066", "\ufeff", "\u00ad", "\udb40\udc41"]) {
        withClue(c.codePointAt(0)) {
          pathCharacterProblem("app${c}metrics").shouldNotBeNull() shouldContain "invisible formatting character"
        }
      }
      pathCharacterProblem("app\u202emetrics").shouldNotBeNull() shouldContain """'\u202e'"""
    }

    // December 4 audit, #31: shown raw, U+202E made the rest of a log line read reversed.
    "shownValue should escape an invisible formatting character" {
      shownValue("abc\u202edef\u200b") shouldBe """abc\u202edef\u200b"""
    }

    // A tag character, U+E0041 here, is invisible too, and outside the Basic Multilingual Plane, so it's escaped as the
    // two halves Java's strings hold it as; an emoji, also outside it, is kept.
    "shownValue should escape a formatting character outside the Basic Multilingual Plane" {
      shownValue("a\udb40\udc41b😀") shouldBe """a\udb40\udc41b😀"""
    }

    // December 4 audit, #31: service discovery advertises a path after an sdTargetPrefix's own, as "/prom/..", which a
    // server or reverse proxy on the way resolves to another path of its host, and an encoded dot resolves too.
    // Tomcat drops a segment's ';' parameters before it resolves it, so "..;x" is a dot segment there too.
    "segmentProblem should refuse a dot segment, its dots percent-encoded or not, whatever parameters follow it" {
      for (path in [".", "..", "%2e", "%2E", "%2e%2E", ".%2e", "%2e.", "..;", ".;x", "%2e%2e;jsessionid=1"]) {
        withClue(path) { segmentProblem(path).shouldNotBeNull() shouldContain "'.' or '..'" }
      }
      for (path in ["...", ".metrics", "a..b", "%2e%2e%2e", "%2", "a;..", "a;b=.."]) {
        withClue(path) { segmentProblem(path).shouldBeNull() }
      }
    }

    // A server that decodes the path, or takes a backslash as a slash, as many do, would see more than one segment.
    "segmentProblem should refuse a slash or backslash after the leading one, percent-encoded or not" {
      for (path in ["a/b", "/a", "a\\b", "a%2fb", "a%2Fb", "a%5cb", "%5Ca", "..%2fadmin"]) {
        withClue(path) { segmentProblem(path).shouldNotBeNull() shouldContain "is one segment" }
      }
      for (path in ["a%25b", "a%2", "a%5", "a%2eb"]) {
        withClue(path) { segmentProblem(path).shouldBeNull() }
      }
    }

    // The proxy checks a registration with it, and the agent each path where it comes in, so neither misses a rule.
    "pathProblem should name a character problem first, then a form problem" {
      pathProblem("a b/c").shouldNotBeNull() shouldContain "can't appear in a scrape's request path"
      pathProblem("a\u202e/b").shouldNotBeNull() shouldContain "invisible formatting character"
      pathProblem("a/b").shouldNotBeNull() shouldContain "is one segment"
      pathProblem("..").shouldNotBeNull() shouldContain "'.' or '..'"
      pathProblem("app_metrics").shouldBeNull()
    }

    "isValidLabelName should accept only the names every Prometheus version decodes" {
      isValidLabelName("team_a1").shouldBeTrue()
      isValidLabelName("_team").shouldBeTrue()
      for (name in ["", "1team", "a-b", "a.b", "é"]) {
        withClue(name) { isValidLabelName(name).shouldBeFalse() }
      }
    }

    "labelsProblem should accept blank labels and an object of string labels" {
      labelsProblem("").shouldBeNull()
      labelsProblem("""{"team":"web","env":"prod"}""").shouldBeNull()
    }

    "labelsProblem should name labels that aren't an object, a bad name, and a value that isn't a string" {
      labelsProblem("""{"a":""").shouldNotBeNull() shouldContain "JSON object"
      labelsProblem("""["a"]""").shouldNotBeNull() shouldContain "JSON object"
      labelsProblem("""{"a-b":"c"}""").shouldNotBeNull() shouldContain "'a-b' isn't a valid Prometheus label name"
      labelsProblem("""{"count":1}""").shouldNotBeNull() shouldContain "'count' must have a string value"
    }

    // November #16: the proxy logs this as a path registers, so a name an agent sends is shown cut and escaped.
    "labelsProblem should show a bad label name with its control characters escaped" {
      val problem = labelsProblem("""{"a\r\nb":"c"}""").shouldNotBeNull()

      problem shouldContain "'a\\r\\nb'"
      problem.none { it == '\r' || it == '\n' }.shouldBeTrue()
    }

    // The dashboard's scrape-now shows a body laid out with line breaks, tabs, and carriage returns, which it keeps.
    "escaped should keep the characters it is told to and escape the rest as shownValue does" {
      AgentValues.escaped("a\r\nb\u001b[2Jc\u2028") shouldBe """a\r\nb\u001b[2Jc\u2028"""
      AgentValues.escaped("a\r\nb\u001b[2Jc") { it == '\n' || it == '\r' } shouldBe "a\r\nb\\u001b[2Jc"
      AgentValues.escaped("plain") shouldBe "plain"
    }
  }
}

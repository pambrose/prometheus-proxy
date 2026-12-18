@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import io.prometheus.common.Utils.sanitizeUrl
import io.prometheus.common.Utils.sanitizeUrlsInText
import io.prometheus.common.Utils.toJsonElement
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Checks, cuts, and escapes for the values an agent supplies -- its paths and their labels, what it reports about
 * itself and its targets, and its scrape results -- before the proxy keeps or logs them. The agent runs the path and
 * label checks on its own config at startup, so a value the proxy would refuse or leave out is reported where it can be
 * fixed.
 */
internal object AgentValues {
  // How many characters shownValue keeps of a value, unless told otherwise; the proxy's paths and agentIds have always
  // been shown cut here.
  private const val SHOWN_VALUE_CHARS = 64
  private const val ESCAPE_ALLOWANCE = 16
  private const val SHOWN_LABEL_NAME_CHARS = 64

  // How many characters shownMessage keeps of a message: a sentence or two, as the agent's dashboard shows a failure.
  private const val SHOWN_MESSAGE_CHARS = 512

  // A Prometheus label name, as every Prometheus version accepts one. Prometheus 3 can accept more, but a name 2.x
  // refuses fails a 2.x server's whole service discovery response.
  private val LABEL_NAME = Regex("[a-zA-Z_][a-zA-Z0-9_]*")

  /**
   * [value] cut to its first [max] characters, or one fewer when the last would be the first half of a surrogate pair:
   * an unpaired surrogate can't be encoded as UTF-8, in the logs or service discovery. Whole when it is no longer than
   * [max], or when [max] is 0 or less, the proxy.internal limits' "unlimited".
   */
  fun truncate(
    value: String,
    max: Int,
  ): String =
    if (max <= 0 || value.length <= max)
      value
    else
      value.substring(0, if (value[max - 1].isHighSurrogate()) max - 1 else max)

  /**
   * [value] as a log line or a reason shows it: whole up to [maxChars] characters, and otherwise cut there (see
   * [truncate]) and marked "...", with each control character, line or paragraph separator, and invisible formatting
   * character escaped, as `\n`, `\r`, `\t`, or `\uXXXX`. Every value an agent supplies goes through it before it is
   * logged: whole, one could flood the log; with its CR/LF intact, forge lines in it (November #16); and with a
   * U+202E, read reversed (December 4 audit, #31). A [maxChars] of 0 or less cuts nothing, for a value already bounded
   * where it was stored.
   */
  fun shownValue(
    value: String,
    maxChars: Int = SHOWN_VALUE_CHARS,
  ): String {
    val cut = truncate(value, maxChars).let { if (it.length < value.length) "$it..." else it }
    return escaped(cut)
  }

  /**
   * [text], an exception's message or a reason from outside the process -- a request's URI, a header a client or target
   * sent, the proxy's answer -- as a log line shows it: any URL's credentials and query values redacted, then escaped
   * and cut at [maxChars], a sentence or two unless given, as [shownValue] does (December 4 audit, #14). Empty for null
   * text.
   */
  fun shownMessage(
    text: String?,
    maxChars: Int = SHOWN_MESSAGE_CHARS,
  ): String = shownValue(sanitizeUrlsInText(text.orEmpty()), maxChars)

  /**
   * [url], a scrape target's URL, as a log line shows it: its credentials and query values redacted whole
   * ([Utils.sanitizeUrl]), since [shownMessage] takes a URL in text to end at its first whitespace, then shown as
   * [shownMessage] shows a message. A discovered path's URL is its discovery file writer's text, so a line break in it
   * forged lines in the agent's log (December 16 #28).
   */
  fun shownTargetUrl(url: String): String = shownMessage(sanitizeUrl(url))

  /**
   * [value] with each character [shownValue] escapes escaped as it escapes them (`\n`, `\r`, `\t`, or `\uXXXX`, one
   * outside the Basic Multilingual Plane as its two halves), but for those [kept], which are left as they are: the
   * dashboard's scrape-now keeps a body's line breaks, tabs, and carriage returns, the whitespace it is laid out with.
   */
  fun escaped(
    value: String,
    kept: (Char) -> Boolean = { false },
  ): String {
    val first = value.indexOfCodePoint { it.isEscapedUnless(kept) }
    if (first < 0)
      return value
    return buildString(value.length + ESCAPE_ALLOWANCE) {
      append(value, 0, first)
      value.forEachCodePoint(first) { char ->
        when {
          !char.isEscapedUnless(kept) -> appendCodePoint(char)
          char == '\n'.code -> append("\\n")
          char == '\r'.code -> append("\\r")
          char == '\t'.code -> append("\\t")
          else -> Character.toChars(char).forEach { append("\\u%04x".format(it.code)) }
        }
      }
    }
  }

  // Whether shownValue escapes this code point, unless [kept] keeps it, as it can one in the Basic Multilingual Plane.
  private fun Int.isEscapedUnless(kept: (Char) -> Boolean) =
    isUnsafeInLog() && !(Character.isBmpCodePoint(this) && kept(toChar()))

  // A control character (U+0000-U+001F, U+007F-U+009F, NEL among them), a line or paragraph separator, which some log
  // viewers also break lines at, or an invisible formatting character, such as U+202E, which shows the text after it
  // reversed, so a value could read as another (December 4 audit, #31).
  private fun Int.isUnsafeInLog() =
    Character.isISOControl(this) || this == '\u2028'.code || this == '\u2029'.code || isFormatCharacter()

  private fun Int.isFormatCharacter() = Character.getType(this) == Character.FORMAT.toInt()

  // The index of this string's first code point [test] holds for, or -1 when none does.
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

  // Calls [action] with each of this string's code points from the one at [from] on.
  private inline fun String.forEachCodePoint(
    from: Int,
    action: (Int) -> Unit,
  ) {
    var index = from
    while (index < length) {
      val char = codePointAt(index)
      action(char)
      index += Character.charCount(char)
    }
  }

  /**
   * Why the proxy refuses [path], a path without its leading slash, for a character in it ([pathCharacterProblem]) or
   * its form ([segmentProblem]), or null when it doesn't. The proxy checks each registration with it, and the agent
   * each path where it comes in, so a path the proxy would refuse fails or is skipped where it can be fixed.
   */
  fun pathProblem(path: String): String? = pathCharacterProblem(path) ?: segmentProblem(path)

  /**
   * Why [path], a path without its leading slash, can't be registered for a character in it, or null when no character
   * stops it. A control character or whitespace can't appear in an HTTP request target, and whitespace ends it in the
   * scrape port's request line; '?' starts the query, so the scrape route never sees what follows it; and a client
   * never sends '#', which starts a fragment. Each also lets a path forge or break up lines in the logs it is written
   * to (November #16). An invisible formatting character, such as U+202E, which shows the text after it reversed, lets
   * a path read as another wherever it is shown (December 4 audit, #31). Every other character is left to
   * [segmentProblem] and the scrape route, as before.
   */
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

  // A control character, whitespace as Kotlin's Char.isWhitespace has it, which counts a no-break space where Java's
  // alone doesn't, '?', '#', or an invisible formatting character.
  private fun Int.isUnusableInPath() =
    Character.isISOControl(this) || Character.isWhitespace(this) || Character.isSpaceChar(this) ||
      this == '?'.code || this == '#'.code || isFormatCharacter()

  /**
   * Why [path], a path without its leading slash, isn't one segment a scrape can reach, or null when it is. The proxy
   * serves each path at `/<path>`, one segment, and refuses one with a slash left in it once it drops a leading one.
   * The agent drops one too, so `//metrics` lost one slash on each side, and the proxy took it as `metrics`, a key the
   * agent never looked it up by, and every scrape of it 404ed (November 26 #11). A `\`, or a `/` or `\`
   * percent-encoded, counts as a slash, as a server that decodes or normalizes the path takes it. Nor can it be a dot
   * segment, `.` or `..`, either dot percent-encoded or not, and whatever parameters follow a `;`, as in `..;x`, which
   * a server such as Tomcat drops before it resolves the segment: service discovery advertises the path after an
   * `sdTargetPrefix`'s own, as `/prom/..`, which a server or reverse proxy on the way resolves to another path of its
   * host, sending the scrape, and the job's credentials, there (December 4 audit, #31).
   */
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

  private fun String.hasSeparator() =
    '/' in this || '\\' in this || contains("%2f", ignoreCase = true) || contains("%5c", ignoreCase = true)

  // "." or "..", either dot written as itself or percent-encoded, as RFC 3986 lets a server decode an unreserved
  // character before it resolves the segment, and as a browser does.
  fun isDotSegment(segment: String) = segment.replace("%2e", ".", ignoreCase = true).let { it == "." || it == ".." }

  /** Whether [name] is a label name every Prometheus version accepts in service discovery. */
  fun isValidLabelName(name: String): Boolean = LABEL_NAME.matches(name)

  /**
   * Why some of [labels], a path's labels, can't appear in service discovery, or null when all can: a blank value, or
   * a JSON object whose keys are label names and whose values are strings. Prometheus decodes the labels as a map of
   * string to string, and one entry that isn't fails the whole response, so every target behind the proxy stops
   * updating; the proxy leaves such entries out of it.
   */
  fun labelsProblem(labels: String): String? =
    if (labels.isBlank()) null else labelsProblem(runCatching { labels.toJsonElement() }.getOrNull())

  /** [labelsProblem] for non-blank labels already parsed, as [parsed], which is null when they don't parse. */
  fun labelsProblem(parsed: JsonElement?): String? {
    val json = parsed as? JsonObject ?: return """labels must be a JSON object, such as {"team":"web"}"""
    return json.entries.firstNotNullOfOrNull { (name, value) ->
      // The proxy logs this, so a name an agent sends is cut and escaped (November #16).
      val shown = shownValue(name, SHOWN_LABEL_NAME_CHARS)
      when {
        !isValidLabelName(name) -> "label name '$shown' isn't a valid Prometheus label name ([a-zA-Z_][a-zA-Z0-9_]*)"
        value !is JsonPrimitive || !value.isString -> "label '$shown' must have a string value"
        else -> null
      }
    }
  }
}

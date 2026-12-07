@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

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
   * [truncate]) and marked "...", with each control character and line or paragraph separator escaped, as `\n`, `\r`,
   * `\t`, or `\uXXXX`. Every value an agent supplies goes through it before it is logged: whole, one could flood the
   * log, and with its CR/LF intact, forge lines in it (November #16). A [maxChars] of 0 or less cuts nothing, for a
   * value already bounded where it was stored.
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
   * [value] with each control character and line or paragraph separator escaped, as [shownValue] escapes them
   * (`\n`, `\r`, `\t`, or `\uXXXX`), but for those [kept], which are left as they are: the dashboard's scrape-now
   * keeps a body's line breaks, tabs, and carriage returns, the whitespace it is laid out with.
   */
  fun escaped(
    value: String,
    kept: (Char) -> Boolean = { false },
  ): String =
    if (value.none { it.isUnsafeInLog() && !kept(it) })
      value
    else
      buildString(value.length + ESCAPE_ALLOWANCE) {
        value.forEach { c ->
          when {
            kept(c) || !c.isUnsafeInLog() -> append(c)
            c == '\n' -> append("\\n")
            c == '\r' -> append("\\r")
            c == '\t' -> append("\\t")
            else -> append("\\u%04x".format(c.code))
          }
        }
      }

  // A control character (U+0000-U+001F, U+007F-U+009F, NEL among them), or a line or paragraph separator, which some
  // log viewers also break lines at.
  private fun Char.isUnsafeInLog() = isISOControl() || this == '\u2028' || this == '\u2029'

  /**
   * Why no scrape can reach [path], a path without its leading slash, because of a character in it, or null when no
   * character stops one. A control character or whitespace can't appear in an HTTP request target, and whitespace ends
   * it in the scrape port's request line; '?' starts the query, so the scrape route never sees what follows it; and a
   * client never sends '#', which starts a fragment. Each also lets a path forge or break up lines in the logs it is
   * written to (November #16). Every other character, percent-encoded or not, is left to the scrape route, as before.
   */
  fun pathCharacterProblem(path: String): String? =
    path.firstOrNull { it.isISOControl() || it.isWhitespace() || it == '?' || it == '#' }
      ?.let { "'${shownValue(it.toString())}' can't appear in a scrape's request path" }

  /**
   * Why [path], a path without its leading slash, isn't one segment, or null when it is. The proxy serves each path at
   * `/<path>`, one segment, and refuses one with a slash left in it once it drops a leading one. The agent drops one
   * too, so `//metrics` lost one slash on each side, and the proxy took it as `metrics`, a key the agent never looked
   * it up by, and every scrape of it 404ed (November 26 #11). The agent refuses such a path where it comes in.
   */
  fun segmentProblem(path: String): String? =
    if ('/' in path) "a path is one segment, with no '/' after its leading one" else null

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

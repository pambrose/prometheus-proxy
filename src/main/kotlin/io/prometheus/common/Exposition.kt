package io.prometheus.common

/**
 * Reads the lines of a Prometheus text exposition body, as the agent's metric filter and the dashboard's scrape-now
 * both read them, so the two agree on which bodies are text, where a line's first token starts, and which comment
 * lines open a metric family under what name. Not a full exposition parser: a family's name, and the type a TYPE line
 * gives it, which the filter reads a counter's and an info family's other name from, are all either needs from a
 * comment.
 *
 * The metric filter calls [firstNonBlank] on every line of every scrape it filters, so it works on the caller's indexes
 * rather than a copy of the line.
 */
internal object Exposition {
  /** The OpenMetrics end-of-stream marker, a body's last line. */
  const val EOF_MARKER = "# EOF"

  /** The media type of the OpenMetrics text format. */
  const val OPEN_METRICS_MEDIA_TYPE = "application/openmetrics-text"

  /** The media type of the Prometheus protobuf format, the only one Prometheus reads native histograms in. */
  const val PROTOBUF_MEDIA_TYPE = "application/vnd.google.protobuf"

  // The keyword of the comment line that gives a family's type
  private const val TYPE_KEYWORD = "TYPE"

  // Keywords whose comment line opens a metric family.
  private val FAMILY_KEYWORDS = ["HELP", TYPE_KEYWORD, "UNIT"]

  // The subtypes of a page's content type, or what such a one ends with after a +, as in application/xhtml+xml
  private val PAGE_SUBTYPES = ["html", "xml", "json"]

  // What a page or JSON begins with
  private val PAGE_STARTS: Set<Char?> = ['<', '{', '[']
  private const val BYTE_ORDER_MARK = '\uFEFF'

  /**
   * Whether a body of [contentType] is in one of the text formats, and so can be read line by line. Blank,
   * `text/plain`, and `application/openmetrics-text` are, whatever their parameters and case; anything else, such as
   * protobuf or an HTML error page, is not.
   */
  fun isTextContentType(contentType: String): Boolean =
    contentType.substringBefore(';').trim().lowercase()
      .let { it.isEmpty() || it == "text/plain" || it == OPEN_METRICS_MEDIA_TYPE }

  /**
   * Whether a body of [contentType] is in the Prometheus protobuf format, whatever its parameters and case: bytes that
   * no charset decodes without loss, so it's carried and served as bytes, never as text.
   */
  fun isProtobufContentType(contentType: String): Boolean =
    contentType.substringBefore(';').trim().equals(PROTOBUF_MEDIA_TYPE, ignoreCase = true)

  /**
   * Whether [text], a body of [contentType], is a web page or JSON rather than metrics: its type is HTML's, XML's, or
   * JSON's, whatever its parameters and case, and it begins as they do, after any byte order mark and blank space. The
   * type alone doesn't tell, since a hand-written exporter's metrics can have it: PHP calls all it sends `text/html`.
   */
  fun isPage(
    contentType: String,
    text: String,
  ): Boolean {
    val subtype = contentType.substringBefore(';').substringAfter('/').trim().lowercase()
    return PAGE_SUBTYPES.any { subtype == it || subtype.endsWith("+$it") } &&
      text.firstOrNull { !it.isWhitespace() && it != BYTE_ORDER_MARK } in PAGE_STARTS
  }

  /**
   * Whether the last line of text[0, [end]) is [EOF_MARKER] alone, as OpenMetrics ends a body, rather than a line that
   * only ends in it, as a text-format HELP line may. Read in place, since a body may be several MB. The merge of a
   * consolidated path's bodies, `ScrapeRequestResponse.holdsAnything`, and [hasEofLine] all ask it, so they agree on
   * which bodies end with the marker.
   */
  fun endsWithEofLine(
    text: String,
    end: Int = text.length,
  ): Boolean {
    val start = end - EOF_MARKER.length
    return text.startsWith(EOF_MARKER, start) && (start == 0 || text[start - 1] == '\n')
  }

  /**
   * Whether [text] ends with the [EOF_MARKER] line, whatever blank space or line ends follow it, as every OpenMetrics
   * body does but one that was cut short.
   */
  fun hasEofLine(text: String): Boolean = endsWithEofLine(text, text.indexOfLast { !it.isWhitespace() } + 1)

  /**
   * The index of the first non-blank character in text[[start], [end]), or [end] when the range is blank, without
   * materializing the range. The text format allows blanks before a line's first token.
   */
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

  /**
   * The metric family a comment [line] opens, or null for any other line: "# HELP foo help text", "# TYPE foo counter",
   * and "# UNIT foo seconds" open "foo". [line] is cut to start at its first non-blank character, since the text format
   * allows blanks before it, and to end before a trailing carriage return; one that doesn't start with `#` opens
   * nothing.
   *
   * The keyword terminator matches either a space or a tab, symmetric with the name terminator, so "# TYPE\tfoo
   * counter" opens the family just like "# TYPE foo counter". A quoted name, such as `# TYPE "a.b" counter`, is
   * unquoted (see [unquote]), so it matches as written in a config, and a space inside it doesn't end it.
   */
  fun commentFamily(line: String): String? = familyComment(line)?.family

  /**
   * What a comment [line] that opens a metric family says of it, as [commentFamily] reads it: the family's name, and on
   * a TYPE line, its type, such as `counter`, which the two text formats name a counter or an info family by
   * differently (see [FamilyComment]); null for any other line.
   */
  fun familyComment(line: String): FamilyComment? {
    if (!line.startsWith('#')) return null
    val body = line.substring(1).trimStart()
    val keyword = FAMILY_KEYWORDS.firstOrNull { body.startsWith("$it ") || body.startsWith("$it\t") } ?: return null
    val rest = body.substring(keyword.length + 1).trimStart()
    val name = StringBuilder()
    // Just past the name: its closing quote for a quoted name, or its first blank for a plain one; 0 for a quote that
    // isn't closed
    val nameEnd =
      if (rest.startsWith('"'))
        scanQuoted(rest, 0, rest.length) { name.append(it) } + 1
      else
        firstBlank(rest).also { name.append(rest, 0, it) }
    return if (nameEnd > 0 && name.isNotEmpty())
      FamilyComment(name.toString(), if (keyword == TYPE_KEYWORD) firstToken(rest, nameEnd) else null)
    else
      null
  }

  /**
   * A metric family a comment line opens: its [family] name, and its [type], such as `counter` or `info`, when the line
   * is a TYPE line, or null for a HELP or UNIT line. The Prometheus text format names a counter's family with its
   * `_total` suffix, `# TYPE http_requests_total counter`, and OpenMetrics without it, `# TYPE http_requests counter`,
   * whose samples are `http_requests_total`; OpenMetrics names an info family without its `_info`, which the text
   * format writes as a gauge named with it.
   */
  class FamilyComment(
    val family: String,
    val type: String?,
  )

  /**
   * The quoted string that opens at text[[quote]], unescaped as the text format escapes a name (`\\`, `\"`, and `\n`),
   * or null when the quote is not closed before [end]. Prometheus 3 writes a name outside the legacy character set
   * this way.
   */
  fun unquote(
    text: String,
    quote: Int,
    end: Int = text.length,
  ): String? {
    val name = StringBuilder()
    return if (scanQuoted(text, quote, end) { name.append(it) } < 0) null else name.toString()
  }

  // Gives [append] each character of the quoted string that opens at text[quote], unescaped, and returns the index of
  // the quote that closes it, or -1 when it isn't closed before [end].
  private inline fun scanQuoted(
    text: String,
    quote: Int,
    end: Int,
    append: (Char) -> Unit,
  ): Int {
    var i = quote + 1
    while (i < end) {
      when (val c = text[i]) {
        '"' -> {
          return i
        }

        '\\' if i + 1 < end -> {
          append(if (text[i + 1] == 'n') '\n' else text[i + 1])
          i++
        }

        else -> {
          append(c)
        }
      }
      i++
    }
    return -1
  }

  // The index of the first space or tab in [text], or its length when it has none
  private fun firstBlank(text: String): Int =
    text.indexOfFirst { it == ' ' || it == '\t' }.let { if (it < 0) text.length else it }

  // The first token in text[from, text.length), between blanks, or null when it's blank
  private fun firstToken(
    text: String,
    from: Int,
  ): String? {
    val start = firstNonBlank(text, from, text.length)
    var end = start
    while (end < text.length && !text[end].isWhitespace()) end++
    return if (end > start) text.substring(start, end) else null
  }
}

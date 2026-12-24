package io.prometheus.agent.filter

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.Exposition
import java.io.IOException
import java.nio.charset.CharacterCodingException
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.plusAssign

/**
 * Outcome of filtering one scraped payload.
 *
 * @param text the filtered exposition text
 * @param linesDropped how many lines the filter removed
 */
internal data class FilterResult(
  val text: String,
  val linesDropped: Int,
)

/** Why a filter let a scrape through unfiltered; its metricLabel is agent_filter_fail_open_total's `reason`. */
internal enum class FailOpenReason {
  /** The scrape's content type was neither text nor protobuf. */
  NON_TEXT,

  /** The scrape's body wasn't valid UTF-8. */
  INVALID_UTF8,
}

/**
 * Outcome of filtering one scraped payload's raw bytes.
 *
 * [text] is the filtered exposition text that [bytes] encodes, carried alongside so a caller that
 * needs the string form does not re-decode bytes this class just encoded.
 *
 * @param bytes the filtered payload, UTF-8 encoded text or protobuf
 * @param text the filtered payload as text, or null for protobuf
 * @param linesDropped how many lines the filter removed, or null for protobuf
 * @param bytesSaved how many bytes filtering removed from the raw payload
 */

internal class FilterOutcome(
  val bytes: ByteArray,
  val text: String?,
  val linesDropped: Int?,
  val bytesSaved: Int,
)

/**
 * Drops metric families from a Prometheus exposition payload by metric name, whether it's in one of the text formats or
 * in protobuf, the only one with native histograms, whose families [ProtobufFamilies] reads.
 *
 * In text it's stateful and family-scoped rather than a full exposition parser: a `# HELP`/`# TYPE`/`# UNIT`
 * comment line opens a family and the allow/deny verdict is computed once against the family name,
 * and for a counter or an info family against its other name too, with or without its `_total` or
 * `_info`, which the Prometheus text format and OpenMetrics write differently (see [keepFamily]);
 * every subsequent sample line that belongs to that family (exact name match, or the family name plus
 * a recognized histogram/summary/OpenMetrics suffix -- see [belongsToFamily]) inherits the verdict
 * without being matched again. A sample line that does not belong to the open family closes it and is
 * judged literally against its own full name. Regexes are compiled once at path-registration time
 * (see [createOrNull]), never per scrape, and are matched **fully anchored** to mirror Prometheus's
 * own `relabel_config` semantics.
 *
 * One consequence of family scoping worth calling out: once a family is open, a series-level rule such
 * as `deny = ["http_req_duration_seconds_bucket"]` is silently a no-op, because `_bucket` lines inherit
 * the family's verdict rather than being matched against the deny list themselves. This is intended --
 * it's what keeps a histogram's buckets, sum, and count together -- but it means allow/deny rules only
 * ever operate at family granularity, never at individual series granularity.
 *
 * @see io.prometheus.agent.AgentPathManager
 */
internal class MetricFilter private constructor(
  private val path: String,
  private val allow: List<Regex>,
  private val deny: List<Regex>,
  /** Which of a scrape's query parameters the path's target is sent. */
  val queryFilter: QueryFilter,
  // Told why, once per cause, when the filter first lets a scrape through unfiltered: the agent dashboard's activity
  // feed.
  private val onFailedOpen: (String) -> Unit,
) {
  // Latched the first time each fail-open guard trips. A scrape recurs every scrape interval forever,
  // so an unguarded warn would be a permanent log-spam source. Scoped to this filter instance -- which
  // is already 1:1 with a path -- so the latches are reclaimed with the filter when a path goes away.
  private val contentTypeWarned = AtomicBoolean(false)
  private val invalidUtf8Warned = AtomicBoolean(false)

  // What the filter has dropped since the agent started, for the agent's dashboard, which shows it whether or not the
  // agent's metrics are on.
  private val droppedLines = AtomicLong(0L)
  private val savedBytes = AtomicLong(0L)

  /** The metric names kept, as regular expressions; empty keeps every name the deny list doesn't drop. */
  val allowPatterns: List<String> get() = allow.map { it.pattern }

  /** The metric names dropped, as regular expressions. */
  val denyPatterns: List<String> get() = deny.map { it.pattern }

  /** The lines the filter has dropped since the agent started. */
  val linesDropped: Long get() = droppedLines.load()

  /** The bytes the filter has saved since the agent started. */
  val bytesSaved: Long get() = savedBytes.load()

  /** Why the filter has let a scrape through unfiltered, or null when it never has (see [filterBytes]). */
  val failedOpen: String?
    get() =
      when {
        contentTypeWarned.load() -> "a scrape's content type was not text"
        invalidUtf8Warned.load() -> INVALID_UTF8
        else -> null
      }

  /**
   * Filters [bytes], or returns `null` when the payload was deliberately left untouched.
   *
   * Fails open on a [contentType] that is neither text nor protobuf, or a text body that is not valid UTF-8, warning
   * once per condition. A `null` return means "use the raw bytes" and is distinct from a filter that ran and
   * happened to drop nothing, so a fail-open scrape never records filter metrics. A protobuf body it can't read throws
   * an [IOException] instead, to fail the scrape: Prometheus couldn't read it either, and let through, it would carry
   * the denied families out.
   *
   * What it drops is added to [linesDropped], for a text body, and [bytesSaved]; [previewBytes] filters alike and
   * leaves no trace. [onFailOpen] is told why each fail-open happened, every time, for agent_filter_fail_open_total;
   * the warning is logged only the first. [ensureActive], called at each line or protobuf family, throws to stop the
   * filter: the scrape's, so its timeout can.
   */
  fun filterBytes(
    bytes: ByteArray,
    contentType: String,
    ensureActive: () -> Unit = {},
    onFailOpen: (FailOpenReason) -> Unit = {},
  ): FilterOutcome? =
    outcome(bytes, contentType, ensureActive) { reason ->
      onFailOpen(reason)
      noteFailOpen(reason, contentType)
    }?.also {
      droppedLines += (it.linesDropped ?: 0).toLong()
      savedBytes += it.bytesSaved.toLong()
    }

  /**
   * Filters [bytes] as [filterBytes] does, leaving no trace: what it drops isn't added to [linesDropped] and
   * [bytesSaved], and a payload it lets through unfiltered is neither logged nor told to the activity feed, nor shown
   * in [failedOpen]. For a scrape a dashboard asked for, which isn't one of Prometheus's.
   */
  fun previewBytes(
    bytes: ByteArray,
    contentType: String,
    ensureActive: () -> Unit = {},
  ): FilterOutcome? = outcome(bytes, contentType, ensureActive) {}

  // Logs why a scrape of Prometheus's went through unfiltered, and tells the activity feed, the first time for each
  // [reason]. A dashboard's preview latched it too, so it showed the filter failed open for good, and kept the first
  // scrape of Prometheus's that did from logging it (November 26 #18).
  private fun noteFailOpen(
    reason: FailOpenReason,
    contentType: String,
  ) {
    when (reason) {
      FailOpenReason.NON_TEXT -> {
        if (contentTypeWarned.compareAndSet(expectedValue = false, newValue = true)) {
          // The target's, so cut and escaped, as a value from outside the agent is logged (November 26 #42)
          val shown = shownValue(contentType, SHOWN_CONTENT_TYPE_CHARS)
          logger.warn { "Skipping metric filter for /$path: content type \"$shown\" is not text" }
          onFailedOpen("a scrape's content type, $contentType, was not text")
        }
      }

      FailOpenReason.INVALID_UTF8 -> {
        if (invalidUtf8Warned.compareAndSet(expectedValue = false, newValue = true)) {
          logger.warn { "Skipping metric filter for /$path: response body is not valid UTF-8" }
          onFailedOpen(INVALID_UTF8)
        }
      }
    }
  }

  // [bytes] filtered, or null when [failsOpen] is told why they're left untouched.
  private fun outcome(
    bytes: ByteArray,
    contentType: String,
    ensureActive: () -> Unit,
    failsOpen: (FailOpenReason) -> Unit,
  ): FilterOutcome? =
    when {
      !isFilterableContentType(contentType) -> {
        failsOpen(FailOpenReason.NON_TEXT)
        null
      }

      Exposition.isProtobufContentType(contentType) -> {
        protobufOutcome(bytes, contentType, ensureActive)
      }

      else -> {
        textOutcome(bytes, ensureActive, failsOpen)
      }
    }

  private fun textOutcome(
    bytes: ByteArray,
    ensureActive: () -> Unit,
    failsOpen: (FailOpenReason) -> Unit,
  ): FilterOutcome? {
    // Lenient decodeToString() replaces each malformed byte with U+FFFD, which encodes back to 3 bytes
    // -- silently corrupting the payload, and (if the expansion outgrows what filtering removed)
    // driving bytesSaved negative, which Counter.inc() rejects with IllegalArgumentException, turning a
    // routine scrape into a 503. A strict decode sidesteps both: on malformed input it throws instead
    // of substituting, so we can detect it and pass the raw bytes through untouched.
    val decoded =
      try {
        bytes.decodeToString(throwOnInvalidSequence = true)
      } catch (expected: CharacterCodingException) {
        null
      }
    if (decoded == null) {
      failsOpen(FailOpenReason.INVALID_UTF8)
      return null
    }

    val result = filterText(decoded, ensureActive)
    // filtered.size <= raw.size is a provable invariant here: filterText only removes whole lines from
    // a successfully strict-decoded string, and re-encoding a string that came from valid UTF-8
    // reproduces the exact bytes it was decoded from -- so bytesSaved can never go negative.
    val filtered = result.text.encodeToByteArray()
    return FilterOutcome(filtered, result.text, result.linesDropped, bytes.size - filtered.size)
  }

  // A protobuf body, filtered. The Prometheus text format gives a family the name protobuf does, so the same rules keep
  // the same families in both; only a counter has another name here, an info family being typed a gauge in both.
  private fun protobufOutcome(
    bytes: ByteArray,
    contentType: String,
    ensureActive: () -> Unit,
  ): FilterOutcome {
    val filtered =
      try {
        ProtobufFamilies.filter(bytes, contentType, ensureActive) { name, isCounter ->
          keepFamily(name, if (isCounter) COUNTER_TYPE else null)
        }
      } catch (e: IOException) {
        throw IOException("the path's metric filter can't read the target's protobuf body: ${e.message}", e)
      }
    return FilterOutcome(filtered, text = null, linesDropped = null, bytesSaved = bytes.size - filtered.size)
  }

  // [text] filtered, calling [ensureActive] at each line, which throws to stop it: a regex can't be stopped, so a
  // payload of names each costly to match took as long as they added up to, past the scrape's timeout (December 4
  // audit, #17).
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

  // One filterText call's pass over [text], a line at a time: the lines it keeps, the count it drops, and the family
  // open at the current line, with its verdict.
  //
  // A HELP, TYPE, or UNIT line opens a family, and its verdict is decided once, against the family's names, which every
  // line of the family takes, so histograms and summaries stay intact. A counter's and an info family's names depend on
  // their type (see keepFamily), which only the TYPE line gives, and which can come after the family's HELP line, as it
  // does in the Prometheus text format: so the family's comment lines before its TYPE line are held, neither kept nor
  // dropped, until the TYPE line, or any other line, decides the verdict (December 16 review, #25). They're
  // consecutive, so they're held as one range of the text, however many there are.
  private inner class FilterPass(
    private val text: String,
  ) {
    private val kept = StringBuilder(text.length)
    private var linesDropped = 0
    private var family: String? = null
    private var verdict = true

    // Whether the open family's verdict is final: its TYPE line came, or a line that isn't one of its comments did
    private var decided = true

    // The open family's comment lines that came before its verdict was decided, text[heldStart, heldEnd)
    private var heldStart = 0
    private var heldEnd = 0
    private var heldLines = 0

    // Judges the line text[start, end), whose newline, if it has one, ends at [next]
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

    fun result(): FilterResult {
      settle()
      return FilterResult(kept.toString(), linesDropped)
    }

    // Keeps text[start, next) when [keep], and counts it dropped otherwise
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

    // Holds text[start, next), a comment line of the open family, until its verdict is decided
    private fun hold(
      start: Int,
      next: Int,
    ) {
      if (heldLines == 0)
        heldStart = start
      heldEnd = next
      heldLines++
    }

    // Decides the open family's verdict by its name alone, when no TYPE line has decided it: a line that isn't one of
    // its comments came first.
    private fun settle() {
      val open = family
      if (!decided && open != null)
        decide(keepFamily(open))
    }

    // Decides the open family's verdict, [keep], keeping or dropping the lines held for it.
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

    // Whether text[first, inspectEnd), a line cut to start at its first non-blank character, is a comment
    private fun isComment(
      first: Int,
      inspectEnd: Int,
    ) = first < inspectEnd && text[first] == '#'

    // Whether to keep a line that opens no family, text[first, inspectEnd) once its leading blanks are cut: a blank
    // line or another comment (e.g. "# EOF") is kept, and a sample is judged by its name.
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

    // Judges a sample line by its name, name[nameStart, nameEnd): it takes the open family's verdict when it belongs
    // to that family, and is judged on its own name otherwise, which closes the family.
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
  }

  // Whether to keep a family named [family], whose type is [type], or null when it isn't known. An empty allow list
  // allows everything; deny is evaluated after allow, so deny wins on overlap. A name longer than
  // MAX_MATCHED_NAME_LENGTH, which no real metric's is, is dropped unmatched: a regex with two wildcards takes time
  // quadratic in a name's length, and one that can't be stopped (December 4 audit, #17).
  //
  // A counter and an info family are judged by both their names, with and without their suffix (otherNameOf), since
  // the two text formats write them differently: the Prometheus text format names a counter's family
  // http_requests_total, and OpenMetrics names it http_requests, whose samples are http_requests_total. Judged by the
  // name its TYPE line wrote, a counter's family was kept or dropped by a different rule as Prometheus negotiated one
  // format or the other with the target. So a family is kept when either name is allowed, and dropped when either is
  // denied, and a rule written in either spelling matches it in both formats. The other name is held to the length
  // limit on its own: one past it is left unmatched, and the family judged by the name its line wrote.
  private fun keepFamily(
    family: String,
    type: String? = null,
  ): Boolean {
    if (family.length > MAX_MATCHED_NAME_LENGTH)
      return false
    val other = otherNameOf(family, type)?.takeIf { it.length <= MAX_MATCHED_NAME_LENGTH }
    return (allow.isEmpty() || allow.matchesEither(family, other)) && !deny.matchesEither(family, other)
  }

  companion object {
    /** The longest metric name the filter's regexes are matched against; a longer one is dropped. */
    internal const val MAX_MATCHED_NAME_LENGTH = 1024

    /**
     * Compiles [allow] and [deny] into a filter, or returns `null` when both are empty so that
     * "no filter" stays a distinct state rather than an identity transform.
     *
     * @param path the config path these rules belong to, used only in the messages of what this throws
     * @param allowedQueryParams the only query parameters a scrape may send the path's target, or null for any (see
     *   [QueryFilter])
     * @param onFailedOpen told why, once per cause, when the filter first lets a scrape through unfiltered: the agent
     *   dashboard's activity feed
     * @throws IllegalArgumentException if any pattern fails to compile, or [allowedQueryParams] is given with no rule
     */
    fun createOrNull(
      allow: List<String>,
      deny: List<String>,
      path: String,
      allowedQueryParams: List<String>? = null,
      onFailedOpen: (String) -> Unit = {},
    ): MetricFilter? {
      if (allow.isEmpty() && deny.isEmpty()) {
        // Only a filter limits the query, so with no rule the list would do nothing.
        require(allowedQueryParams == null) {
          "The agent.filters entry for path /$path has allowedQueryParams, but no metric name to allow or deny"
        }
        return null
      }
      return MetricFilter(
        path = path,
        allow = allow.map { compile(it, path) },
        deny = deny.map { compile(it, path) },
        queryFilter = QueryFilter(allowedQueryParams?.toSet()),
        onFailedOpen = onFailedOpen,
      )
    }

    private const val INVALID_UTF8 = "a scrape's body was not valid UTF-8"

    // How much of a content type the warning shows, enough for any the exposition formats use
    private const val SHOWN_CONTENT_TYPE_CHARS = 256

    private fun compile(
      pattern: String,
      path: String,
    ): Regex =
      runCatching { Regex(pattern) }
        .getOrElse {
          throw IllegalArgumentException("Invalid metric filter regex \"$pattern\" for path /$path", it)
        }

    /**
     * Whether a filter reads a payload of [contentType]: the text formats, blank among them, line by line, and protobuf
     * by family (see [ProtobufFamilies]). Anything else (an HTML error body) is passed through untouched, so a
     * misconfigured filter can never corrupt a payload, and a filtered path's target is asked for nothing else.
     */
    internal fun isFilterableContentType(contentType: String): Boolean =
      Exposition.isTextContentType(contentType) || Exposition.isProtobufContentType(contentType)

    // The name of a sample line that starts at text[start] with a quoted name, such as {"a.b",job="x"} 1, or null for
    // a line with a plain name. Prometheus 3 writes a name outside the legacy character set this way. The text format
    // allows blanks before it in the braces, as before a label: { "a.b", job="x" } 1 was judged by the name "".
    private fun quotedSampleName(
      text: String,
      start: Int,
      end: Int,
    ): String? {
      if (text[start] != '{')
        return null
      val quote = Exposition.firstNonBlank(text, start + 1, end)
      return if (quote < end && text[quote] == '"') Exposition.unquote(text, quote, end) else null
    }

    // Metric name is everything before the first '{' or whitespace, so label values -- which may
    // contain '}' or '#' -- can never influence matching. Returns the exclusive end index of the name
    // within text rather than the name itself: on the hot path the name is only ever compared, and the
    // comparison can run against the original string.
    private fun sampleNameEnd(
      text: String,
      start: Int,
      end: Int,
    ): Int {
      for (i in start until end) {
        val c = text[i]
        if (c == '{' || c == ' ' || c == '\t') return i
      }
      return end
    }

    // The suffix one of a family of [type]'s two names has: a counter's _total, and an info family's _info; null for a
    // family of another type, or one whose type isn't known, which has one name.
    private fun suffixOf(type: String?): String? =
      when (type) {
        COUNTER_TYPE -> "_total"
        INFO_TYPE -> "_info"
        else -> null
      }

    // The other name of the family of [type] named [family], as the other of the two text formats writes it: with its
    // suffix, or without it when [family] has it; null for a family with one name.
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

    private const val COUNTER_TYPE = "counter"
    private const val INFO_TYPE = "info"

    // Whether any of these regexes matches [name], or [other] when there is one
    private fun List<Regex>.matchesEither(
      name: String,
      other: String?,
    ): Boolean = any { it.matches(name) || (other != null && it.matches(other)) }

    // Suffixes a histogram, summary, or OpenMetrics counter family appends to its family name.
    private val FAMILY_SUFFIXES: Set<String> =
      ["_bucket", "_sum", "_count", "_created", "_total", "_gsum", "_gcount", "_info"]

    // Whether the metric name at text[start, nameEnd) is the exact family name, or the family plus one
    // of its recognized suffixes. Deliberately NOT a startsWith() test: that would fold
    // "http_requests_total" into an unrelated "http_requests" family, and fold a standalone
    // "items_count" counter into family "items". Compared in place so the overwhelmingly common case --
    // a sample line belonging to the open family -- allocates nothing.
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

    private val logger = logger {}
  }
}

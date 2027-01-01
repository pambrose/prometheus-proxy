@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent.filter

import ch.qos.logback.classic.Level
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.spyk
import io.mockk.verify
import io.prometheus.common.captureLogs
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPOutputStream

class MetricFilterTest : StringSpec() {
  private fun filter(
    allow: List<String> = [],
    deny: List<String> = [],
  ) = MetricFilter.createOrNull(allow, deny, "test_path").shouldNotBeNull()

  init {
    // The agent dashboard's activity feed is told once per cause, as the log's WARN is, since a target that answers in
    // HTML would otherwise say so on every scrape.
    "a filter that lets a scrape through unfiltered should say why once per cause" {
      val reasons = mutableListOf<String>()
      val filter =
        MetricFilter.createOrNull([], ["go_.*"], "test_path") { reasons += it }.shouldNotBeNull()
      repeat(2) { filter.filterBytes("up 1\n".encodeToByteArray(), "text/html") }

      reasons shouldBe ["a scrape's content type, text/html, was not text"]
    }

    // The warning and the activity feed hear of each reason once; agent_filter_fail_open_total counts every scrape.
    "every scrape the filter lets through unfiltered should be reported with why" {
      val filter = filter(deny = ["noise"])
      val reasons = mutableListOf<FailOpenReason>()

      repeat(2) {
        filter.filterBytes("up 1\n".encodeToByteArray(), "text/html") { reasons += it }
      }
      filter.filterBytes(NOT_UTF8, "text/plain") { reasons += it }
      filter.filterBytes("up 1\n".encodeToByteArray(), "text/plain") { reasons += it }

      reasons shouldBe [FailOpenReason.NON_TEXT, FailOpenReason.NON_TEXT]
    }

    // The proxy reads a body it's sent as UTF-8, with U+FFFD in place of what isn't, and that's what Prometheus gets,
    // so a path's rules hold for such a body too: every family is kept or dropped as in the text Prometheus gets.
    "a text body that isn't valid UTF-8 should be filtered as the proxy decodes it" {
      val body =
        """
          # TYPE kept gauge
          kept{city="Zürich"} 1
          # TYPE secret_a gauge
          secret_a{city="Zürich"} 2

        """.trimIndent().toByteArray(Charsets.ISO_8859_1)
      val decoded = "# TYPE kept gauge\nkept{city=\"Z\uFFFDrich\"} 1\n"

      [filter(deny = ["secret_.*"]), filter(allow = ["kept"])].forEach { filter ->
        val outcome = filter.filterBytes(body, "text/plain").shouldNotBeNull()

        outcome.text shouldBe decoded
        outcome.bytes shouldBe decoded.encodeToByteArray()
        outcome.linesDropped shouldBe 2
        outcome.bytesSaved shouldBe body.size - decoded.encodeToByteArray().size
        filter.failedOpen.shouldBeNull()
      }
      // A name that isn't valid UTF-8 is matched as Prometheus gets it
      filter(deny = ["Z.rich"]).filterBytes("Zürich 1\nup 1\n".toByteArray(Charsets.ISO_8859_1), "")
        .shouldNotBeNull().text shouldBe "up 1\n"
    }

    // U+FFFD takes 3 bytes in place of 1, so a body can come out larger than it went in. The counts only go up, and a
    // counter given a number below zero throws, which would fail the scrape.
    "a body that grows as it's decoded should save no bytes, not fewer than none" {
      val filter = filter(deny = ["noise"])
      val outcome = filter.filterBytes(NOT_UTF8, "text/plain").shouldNotBeNull()

      outcome.bytes.size shouldBeGreaterThan NOT_UTF8.size
      outcome.bytesSaved shouldBe 0
      filter.bytesSaved shouldBe 0L
    }

    // An allow list would drop every line of one, and leave the path up with no metrics and no word of why. Text can
    // hold any other byte, so nothing else is refused.
    "a gzipped body that came as text should be refused, which Prometheus can't read either" {
      val gzipped =
        ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write("kept 1\n".encodeToByteArray()) } }
          .toByteArray()

      for (filter in [filter(allow = ["kept"]), filter(deny = ["secret"])]) {
        shouldThrow<IOException> { filter.filterBytes(gzipped, "text/plain") }.message shouldBe
          "the path's metric filter can't read the target's body: it's gzipped, which its headers don't say"
        shouldThrow<IOException> { filter.previewBytes(gzipped, "text/plain") }
        filter.filterBytes(byteArrayOf(0x1f) + NOT_UTF8, "text/plain").shouldNotBeNull()
      }
    }

    "a body that isn't valid UTF-8 should be logged once, and not told to the activity feed" {
      val reasons = mutableListOf<String>()
      val filter =
        MetricFilter.createOrNull([], ["go_.*"], "test_path") { reasons += it }.shouldNotBeNull()

      val logs =
        captureLogs("io.prometheus.agent.filter") {
          repeat(2) { filter.filterBytes(NOT_UTF8, "text/plain") }
        }

      logs.map { it.level } shouldBe [Level.WARN]
      logs.single().formattedMessage shouldContain "The body scraped for /test_path is not valid UTF-8"
      reasons.shouldBeEmpty()
    }

    // For the agent's dashboard, which shows a path's filter's effect whether or not the agent's metrics are on.
    "a filter should count what it has dropped across scrapes, and say when it let one through unfiltered" {
      val filter = filter(deny = ["noise"])
      val payload = "# TYPE noise counter\nnoise 1\nkept 2\n".encodeToByteArray()

      filter.allowPatterns.shouldBeEmpty()
      filter.denyPatterns shouldBe ["noise"]
      repeat(2) { filter.filterBytes(payload, "text/plain") }
      filter.linesDropped shouldBe 4
      filter.bytesSaved shouldBe 2L * (payload.size - "kept 2\n".length)
      filter.failedOpen.shouldBeNull()

      filter.filterBytes(payload, "text/html").shouldBeNull()
      filter.failedOpen shouldBe "a scrape's content type was not text"
      // A scrape let through unfiltered counts nothing.
      filter.linesDropped shouldBe 4
    }

    // A dashboard's Scrape now previews the filter, and leaves no trace in what the agent reports. A preview the filter
    // let through unfiltered marked the filter failed open for good, logged the WARN, told the activity feed, and so
    // kept the first scrape of Prometheus's that failed open from logging or telling it.
    "a preview the filter lets through unfiltered should leave no trace" {
      val reasons = mutableListOf<String>()
      val filter =
        MetricFilter.createOrNull([], ["go_.*"], "test_path") { reasons += it }.shouldNotBeNull()

      val previewLogs =
        captureLogs("io.prometheus.agent.filter") {
          filter.previewBytes("up 1\n".encodeToByteArray(), "text/html").shouldBeNull()
          filter.previewBytes(NOT_UTF8, "text/plain").shouldNotBeNull()
        }

      previewLogs.shouldBeEmpty()
      reasons.shouldBeEmpty()
      filter.failedOpen.shouldBeNull()

      val scrapeLogs =
        captureLogs("io.prometheus.agent.filter") {
          filter.filterBytes("up 1\n".encodeToByteArray(), "text/html").shouldBeNull()
        }

      scrapeLogs.map { it.level } shouldBe [Level.WARN]
      reasons shouldBe ["a scrape's content type, text/html, was not text"]
      filter.failedOpen shouldBe "a scrape's content type was not text"
    }

    // November 26 #42: the content type is the target's, so the warning shows it cut and escaped, as a value from
    // outside the agent is logged; whole and raw, a target could write terminal escapes, forged lines, or pages into
    // the log.
    "the warning for a content type that isn't text should show it cut and escaped" {
      val filter = filter(deny = ["noise"])

      val logs =
        captureLogs("io.prometheus.agent.filter") {
          filter.filterBytes("up 1\n".encodeToByteArray(), "application/x\r\nforged: line" + "x".repeat(5000))
        }

      val message = logs.single().formattedMessage
      message shouldContain """content type "application/x\r\nforged: line"""
      message shouldContain """..." is not text"""
      message shouldNotContain "\r"
      message.length shouldBeLessThan 400
    }

    // Prometheus 3 offers escaping=allow-utf-8, which the agent passes on, so a target can write a name outside the
    // legacy character set quoted: `# TYPE "a.b" counter`, and `{"a.b",job="x"} 1` with the name as the first thing in
    // the braces. The filter kept the quotes in the family name and read the sample name as "", so an allow list
    // dropped the allowed family and a deny list couldn't drop it.
    "an allow list should keep a family with a quoted name" {
      val payload =
        """
        # HELP "a.b" A dotted counter.
        # TYPE "a.b" counter
        {"a.b",job="x"} 1
        # HELP other Other.
        # TYPE other counter
        other 2
        """.trimIndent() + "\n"

      val result = filter(allow = ["a\\.b"]).filterText(payload)

      result.text shouldBe
        """
        # HELP "a.b" A dotted counter.
        # TYPE "a.b" counter
        {"a.b",job="x"} 1
        """.trimIndent() + "\n"
      result.linesDropped shouldBe 3
    }

    "a deny list should drop a family with a quoted name" {
      val payload =
        """
        # TYPE "a.b" counter
        {"a.b"} 1
        other 2
        """.trimIndent() + "\n"

      filter(deny = ["a\\.b"]).filterText(payload).text shouldBe "other 2\n"
    }

    "a quoted histogram name's suffixed samples should belong to its family" {
      val payload =
        """
        # TYPE "req.seconds" histogram
        {"req.seconds_bucket",le="1"} 3
        {"req.seconds_sum"} 0.5
        {"req.seconds_count"} 3
        up 1
        """.trimIndent() + "\n"

      filter(deny = ["req\\.seconds"]).filterText(payload).text shouldBe "up 1\n"
    }

    "a quoted name should be unescaped before it is matched" {
      val payload =
        """
        # TYPE "say \"hi\"" gauge
        {"say \"hi\""} 1
        up 1
        """.trimIndent() + "\n"

      filter(deny = ["""say "hi""""]).filterText(payload).text shouldBe "up 1\n"
    }

    // The text format allows blanks inside the braces, before a quoted name as before a label. After `{ ` the sample
    // was judged by the name "", so an allow list dropped it and a deny list kept it.
    "a quoted name after blanks in the braces should be judged by that name" {
      val spaced = """{ "a.b", job="x" } 1"""
      val tabbed = "{\t\"a.b\"} 2"
      val payload = "$spaced\n$tabbed\nother 3\n"

      filter(allow = ["a\\.b"]).filterText(payload).text shouldBe "$spaced\n$tabbed\n"
      filter(deny = ["a\\.b"]).filterText(payload).text shouldBe "other 3\n"
    }

    // The text format allows blanks before a line's first token. A sample line indented that way was judged by the
    // name before its first blank, "", and an indented comment wasn't seen as one.
    "a line with leading blanks should be judged by its name" {
      val payload = "  # TYPE go_goroutines gauge\n  go_goroutines 12\n\tup 1\n"

      filter(deny = ["go_goroutines"]).filterText(payload).text shouldBe "\tup 1\n"
    }

    // A regex with two wildcards takes time quadratic in a name's length, and can't be stopped (December 4 audit, #17).
    "a metric name longer than any real one should be dropped unmatched" {
      val longest = "a".repeat(MetricFilter.MAX_MATCHED_NAME_LENGTH)
      val tooLong = "a".repeat(MetricFilter.MAX_MATCHED_NAME_LENGTH + 1)
      val payload = "$longest 1\n# TYPE $tooLong gauge\n$tooLong 2\nup 3\n"

      filter(deny = ["nothing"]).filterText(payload).text shouldBe "$longest 1\nup 3\n"
    }

    // A counter's other name, with or without its _total, is held to the limit on its own: past it, the family is
    // judged by the name its TYPE line wrote when that one is within it, and dropped unmatched otherwise.
    "a counter whose name is within the limit should be matched though its other name isn't" {
      val name = "a".repeat(MetricFilter.MAX_MATCHED_NAME_LENGTH - 2)
      val openMetrics = "# TYPE $name counter\n${name}_total 1\n"
      val textFormat = "# TYPE ${name}_total counter\n${name}_total 1\n"

      filter(allow = ["a+"]).filterText(openMetrics + UP).text shouldBe openMetrics
      filter(allow = ["a+"]).filterText(textFormat + UP).text shouldBe ""
    }

    // The scrape's timeout stops a payload of names each costly to match, which added up past it.
    "the filter should stop at the line where it's told to" {
      var lines = 0

      shouldThrow<CancellationException> {
        filter(deny = ["go_.*"]).filterText("a 1\nb 2\nc 3\n") {
          if (++lines == 2) throw CancellationException("timed out")
        }
      }

      lines shouldBe 2
    }

    "createOrNull should return null when both lists are empty" {
      MetricFilter.createOrNull([], [], "test_path").shouldBeNull()
    }

    "createOrNull should return a filter when only deny is populated" {
      MetricFilter.createOrNull([], ["go_.*"], "test_path").shouldNotBeNull()
    }

    "createOrNull should reject an invalid regex naming the path and pattern" {
      val e = shouldThrow<IllegalArgumentException> {
        MetricFilter.createOrNull([], ["go_(("], "test_path")
      }
      e.message.shouldNotBeNull() shouldContain "go_(("
      e.message.shouldNotBeNull() shouldContain "test_path"
    }

    "deny should drop a matching sample line" {
      val result = filter(deny = ["go_goroutines"]).filterText("go_goroutines 12\nup 1\n")
      result.text shouldBe "up 1\n"
      result.linesDropped shouldBe 1
    }

    "regexes should be fully anchored" {
      // "go_" must NOT match "go_goroutines" -- anchored semantics, matching Prometheus.
      filter(deny = ["go_"]).filterText("go_goroutines 12\n").text shouldBe "go_goroutines 12\n"
      filter(deny = ["go_.*"]).filterText("go_goroutines 12\n").text shouldBe ""
    }

    "an empty allow list should allow everything" {
      val result = filter(deny = ["nope"]).filterText("up 1\nfoo 2\n")
      result.text shouldBe "up 1\nfoo 2\n"
      result.linesDropped shouldBe 0
    }

    "a populated allow list should drop non-matching lines" {
      val result = filter(allow = ["up"]).filterText("up 1\nfoo 2\n")
      result.text shouldBe "up 1\n"
      result.linesDropped shouldBe 1
    }

    "deny should win over allow on overlap" {
      val result = filter(allow = ["up"], deny = ["up"]).filterText("up 1\n")
      result.text shouldBe ""
      result.linesDropped shouldBe 1
    }

    "label values should not influence name extraction" {
      // The '}' and '#' inside the label value must not confuse the parser.
      val line = """http_requests{path="/a}b#c",method="GET"} 5"""
      filter(deny = ["http_requests"]).filterText("$line\n").text shouldBe ""
      filter(deny = ["nomatch"]).filterText("$line\n").text shouldBe "$line\n"
    }

    "blank lines and unrecognized comments should pass through" {
      val text = "# EOF\n\nup 1\n"
      filter(deny = ["nomatch"]).filterText(text).text shouldBe text
    }

    "an empty payload should be returned unchanged" {
      val result = filter(deny = ["go_.*"]).filterText("")
      result.text shouldBe ""
      result.linesDropped shouldBe 0
    }

    "a payload with no trailing newline should not gain one" {
      filter(deny = ["nomatch"]).filterText("up 1").text shouldBe "up 1"
    }

    "CRLF line endings should be preserved on kept lines" {
      val result = filter(deny = ["go_.*"]).filterText("go_goroutines 12\r\nup 1\r\n")
      result.text shouldBe "up 1\r\n"
    }

    "a denied family should drop its HELP and TYPE lines with it" {
      val text =
        """
        # HELP go_goroutines Number of goroutines
        # TYPE go_goroutines gauge
        go_goroutines 12
        up 1
        """.trimIndent() + "\n"
      val result = filter(deny = ["go_.*"]).filterText(text)
      result.text shouldBe "up 1\n"
      result.linesDropped shouldBe 3
    }

    "an allow list should keep a whole histogram family" {
      val text =
        """
        # HELP http_req_duration_seconds Request duration
        # TYPE http_req_duration_seconds histogram
        http_req_duration_seconds_bucket{le="0.1"} 5
        http_req_duration_seconds_bucket{le="+Inf"} 9
        http_req_duration_seconds_sum 3.2
        http_req_duration_seconds_count 9
        go_goroutines 12
        """.trimIndent() + "\n"
      val result = filter(allow = ["http_req_duration_seconds"]).filterText(text)
      result.text shouldContain "http_req_duration_seconds_bucket{le=\"0.1\"} 5"
      result.text shouldContain "http_req_duration_seconds_sum 3.2"
      result.text shouldContain "http_req_duration_seconds_count 9"
      result.text shouldNotContain "go_goroutines"
      result.linesDropped shouldBe 1
    }

    "a denied family should drop every suffixed series" {
      val text =
        """
        # TYPE http_req_duration_seconds histogram
        http_req_duration_seconds_bucket{le="+Inf"} 9
        http_req_duration_seconds_sum 3.2
        http_req_duration_seconds_count 9
        up 1
        """.trimIndent() + "\n"
      filter(deny = ["http_.*"]).filterText(text).text shouldBe "up 1\n"
    }

    "an OpenMetrics counter family should keep its _total and _created series" {
      val text =
        """
        # TYPE requests counter
        requests_total 7
        requests_created 1.6e9
        """.trimIndent() + "\n"
      filter(allow = ["requests"]).filterText(text).text shouldBe text
    }

    // The Prometheus text format names a counter's family http_requests_total, and OpenMetrics, which Prometheus asks
    // for first by default, names it http_requests, with samples http_requests_total. Judged by the name its TYPE line
    // wrote, a rule written from what curl shows dropped the counter from every scrape Prometheus made in OpenMetrics
    // (an allow rule) or kept it there (a deny rule), and a rule written without _total did the reverse in the text
    // format. Each format's lines come in the order its writers write them: the Go client writes HELP first in both.
    "a rule should match a counter in either format, written with either of its names" {
      for (rule in ["http_requests_total", "http_requests"]) {
        COUNTERS.forEach { (format, counter) ->
          withClue("$rule, $format") {
            filter(allow = [rule]).filterText(counter + UP).text shouldBe counter
            filter(deny = [rule]).filterText(counter + UP).text shouldBe UP
          }
        }
      }
    }

    "a counter's HELP line before its TYPE line should be kept or dropped with the rest of its family" {
      val counter = COUNTERS.getValue("the text format")
      filter(deny = ["http_requests"]).filterText(counter + UP).linesDropped shouldBe 3
      filter(allow = ["http_requests"]).filterText(counter + UP).linesDropped shouldBe 2
    }

    // A family's rules are matched at the line that decides it, once for each of its names: a regex can't be stopped,
    // so each match a payload's families repeat costs the scrape's time. Matched at a counter's HELP line by its name,
    // and again at its TYPE line by both, a text-format counter took three of each rule's matches.
    "a family's rules should be matched once for each of its names, however many comment lines it has" {
      // The filter's one rule, spied on to count its matches
      val rule = spyk(Regex("nothing"))
      val filter =
        filter(deny = ["nothing"]).also { filter ->
          MetricFilter::class.java.getDeclaredField("deny").apply {
            isAccessible = true
          }.set(filter, listOf(rule))
        }

      filter.filterText(COUNTERS.getValue("the text format"))
      filter.filterText("# HELP up Up.\n# UNIT up seconds\n# TYPE up gauge\nup 1\n")
      filter.filterText("# HELP foo Foo.\nfoo 1\n")

      // A counter's two names, a gauge's one, and the one of a family with no TYPE line
      verify(exactly = 4) { rule.matches(any()) }
    }

    // OpenMetrics names an info family without its _info, as `# TYPE build info`, with samples build_info, which the
    // text format writes as a gauge named build_info.
    "a rule naming an info metric with its _info should match it in either format" {
      val text = "# HELP build_info Build.\n# TYPE build_info gauge\nbuild_info{version=\"1\"} 1\n"
      val openMetrics = "# TYPE build info\n# HELP build Build.\nbuild_info{version=\"1\"} 1\n"

      for (info in [text, openMetrics]) {
        filter(allow = ["build_info"]).filterText(info + UP).text shouldBe info
        filter(deny = ["build_info"]).filterText(info + UP).text shouldBe UP
      }
      filter(allow = ["build"]).filterText(openMetrics + UP).text shouldBe openMetrics
    }

    // A family's comment lines wait for its TYPE line, which may never come; whatever ends them decides them.
    "a family's HELP line with no TYPE line should be judged by its name" {
      filter(deny = ["foo"]).filterText("# HELP foo Foo.\nfoo 1\nup 1\n").text shouldBe "up 1\n"
      filter(allow = ["foo"]).filterText("# HELP foo Foo.\n# UNIT foo seconds").text shouldBe
        "# HELP foo Foo.\n# UNIT foo seconds"
      filter(deny = ["foo"]).filterText("up 1\n# HELP foo Foo.").text shouldBe "up 1\n"
    }

    "a series outside the open family should close it and be judged literally" {
      val text =
        """
        # TYPE items histogram
        items_sum 3
        items_count 9
        unrelated_metric 1
        """.trimIndent() + "\n"
      // "unrelated_metric" does not belong to family "items", so the deny rule applies to it directly.
      val result = filter(deny = ["unrelated_metric"]).filterText(text)
      result.text shouldContain "items_sum 3"
      result.text shouldNotContain "unrelated_metric"
      result.linesDropped shouldBe 1
    }

    "a sample line with no open family should be judged literally" {
      // No TYPE line, so each line stands alone -- the documented fallback.
      val text = "foo_bucket{le=\"1\"} 2\nfoo_sum 3\n"
      val result = filter(allow = ["foo"]).filterText(text)
      result.text shouldBe ""
      result.linesDropped shouldBe 2
    }

    "a standalone counter named with a family suffix should not be mis-filed" {
      // Without an open "items" family, items_count is judged on its own full name.
      val result = filter(deny = ["items"]).filterText("items_count 42\n")
      result.text shouldBe "items_count 42\n"
      result.linesDropped shouldBe 0
    }

    "a denied family followed by an allowed family should not poison the second family's verdict" {
      // Regression guard: the verdict must be recomputed whenever a HELP/TYPE line opens a new family,
      // whatever the previous verdict. A sticky-false bug (only recompute when currentVerdict is already
      // true) would leave "up" denied here even though nothing denies it.
      val text =
        """
        # HELP go_goroutines Number of goroutines
        # TYPE go_goroutines gauge
        go_goroutines 12
        # HELP up Whether the target is healthy
        # TYPE up gauge
        up 1
        """.trimIndent() + "\n"
      val result = filter(deny = ["go_.*"]).filterText(text)
      result.text shouldContain "# HELP up Whether the target is healthy"
      result.text shouldContain "# TYPE up gauge"
      result.text shouldContain "up 1"
      result.text shouldNotContain "go_goroutines"
      result.linesDropped shouldBe 3
    }

    "a summary family should be kept or dropped as a whole, including its bare-name quantile samples" {
      val text =
        """
        # HELP x A summary
        # TYPE x summary
        x{quantile="0.5"} 10
        x_sum 100
        x_count 12
        """.trimIndent() + "\n"
      filter(allow = ["x"]).filterText(text).text shouldBe text
      filter(deny = ["x"]).filterText(text).text shouldBe ""
    }

    "a denied OpenMetrics family should drop its UNIT line too" {
      val text =
        """
        # HELP requests_seconds Request latency
        # TYPE requests_seconds summary
        # UNIT requests_seconds seconds
        requests_seconds_sum 3.2
        requests_seconds_count 9
        """.trimIndent() + "\n"
      val result = filter(deny = ["requests_seconds"]).filterText(text)
      result.text shouldBe ""
      result.linesDropped shouldBe 5
    }
  }

  private companion object {
    // A counter as each format writes it: the Prometheus Java client's text format, its OpenMetrics, which writes TYPE
    // first, and the Go client's OpenMetrics, which writes HELP first.
    val COUNTERS =
      mapOf(
        "the text format" to
          """
          # HELP http_requests_total Requests served.
          # TYPE http_requests_total counter
          http_requests_total{method="GET"} 3.0
          """.trimIndent() + "\n",
        "OpenMetrics" to
          """
          # TYPE http_requests counter
          # HELP http_requests Requests served.
          http_requests_total{method="GET"} 3.0
          http_requests_created{method="GET"} 1.7E9
          """.trimIndent() + "\n",
        "OpenMetrics, HELP first" to
          """
          # HELP http_requests Requests served.
          # TYPE http_requests counter
          http_requests_total{method="GET"} 3
          """.trimIndent() + "\n",
      )

    const val UP = "# TYPE up gauge\nup 1\n"

    // A byte that begins a two-byte character, and one that can't end it
    val NOT_UTF8 = byteArrayOf(0xC3.toByte(), 0x28)
  }
}

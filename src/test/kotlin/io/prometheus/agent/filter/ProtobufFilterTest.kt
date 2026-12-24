@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent.filter

import com.google.protobuf.CodedOutputStream
import com.google.protobuf.UnknownFieldSet
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.prometheus.metrics.core.metrics.Counter
import io.prometheus.metrics.core.metrics.Gauge
import io.prometheus.metrics.core.metrics.Histogram
import io.prometheus.metrics.core.metrics.Info
import io.prometheus.metrics.core.metrics.StateSet
import io.prometheus.metrics.core.metrics.Summary
import io.prometheus.metrics.expositionformats.ExpositionFormatWriter
import io.prometheus.metrics.expositionformats.PrometheusProtobufWriter
import io.prometheus.metrics.expositionformats.PrometheusTextFormatWriter
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.metrics.model.snapshots.ClassicHistogramBuckets
import io.prometheus.metrics.model.snapshots.HistogramSnapshot
import io.prometheus.metrics.model.snapshots.HistogramSnapshot.HistogramDataPointSnapshot
import io.prometheus.metrics.model.snapshots.MetricSnapshots
import io.prometheus.metrics.model.snapshots.SummarySnapshot
import io.prometheus.metrics.model.snapshots.SummarySnapshot.SummaryDataPointSnapshot
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * [MetricFilter] on a body in Prometheus's protobuf format, the only one it reads native histograms in. The bodies come
 * from the Prometheus Java client's writer, or are written field by field where it can't write one, and are read back
 * with protobuf's own [UnknownFieldSet], not the filter's reader.
 */
class ProtobufFilterTest : StringSpec() {
  private fun filter(
    allow: List<String> = [],
    deny: List<String> = [],
  ) = MetricFilter.createOrNull(allow, deny, "test_path").shouldNotBeNull()

  init {
    // A path moves from text to protobuf when its scrape job turns native histograms on, with the same filter. The
    // expected names are spelled out, so the two formats can't agree by both being wrong.
    "a filter should keep and drop the same families in protobuf as in the Prometheus text format" {
      val registry = registryOfEveryKind()
      val text = registry.written(PrometheusTextFormatWriter.create())
      val protobuf = registry.written(PrometheusProtobufWriter())
      val seconds = ["classic_seconds", "native_seconds", "summary_seconds"]
      val others = ["build_info", "feature_flags", "http_requests_total", "queue_depth"]
      val every = (seconds + others).sorted()

      [
        filter(deny = ["http_requests"]) to every - "http_requests_total",
        filter(deny = ["http_requests_total"]) to every - "http_requests_total",
        filter(allow = ["http_requests"]) to ["http_requests_total"],
        filter(allow = [".*_seconds"]) to seconds,
        filter(allow = [".*_seconds"], deny = ["native_.*"]) to seconds - "native_seconds",
        filter(deny = ["build_info"]) to every - "build_info",
        // Both formats type an info metric as a gauge, which has one name.
        filter(deny = ["build"]) to every,
        filter(allow = ["nothing"]) to [],
      ].forEach { (filter, expected) ->
        withClue("allow ${filter.allowPatterns}, deny ${filter.denyPatterns}") {
          val keptText = filter.filterBytes(text, PrometheusTextFormatWriter.CONTENT_TYPE).shouldNotBeNull()
          val keptProtobuf = filter.filterBytes(protobuf, PROTOBUF).shouldNotBeNull()

          textNames(keptText.text) shouldBe expected
          protobufNames(keptProtobuf.bytes) shouldBe expected
        }
      }
    }

    // Copied, not decoded and encoded again: a field the agent doesn't know reaches Prometheus as the target wrote it.
    "a kept family should be the target's bytes" {
      val first = family(name("first"), type(GAUGE), unknown())
      val denied = family(name("denied"), type(GAUGE))
      val last = family(unknown(), name("last"), type(HISTOGRAM))
      val filter = filter(deny = ["denied"])

      val outcome = filter.filterBytes(first + denied + last, PROTOBUF).shouldNotBeNull()

      outcome.bytes shouldBe first + last
      outcome.bytesSaved shouldBe denied.size
      outcome.text shouldBe ""
      outcome.linesDropped.shouldBeNull()
      filter.bytesSaved shouldBe denied.size.toLong()
      filter.linesDropped shouldBe 0L
      filter.failedOpen.shouldBeNull()
    }

    "a run of dropped families should go wherever it is in the body" {
      val a = family(name("a"), type(GAUGE))
      val b = family(name("b"), type(GAUGE))
      val c = family(name("c"), type(GAUGE))
      val d = family(name("d"), type(GAUGE))

      [
        "a|b" to c + d,
        "b|c" to a + d,
        "c|d" to a + b,
        "a|d" to b + c,
        "a|c" to b + d,
      ].forEach { (deny, expected) ->
        withClue(deny) {
          filter(deny = [deny]).filterBytes(a + b + c + d, PROTOBUF).shouldNotBeNull().bytes shouldBe expected
        }
      }
    }

    "a filter that drops nothing should give back the same bytes, and one that drops everything none" {
      val body = family(name("up"), type(GAUGE)) + family(name("down"), type(GAUGE))

      filter(deny = ["other"]).filterBytes(body, PROTOBUF).shouldNotBeNull().apply {
        bytes shouldBeSameInstanceAs body
        bytesSaved shouldBe 0
      }
      filter(allow = ["other"]).filterBytes(body, PROTOBUF).shouldNotBeNull().apply {
        bytes.size shouldBe 0
        bytesSaved shouldBe body.size
      }
      filter(deny = ["other"]).filterBytes(byteArrayOf(), PROTOBUF).shouldNotBeNull().bytesSaved shouldBe 0
    }

    // A counter is the type's zero, which a writer in proto3 leaves out.
    "a family with no type should be judged as a counter" {
      val untyped = family(name("jobs_total"))
      val counter = family(name("jobs_total"), type(COUNTER))
      val gauge = family(name("jobs_total"), type(GAUGE))

      [untyped to 0, counter to 0, gauge to gauge.size].forEach { (body, size) ->
        filter(deny = ["jobs"]).filterBytes(body, PROTOBUF).shouldNotBeNull().bytes.size shouldBe size
      }
    }

    "a family's fields should be read in any order, the last of a repeated one winning" {
      val filter = filter(deny = ["jobs"])

      filter.filterBytes(family(unknown(), type(COUNTER), name("jobs_total")), PROTOBUF)
        .shouldNotBeNull().bytes.size shouldBe 0
      filter.filterBytes(family(name("up"), type(GAUGE), name("jobs")), PROTOBUF)
        .shouldNotBeNull().bytes.size shouldBe 0
      val renamed = family(name("jobs"), name("up"), type(GAUGE))
      filter.filterBytes(renamed, PROTOBUF).shouldNotBeNull().bytes shouldBe renamed
    }

    // As in text: a regex takes time quadratic in a long name, and can't be stopped.
    "a name past the length limit should be dropped unmatched" {
      val longest = family(name("a".repeat(MAX_NAME_LENGTH)), type(GAUGE))
      val tooLong = family(name("a".repeat(MAX_NAME_LENGTH + 1)), type(GAUGE))

      filter(deny = ["other"]).filterBytes(longest + tooLong, PROTOBUF).shouldNotBeNull().bytes shouldBe longest
    }

    // Let through, a body the filter can't read would carry its denied families to Prometheus, or to whoever asked for
    // it in a form Prometheus never does.
    "a protobuf body the filter can't read should throw, not pass through" {
      val good = family(name("up"), type(GAUGE))
      val badName = byteArrayOf(0x61, 0xC3.toByte(), 0x28)

      [
        "a length past the body's end" to good + byteArrayOf(100),
        "a negative length" to good + ByteArray(9) { -1 } + byteArrayOf(1),
        "a body cut inside a family" to good + good.copyOf(good.size - 1),
        "a body cut inside a length" to good + byteArrayOf(-1),
        "a field past its family's end" to byteArrayOf(3, NAME_TAG, 100, 0x61),
        "metrics with no name" to family(type(GAUGE), metric()),
        "metrics with an empty name" to family(name(""), type(GAUGE), metric()),
        "a name that isn't UTF-8" to family(field { writeByteArray(NAME, badName) }),
        "a group's end with no start" to family(name("up"), field { writeTag(UNKNOWN, WIRE_END_GROUP) }),
        "text" to "# TYPE up gauge\nup 1\n".encodeToByteArray(),
      ].forEach { (what, body) -> withClue(what) { shouldFailToFilter(body, PROTOBUF) } }
    }

    // The Prometheus Java client writes one for a summary with nothing in it, and Prometheus skips it: failing on it
    // would fail every scrape of a target that scrapes fine unfiltered.
    "a family with no name and no metrics should be dropped, not fail the scrape" {
      val summary =
        SummarySnapshot.builder().name("empty_seconds").dataPoint(SummaryDataPointSnapshot.builder().build()).build()
      val written = ByteArrayOutputStream().also { PrometheusProtobufWriter().write(it, MetricSnapshots.of(summary)) }
      written.toByteArray() shouldBe byteArrayOf(0)
      val up = family(name("up"), type(GAUGE))

      [written.toByteArray(), family(type(GAUGE)), family(name(""))].forEach { empty ->
        filter(deny = ["denied"]).filterBytes(empty + up + empty, PROTOBUF).shouldNotBeNull().bytes shouldBe up
      }
    }

    // The exception the docs give to the two formats' agreeing: the text format gives these families of their own.
    "a gauge histogram's _gcount and _gsum should go with it in protobuf, where in text they go alone" {
      val buckets = ClassicHistogramBuckets.of(doubleArrayOf(Double.POSITIVE_INFINITY), longArrayOf(1))
      val dataPoint = HistogramDataPointSnapshot.builder().classicHistogramBuckets(buckets).sum(1.0).build()
      val histogram =
        HistogramSnapshot.builder().name("queue_seconds").gaugeHistogram(true).dataPoint(dataPoint).build()
      val written = { writer: ExpositionFormatWriter ->
        ByteArrayOutputStream().also { writer.write(it, MetricSnapshots.of(histogram)) }.toByteArray()
      }
      val filter = filter(deny = [".*_gcount", ".*_gsum"])

      val text = filter.filterBytes(written(PrometheusTextFormatWriter.create()), "text/plain").shouldNotBeNull()
      val protobuf = filter.filterBytes(written(PrometheusProtobufWriter()), PROTOBUF).shouldNotBeNull()

      textNames(text.text) shouldBe ["queue_seconds"]
      text.linesDropped.shouldNotBeNull() shouldBeGreaterThan 0
      protobufNames(protobuf.bytes) shouldBe ["queue_seconds"]
      protobuf.bytesSaved shouldBe 0
    }

    // A scrape can ask a Go target for either, and gets its denied families in it: neither is one Prometheus reads.
    "a protobuf body of another encoding or message should throw, and one that names neither be read" {
      val denied = family(name("denied"), type(GAUGE))
      val type = "application/vnd.google.protobuf"

      [
        "$type; proto=io.prometheus.client.MetricFamily; encoding=text",
        "$type; proto=io.prometheus.client.MetricFamily; encoding=compact-text",
        "$type;Encoding=\"TEXT\"",
        "$type;encoding=delimited;encoding=text",
        "$type;encoding=",
        "$type;proto=other.Message;encoding=delimited",
      ].forEach { contentType -> withClue(contentType) { shouldFailToFilter(denied, contentType) } }

      [
        type,
        " Application/Vnd.Google.Protobuf ; Encoding = \"Delimited\" ",
        "$type;proto=io.prometheus.client.MetricFamily;encoding=delimited;escaping=allow-utf-8",
      ].forEach { contentType ->
        withClue(contentType) {
          filter(deny = ["denied"]).filterBytes(denied, contentType).shouldNotBeNull().bytes.size shouldBe 0
        }
      }
    }

    "the filter should stop when its scrape is cancelled" {
      val body = family(name("a"), type(GAUGE)) + family(name("b"), type(GAUGE))
      var families = 0

      shouldThrow<CancellationException> {
        filter(deny = ["c"]).filterBytes(body, PROTOBUF, { if (++families == 2) throw CancellationException("late") })
      }
      families shouldBe 2
    }

    "a dashboard's preview should filter protobuf and count nothing" {
      val kept = family(name("up"), type(GAUGE))
      val filter = filter(deny = ["denied"])

      filter.previewBytes(kept + family(name("denied"), type(GAUGE)), PROTOBUF).shouldNotBeNull().bytes shouldBe kept
      filter.bytesSaved shouldBe 0L
    }
  }

  // Throws, and isn't counted as a body let through unfiltered.
  private fun shouldFailToFilter(
    body: ByteArray,
    contentType: String,
  ) {
    val filter = filter(deny = ["denied"])
    val failedOpen = mutableListOf<FailOpenReason>()
    val failure = shouldThrow<IOException> { filter.filterBytes(body, contentType) { failedOpen += it } }
    failure.message shouldContain "metric filter can't read"
    failedOpen.shouldBeEmpty()
    filter.failedOpen.shouldBeNull()
    filter.bytesSaved shouldBe 0L
  }

  companion object {
    private const val PROTOBUF = PrometheusProtobufWriter.CONTENT_TYPE

    private const val MAX_NAME_LENGTH = 1024

    // io.prometheus.client.MetricFamily's fields, and the types of its the tests use
    private const val NAME = 1
    private const val NAME_TAG: Byte = 10
    private const val TYPE = 3
    private const val COUNTER = 0
    private const val GAUGE = 1
    private const val HISTOGRAM = 4
    private const val METRIC = 4

    // A field no MetricFamily has
    private const val UNKNOWN = 200
    private const val WIRE_END_GROUP = 4

    // A family of [fields], as they are, with its length in front
    private fun family(vararg fields: ByteArray): ByteArray =
      field { writeByteArrayNoTag(fields.fold(byteArrayOf()) { all, one -> all + one }) }

    private fun name(name: String) = field { writeString(NAME, name) }

    private fun type(type: Int) = field { writeEnum(TYPE, type) }

    // An empty Metric message, which is a series all the same
    private fun metric() = field { writeByteArray(METRIC, byteArrayOf()) }

    private fun unknown() = field { writeString(UNKNOWN, "anything") }

    private fun field(write: CodedOutputStream.() -> Unit): ByteArray =
      ByteArrayOutputStream().also { CodedOutputStream.newInstance(it).apply(write).flush() }.toByteArray()

    private fun PrometheusRegistry.written(writer: ExpositionFormatWriter): ByteArray =
      ByteArrayOutputStream().also { writer.write(it, scrape()) }.toByteArray()

    private fun textNames(text: String): List<String> =
      text.lines().filter { it.startsWith("# TYPE ") }.map { it.split(' ')[2] }.sorted()

    private fun protobufNames(body: ByteArray): List<String> {
      val input = body.inputStream()
      return generateSequence { UnknownFieldSet.newBuilder().takeIf { it.mergeDelimitedFrom(input) }?.build() }
        .map { it.getField(NAME).lengthDelimitedList.single().toStringUtf8() }
        .toList()
        .sorted()
    }

    private fun registryOfEveryKind() =
      PrometheusRegistry().also { registry ->
        Counter.builder().name("http_requests_total").help("h").register(registry).inc()
        Gauge.builder().name("queue_depth").help("h").register(registry).set(1.0)
        Histogram.builder().name("classic_seconds").help("h").classicOnly().register(registry).observe(1.0)
        Histogram.builder().name("native_seconds").help("h").nativeOnly().register(registry).observe(1.0)
        Summary.builder().name("summary_seconds").help("h").quantile(0.5).register(registry).observe(1.0)
        Info.builder().name("build_info").help("h").labelNames("version").register(registry).addLabelValues("1")
        StateSet.builder().name("feature_flags").help("h").states("a", "b").register(registry).setTrue("a")
      }
  }
}

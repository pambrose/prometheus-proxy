@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import ch.qos.logback.classic.Level
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.ranges.shouldBeIn
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.prometheus.common.MetricBuilders.counter
import io.prometheus.common.MetricBuilders.gauge
import io.prometheus.common.MetricBuilders.histogram
import io.prometheus.common.MetricBuilders.sampledGauge
import io.prometheus.common.MetricBuilders.setToCurrentTime
import io.prometheus.metrics.core.metrics.Gauge
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.metrics.model.snapshots.GaugeSnapshot
import io.prometheus.metrics.model.snapshots.Labels
import kotlin.time.Clock

class MetricBuildersTest : StringSpec() {
  private val traceLabels = Labels.of("trace_id", "t")

  init {
    beforeEach {
      PrometheusRegistry.defaultRegistry.clear()
    }

    "counter should keep no exemplars" {
      val counter =
        counter {
          name("metric_builders_test_total")
          help("Metric builders test counter")
        }
      counter.incWithExemplar(traceLabels)

      counter.collect().dataPoints.single().exemplar.shouldBeNull()
    }

    "gauge should keep no exemplars" {
      val gauge =
        gauge {
          name("metric_builders_test_gauge")
          help("Metric builders test gauge")
        }
      gauge.setWithExemplar(1.0, traceLabels)

      gauge.collect().dataPoints.single().exemplar.shouldBeNull()
    }

    "histogram should keep classic buckets only and no exemplars" {
      val histogram =
        histogram {
          name("metric_builders_test_seconds")
          help("Metric builders test histogram")
          classicUpperBounds(1.0)
        }
      histogram.observeWithExemplar(0.5, traceLabels)

      val point = histogram.collect().dataPoints.single()
      point.hasNativeHistogramData().shouldBeFalse()
      point.exemplars.size() shouldBe 0
    }

    // The callback runs inside every scrape, so a value that throws must not fail the scrape, and every other metric
    // in it: it is reported as NaN, and the gauge's other values still are.
    "a sampledGauge value that throws should be reported as NaN" {
      val gauge =
        sampledGauge("metric_builders_test_sampled", "Metric builders test sampled gauge", "id") {
          report("ok") { 1.0 }
          report("broken") { error("sampler failed") }
        }

      val values = gauge.collect().dataPoints.associate { it.labels.get("id") to it.value }

      values["ok"] shouldBe 1.0
      values["broken"].shouldNotBeNull().isNaN().shouldBeTrue()
    }

    // A sampler can throw outside a value too, as in the copy it takes under a lock before it reports, and the registry
    // it fails is an embedded agent's host's. Such a gauge is left out of the scrape, the values it reported before it
    // threw too, and every other metric is still scraped.
    "a sampledGauge whose sampler throws outside a value should be left out, and the registry still scraped" {
      val registry = PrometheusRegistry()
      registry.register(sampledGauge("metric_builders_test_before", "Throws before reporting") { error("no copy") })
      registry.register(
        sampledGauge("metric_builders_test_after", "Throws after reporting", "id") {
          report("first") { 1.0 }
          error("no copy")
        },
      )
      registry.register(sampledGauge("metric_builders_test_ok", "Reports") { report { 2.0 } })

      val events =
        captureLogs<MetricBuilders>(Level.WARN) {
          val values =
            registry.scrape().associate { snapshot ->
              snapshot.metadata.name to (snapshot as GaugeSnapshot).dataPoints.map { it.value }
            }
          values["metric_builders_test_ok"] shouldBe [2.0]
          values["metric_builders_test_before"].orEmpty() shouldBe []
          values["metric_builders_test_after"].orEmpty() shouldBe []
        }
      events.map { it.formattedMessage }.filter { "threw" in it }.toSet() shouldBe
        setOf(
          "Sampler for metric \"metric_builders_test_before\" threw; leaving it out",
          "Sampler for metric \"metric_builders_test_after\" threw; leaving it out",
        )
    }

    // A JVM Error isn't a failure to leave out: as runCatchingNonFatal does for what else the agent runs, a sampled
    // gauge lets one through, from its sampler or a value, and fails the scrape, rather than serve metrics from a JVM
    // in the state an Error can leave it in.
    "a sampledGauge should let a JVM Error through, from its sampler or a value" {
      val fromSampler = PrometheusRegistry()
      fromSampler.register(
        sampledGauge("metric_builders_test_oom", "Throws an Error") { throw OutOfMemoryError("test") },
      )
      val fromValue = PrometheusRegistry()
      fromValue.register(
        sampledGauge("metric_builders_test_value_oom", "A value throws an Error", "id") {
          report("broken") { throw StackOverflowError("test") }
        },
      )

      val samplerError = runCatching { fromSampler.scrape() }.exceptionOrNull()
      val valueError = runCatching { fromValue.scrape() }.exceptionOrNull()

      samplerError.shouldBeInstanceOf<OutOfMemoryError>()
      valueError.shouldBeInstanceOf<StackOverflowError>()
    }

    // The 1.x client has no setToCurrentTime(). The start-time gauges feed `time() - *_start_time_seconds` on the
    // dashboards, so the value must be Unix seconds, not milliseconds.
    "setToCurrentTime should set the gauge to the current Unix time in seconds" {
      val gauge =
        Gauge.builder()
          .name("metric_builders_test_start_time_seconds")
          .help("Metric builders test start time")
          .labelNames("id")
          .build()

      val before = Clock.System.now().toEpochMilliseconds() / 1_000.0
      gauge.labelValues("a").setToCurrentTime()
      val after = Clock.System.now().toEpochMilliseconds() / 1_000.0

      gauge.labelValues("a").get() shouldBeIn before..after
    }
  }
}

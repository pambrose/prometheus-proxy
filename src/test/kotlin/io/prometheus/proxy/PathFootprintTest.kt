@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.prometheus.proxy.PathFootprint.ENTRY
import io.prometheus.proxy.PathFootprint.FREED
import io.prometheus.proxy.PathFootprint.LABEL
import io.prometheus.proxy.PathFootprint.LABELS
import io.prometheus.proxy.PathFootprint.RECORD
import io.prometheus.proxy.PathFootprint.RING
import io.prometheus.proxy.PathFootprint.SERIES
import io.prometheus.proxy.PathFootprint.SERIES_BUCKET
import io.prometheus.proxy.PathFootprint.SERVED_LABEL
import io.prometheus.proxy.PathFootprint.WAITER
import io.prometheus.proxy.PathFootprint.WAITING
import io.prometheus.proxy.relay.RelayFootprint
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// PathFootprint estimates what the proxy holds for a registered path and for each of its metric series, which the path
// budgets, proxy.internal.maxPathMBytes and maxPathMBytesPerIdentity, count (December 4 audit, #4). The allowances
// were measured on the heap; these specs pin how the parts add up.
class PathFootprintTest : StringSpec() {
  private fun text(value: String) = RelayFootprint.text(value)

  private fun labels(vararg pairs: Pair<String, String>) =
    JsonObject(pairs.associate { (name, value) -> name to JsonPrimitive(value) })

  init {
    "a path with no labels and no target should count its entry and its key" {
      val none = labels()

      PathFootprint.registration(
        key = "metrics",
        labels = none,
        served = none,
        targetUrl = "",
        pathSource = "",
        historySize = 0,
      ) shouldBe ENTRY + text("metrics")
    }

    "a path should count its target URL, its source, and each label's name and value" {
      val kept = labels("job" to "api", "env" to "prod")

      PathFootprint.registration(
        key = "metrics",
        labels = kept,
        served = kept,
        targetUrl = "http://localhost:8080/metrics",
        pathSource = "static",
        historySize = 0,
      ) shouldBe
        ENTRY + text("metrics") + text("http://localhost:8080/metrics") + text("static") +
        LABELS + 2 * LABEL + text("job") + text("api") + text("env") + text("prod")
    }

    // Service discovery's copy shares the label strings, so it counts only its own objects, and only when it is one:
    // the entry keeps the labels themselves when service discovery serves them all.
    "service discovery's copy of the labels should count only when it isn't the labels themselves" {
      val kept = labels("job" to "api", "__bad" to "x")
      val served = labels("job" to "api")
      val shared =
        PathFootprint.registration(
          key = "p",
          labels = kept,
          served = kept,
          targetUrl = "",
          pathSource = "",
          historySize = 0,
        )

      PathFootprint.registration(
        key = "p",
        labels = kept,
        served = served,
        targetUrl = "",
        pathSource = "",
        historySize = 0,
      ) shouldBe shared + LABELS + SERVED_LABEL
    }

    // With the dashboard on, a path's ring keeps its last scrapes, each sharing the path's strings.
    "a path's ring of recent scrapes should count with the dashboard on" {
      val none = labels()
      val off =
        PathFootprint.registration(
          key = "p",
          labels = none,
          served = none,
          targetUrl = "",
          pathSource = "",
          historySize = 0,
        )

      PathFootprint.registration(
        key = "p",
        labels = none,
        served = none,
        targetUrl = "",
        pathSource = "",
        historySize = 20,
      ) shouldBe off + RING + 20 * RECORD
    }

    // The JVM keeps a string with a character past Latin-1 at two bytes a character.
    "a label value with a character past Latin-1 should count two bytes a character" {
      fun valued(value: String): Long {
        val kept = labels("k" to value)
        return PathFootprint.registration(
          key = "p",
          labels = kept,
          served = kept,
          targetUrl = "",
          pathSource = "",
          historySize = 0,
        )
      }

      valued("a\u8def") - valued("ab") shouldBe 2L
      valued("a\u8def") shouldBeGreaterThan valued("ab")
    }

    "a metric series should count its buckets" {
      PathFootprint.series(16) shouldBe SERIES + 16 * SERIES_BUCKET
      PathFootprint.series(8) shouldBe SERIES + 8 * SERIES_BUCKET
    }

    "a waiting list should count its agents and the index's copy of its path, and an empty one nothing" {
      PathFootprint.waiting("metrics", 0) shouldBe 0L
      PathFootprint.waiting("metrics", 1) shouldBe WAITING + text("metrics") + WAITER
      PathFootprint.waiting("metrics", PathWaiters.MAX_PER_PATH) shouldBe
        WAITING + text("metrics") + PathWaiters.MAX_PER_PATH * WAITER
      PathFootprint.waiting("a\u8def", 1) - PathFootprint.waiting("ab", 1) shouldBe 2L
    }

    "a freed path should count its waiting list and what keeps it" {
      PathFootprint.freed("metrics", 2) shouldBe FREED + PathFootprint.waiting("metrics", 2)
    }

    // FreedPaths charges it without asking the budgets, in place of what the path held, so it has to be the less.
    "a freed path should count for less than the path did while an agent served it, however little that was" {
      val none = labels()
      val least =
        PathFootprint.registration(
          key = "m",
          labels = none,
          served = none,
          targetUrl = "",
          pathSource = "",
          historySize = 0,
        )
      [1, PathWaiters.MAX_PER_PATH].forEach { count ->
        PathFootprint.freed("m", count) shouldBeLessThan least + PathFootprint.waiting("m", count)
      }
    }
  }
}

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.prometheus.load.support.StepStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.ConnectException
import java.net.http.HttpTimeoutException

class StepStatsTest : StringSpec() {
  init {
    "a 200 should count as ok only with its path's sentinel" {
      val stats = StepStats()
      stats.response(200, MILLI, sentinelFound = true, bodyBytes = 100, wireBytes = 30)
      stats.response(200, MILLI, sentinelFound = false, bodyBytes = 50)
      stats.response(503, MILLI, sentinelFound = false, bodyBytes = 0)
      val result = stats.result("s", "step", agents = 1, paths = 2, offeredRate = 3.0, seconds = 1.0)
      result.ok shouldBe 1L
      result.sentinelMisses shouldBe 1L
      result.statuses shouldBe mapOf(503 to 1L)
      result.bytes shouldBe 150L
      result.wireBytes shouldBe 80L
      result.sent shouldBe 3L
      result.successRate shouldBe (1.0 / 3 plusOrMinus 1e-9)
    }

    "an exception should count under its class's name" {
      val stats = StepStats()
      stats.error(HttpTimeoutException("slow"), MILLI)
      stats.error(HttpTimeoutException("slow"), MILLI)
      stats.error(IOException("reset"), MILLI)
      val result = stats.result("s", "step", 1, 1, 1.0, 1.0)
      result.errors shouldBe mapOf("HttpTimeoutException" to 2L, "IOException" to 1L)
      result.errorMessages shouldBe mapOf("HttpTimeoutException" to "slow", "IOException" to "reset")
    }

    "an exception with no message should be told by its cause's, and only the first of its class kept" {
      val stats = StepStats()
      stats.error(ConnectException().apply { initCause(ConnectException("Connection refused")) }, MILLI)
      stats.error(ConnectException("a later one"), MILLI)
      stats.error(IOException(null, IllegalStateException("selector\n  closed")), MILLI)
      stats.result("s", "l", 1, 1, 1.0, 1.0).errorMessages shouldBe
        mapOf("ConnectException" to "Connection refused", "IOException" to "IllegalStateException: selector closed")
      StepStats.describe(IOException()) shouldBe ""
    }

    "latency percentiles should come from what was recorded, in milliseconds" {
      val stats = StepStats()
      (1..100).forEach { stats.response(200, it * MILLI, sentinelFound = true, bodyBytes = 1) }
      val result = stats.result("s", "step", 1, 1, 100.0, 1.0)
      result.p50Ms shouldBe (50.0 plusOrMinus 0.1)
      result.p99Ms shouldBe (99.0 plusOrMinus 0.1)
      result.maxMs shouldBe (100.0 plusOrMinus 0.1)
    }

    "an empty step should read zero, not fail" {
      val result = StepStats().result("s", "step", 0, 0, 10.0, 1.0)
      result.sent shouldBe 0L
      result.successRate shouldBe 0.0
      result.p99Ms shouldBe 0.0
      result.maxMs shouldBe 0.0
      result.lagP99Ms shouldBe 0.0
    }

    "the achieved rate should be good scrapes per second, and lag and shed scrapes kept apart" {
      val stats = StepStats()
      repeat(30) { stats.response(200, MILLI, sentinelFound = true, bodyBytes = 1) }
      stats.lag(5 * MILLI)
      stats.shed()
      val result = stats.result("s", "step", 1, 1, 20.0, 2.0)
      result.achievedRate shouldBe 15.0
      result.shed shouldBe 1L
      result.lagP99Ms shouldBe (5.0 plusOrMinus 0.01)
      result.sent shouldBe 30L
    }

    "a negative latency, from a clock that stepped, should record as zero" {
      val stats = StepStats()
      stats.response(200, -MILLI, sentinelFound = true, bodyBytes = 1)
      stats.result("s", "step", 1, 1, 1.0, 1.0).maxMs shouldBe 0.0
    }

    "recording from many coroutines at once should lose nothing" {
      val stats = StepStats()
      coroutineScope {
        repeat(8) {
          launch(Dispatchers.Default) {
            repeat(1_000) { stats.response(200, MILLI, sentinelFound = true, bodyBytes = 1) }
          }
        }
      }
      stats.result("s", "step", 1, 1, 1.0, 1.0).ok shouldBe 8_000L
    }
  }

  private companion object {
    const val MILLI = 1_000_000L
  }
}

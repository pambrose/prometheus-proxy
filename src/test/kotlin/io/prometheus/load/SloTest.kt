@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.prometheus.load.support.FarmFootprint
import io.prometheus.load.support.LoadProfile
import io.prometheus.load.support.ScalingFit
import io.prometheus.load.support.ProcessCpu
import io.prometheus.load.support.Slo
import io.prometheus.load.support.SloLimits
import io.prometheus.load.support.StepResult
import kotlin.time.Duration.Companion.INFINITE
import kotlin.time.Duration.Companion.seconds

class SloTest : StringSpec() {
  init {
    val limits = SloLimits(maxP99Ms = 100.0)

    "a step that kept every bound should pass" {
      Slo.step(step(), limits).shouldBeEmpty()
    }

    "a step should fail on each bound it broke, naming the step" {
      Slo.step(step(ok = 990, statuses = mapOf(503 to 10L)), limits).single() shouldContain
        "[Fleet: 10 agents] success 99.00%"
      Slo.step(step(sentinelMisses = 1), limits).single() shouldContain "lacked their path's sentinel"
      Slo.step(step(p99Ms = 150.0), limits).single() shouldContain "p99 150.0 ms > 100.0 ms"
      Slo.step(step(ok = 900, offeredRate = 100.0, seconds = 10.0), limits).single() shouldContain "achieved 90.0/s"
      Slo.step(step(sent = 0), limits).single() shouldContain "no scrape completed"
    }

    "a closed-loop step's scrapes should be judged whatever its pace" {
      Slo.goodScrapes(step(p99Ms = 150.0, shed = 3), limits).shouldBeEmpty()
      Slo.goodScrapes(step(ok = 990, statuses = mapOf(503 to 10L)), limits).single() shouldContain "success 99.00%"
      Slo.goodScrapes(step(sentinelMisses = 1), limits).single() shouldContain "lacked their path's sentinel"
      Slo.goodScrapes(step(sent = 0), limits).single() shouldContain "no scrape completed"
    }

    "a step the driver couldn't keep up with should say so, apart from the proxy's failings" {
      Slo.driverBound(step(lagP99Ms = 80.0), limits) shouldBe true
      Slo.driverBound(step(shed = 3), limits) shouldBe true
      Slo.driverBound(step(p99Ms = 150.0), limits) shouldBe false
      val lagging = Slo.step(step(lagP99Ms = 80.0), limits).single()
      lagging shouldContain "the load generator, not the proxy, was the limit"
      // Its own GC pauses, when measured, so a reader can tell a paused driver from a starved one.
      Slo.step(step(lagP99Ms = 200.0).copy(driverGcPauseSeconds = 4.25), limits).single() shouldContain
        "its own GC pausing it 4.3 s in all"
      lagging shouldNotContain "GC"
    }

    "the ramp's limit should be the machine when its cores were nearly all busy, then the driver, then the proxy" {
      val lagging = step(lagP99Ms = 500.0)
      val slow = step(p99Ms = 900.0)

      fun limit(
        last: StepResult,
        vararg cores: Pair<String, Double>,
      ) = Slo.rampLimit(last.copy(cpu = cores.map { (p, c) -> ProcessCpu(p, c) }), limits, cores = 16)

      val full = arrayOf("proxy" to 6.0, "farms" to 3.0, "driver" to 1.5, ProcessCpu.OTHER to 5.5)
      val roomy = arrayOf("proxy" to 6.0, "farms" to 3.0, "driver" to 1.5, ProcessCpu.OTHER to 1.0)

      limit(step(), *full) shouldBe "not reached"
      limit(lagging, *full) shouldContain "the machine: 16.0 of its 16 cores were busy, 5.5 of them"
      limit(lagging, *roomy) shouldContain "the load generator"
      limit(slow, *roomy) shouldContain "the proxy and agents"
      // With no reading of the machine, the driver's lag is all there is to go on.
      limit(lagging, "proxy" to 15.0, "driver" to 1.0) shouldContain "the load generator"
      limit(slow) shouldContain "the proxy and agents"
    }

    "latency growth should fail only past both the factor and the floor" {
      val small = step(p50Ms = 5.0)
      Slo.latencyGrowth(small, step(p50Ms = 14.0), maxGrowth = 3.0, floorMs = 20.0).shouldBeEmpty()
      Slo.latencyGrowth(small, step(p50Ms = 19.0), maxGrowth = 3.0, floorMs = 20.0).shouldBeEmpty()
      Slo.latencyGrowth(small, step(p50Ms = 21.0), maxGrowth = 3.0, floorMs = 20.0) shouldHaveSize 1
      Slo.latencyGrowth(step(p50Ms = 10.0), step(p50Ms = 25.0), maxGrowth = 3.0, floorMs = 20.0).shouldBeEmpty()
    }

    "the heap slope should fail past its budget, and with no fit" {
      val fit = ScalingFit(slope = 2_048.0, intercept = 0.0, r2 = 1.0, points = 3)
      Slo.heapSlope(fit, maxBytesPerUnit = 4_096.0, unit = "path").shouldBeEmpty()
      Slo.heapSlope(fit, maxBytesPerUnit = 1_024.0, unit = "path").single() shouldContain "2.0 KiB per path"
      Slo.heapSlope(null, maxBytesPerUnit = 1_024.0, unit = "agent").single() shouldContain "no slope"
    }

    "the ceiling should reach its headroom over the Prometheus rate" {
      Slo.ceiling(knee = 300.0, prometheusRate = 100.0, minHeadroom = 3.0).shouldBeEmpty()
      Slo.ceiling(knee = 299.0, prometheusRate = 100.0, minHeadroom = 3.0).single() shouldContain "ceiling 299.0/s"
    }

    "an overload shed with 503s, timed out by the client, and recovered from should pass" {
      val overload = step(ok = 10, statuses = mapOf(503 to 900L, 504 to 5L), errors = mapOf(Slo.CLIENT_TIMEOUT to 50L))
      Slo
        .overload(overload, proxyAlive = true, pingFailures = 0, recovery = 5.seconds, maxRecovery = 30.seconds)
        .shouldBeEmpty()
    }

    "an overload should fail on each way the proxy didn't shed it gracefully" {
      val graceful = step(ok = 10, statuses = mapOf(503 to 900L))

      fun overload(
        result: StepResult = graceful,
        alive: Boolean = true,
        pings: Int = 0,
      ) = Slo.overload(result, alive, pings, recovery = 5.seconds, maxRecovery = 30.seconds)

      overload(alive = false).single() shouldContain "died"
      overload(pings = 2).single() shouldContain "/ping failed"
      overload(step(ok = 10, statuses = mapOf(504 to 10L))).single() shouldContain "no 503s"
      overload(step(ok = 10, statuses = mapOf(503 to 9L, 500 to 1L))).single() shouldContain "other than 503"
      val refused = step(ok = 10, statuses = mapOf(503 to 9L), errors = mapOf("ConnectException" to 1L))
      overload(refused).single() shouldContain "connection failures"
      overload(step(ok = 10, statuses = mapOf(503 to 9L), sentinelMisses = 1)).single() shouldContain "sentinel"
      Slo.overload(graceful, true, 0, recovery = null, maxRecovery = 30.seconds).single() shouldContain "didn't serve"
      Slo.overload(graceful, true, 0, recovery = 31.seconds, maxRecovery = 30.seconds).single() shouldContain "past 30s"
    }

    "agent concurrency should reach its efficiency at each level, and its speedup" {
      Slo.concurrency(mapOf(1 to 9.5, 4 to 38.0, 16 to 150.0), delayMs = 100.0, minEfficiency = 0.7, minSpeedup = 8.0)
        .shouldBeEmpty()
      Slo.concurrency(mapOf(1 to 9.5, 4 to 20.0), delayMs = 100.0, minEfficiency = 0.7, minSpeedup = 1.0)
        .single() shouldContain "4 at once: 20.0/s"
      Slo.concurrency(mapOf(1 to 10.0, 16 to 75.0), delayMs = 100.0, minEfficiency = 0.1, minSpeedup = 8.0)
        .single() shouldContain "7.5x the throughput of 1"
    }

    "churn recovery should fail for an agent that never recovered or was slow to" {
      Slo.churnRecovery(mapOf(1 to 1.seconds, 2 to 2.seconds), maxRecovery = 10.seconds).shouldBeEmpty()
      Slo.churnRecovery(mapOf(1 to INFINITE, 2 to 2.seconds), maxRecovery = 10.seconds).single() shouldContain "[1]"
      Slo.churnRecovery(mapOf(3 to 11.seconds), maxRecovery = 10.seconds).single() shouldContain "agent 3 took 11s"
    }

    "a pool's threads should be held to its bound" {
      val within = ["grpc-nio-worker-ELG-#-#" to 16, "DefaultDispatcher-worker-#" to 8, "Attach Listener" to 1]
      Slo.threadLeaks(within, cores = 8).shouldBeEmpty()
      Slo.threadLeaks(["grpc-nio-worker-ELG-#-#" to 17], cores = 8).single() shouldContain "past their pool's 16"
    }

    "the heap may grow from the first round to the last by its allowance, whatever the first one kept" {
      val allowed = LoadProfile.LEAK_HEAP_GROWTH_BYTES
      Slo.heapLeak([500 * MIB, 500 * MIB + allowed]).shouldBeEmpty()
      Slo.heapLeak([500 * MIB, 500 * MIB + allowed + 1]).single() shouldContain "past 4.0 MiB"
      Slo.heapLeak([30 * MIB, 20 * MIB]).shouldBeEmpty()
      Slo.heapLeak([20 * MIB, 23 * MIB, 26 * MIB]).single() shouldContain "grew 6.0 MiB over 3 rounds"
    }

    "a heap read in fewer than two rounds should fail, since it shows no growth either way" {
      Slo.heapLeak([]).single() shouldContain "fewer than two rounds"
      Slo.heapLeak([20 * MIB]).single() shouldContain "fewer than two rounds"
    }

    "Go farms may end with a few more goroutines than they started with, and as much heap as the first round left" {
      val first = FarmFootprint(goroutines = 5, heapBytes = 8 * MIB)
      val allowed = FarmFootprint(4 + LoadProfile.LEAK_GOROUTINE_GROWTH, 8 * MIB + LoadProfile.LEAK_HEAP_GROWTH_BYTES)
      Slo.farmLeak(4, [first, allowed]).shouldBeEmpty()
      Slo.farmLeak(4, [allowed, first]).shouldBeEmpty()
      Slo.farmLeak(4, [first, first, allowed.copy(goroutines = 15)]).single() shouldContain "goroutines grew by 11"
      Slo.farmLeak(4, [first, allowed.copy(heapBytes = allowed.heapBytes + 1)]).single() shouldContain "heap"
      Slo.farmLeak(4, [first, FarmFootprint(35, 30 * MIB)]).size shouldBe 2
    }

    // The scenarios before the rounds are the ones with timeouts, restarts under load, and chunks, and what those left
    // is already there after the first round.
    "goroutines a Go farm's agents left before the first round should fail too, though no round adds any" {
      val left = FarmFootprint(goroutines = 131, heapBytes = MIB)
      Slo.farmLeak(1, [left, left, left, left]).single() shouldContain "goroutines grew by 130"
    }

    "a Go farm read in fewer than two rounds should fail, since it shows no growth either way" {
      Slo.farmLeak(1, []).single() shouldContain "fewer than two rounds"
      Slo.farmLeak(1, [FarmFootprint(goroutines = 5, heapBytes = MIB)]).single() shouldContain "fewer than two rounds"
    }

    "threads outside the pools should be held together to the slack" {
      val within = ["grpc-default-executor-#" to LoadProfile.THREAD_SLACK - 5, "load-thread-#" to 5]
      Slo.threadLeaks(within, cores = 8).shouldBeEmpty()
      val past = ["grpc-default-executor-#" to LoadProfile.THREAD_SLACK, "load-thread-#" to 1]
      Slo.threadLeaks(past, cores = 8).single() shouldContain "outside its pools"
    }

    "the pools' bounds should follow the cores" {
      Slo.poolBounds(cores = 4) shouldBe mapOf("grpc-nio-worker-ELG-#-#" to 8, "DefaultDispatcher-worker-#" to 4)
      Slo.poolBounds(cores = 1)["DefaultDispatcher-worker-#"] shouldBe 2
    }

    "the formatters should give units" {
      Slo.pct(0.99912) shouldBe "99.91%"
      Slo.ms(12.345) shouldBe "12.3 ms"
      Slo.rate(66.67) shouldBe "66.7/s"
      Slo.bytes(512.0) shouldBe "512 B"
      Slo.bytes(2_048.0) shouldBe "2.0 KiB"
      Slo.bytes(3.0 * MIB) shouldBe "3.0 MiB"
    }
  }

  private companion object {
    const val MIB = 1024L * 1024

    // A step of 1,000 good scrapes at 100/s over 10 s with a 10 ms p99, unless told otherwise.
    fun step(
      ok: Long = 1_000,
      statuses: Map<Int, Long> = mapOf(),
      errors: Map<String, Long> = mapOf(),
      sentinelMisses: Long = 0,
      shed: Long = 0,
      offeredRate: Double = ok / 10.0,
      seconds: Double = 10.0,
      p50Ms: Double = 5.0,
      p99Ms: Double = 10.0,
      lagP99Ms: Double = 1.0,
      sent: Long? = null,
    ) = StepResult(
      scenario = "Fleet",
      label = "10 agents",
      agents = 10,
      paths = 100,
      offeredRate = offeredRate,
      seconds = seconds,
      ok = if (sent == 0L) 0 else ok,
      statuses = if (sent == 0L) mapOf() else statuses,
      errors = errors,
      sentinelMisses = sentinelMisses,
      shed = shed,
      bytes = 0,
      wireBytes = 0,
      p50Ms = p50Ms,
      p90Ms = p99Ms,
      p99Ms = p99Ms,
      p999Ms = p99Ms,
      maxMs = p99Ms,
      lagP99Ms = lagP99Ms,
    )
  }
}

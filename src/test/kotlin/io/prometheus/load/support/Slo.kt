@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

import kotlin.time.Duration

/**
 * The load harness's gates. Each returns what it found wrong, as messages, empty when the gate passed, so a scenario
 * collects every broken gate and its test fails once, listing them all.
 */
object Slo {
  /** Whether the driver, not the proxy, set the pace of the step [result]: it sent scrapes late, or not at all. */
  fun driverBound(
    result: StepResult,
    limits: SloLimits,
  ): Boolean = result.shed > 0 || result.lagP99Ms > limits.maxLagP99Ms

  /**
   * What set the ceiling ramp's limit, from its [last] step, the one that broke a gate unless the ramp ran out of
   * steps: the machine when its cores were nearly all busy (a share of [MACHINE_BUSY] of [cores]), since the driver
   * then falls behind too, and other work on the machine counts against the proxy; else the driver, when it fell
   * behind; else the proxy and agents.
   */
  fun rampLimit(
    last: StepResult,
    limits: SloLimits,
    cores: Int,
  ): String {
    val busy = last.cpu.sumOf { it.cores }
    val other = last.cpu.firstOrNull { it.process == ProcessCpu.OTHER }?.cores
    val machineFull = other != null && busy >= MACHINE_BUSY * cores
    val machine =
      "the machine: ${"%.1f".format(busy)} of its $cores cores were busy, ${"%.1f".format(other ?: 0.0)} of them " +
        "with work outside the run, so this ceiling is the machine's, not the proxy's"
    return when {
      step(last, limits).isEmpty() -> "not reached"
      machineFull -> machine
      driverBound(last, limits) -> "the load generator, not the proxy: see the driver's CPU"
      else -> "the proxy and agents (see each process's CPU)"
    }
  }

  /** The share of a machine's cores busy past which a step measured the machine rather than the proxy. */
  const val MACHINE_BUSY = 0.85

  /** The scrapes of a step, whatever its pace: some came back, nearly all good, each with its own path's body. */
  fun goodScrapes(
    result: StepResult,
    limits: SloLimits,
  ): List<String> =
    buildList {
      val at = at(result)
      if (result.sent == 0L)
        add("$at no scrape completed")
      else if (result.successRate < limits.minSuccessRate)
        add("$at success ${pct(result.successRate)} < ${pct(limits.minSuccessRate)}${failures(result)}")
      if (result.sentinelMisses > 0)
        add("$at ${result.sentinelMisses} 200s lacked their path's sentinel line: another path's body, or none")
    }

  /** A steady step: every scrape good, fast enough, at the offered rate, with a driver that kept up. */
  fun step(
    result: StepResult,
    limits: SloLimits,
  ): List<String> =
    buildList {
      addAll(goodScrapes(result, limits))
      if (result.sent == 0L) return@buildList
      val at = at(result)
      if (result.p99Ms > limits.maxP99Ms)
        add("$at p99 ${ms(result.p99Ms)} > ${ms(limits.maxP99Ms)}")
      if (result.achievedRate < limits.minAchievedRatio * result.offeredRate) {
        val offered = rate(result.offeredRate)
        add("$at achieved ${rate(result.achievedRate)} < ${pct(limits.minAchievedRatio)} of the offered $offered")
      }
      if (driverBound(result, limits)) {
        val gc = result.driverGcPauseSeconds?.let { ", its own GC pausing it ${"%.1f".format(it)} s in all" } ?: ""
        add(
          "$at driver-bound: the load generator, not the proxy, was the limit (send lag p99 ${ms(result.lagP99Ms)}, " +
            "${result.shed} scrapes not sent at its in-flight cap$gc)",
        )
      }
    }

  private fun at(result: StepResult) = "[${result.scenario}: ${result.label}]"

  /** The fleet's median latency may grow by at most [maxGrowth] from its smallest step to its largest. */
  fun latencyGrowth(
    first: StepResult,
    last: StepResult,
    maxGrowth: Double,
    floorMs: Double,
  ): List<String> =
    if (last.p50Ms > floorMs && last.p50Ms > maxGrowth * first.p50Ms)
      [
        "p50 grew from ${ms(first.p50Ms)} at ${first.label} to ${ms(last.p50Ms)} at ${last.label}, past " +
          "${maxGrowth}x (and the ${ms(floorMs)} floor)",
      ]
    else
      []

  /** The proxy's heap may grow by at most [maxBytesPerUnit] for each [unit] added, as [fit]'s slope measures it. */
  fun heapSlope(
    fit: ScalingFit?,
    maxBytesPerUnit: Double,
    unit: String,
  ): List<String> =
    when {
      fit == null -> ["heap per $unit: fewer than two ladder steps measured, so no slope"]
      fit.slope > maxBytesPerUnit -> ["heap grew ${bytes(fit.slope)} per $unit, past ${bytes(maxBytesPerUnit)}"]
      else -> []
    }

  /** The ramp's knee, the highest rate that passed, must be at least [minHeadroom] times the Prometheus rate. */
  fun ceiling(
    knee: Double,
    prometheusRate: Double,
    minHeadroom: Double,
  ): List<String> =
    if (knee < minHeadroom * prometheusRate)
      [
        "ceiling ${rate(knee)} < ${minHeadroom}x the fleet's Prometheus rate ${rate(prometheusRate)}",
      ]
    else
      []

  /**
   * Overload: the proxy stays up and answers its admin `/ping` throughout; it sheds what it can't take, every failure
   * a 503, 504, or 408 and never a 500, a reset, or a refused connection; and it serves the fleet again within
   * [maxRecovery] once the load is back to normal.
   */
  fun overload(
    result: StepResult,
    proxyAlive: Boolean,
    pingFailures: Int,
    recovery: Duration?,
    maxRecovery: Duration,
  ): List<String> =
    buildList {
      if (!proxyAlive) add("the proxy process died under overload")
      if (pingFailures > 0) add("the proxy's /ping failed or took over a second $pingFailures times under overload")
      if ((result.statuses[SHED_STATUS] ?: 0L) == 0L)
        add("no 503s: the overload never reached the proxy's in-flight limit${failures(result)}")
      val ungraceful = result.statuses.filterKeys { it !in GRACEFUL_STATUSES }
      if (ungraceful.isNotEmpty()) add("statuses other than 503, 504, and 408 under overload: $ungraceful")
      // A scrape the proxy admitted, but whose agent couldn't serve it before the scrape's timeout, times out at the
      // driver, as Prometheus gives up at its scrape_timeout: graceful, if not shed. Any other error is a connection
      // the proxy refused or reset.
      val broken = result.errors.filterKeys { it != CLIENT_TIMEOUT }
      if (broken.isNotEmpty()) add("connection failures under overload: $broken")
      if (result.sentinelMisses > 0) add("${result.sentinelMisses} 200s under overload lacked their path's sentinel")
      when {
        recovery == null -> add("the fleet didn't serve at its SLOs again within $maxRecovery of the overload")
        recovery > maxRecovery -> add("recovery took $recovery, past $maxRecovery")
      }
    }

  /** Agent concurrency: each level's throughput near its ideal (level / target delay), and the top level's speedup. */
  fun concurrency(
    throughputByLevel: Map<Int, Double>,
    delayMs: Double,
    minEfficiency: Double,
    minSpeedup: Double,
  ): List<String> =
    buildList {
      throughputByLevel.forEach { (level, throughput) ->
        val ideal = level * 1_000.0 / delayMs
        if (throughput < minEfficiency * ideal)
          add("$level at once: ${rate(throughput)} < ${pct(minEfficiency)} of its ideal ${rate(ideal)}")
      }
      // A map's keys are distinct, so two entries are two levels.
      val lowest = throughputByLevel.minByOrNull { it.key }?.takeIf { throughputByLevel.size >= 2 && it.value > 0 }
      val highest = throughputByLevel.maxByOrNull { it.key }
      if (lowest != null && highest != null) {
        val speedup = highest.value / lowest.value
        if (speedup < minSpeedup)
          add(
            "${highest.key} at once ran ${"%.1f".format(speedup)}x the throughput of ${lowest.key}, " +
              "under ${minSpeedup}x",
          )
      }
    }

  /** Churn: each restarted agent served its paths again within [maxRecovery], infinite for one that never did. */
  fun churnRecovery(
    recoveries: Map<Int, Duration>,
    maxRecovery: Duration,
  ): List<String> =
    buildList {
      val (never, late) = recoveries.filterValues { it > maxRecovery }.toList().partition { it.second.isInfinite() }
      if (never.isNotEmpty())
        add("restarted agents that never served their paths again: ${never.map { it.first }.sorted()}")
      late.forEach { (agent, took) -> add("agent $agent took $took to serve its paths again, past $maxRecovery") }
    }

  /**
   * The proxy's heap after a GC, read as each round of the same load ended and its agents had gone, may grow by at most
   * [LoadProfile.LEAK_HEAP_GROWTH_BYTES] from the first round, which fills the pools the proxy keeps, to the last.
   */
  fun heapLeak(heapByRound: List<Long>): List<String> {
    if (heapByRound.size < 2) return ["heap after each round: fewer than two rounds measured, so no growth to judge"]
    val growth = heapByRound.last() - heapByRound.first()
    val allowed = LoadProfile.LEAK_HEAP_GROWTH_BYTES
    return if (growth > allowed)
      [
        "heap after a GC grew ${bytes(growth.toDouble())} over ${heapByRound.size} rounds of the same load, past " +
          "${bytes(allowed.toDouble())}: ${heapByRound.joinToString(", ") { bytes(it.toDouble()) }}",
      ]
    else
      []
  }

  /**
   * What a run of Go agents left behind in the farms, read as each round ended and its agents had stopped. The last
   * round may leave at most [LoadProfile.LEAK_GOROUTINE_GROWTH] more goroutines than the [goroutinesAtStart] the farms
   * had as they launched, so one that any scenario's agents left counts, not only the rounds', and at most
   * [LoadProfile.LEAK_HEAP_GROWTH_BYTES] more heap after a GC than the first, which has the farm's own bodies in it.
   */
  fun farmLeak(
    goroutinesAtStart: Int,
    heldByRound: List<Held>,
  ): List<String> {
    val rounds = heldByRound.size
    if (rounds < 2) return ["the farms after each round: fewer than two rounds measured, so no growth to judge"]
    val goroutines = heldByRound.last().goroutines - goroutinesAtStart
    val heap = heldByRound.last().heapBytes - heldByRound.first().heapBytes
    return buildList {
      if (goroutines > LoadProfile.LEAK_GOROUTINE_GROWTH)
        add(
          "the farms' goroutines grew by $goroutines from the $goroutinesAtStart they started with, past " +
            "${LoadProfile.LEAK_GOROUTINE_GROWTH}, with every agent stopped: after each round, " +
            heldByRound.joinToString(", ") { "${it.goroutines}" },
        )
      if (heap > LoadProfile.LEAK_HEAP_GROWTH_BYTES)
        add(
          "the farms' heap after a GC grew ${bytes(heap.toDouble())} over $rounds rounds of the same agents, past " +
            "${bytes(LoadProfile.LEAK_HEAP_GROWTH_BYTES.toDouble())}: " +
            heldByRound.joinToString(", ") { bytes(it.heapBytes.toDouble()) },
        )
    }
  }

  /**
   * The threads the proxy added since its baseline ([ProxyProcess.threadGrowth]) that a leak may explain: a pool
   * [poolBounds] names past its bound, or more than [LoadProfile.THREAD_SLACK] of every other kind together.
   */
  fun threadLeaks(
    threadGrowth: List<Pair<String, Int>>,
    cores: Int,
  ): List<String> =
    buildList {
      val bounds = poolBounds(cores)
      val (pools, others) = threadGrowth.partition { it.first in bounds }
      pools.forEach { (name, grown) ->
        val bound = bounds.getValue(name)
        if (grown > bound) add("the proxy's $name threads grew by $grown, past their pool's $bound")
      }
      val otherGrowth = others.sumOf { it.second }
      if (otherGrowth > LoadProfile.THREAD_SLACK)
        add(
          "the proxy has $otherGrowth more threads outside its pools than at its baseline, " +
            "past ${LoadProfile.THREAD_SLACK}: $others",
        )
    }

  /**
   * The proxy's thread pools that grow with load and keep their threads, each with its bound on this machine's
   * [cores]: gRPC's Netty event loops, which Netty makes as connections come, up to twice the cores, and the
   * coroutines' default dispatcher, which keeps as many as the cores (its I/O threads past them retire when idle).
   */
  fun poolBounds(cores: Int): Map<String, Int> =
    mapOf(
      "grpc-nio-worker-ELG-#-#" to 2 * cores,
      "DefaultDispatcher-worker-#" to maxOf(2, cores),
    )

  /** What the driver records for a scrape the proxy hadn't answered by its timeout, as the JDK's client names it. */
  const val CLIENT_TIMEOUT = "HttpTimeoutException"
  private const val SHED_STATUS = 503
  private val GRACEFUL_STATUSES = setOf(SHED_STATUS, 504, 408)

  private fun failures(result: StepResult): String {
    val parts = buildList {
      if (result.statuses.isNotEmpty()) add("statuses ${result.statuses}")
      if (result.errors.isNotEmpty()) add("errors ${result.errors}")
    }
    return if (parts.isEmpty()) "" else " (${parts.joinToString("; ")})"
  }

  fun pct(ratio: Double): String = "%.2f%%".format(ratio * 100)

  fun ms(value: Double): String = "%.1f ms".format(value)

  fun rate(value: Double): String = "%.1f/s".format(value)

  fun bytes(value: Double): String =
    when {
      value >= 1024.0 * 1024 -> "%.1f MiB".format(value / (1024.0 * 1024))
      value >= 1024.0 -> "%.1f KiB".format(value / 1024.0)
      else -> "%.0f B".format(value)
    }
}

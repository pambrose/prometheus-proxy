@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

import io.prometheus.load.support.LoadProfile.Companion.CHURN_EVERY
import io.prometheus.load.support.LoadProfile.Companion.CHURN_FRACTION
import io.prometheus.load.support.LoadProfile.Companion.CONCURRENCY_DELAY
import io.prometheus.load.support.LoadProfile.Companion.CONCURRENCY_LEVELS
import io.prometheus.load.support.LoadProfile.Companion.CONCURRENCY_PATHS
import io.prometheus.load.support.LoadProfile.Companion.MAX_CHURN_RECOVERY
import io.prometheus.load.support.LoadProfile.Companion.MAX_RECOVERY
import io.prometheus.load.support.LoadProfile.Companion.MIN_CONCURRENCY_EFFICIENCY
import io.prometheus.load.support.LoadProfile.Companion.MIN_CONCURRENCY_SPEEDUP
import io.prometheus.load.support.LoadProfile.Companion.OVERLOAD_DELAY
import io.prometheus.load.support.LoadProfile.Companion.OVERLOAD_DEMAND_FACTOR
import io.prometheus.load.support.LoadProfile.Companion.PROXY_MAX_IN_FLIGHT
import io.prometheus.load.support.LoadProfile.Companion.RAMP_FACTOR
import io.prometheus.load.support.LoadProfile.Companion.RECOVERY_STEP
import io.prometheus.load.support.LoadProfile.Companion.THREAD_SETTLE
import io.prometheus.load.support.LoadReport.Companion.num
import io.prometheus.load.support.Slo.bytes
import io.prometheus.load.support.Slo.ms
import io.prometheus.load.support.Slo.pct
import io.prometheus.load.support.Slo.rate
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

// The load harness's scenarios, which LoadHarnessTest runs in this order on one LoadRun: the fleet ladder grows the
// fleet the next three scenarios load, and the teardown stops it before the dense, payload, and concurrency scenarios
// start agents of their own. Each returns what it found, its gates' violations among them, and leaves no agent of its
// own running.

const val FLEET = "Fleet Ladder"
const val RAMP = "Ceiling Ramp"
const val OVERLOAD = "Overload and Recovery"
const val CHURN = "Churn Soak"
const val TEARDOWN = "Fleet Teardown"
const val DENSE = "Dense Agents"
const val PAYLOAD = "Payload Sizes"
const val CONCURRENCY = "Agent Concurrency"
const val LEAKS = "No Leaks"

/** Every scenario, in the order a run takes them. */
val SCENARIOS = listOf(FLEET, RAMP, OVERLOAD, CHURN, TEARDOWN, DENSE, PAYLOAD, CONCURRENCY, LEAKS)

private const val PAYLOAD_AGENTS = 2
private const val PAYLOAD_PATHS = 4
private const val CONCURRENCY_SERIES = 10
private val RAMP_WARMUP = 2.seconds
private val PING_EVERY = 250.milliseconds
private val PING_TIMEOUT = 1.seconds
private val SERVING_POLL = 100.milliseconds
private val THREAD_POLL = 5.seconds
private const val MIB = 1024.0 * 1024.0
private const val PATH_BYTES = "proxy_identity_path_bytes"

/**
 * 1. The fleet grows in place, step by step; at each, every path is scraped at the Prometheus rate. After each step,
 * the proxy's whole metrics page is measured too, as Prometheus scraping the proxy gets it: it holds series for each
 * path, so it grows with the fleet.
 */
suspend fun LoadRun.fleetLadder(): ScenarioResult {
  val steps = mutableListOf<StepResult>()
  val pages = mutableListOf<ProxyProcess.PageSize?>()
  val violations = mutableListOf<String>()
  for (size in profile.fleetAgents) {
    val added = size - liveAgents.size
    val inProcess = profile.fleetTargets == TargetMode.SOURCE
    if (added > 0) startAgents(added, profile.fleetPathsPerAgent, profile.fleetSeries, inProcess = inProcess)
    val took = awaitRegistered(LoadRun.registrationTimeout(added, added * profile.fleetPathsPerAgent))
    if (took == null) {
      violations +=
        "[$FLEET: $size agents] the proxy didn't show every agent and path registered in time: ${proxyMaps()}"
      break
    }
    val targets = targets()
    val offered = profile.prometheusRate(targets.size)
    val step =
      openStep(FLEET, "$size agents", targets, offered, profile.stepDuration, profile.warmup, heapAfterGc = true)
        .copy(registrationSeconds = took.toDouble(DurationUnit.SECONDS))
    steps += step
    pages += proxy.metricsPageSize()
    violations += Slo.step(step, profile.slo)
  }
  if (steps.size >= 2)
    violations += Slo.latencyGrowth(steps.first(), steps.last(), profile.maxLatencyGrowth, profile.latencyGrowthFloorMs)
  val fit = ScalingFit.of(steps.map { it.agents.toDouble() to (it.proxyHeapAfterGcBytes ?: 0L).toDouble() })
  violations += Slo.heapSlope(fit, profile.maxHeapBytesPerFleetAgent, "agent")
  val estimate = runCatching { proxy.metrics(PATH_BYTES).sum(PATH_BYTES) }.getOrNull()
  return ScenarioResult(
    name = FLEET,
    steps = steps,
    violations = violations,
    facts =
      buildList {
        steps.lastOrNull()?.let {
          val added = it.agents - (steps.getOrNull(steps.size - 2)?.agents ?: 0)
          val latency = "p50 ${ms(it.p50Ms)}, p99 ${ms(it.p99Ms)}"
          add("Largest step" to "${it.agents} agents, ${it.paths} paths at ${rate(it.offeredRate)}: $latency")
          add("Registration" to "the last $added agents in ${"%.1f".format(it.registrationSeconds)} s")
        }
        fit?.let { f ->
          val perPath = estimate?.let { e -> steps.lastOrNull()?.paths?.takeIf { it > 0 }?.let { bytes(e / it) } }
          val budget = perPath?.let { "; the proxy's path budget estimates $it a path" } ?: ""
          add("Heap per agent" to "${bytes(f.slope)} with its ${profile.fleetPathsPerAgent} paths${fitNote(f)}$budget")
        }
        val page = pages.lastOrNull()
        val paths = steps.lastOrNull()?.paths
        if (page != null && paths != null && paths > 0)
          add(
            "Proxy metrics page" to
              "${bytes(page.bytes.toDouble())} in ${page.lines} lines at $paths paths, " +
              "${bytes(page.bytes.toDouble() / paths)} a path: what Prometheus scraping the proxy itself gets",
          )
      },
    charts =
      if (steps.size < 2)
        []
      else
        [
          Chart(
            "Latency by Fleet Size",
            "agents",
            steps.map { "${it.agents}" },
            "ms",
            ["p50" to steps.map { it.p50Ms }, "p99" to steps.map { it.p99Ms }],
          ),
          Chart(
            "Proxy Heap After GC",
            "agents",
            steps.map { "${it.agents}" },
            "MiB",
            ["heap" to steps.map { (it.proxyHeapAfterGcBytes ?: 0L) / MIB }],
          ),
          Chart(
            "Proxy Metrics Page",
            "agents",
            steps.map { "${it.agents}" },
            "MiB",
            ["page" to pages.map { (it?.bytes ?: 0L) / MIB }],
          ),
        ],
  )
}

/** 2. On the full fleet, the rate rises by [RAMP_FACTOR] a step until a step breaks an SLO: the knee is the ceiling. */
suspend fun LoadRun.ceilingRamp(fleetHeld: Boolean): ScenarioResult {
  val targets = targets()
  if (targets.isEmpty()) return ScenarioResult(RAMP, [], ["no fleet to ramp: the fleet ladder started none"])
  val base = profile.prometheusRate(targets.size)
  var knee = if (fleetHeld) base else 0.0
  var offered = maxOf(base * RAMP_FACTOR, profile.rampStartRate)
  val steps = mutableListOf<StepResult>()
  var broke: List<String> = []
  for (i in 0 until profile.rampSteps) {
    val step = openStep(RAMP, rate(offered), targets, offered, profile.rampStepDuration, RAMP_WARMUP)
    steps += step
    broke = Slo.step(step, profile.slo)
    if (broke.isNotEmpty()) break
    knee = offered
    offered *= RAMP_FACTOR
  }
  val ceiling =
    if (broke.isEmpty())
      "at least ${rate(knee)}: every step passed, up to the profile's ${profile.rampSteps}"
    else
      "${rate(knee)}; the step at ${rate(steps.last().offeredRate)} broke: ${broke.joinToString("; ")}"
  val limit = Slo.rampLimit(broke, steps.lastOrNull(), Runtime.getRuntime().availableProcessors())
  return ScenarioResult(
    name = RAMP,
    steps = steps,
    violations = Slo.ceiling(knee, base, profile.minHeadroom),
    facts =
      [
        "Ceiling" to ceiling,
        "Headroom" to "${"%.1f".format(knee / base)}x the fleet's Prometheus rate, ${rate(base)}",
        "Limit" to limit,
      ],
    charts =
      [
        Chart(
          "Achieved Against Offered",
          "offered/s",
          steps.map { num(it.offeredRate) },
          "scrapes/s",
          ["offered" to steps.map { it.offeredRate }, "achieved" to steps.map { it.achievedRate }],
        ),
        Chart(
          "p99 by Offered Rate",
          "offered/s",
          steps.map { num(it.offeredRate) },
          "ms",
          ["p99" to steps.map { it.p99Ms }],
        ),
      ],
  )
}

/**
 * 3. The targets slow to [OVERLOAD_DELAY], and the driver offers twice the proxy's in-flight limit a second, far
 * more than the fleet's agents, each scraping one at a time by default, serve: the proxy must hold its limit, shed the
 * rest with 503s, stay up, and serve the fleet again soon after the load is back to normal.
 */
suspend fun LoadRun.overloadAndRecovery(): ScenarioResult =
  coroutineScope {
    val targets = targets()
    if (targets.isEmpty()) return@coroutineScope ScenarioResult(OVERLOAD, [], ["no fleet to overload"])
    val base = profile.prometheusRate(targets.size)
    val offered = OVERLOAD_DEMAND_FACTOR * PROXY_MAX_IN_FLIGHT / OVERLOAD_DELAY.toDouble(DurationUnit.SECONDS)
    val pingFailures = AtomicInteger()
    setTargetDelay(OVERLOAD_DELAY)
    val pinger =
      launch {
        while (isActive) {
          if (!proxy.ping(PING_TIMEOUT)) pingFailures.incrementAndGet()
          delay(PING_EVERY)
        }
      }
    val overload =
      try {
        openStep(OVERLOAD, "overload, targets answering in $OVERLOAD_DELAY", targets, offered, profile.overloadDuration)
      } finally {
        pinger.cancelAndJoin()
        setTargetDelay(Duration.ZERO)
      }
    val alive = proxy.isAlive
    val steps = mutableListOf(overload)
    var recovery: Duration? = null
    val began = TimeSource.Monotonic.markNow()
    // Recovered from the start of the first step at the Prometheus rate that passes, which showed the fleet served at
    // its SLOs from then on.
    while (alive && recovery == null && began.elapsedNow() < MAX_RECOVERY) {
      val at = began.elapsedNow()
      val step = openStep(OVERLOAD, "recovery from ${seconds(at)}", targets, base, RECOVERY_STEP)
      steps += step
      if (Slo.step(step, profile.slo).isEmpty()) recovery = at
    }
    val shed = overload.statuses[503] ?: 0L
    val shedShare = if (overload.sent == 0L) 0.0 else shed.toDouble() / overload.sent
    val unanswered = overload.errors[Slo.CLIENT_TIMEOUT] ?: 0L
    val proxyTimeouts = (overload.statuses[504] ?: 0L) + (overload.statuses[408] ?: 0L)
    ScenarioResult(
      name = OVERLOAD,
      steps = steps,
      violations = Slo.overload(overload, alive, pingFailures.get(), recovery, MAX_RECOVERY),
      facts =
        [
          "Demand" to
            "${rate(offered)} against targets answering in $OVERLOAD_DELAY: twice the $PROXY_MAX_IN_FLIGHT the " +
            "proxy holds in flight, and far more than ${liveAgents.size} agents scraping one at a time (the default " +
            "maxConcurrentClients) serve, so the proxy holds its limit and refuses the rest",
          "Shed" to "$shed of ${overload.sent} scrapes refused with 503 (${pct(shedShare)})",
          "Timed out" to
            "$unanswered admitted scrapes unanswered at their ${LoadProfile.SCRAPE_TIMEOUT_SECS} s scrape timeout, " +
            "$proxyTimeouts answered 504 or 408",
          "Admin /ping" to
            if (pingFailures.get() ==
              0
            )
              "answered within $PING_TIMEOUT throughout"
              else
              "failed ${pingFailures.get()} times",
          "Recovery" to
            (
              recovery?.let {
              "a $RECOVERY_STEP step at ${rate(base)} starting ${seconds(it)} after the overload passed"
            }
              ?: "none within $MAX_RECOVERY"
            ),
        ],
    )
  }

/**
 * 4. The fleet is scraped at the Prometheus rate for the soak while [CHURN_FRACTION] of it restarts every
 * [CHURN_EVERY]: the other agents' paths must keep to the SLOs throughout, and each restarted agent must serve every
 * path again within [MAX_CHURN_RECOVERY].
 */
suspend fun LoadRun.churnSoak(): ScenarioResult =
  coroutineScope {
    val targets = targets()
    val agents = liveAgents.map { it.index }
    if (agents.isEmpty()) return@coroutineScope ScenarioResult(CHURN, [], ["no fleet to churn"])
    val base = profile.prometheusRate(targets.size)
    val tracker = ChurnTracker()
    val steady = StepStats()
    val churned = StepStats()
    val recoveries = ConcurrentHashMap<Int, Duration>()
    val unrecovered = ConcurrentHashMap.newKeySet<Int>()
    val perRound = ceil(agents.size * CHURN_FRACTION).toInt().coerceAtLeast(1)
    val rounds = ((profile.soakDuration - MAX_CHURN_RECOVERY) / CHURN_EVERY).toInt().coerceAtLeast(1)
    val heapBefore = proxy.heapAfterGc()
    val churner =
      launch {
        repeat(rounds) { round ->
          delay(CHURN_EVERY)
          val batch = (0 until perRound).map { agents[(round * perRound + it) % agents.size] }.distinct()
          batch.forEach { tracker.down(it) }
          restartAgents(batch)
          val restarted = TimeSource.Monotonic.markNow()
          batch.forEach { agent ->
            launch {
              val took = awaitServing(agent, restarted)
              if (took == null) unrecovered += agent else recoveries.merge(agent, took) { a, b -> maxOf(a, b) }
              tracker.up(agent)
            }
          }
        }
      }
    val sink = LoadDriver.Sink { target, due, end -> if (tracker.affected(target.agent, due, end)) churned else steady }
    val soaked =
      openStep(CHURN, "paths of agents not churned", targets, base, profile.soakDuration, stats = steady, sink = sink)
    churner.join()
    val seconds = profile.soakDuration.toDouble(DurationUnit.SECONDS)
    val churnedResult = churned.result(CHURN, "paths of agents while they restarted", tracker.restarts, 0, 0.0, seconds)
    val share = soaked.sent.toDouble() / (soaked.sent + churnedResult.sent).coerceAtLeast(1)
    val steadyResult = soaked.copy(offeredRate = base * share)
    val heapAfter = proxy.heapAfterGc()
    val allRecoveries: Map<Int, Duration?> = recoveries + unrecovered.associateWith { null }
    ScenarioResult(
      name = CHURN,
      steps = [steadyResult, churnedResult],
      violations = Slo.step(steadyResult, profile.slo) + Slo.churnRecovery(allRecoveries, MAX_CHURN_RECOVERY),
      facts =
        [
          "Restarts" to
            "${tracker.restarts}: $perRound of ${agents.size} agents every $CHURN_EVERY for ${profile.soakDuration}",
          "Slowest recovery" to (recoveries.values.maxOrNull()?.let { seconds(it) } ?: "none recovered"),
          "Scrapes caught by a restart" to "${churnedResult.sent}, ${churnedResult.ok} of them good",
          "Proxy heap after GC" to
            "${bytes(heapBefore.toDouble())} before the soak, ${bytes(heapAfter.toDouble())} after",
        ],
    )
  }

/** 5. Every fleet agent stops: the proxy's maps must empty. */
suspend fun LoadRun.fleetTeardown(): ScenarioResult {
  val agents = liveAgents.size
  stopAllAgents()
  val took = awaitDrained()
  return ScenarioResult(
    name = TEARDOWN,
    steps = [],
    violations = if (took ==
      null
    )
      ["the proxy's maps didn't empty within ${LoadRun.DRAIN_TIMEOUT}: ${proxyMaps()}"]
      else
      [],
    facts = ["Drained" to (took?.let { "$agents agents' paths and contexts in ${seconds(it)}" } ?: "no")],
  )
}

/** 6. A few agents, each serving thousands of paths on its one gRPC stream, added step by step. */
suspend fun LoadRun.denseLadder(): ScenarioResult {
  if (liveAgents.isNotEmpty()) stopAllAgents()
  val steps = mutableListOf<StepResult>()
  val violations = mutableListOf<String>()
  for (size in profile.denseAgents) {
    val added = size - liveAgents.size
    if (added > 0)
      startAgents(
        added,
        profile.densePathsPerAgent,
        profile.fleetSeries,
        profile.denseConcurrency,
        profile.fleetTargets == TargetMode.SOURCE,
      )
    val took = awaitRegistered(LoadRun.registrationTimeout(added, added * profile.densePathsPerAgent))
    if (took == null) {
      violations +=
        "[$DENSE: $size agents] the proxy didn't show every agent and path registered in time: ${proxyMaps()}"
      break
    }
    val targets = targets()
    val label = "$size agents x ${profile.densePathsPerAgent} paths"
    val step =
      openStep(
        DENSE,
        label,
        targets,
        profile.prometheusRate(targets.size),
        profile.stepDuration,
        profile.warmup,
        heapAfterGc = true,
      )
        .copy(registrationSeconds = took.toDouble(DurationUnit.SECONDS))
    steps += step
    violations += Slo.step(step, profile.slo)
  }
  val fit = ScalingFit.of(steps.map { it.paths.toDouble() to (it.proxyHeapAfterGcBytes ?: 0L).toDouble() })
  violations += Slo.heapSlope(fit, profile.maxHeapBytesPerDensePath, "path")
  stopAllAgents()
  if (awaitDrained() ==
    null
  )
    violations += "the proxy's maps didn't empty after the dense agents stopped: ${proxyMaps()}"
  return ScenarioResult(
    name = DENSE,
    steps = steps,
    violations = violations,
    facts =
      buildList {
        steps.lastOrNull()?.let {
          add(
            "Largest step" to
              "${it.paths} paths on ${it.agents} agents at ${rate(it.offeredRate)}: p99 ${ms(it.p99Ms)}",
          )
          add("Registration" to "${"%.1f".format(it.registrationSeconds)} s for the last step's new agents")
        }
        fit?.let { add("Heap per path" to "${bytes(it.slope)}${fitNote(it)}") }
        add("Scrapes at once per agent" to "${profile.denseConcurrency} (agent.http.maxConcurrentClients)")
      },
    charts =
      if (steps.size < 2)
        []
      else
        [
          Chart(
            "Proxy Heap After GC by Paths",
            "paths",
            steps.map { "${it.paths}" },
            "MiB",
            ["heap" to steps.map { (it.proxyHeapAfterGcBytes ?: 0L) / MIB }],
          ),
        ],
  )
}

/** 7. Scrapes of growing bodies, gzipped by the agent and sent in chunks once past 32 KB. */
suspend fun LoadRun.payloadSizes(): ScenarioResult {
  val steps = mutableListOf<StepResult>()
  val violations = mutableListOf<String>()
  for (series in profile.payloadSeries) {
    val agents = startAgents(PAYLOAD_AGENTS, PAYLOAD_PATHS, series)
    if (awaitRegistered(LoadRun.registrationTimeout(PAYLOAD_AGENTS, PAYLOAD_AGENTS * PAYLOAD_PATHS)) == null) {
      violations += "[$PAYLOAD: $series series] the proxy didn't show the agents registered in time: ${proxyMaps()}"
      stopAgents(agents)
      break
    }
    val step =
      openStep(PAYLOAD, "$series series", targets(agents), profile.payloadRate, profile.stepDuration, profile.warmup)
    steps += step
    violations += Slo.step(step, profile.payloadSlo)
    stopAgents(agents)
    if (awaitDrained() ==
      null
    )
      violations += "the proxy's maps didn't empty after the $series-series agents stopped: ${proxyMaps()}"
  }
  return ScenarioResult(
    name = PAYLOAD,
    steps = steps,
    violations = violations,
    facts =
      buildList {
        steps.lastOrNull()?.takeIf { it.sent > 0 }?.let {
          add(
            "Largest body" to
              "${bytes(it.bytes.toDouble() / it.sent)} a scrape, " +
              "${bytes(it.bytes / it.seconds)}/s through the proxy, p99 ${ms(it.p99Ms)}",
          )
        }
      },
    charts =
      if (steps.size < 2)
        []
      else
        [
          Chart(
          "p99 by Body Size",
          "series",
          steps.map { it.label.substringBefore(' ') },
          "ms",
          ["p99" to steps.map { it.p99Ms }],
        ),
        ],
  )
}

/**
 * 8. One agent whose targets answer in [CONCURRENCY_DELAY], at each of [CONCURRENCY_LEVELS] scrapes at once, driven as
 * fast as it answers: its throughput must grow with the setting, near the level / delay it allows.
 */
suspend fun LoadRun.agentConcurrency(): ScenarioResult {
  val steps = mutableListOf<StepResult>()
  val violations = mutableListOf<String>()
  val throughput = linkedMapOf<Int, Double>()
  val delayMs = CONCURRENCY_DELAY.toDouble(DurationUnit.MILLISECONDS)
  setTargetDelay(CONCURRENCY_DELAY)
  try {
    for (level in CONCURRENCY_LEVELS) {
      val agents = startAgents(1, CONCURRENCY_PATHS, CONCURRENCY_SERIES, level)
      if (awaitRegistered(LoadRun.registrationTimeout(1, CONCURRENCY_PATHS)) == null) {
        violations += "[$CONCURRENCY: $level] the proxy didn't show the agent registered in time: ${proxyMaps()}"
        stopAgents(agents)
        break
      }
      val workers = 2 * level + CONCURRENCY_WORKER_SLACK
      val step =
        closedStep(
          CONCURRENCY,
          "maxConcurrentClients $level",
          targets(agents),
          workers,
          profile.stepDuration,
          profile.warmup,
        )
      steps += step
      throughput[level] = step.achievedRate
      if (step.successRate < profile.slo.minSuccessRate || step.sentinelMisses > 0)
        violations += "[$CONCURRENCY: $level] success ${pct(step.successRate)}, ${step.sentinelMisses} wrong bodies"
      stopAgents(agents)
      awaitDrained()
    }
  } finally {
    setTargetDelay(Duration.ZERO)
  }
  violations += Slo.concurrency(throughput, delayMs, MIN_CONCURRENCY_EFFICIENCY, MIN_CONCURRENCY_SPEEDUP)
  return ScenarioResult(
    name = CONCURRENCY,
    steps = steps,
    violations = violations,
    facts =
      [
        "Throughput" to
          throughput.entries.joinToString(", ") { (level, t) ->
            "$level at once: ${rate(t)} (ideal ${rate(level * 1_000.0 / delayMs)})"
          },
      ],
    charts =
      if (steps.size < 2)
        []
      else
        [
          Chart(
            "Throughput by maxConcurrentClients",
            "scrapes at once",
            throughput.keys.map { "$it" },
            "scrapes/s",
            ["measured" to throughput.values.toList(), "ideal" to throughput.keys.map { it * 1_000.0 / delayMs }],
          ),
        ],
  )
}

private const val CONCURRENCY_WORKER_SLACK = 4

/** 9. With every agent gone: the proxy's maps are empty, and its heap and threads are back near their baseline. */
suspend fun LoadRun.noLeaks(): ScenarioResult {
  if (liveAgents.isNotEmpty()) stopAllAgents()
  awaitDrained()
  // Idle threads past a pool's core (Dispatchers.IO's, gRPC's executor's) retire a minute or so after the load that
  // started them.
  val cores = Runtime.getRuntime().availableProcessors()
  val settling = TimeSource.Monotonic.markNow()
  var grown = ProxyProcess.threadGrowth(baselineThreadGroups, proxy.threadGroups())
  while (Slo.threadLeaks(grown, cores).isNotEmpty() && settling.elapsedNow() < THREAD_SETTLE) {
    delay(THREAD_POLL)
    grown = ProxyProcess.threadGrowth(baselineThreadGroups, proxy.threadGroups())
  }
  val threads = proxy.threads()
  val heap = proxy.heapAfterGc()
  return ScenarioResult(
    name = LEAKS,
    steps = [],
    violations = Slo.leaks(proxyMaps(), heap, baselineHeapBytes, grown, cores),
    facts =
      [
        "Heap after GC" to "${bytes(heap.toDouble())}, from a baseline of ${bytes(baselineHeapBytes.toDouble())}",
        "Threads" to "$threads, from a baseline of $baselineThreads",
        "Threads added" to (grown.joinToString(", ") { (name, n) -> "$name +$n" }.ifEmpty { "none" }),
      ],
  )
}

private fun seconds(d: Duration) = "%.2f s".format(d.toDouble(DurationUnit.SECONDS))

// A fit's r², which says something only of three points or more: a line meets any two.
private fun fitNote(fit: ScalingFit) = if (fit.points >= 3) " (r² ${"%.2f".format(fit.r2)})" else ""

/**
 * How long after its restart [agent] served every one of its paths again, or null if it didn't within twice the
 * bound. An agent registers its paths one at a time, in the order it was given them (`AgentPathManager.registerPaths`),
 * so its last path serving means every one has registered: that one is probed first, then the first and the middle.
 * Probing all of them, back to back, had each round's restarted agents scrape thousands of paths at once at the large
 * profile, a burst past the system's ceiling that held the driver back and failed the soak's own gates.
 */
private suspend fun LoadRun.awaitServing(
  agent: Int,
  restarted: TimeSource.Monotonic.ValueTimeMark,
): Duration? {
  val deadline = MAX_CHURN_RECOVERY * 2
  val paths = targets([agent])
  val probes = listOfNotNull(paths.lastOrNull(), paths.firstOrNull(), paths.getOrNull(paths.size / 2)).distinct()
  for (target in probes) {
    while (!driver.scrapeOnce(target)) {
      if (restarted.elapsedNow() > deadline) return null
      delay(SERVING_POLL)
    }
  }
  return restarted.elapsedNow()
}

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

import io.prometheus.common.Utils.BYTES_PER_MIB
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
import io.prometheus.load.support.LoadProfile.Companion.LEAK_ROUNDS
import io.prometheus.load.support.LoadProfile.Companion.LEAK_SCRAPE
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

private const val FLEET = "Fleet Ladder"
private const val RAMP = "Ceiling Ramp"
private const val OVERLOAD = "Overload and Recovery"
private const val CHURN = "Churn Soak"
private const val TEARDOWN = "Fleet Teardown"
private const val DENSE = "Dense Agents"
private const val PAYLOAD = "Payload Sizes"
private const val CONCURRENCY = "Agent Concurrency"
private const val LEAKS = "No Leaks"

/**
 * One of the load harness's scenarios: its [name] in the report, the [claim] it proves, which names its test, and what
 * runs it, which returns what it found, its gates' violations among them, and leaves no agent of its own running.
 */
class Scenario(
  val name: String,
  val claim: String,
  val run: suspend LoadRun.() -> ScenarioResult,
)

/**
 * Every scenario, in the order LoadHarnessTest runs them on one [LoadRun]: the fleet ladder grows the fleet the next
 * three load, and the teardown stops it before the dense, payload, and concurrency scenarios start agents of their own.
 */
val SCENARIOS: List<Scenario> =
  listOf(
    Scenario(FLEET, "the fleet ladder keeps latency and the proxy's heap per agent bounded as agents are added") {
      fleetLadder()
    },
    Scenario(RAMP, "the ceiling ramp finds a ceiling well above the fleet's Prometheus rate") { ceilingRamp() },
    Scenario(OVERLOAD, "an overload is shed with 503s, and the proxy recovers once it ends") { overloadAndRecovery() },
    Scenario(CHURN, "agents restarting under load disturb only their own paths, and serve them again quickly") {
      churnSoak()
    },
    Scenario(TEARDOWN, "the proxy lets go of every agent and path once the fleet stops") { fleetTeardown() },
    Scenario(DENSE, "agents with thousands of paths each keep latency and the heap per path bounded") { denseLadder() },
    Scenario(PAYLOAD, "large scrape bodies, gzipped and chunked, pass within their SLOs") { payloadSizes() },
    Scenario(CONCURRENCY, "an agent's throughput grows with the scrapes it runs at once") { agentConcurrency() },
    Scenario(LEAKS, "nothing is left behind as agents come and go: the proxy's maps, heap, and threads settle") {
      noLeaks()
    },
  )

private const val PAYLOAD_AGENTS = 2
private const val PAYLOAD_PATHS = 4
private const val CONCURRENCY_SERIES = 10
private const val CONCURRENCY_WORKER_SLACK = 4
private val RAMP_WARMUP = 2.seconds
private val PING_EVERY = 250.milliseconds
private val PING_TIMEOUT = 1.seconds
private val SERVING_POLL = 100.milliseconds
private val THREAD_POLL = 5.seconds

// What a ladder measured at each of its steps, and the gates they broke.
private class Ladder {
  val steps = mutableListOf<StepResult>()
  val violations = mutableListOf<String>()
}

// Climbs a ladder: at each of [sizes], agents of [pathsPerAgent] paths are added to make that many, and, once the proxy
// shows them registered, every path is scraped at the Prometheus rate, the proxy's heap after a GC read, and [afterStep]
// run. It stops where the proxy doesn't show them in time.
private suspend fun LoadRun.climb(
  scenario: String,
  sizes: List<Int>,
  pathsPerAgent: Int,
  concurrency: Int = 1,
  label: (Int) -> String,
  afterStep: suspend () -> Unit = {},
): Ladder {
  val ladder = Ladder()
  for (size in sizes) {
    val added = size - liveAgents.size
    startAgents(added, pathsPerAgent, profile.fleetSeries, concurrency, profile.fleetTargets)
    val took = registered("$scenario: ${label(size)}", added, pathsPerAgent, ladder.violations) ?: break
    val targets = targets()
    val rate = profile.prometheusRate(targets.size)
    val step =
      openStep(scenario, label(size), targets, rate, profile.stepDuration, profile.warmup, heapAfterGc = true)
        .copy(registrationSeconds = took.toDouble(DurationUnit.SECONDS))
    ladder.steps += step
    ladder.violations += Slo.step(step, profile.slo)
    afterStep()
  }
  return ladder
}

// Has [step] measure [count] agents started for it alone, then stops them and waits for the proxy to let go of them.
// Null, with the violation, when the proxy didn't show them registered in time.
private suspend fun LoadRun.onFreshAgents(
  at: String,
  count: Int,
  paths: Int,
  series: Int,
  concurrency: Int,
  violations: MutableList<String>,
  targetMode: TargetMode = TargetMode.HTTP,
  step: suspend (List<Target>) -> StepResult,
): StepResult? {
  val agents = startAgents(count, paths, series, concurrency, targetMode)
  val result = registered(at, count, paths, violations)?.let { step(targets(agents)) }
  stopAgents(agents)
  drained(at, violations)
  return result
}

// awaitRegistered, adding to [violations], as [at]'s, that the proxy didn't show the agents when it didn't in time.
private suspend fun LoadRun.registered(
  at: String,
  added: Int,
  pathsPerAgent: Int,
  violations: MutableList<String>,
): Duration? =
  awaitRegistered(added, pathsPerAgent).also {
    if (it == null) violations += "[$at] the proxy didn't show every agent and path registered in time: ${proxyMaps()}"
  }

// awaitDrained, adding to [violations], as [at]'s, what the proxy held on to when its maps didn't empty in time.
private suspend fun LoadRun.drained(
  at: String,
  violations: MutableList<String>,
): Duration? =
  awaitDrained().also {
    if (it == null) violations += "[$at] the proxy's maps didn't empty within ${LoadRun.DRAIN_TIMEOUT}: ${proxyMaps()}"
  }

// The proxy's heap after a GC at each of [steps], fit to the [units] it held then.
private fun heapFit(
  steps: List<StepResult>,
  units: (StepResult) -> Int,
) = ScalingFit.of(steps.map { units(it).toDouble() to (it.proxyHeapAfterGcBytes ?: 0L).toDouble() })

private fun mib(bytes: Long?) = (bytes ?: 0L).toDouble() / BYTES_PER_MIB

/**
 * 1. The fleet grows in place, step by step; at each, every path is scraped at the Prometheus rate. After each step,
 * the proxy's whole metrics page is measured too, as Prometheus scraping the proxy gets it: it holds series for each
 * path, so it grows with the fleet.
 */
private suspend fun LoadRun.fleetLadder(): ScenarioResult {
  val pages = mutableListOf<ProxyProcess.PageSize?>()
  val ladder =
    climb(FLEET, profile.fleetAgents, profile.fleetPathsPerAgent, label = { "$it agents" }) {
      pages += proxy.metricsPageSize()
    }
  val steps = ladder.steps
  val violations = ladder.violations
  if (steps.size >= 2)
    violations += Slo.latencyGrowth(steps.first(), steps.last(), profile.maxLatencyGrowth, profile.latencyGrowthFloorMs)
  val fit = heapFit(steps) { it.agents }
  violations += Slo.heapSlope(fit, profile.maxHeapBytesPerFleetAgent, "agent")
  val estimate = runCatching { proxy.pathBytes() }.getOrNull()
  val sizes = steps.map { "${it.agents}" }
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
      [
        Chart(
          "Latency by Fleet Size",
          "agents",
          sizes,
          "ms",
          ["p50" to steps.map { it.p50Ms }, "p99" to steps.map { it.p99Ms }],
        ),
        Chart("Proxy Heap After GC", "agents", sizes, "MiB", ["heap" to steps.map { mib(it.proxyHeapAfterGcBytes) }]),
        Chart("Proxy Metrics Page", "agents", sizes, "MiB", ["page" to pages.map { mib(it?.bytes) }]),
      ],
  ).also { fleetHeld = it.passed }
}

/** 2. On the full fleet, the rate rises by [RAMP_FACTOR] a step until a step breaks an SLO: the knee is the ceiling. */
private suspend fun LoadRun.ceilingRamp(): ScenarioResult {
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
  val limit = Slo.rampLimit(steps.last(), profile.slo, Runtime.getRuntime().availableProcessors())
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
private suspend fun LoadRun.overloadAndRecovery(): ScenarioResult =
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
    val failedPings = pingFailures.get()
    val served =
      recovery?.let { "a $RECOVERY_STEP step at ${rate(base)} starting ${seconds(it)} after the overload passed" }
    ScenarioResult(
      name = OVERLOAD,
      steps = steps,
      violations = Slo.overload(overload, alive, failedPings, recovery, MAX_RECOVERY),
      facts =
        [
          "Demand" to
            "${rate(offered)} against targets answering in $OVERLOAD_DELAY: twice the $PROXY_MAX_IN_FLIGHT the " +
            "proxy holds in flight, and far more than ${liveAgents.size} agents scraping one at a time serve, so the " +
            "proxy holds its limit and refuses the rest",
          "Shed" to "$shed of ${overload.sent} scrapes refused with 503 (${pct(shedShare)})",
          "Timed out" to
            "$unanswered admitted scrapes unanswered at their ${LoadProfile.SCRAPE_TIMEOUT_SECS} s scrape timeout, " +
            "$proxyTimeouts answered 504 or 408",
          "Admin /ping" to
            if (failedPings == 0) "answered within $PING_TIMEOUT throughout" else "failed $failedPings times",
          "Recovery" to (served ?: "none within $MAX_RECOVERY"),
        ],
    )
  }

/**
 * 4. The fleet is scraped at the Prometheus rate for the soak while [CHURN_FRACTION] of it restarts every
 * [CHURN_EVERY]: the other agents' paths must keep to the SLOs throughout, and each restarted agent must serve every
 * path again within [MAX_CHURN_RECOVERY].
 */
private suspend fun LoadRun.churnSoak(): ScenarioResult =
  coroutineScope {
    val targets = targets()
    val agents = liveAgents.map { it.index }
    if (agents.isEmpty()) return@coroutineScope ScenarioResult(CHURN, [], ["no fleet to churn"])
    val base = profile.prometheusRate(targets.size)
    val tracker = ChurnTracker()
    val steady = StepStats()
    val churned = StepStats()
    // Each restarted agent's slowest recovery, infinite when it didn't serve its paths again
    val recoveries = ConcurrentHashMap<Int, Duration>()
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
              recoveries.merge(agent, awaitServing(agent, restarted) ?: Duration.INFINITE) { a, b -> maxOf(a, b) }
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
    ScenarioResult(
      name = CHURN,
      steps = [steadyResult, churnedResult],
      violations = Slo.step(steadyResult, profile.slo) + Slo.churnRecovery(recoveries, MAX_CHURN_RECOVERY),
      facts =
        [
          "Restarts" to
            "${tracker.restarts}: $perRound of ${agents.size} agents every $CHURN_EVERY for ${profile.soakDuration}",
          "Slowest recovery" to
            (recoveries.values.filter { it.isFinite() }.maxOrNull()?.let { seconds(it) } ?: "none recovered"),
          "Scrapes caught by a restart" to "${churnedResult.sent}, ${churnedResult.ok} of them good",
          "Proxy heap after GC" to
            "${bytes(heapBefore.toDouble())} before the soak, ${bytes(heapAfter.toDouble())} after",
        ],
    )
  }

/** 5. Every fleet agent stops: the proxy's maps must empty. */
private suspend fun LoadRun.fleetTeardown(): ScenarioResult {
  val agents = liveAgents.size
  val violations = mutableListOf<String>()
  stopAllAgents()
  val took = drained(TEARDOWN, violations)
  return ScenarioResult(
    name = TEARDOWN,
    steps = [],
    violations = violations,
    facts = ["Drained" to (took?.let { "$agents agents' paths and contexts in ${seconds(it)}" } ?: "no")],
  )
}

/** 6. A few agents, each serving thousands of paths on its one gRPC stream, added step by step. */
private suspend fun LoadRun.denseLadder(): ScenarioResult {
  if (liveAgents.isNotEmpty()) stopAllAgents()
  val perAgent = profile.densePathsPerAgent
  val ladder =
    climb(DENSE, profile.denseAgents, perAgent, profile.denseConcurrency, { "$it agents x $perAgent paths" })
  val steps = ladder.steps
  val violations = ladder.violations
  val fit = heapFit(steps) { it.paths }
  violations += Slo.heapSlope(fit, profile.maxHeapBytesPerDensePath, "path")
  stopAllAgents()
  drained(DENSE, violations)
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
        add("Scrapes at once per agent" to "${profile.denseConcurrency}")
      },
    charts =
      [
        Chart(
          "Proxy Heap After GC by Paths",
          "paths",
          steps.map { "${it.paths}" },
          "MiB",
          ["heap" to steps.map { mib(it.proxyHeapAfterGcBytes) }],
        ),
      ],
  )
}

/** 7. Scrapes of growing bodies, gzipped by the agent and sent in chunks once past 32 KB. */
private suspend fun LoadRun.payloadSizes(): ScenarioResult {
  val steps = mutableListOf<StepResult>()
  val violations = mutableListOf<String>()
  for (series in profile.payloadSeries) {
    val label = "$series series"
    val step =
      onFreshAgents("$PAYLOAD: $label", PAYLOAD_AGENTS, PAYLOAD_PATHS, series, concurrency = 1, violations) { targets ->
        openStep(PAYLOAD, label, targets, profile.payloadRate, profile.stepDuration, profile.warmup)
      } ?: break
    steps += step
    violations += Slo.step(step, profile.payloadSlo)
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
              "${bytes(it.wireBytes.toDouble() / it.sent)} gzipped, " +
              "${bytes(it.bytes / it.seconds)}/s unzipped, p99 ${ms(it.p99Ms)}",
          )
        }
      },
    charts =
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
private suspend fun LoadRun.agentConcurrency(): ScenarioResult {
  val steps = mutableListOf<StepResult>()
  val violations = mutableListOf<String>()
  val delayMs = CONCURRENCY_DELAY.toDouble(DurationUnit.MILLISECONDS)
  setTargetDelay(CONCURRENCY_DELAY)
  try {
    for (level in CONCURRENCY_LEVELS) {
      val label = "$level at once"
      val workers = 2 * level + CONCURRENCY_WORKER_SLACK
      val step =
        onFreshAgents("$CONCURRENCY: $label", 1, CONCURRENCY_PATHS, CONCURRENCY_SERIES, level, violations) { targets ->
          closedStep(CONCURRENCY, label, targets, workers, profile.stepDuration, profile.warmup)
        } ?: break
      steps += step
      violations += Slo.goodScrapes(step, profile.slo)
    }
  } finally {
    setTargetDelay(Duration.ZERO)
  }
  val throughput = CONCURRENCY_LEVELS.zip(steps) { level, step -> level to step.achievedRate }.toMap()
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
      [
        Chart(
          "Throughput by Scrapes at Once",
          "scrapes at once",
          throughput.keys.map { "$it" },
          "scrapes/s",
          ["measured" to throughput.values.toList(), "ideal" to throughput.keys.map { it * 1_000.0 / delayMs }],
        ),
      ],
  )
}

/**
 * 9. The whole fleet starts, is scraped at the Prometheus rate, and stops, [LEAK_ROUNDS] times over: the proxy's maps
 * empty each time, its heap after a GC stops growing from round to round, and its threads end near their baseline. So
 * do the tasks and heap of the farms running Go or Rust agents, which leave nothing behind in the program they ran in.
 */
private suspend fun LoadRun.noLeaks(): ScenarioResult {
  if (liveAgents.isNotEmpty()) stopAllAgents()
  val steps = mutableListOf<StepResult>()
  // Read once each round's agents have gone, where a step's own heap is read with them connected.
  val heaps = mutableListOf<Long>()
  val farmsByRound = mutableListOf<FarmFootprint>()
  val violations = mutableListOf<String>()
  drained(LEAKS, violations)
  val agents = profile.fleetAgents.max()
  val paths = profile.fleetPathsPerAgent
  // No round after a broken gate: the run has failed, and what the proxy held on to would keep the next round's agents
  // from showing as registered until its timeout, minutes at the large profile.
  while (heaps.size < LEAK_ROUNDS && violations.isEmpty()) {
    val label = "round ${heaps.size + 1}"
    val at = "$LEAKS: $label"
    val step =
      onFreshAgents(at, agents, paths, profile.fleetSeries, concurrency = 1, violations, profile.fleetTargets) {
        openStep(LEAKS, label, it, profile.prometheusRate(it.size), LEAK_SCRAPE)
      } ?: break
    steps += step
    heaps += proxy.heapAfterGc()
    farmsFootprint()?.let { farmsByRound += it }
    violations += Slo.goodScrapes(step, profile.slo)
  }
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
  violations += Slo.heapLeak(heaps) + Slo.threadLeaks(grown, cores)
  baselineTasks?.let { violations += Slo.farmLeak(it, farmsByRound) }
  return ScenarioResult(
    name = LEAKS,
    steps = steps,
    violations = violations,
    facts =
      listOfNotNull(
        "Heap after each round" to
          "${heaps.joinToString(", ") { bytes(it.toDouble()) }}, from a baseline of " +
          bytes(baselineHeapBytes.toDouble()),
        "Threads" to "$threads, from a baseline of $baselineThreads",
        "Threads added" to (grown.joinToString(", ") { (name, n) -> "$name +$n" }.ifEmpty { "none" }),
        farmsByRound.takeIf { it.isNotEmpty() }?.let { held ->
          "Farms after each round" to
            "tasks ${held.joinToString(", ") { "${it.tasks}" }}, from $baselineTasks at launch; heap " +
            held.joinToString(", ") { bytes(it.heapBytes.toDouble()) }
        },
      ),
  )
}

private fun seconds(d: Duration) = "%.2f s".format(d.toDouble(DurationUnit.SECONDS))

// A fit's r², which says something only of three points or more: a line meets any two.
private fun fitNote(fit: ScalingFit) = if (fit.points >= 3) " (r² ${"%.2f".format(fit.r2)})" else ""

/**
 * How long after its restart [agent] served every one of its paths again, or null if it didn't within twice the
 * bound. An agent registers its paths in the order it was given them, up to 16 at once
 * (`AgentPathManager.registerPaths`), so its last path serving means every one has registered, or was asked for at the
 * same time as that one, which is probed first, then the first and the middle.
 * Never all of them: at the large profile each round's restarted agents have thousands of paths, and probing those back
 * to back is a burst past the system's ceiling, which holds the driver back and breaks the soak's own gates.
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

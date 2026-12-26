@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

import io.prometheus.common.Utils.BYTES_PER_MIB
import io.prometheus.common.testConfigVals
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit

/** The bounds a load step must keep to pass. */
data class SloLimits(
  /** The share of scrapes that must come back 200 with their own path's body. */
  val minSuccessRate: Double = 0.999,
  /** The bound on the 99th percentile latency, measured from when each scrape was due. */
  val maxP99Ms: Double,
  /** The share of the offered rate that must come back as good scrapes. */
  val minAchievedRatio: Double = 0.97,
  /** Past this lag at the 99th percentile, the driver, not the proxy, set the pace, and the step proves nothing. */
  val maxLagP99Ms: Double = 50.0,
)

/**
 * How the fleet's and the dense agents' paths are served. Each agent opens a connection for each scrape of an HTTP
 * target, and closes it first (Ktor's CIO client), which holds the local port for TIME_WAIT: on one machine, where
 * every agent shares the kernel's ports, macOS runs out at a few hundred scrapes a second, though each agent in
 * production, on a host of its own, wouldn't. So those agents serve in-process sources by default, an embedded agent's
 * `source(path, …)`, which take the same path through the agent but for its HTTP client: the filter, gzip, chunking,
 * and gRPC. A JVM run's payload and concurrency scenarios always scrape HTTP targets, at rates one machine sustains.
 */
enum class TargetMode(
  val description: String,
) {
  SOURCE("in-process sources"),
  HTTP("HTTP targets"),
  ;

  /** This mode as `LOAD_TARGETS` and a farm's start command ([FarmCommand.Start]) write it. */
  val word: String get() = name.lowercase()

  companion object {
    fun of(word: String): TargetMode? = entries.firstOrNull { it.word == word.trim().lowercase() }
  }
}

/**
 * The agent the farms run: the JVM's, in [AgentFarm]s, or the Go or Rust one, in the farms `go/internal/loadfarm` or
 * `rust/internal/loadfarm` makes, each a [program] that `make load-tests` builds first. Those two agents scrape no URL,
 * so their farms serve every path from an in-process source ([LoadProfile.servedAs]).
 */
enum class AgentKind(
  val label: String,
  val program: File? = null,
) {
  JVM("JVM"),
  GO("Go", File("build/go/loadfarm")),
  RUST("Rust", File("rust/target/release/loadfarm")),
  ;

  /** This agent as `LOAD_AGENT` names it. */
  val word: String get() = name.lowercase()

  companion object {
    /** The agent [word] names, spelled exactly so: the Makefile builds a farm for `go` or `rust` and nothing else. */
    fun of(word: String): AgentKind? = entries.firstOrNull { it.word == word }
  }
}

/**
 * One size of load run, chosen with `LOAD_PROFILE`. Each path is scraped once per [interval] at the Prometheus rate, as
 * a Prometheus scraping every path would; the smoke profile shortens it to a second, so its few paths still make a
 * load. The proxy keeps every limit at its default, so a pass shows the defaults scale.
 */
data class LoadProfile(
  val name: String,
  val interval: Duration,
  // The fleet ladder: agents added in place, each serving fleetPathsPerAgent paths of fleetSeries series.
  val fleetAgents: List<Int>,
  val fleetPathsPerAgent: Int,
  val fleetSeries: Int,
  // The dense ladder: a few agents serving thousands of paths each, on one gRPC stream apiece.
  val denseAgents: List<Int>,
  val densePathsPerAgent: Int,
  // Production.md's Sizing & Tuning raises agent.http.maxConcurrentClients for an agent with many endpoints.
  val denseConcurrency: Int,
  val payloadSeries: List<Int>,
  val payloadRate: Double,
  val warmup: Duration,
  val stepDuration: Duration,
  // The ramp starts at the larger of rampStartRate and 1.5 times the fleet's Prometheus rate, and multiplies it by
  // RAMP_FACTOR at most rampSteps - 1 times, stopping at the first step that breaks an SLO: enough steps to climb past
  // the knee on a workstation, so the ramp finds it rather than running out of steps.
  val rampStartRate: Double,
  val rampSteps: Int,
  val rampStepDuration: Duration,
  // The ceiling must reach this many times the fleet's Prometheus rate.
  val minHeadroom: Double,
  val overloadDuration: Duration,
  val soakDuration: Duration,
  val proxyHeap: String,
  val farmHeap: String,
  val agentsPerFarm: Int = DEFAULT_AGENTS_PER_FARM,
  val fleetTargets: TargetMode = TargetMode.SOURCE,
  val agent: AgentKind = AgentKind.JVM,
  // LOAD_JFR: the proxy and any JVM farms record themselves with Java Flight Recorder, in the report's directory.
  val recordJfr: Boolean = false,
  val slo: SloLimits,
  val payloadSlo: SloLimits,
  // The fleet's p50 at its largest step may be at most this many times its smallest step's, unless under the floor.
  val maxLatencyGrowth: Double = 3.0,
  val latencyGrowthFloorMs: Double = 20.0,
  // The proxy's heap after a GC may grow by at most this much per fleet agent (with its paths) and per dense path.
  val maxHeapBytesPerFleetAgent: Double,
  val maxHeapBytesPerDensePath: Double,
) {
  val maxFleetPaths: Int get() = fleetAgents.max() * fleetPathsPerAgent

  /** How this run's agents serve paths a scenario wants served as [targets]: only a JVM agent scrapes HTTP targets. */
  fun servedAs(targets: TargetMode): TargetMode = if (agent == AgentKind.JVM) targets else TargetMode.SOURCE

  /** Every path scraped once per [interval]. */
  fun prometheusRate(paths: Int): Double = paths / interval.toDouble(DurationUnit.SECONDS)

  /** The farms the largest scenario needs. */
  val farmsNeeded: Int get() = (maxOf(fleetAgents.max(), denseAgents.max()) + agentsPerFarm - 1) / agentsPerFarm

  private fun scaled(factor: Double) =
    copy(
      warmup = warmup * factor,
      stepDuration = stepDuration * factor,
      rampStepDuration = rampStepDuration * factor,
      overloadDuration = overloadDuration * factor,
      soakDuration = soakDuration * factor,
    )

  companion object {
    const val DEFAULT_AGENTS_PER_FARM = 250

    // The farms' target servers take LOAD_TARGET_BASE_PORT + farm, a block of ten ports (TestPorts).
    const val MAX_FARMS = 10

    // The ceiling ramp multiplies its rate by this at each step.
    const val RAMP_FACTOR = 1.5

    // Overload: the targets answer after this long, and the driver offers twice the proxy's in-flight limit, its
    // default, per OVERLOAD_DELAY, so half the demand can't get in.
    val OVERLOAD_DELAY = 1.seconds
    val PROXY_MAX_IN_FLIGHT = testConfigVals("").proxy.internal.maxInFlightScrapeRequests
    const val OVERLOAD_DEMAND_FACTOR = 2
    val MAX_RECOVERY = 30.seconds
    val RECOVERY_STEP = 5.seconds

    // Churn: every CHURN_EVERY, CHURN_FRACTION of the fleet (at least one agent) is restarted, and each must serve its
    // paths again within MAX_CHURN_RECOVERY of its restart.
    val CHURN_EVERY = 10.seconds
    const val CHURN_FRACTION = 0.05
    val MAX_CHURN_RECOVERY = 10.seconds

    // Agent concurrency: one agent whose targets answer after CONCURRENCY_DELAY, running each of CONCURRENCY_LEVELS
    // scrapes at once. The delay keeps the most it scrapes, 160 a second, within what one machine's ports sustain
    // (TargetMode), and the agent's own time per scrape a small part of each.
    val CONCURRENCY_LEVELS: List<Int> = [1, 4, 16]
    val CONCURRENCY_DELAY = 100.milliseconds
    const val CONCURRENCY_PATHS = 32
    const val MIN_CONCURRENCY_EFFICIENCY = 0.7
    const val MIN_CONCURRENCY_SPEEDUP = 8.0

    // The driver's own cap on scrapes in flight: above the proxy's, so an overload reaches the proxy's limit.
    const val DRIVER_MAX_IN_FLIGHT = 4096

    // Sent as X-Prometheus-Scrape-Timeout-Seconds, as Prometheus sends its scrape_timeout.
    const val SCRAPE_TIMEOUT_SECS = 10

    // The leak check: the proxy's heap after a GC may grow by LEAK_HEAP_GROWTH_BYTES from the first of LEAK_ROUNDS to
    // the last, each scraping the whole fleet for LEAK_SCRAPE. Growth, not what's left over the baseline: the proxy
    // keeps buffers to reuse, more of them the harder it was pushed, tens of MiB after a large run, but a repeat of the
    // same load adds next to nothing, where a leak adds as much each time. Its threads may exceed the baseline by
    // THREAD_SLACK, once its idle pool threads have retired.
    const val LEAK_ROUNDS = 4
    val LEAK_SCRAPE = 5.seconds
    const val LEAK_HEAP_GROWTH_BYTES = 4 * BYTES_PER_MIB

    // The Go or Rust agents' farms may gain as much heap between those rounds, and may end them with this many more
    // tasks (FarmFootprint) than they launched with: fewer than the agents the rounds start and stop, so one left
    // behind by each agent shows at every profile.
    const val LEAK_TASK_GROWTH = 10
    const val THREAD_SLACK = 20
    val THREAD_SETTLE = 90.seconds

    private const val KIB = 1024.0
    private const val MIB = 1024.0 * KIB

    val PROFILES: Map<String, LoadProfile> =
      listOf(
        LoadProfile(
          name = "smoke",
          interval = 1.seconds,
          fleetAgents = [2, 10],
          fleetPathsPerAgent = 5,
          fleetSeries = 20,
          denseAgents = [1, 2],
          densePathsPerAgent = 200,
          denseConcurrency = 4,
          payloadSeries = [1_000, 10_000],
          payloadRate = 10.0,
          warmup = 2.seconds,
          stepDuration = 8.seconds,
          rampStartRate = 100.0,
          rampSteps = 3,
          rampStepDuration = 5.seconds,
          minHeadroom = 3.0,
          overloadDuration = 8.seconds,
          soakDuration = 25.seconds,
          proxyHeap = "256m",
          farmHeap = "512m",
          slo = SloLimits(maxP99Ms = 500.0),
          payloadSlo = SloLimits(maxP99Ms = 2_000.0),
          maxHeapBytesPerFleetAgent = 2 * MIB,
          maxHeapBytesPerDensePath = 64 * KIB,
        ),
        LoadProfile(
          name = "small",
          interval = 15.seconds,
          fleetAgents = [10, 50, 100],
          fleetPathsPerAgent = 10,
          fleetSeries = 100,
          denseAgents = [1, 3, 5],
          densePathsPerAgent = 2_000,
          denseConcurrency = 8,
          payloadSeries = [1_000, 10_000, 50_000],
          payloadRate = 20.0,
          warmup = 5.seconds,
          stepDuration = 30.seconds,
          rampStartRate = 300.0,
          rampSteps = 12,
          rampStepDuration = 15.seconds,
          minHeadroom = 3.0,
          overloadDuration = 20.seconds,
          soakDuration = 120.seconds,
          proxyHeap = "512m",
          farmHeap = "1g",
          slo = SloLimits(maxP99Ms = 250.0),
          payloadSlo = SloLimits(maxP99Ms = 2_000.0),
          maxHeapBytesPerFleetAgent = 2 * MIB,
          maxHeapBytesPerDensePath = 32 * KIB,
        ),
        LoadProfile(
          name = "medium",
          interval = 15.seconds,
          fleetAgents = [50, 200, 500],
          fleetPathsPerAgent = 20,
          fleetSeries = 100,
          denseAgents = [2, 6, 10],
          densePathsPerAgent = 5_000,
          denseConcurrency = 8,
          payloadSeries = [1_000, 10_000, 100_000],
          payloadRate = 20.0,
          warmup = 10.seconds,
          stepDuration = 45.seconds,
          rampStartRate = 1_000.0,
          rampSteps = 10,
          rampStepDuration = 20.seconds,
          minHeadroom = 3.0,
          overloadDuration = 30.seconds,
          soakDuration = 300.seconds,
          proxyHeap = "1g",
          farmHeap = "2g",
          slo = SloLimits(maxP99Ms = 250.0),
          payloadSlo = SloLimits(maxP99Ms = 3_000.0),
          maxHeapBytesPerFleetAgent = 2 * MIB,
          maxHeapBytesPerDensePath = 32 * KIB,
        ),
        // 99 paths an agent, 99,000 in all: under proxy.internal.maxPathsPerIdentity (100,000, which every agent shares
        // with auth off), so a churned agent's re-registration never meets the limit. The dense ladder stays under it
        // too, and under maxPathsPerAgent (20,000). Each path is scraped every minute, 1,650 a second, since a
        // 15-second interval's 6,600 would take every core of an 18-core workstation (docs/TESTING.md, Measured on
        // macOS), which a run shares with whatever else it runs.
        LoadProfile(
          name = "large",
          interval = 60.seconds,
          fleetAgents = [100, 500, 1_000],
          fleetPathsPerAgent = 99,
          fleetSeries = 100,
          denseAgents = [4, 7, 10],
          densePathsPerAgent = 9_900,
          denseConcurrency = 16,
          payloadSeries = [1_000, 10_000, 100_000],
          payloadRate = 20.0,
          warmup = 15.seconds,
          stepDuration = 60.seconds,
          rampStartRate = 2_000.0,
          rampSteps = 7,
          rampStepDuration = 20.seconds,
          minHeadroom = 1.5,
          overloadDuration = 30.seconds,
          soakDuration = 600.seconds,
          proxyHeap = "2g",
          farmHeap = "3g",
          slo = SloLimits(maxP99Ms = 500.0),
          payloadSlo = SloLimits(maxP99Ms = 3_000.0),
          maxHeapBytesPerFleetAgent = 4 * MIB,
          maxHeapBytesPerDensePath = 32 * KIB,
        ),
      ).associateBy { it.name }

    const val DEFAULT_PROFILE = "small"

    /**
     * The profile `LOAD_PROFILE` names (small by default), with the overrides the other `LOAD_*` variables set:
     * `LOAD_PROXY_HEAP` and `LOAD_FARM_HEAP` (a JVM `-Xmx` value), `LOAD_AGENTS_PER_FARM`, `LOAD_DURATION_SCALE`, which
     * stretches or shrinks every step, `LOAD_P99_MS`, the p99 bound of the steady steps, `LOAD_TARGETS` (`source` or
     * `http`), how the fleet's and dense agents' paths are served, and `LOAD_AGENT` (`jvm`, `go`, or `rust`), the
     * agent the farms run. A Go or Rust farm has no `-Xmx` and scrapes no URL, so its run refuses the settings that say
     * otherwise.
     */
    fun fromEnvironment(env: (String) -> String? = System::getenv): LoadProfile {
      val name = env("LOAD_PROFILE")?.trim()?.lowercase()?.ifEmpty { null } ?: DEFAULT_PROFILE
      var profile =
        requireNotNull(PROFILES[name]) { "Unknown LOAD_PROFILE $name; use one of ${PROFILES.keys.joinToString()}" }
      env("LOAD_PROXY_HEAP")?.let { profile = profile.copy(proxyHeap = heap("LOAD_PROXY_HEAP", it)) }
      env("LOAD_FARM_HEAP")?.let { profile = profile.copy(farmHeap = heap("LOAD_FARM_HEAP", it)) }
      env("LOAD_AGENTS_PER_FARM")?.let {
        profile = profile.copy(agentsPerFarm = positiveInt("LOAD_AGENTS_PER_FARM", it))
      }
      env("LOAD_DURATION_SCALE")?.let { profile = profile.scaled(positiveDouble("LOAD_DURATION_SCALE", it)) }
      env("LOAD_P99_MS")?.let {
        profile = profile.copy(slo = profile.slo.copy(maxP99Ms = positiveDouble("LOAD_P99_MS", it)))
      }
      env("LOAD_TARGETS")?.let { profile = profile.copy(fleetTargets = targetMode(it)) }
      env("LOAD_JFR")?.let { profile = profile.copy(recordJfr = flag("LOAD_JFR", it)) }
      env("LOAD_AGENT")?.let { profile = profile.copy(agent = agentKind(it)) }
      val agent = profile.agent
      if (agent != AgentKind.JVM) {
        require(profile.fleetTargets == TargetMode.SOURCE) {
          "LOAD_TARGETS=http doesn't go with LOAD_AGENT=${agent.word}: a ${agent.label} agent serves only in-process " +
            "sources"
        }
        require(env("LOAD_FARM_HEAP") == null) {
          "LOAD_FARM_HEAP doesn't go with LOAD_AGENT=${agent.word}: it's a JVM's -Xmx, which a ${agent.label} farm " +
            "doesn't have"
        }
      }
      require(profile.farmsNeeded <= MAX_FARMS) {
        "Profile ${profile.name} needs ${profile.farmsNeeded} farms at ${profile.agentsPerFarm} agents each, " +
          "past the $MAX_FARMS target ports TestPorts reserves; raise LOAD_AGENTS_PER_FARM"
      }
      return profile
    }

    private fun targetMode(value: String): TargetMode =
      requireNotNull(TargetMode.of(value)) { "LOAD_TARGETS must be source or http: $value" }

    private fun agentKind(value: String): AgentKind =
      requireNotNull(AgentKind.of(value)) { "LOAD_AGENT must be jvm, go, or rust: $value" }

    private fun flag(
      name: String,
      value: String,
    ): Boolean =
      requireNotNull(value.trim().lowercase().toBooleanStrictOrNull()) { "$name must be true or false: $value" }

    private fun heap(
      name: String,
      value: String,
    ): String =
      value.trim().also {
        require(Regex("""\d+[kKmMgG]?""").matches(it)) { "$name must be a heap size, such as 512m: $value" }
      }

    private fun positiveInt(
      name: String,
      value: String,
    ): Int =
      requireNotNull(value.trim().toIntOrNull()?.takeIf { it > 0 }) { "$name must be a positive integer: $value" }

    private fun positiveDouble(
      name: String,
      value: String,
    ): Double =
      requireNotNull(value.trim().toDoubleOrNull()?.takeIf { it > 0 }) { "$name must be a positive number: $value" }
  }
}

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.common.TestPorts.LOAD_TARGET_BASE_PORT
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import jdk.jfr.Recording
import java.io.File
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

/**
 * One load run: the proxy process, the agent farms, the driver, and the report, shared by the scenarios
 * ([Scenarios.kt][fleetLadder]) in the order the spec runs them. It starts agents on the farms in blocks, a farm at a
 * time filling up to [LoadProfile.agentsPerFarm] before the next is launched, and knows which agents are running, so
 * it can wait for the proxy to show them all registered and build the scrapes of their paths.
 */
class LoadRun(
  val profile: LoadProfile,
  reportRoot: File = File("build/reports/load"),
) : AutoCloseable {
  data class LiveAgent(
    val index: Int,
    val farm: FarmProcess,
    val paths: Int,
  )

  val report = LoadReport(profile, LoadReport.newDir(reportRoot, profile))
  val driver = LoadDriver()

  lateinit var proxy: ProxyProcess
    private set

  private val farms = mutableListOf<FarmProcess>()
  private val live = sortedMapOf<Int, LiveAgent>()
  private var nextAgent = 0
  private lateinit var logback: File
  private var driverRecording: Recording? = null

  var baselineHeapBytes = 0L
    private set
  var baselineThreads = 0
    private set
  var baselineThreadGroups: Map<String, Int> = mapOf()
    private set

  // Stops the children if the test JVM is stopped before afterSpec runs; a farm also exits once its stdin closes.
  private val shutdownHook = thread(start = false, name = "load-run-shutdown") { stopChildren() }

  val liveAgents: List<LiveAgent> get() = live.values.toList()

  /** Checks the ports are free, starts the proxy, and measures its baseline heap and threads. */
  suspend fun start() {
    report.dir.mkdirs()
    val ports = ProxyProcess.PORTS + (0 until LoadProfile.MAX_FARMS).map { LOAD_TARGET_BASE_PORT + it }
    val busy = ChildJvm.portsInUse(ports)
    check(busy.isEmpty()) {
      "the load harness's ports $busy are in use, by another load run or something else; " +
        "`lsof -nP -iTCP:<port> -sTCP:LISTEN` names what holds one"
    }
    Runtime.getRuntime().addShutdownHook(shutdownHook)
    logback = ChildJvm.writeLogbackConfig(report.dir)
    logger.info { "Load run ${profile.name}: report in ${report.dir}" }
    if (profile.recordJfr) driverRecording = ChildJvm.recordSelf(File(report.dir, DRIVER_RECORDING))
    proxy = ProxyProcess.start(ProxyProcess.JAR, profile.proxyHeap, report.dir, logback, profile.recordJfr)
    baselineHeapBytes = proxy.heapAfterGc()
    baselineThreads = proxy.threads()
    baselineThreadGroups = proxy.threadGroups()
  }

  /**
   * Starts [count] agents, each serving [paths] paths of [series] series, scraping [concurrency] at once, and returns
   * their indexes. The farms are sent their blocks at once.
   */
  suspend fun startAgents(
    count: Int,
    paths: Int,
    series: Int,
    concurrency: Int = 1,
    inProcess: Boolean = false,
  ): List<Int> {
    val blocks = mutableListOf<Pair<FarmProcess, IntRange>>()

    // What each farm runs, and what this call has planned for it.
    fun used(farm: FarmProcess) =
      live.values.count { it.farm == farm } + blocks.filter { it.first == farm }.sumOf { it.second.count() }
    var remaining = count
    while (remaining > 0) {
      val farm = farms.firstOrNull { used(it) < profile.agentsPerFarm } ?: launchFarm()
      val n = minOf(profile.agentsPerFarm - used(farm), remaining)
      blocks += farm to (nextAgent until nextAgent + n)
      nextAgent += n
      remaining -= n
    }
    onFarms(blocks) { farm, range ->
      farm.send(
        FarmCommand.Start(range.first, range.count(), paths, series, concurrency, inProcess),
        lifecycleTimeout(range.count()),
      )
    }
    blocks.forEach { (farm, range) -> range.forEach { live[it] = LiveAgent(it, farm, paths) } }
    return blocks.flatMap { it.second }
  }

  /** Stops [agents]. */
  suspend fun stopAgents(agents: Collection<Int>) {
    val byFarm =
      agents.mapNotNull { live[it] }.groupBy { it.farm }.map { (farm, list) -> farm to list.map { it.index } }
    onFarms(byFarm) { farm, indexes -> farm.send(FarmCommand.Stop(indexes), lifecycleTimeout(indexes.size)) }
    agents.forEach { live.remove(it) }
  }

  /** Stops every agent on every farm. */
  suspend fun stopAllAgents() {
    onFarms(farms.map { it to Unit }) { farm, _ ->
      farm.send(FarmCommand.StopAll, lifecycleTimeout(profile.agentsPerFarm))
    }
    live.clear()
  }

  /** Restarts [agents] at once, each with the paths it had, and returns once each has started again. */
  suspend fun restartAgents(agents: Collection<Int>) {
    val byFarm =
      agents.mapNotNull { live[it] }.groupBy { it.farm }.map { (farm, list) -> farm to list.map { it.index } }
    onFarms(byFarm) { farm, indexes -> farm.send(FarmCommand.Restart(indexes), lifecycleTimeout(indexes.size)) }
  }

  /** Has every target answer after [delay]. */
  suspend fun setTargetDelay(delay: Duration) {
    onFarms(
      farms.map {
      it to Unit
    },
    ) { farm, _ -> farm.send(FarmCommand.Delay(delay.inWholeMilliseconds), COMMAND_TIMEOUT) }
  }

  /**
   * Waits, up to [timeout], for the proxy to show every running agent connected and every path of theirs registered,
   * and returns how long that took, or null if it didn't happen in time.
   */
  suspend fun awaitRegistered(timeout: Duration): Duration? {
    val agents = live.size.toDouble()
    val paths = live.values.sumOf { it.paths }.toDouble()
    return awaitProxy(timeout, [AGENT_MAP, PATH_MAP]) { m ->
      m.value(AGENT_MAP) == agents && m.value(PATH_MAP) == paths
    }
  }

  /** Waits, up to [timeout], for the proxy's maps to empty once its agents have gone; how long it took, or null. */
  suspend fun awaitDrained(timeout: Duration = DRAIN_TIMEOUT): Duration? =
    awaitProxy(timeout, DRAIN_MAPS) { m -> DRAIN_MAPS.all { m.value(it) == 0.0 } }

  /** The proxy's maps, as [awaitDrained] checks them. */
  suspend fun proxyMaps(): Map<String, Double?> =
    proxy.metrics(*DRAIN_MAPS.toTypedArray()).let { m -> DRAIN_MAPS.associateWith { m.value(it) } }

  private suspend fun awaitProxy(
    timeout: Duration,
    names: List<String>,
    done: (MetricsText) -> Boolean,
  ): Duration? {
    val started = TimeSource.Monotonic.markNow()
    while (started.elapsedNow() < timeout) {
      if (runCatching { done(proxy.metrics(*names.toTypedArray())) }.getOrDefault(false)) return started.elapsedNow()
      check(proxy.isAlive) { "the proxy process has exited; ${proxy.logTail()}" }
      delay(POLL)
    }
    return null
  }

  /** The scrape of each path of [agents]. */
  fun targets(agents: Collection<Int> = live.keys): List<Target> =
    agents.mapNotNull { live[it] }.flatMap { agent ->
      (0 until agent.paths).map { p ->
        Target(
          url = "${ProxyProcess.HTTP_BASE}/${FarmTargets.pathName(agent.index, p)}",
          sentinel = FarmTargets.sentinel(agent.index, p),
          agent = agent.index,
        )
      }
    }

  /**
   * One open-loop step: [targets] scraped at [rate] for [duration], after a [warmup] at the same rate whose numbers are
   * dropped. With [heapAfterGc], the proxy's heap after a GC is measured once it ends.
   */
  suspend fun openStep(
    scenario: String,
    label: String,
    targets: List<Target>,
    rate: Double,
    duration: Duration,
    warmup: Duration = Duration.ZERO,
    heapAfterGc: Boolean = false,
    stats: StepStats = StepStats(),
    sink: LoadDriver.Sink = LoadDriver.Sink { _, _, _ -> stats },
  ): StepResult {
    if (warmup > Duration.ZERO) driver.openLoop(targets, rate, warmup, StepStats())
    val cpu = cpuSnapshot()
    driver.openLoop(targets, rate, duration, stats, sink)
    return finish(
      stats.result(scenario, label, agentsOf(targets), targets.size, rate, duration.toDouble(DurationUnit.SECONDS)),
      cpu,
      heapAfterGc,
    )
  }

  /** One closed-loop step: [workers] scraping [targets] as fast as they're answered for [duration]. */
  suspend fun closedStep(
    scenario: String,
    label: String,
    targets: List<Target>,
    workers: Int,
    duration: Duration,
    warmup: Duration = Duration.ZERO,
  ): StepResult {
    if (warmup > Duration.ZERO) driver.closedLoop(targets, workers, warmup, StepStats())
    val stats = StepStats()
    val cpu = cpuSnapshot()
    driver.closedLoop(targets, workers, duration, stats)
    return finish(
      stats.result(scenario, label, agentsOf(targets), targets.size, 0.0, duration.toDouble(DurationUnit.SECONDS)),
      cpu,
      false,
    )
  }

  private suspend fun finish(
    result: StepResult,
    cpu: CpuSnapshot,
    heapAfterGc: Boolean,
  ): StepResult =
    result.copy(
      cpu = cpu.usage(),
      driverGcPauseSeconds = cpu.driverGcPauses().toDouble(DurationUnit.SECONDS),
      proxyHeapAfterGcBytes = if (heapAfterGc) proxy.heapAfterGc() else null,
      proxyThreads = runCatching { proxy.threads() }.getOrNull(),
    )

  private fun agentsOf(targets: List<Target>) = targets.map { it.agent }.distinct().size

  private suspend fun cpuSnapshot() =
    CpuSnapshot.take(
      mapOf(
        "proxy" to { proxy.cpu() },
        "farms" to { farmsCpu() },
        "driver" to { ChildJvm.ownCpu() },
      ),
    )

  // The farms' CPU time together, asked of each at once; null if any can't say, rather than a sum that's too small.
  private suspend fun farmsCpu(): Duration? =
    withContext(Dispatchers.IO) {
      farms.map {
        async {
          it.cpu()
        }
      }.awaitAll().let { all -> if (null in all) null else all.filterNotNull().fold(Duration.ZERO, Duration::plus) }
    }

  // The next farm, launched when every farm running is full.
  private fun launchFarm(): FarmProcess {
    check(farms.size < LoadProfile.MAX_FARMS) {
      "more than ${LoadProfile.MAX_FARMS} farms needed; raise LOAD_AGENTS_PER_FARM"
    }
    val index = farms.size
    val farm =
      FarmProcess.launch(
        index,
        LOAD_TARGET_BASE_PORT + index,
        ProxyProcess.AGENT_ENDPOINT,
        profile.farmHeap,
        report.dir,
        logback,
        profile.recordJfr,
      )
    farms += farm
    return farm
  }

  private suspend fun <T> onFarms(
    work: List<Pair<FarmProcess, T>>,
    action: (FarmProcess, T) -> Unit,
  ) {
    withContext(Dispatchers.IO) {
      coroutineScope { work.map { (farm, item) -> async { action(farm, item) } }.awaitAll() }
    }
  }

  override fun close() {
    runCatching { report.write() }
    stopChildren()
    runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
    driver.close()
    driverRecording?.let { recording -> runCatching { recording.stop() }.also { recording.close() } }
  }

  @Synchronized
  private fun stopChildren() {
    farms.forEach { runCatching { it.close() } }
    farms.clear()
    if (::proxy.isInitialized) runCatching { proxy.close() }
  }

  /** CPU used by each process since the snapshot, in cores. */
  private class CpuSnapshot private constructor(
    private val sources: Map<String, suspend () -> Duration?>,
    private val before: Map<String, Duration?>,
  ) {
    private val started = TimeSource.Monotonic.markNow()
    private val gcBefore = ChildJvm.ownGcPauses()

    /** The time the driver's collectors stopped it since the snapshot. */
    fun driverGcPauses(): Duration = ChildJvm.ownGcPauses() - gcBefore

    // Each source's cores over the step, then the cores the rest of the machine kept busy meanwhile.
    suspend fun usage(): List<ProcessCpu> {
      val wall = started.elapsedNow().toDouble(DurationUnit.SECONDS)
      val machine = ChildJvm.machineBusyCores()
      val own =
        sources.mapNotNull { (name, source) ->
          val was = before[name] ?: return@mapNotNull null
          val now = source() ?: return@mapNotNull null
          ProcessCpu(name, (now - was).toDouble(DurationUnit.SECONDS) / wall)
        }
      val other = machine?.takeIf { own.size == sources.size }?.let { maxOf(0.0, it - own.sumOf(ProcessCpu::cores)) }
      return own + listOfNotNull(other?.let { ProcessCpu(ProcessCpu.OTHER, it) })
    }

    companion object {
      // Starts the machine's window too, after reading the sources, so it covers the step as theirs do.
      suspend fun take(sources: Map<String, suspend () -> Duration?>) =
        CpuSnapshot(sources, sources.mapValues { it.value() }).also { ChildJvm.machineBusyCores() }
    }
  }

  companion object {
    private const val DRIVER_RECORDING = "driver.jfr"
    private val logger = logger {}
    const val AGENT_MAP = "proxy_agent_map_size"
    const val PATH_MAP = "proxy_path_map_size"
    val DRAIN_MAPS = [AGENT_MAP, PATH_MAP, "proxy_scrape_map_size", "proxy_chunk_context_map_size"]
    val DRAIN_TIMEOUT = 30.seconds
    private val COMMAND_TIMEOUT = 30.seconds
    private val POLL = 250.milliseconds

    // A start or stop of [agents] agents: a minute, and more for a big block.
    fun lifecycleTimeout(agents: Int): Duration = 60.seconds + (agents * 200).milliseconds

    /** How long [agents] new agents with [paths] paths in all may take to show registered. */
    fun registrationTimeout(
      agents: Int,
      paths: Int,
    ): Duration = 60.seconds + (agents * 100).milliseconds + (paths * 2).milliseconds
  }
}

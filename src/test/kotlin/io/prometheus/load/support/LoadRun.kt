@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.common.TestPorts.LOAD_TARGET_BASE_PORT
import io.prometheus.containers.support.sampleValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import jdk.jfr.Recording
import java.io.File
import java.net.URI
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

/**
 * One load run: the proxy process, the agent farms, the driver, and the report, shared by the scenarios ([SCENARIOS])
 * in the order the spec runs them. It starts agents on the farms in blocks, a farm at a time filling up to
 * [LoadProfile.agentsPerFarm] before the next is launched, and knows which agents are running, so it can wait for the
 * proxy to show them all registered and build the scrapes of their paths.
 */
class LoadRun(
  val profile: LoadProfile,
) : AutoCloseable {
  data class LiveAgent(
    val index: Int,
    val farm: FarmProcess,
    val paths: Int,
  )

  val report = LoadReport(profile, LoadReport.newDir(REPORT_ROOT, profile))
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

  /** The goroutines the Go farms had together as each launched, before any agent of theirs; null for JVM farms. */
  var baselineGoroutines: Int? = null
    private set

  // Stops the children if the test JVM is stopped before afterSpec runs; a farm also exits once its stdin closes.
  private val shutdownHook = thread(start = false, name = "load-run-shutdown") { stopChildren() }

  val liveAgents: List<LiveAgent> get() = live.values.toList()

  /** Whether the fleet ladder kept every gate, so the ceiling is at least the fleet's Prometheus rate. */
  var fleetHeld = false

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
    proxy = ProxyProcess.start(profile.proxyHeap, report.dir, logback, profile.recordJfr)
    baselineHeapBytes = proxy.heapAfterGc()
    baselineThreads = proxy.threads()
    baselineThreadGroups = proxy.threadGroups()
  }

  /**
   * Starts [count] agents, each serving [paths] paths of [series] series as [targets], or as the profile's agent can
   * ([LoadProfile.servedAs]), scraping [concurrency] at once, and returns their indexes. The farms are sent their
   * blocks at once.
   */
  suspend fun startAgents(
    count: Int,
    paths: Int,
    series: Int,
    concurrency: Int = 1,
    targets: TargetMode = TargetMode.HTTP,
  ): List<Int> {
    // Each farm's block: what this call starts on it, which fills it unless the agents run out.
    val blocks = mutableMapOf<FarmProcess, IntRange>()

    fun room(farm: FarmProcess) =
      profile.agentsPerFarm - live.values.count { it.farm == farm } - (blocks[farm]?.count() ?: 0)

    var remaining = count
    while (remaining > 0) {
      val farm = farms.firstOrNull { room(it) > 0 } ?: launchFarm()
      val n = minOf(room(farm), remaining)
      blocks[farm] = nextAgent until nextAgent + n
      nextAgent += n
      remaining -= n
    }
    atOnce(blocks.entries) { (farm, range) ->
      farm.send(
        FarmCommand.Start(range.first, range.count(), paths, series, concurrency, profile.servedAs(targets)),
        lifecycleTimeout(range.count()),
      )
    }
    blocks.forEach { (farm, range) -> range.forEach { live[it] = LiveAgent(it, farm, paths) } }
    return blocks.values.flatten()
  }

  /** Stops [agents]. */
  suspend fun stopAgents(agents: Collection<Int>) {
    sendByFarm(agents) { FarmCommand.Stop(it) }
    agents.forEach { live.remove(it) }
  }

  /** Stops every agent on every farm. */
  suspend fun stopAllAgents() {
    atOnce(farms) { it.send(FarmCommand.StopAll, lifecycleTimeout(profile.agentsPerFarm)) }
    live.clear()
  }

  /** Restarts [agents] at once, each with the paths it had, and returns once each has started again. */
  suspend fun restartAgents(agents: Collection<Int>) = sendByFarm(agents) { FarmCommand.Restart(it) }

  /** Has every target answer after [delay]. */
  suspend fun setTargetDelay(delay: Duration) {
    atOnce(farms) { it.send(FarmCommand.Delay(delay.inWholeMilliseconds), COMMAND_TIMEOUT) }
  }

  // Sends each farm running any of [agents] the [command] for those it runs.
  private suspend fun sendByFarm(
    agents: Collection<Int>,
    command: (List<Int>) -> FarmCommand,
  ) {
    val byFarm = agents.mapNotNull { live[it] }.groupBy({ it.farm }, { it.index })
    atOnce(byFarm.entries) { (farm, indexes) -> farm.send(command(indexes), lifecycleTimeout(indexes.size)) }
  }

  /**
   * Waits for the proxy to show every running agent connected and every path of theirs registered, as long as [added]
   * new agents of [pathsPerAgent] paths each may take, and returns how long that took, or null if it didn't happen.
   */
  suspend fun awaitRegistered(
    added: Int,
    pathsPerAgent: Int,
  ): Duration? {
    val agents = live.size.toDouble()
    val paths = live.values.sumOf { it.paths }.toDouble()
    return awaitMaps(registrationTimeout(added, added * pathsPerAgent)) { maps ->
      maps[AGENT_MAP] == agents && maps[PATH_MAP] == paths
    }
  }

  /** Waits, up to [DRAIN_TIMEOUT], for the proxy's maps to empty once its agents have gone; how long, or null. */
  suspend fun awaitDrained(): Duration? = awaitMaps(DRAIN_TIMEOUT) { maps -> maps.values.all { it == 0.0 } }

  /** The sizes of the proxy's maps, by their metrics' names: its agents, paths, scrapes, and chunked transfers. */
  suspend fun proxyMaps(): Map<String, Double> =
    proxy.metrics(MAPS).let { page -> MAPS.associateWith { page.sampleValue(it) } }

  private suspend fun awaitMaps(
    timeout: Duration,
    done: (Map<String, Double>) -> Boolean,
  ): Duration? {
    val started = TimeSource.Monotonic.markNow()
    while (started.elapsedNow() < timeout) {
      if (runCatching { done(proxyMaps()) }.getOrDefault(false)) return started.elapsedNow()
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
          uri = URI.create("${ProxyProcess.HTTP_BASE}/${FarmTargets.pathName(agent.index, p)}"),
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
  private suspend fun farmsCpu(): Duration? {
    val all = atOnce(farms) { it.cpu() }
    return if (null in all) null else all.filterNotNull().fold(Duration.ZERO, Duration::plus)
  }

  /** What the Go farms hold together; null for JVM farms, which don't say, as [baselineGoroutines] is. */
  suspend fun farmsFootprint(): FarmFootprint? {
    if (baselineGoroutines == null) return null
    val each = atOnce(farms) { it.held() }
    return FarmFootprint(each.sumOf { it.goroutines }, each.sumOf { it.heapBytes })
  }

  // The next farm, launched when every farm running is full.
  private fun launchFarm(): FarmProcess {
    check(farms.size < LoadProfile.MAX_FARMS) {
      "more than ${LoadProfile.MAX_FARMS} farms needed; raise LOAD_AGENTS_PER_FARM"
    }
    val farm = FarmProcess.launch(farms.size, profile, ProxyProcess.AGENT_ENDPOINT, report.dir, logback)
    farms += farm
    if (profile.agent == AgentKind.GO) baselineGoroutines = (baselineGoroutines ?: 0) + farm.held().goroutines
    return farm
  }

  // What [action], which waits on a farm's reply, returns for each of [items], run on all of them at once.
  private suspend fun <T, R> atOnce(
    items: Collection<T>,
    action: (T) -> R,
  ): List<R> = withContext(Dispatchers.IO) { items.map { async { action(it) } }.awaitAll() }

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
    private val REPORT_ROOT = File("build/reports/load")
    private val logger = logger {}
    private const val AGENT_MAP = "proxy_agent_map_size"
    private const val PATH_MAP = "proxy_path_map_size"
    private val MAPS: List<String> = [AGENT_MAP, PATH_MAP, "proxy_scrape_map_size", "proxy_chunk_context_map_size"]
    val DRAIN_TIMEOUT = 30.seconds
    private val COMMAND_TIMEOUT = 30.seconds
    private val POLL = 250.milliseconds

    // A start or stop of [agents] agents: a minute, and more for a big block.
    private fun lifecycleTimeout(agents: Int): Duration = 60.seconds + (agents * 200).milliseconds

    // How long [agents] new agents with [paths] paths in all may take to show registered.
    private fun registrationTimeout(
      agents: Int,
      paths: Int,
    ): Duration = 60.seconds + (agents * 100).milliseconds + (paths * 2).milliseconds
  }
}

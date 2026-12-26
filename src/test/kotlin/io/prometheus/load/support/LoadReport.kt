@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.lang.management.ManagementFactory
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** A chart of one scenario's steps, drawn in the report as a Mermaid `xychart-beta`, one line per series. */
data class Chart(
  val title: String,
  val xLabel: String,
  val xs: List<String>,
  val yLabel: String,
  val lines: List<Pair<String, List<Double>>>,
)

/** What one scenario found: its steps, the gates it broke (none when it passed), and the facts the report shows. */
data class ScenarioResult(
  val name: String,
  val steps: List<StepResult>,
  val violations: List<String>,
  val facts: List<Pair<String, String>> = emptyList(),
  val charts: List<Chart> = emptyList(),
) {
  val passed: Boolean get() = violations.isEmpty()
}

/**
 * The load run's report, in [dir]: `report.md`, for people (the workflow appends it to its job summary), and
 * `results.json`, every step's numbers. Both are rewritten as each scenario ends, so a run that fails or is stopped
 * part way still leaves what it measured.
 */
class LoadReport(
  private val profile: LoadProfile,
  val dir: File,
  private val environment: List<Pair<String, String>> = environment(profile),
  // The scenarios a whole run takes, so a report of a run stopped part way, or filtered, names those it didn't.
  private val planned: List<String> = SCENARIOS.map { it.name },
) {
  private val scenarios = mutableListOf<ScenarioResult>()

  @Synchronized
  fun add(result: ScenarioResult) {
    scenarios += result
    write()
  }

  @Synchronized
  fun write() {
    dir.mkdirs()
    File(dir, REPORT_FILE).writeText(markdown())
    File(dir, RESULTS_FILE).writeText(json().toString())
  }

  @Synchronized
  fun markdown(): String =
    buildString {
      val failed = scenarios.count { !it.passed }
      val agent = if (profile.agent == AgentKind.JVM) "" else ", ${profile.agent.label} Agent"
      appendLine("# Load Report: ${profile.name} Profile$agent")
      appendLine()
      val notRun = planned - scenarios.map { it.name }.toSet()
      appendLine(
        "**Result: ${if (failed == 0) "PASS" else "FAIL"}** " +
          "(${scenarios.size - failed} of ${scenarios.size} scenarios passed)" +
          (if (notRun.isEmpty()) "" else ". Not run: ${notRun.joinToString(", ")}"),
      )
      appendLine()
      appendLine("| | |")
      appendLine("|---|---|")
      environment.forEach { (k, v) -> appendLine("| $k | ${cell(v)} |") }
      appendLine()
      appendLine("## Scenarios")
      appendLine()
      appendLine("| Scenario | Result | Findings |")
      appendLine("|---|---|---|")
      scenarios.forEach { s ->
        val findings = s.facts.joinToString("; ") { (k, v) -> "$k: $v" }
        appendLine("| ${s.name} | ${if (s.passed) "pass" else "**FAIL**"} | ${cell(findings)} |")
      }
      scenarios.forEach { appendScenario(it) }
    }

  private fun StringBuilder.appendScenario(s: ScenarioResult) {
    appendLine()
    appendLine("## ${s.name}")
    appendLine()
    if (!s.passed) {
      appendLine("Gates broken:")
      appendLine()
      s.violations.forEach { appendLine("- ${it.replace("\n", " ")}") }
      appendLine()
    }
    s.facts.forEach { (k, v) -> appendLine("- **$k:** $v") }
    if (s.facts.isNotEmpty()) appendLine()
    if (s.steps.isNotEmpty()) {
      appendLine(
        "| Step | Agents | Paths | Offered/s | Achieved/s | Success | p50 ms | p99 ms | Max ms | " +
          "Failures | Proxy heap after GC | Proxy threads | CPU (cores) |",
      )
      appendLine("|---|--:|--:|--:|--:|--:|--:|--:|--:|---|--:|--:|---|")
      s.steps.forEach { appendLine(row(it)) }
    }
    // One step makes no line to draw.
    s.charts.filter { it.xs.size > 1 }.forEach { appendChart(it) }
  }

  private fun row(r: StepResult): String {
    val failures =
      (
        r.statuses.map { (k, v) -> "$k: $v" } +
        r.errors.map { (k, v) -> "$k: $v" + (r.errorMessages[k]?.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: "") } +
        listOfNotNull(r.sentinelMisses.takeIf { it > 0 }?.let { "wrong body: $it" }) +
        listOfNotNull(r.shed.takeIf { it > 0 }?.let { "not sent: $it" })
      )
        .joinToString(", ")
        .ifEmpty { "none" }
    val cpu = r.cpu.joinToString(", ") { "${it.process} ${"%.2f".format(it.cores)}" }
    return "| ${cell(r.label)} | ${r.agents} | ${r.paths} | ${num(r.offeredRate)} | ${num(r.achievedRate)} | " +
      "${Slo.pct(r.successRate)} | ${num(r.p50Ms)} | ${num(r.p99Ms)} | ${num(r.maxMs)} | ${cell(failures)} | " +
      "${r.proxyHeapAfterGcBytes?.let { Slo.bytes(it.toDouble()) } ?: ""} | ${r.proxyThreads ?: ""} | ${cell(cpu)} |"
  }

  private fun StringBuilder.appendChart(chart: Chart) {
    appendLine()
    appendLine("```mermaid")
    appendLine("xychart-beta")
    appendLine("    title \"${chart.title}\"")
    val xs = chart.xs.joinToString(", ") { "\"$it\"" }
    appendLine("""    x-axis "${chart.xLabel}" [$xs]""")
    appendLine("    y-axis \"${chart.yLabel}\"")
    chart.lines.forEach { (_, values) -> appendLine("    line [${values.joinToString(", ") { num(it) }}]") }
    appendLine("```")
    appendLine()
    appendLine("Lines, in order: ${chart.lines.joinToString(", ") { it.first }}.")
  }

  @Synchronized
  fun json(): JsonObject =
    buildJsonObject {
      putJsonObject("environment") { environment.forEach { (k, v) -> put(k, v) } }
      put("passed", scenarios.all { it.passed })
      putJsonArray("scenarios") {
        scenarios.forEach { s ->
          add(
            buildJsonObject {
              put("name", s.name)
              put("passed", s.passed)
              put("violations", JsonArray(s.violations.map { JsonPrimitive(it) }))
              putJsonObject("facts") { s.facts.forEach { (k, v) -> put(k, v) } }
              put("steps", buildJsonArray { s.steps.forEach { add(stepJson(it)) } })
            },
          )
        }
      }
    }

  private fun stepJson(r: StepResult): JsonObject =
    buildJsonObject {
      put("label", r.label)
      put("agents", r.agents)
      put("paths", r.paths)
      put("offeredRate", r.offeredRate)
      put("achievedRate", r.achievedRate)
      put("seconds", r.seconds)
      put("sent", r.sent)
      put("ok", r.ok)
      put("successRate", r.successRate)
      putJsonObject("statuses") { r.statuses.forEach { (k, v) -> put("$k", v) } }
      putJsonObject("errors") { r.errors.forEach { (k, v) -> put(k, v) } }
      putJsonObject("errorMessages") { r.errorMessages.forEach { (k, v) -> put(k, v) } }
      put("sentinelMisses", r.sentinelMisses)
      put("shed", r.shed)
      put("bytes", r.bytes)
      put("wireBytes", r.wireBytes)
      put("p50Ms", r.p50Ms)
      put("p90Ms", r.p90Ms)
      put("p99Ms", r.p99Ms)
      put("p999Ms", r.p999Ms)
      put("maxMs", r.maxMs)
      put("lagP99Ms", r.lagP99Ms)
      r.proxyHeapAfterGcBytes?.let { put("proxyHeapAfterGcBytes", it) }
      r.proxyThreads?.let { put("proxyThreads", it) }
      r.driverGcPauseSeconds?.let { put("driverGcPauseSeconds", it) }
      r.registrationSeconds?.let { put("registrationSeconds", it) }
      putJsonObject("cpuCores") { r.cpu.forEach { put(it.process, it.cores) } }
    }

  companion object {
    private val DIR_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    const val REPORT_FILE = "report.md"
    const val RESULTS_FILE = "results.json"
    private const val BYTES_PER_GIB = 1024.0 * 1024 * 1024

    /** `build/reports/load/<profile>-<time>`, under [root], or `<profile>-go-<time>` for a Go agent's run, say. */
    fun newDir(
      root: File,
      profile: LoadProfile,
      now: Instant = Instant.now(),
    ): File {
      val agent = if (profile.agent == AgentKind.JVM) "" else "-${profile.agent.word}"
      return File(root, "${profile.name}$agent-${DIR_TIME.withZone(ZoneId.systemDefault()).format(now)}")
    }

    fun num(value: Double): String =
      when {
        value.isNaN() -> "NaN"
        value >= 100 -> "%.0f".format(value)
        value >= 10 -> "%.1f".format(value)
        else -> "%.2f".format(value)
      }

    // A table cell's text, with what would end the cell or the row taken out.
    private fun cell(text: String) = text.replace("|", "\\|").replace("\n", " ")

    /**
     * What the run ran on, which its numbers only make sense beside. [commit] and [compiler] each run a program to find
     * out, so a spec gives its own.
     */
    fun environment(
      profile: LoadProfile,
      commit: () -> String = ::checkoutCommit,
      compiler: () -> String = { farmCompiler(profile.agent) },
    ): List<Pair<String, String>> {
      val runtime = Runtime.getRuntime()
      val memory =
        (ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean)
          ?.totalMemorySize
          ?.let { "%.0f GiB".format(it / BYTES_PER_GIB) }
          ?: "unknown"
      val jvm = profile.agent == AgentKind.JVM
      val farmHeap = if (jvm) profile.farmHeap else "with no limit"
      val recordings = if (jvm) "proxy.jfr, farm-N.jfr, and driver.jfr" else "proxy.jfr and driver.jfr"
      return listOfNotNull(
        "Profile" to "${profile.name}: each path every ${profile.interval}, steps of ${profile.stepDuration}",
        "Agents" to "the ${profile.agent.label} agent" + (if (jvm) "" else ", built with ${compiler()}"),
        "Targets" to "the fleet's and dense agents' paths are ${profile.fleetTargets.description} (LOAD_TARGETS)",
        "Commit" to commit(),
        "Machine" to
          "${runtime.availableProcessors()} cores, $memory, ${System.getProperty("os.name")} " +
          "${System.getProperty("os.version")} ${System.getProperty("os.arch")}",
        "JVM" to "${System.getProperty("java.runtime.version")} (${System.getProperty("java.vendor")})",
        "Heaps" to
          "proxy ${profile.proxyHeap}, farms $farmHeap (${profile.agentsPerFarm} agents each), " +
          "driver ${runtime.maxMemory() / (1024 * 1024)}m",
        "Started" to DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(ZoneId.systemDefault()).format(Instant.now()),
        ("Recordings" to "$recordings, at JFR's profile settings (LOAD_JFR)").takeIf { profile.recordJfr },
      )
    }

    // What built [agent]'s farm: "go1.27.5", as `go version` reads it from the program ("build/go/loadfarm: go1.27.5"),
    // or "rustc 1.88.0 (6b00bc388 2025-06-23)", the Rust that rust/rust-toolchain.toml names, which a program doesn't
    // say.
    private fun farmCompiler(agent: AgentKind): String =
      runCatching {
        if (agent == AgentKind.GO)
          ChildJvm.output("go", "version", "${agent.program}").substringAfterLast(": ")
        else
          ChildJvm.output("sh", "-c", "cd rust && rustc --version")
      }.getOrDefault("an unknown version")

    // The checkout's commit, marked when it has changes of its own.
    private fun checkoutCommit(): String =
      runCatching {
        val head = ChildJvm.output("git", "rev-parse", "--short", "HEAD")
        val changes = ChildJvm.output("git", "status", "--porcelain")
        if (changes.isEmpty()) head else "$head (with uncommitted changes)"
      }.getOrDefault("unknown")
  }
}

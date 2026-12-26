@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load

import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.prometheus.load.support.AgentKind
import io.prometheus.load.support.Chart
import io.prometheus.load.support.LoadProfile
import io.prometheus.load.support.LoadReport
import io.prometheus.load.support.ProcessCpu
import io.prometheus.load.support.SCENARIOS
import io.prometheus.load.support.ScenarioResult
import io.prometheus.load.support.StepResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.time.Instant
import java.time.ZoneId

class LoadReportTest : StringSpec() {
  init {
    val profile = LoadProfile.PROFILES.getValue("smoke")

    // An environment of the test's own, so the report doesn't ask git for the commit.
    fun report(dir: File = tempdir()) =
      LoadReport(profile, dir, environment = ["Profile" to "smoke", "Machine" to "test"])

    "a run whose scenarios all passed should say PASS, with each scenario's findings in the summary" {
      val report = report()
      report.add(ScenarioResult("Fleet Ladder", [step()], [], facts = ["Largest step" to "10 agents"]))
      val markdown = report.markdown()
      markdown shouldContain "# Load Report: smoke Profile"
      markdown shouldContain "**Result: PASS** (1 of 1 scenarios passed)"
      markdown shouldContain "| Machine | test |"
      markdown shouldContain "| Fleet Ladder | pass | Largest step: 10 agents |"
      markdown shouldNotContain "Gates broken"
    }

    "a run stopped part way, or filtered, should name the scenarios it didn't run" {
      val report = report()
      SCENARIOS.dropLast(2).forEach { report.add(ScenarioResult(it.name, [step()], [])) }
      report.markdown() shouldContain "**Result: PASS** (7 of 7 scenarios passed). Not run: Agent Concurrency, No Leaks"
      SCENARIOS.takeLast(2).forEach { report.add(ScenarioResult(it.name, [step()], [])) }
      report.markdown() shouldContain "**Result: PASS** (9 of 9 scenarios passed)\n"
    }

    "a failed scenario should mark the run FAIL and list the gates it broke" {
      val report = report()
      report.add(ScenarioResult("Fleet Ladder", [step()], []))
      report.add(ScenarioResult("Overload and Recovery", [step()], ["the proxy process died under overload"]))
      val markdown = report.markdown()
      markdown shouldContain "**Result: FAIL** (1 of 2 scenarios passed)"
      markdown shouldContain "| Overload and Recovery | **FAIL** |"
      markdown shouldContain "Gates broken:\n\n- the proxy process died under overload"
    }

    "each step should be a row of its numbers, failures, heap, and CPU" {
      val report = report()
      val row =
        step().copy(
          statuses = mapOf(503 to 4L),
          errors = mapOf("HttpTimeoutException" to 2L),
          proxyHeapAfterGcBytes = 3L * 1024 * 1024,
          proxyThreads = 60,
          cpu = [ProcessCpu("proxy", 0.5), ProcessCpu("farms", 1.25)],
        )
      report.add(ScenarioResult("Fleet Ladder", [row], []))
      report.markdown() shouldContain
        "| 10 agents | 10 | 100 | 100 | 99.0 | 99.40% | 5.00 | 12.0 | 20.0 | " +
        "503: 4, HttpTimeoutException: 2 | 3.0 MiB | 60 | proxy 0.50, farms 1.25 |"
    }

    "a chart should be drawn as a Mermaid xychart with its lines named below it" {
      val report = report()
      val chart =
        Chart("Latency by Fleet Size", "agents", ["10", "50"], "ms", ["p50" to [1.5, 2.0], "p99" to [10.0, 120.0]])
      report.add(ScenarioResult("Fleet Ladder", [], [], charts = [chart]))
      val markdown = report.markdown()
      markdown shouldContain "```mermaid\nxychart-beta\n    title \"Latency by Fleet Size\""
      markdown shouldContain """    x-axis "agents" ["10", "50"]"""
      markdown shouldContain "    line [1.50, 2.00]\n    line [10.0, 120]"
      markdown shouldContain "Lines, in order: p50, p99."
    }

    "a chart of one step, which has no line to draw, should be left out" {
      val report = report()
      val chart = Chart("Latency by Fleet Size", "agents", ["10"], "ms", ["p50" to [1.5]])
      report.add(ScenarioResult("Fleet Ladder", [step()], [], charts = [chart]))
      report.markdown() shouldNotContain "mermaid"
    }

    "a pipe or line break in a finding should not break the table" {
      val report = report()
      report.add(ScenarioResult("Churn Soak", [], [], facts = ["Note" to "a | b\nc"]))
      report.markdown() shouldContain "| Churn Soak | pass | Note: a \\| b c |"
    }

    "write should leave report.md and results.json, which hold every step's numbers" {
      val dir = tempdir()
      val report = report(dir)
      report.add(ScenarioResult("Fleet Ladder", [step()], ["p99 too high"]))
      File(dir, "report.md").readText() shouldContain "**Result: FAIL**"
      val json = Json.parseToJsonElement(File(dir, "results.json").readText()).jsonObject
      json.getValue("passed").jsonPrimitive.boolean shouldBe false
      val scenario = json.getValue("scenarios").jsonArray.single().jsonObject
      scenario.getValue("name").jsonPrimitive.content shouldBe "Fleet Ladder"
      scenario.getValue("violations").jsonArray.single().jsonPrimitive.content shouldBe "p99 too high"
      val stepJson = scenario.getValue("steps").jsonArray.single().jsonObject
      stepJson.getValue("ok").jsonPrimitive.content shouldBe "990"
      stepJson.getValue("p99Ms").jsonPrimitive.content shouldBe "12.0"
    }

    "a run's directory should be named for its profile and start, in local time" {
      val start = Instant.parse("2026-12-16T10:15:30Z")
      val local = start.atZone(ZoneId.systemDefault())
      val dir = LoadReport.newDir(File("root"), profile, start)
      dir.parentFile shouldBe File("root")
      dir.name shouldBe
        "smoke-%04d%02d%02d-%02d%02d%02d".format(
          local.year,
          local.monthValue,
          local.dayOfMonth,
          local.hour,
          local.minute,
          local.second,
        )
    }

    "a Go or Rust agent's run should say so in its title, its directory, and what it ran on" {
      [AgentKind.GO to "Go", AgentKind.RUST to "Rust"].forEach { (agent, name) ->
        val run = profile.copy(agent = agent, recordJfr = true)
        LoadReport(profile = run, dir = tempdir(), environment = []).markdown() shouldContain
          "# Load Report: smoke Profile, $name Agent\n"
        LoadReport.newDir(File("root"), run).name shouldStartWith "smoke-${name.lowercase()}-"

        val environment = LoadReport.environment(run, { "abc1234" }, { "a compiler" }).toMap()
        environment.getValue("Agents") shouldBe "the $name agent, built with a compiler"
        environment.getValue("Heaps") shouldContain "farms with no limit (250 agents each)"
        environment.getValue("Recordings") shouldNotContain "farm-N.jfr"
      }
    }

    "a JVM agent's run should say so in what it ran on, with its farms' heap and recordings" {
      val environment = LoadReport.environment(profile.copy(recordJfr = true), { "abc1234" }).toMap()
      environment.getValue("Agents") shouldBe "the JVM agent"
      environment.getValue("Heaps") shouldContain "farms 512m (250 agents each)"
      environment.getValue("Recordings") shouldContain "farm-N.jfr"
    }

    "numbers should keep three significant figures or so" {
      LoadReport.num(1234.5) shouldBe "1235"
      LoadReport.num(12.345) shouldBe "12.3"
      LoadReport.num(1.2345) shouldBe "1.23"
      LoadReport.num(Double.NaN) shouldBe "NaN"
    }
  }

  private companion object {
    fun step() =
      StepResult(
        scenario = "Fleet Ladder",
        label = "10 agents",
        agents = 10,
        paths = 100,
        offeredRate = 100.0,
        seconds = 10.0,
        ok = 990,
        statuses = mapOf(),
        errors = mapOf(),
        sentinelMisses = 0,
        shed = 0,
        bytes = 1_000,
        wireBytes = 200,
        p50Ms = 5.0,
        p90Ms = 8.0,
        p99Ms = 12.0,
        p999Ms = 15.0,
        maxMs = 20.0,
        lagP99Ms = 0.5,
      )
  }
}

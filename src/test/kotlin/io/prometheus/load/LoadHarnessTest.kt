@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.prometheus.common.Load
import io.prometheus.load.support.LoadProfile
import io.prometheus.load.support.LoadRun
import io.prometheus.load.support.SCENARIOS
import io.prometheus.load.support.Scenario
import io.prometheus.load.support.ScenarioResult
import kotlin.time.Duration.Companion.minutes

/**
 * The load harness: a proxy (the shipped fat JAR) and farms of many embedded agents, the JVM's or those `LOAD_AGENT`
 * names, each in a process of its own, under sustained load from an open-loop driver in this JVM, through nine
 * scenarios ([SCENARIOS]) that each gate on SLOs. Together they show the proxy and agents scale: latency and memory
 * stay bounded as the fleet grows, the ceiling sits well above the Prometheus rate, overload is shed and recovered
 * from, churn touches only the agents that restart, and nothing is left behind. `LOAD_PROFILE` (smoke, small, medium,
 * large) sets the size; the report is in build/reports/load. Tagged [Load], so only `make load-tests` runs it.
 */
class LoadHarnessTest : StringSpec() {
  // Built when the first scenario runs, so a run that leaves the Load tag out, which still makes the spec, starts
  // nothing: no git call for the report, no HTTP client.
  private val run by lazy { LoadRun(LoadProfile.fromEnvironment()) }

  init {
    tags(Load)

    beforeSpec { run.start() }
    afterSpec { run.close() }

    SCENARIOS.forEach { scenario ->
      // Both timeouts: Kotest also stops each invocation at 10 minutes unless told otherwise, which a large churn soak
      // alone outlasts.
      scenario.claim.config(timeout = SCENARIO_TIMEOUT, invocationTimeout = SCENARIO_TIMEOUT) {
        measured(scenario).violations.shouldBeEmpty()
      }
    }
  }

  // Runs [scenario], whose test fails listing every gate it broke, and adds what it found to the report, broken or not,
  // and also when it threw, as a failure saying why.
  private suspend fun measured(scenario: Scenario): ScenarioResult {
    val errorsBefore = run.proxy.errorLines()
    val result =
      try {
        check(run.proxy.isAlive) { "the proxy process has exited; ${run.proxy.logTail()}" }
        scenario.run(run)
      } catch (e: Throwable) {
        // Every Throwable, an Error too: a scenario that ran the driver out of heap must still be in the report.
        val why = "threw ${e::class.simpleName}: ${e.message}"
        run.report.add(ScenarioResult(scenario.name, [], [why], ["Stopped" to why]))
        throw e
      }
    // Reported, not gated: the lines are in proxy.log for a reader to judge.
    val errors = run.proxy.errorLines() - errorsBefore
    run.report.add(
      if (errors > 0) result.copy(facts = result.facts + ("Proxy log" to "$errors lines at ERROR")) else result,
    )
    return result
  }

  private companion object {
    val SCENARIO_TIMEOUT = 45.minutes
  }
}

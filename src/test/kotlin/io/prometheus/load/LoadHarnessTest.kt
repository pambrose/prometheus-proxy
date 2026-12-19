@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.prometheus.common.Load
import io.prometheus.load.support.CHURN
import io.prometheus.load.support.CONCURRENCY
import io.prometheus.load.support.DENSE
import io.prometheus.load.support.FLEET
import io.prometheus.load.support.LEAKS
import io.prometheus.load.support.LoadProfile
import io.prometheus.load.support.LoadRun
import io.prometheus.load.support.OVERLOAD
import io.prometheus.load.support.PAYLOAD
import io.prometheus.load.support.RAMP
import io.prometheus.load.support.ScenarioResult
import io.prometheus.load.support.TEARDOWN
import io.prometheus.load.support.agentConcurrency
import io.prometheus.load.support.ceilingRamp
import io.prometheus.load.support.churnSoak
import io.prometheus.load.support.denseLadder
import io.prometheus.load.support.fleetLadder
import io.prometheus.load.support.fleetTeardown
import io.prometheus.load.support.noLeaks
import io.prometheus.load.support.overloadAndRecovery
import io.prometheus.load.support.payloadSizes
import kotlin.time.Duration.Companion.minutes

/**
 * The load harness: a proxy (the shipped fat JAR) and agent farms (embedded agents, many to a JVM), each in a process
 * of its own, under sustained load from an open-loop driver in this JVM, through nine scenarios that each gate on
 * SLOs. Together they show the proxy and agents scale: latency and memory stay bounded as the fleet grows, the
 * ceiling sits well above the Prometheus rate, overload is shed and recovered from, churn touches only the agents
 * that restart, and nothing is left behind. `LOAD_PROFILE` (smoke, small, medium, large) sets the size; the report is
 * in build/reports/load. Tagged [Load], so only `make load-tests` runs it.
 */
class LoadHarnessTest : StringSpec() {
  // Built when the first scenario runs, so a run that leaves the Load tag out, which still makes the spec, starts
  // nothing: no git call for the report, no HTTP client.
  private val run by lazy { LoadRun(LoadProfile.fromEnvironment()) }

  init {
    tags(Load)

    var fleetHeld = false

    beforeSpec { run.start() }
    afterSpec { run.close() }

    scenario(FLEET, "the fleet ladder keeps latency and the proxy's heap per agent bounded as agents are added") {
      run.fleetLadder().also { fleetHeld = it.passed }
    }
    scenario(RAMP, "the ceiling ramp finds a ceiling well above the fleet's Prometheus rate") {
      run.ceilingRamp(fleetHeld)
    }
    scenario(OVERLOAD, "an overload is shed with 503s, and the proxy recovers once it ends") {
      run.overloadAndRecovery()
    }
    scenario(CHURN, "agents restarting under load disturb only their own paths, and serve them again quickly") {
      run.churnSoak()
    }
    scenario(TEARDOWN, "the proxy lets go of every agent and path once the fleet stops") { run.fleetTeardown() }
    scenario(DENSE, "agents with thousands of paths each keep latency and the heap per path bounded") {
      run.denseLadder()
    }
    scenario(PAYLOAD, "large scrape bodies, gzipped and chunked, pass within their SLOs") { run.payloadSizes() }
    scenario(CONCURRENCY, "an agent's throughput grows with its maxConcurrentClients") { run.agentConcurrency() }
    scenario(LEAKS, "nothing is left behind: the proxy's maps empty, and its heap and threads return to baseline") {
      run.noLeaks()
    }
  }

  // A scenario's test, named for what it shows: it fails listing every gate the scenario broke, and the report records
  // it under the scenario's name, broken or not, and also when it threw, as a failure saying why.
  private fun scenario(
    name: String,
    test: String,
    block: suspend () -> ScenarioResult,
  ) {
    // Both timeouts: Kotest also stops each invocation at 10 minutes unless told otherwise, which a large churn soak
    // alone outlasts.
    test.config(timeout = SCENARIO_TIMEOUT, invocationTimeout = SCENARIO_TIMEOUT) {
      val errorsBefore = run.proxy.errorLines()
      val result =
        try {
          check(run.proxy.isAlive) { "the proxy process has exited; ${run.proxy.logTail()}" }
          block()
        } catch (e: Throwable) {
          // Every Throwable, an Error too: a scenario that ran the driver out of heap must still be in the report.
          val why = "threw ${e::class.simpleName}: ${e.message}"
          run.report.add(ScenarioResult(name, [], [why], ["Stopped" to why]))
          throw e
        }
      // Reported, not gated: the lines are in proxy.log for a reader to judge.
      val errors = run.proxy.errorLines() - errorsBefore
      run.report.add(
        if (errors > 0) result.copy(facts = result.facts + ("Proxy log" to "$errors lines at ERROR")) else result,
      )
      result.violations.shouldBeEmpty()
    }
  }

  private companion object {
    val SCENARIO_TIMEOUT = 45.minutes
  }
}

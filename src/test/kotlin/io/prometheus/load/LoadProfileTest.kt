@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.ints.shouldNotBeZero
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.prometheus.common.testConfigVals
import io.prometheus.load.support.AgentKind
import io.prometheus.load.support.LoadProfile
import io.prometheus.load.support.TargetMode
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

class LoadProfileTest : StringSpec() {
  init {
    "the profiles should be smoke, small, medium, and large, with small the default" {
      LoadProfile.PROFILES.keys.toList() shouldBe listOf("smoke", "small", "medium", "large")
      LoadProfile.fromEnvironment { null }.name shouldBe "small"
      LoadProfile.fromEnvironment { if (it == "LOAD_PROFILE") "  " else null }.name shouldBe "small"
      LoadProfile.fromEnvironment { if (it == "LOAD_PROFILE") " Medium " else null }.name shouldBe "medium"
    }

    // The proxy keeps every limit at its default, so each profile must fit within them, with room for a churned agent's
    // registration. With auth off, every agent shares one identity's limit.
    "every profile should fit the proxy's default path limits and the harness's farm ports" {
      val limits = testConfigVals("").proxy.internal
      LoadProfile.PROFILES.values.forEach { profile ->
        profile.maxFleetPaths shouldBeLessThan limits.maxPathsPerIdentity
        (profile.denseAgents.max() * profile.densePathsPerAgent) shouldBeLessThan limits.maxPathsPerIdentity
        profile.densePathsPerAgent shouldBeLessThanOrEqual limits.maxPathsPerAgent
        profile.farmsNeeded shouldBeLessThanOrEqual LoadProfile.MAX_FARMS
      }
    }

    "the large profile should reach about 1,000 agents and 100,000 paths, scraped 1,650 times a second" {
      val large = LoadProfile.PROFILES.getValue("large")
      large.fleetAgents.max() shouldBe 1_000
      large.maxFleetPaths shouldBe 99_000
      large.prometheusRate(large.maxFleetPaths) shouldBe 1_650.0
      maxOf(large.prometheusRate(large.maxFleetPaths) * LoadProfile.RAMP_FACTOR, large.rampStartRate) shouldBe 2_475.0
    }

    "the Prometheus rate should scrape every path once an interval" {
      LoadProfile.PROFILES.getValue("small").prometheusRate(150) shouldBe 10.0
    }

    "the LOAD variables should override the profile" {
      val env =
        mapOf(
          "LOAD_PROFILE" to "smoke",
          "LOAD_PROXY_HEAP" to "768m",
          "LOAD_FARM_HEAP" to "2G",
          "LOAD_AGENTS_PER_FARM" to "100",
          "LOAD_DURATION_SCALE" to "2",
          "LOAD_P99_MS" to "75",
          "LOAD_TARGETS" to "HTTP",
          "LOAD_JFR" to "TRUE",
        )
      val smoke = LoadProfile.PROFILES.getValue("smoke")
      val profile = LoadProfile.fromEnvironment(env::get)
      profile.proxyHeap shouldBe "768m"
      profile.farmHeap shouldBe "2G"
      profile.agentsPerFarm shouldBe 100
      profile.stepDuration shouldBe smoke.stepDuration * 2
      profile.soakDuration shouldBe smoke.soakDuration * 2
      profile.slo.maxP99Ms shouldBe 75.0
      profile.payloadSlo shouldBe smoke.payloadSlo
      profile.fleetTargets shouldBe TargetMode.HTTP
      profile.recordJfr shouldBe true
      LoadProfile.fromEnvironment { null }.recordJfr shouldBe false
    }

    "the fleet should serve in-process sources unless LOAD_TARGETS says otherwise" {
      LoadProfile.fromEnvironment { null }.fleetTargets shouldBe TargetMode.SOURCE
      LoadProfile.fromEnvironment { if (it == "LOAD_TARGETS") "source" else null }.fleetTargets shouldBe
        TargetMode.SOURCE
    }

    "the farms should run the JVM agent unless LOAD_AGENT names another" {
      fun agent(value: String?) = LoadProfile.fromEnvironment { key -> value.takeIf { key == "LOAD_AGENT" } }.agent

      agent(null) shouldBe AgentKind.JVM
      agent("jvm") shouldBe AgentKind.JVM
      agent("go") shouldBe AgentKind.GO
      agent("rust") shouldBe AgentKind.RUST
    }

    // The Makefile builds a farm only for exactly go or rust, so another spelling would run whatever was built before.
    "LOAD_AGENT should take no other spelling" {
      ["Go", " go", "Rust", "python", ""].forEach {
        failing("LOAD_AGENT", it) shouldContain "LOAD_AGENT must be jvm, go, or rust"
      }
    }

    "a Go or Rust run should refuse the settings only a JVM farm has, and serve every path from an in-process source" {
      ["go", "rust"].forEach { agent ->
        fun run(vararg settings: Pair<String, String>) =
          LoadProfile.fromEnvironment((mapOf("LOAD_AGENT" to agent) + settings)::get)

        ["LOAD_TARGETS" to "http", "LOAD_FARM_HEAP" to "1g"].forEach { setting ->
          val message = shouldThrow<IllegalArgumentException> { run(setting) }.message
          message shouldContain setting.first
          message shouldContain "LOAD_AGENT=$agent"
        }
        val profile = run("LOAD_TARGETS" to "source")
        TargetMode.entries.forEach { profile.servedAs(it) shouldBe TargetMode.SOURCE }
      }
      val jvm = LoadProfile.fromEnvironment { null }
      TargetMode.entries.forEach { jvm.servedAs(it) shouldBe it }
    }

    "make load-tests should build the farm of the agent LOAD_AGENT names, and none for the JVM's" {
      ["go" to " _go-load-farm", "rust" to " _rust-load-farm", "jvm" to ""].forEach { (agent, farm) ->
        make(["-p", "-n", CHECK_TARGET, "LOAD_AGENT=$agent"]).output.lines() shouldContain
          "load-tests: $CHECK_TARGET$farm"
      }
    }

    "a malformed LOAD variable should fail, naming it" {
      failing("LOAD_PROFILE", "huge") shouldContain "Unknown LOAD_PROFILE huge"
      failing("LOAD_PROXY_HEAP", "lots") shouldContain "LOAD_PROXY_HEAP must be a heap size"
      failing("LOAD_AGENTS_PER_FARM", "0") shouldContain "LOAD_AGENTS_PER_FARM must be a positive integer"
      failing("LOAD_DURATION_SCALE", "-1") shouldContain "LOAD_DURATION_SCALE must be a positive number"
      failing("LOAD_P99_MS", "fast") shouldContain "LOAD_P99_MS must be a positive number"
      failing("LOAD_TARGETS", "grpc") shouldContain "LOAD_TARGETS must be source or http"
      failing("LOAD_JFR", "yes") shouldContain "LOAD_JFR must be true or false"
    }

    // make load-tests refuses a LOAD_ variable on its command line that isn't in LOAD_VARS, so a name fromEnvironment
    // reads but LOAD_VARS left out would be refused.
    "the Makefile's LOAD_VARS should be the variables fromEnvironment reads, and the test JVM's heap" {
      val read = mutableListOf<String>()
      LoadProfile.fromEnvironment { name ->
        read += name
        null
      }
      val loadVars = make(["-p", "-n", CHECK_TARGET]).output.lines().first { it.startsWith("LOAD_VARS = ") }

      loadVars.substringAfter(" = ").trim().split(Regex("""\s+""")) shouldContainExactlyInAnyOrder
        read + "TEST_MAX_HEAP_SIZE"
    }

    // LOAD_SETTINGS is the banner's summary of the settings given: LOAD_SETTINGS=large replaced it, so the banner said
    // large while the run took the small profile.
    "make load-tests should refuse a LOAD variable on its command line that isn't a setting, naming the settings" {
      make(["-p", "-n", CHECK_TARGET]).output.lines() shouldContain "load-tests: $CHECK_TARGET"
      ["LOAD_SETTINGS", "LOAD_PROFLE"].forEach { name ->
        make([CHECK_TARGET, "$name=large"]).apply {
          exitCode.shouldNotBeZero()
          errors shouldContain "make load-tests doesn't read $name;"
          errors shouldContain "LOAD_PROFILE=smoke|small|medium|large"
        }
      }

      make([CHECK_TARGET, "LOAD_PROFILE=large", "LOAD_P99_MS=1", "TEST_MAX_HEAP_SIZE=2g"]).apply {
        exitCode shouldBe 0
        errors shouldBe ""
      }
      // One from the environment can't replace the Makefile's own, and may be another tool's
      make([CHECK_TARGET], env = mapOf("LOAD_SETTINGS" to "large", "LOAD_OTHER" to "1")).exitCode shouldBe 0
    }

    "a profile needing more farms than the harness has ports for should fail" {
      val env = mapOf("LOAD_PROFILE" to "large", "LOAD_AGENTS_PER_FARM" to "50")
      shouldThrow<IllegalArgumentException> { LoadProfile.fromEnvironment(env::get) }.message shouldContain
        "raise LOAD_AGENTS_PER_FARM"
    }

    "the overload should ask for twice what the proxy admits" {
      val perSecond = LoadProfile.OVERLOAD_DELAY.inWholeSeconds
      (LoadProfile.OVERLOAD_DEMAND_FACTOR * LoadProfile.PROXY_MAX_IN_FLIGHT / perSecond) shouldBe 2_000L
      LoadProfile.OVERLOAD_DELAY shouldBe 1.seconds
    }
  }

  // What fromEnvironment says of [value] for the variable [name], which it refuses.
  private fun failing(
    name: String,
    value: String,
  ) = shouldThrow<IllegalArgumentException> { LoadProfile.fromEnvironment { key -> value.takeIf { key == name } } }
    .message

  private class MakeResult(
    val exitCode: Int,
    val output: String,
    val errors: String,
  )

  // Runs make from the project directory, with a parent make's flags left out, since the build can run under one
  // (make ci-build).
  private fun make(
    args: List<String>,
    env: Map<String, String> = emptyMap(),
  ): MakeResult {
    val process =
      ProcessBuilder(["make", "-s", "--no-print-directory"] + args)
        .apply {
          environment().keys.removeAll(["MAKEFLAGS", "MAKELEVEL", "MFLAGS"])
          environment().putAll(env)
        }.start()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    val errors = process.errorStream.bufferedReader().use { it.readText() }
    process.waitFor(MAKE_TIMEOUT_SECS, TimeUnit.SECONDS).shouldBeTrue()
    return MakeResult(process.exitValue(), output, errors)
  }

  companion object {
    private const val CHECK_TARGET = "_check-load-vars"
    private const val MAKE_TIMEOUT_SECS = 60L
  }
}

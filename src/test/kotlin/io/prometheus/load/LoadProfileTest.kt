@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.prometheus.common.testConfigVals
import io.prometheus.load.support.LoadProfile
import io.prometheus.load.support.TargetMode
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

    "a malformed LOAD variable should fail, naming it" {
      fun failing(
        name: String,
        value: String,
      ) = shouldThrow<IllegalArgumentException> { LoadProfile.fromEnvironment { key -> value.takeIf { key == name } } }
        .message

      failing("LOAD_PROFILE", "huge") shouldContain "Unknown LOAD_PROFILE huge"
      failing("LOAD_PROXY_HEAP", "lots") shouldContain "LOAD_PROXY_HEAP must be a heap size"
      failing("LOAD_AGENTS_PER_FARM", "0") shouldContain "LOAD_AGENTS_PER_FARM must be a positive integer"
      failing("LOAD_DURATION_SCALE", "-1") shouldContain "LOAD_DURATION_SCALE must be a positive number"
      failing("LOAD_P99_MS", "fast") shouldContain "LOAD_P99_MS must be a positive number"
      failing("LOAD_TARGETS", "grpc") shouldContain "LOAD_TARGETS must be source or http"
      failing("LOAD_JFR", "yes") shouldContain "LOAD_JFR must be true or false"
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
}

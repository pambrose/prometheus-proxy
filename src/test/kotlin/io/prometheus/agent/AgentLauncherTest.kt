@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.grpc.internal.PickFirstLoadBalancerProvider
import io.grpc.internal.PickFirstLoadBalancerProvider.GRPC_PF_USE_HAPPY_EYEBALLS
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.system.OverrideMode
import io.kotest.extensions.system.withSystemProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.prometheus.Agent
import io.prometheus.common.routeJulToSlf4j

// The standalone agent's Main-Class, run here up to Agent.startStandalone, which would run an agent until the JVM
// exits. What it does before a class is loaded, or once its agent fails, only a JVM of its own shows (BaseOptionsTest,
// ExitOnFailureTest).
class AgentLauncherTest : StringSpec() {
  init {
    "the standalone agent should have gRPC try a name's next address while one is slow" {
      withSystemProperty(GRPC_PF_USE_HAPPY_EYEBALLS, null, OverrideMode.SetOrOverride) {
        PickFirstLoadBalancerProvider.isEnabledHappyEyeballs().shouldBeFalse()
        happyEyeballsAtMain().shouldBeTrue()
      }
    }

    "the standalone agent should leave gRPC's setting as the user has it" {
      withSystemProperty(GRPC_PF_USE_HAPPY_EYEBALLS, "false", OverrideMode.SetOrOverride) {
        happyEyeballsAtMain().shouldBeFalse()
      }
    }
  }

  // Runs the launcher, and returns whether gRPC has Happy Eyeballs on as it starts the agent.
  private fun happyEyeballsAtMain(): Boolean {
    var isOn: Boolean? = null
    mockkStatic(::routeJulToSlf4j) {
      mockkObject(Agent.Companion) {
        every { routeJulToSlf4j() } returns Unit
        every { Agent.startStandalone(any(), any(), any()) } answers
          { isOn = PickFirstLoadBalancerProvider.isEnabledHappyEyeballs() }
        main(emptyArray())
      }
    }
    return checkNotNull(isOn) { "The launcher didn't start the agent" }
  }
}

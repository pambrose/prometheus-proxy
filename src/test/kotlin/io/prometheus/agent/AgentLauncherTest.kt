@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.grpc.internal.PickFirstLoadBalancerProvider
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.system.OverrideMode
import io.kotest.extensions.system.withSystemProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.prometheus.Agent
import io.prometheus.common.routeJulToSlf4j

// The standalone agent's Main-Class, run here up to Agent.main, which would run an agent until the JVM exits. What it
// does before a class is loaded, only a JVM of its own shows (BaseOptionsTest).
class AgentLauncherTest : StringSpec() {
  init {
    // Its proxy's name can have an address whose host takes a connection and then says nothing, which held the agent
    // for the connect's whole deadline, 30 seconds, every time, and one with a proxy that answers.
    "the standalone agent should have gRPC try a name's next address while one is slow" {
      withSystemProperty(HAPPY_EYEBALLS, null, OverrideMode.SetOrOverride) {
        PickFirstLoadBalancerProvider.isEnabledHappyEyeballs().shouldBeFalse()
        happyEyeballsAtMain().shouldBeTrue()
      }
    }

    "the standalone agent should leave gRPC's setting as the user has it" {
      withSystemProperty(HAPPY_EYEBALLS, "false", OverrideMode.SetOrOverride) {
        happyEyeballsAtMain().shouldBeFalse()
        System.getProperty(HAPPY_EYEBALLS) shouldBe "false"
      }
    }
  }

  // Runs the launcher, and returns whether gRPC has Happy Eyeballs on as it starts the agent.
  private fun happyEyeballsAtMain(): Boolean {
    var isOn: Boolean? = null
    mockkStatic(::routeJulToSlf4j)
    mockkObject(Agent.Companion)
    try {
      every { routeJulToSlf4j() } returns Unit
      every { Agent.main(any()) } answers { isOn = PickFirstLoadBalancerProvider.isEnabledHappyEyeballs() }
      main(emptyArray())
    } finally {
      unmockkObject(Agent.Companion)
      unmockkStatic(::routeJulToSlf4j)
    }
    return checkNotNull(isOn) { "The launcher didn't start the agent" }
  }

  private companion object {
    private const val HAPPY_EYEBALLS = "GRPC_PF_USE_HAPPY_EYEBALLS"
  }
}

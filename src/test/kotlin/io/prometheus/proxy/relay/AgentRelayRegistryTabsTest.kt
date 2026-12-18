@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.relay

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.minutes

/**
 * The tabs [AgentRelayRegistry] gives the screens page: those of the connected agents, which a page renders as it
 * loads, and with `withKept`, which its agent list asks for, the gone agents' launches it still keeps too, not
 * connected, so a page keeps a gone agent's tab until the registry drops its launch, and titles a kept launch apart
 * from a connected namesake. `AgentRelayRegistryTest` covers the rest of the registry.
 */
class AgentRelayRegistryTabsTest : StringSpec() {
  private val clock = TestClock()

  private fun registry() = AgentRelayRegistry(relayLimits(1_000), 100, clock, timeSource = clock.ticks)

  init {
    // The screens page's agent list names a gone agent's launch while the proxy keeps it, not connected, so a page
    // keeps its tab until the launch is dropped, 10 minutes after the agent left with no page of it open. The connected
    // tabs alone are what a page renders as it loads.
    "a gone agent's launch should be listed as kept until it's dropped" {
      clock.at = relayAt
      val r = registry().apply { register("1", "L1", "a", "") }
      r.removed("1")
      r.tabs().shouldBeEmpty()
      r.tabs(withKept = true) shouldBe
        [AgentRelayRegistry.Tab("L1", "a", relayUp = false, name = "a", connected = false)]
      clock.advance(9.minutes)
      r.tabs(withKept = true).map { it.launch } shouldBe ["L1"]
      clock.advance(1.minutes)
      r.tabs(withKept = true).shouldBeEmpty()
    }

    // A page of the gone launch holds it, however long, and its 10 minutes start once the last page closes.
    "a gone agent's launch whose page is open should stay listed until 10 minutes after the page closes" {
      clock.at = relayAt
      val r = registry().apply { register("1", "L1", "a", "") }
      r.viewers(mapOf("L1" to 1))
      r.removed("1")
      clock.advance(30.minutes)
      r.tabs(withKept = true).map { it.connected } shouldBe [false]
      r.viewers(mapOf("L1" to 0))
      clock.advance(9.minutes)
      r.tabs(withKept = true).map { it.launch } shouldBe ["L1"]
      clock.advance(1.minutes)
      r.tabs(withKept = true).shouldBeEmpty()
    }

    // A restarted agent's new launch, connected, is titled with the agent's name alone; its old launch, kept, with the
    // start of its launch ID too, so the two never share a title.
    "a kept launch beside a connected namesake should be titled apart from it" {
      val r = registry().apply { register("1", "L1", "a", "") }
      r.removed("1")
      r.register("2", "L2", "a", "")
      r.tabs(withKept = true).map { Triple(it.launch, it.title, it.connected) } shouldBe
        [Triple("L2", "a", true), Triple("L1", "a (L1)", false)]
      r.tabs().map { it.launch } shouldBe ["L2"]
    }
  }
}

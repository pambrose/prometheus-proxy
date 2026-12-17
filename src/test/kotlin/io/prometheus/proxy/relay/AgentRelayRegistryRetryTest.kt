@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.relay

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.http.HttpStatusCode
import io.prometheus.common.dashboard.ScrapeNowResult
import io.prometheus.proxy.relay.AgentRelayRegistry.Refusal
import kotlinx.coroutines.async
import kotlinx.coroutines.yield

/**
 * What [AgentRelayRegistry] refuses for now, to be tried again. With agent auth off, an agent that registers a launch
 * whose agent is still connected, as one that reconnects before the proxy has dropped the connection it lost does, is
 * granted the relay ([AgentRelayRegistry.isGranted]) but gets nothing until that agent goes, and then takes the launch
 * as its relay's streams open again. A Scrape now of a launch whose relay is down is refused without anything sent
 * ([AgentRelayRegistry.scrapeNowRefusal]), and only such a refusal is told to the caller, which then spends no
 * cooldown. `AgentRelayRegistryTest` covers the rest of the registry.
 */
class AgentRelayRegistryRetryTest : StringSpec() {
  private fun registry() = AgentRelayRegistry(relayLimits(1_000), 100, TestClock())

  init {
    // An agent whose connection went half-open reconnects while the proxy still holds the old one, as a new agent of
    // the same launch: it waits for the old one to go, and its relay comes up as its streams open again then, rather
    // than never on this connection (December 16 review, #16).
    "with agent auth off, an agent refused a launch while its agent is connected should take it once that agent goes" {
      val r = registry().apply { register("1", "L1", "a", "") }
      val old = r.openRequests("1").shouldNotBeNull()
      r.register("2", "L1", "a2", "") shouldBe Refusal.CONNECTED

      // Its relay's streams, as often as they open, get nothing while the launch's agent is connected.
      repeat(2) {
        r.openRequests("2").shouldBeNull()
        r.openUpdates("2") shouldBe 0L
      }
      r.page("L1").shouldNotBeNull().relayUp.shouldBeFalse()

      r.removed("1")
      old.tryReceive().isClosed.shouldBeTrue()
      r.openRequests("2").shouldNotBeNull()
      r.openUpdates("2") shouldBeGreaterThan 0L
      r.page("L1").shouldNotBeNull().apply {
        connected.shouldBeTrue()
        relayUp.shouldBeTrue()
        title shouldBe "a2"
      }
      // The launch is the second agent's now: its removal disconnects it.
      r.removed("2")
      r.page("L1").shouldNotBeNull().connected.shouldBeFalse()
    }

    // Guards the wait itself, which #16 added, rather than reproducing #16: an agent waits only while its connection
    // lasts, and only for the launch its latest registration named, so a wait left behind can't take a launch later.
    "an agent waiting for its launch should wait no more once it goes, or registers again" {
      val r =
        registry().apply {
          register("1", "L1", "a", "")
          register("5", "L5", "b", "team-b")
        }
      ["2", "3", "4"].forEach { r.register(it, "L1", "a", "") shouldBe Refusal.CONNECTED }
      r.removed("2")
      // Registered again, its wait is the new registration's: none, its launch refused for good, or taken.
      r.register("3", "L5", "a", "") shouldBe Refusal.OTHER_IDENTITY
      r.register("4", "L4", "a", "").shouldBeNull()
      ["2", "3", "4"].map(r::isGranted) shouldBe [false, false, true]
      r.removed("1")

      r.openRequests("2").shouldBeNull()
      r.openUpdates("2") shouldBe 0L
      r.openRequests("3").shouldBeNull()
      r.openUpdates("3") shouldBe 0L
      r.openRequests("4").shouldNotBeNull()
      r.page("L1").shouldNotBeNull().connected.shouldBeFalse()
      r.page("L4").shouldNotBeNull().connected.shouldBeTrue()
    }

    "isGranted should hold for an agent serving a launch or waiting for one, until it's removed" {
      val r = registry()
      r.register("1", "L1", "a", "").shouldBeNull()
      r.register("2", "L1", "a", "") shouldBe Refusal.CONNECTED
      r.register("3", "bad id!", "a", "") shouldBe Refusal.INVALID_LAUNCH
      r.register("4", "L4", "a", "team-a").shouldBeNull()
      r.register("5", "L4", "a", "team-b") shouldBe Refusal.OTHER_IDENTITY

      ["1", "2", "3", "4", "5"].map(r::isGranted) shouldBe [true, true, false, true, false]
      r.removed("1")
      r.removed("2")
      ["1", "2"].map(r::isGranted) shouldBe [false, false]
    }

    // What RelayPages asks before it applies its limits: the refusal scrapeNow would give, with nothing sent, and only
    // a refusal unsent told to the caller, which gives the path's cooldown back (December 16 review, #21).
    "scrapeNowRefusal should say why scrapeNow can't ask the agent, and scrapeNow tell only of a request unsent" {
      val r = registry()
      var unsent = 0
      r.scrapeNowRefusal("none").shouldNotBeNull().reason shouldBe "The agent isn't connected"
      r.register("1", "L1", "a", "")
      r.scrapeNowRefusal("L1").shouldNotBeNull().apply {
        status shouldBe HttpStatusCode.ServiceUnavailable
        reason shouldBe "The agent's dashboard relay is down"
      }
      r.scrapeNow("L1", "/p", "c", unsent = { unsent++ }) shouldBe r.scrapeNowRefusal("L1")
      unsent shouldBe 1

      val requests = r.openRequests("1").shouldNotBeNull()
      r.openUpdates("1")
      r.scrapeNowRefusal("L1").shouldBeNull()
      requests.tryReceive().isFailure.shouldBeTrue()
      // A request sent and then failed isn't one.
      val sent = async { r.scrapeNow("L1", "/p", "c", unsent = { unsent++ }) }
      yield()
      r.removed("1")
      sent.await().shouldBeInstanceOf<ScrapeNowResult.Refused>().reason shouldBe "The agent disconnected"
      unsent shouldBe 1
      r.scrapeNowRefusal("L1").shouldNotBeNull().reason shouldBe "The agent isn't connected"
    }
  }
}

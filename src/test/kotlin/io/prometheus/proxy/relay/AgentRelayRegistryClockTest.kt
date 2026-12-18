@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.relay

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.prometheus.proxy.relay.AgentRelayRegistry.Refusal
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How long [AgentRelayRegistry] keeps a gone agent's launch, and a dropped launch's tombstone, and which launches go
 * first past its cap: by its monotonic clock, whichever way the wall clock, which its pages' times read, is set.
 * `AgentRelayRegistryTest` covers the rest of the registry.
 */
class AgentRelayRegistryClockTest : StringSpec() {
  private val clock = TestClock()

  private fun registry() = AgentRelayRegistry(relayLimits(1_000), 100, clock, timeSource = clock.ticks)

  init {
    // How long a launch has gone unwatched, or been dropped, is measured on the monotonic clock. Measured on the wall
    // clock, one set back kept a disconnected launch, and a tombstone, until the wall clock passed the time again, and
    // one set forward 10 minutes or more dropped every unwatched launch and tombstone at once, so another identity
    // could take a launch before its 10 minutes were up (December 16 review, #67).
    "a disconnected launch should go 10 minutes after its last socket, whichever way the wall clock is set" {
      clock.at = relayAt
      val r = registry().apply { register("1", "L1", "a", "") }
      r.removed("1")
      clock.at += 1.hours
      clock.ticks += 9.minutes
      r.page("L1").shouldNotBeNull()
      clock.at -= 2.hours
      clock.ticks += 1.minutes
      r.page("L1").shouldBeNull()
    }

    "a dropped launch's tombstone should hold it 10 minutes, whichever way the wall clock is set" {
      clock.at = relayAt
      val r = registry().apply { register("1", "L1", "a", "team-a") }
      r.removed("1")
      clock.at -= 1.hours
      clock.ticks += 10.minutes
      r.page("L1").shouldBeNull()
      clock.at += 2.hours
      clock.ticks += 9.minutes
      r.register("2", "L1", "a", "team-b") shouldBe Refusal.OTHER_IDENTITY
      clock.ticks += 1.minutes
      r.register("2", "L1", "a", "team-b").shouldBeNull()
    }

    "past the cap of 100, the longest idle launches should go, though the wall clock was set back" {
      clock.at = relayAt
      val r = registry()
      repeat(102) { r.register("a$it", "L$it", "n$it", "") }
      repeat(102) {
        r.removed("a$it")
        clock.advance(1.seconds)
        // By the wall clock, every launch after the first has been idle longer than it.
        if (it == 0) clock.at -= 1.hours
      }
      (0..1).forEach { r.page("L$it").shouldBeNull() }
      (2..101).forEach { r.page("L$it").shouldNotBeNull() }
    }
  }
}

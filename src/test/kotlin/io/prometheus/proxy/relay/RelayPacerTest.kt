@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.relay

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.prometheus.agent.relay.RelayDiffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
import kotlin.time.measureTime

/**
 * [RelayPacer]: an agent's update stream messages pass at once up to its burst, and past it at its rate, the rest
 * waiting, which holds the stream's next message unread, so gRPC's flow control slows the agent (December 4 audit, #2),
 * and streams sharing it take turns. How the relay streams use it is `ProxyServiceImplTest`'s.
 */
class RelayPacerTest : StringSpec() {
  // A pacer whose waits are recorded, each moving [clock] on as a wait would.
  private class Paced(
    perSecond: Int = 10,
    burst: Int = 3,
  ) {
    val clock = TestTimeSource()
    val waits = mutableListOf<Duration>()
    val pacer =
      RelayPacer(perSecond, burst, clock) {
        waits += it
        clock += it
      }
  }

  init {
    "messages up to the burst should pass at once" {
      Paced().apply {
        repeat(3) { pacer.admit() }
        waits.shouldBeEmpty()
      }
    }

    "a message past the burst should wait its share of a second, and each after it too" {
      Paced().apply {
        repeat(5) { pacer.admit() }
        waits shouldBe [100.milliseconds, 100.milliseconds]
      }
    }

    "a stream under its rate should never wait" {
      Paced().apply {
        repeat(20) {
          pacer.admit()
          clock += 100.milliseconds
        }
        waits.shouldBeEmpty()
      }
    }

    "a quiet stream should earn back its burst, and no more" {
      Paced().apply {
        repeat(3) { pacer.admit() }
        clock += 10.seconds
        repeat(3) { pacer.admit() }
        waits.shouldBeEmpty()
        pacer.admit()
        waits shouldBe [100.milliseconds]
      }
    }

    "with no pause given, a message past the burst should wait in real time" {
      val pacer = RelayPacer(perSecond = 20, burst = 1)
      pacer.admit()
      val waited = TimeSource.Monotonic.measureTime { pacer.admit() }
      waited shouldBeGreaterThanOrEqualTo 40.milliseconds
    }

    // Every update stream of an agent's connection shares its pacer, so a superseded stream still reading and the one
    // that replaced it admit at once: the one waiting holds the pacer, so the other can't take what its wait earned.
    "streams sharing a pacer should take turns, neither passing while the other waits" {
      val clock = TestTimeSource()
      val waits = mutableListOf<Duration>()
      val pacer =
        RelayPacer(perSecond = 10, burst = 1, timeSource = clock) {
          waits += it
          clock += it
          yield()
        }
      pacer.admit()
      withContext(Dispatchers.Default.limitedParallelism(1)) {
        launch { pacer.admit() }
        launch { pacer.admit() }
      }
      waits shouldBe [100.milliseconds, 100.milliseconds]
    }

    "a pacer should refuse a rate or a burst that isn't positive" {
      shouldThrow<IllegalArgumentException> { RelayPacer(perSecond = 0) }
      shouldThrow<IllegalArgumentException> { RelayPacer(burst = 0) }
    }

    // An honest agent's full state at the defaults, 20,000 paths of 20 scrapes and a full feed, in batches of at most
    // a megabyte, fits the burst with room for a second, and its changes, at most four a second, the rate.
    "an honest agent's full state at the defaults should pass within the burst" {
      val messages = RelayDiffer("a1").full(honestSnapshot()).size
      messages * 2 shouldBeLessThan RelayLimits.UPDATE_BURST
      Paced(RelayLimits.UPDATES_PER_SECOND, RelayLimits.UPDATE_BURST).apply {
        repeat(messages) { pacer.admit() }
        waits.shouldBeEmpty()
      }
    }
  }
}

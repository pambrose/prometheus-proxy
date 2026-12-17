@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import ch.qos.logback.classic.Level
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KLoggingEventBuilder
import io.github.oshai.kotlinlogging.KotlinLogging
import io.prometheus.common.KeyedThrottle.Admission
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

class KeyedThrottleTest : StringSpec() {
  private val logger = KotlinLogging.logger(LOGGER_NAME)

  init {
    "a key should pass once, and not again until its interval is over" {
      val clock = TestTimeSource()
      val throttle = KeyedThrottle<String>(1.minutes, 10, clock)

      throttle.tryAcquire("team-a").shouldBeTrue()
      throttle.tryAcquire("team-a").shouldBeFalse()
      clock += 59.seconds
      throttle.tryAcquire("team-a").shouldBeFalse()
      clock += 1.seconds
      throttle.tryAcquire("team-a").shouldBeTrue()
      throttle.tryAcquire("team-a").shouldBeFalse()
    }

    // A caller that keeps calling must still pass once an interval: were each refusal to restart the interval, a
    // client calling more often than that would never be warned about again.
    "a refused call should not restart its key's interval or take a new mark" {
      val clock = TestTimeSource()
      val timeSource = mockk<TimeSource> { every { markNow() } answers { clock.markNow() } }
      val throttle = KeyedThrottle<String>(1.minutes, 10, timeSource)

      throttle.tryAcquire("team-a").shouldBeTrue()
      repeat(3) {
        clock += 20.seconds
        throttle.tryAcquire("team-a") shouldBe (it == 2)
      }

      verify(exactly = 2) { timeSource.markNow() }
    }

    "each key should have an interval of its own" {
      val clock = TestTimeSource()
      val throttle = KeyedThrottle<String>(1.minutes, 10, clock)

      throttle.tryAcquire("team-a").shouldBeTrue()
      clock += 30.seconds
      throttle.tryAcquire("team-b").shouldBeTrue()
      throttle.tryAcquire("team-a").shouldBeFalse()
      clock += 30.seconds
      throttle.tryAcquire("team-a").shouldBeTrue()
      throttle.tryAcquire("team-b").shouldBeFalse()
    }

    // The map is ordered by when each key was last asked about, refused or not, so a key that keeps being refused stays
    // remembered and a key no one has asked about for longest goes first.
    // A relayed Scrape now the registry refused unsent gives its path's cooldown back (December 16 review, #21).
    "a forgotten key should pass again at once, and other keys keep their intervals" {
      val throttle = KeyedThrottle<String>(1.minutes, 10, TestTimeSource())
      throttle.tryAcquire("team-a").shouldBeTrue()
      throttle.tryAcquire("team-b").shouldBeTrue()

      throttle.forget("team-a")
      throttle.forget("never-asked")

      throttle.size shouldBe 1
      throttle.tryAcquire("team-a").shouldBeTrue()
      throttle.tryAcquire("team-a").shouldBeFalse()
      throttle.tryAcquire("team-b").shouldBeFalse()
    }

    "past its cap it should forget the key asked about least recently, which then passes as a new one would" {
      val throttle = KeyedThrottle<String>(1.minutes, 2, TestTimeSource())

      throttle.tryAcquire("a").shouldBeTrue()
      throttle.tryAcquire("b").shouldBeTrue()
      throttle.tryAcquire("a").shouldBeFalse()
      throttle.tryAcquire("c").shouldBeTrue()
      throttle.size shouldBe 2

      throttle.tryAcquire("a").shouldBeFalse()
      throttle.tryAcquire("b").shouldBeTrue()
      throttle.tryAcquire("c").shouldBeTrue()
      throttle.size shouldBe 2
    }

    "an interval or cap that isn't positive should be refused" {
      [Duration.ZERO, (-1).seconds].forEach { interval ->
        shouldThrow<IllegalArgumentException> { KeyedThrottle<String>(interval, 10) }
      }
      shouldThrow<IllegalArgumentException> { KeyedThrottle<String>(1.minutes, 0) }
      shouldThrow<IllegalArgumentException> { KeyedThrottle<String>(1.minutes, 10, maxPassesPerInterval = 0) }
    }

    // A caller who picks a fresh key for each call, such as a client rotating through IPv6 addresses, passed every
    // time, since each key passes once (December 4 audit, #12).
    "past maxPassesPerInterval a new key should be refused, and not remembered, until a new interval starts" {
      val clock = TestTimeSource()
      val throttle = KeyedThrottle<String>(1.minutes, 100, clock, maxPassesPerInterval = 2)

      throttle.tryAcquire("a").shouldBeTrue()
      clock += 30.seconds
      throttle.tryAcquire("b").shouldBeTrue()
      throttle.tryAcquire("c").shouldBeFalse()
      throttle.size shouldBe 2

      // The interval counts from its first pass, a's, not from b's.
      clock += 30.seconds
      throttle.tryAcquire("c").shouldBeTrue()
      throttle.tryAcquire("a").shouldBeTrue()
      throttle.tryAcquire("d").shouldBeFalse()
      throttle.tryAcquire("b").shouldBeFalse()
    }

    // So a caller can say, once an interval, that the cap has hidden lines, which a flood would otherwise hide unsaid.
    "admit should tell the first key the cap refuses in an interval apart from the rest" {
      val clock = TestTimeSource()
      val throttle = KeyedThrottle<String>(1.minutes, 100, clock, maxPassesPerInterval = 1)

      ["a", "b", "c", "a"].map { throttle.admit(it) } shouldBe
        [Admission.PASSED, Admission.CAPPED, Admission.REFUSED, Admission.REFUSED]
      clock += 1.minutes
      ["b", "c", "d"].map { throttle.admit(it) } shouldBe [Admission.PASSED, Admission.CAPPED, Admission.REFUSED]
    }

    "a warnings throttle should pass each key once a minute, and twenty keys a minute in all" {
      val clock = TestTimeSource()
      val throttle = KeyedThrottle.forWarnings<String>(clock)

      (1..25).count { throttle.tryAcquire("address-$it") } shouldBe 20
      throttle.tryAcquire("address-1").shouldBeFalse()
      clock += 1.minutes
      throttle.tryAcquire("address-1").shouldBeTrue()
      (1..25).count { throttle.tryAcquire("other-$it") } shouldBe 19
    }

    "warnThrottled should log at WARN when its key passes, and at DEBUG otherwise" {
      val throttle = KeyedThrottle.forWarnings<String>(TestTimeSource())
      val events =
        captureLogs(LOGGER_NAME, Level.DEBUG) {
          repeat(3) { logger.warnThrottled(throttle, "client") { "Refused a call" } }
          logger.warnThrottled(throttle, "another client") { "Refused another call" }
        }

      events.map { it.level to it.formattedMessage } shouldBe
        [
          Level.WARN to "Refused a call",
          Level.DEBUG to "Refused a call",
          Level.DEBUG to "Refused a call",
          Level.WARN to "Refused another call",
        ]
    }

    "warnThrottled should log a refused key's line at DEBUG alone" {
      val throttle = mockk<KeyedThrottle<String>> { every { admit("client") } returns Admission.REFUSED }
      val logger = mockk<KLogger>(relaxed = true)

      logger.warnThrottled(throttle, "client") { "Refused a call" }

      verify(exactly = 1) { logger.debug(any<() -> Any?>()) }
      verify(exactly = 0) { logger.at(any(), any<KLoggingEventBuilder.() -> Unit>()) }
    }

    "warnThrottled should log the first line the cap refuses at its level, saying the rest go to DEBUG" {
      val throttle = KeyedThrottle.forWarnings<String>(TestTimeSource())
      val events =
        captureLogs(LOGGER_NAME, Level.DEBUG) {
          (1..22).forEach { logger.warnThrottled(throttle, "address-$it") { "Refused address-$it" } }
        }

      events.take(20).map { it.level to it.formattedMessage } shouldBe
        (1..20).map { Level.WARN to "Refused address-$it" }
      events.drop(20).map { it.level to it.formattedMessage } shouldBe
        [
          Level.WARN to "Refused address-21 (more such lines than the log takes this minute: the rest go to DEBUG)",
          Level.DEBUG to "Refused address-22",
        ]
    }

    "warnThrottled should log at the level it's given" {
      val throttle = KeyedThrottle.forWarnings<String>(TestTimeSource())
      val events =
        captureLogs(LOGGER_NAME, Level.DEBUG) {
          repeat(2) {
            logger.warnThrottled(throttle, "client", io.github.oshai.kotlinlogging.Level.INFO) { "Refused a header" }
          }
        }

      events.map { it.level to it.formattedMessage } shouldBe
        [Level.INFO to "Refused a header", Level.DEBUG to "Refused a header"]
    }

    // Time stands still here, so of all the calls racing for one key exactly one may pass.
    "of concurrent calls for one key, exactly one should pass" {
      val throttle = KeyedThrottle<String>(1.minutes, 10, TestTimeSource())

      val passed =
        withContext(Dispatchers.Default) {
          List(8) { async { (1..1_000).count { throttle.tryAcquire("team-a") } } }.awaitAll().sum()
        }

      passed shouldBe 1
    }
  }
}

private const val LOGGER_NAME = "io.prometheus.common.KeyedThrottleTest"

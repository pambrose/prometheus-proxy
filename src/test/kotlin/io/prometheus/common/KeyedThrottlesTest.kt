@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import ch.qos.logback.classic.Level
import io.github.oshai.kotlinlogging.KotlinLogging
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.prometheus.common.KeyedThrottle.Admission
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

class KeyedThrottlesTest : StringSpec() {
  private val logger = KotlinLogging.logger(LOGGER_NAME)

  // The kinds of line a test throttles.
  private enum class Kind { FIRST, SECOND, THIRD }

  init {
    "each kind should have a throttle of its own, made once" {
      val throttleOf = mockk<(Kind) -> KeyedThrottle<String>>()
      every { throttleOf(any()) } answers { KeyedThrottle.forWarnings() }

      val throttles = KeyedThrottles(Kind::class, throttleOf)

      Kind.entries.forEach { verify(exactly = 1) { throttleOf(it) } }
      throttles[Kind.FIRST] shouldBeSameInstanceAs throttles[Kind.FIRST]
      Kind.entries.map { throttles[it] }.toSet().size shouldBe Kind.entries.size
    }

    "a key that passed for one kind should still pass for another" {
      val throttles = KeyedThrottles(Kind::class) { KeyedThrottle.forWarnings(TestTimeSource()) }

      throttles[Kind.FIRST].tryAcquire("agent-1").shouldBeTrue()
      throttles[Kind.FIRST].tryAcquire("agent-1").shouldBeFalse()
      throttles[Kind.SECOND].tryAcquire("agent-1").shouldBeTrue()
      throttles[Kind.THIRD].tryAcquire("agent-1").shouldBeTrue()
    }

    // One kind's flood reaching its cap leaves another kind's twenty a minute untouched.
    "each kind should keep a cap of its own" {
      val clock = TestTimeSource()
      val throttles = KeyedThrottles(Kind::class) { KeyedThrottle.forWarnings(clock) }

      (1..25).map { throttles[Kind.FIRST].admit("address-$it") }.count { it == Admission.PASSED } shouldBe 20
      throttles[Kind.FIRST].admit("address-26") shouldBe Admission.REFUSED
      (1..25).count { throttles[Kind.SECOND].tryAcquire("address-$it") } shouldBe 20
    }

    "by default each kind's throttle should be a warnings throttle" {
      val throttles = KeyedThrottles(Kind::class)

      Kind.entries.forEach { kind -> (1..25).count { throttles[kind].tryAcquire("address-$it") } shouldBe 20 }
    }

    "each kind should keep the throttle it was given" {
      val clock = TestTimeSource()
      val throttles =
        KeyedThrottles(Kind::class) {
          when (it) {
            Kind.FIRST -> KeyedThrottle(1.minutes, 10, clock, maxPassesPerInterval = 1)
            else -> KeyedThrottle.forWarnings(clock)
          }
        }

      (1..3).count { throttles[Kind.FIRST].tryAcquire("address-$it") } shouldBe 1
      (1..3).count { throttles[Kind.SECOND].tryAcquire("address-$it") } shouldBe 3
    }

    "warnThrottled should log a kind's repeats at DEBUG, and another kind's line for the key at its level" {
      val throttles = KeyedThrottles(Kind::class) { KeyedThrottle.forWarnings(TestTimeSource()) }
      val events =
        captureLogs(LOGGER_NAME, Level.DEBUG) {
          repeat(2) { logger.warnThrottled(throttles, Kind.FIRST, "client") { "Refused a call" } }
          logger.warnThrottled(throttles, Kind.SECOND, "client") { "Refused another call" }
          logger.warnThrottled(throttles, Kind.THIRD, "client", io.github.oshai.kotlinlogging.Level.INFO) {
            "Refused a header"
          }
        }

      events.map { it.level to it.formattedMessage } shouldBe
        [
          Level.WARN to "Refused a call",
          Level.DEBUG to "Refused a call",
          Level.WARN to "Refused another call",
          Level.INFO to "Refused a header",
        ]
    }

    "warnThrottled should ask only the kind's throttle" {
      val first = mockk<KeyedThrottle<String>> { every { admit("client") } returns Admission.REFUSED }
      val second = mockk<KeyedThrottle<String>>()
      val throttles = KeyedThrottles(Kind::class) { if (it == Kind.FIRST) first else second }

      logger.warnThrottled(throttles, Kind.FIRST, "client") { "Refused a call" }

      verify(exactly = 1) { first.admit("client") }
      verify(exactly = 0) { second.admit(any()) }
    }
  }
}

private const val LOGGER_NAME = "io.prometheus.common.KeyedThrottlesTest"

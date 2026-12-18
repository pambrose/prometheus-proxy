@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.prometheus.common.KeyedThrottle.Admission
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

class KeyedThrottlesTest : StringSpec() {
  // The kinds of line a test throttles.
  private enum class Kind { FIRST, SECOND, THIRD }

  init {
    "each kind should have a throttle of its own" {
      val throttles = KeyedThrottles(Kind::class)

      throttles[Kind.FIRST] shouldBeSameInstanceAs throttles[Kind.FIRST]
      Kind.entries.map { throttles[it] }.toSet().size shouldBe Kind.entries.size
    }

    "a key that passed for one kind should still pass for another" {
      val throttles = KeyedThrottles(Kind::class, TestTimeSource())

      throttles[Kind.FIRST].tryAcquire("agent-1").shouldBeTrue()
      throttles[Kind.FIRST].tryAcquire("agent-1").shouldBeFalse()
      throttles[Kind.SECOND].tryAcquire("agent-1").shouldBeTrue()
      throttles[Kind.THIRD].tryAcquire("agent-1").shouldBeTrue()
    }

    // One kind's flood reaching its cap leaves another kind's twenty a minute untouched; the given clock resets it.
    "each kind should keep a cap of its own, on the clock it was given" {
      val clock = TestTimeSource()
      val throttles = KeyedThrottles(Kind::class, clock)

      (1..25).map { throttles[Kind.FIRST].admit("address-$it") }.count { it == Admission.PASSED } shouldBe 20
      throttles[Kind.FIRST].admit("address-26") shouldBe Admission.REFUSED
      (1..25).count { throttles[Kind.SECOND].tryAcquire("address-$it") } shouldBe 20

      clock += 1.minutes
      throttles[Kind.FIRST].admit("address-26") shouldBe Admission.PASSED
    }

    "by default each kind's throttle should be a warnings throttle" {
      val throttles = KeyedThrottles(Kind::class)

      Kind.entries.forEach { kind -> (1..25).count { throttles[kind].tryAcquire("address-$it") } shouldBe 20 }
    }
  }
}

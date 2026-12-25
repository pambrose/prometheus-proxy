package io.prometheus.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class RetryPacingTest : StringSpec() {
  init {
    "the first try should be due at once, and the waits after it should double up to the longest" {
      val pacing = RetryPacing(TestTimeSource(), 10.seconds, 300.seconds)

      val waits = generateSequence(pacing.next(null)) { pacing.next(it) }.map { it.wait }

      waits.take(8).toList() shouldBe [0, 10, 20, 40, 80, 160, 300, 300].map { it.seconds }
    }

    "a backoff should be due once its wait is up" {
      val clock = TestTimeSource()
      val backoff = RetryPacing(clock, 10.seconds, 300.seconds).afterInterval()

      clock += 9.seconds
      backoff.isDue.shouldBeFalse()
      backoff.remaining shouldBe 1.seconds

      clock += 2.seconds
      backoff.isDue.shouldBeTrue()
      backoff.remaining shouldBe Duration.ZERO
    }

    "paths should back off only with a longest wait past their loop's interval" {
      RetryPacing(TestTimeSource(), 10.seconds, 30.seconds).backsOff.shouldBeTrue()
      RetryPacing(TestTimeSource(), 30.seconds, 30.seconds).backsOff.shouldBeFalse()
    }
  }
}

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.prometheus.load.support.ScalingFit

class ScalingFitTest : StringSpec() {
  init {
    "points on a line should fit it exactly" {
      val fit = ScalingFit.of([1.0 to 12.0, 2.0 to 14.0, 4.0 to 18.0]).shouldNotBeNull()
      fit.slope shouldBe (2.0 plusOrMinus 1e-9)
      fit.intercept shouldBe (10.0 plusOrMinus 1e-9)
      fit.r2 shouldBe (1.0 plusOrMinus 1e-9)
      fit.points shouldBe 3
    }

    "scattered points should fit their least-squares line, with an r² under 1" {
      val fit = ScalingFit.of([0.0 to 1.0, 1.0 to 3.0, 2.0 to 2.0, 3.0 to 5.0]).shouldNotBeNull()
      fit.slope shouldBe (1.1 plusOrMinus 1e-9)
      fit.intercept shouldBe (1.1 plusOrMinus 1e-9)
      fit.r2 shouldBeLessThan 1.0
    }

    "fewer than two distinct x values should fit no line" {
      ScalingFit.of([]).shouldBeNull()
      ScalingFit.of([5.0 to 1.0]).shouldBeNull()
      ScalingFit.of([5.0 to 1.0, 5.0 to 2.0]).shouldBeNull()
    }

    "a flat line should fit with a zero slope" {
      ScalingFit.of([1.0 to 7.0, 2.0 to 7.0, 3.0 to 7.0]).shouldNotBeNull().slope shouldBe (0.0 plusOrMinus 1e-9)
    }
  }
}

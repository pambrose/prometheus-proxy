@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.prometheus.load.support.ChurnTracker

class ChurnTrackerTest : StringSpec() {
  init {
    "a scrape overlapping its agent's restart should be counted apart" {
      val tracker = ChurnTracker()
      tracker.down(1, now = 100)
      tracker.up(1, now = 200)
      tracker.affected(1, from = 150, to = 160) shouldBe true
      tracker.affected(1, from = 50, to = 100) shouldBe true
      tracker.affected(1, from = 200, to = 300) shouldBe true
    }

    "a scrape outside its agent's restarts, or of another agent's path, should not" {
      val tracker = ChurnTracker()
      tracker.down(1, now = 100)
      tracker.up(1, now = 200)
      tracker.affected(1, from = 10, to = 99) shouldBe false
      tracker.affected(1, from = 201, to = 300) shouldBe false
      tracker.affected(2, from = 150, to = 160) shouldBe false
    }

    "an agent still down should affect every scrape since it went down" {
      val tracker = ChurnTracker()
      tracker.down(3, now = 100)
      tracker.affected(3, from = 1_000_000, to = 1_000_001) shouldBe true
      tracker.affected(3, from = 10, to = 99) shouldBe false
    }

    "each restart should count, and each window close on its own" {
      val tracker = ChurnTracker()
      tracker.down(1, now = 100)
      tracker.up(1, now = 200)
      tracker.down(1, now = 1_000)
      tracker.up(1, now = 1_100)
      tracker.down(2, now = 500)
      tracker.restarts shouldBe 3
      tracker.affected(1, from = 500, to = 600) shouldBe false
      tracker.affected(1, from = 1_050, to = 1_060) shouldBe true
    }

    "an agent marked up that never went down should change nothing" {
      val tracker = ChurnTracker()
      tracker.up(4, now = 100)
      tracker.restarts shouldBe 0
      tracker.affected(4, from = 0, to = 1_000) shouldBe false
    }
  }
}

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Job
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.minutes

class ConnectionHoldTest : StringSpec() {
  private fun ConnectionHold.hasLeft() = isOver(quietFor = ZERO, maxQuiet = 1.minutes)

  init {
    "the first call that names the agent should bind it to that call's identity" {
      val hold = ConnectionHold()
      hold.identity.shouldBeNull()
      hold.admits("team_a") shouldBe true
      hold.admits("team_b") shouldBe false
      hold.admits("") shouldBe false
      hold.admits("team_a") shouldBe true
      hold.identity shouldBe "team_a"
    }

    "only the launch that registered first should register again, and only as its identity" {
      val hold = ConnectionHold()
      hold.register("team_a", "launch-1") shouldBe true
      hold.register("team_a", "launch-2") shouldBe false
      hold.register("team_b", "launch-1") shouldBe false
      hold.register("team_a", "launch-1") shouldBe true
    }

    "a registration refused for its identity should leave its launch out" {
      val hold = ConnectionHold()
      hold.admits("team_a") shouldBe true
      hold.register("team_b", "launch-2") shouldBe false
      hold.register("team_a", "launch-1") shouldBe true
    }

    "an agent should have left once its request stream ends" {
      val hold = ConnectionHold()
      val stream = Job()
      hold.register("", "launch-1")
      hold.streamOpened(stream)
      hold.hasLeft() shouldBe false
      hold.streamEnded(stream)
      hold.hasLeft() shouldBe true
    }

    "a newer path notices stream should cancel the older one, and neither's end count as leaving" {
      val hold = ConnectionHold()
      val (older, newer) = List(2) { Job() }
      hold.register("", "launch-1")
      hold.streamOpened(Job())
      hold.noticesOpened(older)
      hold.noticesOpened(newer)
      older.isCancelled shouldBe true
      newer.isCancelled shouldBe false
      newer.cancel()
      hold.hasLeft() shouldBe false
    }

    "an older request stream should be cancelled by a newer one, and its end not count as leaving" {
      val hold = ConnectionHold()
      val (older, newer) = List(2) { Job() }
      hold.register("", "launch-1")
      hold.streamOpened(older)
      hold.streamOpened(newer)
      older.isCancelled shouldBe true
      newer.isCancelled shouldBe false
      hold.streamEnded(older)
      hold.hasLeft() shouldBe false
      hold.streamEnded(newer)
      hold.hasLeft() shouldBe true
    }

    // The agent has reconnected, and opens its newer streams only once it has registered its paths
    "an agent that registers again should have its older streams cancelled, and their end not count as leaving" {
      val hold = ConnectionHold()
      val (requests, notices) = List(2) { Job() }
      hold.register("", "launch-1")
      hold.streamOpened(requests)
      hold.noticesOpened(notices)
      hold.register("", "launch-1") shouldBe true
      requests.isCancelled shouldBe true
      notices.isCancelled shouldBe true
      hold.streamEnded(requests)
      hold.hasLeft() shouldBe false
    }

    "a registration that is refused should leave the agent's streams open" {
      val hold = ConnectionHold()
      val (requests, notices) = List(2) { Job() }
      hold.register("team_a", "launch-1")
      hold.streamOpened(requests)
      hold.noticesOpened(notices)
      hold.register("team_a", "launch-2") shouldBe false
      hold.register("team_b", "launch-1") shouldBe false
      requests.isCancelled shouldBe false
      notices.isCancelled shouldBe false
    }
  }
}

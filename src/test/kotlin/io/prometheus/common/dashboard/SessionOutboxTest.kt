@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common.dashboard

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * [SessionOutbox]: the frames a dashboard session has waiting for its browser, bounded by their characters as well as
 * their count, so a page that stops reading holds a few at most, however large each is (December 4 audit, #2). That a
 * session whose outbox refuses a frame is ended is `DashboardPushTest`'s.
 */
class SessionOutboxTest : StringSpec() {
  init {
    "a frame should always be queued when none waits, whatever its size" {
      SessionOutbox(maxChars = 10, maxFrames = 2).apply {
        offer("x".repeat(1_000)).shouldBeTrue()
        waiting shouldBe 1
      }
    }

    "a frame should be refused once the waiting frames' characters would pass the limit" {
      SessionOutbox(maxChars = 10, maxFrames = 32).apply {
        offer("12345").shouldBeTrue()
        offer("12345").shouldBeTrue()
        offer("1").shouldBeFalse()
        waiting shouldBe 2
      }
    }

    "a frame should be refused once the most frames wait, however small" {
      SessionOutbox(maxChars = 1_000, maxFrames = 2).apply {
        offer("a").shouldBeTrue()
        offer("b").shouldBeTrue()
        offer("c").shouldBeFalse()
      }
    }

    "frames should be written in order, each counted until its write returns" {
      val outbox = SessionOutbox(maxChars = 10, maxFrames = 32)
      val written = Channel<String>()
      val release = CompletableDeferred<Unit>()
      coroutineScope {
        val writer =
          launch {
            outbox.drain { text ->
              written.send(text)
              release.await()
            }
          }
        outbox.offer("12345").shouldBeTrue()
        outbox.offer("12345").shouldBeTrue()
        written.receive() shouldBe "12345"
        // The first is being written, so it still counts.
        outbox.offer("1").shouldBeFalse()
        release.complete(Unit)
        written.receive() shouldBe "12345"
        writer.cancel()
      }
    }

    "a closed outbox should refuse a frame, and end its drain once the queued ones are written" {
      val outbox = SessionOutbox()
      outbox.offer("a").shouldBeTrue()
      outbox.close()
      outbox.offer("b").shouldBeFalse()
      coroutineScope {
        val written = mutableListOf<String>()
        async { outbox.drain { written += it } }.await()
        written shouldBe ["a"]
      }
      outbox.waiting shouldBe 0
    }
  }
}

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common.dashboard

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.http.HttpStatusCode
import io.mockk.mockk
import io.prometheus.common.dashboard.ScrapeNowResult.Refused
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.time.TestTimeSource

// The limits a dashboard's scrape-now runs within: a few at once in each group, and each path once a cooldown.
class ScrapeNowLimitsTest : StringSpec() {
  // What a scrape that ran gives, the same for every one: the limits never look at it.
  private val ok = ScrapeNowResult.Done(mockk<ScrapeSummary>())

  // Starts a scrape of [path] in [group] that runs until [answer] is completed, its result to come.
  private fun CoroutineScope.running(
    limits: ScrapeNowLimits,
    path: String,
    answer: CompletableDeferred<ScrapeNowResult>,
    group: String = "",
  ): Deferred<ScrapeNowResult> =
    async(start = CoroutineStart.UNDISPATCHED) { limits.within(path, path, group) { answer.await() } }

  // The refusal of a scrape past [ScrapeNowLimits.MAX_CONCURRENT].
  private fun ScrapeNowResult.shouldBeBusy() =
    shouldBeInstanceOf<Refused>().apply {
      status shouldBe HttpStatusCode.TooManyRequests
      reason shouldBe "${ScrapeNowLimits.MAX_CONCURRENT} dashboard scrapes are running"
    }

  init {
    "a group's scrapes past the most at once should be refused, and another group's still run" {
      val limits = ScrapeNowLimits(TestTimeSource())
      val answer = CompletableDeferred<ScrapeNowResult>()
      coroutineScope {
        val first = (1..ScrapeNowLimits.MAX_CONCURRENT).map { running(limits, "a$it", answer, group = "agent-a") }
        limits.runningGroups shouldBe 1
        limits.within("a9", "a9", group = "agent-a") { ok }.shouldBeBusy()

        // Another agent's scrapes count on their own, as do the button's of the group no caller names.
        limits.within("b1", "b1", group = "agent-b") { ok } shouldBe ok
        limits.within("c1", "c1") { ok } shouldBe ok

        answer.complete(ok)
        first.awaitAll().forEach { it shouldBe ok }
      }
      // A group that's done leaves nothing behind, and has its places back.
      limits.runningGroups shouldBe 0
      limits.within("a9", "a9", group = "agent-a") { ok } shouldBe ok
    }

    "the group no caller names should hold the most at once for every scrape in it" {
      val limits = ScrapeNowLimits(TestTimeSource())
      val answer = CompletableDeferred<ScrapeNowResult>()
      coroutineScope {
        val first = (1..ScrapeNowLimits.MAX_CONCURRENT).map { running(limits, "p$it", answer) }
        limits.within("p9", "p9") { ok }.shouldBeBusy()
        answer.complete(ok)
        first.awaitAll()
      }
      limits.runningGroups shouldBe 0
    }

    "a path should be scraped at most once a cooldown, whatever its group, and its group's place given back" {
      val time = TestTimeSource()
      val limits = ScrapeNowLimits(time)
      limits.within("L1/orders", "orders", group = "L1") { ok } shouldBe ok
      limits.within("L1/orders", "orders", group = "L1") { ok }.shouldBeInstanceOf<Refused>().apply {
        status shouldBe HttpStatusCode.TooManyRequests
        reason shouldBe "/orders was scraped from the dashboard less than ${ScrapeNowLimits.COOLDOWN} ago"
      }
      limits.runningGroups shouldBe 0
      // Another key, another agent's same path, isn't held.
      limits.within("L2/orders", "orders", group = "L2") { ok } shouldBe ok
      time += ScrapeNowLimits.COOLDOWN
      limits.within("L1/orders", "orders", group = "L1") { ok } shouldBe ok
    }

    // A relayed Scrape now the registry refused unsent, its relay gone down since the page asked, spends no cooldown
    // (December 16 review, #21).
    "a scrape that gives its path's cooldown back should leave the path free to scrape again at once" {
      val limits = ScrapeNowLimits(TestTimeSource())
      val unsent = Refused(HttpStatusCode.ServiceUnavailable, "The agent's dashboard relay is down")
      limits.within("L1/orders", "orders", group = "L1") { unsent.also { limits.giveBack("L1/orders") } } shouldBe
        unsent

      limits.within("L1/orders", "orders", group = "L1") { ok } shouldBe ok
      limits.within("L1/orders", "orders", group = "L1") { ok }.shouldBeInstanceOf<Refused>().status shouldBe
        HttpStatusCode.TooManyRequests
    }

    "a scrape that throws should give its group's place back" {
      val limits = ScrapeNowLimits(TestTimeSource())
      shouldThrow<IllegalStateException> { limits.within("x", "x", group = "L1") { error("boom") } }
      limits.runningGroups shouldBe 0
    }
  }
}

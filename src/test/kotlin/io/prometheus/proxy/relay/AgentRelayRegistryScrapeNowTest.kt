@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.relay

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.prometheus.common.dashboard.ScrapeNowResult
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration.Companion.seconds

/**
 * A relayed Scrape now's wait for its reply ([AgentRelayRegistry.scrapeNow]) as the reply and its timeout meet, run in
 * virtual time, so the two come at the same moment. `AgentRelayRegistryTest` covers the rest of the registry.
 */
class AgentRelayRegistryScrapeNowTest : StringSpec() {
  private val clock = TestClock()

  private fun registry() = AgentRelayRegistry(relayLimits(1_000), 100, clock, timeSource = clock.ticks)

  init {
    // The reply taken from the waiting list as the wait times out, which the timeout then can't find: its result is on
    // its way, and is what the scrape gets, never a timeout. In virtual time, the reply comes at the very moment the
    // timeout fires, first, so the waiter, cancelled by the timeout before it resumes, finds it taken.
    "a Scrape now answered as its timeout fires should get the agent's reply" {
      runTest {
        val r = registry().apply { register("1", "L1", "a", "") }
        val requests = r.openRequests("1")!!
        val timeout = 5.seconds
        answerScrapeNow(r, "1", r.openUpdates("1"), requests, after = timeout)
        r.scrapeNow("L1", "/p", "c", timeout).shouldBeInstanceOf<ScrapeNowResult.Done>().summary.path shouldBe "/p"
        currentTime shouldBe timeout.inWholeMilliseconds
      }
    }
  }
}

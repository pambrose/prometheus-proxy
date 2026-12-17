@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.prometheus.common.ScrapeResults
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ScrapeRequestWrapperTest : StringSpec() {
  private fun createAgentContext(): AgentContext = AgentContext("test-remote-addr")

  private fun createWrapper(
    agentContext: AgentContext = createAgentContext(),
    path: String = "/metrics",
    encodedQueryParams: String = "",
    authHeader: String = "",
    accept: String? = null,
    debugEnabled: Boolean = false,
    scrapeTimeout: Duration? = null,
    dashboardScrape: Boolean = false,
  ) = ScrapeRequestWrapper(
    agentContext = agentContext,
    pathVal = path,
    encodedQueryParamsVal = encodedQueryParams,
    authHeaderVal = authHeader,
    acceptVal = accept,
    debugEnabledVal = debugEnabled,
    scrapeTimeoutVal = scrapeTimeout,
    dashboardScrapeVal = dashboardScrape,
  )

  init {
    // ==================== Creation Tests ====================

    // The client's timeout travels to the agent, which stops a scrape nobody is still waiting for.
    "should carry the client's scrape timeout in milliseconds" {
      createWrapper(scrapeTimeout = 2500.milliseconds).scrapeRequest.scrapeTimeoutMillis shouldBe 2500L
    }

    "should send no scrape timeout when the client gave none" {
      createWrapper().scrapeRequest.scrapeTimeoutMillis shouldBe 0L
    }

    "should round a positive sub-millisecond scrape timeout up to one millisecond" {
      createWrapper(scrapeTimeout = 400.microseconds).scrapeRequest.scrapeTimeoutMillis shouldBe 1L
    }

    // The agent leaves a scrape the dashboard asked for out of the scrape metrics it reports to Prometheus.
    "should tell the agent whether the dashboard asked for the scrape" {
      ScrapeRequestWrapper(createAgentContext(), "/metrics", "", "", null, false)
        .scrapeRequest.dashboardScrape shouldBe false
      createWrapper(dashboardScrape = true).scrapeRequest.dashboardScrape shouldBe true
    }

    "should create scrape request with correct path" {
      val wrapper = createWrapper(path = "/test/metrics")

      wrapper.scrapeRequest.path shouldBe "/test/metrics"
    }

    "should create scrape request with agent id from context" {
      val context = createAgentContext()
      val wrapper = createWrapper(agentContext = context)

      wrapper.scrapeRequest.agentId shouldBe context.agentId
    }

    "should generate unique scrapeIds" {
      val wrapper1 = createWrapper()
      val wrapper2 = createWrapper()

      wrapper1.scrapeId shouldBe wrapper1.scrapeRequest.scrapeId
      wrapper1.scrapeId shouldNotBe wrapper2.scrapeId
    }

    "should set debug enabled flag" {
      val wrapper = createWrapper(debugEnabled = true)

      wrapper.scrapeRequest.debugEnabled shouldBe true
    }

    "should set encoded query params" {
      val wrapper = createWrapper(encodedQueryParams = "foo=bar&baz=qux")

      wrapper.scrapeRequest.encodedQueryParams shouldBe "foo=bar&baz=qux"
    }

    "should set accept header" {
      val wrapper = createWrapper(accept = "text/plain")

      wrapper.scrapeRequest.accept shouldBe "text/plain"
    }

    "should handle null accept as empty string" {
      val wrapper = createWrapper(accept = null)

      wrapper.scrapeRequest.accept shouldBe ""
    }

    "should set auth header" {
      val wrapper = createWrapper(authHeader = "Bearer token123")

      wrapper.scrapeRequest.authHeader shouldBe "Bearer token123"
    }

    // ==================== ScrapeResults Tests ====================

    "scrapeResults should be null initially" {
      val wrapper = createWrapper()

      wrapper.scrapeResults.shouldBeNull()
    }

    // ==================== Age Duration Tests ====================

    "ageDuration should be non-negative and increase over time" {
      val wrapper = createWrapper()
      val initialAge = wrapper.ageDuration()

      Thread.sleep(50)

      val laterAge = wrapper.ageDuration()
      (laterAge > initialAge) shouldBe true
    }

    // ==================== Completion Tests ====================

    "awaitCompleted should return true when complete() is called with results" {
      val wrapper = createWrapper()

      launch {
        Thread.sleep(50)
        wrapper.complete(ScrapeResults(srAgentId = "agent-1", srScrapeId = wrapper.scrapeId))
      }

      val result = wrapper.awaitCompleted(5.seconds)
      result.shouldBeTrue()
    }

    "awaitCompleted should return false on timeout" {
      val wrapper = createWrapper()

      // Do not call complete() — should time out
      val result = wrapper.awaitCompleted(100.milliseconds)
      result.shouldBeFalse()
    }

    // A wait of no time ends before it starts, so only the completion itself says whether the request completed: the
    // check a request completed as its wait timed out takes too.
    "awaitCompleted with no time to wait should say whether the request has completed" {
      val wrapper = createWrapper()

      val before = wrapper.awaitCompleted(Duration.ZERO)
      wrapper.complete(ScrapeResults(srAgentId = "agent-1", srScrapeId = wrapper.scrapeId))

      before.shouldBeFalse()
      wrapper.awaitCompleted(Duration.ZERO).shouldBeTrue()
    }

    // ==================== toString Tests ====================

    "toString should include scrapeId and path" {
      val wrapper = createWrapper(path = "/test/path")

      val str = wrapper.toString()
      str shouldContain "scrapeId"
      str shouldContain "/test/path"
    }

    // ==================== complete() Tests ====================

    "complete should not throw" {
      val wrapper = createWrapper()

      // Should not throw
      wrapper.complete(ScrapeResults(srAgentId = "agent-1", srScrapeId = wrapper.scrapeId))
    }

    // ==================== awaitCompleted Edge Cases ====================

    "awaitCompleted should return true immediately when already completed with results" {
      val wrapper = createWrapper()

      wrapper.complete(ScrapeResults(srAgentId = "agent-1", srScrapeId = wrapper.scrapeId))

      // After complete() with results, awaitCompleted should return true quickly
      val result = wrapper.awaitCompleted(5.seconds)
      result.shouldBeTrue()
    }

    // ==================== Bug #13: awaitCompleted parameter name ====================
    // The parameter was renamed from `waitMillis` to `timeout` since its type is Duration,
    // not milliseconds. These tests verify the named parameter works correctly.

    "awaitCompleted timeout parameter should accept Duration values" {
      val wrapper = createWrapper()

      launch {
        Thread.sleep(50)
        wrapper.complete(ScrapeResults(srAgentId = "agent-1", srScrapeId = wrapper.scrapeId))
      }

      // Using named parameter `timeout`
      val result = wrapper.awaitCompleted(timeout = 5.seconds)
      result.shouldBeTrue()
    }

    "awaitCompleted timeout should respect short durations" {
      val wrapper = createWrapper()

      // Using named parameter `timeout` with a short duration — should time out
      val result = wrapper.awaitCompleted(timeout = 50.milliseconds)
      result.shouldBeFalse()
    }

    // ==================== Constructor Validation Tests ====================

    "constructor should throw on empty agentId" {
      val mockContext = mockk<AgentContext>(relaxed = true)
      every { mockContext.agentId } returns ""

      shouldThrow<IllegalArgumentException> {
        ScrapeRequestWrapper(
          agentContext = mockContext,
          pathVal = "/metrics",
          encodedQueryParamsVal = "",
          authHeaderVal = "",
          acceptVal = null,
          debugEnabledVal = false,
        )
      }
    }

    // ==================== complete() Idempotency Tests ====================

    "complete should not throw when called multiple times" {
      val wrapper = createWrapper()
      val results = ScrapeResults(srAgentId = "agent-1", srScrapeId = wrapper.scrapeId)

      wrapper.complete(results).shouldBeTrue()
      // Second call should be a no-op (returns false) — channel already closed
      wrapper.complete(results).shouldBeFalse()
    }

    // Bug #15 / finding 16: complete() uses an AtomicBoolean so the channel is closed exactly once and
    // only the first (winning) call publishes its result, so a losing racer can't clobber it.
    "complete should close channel and publish only once" {
      val wrapper = createWrapper()

      wrapper.complete(ScrapeResults(srAgentId = "agent-1", srScrapeId = wrapper.scrapeId)).shouldBeTrue()

      // Second and third calls should be no-ops (return false, no exceptions)
      wrapper.complete(ScrapeResults(srAgentId = "agent-1", srScrapeId = wrapper.scrapeId)).shouldBeFalse()
      wrapper.complete(ScrapeResults(srAgentId = "agent-1", srScrapeId = wrapper.scrapeId)).shouldBeFalse()
    }

    // ==================== proxyFailure Tests ====================

    "a result from the agent should carry no proxy failure" {
      val wrapper = createWrapper()

      wrapper.complete(ScrapeResults(srAgentId = "agent-1", srScrapeId = wrapper.scrapeId))

      wrapper.proxyFailure.shouldBeNull()
    }

    "a proxy-made failure should be recorded with its result" {
      val wrapper = createWrapper()

      wrapper.complete(
        ScrapeResults(srAgentId = "agent-1", srScrapeId = wrapper.scrapeId, srStatusCode = 503),
        ProxyFailure.PROXY_STOPPED,
      )

      wrapper.proxyFailure shouldBe ProxyFailure.PROXY_STOPPED
    }

    // The failure travels behind the same CAS as the result, so the label always describes the published result:
    // a disconnect racing the agent's real answer can't relabel it, nor can a second, different failure.
    "a losing racer should not change the recorded proxy failure" {
      val answered = createWrapper()
      answered.complete(ScrapeResults(srAgentId = "agent-1", srScrapeId = answered.scrapeId, srStatusCode = 200))
      answered.complete(
        ScrapeResults(srAgentId = "agent-1", srScrapeId = answered.scrapeId),
        ProxyFailure.AGENT_DISCONNECTED,
      ).shouldBeFalse()
      answered.proxyFailure.shouldBeNull()

      val stopped = createWrapper()
      stopped.complete(ScrapeResults(srAgentId = "agent-1", srScrapeId = stopped.scrapeId), ProxyFailure.PROXY_STOPPED)
      stopped.complete(
        ScrapeResults(srAgentId = "agent-1", srScrapeId = stopped.scrapeId),
        ProxyFailure.AGENT_DISCONNECTED,
      ).shouldBeFalse()
      stopped.proxyFailure shouldBe ProxyFailure.PROXY_STOPPED
    }

    // ==================== In-flight result charge (December 4 audit, #11) ====================

    "chargeChunk should add to the budget until the result is given back, once, after which it charges nothing" {
      val budget = ResultBytes(maxTotal = 100, maxPerIdentity = 100)
      val wrapper = createWrapper()

      wrapper.chargeChunk(30, budget).shouldBeNull()
      wrapper.chargeChunk(30, budget).shouldBeNull()
      budget.held shouldBe 60

      wrapper.releaseResult(budget)
      wrapper.releaseResult(budget)
      budget.held shouldBe 0

      wrapper.chargeChunk(30, budget).shouldBeNull()
      budget.held shouldBe 0
    }

    "chargeResult should charge a whole result only for what its chunks didn't cover" {
      val budget = ResultBytes(maxTotal = 100, maxPerIdentity = 100)
      val wrapper = createWrapper()
      wrapper.chargeChunk(30, budget).shouldBeNull()

      wrapper.chargeResult(30, budget).shouldBeNull()
      budget.held shouldBe 30
      wrapper.chargeResult(50, budget).shouldBeNull()
      budget.held shouldBe 50
    }

    "chargeChunk should return the refusal, charging nothing, for bytes past the budget" {
      val budget = ResultBytes(maxTotal = 50, maxPerIdentity = 50)
      val wrapper = createWrapper()

      wrapper.chargeChunk(51, budget).shouldNotBeNull() shouldContain "maxInFlightResultMBytes"

      wrapper.releaseResult(budget)
      budget.held shouldBe 0
    }
  }
}

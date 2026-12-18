@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.prometheus.common.ScrapeResults
import kotlinx.coroutines.async
import kotlinx.coroutines.yield
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.measureTimedValue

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

    // The age is the time since the request was made, so it lies between the times since two marks taken on either
    // side of its making, without a sleep: the spin only makes sure the later mark has a nonzero age to fall below.
    "ageDuration should be the time since the request was made" {
      val before = TimeSource.Monotonic.markNow()
      val wrapper = createWrapper()
      val after = TimeSource.Monotonic.markNow()
      while (after.elapsedNow() < 1.milliseconds) Thread.onSpinWait()

      val sinceAfter = after.elapsedNow()
      val age = wrapper.ageDuration()
      val sinceBefore = before.elapsedNow()

      age shouldBeGreaterThanOrEqualTo sinceAfter
      age shouldBeLessThanOrEqualTo sinceBefore
    }

    // ==================== Completion Tests ====================

    // As soon as it completes, not when the wait times out and finds it completed.
    "awaitCompleted should return true as soon as complete() is called with results" {
      val wrapper = createWrapper()
      val waiting = async { measureTimedValue { wrapper.awaitCompleted(5.seconds) } }
      yield()

      wrapper.complete(ScrapeResults(srAgentId = "agent-1", srScrapeId = wrapper.scrapeId))

      val (completed, took) = waiting.await()
      completed.shouldBeTrue()
      took shouldBeLessThan 1.seconds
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

    "complete should publish its results" {
      val wrapper = createWrapper()
      val results = ScrapeResults(srAgentId = "agent-1", srScrapeId = wrapper.scrapeId)

      wrapper.complete(results).shouldBeTrue()

      wrapper.scrapeResults shouldBeSameInstanceAs results
    }

    // ==================== awaitCompleted Edge Cases ====================

    "awaitCompleted should return true immediately when already completed with results" {
      val wrapper = createWrapper()

      wrapper.complete(ScrapeResults(srAgentId = "agent-1", srScrapeId = wrapper.scrapeId))

      // After complete() with results, awaitCompleted should return true quickly
      val result = wrapper.awaitCompleted(5.seconds)
      result.shouldBeTrue()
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

    // Bug #15 / finding 16: complete() uses an AtomicBoolean so the channel is closed exactly once and
    // only the first (winning) call publishes its result, so a losing racer can't clobber it.
    "complete should close channel and publish only once" {
      val wrapper = createWrapper()
      val first = ScrapeResults(srAgentId = "agent-1", srScrapeId = wrapper.scrapeId, srStatusCode = 200)

      wrapper.complete(first).shouldBeTrue()

      // Second and third calls should be no-ops (return false, no exceptions)
      wrapper.complete(ScrapeResults(srAgentId = "agent-1", srScrapeId = wrapper.scrapeId)).shouldBeFalse()
      wrapper.complete(ScrapeResults(srAgentId = "agent-1", srScrapeId = wrapper.scrapeId)).shouldBeFalse()
      wrapper.scrapeResults shouldBeSameInstanceAs first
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

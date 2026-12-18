@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import ch.qos.logback.classic.Level
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.ktor.http.HttpStatusCode
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import io.prometheus.common.ScrapeResults
import io.prometheus.common.captureLogs
import io.prometheus.grpc.registerAgentRequest
import io.prometheus.proxy.ScrapeRequestManager.Admission

class ScrapeRequestManagerTest : StringSpec() {
  private fun createMockWrapper(scrapeId: Long): ScrapeRequestWrapper {
    val mockAgentContext = mockk<AgentContext>(relaxed = true)
    val wrapper = mockk<ScrapeRequestWrapper>(relaxed = true)
    every { wrapper.scrapeId } returns scrapeId
    every { wrapper.agentContext } returns mockAgentContext
    // A relaxed String? is "", which would read as every result refused by the in-flight result budgets.
    every { wrapper.chargeResult(any(), any()) } returns null
    return wrapper
  }

  // A real request for a path registered under the auth identity [identity].
  private fun wrapperOf(identity: String): ScrapeRequestWrapper =
    ScrapeRequestWrapper(
      agentContext = AgentContext("remote"),
      pathVal = "metrics",
      encodedQueryParamsVal = "",
      authHeaderVal = "",
      acceptVal = null,
      debugEnabledVal = false,
      identity = identity,
    )

  // A whole result of [bytes] gzipped bytes answering [wrapper]'s scrape.
  private fun resultOf(
    wrapper: ScrapeRequestWrapper,
    bytes: Int,
  ) = ScrapeResults(
    srAgentId = wrapper.agentContext.agentId,
    srScrapeId = wrapper.scrapeId,
    srValidResponse = true,
    srStatusCode = 200,
    srContentAsZipped = ByteArray(bytes),
  )

  init {
    "scrapeMapSize should return zero for empty manager" {
      val manager = ScrapeRequestManager()

      manager.scrapeMapSize shouldBe 0
    }

    "tryAddToScrapeRequestMap should add a request for a new scrapeId" {
      val manager = ScrapeRequestManager()
      val wrapper = createMockWrapper(123L)

      manager.tryAddToScrapeRequestMap(wrapper, Int.MAX_VALUE) shouldBe true

      manager.scrapeMapSize shouldBe 1
      manager.getScrapeRequest(123L) shouldBe wrapper
    }

    "tryAddToScrapeRequestMap should replace a request with the same scrapeId without taking another slot" {
      val manager = ScrapeRequestManager()
      val wrapper1 = createMockWrapper(123L)
      val wrapper2 = createMockWrapper(123L)

      manager.tryAddToScrapeRequestMap(wrapper1, maxInFlight = 2) shouldBe true
      manager.tryAddToScrapeRequestMap(wrapper2, maxInFlight = 2) shouldBe true

      manager.scrapeMapSize shouldBe 1
      manager.getScrapeRequest(123L) shouldBe wrapper2
      // The replacement gave back the slot it claimed, so one is still free.
      manager.tryAddToScrapeRequestMap(createMockWrapper(456L), maxInFlight = 2) shouldBe true
      manager.tryAddToScrapeRequestMap(createMockWrapper(789L), maxInFlight = 2) shouldBe false
    }

    "tryAddToScrapeRequestMap should handle multiple different scrapeIds" {
      ScrapeRequestManager().apply {
        val wrapper1 = createMockWrapper(123L)
        val wrapper2 = createMockWrapper(456L)
        val wrapper3 = createMockWrapper(789L)

        tryAddToScrapeRequestMap(wrapper1, Int.MAX_VALUE)
        tryAddToScrapeRequestMap(wrapper2, Int.MAX_VALUE)
        tryAddToScrapeRequestMap(wrapper3, Int.MAX_VALUE)

        scrapeMapSize shouldBe 3
      }
    }

    // A result for a scrape no longer tracked says so, so the caller counts it as having come too late.
    "assignScrapeResults should return false for a scrapeId that isn't tracked" {
      val manager = ScrapeRequestManager()
      manager.tryAddToScrapeRequestMap(createMockWrapper(998L), Int.MAX_VALUE)
      val mockResults = mockk<ScrapeResults>(relaxed = true)
      every { mockResults.srScrapeId } returns 999L

      manager.assignScrapeResults(mockResults) { true } shouldBe false

      manager.scrapeMapSize shouldBe 1
    }

    "removeFromScrapeRequestMap should remove and return wrapper" {
      val manager = ScrapeRequestManager()
      val wrapper = createMockWrapper(123L)

      manager.tryAddToScrapeRequestMap(wrapper, Int.MAX_VALUE)
      manager.scrapeMapSize shouldBe 1

      val result = manager.removeFromScrapeRequestMap(123L)

      result.shouldNotBeNull()
      result shouldBe wrapper
      manager.scrapeMapSize shouldBe 0
    }

    "removeFromScrapeRequestMap should return null for non-existent scrapeId" {
      val manager = ScrapeRequestManager()

      val result = manager.removeFromScrapeRequestMap(999L)

      result.shouldBeNull()
      manager.scrapeMapSize shouldBe 0
    }

    "removeFromScrapeRequestMap should only remove specified scrapeId" {
      ScrapeRequestManager().apply {
        val wrapper1 = createMockWrapper(123L)
        val wrapper2 = createMockWrapper(456L)
        val wrapper3 = createMockWrapper(789L)

        tryAddToScrapeRequestMap(wrapper1, Int.MAX_VALUE)
        tryAddToScrapeRequestMap(wrapper2, Int.MAX_VALUE)
        tryAddToScrapeRequestMap(wrapper3, Int.MAX_VALUE)

        removeFromScrapeRequestMap(456L)

        scrapeMapSize shouldBe 2
        containsScrapeRequest(123L) shouldBe true
        containsScrapeRequest(456L) shouldBe false
        containsScrapeRequest(789L) shouldBe true
      }
    }

    "scrapeMapSize should reflect add and remove operations" {
      ScrapeRequestManager().apply {
        scrapeMapSize shouldBe 0

        tryAddToScrapeRequestMap(createMockWrapper(1L), Int.MAX_VALUE)
        scrapeMapSize shouldBe 1

        tryAddToScrapeRequestMap(createMockWrapper(2L), Int.MAX_VALUE)
        scrapeMapSize shouldBe 2

        tryAddToScrapeRequestMap(createMockWrapper(3L), Int.MAX_VALUE)
        scrapeMapSize shouldBe 3

        removeFromScrapeRequestMap(2L)
        scrapeMapSize shouldBe 2

        removeFromScrapeRequestMap(1L)
        scrapeMapSize shouldBe 1

        removeFromScrapeRequestMap(3L)
        scrapeMapSize shouldBe 0
      }
    }

    // Tests the scrape request/response correlation mechanism. When Prometheus sends a
    // scrape request, the proxy tracks it by scrapeId. When the agent returns results,
    // assignScrapeResults matches the response to the original request and calls
    // complete() to publish the results and signal the waiting HTTP handler. This test verifies that
    // multiple concurrent scrapes are correctly tracked and completed independently.
    "multiple assignScrapeResults should complete each wrapper" {
      val manager = ScrapeRequestManager()
      val wrapper1 = createMockWrapper(123L)
      val wrapper2 = createMockWrapper(456L)

      manager.tryAddToScrapeRequestMap(wrapper1, Int.MAX_VALUE)
      manager.tryAddToScrapeRequestMap(wrapper2, Int.MAX_VALUE)

      val results1 = mockk<ScrapeResults>(relaxed = true)
      val results2 = mockk<ScrapeResults>(relaxed = true)
      every { results1.srScrapeId } returns 123L
      every { results2.srScrapeId } returns 456L

      manager.assignScrapeResults(results1) { true }
      manager.assignScrapeResults(results2) { true }

      verify { wrapper1.complete(results1) }
      verify { wrapper2.complete(results2) }
    }

    // ==================== assignScrapeResults Verification Tests ====================

    "assignScrapeResults should complete the wrapper with the results" {
      val manager = ScrapeRequestManager()
      val wrapper = createMockWrapper(100L)
      val results = mockk<ScrapeResults>(relaxed = true)

      every { results.srScrapeId } returns 100L

      manager.tryAddToScrapeRequestMap(wrapper, Int.MAX_VALUE)
      manager.assignScrapeResults(results) { true }

      // Result publication is now folded behind the completion CAS (finding 16).
      verify { wrapper.complete(results) }
    }

    "assignScrapeResults should call markActivityTime on agent context" {
      val manager = ScrapeRequestManager()
      val wrapper = createMockWrapper(200L)
      val agentContext = wrapper.agentContext
      val results = mockk<ScrapeResults>(relaxed = true)

      every { results.srScrapeId } returns 200L

      manager.tryAddToScrapeRequestMap(wrapper, Int.MAX_VALUE)
      manager.assignScrapeResults(results) { true }

      verify { agentContext.markActivityTime(true) }
    }

    // ==================== failScrapeRequest Tests ====================

    // Bug #2: Chunk/summary validation failures left the HTTP handler waiting until timeout.
    // failScrapeRequest() notifies the waiting handler immediately with an error result.

    "failScrapeRequest should complete the wrapper with error results" {
      val manager = ScrapeRequestManager()
      val resultsSlot = slot<ScrapeResults>()
      val wrapper = createMockWrapper(300L)
      every { wrapper.agentContext.agentId } returns "agent-99"
      every { wrapper.complete(capture(resultsSlot), any()) } returns true

      manager.tryAddToScrapeRequestMap(wrapper, Int.MAX_VALUE)
      manager.failScrapeRequest(300L, "Chunk checksum mismatch", ProxyFailure.INVALID_RESPONSE)

      verify { wrapper.complete(any(), ProxyFailure.INVALID_RESPONSE) }
      verify { wrapper.agentContext.markActivityTime(true) }

      val captured = resultsSlot.captured
      captured.srScrapeId shouldBe 300L
      captured.srAgentId shouldBe "agent-99"
      captured.srStatusCode shouldBe HttpStatusCode.BadGateway.value
      captured.srFailureReason shouldContain "Chunk checksum mismatch"
      captured.srValidResponse shouldBe false
    }

    // Each proxy-made failure carries its own status, so a disconnect or a shutdown reads as the proxy being unable
    // to serve the scrape (503), not as a bad gateway response from the target (502).
    "failScrapeRequest should give the failure the status of its kind" {
      for (failure in ProxyFailure.entries) {
        val manager = ScrapeRequestManager()
        val resultsSlot = slot<ScrapeResults>()
        val wrapper = createMockWrapper(301L)
        every { wrapper.complete(capture(resultsSlot), any()) } returns true

        manager.tryAddToScrapeRequestMap(wrapper, Int.MAX_VALUE)
        manager.failScrapeRequest(301L, "reason", failure)

        withClue(failure) { resultsSlot.captured.srStatusCode shouldBe failure.statusCode.value }
      }
      ProxyFailure.AGENT_DISCONNECTED.statusCode shouldBe HttpStatusCode.ServiceUnavailable
      ProxyFailure.PROXY_STOPPED.statusCode shouldBe HttpStatusCode.ServiceUnavailable
      ProxyFailure.INVALID_RESPONSE.statusCode shouldBe HttpStatusCode.BadGateway
    }

    "failAllScrapeRequests should fail only the agent's requests, with the given failure" {
      val manager = ScrapeRequestManager()
      val mine = createMockWrapper(302L)
      val theirs = createMockWrapper(303L)
      every { mine.agentContext.agentId } returns "agent-a"
      every { theirs.agentContext.agentId } returns "agent-b"

      manager.tryAddToScrapeRequestMap(mine, Int.MAX_VALUE)
      manager.tryAddToScrapeRequestMap(theirs, Int.MAX_VALUE)
      manager.failAllScrapeRequests("agent-a", "Agent disconnected", ProxyFailure.AGENT_DISCONNECTED)

      verify { mine.complete(any(), ProxyFailure.AGENT_DISCONNECTED) }
      verify(exactly = 0) { theirs.complete(any(), any()) }
    }

    "failScrapeRequest should handle missing scrapeId gracefully" {
      val manager = ScrapeRequestManager()

      // Should not throw
      manager.failScrapeRequest(999L, "no such request", ProxyFailure.INVALID_RESPONSE)

      manager.scrapeMapSize shouldBe 0
    }

    // Failing a scrape whose handler has already returned is routine: a late chunk that fails validation, say, or a
    // disconnect racing the handler's own timeout (November #3).
    "failScrapeRequest should log a missing scrapeId at DEBUG, naming it" {
      val manager = ScrapeRequestManager()

      val relevantLogs =
        captureLogs<ScrapeRequestManager>(Level.DEBUG) {
          manager.failScrapeRequest(998L, "no such request", ProxyFailure.INVALID_RESPONSE)
        }.filter { it.message.contains("missing ScrapeRequestWrapper") }
      relevantLogs shouldHaveSize 1
      relevantLogs[0].level shouldBe Level.DEBUG
      relevantLogs[0].formattedMessage shouldContain "scrapeId: 998"
    }

    // ==================== Bug #15: Double-assignment protection Tests ====================

    // Bug #15: If assignScrapeResults is called twice with the same scrapeId (e.g., due
    // to gRPC retries or agent bugs), the second call would overwrite scrapeResults. Now
    // ScrapeRequestWrapper.complete()'s CAS lets only the first call publish its results.

    "Bug #15: assignScrapeResults should complete each time wrapper is in map" {
      val manager = ScrapeRequestManager()
      val wrapper = createMockWrapper(400L)
      manager.tryAddToScrapeRequestMap(wrapper, Int.MAX_VALUE)
      val results1 = mockk<ScrapeResults>(relaxed = true)
      every { results1.srScrapeId } returns 400L
      val results2 = mockk<ScrapeResults>(relaxed = true)
      every { results2.srScrapeId } returns 400L

      manager.assignScrapeResults(results1) { true } shouldBe true
      manager.assignScrapeResults(results2) { true } shouldBe true

      // Both calls go through the manager (since wrapper is still in the map). The real
      // ScrapeRequestWrapper.complete() CAS makes only the first publish, but the manager itself
      // calls complete() on every assignment.
      verify(exactly = 1) { wrapper.complete(results1) }
      verify(exactly = 1) { wrapper.complete(results2) }
    }

    // The manager's calls, as above, on a real wrapper: the first result is the one published.
    "Bug #15: a second result for a scrape should not replace the first" {
      val manager = ScrapeRequestManager()
      val wrapper = wrapperOf("")
      manager.tryAddToScrapeRequestMap(wrapper, Int.MAX_VALUE)
      val first = resultOf(wrapper, 10)
      val second = resultOf(wrapper, 20)

      manager.assignScrapeResults(first) { true } shouldBe true
      manager.assignScrapeResults(second) { true } shouldBe true

      wrapper.scrapeResults shouldBeSameInstanceAs first
    }

    "Bug #15: double failScrapeRequest should not throw" {
      val manager = ScrapeRequestManager()
      val wrapper = createMockWrapper(600L)
      every { wrapper.agentContext.agentId } returns "agent-42"

      manager.tryAddToScrapeRequestMap(wrapper, Int.MAX_VALUE)

      // Call fail twice for the same scrapeId
      manager.failScrapeRequest(600L, "first failure", ProxyFailure.AGENT_DISCONNECTED)
      manager.failScrapeRequest(600L, "second failure", ProxyFailure.AGENT_DISCONNECTED)

      // Both calls should succeed without exceptions; the real complete()
      // CAS ensures only the first publishes.
      verify(exactly = 2) { wrapper.complete(any(), ProxyFailure.AGENT_DISCONNECTED) }
    }

    // ==================== Bug #5: Log level for missing scrape request ====================

    // Bug #5: When a scrape request times out, the proxy removes its ScrapeRequestWrapper
    // from the map. If the agent's late response then arrives, assignScrapeResults() finds
    // no wrapper and previously logged at ERROR level. This is a normal, expected condition
    // during timeouts. It was then logged at WARN, once for every scrape that hit Prometheus's
    // timeout, which the client_cancelled and timed_out outcomes already record, so it is
    // logged at DEBUG (November #3).

    "Bug #5: assignScrapeResults should log a missing scrapeId once, at DEBUG, naming it" {
      val manager = ScrapeRequestManager()
      val mockResults = mockk<ScrapeResults>(relaxed = true)
      every { mockResults.srScrapeId } returns 777L

      val logs = captureLogs<ScrapeRequestManager>(Level.DEBUG) { manager.assignScrapeResults(mockResults) { true } }

      val missing = logs.single { it.message.contains("Missing ScrapeRequestWrapper") }
      missing.level shouldBe Level.DEBUG
      missing.formattedMessage shouldContain "scrapeId: 777"
      logs.filter { it.level.isGreaterOrEqual(Level.WARN) } shouldHaveSize 0
    }

    // ==================== getScrapeRequest ====================

    "getScrapeRequest should return the tracked request for a scrapeId" {
      val manager = ScrapeRequestManager()
      val wrapper = createMockWrapper(1000L)

      manager.tryAddToScrapeRequestMap(wrapper, Int.MAX_VALUE)

      manager.getScrapeRequest(1000L) shouldBeSameInstanceAs wrapper
    }

    "getScrapeRequest should return null for a scrape that is not tracked" {
      ScrapeRequestManager().getScrapeRequest(1001L).shouldBeNull()
    }

    // ==================== ownership checked on the wrapper completed ====================

    // The response RPCs pass the connection's owner check, which assignScrapeResults applies to the wrapper it is about
    // to complete, so no other lookup sits between the check and the completion.

    "assignScrapeResults should give the owner check the wrapper it completes" {
      val manager = ScrapeRequestManager()
      val wrapper = createMockWrapper(1100L)
      val results = mockk<ScrapeResults>(relaxed = true)
      every { results.srScrapeId } returns 1100L
      val checked = mutableListOf<ScrapeRequestWrapper>()

      manager.tryAddToScrapeRequestMap(wrapper, Int.MAX_VALUE)
      manager.assignScrapeResults(results) {
        checked += it
        true
      }

      checked.single() shouldBeSameInstanceAs wrapper
      verify { wrapper.complete(results) }
    }

    "assignScrapeResults should not complete a wrapper the owner check rejects" {
      val manager = ScrapeRequestManager()
      val wrapper = createMockWrapper(1101L)
      val agentContext = wrapper.agentContext
      val results = mockk<ScrapeResults>(relaxed = true)
      every { results.srScrapeId } returns 1101L

      manager.tryAddToScrapeRequestMap(wrapper, Int.MAX_VALUE)
      manager.assignScrapeResults(results) { false }

      verify(exactly = 0) { wrapper.complete(any(), any()) }
      verify(exactly = 0) { agentContext.markActivityTime(any()) }
      manager.containsScrapeRequest(1101L) shouldBe true
    }

    // An untracked scrapeId has no owner, so its result is dropped without asking.
    "assignScrapeResults should drop a result for an untracked scrapeId without running the owner check" {
      val manager = ScrapeRequestManager()
      val results = mockk<ScrapeResults>(relaxed = true)
      every { results.srScrapeId } returns 1102L
      var asked = false

      manager.assignScrapeResults(results) {
        asked = true
        true
      }

      asked shouldBe false
    }

    "failScrapeRequest should not fail a wrapper the owner check rejects" {
      val manager = ScrapeRequestManager()
      val wrapper = createMockWrapper(1103L)

      manager.tryAddToScrapeRequestMap(wrapper, Int.MAX_VALUE)
      manager.failScrapeRequest(1103L, "bad response", ProxyFailure.INVALID_RESPONSE) { false }

      verify(exactly = 0) { wrapper.complete(any(), any()) }
    }

    "failScrapeRequest should fail a wrapper the owner check accepts" {
      val manager = ScrapeRequestManager()
      val wrapper = createMockWrapper(1104L)

      manager.tryAddToScrapeRequestMap(wrapper, Int.MAX_VALUE)
      manager.failScrapeRequest(1104L, "bad response", ProxyFailure.INVALID_RESPONSE) { it === wrapper }

      verify { wrapper.complete(any(), ProxyFailure.INVALID_RESPONSE) }
    }

    // ==================== in-flight limit ====================

    // The tracking map holds every scrape request in flight across all agents, so admitting through it
    // bounds how many scrapes the proxy works on at once: a concurrency limit, not a memory bound.

    "tryAddToScrapeRequestMap should refuse a request once the in-flight limit is reached" {
      val manager = ScrapeRequestManager()

      manager.tryAddToScrapeRequestMap(createMockWrapper(1L), maxInFlight = 2) shouldBe true
      manager.tryAddToScrapeRequestMap(createMockWrapper(2L), maxInFlight = 2) shouldBe true
      manager.tryAddToScrapeRequestMap(createMockWrapper(3L), maxInFlight = 2) shouldBe false

      manager.scrapeMapSize shouldBe 2
      manager.containsScrapeRequest(3L) shouldBe false
    }

    "tryAddToScrapeRequestMap should admit a request again after one is removed" {
      val manager = ScrapeRequestManager()

      manager.tryAddToScrapeRequestMap(createMockWrapper(1L), maxInFlight = 1) shouldBe true
      manager.tryAddToScrapeRequestMap(createMockWrapper(2L), maxInFlight = 1) shouldBe false
      manager.removeFromScrapeRequestMap(1L)

      manager.tryAddToScrapeRequestMap(createMockWrapper(2L), maxInFlight = 1) shouldBe true
    }

    // ==================== Identity share (December 4 audit, #11) ====================

    "admit should refuse a request past its identity's share, giving back the in-flight slot it claimed" {
      val manager = ScrapeRequestManager(maxInFlightPerIdentity = 2)
      manager.admit(wrapperOf("team_a"), maxInFlight = 3) shouldBe Admission.ADMITTED
      manager.admit(wrapperOf("team_a"), maxInFlight = 3) shouldBe Admission.ADMITTED

      manager.admit(wrapperOf("team_a"), maxInFlight = 3) shouldBe Admission.IDENTITY_LIMIT

      manager.inFlightFor("team_a") shouldBe 2
      manager.scrapeMapSize shouldBe 2
      // The refused request's slot went back, so another identity takes the last one.
      manager.admit(wrapperOf("team_b"), maxInFlight = 3) shouldBe Admission.ADMITTED
      manager.admit(wrapperOf("team_b"), maxInFlight = 3) shouldBe Admission.IN_FLIGHT_LIMIT
      manager.inFlightFor("team_b") shouldBe 1
    }

    "a request that ends, or is replaced, should give back its identity's slot" {
      val manager = ScrapeRequestManager(maxInFlightPerIdentity = 1)
      val first = wrapperOf("team_a")
      manager.admit(first, maxInFlight = 10) shouldBe Admission.ADMITTED

      manager.removeFromScrapeRequestMap(first.scrapeId).shouldNotBeNull()
      manager.inFlightFor("team_a") shouldBe 0
      manager.admit(wrapperOf("team_a"), maxInFlight = 10) shouldBe Admission.ADMITTED
    }

    // Two real requests of one scrapeId, which only a spy can give them, since each takes the next from a counter: the
    // second replaces the first, holding the one slot of each limit, and the first gives back what its result held.
    "a replaced request should give back its slots and what its result held" {
      val manager = ScrapeRequestManager(maxInFlightPerIdentity = 2)
      val first = wrapperOf("team_a")
      val second = spyk(wrapperOf("team_a")) { every { scrapeId } returns first.scrapeId }
      manager.admit(first, maxInFlight = 10) shouldBe Admission.ADMITTED
      manager.chargeChunk(first, 10) shouldBe true

      manager.admit(second, maxInFlight = 10) shouldBe Admission.ADMITTED

      manager.getScrapeRequest(first.scrapeId) shouldBeSameInstanceAs second
      manager.inFlightFor("team_a") shouldBe 1
      manager.resultBytes.held shouldBe 0
      manager.admit(wrapperOf("team_b"), maxInFlight = 2) shouldBe Admission.ADMITTED
      manager.admit(wrapperOf("team_b"), maxInFlight = 2) shouldBe Admission.IN_FLIGHT_LIMIT
    }

    // A scrape counts against its path's identity, which it keeps: its agent registering again with another token
    // mid-scrape changes the agent's identity, not the one the scrape gives its slot and result back to (finding 25).
    "a scrape should give back its slot and result to its identity after its agent's changes" {
      val manager = ScrapeRequestManager(maxInFlightPerIdentity = 1)
      val agent = AgentContext("remote").apply { assignProperties(registerAgentRequest {}, "team_a") }
      val wrapper =
        ScrapeRequestWrapper(
          agentContext = agent,
          pathVal = "metrics",
          encodedQueryParamsVal = "",
          authHeaderVal = "",
          acceptVal = null,
          debugEnabledVal = false,
          identity = "team_a",
        )
      manager.admit(wrapper, maxInFlight = 10) shouldBe Admission.ADMITTED
      manager.chargeChunk(wrapper, 10) shouldBe true

      agent.assignProperties(registerAgentRequest {}, "team_b")
      manager.removeFromScrapeRequestMap(wrapper.scrapeId).shouldNotBeNull()

      manager.inFlightFor("team_a") shouldBe 0
      manager.inFlightFor("team_b") shouldBe 0
      manager.resultBytes.heldBy("team_a") shouldBe 0
      manager.resultBytes.held shouldBe 0
      manager.admit(wrapperOf("team_a"), maxInFlight = 10) shouldBe Admission.ADMITTED
    }

    "perIdentityLimit should take the setting, else half the in-flight limit with two identities or more" {
      ScrapeRequestManager.perIdentityLimit(setting = 10, maxInFlight = 1000, identityCount = 5) shouldBe 10
      ScrapeRequestManager.perIdentityLimit(setting = 0, maxInFlight = 1000, identityCount = 2) shouldBe 500
      ScrapeRequestManager.perIdentityLimit(setting = 0, maxInFlight = 1000, identityCount = 1) shouldBe 1000
      ScrapeRequestManager.perIdentityLimit(setting = 0, maxInFlight = 1000, identityCount = 0) shouldBe 1000
      ScrapeRequestManager.perIdentityLimit(setting = 0, maxInFlight = 1, identityCount = 3) shouldBe 1
    }

    // ==================== In-flight results (December 4 audit, #11) ====================

    "chargeChunk should fail the scrape once its chunks would take its identity past its budget" {
      val manager = ScrapeRequestManager(resultBytes = ResultBytes(maxTotal = 1000, maxPerIdentity = 100))
      val wrapper = wrapperOf("team_a")
      manager.admit(wrapper, maxInFlight = 10) shouldBe Admission.ADMITTED

      manager.chargeChunk(wrapper, 60) shouldBe true
      manager.chargeChunk(wrapper, 60) shouldBe false

      wrapper.proxyFailure shouldBe ProxyFailure.RESULT_BYTES_LIMIT
      val results = wrapper.scrapeResults.shouldNotBeNull()
      results.srStatusCode shouldBe HttpStatusCode.ServiceUnavailable.value
      results.srFailureReason shouldContain "maxInFlightResultMBytesPerIdentity"
      manager.resultBytes.heldBy("team_a") shouldBe 60

      // The scrape's end gives back what its chunks held.
      manager.removeFromScrapeRequestMap(wrapper.scrapeId)
      manager.resultBytes.held shouldBe 0
    }

    "chargeChunk should charge nothing for a scrape that has ended" {
      val manager = ScrapeRequestManager(resultBytes = ResultBytes(maxTotal = 10, maxPerIdentity = 10))
      val wrapper = wrapperOf("team_a")
      manager.admit(wrapper, maxInFlight = 10)
      manager.removeFromScrapeRequestMap(wrapper.scrapeId)

      manager.chargeChunk(wrapper, 100) shouldBe true

      manager.resultBytes.held shouldBe 0
      wrapper.scrapeResults.shouldBeNull()
    }

    "assignScrapeResults should charge a whole result, and fail its scrape when it doesn't fit" {
      val manager = ScrapeRequestManager(resultBytes = ResultBytes(maxTotal = 100, maxPerIdentity = 100))
      val big = wrapperOf("team_a")
      val small = wrapperOf("team_a")
      manager.admit(big, maxInFlight = 10)
      manager.admit(small, maxInFlight = 10)

      manager.assignScrapeResults(resultOf(big, 101)) { true } shouldBe true
      manager.assignScrapeResults(resultOf(small, 40)) { true } shouldBe true

      big.proxyFailure shouldBe ProxyFailure.RESULT_BYTES_LIMIT
      small.proxyFailure.shouldBeNull()
      small.scrapeResults.shouldNotBeNull().srStatusCode shouldBe 200
      manager.resultBytes.held shouldBe 40
    }

    // A chunked result's chunks were charged as they came, so its summary's result, their assembled body, charges
    // nothing more; a result charges only what its chunks didn't cover.
    "assignScrapeResults should charge only what a result's chunks didn't cover" {
      val manager = ScrapeRequestManager(resultBytes = ResultBytes(maxTotal = 100, maxPerIdentity = 100))
      val chunked = wrapperOf("team_a")
      val more = wrapperOf("team_a")
      manager.admit(chunked, maxInFlight = 10)
      manager.admit(more, maxInFlight = 10)
      manager.chargeChunk(chunked, 60) shouldBe true
      manager.chargeChunk(more, 10) shouldBe true

      manager.assignScrapeResults(resultOf(chunked, 60)) { true } shouldBe true
      manager.assignScrapeResults(resultOf(more, 30)) { true } shouldBe true

      chunked.proxyFailure.shouldBeNull()
      more.proxyFailure.shouldBeNull()
      manager.resultBytes.held shouldBe 90
    }

    // A result smaller than the chunks it was sent in charges nothing and gives nothing back: its chunks' charge stays
    // until the scrape ends, and then goes back whole.
    "assignScrapeResults should keep a result's chunks charged when the result holds less" {
      val manager = ScrapeRequestManager(resultBytes = ResultBytes(maxTotal = 100, maxPerIdentity = 100))
      val wrapper = wrapperOf("team_a")
      manager.admit(wrapper, maxInFlight = 10)
      manager.chargeChunk(wrapper, 50) shouldBe true

      manager.assignScrapeResults(resultOf(wrapper, 20)) { true } shouldBe true

      wrapper.proxyFailure.shouldBeNull()
      manager.resultBytes.heldBy("team_a") shouldBe 50
      manager.removeFromScrapeRequestMap(wrapper.scrapeId)
      manager.resultBytes.held shouldBe 0
    }

    "a refused result should be warned of once a minute for each identity" {
      val manager = ScrapeRequestManager(resultBytes = ResultBytes(maxTotal = 10, maxPerIdentity = 10))
      val wrappers = [wrapperOf("team_a"), wrapperOf("team_a"), wrapperOf("team_b")]
      wrappers.forEach { manager.admit(it, maxInFlight = 10) }

      val warnings =
        captureLogs<ResultBytes>(Level.WARN) {
          wrappers.forEach { manager.chargeChunk(it, 11) shouldBe false }
        }

      warnings shouldHaveSize 2
      warnings[0].formattedMessage shouldContain "scrapeId: ${wrappers[0].scrapeId}, of path /metrics, isn't kept"
    }
  }
}

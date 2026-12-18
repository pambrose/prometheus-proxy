@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import ch.qos.logback.classic.Level
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.ktor.http.HttpStatusCode
import io.mockk.every
import io.mockk.mockk
import io.prometheus.common.captureLogs
import io.prometheus.grpc.chunkedScrapeResponse
import io.prometheus.grpc.headerData
import kotlinx.coroutines.async
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

class AgentContextManagerTest : StringSpec() {
  init {
    // A pending context -- a connection that hasn't made an authenticated call yet -- is found by its agentId, so the
    // transport and interceptor can still use it, but it isn't a connected agent: it's left out of the agent count
    // and the entries the dashboard and health checks read until it's announced.
    "a pending context should be found but not counted or listed until it is announced" {
      val manager = AgentContextManager(isTestMode = true)
      val context = AgentContext("10.0.1.14:1234")

      manager.addAgentContext(context, announce = false)

      manager.getAgentContext(context.agentId) shouldBe context
      manager.agentContextSize shouldBe 0
      manager.agentContextEntries.shouldBeEmpty()

      manager.announceAgentContext(context.agentId)

      manager.agentContextSize shouldBe 1
      manager.agentContextEntries.map { it.key } shouldBe [context.agentId]
    }

    // An authenticated call can announce a context in the moment after transportTerminated invalidated it, which
    // logged a "Registering" line and emitted AgentConnected for a connection that was already gone.
    "an invalidated pending context should not be announced" {
      val manager = AgentContextManager(isTestMode = true)
      val context = AgentContext("10.0.1.14:1234")
      manager.addAgentContext(context, announce = false)
      context.invalidate()

      manager.announceAgentContext(context.agentId)

      context.announced shouldBe false
      manager.agentContextSize shouldBe 0
    }

    // ==================== Initial State Tests ====================

    "should start with empty agent context map" {
      val manager = AgentContextManager(isTestMode = true)

      manager.agentContextSize shouldBe 0
    }

    "should start with empty chunked context map" {
      val manager = AgentContextManager(isTestMode = true)

      manager.chunkedContextSize shouldBe 0
    }

    "totalAgentScrapeRequestBacklogSize should be zero when empty" {
      val manager = AgentContextManager(isTestMode = true)

      manager.totalAgentScrapeRequestBacklogSize shouldBe 0
    }

    // ==================== Add Context Tests ====================

    "addAgentContext should add context and return null for new agent" {
      val manager = AgentContextManager(isTestMode = true)
      val context = AgentContext("remote-addr-1")

      val result = manager.addAgentContext(context)

      result.shouldBeNull()
      manager.agentContextSize shouldBe 1
    }

    "addAgentContext should handle multiple agents" {
      val manager = AgentContextManager(isTestMode = true)
      val context1 = AgentContext("remote-1")
      val context2 = AgentContext("remote-2")
      val context3 = AgentContext("remote-3")

      manager.addAgentContext(context1)
      manager.addAgentContext(context2)
      manager.addAgentContext(context3)

      manager.agentContextSize shouldBe 3
    }

    // ==================== Get Context Tests ====================

    "getAgentContext should return context for existing agentId" {
      val manager = AgentContextManager(isTestMode = true)
      val context = AgentContext("remote-addr")

      manager.addAgentContext(context)

      val result = manager.getAgentContext(context.agentId)
      result.shouldNotBeNull()
      result shouldBe context
    }

    "getAgentContext should return null for non-existent agentId" {
      val manager = AgentContextManager(isTestMode = true)

      val result = manager.getAgentContext("non-existent-id")
      result.shouldBeNull()
    }

    // ==================== Remove Context Tests ====================

    "removeFromContextManager should remove and invalidate context" {
      val manager = AgentContextManager(isTestMode = true)
      val context = AgentContext("remote-addr")

      manager.addAgentContext(context)
      manager.agentContextSize shouldBe 1

      val removed = manager.removeFromContextManager(context.agentId, RemovalReason.TERMINATION)

      removed.shouldNotBeNull()
      removed shouldBe context
      removed.isNotValid() shouldBe true
      manager.agentContextSize shouldBe 0
    }

    // Every connection that never authenticates -- a bad token, a port scanner, a grpc_health_probe -- reaches
    // removeFromContextManager when it closes, and wrote "Removed ..." at INFO each time (October #4).
    "removing a context that never authenticated should log at DEBUG, and an announced one at INFO" {
      val manager = AgentContextManager(isTestMode = false)
      // Added as the transport filter adds every connection's context, then announced as its first authenticated
      // call does.
      val pending = AgentContext("10.0.1.14:1234").also { manager.addAgentContext(it, announce = false) }
      val announced = AgentContext("10.0.1.15:1234").also { manager.addAgentContext(it, announce = false) }
      manager.announceAgentContext(announced.agentId)

      val pendingEvents =
        captureLogs<AgentContextManager>(Level.DEBUG) {
          manager.removeFromContextManager(pending.agentId, RemovalReason.TERMINATION)
        }
          .filter { "Removed" in it.formattedMessage }
      val announcedEvents =
        captureLogs<AgentContextManager>(Level.DEBUG) {
          manager.removeFromContextManager(announced.agentId, RemovalReason.TERMINATION)
        }
          .filter { "Removed" in it.formattedMessage }

      pendingEvents.map { it.level } shouldBe [Level.DEBUG]
      announcedEvents shouldHaveSize 1
      announcedEvents.single().level shouldBe Level.INFO
    }

    "removeFromContextManager should return null for non-existent agentId" {
      val manager = AgentContextManager(isTestMode = true)

      val removed = manager.removeFromContextManager("non-existent", RemovalReason.TERMINATION)

      removed.shouldBeNull()
    }

    "removeFromContextManager should only remove specified agent" {
      val manager = AgentContextManager(isTestMode = true)
      val context1 = AgentContext("remote-1")
      val context2 = AgentContext("remote-2")

      manager.addAgentContext(context1)
      manager.addAgentContext(context2)

      manager.removeFromContextManager(context1.agentId, RemovalReason.TERMINATION)

      manager.agentContextSize shouldBe 1
      manager.getAgentContext(context2.agentId).shouldNotBeNull()
      manager.getAgentContext(context1.agentId).shouldBeNull()
    }

    // ==================== Backlog Aggregation Tests ====================

    "totalAgentScrapeRequestBacklogSize should be zero for agents with no backlog" {
      val manager = AgentContextManager(isTestMode = true)
      val context1 = AgentContext("remote-1")
      val context2 = AgentContext("remote-2")

      manager.addAgentContext(context1)
      manager.addAgentContext(context2)

      // Both start at 0
      manager.totalAgentScrapeRequestBacklogSize shouldBe 0
    }

    // ==================== Bulk Add and Remove Tests ====================

    "adding 100 agents and removing 50 should leave 50" {
      val manager = AgentContextManager(isTestMode = true)
      val contexts = (1..100).map { AgentContext("remote-$it") }

      // Add all
      contexts.forEach { manager.addAgentContext(it) }
      manager.agentContextSize shouldBe 100

      // Remove half
      contexts.take(50).forEach { manager.removeFromContextManager(it.agentId, RemovalReason.TERMINATION) }
      manager.agentContextSize shouldBe 50
    }

    // ==================== removeFromContextManager Non-Test Mode ====================

    "removeFromContextManager should still invalidate context in non-test mode" {
      val manager = AgentContextManager(isTestMode = false)
      val context = AgentContext("remote-addr")

      manager.addAgentContext(context)
      val removed = manager.removeFromContextManager(context.agentId, RemovalReason.TERMINATION)

      removed.shouldNotBeNull()
      removed.isNotValid() shouldBe true
      manager.agentContextSize shouldBe 0
    }

    // ==================== removeFromContextManagerIfCurrent Tests ====================

    // A caller that acted on a context it looked up removes that context, never one registered under the same agentId
    // since (November #14). Real agentIds are never reused, so the other context here is a mock with the same agentId.
    "removeFromContextManagerIfCurrent should remove only the context it is given" {
      val manager = AgentContextManager(isTestMode = true)
      val registered = AgentContext("remote-addr").also { manager.addAgentContext(it) }
      val other = mockk<AgentContext>(relaxed = true) { every { agentId } returns registered.agentId }

      manager.removeFromContextManagerIfCurrent(other, RemovalReason.TERMINATION).shouldBeFalse()
      manager.getAgentContext(registered.agentId) shouldBeSameInstanceAs registered
      registered.isValid().shouldBeTrue()

      manager.removeFromContextManagerIfCurrent(registered, RemovalReason.TERMINATION).shouldBeTrue()
      manager.getAgentContext(registered.agentId).shouldBeNull()
      registered.isNotValid().shouldBeTrue()
      manager.removeFromContextManagerIfCurrent(registered, RemovalReason.TERMINATION).shouldBeFalse()
    }

    // ==================== addAgentContextWithinLimit Tests ====================

    // The slot is claimed before the context is added, so connects that race can't overshoot the limit (November #17).
    "concurrent adds should never leave more than the limit of one identity's contexts" {
      val manager = AgentContextManager(isTestMode = true)
      val contexts = (1..2_000).map { AgentContext("remote-$it", authIdentityName = "team-a") }

      val added =
        contexts.parallelStream().map { manager.addAgentContextWithinLimit(it, 50) }.toList().count { it }

      added shouldBe 50
      manager.agentContextSize shouldBe 50
    }

    "a removed context should free its identity's slot, whichever way it is removed" {
      val manager = AgentContextManager(isTestMode = true)
      val first = AgentContext("remote-1", authIdentityName = "team-a")
      val second = AgentContext("remote-2", authIdentityName = "team-a")
      manager.addAgentContextWithinLimit(first, 2).shouldBeTrue()
      manager.addAgentContextWithinLimit(second, 2).shouldBeTrue()
      manager.addAgentContextWithinLimit(AgentContext("remote-3", authIdentityName = "team-a"), 2).shouldBeFalse()

      manager.removeFromContextManager(first.agentId, RemovalReason.TERMINATION)
      manager.addAgentContextWithinLimit(AgentContext("remote-4", authIdentityName = "team-a"), 2).shouldBeTrue()
      manager.removeFromContextManagerIfCurrent(second, RemovalReason.TERMINATION)
      manager.addAgentContextWithinLimit(AgentContext("remote-5", authIdentityName = "team-a"), 2).shouldBeTrue()

      manager.agentContextSize shouldBe 2
    }

    // Agents connect and disconnect on gRPC's threads at once, each change claiming or freeing a slot of its identity's
    // as it changes the map, so the identity's count has to stay the number of its contexts whatever the interleaving.
    "concurrent adds and removes should keep an identity's count of its contexts" {
      val manager = AgentContextManager(isTestMode = true)
      val leaving = (1..20).map { AgentContext("leaving-$it", authIdentityName = "team-a") }
      val joining = (1..20).map { AgentContext("joining-$it", authIdentityName = "team-a") }
      leaving.forEach { manager.addAgentContextWithinLimit(it, 40).shouldBeTrue() }

      val changes =
        leaving.map { { manager.removeFromContextManager(it.agentId, RemovalReason.TERMINATION) != null } } +
          joining.map { { manager.addAgentContextWithinLimit(it, 40) } }
      changes.shuffled().parallelStream().map { it() }.toList() shouldBe List(40) { true }

      manager.agentContextSize shouldBe 20
      // The identity holds the 20 that joined, so 20 more fit within its limit of 40, and no more.
      (1..21).map { AgentContext("more-$it", authIdentityName = "team-a") }
        .count { manager.addAgentContextWithinLimit(it, 40) } shouldBe 20
    }

    // A client refused in a loop is refused on every call, so a WARN each time would flood the log.
    "a refused connect should log a WARN at most once a minute for each identity" {
      val clock = TestTimeSource()
      val manager = AgentContextManager(isTestMode = true, clock = clock)

      fun add(identity: String) = manager.addAgentContextWithinLimit(AgentContext("remote", identity), 1)

      add("team-a").shouldBeTrue()
      add("team-b").shouldBeTrue()

      fun refusalLevels(block: () -> Unit) =
        captureLogs<AgentContextManager>(Level.DEBUG) { block() }
          .filter { "Refused a connect" in it.formattedMessage }
          .map { it.level }

      refusalLevels { repeat(3) { add("team-a").shouldBeFalse() } } shouldBe [Level.WARN, Level.DEBUG, Level.DEBUG]
      // Another identity's first refusal is still reported.
      refusalLevels { add("team-b").shouldBeFalse() } shouldBe [Level.WARN]
      clock += 59.seconds
      refusalLevels { add("team-a").shouldBeFalse() } shouldBe [Level.DEBUG]
      clock += 1.seconds
      refusalLevels { add("team-a").shouldBeFalse() } shouldBe [Level.WARN]
    }

    // The activity feed is where an operator sees a team's agents refused, at the rate the log warns of it.
    "a refused connect should go in the activity feed at most once a minute for each identity" {
      val clock = TestTimeSource()
      // The feed's lines carry wall-clock times, which move with the manager's clock here, as its windows do.
      var now = Instant.parse("2026-11-15T12:00:00Z")
      val log = ActivityLog(100, clock = mockk<Clock> { every { now() } answers { now } }, timeSource = clock)
      val manager = AgentContextManager(isTestMode = true, clock = clock, activityLog = log)

      fun add() = manager.addAgentContextWithinLimit(AgentContext("remote", "team-a"), 1)

      add().shouldBeTrue()
      repeat(3) { add().shouldBeFalse() }
      log.entries().single().apply {
        kind shouldBe ActivityKind.AGENT_REFUSED
        identity shouldBe "team-a"
        detail shouldBe "Already at its proxy.internal.maxAgentsPerIdentity limit (1)"
      }

      clock += 60.seconds
      now += 60.seconds
      add().shouldBeFalse()
      log.entries() shouldHaveSize 2
    }

    "an identity reaching 80% of its limit should log one WARN" {
      val manager = AgentContextManager(isTestMode = true)

      val warnings =
        captureLogs<AgentContextManager>(Level.DEBUG) {
          repeat(10) { manager.addAgentContextWithinLimit(AgentContext("remote-$it", "team-a"), 10) }
        }.filter { it.level == Level.WARN }

      val warning = warnings.map { it.formattedMessage }.single()
      warning shouldContain "8 agents are connected as identity 'team-a', of the 10"
    }

    // A fleet that hovers at the threshold, its agents reconnecting one at a time, warned on each reconnect that
    // brought the count back to 80%. It warns again only once the count has fallen below 70%.
    "an identity's 80% warning should come once, until its count falls below 70%" {
      val manager = AgentContextManager(isTestMode = true)
      val contexts = (1..8).map { AgentContext("remote-$it", "team-a") }

      fun add(context: AgentContext) = manager.addAgentContextWithinLimit(context, 10).shouldBeTrue()

      fun remove(context: AgentContext) = manager.removeFromContextManager(context.agentId, RemovalReason.TERMINATION)

      val warnings =
        captureLogs<AgentContextManager>(Level.WARN) {
          contexts.forEach(::add)
          // Down to 7 and back to 8: still warned of.
          remove(contexts[7])
          add(AgentContext("remote-9", "team-a"))
          // Down to 6, below 70%, and back to 8: warned again.
          remove(contexts[6])
          remove(contexts[5])
          add(AgentContext("remote-10", "team-a"))
          add(AgentContext("remote-11", "team-a"))
        }.map { it.formattedMessage }.filter { "maxAgentsPerIdentity" in it }

      warnings shouldHaveSize 2
      warnings.forEach { it shouldContain "8 agents are connected as identity 'team-a', of the 10" }
    }

    // ==================== ChunkedContext Map Tests ====================

    "chunkedContextMap should track entries correctly" {
      val manager = AgentContextManager(isTestMode = true)
      val mockChunkedContext = mockk<ChunkedContext>(relaxed = true)

      manager.putChunkedContext(1L, mockChunkedContext)
      manager.chunkedContextSize shouldBe 1

      manager.putChunkedContext(2L, mockChunkedContext)
      manager.chunkedContextSize shouldBe 2

      manager.removeChunkedContext(1L)
      manager.chunkedContextSize shouldBe 1
    }

    // A second header for a scrapeId replaced the transfer under way, discarding the chunks already received.
    "putChunkedContext should not replace a transfer already under way" {
      val manager = AgentContextManager(isTestMode = true)
      val first = mockk<ChunkedContext>(relaxed = true)
      val second = mockk<ChunkedContext>(relaxed = true)

      manager.putChunkedContext(1L, first)
      manager.putChunkedContext(1L, second)

      manager.getChunkedContext(1L) shouldBeSameInstanceAs first
      manager.chunkedContextSize shouldBe 1
    }

    "putChunkedContext should report whether it opened the transfer" {
      val manager = AgentContextManager(isTestMode = true)

      manager.putChunkedContext(1L, mockk(relaxed = true)).shouldBeTrue()
      manager.putChunkedContext(1L, mockk(relaxed = true)).shouldBeFalse()
    }

    // A caller removes the context it checked, not whatever is under the scrapeId by then.
    "removeChunkedContext with a context should remove only that context" {
      val manager = AgentContextManager(isTestMode = true)
      val stored = mockk<ChunkedContext>(relaxed = true)
      manager.putChunkedContext(1L, stored)

      manager.removeChunkedContext(1L, mockk(relaxed = true)).shouldBeFalse()
      manager.getChunkedContext(1L) shouldBeSameInstanceAs stored

      manager.removeChunkedContext(1L, stored).shouldBeTrue()
      manager.getChunkedContext(1L).shouldBeNull()
    }

    // ==================== Item 6: per-agent chunked-context reclamation ====================

    // Matched on each context's owner, the agent its scrape was sent to. Every header here names agent B, so a match on
    // the agent-supplied headerAgentId would reclaim the wrong transfers.
    "removeChunkedContextsForAgent should remove only the given agent's chunked contexts" {
      val manager = AgentContextManager(isTestMode = true)
      val agentA = AgentContext("agent-a-host")
      val agentB = AgentContext("agent-b-host")

      fun chunkedContext(
        scrapeIdVal: Long,
        owner: AgentContext,
      ) = ChunkedContext(
        chunkedScrapeResponse {
          header = headerData {
            headerScrapeId = scrapeIdVal
            headerAgentId = agentB.agentId
            headerValidResponse = true
            headerStatusCode = 200
            headerContentType = "text/plain"
          }
        },
        1_000_000,
        owner,
      )

      manager.putChunkedContext(1L, chunkedContext(1L, agentA))
      manager.putChunkedContext(2L, chunkedContext(2L, agentA))
      manager.putChunkedContext(3L, chunkedContext(3L, agentB))
      manager.chunkedContextSize shouldBe 3

      val removed = manager.removeChunkedContextsForAgent(agentA.agentId)

      removed.sorted() shouldBe [1L, 2L]
      manager.chunkedContextSize shouldBe 1
      manager.getChunkedContext(3L).shouldNotBeNull()
      manager.getChunkedContext(1L).shouldBeNull()
      manager.getChunkedContext(2L).shouldBeNull()
    }

    "removeChunkedContextsForAgent should return an empty list for an unknown agent" {
      val manager = AgentContextManager(isTestMode = true)
      manager.removeChunkedContextsForAgent("nobody") shouldBe []
    }

    // ==================== Non-Zero Backlog Aggregation ====================

    "totalAgentScrapeRequestBacklogSize should sum non-zero backlogs" {
      val manager = AgentContextManager(isTestMode = true)
      val context1 = AgentContext("remote-1")
      val context2 = AgentContext("remote-2")

      manager.addAgentContext(context1)
      manager.addAgentContext(context2)

      // Write scrape requests to create backlog
      context1.writeScrapeRequest(mockk(relaxed = true))
      context1.writeScrapeRequest(mockk(relaxed = true))
      context2.writeScrapeRequest(mockk(relaxed = true))

      manager.totalAgentScrapeRequestBacklogSize shouldBe 3
    }

    // ==================== invalidateAllAgentContexts Tests ====================

    // Bug #4: Proxy shutdown did not invalidate remaining agent contexts, causing
    // coroutines in readRequestsFromProxy to hang and HTTP handlers waiting in
    // awaitCompleted to experience unnecessary delays until the timeout expired.
    "invalidateAllAgentContexts should invalidate all agent contexts" {
      val manager = AgentContextManager(isTestMode = true)
      val context1 = AgentContext("remote-1")
      val context2 = AgentContext("remote-2")
      val context3 = AgentContext("remote-3")

      manager.addAgentContext(context1)
      manager.addAgentContext(context2)
      manager.addAgentContext(context3)

      context1.isValid().shouldBeTrue()
      context2.isValid().shouldBeTrue()
      context3.isValid().shouldBeTrue()

      manager.invalidateAllAgentContexts()

      context1.isValid().shouldBeFalse()
      context2.isValid().shouldBeFalse()
      context3.isValid().shouldBeFalse()
    }

    "invalidateAllAgentContexts should drain backlog for all contexts" {
      val manager = AgentContextManager(isTestMode = true)
      val context1 = AgentContext("remote-1")
      val context2 = AgentContext("remote-2")

      manager.addAgentContext(context1)
      manager.addAgentContext(context2)

      // Build up backlog
      context1.writeScrapeRequest(mockk(relaxed = true))
      context1.writeScrapeRequest(mockk(relaxed = true))
      context2.writeScrapeRequest(mockk(relaxed = true))
      manager.totalAgentScrapeRequestBacklogSize shouldBe 3

      manager.invalidateAllAgentContexts()

      // All backlogs should be drained to 0
      context1.scrapeRequestBacklogSize shouldBe 0
      context2.scrapeRequestBacklogSize shouldBe 0
      manager.totalAgentScrapeRequestBacklogSize shouldBe 0
    }

    "invalidateAllAgentContexts should fail buffered wrappers with an agent-disconnected result (finding 15)" {
      val manager = AgentContextManager(isTestMode = true)
      val context = AgentContext("remote-addr")
      manager.addAgentContext(context)

      // Create a real ScrapeRequestWrapper so awaitCompleted() works end-to-end
      val wrapper = ScrapeRequestWrapper(context, "/metrics", "", "", null, false)
      context.writeScrapeRequest(wrapper)

      val start = TimeSource.Monotonic.markNow()
      val deferred = async {
        wrapper.awaitCompleted(30.seconds)
      }

      // invalidateAllAgentContexts drains each context, failing buffered wrappers as agent_disconnected (503).
      manager.invalidateAllAgentContexts()

      val completed = deferred.await()
      val elapsed = start.elapsedNow()

      // awaitCompleted returns true with a 503 result rather than a null that would read as timed_out.
      completed.shouldBeTrue()
      wrapper.scrapeResults?.srStatusCode shouldBe HttpStatusCode.ServiceUnavailable.value
      wrapper.proxyFailure shouldBe ProxyFailure.AGENT_DISCONNECTED
      // Should unblock well under the 30-second timeout
      elapsed shouldBeLessThan 5.seconds
    }

    // Bug #9: Double removal should not throw or produce warn/error logs.
    // This happens when both the cleanup service and transport filter try to
    // remove the same agent. The second call returns null silently.
    "Bug #9: double removeFromContextManager should return null on second call" {
      val manager = AgentContextManager(isTestMode = true)
      val context = AgentContext("remote-addr")

      manager.addAgentContext(context)
      manager.agentContextSize shouldBe 1

      // First removal succeeds
      val first = manager.removeFromContextManager(context.agentId, RemovalReason.EVICTION)
      first.shouldNotBeNull()
      first shouldBe context
      manager.agentContextSize shouldBe 0

      // Second removal returns null (already removed), logging it only at DEBUG
      val logs =
        captureLogs<AgentContextManager>(Level.DEBUG) {
          manager.removeFromContextManager(context.agentId, RemovalReason.TERMINATION).shouldBeNull()
        }
      logs.map { it.level } shouldBe [Level.DEBUG]
      logs.single().formattedMessage shouldContain "already removed for agentId: ${context.agentId}"
      manager.agentContextSize shouldBe 0
    }

    // The cleanup service evicts what this finds, so an agent is stale only past the limit, not at it, and a heartbeat
    // makes a stale agent fresh again.
    "findStaleAgents should find only the agents inactive past the limit" {
      val clock = TestTimeSource()
      val manager = AgentContextManager(isTestMode = true)
      val past = AgentContext("remote-past", clock = clock)
      val revived = AgentContext("remote-revived", clock = clock)
      clock += 1.seconds
      val atLimit = AgentContext("remote-at-limit", clock = clock)
      listOf(past, atLimit, revived).forEach { manager.addAgentContext(it) }
      clock += 60.seconds

      manager.findStaleAgents(60.seconds).map { it.second }.toSet() shouldBe setOf(past, revived)
      revived.markActivityTime(false)

      manager.findStaleAgents(60.seconds) shouldBe [past.agentId to past]
      manager.findStaleAgents(61.seconds).shouldBeEmpty()
    }

    "invalidateAllAgentContexts with no agents should not fail" {
      val manager = AgentContextManager(isTestMode = true)

      // Should not throw when there are no agent contexts
      manager.invalidateAllAgentContexts()

      manager.agentContextSize shouldBe 0
    }

    "invalidateAllAgentContexts should not remove contexts from map" {
      val manager = AgentContextManager(isTestMode = true)
      val context1 = AgentContext("remote-1")
      val context2 = AgentContext("remote-2")

      manager.addAgentContext(context1)
      manager.addAgentContext(context2)

      manager.invalidateAllAgentContexts()

      // Contexts are invalidated but still in the map (removed by service shutdown)
      manager.agentContextSize shouldBe 2
      manager.getAgentContext(context1.agentId).shouldNotBeNull()
      manager.getAgentContext(context2.agentId).shouldNotBeNull()
    }
  }
}

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import ch.qos.logback.classic.Level
import com.google.protobuf.LazyStringArrayList
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeInRange
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.ktor.http.HttpStatusCode
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.prometheus.common.captureLogs
import io.prometheus.common.lateArrival
import io.prometheus.grpc.PathNotice
import io.prometheus.grpc.PathRejectionCause
import io.prometheus.grpc.RegisterAgentRequest
import io.prometheus.grpc.pathNotice
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

class AgentContextTest : StringSpec() {
  init {
    // ==================== Path Rejection Memo Tests ====================

    // The memo keeps one entry per distinct rejected path for the life of the connection, so an agent sending new
    // paths without end grew it without end (October #4, found while fixing #23). A rejection past the cap isn't
    // remembered, so it's logged at DEBUG.
    "recordRejection should remember at most MAX_REMEMBERED_REJECTIONS paths" {
      val context = AgentContext("remote")
      val cap = AgentContext.MAX_REMEMBERED_REJECTIONS

      (1..cap).all { context.recordRejection("path$it", PathRejectionCause.INVALID_PATH) }.shouldBeTrue()

      context.recordRejection("one-too-many", PathRejectionCause.INVALID_PATH).shouldBeFalse()
      // A path already remembered is still told of a new cause, and one forgotten makes room.
      context.recordRejection("path1", PathRejectionCause.NOT_AUTHORIZED).shouldBeTrue()
      context.forgetRejection("path2")
      context.recordRejection("one-too-many", PathRejectionCause.INVALID_PATH).shouldBeTrue()
    }

    // ==================== Path Notice Tests ====================

    "acceptsPathNotices should follow the agent's registration" {
      val context = AgentContext("remote")
      context.acceptsPathNotices.shouldBeFalse()

      context.assignProperties(RegisterAgentRequest.newBuilder().setPathNotices(true).build())

      context.acceptsPathNotices.shouldBeTrue()
    }

    // A notice is the path's current state, so a later one replaces an earlier one the agent hasn't read, in place.
    "awaitPathNotices should return the latest notice for each path, in the order the paths were first queued" {
      val context = AgentContext("remote")
      context.queuePathNotice(noticeOf("a", "taker-1")).shouldBeTrue()
      context.queuePathNotice(noticeOf("b", "taker-1")).shouldBeTrue()
      context.queuePathNotice(noticeOf("a", "")).shouldBeTrue()

      context.awaitPathNotices() shouldBe [noticeOf("a", ""), noticeOf("b", "taker-1")]
    }

    "awaitPathNotices should wait for a notice, and take each one once" {
      val context = AgentContext("remote")
      val waiting = async { context.awaitPathNotices() }

      context.queuePathNotice(noticeOf("a", "taker-1"))

      waiting.await() shouldBe [noticeOf("a", "taker-1")]
      context.queuePathNotice(noticeOf("b", "taker-1"))
      context.awaitPathNotices() shouldBe [noticeOf("b", "taker-1")]
    }

    // The notices stream sends a keepalive when nothing comes, so it can tell a quiet wait from the context's end.
    "awaitPathNotices should return no notices once its timeout passes, and null once the context is invalidated" {
      val context = AgentContext("remote")

      context.awaitPathNotices(50.milliseconds) shouldBe []
      context.invalidate()
      context.awaitPathNotices(50.milliseconds).shouldBeNull()
    }

    // A wait that took the notice's wake as its timeout passed, and lost it, would leave the notice unread until the
    // next one woke the stream (November #46).
    "awaitPathNotices should return a notice queued just as its wait ends" {
      val context = AgentContext("remote")

      val notice = noticeOf("a", "taker-1")

      val notices = lateArrival(wait = { context.awaitPathNotices(it) }, arrive = { context.queuePathNotice(notice) })

      notices shouldBe [notice]
    }

    "forgetPathNotice should drop a path's unread notice" {
      val context = AgentContext("remote")
      context.queuePathNotice(noticeOf("a", "taker-1"))
      context.queuePathNotice(noticeOf("b", "taker-1"))

      context.forgetPathNotice("a")

      context.awaitPathNotices() shouldBe [noticeOf("b", "taker-1")]
    }

    "awaitPathNotices should return null once the context is invalidated, and queuePathNotice should refuse" {
      val context = AgentContext("remote")
      context.queuePathNotice(noticeOf("a", "taker-1"))

      context.invalidate()

      context.awaitPathNotices().shouldBeNull()
      context.queuePathNotice(noticeOf("b", "taker-1")).shouldBeFalse()
    }

    // An agent that stops reading can't grow the unread notices without end; a path already waiting still takes a
    // newer notice.
    "queuePathNotice should hold at most MAX_PENDING_PATH_NOTICES unread paths" {
      val context = AgentContext("remote")
      val cap = AgentContext.MAX_PENDING_PATH_NOTICES

      (1..cap).all { context.queuePathNotice(noticeOf("path$it", "taker-1")) }.shouldBeTrue()

      context.queuePathNotice(noticeOf("one-too-many", "taker-1")).shouldBeFalse()
      context.queuePathNotice(noticeOf("path1", "")).shouldBeTrue()
    }

    // A notice the limit drops leaves the agent showing a path it no longer holds, so the proxy says so: once while the
    // notices stay full, and again if they fill up again after the agent reads them.
    "queuePathNotice should warn once each time the unread notices fill up" {
      val context = AgentContext("remote")
      val cap = AgentContext.MAX_PENDING_PATH_NOTICES

      val warnings =
        captureLogs<AgentContext>(Level.WARN) {
          (1..cap + 2).forEach { context.queuePathNotice(noticeOf("path$it", "taker-1")) }
          context.awaitPathNotices().shouldNotBeNull()
          (1..cap + 1).forEach { context.queuePathNotice(noticeOf("again$it", "taker-1")) }
        }

      warnings.map { it.formattedMessage }.apply {
        size shouldBe 2
        first() shouldContain "/path${cap + 1}"
        last() shouldContain "/again${cap + 1}"
      }
    }

    // ==================== Creation Tests ====================

    "should generate unique agentIds" {
      val context1 = AgentContext("remote1")
      val context2 = AgentContext("remote2")

      context1.agentId shouldNotBe context2.agentId
    }

    // ConsolidatedJoin tells a launch's older connections from its newer by their agentIds, read as numbers.
    "agentId should be a number, larger for each context created after it" {
      val first = AgentContext("remote1")
      val second = AgentContext("remote2")

      val firstId = first.agentId.toLongOrNull().shouldNotBeNull()
      second.agentId.toLong() shouldBeGreaterThan firstId
    }

    // Counted from 0 in each proxy process, an agentId that one proxy gave out soon named another agent at the next.
    "agentIds should start far from 0, and stay whole numbers in JSON" {
      AgentContext("remote-addr").agentId.toLong() shouldBeInRange (1L shl 48)..<(1L shl 53)
    }

    "should be valid after creation" {
      val context = AgentContext("remote-addr")

      context.isValid().shouldBeTrue()
      context.isNotValid().shouldBeFalse()
    }

    "should have default property values" {
      val context = AgentContext("remote-addr")

      context.hostName shouldBe "Unassigned"
      context.agentName shouldBe "Unassigned"
      context.consolidated shouldBe false
    }

    "should have zero scrapeRequestBacklogSize initially" {
      val context = AgentContext("remote-addr")

      context.scrapeRequestBacklogSize shouldBe 0
    }

    // ==================== Property Assignment Tests ====================

    "assignProperties should update agent fields" {
      val context = AgentContext("remote-addr")
      val request = mockk<RegisterAgentRequest>()
      every { request.launchId } returns "launch-456"
      every { request.agentName } returns "my-agent"
      every { request.hostName } returns "agent-host"
      every { request.consolidated } returns true
      every { request.proxyEndpointsList } returns LazyStringArrayList()
      every { request.currentEndpointIndex } returns 0
      every { request.pathNotices } returns false
      every { request.streamKeepalives } returns false

      context.assignProperties(request)

      context.agentName shouldBe "my-agent"
      context.hostName shouldBe "agent-host"
      context.consolidated shouldBe true
    }

    // ==================== Invalidation Tests ====================

    "invalidate should mark context as not valid" {
      val context = AgentContext("remote-addr")

      context.invalidate()

      context.isValid().shouldBeFalse()
      context.isNotValid().shouldBeTrue()
    }

    // ProxyServerInterceptor announces a context on its first authenticated call, while transportTerminated or the
    // cleanup service may be removing it. Validity and the announcement were two flags: an announcement that checked
    // validity just before the removal invalidated the context still marked it announced just after, so the removal,
    // having read it unannounced, emitted no AgentDisconnected for the AgentConnected that followed, and the cleanup
    // service and the removal disagreed on whether to count the eviction. They are one state now, so a context
    // invalidated unannounced stays so.
    "a context invalidated before it was announced should never be announced" {
      val context = AgentContext("remote-addr")

      context.invalidate()

      context.markAnnounced().shouldBeFalse()
      context.announced.shouldBeFalse()
    }

    "a context announced before it was invalidated should be announced once, and stay announced" {
      val context = AgentContext("remote-addr")

      context.markAnnounced().shouldBeTrue()
      context.markAnnounced().shouldBeFalse()
      context.invalidate()
      context.invalidate()

      context.announced.shouldBeTrue()
      context.isValid().shouldBeFalse()
      context.markAnnounced().shouldBeFalse()
    }

    // M3: invalidate() now drains buffered scrape requests and fails each with an agent-disconnected result,
    // so HTTP handlers waiting on awaitCompleted() are notified immediately instead of
    // waiting for the full scrape timeout to expire.
    "invalidate should complete pending scrape request wrappers" {
      val context = AgentContext("remote-addr")
      val wrapper1 = mockk<ScrapeRequestWrapper>(relaxed = true)
      val wrapper2 = mockk<ScrapeRequestWrapper>(relaxed = true)
      val wrapper3 = mockk<ScrapeRequestWrapper>(relaxed = true)

      context.writeScrapeRequest(wrapper1)
      context.writeScrapeRequest(wrapper2)
      context.writeScrapeRequest(wrapper3)
      context.scrapeRequestBacklogSize shouldBe 3

      context.invalidate()

      context.isValid().shouldBeFalse()
      // All buffered wrappers should be failed with an agent-disconnected result (finding 15).
      verify(exactly = 1) { wrapper1.complete(any(), ProxyFailure.AGENT_DISCONNECTED) }
      verify(exactly = 1) { wrapper2.complete(any(), ProxyFailure.AGENT_DISCONNECTED) }
      verify(exactly = 1) { wrapper3.complete(any(), ProxyFailure.AGENT_DISCONNECTED) }
    }

    "invalidate should fail buffered wrappers with an agent-disconnected result (finding 15)" {
      val context = AgentContext("remote-addr")

      // Create a real ScrapeRequestWrapper so awaitCompleted() works end-to-end
      val wrapper = ScrapeRequestWrapper(context, "/metrics", "", "", null, false)

      context.writeScrapeRequest(wrapper)

      // Start awaiting completion in a separate coroutine with a long timeout
      val start = TimeSource.Monotonic.markNow()
      val deferred = async {
        wrapper.awaitCompleted(30.seconds)
      }

      context.invalidate()

      // awaitCompleted unblocks almost immediately, now returning TRUE with a 503 result so
      // submitScrapeRequest reports the truthful agent-disconnect instead of mislabeling it timed_out.
      val completed = deferred.await()
      val elapsed = start.elapsedNow()

      completed.shouldBeTrue()
      wrapper.scrapeResults?.srStatusCode shouldBe HttpStatusCode.ServiceUnavailable.value
      wrapper.proxyFailure shouldBe ProxyFailure.AGENT_DISCONNECTED
      // Should unblock in well under the 30-second timeout
      elapsed shouldBeLessThan 5.seconds
    }

    "invalidate with no buffered requests should not fail" {
      val context = AgentContext("remote-addr")

      // Should not throw when channel is empty
      context.invalidate()

      context.isValid().shouldBeFalse()
    }

    // ==================== Channel Tests ====================

    "writeScrapeRequest should increment backlog size" {
      val context = AgentContext("remote-addr")
      val wrapper = mockk<ScrapeRequestWrapper>(relaxed = true)

      context.writeScrapeRequest(wrapper)

      context.scrapeRequestBacklogSize shouldBe 1
    }

    "readScrapeRequest should decrement backlog size" {
      val context = AgentContext("remote-addr")
      val wrapper = mockk<ScrapeRequestWrapper>(relaxed = true)

      context.writeScrapeRequest(wrapper)
      context.scrapeRequestBacklogSize shouldBe 1

      val result = context.readScrapeRequest()
      result.shouldNotBeNull()
      context.scrapeRequestBacklogSize shouldBe 0
    }

    // Results are matched to their requests by scrape ID, not by order, but the agent is sent its requests in the order
    // they were queued.
    "readScrapeRequest should return requests in the order they were written" {
      val context = AgentContext("remote-addr")
      val wrappers = List(3) { mockk<ScrapeRequestWrapper>(relaxed = true) }

      wrappers.forEach { context.writeScrapeRequest(it) }

      List(3) { context.readScrapeRequest() } shouldBe wrappers
    }

    // The proxy sends a keepalive when the wait ends with no request, which mustn't lose a request's signal: one queued
    // after it is still read.
    "readScrapeRequest should return null once its idle wait ends with no request, and still read one queued later" {
      val context = AgentContext("remote-addr")
      val wrapper = mockk<ScrapeRequestWrapper>(relaxed = true)

      context.readScrapeRequest(idle = 50.milliseconds).shouldBeNull()
      context.isValid().shouldBeTrue()
      context.writeScrapeRequest(wrapper)

      context.readScrapeRequest(idle = 1.seconds) shouldBe wrapper
      context.scrapeRequestBacklogSize shouldBe 0
    }

    // A wait that took the request's signal as its idle time ran out, and lost it, would leave the request queued with
    // nothing to wake a reader for it, and its scrape would time out (November #46).
    "readScrapeRequest should return a request queued just as its idle wait ends" {
      val context = AgentContext("remote-addr")
      val wrapper = mockk<ScrapeRequestWrapper>(relaxed = true)

      val read =
        lateArrival(wait = { context.readScrapeRequest(idle = it) }, arrive = { context.writeScrapeRequest(wrapper) })

      read shouldBe wrapper
      context.scrapeRequestBacklogSize shouldBe 0
    }

    "readScrapeRequest should return null after invalidation" {
      val context = AgentContext("remote-addr")
      context.invalidate()

      val result = context.readScrapeRequest()
      result.shouldBeNull()
    }

    "multiple write and read operations should track backlog correctly" {
      val context = AgentContext("remote-addr")

      repeat(3) {
        context.writeScrapeRequest(mockk(relaxed = true))
      }
      context.scrapeRequestBacklogSize shouldBe 3

      context.readScrapeRequest()
      context.scrapeRequestBacklogSize shouldBe 2

      context.readScrapeRequest()
      context.scrapeRequestBacklogSize shouldBe 1
    }

    // One slow agent must not pile up requests without bound, so each agent's queue is capped.
    "writeScrapeRequest should refuse a request once the agent's backlog cap is reached" {
      val context = AgentContext("remote-addr")

      context.writeScrapeRequest(mockk(relaxed = true), maxBacklog = 2).shouldBeTrue()
      context.writeScrapeRequest(mockk(relaxed = true), maxBacklog = 2).shouldBeTrue()
      context.writeScrapeRequest(mockk(relaxed = true), maxBacklog = 2).shouldBeFalse()

      context.scrapeRequestBacklogSize shouldBe 2
    }

    "writeScrapeRequest should admit a request again after one is read" {
      val context = AgentContext("remote-addr")

      context.writeScrapeRequest(mockk(relaxed = true), maxBacklog = 1).shouldBeTrue()
      context.writeScrapeRequest(mockk(relaxed = true), maxBacklog = 1).shouldBeFalse()
      context.readScrapeRequest()

      context.writeScrapeRequest(mockk(relaxed = true), maxBacklog = 1).shouldBeTrue()
    }

    // Writers failing on a closed context each hold a backlog slot until their send throws, so a concurrent writer can
    // find the cap reached on a context with nothing queued. It must report the disconnect, not a full backlog: the
    // HTTP handler labels the two differently (agent_disconnected vs agent_backlog_full). A cap of 0 puts a single
    // writer over it deterministically.
    "writeScrapeRequest over the cap on a closed context should report the disconnect, not a full backlog" {
      val context = AgentContext("remote-addr")
      context.invalidate()

      val outcome =
        try {
          if (context.writeScrapeRequest(mockk(relaxed = true), maxBacklog = 0)) "queued" else "full"
        } catch (_: ClosedSendChannelException) {
          "closed"
        }

      outcome shouldBe "closed"
      context.scrapeRequestBacklogSize shouldBe 0
    }

    "writeScrapeRequest over the cap on a live context should still report a full backlog" {
      val context = AgentContext("remote-addr")

      context.writeScrapeRequest(mockk(relaxed = true), maxBacklog = 0).shouldBeFalse()
      context.scrapeRequestBacklogSize shouldBe 0
    }

    // ==================== Backlog Counter Consistency Tests ====================

    "invalidate should decrement backlog size for drained items" {
      val context = AgentContext("remote-addr")

      context.writeScrapeRequest(mockk(relaxed = true))
      context.writeScrapeRequest(mockk(relaxed = true))
      context.writeScrapeRequest(mockk(relaxed = true))
      context.scrapeRequestBacklogSize shouldBe 3

      context.invalidate()

      // After invalidation, backlog should be 0 because drained items are decremented
      context.scrapeRequestBacklogSize shouldBe 0
    }

    "writeScrapeRequest to closed channel should not leak backlog count" {
      val context = AgentContext("remote-addr")

      // Invalidate first so channel is closed
      context.invalidate()
      context.scrapeRequestBacklogSize shouldBe 0

      // Attempting to write to a closed channel should throw,
      // but the backlog counter should remain at 0 (not increment without a matching decrement)
      shouldThrow<ClosedSendChannelException> { context.writeScrapeRequest(mockk(relaxed = true)) }
      context.scrapeRequestBacklogSize shouldBe 0
    }

    "invalidate with mixed read and unread items should have correct backlog" {
      val context = AgentContext("remote-addr")

      // Write 5 items
      repeat(5) { context.writeScrapeRequest(mockk(relaxed = true)) }
      context.scrapeRequestBacklogSize shouldBe 5

      // Read 2 items (each decrements backlog)
      context.readScrapeRequest()
      context.readScrapeRequest()
      context.scrapeRequestBacklogSize shouldBe 3

      // Invalidate should drain remaining 3 and decrement for each
      context.invalidate()
      context.scrapeRequestBacklogSize shouldBe 0
    }

    // Failed writes to a closed notifier channel should clean up the queued item,
    // keeping backlog size accurate.
    "repeated failed writes to closed channel should never drift the backlog counter" {
      val context = AgentContext("remote-addr")

      // Write some items successfully, then read them
      repeat(3) { context.writeScrapeRequest(mockk(relaxed = true)) }
      context.scrapeRequestBacklogSize shouldBe 3
      repeat(3) { context.readScrapeRequest() }
      context.scrapeRequestBacklogSize shouldBe 0

      // Close the channel
      context.invalidate()

      // Repeatedly attempt writes to the closed channel.
      // Each should throw ClosedSendChannelException. The counter must stay at 0:
      // it must not increment without a matching decrement on ANY exception type.
      repeat(10) {
        shouldThrow<ClosedSendChannelException> { context.writeScrapeRequest(mockk(relaxed = true)) }
      }

      context.scrapeRequestBacklogSize shouldBe 0
    }

    // Bug #1: Previously, channelBacklogSize was a manual AtomicInt counter that was
    // incremented AFTER send() and decremented AFTER receive(). Because the UNLIMITED
    // channel's send() returns immediately, a consumer could receive and decrement the
    // counter before the producer incremented it, driving the counter negative.
    // The fix replaces the manual counter with ConcurrentLinkedQueue.size, which always
    // reflects the true number of buffered items.
    "backlog size should never go negative under concurrent read-write" {
      val context = AgentContext("remote-addr")
      val iterations = 1000
      val observedNegative = AtomicBoolean(false)

      // Writer: rapidly write items
      val writerThread = Thread {
        kotlinx.coroutines.runBlocking {
          repeat(iterations) {
            context.writeScrapeRequest(mockk(relaxed = true))
          }
        }
      }

      // Reader: rapidly read items and check backlog after each read
      val readerThread = Thread {
        kotlinx.coroutines.runBlocking {
          repeat(iterations) {
            context.readScrapeRequest()
            if (context.scrapeRequestBacklogSize < 0) {
              observedNegative.store(true)
            }
          }
        }
      }

      writerThread.start()
      readerThread.start()
      writerThread.join(10000)
      readerThread.join(10000)

      writerThread.isAlive.shouldBeFalse()
      readerThread.isAlive.shouldBeFalse()
      observedNegative.load().shouldBeFalse()
      context.scrapeRequestBacklogSize shouldBe 0
      // The count the backlog cap reads, which the queue's size can't show, is back to 0 too: a cap of one takes one
      // request and refuses a second, where a count left high refuses the first and one gone negative takes both.
      context.writeScrapeRequest(mockk(relaxed = true), maxBacklog = 1).shouldBeTrue()
      context.writeScrapeRequest(mockk(relaxed = true), maxBacklog = 1).shouldBeFalse()
    }

    "backlog size should accurately reflect queue contents after interleaved operations" {
      val context = AgentContext("remote-addr")

      // Write 5
      repeat(5) { context.writeScrapeRequest(mockk(relaxed = true)) }
      context.scrapeRequestBacklogSize shouldBe 5

      // Read 2
      context.readScrapeRequest()
      context.readScrapeRequest()
      context.scrapeRequestBacklogSize shouldBe 3

      // Write 3 more
      repeat(3) { context.writeScrapeRequest(mockk(relaxed = true)) }
      context.scrapeRequestBacklogSize shouldBe 6

      // Read all remaining
      repeat(6) { context.readScrapeRequest() }
      context.scrapeRequestBacklogSize shouldBe 0
    }

    // ==================== Activity Time Tests ====================

    // A test clock rather than sleeps: the inactivity duration is exactly what the clock has advanced, so these assert
    // values instead of "different from before", which a real clock satisfies by construction.
    "markActivityTime should reset the inactivity duration" {
      val clock = TestTimeSource()
      val context = AgentContext("remote-addr", clock = clock)

      clock += 10.seconds
      context.inactivityDuration shouldBe 10.seconds

      context.markActivityTime(true)
      context.inactivityDuration shouldBe Duration.ZERO
    }

    // ==================== Equality Tests ====================

    // Two distinct contexts never share an agentId, so giving a second context the first's id is the only way to show
    // equality follows the id rather than identity.
    "equals should be based on agentId" {
      val context1 = AgentContext("remote1")
      val sameId =
        AgentContext("remote2").also { context ->
          AgentContext::class.java.getDeclaredField("agentId").apply {
            isAccessible = true
          }.set(context, context1.agentId)
        }

      (context1 == sameId) shouldBe true
      context1.hashCode() shouldBe sameId.hashCode()
      context1 shouldNotBe AgentContext("remote3")
    }

    "hashCode should be based on agentId" {
      val context = AgentContext("remote-addr")

      context.hashCode() shouldBe context.agentId.hashCode()
    }

    // ==================== toString Tests ====================

    "toString should include key fields" {
      val context = AgentContext("10.0.0.1")
      val str = context.toString()

      str shouldContain "agentId"
      str shouldContain "remoteAddr"
      str shouldContain "10.0.0.1"
    }

    // November #16: the connect, disconnect, removal, and eviction lines log the context, with the name, host name, and
    // launch ID the agent reports, which can carry CR/LF. They're shown escaped, and kept whole as reported.
    "toString should show the agent-reported fields with their control characters escaped" {
      val context = AgentContext("10.0.0.1")
      context.assignProperties(
        io.prometheus.grpc.registerAgentRequest {
          agentName = "name\r\nforged"
          hostName = "host\nforged"
          launchId = "launch\u0000id"
        },
      )

      val str = context.toString()

      str shouldContain "name\\r\\nforged"
      str shouldContain "host\\nforged"
      str shouldContain "launch\\u0000id"
      str.none { it.isISOControl() }.shouldBeTrue()
      context.agentName shouldBe "name\r\nforged"
    }

    // ==================== markActivityTime Branch Tests ====================

    "markActivityTime with isRequest false should reset inactivity but not the request time" {
      val clock = TestTimeSource()
      val context = AgentContext("remote-addr", clock = clock)
      clock += 10.seconds

      context.markActivityTime(false)

      context.inactivityDuration shouldBe Duration.ZERO
      context.lastRequestDuration shouldBe 10.seconds
    }

    // ==================== Equality Edge Case Tests ====================

    @Suppress("EqualsNullCall", "SENSELESS_COMPARISON")
    "equals with null should return false" {
      val context = AgentContext("remote-addr")

      (context.equals(null)) shouldBe false
      (context == null) shouldBe false
    }

    "equals with different type should return false" {
      val context = AgentContext("remote-addr")

      (context.equals("a string")) shouldBe false
    }

    "equals with same instance should return true" {
      val context = AgentContext("remote-addr")

      (context == context) shouldBe true
    }

    // L6: markActivityTime should use a single clock.markNow() so both timestamps
    // are consistent. Before the fix, two separate markNow() calls could drift.
    "markActivityTime with isRequest true should keep both timestamps consistent" {
      val clock = TestTimeSource()
      val context = AgentContext("remote-addr", clock = clock)
      clock += 10.seconds

      context.markActivityTime(true)
      clock += 3.seconds

      context.inactivityDuration shouldBe 3.seconds
      context.lastRequestDuration shouldBe 3.seconds
    }

    // ==================== Fields the operational dashboard reads ====================

    // remoteAddr and launchId were private and leaked only through toString(). The dashboard needs both:
    // remoteAddr is the only field establishing which machine an agent is actually on (agentName is
    // self-reported), and launchId distinguishes two runs of the same agent name.
    "remoteAddr and launchId should be readable" {
      val context = AgentContext("10.0.1.14:54321")
      context.remoteAddr shouldBe "10.0.1.14:54321"

      // AgentConnected is emitted on the connection's first authenticated call, which precedes registerAgent, so a
      // just-connected context legitimately has no identity yet. Only AgentRegistered means a named
      // agent -- the dashboard renders a placeholder for this state rather than the raw sentinel.
      context.launchId shouldBe "Unassigned"
      context.agentName shouldBe "Unassigned"
      context.hostName shouldBe "Unassigned"

      val request = mockk<RegisterAgentRequest>()
      every { request.launchId } returns "launch-abc"
      every { request.agentName } returns "team-a-01"
      every { request.hostName } returns "worker-3"
      every { request.consolidated } returns false
      every { request.proxyEndpointsList } returns LazyStringArrayList()
      every { request.currentEndpointIndex } returns 0
      every { request.pathNotices } returns false
      every { request.streamKeepalives } returns false
      context.assignProperties(request)

      context.launchId shouldBe "launch-abc"
    }

    // The dashboard's uptime for an agent, and proxy_agent_connection_duration_seconds, read connectedFor, which the
    // context's own time source, the monotonic clock, measures: measured on the wall clock, from when the agent
    // connected, a wall clock set back made both 0, or less (December 16 review, #67).
    "connectedFor should be how far the context's time source has moved since the agent connected" {
      val clock = TestTimeSource()
      val context = AgentContext("10.0.1.14:54321", clock = clock)
      context.connectedFor shouldBe Duration.ZERO

      clock += 90.seconds
      context.connectedFor shouldBe 90.seconds
    }
  }
}

private fun noticeOf(
  path: String,
  heldByName: String,
): PathNotice =
  pathNotice {
    this.path = path
    heldByAgentName = heldByName
    heldByAgentId = if (heldByName.isEmpty()) "" else "id-$heldByName"
  }

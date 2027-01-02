@file:Suppress(
  "UndocumentedPublicClass",
  "UndocumentedPublicFunction",
  "TooGenericExceptionCaught",
  "SwallowedException",
)

package io.prometheus.agent

import com.pambrose.common.concurrent.await
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.prometheus.common.ScrapeResults
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.seconds

class AgentConnectionContextTest : StringSpec() {
  init {
    // What ended the connection, for the agent dashboard's activity feed: the first of its tasks to fail, not the ones
    // that failed after it as the connection came down.
    "a connection should keep the first failure that ended it" {
      val context = AgentConnectionContext(10)
      context.endedBy shouldBe null
      val first = IllegalStateException("stream reset")
      context.noteFailure(first)
      context.noteFailure(IllegalStateException("later"))
      context.endedBy shouldBe first
    }

    "close should disconnect the context" {
      val context = AgentConnectionContext(128)
      context.connected.shouldBeTrue()

      context.close()

      context.connected.shouldBeFalse()
    }

    // Bug #7: The old code used runBlocking { accessMutex.withLock { ... } } in close().
    // When called from invokeOnCompletion (which runs on the completing coroutine's thread),
    // runBlocking would block the thread. If the coroutine Mutex was held by another coroutine
    // on the same Dispatchers.IO thread, deadlock could occur.
    // The fix replaces the coroutine Mutex + runBlocking with a plain synchronized block.
    // This test verifies close() completes promptly when called from invokeOnCompletion.
    "close should not deadlock when called from invokeOnCompletion" {
      val context = AgentConnectionContext(128)
      val completedLatch = CountDownLatch(1)

      coroutineScope {
        val job =
          launch(Dispatchers.IO) {
            // Simulate work
          }
        job.invokeOnCompletion {
          // This mirrors the invokeOnCompletion in Agent.launchConnectionTask
          context.close()
          completedLatch.countDown()
        }
      }

      // If close() deadlocked, this would time out
      completedLatch.await(5.seconds).shouldBeTrue()
      context.connected.shouldBeFalse()
    }

    // Verifies that concurrent close() calls from multiple threads don't cause issues.
    // This exercises the synchronized block under contention.
    "concurrent close calls should not throw or deadlock" {
      val context = AgentConnectionContext(128)
      val threadCount = 10
      val startLatch = CountDownLatch(1)
      val doneLatch = CountDownLatch(threadCount)

      val threads =
        (1..threadCount).map {
          Thread {
            startLatch.await()
            context.close()
            doneLatch.countDown()
          }.apply { start() }
        }

      startLatch.countDown()
      val completed = doneLatch.await(5.seconds)
      threads.forEach { it.join(1000) }

      completed.shouldBeTrue()
      context.connected.shouldBeFalse()
    }

    // M8: scrapeResultsChannel uses close() instead of cancel(), so buffered results
    // can still be drained by the consumer after the context is closed.
    "buffered scrape results should be drainable after close" {
      val context = AgentConnectionContext(128)

      // Buffer some results before closing
      val result1 = ScrapeResults(srAgentId = "agent-1", srScrapeId = 1L, srValidResponse = true)
      val result2 = ScrapeResults(srAgentId = "agent-1", srScrapeId = 2L, srValidResponse = true)
      val result3 = ScrapeResults(srAgentId = "agent-1", srScrapeId = 3L, srValidResponse = true)

      context.sendScrapeResults(result1)
      context.sendScrapeResults(result2)
      context.sendScrapeResults(result3)

      // Close the context — with close() (not cancel()), buffered items remain
      context.close()
      context.connected.shouldBeFalse()

      // Consumer should still be able to drain all 3 buffered results
      val channel = context.scrapeResults()
      val received1 = channel.receiveCatching()
      received1.isSuccess.shouldBeTrue()
      received1.getOrNull()!!.srScrapeId shouldBe 1L

      val received2 = channel.receiveCatching()
      received2.isSuccess.shouldBeTrue()
      received2.getOrNull()!!.srScrapeId shouldBe 2L

      val received3 = channel.receiveCatching()
      received3.isSuccess.shouldBeTrue()
      received3.getOrNull()!!.srScrapeId shouldBe 3L

      // After draining, the next receive should indicate the channel is closed
      val received4 = channel.receiveCatching()
      received4.isClosed.shouldBeTrue()
    }

    // What the producer drops once it stops, which the agent counts as dropped: the results still queued, each once
    // (November #6).
    "dropUnsentResults should hand each result still queued after close to onUndeliveredResult, once" {
      val dropped = mutableListOf<Long>()
      val context = AgentConnectionContext(128) { dropped += it.srScrapeId }
      (1L..3L).forEach { context.sendScrapeResults(ScrapeResults(srAgentId = "agent-1", srScrapeId = it)) }
      context.scrapeResults().tryReceive().getOrNull()?.srScrapeId shouldBe 1L
      context.close()

      context.dropUnsentResults()
      context.dropUnsentResults()

      dropped.sorted() shouldBe [2L, 3L]
    }

    // The channel counts it, and its caller, the scrape, doesn't, so it isn't counted twice.
    "a result sent after close should go to onUndeliveredResult, once" {
      val dropped = mutableListOf<Long>()
      val context = AgentConnectionContext(128) { dropped += it.srScrapeId }
      context.close()

      context.sendScrapeResults(ScrapeResults(srAgentId = "agent-1", srScrapeId = 1L)).shouldBeFalse()
      context.dropUnsentResults()

      dropped shouldBe [1L]
    }

    // A proxy that doesn't read the results has them wait in the scrapes that made them, which hold their permits, not
    // pile up in the channel (December 4 audit, #7).
    "sendScrapeResults should wait for room while the results are full" {
      val context = AgentConnectionContext(backlogCapacity = 128, resultCapacity = 1)
      context.sendScrapeResults(ScrapeResults(srAgentId = "agent-1", srScrapeId = 1L)).shouldBeTrue()

      coroutineScope {
        val waiting =
          async(start = CoroutineStart.UNDISPATCHED) {
            context.sendScrapeResults(ScrapeResults(srAgentId = "agent-1", srScrapeId = 2L))
          }
        waiting.isActive.shouldBeTrue()

        context.scrapeResults().receive().srScrapeId shouldBe 1L
        waiting.await().shouldBeTrue()
      }
      context.scrapeResults().receive().srScrapeId shouldBe 2L
    }

    // One waiting for room when the connection ends is counted as dropped once, as a queued one is. Started at once,
    // the send is waiting as the connection closes: started after it, it would take the path of a send after close.
    "a result waiting for room when the results are dropped should go to onUndeliveredResult, once" {
      val dropped = mutableListOf<Long>()
      val context = AgentConnectionContext(128, resultCapacity = 1) { dropped += it.srScrapeId }
      context.sendScrapeResults(ScrapeResults(srAgentId = "agent-1", srScrapeId = 1L)).shouldBeTrue()

      coroutineScope {
        val waiting =
          async(start = CoroutineStart.UNDISPATCHED) {
            context.sendScrapeResults(ScrapeResults(srAgentId = "agent-1", srScrapeId = 2L))
          }
        waiting.isActive.shouldBeTrue()
        context.close()
        context.dropUnsentResults()

        waiting.await().shouldBeFalse()
      }
      dropped.sorted() shouldBe [1L, 2L]
    }

    // Cancelled as it waits, as the connection's scope cancels its scrapes, the result is counted as dropped.
    "a result whose scrape is cancelled as it waits for room should go to onUndeliveredResult" {
      val dropped = mutableListOf<Long>()
      val context = AgentConnectionContext(128, resultCapacity = 1) { dropped += it.srScrapeId }
      context.sendScrapeResults(ScrapeResults(srAgentId = "agent-1", srScrapeId = 1L)).shouldBeTrue()

      coroutineScope {
        val waiting =
          launch(start = CoroutineStart.UNDISPATCHED) {
            context.sendScrapeResults(ScrapeResults(srAgentId = "agent-1", srScrapeId = 2L))
          }
        waiting.isActive.shouldBeTrue()
        waiting.cancelAndJoin()
      }
      dropped shouldBe [2L]
    }

    // A result handed to the producer just as the connection's end cancels it is lost to kotlinx's prompt
    // cancellation, unless the channel hands it to onUndeliveredElement. One thread at a time, the reader's resumption
    // with the result is queued behind this coroutine, which cancels the reader first.
    "a result the reader takes just as it is cancelled should go to onUndeliveredResult" {
      val dropped = mutableListOf<Long>()
      val context = AgentConnectionContext(128) { dropped += it.srScrapeId }

      withContext(Dispatchers.Default.limitedParallelism(1)) {
        val reader = launch { for (results in context.scrapeResults()) error("read ${results.srScrapeId}") }
        yield()
        context.sendScrapeResults(ScrapeResults(srAgentId = "agent-1", srScrapeId = 1L)).shouldBeTrue()
        reader.cancel()
        reader.join()
      }

      dropped shouldBe [1L]
    }

    "empty scrape results channel should close cleanly" {
      val context = AgentConnectionContext(128)

      // Close with no buffered results
      context.close()

      // Channel should be closed immediately with no items
      val channel = context.scrapeResults()
      val result = channel.receiveCatching()
      result.isClosed.shouldBeTrue()
    }

    // Item 8: sendScrapeResults reports delivery (true) vs. drop-on-closed (false); the channel counts the dropped one.
    "sendScrapeResults should return true when open and false after close" {
      val context = AgentConnectionContext(128)
      val result = ScrapeResults(srAgentId = "agent-1", srScrapeId = 1L, srValidResponse = true)

      // While the connection is open, the result is accepted into the channel.
      context.sendScrapeResults(result).shouldBeTrue()

      // After close(), the channel is closed and a late result is dropped (reported as false).
      context.close()
      context.sendScrapeResults(result).shouldBeFalse()
    }

    // ==================== Bug #5: close() drains scrapeRequestActionsChannel ====================

    "Bug #5: close should drop the scrape requests still queued, so the scrape loop takes none of them" {
      val context = AgentConnectionContext(128)
      repeat(3) { context.sendScrapeRequestAction { error("never run") } }

      context.close()

      context.scrapeRequestActions().tryReceive().isClosed.shouldBeTrue()
    }

    // As the agent's scrape loop takes the requests: one waits until its scrape starts, not until it's taken, and one
    // the reader of the proxy's stream holds while the channel is full waits too.
    "backlog should count each scrape request until its scrape starts" {
      val context = AgentConnectionContext(backlogCapacity = 2)
      val running = CompletableDeferred<Int>()
      context.backlog shouldBe 0
      context.sendScrapeRequestAction {
        running.complete(context.backlog)
        ScrapeResults(srAgentId = "agent-1", srScrapeId = 1L)
      }
      context.sendScrapeRequestAction { error("never run") }
      context.backlog shouldBe 2

      coroutineScope {
        val third =
          launch(start = CoroutineStart.UNDISPATCHED) {
            context.sendScrapeRequestAction { error("never run") }
          }
        third.isCompleted.shouldBeFalse()
        context.backlog shouldBe 3

        val scrape = context.scrapeRequestActions().receive()
        third.join()
        context.backlog shouldBe 3
        scrape().srScrapeId shouldBe 1L
      }
      // As its scrape ran, and since
      running.await() shouldBe 2
      context.backlog shouldBe 2
    }

    // The scrape loop can take a request, and start its scrape, before the send that gave it the request returns.
    "backlog should count a request in before its scrape can count it out" {
      val context = AgentConnectionContext(backlogCapacity = 2)

      coroutineScope {
        // Unconfined, so it goes on within that send
        val onceStarted =
          async(Dispatchers.Unconfined) {
            val _ = context.scrapeRequestActions().receive()()
            context.backlog
          }
        context.sendScrapeRequestAction { ScrapeResults(srAgentId = "agent-1", srScrapeId = 1L) }

        onceStarted.await() shouldBe 0
      }
    }

    // Its scrapes can take a while to end, and the agent reads the connection's backlog until they have.
    "backlog should be zero once the connection has closed, whatever it held" {
      val context = AgentConnectionContext(backlogCapacity = 2)
      repeat(2) { context.sendScrapeRequestAction { ScrapeResults(srAgentId = "agent-1", srScrapeId = 1L) } }
      val held = context.scrapeRequestActions().receive()

      context.close()
      context.backlog shouldBe 0

      // The scrape loop gets a permit for the one it held, and the stream's reader offers one more
      val _ = held()
      shouldThrow<ClosedSendChannelException> { context.sendScrapeRequestAction { error("never run") } }
      context.backlog shouldBe 0
    }

    // ==================== Bug #7: In-flight scrape results silently lost on disconnect ====================

    // Bug #7: Before the fix, sendScrapeResults() let channel.send() throw ClosedSendChannelException when the
    // channel is closed (disconnect). This caused:
    // 1. The exception propagated from the inner launch, cancelling sibling scrape coroutines
    // 2. Successfully computed scrape results were silently dropped
    // 3. The proxy timed out waiting for results that were actually computed
    //
    // The fix catches it: a result sent to a closed channel is dropped with a warning, counted as dropped by the
    // channel, and reported as false instead of thrown.

    "Bug #7: sendScrapeResults on open channel should deliver result" {
      val context = AgentConnectionContext(128)
      val result = ScrapeResults(srAgentId = "agent-1", srScrapeId = 42L, srValidResponse = true)

      context.sendScrapeResults(result)

      val channel = context.scrapeResults()
      val received = channel.tryReceive()
      received.isSuccess.shouldBeTrue()
      received.getOrThrow().srScrapeId shouldBe 42L

      context.close()
    }

    "Bug #7: sendScrapeResults on closed channel should not throw" {
      val context = AgentConnectionContext(128)

      // Close the context first
      context.close()

      // Sending to a closed channel should NOT throw ClosedSendChannelException
      val result = ScrapeResults(srAgentId = "agent-1", srScrapeId = 99L, srValidResponse = true)
      context.sendScrapeResults(result) // should not throw

      // The result is dropped (not in the channel)
      val channel = context.scrapeResults()
      val received = channel.receiveCatching()
      received.isClosed.shouldBeTrue()
    }

    "Bug #7: in-flight scrape coroutines should not be cancelled by closed channel" {
      // Simulates the real bug scenario: several scrapes finish just after the connection closes. With the old send(),
      // the first ClosedSendChannelException cancelled every sibling scrape; sendScrapeResults now catches it, so each
      // scrape finishes on its own, its result dropped. One that threw would fail the test as awaitAll rethrew it.
      val context = AgentConnectionContext(128)
      context.close()

      coroutineScope {
        (1..5)
          .map { i ->
            async(Dispatchers.IO) {
              context.sendScrapeResults(
                ScrapeResults(srAgentId = "agent-1", srScrapeId = i.toLong(), srValidResponse = true),
              )
            }
          }.awaitAll() shouldBe List(5) { false }
      }
    }

    "Bug #7: results sent before close should be drainable alongside dropped post-close sends" {
      val context = AgentConnectionContext(128)

      // Send a result before close
      context.sendScrapeResults(
        ScrapeResults(srAgentId = "agent-1", srScrapeId = 1L, srValidResponse = true),
      )

      // Close the context
      context.close()

      // Try sending after close - should not throw
      context.sendScrapeResults(
        ScrapeResults(srAgentId = "agent-1", srScrapeId = 2L, srValidResponse = true),
      )

      // Only the pre-close result should be drainable
      val channel = context.scrapeResults()
      val received1 = channel.receiveCatching()
      received1.isSuccess.shouldBeTrue()
      received1.getOrNull()!!.srScrapeId shouldBe 1L

      // Next receive should show channel is closed (post-close result was dropped)
      val received2 = channel.receiveCatching()
      received2.isClosed.shouldBeTrue()
    }
  }
}

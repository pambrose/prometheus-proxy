@file:Suppress(
  "UndocumentedPublicClass",
  "UndocumentedPublicFunction",
  "TooGenericExceptionCaught",
  "SwallowedException",
)

package io.prometheus.agent

import com.pambrose.common.concurrent.await
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.prometheus.common.ScrapeResults
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration.Companion.milliseconds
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

    "close should disconnect context and return 0 when empty" {
      val context = AgentConnectionContext(128)
      context.connected.shouldBeTrue()

      val drained = context.close()

      context.connected.shouldBeFalse()
      drained shouldBe 0
    }

    "close should be idempotent and return 0 on second call" {
      val context = AgentConnectionContext(128)

      val drained1 = context.close()
      context.connected.shouldBeFalse()
      drained1 shouldBe 0

      // Second close should not throw and return 0
      val drained2 = context.close()
      context.connected.shouldBeFalse()
      drained2 shouldBe 0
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
        val waiting = async { context.sendScrapeResults(ScrapeResults(srAgentId = "agent-1", srScrapeId = 2L)) }
        delay(100.milliseconds)
        waiting.isActive.shouldBeTrue()

        context.scrapeResults().receive().srScrapeId shouldBe 1L
        waiting.await().shouldBeTrue()
      }
      context.scrapeResults().receive().srScrapeId shouldBe 2L
    }

    // One waiting for room when the connection ends is counted as dropped once, as a queued one is.
    "a result waiting for room when the results are dropped should go to onUndeliveredResult, once" {
      val dropped = mutableListOf<Long>()
      val context = AgentConnectionContext(128, resultCapacity = 1) { dropped += it.srScrapeId }
      context.sendScrapeResults(ScrapeResults(srAgentId = "agent-1", srScrapeId = 1L)).shouldBeTrue()

      coroutineScope {
        val waiting = async { context.sendScrapeResults(ScrapeResults(srAgentId = "agent-1", srScrapeId = 2L)) }
        delay(100.milliseconds)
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
        val waiting = launch { context.sendScrapeResults(ScrapeResults(srAgentId = "agent-1", srScrapeId = 2L)) }
        delay(100.milliseconds)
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

    // Item 8: sendScrapeResults reports delivery (true) vs. drop-on-closed (false) so the caller
    // can increment a "dropped" metric instead of silently losing a computed result.
    "sendScrapeResults should return true when open and false after close" {
      val context = AgentConnectionContext(128)
      val result = ScrapeResults(srAgentId = "agent-1", srScrapeId = 1L, srValidResponse = true)

      // While the connection is open, the result is accepted into the channel.
      context.sendScrapeResults(result).shouldBeTrue()

      // After close(), the channel is closed and a late result is dropped (reported as false).
      context.close()
      context.sendScrapeResults(result).shouldBeFalse()
    }

    "backlogCapacity should be respected" {
      val capacity = 50
      val context = AgentConnectionContext(capacity)
      context.backlogCapacity shouldBe capacity
    }

    // ==================== Bug #5: close() drains scrapeRequestActionsChannel ====================

    "Bug #5: close should drain buffered scrape request actions and return count" {
      val context = AgentConnectionContext(128)

      // Buffer some scrape request actions
      context.sendScrapeRequestAction {
        ScrapeResults(srAgentId = "agent-1", srScrapeId = 1L, srValidResponse = true)
      }
      context.sendScrapeRequestAction {
        ScrapeResults(srAgentId = "agent-1", srScrapeId = 2L, srValidResponse = true)
      }
      context.sendScrapeRequestAction {
        ScrapeResults(srAgentId = "agent-1", srScrapeId = 3L, srValidResponse = true)
      }

      val drained = context.close()

      drained shouldBe 3
      context.connected.shouldBeFalse()
    }

    "Bug #5: second close should return 0 after items already drained" {
      val context = AgentConnectionContext(128)

      context.sendScrapeRequestAction {
        ScrapeResults(srAgentId = "agent-1", srScrapeId = 1L, srValidResponse = true)
      }

      val drained1 = context.close()
      drained1 shouldBe 1

      val drained2 = context.close()
      drained2 shouldBe 0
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
      // Simulates the real bug scenario: multiple coroutines are processing scrapes,
      // then close() is called. With the old send(), one ClosedSendChannelException
      // would cancel ALL sibling coroutines. With trySend(), each coroutine completes
      // independently.
      val context = AgentConnectionContext(128)
      val completedCount = AtomicInt(0)

      coroutineScope {
        // Launch several "scrape" coroutines that will try to send results
        (1..5).forEach { i ->
          launch(Dispatchers.IO) {
            // Simulate scrape work
            delay(50.milliseconds)
            context.sendScrapeResults(
              ScrapeResults(srAgentId = "agent-1", srScrapeId = i.toLong(), srValidResponse = true),
            )
            completedCount.incrementAndFetch()
          }
        }

        // Close the context while scrapes are in-flight
        delay(10.milliseconds)
        context.close()
      }

      // None threw, or coroutineScope would have rethrown it here, failing the test; and none was cancelled by a
      // sibling's failure, which is what the old send() did. All should have completed (some results were dropped).
      completedCount.load() shouldBe 5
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

    "Bug #7: a counter kept in a try/finally should return to zero when sends are dropped" {
      // Models the scrape loop's try/finally with a local counter, not the agent's scrapeRequestBacklogSize:
      // sendScrapeResults drops a result on a closed channel without throwing, and the counter still decrements in
      // the finally block.
      val context = AgentConnectionContext(128)
      val backlogSize = AtomicInt(0)

      coroutineScope {
        (1..10).forEach { i ->
          launch(Dispatchers.IO) {
            backlogSize.incrementAndFetch()
            try {
              delay(20.milliseconds)
              context.sendScrapeResults(
                ScrapeResults(srAgentId = "agent-1", srScrapeId = i.toLong(), srValidResponse = true),
              )
            } finally {
              backlogSize.decrementAndFetch()
            }
          }
        }

        // Close mid-flight
        delay(5.milliseconds)
        context.close()
      }

      // After all coroutines complete, backlog should be exactly 0
      backlogSize.load() shouldBe 0
    }
  }
}

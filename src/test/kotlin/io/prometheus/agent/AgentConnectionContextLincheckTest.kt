@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.kotest.core.spec.style.StringSpec
import io.prometheus.common.Lincheck
import io.prometheus.common.ScrapeResults
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Options
import org.jetbrains.lincheck.datastructures.StressOptions
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

// Lincheck races AgentConnectionContext's two channels against close(), queueing scrape requests as the reader of the
// proxy's stream does and taking them as the scrape loop does. The backlog must never go negative, must be the requests
// queued less those whose scrape started, and must be zero once the connection is closed. Every scrape result accepted
// before the close must still be readable after it, unless the results were dropped as the producer stopped
// (dropUnsentResults), and every result offered must be read or counted as dropped, once.
//
// Lincheck's random scenarios rarely leave a request queued, and untaken, when the connection closes, so the races
// that matter are also given as custom scenarios: the scrape loop taking requests as they're queued, close() draining a
// queued request, a sender suspended on a full channel as the connection closes, and the results dropped as scrapes
// offer theirs and the reader takes one.
//
// Lincheck 4.0 deprecates ModelCheckingOptions and StressOptions for Lincheck.runConcurrentTest, which runs a block
// rather than checking @Operation calls against a sequential run, so this spec keeps them until Lincheck drops them.
@Suppress("DEPRECATION")
class AgentConnectionContextLincheckTest : StringSpec() {
  init {
    tags(Lincheck)

    "connection context keeps the backlog count and results under model checking" {
      ModelCheckingOptions()
        // Lincheck 3.7 throws an NPE in SnapshotTracker while minimizing a failure found from a Kotest coroutine,
        // hiding the failure itself; report the unminimized scenario instead.
        .minimizeFailedScenario(false)
        .withConnectionRaces()
        .iterations(ITERATIONS)
        .invocationsPerIteration(INVOCATIONS)
        .threads(THREADS)
        .actorsPerThread(ACTORS_PER_THREAD)
        .check(AgentConnectionContextOps::class)
    }

    "connection context keeps the backlog count and results under stress" {
      StressOptions()
        .withConnectionRaces()
        .iterations(ITERATIONS)
        .invocationsPerIteration(INVOCATIONS)
        .threads(THREADS)
        .actorsPerThread(ACTORS_PER_THREAD)
        .check(AgentConnectionContextOps::class)
    }
  }

  companion object {
    private fun <O : Options<O, *>> O.withConnectionRaces(): O =
      addCustomScenario {
        // The scrape loop takes each request as it's queued, on a connection that stays open.
        parallel {
          thread {
            actor(AgentConnectionContextOps::queueRequest)
            actor(AgentConnectionContextOps::queueRequest)
          }
          thread {
            actor(AgentConnectionContextOps::takeRequest)
            actor(AgentConnectionContextOps::takeRequest)
          }
        }
      }.addCustomScenario {
        // close() drains a request nobody took.
        parallel {
          thread {
            actor(AgentConnectionContextOps::queueRequest)
            actor(AgentConnectionContextOps::closeConnection)
          }
        }
      }.addCustomScenario {
        // The connection ends, dropping the queued results, as scrapes offer theirs and the reader takes one.
        parallel {
          thread {
            actor(AgentConnectionContextOps::sendResult)
            actor(AgentConnectionContextOps::sendResult)
          }
          thread {
            actor(AgentConnectionContextOps::readResult)
          }
          thread {
            actor(AgentConnectionContextOps::dropUnsent)
          }
        }
      }.addCustomScenario {
        // The third request suspends on the full channel as the scrape loop and both closers race it.
        parallel {
          thread {
            actor(AgentConnectionContextOps::queueRequest)
            actor(AgentConnectionContextOps::queueRequest)
            actor(AgentConnectionContextOps::queueRequest)
          }
          thread {
            actor(AgentConnectionContextOps::takeRequest)
            actor(AgentConnectionContextOps::closeConnection)
          }
          thread {
            actor(AgentConnectionContextOps::sendResult)
            actor(AgentConnectionContextOps::closeConnection)
          }
        }
      }

    private const val ITERATIONS = 30
    private const val INVOCATIONS = 300
    private const val THREADS = 3
    private const val ACTORS_PER_THREAD = 3
  }
}

class AgentConnectionContextOps {
  private val requestsOffered = AtomicInteger(0)
  private val scrapesStarted = AtomicInteger(0)
  private val resultsAccepted = AtomicInteger(0)
  private val resultsRefused = AtomicInteger(0)
  private val resultsRead = AtomicInteger(0)

  // What the agent counts as dropped (newConnectionContext).
  private val resultsDropped = AtomicInteger(0)

  // A small backlog, so a queueing request can find the channel full and suspend.
  private val context =
    AgentConnectionContext(backlogCapacity = 2, onUndeliveredResult = { resultsDropped.incrementAndGet() })

  @Volatile
  private var closed = false

  @Volatile
  private var unsentDropped = false

  // Lincheck records an exception thrown by an operation as its result, not as a failure, so operations note what
  // they saw go wrong and validateAccounting reports it.
  private val violations = ConcurrentLinkedQueue<String>()

  // AgentGrpcService.readRequestsFromProxy. Cancelled while suspended on a full channel, the send may still have
  // delivered the request (the prompt cancellation guarantee), which is the case promptCancellation explores. Either
  // way, the request stays counted until the connection closes, as a cancelled reader's does.
  @Operation(promptCancellation = true)
  suspend fun queueRequest() {
    requestsOffered.incrementAndGet()
    context.sendScrapeRequestAction { ScrapeResults(srAgentId = "agent", srScrapeId = 0) }
    checkBacklog()
  }

  // The agent's scrape loop takes a request, and starts its scrape.
  @Operation
  suspend fun takeRequest() {
    if (context.scrapeRequestActions().receiveCatching().isSuccess) {
      context.scrapeStarts()
      scrapesStarted.incrementAndGet()
      checkBacklog()
    }
  }

  // A finished scrape offers its result; the write stream reads results until the channel is closed and empty.
  @Operation
  suspend fun sendResult() {
    if (context.sendScrapeResults(ScrapeResults(srAgentId = "agent", srScrapeId = 0)))
      resultsAccepted.incrementAndGet()
    else
      resultsRefused.incrementAndGet()
  }

  @Operation
  fun readResult() {
    if (context.scrapeResults().tryReceive().isSuccess)
      resultsRead.incrementAndGet()
  }

  // Both launchConnectionTask's completion and the write stream's shutdown close the context; only the first drains.
  @Operation
  fun closeConnection() {
    context.close()
    closed = true
    checkBacklog()
  }

  // AgentGrpcService's endConnection, once the results' reader has stopped: the connection ends, and the results still
  // queued are dropped.
  @Operation
  fun dropUnsent() {
    closeConnection()
    context.dropUnsentResults()
    unsentDropped = true
  }

  private fun checkBacklog() {
    val count = context.backlog
    if (count < 0)
      violations += "Backlog count went negative: $count"
  }

  @Validate
  fun validateAccounting() {
    checkBacklog()
    check(violations.isEmpty()) { violations.joinToString("; ") }
    val waiting = if (closed) 0 else requestsOffered.get() - scrapesStarted.get()
    check(context.backlog == waiting) { "Backlog count is ${context.backlog}, but $waiting requests wait" }

    // Read what's left, as the write stream would. Closing alone must not discard results already accepted, and every
    // result offered must be read or counted as dropped.
    while (context.scrapeResults().tryReceive().isSuccess) {
      resultsRead.incrementAndGet()
    }
    val accepted = resultsAccepted.get()
    val read = resultsRead.get()
    if (!unsentDropped)
      check(read == accepted) { "$accepted results accepted, but only $read readable" }
    val offered = accepted + resultsRefused.get()
    val dropped = resultsDropped.get()
    check(read + dropped == offered) { "$offered results offered, but $read read and $dropped counted as dropped" }
  }
}

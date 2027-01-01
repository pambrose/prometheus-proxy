package io.prometheus.agent

import com.pambrose.common.delegate.AtomicDelegates.atomicBoolean
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.Agent
import io.prometheus.common.ScrapeRequestAction
import io.prometheus.common.ScrapeResults
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlin.concurrent.atomics.AtomicReference

/**
 * Bidirectional channel pair for a single agent-to-proxy connection.
 *
 * Holds two coroutine channels: one for inbound scrape request actions (bounded by
 * [backlogCapacity]) and one for outbound scrape results (unbounded). Manages the
 * connection's disconnected state and provides a [close] method that drains pending
 * requests and closes both channels so waiting coroutines are notified.
 *
 * @param backlogCapacity maximum number of buffered scrape request actions
 * @param onUndeliveredResult what becomes of a result the connection can't send; see [dropUnsentResults]
 * @see AgentGrpcService
 * @see io.prometheus.Agent
 */
internal class AgentConnectionContext(
  // No default: the sole production caller derives this from config, and a default would silently
  // diverge if a future call site forgot to pass it (finding 31).
  val backlogCapacity: Int,
  // How many finished results wait for the agent's writer at most, which tests set lower or higher.
  resultCapacity: Int = RESULT_CAPACITY,
  // What startMark is read from, which tests set.
  timeSource: TimeSource = TimeSource.Monotonic,
  // The agent counts each one as dropped (newConnectionContext). Tests leave it out.
  onUndeliveredResult: (ScrapeResults) -> Unit = {},
) {
  /** When the connection began, as a time of day: the relay sends it to the proxy, whose page has nothing else. */
  val startedAt: Instant = Clock.System.now()

  /**
   * The same moment as a monotonic mark, which the agent's own dashboard measures the connection's age from, so a wall
   * clock set back or forward doesn't skew it.
   */
  val startMark: TimeMark = timeSource.markNow()

  private val firstFailure = AtomicReference<Throwable?>(null)

  /**
   * The first failure of one of the connection's tasks, which ended it, for the agent dashboard's activity feed; null
   * while none has failed, and for a connection that ended without a failure. The tasks cancelled after it don't count.
   */
  val endedBy: Throwable? get() = firstFailure.load()

  /** Notes [e], a connection task's failure, as what ended the connection, unless one came first. */
  fun noteFailure(e: Throwable) {
    // False when a failure came first, which keeps it.
    val _ = firstFailure.compareAndSet(null, e)
  }

  private var disconnected by atomicBoolean(false)
  private val scrapeRequestActionsChannel = Channel<ScrapeRequestAction>(backlogCapacity)

  // Bounded, so results a proxy doesn't read wait in their scrapes, not here (see sendScrapeResults). Hands
  // onUndeliveredResult each result it can't deliver: one sent after close(), or cancelled as it waited for room, one
  // dropUnsentResults() finds still queued or waiting, and one the results' reader took just as it was cancelled, which
  // kotlinx's prompt cancellation would otherwise lose.
  private val scrapeResultsChannel = Channel<ScrapeResults>(resultCapacity, onUndeliveredElement = onUndeliveredResult)
  private val closeLock = Any()

  fun scrapeRequestActions() = scrapeRequestActionsChannel

  fun scrapeResults() = scrapeResultsChannel

  suspend fun sendScrapeRequestAction(scrapeRequestAction: ScrapeRequestAction) {
    scrapeRequestActionsChannel.send(scrapeRequestAction)
  }

  /**
   * Queues a computed [scrapeResults] for the proxy, waiting while the channel is full. Its caller, a scrape, holds one
   * of the agent's maxConcurrentHttpClients permits as it waits, so a proxy that doesn't read the results stops the
   * agent's scrapes, then the request stream it sends them on, rather than having results pile up in the agent's heap
   * (December 4 audit, #7).
   *
   * A result the channel can't deliver goes to `onUndeliveredResult`, which counts it as dropped. One sent after the
   * connection closed (a disconnect mid-scrape) is logged, and reported as false rather than thrown, which would cancel
   * sibling scrapes.
   *
   * @return `true` if the result was queued, `false` if it was dropped because the connection had already closed
   */
  suspend fun sendScrapeResults(scrapeResults: ScrapeResults): Boolean =
    try {
      scrapeResultsChannel.send(scrapeResults)
      true
    } catch (_: ClosedSendChannelException) {
      logger.warn { "Scrape result for scrapeId ${scrapeResults.srScrapeId} dropped: connection closed" }
      false
    }

  fun close(): Int {
    synchronized(closeLock) {
      return if (!disconnected) {
        disconnected = true
        // Close (not cancel) and drain the scrape request actions channel so that
        // callers can adjust scrapeRequestBacklogSize by the drained count.
        scrapeRequestActionsChannel.close()
        val drained = generateSequence { scrapeRequestActionsChannel.tryReceive().getOrNull() }.count()
        // Use close() instead of cancel() so buffered results can still be drained
        // by the consumer. cancel() discards all buffered items, causing the proxy
        // to time out waiting for results that were already computed.
        scrapeResultsChannel.close()
        logger.info { "AgentConnectionContext closed (drained $drained pending scrape requests)" }
        drained
      } else {
        0
      }
    }
  }

  /**
   * Drops the results still queued or waiting for room, which nothing will send, handing each to
   * `onUndeliveredResult`, which counts it as dropped. For the results' one reader, once it stops: after [close], so no
   * result is queued after them, since one a scrape sends later finds the channel closed and is counted as dropped too.
   * Results the reader left queued when a writer's stream failed were counted neither as sent nor as dropped
   * (November #6).
   */
  fun dropUnsentResults() = scrapeResultsChannel.cancel()

  val connected get() = !disconnected

  companion object {
    private val logger = logger {}

    // The writer sends one result at a time, so more waiting would only hold more of the heap, each result at most
    // agent.http.maxContentLengthMBytes.
    private const val RESULT_CAPACITY = 8
  }
}

// The fewest scrape requests a connection's channel holds: as many as a proxy has in flight at once by default
// (proxy.internal.maxInFlightScrapeRequests). A request's wait is timed from when the agent reads it off the stream, so
// one left there behind a full channel passed for new when it was read, though its client had given up, and an agent of
// 200 paths, 4 of whose targets never answered, lost all the others when the channel held 50. It still has a limit, so
// a proxy that sends requests without end can't fill the heap with them.
private const val MIN_BACKLOG_CAPACITY = 1_000

// The channel is sized at 2x the backlog-unhealthy threshold, if that's more, so the health check can fire
// (backlog >= threshold) before the channel actually blocks senders (finding 28).
private const val BACKLOG_CAPACITY_MULTIPLIER = 2

/**
 * A connection's channels for this agent, which count a result the connection can't send as dropped (November #6).
 * Twice the threshold is clamped to an Int, past which it came out negative.
 */
internal fun Agent.newConnectionContext() =
  AgentConnectionContext(
    backlogCapacity =
      (agentConfigVals.internal.scrapeRequestBacklogUnhealthySize.toLong() * BACKLOG_CAPACITY_MULTIPLIER)
        .coerceIn(MIN_BACKLOG_CAPACITY.toLong(), Int.MAX_VALUE.toLong())
        .toInt(),
    onUndeliveredResult = { updateScrapeResultCounter(it, AgentMetrics.RESULT_DROPPED) },
  )

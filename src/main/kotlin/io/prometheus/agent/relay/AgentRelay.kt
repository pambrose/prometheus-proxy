package io.prometheus.agent.relay

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.ktor.http.HttpStatusCode
import io.prometheus.agent.ShownFailure
import io.prometheus.agent.dashboard.AgentScrapeNow
import io.prometheus.agent.dashboard.AgentSnapshot
import io.prometheus.common.AgentValues
import io.prometheus.common.dashboard.DashboardServer.Companion.spaced
import io.prometheus.common.dashboard.ScrapeNowLimits
import io.prometheus.common.dashboard.ScrapeNowResult
import io.prometheus.common.dashboard.ScrapeNowResult.Done
import io.prometheus.common.dashboard.ScrapeNowResult.Refused
import io.prometheus.common.receiveCatchingWithin
import io.prometheus.common.runCatchingNonFatal
import io.prometheus.grpc.DashboardRequest
import io.prometheus.grpc.DashboardRequest.RequestOneOfCase
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.ScrapeNowRequest
import io.prometheus.grpc.scrapeNowReply
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.consume
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The dashboard relay's two streams on the agent's connection: the proxy's requests, and the agent's updates. */
internal interface RelayTransport {
  /** The proxy's requests (`readDashboardRequestsFromProxy`), for as long as the stream lasts. */
  fun requests(): Flow<DashboardRequest>

  /** Writes [updates] to the proxy (`writeDashboardUpdatesToProxy`), until the stream ends. */
  suspend fun write(updates: Flow<DashboardUpdate>)
}

/**
 * The agent's side of the dashboard relay, for a proxy that granted it at registration: it answers the proxy's
 * requests over [transport], sending the agent's dashboard state while the proxy watches it, a full state and then what
 * changed (see [RelayDiffer]), and the result of each Scrape now it asks for.
 *
 * One stream of each per attempt, for the connection's lifetime. An attempt that ends, by a failure or because either
 * stream ended, is followed by [retryPause] and another while the connection lasts: a relay failure never ends the
 * connection, whose tasks end it as any of them ends, so [run] never returns.
 *
 * Every update names the agent ([agentId]), keepalives included, and the update stream opens with a keepalive, so a
 * proxy without a transport filter learns at once which agent it is for.
 *
 * @param snapshot the agent's dashboard state now
 * @param changes the activity feed's writes, each of which sends what changed, spaced as the agent's own page's pushes
 * @param tick how often a watched agent sends what changed with no write to the feed,
 *   `agent.dashboard.refreshIntervalSecs`
 * @param scrapeNow the agent's Scrape now, or null while `agent.dashboard.scrapeNowEnabled` is off, which refuses each
 * @param keepalive how long the update stream goes with no update before it sends a keepalive, as the proxy said at
 *   registration
 * @param onFailure told of each failure the relay retries, for the agent's metrics
 */
internal class AgentRelay(
  private val agentId: () -> String,
  private val snapshot: suspend () -> AgentSnapshot,
  private val changes: Flow<Any?>,
  private val tick: Duration,
  private val scrapeNow: AgentScrapeNow?,
  private val transport: RelayTransport,
  private val keepalive: () -> Duration,
  private val retryPause: Duration = 5.seconds,
  private val onFailure: () -> Unit = {},
) {
  private val up = AtomicBoolean(false)

  /**
   * Whether the relay's streams are open: from the start of each attempt to its end, so not while the relay waits out
   * [retryPause] after a failure, or after its streams ended, nor before its first attempt.
   */
  val isUp: Boolean get() = up.load()

  /** Relays the agent's dashboard while [isLive], and then waits to be cancelled, as the connection ends. */
  suspend fun run(isLive: () -> Boolean): Nothing {
    // Whether the last attempt failed, with nothing from the proxy since: a run of failures is logged once.
    var failing = false
    while (isLive()) {
      val heard = AtomicBoolean(false)
      val failure = runCatchingNonFatal { attemptWhileUp(heard) }.exceptionOrNull()
      // A connection that ended, as the agent stops or reconnects, took the streams with it: no failure of the relay's.
      // All its streams fail at once, and the relay's can be the first, before the connection is known to have ended,
      // which then cancels this wait.
      delay(CONNECTION_END_WAIT)
      if (!isLive())
        break
      // Every failure is counted, the repeats logged at DEBUG too; streams that ended aren't one.
      if (failure != null)
        onFailure()
      when {
        failure == null -> {
          failing = false
          logger.debug { "Dashboard relay streams ended; opening them again in $retryPause" }
        }

        failing && !heard.load() -> {
          logger.debug { "Dashboard relay failed again: ${ShownFailure.of(failure).message}" }
        }

        else -> {
          failing = true
          logger.warn {
            "Dashboard relay failed: ${ShownFailure.of(failure).message}; retrying every $retryPause while connected"
          }
        }
      }
      delay(retryPause)
    }
    awaitCancellation()
  }

  // An attempt, with the relay up for as long as it lasts, however it ends: a cancellation, as the connection ends,
  // included.
  private suspend fun attemptWhileUp(heard: AtomicBoolean) {
    up.store(true)
    try {
      attempt(heard)
    } finally {
      up.store(false)
    }
  }

  // One stream of each, until either ends: normally, which returns, or by a failure, which this throws. [heard] is set
  // once the proxy sends anything, which shows the relay was up.
  private suspend fun attempt(heard: AtomicBoolean) =
    coroutineScope {
      // One update at a time: a sender waits for the stream to take each.
      val outbox = Channel<DashboardUpdate>(1)
      // The Scrape now replies waiting for the stream: a proxy that asks for more while it doesn't read the stream gets
      // no answer to the rest, rather than a coroutine holding each reply (December 4 audit, #7).
      val replies = Semaphore(MAX_PENDING_REPLIES)
      var sender: Job? = null
      val reader =
        launch {
          transport.requests().collect { request ->
            heard.store(true)
            when (request.requestOneOfCase) {
              RequestOneOfCase.WATCH -> {
                // The last watch's sender stops first, so none of its updates can follow the new full state.
                sender?.cancelAndJoin()
                sender = this@coroutineScope.launch { send(outbox) }
              }

              RequestOneOfCase.UNWATCH -> {
                sender?.cancelAndJoin()
                sender = null
              }

              RequestOneOfCase.SCRAPE_NOW -> {
                if (replies.tryAcquire())
                  this@coroutineScope.launch { answer(request.scrapeNow, outbox, replies) }
              }

              // A keepalive, or a request this agent doesn't know.
              else -> {}
            }
          }
        }
      val writer = launch { transport.write(updates(outbox)) }
      select {
        reader.onJoin {}
        writer.onJoin {}
      }
      coroutineContext.cancelChildren()
    }

  // A full state, then what changed on each write to the activity feed and every tick, until cancelled.
  private suspend fun send(outbox: SendChannel<DashboardUpdate>) {
    val differ = RelayDiffer(agentId())
    differ.full(snapshot()).forEach { outbox.send(it) }
    // Conflated, which merge's own buffer fuses with: a write or a tick that comes while a change waits on the stream
    // needs one more change after it, so at most one waits, rather than merge's 64.
    merge(changes.spaced(FEED_SPACING_MILLIS.milliseconds), ticks()).conflate().collect {
      differ.changes(snapshot()).forEach { outbox.send(it) }
    }
  }

  private fun ticks(): Flow<Unit> =
    flow {
      while (true) {
        delay(tick)
        emit(Unit)
      }
    }

  // Sends the answer to [request], then gives back its place among the [replies] waiting for the stream.
  private suspend fun answer(
    request: ScrapeNowRequest,
    outbox: SendChannel<DashboardUpdate>,
    replies: Semaphore,
  ) {
    try {
      outbox.send(reply(request))
    } finally {
      replies.release()
    }
  }

  // The answer to a Scrape now: the agent's result, a refusal while Scrape now is off, or the scrape's failure as one,
  // which leaves the relay up.
  private suspend fun reply(request: ScrapeNowRequest): DashboardUpdate {
    val result: ScrapeNowResult =
      runCatchingNonFatal {
        // The address is the proxy's to give; cut and escaped, as the agent logs it.
        scrapeNow?.scrape(request.path, AgentValues.shownValue(request.client))
          ?: Refused(HttpStatusCode.NotFound, SCRAPE_NOW_OFF)
      }.getOrElse { Refused(HttpStatusCode.InternalServerError, ShownFailure.of(it).message) }
    val answer =
      scrapeNowReply {
        requestId = request.requestId
        when (result) {
          is Done -> {
            summary = RelayCodec.summary(result.summary)
          }

          is Refused -> {
            refusedStatus = result.status.value
            refusedReason = result.reason
          }
        }
      }
    return RelayCodec.update(agentId()) { scrapeNow = answer }
  }

  // The updates in [outbox], after a keepalive at once, and a keepalive after keepalive() with none. Consumes [outbox],
  // so once the stream ends, what's left in it is dropped. An update that comes as a wait ends isn't lost (see
  // receiveCatchingWithin).
  private fun updates(outbox: ReceiveChannel<DashboardUpdate>): Flow<DashboardUpdate> =
    flow {
      outbox.consume {
        emit(keepaliveUpdate())
        while (true) {
          val next = outbox.receiveCatchingWithin(keepalive())
          emit(next?.getOrThrow() ?: keepaliveUpdate())
        }
      }
    }

  private fun keepaliveUpdate(): DashboardUpdate = RelayCodec.update(agentId()) { keepalive = true }

  companion object {
    private val logger = logger {}

    // How long after the relay's streams end the connection's end, if that ended them, is known: about a millisecond,
    // but longer on a busy host. Not as long as the retry pause, or a failure of the relay's soon before the connection
    // ends would go uncounted.
    private val CONNECTION_END_WAIT = 100.milliseconds

    // How often the activity feed's writes send changes at most, after the first, which sends at once, as the agent's
    // own page's pushes are spaced.
    private const val FEED_SPACING_MILLIS = 250L

    private const val SCRAPE_NOW_OFF = "Scrape now is off on this agent (agent.dashboard.scrapeNowEnabled)"

    // Four times the Scrape nows the proxy runs at once for an agent (ScrapeNowLimits.MAX_CONCURRENT), so its own never
    // meet it, even with some it gave up on still waiting for the stream.
    internal const val MAX_PENDING_REPLIES = 4 * ScrapeNowLimits.MAX_CONCURRENT
  }
}

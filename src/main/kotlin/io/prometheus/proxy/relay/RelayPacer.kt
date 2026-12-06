package io.prometheus.proxy.relay

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Paces an agent's dashboard update streams: [admit] lets [burst] messages through at once, and after them [perSecond]
 * a second, waiting for the rest, which holds the stream's next message unread, so gRPC's flow control slows the agent
 * rather than the proxy refusing it (December 4 audit, #2).
 *
 * Every message counts, each one costing the proxy a parse, a decode, and a lock: an honest agent sends a full state's
 * batches when a page opens, well under the burst, and then a change a few times a second at most, well under the rate,
 * so it never waits; a hostile one sending changes in a loop is held to the rate.
 *
 * Every update stream of an agent's connection shares its pacer (`AgentContext.relayPacer`), each stream's opening
 * counted as a message, so an agent closing its stream and opening another starts no new burst. A superseded stream
 * still reading and the stream that replaced it take turns: [admit] holds a lock while it waits.
 */
internal class RelayPacer(
  private val perSecond: Int = RelayLimits.UPDATES_PER_SECOND,
  private val burst: Int = RelayLimits.UPDATE_BURST,
  private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
  private val pause: suspend (Duration) -> Unit = { delay(it) },
) {
  init {
    require(perSecond > 0) { "perSecond must be positive: $perSecond" }
    require(burst > 0) { "burst must be positive: $burst" }
  }

  // Held by the admit that's taking a message, through its wait, so streams sharing the pacer take turns.
  private val turn = Mutex()

  // The messages that may pass now, at most burst, refilled at perSecond since filledAt. Guarded by turn.
  private var tokens = burst.toDouble()
  private var filledAt: ComparableTimeMark = timeSource.markNow()

  /** Returns once one more message may pass, at once while the agent's streams are under its rate. */
  suspend fun admit() {
    turn.withLock {
      refill()
      if (tokens < 1.0) {
        pause(((1.0 - tokens) / perSecond).seconds)
        refill()
      }
      tokens = (tokens - 1.0).coerceAtLeast(0.0)
    }
  }

  private fun refill() {
    val now = timeSource.markNow()
    val refilled = (now - filledAt).inWholeNanoseconds * perSecond / NANOS_PER_SECOND
    tokens = (tokens + refilled).coerceAtMost(burst.toDouble())
    filledAt = now
  }

  private companion object {
    const val NANOS_PER_SECOND = 1e9
  }
}

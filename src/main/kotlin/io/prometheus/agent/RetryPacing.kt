package io.prometheus.agent

import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * When a path the proxy refused the agent, or gave to another, may be tried again: [wait] is the current backoff, which
 * [RetryPacing.next] doubles, and [dueAt] is when it is up.
 */
internal data class RetryBackoff(
  val wait: Duration,
  val dueAt: TimeMark,
) {
  val isDue: Boolean get() = dueAt.hasPassedNow()

  // How long until it is up, zero once it is.
  val remaining: Duration get() = (-dueAt.elapsedNow()).coerceAtLeast(Duration.ZERO)
}

/**
 * Paces, on [timeSource], the tries for the paths the agent is refused, by a loop that ticks every [interval], with
 * waits of up to [maxWait]. Trying on every tick cost the proxy a round trip per refused path per interval for as long
 * as a conflict lasted. The price is that a conflict that clears is noticed up to the current wait later, but where the
 * proxy tells the agent that the path is free.
 */
internal class RetryPacing(
  private val timeSource: TimeSource,
  private val interval: Duration,
  private val maxWait: Duration,
) {
  /** Whether paths back off at all: with waits no longer than the interval between ticks, every tick is due. */
  val backsOff: Boolean get() = maxWait > interval

  /**
   * The backoff that follows [prior], null on a path's first refusal or to start its waits over. The first try waits
   * only for the loop's next tick; after that the wait starts at the interval and doubles with each refusal, and with
   * each try of a static path or reclaim that fails in transport.
   */
  fun next(prior: RetryBackoff?): RetryBackoff =
    after(if (prior == null) Duration.ZERO else minOf(maxOf(prior.wait * 2, interval), maxWait))

  /** The backoff of a path first tried an interval from now, not on the next tick. */
  fun afterInterval(): RetryBackoff = after(interval)

  private fun after(wait: Duration): RetryBackoff = RetryBackoff(wait, timeSource.markNow() + wait)
}

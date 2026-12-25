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
 * Paces the agent's tries for the paths it's refused, on [timeSource], with waits of up to [maxWait]. Trying on every
 * tick cost the proxy a round trip per refused path per interval for as long as a conflict lasted. A proxy that sends
 * path notices says when one has cleared; with an older one, the agent notices up to the current wait later.
 */
internal class RetryPacing(
  private val timeSource: TimeSource,
  private val maxWait: Duration,
) {
  /**
   * The backoff that follows [prior], null on a path's first refusal or to start its waits over. The first try waits
   * only for the next tick of the loop that retries the path; after that the wait starts at [base], that loop's
   * interval, and doubles with each refusal, and with each try of a static path or reclaim that fails in transport.
   */
  fun next(
    prior: RetryBackoff?,
    base: Duration,
  ): RetryBackoff = after(if (prior == null) Duration.ZERO else minOf(maxOf(prior.wait * 2, base), maxWait))

  /** A backoff of [wait] from now. */
  fun after(wait: Duration): RetryBackoff = RetryBackoff(wait, timeSource.markNow() + wait)

  /**
   * Whether the paths of a loop that ticks every [interval] back off at all: the loop waits a full interval after each
   * pass, so with waits no longer than that, every tick is due.
   */
  fun backsOff(interval: Duration): Boolean = maxWait > interval
}

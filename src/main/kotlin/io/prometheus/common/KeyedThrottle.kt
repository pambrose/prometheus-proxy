package io.prometheus.common

import io.github.oshai.kotlinlogging.KLogger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Lets something happen at most once every [interval] for each key, such as a WARN that a caller could otherwise cause
 * on every call it makes.
 *
 * A key passes when it has never passed, or last passed [interval] or more ago. A refused call doesn't restart its
 * key's interval, so a caller that keeps calling still passes once every [interval].
 *
 * Bounded however many keys it is asked about: it remembers when each key last passed in a map of at most [maxKeys],
 * ordered by when each was last asked about, and forgets the least recent once a new key would pass the cap. A key it
 * has forgotten passes again as a new one would, so the cap should exceed the keys expected within an [interval].
 *
 * Bounded however many keys pass, too: at most [maxPassesPerInterval] keys, all together, pass within one [interval],
 * so a caller who picks a fresh key for every call, such as a client rotating through IPv6 addresses, still passes only
 * that many times (December 4 audit, #12). A key refused for the cap passes later, once a new interval starts.
 *
 * Thread-safe. Every access takes the throttle's own monitor, which is a leaf: nothing else is called while it is held,
 * so a caller holding another lock may call [tryAcquire].
 *
 * @param interval how long after a key passes before it may pass again
 * @param maxKeys the most keys remembered at once
 * @param timeSource where the times come from; injectable so tests move time instead of sleeping
 * @param maxPassesPerInterval the most keys that pass within one interval, all together; unlimited by default
 */
internal class KeyedThrottle<K : Any>(
  private val interval: Duration,
  private val maxKeys: Int,
  private val timeSource: TimeSource = TimeSource.Monotonic,
  private val maxPassesPerInterval: Int = Int.MAX_VALUE,
) {
  init {
    require(interval.isPositive()) { "interval must be positive: $interval" }
    require(maxKeys > 0) { "maxKeys must be positive: $maxKeys" }
    require(maxPassesPerInterval > 0) { "maxPassesPerInterval must be positive: $maxPassesPerInterval" }
  }

  // When the interval maxPassesPerInterval counts within began, and how many keys have passed in it. Guarded by
  // lastPassed's monitor.
  private var windowStart: TimeMark? = null
  private var windowPasses = 0

  // When each key last passed. Access-ordered, so a key's every request, passed or refused, makes it the most recent,
  // and the eldest is the one asked about least recently. Guarded by its monitor.
  private val lastPassed =
    object : LinkedHashMap<K, TimeMark>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
      override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, TimeMark>) = size > maxKeys
    }

  /** How many keys it remembers, never more than maxKeys. */
  val size: Int get() = synchronized(lastPassed) { lastPassed.size }

  /** Whether [key] passes now: true, starting its interval again, when it has never passed or its interval is over. */
  fun tryAcquire(key: K): Boolean =
    synchronized(lastPassed) {
      val last = lastPassed[key]
      val keyWaits = last != null && last.elapsedNow() < interval
      if (keyWaits || (inWindow() && windowPasses >= maxPassesPerInterval))
        return false
      // One mark for both, so a pass reads the clock once
      val now = timeSource.markNow()
      if (!inWindow()) {
        windowStart = now
        windowPasses = 0
      }
      windowPasses++
      lastPassed[key] = now
      true
    }

  // Whether the interval maxPassesPerInterval counts within is still going. Called holding lastPassed's monitor.
  private fun inWindow(): Boolean = windowStart?.let { it.elapsedNow() < interval } == true

  companion object {
    private const val INITIAL_CAPACITY = 16
    private const val LOAD_FACTOR = 0.75f

    // How many keys a warnings throttle remembers, and how many lines it lets through a minute, all keys together
    private const val MAX_WARNED_KEYS = 1_000
    private const val MAX_WARNINGS_PER_MINUTE = 20

    /**
     * The throttle for a log line a caller can cause on every call it makes, with [warnThrottled]: each key once a
     * minute, and twenty keys a minute in all, so a caller who changes its key, its address or the path it names,
     * can't earn fresh lines (December 4 audit, #12).
     */
    fun <K : Any> forWarnings(timeSource: TimeSource = TimeSource.Monotonic): KeyedThrottle<K> =
      KeyedThrottle(1.minutes, MAX_WARNED_KEYS, timeSource, MAX_WARNINGS_PER_MINUTE)
  }
}

/**
 * Logs [message] at WARN when [key] passes [throttle], and otherwise at DEBUG, for a line anyone who can reach a port
 * could have logged on every call they make (December 4 audit, #12). What it counts, such as a metric, it counts
 * whatever the throttle says.
 */
internal fun <K : Any> KLogger.warnThrottled(
  throttle: KeyedThrottle<K>,
  key: K,
  message: () -> String,
) {
  if (throttle.tryAcquire(key))
    warn(message)
  else
    debug(message)
}

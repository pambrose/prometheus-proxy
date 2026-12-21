package io.prometheus.common

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.Level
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
 * Bounded however many keys pass, too: at most [maxPassesPerInterval] keys, all together, pass in each window, which
 * opens at the first pass after the last window ended and ends at the first call an [interval] or more after it opened,
 * so a caller who picks a fresh key for every call, such as a client rotating through IPv6 addresses, still passes only
 * that many times a window (December 4 audit, #12). The windows are fixed, not sliding: one can end with its passes
 * just before its [interval] is up and the next open with as many at once, so up to twice [maxPassesPerInterval], less
 * one, pass within one [interval]; `specs/lean` proves both bounds. A key refused for the cap passes later, once a new
 * window opens. The first key the cap refuses in a window is told apart ([Admission.CAPPED]), so a caller can say the
 * rest go unsaid.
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

  // When the interval maxPassesPerInterval counts within began, how many keys have passed in it, and whether the cap
  // has refused one in it yet. Guarded by lastPassed's monitor.
  private var windowStart: TimeMark? = null
  private var windowPasses = 0
  private var windowCapped = false

  // When each key last passed. Access-ordered, so a key's every request, passed or refused, makes it the most recent,
  // and the eldest is the one asked about least recently. Guarded by its monitor.
  private val lastPassed =
    object : LinkedHashMap<K, TimeMark>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
      override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, TimeMark>) = size > maxKeys
    }

  /** How many keys it remembers, never more than maxKeys. */
  val size: Int get() = synchronized(lastPassed) { lastPassed.size }

  /** Whether [key] passes now: true, starting its interval again, when it has never passed or its interval is over. */
  fun tryAcquire(key: K): Boolean = admit(key) == Admission.PASSED

  /** Whether [key] passes now, as [tryAcquire] says, and when it doesn't, whether the cap refused it first. */
  fun admit(key: K): Admission =
    synchronized(lastPassed) {
      if (windowStart?.let { it.elapsedNow() >= interval } == true) {
        windowStart = null
        windowPasses = 0
        windowCapped = false
      }
      val last = lastPassed[key]
      when {
        last != null && last.elapsedNow() < interval -> {
          Admission.REFUSED
        }

        windowPasses < maxPassesPerInterval -> {
          // One mark for both, so a pass reads the clock once
          val now = timeSource.markNow()
          if (windowPasses++ == 0) windowStart = now
          lastPassed[key] = now
          Admission.PASSED
        }

        windowCapped -> {
          Admission.REFUSED
        }

        else -> {
          Admission.CAPPED.also { windowCapped = true }
        }
      }
    }

  /**
   * Forgets [key], so it passes at once, as a key never asked about does: for a caller whose pass came to nothing,
   * which then starts no interval. The pass still counts against maxPassesPerInterval.
   */
  fun forget(key: K) {
    synchronized(lastPassed) { lastPassed.remove(key) }
  }

  /** What [admit] says of a key. */
  enum class Admission {
    /** It passes. */
    PASSED,

    /** It doesn't: its own interval isn't over, or the cap refused another before it in this interval. */
    REFUSED,

    /** It doesn't, as the first key the cap refused in this interval. */
    CAPPED,
  }

  companion object {
    private const val INITIAL_CAPACITY = 16
    private const val LOAD_FACTOR = 0.75f

    // How many keys a warnings throttle remembers, and how many lines it lets through a minute, all keys together
    private const val MAX_WARNED_KEYS = 1_000
    private const val MAX_WARNINGS_PER_MINUTE = 20

    /**
     * The throttle for a log line a caller can cause on every call it makes, with [warnThrottled]: each key once a
     * minute, and twenty keys in all a window of a minute, 39 at most within any one minute, so a caller who changes
     * its key, its address or the path it names, can't earn fresh lines (December 4 audit, #12).
     */
    fun <K : Any> forWarnings(timeSource: TimeSource = TimeSource.Monotonic): KeyedThrottle<K> =
      KeyedThrottle(1.minutes, MAX_WARNED_KEYS, timeSource, MAX_WARNINGS_PER_MINUTE)
  }
}

/**
 * Logs [message] at [level], WARN unless given, when [key] passes [throttle], and otherwise at DEBUG, for a line anyone
 * who can reach a port could have logged on every call they make (December 4 audit, #12). The first line the
 * throttle's cap refuses in an interval is logged at [level] too, saying that more such lines go to DEBUG, so a flood
 * can't hide another caller's lines unsaid. What it counts, such as a metric, it counts whatever the throttle says.
 */
internal fun <K : Any> KLogger.warnThrottled(
  throttle: KeyedThrottle<K>,
  key: K,
  level: Level = Level.WARN,
  message: () -> String,
) {
  when (throttle.admit(key)) {
    KeyedThrottle.Admission.PASSED -> at(level) { this.message = message() }
    KeyedThrottle.Admission.CAPPED -> at(level) { this.message = "${message()} $CAPPED_NOTE" }
    KeyedThrottle.Admission.REFUSED -> debug(message)
  }
}

// What warnThrottled adds to the first line a throttle's cap refuses in an interval.
private const val CAPPED_NOTE = "(more such lines than the log takes this minute: the rest go to DEBUG)"

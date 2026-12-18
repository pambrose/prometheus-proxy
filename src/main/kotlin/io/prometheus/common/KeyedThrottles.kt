package io.prometheus.common

import java.util.EnumMap
import kotlin.reflect.KClass
import kotlin.time.TimeSource

/**
 * A [KeyedThrottle] for each kind of line an owner throttles, the entries of its enum [E], so a new kind is an entry,
 * whose KDoc says what its key is, rather than another throttle field. Each kind's throttle is its own, its keys and
 * its cap apart from every other kind's, so a flood of one kind can't use up the lines another's get.
 *
 * Thread-safe: the map is filled as it's built and never changed, and each throttle takes only its own monitor.
 *
 * @param kinds the enum whose every entry gets a [KeyedThrottle.forWarnings] throttle, for [warnThrottled]
 * @param timeSource the throttles' clock, a test's in place of the monotonic one
 */
internal class KeyedThrottles<E : Enum<E>>(
  kinds: KClass<E>,
  timeSource: TimeSource = TimeSource.Monotonic,
) {
  private val throttles =
    EnumMap<E, KeyedThrottle<String>>(kinds.java).apply {
      kinds.java.enumConstants.forEach { put(it, KeyedThrottle.forWarnings(timeSource)) }
    }

  /** [kind]'s throttle. */
  operator fun get(kind: E): KeyedThrottle<String> = throttles.getValue(kind)
}

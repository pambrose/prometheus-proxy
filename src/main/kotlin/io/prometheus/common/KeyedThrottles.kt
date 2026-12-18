package io.prometheus.common

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.Level
import java.util.EnumMap
import kotlin.reflect.KClass

/**
 * A [KeyedThrottle] for each kind of line an owner throttles, the entries of its enum [E], so a new kind is an entry,
 * whose KDoc says what its key is, rather than another throttle field. Each kind's throttle is its own, its keys and
 * its cap apart from every other kind's, so a flood of one kind can't use up the lines another's get.
 *
 * Thread-safe: the map is filled as it's built and never changed, and each throttle takes only its own monitor.
 *
 * @param kinds the enum whose every entry gets a throttle
 * @param throttleOf the throttle for each kind: [KeyedThrottle.forWarnings]'s, for [warnThrottled], unless given
 */
internal class KeyedThrottles<E : Enum<E>>(
  kinds: KClass<E>,
  throttleOf: (E) -> KeyedThrottle<String> = { KeyedThrottle.forWarnings() },
) {
  private val throttles =
    EnumMap<E, KeyedThrottle<String>>(kinds.java).apply { kinds.java.enumConstants.forEach { put(it, throttleOf(it)) } }

  /** [kind]'s throttle. */
  operator fun get(kind: E): KeyedThrottle<String> = throttles.getValue(kind)
}

/**
 * Logs [message] as [warnThrottled] does with [kind]'s throttle in [throttles]: at [level], WARN unless given, when
 * [key] passes it, and otherwise at DEBUG.
 */
internal fun <E : Enum<E>> KLogger.warnThrottled(
  throttles: KeyedThrottles<E>,
  kind: E,
  key: String,
  level: Level = Level.WARN,
  message: () -> String,
) = warnThrottled(throttles[kind], key, level, message)

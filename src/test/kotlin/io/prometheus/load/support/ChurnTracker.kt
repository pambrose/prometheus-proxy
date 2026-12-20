@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

/**
 * When each agent the churn soak restarts is down: from just before its restart is sent until its paths are served
 * again. A scrape of an agent's path whose time in flight overlaps one of those windows was taken by the churn, and is
 * counted apart from the rest, which must keep to the SLOs throughout. Times are `System.nanoTime()` values.
 */
class ChurnTracker {
  private class Window(
    val start: Long,
    var end: Long? = null,
  )

  private val windows = mutableMapOf<Int, MutableList<Window>>()

  /** [agent] is going down at [now]. */
  @Synchronized
  fun down(
    agent: Int,
    now: Long = System.nanoTime(),
  ) {
    windows.getOrPut(agent) { mutableListOf() } += Window(now)
  }

  /** [agent] serves its paths again at [now]. */
  @Synchronized
  fun up(
    agent: Int,
    now: Long = System.nanoTime(),
  ) {
    windows[agent]?.lastOrNull { it.end == null }?.end = now
  }

  /** Whether a scrape of [agent]'s path, sent at [from] and ended at [to], overlapped one of its windows. */
  @Synchronized
  fun affected(
    agent: Int,
    from: Long,
    to: Long,
  ): Boolean = windows[agent]?.any { it.start <= to && (it.end ?: Long.MAX_VALUE) >= from } ?: false

  /** How many restarts were tracked. */
  val restarts: Int @Synchronized get() = windows.values.sumOf { it.size }
}

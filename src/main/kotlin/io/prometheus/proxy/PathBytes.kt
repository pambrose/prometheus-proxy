package io.prometheus.proxy

import io.github.oshai.kotlinlogging.KLogger
import io.prometheus.common.KeyedThrottle
import java.util.Locale
import kotlin.time.Duration.Companion.minutes

/**
 * The memory the proxy's paths hold, as [PathFootprint] estimates it, for each auth identity and for all of them,
 * against the path budgets: [maxPerIdentity], `proxy.internal.maxPathMBytesPerIdentity`, and [maxTotal],
 * `maxPathMBytes`. The path limits count paths, and a path's labels alone can take 18 KiB, so 20,000 paths of one agent
 * held more than the chart's whole heap (December 4 audit, #4).
 *
 * A registration is checked with [rejection] and then added with [add], under the path map's lock, by
 * [ProxyPathManager], whose `PathCounts` add and release each agent's. A metric series is added with [tryAdd] as a
 * scrape of its path first records it ([ProxyMetrics]), and refused once a budget is full: past it, a path's new series
 * aren't recorded, rather than the proxy holding more than its budgets allow, since an agent can have a scrape of each
 * of its paths end in each outcome there is. [release] gives either back.
 *
 * With one identity, the agents with no auth identity, or a per-identity budget no smaller than the whole, the whole is
 * the only budget checked and warned of. The proxy warns as an identity's paths, or all of them, reach 80% of a budget,
 * and again only once they've fallen below 70%, as for the path limits.
 *
 * Thread-safe: every call takes its own monitor, a leaf, so the path map's lock and a metric series' may be held around
 * it.
 *
 * @param maxTotal the most every path may hold together, in bytes
 * @param maxPerIdentity the most the paths of one identity may hold, in bytes
 * @param logger the path manager's, which the warnings go to
 */
internal class PathBytes(
  val maxTotal: Long,
  val maxPerIdentity: Long,
  private val logger: KLogger,
) {
  private val byIdentity = HashMap<String, Long>()
  private var total = 0L
  private val identitiesNearLimit = NearLimitWarnings<String>()
  private val totalNearLimit = NearLimitWarnings<Unit>()
  private val refusalWarnings = KeyedThrottle<String>(REFUSAL_WARNING_INTERVAL, MAX_REFUSAL_IDENTITIES)

  // Whether an identity's budget is checked at all: not when it is no smaller than the whole's.
  private val perIdentity = maxPerIdentity < maxTotal

  /** What every path holds. */
  val held: Long get() = synchronized(this) { total }

  /** What the paths of [identity] hold, empty for agents with no auth identity. */
  fun heldBy(identity: String): Long = synchronized(this) { byIdentity[identity] ?: 0L }

  /** What the paths of each identity hold, each identity with none left out. */
  fun snapshot(): Map<String, Long> = synchronized(this) { byIdentity.toMap() }

  /**
   * Why [bytes] more for the paths of [identity] would take them past [maxPerIdentity], or every path past [maxTotal],
   * when the same change gives back [identityFreed] of the identity's and [totalFreed] in all; or null when it fits.
   */
  fun rejection(
    identity: String,
    bytes: Long,
    identityFreed: Long = 0L,
    totalFreed: Long = 0L,
  ): String? =
    synchronized(this) {
      val identityHeld = byIdentity[identity] ?: 0L
      when {
        perIdentity && identityHeld - identityFreed + bytes > maxPerIdentity -> {
          "the paths of the agents ${PathCounts.identityDesc(identity)} hold ${shown(identityHeld)} of the " +
            "${shown(maxPerIdentity)} proxy.internal.maxPathMBytesPerIdentity allows"
        }

        total - totalFreed + bytes > maxTotal -> {
          "the proxy's paths hold ${shown(total)} of the ${shown(maxTotal)} proxy.internal.maxPathMBytes allows"
        }

        else -> {
          null
        }
      }
    }

  /** Adds [bytes] to what the paths of [identity] hold, as a registration [rejection] passed does. */
  fun add(
    identity: String,
    bytes: Long,
  ): Unit = synchronized(this) { change(identity, bytes) }

  /**
   * Adds [bytes] for the paths of [identity] if they fit both budgets, and returns whether they did; when they don't,
   * warns, at most once a minute for each identity, that [what] won't be kept.
   */
  fun tryAdd(
    identity: String,
    bytes: Long,
    what: () -> String,
  ): Boolean =
    synchronized(this) {
      val rejection = rejection(identity, bytes)
      if (rejection == null)
        change(identity, bytes)
      else if (refusalWarnings.tryAcquire(identity))
        logger.warn { "${what()} isn't recorded: $rejection" }
      rejection == null
    }

  /** Takes [bytes] off what the paths of [identity] hold. */
  fun release(
    identity: String,
    bytes: Long,
  ): Unit = synchronized(this) { change(identity, -bytes) }

  // Adds [delta] to [identity]'s bytes, which go once they reach 0, and to the total, and warns as either reaches 80%
  // of its budget. Callers MUST hold the monitor.
  private fun change(
    identity: String,
    delta: Long,
  ) {
    if (delta == 0L)
      return
    val identityHeld = (byIdentity[identity] ?: 0L) + delta
    if (identityHeld > 0) byIdentity[identity] = identityHeld else byIdentity.remove(identity)
    total += delta
    if (delta < 0) {
      identitiesNearLimit.fell(identity, identityHeld)
      totalNearLimit.fell(Unit, total)
      return
    }
    if (perIdentity && identitiesNearLimit.rose(identity, identityHeld, maxPerIdentity))
      logger.warn {
        "The paths of the agents ${PathCounts.identityDesc(identity)} hold ${shown(identityHeld)} of the " +
          "${shown(maxPerIdentity)} proxy.internal.maxPathMBytesPerIdentity allows"
      }
    if (totalNearLimit.rose(Unit, total, maxTotal))
      logger.warn {
        "The proxy's paths hold ${shown(total)} of the ${shown(maxTotal)} proxy.internal.maxPathMBytes allows"
      }
  }

  companion object {
    private const val BYTES_PER_KIB = 1024L
    private const val BYTES_PER_MIB = BYTES_PER_KIB * BYTES_PER_KIB

    // How often an identity's refused metric series are warned of, and how many identities the throttle remembers.
    private val REFUSAL_WARNING_INTERVAL = 1.minutes
    private const val MAX_REFUSAL_IDENTITIES = 1_000

    /**
     * The budgets, in bytes, the most every path may hold and the paths of one identity, from [totalMBytes] and
     * [identityMBytes], `maxPathMBytes` and `maxPathMBytesPerIdentity`, when positive. Otherwise, half of [maxHeap],
     * the JVM's max heap, for every path, so the budget fits whatever heap the proxy has, and for one identity, half
     * the whole when [identityCount] identities, two or more, can connect, so no one of them can fill it, and else the
     * whole, the one identity's that every agent shares.
     */
    fun budgets(
      totalMBytes: Int,
      identityMBytes: Int,
      identityCount: Int,
      maxHeap: Long,
    ): Pair<Long, Long> {
      val total = if (totalMBytes > 0) totalMBytes * BYTES_PER_MIB else maxHeap / 2
      val perIdentity =
        when {
          identityMBytes > 0 -> identityMBytes * BYTES_PER_MIB
          identityCount >= 2 -> total / 2
          else -> total
        }
      return total to perIdentity
    }

    /** [bytes] as the warnings and refusals give it: in bytes below a KiB, else in KiB or MiB, to one decimal place. */
    fun shown(bytes: Long): String =
      when {
        bytes < BYTES_PER_KIB -> "$bytes bytes"
        bytes < BYTES_PER_MIB -> String.format(Locale.ROOT, "%.1f KiB", bytes.toDouble() / BYTES_PER_KIB)
        else -> String.format(Locale.ROOT, "%.1f MiB", bytes.toDouble() / BYTES_PER_MIB)
      }
  }
}

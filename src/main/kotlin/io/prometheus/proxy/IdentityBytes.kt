package io.prometheus.proxy

import io.github.oshai.kotlinlogging.KLogger
import io.prometheus.common.KeyedThrottle
import io.prometheus.common.dashboard.DashboardPage
import kotlin.time.Duration.Companion.minutes

/**
 * The memory something the proxy keeps for its agents holds, for each auth identity's agents and for all of them,
 * against two budgets: [maxPerIdentity], one identity's, and [maxTotal], the whole. The base of [PathBytes], what the
 * paths hold, and [ResultBytes], what the results of the scrapes in flight hold, which differ in what they warn of.
 *
 * With one identity, the agents with no auth identity, or a per-identity budget no smaller than the whole, the whole is
 * the only budget checked. A refusal names the budget that is full and its setting, `proxy.internal.<setting>` for the
 * whole and `<setting>PerIdentity` for one identity's.
 *
 * Thread-safe: every call takes the object's monitor, a leaf, so a caller's own locks may be held around it.
 *
 * @param maxTotal the most everything counted may hold together, in bytes
 * @param maxPerIdentity the most what the agents of one identity have may hold, in bytes
 * @param logger the one the warnings go to
 * @param identityHolder what one identity's bytes are, as a refusal names them before "the agents of <identity>"
 * @param totalHolder what every identity's bytes are, as a refusal names them
 * @param setting the whole's setting, under `proxy.internal`
 */
internal open class IdentityBytes(
  val maxTotal: Long,
  val maxPerIdentity: Long,
  protected val logger: KLogger,
  private val identityHolder: String,
  private val totalHolder: String,
  private val setting: String,
) {
  private val byIdentity = HashMap<String, Long>()
  private val refusalWarnings = KeyedThrottle<String>(REFUSAL_WARNING_INTERVAL, MAX_REFUSAL_IDENTITIES)

  // Every identity's bytes. Callers MUST hold the monitor.
  protected var total = 0L
    private set

  // Whether an identity's budget is checked at all: not when it is no smaller than the whole's.
  protected val perIdentity = maxPerIdentity < maxTotal

  /** What everything counted holds. */
  val held: Long get() = synchronized(this) { total }

  /** What the agents of [identity] have holds, empty for agents with no auth identity. */
  fun heldBy(identity: String): Long = synchronized(this) { byIdentity[identity] ?: 0L }

  /** What each identity's agents have holds, each identity with none left out. */
  fun snapshot(): Map<String, Long> = synchronized(this) { byIdentity.toMap() }

  /** Takes [bytes] off what the agents of [identity] have holds. */
  fun release(
    identity: String,
    bytes: Long,
  ): Unit = synchronized(this) { change(identity, -bytes) }

  // Adds [bytes] for [identity] if they fit both budgets, and returns null; when they don't, adds nothing, warns, at
  // most once a minute for each identity, with [refused], the line's start, and the budget that is full, and returns
  // that budget. A caller refused each time builds its line only when it is logged.
  protected fun tryCharge(
    identity: String,
    bytes: Long,
    refused: () -> String,
  ): Budget? =
    synchronized(this) {
      fullBudget(identity, bytes, 0L, 0L).also { full ->
        // The throttle is asked only while the line would be logged, so a refusal with WARN off starts no interval.
        if (full == null)
          change(identity, bytes)
        else if (logger.isWarnEnabled() && refusalWarnings.tryAcquire(identity))
          logger.warn { "${refused()}: ${holds(full, identity)}" }
      }
    }

  // Adds [delta] to [identity]'s bytes, which go once they reach 0, and to the total. Callers MUST hold the monitor.
  protected fun change(
    identity: String,
    delta: Long,
  ) {
    if (delta == 0L)
      return
    val identityHeld = (byIdentity[identity] ?: 0L) + delta
    if (identityHeld > 0) byIdentity[identity] = identityHeld else byIdentity.remove(identity)
    total += delta
    changed(identity, identityHeld, delta)
  }

  // Called by change once [identity]'s bytes, now [identityHeld], and the total have changed by [delta], under the
  // monitor.
  protected open fun changed(
    identity: String,
    identityHeld: Long,
    delta: Long,
  ) = Unit

  // The budget [bytes] more for [identity] would go past, when the same change gives back [identityFreed] of the
  // identity's and [totalFreed] in all, or null when they fit. Callers MUST hold the monitor.
  protected fun fullBudget(
    identity: String,
    bytes: Long,
    identityFreed: Long,
    totalFreed: Long,
  ): Budget? =
    when {
      perIdentity && (byIdentity[identity] ?: 0L) - identityFreed + bytes > maxPerIdentity -> Budget.IDENTITY
      total - totalFreed + bytes > maxTotal -> Budget.TOTAL
      else -> null
    }

  // What [budget] bounds holds of it, [identity]'s for an identity's, for a refusal or a warning. Callers MUST hold the
  // monitor.
  protected fun holds(
    budget: Budget,
    identity: String,
  ): String =
    when (budget) {
      Budget.IDENTITY -> {
        "$identityHolder the agents ${PathCounts.identityDesc(identity)} hold ${shown(byIdentity[identity] ?: 0L)} " +
          "of the ${shown(maxPerIdentity)} proxy.internal.${setting}PerIdentity allows"
      }

      Budget.TOTAL -> {
        "$totalHolder hold ${shown(total)} of the ${shown(maxTotal)} proxy.internal.$setting allows"
      }
    }

  // What an agent is told when the whole's budget is full: its setting, without the figures [holds] gives, which count
  // every identity's (December 4 audit, #30). An identity's own budget it may be told in full.
  protected val totalFullToAgent = "$totalHolder hold all that proxy.internal.$setting allows"

  // The two budgets: one identity's, and the whole.
  protected enum class Budget { IDENTITY, TOTAL }

  /** A pair of budgets, in bytes: the whole's, [total], and one identity's, [perIdentity]. */
  data class Budgets(
    val total: Long,
    val perIdentity: Long,
  )

  companion object {
    private const val BYTES_PER_MIB = 1024L * 1024L

    // How often an identity's refusals are warned of, and how many identities the throttle remembers: only a
    // configured identity, or the empty one agents share with agent auth off, has agents, so in practice none.
    private val REFUSAL_WARNING_INTERVAL = 1.minutes
    private const val MAX_REFUSAL_IDENTITIES = 1_000

    /**
     * The budgets, in bytes, the whole and one identity's, from [totalMBytes] and [identityMBytes], the settings, when
     * positive. Otherwise, [maxHeap], the JVM's max heap, over [heapShare], for the whole, so the budget fits whatever
     * heap the proxy has, and [share] of it for one identity.
     */
    fun budgets(
      totalMBytes: Int,
      identityMBytes: Int,
      identityCount: Int,
      maxHeap: Long,
      heapShare: Int,
    ): Budgets {
      val total = if (totalMBytes > 0) totalMBytes * BYTES_PER_MIB else maxHeap / heapShare
      val perIdentity = if (identityMBytes > 0) identityMBytes * BYTES_PER_MIB else share(total, identityCount)
      return Budgets(total, perIdentity)
    }

    /**
     * One identity's part of [whole] when its setting is 0: half when [identityCount] identities, two or more, can
     * connect, so no one of them can take all of it, and else all of it, the one identity's that every agent shares.
     */
    fun share(
      whole: Long,
      identityCount: Int,
    ): Long = if (identityCount >= 2) whole / 2 else whole

    /** [bytes] as the warnings and refusals give it, as the dashboards give a size. */
    fun shown(bytes: Long): String = DashboardPage.size(bytes)
  }
}

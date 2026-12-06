package io.prometheus.common.dashboard

import com.google.common.net.InetAddresses
import java.net.Inet6Address
import java.net.InetAddress
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The dashboard's limit on wrong logins, so a guesser can't try passwords in parallel: at most [perAddress] within
 * [window] from one address, and [overall] from every address together. Past the address's limit, every login from it
 * is refused, the right password included, until the oldest of its wrong logins is [window] old; past the overall one,
 * every login from an address that hasn't logged in rightly within [knownFor] is, so a guesser spreading over many
 * addresses can't lock out the users who logged in before, nor the scripts whose Basic login is right on every request.
 *
 * An address is the one [DashboardServer.clientAddress] gives, and an IPv6 address is counted by its /64, which one
 * client can hold whole ([keyOf]). Behind a reverse proxy that isn't listed in `trustedProxies`, every login comes from
 * the proxy's address, so the per-address limit is everyone's, and during an attack it refuses the real users' logins
 * too, for at most [window]: the price of refusing the guesser's.
 *
 * Bounded however many addresses it sees: it remembers the wrong logins of at most [maxAddresses], and as many that
 * logged in rightly, the one it heard from least recently going first. Thread-safe: every access takes its monitor,
 * which is a leaf.
 *
 * @param timeSource where the times come from; injectable so tests move time instead of sleeping
 */
internal class LoginLimiter(
  private val perAddress: Int,
  private val overall: Int,
  private val window: Duration = 1.minutes,
  private val knownFor: Duration = DashboardSessions.MAX_AGE_SECS.seconds,
  private val maxAddresses: Int = MAX_ADDRESSES,
  private val timeSource: TimeSource = TimeSource.Monotonic,
) {
  // Each address's latest wrong logins, at most perAddress, oldest first, by its key. Guarded by this.
  private val byAddress = recentlyUsed<ArrayDeque<TimeMark>>()

  // When each address last logged in rightly, by its key. Guarded by this.
  private val known = recentlyUsed<TimeMark>()

  // Every address's latest wrong logins, at most overall, oldest first. Guarded by this.
  private val all = ArrayDeque<TimeMark>()

  // A map of at most maxAddresses keys, access-ordered, so the eldest, which goes first, is the one heard from least
  // recently.
  private fun <T> recentlyUsed() =
    object : LinkedHashMap<String, T>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
      override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, T>) = size > maxAddresses
    }

  /** Whether a login from [address] is refused now, before its password is looked at. */
  @Synchronized
  fun isBlocked(address: String): Boolean {
    val key = keyOf(address)
    val addressFull = byAddress[key]?.let { isFull(it, perAddress) } == true
    return addressFull || (isFull(all, overall) && !isKnown(key))
  }

  /** Records a wrong login from [address]. True when it's the one that reaches a limit, so the refusing begins. */
  @Synchronized
  fun recordFailure(address: String): Boolean {
    val now = timeSource.markNow()
    val reachedOverall = add(all, now, overall)
    val reachedAddress = add(byAddress.getOrPut(keyOf(address)) { ArrayDeque() }, now, perAddress)
    return reachedOverall || reachedAddress
  }

  /** Records a right login from [address], which the overall limit then lets through for [knownFor]. */
  @Synchronized
  fun recordSuccess(address: String) {
    known[keyOf(address)] = timeSource.markNow()
  }

  // Whether the address of [key] logged in rightly within knownFor.
  private fun isKnown(key: String): Boolean {
    val since = known[key] ?: return false
    if (since.elapsedNow() < knownFor)
      return true
    known.remove(key)
    return false
  }

  // Whether [marks], once those older than the window are dropped, has [limit] of them.
  private fun isFull(
    marks: ArrayDeque<TimeMark>,
    limit: Int,
  ): Boolean {
    while (marks.isNotEmpty() && marks.first().elapsedNow() >= window) {
      marks.removeFirst()
    }
    return marks.size >= limit
  }

  // Adds [now] to [marks], keeping the latest [limit]; true when that makes it full.
  private fun add(
    marks: ArrayDeque<TimeMark>,
    now: TimeMark,
    limit: Int,
  ): Boolean {
    val wasFull = isFull(marks, limit)
    marks.addLast(now)
    while (marks.size > limit) {
      marks.removeFirst()
    }
    return !wasFull && marks.size >= limit
  }

  companion object {
    private const val MAX_ADDRESSES = 1_000
    private const val INITIAL_CAPACITY = 16
    private const val LOAD_FACTOR = 0.75f

    // The bytes of an IPv6 address that name its /64.
    private const val IPV6_NETWORK_BYTES = 8

    /**
     * What [address] is counted by: an IPv6 address's /64, which a single client is commonly given whole and can take
     * a fresh address from at will, so counted by the address one client had every guess it liked; anything else as it
     * is, an IPv4 address or text that isn't an IP address.
     */
    internal fun keyOf(address: String): String {
      val parsed = runCatching { InetAddresses.forString(address) }.getOrNull() as? Inet6Address ?: return address
      val network = parsed.address.copyOf().apply { fill(0, IPV6_NETWORK_BYTES, size) }
      return "${InetAddresses.toAddrString(InetAddress.getByAddress(network))}/64"
    }
  }
}

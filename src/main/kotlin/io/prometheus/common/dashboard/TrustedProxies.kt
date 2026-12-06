package io.prometheus.common.dashboard

import com.google.common.net.HostAndPort
import com.google.common.net.InetAddresses
import io.ktor.http.HttpHeaders
import io.ktor.server.plugins.origin
import io.ktor.server.request.ApplicationRequest
import java.net.Inet6Address
import java.net.InetAddress

/**
 * The reverse proxies whose `X-Forwarded-For` a dashboard believes, from `<role>.dashboard.trustedProxies`, and how it
 * decides the client's address that [DashboardServer.clientAddress] gives.
 *
 * Behind a reverse proxy, the TCP peer is the proxy. When the peer is one listed, the client is the rightmost
 * `X-Forwarded-For` entry that isn't one listed too, since each proxy in a chain appends the address it heard from and
 * what's to the left of that is the client's own text; when every entry is listed, it's the leftmost, the farthest hop.
 * Otherwise the peer is the client: a peer not listed, so a client can't choose its own address by sending the header,
 * a request without the header, or one with an entry that isn't an IP address before the client is found. An address
 * read from the header is given in its canonical form ([InetAddresses.toAddrString]): an address Guava parsed, with an
 * IPv6 scope only of an interface the host has, so nothing the client wrote reaches a log line as it wrote it.
 *
 * A listed range should hold reverse proxies alone: a client whose own address is in one is skipped as a proxy, and the
 * address it wrote to the left of its own is taken, so it can choose it.
 *
 * Only `X-Forwarded-For` is read, never `Forwarded` (RFC 7239): a reverse proxy that appends to one passes a client's
 * own copy of the other on untouched, so believing both would let a client choose its address after all. Nor is Ktor's
 * `XForwardedHeaders` plugin used, which believes the header from any peer.
 *
 * @param entries the setting's entries, as listed, for the startup log and the Settings view
 */
internal class TrustedProxies private constructor(
  val entries: List<String>,
  private val ranges: List<AddressRange>,
) {
  /** The address of [request]'s client; the peer's, without reading the header, while no proxy is listed. */
  fun clientAddress(request: ApplicationRequest): String {
    val peer = request.origin.remoteAddress
    return if (ranges.isEmpty())
      peer
    else
      clientAddress(peer, request.headers.getAll(HttpHeaders.XForwardedFor).orEmpty())
  }

  /** The client's address, for a request from [peer] with the `X-Forwarded-For` lines [forwardedFor], in order. */
  fun clientAddress(
    peer: String,
    forwardedFor: List<String>,
  ): String =
    if (isTrusted(peer))
      forwardedClient(forwardedFor)?.let(InetAddresses::toAddrString) ?: peer
    else
      peer

  // The client [forwardedFor] names, from the right, or null when it names none: it has no entry, or one that isn't an
  // IP address before the client.
  private fun forwardedClient(forwardedFor: List<String>): InetAddress? {
    var client: InetAddress? = null
    for (hop in forwardedFor.flatMap { it.split(',') }.asReversed()) {
      client = addressOf(hop.trim()) ?: return null
      if (!isTrusted(client))
        break
    }
    return client
  }

  /** Whether [address], an IP address as text, is one of the listed proxies'; false for text that isn't one. */
  fun isTrusted(address: String): Boolean = parsed(address)?.let(::isTrusted) == true

  private fun isTrusted(address: InetAddress) = ranges.any { it.contains(address) }

  /** The addresses whose first [prefixLength] bits are [network]'s, whose other bits are clear. */
  private class AddressRange(
    private val network: ByteArray,
    private val prefixLength: Int,
  ) {
    fun contains(address: InetAddress): Boolean {
      val bytes = address.address
      return bytes.size == network.size && masked(bytes, prefixLength).contentEquals(network)
    }
  }

  companion object {
    /** No proxy listed, the default: every client is its TCP peer. */
    val NONE = TrustedProxies([], [])

    private const val MAX_PREFIX_DIGITS = 3
    private const val BYTE_MASK = 0xFF

    // The prefix of an IPv6 address a single client is commonly given whole.
    private const val IPV6_CLIENT_PREFIX = 64

    /**
     * What a per-address limit counts [address], a client's, by: an IPv6 address's /64, which a single client is
     * commonly given whole and can take a fresh address from at will, so counted by the address one client had every
     * guess it liked; anything else as it is, an IPv4 address or text that isn't an IP address.
     */
    fun clientKey(address: String): String {
      val parsed = parsed(address) as? Inet6Address ?: return address
      val network = InetAddress.getByAddress(masked(parsed.address, IPV6_CLIENT_PREFIX))
      return "${InetAddresses.toAddrString(network)}/$IPV6_CLIENT_PREFIX"
    }

    /**
     * The proxies [entries] lists, each an IP address or a CIDR range. Throws an [IllegalArgumentException] naming
     * [setting] and the entry for one that isn't, one with bits set past its prefix, as a typo would have, or one that
     * holds every address, which would let any client choose its own.
     */
    fun parse(
      setting: String,
      entries: List<String>,
    ): TrustedProxies = TrustedProxies(entries, entries.map { rangeOf(setting, it) })

    private fun rangeOf(
      setting: String,
      entry: String,
    ): AddressRange {
      val described = "$setting entry '$entry'"
      val prefix = if ('/' in entry) entry.substringAfter('/') else null
      val network = parsed(entry.substringBefore('/'))?.address
      require(network != null && (prefix == null || prefix.isPrefixLength())) {
        "$described isn't an IP address or a CIDR range, such as 10.0.0.5 or 10.1.0.0/16"
      }
      val bits = network.size * Byte.SIZE_BITS
      val prefixLength = prefix?.toInt() ?: bits
      require(prefixLength <= bits) { "$described has a prefix longer than $bits bits" }
      require(prefixLength > 0) {
        "$described trusts every address, which lets any client choose its own; list the reverse proxies"
      }
      val masked = masked(network, prefixLength)
      require(masked.contentEquals(network)) {
        val meant = InetAddresses.toAddrString(InetAddress.getByAddress(masked))
        "$described has bits set past its prefix; did you mean $meant/$prefixLength?"
      }
      return AddressRange(network, prefixLength)
    }

    // One to three digits, and nothing else: a sign or a space isn't a prefix length.
    private fun String.isPrefixLength() = length in 1..MAX_PREFIX_DIGITS && all { it in '0'..'9' }

    // A copy of [bytes], an address's, with every bit past the first [prefixLength] cleared.
    private fun masked(
      bytes: ByteArray,
      prefixLength: Int,
    ): ByteArray =
      ByteArray(bytes.size) { index ->
        val kept = (prefixLength - index * Byte.SIZE_BITS).coerceIn(0, Byte.SIZE_BITS)
        (bytes[index].toInt() and (BYTE_MASK shl (Byte.SIZE_BITS - kept))).toByte()
      }

    // [text] as an IP address, or null when it isn't one. Never a name lookup.
    private fun parsed(text: String): InetAddress? = runCatching { InetAddresses.forString(text) }.getOrNull()

    // An X-Forwarded-For entry's address, with or without a port, an IPv6 address in brackets or bare, or null for an
    // entry that isn't an IP address.
    private fun addressOf(hop: String): InetAddress? =
      runCatching { HostAndPort.fromString(hop).host }.getOrNull()?.let(::parsed)
  }
}

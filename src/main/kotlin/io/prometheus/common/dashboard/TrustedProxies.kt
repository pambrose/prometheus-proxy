/*
 * Copyright © 2026 Paul Ambrose
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.prometheus.common.dashboard

import com.google.common.net.HostAndPort
import com.google.common.net.InetAddresses
import io.ktor.server.plugins.origin
import io.ktor.server.request.ApplicationRequest
import java.net.InetAddress

/**
 * The reverse proxies whose `X-Forwarded-For` a dashboard believes, from `<role>.dashboard.trustedProxies`, and the one
 * place a dashboard decides a client's address ([clientAddress]): the limit on wrong logins, its warnings, the throttle
 * on notices of a refused Origin or Host, and Scrape now's record all read it, so they can't disagree.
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
    return if (ranges.isEmpty()) peer else clientAddress(peer, request.headers.getAll(X_FORWARDED_FOR).orEmpty())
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

  /** An address and the leading bits of it that a range's addresses share. */
  private class AddressRange(
    network: InetAddress,
    private val prefixLength: Int,
  ) {
    private val bytes = network.address

    fun contains(address: InetAddress): Boolean {
      val other = address.address
      return other.size == bytes.size && (0 until prefixLength).all { bit(other, it) == bit(bytes, it) }
    }
  }

  companion object {
    /** The header a reverse proxy appends the address it heard from to. */
    const val X_FORWARDED_FOR = "X-Forwarded-For"

    /** No proxy listed, the default: every client is its TCP peer. */
    val NONE = TrustedProxies(emptyList(), emptyList())

    private const val MAX_PREFIX_DIGITS = 3
    private const val BYTE_MASK = 0xFF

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
      val address = entry.substringBefore('/')
      val prefix = entry.substringAfter('/', missingDelimiterValue = "")
      val network = parsed(address)
      require(network != null && (prefix.isPrefixLength() || '/' !in entry)) {
        "$described isn't an IP address or a CIDR range, such as 10.0.0.5 or 10.1.0.0/16"
      }
      val bits = network.address.size * Byte.SIZE_BITS
      val prefixLength = if ('/' in entry) prefix.toInt() else bits
      require(prefixLength <= bits) { "$described has a prefix longer than $bits bits" }
      require(prefixLength > 0) {
        "$described trusts every address, which lets any client choose its own; list the reverse proxies"
      }
      val masked = masked(network, prefixLength)
      require(masked == network) {
        "$described has bits set past its prefix; did you mean ${InetAddresses.toAddrString(masked)}/$prefixLength?"
      }
      return AddressRange(network, prefixLength)
    }

    // One to three digits, and nothing else: a sign or a space isn't a prefix length.
    private fun String.isPrefixLength() = length in 1..MAX_PREFIX_DIGITS && all { it in '0'..'9' }

    // [network] with every bit past the first [prefixLength] cleared.
    private fun masked(
      network: InetAddress,
      prefixLength: Int,
    ): InetAddress {
      val bytes = network.address
      for (index in bytes.indices) {
        val kept = (prefixLength - index * Byte.SIZE_BITS).coerceIn(0, Byte.SIZE_BITS)
        bytes[index] = (bytes[index].toInt() and (BYTE_MASK shl (Byte.SIZE_BITS - kept))).toByte()
      }
      return InetAddress.getByAddress(bytes)
    }

    // Bit [index] of [bytes], counting from the most significant bit of the first byte.
    private fun bit(
      bytes: ByteArray,
      index: Int,
    ) = (bytes[index / Byte.SIZE_BITS].toInt() shr (Byte.SIZE_BITS - 1 - index % Byte.SIZE_BITS)) and 1

    // [text] as an IP address, or null when it isn't one. Never a name lookup.
    private fun parsed(text: String): InetAddress? = runCatching { InetAddresses.forString(text) }.getOrNull()

    // An X-Forwarded-For entry's address, with or without a port, an IPv6 address in brackets or bare, or null for an
    // entry that isn't an IP address.
    private fun addressOf(hop: String): InetAddress? =
      runCatching { HostAndPort.fromString(hop).host }.getOrNull()?.let(::parsed)
  }
}

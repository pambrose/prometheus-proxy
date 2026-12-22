package io.prometheus.agent

import com.google.common.net.InetAddresses
import io.prometheus.common.Utils.HostPort
import io.prometheus.common.Utils.parseHostPort
import java.net.InetAddress

/**
 * The hosts `NO_PROXY` lists, which the agent dials directly rather than through `HTTPS_PROXY`'s proxy, read as Go's
 * programs read it, so one value means the same to the agent and to the tools beside it.
 *
 * Its entries are separated by commas or spaces: `example.com` covers that host and its subdomains, `.example.com` and
 * `*.example.com` its subdomains alone, an IP address or a CIDR range the addresses it holds, and `*` everything. One
 * that ends in a port covers that port alone, and one that can't be read covers nothing. No name is looked up, so a
 * range covers only a host given as an address. This machine, `localhost` and the loopback addresses, is always
 * covered.
 */
internal class NoProxy(
  list: String,
) {
  private val entries =
    list
      .split(',', ' ', '\t')
      .filter { it.isNotEmpty() }
      .mapNotNull { runCatching { parseHostPort(it.lowercase(), ANY_PORT) }.getOrNull() }

  /** Whether [endpoint] is dialed directly. */
  fun covers(endpoint: HostPort): Boolean {
    val host = endpoint.host.lowercase().removeSuffix(".")
    val address = addressOf(host)
    return host == LOCALHOST ||
      address?.isLoopbackAddress == true ||
      entries.any { (it.port == ANY_PORT || it.port == endpoint.port) && covers(it.host, host, address) }
  }

  // Whether [entry] covers [host], whose [address] is null when it's a name.
  private fun covers(
    entry: String,
    host: String,
    address: InetAddress?,
  ): Boolean {
    val suffix = entry.removePrefix("*")
    return when {
      entry == "*" -> true
      '/' in entry -> address != null && inRange(address, entry)
      address != null -> address == addressOf(entry)
      suffix.startsWith('.') -> host.endsWith(suffix)
      else -> host == suffix || host.endsWith(".$suffix")
    }
  }

  // Whether [address] has the first bits [range], a CIDR range, gives; false for text that isn't one.
  private fun inRange(
    address: InetAddress,
    range: String,
  ): Boolean {
    val network = addressOf(range.substringBefore('/'))?.address
    val prefix = range.substringAfter('/').toIntOrNull()
    val bytes = address.address
    return network != null &&
      prefix != null &&
      network.size == bytes.size &&
      prefix in 0..bytes.size * Byte.SIZE_BITS &&
      (0..<prefix).all { bitOf(bytes, it) == bitOf(network, it) }
  }

  private fun bitOf(
    bytes: ByteArray,
    index: Int,
  ): Int = (bytes[index / Byte.SIZE_BITS].toInt() shr (Byte.SIZE_BITS - 1 - index % Byte.SIZE_BITS)) and 1

  // [text] as an IP address, or null when it isn't one. Never a name lookup.
  private fun addressOf(text: String): InetAddress? =
    if (InetAddresses.isInetAddress(text)) InetAddresses.forString(text) else null

  private companion object {
    private const val LOCALHOST = "localhost"

    // What parseHostPort gives an entry with no port; no endpoint is dialed on it.
    private const val ANY_PORT = 0
  }
}

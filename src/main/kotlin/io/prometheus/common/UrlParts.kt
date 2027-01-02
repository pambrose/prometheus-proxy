package io.prometheus.common

import com.google.common.net.InetAddresses
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder

/**
 * The user name and password of [userInfo], a URL's, each percent-decoded, split at the first ':', the password empty
 * for user info with none. Null for a URL with no user info. A '+' stays one, as a URL's user info doesn't encode a
 * space as one. Throws an [IllegalArgumentException], which may quote part of it, for a '%' that encodes nothing.
 */
internal fun credentialsIn(userInfo: String?): Pair<String, String>? =
  userInfo
    ?.takeIf { it.isNotEmpty() }
    ?.let { decoded(it.substringBefore(':')) to decoded(it.substringAfter(':', "")) }

private fun decoded(part: String): String = URLDecoder.decode(part.replace("+", "%2B"), Charsets.UTF_8)

/** [text] as an IP address, or null when it isn't one. Never a name lookup. */
internal fun ipAddressOf(text: String): InetAddress? = runCatching { InetAddresses.forString(text) }.getOrNull()

/** [text] as an IP address, as [ipAddressOf] has it, without an IPv6 one's zone (`fe80::1%eth0`), its machine's own. */
internal fun ipAddressWithoutZone(text: String): InetAddress? = ipAddressOf(text.substringBefore('%'))

/**
 * Whether [host], a name, or an IP address, an IPv6 one without its brackets, can be a URL's, as [URI] has it. It takes
 * no name with an underscore, nor one whose last part starts with a digit but for an IPv4 address, and gRPC takes only
 * what it does.
 */
internal fun isUrlHost(host: String): Boolean = runCatching { URI(null, null, host, -1, null, null, null) }.isSuccess

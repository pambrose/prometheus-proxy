package io.prometheus.common

import io.prometheus.common.Utils.HostPort
import io.prometheus.common.Utils.REDACTED
import io.prometheus.common.Utils.parseHostPort
import io.prometheus.common.Utils.sanitizeUrl
import io.prometheus.common.Utils.stripScheme

/** How a message about a proxy's address that the agent refuses ends. */
internal const val NOT_AN_ENDPOINT = "isn't a host and port: write only those, such as proxy.example.com:443"

/** How one ends about an address whose host is no name or IP address the agent can dial. */
internal const val NOT_A_HOST =
  "has a host the agent can't dial: write a name of letters, digits, '.', '-', and '_', or a full IP address"

private val NAME = Regex("""[A-Za-z0-9_-]+(\.[A-Za-z0-9_-]+)*\.?""")

// A login in a text that quotes an address: a word up to its last "@", or, where brackets begin the word, as they do
// around an address with more than one colon, all they hold up to it, since a password can have a space in it. What
// follows an "@" counts as a word's start, for a password with a "]" in it. It takes time linear in the text, which a
// hostile agent can send.
private val LOGIN_IN_TEXT = Regex("""(?<![^\s@])(?:(\[)[^\[\]]*|\S*)@""")

/**
 * The proxy's address [entry] gives as `host[:port]`, with [defaultPort] when it has no port.
 *
 * A scheme is dropped, and so is a login, which ends at the last `@`: the agent uses neither. No message quotes the
 * login, nor anything a log line has to escape as it came.
 *
 * Anything else a URL has is refused. gRPC reads a `/`, `?`, or `#` as the end of the host, so for `proxy/` it dialed
 * port 443 with TLS, and 80 without, while the log named `proxy/:50051`.
 *
 * @throws IllegalArgumentException if [entry] isn't a host the agent can dial, with a port or without
 */
internal fun parseEndpoint(
  entry: String,
  defaultPort: Int,
): HostPort {
  val given = stripScheme(entry.trim()).trim()
  val address = given.substringAfterLast('@')
  val shown = AgentValues.escaped(shownEndpoint(entry))
  require(address.isNotEmpty()) { "Proxy endpoint '$shown' has no host" }
  val hasMore = given.any { it.isWhitespace() || it in "/?#\\" } || AgentValues.escaped(address) != address
  val endpoint = if (hasMore) null else parseHostPort(address, defaultPort)
  // A colon left in the host is an IPv6 address's, or else there's one too many
  require(endpoint != null && (':' !in endpoint.host || ipAddressOf(endpoint.host.substringBefore('%')) != null)) {
    "Proxy endpoint '$shown' $NOT_AN_ENDPOINT"
  }
  require(canBeDialed(endpoint.host)) { "Proxy endpoint '$shown' $NOT_A_HOST" }
  return endpoint
}

/**
 * [entry], a proxy's address as it was given, with whatever stands before its last `@`, but its scheme, masked, and the
 * values of a URL's query. Where that `@` may be in one of those, what follows it is masked too.
 */
internal fun shownEndpoint(entry: String): String {
  val address = stripScheme(entry)
  val at = address.lastIndexOf('@')
  val scheme = entry.removeSuffix(address)
  return when {
    at < 0 -> sanitizeUrl(entry)
    UrlLogin.isInQueryValue(address, at) -> "$scheme$REDACTED"
    else -> sanitizeUrl("$scheme$REDACTED${address.substring(at)}")
  }
}

/**
 * [entries], proxies' addresses as they were given, each as [shownEndpoint] shows it, for a setting's value. A comma in
 * a login splits it, so from the first entry that's no address, all up to the last with an `@` may be parts of one, and
 * are masked whole.
 */
internal fun shownEndpoints(entries: List<String>): List<String> {
  val last = entries.indexOfLast { '@' in it }
  val first = (0..<last).firstOrNull { runCatching { parseEndpoint(entries[it], 0) }.isFailure } ?: last
  return entries.mapIndexed { i, entry -> if (i in first..<last) REDACTED else shownEndpoint(entry) }
}

/** [spec], one or more proxies' addresses separated by commas, as the other [shownEndpoints] shows a list of them. */
internal fun shownEndpoints(spec: String): String = shownEndpoints(spec.split(',')).joinToString(",")

/** [text], what an agent reports of its proxies, such as why it can't connect to one, with a login in it masked. */
internal fun withoutEndpointLogins(text: String): String =
  if ('@' in text) LOGIN_IN_TEXT.replace(text) { "${it.groupValues[1]}$REDACTED@" } else text

// Whether the agent can dial [host]: one a URL can have, which is all gRPC takes, or another name that can resolve, as
// one Docker gives a service or a container can, with an underscore in it. Digits and dots alone are an address.
private fun canBeDialed(host: String): Boolean =
  isUrlHost(host) || (NAME.matches(host) && !host.all { it.isDigit() || it == '.' })

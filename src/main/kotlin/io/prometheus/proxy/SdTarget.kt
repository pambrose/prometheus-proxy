package io.prometheus.proxy

import java.net.URI

/**
 * Where Prometheus scrapes the paths that service discovery advertises, parsed from `sdTargetPrefix`.
 *
 * Prometheus takes each HTTP SD target as a scrape's `__address__`, which must be `host[:port]`: an address with a
 * `/` is refused, so a URL there -- the form the docs gave -- left Prometheus with no targets at all. A URL is
 * accepted still, and split into what Prometheus does take.
 *
 * @property address the target, `host[:port]`
 * @property scheme the `__scheme__` label, or null to leave the scheme to the scrape config
 * @property pathPrefix prepended to each path's `__metrics_path__`: empty, or a path without a trailing `/`, decoded,
 *   as Prometheus encodes `__metrics_path__` as it scrapes
 */
internal data class SdTarget(
  val address: String,
  val scheme: String?,
  val pathPrefix: String,
) {
  companion object {
    private val PORTS = 1..65535

    // A host name as the URI class takes it, a server's, but with '_' wherever it takes a letter or digit: labels
    // between dots, each starting and ending with a letter, digit, or '_', and an optional trailing dot.
    private const val LABEL = "[A-Za-z0-9_](?:[A-Za-z0-9_-]*[A-Za-z0-9_])?"
    private val HOST_NAME = Regex("""$LABEL(?:\.$LABEL)*\.?""")

    /**
     * Parses [value]: `host[:port]`, or an `http` or `https` URL whose host and port are the target.
     *
     * @throws IllegalArgumentException for anything else, naming `sdTargetPrefix`
     */
    fun parse(value: String): SdTarget {
      require(value.isNotBlank()) { "sdTargetPrefix is empty" }
      val prefix = value.trim()
      return if ("://" in prefix) parseUrl(prefix) else parseAddress(prefix)
    }

    private fun parseUrl(prefix: String): SdTarget {
      val uri = toUri(prefix)
      val scheme = uri.scheme.lowercase()
      require(scheme == "http" || scheme == "https") { "sdTargetPrefix '$prefix' must use http or https" }
      require(!hasUserInfo(uri) && uri.rawQuery == null && uri.rawFragment == null) {
        "sdTargetPrefix '$prefix' can't have user info, a query, or a fragment"
      }
      val address = requireNotNull(addressOf(uri)) { "sdTargetPrefix '$prefix' has no host, or a port not in $PORTS" }
      // Prometheus encodes every character of __metrics_path__ but a '/', so a %2F, decoded, would be sent as a '/',
      // to another path than the URL names.
      require(!uri.rawPath.orEmpty().contains("%2f", ignoreCase = true)) {
        "sdTargetPrefix '$prefix' can't have an encoded '/' (%2F) in its path"
      }
      // Decoded, as Prometheus percent-encodes __metrics_path__ as it scrapes: kept encoded, a prefix such as /team%20a
      // was sent as /team%2520a, a path the URL never named.
      return SdTarget(address, scheme, uri.path.orEmpty().trimEnd('/'))
    }

    private fun parseAddress(prefix: String): SdTarget {
      val uri = toUri("http://$prefix")
      require(addressOf(uri) != null && uri.rawPath.isNullOrEmpty()) {
        "sdTargetPrefix '$prefix' must be host:port, or an http or https URL"
      }
      // The target is served as given, so a query or fragment, even an empty one, reached Prometheus (November #5).
      require(uri.rawQuery == null && uri.rawFragment == null) {
        "sdTargetPrefix '$prefix' can't have a query or a fragment"
      }
      return SdTarget(prefix, null, "")
    }

    // Whether [uri] has user info. The URI class keeps a host it can't parse as a server's, such as a name with an
    // underscore, in a registry's authority, from which it never splits user info, so an '@' there counts too.
    private fun hasUserInfo(uri: URI) = uri.rawUserInfo != null || '@' in uri.rawAuthority.orEmpty()

    // The target, host[:port], read from [uri]'s raw authority, or null when that names no host, has user info, or has
    // a port not in 1-65535. Not from the URI's host and port, which the URI class leaves null and -1 for a host it
    // can't parse as a server's, such as a name with an underscore, which a Compose service's often has and Docker's
    // DNS resolves: such a target failed startup as if it weren't host:port. A bracketed IPv6 address is the URI
    // class's own, and an empty port, as in host:, is none, as the URI class has it.
    private fun addressOf(uri: URI): String? {
      val authority = uri.rawAuthority.orEmpty()
      val portAt = authority.lastIndexOf(':').takeIf { it > authority.lastIndexOf(']') } ?: authority.length
      val host = authority.take(portAt)
      val port = authority.drop(portAt + 1)
      return when {
        !host.startsWith('[') && !HOST_NAME.matches(host) -> null
        port.isEmpty() -> host
        port.all { it in '0'..'9' } && port.toIntOrNull() in PORTS -> "$host:${port.toInt()}"
        else -> null
      }
    }

    private fun toUri(value: String): URI =
      runCatching { URI(value) }.getOrElse { e ->
        throw IllegalArgumentException("sdTargetPrefix '$value' must be host:port, or an http or https URL", e)
      }
  }
}

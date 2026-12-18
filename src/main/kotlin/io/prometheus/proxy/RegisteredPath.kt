package io.prometheus.proxy

import io.ktor.http.URLDecodeException
import io.ktor.http.decodeURLPart
import io.prometheus.proxy.ProxyPathManager.AgentContextInfo

/**
 * The registered path a scrape names: the [key] it's registered under, and what the path map holds for it, [info]. The
 * scrape then goes by the key, so the agent, the per-path metrics, `/debug`, and the dashboard see the path as it
 * registered, whatever spelling of it the scrape found it by.
 *
 * Found by [ProxyPathManager.registeredPath], which the scrape route and the dashboard's Scrape now both call, and
 * which runs [resolve] under one hold of the path map's lock, so both its lookups read one map: a key registered
 * between them can't have the decoded spelling win over the exact one.
 */
internal data class RegisteredPath(
  val key: String,
  val info: AgentContextInfo,
) {
  companion object {
    /**
     * The registered path [path] names, looked up with [lookup], the path map's: [path] as given, and then, when no key
     * is [path] and [decodeOnce], [path] with its percent-escapes decoded once ([decodedOnce]). Null when neither is a
     * key.
     *
     * Prometheus percent-encodes a path's every non-ASCII character, its '%', and such characters as '!' and '*', which
     * a path may hold, so it asks for métriques as /m%C3%A9triques, and for a path service discovery advertises as
     * registered, m%C3%A9triques, as /m%25C3%25A9triques. Looked up as sent alone, each was a 404 (December 16 review,
     * #12). A key [path] is as given wins over one it decodes to, and a path is decoded once only, so a path decoded to
     * another escape names the key that escape spells, not the one a second decoding gives.
     *
     * [path] is looked up as given, a leading slash and all, never through [ProxyPathManager.pathKey], as
     * [ProxyPathManager.getAgentContextInfo] looks one up: registration refuses a key with a slash, encoded or not,
     * so a path with one left, as given or decoded, names no key, and neither `%2Fmetrics` nor Scrape now's
     * `//metrics` reaches `metrics`. Registration refuses a dot segment and a blank path too, encoded or not, so no
     * decoded path reaches a path other than the one the client named, and neither `""` nor `"/"` names a key.
     *
     * @param decodeOnce false for a path already decoded, as Scrape now's, a query parameter Ktor decodes, is: decoded
     *   again, it would be decoded twice
     */
    fun resolve(
      path: String,
      decodeOnce: Boolean,
      lookup: (String) -> AgentContextInfo?,
    ): RegisteredPath? = found(path, lookup) ?: if (decodeOnce) decodedOnce(path)?.let { found(it, lookup) } else null

    private fun found(
      key: String,
      lookup: (String) -> AgentContextInfo?,
    ): RegisteredPath? = lookup(key)?.let { RegisteredPath(key, it) }

    /** [path] with its percent-escapes decoded once, or null when it has none, or has a malformed one. */
    internal fun decodedOnce(path: String): String? =
      try {
        path.decodeURLPart().takeIf { it != path }
      } catch (_: URLDecodeException) {
        null
      }
  }
}

package io.prometheus.agent.filter

import io.ktor.http.decodeURLQueryComponent

/**
 * Chooses which of a scrape's query parameters reach the target of a path with a [MetricFilter].
 *
 * Any client that reaches the proxy writes the query, and a target can answer a parameter in a format, or with metric
 * names, that the filter's rules don't match. Only an operator can know which of a target's parameters do, and names
 * the ones a scrape needs in [allowed]. With a list or without, these are left out:
 * - `debug`: the Prometheus Java client's scrape handler answers debug=prometheus-protobuf with protobuf's debug text,
 *   as text/plain, whose lines name no metric where a filter looks for one, so its deny rules match nothing.
 * - One the target's URL sets, which a scrape could override: Netdata takes the last format it's given, so a scrape's
 *   format=json after the URL's format=prometheus got its metrics in JSON, which a filter lets through whole.
 *
 * @param allowed the names of the only parameters a target is sent, or null for any
 */
internal class QueryFilter(
  private val allowed: Set<String>?,
) {
  /** The parameters of [query], a scrape's, still encoded, that the target at [targetUrl] is sent, each as it came. */
  fun sentTo(
    targetUrl: String,
    query: String,
  ): String {
    val urlQuery = targetUrl.substringBefore('#').substringAfter('?', "")
    val refused = parametersOf(urlQuery).map { looseName(it) }.filter { it.isNotEmpty() }.toSet() + DEBUG
    return parametersOf(query)
      .filter { looseName(it) !in refused && (allowed == null || nameOf(it) in allowed) }
      .joinToString("")
      .trimStart('&', ';')
  }

  private companion object {
    const val DEBUG = "debug"

    // A query's parameter, with the separator before it: an &, or the ; some servers take for one
    val PARAMETER = Regex("[&;]?[^&;]*")

    fun parametersOf(query: String): Sequence<String> = PARAMETER.findAll(query).map { it.value }

    // The name of [parameter], decoded. One with a malformed escape is left as it is, for the HTTP client to refuse.
    fun nameOf(parameter: String): String {
      val name = parameter.trimStart('&', ';').substringBefore('=')
      return runCatching { name.decodeURLQueryComponent(plusIsSpace = true) }.getOrDefault(name)
    }

    // What any target could read [parameter]'s name as: trimmed, as some servers trim it, and in lower case, since the
    // HTTP client sends a Debug as debug when the target's URL has one.
    fun looseName(parameter: String): String = nameOf(parameter).trim { it <= ' ' }.lowercase()
  }
}

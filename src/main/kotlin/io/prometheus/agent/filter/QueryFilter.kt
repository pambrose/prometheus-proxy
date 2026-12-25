package io.prometheus.agent.filter

import io.ktor.http.decodeURLQueryComponent

/**
 * Chooses which of a scrape's query parameters reach the target of a path with a [MetricFilter], or with an [allowed]
 * list alone, as for an exporter that takes the host to probe as a parameter.
 *
 * Any client that reaches the proxy writes the query, and a target can answer a parameter in a format, or with metric
 * names, that the filter's rules don't match. Only an operator can know which of a target's parameters do, and names
 * the ones a scrape needs in [allowed]. With a list or without, these are left out:
 * - `debug`, on a path with a [MetricFilter]: the Prometheus Java client's scrape handler answers
 *   debug=prometheus-protobuf with protobuf's debug text, as text/plain, whose lines name no metric where a filter
 *   looks for one, so its deny rules match nothing.
 * - One the target's URL sets, which a scrape could override: Netdata takes the last format it's given, so a scrape's
 *   format=json after the URL's format=prometheus got its metrics in JSON, which a filter lets through whole.
 *
 * Targets differ in how they read a query, so a parameter is left out when any reading of it known here is one of
 * these. That can't cover every target, so only [allowed] limits a scrape to what an operator expects.
 *
 * @param allowed the names of the only parameters a target is sent, or null for any
 * @param filtersMetrics whether the path has a [MetricFilter]
 */
internal class QueryFilter(
  private val allowed: Set<String>?,
  filtersMetrics: Boolean,
) {
  private val alwaysRefused: Set<String> = if (filtersMetrics) [DEBUG] else []

  /** The parameters of [query], a scrape's, still encoded, that the target at [targetUrl] is sent, each as it came. */
  fun sentTo(
    targetUrl: String,
    query: String,
  ): String {
    val urlQuery = targetUrl.substringBefore('#').substringAfter('?', "")
    val refused = parametersOf(urlQuery).flatMap { namesIn(it) }.flatMap { readingsOf(it) }.toSet() + alwaysRefused
    return parametersOf(query)
      .filter { parameter ->
        val names = namesIn(parameter)
        names.flatMap { readingsOf(it) }.none { it in refused } && (allowed == null || allowed.containsAll(names))
      }
      .joinToString("")
      .trimStart('&', ';')
  }

  private companion object {
    const val DEBUG = "debug"

    // A query's parameter, with the separator before it: an &, or the ; some servers take for one
    val PARAMETER = Regex("[&;][^&;]*|[^&;]+")

    // What PHP reads as an underscore in a parameter's name
    val PHP_UNDERSCORE = Regex("[ .\\[]")

    fun parametersOf(query: String): Sequence<String> = PARAMETER.findAll(query).map { it.value }

    // The names [parameter] gives, decoded: its own, and any after an encoded separator in it, since Netdata decodes a
    // query before it splits it, and so reads a=1%26format%3Djson as an a and a format.
    fun namesIn(parameter: String): List<String> =
      parameter.trimStart('&', ';')
        .split('=', limit = 2)
        .joinToString("=") { decoded(it) }
        .split('&', ';')
        .map { it.substringBefore('=') }

    // [text] as it is when it has a malformed escape, which the HTTP client refuses
    fun decoded(text: String): String =
      runCatching { text.decodeURLQueryComponent(plusIsSpace = true) }.getOrDefault(text)

    // What a target could read [name] as: trimmed, as some servers trim it, and in lower case, since the HTTP client
    // sends a Debug as debug when the target's URL has one. PHP also ends a name at a NUL, reads x[y] as a part of x,
    // and reads a space, a dot, or a [ with no ] as an underscore.
    fun readingsOf(name: String): List<String> {
      val loose = name.trim { it <= ' ' }.lowercase().substringBefore('\u0000')
      return [loose, loose.substringBefore('[')].map { it.replace(PHP_UNDERSCORE, "_") }
    }
  }
}

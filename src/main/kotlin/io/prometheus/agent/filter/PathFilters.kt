package io.prometheus.agent.filter

import io.prometheus.common.ConfigVals

/**
 * What the `agent.filters` entries give each path. Compiled once at startup, never per scrape, and keyed by normalized
 * path, so an entry applies to its path whether that was registered statically or by discovery.
 *
 * @param agentConfig the agent's section of the config
 * @param onFailedOpen told a path and why, once per cause, when its filter first lets a scrape through unfiltered
 * @throws IllegalArgumentException if a path has more than one entry, or a pattern fails to compile
 */
internal class PathFilters(
  agentConfig: ConfigVals.Agent,
  onFailedOpen: (path: String, reason: String) -> Unit,
) {
  private val entries =
    agentConfig.filters
      .groupBy { it.path.removePrefix("/") }
      .also { byPath ->
        // A second entry for a path would silently replace the first -- and with it any allow or deny rules an operator
        // split across the two.
        val duplicates = byPath.filterValues { it.size > 1 }.keys
        require(duplicates.isEmpty()) {
          "agent.filters has more than one entry for path ${duplicates.joinToString { "/$it" }}; combine them into one"
        }
      }
      .mapValues { (_, entries) -> entries.single() }

  /** The filter of each path whose entry has metric name rules. */
  val metricFilters: Map<String, MetricFilter> =
    entries
      .mapNotNull { (path, entry) ->
        MetricFilter.createOrNull(entry.metricNameAllow, entry.metricNameDeny, path) { onFailedOpen(path, it) }
          ?.let { path to it }
      }
      .toMap()

  /** The query filter of each path with a metric filter, a list of query parameters, or both. */
  val queryFilters: Map<String, QueryFilter> =
    entries
      .filter { (path, entry) -> path in metricFilters || entry.allowedQueryParams != null }
      .mapValues { (path, entry) -> QueryFilter(entry.allowedQueryParams?.toSet(), path in metricFilters) }

  /** What [path]'s entry gives it, for the end of the path's registration log line, or an empty string for nothing. */
  fun shownFor(path: String): String {
    val given =
      [
        "a metric filter".takeIf { path in metricFilters },
        "allowedQueryParams".takeIf { entries[path]?.allowedQueryParams != null },
      ].filterNotNull()
    return if (given.isEmpty()) "" else given.joinToString(" and ", prefix = " with ")
  }
}

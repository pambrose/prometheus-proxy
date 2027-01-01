package io.prometheus.proxy.dashboard

import io.prometheus.common.dashboard.RowFilter
import io.prometheus.common.dashboard.RowFilter.Companion.pathAsShown
import io.prometheus.proxy.ActivityEntry
import io.prometheus.proxy.dashboard.ProxyDashboardHtml.agentLabel

/**
 * Whether the Paths view shows [path]: its path, its agents' names, its target URL, and its identity are what it
 * shows, and it is a problem when its last scrape failed or its agent has gone ([PathView.isProblem]).
 */
internal fun RowFilter.matches(path: PathView): Boolean = matches(path.isProblem) { path.searchFields() }

/**
 * Whether the Activity view shows [entry]: its event, its agent's name, its identity, its paths, and its detail are
 * what it shows, and it is a problem when an operator has to act on it ([io.prometheus.proxy.ActivityKind.isProblem]).
 */
internal fun RowFilter.matches(entry: ActivityEntry): Boolean = matches(entry.kind.isProblem) { entry.searchFields() }

// What the row shows, as it shows it: a path with its slash, an agent and an identity as their labels read, and the
// agent the row names (servingAgent), one of the path's agents, or for a departed path with none, the one its last
// scrape names.
private fun PathView.searchFields(): List<String> =
  listOfNotNull(pathAsShown(path), targetUrl, servingAgent?.let(::agentLabel), identityLabel(identity)) +
    agents.mapNotNull { it.name }.map(::agentLabel)

private fun ActivityEntry.searchFields(): List<String> =
  listOfNotNull(kind.label, agentName.ifEmpty { null }?.let(::agentLabel), identityLabel(identity), detail) +
    paths.map(::pathAsShown)

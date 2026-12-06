package io.prometheus.proxy

import io.prometheus.proxy.ProxyPathManager.AgentContextInfo
import kotlinx.serialization.json.JsonObject

/**
 * The path manager's side of the path budgets (December 4 audit, #4): what each registration of a path holds, as
 * [PathFootprint] estimates it, and why one would take the paths of its identity, or every path, past a budget of
 * [pathBytes]. Called by [ProxyPathManager] under its path map's lock, which guards [counts].
 *
 * @param pathBytes what the paths hold, against the budgets
 * @param counts the paths each agent serves, which name the identity each agent's paths count against
 * @param historySize the scrapes each path's ring keeps on the dashboard, `proxy.dashboard.pathHistorySize`, and 0
 *   with it off
 */
internal class PathBudget(
  private val pathBytes: PathBytes,
  private val counts: PathCounts,
  private val historySize: () -> Int,
) {
  /**
   * What a registration of the path [key] holds when the path keeps [labels], of which service discovery serves
   * [served], for an agent that reported [targetUrl] and [pathSource].
   */
  fun charge(
    key: String,
    labels: JsonObject,
    served: JsonObject,
    targetUrl: String,
    pathSource: String,
  ): Long =
    PathFootprint.registration(
      key = key,
      labels = labels,
      served = served,
      targetUrl = targetUrl,
      pathSource = pathSource,
      historySize = historySize(),
    )

  /**
   * [registration], [agentId]'s registration of [path], charged for the labels the path keeps, which [held], the path's
   * entry, holds: a consolidated path a live agent serves keeps its labels, whatever a joining agent sent, so the
   * joiner counts them, or their bytes would go back with the agent that brought them while the path still held them.
   */
  fun charged(
    path: String,
    agentId: String,
    held: AgentContextInfo?,
    registration: AgentContextInfo,
  ): AgentContextInfo {
    val target = registration.agentTargets[agentId] ?: return registration
    val kept = held?.takeIf { joins(registration, it) } ?: return registration
    val bytes = charge(path, kept.labels, kept.sdLabels, target.targetUrl, target.pathSource)
    return registration.copy(agentTargets = mapOf(agentId to target.copy(bytes = bytes)))
  }

  // Whether [registration] joins the path [held] is the entry of, which then keeps its labels: a consolidated one,
  // while a live agent serves it.
  private fun joins(
    registration: AgentContextInfo,
    held: AgentContextInfo,
  ) = registration.isConsolidated && !held.isNotValid()

  /**
   * Why [agentId]'s registration of [path] as [entry], which the path's entry, [held], doesn't have it on yet, would
   * take the paths of [identity], those its paths count against, or every path, past its budget; or null. An exclusive
   * registration displaces every agent on the path, so what each one's registration held counts as given back.
   */
  fun newPathRejection(
    path: String,
    agentId: String,
    identity: String,
    held: AgentContextInfo?,
    entry: AgentContextInfo,
  ): String? {
    val displaced = if (entry.isConsolidated || held == null) emptyList() else held.agentContexts
    val freed = displaced.map { counts.identityOf(it.agentId) to held?.bytesOf(it.agentId).orZero() }
    return rejection(
      path = path,
      identity = identity,
      bytes = entry.bytesOf(agentId),
      identityFreed = freed.filter { it.first == identity }.sumOf { it.second },
      totalFreed = freed.sumOf { it.second },
    )
  }

  /**
   * Why [agentId]'s registration again of [path] as [entry], which the path's entry, [held], has it on, would take the
   * paths of its identity, or every path, past its budget, when it holds more than its registration before; or null.
   * Checked so that registering paths with no labels, and then again with many, can't get past the budgets.
   */
  fun growthRejection(
    path: String,
    agentId: String,
    held: AgentContextInfo,
    entry: AgentContextInfo,
  ): String? {
    val before = held.bytesOf(agentId)
    return rejection(
      path = path,
      identity = counts.identityOf(agentId) ?: entry.identityName,
      bytes = entry.bytesOf(agentId),
      identityFreed = before,
      totalFreed = before,
    )
  }

  // Why a registration of [path] holding [bytes], which gives back [identityFreed] of what the paths of [identity] hold
  // and [totalFreed] in all, takes them past proxy.internal.maxPathMBytesPerIdentity, or every path past maxPathMBytes;
  // or null. See PathBytes.
  private fun rejection(
    path: String,
    identity: String,
    bytes: Long,
    identityFreed: Long,
    totalFreed: Long,
  ): String? =
    pathBytes.rejection(identity, bytes, identityFreed, totalFreed)?.let { full ->
      "Path /$path, about ${PathBytes.shown(bytes)} of memory, refused: $full"
    }

  private fun Long?.orZero(): Long = this ?: 0L
}

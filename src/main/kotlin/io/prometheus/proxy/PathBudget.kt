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
 * @param freedPaths the paths no agent serves, each charged for the agents waiting on it until an agent registers it
 * @param historySize the scrapes each path's ring keeps on the dashboard, `proxy.dashboard.pathHistorySize`, and 0
 *   with it off
 */
internal class PathBudget(
  private val pathBytes: PathBytes,
  private val counts: PathCounts,
  private val freedPaths: FreedPaths,
  private val historySize: Int,
) {
  /**
   * What a registration of the path [key] holds when the path keeps [labels], of which service discovery serves
   * [served], for an agent that reported [targetUrl] and [pathSource]. Worked out before the path map's lock is taken,
   * from the registration's own labels; [charged] works it out again, under the lock, only for an agent joining a
   * consolidated path, which keeps the labels it has.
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
      historySize = historySize,
    )

  /**
   * [registration], [agentId]'s registration of [path], charged for the labels the path keeps, which [joined] holds:
   * the consolidated path's entry without the agents the registration takes off it, which it joins, or null when none
   * is left. A consolidated path its agents keep serving keeps its labels, whatever a joining agent sent, so the joiner
   * counts them, or their bytes would go back with the agent that brought them while the path still held them. [joined]
   * is what the registration stores, so it is charged for the labels it keeps: deciding from a validity read of its
   * own, a joiner was charged for the path's labels and stored with its own when the path's last agent went between
   * the two reads (December 16 #7).
   */
  fun charged(
    path: String,
    agentId: String,
    joined: AgentContextInfo?,
    registration: AgentContextInfo,
  ): AgentContextInfo {
    val target = registration.agentTargets[agentId] ?: return registration
    val kept = joined ?: return registration
    val bytes = charge(path, kept.labels, kept.sdLabels, target.targetUrl, target.pathSource)
    return registration.copy(agentTargets = mapOf(agentId to target.copy(bytes = bytes)))
  }

  /**
   * Why [agentId]'s registration of [path] as [entry] would take the paths of its identity, those its paths count
   * against, or every path, past its budget, given what the registration gives back of [held], the path's entry; or
   * null. An exclusive registration displaces every agent on the path, itself included when it registers again, and a
   * consolidated one gives back its own registration before and those of the agents it takes off the path, [dropped],
   * so a re-registration is checked on what it grows by: registering paths with no labels, and then again with many,
   * can't get past the budgets. A path no agent serves gives back what [FreedPaths] charges for it meanwhile, to the
   * identity charged, or an agent whose identity's paths nearly filled its budget was refused its own path as it came
   * back.
   */
  fun rejection(
    path: String,
    agentId: String,
    held: AgentContextInfo?,
    entry: AgentContextInfo,
    dropped: List<AgentContext>,
  ): PathBytes.Refusal? {
    val identity = counts.identityOf(agentId) ?: entry.identityName
    val droppedIds = dropped.mapTo(HashSet()) { it.agentId }
    val freed =
      held
        ?.let { info ->
          info.agentContexts
            .filter { !entry.isConsolidated || it.agentId == agentId || it.agentId in droppedIds }
            .map { counts.identityOf(it.agentId) to info.bytesOf(it.agentId) }
        }.orEmpty() + listOfNotNull(freedPaths.chargeOf(path))
    val bytes = entry.bytesOf(agentId)
    return pathBytes
      .rejection(
        identity = identity,
        bytes = bytes,
        identityFreed = freed.filter { it.first == identity }.sumOf { it.second },
        totalFreed = freed.sumOf { it.second },
      )?.let { full ->
        val refused = "Path /$path, about ${IdentityBytes.shown(bytes)} of memory, refused"
        PathBytes.Refusal("$refused: ${full.reason}", "$refused: ${full.toAgent}")
      }
  }
}

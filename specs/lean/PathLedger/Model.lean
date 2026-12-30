import PathEntries.Model

/-!
# The paths' counts and what they hold

`ProxyPathManager` counts the paths each agent serves, and each auth identity's agents together, and what each
identity's paths hold, for the limits on both (`PathCounts`, `PathBytes`). It keeps them in step with its path map
rather than scanning it, so a registration, an unregistration, and a disconnect each change them by what they change of
the map.

The model follows those three over a map of entries, each the agents on the path and what each one's registration
holds, given back as it was charged. It takes as any values the agents found gone or stale, what the registration holds
given the entry it joins, and every refusal but three, which it builds in: a registration whose own agent is gone, one
that disagrees with the path on consolidation, and one past the path budgets. The first reads the agent's validity
after the join does, and an agent once invalid stays so. The counts and the charges are clamped as the Kotlin's are,
`total` alone is not.

The path budgets also count the waiting lists, which `PathEntries` proves exact, what `FreedPaths` keeps of the paths
no agent serves, and the metric series; here they are a change of any identity's bytes at any time that doesn't take
back more than those hold (`Op.other`). A registration gives back what `FreedPaths` keeps of its path, `keptFree`, which
the budgets are asked of too. The model takes each operation whole, under the path map's lock. A metric series
is counted without that lock, but a change of an identity's bytes in the midst of an operation adds to what the
operation changes, whichever comes first.
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/PathCounts.kt add
fun add(
  agentId: String,
  delta: Int,
  identity: String,
  heldDelta: Long,
) {
  val counted = countedIdentities[agentId] ?: identity
  if (heldDelta > 0) bytes.add(counted, heldDelta) else bytes.release(counted, -heldDelta)
  val agentCount = agentCounts.addTo(agentId, delta)
  if (agentCount > 0)
    countedIdentities[agentId] = counted
  else
    countedIdentities.remove(agentId)
  val identityCount = identityCounts.addTo(counted, delta)
  if (delta > 0) {
    warnNearLimit(agentsNearLimit, agentId, agentCount, proxy.maxPathsPerAgent) { max ->
      "Agent $agentId serves $agentCount of $max paths allowed by proxy.internal.maxPathsPerAgent"
    }
    warnNearLimit(identitiesNearLimit, counted, identityCount, proxy.maxPathsPerIdentity) { max ->
      "The agents ${identityDesc(counted)} serve $identityCount of $max paths allowed by " +
        "proxy.internal.maxPathsPerIdentity"
    }
  } else {
    agentsNearLimit.fell(agentId, agentCount.toLong())
    identitiesNearLimit.fell(counted, identityCount.toLong())
  }
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/PathCounts.kt HashMap<String, Int>.addTo
private fun HashMap<String, Int>.addTo(
  key: String,
  delta: Int,
): Int = ((this[key] ?: 0) + delta).also { if (it > 0) this[key] = it else remove(key) }
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/PathCounts.kt of
fun of(agentId: String): Int = agentCounts[agentId] ?: 0
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/PathCounts.kt identityOf
fun identityOf(agentId: String): String? = countedIdentities[agentId]
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/PathBytes.kt add
fun add(
  identity: String,
  bytes: Long,
): Unit = synchronized(this) { change(identity, bytes) }
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/IdentityBytes.kt release
fun release(
  identity: String,
  bytes: Long,
): Unit = synchronized(this) { change(identity, -bytes) }
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/IdentityBytes.kt change
protected fun change(
  identity: String,
  delta: Long,
) {
  if (delta == 0L)
    return
  val identityHeld = (byIdentity[identity] ?: 0L) + delta
  if (identityHeld > 0) byIdentity[identity] = identityHeld else byIdentity.remove(identity)
  total += delta
  changed(identity, identityHeld, delta)
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/IdentityBytes.kt protected val perIdentity
protected val perIdentity = maxPerIdentity < maxTotal
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/IdentityBytes.kt fullBudget
protected fun fullBudget(
  identity: String,
  bytes: Long,
  identityFreed: Long,
  totalFreed: Long,
): Budget? =
  when {
    perIdentity && (byIdentity[identity] ?: 0L) - identityFreed + bytes > maxPerIdentity -> Budget.IDENTITY
    total - totalFreed + bytes > maxTotal -> Budget.TOTAL
    else -> null
  }
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/PathBytes.kt rejection
fun rejection(
  identity: String,
  bytes: Long,
  identityFreed: Long = 0L,
  totalFreed: Long = 0L,
): Refusal? =
  synchronized(this) {
    fullBudget(identity, bytes, identityFreed, totalFreed)?.let { full ->
      val reason = holds(full, identity)
      Refusal(reason, if (full == Budget.TOTAL) totalFullToAgent else reason)
    }
  }
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/PathBudget.kt rejection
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
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/PathBudget.kt charged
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
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/FreedPaths.kt chargeOf
fun chargeOf(path: String): Pair<String, Long>? = freed[path]?.let { it.identity to it.bytes }
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/FreedPaths.kt takeBack
fun takeBack(path: String): List<AgentContext> {
  val entry = freed.remove(path) ?: return []
  pathBytes.release(entry.identity, entry.bytes)
  return entry.waiting
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ConsolidatedJoin.kt val dropped
val dropped: List<AgentContext> get() = gone + stale
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ConsolidatedJoin.kt of
fun of(
  held: AgentContextInfo,
  agentContext: AgentContext,
): ConsolidatedJoin {
  val gone = mutableListOf<AgentContext>()
  val stale = mutableListOf<AgentContext>()
  val live = mutableListOf<AgentContext>()
  held.agentContexts.forEach {
    when {
      it.isNotValid() -> gone += it
      it.isOfLaunch(agentContext) && it.openedBefore(agentContext) -> stale += it
      else -> live += it
    }
  }
  val kept =
    when {
      gone.isEmpty() && stale.isEmpty() -> {
        held
      }

      live.isEmpty() -> {
        null
      }

      else -> {
        val droppedIds = (gone + stale).mapTo(HashSet()) { it.agentId }
        held.copy(agentContexts = live, agentTargets = held.agentTargets - droppedIds).showingFirstAgent()
      }
    }
  return ConsolidatedJoin(held, gone, stale, stale + live, kept)
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ConsolidatedJoin.kt AgentContext.isOfLaunch
private fun AgentContext.isOfLaunch(agentContext: AgentContext) =
  agentId != agentContext.agentId && agentContext.launchId.isNotEmpty() && launchId == agentContext.launchId
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt serves
fun serves(agentContext: AgentContext) = agentContexts.any { it.agentId == agentContext.agentId }
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt bytesOf
fun bytesOf(agentId: String): Long = agentTargets[agentId]?.bytes ?: 0L
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt showingFirstAgent
fun showingFirstAgent(): AgentContextInfo {
  val target = agentContexts.firstOrNull()?.let { agentTargets[it.agentId] } ?: return this
  return copy(targetUrl = target.targetUrl, pathSource = target.pathSource)
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt countPaths
private fun countPaths(
  agentId: String,
  delta: Int,
  heldDelta: Long,
  identity: String = "",
) = pathCounts.add(agentId, delta, identity, heldDelta)
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt addValidatedPath
private fun addValidatedPath(
  path: String,
  agentContext: AgentContext,
  registration: AgentContextInfo,
  reclaim: Boolean,
  orphans: MutableList<AgentContext>,
): PathRejection? {
  synchronized(pathMap) {
    val agentInfo = pathMap[path]
    val join = agentInfo?.takeIf { registration.isConsolidated && it.isConsolidated }?.let {
      ConsolidatedJoin.of(it, agentContext)
    }
    val entry = budget.charged(path, agentContext.agentId, join?.kept, registration)
    // A path the agent already serves is a re-registration, which neither counts against its limit nor adds to it,
    // but for what its new registration holds past its old one's.
    val alreadyServes = agentInfo?.serves(agentContext) == true
    val heldDelta = entry.bytesOf(agentContext.agentId) - (agentInfo?.bytesOf(agentContext.agentId) ?: 0L)
    val rejection = lockedRejection(path, agentContext, entry, reclaim, join)
    if (rejection == null) {
      val registered =
        if (entry.isConsolidated)
          joinPath(path, agentContext, entry, join, orphans)
        else
          takeOverPath(path, agentContext, agentInfo, entry, orphans)
      val stored = keepWaiting(path, agentContext, registered)
      recordRegistration(path, agentContext, agentInfo, stored, alreadyServes, heldDelta)
    } else if (agentInfo != null && rejection.cause in PathWaiters.HELD_CAUSES) {
      waitOn(path, agentContext, agentInfo)
    }
    return rejection
  }
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt lockedRejection
private fun lockedRejection(
  path: String,
  agentContext: AgentContext,
  entry: AgentContextInfo,
  reclaim: Boolean,
  join: ConsolidatedJoin?,
): PathRejection? {
  val agentInfo = pathMap[path]
  return invalidatedRejection(agentContext, path)
    ?: agentInfo?.let {
      conflictRejection(path, agentContext, it, entry, join)
        ?: ConsolidatedJoin.supersededReason(it, join, agentContext, path)?.let { reason ->
          rejectPath(agentContext, path, reason, INVALID_AGENT)
        }
        ?: if (reclaim) reclaimRejection(path, agentContext, it, entry) else null
    }
    ?: (
      if (agentInfo?.serves(agentContext) == true)
        null
      else
        quotaRejection(path, agentContext, agentInfo, entry, join)
    )
    ?: budget.rejection(path, agentContext.agentId, agentInfo, entry, join?.dropped.orEmpty())?.let {
      rejectPath(agentContext, path, it.reason, PATH_BUDGET_FULL, it.toAgent)
    }
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt invalidatedRejection
private fun invalidatedRejection(
  agentContext: AgentContext,
  path: String,
): PathRejection? {
  if (agentContext.isNotValid()) {
    val reason = "Agent context ${agentContext.agentId} was invalidated during registration of /$path"
    return rejectPath(agentContext, path, reason, INVALID_AGENT)
  }
  return null
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt conflictRejection
private fun conflictRejection(
  path: String,
  agentContext: AgentContext,
  agentInfo: AgentContextInfo,
  entry: AgentContextInfo,
  join: ConsolidatedJoin?,
): PathRejection? {
  if (agentInfo.isConsolidated != entry.isConsolidated) {
    val reason =
      if (entry.isConsolidated)
        "Consolidated agent rejected for non-consolidated path /$path"
      else
        "Non-consolidated agent rejected for consolidated path /$path"
    return rejectPath(agentContext, path, reason, CONSOLIDATION_MISMATCH)
  }

  // While a live agent serves a path, only an agent of the same auth identity may take it over or, on a
  // consolidated path, join it: a redeploy reclaims its paths at once, but one identity can neither replace
  // another's metrics nor merge its own into them. With no agent auth, or only the legacy shared token, every agent
  // has the same identity, so nothing changes there. A path whose agents are no longer valid is nobody's, which is
  // how such a conflict clears. An agent re-registering a path it already backs never conflicts with itself. A
  // consolidated join reads the agents' validity from [join], as the entry it stores does: read again here, an agent
  // [join] found live could be gone, and the join kept its labels under the registering agent's identity.
  val present = join?.present ?: agentInfo.agentContexts.filter { it.isValid() }
  val otherAgentLive = present.any { it.agentId != agentContext.agentId }
  if (agentInfo.identityName == entry.identityName || !otherAgentLive)
    return null
  // The proxy's log and activity feed name the identity serving the path; the agent is told only that it's another,
  // as it's told its own path count, not the proxy's, so its answers don't name or count the others' paths
  // (December 4 audit, #30).
  val action = if (entry.isConsolidated) "join it" else "take it over"
  val refused = "identity '${entry.identityName}' cannot $action"
  val reason = "Path /$path is served by identity '${agentInfo.identityName}'; $refused"
  val toAgent = "Path /$path is served by another identity; $refused"
  return rejectPath(agentContext, path, reason, HELD_BY_ANOTHER_IDENTITY, toAgent)
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt joinPath
private fun joinPath(
  path: String,
  agentContext: AgentContext,
  entry: AgentContextInfo,
  join: ConsolidatedJoin?,
  orphans: MutableList<AgentContext>,
): AgentContextInfo {
  if (join == null)
    return entry
  join.gone.forEach { countPaths(it.agentId, -1, -join.held.bytesOf(it.agentId)) }
  join.stale.forEach { stale ->
    logger.debug {
      "Taking agentId ${stale.agentId} off consolidated path /$path for agentId ${agentContext.agentId}, " +
        "of its launch"
    }
    if (settleDisplaced(path, agentContext, stale, join.held.bytesOf(stale.agentId), told = false))
      orphans += stale
  }
  // With none of its earlier agents left on it, the path starts afresh but for the agents waiting on it, as one an
  // agent takes over does, less those that can now join it.
  return join.kept?.joinedBy(agentContext, entry)
    ?: entry.copy(waiting = PathWaiters.tellThoseThatJoin(path, agentContext, join.held.waiting))
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt AgentContextInfo.joinedBy
private fun AgentContextInfo.joinedBy(
  agentContext: AgentContext,
  entry: AgentContextInfo,
): AgentContextInfo {
  val updated =
    if (serves(agentContext))
      agentContexts.map { if (it.agentId == agentContext.agentId) agentContext else it }
    else
      agentContexts + agentContext
  return copy(
    agentContexts = updated,
    identityName = entry.identityName,
    agentTargets = agentTargets + entry.agentTargets,
  ).showingFirstAgent()
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt takeOverPath
private fun takeOverPath(
  path: String,
  agentContext: AgentContext,
  agentInfo: AgentContextInfo?,
  entry: AgentContextInfo,
  orphans: MutableList<AgentContext>,
): AgentContextInfo {
  val displacedContexts = agentInfo?.agentContexts.orEmpty().filterNot { it.agentId == agentContext.agentId }
  displacedContexts.firstOrNull()?.also { displaced ->
    logger.info { "Overwriting path /$path for agentId ${displaced.agentId}" }
    proxy.metrics { agentDisplacementCount.inc() }
  }
  // The agents already waiting on the path are told too, so none names an agent that no longer holds it. Oldest
  // first, so the waiting list keeps the agents displaced last.
  val candidates = agentInfo?.waiting.orEmpty() + displacedContexts
  val waiting = PathWaiters.of(candidates, agentContext)
  PathWaiters.tellHolder(path, agentContext, candidates)
  displacedContexts.forEach { displacedContext ->
    val bytes = agentInfo?.bytesOf(displacedContext.agentId) ?: 0L
    if (settleDisplaced(path, agentContext, displacedContext, bytes, told = displacedContext in waiting))
      orphans += displacedContext
  }
  return entry.copy(waiting = waiting)
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt settleDisplaced
private fun settleDisplaced(
  path: String,
  agentContext: AgentContext,
  displacedContext: AgentContext,
  bytes: Long,
  told: Boolean,
): Boolean {
  countPaths(displacedContext.agentId, -1, -bytes)
  if (pathCountFor(displacedContext.agentId) > 0)
    return false
  if (displacedContext.launchId == agentContext.launchId) {
    logger.info {
      "Removing orphaned agentId ${displacedContext.agentId} after agentId ${agentContext.agentId}, of its launch, " +
        "registered path /$path"
    }
    displacedContext.invalidate()
    return true
  }
  val toldHint = if (told) ". It was told, and takes the path back once no agent serves it" else ""
  logger.info {
    "agentId ${displacedContext.agentId} keeps its connection without paths after agentId " +
      "${agentContext.agentId}, of another launch, took over /$path; to serve a path from both agents, " +
      "set agent.consolidated = true on each$toldHint"
  }
  return false
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt keepWaiting
private fun keepWaiting(
  path: String,
  agentContext: AgentContext,
  registered: AgentContextInfo,
): AgentContextInfo {
  val waiting = PathWaiters.tellThoseThatJoin(path, agentContext, freedPaths.takeBack(path))
  if (waiting.isEmpty())
    return registered
  PathWaiters.tellHolder(path, agentContext, waiting)
  return registered.copy(waiting = waiting)
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt recordRegistration
private fun recordRegistration(
  path: String,
  agentContext: AgentContext,
  held: AgentContextInfo?,
  stored: AgentContextInfo,
  alreadyServes: Boolean,
  heldDelta: Long,
) {
  val identity = stored.identityName
  countPaths(agentContext.agentId, if (alreadyServes) 0 else 1, heldDelta, identity)
  // Stored once what the registration gives back and holds is counted, so the path's waiting list is checked against
  // the budgets as the registration leaves them: stored first, a list that fitted only beside the displaced agent's
  // registration took the paths past a budget, and one the displaced agent's left no room for was cut, though the
  // registration held less (December 16 #8).
  pathMap.store(path, stored)
  val displaced =
    held?.takeUnless { stored.isConsolidated }?.agentContexts?.firstOrNull { it.agentId != agentContext.agentId }
  proxy.activityLog?.also { log ->
    when {
      displaced != null -> log.record(ActivityKind.PATH_TAKEN_OVER, agentContext, path, "From ${displaced.agentName}")
      !alreadyServes -> log.record(ActivityKind.PATH_REGISTERED, agentContext, path)
    }
  }
  agentContext.forgetRejection(path)
  // The agent holds the path again, so a notice it hasn't read about it is stale.
  agentContext.forgetPathNotice(path)
  // A path that comes back is live again, no longer one the dashboard shows as gone.
  proxy.pathHistory?.forgetDeparture(path)
  // The path's metric series count against the identity the agent's paths count against.
  val counted = pathCounts.identityOf(agentContext.agentId) ?: identity
  proxy.metrics { pathRegistered(path, counted, pathBytes) }
  // The agentId, not the context, whose name and host name the agent reports: this is logged for every path. A path
  // the agent already serves is logged at DEBUG, since an agent can register it again and again.
  if (!isTestMode) {
    val added = { "Added path /$path for agentId ${agentContext.agentId}" }
    if (alreadyServes) logger.debug(added) else logger.info(added)
  }
  // Inside synchronized(pathMap) on purpose: tryEmit never suspends or blocks, so publishing here
  // cannot stall a registration, and the event is emitted only once the map actually reflects it.
  proxy.eventBus.emit(ProxyEvent.PathRegistered(path, agentContext.agentId))
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt removePath
fun removePath(
  path: String,
  agentId: String,
): UnregisterPathResponse {
  require(path.isNotBlank()) { BLANK_PATH_MSG }
  require(agentId.isNotBlank()) { BLANK_AGENT_ID_MSG }
  val key = pathKey(path)
  // unregisterPath's path is unchecked, so the failure shows it cut (October #4).
  val shown = shownPath(key)

  // Null once the path is removed, otherwise why it couldn't be.
  val failure =
    synchronized(pathMap) {
      val agentInfo = pathMap[key]
      val agentContext = agentInfo?.agentContexts?.firstOrNull { it.agentId == agentId }
      when {
        agentInfo == null -> {
          freedPaths.forgetWaiter(key, agentId)
          "Unable to remove path /$shown - path not found"
        }

        agentContext == null -> {
          // An agent waiting on the path gives it up, so it isn't told the path is free.
          pathMap.store(key, agentInfo.withoutWaiter(agentId))
          val agentIds = agentInfo.agentContexts.joinToString(", ") { it.agentId }
          "Unable to remove path /$shown - agentId $agentId doesn't serve it; agentIds [$agentIds] do"
        }

        else -> {
          dropAgentFromPath(key, agentInfo, agentId)
          proxy.activityLog?.record(ActivityKind.PATH_UNREGISTERED, agentContext, key)
          null
        }
      }
    }

  // The agent's view is stale, not the proxy's: a displaced agent unregisters a path another agent took, or one that
  // agent has since dropped. The log says which; the agent is told only that it doesn't serve the path, the same
  // answer whether or not another agent does, so an identity can't learn the paths others serve, or the agents
  // serving them, by unregistering paths it never registered (December 4 audit, #30).
  failure?.let { msg -> logger.info { msg } }
  return unregisterPathResponse {
    valid = failure == null
    if (failure != null) reason = "Unable to remove path /$shown - agentId $agentId doesn't serve it"
  }
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/PathEntries.kt servedBy
fun servedBy(agentId: String): Map<String, AgentContextInfo> =
  entries.filterValues { info -> info.agentContexts.any { it.agentId == agentId } }
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt removeFromPathManager
fun removeFromPathManager(
  agentId: String,
  reason: RemovalReason,
): Int {
  require(agentId.isNotBlank()) { BLANK_AGENT_ID_MSG }

  // Always sweep the pathMap by agentId, even when the context is already gone from the manager: a
  // registerPath that raced this removal can strand a path pointing at an invalidated context, and
  // skipping the sweep would leave that path 404ing forever (finding 7). The caller invalidates the
  // context before calling this, so the context is normally already absent from the manager here —
  // report on what the sweep actually removed rather than on a manager lookup that no longer
  // distinguishes a live disconnect from a repeat call. The sweep scans the map only for an agent that
  // serves a path, which its count, kept in step with the map, tells, and visits only the paths it waits
  // on, which pathMap indexes: most connections that close, a port scanner's or a bad token's among
  // them, serve none and wait on none, and each scanned every entry twice under the lock.
  // The paths the agent served, and those no agent is left on.
  val (servedPathCount, removedPathCount) =
    synchronized(pathMap) {
      // Snapshot the agent's entries first, since dropping it from a path changes pathMap.
      val served = if (pathCounts.of(agentId) == 0) emptyMap() else pathMap.servedBy(agentId)
      served.forEach { dropAgentFromPath(it.key, it.value, agentId) }
      // Nor does it wait on any path now: a waiting list kept it, and all it holds, until the path's entry changed.
      pathMap.forgetWaiter(agentId)
      served.size to served.keys.count { it !in pathMap }
    }

  if (removedPathCount == 0)
    logger.debug { "No paths registered for agentId: $agentId (${reason.logText})" }
  else
    logger.info { "Removed $removedPathCount path(s) for agentId: $agentId (${reason.logText})" }
  return servedPathCount
}
-/

/- kotlin: src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt dropAgentFromPath
private fun dropAgentFromPath(
  path: String,
  agentInfo: AgentContextInfo,
  agentId: String,
) {
  // First, since what a freed path is charged takes the place of what its agent held; see FreedPaths
  countPaths(agentId, -1, -agentInfo.bytesOf(agentId))
  val remaining = agentInfo.agentContexts.filterNot { it.agentId == agentId }
  if (remaining.isEmpty()) {
    pathMap.store(path, null)
    // No agent serves the path now, so the agents waiting on it are told, some only once this one has had time to
    // come back, and each tries to register it. A waiter that has since disconnected refuses the notice.
    freedPaths.add(path, agentInfo)
    // The dashboard keeps showing the path, marked gone, with what this entry showed: from its scrapes alone, a path
    // never scraped had no row, and none had a target. Recorded under the lock, as the activity feed is, since the
    // history's monitor is a leaf, so the departure is ordered with the path's next registration, which forgets it.
    proxy.pathHistory?.recordDeparture(path, agentInfo)
    // The path's last registration is gone, so its per-path metric series go with it.
    proxy.metrics { removePathSeries(path) }
    if (!isTestMode)
      logger.info { "Removed path /$path for agentId $agentId" }
  } else {
    // The departing agent's target goes with it, and the path shows the target of whichever agent is now first.
    pathMap.store(
      path,
      agentInfo.copy(agentContexts = remaining, agentTargets = agentInfo.agentTargets - agentId).showingFirstAgent(),
    )
    if (!isTestMode)
      logger.info { "Removed agentId $agentId from consolidated path /$path" }
  }
  // A consolidated path surviving the loss of one agent is still a topology change: without the event the dashboard
  // would never be woken for it.
  proxy.eventBus.emit(ProxyEvent.PathUnregistered(path, agentId))
}
-/

namespace PathLedger

open PathEntries (set)

/-- A path's entry, `AgentContextInfo`: `targets` is what each agent's registration holds, `agentTargets`' `bytes`. -/
structure Entry (A I : Type) where
  consolidated : Bool
  agents : List A
  targets : A → Option Nat
  identity : I

/-- The path map, `PathCounts`' three maps, 0 standing for a count left out, and `IdentityBytes`' two. -/
structure State (κ A I : Type) where
  entries : κ → Option (Entry A I)
  agentCounts : A → Int
  counted : A → Option I
  identityCounts : I → Int
  byIdentity : I → Int
  total : Int

variable {κ A I : Type} [DecidableEq κ] [DecidableEq A] [DecidableEq I]

def State.empty : State κ A I := ⟨fun _ => none, fun _ => 0, fun _ => none, fun _ => 0, fun _ => 0, 0⟩

/-- `bytesOf(agentId)` -/
def Entry.bytesOf (e : Entry A I) (a : A) : Nat := (e.targets a).getD 0

/-- `addTo(key, delta)`, the map alone -/
def addTo {K : Type} [DecidableEq K] (counts : K → Int) (key : K) (delta : Int) : K → Int :=
  let n := counts key + delta
  set counts key (if n > 0 then n else 0)

/-- `change(identity, delta)` -/
def State.change (s : State κ A I) (identity : I) (delta : Int) : State κ A I :=
  if delta = 0 then s
  else
    let held := s.byIdentity identity + delta
    { s with byIdentity := set s.byIdentity identity (if held > 0 then held else 0), total := s.total + delta }

/-- `countPaths(agentId, delta, heldDelta, identity)`: `PathCounts.add` -/
def State.count (s : State κ A I) (agent : A) (delta heldDelta : Int) (identity : I) : State κ A I :=
  let counted := (s.counted agent).getD identity
  let s := if heldDelta > 0 then s.change counted heldDelta else s.change counted (-(-heldDelta))
  let agentCounts := addTo s.agentCounts agent delta
  { s with
    agentCounts
    counted := set s.counted agent (if agentCounts agent > 0 then some counted else none)
    identityCounts := addTo s.identityCounts counted delta }

/-- The path budgets, `maxPerIdentity` and `maxTotal` -/
structure Budgets where
  perIdentity : Int
  total : Int

/-- `fullBudget(…) != null` -/
def State.full (s : State κ A I) (max : Budgets) (identity : I) (bytes identityFreed totalFreed : Int) : Bool :=
  (decide (max.perIdentity < max.total) &&
    decide (s.byIdentity identity - identityFreed + bytes > max.perIdentity)) ||
  decide (s.total - totalFreed + bytes > max.total)

/-- A registration: what it says, and what the proxy finds as it comes. -/
structure Registration (A I : Type) where
  agent : A
  identity : I
  consolidated : Bool
  /-- What it holds, given the labels of the entry it joins (`charged`) -/
  bytes : Option (Entry A I) → Nat
  /-- The agents found invalidated, `isNotValid()` -/
  gone : A → Bool
  /-- The agents found to be older contexts of its launch -/
  older : A → Bool
  /-- Whether any check refuses it but the ones `register` makes -/
  refused : Bool
  /-- What the path is charged when no agent serves it, after the identity charged, `freedPaths.chargeOf(path)` -/
  keptFree : Option (I × Nat)

/-- `ConsolidatedJoin`'s `dropped`: the gone, then the stale -/
def Registration.dropped (r : Registration A I) (held : Entry A I) : List A :=
  held.agents.filter r.gone ++ held.agents.filter fun a => !r.gone a && (decide (a ≠ r.agent) && r.older a)

/-- `ConsolidatedJoin`'s `kept` -/
def Registration.kept (r : Registration A I) (held : Entry A I) : Option (Entry A I) :=
  let dropped := r.dropped held
  let live := held.agents.filter fun a => !r.gone a && !(decide (a ≠ r.agent) && r.older a)
  if dropped = [] then some held
  else if live = [] then none
  else some { held with agents := live, targets := fun a => if a ∈ dropped then none else held.targets a }

/-- `joinedBy(agentContext, entry)` -/
def Entry.joinedBy (e : Entry A I) (agent : A) (entry : Entry A I) : Entry A I :=
  { e with
    agents := if agent ∈ e.agents then e.agents else e.agents ++ [agent]
    identity := entry.identity
    targets := fun a => (entry.targets a).or (e.targets a) }

/-- The consolidated entry the registration joins, `join`'s `held` -/
def Registration.joins (r : Registration A I) (held : Option (Entry A I)) : Option (Entry A I) :=
  held.filter fun h => r.consolidated && h.consolidated

/-- What the registration holds, once `charged` -/
def Registration.charge (r : Registration A I) (held : Option (Entry A I)) : Nat :=
  r.bytes ((r.joins held).bind r.kept)

/-- `charged(…)`: the registration's own entry -/
def Registration.entry (r : Registration A I) (held : Option (Entry A I)) : Entry A I :=
  ⟨r.consolidated, [r.agent], fun a => if a = r.agent then some (r.charge held) else none, r.identity⟩

/-- The agents the registration takes off the path: those the join drops, or, of an exclusive path, every other one. -/
def Registration.displaced (r : Registration A I) : Option (Entry A I) → List A
  | none => []
  | some held =>
    if r.consolidated then r.dropped held else held.agents.filter fun a => decide (a ≠ r.agent)

/-- The entry the registration stores -/
def Registration.stored (r : Registration A I) (held : Option (Entry A I)) : Entry A I :=
  match (r.joins held).bind r.kept with
  | some kept => kept.joinedBy r.agent (r.entry held)
  | none => r.entry held

/-- What `rejection` finds the registration gives back of what agents hold on the path, each with the identity it's
counted against -/
def Registration.freed (r : Registration A I) (s : State κ A I) : Option (Entry A I) → List (Option I × Int)
  | none => []
  | some held =>
    (held.agents.filter fun a => !r.consolidated || (decide (a = r.agent) || decide (a ∈ r.dropped held))).map
      fun a => (s.counted a, (held.bytesOf a : Int))

/-- What `rejection` finds the registration gives back, `keptFree` included -/
def Registration.givenBack (r : Registration A I) (s : State κ A I) (held : Option (Entry A I)) :
    List (Option I × Int) :=
  r.freed s held ++ (r.keptFree.map fun k => (some k.1, (k.2 : Int))).toList

/-- The path budgets refuse the registration, `rejection(…) != null` -/
def Registration.pastBudget (r : Registration A I) (s : State κ A I) (max : Budgets) (held : Option (Entry A I)) :
    Bool :=
  let identity := (s.counted r.agent).getD r.identity
  let freed := r.givenBack s held
  s.full max identity (r.charge held) ((freed.filter fun f => f.1 = some identity).map (·.2)).sum
    (freed.map (·.2)).sum

/-- Whether the registration is refused -/
def Registration.isRefused (r : Registration A I) (s : State κ A I) (max : Budgets) (held : Option (Entry A I)) :
    Bool :=
  r.refused || r.gone r.agent || (held.any fun h => h.consolidated != r.consolidated) || r.pastBudget s max held

/-- The counts once the registration has taken `agents` off the path `held` was the entry of -/
def State.release (s : State κ A I) (held : Entry A I) (noIdentity : I) (agents : List A) : State κ A I :=
  agents.foldl (fun s a => s.count a (-1) (-(held.bytesOf a : Int)) noIdentity) s

/-- The counts once the registration is counted, before its entry is stored -/
def Registration.counts (r : Registration A I) (s : State κ A I) (noIdentity : I) (held : Option (Entry A I)) :
    State κ A I :=
  let released := match held with
    | some h => s.release h noIdentity (r.displaced held)
    | none => s
  let alreadyServes := held.any fun h => decide (r.agent ∈ h.agents)
  let heldDelta : Int := r.charge held - ((held.map (·.bytesOf r.agent)).getD 0 : Nat)
  released.count r.agent (if alreadyServes then 0 else 1) heldDelta (r.stored held).identity

/-- The counts once `takeBack(path)`, which `keepWaiting` calls, has given back what the path was charged. The
registration takes no agent off a path that was, so that it comes first here, not between the two parts of `counts`,
changes nothing. -/
def Registration.takeBack (r : Registration A I) (s : State κ A I) : State κ A I :=
  match r.keptFree with
  | some (i, bytes) => s.change i (-(bytes : Int))
  | none => s

/-- `addValidatedPath(…)` -/
def register (max : Budgets) (noIdentity : I) (s : State κ A I) (path : κ) (r : Registration A I) : State κ A I :=
  let held := s.entries path
  if r.isRefused s max held then s
  else
    let s := r.counts (r.takeBack s) noIdentity held
    { s with entries := set s.entries path (some (r.stored held)) }

/-- What `dropAgentFromPath(path, agentInfo, agentId)` stores -/
def Entry.without (e : Entry A I) (agent : A) : Option (Entry A I) :=
  let remaining := e.agents.filter fun a => decide (a ≠ agent)
  if remaining = [] then none
  else some { e with agents := remaining, targets := fun a => if a = agent then none else e.targets a }

/-- `dropAgentFromPath(path, agentInfo, agentId)` -/
def drop (noIdentity : I) (s : State κ A I) (path : κ) (e : Entry A I) (agent : A) : State κ A I :=
  let s := s.count agent (-1) (-(e.bytesOf agent : Int)) noIdentity
  { s with entries := set s.entries path (e.without agent) }

/-- `removePath(path, agentId)` -/
def removePath (noIdentity : I) (s : State κ A I) (path : κ) (agent : A) : State κ A I :=
  match s.entries path with
  | none => s
  | some e => if agent ∈ e.agents then drop noIdentity s path e agent else s

/-- `servedBy(agentId)`, of a map whose keys are among `keys`: each path the agent serves, with its entry -/
def servedBy (keys : List κ) (s : State κ A I) (agent : A) : List (κ × Entry A I) :=
  keys.filterMap fun p => (s.entries p).bind fun e => if agent ∈ e.agents then some (p, e) else none

/-- `removeFromPathManager(agentId)`, of a map whose keys are among `keys` -/
def sweep (keys : List κ) (noIdentity : I) (s : State κ A I) (agent : A) : State κ A I :=
  let served := if s.agentCounts agent = 0 then [] else servedBy keys s agent
  served.foldl (fun s pe => drop noIdentity s pe.1 pe.2 agent) s

/-- What changes the counts -/
inductive Op (κ A I : Type) where
  | register (path : κ) (r : Registration A I)
  | removePath (path : κ) (agent : A)
  | sweep (agent : A)
  /-- A waiting list or a metric series charged to an identity, or given back -/
  | other (identity : I) (delta : Int)

def step (keys : List κ) (max : Budgets) (noIdentity : I) (s : State κ A I) : Op κ A I → State κ A I
  | .register path r => register max noIdentity s path r
  | .removePath path agent => removePath noIdentity s path agent
  | .sweep agent => sweep keys noIdentity s agent
  | .other identity delta => s.change identity delta

/-- What the registration's path is charged while free is charged to one of `ids`, and is part of `other`. -/
def Registration.KeptIn (r : Registration A I) (ids : List I) (other : I → Int) : Prop :=
  ∀ i bytes, r.keptFree = some (i, bytes) → i ∈ ids ∧ (bytes : Int) ≤ other i

/-- `other`, once the registration has given back what its path was charged while free -/
def Registration.leaves (r : Registration A I) (other : I → Int) : I → Int :=
  match r.keptFree with
  | some (i, bytes) => set other i (other i + -(bytes : Int))
  | none => other

/-- The proxy's path map and its counts, after any registrations, unregistrations, and disconnects, of the paths
`keys` by the agents `agents` under the identities `ids`, and any changes to what the lists and series hold, `other` -/
inductive Reach (keys : List κ) (agents : List A) (ids : List I) (max : Budgets) (noIdentity : I) :
    State κ A I → (I → Int) → Prop where
  | empty : Reach keys agents ids max noIdentity State.empty (fun _ => 0)
  | register {s : State κ A I} {other : I → Int} (path : κ) (r : Registration A I) :
    Reach keys agents ids max noIdentity s other → path ∈ keys → r.agent ∈ agents → r.identity ∈ ids →
      r.KeptIn ids other →
      Reach keys agents ids max noIdentity (step keys max noIdentity s (.register path r))
        (if r.isRefused s max (s.entries path) then other else r.leaves other)
  | removePath {s : State κ A I} {other : I → Int} (path : κ) (agent : A) :
    Reach keys agents ids max noIdentity s other →
      Reach keys agents ids max noIdentity (step keys max noIdentity s (.removePath path agent)) other
  | sweep {s : State κ A I} {other : I → Int} (agent : A) :
    Reach keys agents ids max noIdentity s other →
      Reach keys agents ids max noIdentity (step keys max noIdentity s (.sweep agent)) other
  | other {s : State κ A I} {other : I → Int} (i : I) (delta : Int) :
    Reach keys agents ids max noIdentity s other → i ∈ ids → 0 ≤ other i + delta →
      Reach keys agents ids max noIdentity (step keys max noIdentity s (.other i delta))
        (set other i (other i + delta))

/-! Cases over paths, agents, and identities named by strings. -/

private def reg (agent identity : String) (consolidated : Bool) (bytes : Nat) (older gone : List String := [])
    (keptFree : Option (String × Nat) := none) : Registration String String :=
  ⟨agent, identity, consolidated, fun _ => bytes, (gone.contains ·), (older.contains ·), false, keptFree⟩

private def runs (max : Budgets) (ops : List (Op String String String)) : State String String String :=
  ops.foldl (step ["p", "q"] max "") State.empty

private def roomy : Budgets := ⟨1000, 1000⟩

-- An exclusive path's new agent takes the old one's count and bytes off its identity.
private def taken := runs roomy [.register "p" (reg "1" "x" false 10), .register "p" (reg "2" "x" false 7)]
#guard taken.agentCounts "1" == 0 && taken.identityCounts "x" == 1 && taken.byIdentity "x" == 7 && taken.total == 7
-- A consolidated path counts each agent on it, and a reconnected agent's stale connection comes off it.
private def joined := runs roomy
  [.register "p" (reg "1" "x" true 10), .register "p" (reg "2" "x" true 7), .register "p" (reg "3" "x" true 5 ["1"])]
#guard (joined.entries "p").map (·.agents) == some ["2", "3"]
#guard joined.identityCounts "x" == 2 && joined.byIdentity "x" == 12
-- An agent's paths count against the identity of its first, and a disconnect gives them all back.
private def two := runs roomy [.register "p" (reg "1" "x" false 10), .register "q" (reg "1" "y" false 7)]
#guard two.identityCounts "x" == 2 && two.identityCounts "y" == 0 && two.byIdentity "x" == 17
#guard (sweep ["p", "q"] "" two "1").total == 0 && ((sweep ["p", "q"] "" two "1").entries "q").isNone
-- A registration is checked on what it grows by: 60 in place of 50 fits a budget of 60, and 61 doesn't.
#guard (runs ⟨60, 60⟩ [.register "p" (reg "1" "x" false 50), .register "p" (reg "1" "x" false 60)]).total == 60
#guard (runs ⟨60, 60⟩ [.register "p" (reg "1" "x" false 50), .register "p" (reg "1" "x" false 61)]).total == 50
-- An agent's path, charged 20 to its identity while free, fits again where it filled the budget, as the 20 goes back,
-- which makes no room in the budget of another identity.
private def freed (identity : String) : State String String String :=
  runs ⟨60, 100⟩ [.register "q" (reg "2" "y" false 10), .other "x" 20,
    .register "p" (reg "1" identity false 60 (keptFree := some ("x", 20)))]
#guard (freed "x").byIdentity "x" == 60 && (freed "x").total == 70
#guard ((freed "y").entries "p").isNone && (freed "y").total == 30

end PathLedger

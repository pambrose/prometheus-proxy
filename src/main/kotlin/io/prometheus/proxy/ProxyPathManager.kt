package io.prometheus.proxy

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.Proxy
import io.prometheus.common.Messages.BLANK_AGENT_ID_MSG
import io.prometheus.common.Messages.BLANK_PATH_MSG
import io.prometheus.common.AgentValues.escaped
import io.prometheus.common.AgentValues.pathProblem
import io.prometheus.common.Utils.sanitizeUrl
import io.prometheus.common.AgentValues.truncate
import io.prometheus.grpc.PathRejectionCause
import io.prometheus.grpc.PathRejectionCause.CONSOLIDATION_MISMATCH
import io.prometheus.grpc.PathRejectionCause.HELD_BY_ANOTHER_AGENT
import io.prometheus.grpc.PathRejectionCause.HELD_BY_ANOTHER_IDENTITY
import io.prometheus.grpc.PathRejectionCause.INVALID_AGENT
import io.prometheus.grpc.PathRejectionCause.INVALID_PATH
import io.prometheus.grpc.PathRejectionCause.PATH_BUDGET_FULL
import io.prometheus.grpc.PathRejectionCause.PATH_FULL
import io.prometheus.grpc.PathRejectionCause.PATH_LIMIT_REACHED
import io.prometheus.grpc.UnregisterPathResponse
import io.prometheus.grpc.unregisterPathResponse
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.proxy.ProxyConstants.FAVICON_FILENAME
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Maps scrape URL paths to their registered [AgentContext] instances.
 *
 * Maintains a synchronized path map that supports both exclusive (one agent per path) and
 * consolidated (multiple agents per path) registration modes. Handles path addition, removal,
 * agent displacement, and cleanup on agent disconnect. Provides the service discovery path list
 * and plain-text diagnostics.
 *
 * @param proxy the parent [Proxy] instance
 * @param isTestMode when true, suppresses verbose logging during tests
 * @param budgets the path budgets, in bytes, every path's and one identity's, as [PathBytes.budgets] works them out
 *   from the proxy's settings; given by tests, for budgets smaller than a MiB
 * @param clock what times how long a path has been free; given by tests
 * @see AgentContext
 * @see AgentContextManager
 */
internal class ProxyPathManager(
  private val proxy: Proxy,
  private val isTestMode: Boolean,
  budgets: IdentityBytes.Budgets =
    PathBytes.budgets(
      totalMBytes = proxy.maxPathMBytes,
      identityMBytes = proxy.maxPathMBytesPerIdentity,
      identityCount = proxy.agentAuthManager.identityCount,
      maxHeap = Runtime.getRuntime().maxMemory(),
    ),
  clock: TimeSource = TimeSource.Monotonic,
) {
  data class AgentContextInfo(
    val isConsolidated: Boolean,
    // The labels the path registered with, as Proxy.pathLabels keeps them, parsed once: what the dashboard shows, its
    // links read, and /debug prints. The entry kept them as sent too, beside the parsed copy, and the dashboard parsed
    // them again on each collect for its links.
    val labels: JsonObject = Proxy.NO_LABELS,
    // Immutable: mutations replace the pathMap entry with a copy() carrying a new list, so a
    // data-class copy() can never share a still-mutating list with the stored entry.
    val agentContexts: List<AgentContext>,
    // Reported by the agent at registration: the target and source of the path's first agent, which its departure keeps
    // and /debug prints, and which follow it when it leaves (see agentTargets, which the dashboard reads). Empty when
    // the agent predates the fields.
    val targetUrl: String = "",
    val pathSource: String = "",
    // The auth identity the path's first registrant connected as, empty when agent auth is disabled. On a
    // consolidated path it is the identity every later agent must also present to join.
    val identityName: String = "",
    // [labels] as service discovery serves them, filtered once, when the path registered, which each service-discovery
    // request only copies (November #15): the same object as labels unless service discovery leaves some out. See
    // Proxy.pathLabels.
    val sdLabels: JsonObject = Proxy.NO_LABELS,
    // Each agent's own target and source, by agentId, one per agent on the path: on a consolidated path every agent
    // scrapes its own target. Kept so targetUrl and pathSource can follow the first agent when another becomes it,
    // which they once didn't, leaving a departed agent's URL beside the agent still serving the path. Labels, which
    // service discovery serves, stay the first registrant's.
    val agentTargets: Map<String, PathTarget> = emptyMap(),
    // The agents of other launches this path was taken from, or that were refused it because others hold it, which are
    // told once it's free for them, so each can register it; see PathWaiters. Only agents that read path notices, at
    // most PathWaiters.MAX_PER_PATH of them, and only as many as the path budgets have room for, which PathEntries
    // charges.
    val waiting: List<AgentContext> = [],
  ) {
    fun isNotValid() = agentContexts.all { it.isNotValid() }

    // Whether [agentContext] is among the path's agents.
    fun serves(agentContext: AgentContext) = agentContexts.any { it.agentId == agentContext.agentId }

    // What [agentId]'s registration of this path holds, as PathFootprint estimated it, or 0 when it isn't on it.
    fun bytesOf(agentId: String): Long = agentTargets[agentId]?.bytes ?: 0L

    // This entry without [agentId] among the agents waiting on it, or this entry when it isn't. A list left empty is
    // the one every entry shares, which PathFootprint.waiting charges nothing; filterNot's own empty list held bytes
    // that no budget counted.
    fun withoutWaiter(agentId: String): AgentContextInfo {
      if (waiting.none { it.agentId == agentId })
        return this
      return copy(waiting = waiting.filterNot { it.agentId == agentId }.ifEmpty { emptyList() })
    }

    // The data-class form without agentTargets or waiting, and with sdLabels only when it isn't labels. /debug prints
    // every entry inside the pathMap lock, and every agent's target, each up to maxTargetUrlLength, would multiply what
    // it prints; the first agent's is targetUrl already. What the agent reported is escaped, as AgentContext's fields
    // are, so each entry stays on one line, and whole, since it was cut as the path registered.
    override fun toString() =
      "AgentContextInfo(isConsolidated=$isConsolidated, labels=${escaped("$labels")}, agentContexts=$agentContexts, " +
        "targetUrl=${escaped(targetUrl)}, pathSource=${escaped(pathSource)}, identityName=$identityName" +
        (if (sdLabels == labels) ")" else ", sdLabels=${escaped("$sdLabels")})")

    // This entry with targetUrl and pathSource taken from its first agent. Unchanged when that agent's target isn't
    // known, as for an entry built without agentTargets.
    fun showingFirstAgent(): AgentContextInfo {
      val target = agentContexts.firstOrNull()?.let { agentTargets[it.agentId] } ?: return this
      return copy(targetUrl = target.targetUrl, pathSource = target.pathSource)
    }
  }

  // One agent's target URL and path source for a path, as its registration reported them, after bounding, and what its
  // registration holds, as PathFootprint estimated it when it registered, which its removal gives back.
  data class PathTarget(
    val targetUrl: String,
    val pathSource: String,
    val bytes: Long = 0L,
  )

  // Why addPath refused a path: the reason, for people, and the cause, which the agent decides from whether to retry.
  data class PathRejection(
    val reason: String,
    val cause: PathRejectionCause,
  )

  // What a registration says about a path besides its labels; see the AgentContextInfo fields of the same names.
  data class PathMetadata(
    val targetUrl: String = "",
    val pathSource: String = "",
    val identityName: String = "",
    // Register the path only if no live agent of another launch serves it; see reclaimRejection.
    val reclaim: Boolean = false,
  )

  // What the paths of each identity, and all of them, hold, against the path budgets (December 4 audit, #4). Each
  // agent's registrations add to it through pathCounts, each path's waiting list through pathMap, and each path's
  // metric series through ProxyMetrics.
  internal val pathBytes: PathBytes = PathBytes(budgets.total, budgets.perIdentity, logger)

  // The path map, and the paths each agent waits on, which it indexes; also the lock that guards it and the counts.
  // Changed only through its store, which keeps the index in step, and charges the waiting lists to pathBytes.
  private val pathMap = PathEntries(pathBytes)

  // How many paths each agent, and the agents of each identity, serve; guarded by pathMap, and changed only in
  // countPaths, with every change to pathMap.
  private val pathCounts = PathCounts(proxy, logger, pathBytes)

  // Adds [delta] to the paths [agentId] serves, and to its identity's: [identity], the identity of the registration,
  // when the agent serves none yet; and [heldDelta] to what its identity's paths hold. Callers MUST hold pathMap.
  private fun countPaths(
    agentId: String,
    delta: Int,
    heldDelta: Long,
    identity: String = "",
  ) = pathCounts.add(agentId, delta, identity, heldDelta)

  // The paths no agent serves that agents still wait on without having been told so; guarded by pathMap.
  private val freedPaths = FreedPaths(proxy.freedPathNoticeDelaySecs.seconds, pathBytes, clock)

  // What each registration holds, and whether it fits the budgets; guarded by pathMap, as pathCounts is.
  private val budget = PathBudget(pathBytes, pathCounts, freedPaths, proxy.pathHistory?.historySize ?: 0)

  // What a registration won't serve as sent, warned of once a minute for the agent and path, with the paths added and
  // removed, and the unregistrations refused.
  private val registrationWarnings = RegistrationWarnings(proxy, logger)

  init {
    logger.info {
      "Path budgets: ${IdentityBytes.shown(pathBytes.maxTotal)} for every path (proxy.internal.maxPathMBytes), " +
        "${IdentityBytes.shown(pathBytes.maxPerIdentity)} for one identity's (maxPathMBytesPerIdentity)"
    }
  }

  // The number of paths [agentId] serves. Callers that already hold pathMap take it again, which the JVM allows.
  internal fun pathCountFor(agentId: String): Int = synchronized(pathMap) { pathCounts.of(agentId) }

  // The number of paths the agents of [identity] serve together, empty for agents with no auth identity.
  internal fun identityPathCountFor(identity: String): Int = synchronized(pathMap) { pathCounts.ofIdentity(identity) }

  // Each identity's path count and the busiest agent's, for proxy_identity_paths and proxy_agent_paths_max: copied
  // under the lock, since PathCounts isn't thread-safe, so the gauges report them once it's let go of.
  internal fun pathCountSnapshot(): PathCounts.Snapshot = synchronized(pathMap) { pathCounts.snapshot() }

  // The number of agents on each consolidated path, for proxy_consolidated_path_agents; an exclusive path has one.
  internal fun consolidatedPathAgents(): Map<String, Int> = synchronized(pathMap) { pathMap.consolidatedAgentCounts() }

  // AgentContextInfo is deeply immutable and mutations replace the pathMap entry (never mutate in
  // place), so returning the stored instance is already an effective snapshot — no defensive copy.
  // Paths are keyed without a leading slash, the form the scrape route looks them up in; see pathKey.
  fun getAgentContextInfo(path: String): AgentContextInfo? = synchronized(pathMap) { pathMap[pathKey(path)] }

  // The registered path a scrape of [path] names, see RegisteredPath.resolve: decoded before the lock, which every
  // scrape and registration takes, as a client chooses the path, and looked up under one hold of it.
  fun registeredPath(path: String): RegisteredPath? {
    val decoded = RegisteredPath.decodedOnce(path)
    return synchronized(pathMap) { RegisteredPath.resolve(path, decoded) { pathMap[it] } }
  }

  val pathMapSize: Int
    get() = synchronized(pathMap) { pathMap.size }

  // How many times the path map, or an agent on it, has changed; see PathEntries.version.
  internal val pathMapVersion: Long
    get() = pathMap.version

  // Notes that [agentId]'s name or host name, which service discovery shows for each of its paths, may have changed:
  // only when it serves a path, as a fresh connection, which registers before its paths, doesn't.
  internal fun noteAgentChanged(agentId: String): Unit =
    synchronized(pathMap) { if (pathCounts.of(agentId) > 0) pathMap.touch() }

  // The paths [agentId] waits on, as the index has them.
  internal fun waitedPathsOf(agentId: String): Set<String> = synchronized(pathMap) { pathMap.waitedOnBy(agentId) }

  // Copy only the map to snapshot the key set under the lock; the immutable values can be shared.
  fun allPathContextInfos(): Map<String, AgentContextInfo> = synchronized(pathMap) { pathMap.toMap() }

  /**
   * Adds a path to the path map for the given agent context.
   *
   * @return null on success, or the [PathRejection] on failure.
   */
  fun addPath(
    path: String,
    labels: String,
    agentContext: AgentContext,
    metadata: PathMetadata = PathMetadata(),
  ): PathRejection? {
    require(path.isNotBlank()) { BLANK_PATH_MSG }
    formRejection(path, labels, agentContext)?.let { return it }
    val key = pathKey(path)
    val pathLabels = Proxy.pathLabels(labels, proxy.reserveJobAndInstanceLabels)
    labelCountRejection(key, pathLabels.count, agentContext)?.let { return it }
    // What boundedMetadata cut, for the warning: field names and sizes, never the values.
    val cut = mutableListOf<String>()
    val bounded = boundedMetadata(metadata, cut)
    val bytes = budget.charge(key, pathLabels.kept, pathLabels.served, bounded.targetUrl, bounded.pathSource)
    val entry =
      AgentContextInfo(
        isConsolidated = agentContext.consolidated,
        labels = pathLabels.kept,
        agentContexts = [agentContext],
        targetUrl = bounded.targetUrl,
        pathSource = bounded.pathSource,
        identityName = bounded.identityName,
        sdLabels = pathLabels.served,
        agentTargets = mapOf(agentContext.agentId to PathTarget(bounded.targetUrl, bounded.pathSource, bytes)),
      )
    val orphans = mutableListOf<AgentContext>()
    return addValidatedPath(key, agentContext, entry, bounded.reclaim, orphans).also { rejection ->
      // Warned only once the path is stored, so an agent retrying a refused registration isn't warned about each time.
      if (rejection == null)
        registrationWarnings.warn(key, agentContext, pathLabels, cut)
      // Removed only once pathMap is let go of, since a removal sweeps the context's paths under it (settleDisplaced).
      orphans.forEach { proxy.removeAgentContextIfCurrent(it, RemovalReason.REPLACED) }
    }
  }

  // [metadata] as a path's entry keeps it. The target URL is redacted, so the dashboard and /debug never show
  // credentials, even from an agent that predates agent-side redaction, and then cut to
  // proxy.internal.maxTargetUrlLength characters; the path source is cut to maxAgentFieldLength; 0 leaves either whole.
  // Each was bounded only by gRPC's 4 MiB message limit and is shown on every dashboard push and /debug page, so about
  // 100 registrations exhausted the heap (November #12). The URL is redacted first: cut first, a URL whose userinfo ran
  // past the cut lost the "@" the redaction looks for, and kept the start of its password. Adds what it cut, and how
  // long it was, to [cut].
  private fun boundedMetadata(
    metadata: PathMetadata,
    cut: MutableList<String>,
  ): PathMetadata {
    fun bounded(
      field: String,
      value: String,
      max: Int,
    ): String = truncate(value, max).also { if (it.length < value.length) cut += "$field (${value.length} characters)" }

    return metadata.copy(
      targetUrl = bounded("targetUrl", sanitizeUrl(metadata.targetUrl), proxy.maxTargetUrlLength),
      pathSource = bounded("pathSource", metadata.pathSource, proxy.maxAgentFieldLength),
    )
  }

  /**
   * Returns why [path] can't be registered as given, or null when its form and size are fine: it names no path
   * segment, it is longer than `proxy.internal.maxPathLength`, its [labels] are larger than `maxLabelsSizeBytes`, it
   * has a character no scrape's request path can carry, it has more than one segment, or it is a path the proxy
   * serves itself (the favicon, service discovery, or blitz path).
   *
   * Each check is linear in the input and takes no lock, so `registerPath` runs them before it matches the path
   * against the caller's identity globs, which must never see a path of unbounded length (October #22). [addPath]
   * runs them as well. Every reason shows at most [SHOWN_PATH_CHARS] characters of the path, escaped.
   */
  fun formRejection(
    path: String,
    labels: String,
    agentContext: AgentContext,
  ): PathRejection? {
    val key = pathKey(path)
    val shown = shownPath(key)
    // A blank path, or "/", names no path the scrape route can reach.
    if (key.isBlank())
      return rejectPath(agentContext, shown, "Invalid path: /$shown (a path segment is required)", INVALID_PATH)
    return sizeRejection(key, shown, labels, agentContext)
      ?: characterOrSegmentRejection(key, shown, agentContext)
      ?: reservedPathRejection(key, shown, agentContext)
  }

  // Rejects a path with a character no scrape could reach it by, or that makes it read as another, or that isn't the
  // one segment the scrape route, get("/*"), matches, or is a dot segment (AgentValues.pathProblem). Such a path was
  // advertised in service discovery though no scrape could reach it, or reached another of the target's host, and is
  // logged at INFO as it registers, where a line break in it let an agent forge log lines: a glob's '*' matches line
  // terminators, so the globs let it through (November #16). [key] is already stripped of its leading slash by pathKey,
  // so any slash left -- a second leading one, as in "//foo", included -- makes it a path the scrape route can't reach;
  // stripping again let "//foo" through as "foo", stored under "/foo". The reason shows [shown], the key truncated as
  // in sizeRejection, and is logged at WARN once for each agent and path, where the multi-segment check's ERROR on
  // every registration let an agent flood the log. The agent refuses such a path where it comes in.
  private fun characterOrSegmentRejection(
    key: String,
    shown: String,
    agentContext: AgentContext,
  ): PathRejection? =
    pathProblem(key)?.let { problem ->
      rejectPath(agentContext, shown, "Invalid path: /$shown ($problem)", INVALID_PATH)
    }

  // Rejects a path the scrape port answers itself: registered, it would be advertised in service discovery but could
  // never be scraped. The SD path returned the SD JSON, favicon.ico a 404, and the blitz path "42" (October #6). The SD
  // path is compared by its key, which ProxyOptions makes sure names a path with no leading slash left.
  private fun reservedPathRejection(
    key: String,
    shown: String,
    agentContext: AgentContext,
  ): PathRejection? {
    val reserved =
      when {
        key == FAVICON_FILENAME -> "the favicon path"
        proxy.options.sdEnabled && key == pathKey(proxy.options.sdPath) -> "the service discovery path"
        proxy.isBlitzRequest(key) -> "the blitz path"
        else -> return null
      }
    return rejectPath(
      agentContext,
      shown,
      "Invalid path: /$shown is $reserved, which the proxy serves itself",
      INVALID_PATH,
    )
  }

  // Rejects a path longer than proxy.internal.maxPathLength, or labels larger than maxLabelsSizeBytes; 0 turns either
  // check off. Without them a path and its labels were bounded only by gRPC's 4 MiB message limit. A long path is
  // truncated to [shown] in the reason, and in the rejection this connection remembers, so it isn't kept whole.
  private fun sizeRejection(
    key: String,
    shown: String,
    labels: String,
    agentContext: AgentContext,
  ): PathRejection? {
    val maxLength = proxy.maxPathLength
    if (maxLength > 0 && key.length > maxLength) {
      val reason = "Path /$shown is ${key.length} characters, over proxy.internal.maxPathLength ($maxLength)"
      return rejectPath(agentContext, shown, reason, INVALID_PATH)
    }
    val maxLabels = proxy.maxLabelsSizeBytes
    val labelsSize = labels.encodeToByteArray().size
    if (maxLabels in 1..<labelsSize) {
      val reason = "Labels for path /$shown are $labelsSize bytes, over proxy.internal.maxLabelsSizeBytes ($maxLabels)"
      return rejectPath(agentContext, shown, reason, INVALID_PATH)
    }
    return null
  }

  // Rejects labels that hold more than proxy.internal.maxLabelsPerPath labels, of [count]; 0 turns the check off. Each
  // label the entry keeps costs over 100 bytes besides its text, so within maxLabelsSizeBytes, 8 KiB of one-character
  // labels kept over 130 KiB a path, and a few thousand such paths, far fewer than maxPathsPerAgent, exhausted a small
  // heap. Checked once the labels are parsed, after the identity's globs, as the path limits are.
  private fun labelCountRejection(
    key: String,
    count: Int,
    agentContext: AgentContext,
  ): PathRejection? {
    val max = proxy.maxLabelsPerPath
    if (max !in 1..<count)
      return null
    val shown = shownPath(key)
    val reason = "Path /$shown has $count labels, over proxy.internal.maxLabelsPerPath ($max)"
    return rejectPath(agentContext, shown, reason, INVALID_PATH)
  }

  // Rejects a path the agent doesn't serve yet once it serves proxy.internal.maxPathsPerAgent (0 = unlimited), each
  // path adding a path-map entry, a service-discovery target, and per-path metric series. The limit is one
  // connection's, and an identity may open as many as it likes, so identityPathLimitRejection bounds the identity.
  // Callers MUST hold pathMap.
  private fun pathLimitRejection(
    agentContext: AgentContext,
    path: String,
  ): PathRejection? {
    val max = proxy.maxPathsPerAgent
    val count = pathCountFor(agentContext.agentId)
    if (max !in 1..count)
      return null
    val reason =
      "Agent ${agentContext.agentId} already serves $count paths, the proxy.internal.maxPathsPerAgent limit ($max); " +
        "path /$path refused"
    return rejectPath(agentContext, path, reason, PATH_LIMIT_REACHED)
  }

  // Rejects [agentContext]'s joining the consolidated path [path], whose agents [join] gives as the registration
  // found them, while proxy.internal.maxAgentsPerPath live agents serve it (0 = unlimited), not counting the agent's
  // own stale connections, which it takes off the path: each scrape of the path goes to every one of them, and takes a
  // slot of maxInFlightScrapeRequests each, so an identity putting many agents on a path, which then withheld their
  // answers, took many slots a scrape (December 4 audit, #11). Callers MUST hold pathMap.
  private fun agentsPerPathRejection(
    path: String,
    agentContext: AgentContext,
    join: ConsolidatedJoin?,
  ): PathRejection? {
    val max = proxy.maxAgentsPerPath
    val count = join?.kept?.agentContexts?.size ?: 0
    if (max !in 1..count)
      return null
    val reason =
      "Path /$path already has $count agents, the proxy.internal.maxAgentsPerPath limit ($max); agent " +
        "${agentContext.agentId} refused"
    return rejectPath(agentContext, path, reason, PATH_FULL)
  }

  // Rejects a path [agentContext] doesn't serve yet once the agents of [identity], the identity its paths count
  // against, serve proxy.internal.maxPathsPerIdentity paths together (0 = unlimited). maxPathsPerAgent counts one
  // connection, and an identity may open any number, each with a quota of its own. With agent auth off, or only the
  // legacy agentToken, every agent has one identity, so the limit is a total. Callers MUST hold pathMap.
  private fun identityPathLimitRejection(
    agentContext: AgentContext,
    path: String,
    identity: String,
  ): PathRejection? {
    val max = proxy.maxPathsPerIdentity
    val count = pathCounts.ofIdentity(identity)
    if (max !in 1..count)
      return null
    val agents = "The agents ${PathCounts.identityDesc(identity)}"
    val reason =
      "$agents already serve $count paths, the proxy.internal.maxPathsPerIdentity limit ($max); path /$path refused"
    return rejectPath(agentContext, path, reason, PATH_LIMIT_REACHED)
  }

  // Logs why a path was refused and returns the rejection. The first time this connection is told a cause for a path it
  // is logged at WARN; an identical repeat -- an agent retrying a rejection that can clear -- at DEBUG, so a lasting
  // conflict is reported once rather than on every retry. Mirrors AgentPathManager.logRejection. The agent is told
  // [toAgent], the reason unless it names what the agent's identity may not learn.
  private fun rejectPath(
    agentContext: AgentContext,
    path: String,
    reason: String,
    cause: PathRejectionCause,
    toAgent: String = reason,
  ): PathRejection {
    if (noteRejection(agentContext, path, reason, cause)) logger.warn { reason } else logger.debug { reason }
    return PathRejection(toAgent, cause)
  }

  /**
   * Notes that [agentContext] is told [cause] for [path], and returns whether that is news: the first time, or a cause
   * other than last time (see [AgentContext.recordRejection]). News goes in the activity feed, so the feed shows each
   * rejection once, however often the agent retries. Every rejection the feed shows passes through here, the
   * authorization one ProxyServiceImpl makes included, though each logs as it always has. A refused reclaim doesn't:
   * reclaimRejection keeps that waiting state out of the feed.
   */
  internal fun noteRejection(
    agentContext: AgentContext,
    path: String,
    reason: String,
    cause: PathRejectionCause,
  ): Boolean =
    agentContext.recordRejection(path, cause).also { news ->
      if (news) proxy.activityLog?.record(ActivityKind.PATH_REJECTED, agentContext, path, reason, group = cause.name)
    }

  // Registers [path] for [agentContext] unless a check made under the lock refuses it. [registration] is what addPath
  // built from the registration: the path's entry when the agent is its only one. [reclaim] is the registration's flag.
  // Adds to [orphans] each context the registration leaves orphaned, for addPath to remove once it lets go of the lock.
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

  // Takes the agents [join] drops off the consolidated [path] and their counts, and returns the path's entry with
  // [agentContext] joined to it as [entry], for recordRegistration to store; [join] is null for a path no agent serves.
  // A stale connection left with no paths is orphaned, as takeOverPath orphans one, and added to [orphans]. Callers
  // MUST hold pathMap.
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

  // Why a check that must hold the lock refuses [agentContext]'s registration of [path] as [entry], a [reclaim] or not,
  // or null: the path limits for a path it doesn't serve yet, and the path budgets for any. [join] is the consolidated
  // path's agents as a consolidated registration found them. A registration, or a reclaim, from a connection its agent
  // has left is refused while a newer connection of its launch serves the path (ConsolidatedJoin.supersededReason).
  // Callers MUST hold pathMap.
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

  // Why [agentContext]'s registration of [path], which it doesn't serve yet and [agentInfo] holds, as [entry], would
  // take it past maxPathsPerAgent, the path past maxAgentsPerPath, or the agents of its identity past
  // maxPathsPerIdentity, or null. A registration that takes an agent whose paths count against the same identity off
  // the path leaves that identity's count as it was, so an identity at its limit can still redeploy: an exclusive one
  // takes every agent off, and a consolidated one those [join] drops. Callers MUST hold pathMap.
  private fun quotaRejection(
    path: String,
    agentContext: AgentContext,
    agentInfo: AgentContextInfo?,
    entry: AgentContextInfo,
    join: ConsolidatedJoin?,
  ): PathRejection? {
    pathLimitRejection(agentContext, path)?.let { return it }
    agentsPerPathRejection(path, agentContext, join)?.let { return it }
    // The identity the agent's paths count against: its first path's.
    val identity = pathCounts.identityOf(agentContext.agentId) ?: entry.identityName
    val replaced = if (entry.isConsolidated) join?.dropped.orEmpty() else agentInfo?.agentContexts.orEmpty()
    val replacesOwn = replaced.any { pathCounts.identityOf(it.agentId) == identity }
    return if (replacesOwn) null else identityPathLimitRejection(agentContext, path, identity)
  }

  // Re-checks validity inside the lock: agent removal (transportTerminated / cleanup eviction / the scrape-request
  // stream ending, with the transport filter disabled) can interleave between the caller's out-of-lock
  // getAgentContext() check and here, invalidating the context. Inserting a path for an invalidated context creates a
  // permanently-dead path that no cleanup sweeps, so reject it and let the agent re-register on reconnect (finding 7).
  // Callers MUST hold pathMap.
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

  // Rejects [entry]'s registration of [path], which [agentInfo] already holds, when the two disagree on consolidation,
  // or when another identity's live agent serves the path; [join] is the consolidated path's agents as a consolidated
  // registration found them. Callers MUST hold pathMap.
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

  // Refuses [agentContext]'s reclaim of the exclusive [path] while a live agent of another launch serves it, so a
  // displaced agent takes the path back only once that agent leaves: taking it back at once is what made two agents
  // with the same exclusive path swap it every few seconds. A stale context of the agent's own launch doesn't count, so
  // takeOverPath still invalidates it. A waiting state rather than a fault, so it is logged at INFO, once, and left out
  // of the activity feed, which already has the takeover. The refused agent waits on the path's current holder, which
  // may not be the agent that took it: once freed, the path can go to a third agent before this one takes it back.
  // Callers MUST hold pathMap.
  private fun reclaimRejection(
    path: String,
    agentContext: AgentContext,
    agentInfo: AgentContextInfo,
    entry: AgentContextInfo,
  ): PathRejection? {
    if (entry.isConsolidated)
      return null
    val holder =
      agentInfo.agentContexts.firstOrNull {
        it.isValid() && it.launchId != agentContext.launchId
      } ?: return null
    val reason =
      "Path /$path is served by agentId ${holder.agentId} (${shownValue(holder.agentName)}), of another launch; " +
        "agentId ${agentContext.agentId} takes it back once that agent leaves"
    if (agentContext.recordRejection(path, HELD_BY_ANOTHER_AGENT)) logger.info { reason } else logger.debug { reason }
    // The holder the agent was told of may have left since, and the path gone to this one.
    PathWaiters.tellHolder(path, holder, [agentContext])
    return PathRejection(reason, HELD_BY_ANOTHER_AGENT)
  }

  // Has [agentContext], refused [path] because the agents of [agentInfo], its entry, hold it, told once none serves it.
  // Only an agent taking a path back from one of its own identity was, so any other registered a freed path only at its
  // next paced try, up to rejectedPathRetryMaxSecs later. A path's agents are of one identity, so any of them stands
  // for the holder. Callers MUST hold pathMap.
  private fun waitOn(
    path: String,
    agentContext: AgentContext,
    agentInfo: AgentContextInfo,
  ) {
    val waiting = PathWaiters.of(agentInfo.waiting + agentContext, agentInfo.agentContexts.first())
    if (waiting != agentInfo.waiting)
      pathMap.store(path, agentInfo.copy(waiting = waiting))
  }

  // [registered], the entry that [agentContext]'s registration of [path] makes, with the agents that still waited on
  // the path while no agent served it (see FreedPaths) waiting on [agentContext], and told so, as takeOverPath does
  // those already waiting on a path, less those that can join it there. The entry of a path that was free has nobody
  // else waiting on it. Callers MUST hold pathMap.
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

  // This consolidated path's entry with [agentContext] among its agents, as [entry] registers it. The path takes the
  // agent's identity, which differs only when every earlier agent is gone, and the agent's target joins the others. An
  // agent re-registering a path it already backs (a path listed twice in its config) replaces its own context and
  // target: a second copy would send it two requests per scrape, and Prometheus rejects the duplicate samples.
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

  // Takes every other agent off the exclusive [path], which [agentInfo] held, and their counts, and returns the path's
  // entry with [agentContext] alone on it as [entry], for recordRegistration to store; re-registering its own path is
  // neither logged nor counted. A displaced agent of another launch that reads path notices is told who holds the path,
  // and waits on it, with the agents already waiting, to be told once no agent serves it. Adds each displaced context
  // left orphaned to [orphans]. Callers MUST hold pathMap.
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

  // Takes [path], which [agentContext] took, or joined in a stale connection's place, off [displacedContext]'s count,
  // with the [bytes] its registration held, and returns whether that left it orphaned. A displaced context left with no
  // paths is orphaned only when it is a stale copy of the agent that took the path: an agent keeps its launch id across
  // reconnects, so a context of the same launch is one the agent has already left, never a live newer one, which
  // lockedRejection keeps a late registration from displacing. It is invalidated here, under the lock, and removed
  // once the registration lets go of it, as a disconnect removes a context: invalidated alone, it stayed in the context
  // manager, and a scrape it had already been sent, or a chunked transfer it had begun, waited for its eviction or its
  // timeout. An agent of another launch stays connected without paths, [told] or not.
  // Invalidating it freed nothing, since it reconnected within seconds, registered its paths again, and displaced this
  // agent in turn: two agents configured with the same exclusive path displaced each other every few seconds without
  // end. A dead context of another launch is evicted for inactivity. Callers MUST hold pathMap.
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
        "set agent.consolidated = true on each, and give each one's series a label that tells them apart$toldHint"
    }
    return false
  }

  // Counts [agentContext]'s registration of [path], with [heldDelta] more than the agent's registration of it held
  // before, stores [stored] as the path's entry in place of [held], and reports and announces the registration. The
  // activity feed has it as a take-over when it displaced another agent from the exclusive path, and as a registration
  // when it is new. Callers MUST hold pathMap, and have taken the agents the registration displaces off their counts.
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
      val added = "Added path /$path for agentId ${agentContext.agentId}"
      if (alreadyServes) logger.debug { added } else registrationWarnings.pathChanged(agentContext.agentId, path, added)
    }
    // Inside synchronized(pathMap) on purpose: tryEmit never suspends or blocks, so publishing here
    // cannot stall a registration, and the event is emitted only once the map actually reflects it.
    proxy.eventBus.emit(ProxyEvent.PathRegistered(path, agentContext.agentId))
  }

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
    failure?.let { msg -> registrationWarnings.refusedUnregister(agentId, msg) }
    return unregisterPathResponse {
      valid = failure == null
      if (failure != null) reason = "Unable to remove path /$shown - agentId $agentId doesn't serve it"
    }
  }

  // This is called on agent disconnects. Returns how many paths the agent served, which the activity feed reports.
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

  // Takes [agentId] off [path], whose entry is [agentInfo], and off the counts, removing the path once no agent is left
  // on it. Callers MUST hold pathMap.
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
        registrationWarnings.pathChanged(agentId, path, "Removed path /$path for agentId $agentId")
    } else {
      // The departing agent's target goes with it, and the path shows the target of whichever agent is now first.
      pathMap.store(
        path,
        agentInfo.copy(agentContexts = remaining, agentTargets = agentInfo.agentTargets - agentId).showingFirstAgent(),
      )
      if (!isTestMode)
        registrationWarnings.pathChanged(agentId, path, "Removed agentId $agentId from consolidated path /$path")
    }
    // A consolidated path surviving the loss of one agent is still a topology change: without the event the dashboard
    // would never be woken for it.
    proxy.eventBus.emit(ProxyEvent.PathUnregistered(path, agentId))
  }

  // Tells the agents that wait on each path that has been free long enough that it is; see FreedPaths. The proxy's
  // service loop calls it, twice a second.
  fun tellOfFreedPaths(): Unit = synchronized(pathMap) { freedPaths.tellDue() }

  fun toPlainText(): String =
    synchronized(pathMap) {
      if (pathMap.size == 0) {
        "No agents connected."
      } else {
        val maxPath = pathMap.keys.maxOfOrNull { it.length } ?: 0
        "Proxy Path Map:\n" + "Path".padEnd(maxPath + 2) + "Agent Context\n" +
          pathMap
            .toMap()
            .toSortedMap()
            .map { c -> "/${c.key.padEnd(maxPath)} ${c.value.agentContexts.size} ${c.value}" }
            .joinToString("\n\n")
      }
    }

  companion object {
    private val logger = logger {}

    // How much of an over-long path a rejection shows.
    private const val SHOWN_PATH_CHARS = 64

    // [key] as a rejection or a log line shows it: whole up to SHOWN_PATH_CHARS characters, and otherwise cut there and
    // marked "...", with its control characters escaped (November #16). See AgentValues.shownValue.
    internal fun shownPath(key: String): String = shownValue(key, SHOWN_PATH_CHARS)

    // The key a path is stored and looked up under: without its leading slash, as the scrape route (get("/*") with its
    // leading slashes dropped) looks it up. Stored with the slash, a path was advertised in service discovery yet 404ed
    // on every scrape, and "/foo" and "foo" were separate paths that the identity and consolidation checks never
    // compared. PathHistory keys its rings with it too, so its join to the registered paths holds. Only one slash is
    // stripped, unlike the route: "//foo" must reach characterOrSegmentRejection with a slash left, to be refused.
    internal fun pathKey(path: String) = path.removePrefix("/")
  }
}

package io.prometheus.agent

import io.prometheus.common.shownSummary
import io.prometheus.common.MetricBuilders.rejectionCauseLabel
import io.prometheus.common.ShownThrowable
import io.prometheus.common.runCatchingNonFatal
import com.pambrose.common.util.simpleClassName
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.Agent
import io.prometheus.agent.LostPaths.Holder
import io.prometheus.agent.discovery.DiscoveredPath
import io.prometheus.agent.filter.MetricFilter
import io.prometheus.agent.filter.PathFilters
import io.prometheus.agent.filter.QueryFilter
import io.prometheus.common.Messages.BLANK_PATH_MSG
import io.prometheus.common.Utils.defaultEmptyJsonObject
import io.prometheus.common.Utils.failureKey
import io.prometheus.common.AgentValues.labelsProblem
import io.prometheus.common.AgentValues.pathProblem
import io.prometheus.common.Utils.sanitizeUrl
import io.prometheus.common.AgentValues.shownTargetUrl
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.grpc.PathNotice
import io.prometheus.grpc.PathRejectionCause.CONSOLIDATION_MISMATCH
import io.prometheus.grpc.PathRejectionCause.HELD_BY_ANOTHER_AGENT
import io.prometheus.grpc.PathRejectionCause.HELD_BY_ANOTHER_IDENTITY
import io.prometheus.grpc.PathRejectionCause.PATH_BUDGET_FULL
import io.prometheus.grpc.PathRejectionCause.PATH_FULL
import io.prometheus.grpc.PathRejectionCause.INVALID_AGENT
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.Channel.Factory.CONFLATED
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.EnumMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import io.prometheus.grpc.PathRejectionCause

/**
 * Ownership of a registered path. [STATIC] means "not managed by discovery" — config-driven
 * `pathConfigs` entries and any manual runtime registrations — and is never touched by
 * [AgentPathManager.reconcileDiscoveredPaths]; [DISCOVERED] paths are owned (added, updated,
 * and removed) by the reconciler.
 */
internal enum class PathSource {
  STATIC,
  DISCOVERED,
}

/**
 * How many of the agent's paths wait to be tried again after a failed registration, a refusal that can clear or a
 * call the proxy never answered: a static path for [AgentPathManager.retryRejectedStaticPaths], a discovered one for
 * the next reconcile. They're the paths the agent's dashboard shows retrying, but for those the reclaim task asks for,
 * which [AgentPathManager.takenOverContexts] holds, and a registered path whose edit failed, which still serves. Read
 * from the manager's concurrent maps, never under its lock, which a reconcile holds across its calls to the proxy, so
 * the agent's metrics never wait on it.
 */
internal val AgentPathManager.retryingPathCount: Int
  get() {
    val served = (registeredPaths + takenOverContexts).mapTo(HashSet()) { it.path }
    return pathFailures.count { (path, failure) -> failure.retrying && path !in served }
  }

/**
 * Manages the agent's path registration lifecycle with the proxy.
 *
 * Loads static path configurations from the agent's HOCON config, registers each path with the
 * proxy via gRPC, and maintains a local map of path to [PathContext] (URL, labels, path ID, source).
 * Supports dynamic registration/unregistration at runtime and, via [reconcileDiscoveredPaths],
 * reconciling the [PathSource.DISCOVERED] subset against a desired set without touching the
 * [PathSource.STATIC] baseline.
 *
 * @param agent the parent [Agent] instance
 * @see AgentGrpcService
 * @see io.prometheus.agent.discovery.PathDiscoveryService
 */
internal class AgentPathManager(
  private val agent: Agent,
  // Where retry backoffs are measured; injectable so tests advance time instead of sleeping, as HttpClientCache does.
  timeSource: TimeSource = TimeSource.Monotonic,
) {
  private val agentConfigVals = agent.configVals.agent

  // The retry backoffs, each for the loop that retries its paths: Agent.retryRejectedStaticPathsForConnection for
  // static ones, whose pace the reclaims keep too, and the discovery reconcile for discovered ones. One cap bounds
  // both.
  private val maxRetryWait = agentConfigVals.internal.rejectedPathRetryMaxSecs.seconds
  private val staticPacing =
    RetryPacing(timeSource, agentConfigVals.internal.rejectedPathRetrySecs.seconds, maxRetryWait)
  private val discoveredPacing =
    RetryPacing(timeSource, agentConfigVals.discovery.reconcileIntervalSecs.seconds, maxRetryWait)

  // Each path this agent serves, by normalized path: what it points at, and whether the proxy said another agent took
  // it over (see applyNotice), until this agent takes it back or unregisters it; a reconnect keeps a taken-over path
  // (see clear). A taken-over path stays meanwhile: a scrape sent before the takeover still finds it, the discovery
  // reconcile sees an entry it has and leaves it alone, and a static path still counts as served. So is a path the
  // proxy refused this agent kept, once no agent serves it (see keepFreed). One map, so a path's takeover goes with it,
  // and a notice that marks a path it no longer has finds nothing to mark. Notices update it without pathMutex, so a
  // notice never waits on a reconcile; the wake rouses reclaimTakenOverPathsWhile.
  private val paths = ConcurrentHashMap<String, PathEntry>()
  private val reclaimWake = Channel<Unit>(CONFLATED)

  // The paths asked for only as a reclaim: every taken-over one, marked with its entry in paths, and those whose entry
  // says nothing of it any more, since another proxy gave the path back, or one refused it for good.
  private val lostPaths = LostPaths()

  // Held across a whole pass of registrations, reclaims, or unregisters, of which askAtOnce runs several at once, each
  // of another path. So it keeps one pass from another, but not a pass's calls from each other: what they touch must be
  // safe to share.
  private val pathMutex = Mutex()

  // The proxy's latest rejection of each discovered path, by normalized path; see registerDiscoveredPath. Guarded
  // by pathMutex, but for a notice, which only removes one (see keepFreed), and a pass's registrations, each of which
  // writes its path's.
  private val discoveredRejections = ConcurrentHashMap<String, DiscoveredRejection>()

  // The failure that last kept each stale discovered path registered, by normalized path, as Utils.failureKey gives
  // it; see unregisterStaleDiscoveredPaths. Guarded by pathMutex, but for a pass's unregisters, each of which writes
  // its path's.
  private val staleUnregisterFailures = ConcurrentHashMap<String, String>()

  // The discovered paths last reported for each kind of conflict; see reportConflict. Guarded by pathMutex.
  private val reportedConflicts = EnumMap<DiscoveryConflict, Set<String>>(DiscoveryConflict::class.java)

  // Each path's last failure to register, by normalized path, until it registers, is unregistered, leaves the
  // discovered set, has its refused edit undone, or the agent reconnects, for the agent's dashboard: the proxy shows
  // none of a path it refused.
  private val registrationFailures = ConcurrentHashMap<String, RegistrationFailure>()

  // Every registration, with the record of what came of it, runs in noticeGate.holding, under pathMutex.
  private val noticeGate = PathNoticeGate(::applyNotice)

  // Every scrape's lookup of the path it asks for comes through here, which looks it up by its key (see
  // requestedPathKey), so an agent behind a proxy older than #416 serves a path asked for with extra leading slashes.
  // Registration, unregistration, and the discovery reconcile read the map directly, by the keys they normalize.
  operator fun get(path: String): PathContext? = paths[requestedPathKey(path)]?.context

  // Routed through pathMutex so a dynamic registerPath racing a reconcile can't insert a stale
  // PathContext into the freshly-cleared map (finding 19). A reconnect clears first, which forgets every
  // rejection, so each static and discovered path is tried again. A path another agent took over is kept, entry and
  // all, for the reclaim task to try at once on the new connection: the proxy may have freed it meanwhile, and its
  // refusal puts the new connection on the proxy's waiting list. Its backoff starts over, as a rejected path's does:
  // kept, it left a freed path with no agent for up to rejectedPathRetryMaxSecs when that try failed. It shows as taken
  // over again in place of a refusal for another cause, which the connection that ended gave.
  suspend fun clear() =
    pathMutex.withLock {
      paths.values.removeIf { it.takenOver == null }
      rejectedStaticPaths.clear()
      discoveredRejections.clear()
      staleUnregisterFailures.clear()
      reportedConflicts.clear()
      discoveryConflicts = DiscoveryConflicts([], [])
      registrationFailures.clear()
      paths.replaceAll { _, entry ->
        entry.copy(takenOver = entry.takenOver?.let { TakenOver(it.holder, staticPacing.next(null)) })
      }
    }

  suspend fun pathMapSize(): Int = agent.grpcService.pathMapSize()

  // The proxy path the agent serves its own metrics at (agent.metrics.proxyPath, which the embedded builder's
  // agentMetricsAt sets), or null. Its source reads the agent's launch ID, and whether it's embedded, at each
  // scrape, as neither is set yet when the paths are read.
  private fun metricsProxyPathConfig(): PathConfig? =
    agent.options.metricsProxyPath.takeIf { it.isNotEmpty() }?.let { path ->
      PathConfig(
        name = path,
        path = path,
        url = IN_PROCESS_TARGET,
        labels = agent.options.metricsProxyPathLabels,
        metricsSource = AgentMetricsSource(launchId = { agent.launchId }, standalone = { !agent.isEmbedded }),
        addedBy = "agent.metrics.proxyPath",
      )
    }

  // A blank path or url could never register, and registerPaths does not catch the require() that would reject it,
  // so one config typo would fail every connect attempt. Dropped here instead, the way discovery drops its own. The
  // paths an embedded host serves in-process (EmbeddedAgentConfig.Builder.source), and the one the agent serves its own
  // metrics at (agent.metrics.proxyPath), come after the config's, and are checked with them, so one can't take a
  // configured path or use a character the proxy refuses.
  val pathConfigs: List<PathConfig> =
    agentConfigVals.pathConfigs
      .map { PathConfig(name = it.name, path = it.path, url = it.url, labels = it.labels) }
      .plus(agent.options.metricsSources)
      .plus(listOfNotNull(metricsProxyPathConfig()))
      .filter { config ->
        config.usable.also {
          if (!it)
            logger.warn {
              "Skipping pathConfigs entry ${config.quotedName}: a path and a url are required " +
                "(path='${config.path}', url='${sanitizeUrl(config.url)}')"
            }
        }
      }
      .also { configs ->
        // Keyed by normalized path, like agent.filters below, so a second entry would silently replace the first's URL.
        val duplicates = configs.groupBy { it.path.removePrefix("/") }.filterValues { it.size > 1 }
        require(duplicates.isEmpty()) {
          duplicates.entries.joinToString("; ", postfix = "; keep one") { (path, given) ->
            "Path /${shownValue(path)} is given by ${given.joinToString(" and ") { it.origin }}"
          }
        }
        // The proxy refuses a path no scrape can reach for a character in it (November #16), or for a slash left in it
        // (November 26 #11), so such an entry fails here, at startup, where it can be fixed, rather than at every
        // connect, or, for "//foo", which the proxy took as "foo", at every scrape.
        configs.forEach { c ->
          val key = c.path.removePrefix("/")
          val problem = pathProblem(key)
          require(problem == null) {
            "Path '${shownValue(c.path)}', given by ${c.origin}, is one the proxy refuses: $problem"
          }
        }
        // The proxy leaves labels it can't serve out of service discovery, so say so at startup, where it can be fixed.
        // A warning, not a failure: labels matter only to service discovery, and the path still serves scrapes.
        configs.forEach { c ->
          labelsProblem(c.labels)?.also {
            logger.warn {
              "Path /${shownValue(c.path.removePrefix("/"))}, given by ${c.origin}, has labels service discovery " +
                "will leave out: $it"
            }
          }
        }
      }
      .onEach {
        logger.info { "Proxy path /${it.path} will be assigned to ${sanitizeUrl(it.url)} with labels ${it.labels}" }
      }

  // The pathConfigs by normalized path. reconcileDiscoveredPaths skips these paths even while unregistered -- rejected
  // by the proxy and awaiting retryRejectedStaticPaths -- so a discovered entry never takes over a configured one.
  private val configuredStaticPaths: Map<String, PathConfig> = pathConfigs.associateBy { it.path.removePrefix("/") }

  // What nothing else would show, said once, at startup. An agent that will never serve a path connects all the same:
  // its settings may be outside agent { }, where SettingsSchema warns of none, since a config may define values there
  // for its substitutions. And a cap at or below a loop's interval turns that loop's backoff off (see
  // RetryPacing.backsOff). Only pathConfigs entries go through the static loop.
  init {
    if (pathConfigs.isEmpty() && !agentConfigVals.discovery.enabled)
      logger.warn {
        "The agent has nothing to serve: it has no path, no in-process source, and no discovery. If its config file " +
          "lists paths, check that they're under pathConfigs, inside agent { }"
      }
    if (pathConfigs.isNotEmpty() && !staticPacing.backsOff)
      logger.info { "Retry backoff is off for static paths: rejectedPathRetryMaxSecs <= rejectedPathRetrySecs" }
    if (agentConfigVals.discovery.enabled && !discoveredPacing.backsOff)
      logger.info { "Retry backoff is off for discovered paths: rejectedPathRetryMaxSecs <= reconcileIntervalSecs" }
  }

  private val pathFilters =
    PathFilters(agentConfigVals) { path, reason ->
      agent.activityLog?.record(AgentActivityKind.FILTER_FAILED_OPEN, path, reason, reason)
    }

  val filtersByPath: Map<String, MetricFilter> get() = pathFilters.metricFilters

  // Static paths whose last registration the proxy rejected as retryable, for retryRejectedStaticPaths to retry, each
  // with the backoff that says when its next retry is due, and the transport failure its last retry met, if any. A
  // notice that a path is free removes it, leaving it to the reclaim task (see keepFreed).
  private val rejectedStaticPaths = ConcurrentHashMap<PathConfig, StaticRetry>()

  // A proxy rejecting one path (valid=false -- e.g. the agent's identity isn't authorized for it) must not
  // abort registration of the others: that used to end the connection, and the agent then reconnected
  // forever with every path down. A connection that serves nothing (see servesNothing) isn't usable, though: the proxy
  // rejected every static path for a cause that can't clear, and no discovery runs to register another, so that fails
  // the attempt and lets EndpointFailover move on. One rejection that can clear keeps the connection, for the retry
  // task to register that path once it does: failing the attempt would reconnect every reconnectPauseSecs, and each
  // reconnect clears the backoff. So does discovery, which registers its paths only on a connection that stays up: an
  // agent whose static paths the proxy refused, its own metrics path, say, kept reconnecting and never registered one
  // (December 16 #23), while the same refusals on a later retry kept the connection. Transport failures still
  // propagate: the connection is gone. A path another agent took over counts as served.
  suspend fun registerPaths() {
    pathMutex.withLock {
      pathConfigs.askAtOnce { registerStaticPath(it, repeat = false) }
    }
    if (servesNothing)
      throw RequestFailureException("Proxy rejected all ${pathConfigs.size} static paths")
  }

  val hasRejectedStaticPaths: Boolean
    get() = rejectedStaticPaths.isNotEmpty()

  // True when static paths are configured and none is registered or taken over: every one was rejected, whether at
  // connect, on a later retry that found its rejection could no longer clear, or on a reclaim (see reclaimFailed).
  fun servesNoStaticPath(): Boolean =
    pathConfigs.isNotEmpty() &&
      pathConfigs.none { paths[it.path.removePrefix("/")]?.context?.source == PathSource.STATIC }

  /**
   * Whether this connection serves the agent nothing, and can't come to: static paths are configured, and none is
   * registered, taken over, for [reclaimTakenOverPaths] to take back, or waiting for [retryRejectedStaticPaths], and no
   * discovery runs to register another. The connection's retry and reclaim tasks each end such a connection once they
   * leave it so, as [registerPaths] fails a connect it leaves so, so the agent reconnects or fails over rather than
   * idle on a proxy that serves none of its paths.
   */
  val servesNothing: Boolean
    // The rejected paths are read first: a notice can move one from them to paths at any moment (see keepFreed), and if
    // paths were read first, both reads could miss it. Nothing moves one back while the connection lasts.
    get() = !hasRejectedStaticPaths && servesNoStaticPath() && !agentConfigVals.discovery.enabled

  // Registers a static path, keeping rejectedStaticPaths in step. Only a rejection whose cause is in RETRYABLE_CAUSES
  // stays for retrying; any other can't clear before a reconnect. repeat says whether this is a retry of a retryable
  // rejection, already logged. A transport failure propagates. A path the reclaim task has, or has taken back, is left
  // alone: one taken over that a reconnect kept (see clear), or one freed since the retry pass began (see keepFreed).
  // Callers MUST hold pathMutex.
  private suspend fun registerStaticPath(
    config: PathConfig,
    repeat: Boolean,
  ) {
    val context = contextOf(config)
    val path = context.path
    noticeGate.holding(path) {
      val isToRegister = if (repeat) rejectedStaticPaths.containsKey(config) else paths[path]?.takenOver == null
      if (!isToRegister)
        return@holding
      try {
        if (doRegisterPath(context) && repeat)
          logger.info { registeredOnceRejected(context) }
        rejectedStaticPaths -= config
      } catch (e: RequestFailureException) {
        // A null from compute removes the entry, so a rejection that can't clear drops the path from retrying. The
        // proxy answered, so the record starts with no transport failure: one that comes back is news.
        val retry =
          rejectedStaticPaths.compute(config) { _, prior ->
            if (e.retryable) StaticRetry(staticPacing.next(prior?.backoff)) else null
          }
        recordFailure(path, e, retrying = e.retryable, retryAt = retry?.backoff?.dueAt)
        logRejection(PathSource.STATIC, path, e, repeat, retry?.backoff?.wait)
      }
    }
  }

  // Retries each static path the proxy rejected as retryable. Static paths are otherwise registered only at connect,
  // but such a rejection can clear while the agent stays connected: the live agent that held the path disconnects.
  // Each path is isolated, as in reconcileDiscoveredPaths, so no failure but a JVM Error, which stops the agent, ends
  // the connection, whose other tasks already end it when it is really gone. A transport failure keeps the path for
  // retrying (see staticRetryFailed).
  suspend fun retryRejectedStaticPaths() {
    for ((config, retry) in rejectedStaticPaths.toList()) {
      // Each path waits out its own backoff; see RetryPacing.next.
      if (retry.backoff.isDue)
        runCatchingNonFatal { pathMutex.withLock { registerStaticPath(config, repeat = true) } }
          .onFailure { e -> staticRetryFailed(config, retry, e) }
    }
  }

  // Records [e], a failure that kept the proxy from answering a retry of [config], whose record was [prior] (November
  // #42). A failure on one call needn't mean the connection is gone, so the path stays for retrying: leaving it to the
  // reconnect could leave it unregistered for the rest of a connection that survives. Its backoff advances, as on a
  // rejection, since retrying on every tick cost a round trip per path per tick while the failure lasted, and each
  // time-out held the retry loop for a whole unary deadline. As in registerDiscoveredPath, the stack trace is logged
  // when a failure first appears and a repeat at DEBUG. The proxy's answer, whose message is its reason, never comes
  // here, so as in connectAgent a failure is keyed by its gRPC status code, or its class without one, not its message.
  private fun staticRetryFailed(
    config: PathConfig,
    prior: StaticRetry,
    e: Throwable,
  ) {
    val path = config.path.removePrefix("/")
    if (agent.cutShort(logger, e, "Retry of static path /$path failed"))
      return
    val failure = failureKey(e)
    val next = StaticRetry(staticPacing.next(prior.backoff), failure)
    // Only a path still waiting to be retried changes, so neither a concurrent clear() nor a notice that the path is
    // free, which leaves it to the reclaim task, is undone.
    if (rejectedStaticPaths.replace(config, next) == null)
      return
    recordFailure(path, e, retrying = true, retryAt = next.backoff.dueAt)
    val retrying = retryingIn(next.backoff.wait)
    if (prior.failure == failure)
      logger.debug { "Still failing to retry static path /$path, $retrying: ${e.shownSummary}" }
    else
      logger.warn(ShownThrowable.of(e)) { "Failed to retry static path /$path, $retrying" }
  }

  // Runs retryRejectedStaticPaths every [interval] while [active] holds -- the connection's retry task,
  // Agent.retryRejectedStaticPathsForConnection -- and returns once none is left to retry: only registerPaths adds one,
  // and it runs only at connect.
  suspend fun retryRejectedStaticPathsWhile(
    interval: Duration,
    active: () -> Boolean,
  ) {
    while (active() && hasRejectedStaticPaths) {
      delay(interval)
      retryRejectedStaticPaths()
    }
  }

  // Logs the proxy's rejection of a path. A rejection is the proxy's answer, not a fault, so it carries no stack
  // trace: one that can't clear is logged at WARN, and a retryable one at WARN the first time and at DEBUG on a
  // repeat. [retryIn] is how long the next retry waits, so a lasting conflict's log says when it will be tried again.
  private fun logRejection(
    source: PathSource,
    path: String,
    e: RequestFailureException,
    repeat: Boolean,
    retryIn: Duration?,
  ) {
    // Every refusal, the retries' repeats too, which the log and the activity feed leave out.
    agent.metrics { pathRejectionCount.labelValues(agent.launchId, rejectionCauseLabel(e.rejectionCause)).inc() }
    val kind = source.name.lowercase()
    val retrying = retryingIn(retryIn)
    if (e.retryable && repeat) {
      logger.debug { "Proxy still rejects $kind path /$path, $retrying: ${e.message}" }
      return
    }
    recordRefusal(path, e)
    if (e.retryable)
      logger.warn { "Proxy rejected $kind path /$path, $retrying: ${e.message}" }
    else
      logger.warn { "Proxy rejected $kind path /$path, not retrying: ${e.message}" }
  }

  // The proxy's refusal of [path], in the activity feed, as at WARN in the log: a refusal, and not each retry's repeat
  // of it. Grouped by the proxy's cause, as the proxy's own feed groups them, since each of its reasons names its path,
  // so a burst of paths refused for one cause is one line. A proxy that sends no cause is grouped by its reason.
  private fun recordRefusal(
    path: String,
    e: RequestFailureException,
  ) {
    val log = agent.activityLog ?: return
    val reason = ShownFailure.of(e.reason).message
    val cause = e.rejectionCause.takeUnless { it == PathRejectionCause.REJECTION_CAUSE_UNSPECIFIED }?.name ?: reason
    log.record(AgentActivityKind.PATH_REFUSED, path, reason, cause)
  }

  /**
   * Notes the proxy's [notice] about a path it took from this agent, that another agent holds it now or that no agent
   * serves it any more, or about one it refused this agent, for which only the second counts. One about any other path
   * is ignored, and one about a path this agent is registering waits (see [PathNoticeGate]). Taken over, the path shows
   * as retrying, with who holds it, until [reclaimTakenOverPaths] takes it back; freed, its next try is due at once.
   */
  fun notePathNotice(notice: PathNotice) {
    val path = notice.path.removePrefix("/")
    // A notice with no path is the proxy keeping the stream open.
    if (path.isNotEmpty())
      noticeGate.note(path, notice)
  }

  // Applies [notice], about [path], which isn't being registered; see notePathNotice.
  private fun applyNotice(
    path: String,
    notice: PathNotice,
  ) {
    val holder = Holder.of(notice)
    // Who had the path, as far as this agent knew: by its entry, which a reconnect keeps, to another proxy too, and at
    // this proxy, which another may have given the path back since.
    var known: List<Holder?> = []
    // Marks the path's own entry, so a path dropped meanwhile has nothing to mark.
    val marked =
      paths.computeIfPresent(path) { _, entry ->
        known = [entry.takenOver?.holder, lostPaths.lose(path, agent.proxyHost, holder)]
        entry.copy(takenOver = takenOverBy(holder, entry.takenOver))
      }
    val entry = marked ?: if (holder == Holder.Nobody) keepFreed(path) else null
    if (entry == null) {
      logger.debug { "Ignoring a notice about /${shownValue(path)}, a path this agent doesn't serve" }
      return
    }
    val next = if (entry.hadIt) "taking it back" else "registering it"
    when {
      holder !is Holder.Agent -> logger.info { "No agent serves path /$path any more; $next" }
      holder in known -> logger.debug { "Path /$path is still held by ${shownValue(holder.name)}" }
      else -> noteTakeover(path, holder.name)
    }
    reclaimWake.trySend(Unit)
  }

  // Keeps [path], which no agent serves any more, for the reclaim task to register, if the proxy had refused this agent
  // it for a cause that can clear, and returns its entry, or null if it hadn't. Kept as a taken-over path is, it's
  // asked for only as a reclaim, at once, and after a reconnect too: the proxy tells every agent waiting on the path
  // together, and when each registered it the usual way, one of an identity took it from another that had just got it.
  // The Go agent does the same (notePathNotice, in paths.go).
  private fun keepFreed(path: String): PathEntry? {
    val config = configuredStaticPaths[path]
    // A discovered path's rejection has a backoff only if it can clear.
    val context =
      if (config != null)
        config.takeIf { rejectedStaticPaths.containsKey(it) }?.let(::contextOf)
      else
        discoveredRejections[path]?.takeIf { it.backoff != null }?.context
    if (context == null)
      return null
    val entry = PathEntry(context, takenOverBy(Holder.Nobody, null), hadIt = false)
    // Kept before its rejection goes, so servesNothing never finds a static path in neither.
    paths[path] = entry
    lostPaths.lose(path, agent.proxyHost, Holder.Nobody)
    config?.let { rejectedStaticPaths -= it }
    discoveredRejections -= path
    registrationFailures -= path
    return entry
  }

  // The takeover a notice naming [holder] makes of [current]. With Nobody holding it, the path's next try is due at
  // once, and the backoff starts over: the proxy says so only once, so if that try fails, no agent serves the path
  // until the next. Otherwise the backoff carries on: the proxy names the holder again after each refused try, and
  // starting the backoff over would retry at its first wait for as long as the other agent holds the path.
  private fun takenOverBy(
    holder: Holder,
    current: TakenOver?,
  ): TakenOver {
    if (holder == Holder.Nobody)
      return TakenOver(holder, staticPacing.next(null))
    if (current != null && current.holder == holder)
      return current
    return TakenOver(holder, current?.backoff ?: staticPacing.afterInterval())
  }

  // Reports that the proxy gave [path] to [holder]: news, so at WARN and in the activity feed, as the proxy's own feed
  // has the takeover. So is an agent getting first a path this one was refused, then told was free: the two may need
  // the same setting. The holder is another agent's own words, so it is escaped.
  private fun noteTakeover(
    path: String,
    holder: String,
  ) {
    val shown = shownValue(holder)
    logger.warn {
      "Proxy gave path /$path to $shown, an agent of another launch; taking it back once no agent serves it. " +
        "To serve the path from both agents, set agent.consolidated = true on each, and give each one's series a " +
        "label that tells them apart"
    }
    agent.activityLog?.record(AgentActivityKind.PATH_TAKEN_OVER, path, "By $holder", holder)
    agent.metrics { pathTakeoverCount.labelValues(agent.launchId).inc() }
  }

  // Tries to take back each taken-over path whose retry is due within RECLAIM_WINDOW, as a reclaim, which the proxy
  // refuses while a live agent of another launch holds it. Each path's refusal sets its own next try, so the tries of
  // many taken-over paths spread out, and waking for each alone made every round scan them all once per path. Each
  // path is isolated, as in retryRejectedStaticPaths. Nothing is tried until a path is due: the window gathers the
  // paths due soon after it. The proxy's notice after each refused reclaim wakes the reclaim task, and a pass that
  // tried any path due within the window tried one just refused again at once when its backoff was no longer than the
  // window, as with rejectedPathRetryMaxSecs = 1, as fast as the proxy could refuse it (November 26 #12). Several are
  // tried at once, since an agent that took many paths frees them all as it leaves, and none is served until its turn.
  suspend fun reclaimTakenOverPaths() {
    if (paths.values.none { it.takenOver?.backoff?.isDue == true })
      return
    pathMutex.withLock {
      paths.filterValues { it.reclaimDueIn <= RECLAIM_WINDOW }.keys.askAtOnce { path ->
        noticeGate.holding(path) {
          // Told again since the pass began: the latest entry decides.
          val current = paths[path]
          val tried = current?.takenOver ?: return@holding
          runCatchingNonFatal { doRegisterPath(current.context) }
            .onSuccess { logger.info { current.reclaimedLine } }
            .onFailure { e -> reclaimFailed(current, tried, e) }
        }
      }
    }
  }

  // Records [e], the failure of a reclaim of [current] tried as [tried]. A refusal that can't clear drops the path,
  // which then shows as refused, as at connect, and a connection it leaves serving nothing ends (see
  // reclaimTakenOverPathsWhile). The path is still lost, so whatever asks for it next, such as the next connection,
  // asks for it as a reclaim (see LostPaths). INVALID_AGENT doesn't drop it: the proxy has already dropped this
  // connection's context, so the connection is ending, and the takeover stays for the next connection to reclaim.
  // Anything else keeps it taken over and waits longer before the next try, unless a notice held meanwhile then says
  // it's free. The proxy's refusal while another agent holds the path is what the takeover already shows, so it is
  // logged at DEBUG; INVALID_AGENT, which keeps the path, at INFO (see noteContextDropped); one for another cause, such
  // as an agent of another identity that took the path once it was free, shows as the proxy gave it, and is logged at
  // WARN once. Callers MUST hold pathMutex, and be in noticeGate.holding.
  private fun reclaimFailed(
    current: PathEntry,
    tried: TakenOver,
    e: Throwable,
  ) {
    val path = current.context.path
    val source = current.context.source
    val rejection = e as? RequestFailureException
    if (rejection?.dropsTakeover == true) {
      paths -= path
      recordFailure(path, e, retrying = false, retryAt = null)
      logRejection(source, path, rejection, repeat = false, retryIn = null)
      return
    }
    val cause = rejection?.rejectionCause
    val updated = tried.refusedFor(rejection, staticPacing.next(tried.backoff))
    paths[path] = current.copy(takenOver = updated)
    val retryIn = updated.backoff.wait
    // A refusal while another agent holds the path is a repeat of what the takeover shows, whatever came before.
    val repeat = cause == HELD_BY_ANOTHER_AGENT || tried.refusal == cause
    when {
      rejection == null -> logger.debug { "Failed to take back /$path, ${retryingIn(retryIn)}: ${e.simpleClassName}" }
      cause == INVALID_AGENT -> noteContextDropped(path, rejection, repeat)
      else -> logRejection(source, path, rejection, repeat, retryIn)
    }
  }

  // Reports the proxy's refusal of a reclaim of [path] as INVALID_AGENT, [e]: it has dropped this connection's context,
  // and the path stays taken over, for the next connection to take back (see reclaimFailed). Counted as every refusal
  // is, and logged at INFO, at DEBUG on a [repeat]. It went through logRejection, which logged that the agent wasn't
  // retrying the path, at WARN on every try, and told the activity feed so, while the agent kept it to take back and
  // its dashboard showed it retrying (December 16 #29).
  private fun noteContextDropped(
    path: String,
    e: RequestFailureException,
    repeat: Boolean,
  ) {
    agent.metrics { pathRejectionCount.labelValues(agent.launchId, rejectionCauseLabel(e.rejectionCause)).inc() }
    if (repeat)
      logger.debug { "Proxy still has no context for this connection; taking back /$path on the next one" }
    else
      logger.info { "Proxy dropped this connection's context; taking back /$path on the next connection: ${e.message}" }
  }

  // Runs reclaimTakenOverPaths while [active] holds -- the connection's reclaim task, which Agent.launchConnectionTasks
  // starts -- sleeping until the next path's try is due, or until a notice, with none taken over. It slept until a
  // second before, RECLAIM_WINDOW, which tried every path a second early, and with rejectedPathRetryMaxSecs = 1, never
  // slept at all (November 26 #12). It returns once a refusal that can't clear has dropped the last path that kept the
  // connection worth having (see servesNothing), which ends the connection, as the static retry task's return does:
  // it slept on, waiting for a notice about a path it no longer had, and the agent stayed connected to a proxy serving
  // none of its paths, never reconnecting or failing over (November 26 #13).
  suspend fun reclaimTakenOverPathsWhile(active: () -> Boolean) {
    while (active()) {
      val wait = paths.values.minOfOrNull { it.reclaimDueIn }?.takeIf { it.isFinite() }
      when {
        wait == null -> reclaimWake.receive()
        wait > Duration.ZERO -> withTimeoutOrNull(wait) { reclaimWake.receive() }
      }
      reclaimTakenOverPaths()
      if (servesNothing) {
        logger.warn { "Proxy refused a taken-over static path for good, and serves no other; ending the connection" }
        return
      }
    }
  }

  suspend fun registerPath(
    pathVal: String,
    url: String,
    labels: String = "{}",
    metricsSource: MetricsSource? = null,
  ) = pathMutex.withLock {
    val context = contextOf(pathVal, url, labels, PathSource.STATIC, metricsSource)
    noticeGate.holding(context.path) { doRegisterPath(context) }
  }

  suspend fun unregisterPath(pathVal: String) = pathMutex.withLock { doUnregisterPath(pathVal) }

  /**
   * Reconciles the [PathSource.DISCOVERED] paths so the registered set matches [desired].
   *
   * Runs the whole diff-and-apply under [pathMutex] so it is atomic with respect to any other
   * register/unregister/clear call. Registers desired paths not yet present, unregisters discovered
   * paths no longer desired, and re-registers a discovered path whose URL or labels changed. A
   * desired path colliding with a [PathSource.STATIC] path, or with a configured static path the proxy
   * rejected, is skipped (static wins). Each per-path operation is isolated, so one failing path does
   * not abort the rest of the reconcile, unless it fails with a JVM Error, which is rethrown to stop the agent. A
   * failure is retried on the next call (reconcile is idempotent), except a rejection: one that can clear waits out its
   * backoff, and one that can't isn't retried as it stands; see [registerDiscoveredPath].
   */
  suspend fun reconcileDiscoveredPaths(desired: List<DiscoveredPath>) =
    pathMutex.withLock {
      val desiredByPath = desiredDiscoveredPaths(desired)

      // Forget the rejections of paths no longer desired, before the stale ones are listed: the proxy can say meanwhile
      // that one is free, and keepFreed, finding its rejection, would keep it to take back until the next reconcile.
      discoveredRejections.keys.retainAll(desiredByPath.keys)
      // And their registration failures: every recorded failure is a configured path's or a desired discovered one's.
      registrationFailures.keys.retainAll { it in configuredStaticPaths || it in desiredByPath }
      // And that a path was lost, for one the proxy then refused for good: one in paths forgets it as it's dropped.
      lostPaths.retain { it in configuredStaticPaths || it in desiredByPath || paths.containsKey(it) }

      unregisterStaleDiscoveredPaths(desiredByPath.keys)

      // Re-register changed discovered paths, and only then register new ones (see registerDiscoveredPath). A
      // consolidated agent's changed path is off the proxy for a moment, and a new one asked for meanwhile could take
      // its place under the proxy's limit on an agent's paths, a refusal that isn't retried.
      val (known, new) = desiredByPath.entries.partition { (path, _) -> paths.containsKey(path) }
      for (entries in [known, new]) {
        entries.askAtOnce { (path, entry) ->
          noticeGate.holding(path) { reconcileDiscoveredEntry(path, entry) }
        }
      }
    }

  // Registers the desired [entry] for [path] unless the path already points at it. A taken-over path's edit is only
  // kept, for its reclaim to register: registered the usual way, the path would be taken back from the agent holding
  // it. Callers MUST hold pathMutex, and be in noticeGate.holding.
  private suspend fun reconcileDiscoveredEntry(
    path: String,
    entry: DiscoveredPath,
  ) {
    val current = paths[path]
    val context = contextOf(path, entry.url, entry.labels, PathSource.DISCOVERED)
    // Unchanged, or put back after an edit the proxy refused: the refusal goes with the edit, which is tried at once if
    // it's made again.
    if (current?.context?.pointsWhere(context) == true) {
      discoveredRejections -= path
      registrationFailures -= path
      return
    }
    if (current?.takenOver != null)
      paths[path] = current.copy(context = context)
    else
      registerDiscoveredPath(context, isEdit = current != null)
  }

  // The desired discovered entries keyed by normalized path, the last one winning for a path listed twice. An entry
  // colliding with a static path is dropped (static wins). So is one a source should have dropped as unusable, which
  // FileDiscoverySource does, and reports: a key with a slash left, as "//foo" gives, would lose it again when
  // registered, and be registered on every reconcile under a key it isn't kept by (November 26 #11). Callers MUST hold
  // pathMutex.
  private fun desiredDiscoveredPaths(desired: List<DiscoveredPath>): Map<String, DiscoveredPath> {
    val desiredByPath = LinkedHashMap<String, DiscoveredPath>()
    val collisions = LinkedHashSet<String>()
    val duplicates = LinkedHashSet<String>()
    for (entry in desired.filter { it.usable }) {
      val path = entry.path.removePrefix("/")
      if (isStaticPath(path)) {
        collisions += path
        continue
      }
      if (path in desiredByPath)
        duplicates += path
      desiredByPath[path] = entry
    }
    reportConflict(DiscoveryConflict.COLLISION, collisions)
    reportConflict(DiscoveryConflict.DUPLICATE, duplicates)
    return desiredByPath
  }

  // Whether [path] belongs to the static baseline: configured in pathConfigs, registered or not (see
  // configuredStaticPaths), or registered at runtime. Callers MUST hold pathMutex.
  private fun isStaticPath(path: String): Boolean =
    path in configuredStaticPaths || paths[path]?.context?.source == PathSource.STATIC

  // Unregisters the DISCOVERED paths no longer [desired]. Callers MUST hold pathMutex. A failure keeps its path for the
  // next reconcile to retry, so one that lasts repeats on every reconcile: its stack trace is logged when it first
  // appears for the path, and a repeat at DEBUG, as registerDiscoveredPath does (November #42). doUnregisterPath
  // handles the proxy's answer itself, so only a failure that kept the proxy from answering comes here, keyed, as in
  // connectAgent, by its gRPC status code, or its class without one, not by a message that can change every attempt.
  private suspend fun unregisterStaleDiscoveredPaths(desired: Set<String>) {
    val stale =
      paths.mapNotNullTo(HashSet()) { (path, entry) ->
        path.takeIf { entry.context.source == PathSource.DISCOVERED && path !in desired }
      }
    // Forget the failures of paths no longer stale: unregistered, desired again, or no longer discovered.
    staleUnregisterFailures.keys.retainAll(stale)
    stale.askAtOnce { path ->
      runCatchingNonFatal { doUnregisterPath(path) }
        .onSuccess { staleUnregisterFailures -= path }
        .onFailure { e ->
          if (agent.cutShort(logger, e, "Unregister of discovered path /$path failed"))
            return@onFailure
          val failure = failureKey(e)
          if (staleUnregisterFailures.put(path, failure) == failure)
            logger.debug { "Still failing to unregister discovered path /$path: ${e.shownSummary}" }
          else
            logger.warn(ShownThrowable.of(e)) { "Failed to unregister discovered path /$path" }
        }
    }
  }

  // Reports the discovered [paths] in [conflict]. The discovery file is re-read every reconcile, so the set is logged
  // at WARN only when it changes -- as FileDiscoverySource.reportUnusable does for unusable entries -- and at DEBUG
  // otherwise. Callers MUST hold pathMutex.
  private fun reportConflict(
    conflict: DiscoveryConflict,
    paths: Set<String>,
  ) {
    val reported = reportedConflicts.put(conflict, paths).orEmpty()
    if (paths != reported)
      discoveryConflicts =
        DiscoveryConflicts(
          collisions = reportedConflicts[DiscoveryConflict.COLLISION].orEmpty().sorted(),
          duplicates = reportedConflicts[DiscoveryConflict.DUPLICATE].orEmpty().sorted(),
        )
    val shown = paths.map { "/$it" }
    when {
      paths == reported -> if (paths.isNotEmpty()) logger.debug { conflict.unchanged(shown) }
      paths.isEmpty() -> logger.info { conflict.cleared }
      else -> logger.warn { conflict.changed(shown) }
    }
  }

  // Registers, or re-registers, one discovered path; see reconcileDiscoveredEntry. The failure is recorded in
  // discoveredRejections, and a rejection whose cause can't clear (see RETRYABLE_CAUSES) isn't tried again until the
  // entry's URL or labels change, it leaves the desired set and returns, or the agent reconnects. One that can clear
  // is retried once its backoff is up (see RetryPacing.next). Any other failure is still retried on the next reconcile,
  // and its stack trace is logged once rather than on every one.
  private suspend fun registerDiscoveredPath(
    context: PathContext,
    isEdit: Boolean,
  ) {
    val path = context.path
    // A changed URL or labels leaves prior null, so an edited entry is tried at once.
    val prior = discoveredRejections[path]?.takeIf { it.context.pointsWhere(context) }
    if (prior?.mayRetryNow == false)
      return
    // An edit is registered again as a reclaim, so it never takes the path from an agent that took it meanwhile. An
    // exclusive path is replaced in place, as every proxy replaces an agent's own registration of one: unregistering it
    // first let an agent waiting on it take it in between. A proxy keeps a consolidated path's labels, so that one is
    // unregistered first. The agents waiting on it, of another identity or not consolidated, aren't told it's free
    // until it has been for a while (the proxy's freedPathNoticeDelaySecs), so it's still free when this one asks.
    runCatchingNonFatal {
      if (isEdit && agent.options.consolidated)
        doUnregisterPath(path)
      doRegisterPath(context, reclaim = isEdit)
    }.onSuccess {
      discoveredRejections -= path
    }.onFailure { e ->
      if (agent.cutShort(logger, e, "Registration of discovered path /$path failed"))
        return@onFailure
      val record = DiscoveredRejection.of(context, e, discoveredPacing.next(prior?.backoff))
      discoveredRejections[path] = record
      recordFailure(path, e, retrying = record.retryable, retryAt = record.backoff?.dueAt)
      val repeat = prior?.failure == record.failure
      if (e is RequestFailureException)
        logRejection(PathSource.DISCOVERED, path, e, repeat, record.backoff?.wait)
      else if (repeat)
        logger.debug { "Still failing to register discovered path /$path: ${e.shownSummary}" }
      else
        logger.warn(ShownThrowable.of(e)) { "Failed to register discovered path /$path" }
    }
  }

  // The static path [config] configures, as doRegisterPath takes it.
  private fun contextOf(config: PathConfig): PathContext =
    contextOf(config.path, config.url, config.labels, PathSource.STATIC, config.metricsSource)

  // A path pointing at [url], or at an embedded host's [metricsSource], not registered yet, as doRegisterPath takes it.
  private fun contextOf(
    pathVal: String,
    url: String,
    labels: String,
    source: PathSource,
    metricsSource: MetricsSource? = null,
  ): PathContext {
    require(pathVal.isNotBlank()) { BLANK_PATH_MSG }
    require(url.isNotBlank()) { "Blank URL" }

    val path = pathVal.removePrefix("/")
    val labelsJson = labels.defaultEmptyJsonObject()
    val queryFilter = pathFilters.queryFilters[path]
    return PathContext(0L, path, url, labelsJson, source, filtersByPath[path], queryFilter, metricsSource)
  }

  // Registers [context] with the proxy, records it, and returns true. A lost path is registered as a reclaim, by
  // whichever route registers it (see LostPaths), and the proxy accepting it ends its takeover. So is another path when
  // [reclaim] asks. A reclaim refused because another agent holds the path leaves it waiting as taken over, and this
  // returns false, or throws the refusal if it waited so already (see waitForPath). Callers MUST hold pathMutex, which
  // isn't reentrant, so this can't take it, and be in noticeGate.holding, which this checks.
  private suspend fun doRegisterPath(
    context: PathContext,
    reclaim: Boolean = false,
  ): Boolean {
    val path = context.path
    check(noticeGate.isHolding(path)) { "Path /$path is being registered without holding back its notices" }
    val asReclaim = reclaim || path in lostPaths
    val ask = if (asReclaim) agent.grpcService::reclaimPathOnProxy else agent.grpcService::registerPathOnProxy
    val pathId =
      try {
        ask(path, context.labels, context.url, context.source.name).pathId
      } catch (e: RequestFailureException) {
        if (!asReclaim || e.rejectionCause != HELD_BY_ANOTHER_AGENT)
          throw e
        waitForPath(context, e)
        return false
      }
    recordRegistered(context, pathId)
    return true
  }

  // Records [context], which the proxy has just registered as [pathId].
  private fun recordRegistered(
    context: PathContext,
    pathId: Long,
  ) {
    val path = context.path
    // Whether a filter attached is only knowable here, where the path is actually resolved -- which is
    // why it is reported here rather than cross-checked against pathConfigs at construction time, a
    // baseline that by definition cannot see discovered or runtime-registered paths. Absence of the
    // suffix on a path you configured a filter for means the two path strings do not match.
    val sourceName = context.source.name
    if (!agent.isTestMode) {
      logger.info {
        "Registered ${shownTargetUrl(context.url)} as /$path with labels ${shownLabels(context.labels)} " +
          "(${sourceName.lowercase()})" + pathFilters.shownFor(path)
      }
    }
    paths[path] = PathEntry(context.copy(pathId = pathId))
    lostPaths.accepted(path, agent.proxyHost)
    registrationFailures -= path
    agent.activityLog?.record(AgentActivityKind.PATH_REGISTERED, path, sourceName.lowercase(), sourceName)
  }

  // Keeps [context] as a path another agent took over, as the proxy's refusal [e] of its reclaim says, for the reclaim
  // task to take back once no agent serves it. One already kept so is the reclaim task's, for which this throws [e].
  // Either way the path is lost at this proxy, whose notice of that the agent may never read. The notice, which names
  // the holder, follows, and reports the takeover, so the refusal is logged as a repeat. But if this proxy named the
  // holder before, as when the agent is back from another proxy, where it had the path, the notice is the repeat, and
  // only the refusal says the path isn't served. Callers MUST hold pathMutex.
  private fun waitForPath(
    context: PathContext,
    e: RequestFailureException,
  ) {
    val path = context.path
    val known = lostPaths.lose(path, agent.proxyHost, Holder.Unnamed)
    val current = paths[path]
    if (current?.takenOver != null)
      throw e
    val takenOver = TakenOver.unnamed(e, staticPacing.afterInterval())
    // An edited path, which this agent had until now, is still in paths
    paths[path] = PathEntry(context, takenOver, hadIt = current != null)
    reclaimWake.trySend(Unit)
    logRejection(context.source, path, e, repeat = known !is Holder.Agent, retryIn = takenOver.backoff.wait)
  }

  // Lock-free unregistration body; callers MUST hold pathMutex (see doRegisterPath).
  private suspend fun doUnregisterPath(pathVal: String) {
    require(pathVal.isNotBlank()) { BLANK_PATH_MSG }

    val path = pathVal.removePrefix("/")
    // The proxy rejects an unregister (valid=false) only when it no longer maps this path to this agent: the path
    // is gone, or another agent now holds it. The local entry is stale either way, so it is removed below. Keeping
    // it made reconcile retry forever and blocked a changed URL from ever applying. Transport failures still
    // propagate and keep the entry, so the next reconcile retries them. A taken-over path is asked about too, since
    // the notice that marked it can be stale; the proxy's refusal is expected there, so it isn't logged at WARN.
    try {
      agent.grpcService.unregisterPathOnProxy(path)
    } catch (e: RequestFailureException) {
      if (paths[path]?.takenOver != null)
        logger.debug { "Proxy no longer holds taken-over path /$path for this agent: ${e.message}" }
      else
        logger.warn { "Proxy no longer holds /$path for this agent; removing the local entry: ${e.message}" }
    }
    dropLocally(path)
  }

  // Forgets [path], with its takeover, that it was lost, and its last failure, as an unregister ends: added again, it's
  // registered as a path newly configured is. Callers MUST hold pathMutex.
  private fun dropLocally(path: String) {
    val entry = paths.remove(path)
    lostPaths.forget(path)
    registrationFailures -= path
    if (entry == null) {
      logger.info { "No path value /$path found when unregistering" }
      return
    }
    if (!entry.hadIt) {
      logger.info { "No longer waiting for path /$path" }
      return
    }
    val pathContext = entry.context
    if (!agent.isTestMode)
      logger.info { "Unregistered /$path for ${shownTargetUrl(pathContext.url)}" }
    val source = pathContext.source.name
    agent.activityLog?.record(AgentActivityKind.PATH_UNREGISTERED, path, source.lowercase(), source)
  }

  // Records [e], the latest failure to register [path], for the agent's dashboard. The proxy's answer is a refusal,
  // whose reason is its own words; anything else kept the proxy from answering. [retryAt] is when the next try is due,
  // null for the next tick of the loop that retries it, or for no retry.
  private fun recordFailure(
    path: String,
    e: Throwable,
    retrying: Boolean,
    retryAt: TimeMark?,
  ) {
    val refused = e is RequestFailureException
    val failure = if (refused) ShownFailure.of(e.reason) else ShownFailure.of(e)
    registrationFailures[path] = RegistrationFailure(failure, refused, retrying, retryAt)
  }

  /** Every path registered with the proxy now: not one another agent took over. */
  val registeredPaths: List<PathContext>
    get() = paths.values.mapNotNull { entry -> entry.context.takeIf { entry.takenOver == null } }

  /**
   * The paths the proxy said another agent took over, which this agent takes back once no agent serves them, and those
   * it refused this agent, then said were free, until this agent gets them.
   */
  val takenOverContexts: List<PathContext>
    get() = paths.values.mapNotNull { entry -> entry.context.takeIf { entry.takenOver != null } }

  /**
   * Each path's last failure to register, by normalized path, until it registers (see [RegistrationFailure]), and each
   * taken-over path's takeover, or the proxy's refusal of its last try for another cause.
   */
  val pathFailures: Map<String, RegistrationFailure>
    get() = registrationFailures + paths.mapNotNull { (path, entry) -> entry.takenOver?.let { path to it.shown } }

  /**
   * The discovered paths last found colliding with a static path, and those the discovery file lists twice. A plain
   * read, kept by reportConflict as it reports them, so the agent's dashboard never waits on [pathMutex], which a
   * reconcile holds across its calls to the proxy.
   */
  @Volatile
  var discoveryConflicts = DiscoveryConflicts([], [])
    private set

  /**
   * A path's last failure to register, for the agent's dashboard.
   *
   * @param reason the proxy's reason, for a refusal, or what kept the proxy from answering, and when
   * @param refused whether the proxy answered, refusing the path
   * @param retrying whether the path is tried again before the agent reconnects
   * @param retryAt when the next try is due, or null for the next tick of the loop that retries it, or for no retry
   * @param takenOver whether the proxy gave the path to another agent, which this one takes it back from once it leaves
   */
  data class RegistrationFailure(
    val reason: ShownFailure,
    val refused: Boolean,
    val retrying: Boolean,
    val retryAt: TimeMark?,
    val takenOver: Boolean = false,
  )

  /** The discovered paths in conflict, by normalized path: [collisions] with static paths, and [duplicates]. */
  data class DiscoveryConflicts(
    val collisions: List<String>,
    val duplicates: List<String>,
  )

  // The paths discovery registered, for the agent's debug page: toPlainText lists only the static config, so a
  // discovery-only agent showed nothing at all. Each URL is shown as the log lines show it, escaped: the discovery
  // file's writer chooses it, and the page has an entry a line, so a line break in it forged entries. A registered
  // path can't hold one (pathProblem), and the page shows no labels.
  fun discoveredToPlainText(): String {
    val discovered = paths.values.map { it.context }.filter { it.source == PathSource.DISCOVERED }.sortedBy { it.path }
    if (discovered.isEmpty())
      return "Discovered Paths: none"
    val maxPath = discovered.maxOf { it.path.length }
    return "Discovered Paths:\n" +
      discovered.joinToString("\n") { "/${it.path.padEnd(maxPath)} ${shownTargetUrl(it.url)}" }
  }

  fun toPlainText(): String {
    val maxName = pathConfigs.maxOfOrNull { it.quotedName.length } ?: 0
    val maxPath = pathConfigs.maxOfOrNull { it.path.length } ?: 0
    return "Agent Path Configs:\n" + "Name".padEnd(maxName + 1) + "Path".padEnd(maxPath + 2) + "URL\n" +
      pathConfigs.joinToString("\n") { c ->
        "${c.quotedName.padEnd(maxName)} /${c.path.padEnd(maxPath)} ${sanitizeUrl(c.url)}"
      }
  }

  companion object {
    private val logger = logger {}

    // The rejection causes that clear while the agent stays connected: a live agent holds the path, or fills it, and it
    // leaves eventually, or the proxy's path budget is full, and other paths go. No other cause does, including none (a
    // proxy predating the field) and one this agent doesn't know. docs/AGENT_PROTOCOL.md lists them, for an agent in
    // another language (AgentProtocolDocTest).
    internal val RETRYABLE_CAUSES: Set<PathRejectionCause> =
      [HELD_BY_ANOTHER_IDENTITY, CONSOLIDATION_MISMATCH, HELD_BY_ANOTHER_AGENT, PATH_FULL, PATH_BUDGET_FULL]

    // How soon after a path that's due the others are tried in its pass; see reclaimTakenOverPaths.
    private val RECLAIM_WINDOW = 1.seconds

    // How a log line says when a path is retried, given its backoff's [wait]. A zero wait means the next tick of the
    // retry loop, which is what "retrying" has always meant here.
    private fun retryingIn(wait: Duration?): String =
      if (wait == null || wait == Duration.ZERO) "retrying" else "retrying in $wait"

    // The log line for a path the proxy had refused this agent, and now took.
    private fun registeredOnceRejected(context: PathContext): String =
      "Registered ${context.source.name.lowercase()} path /${context.path} after the proxy had rejected it"

    // How many characters a log line keeps of a path's labels: a few dozen label pairs.
    private const val SHOWN_LABELS_CHARS = 512

    // A path's [labels] as a log line shows them, escaped and cut, as shownTargetUrl shows its target URL. A discovered
    // path's are the discovery file writer's text, which the agent registers as written, so a line break in either
    // forged lines in the log (December 16 #28); a static path's, the operator's, are shown the same way.
    private fun shownLabels(labels: String): String = shownValue(labels, SHOWN_LABELS_CHARS)

    // Whether a refused reclaim drops the takeover: a refusal that can't clear, but not INVALID_AGENT, which says the
    // proxy has already dropped this connection's context; see reclaimFailed.
    private val RequestFailureException.dropsTakeover: Boolean
      get() = !retryable && rejectionCause != INVALID_AGENT

    private val RequestFailureException.retryable: Boolean
      get() = rejectionCause in RETRYABLE_CAUSES

    /**
     * The key [path], a path a scrape asks for, is registered under: [path] without its leading slashes. A current
     * proxy sends the key itself, since its scrape route drops every leading slash (#416). One older than that dropped
     * only the first, so asked for `//orders_metrics` it sends `/orders_metrics`. No key starts with a slash:
     * contextOf drops one, and the proxy refuses a path with a slash left in it, so stripping them all loses no
     * path a lookup as given would have found.
     */
    internal fun requestedPathKey(path: String): String = path.trimStart('/')
  }

  // The last failure to register a discovered entry. [retryable] says whether the entry is tried again as it stands;
  // [failure] identifies the failure, as Utils.failureKey gives it, so a repeat is logged at DEBUG instead of a fresh
  // stack trace. Only that comparison reads it: the log lines take the full message from the exception itself.
  private data class DiscoveredRejection(
    // The path as it was refused; an edited entry starts over.
    val context: PathContext,
    val retryable: Boolean,
    val failure: String,
    // Null when the failure was not a rejection, which is not backed off; see DiscoveredRejection.of.
    val backoff: RetryBackoff?,
  ) {
    // Whether the entry may be tried again now: never after a rejection that can't clear, and after one that can only
    // once its backoff is up (see RetryPacing.next). A failure that wasn't a rejection has no backoff to wait out.
    val mayRetryNow: Boolean get() = retryable && backoff?.isDue != false

    companion object {
      // The record of [e], the latest failure to register [context], a discovered path. Only a rejection is backed off,
      // by [next]: any other failure never reached the proxy, so it keeps the reconcile's pace. The failure is recorded
      // by gRPC status code, or by class and message without one: a deadline's description carries its elapsed time, so
      // recording the message made every timeout a new failure, and each logged a WARN with its stack trace (November
      // #39). A rejection keeps its message, the proxy's reason, so one for another reason is still news.
      fun of(
        context: PathContext,
        e: Throwable,
        next: RetryBackoff,
      ): DiscoveredRejection {
        val rejection = e as? RequestFailureException
        // Every failure but a rejection that can't clear is retried.
        val retryable = rejection?.retryable != false
        val backoff = next.takeIf { rejection?.retryable == true }
        return DiscoveredRejection(context, retryable, failureKey(e, withMessage = true), backoff)
      }
    }
  }

  // The two ways a discovered entry can conflict, each with how reportConflict words it.
  private enum class DiscoveryConflict(
    val changed: (List<String>) -> String,
    val unchanged: (List<String>) -> String,
    val cleared: String,
  ) {
    // An entry for a static path, which keeps it.
    COLLISION(
      changed = { "Discovered paths $it collide with static paths; keeping the static entries" },
      unchanged = { "Discovered paths still collide with static paths: $it" },
      cleared = "No discovered path collides with a static path any more",
    ),

    // A path the discovery file lists more than once.
    DUPLICATE(
      changed = { "Duplicate discovered paths $it; using the last entry for each" },
      unchanged = { "Discovered paths still duplicated: $it" },
      cleared = "No discovered path is duplicated any more",
    ),
  }

  // A path this agent serves, or waits to take back: what it points at, and in the second case its takeover.
  // [hadIt] is false for one the proxy refused this agent, rather than took from it (see keepFreed and waitForPath), so
  // the log doesn't call it taken back.
  private data class PathEntry(
    val context: PathContext,
    val takenOver: TakenOver? = null,
    val hadIt: Boolean = true,
  ) {
    // How long until this path's reclaim is due: zero once it is, and infinite for a path no agent has taken over.
    val reclaimDueIn: Duration
      get() = takenOver?.backoff?.remaining ?: Duration.INFINITE

    // The log line for the proxy accepting this path's reclaim.
    val reclaimedLine: String
      get() =
        if (hadIt)
          "Took back path /${context.path} from the agent that had taken it over"
        else
          registeredOnceRejected(context)
  }

  // What marks a path as asked for only as a reclaim, so never taken from another agent: one the proxy gave to another
  // agent, or refused this one and then said was free. It has the path's [holder], when this agent next asks for the
  // path, and the cause of the proxy's last refusal of a try, if any.
  private class TakenOver(
    val holder: Holder,
    val backoff: RetryBackoff,
    val refusal: PathRejectionCause? = null,
    // How the agent's dashboard shows the path meanwhile: the takeover, or the proxy's refusal.
    val shown: RegistrationFailure = takeoverFailure(holder, backoff),
  ) {
    // This takeover once [rejection], or a failure that kept the proxy from answering, refused the try made with it,
    // to be tried again after [next]. A refusal while another agent holds the path is what the takeover shows, unless
    // the proxy hasn't named that agent yet, as when it got a path that was free first: its refusal does.
    fun refusedFor(
      rejection: RequestFailureException?,
      next: RetryBackoff,
    ): TakenOver {
      if (rejection == null)
        return TakenOver(holder, next)
      val cause = rejection.rejectionCause
      if (cause != HELD_BY_ANOTHER_AGENT)
        return TakenOver(holder, next, cause, shownRefusal(rejection.reason, next, takenOver = false))
      return if (holder is Holder.Agent) TakenOver(holder, next, cause) else unnamed(rejection, next)
    }

    companion object {
      // A path the proxy refused, for [rejection], because another agent holds it, before a notice names that agent:
      // shown with the proxy's reason, which names it, until one does (see waitForPath).
      fun unnamed(
        rejection: RequestFailureException,
        backoff: RetryBackoff,
      ): TakenOver =
        TakenOver(Holder.Unnamed, backoff, HELD_BY_ANOTHER_AGENT, shownRefusal(rejection.reason, backoff, true))

      private fun takeoverFailure(
        holder: Holder,
        backoff: RetryBackoff,
      ): RegistrationFailure {
        val reason =
          when (holder) {
            is Holder.Agent -> "Taken over by ${holder.name}"
            Holder.Nobody -> "Taken over by another agent, which has left"
            Holder.Unnamed -> "Taken over by another agent"
          }
        return shownRefusal(reason, backoff, takenOver = true)
      }

      // How the agent's dashboard shows a path refused for [reason], to be tried again as [backoff] says.
      private fun shownRefusal(
        reason: String,
        backoff: RetryBackoff,
        takenOver: Boolean,
      ): RegistrationFailure =
        RegistrationFailure(
          reason = ShownFailure.of(reason),
          refused = true,
          retrying = true,
          retryAt = backoff.dueAt,
          takenOver = takenOver,
        )
    }
  }

  // A static path waiting for retryRejectedStaticPaths: [backoff] says when it is next due, and [failure] is the
  // transport failure its last retry met, as Utils.failureKey gives it, or null when the proxy answered, so a repeat
  // is logged at DEBUG instead of a fresh stack trace (see staticRetryFailed).
  private data class StaticRetry(
    val backoff: RetryBackoff,
    val failure: String? = null,
  )

  // Strongly-typed view of a single `agent.pathConfigs` entry, replacing the prior magic-string map, or of a path an
  // embedded host serves in-process, whose [metricsSource] the agent reads in place of its [url], IN_PROCESS_TARGET.
  data class PathConfig(
    val name: String,
    val path: String,
    val url: String,
    val labels: String,
    val metricsSource: MetricsSource? = null,
    // What added a path served in-process: the builder method, for one an embedded host serves, or the agent's
    // metrics proxy path's setting.
    val addedBy: String = "source()",
  ) {
    // What a scrape of this path reads.
    val target: ScrapeTarget get() = ScrapeTarget(url, metricsSource)

    // Where a startup message says this path came from: a pathConfigs entry, by its name, or, for a path served
    // in-process, what added it, since no pathConfigs entry holds it.
    val origin: String
      get() = if (metricsSource != null) addedBy else "agent.pathConfigs entry ${shownValue(quotedName)}"

    // Name wrapped in double-quotes for the toPlainText() display, preserving the original format.
    val quotedName: String get() = "\"$name\""

    // contextOf requires both, so an entry missing either can never register, and is skipped, as discovery skips
    // its own (DiscoveredPath.usable). A path of just "/" normalizes to "", so it is as unusable as a blank one. Unlike
    // a discovered one, a path of more than one segment fails startup (see pathConfigs): a mistake, not a placeholder.
    val usable: Boolean get() = path.removePrefix("/").isNotBlank() && url.isNotBlank()
  }

  data class PathContext(
    val pathId: Long,
    val path: String,
    val url: String,
    val labels: String,
    val source: PathSource,
    val filter: MetricFilter? = null,
    // Which of a scrape's query parameters the target is sent, or null for all of them.
    val queryFilter: QueryFilter? = null,
    // What the agent reads in place of [url], for a path an embedded host serves in-process.
    val metricsSource: MetricsSource? = null,
  ) {
    // What a scrape of this path reads.
    val target: ScrapeTarget get() = ScrapeTarget(url, metricsSource)

    // Whether this path has the URL and labels [other] has; a discovery entry whose path hasn't was edited.
    fun pointsWhere(other: PathContext) = url == other.url && labels == other.labels

    // Logged at DEBUG on every scrape, so the target URL's userinfo and query values are redacted here rather than
    // at each log site, and the URL and labels escaped and cut, as a discovery file's writer chose them.
    override fun toString() =
      "PathContext(pathId=$pathId, path=$path, url=${shownTargetUrl(url)}, labels=${shownLabels(labels)}, " +
        "source=$source, filter=$filter)"
  }
}

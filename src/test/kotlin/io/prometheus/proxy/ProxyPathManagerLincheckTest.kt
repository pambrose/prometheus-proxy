@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import io.kotest.core.spec.style.StringSpec
import io.prometheus.Proxy
import io.prometheus.common.Lincheck
import io.prometheus.grpc.PathNotice
import io.prometheus.grpc.PathRejectionCause.HELD_BY_ANOTHER_AGENT
import io.prometheus.grpc.registerAgentRequest
import io.prometheus.proxy.ProxyPathManager.AgentContextInfo
import io.prometheus.proxy.ProxyPathManager.PathMetadata
import kotlinx.coroutines.runBlocking
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.StressOptions
import org.jetbrains.lincheck.datastructures.Validate
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.atomics.AtomicLong
import kotlin.reflect.KClass
import kotlin.time.AbstractLongTimeSource
import kotlin.time.Duration
import kotlin.time.DurationUnit

// Lincheck races ProxyPathManager's path registration, takeovers, and reclaims against unregistering and against agent
// removal, on the real code the TLA+ spec (specs/tla/ProxyRegistry.tla) models. Registration does what
// ProxyServiceImpl.registerPath does -- look the agent's context up outside the path-map lock, then addPath -- and a
// reclaim does the same with the reclaim flag, which an agent sends for a path it was told another agent took.
// Removal does what Proxy.removeAgentContext does: remove and invalidate the context, then sweep its paths. The proxy's
// service loop, which tells the agents still waiting on a path once it has been free for a while, runs among them. Nine
// agents share three paths, each agent serving at most two, the agents of each identity three together, and a
// consolidated path at most two agents. Four are exclusive agents of team-a, which may take over each other's paths:
// two launches that read path notices, a context of the first's launch (the same agent reconnected while the proxy
// still holds its old context, which a takeover of its own launch invalidates once it has no paths), and an agent
// predating path notices, which is never told and never waits. An exclusive agent of team-b may not take team-a's
// paths. Three consolidated agents of team-a, each of a launch of its own, join one another's paths, live, up to
// maxAgentsPerPath, which the third is refused past, and are taken off them as they go, beside one another, or beside
// a gone one a join drops; a consolidated agent of team-b may not join them while one is live, and no consolidated
// agent may share a path with an exclusive one. Each agent registers with labels of its own, so a joiner charged for
// its own labels rather than the path's shows.
//
// The operations run twice, in two ops classes. ProxyPathManagerOps makes every path-map change under a lock of its
// own, so each reclaim checks, as addPath decides it, that it takes no path from a live agent of another launch (the
// TLA+ spec's ReclaimNeverDisplaces), and that it is refused as held by another agent only while such an agent serves
// the path. That lock keeps the path manager's calls from racing one another, so ProxyPathManagerRaceOps makes the
// same calls without it, as the proxy's gRPC threads make them, leaving ProxyPathManager's own lock the only one: taken
// out of addPath or removePath, the counts or the path map come out wrong, which only this one catches. Once every
// operation has finished, validate checks the spec's invariants, in both:
//  - NoStrandedPath: every agent a path lists is still valid (finding 7: none left on a removed agent);
//  - PathCountsAgree: pathCountFor and identityPathCountFor, which enforce the limits and decide when a displaced agent
//    is orphaned, match the path map, and never exceed the limits, nor a consolidated path's agents maxAgentsPerPath;
//  - what each identity's paths hold is what their entries were charged: each agent's registration for the labels its
//    path keeps, against the agent's identity, and each waiting list against the path's (finding 27);
//  - an exclusive path has one agent, consolidated and exclusive agents never share a path, and every valid agent on a
//    path has the path's identity. Only a consolidated join can break that last one: a refused exclusive takeover
//    leaves no trace in the path map, as an allowed one replaces the path's only agent;
//  - InvalidatedHasNoNotices: an invalidated agent, removed or orphaned, holds no unread path notices, though
//    queuePathNotice races invalidate();
//  - the waiting lists, which the TLA+ spec leaves out: each agent waiting on a path reads notices, waits once, is of
//    another launch than the agent serving it, is still connected (a removed agent is taken off every list), and, while
//    valid and of that agent's identity and mode, has an unread notice about the path; and no agent has an unread
//    notice about a path it serves.
//
// A waiting agent may be invalid: one orphaned by its own launch's takeover of another path stays on the list until its
// connection is removed, which is harmless, since queuePathNotice refuses it and the path's next change drops it. An
// orphan's removal goes to the shared Proxy's managers, not this spec's, so here it stays in the context manager,
// invalid, with no path, and its own disconnect removes it.
//
// One real Proxy, never started, serves every run: a MockK stand-in retained every call it recorded, thousands of runs'
// worth, and ran the test JVM out of heap. Stress only, since a Proxy is far more than model checking can replay.
class ProxyPathManagerLincheckTest : StringSpec() {
  init {
    tags(Lincheck)

    "path registration, takeovers, and reclaims keep the path map consistent under stress" {
      stress(ProxyPathManagerOps::class)
    }

    "the path manager's calls, racing one another on its own lock, keep the path map and its counts consistent" {
      stress(ProxyPathManagerRaceOps::class)
    }
  }

  companion object {
    private fun stress(ops: KClass<*>) {
      // Rejections, displacements, and refused reclaims log at WARN and INFO, on every one of thousands of runs.
      withLoggingOff<ProxyPathManager> {
        // Lincheck 4.0 deprecates StressOptions for Lincheck.runConcurrentTest, which runs a block rather than
        // checking @Operation calls against a sequential run, so this spec keeps it until Lincheck drops it.
        @Suppress("DEPRECATION")
        StressOptions()
          .iterations(ITERATIONS)
          .invocationsPerIteration(INVOCATIONS)
          .threads(THREADS)
          .actorsPerThread(ACTORS_PER_THREAD)
          .check(ops)
      }
    }

    private inline fun <reified T : Any> withLoggingOff(block: () -> Unit) {
      val logger = LoggerFactory.getLogger(T::class.java) as Logger
      val level = logger.level
      logger.level = Level.OFF
      try {
        block()
      } finally {
        logger.level = level
      }
    }

    private const val ITERATIONS = 30
    private const val INVOCATIONS = 300
    private const val THREADS = 3
    private const val ACTORS_PER_THREAD = 4
  }
}

// The operations under every path-map change, with the reclaim's check.
class ProxyPathManagerOps : PathManagerOps(serialized = true)

// The operations with no lock of the spec's own, so the path manager's calls race one another.
class ProxyPathManagerRaceOps : PathManagerOps(serialized = false)

// Time in seconds, which moves on past the proxy's freedPathNoticeDelaySecs at each step, from any thread.
private class SteppedClock : AbstractLongTimeSource(DurationUnit.SECONDS) {
  private val now = AtomicLong(0L)

  fun step() {
    now.addAndFetch(PROXY_DELAY_SECS + 1L)
  }

  override fun read(): Long = now.load()
}

private const val PROXY_DELAY_SECS = 30

// The agents, the paths, and the operations of both ops classes, which Lincheck finds here, as it reads a test class's
// superclasses. [serialized] says whether every path-map change is made under pathLock.
@Param(name = "agent", gen = IntGen::class, conf = "0:8")
@Param(name = "path", gen = IntGen::class, conf = "0:2")
abstract class PathManagerOps(
  private val serialized: Boolean,
) {
  private val contextManager = AgentContextManager(isTestMode = true)
  private val clock = SteppedClock()
  private val pathManager = ProxyPathManager(PROXY, isTestMode = true, clock = clock)

  // Held around every path-map change while serialized, so a reclaim sees who serves the path as addPath decides; see
  // reclaim. Those calls do all their shared work under the path map's own lock, but this one keeps them from racing
  // one another, which ProxyPathManagerRaceOps, without it, leaves to that lock alone.
  private val pathLock = Any()
  private val violations = ConcurrentLinkedQueue<String>()

  // Makes [change], a change to the path map, under pathLock while serialized.
  private inline fun pathChange(change: () -> Unit) {
    if (serialized) synchronized(pathLock) { change() } else change()
  }

  private val agents =
    [
      newAgent(TEAM_A, LAUNCH_A1),
      newAgent(TEAM_A, LAUNCH_A2),
      newAgent(TEAM_A, LAUNCH_A1),
      newAgent(TEAM_A, LAUNCH_A3, pathNotices = false),
      newAgent(TEAM_B, LAUNCH_B),
      newAgent(TEAM_A, LAUNCH_CA, consolidated = true),
      newAgent(TEAM_B, LAUNCH_CB, consolidated = true),
      newAgent(TEAM_A, LAUNCH_CA2, consolidated = true),
      newAgent(TEAM_A, LAUNCH_CA3, consolidated = true),
    ].onEach { contextManager.addAgentContext(it) }

  // Labels of [agent]'s own, of a length of its own, which a consolidated joiner is charged for only when it starts
  // the path.
  private fun labelsOf(agent: Int) = """{"agent":"${"x".repeat(agent)}"}"""

  private fun newAgent(
    identity: String,
    launch: String,
    consolidated: Boolean = false,
    pathNotices: Boolean = true,
  ) = AgentContext("lincheck", authIdentityName = identity).apply {
    assignProperties(
      registerAgentRequest {
        launchId = launch
        this.consolidated = consolidated
        this.pathNotices = pathNotices
      },
      identity,
    )
  }

  // ProxyServiceImpl.registerPath: an agent whose context is gone is refused before addPath.
  @Operation
  fun register(
    @Param(name = "agent") agent: Int,
    @Param(name = "path") path: Int,
  ) {
    val context = contextManager.getAgentContext(agents[agent].agentId) ?: return
    pathChange {
      pathManager.addPath(PATHS[path], labelsOf(agent), context, PathMetadata(identityName = context.authIdentityName))
    }
  }

  // registerPath with the reclaim flag. Any agent may send it, as the proxy can't tell an agent predating notices from
  // one that ignores them. Checked only while serialized, as only then does no other change come between the look at
  // the path and addPath's decision.
  @Operation
  fun reclaim(
    @Param(name = "agent") agent: Int,
    @Param(name = "path") path: Int,
  ) {
    val context = contextManager.getAgentContext(agents[agent].agentId) ?: return
    val key = PATHS[path]
    val metadata = PathMetadata(identityName = context.authIdentityName, reclaim = true)
    if (!serialized) {
      pathManager.addPath(key, labelsOf(agent), context, metadata)
      return
    }
    synchronized(pathLock) {
      // No other path-map change comes between this look and addPath's decision. Validity can change, as disconnect
      // invalidates outside the lock, but a context never becomes valid again: one valid after the call was valid as it
      // decided, and one invalid before the call was invalid then too. The call invalidates only agents of the
      // reclaimer's own launch.
      val otherLaunches =
        pathManager.getAgentContextInfo(key)?.agentContexts.orEmpty().filter { it.launchId != context.launchId }
      val liveBefore = otherLaunches.filter { it.isValid() }
      val rejection = pathManager.addPath(key, labelsOf(agent), context, metadata)
      val liveAfter = otherLaunches.filter { it.isValid() }
      val id = context.agentId
      if (rejection == null && !context.consolidated && liveAfter.isNotEmpty())
        violations += "Agent $id's reclaim took /$key from ${liveAfter.ids()}, live and of another launch"
      if (rejection?.cause == HELD_BY_ANOTHER_AGENT && liveBefore.isEmpty())
        violations += "Agent $id's reclaim of /$key was refused as held, with no live agent of another launch on it"
    }
  }

  @Operation
  fun unregister(
    @Param(name = "agent") agent: Int,
    @Param(name = "path") path: Int,
  ) {
    pathChange {
      pathManager.removePath(PATHS[path], agents[agent].agentId)
    }
  }

  // Proxy.removeAgentContext, for a transport that closed or an agent evicted as stale.
  @Operation
  fun disconnect(
    @Param(name = "agent") agent: Int,
  ) {
    val agentId = agents[agent].agentId
    contextManager.removeFromContextManager(agentId, RemovalReason.TERMINATION)
    pathChange {
      pathManager.removeFromPathManager(agentId, RemovalReason.TERMINATION)
    }
  }

  // The proxy's service loop, once every path now free has been for the delay.
  @Operation
  fun tellOfFreedPaths() {
    clock.step()
    pathChange { pathManager.tellOfFreedPaths() }
  }

  @Validate
  fun validate() {
    check(violations.isEmpty()) { violations.joinToString("; ") }
    // Leaves no freed path keeping its waiting agents, so all the paths hold is what the entries were charged.
    tellOfFreedPaths()
    val paths = pathManager.allPathContextInfos()
    // Read once, since reading them takes them.
    val unread = agents.associate { it.agentId to unreadNotices(it) }

    paths.forEach { (path, info) ->
      info.agentContexts.forEach { context ->
        check(context.isValid()) { "Path /$path still lists agent ${context.agentId}, which is no longer valid" }
        check(context.consolidated == info.isConsolidated) {
          "Path /$path mixes consolidated and exclusive agents: ${info.agentContexts.ids()}"
        }
        check(context.authIdentityName == info.identityName) {
          "Path /$path of identity '${info.identityName}' is served by agent ${context.agentId} of " +
            "'${context.authIdentityName}'"
        }
      }
      if (info.isConsolidated)
        check(info.agentContexts.size <= MAX_AGENTS_PER_PATH) {
          "Consolidated path /$path has ${info.agentContexts.size} agents, over $MAX_AGENTS_PER_PATH"
        }
      else
        check(info.agentContexts.size == 1) { "Exclusive path /$path has ${info.agentContexts.size} agents" }
      validateWaiting(path, info, unread)
    }
    validateBytes(paths)

    agents.forEach { agent ->
      val served = paths.filterValues { it.serves(agent) }.keys
      val counted = pathManager.pathCountFor(agent.agentId)
      check(counted == served.size) {
        "Agent ${agent.agentId} is counted as serving $counted paths but serves ${served.size}"
      }
      check(served.size <= MAX_PATHS_PER_AGENT) {
        "Agent ${agent.agentId} serves ${served.size} paths, over $MAX_PATHS_PER_AGENT"
      }
      validateNotices(agent, served, unread.getValue(agent.agentId))
    }

    // Each agent's paths count against its identity, the identity of its registrations, which is its auth identity.
    agents.groupBy { it.authIdentityName }.forEach { (identity, members) ->
      val served = members.sumOf { agent -> paths.values.count { it.serves(agent) } }
      val counted = pathManager.identityPathCountFor(identity)
      check(counted == served) { "The agents of '$identity' are counted as serving $counted paths but serve $served" }
      check(served <= MAX_PATHS_PER_IDENTITY) {
        "The agents of '$identity' serve $served paths, over $MAX_PATHS_PER_IDENTITY"
      }
    }
  }

  // What each identity's paths hold, which [paths] must account for: each agent's registration charged for the labels
  // its path keeps, against the agent's identity, its auth identity here, and each waiting list against the path's.
  private fun validateBytes(paths: Map<String, AgentContextInfo>) {
    val expected = HashMap<String, Long>()
    paths.forEach { (path, info) ->
      check(info.agentTargets.keys == info.agentContexts.ids().toSet()) {
        "Path /$path has targets for ${info.agentTargets.keys}, but agents ${info.agentContexts.ids()}"
      }
      info.agentContexts.forEach { context ->
        val target = info.agentTargets.getValue(context.agentId)
        val charge =
          PathFootprint.registration(path, info.labels, info.sdLabels, target.targetUrl, target.pathSource, 0)
        check(target.bytes == charge) {
          "Agent ${context.agentId}'s registration of /$path holds ${target.bytes} bytes, but its path's labels $charge"
        }
        expected.merge(context.authIdentityName, target.bytes, Long::plus)
      }
      expected.merge(info.identityName, PathFootprint.waiting(path, info.waiting.size), Long::plus)
    }
    val held = pathManager.pathBytes.snapshot()
    check(held == expected.filterValues { it > 0 }) { "The paths hold $held by identity, but their entries $expected" }
  }

  // The agents waiting on [path], whose entry is [info], to be told once no agent serves it. [unread] holds each
  // agent's unread notices.
  private fun validateWaiting(
    path: String,
    info: AgentContextInfo,
    unread: Map<String, List<PathNotice>>,
  ) {
    val waiting = info.waiting
    check(waiting.distinctBy { it.agentId }.size == waiting.size) {
      "Path /$path lists an agent waiting on it twice: ${waiting.ids()}"
    }
    waiting.forEach { waiter ->
      val id = waiter.agentId
      check(waiter.acceptsPathNotices) { "Agent $id, which doesn't read path notices, waits on /$path" }
      check(info.agentContexts.none { it.launchId == waiter.launchId }) {
        "Agent $id waits on /$path, which an agent of its own launch serves: ${info.agentContexts.ids()}"
      }
      check(contextManager.getAgentContext(id) != null) { "Agent $id waits on /$path after it was removed" }
      // One of another identity, or of the other mode, is told nothing of the path until it's free.
      val servesTheSame = waiter.identityName == info.identityName && waiter.consolidated == info.isConsolidated
      check(!waiter.isValid() || !servesTheSame || unread.getValue(id).any { it.path == path }) {
        "Agent $id waits on /$path with no unread notice about it"
      }
    }
  }

  // [agent]'s [notices], unread, given the paths it [served].
  private fun validateNotices(
    agent: AgentContext,
    served: Set<String>,
    notices: List<PathNotice>,
  ) {
    val id = agent.agentId
    val noticePaths = notices.map { it.path }
    check(agent.isValid() || notices.isEmpty()) { "Agent $id, invalidated, holds notices about $noticePaths" }
    check(agent.acceptsPathNotices || notices.isEmpty()) {
      "Agent $id, which doesn't read path notices, was sent notices about $noticePaths"
    }
    check(noticePaths.none { it in served }) { "Agent $id serves $served but has unread notices about $noticePaths" }
  }

  // The notices [agent] holds unread, which this takes: at once, as an empty list when there are none, and as null,
  // here empty, once the context is invalidated with none left.
  private fun unreadNotices(agent: AgentContext): List<PathNotice> =
    runBlocking { agent.awaitPathNotices(Duration.ZERO) }.orEmpty()

  private fun List<AgentContext>.ids() = map { it.agentId }

  companion object {
    private const val MAX_PATHS_PER_AGENT = 2

    // The three paths: team-a's exclusive agents alone can't pass it, as an exclusive path holds one agent, but with
    // two of its consolidated agents on a path they reach it, so a further path is refused, and a takeover among them
    // passes only as it replaces the identity's own path.
    private const val MAX_PATHS_PER_IDENTITY = 3

    // Two of team-a's three consolidated agents fill a path, so the third is refused as PATH_FULL until one goes.
    private const val MAX_AGENTS_PER_PATH = 2
    private const val TEAM_A = "team-a"
    private const val TEAM_B = "team-b"
    private const val LAUNCH_A1 = "launch-a1"
    private const val LAUNCH_A2 = "launch-a2"
    private const val LAUNCH_A3 = "launch-a3"
    private const val LAUNCH_B = "launch-b"
    private const val LAUNCH_CA = "launch-ca"
    private const val LAUNCH_CB = "launch-cb"
    private const val LAUNCH_CA2 = "launch-ca2"
    private const val LAUNCH_CA3 = "launch-ca3"
    private val PATHS = ["p0", "p1", "p2"]

    private val PROXY by lazy {
      Proxy(
        options =
          ProxyOptions(
            listOf(
              "-Dproxy.internal.maxPathsPerAgent=$MAX_PATHS_PER_AGENT",
              "-Dproxy.internal.maxPathsPerIdentity=$MAX_PATHS_PER_IDENTITY",
              "-Dproxy.internal.maxAgentsPerPath=$MAX_AGENTS_PER_PATH",
              "-Dproxy.internal.freedPathNoticeDelaySecs=$PROXY_DELAY_SECS",
            ),
          ),
        inProcessServerName = "proxy-path-manager-lincheck",
        testMode = true,
      )
    }
  }
}

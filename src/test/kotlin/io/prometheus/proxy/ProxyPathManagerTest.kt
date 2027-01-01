@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import com.google.protobuf.LazyStringArrayList
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.clearAllMocks
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.prometheus.Proxy
import io.prometheus.common.captureLogs
import io.prometheus.common.levelsOf
import io.prometheus.common.proxyOptions
import io.prometheus.grpc.PathNotice
import io.prometheus.grpc.PathRejectionCause
import io.prometheus.grpc.unregisterPathResponse
import io.prometheus.grpc.RegisterAgentRequest
import io.prometheus.grpc.pathNotice
import io.prometheus.grpc.registerAgentRequest
import io.prometheus.proxy.IdentityBytes.Budgets
import io.prometheus.proxy.ProxyPathManager.AgentContextInfo
import io.prometheus.proxy.ProxyPathManager.PathMetadata
import io.prometheus.proxy.ProxyPathManager.PathRejection
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.thread
import java.util.concurrent.ConcurrentLinkedQueue
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
import io.kotest.matchers.maps.shouldHaveSize as mapShouldHaveSize

@Suppress("LargeClass")
class ProxyPathManagerTest : StringSpec() {
  // The path manager never reads the agent context manager: a disconnect's sweep goes by agentId alone (finding 7).
  private fun createMockProxy(): Proxy = mockk<Proxy>(relaxed = true)

  // A proxy with the given path limits; 0, the relaxed mock's default for every other test, means unlimited.
  private fun createLimitedProxy(
    maxPathsPerAgent: Int = 0,
    maxPathLength: Int = 0,
    maxLabelsSizeBytes: Int = 0,
    maxTargetUrlLength: Int = 0,
    maxAgentFieldLength: Int = 0,
    maxPathsPerIdentity: Int = 0,
    maxLabelsPerPath: Int = 0,
    maxAgentsPerPath: Int = 0,
  ): Proxy =
    createMockProxy().also { proxy ->
      every { proxy.maxPathsPerAgent } returns maxPathsPerAgent
      every { proxy.maxPathLength } returns maxPathLength
      every { proxy.maxLabelsSizeBytes } returns maxLabelsSizeBytes
      every { proxy.maxTargetUrlLength } returns maxTargetUrlLength
      every { proxy.maxAgentFieldLength } returns maxAgentFieldLength
      every { proxy.maxPathsPerIdentity } returns maxPathsPerIdentity
      every { proxy.maxLabelsPerPath } returns maxLabelsPerPath
      every { proxy.maxAgentsPerPath } returns maxAgentsPerPath
    }

  // Registration metadata presenting the auth identity [identity].
  private fun asIdentity(identity: String) = PathMetadata(identityName = identity)

  // What one agent's registration of [path] with [labels] and [targetUrl] holds, as a manager with the default budgets
  // counts it.
  private fun chargeOf(
    path: String,
    labels: String = "{}",
    targetUrl: String = "",
  ): Long {
    val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
    manager.addPath(path, labels, createMockAgentContext(), PathMetadata(targetUrl = targetUrl)).shouldBeNull()
    return manager.pathBytes.held
  }

  // A manager whose proxy records into a real activity feed, which it returns beside it.
  private fun managerWithActivity(): Pair<ProxyPathManager, ActivityLog> {
    val log = ActivityLog(100)
    val proxy = createMockProxy().also { every { it.activityLog } returns log }
    return ProxyPathManager(proxy, isTestMode = true) to log
  }

  // Counter-based like AgentContext.AGENT_ID_GENERATOR; a timestamp+random id can collide
  // when two mocks are created in the same millisecond, and duplicate agentIds make
  // removeFromPathManager() drop every agent's registrations instead of one agent's.
  private val agentIdCounter = AtomicLong(0L)

  // A live agent of a launch of its own, as a real one is: isValid() answers as isNotValid() does, so a test that makes
  // the mock gone makes it gone to every check (finding 13).
  private fun createMockAgentContext(consolidated: Boolean = false): AgentContext {
    val context = mockk<AgentContext>(relaxed = true)
    val agentId = "agent-${agentIdCounter.incrementAndFetch()}"
    every { context.agentId } returns agentId
    every { context.launchId } returns "launch-$agentId"
    every { context.consolidated } returns consolidated
    every { context.isNotValid() } returns false
    every { context.isValid() } answers { !context.isNotValid() }
    return context
  }

  // A real context, which remembers the rejections it is told -- what makes a repeat log at DEBUG. consolidated
  // has a private set, so it is assigned the way an agent assigns it at registration.
  private fun createAgentContext(consolidated: Boolean = false): AgentContext =
    AgentContext("remote-${agentIdCounter.incrementAndFetch()}").apply {
      assignProperties(registerAgentRequest { this.consolidated = consolidated })
    }

  // A real context of the agent launch [launch], as an agent's registration assigns it. An agent keeps its launch id
  // across reconnects, so two contexts of one launch are the same agent.
  private fun launched(
    remote: String,
    launch: String,
    name: String = "agent",
    consolidated: Boolean = false,
    pathNotices: Boolean = false,
    identity: String = "",
  ): AgentContext =
    AgentContext(remote).apply {
      assignProperties(
        registerAgentRequest {
          launchId = launch
          agentName = name
          this.consolidated = consolidated
          this.pathNotices = pathNotices
        },
        identity,
      )
    }

  // A real context of the launch [launch] whose agent reads path notices, as one of this version does.
  private fun noticed(
    launch: String,
    name: String = "agent-$launch",
    identity: String = "",
    consolidated: Boolean = false,
  ): AgentContext = launched("remote-$launch", launch, name, consolidated, pathNotices = true, identity = identity)

  // The notices [context] has waiting, or none, as once the context is invalidated. It waits for none, since the
  // manager queues each before the call that sends it returns.
  private suspend fun waitingNotices(context: AgentContext): List<PathNotice> =
    context.awaitPathNotices(Duration.ZERO).orEmpty()

  // A notice that [holder] took [path], or, with no holder, that it's free for the agent told.
  private fun noticeOf(
    path: String,
    holder: AgentContext? = null,
  ): PathNotice =
    pathNotice {
      this.path = path
      if (holder != null) {
        heldByAgentId = holder.agentId
        heldByAgentName = holder.agentName
      }
    }

  private val reclaim = PathMetadata(reclaim = true)

  // A manager that waits FREED_DELAY, by [clock], before it tells an agent of another identity, or of the other mode,
  // that a path is free, with path budgets of [perIdentity] and [total] bytes.
  private fun delayingManager(
    clock: TimeSource,
    perIdentity: Long = 1_000_000L,
    total: Long = 1_000_000L,
  ): ProxyPathManager {
    val proxy = createMockProxy().also {
      every { it.freedPathNoticeDelaySecs } returns FREED_DELAY.inWholeSeconds.toInt()
    }
    return ProxyPathManager(proxy, isTestMode = true, budgets = Budgets(total, perIdentity), clock = clock)
  }

  // What a registration of [path] holds with one agent waiting on it.
  private fun chargeWaitedOn(path: String): Long = chargeOf(path) + PathFootprint.waiting(path, 1)

  // [context]'s registration of the path metrics, as its identity.
  private fun ProxyPathManager.register(context: AgentContext): PathRejection? =
    addPath("metrics", "{}", context, asIdentity(context.identityName))

  // Takes [context] off its paths as its connection closes, and returns how many it served.
  private fun ProxyPathManager.disconnect(context: AgentContext): Int {
    context.invalidate()
    return removeFromPathManager(context.agentId, RemovalReason.TERMINATION)
  }

  // Has an agent of team-a serve the path metrics, and one of team-b, refused it, wait on it, and returns the two.
  private fun ProxyPathManager.heldWithOneWaiting(): Pair<AgentContext, AgentContext> {
    val holder = noticed("launch-holder", identity = "team-a")
    val waiting = noticed("launch-waiting", identity = "team-b")
    register(holder).shouldBeNull()
    register(waiting).shouldNotBeNull().cause shouldBe PathRejectionCause.HELD_BY_ANOTHER_IDENTITY
    return holder to waiting
  }

  // Has an agent of team-a serve the path metrics and leave it, and returns the agents still waiting on it, one of
  // team-b and one of team-c.
  private fun ProxyPathManager.freeWithTwoWaiting(): List<AgentContext> {
    val holder = noticed("launch-holder", identity = "team-a")
    val waiting = ["team-b", "team-c"].map { noticed("launch-$it", identity = it) }
    register(holder).shouldBeNull()
    waiting.forEach { register(it).shouldNotBeNull() }
    disconnect(holder)
    return waiting
  }

  // A manager whose proxy records departures into a real path history, which it returns beside it, as a proxy with the
  // dashboard on does.
  private fun managerWithHistory(): Pair<ProxyPathManager, PathHistory> {
    val history = PathHistory(historySize = 5, departedRetention = 1.hours, livePathCount = { 0 })
    val proxy = createMockProxy().also { every { it.pathHistory } returns history }
    return ProxyPathManager(proxy, isTestMode = true) to history
  }

  // The rejections ProxyPathManager logged during [block] whose message contains [marker], at every level.
  private fun rejectionLogs(
    marker: String,
    block: () -> Unit,
  ): List<ILoggingEvent> =
    captureLogs<ProxyPathManager>(Level.DEBUG) { block() }.filter { marker in it.formattedMessage }

  // Runs the manager's proxy.metrics { } blocks against [target], so a test can verify which metric calls it made.
  private fun routeMetrics(
    proxy: Proxy,
    target: ProxyMetrics,
  ) {
    every { proxy.metrics(any<ProxyMetrics.() -> Unit>()) } answers { firstArg<ProxyMetrics.() -> Unit>()(target) }
  }

  // That the path counts and what the paths hold are what the path map says, for [agents], every agent the map lists
  // among them, each registering every path as its own identity: an agent's count the entries listing it, an
  // identity's its agents' counts, and what an identity holds its agents' registrations and its paths' waiting lists. A
  // count that drifts low leaves a path on a gone agent, as the disconnect sweep skips an agent its count says serves
  // nothing, and a charge that drifts fills an identity's budget for as long as the proxy runs (finding 9).
  private fun ProxyPathManager.checkCounts(agents: Collection<AgentContext>) {
    val infos = allPathContextInfos()
    val agentIds = agents.mapTo(HashSet()) { it.agentId }
    infos.values.flatMap { it.agentContexts }.forEach { agentIds shouldContain it.agentId }
    val counts = HashMap<String, Int>()
    val bytes = HashMap<String, Long>()
    agents.forEach { agent ->
      val entries = infos.values.filter { it.serves(agent) }
      withClue("agentId ${agent.agentId}") { pathCountFor(agent.agentId) shouldBe entries.size }
      counts.merge(agent.identityName, entries.size, Int::plus)
      bytes.merge(agent.identityName, entries.sumOf { it.bytesOf(agent.agentId) }, Long::plus)
    }
    infos.forEach { (path, info) ->
      bytes.merge(info.identityName, PathFootprint.waiting(path, info.waiting.size), Long::plus)
    }
    counts.forEach { (identity, count) ->
      withClue("identity '$identity'") { identityPathCountFor(identity) shouldBe count }
    }
    pathBytes.snapshot() shouldBe bytes.filterValues { it > 0 }
    pathBytes.held shouldBe bytes.values.sum()
  }

  // Every one of [agents] goes and is swept, as when each disconnects: then no path, count, or charge is left.
  private fun ProxyPathManager.sweepsClean(agents: Collection<AgentContext>) {
    agents.forEach { disconnect(it) }
    pathMapSize shouldBe 0
    agents.forEach { pathCountFor(it.agentId) shouldBe 0 }
    pathBytes.snapshot() shouldBe emptyMap()
    pathBytes.held shouldBe 0
  }

  init {
    // Frees the calls MockK recorded, so many here that later specs would run short of heap (docs/TESTING.md).
    afterTest { clearAllMocks() }

    "addPath should add new path successfully" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()

      manager.addPath("/metrics", """{"job":"test"}""", context)

      manager.pathMapSize shouldBe 1
      val info = manager.getAgentContextInfo("/metrics")
      info.shouldNotBeNull()
      info.labels shouldBe JsonObject(mapOf("job" to JsonPrimitive("test")))
      info.agentContexts.shouldHaveSize(1)
    }

    // An agent from before target-URL redaction still sends the URL raw. The proxy redacts it on the way in,
    // so the dashboard and /debug never show credentials either way.
    "addPath should store the target URL with credentials redacted" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()

      manager.addPath(
        "metrics",
        "{}",
        context,
        PathMetadata(targetUrl = "http://admin:hunter2@target:9100/metrics?token=s3cr3t"),
      )

      manager.getAgentContextInfo("metrics").shouldNotBeNull().targetUrl shouldBe
        "http://***@target:9100/metrics?token=***"
    }

    // November #12: the URL is redacted before it is cut. Cut first, a URL whose userinfo ran past the cut lost the "@"
    // the redaction looks for, and the stored URL kept the start of the password.
    "addPath should redact a target URL before cutting it, so credentials past the cut stay redacted" {
      val manager = ProxyPathManager(createLimitedProxy(maxTargetUrlLength = 64), isTestMode = true)
      val url = "http://admin:" + "p".repeat(100) + "@target:9100/" + "m".repeat(100)

      manager.addPath("metrics", "{}", createMockAgentContext(), PathMetadata(targetUrl = url)).shouldBeNull()

      val stored = manager.getAgentContextInfo("metrics").shouldNotBeNull().targetUrl
      stored.length shouldBe 64
      stored shouldStartWith "http://***@target:9100/mmm"
      stored shouldNotContain "ppp"
    }

    "addPath should keep a path's target URL and source whole within the limits, or when the limits are off" {
      val url = "http://target:9100/" + "u".repeat(45)
      for (limit in [64, 0]) {
        val manager =
          ProxyPathManager(
            createLimitedProxy(maxTargetUrlLength = limit, maxAgentFieldLength = limit),
            isTestMode = true,
          )
        val warnings =
          captureLogs<ProxyPathManager>(Level.WARN) {
            manager.addPath("metrics", "{}", createMockAgentContext(), PathMetadata(url, "s".repeat(64)))
          }

        val info = manager.getAgentContextInfo("metrics").shouldNotBeNull()
        info.targetUrl shouldBe url
        info.pathSource shouldBe "s".repeat(64)
        warnings.shouldBeEmpty()
      }
    }

    // Like registerAgent's cut (October #23): one warning naming the fields and their sizes, never their values.
    "addPath should warn once about the target URL and source it cut, without logging their values" {
      val manager =
        ProxyPathManager(createLimitedProxy(maxTargetUrlLength = 2048, maxAgentFieldLength = 256), isTestMode = true)
      val context = createMockAgentContext()

      val warnings =
        captureLogs<ProxyPathManager>(Level.WARN) {
          manager.addPath(
            "metrics",
            "{}",
            context,
            PathMetadata(targetUrl = "http://t/" + "u".repeat(5_000), pathSource = "s".repeat(1_000)),
          )
        }.map { it.formattedMessage }

      val warning = warnings.single()
      warning shouldContain context.agentId
      warning shouldContain "/metrics"
      warning shouldContain "targetUrl (5009 characters)"
      warning shouldContain "pathSource (1000 characters)"
      warning shouldContain "maxTargetUrlLength"
      warning shouldNotContain "uuu"
      warning shouldNotContain "sss"
    }

    // /debug builds this page inside the pathMap lock, and each entry carried its target URL and source whole.
    "toPlainText should stay bounded when an agent registers a huge target URL and path source" {
      val manager =
        ProxyPathManager(createLimitedProxy(maxTargetUrlLength = 2048, maxAgentFieldLength = 256), isTestMode = true)

      manager.addPath(
        "metrics",
        "{}",
        createMockAgentContext(),
        PathMetadata(targetUrl = "http://t/" + "u".repeat(1 shl 20), pathSource = "s".repeat(1 shl 20)),
      )

      manager.toPlainText().length shouldBeLessThan 4_096
    }

    // Each entry is one line of the page, whatever its agent sent, and a terminal reads none of it as its own codes
    "toPlainText should show a path's target URL, source, and labels whole and escaped" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val esc = Char(0x1b)
      val rlo = Char(0x202e)
      val long = "u".repeat(300)

      manager.addPath(
        "metrics",
        """{"team":"web$rlo","__x":"${Char(0x9b)}"}""",
        createMockAgentContext(),
        PathMetadata(targetUrl = "http://t/$long\n$esc[31mx", pathSource = "file\r\n$esc[0m$long"),
      ).shouldBeNull()

      val entry = manager.toPlainText().lines().drop(2).single()
      entry shouldContain """targetUrl=http://t/$long\n\u001b[31mx,"""
      entry shouldContain """pathSource=file\r\n\u001b[0m$long,"""
      entry shouldContain """"team":"web\u202e""""
      entry shouldContain """"__x":"\u009b""""
      [esc, rlo, Char(0x9b), '\r'].forEach { entry shouldNotContain it.toString() }
    }

    "addPath should throw when path is blank" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)

      shouldThrow<IllegalArgumentException> {
        manager.addPath("   ", """{"job":"test"}""", createMockAgentContext())
      }.message shouldContain "Blank path"
    }

    "removePath should throw when path is blank" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)

      shouldThrow<IllegalArgumentException> { manager.removePath("   ", "agent-1") }
        .message shouldContain "Blank path"
    }

    "addPath should throw when path is empty" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()

      val exception = shouldThrow<IllegalArgumentException> {
        manager.addPath("", """{"job":"test"}""", context)
      }

      exception.message shouldContain "Blank path"
    }

    // Labels Prometheus couldn't decode are left out of service discovery (see ProxyTest). The path still registers,
    // since labels matter only there, and the registration says which labels won't appear.
    "addPath should register a path whose labels service discovery can't serve, and warn about them" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()

      val warnings =
        captureLogs<ProxyPathManager>(Level.WARN) {
          manager.addPath("metrics", """{"a":1}""", context).shouldBeNull()
          manager.addPath("clean", """{"team":"web"}""", context).shouldBeNull()
        }.map { it.formattedMessage }

      manager.pathMapSize shouldBe 2
      warnings.single() shouldContain "/metrics"
      warnings.single() shouldContain "label 'a' must have a string value"
    }

    // November #16: the label keys an agent sends are logged as the path registers, the reserved ones and the first
    // that Prometheus can't decode, and could carry CR/LF to forge log lines.
    "addPath should log the label keys it warns about with their control characters escaped" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)

      val warnings =
        captureLogs<ProxyPathManager>(Level.WARN) {
          manager.addPath("metrics", """{"b\nforged":"c","__x\r\nforged":"a"}""", createMockAgentContext())
            .shouldBeNull()
        }.map { it.formattedMessage }

      warnings.single { "reserved" in it } shouldContain "__x\\r\\nforged"
      warnings.single { "won't all appear" in it } shouldContain "b\\nforged"
      warnings.filter { it.contains('\r') || it.contains('\n') }.shouldBeEmpty()
    }

    // An agent can call registerPath again and again for a path it serves, and each call logged "Added path" at INFO
    // and warned again of the labels and metadata the path won't serve as sent. Each warning is logged at WARN once a
    // minute for the agent and path, the repeats at DEBUG, and "Added path" again at DEBUG, while another path's are
    // logged as ever.
    "registering a path again should warn once a minute for the agent and path, and log Added path at DEBUG" {
      val manager = ProxyPathManager(createLimitedProxy(maxTargetUrlLength = 32), isTestMode = false)
      val context = createMockAgentContext()
      val other = createMockAgentContext()
      val labels = """{"__x":"a","b":1}"""
      val metadata = PathMetadata(targetUrl = "http://t/" + "u".repeat(100))

      val events =
        captureLogs<ProxyPathManager>(Level.DEBUG) {
          repeat(3) { manager.addPath("metrics", labels, context, metadata).shouldBeNull() }
          manager.addPath("other", labels, other, metadata).shouldBeNull()
        }

      assertSoftly {
        events.levelsOf("for path /metrics are reserved") shouldBe [Level.WARN, Level.DEBUG, Level.DEBUG]
        events.levelsOf("for path /metrics won't all appear") shouldBe [Level.WARN, Level.DEBUG, Level.DEBUG]
        events.levelsOf("registered path /metrics with targetUrl") shouldBe [Level.WARN, Level.DEBUG, Level.DEBUG]
        events.levelsOf("Added path /metrics for") shouldBe [Level.INFO, Level.DEBUG, Level.DEBUG]
        events.levelsOf("for path /other are reserved") shouldBe [Level.WARN]
        events.levelsOf("for path /other won't all appear") shouldBe [Level.WARN]
        events.levelsOf("registered path /other with targetUrl") shouldBe [Level.WARN]
        events.levelsOf("Added path /other for") shouldBe [Level.INFO]
      }
    }

    // Each pair of calls logged two lines at INFO, for as long as the agent went on
    "a path added and removed in a loop should log its first 20 changes at INFO, and the rest at DEBUG" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = false)
      val context = createMockAgentContext()
      val other = createMockAgentContext()
      val added = "Added path /metrics for agentId ${context.agentId}"
      val removed = "Removed path /metrics for agentId ${context.agentId}"

      val events =
        captureLogs<ProxyPathManager>(Level.DEBUG) {
          repeat(12) {
            manager.addPath("metrics", "{}", context).shouldBeNull()
            manager.removePath("metrics", context.agentId).valid.shouldBeTrue()
          }
          // Another path, and another agent on the same one
          manager.addPath("other", "{}", context).shouldBeNull()
          manager.addPath("metrics", "{}", other).shouldBeNull()
        }

      val levels = List(10) { Level.INFO } + List(2) { Level.DEBUG }
      assertSoftly {
        events.levelsOf(added) shouldBe levels
        events.levelsOf(removed) shouldBe levels
        // The last line at INFO says more may follow, so it isn't taken for how things stand
        events.filter { "the rest go to DEBUG" in it.formattedMessage }.map { it.formattedMessage } shouldBe
          ["$removed (change 20 of it within a minute: the rest go to DEBUG)"]
        events.levelsOf("Added path /other") shouldBe [Level.INFO]
        events.levelsOf("Added path /metrics for agentId ${other.agentId}") shouldBe [Level.INFO]
      }
    }

    "an agent joining and leaving a consolidated path in a loop should log its first 20 changes at INFO" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = false)
      val staying = createMockAgentContext(consolidated = true)
      val context = createMockAgentContext(consolidated = true)
      manager.addPath("metrics", "{}", staying).shouldBeNull()

      val events =
        captureLogs<ProxyPathManager>(Level.DEBUG) {
          repeat(12) {
            manager.addPath("metrics", "{}", context).shouldBeNull()
            manager.removePath("metrics", context.agentId).valid.shouldBeTrue()
          }
        }

      val levels = List(10) { Level.INFO } + List(2) { Level.DEBUG }
      events.levelsOf("Added path /metrics for") shouldBe levels
      events.levelsOf("Removed agentId ${context.agentId} from") shouldBe levels
    }

    // A fleet that connects at once adds every path within a minute, and each is news
    "many paths added at once should each log at INFO" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = false)
      val context = createMockAgentContext()

      val events =
        captureLogs<ProxyPathManager>(Level.DEBUG) {
          repeat(200) { manager.addPath("metrics_$it", "{}", context).shouldBeNull() }
        }

      events.levelsOf("Added path /metrics_") shouldBe List(200) { Level.INFO }
    }

    // The scrape port answers these paths itself, so an agent's registration of one was advertised in service
    // discovery but could never be scraped: the SD path returned the SD JSON, favicon.ico a 404, and blitz "42".
    "addPath should reject a path the scrape port serves itself" {
      val proxy = createMockProxy()
      every { proxy.options.sdEnabled } returns true
      every { proxy.options.sdPath } returns "/discovery"
      every { proxy.isBlitzRequest(any()) } answers { firstArg<String>() == "blitz-check" }
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()

      ["discovery", "/discovery", "favicon.ico", "blitz-check"].forEach { path ->
        manager.addPath(path, "", context).shouldNotBeNull().cause shouldBe PathRejectionCause.INVALID_PATH
      }
      manager.pathMapSize shouldBe 0
    }

    // Registration compares a path's key, which has no leading slash, with the blitz path. Compared as configured, a
    // blitz path written with one was never reserved, so an agent could register it; ProxyOptions now keeps it without
    // its slashes. The real options and Proxy.isBlitzRequest are used here, so the whole comparison is covered.
    "addPath should reject a blitz path that was configured with a leading slash" {
      val options =
        proxyOptions(["-Dproxy.internal.blitz.enabled=true", "-Dproxy.internal.blitz.path=//blitz-check"])
      val proxy = createMockProxy()
      every { proxy.options } returns options
      every { proxy.proxyConfigVals } returns options.configVals.proxy
      every { proxy.isBlitzRequest(any()) } answers { callOriginal() }
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()

      ["blitz-check", "/blitz-check"].forEach { path ->
        manager.addPath(path, "", context).shouldNotBeNull().apply {
          cause shouldBe PathRejectionCause.INVALID_PATH
          reason shouldBe "Invalid path: /blitz-check is the blitz path, which the proxy serves itself"
        }
      }
      manager.addPath("blitz-check-2", "", context).shouldBeNull()
      manager.pathMapSize shouldBe 1
    }

    // The scrape route is registered as get("/*"), which matches exactly one path segment, so a
    // multi-segment path would be advertised in service discovery yet 404 at scrape time. Reject it
    // at registration with a clear reason instead of silently registering an unreachable path.
    "addPath should reject a multi-segment path" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()

      val rejection = manager.addPath("app/metrics", """{"job":"test"}""", context)

      rejection.shouldNotBeNull().reason shouldContain "is one segment"
      rejection.cause shouldBe PathRejectionCause.INVALID_PATH
      manager.pathMapSize shouldBe 0
    }

    "addPath should reject a multi-segment path that has a leading slash" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()

      val reason = manager.addPath("/app/metrics", """{"job":"test"}""", context)?.reason

      reason.shouldNotBeNull()
      manager.pathMapSize shouldBe 0
    }

    "addPath should overwrite non-consolidated path" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context1 = createMockAgentContext()
      val context2 = createMockAgentContext()

      manager.addPath("/metrics", """{"job":"test1"}""", context1)
      manager.addPath("/metrics", """{"job":"test2"}""", context2)

      manager.pathMapSize shouldBe 1
      val info = manager.getAgentContextInfo("/metrics")
      info.shouldNotBeNull()
      info.labels shouldBe JsonObject(mapOf("job" to JsonPrimitive("test2")))
      info.agentContexts.shouldHaveSize(1)
      info.agentContexts[0].agentId shouldBe context2.agentId
      // A takeover by another launch, which leaves the displaced agent connected, not the orphaning of a stale copy.
      verify(exactly = 0) { context1.invalidate() }
      verify(exactly = 0) { proxy.removeAgentContextIfCurrent(any(), any()) }
    }

    // The spec's mocks are live to every check, as an agent is. With isValid() left to the relaxed false, and the
    // launch ID to its "", a mock was live to the checks that ask isNotValid() and gone to those that ask isValid(), so
    // another identity's mock took its path, another launch's mock took it back with a reclaim, and every takeover
    // between mocks orphaned a context of its own launch (finding 13).
    "a mock agent should keep its path from another identity's mock and from another launch's reclaim" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val owner = createMockAgentContext()
      manager.addPath("metrics", "{}", owner, asIdentity("team_a")).shouldBeNull()

      manager.addPath("metrics", "{}", createMockAgentContext(), asIdentity("team_b")).shouldNotBeNull().cause shouldBe
        PathRejectionCause.HELD_BY_ANOTHER_IDENTITY
      manager.addPath("metrics", "{}", createMockAgentContext(), PathMetadata(identityName = "team_a", reclaim = true))
        .shouldNotBeNull().cause shouldBe PathRejectionCause.HELD_BY_ANOTHER_AGENT

      manager.getAgentContextInfo("metrics").shouldNotBeNull().agentContexts shouldBe [owner]
    }

    // A path listed twice in an agent's config registers twice from the same agent. Appending it again sent that agent
    // two requests per scrape, and Prometheus rejects the duplicate samples the merge produced.
    "a consolidated agent re-registering a path should replace its own entry rather than add a second" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context1 = createMockAgentContext(consolidated = true)
      val context2 = createMockAgentContext(consolidated = true)

      manager.addPath("/metrics", """{"job":"test"}""", context1)
      manager.addPath("/metrics", """{"job":"test"}""", context2)
      manager.addPath("/metrics", """{"job":"test"}""", context1)

      val info = manager.getAgentContextInfo("/metrics")
      info.shouldNotBeNull()
      info.agentContexts.map { it.agentId } shouldBe [context1.agentId, context2.agentId]
    }

    // Each agent on a consolidated path scrapes its own target. The entry showed the first registrant's even after that
    // agent left, so the dashboard named the agent still serving the path beside another agent's URL.
    "a consolidated path's target should be its first agent's and follow it when that agent leaves" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val west2 = createMockAgentContext(consolidated = true)
      val west1 = createMockAgentContext(consolidated = true)

      manager.addPath("/shipping", "{}", west2, PathMetadata("http://app/west-2/metrics", "STATIC"))
      manager.addPath("/shipping", "{}", west1, PathMetadata("http://app/west-1/metrics", "DISCOVERED"))
      manager.getAgentContextInfo("/shipping").shouldNotBeNull().run {
        targetUrl shouldBe "http://app/west-2/metrics"
        pathSource shouldBe "STATIC"
      }

      manager.removeFromPathManager(west2.agentId, RemovalReason.TERMINATION)

      manager.getAgentContextInfo("/shipping").shouldNotBeNull().run {
        agentContexts.map { it.agentId } shouldBe [west1.agentId]
        targetUrl shouldBe "http://app/west-1/metrics"
        pathSource shouldBe "DISCOVERED"
        // An agent's target goes with it, so the entry holds one per agent on the path, never more.
        agentTargets.keys shouldBe [west1.agentId]
      }
    }

    // The agent the dashboard names re-registering with a new target, as after its config changed, shows the new one.
    "a consolidated path's first agent re-registering should show its new target" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val first = createMockAgentContext(consolidated = true)
      val second = createMockAgentContext(consolidated = true)

      manager.addPath("/shipping", "{}", first, PathMetadata("http://app/old/metrics"))
      manager.addPath("/shipping", "{}", second, PathMetadata("http://app/second/metrics"))
      manager.addPath("/shipping", "{}", first, PathMetadata("http://app/new/metrics"))

      manager.getAgentContextInfo("/shipping").shouldNotBeNull().run {
        targetUrl shouldBe "http://app/new/metrics"
        agentTargets.mapValues { it.value.targetUrl } shouldBe
          mapOf(first.agentId to "http://app/new/metrics", second.agentId to "http://app/second/metrics")
      }
    }

    // In non-consolidated mode the same re-registration "displaced" the agent from its own path, counting a
    // displacement in proxy_agent_displacement_total that never happened.
    "a non-consolidated agent re-registering its own path should not count as a displacement" {
      val proxy = createMockProxy()
      val metrics = mockk<ProxyMetrics>(relaxed = true)
      routeMetrics(proxy, metrics)
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()

      manager.addPath("/metrics", """{"job":"test"}""", context)
      manager.addPath("/metrics", """{"job":"test"}""", context)

      verify(exactly = 0) { metrics.agentDisplacementCount }
      verify(exactly = 0) { context.invalidate() }
      val info = manager.getAgentContextInfo("/metrics")
      info.shouldNotBeNull()
      info.agentContexts.map { it.agentId } shouldBe [context.agentId]
    }

    // A live agent's path can be taken over only by an agent of the same auth identity. Otherwise an identity whose
    // path patterns overlap another's could silently replace that identity's metrics.
    "another identity should not take over a live agent's non-consolidated path" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val owner = AgentContext("remote-owner")
      val intruder = AgentContext("remote-intruder")

      manager.addPath("/metrics", """{"job":"test"}""", owner, PathMetadata(identityName = "team_a")).shouldBeNull()
      var rejection: PathRejection? = null
      val events =
        captureLogs<ProxyPathManager>(Level.WARN) {
          rejection = manager.addPath("/metrics", """{"job":"test"}""", intruder, PathMetadata(identityName = "team_b"))
        }

      // The proxy's log names the identity serving the path; the agent is told only that it's another (December 4
      // audit, #30).
      val refused = rejection.shouldNotBeNull()
      refused.reason shouldBe "Path /metrics is served by another identity; identity 'team_b' cannot take it over"
      refused.cause shouldBe PathRejectionCause.HELD_BY_ANOTHER_IDENTITY
      events.single().formattedMessage shouldContain "served by identity 'team_a'"
      manager.getAgentContextInfo("/metrics")?.agentContexts?.map { it.agentId } shouldBe [owner.agentId]
      owner.isValid().shouldBeTrue()
    }

    // The scrape route looks a path up without its leading slash, but a path registered as "/metrics" was stored under
    // "/metrics": advertised in service discovery, yet every scrape of it answered 404 invalid_path. The in-tree agent
    // strips the slash first, so this took an older or custom agent.
    "a path registered with a leading slash should be stored under the key the scrape route looks up" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)

      manager.addPath("/metrics", "{}", AgentContext("remote-1")).shouldBeNull()

      manager.allPathContextInfos().keys shouldBe ["metrics"]
    }

    // Stored under separate keys, "/metrics" and "metrics" never met, so neither the identity nor the consolidation
    // check saw them conflict.
    "a path with and without a leading slash should be the same path" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val owner = AgentContext("remote-owner")
      val intruder = AgentContext("remote-intruder")

      manager.addPath("/metrics", "{}", owner, PathMetadata(identityName = "team_a")).shouldBeNull()
      val rejection = manager.addPath("metrics", "{}", intruder, PathMetadata(identityName = "team_b"))

      rejection.shouldNotBeNull().cause shouldBe PathRejectionCause.HELD_BY_ANOTHER_IDENTITY
      manager.pathMapSize shouldBe 1
    }

    "removePath should find a path whichever way its leading slash was given" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val context = AgentContext("remote-1")
      manager.addPath("metrics", "{}", context).shouldBeNull()

      manager.removePath("/metrics", context.agentId).valid.shouldBeTrue()

      manager.pathMapSize shouldBe 0
    }

    // "/" is not blank, so it passed the blank check and registered a path no scrape could reach. It is now the
    // rejection an agent gets for any other path it can't register, not an exception that surfaces as gRPC UNKNOWN.
    "a path of only a slash should be rejected as an invalid path" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)

      val rejection = manager.addPath("/", "{}", AgentContext("remote-1"))

      rejection.shouldNotBeNull().cause shouldBe PathRejectionCause.INVALID_PATH
      manager.pathMapSize shouldBe 0
    }

    // A redeployed agent presents the same identity, so it reclaims its paths at once.
    "an agent of the same identity should take over a live agent's non-consolidated path" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val owner = AgentContext("remote-owner")
      val redeployed = AgentContext("remote-redeployed")

      manager.addPath("/metrics", """{"job":"test"}""", owner, PathMetadata(identityName = "team_a")).shouldBeNull()
      manager.addPath(
        "/metrics",
        """{"job":"test"}""",
        redeployed,
        PathMetadata(identityName = "team_a"),
      ).shouldBeNull()

      manager.getAgentContextInfo("/metrics")?.agentContexts?.map { it.agentId } shouldBe [redeployed.agentId]
    }

    // A registrant that is already gone -- invalidated, but not yet cleaned up -- must not hold its path hostage.
    "another identity should take over a path whose registrant is no longer valid" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val owner = AgentContext("remote-owner")
      val newcomer = AgentContext("remote-newcomer")

      manager.addPath("/metrics", """{"job":"test"}""", owner, PathMetadata(identityName = "team_a")).shouldBeNull()
      owner.invalidate()
      manager.addPath("/metrics", """{"job":"test"}""", newcomer, PathMetadata(identityName = "team_b")).shouldBeNull()

      manager.getAgentContextInfo("/metrics")?.agentContexts?.map { it.agentId } shouldBe [newcomer.agentId]
    }

    // An agent retries a rejection that can clear -- here a path another identity's live agent holds -- starting
    // rejectedPathRetrySecs apart, so the proxy reports it once and logs the repeats at DEBUG.
    "a rejection repeated for the same path and agent should be logged once" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val owner = AgentContext("remote-owner")
      val intruder = AgentContext("remote-intruder")
      manager.addPath("/metrics", """{"job":"test"}""", owner, PathMetadata(identityName = "team_a")).shouldBeNull()

      val events =
        rejectionLogs("cannot take it over") {
          repeat(3) {
            manager.addPath("/metrics", """{"job":"test"}""", intruder, PathMetadata(identityName = "team_b"))
          }
        }

      events.count { it.level == Level.WARN } shouldBe 1
      events.count { it.level == Level.DEBUG } shouldBe 2
    }

    // The record lives on the agent's connection, so another agent -- or the same agent reconnected, which gets a new
    // context -- is told in its own right.
    "a rejection of the same path by another agent should be logged again" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val owner = AgentContext("remote-owner")
      manager.addPath("/metrics", """{"job":"test"}""", owner, PathMetadata(identityName = "team_a")).shouldBeNull()

      val events =
        rejectionLogs("cannot take it over") {
          manager.addPath(
            "/metrics",
            """{"job":"test"}""",
            AgentContext("remote-1"),
            PathMetadata(identityName = "team_b"),
          )
          manager.addPath(
            "/metrics",
            """{"job":"test"}""",
            AgentContext("remote-2"),
            PathMetadata(identityName = "team_b"),
          )
        }

      events.count { it.level == Level.WARN } shouldBe 2
    }

    // A conflict that clears and later re-forms is news again, so registering the path forgets its rejection.
    "a rejection after the agent registered the path should be logged again" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val owner = AgentContext("remote-owner")
      val intruder = AgentContext("remote-intruder")
      manager.addPath("/metrics", """{"job":"test"}""", owner, PathMetadata(identityName = "team_a")).shouldBeNull()

      val events =
        rejectionLogs("cannot take it over") {
          manager.addPath("/metrics", """{"job":"test"}""", intruder, PathMetadata(identityName = "team_b"))
          manager.removePath("/metrics", owner.agentId)
          manager.addPath(
            "/metrics",
            """{"job":"test"}""",
            intruder,
            PathMetadata(identityName = "team_b"),
          ).shouldBeNull()
          manager.removePath("/metrics", intruder.agentId)
          manager.addPath(
            "/metrics",
            """{"job":"test"}""",
            AgentContext("remote-next"),
            PathMetadata(identityName = "team_a"),
          )
            .shouldBeNull()
          manager.addPath("/metrics", """{"job":"test"}""", intruder, PathMetadata(identityName = "team_b"))
        }

      events.count { it.level == Level.WARN } shouldBe 2
    }

    // A mismatch is an operator's config conflict between agents, like a takeover, and it clears when they leave.
    "a consolidation mismatch should be logged at WARN, then DEBUG, never ERROR" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val plainAgent = createAgentContext(consolidated = false)
      val joiner = createAgentContext(consolidated = true)
      manager.addPath("/metrics", """{"job":"test"}""", plainAgent).shouldBeNull()

      val events =
        rejectionLogs("Consolidated agent rejected") {
          repeat(3) { manager.addPath("/metrics", """{"job":"test"}""", joiner) }
        }

      events.count { it.level == Level.ERROR } shouldBe 0
      events.count { it.level == Level.WARN } shouldBe 1
      events.count { it.level == Level.DEBUG } shouldBe 2
    }

    // Tests consolidated path behavior: when multiple agents register the same path with
    // consolidated=true, they are grouped together. Each Prometheus scrape is sent to every
    // agent in the group, and their answers are merged. This differs from non-consolidated
    // paths where a new registration overwrites the previous one.
    "addPath should append to consolidated path" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context1 = createMockAgentContext(consolidated = true)
      val context2 = createMockAgentContext(consolidated = true)

      manager.addPath("/metrics", """{"job":"test"}""", context1)
      manager.addPath("/metrics", """{"job":"test"}""", context2)

      manager.pathMapSize shouldBe 1
      val info = manager.getAgentContextInfo("/metrics")
      info.shouldNotBeNull()
      info.isConsolidated.shouldBeTrue()
      info.agentContexts.shouldHaveSize(2)
    }

    // The same-identity rule that protects a non-consolidated path applies here too. An agent joining a consolidated
    // path answers a share of every scrape of it, so one identity merging its metrics into another's is the same
    // integrity problem as taking the path over outright.
    "another identity should not join a live agent's consolidated path" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val owner = createAgentContext(consolidated = true)
      val intruder = createAgentContext(consolidated = true)

      manager.addPath("/metrics", """{"job":"test"}""", owner, PathMetadata(identityName = "team_a")).shouldBeNull()
      val rejection = manager.addPath("/metrics", """{"job":"test"}""", intruder, PathMetadata(identityName = "team_b"))

      rejection.shouldNotBeNull().reason shouldBe
        "Path /metrics is served by another identity; identity 'team_b' cannot join it"
      rejection.cause shouldBe PathRejectionCause.HELD_BY_ANOTHER_IDENTITY
      manager.getAgentContextInfo("/metrics")?.agentContexts?.map { it.agentId } shouldBe [owner.agentId]
    }

    // Consolidated mode's whole point: several agents of one identity backing the same path.
    "an agent of the same identity should join a consolidated path" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val first = createAgentContext(consolidated = true)
      val second = createAgentContext(consolidated = true)

      manager.addPath("/metrics", """{"job":"test"}""", first, PathMetadata(identityName = "team_a")).shouldBeNull()
      manager.addPath("/metrics", """{"job":"test"}""", second, PathMetadata(identityName = "team_a")).shouldBeNull()

      manager.getAgentContextInfo("/metrics")?.agentContexts?.map { it.agentId } shouldBe
        [first.agentId, second.agentId]
    }

    // With agent auth off, or every agent on the legacy shared token, all agents present the same identity, so
    // consolidated paths work exactly as they always have.
    "agents should join a consolidated path as before when agent auth is disabled" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val first = createAgentContext(consolidated = true)
      val second = createAgentContext(consolidated = true)

      manager.addPath("/metrics", """{"job":"test"}""", first).shouldBeNull()
      manager.addPath("/metrics", """{"job":"test"}""", second).shouldBeNull()

      manager.getAgentContextInfo("/metrics")?.agentContexts.shouldNotBeNull().shouldHaveSize(2)
    }

    // A path whose agents are all gone is nobody's, so another identity may take it on -- as for a non-consolidated
    // path, and so a conflict clears once the agents holding it disconnect.
    "another identity should join a consolidated path whose agents are no longer valid" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val owner = createAgentContext(consolidated = true)
      val newcomer = createAgentContext(consolidated = true)

      manager.addPath("/metrics", """{"job":"test"}""", owner, PathMetadata(identityName = "team_a")).shouldBeNull()
      owner.invalidate()
      manager.addPath("/metrics", """{"job":"test"}""", newcomer, PathMetadata(identityName = "team_b")).shouldBeNull()

      // The path is team_b's now, so the next agent to join is measured against that.
      manager.getAgentContextInfo("/metrics").shouldNotBeNull().identityName shouldBe "team_b"
    }

    "removePath should remove path successfully" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()

      manager.addPath("/metrics", """{"job":"test"}""", context)
      manager.pathMapSize shouldBe 1

      val response = manager.removePath("/metrics", context.agentId)

      response.valid.shouldBeTrue()
      manager.pathMapSize shouldBe 0
    }

    "removePath should fail when path not found" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)

      var response = unregisterPathResponse {}
      val events = captureLogs<ProxyPathManager>(Level.INFO) {
        response =
        manager.removePath("/nonexistent", "agent-123")
      }

      response.valid.shouldBeFalse()
      response.reason shouldBe "Unable to remove path /nonexistent - agentId agent-123 doesn't serve it"
      events.single().formattedMessage shouldContain "path not found"
    }

    // unregisterPath's path reaches removePath unchecked, and its log line and reason wrote it whole (October #4,
    // found while fixing #23).
    "removePath should cut the path it can't remove to 64 characters in the log and the reason" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val longPath = "p".repeat(10_000)

      var reason = ""
      val events =
        captureLogs<ProxyPathManager>(Level.INFO) { reason = manager.removePath(longPath, "agent-123").reason }

      reason shouldContain "p".repeat(64) + "..."
      reason.length shouldBeLessThan 200
      events.single().formattedMessage.length shouldBeLessThan 200
    }

    "removePath should fail when agent ID mismatch" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()

      manager.addPath("/metrics", """{"job":"test"}""", context)

      var response = unregisterPathResponse {}
      val events = captureLogs<ProxyPathManager>(Level.INFO) {
        response =
        manager.removePath("/metrics", "wrong-agent-id")
      }

      // The same answer as for a path nobody serves, so the caller learns neither that the path exists nor which agents
      // serve it; the proxy's log names them (December 4 audit, #30).
      response.valid.shouldBeFalse()
      response.reason shouldBe "Unable to remove path /metrics - agentId wrong-agent-id doesn't serve it"
      response.reason shouldNotContain context.agentId
      events.single().formattedMessage shouldContain "agentIds [${context.agentId}] do"
    }

    "removePath should throw when path is empty" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)

      val exception = shouldThrow<IllegalArgumentException> {
        manager.removePath("", "agent-123")
      }

      exception.message shouldContain "Blank path"
    }

    "removePath should throw when agentId is empty" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)

      val exception = shouldThrow<IllegalArgumentException> {
        manager.removePath("/metrics", "")
      }

      exception.message shouldContain "Blank agentId"
    }

    // Tests partial removal from a consolidated path group. When one agent unregisters the path,
    // only that agent is removed from the group - the path remains registered with the
    // remaining agents. The path is only fully removed when the last agent goes.
    // This ensures continuous availability during rolling deployments or agent restarts.
    // The middle agent, so the entry stored in its place keeps the others in order.
    "removePath should remove one element from consolidated path" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context1 = createMockAgentContext(consolidated = true)
      val context2 = createMockAgentContext(consolidated = true)
      val context3 = createMockAgentContext(consolidated = true)

      manager.addPath("/metrics", """{"job":"test"}""", context1)
      manager.addPath("/metrics", """{"job":"test"}""", context2)
      manager.addPath("/metrics", """{"job":"test"}""", context3)

      val response = manager.removePath("/metrics", context2.agentId)

      response.valid.shouldBeTrue()
      manager.pathMapSize shouldBe 1
      manager.getAgentContextInfo("/metrics").shouldNotBeNull().agentContexts shouldBe [context1, context3]
    }

    "getAgentContextInfo should return null for non-existent path" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)

      val info = manager.getAgentContextInfo("/nonexistent")

      info.shouldBeNull()
    }

    "pathMapSize should return correct count" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context1 = createMockAgentContext()
      val context2 = createMockAgentContext()

      manager.pathMapSize shouldBe 0

      manager.addPath("/metrics1", """{"job":"test"}""", context1)
      manager.pathMapSize shouldBe 1

      manager.addPath("/metrics2", """{"job":"test"}""", context2)
      manager.pathMapSize shouldBe 2

      manager.removePath("/metrics1", context1.agentId)
      manager.pathMapSize shouldBe 1
    }

    "allPathContextInfos should key every registered path, without its leading slash" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()

      manager.addPath("/metrics1", """{"job":"test"}""", context)
      manager.addPath("/metrics2", """{"job":"test"}""", context)
      manager.addPath("/metrics3", """{"job":"test"}""", context)

      val paths = manager.allPathContextInfos().keys

      paths.shouldHaveSize(3)
      paths shouldContain "metrics1"
      paths shouldContain "metrics2"
      paths shouldContain "metrics3"
    }

    "allPathContextInfos should atomically snapshot paths and their info" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context1 = createMockAgentContext(consolidated = true)
      val context2 = createMockAgentContext(consolidated = true)

      manager.addPath("/metrics1", """{"job":"test1"}""", context1)
      manager.addPath("/metrics2", """{"job":"test2"}""", context2)

      val snapshot = manager.allPathContextInfos()

      // Should contain all paths with their info
      snapshot.mapShouldHaveSize(2)
      snapshot.keys shouldContain "metrics1"
      snapshot.keys shouldContain "metrics2"

      // Info should match what was registered
      val info1 = snapshot["metrics1"]
      info1.shouldNotBeNull()
      info1.agentContexts.shouldHaveSize(1)
      info1.agentContexts[0].agentId shouldBe context1.agentId

      val info2 = snapshot["metrics2"]
      info2.shouldNotBeNull()
      info2.agentContexts.shouldHaveSize(1)
      info2.agentContexts[0].agentId shouldBe context2.agentId

      // Removing a path after snapshot should not affect the snapshot
      manager.removePath("/metrics1", context1.agentId)
      snapshot.mapShouldHaveSize(2)
      snapshot["metrics1"].shouldNotBeNull()

      // New snapshot should reflect the removal
      val snapshot2 = manager.allPathContextInfos()
      snapshot2.mapShouldHaveSize(1)
      snapshot2["metrics1"].shouldBeNull()
      snapshot2["metrics2"].shouldNotBeNull()
    }

    "removeFromPathManager should remove all paths for agent" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()

      manager.addPath("/metrics1", """{"job":"test"}""", context)
      manager.addPath("/metrics2", """{"job":"test"}""", context)
      manager.pathMapSize shouldBe 2

      manager.removeFromPathManager(context.agentId, RemovalReason.TERMINATION)

      manager.pathMapSize shouldBe 0
    }

    // ==================== removeFromPathManager Iteration Safety (Bug #4) ====================

    "removeFromPathManager should remove all paths when many paths registered for one agent" {
      // This test verifies that removeFromPathManager correctly removes ALL paths for a
      // disconnecting agent. The old code modified the map during forEach iteration, which
      // could cause ConcurrentHashMap's weakly consistent iterator to skip entries.
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()

      val pathCount = 50
      for (i in 1..pathCount) {
        manager.addPath("/metrics$i", """{"job":"test$i"}""", context)
      }
      manager.pathMapSize shouldBe pathCount

      manager.removeFromPathManager(context.agentId, RemovalReason.TERMINATION)

      manager.pathMapSize shouldBe 0
    }

    "removeFromPathManager should only remove paths for the specified agent" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val agent1 = createMockAgentContext()
      val agent2 = createMockAgentContext()

      // Register paths for both agents
      for (i in 1..20) {
        manager.addPath("/agent1_metrics$i", """{"job":"a1"}""", agent1)
      }
      for (i in 1..10) {
        manager.addPath("/agent2_metrics$i", """{"job":"a2"}""", agent2)
      }
      manager.pathMapSize shouldBe 30

      // Remove only agent1's paths
      manager.removeFromPathManager(agent1.agentId, RemovalReason.TERMINATION)

      // Only agent2's paths should remain
      manager.pathMapSize shouldBe 10
      for (i in 1..10) {
        manager.getAgentContextInfo("/agent2_metrics$i").shouldNotBeNull()
      }
      for (i in 1..20) {
        manager.getAgentContextInfo("/agent1_metrics$i").shouldBeNull()
      }
    }

    "removeFromPathManager should remove agent from consolidated paths without removing the path" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val agent1 = createMockAgentContext(consolidated = true)
      val agent2 = createMockAgentContext(consolidated = true)

      // Both agents share consolidated paths
      for (i in 1..10) {
        manager.addPath("/shared$i", """{"job":"shared"}""", agent1)
        manager.addPath("/shared$i", """{"job":"shared"}""", agent2)
      }
      manager.pathMapSize shouldBe 10

      // Remove agent1 -- paths should remain with only agent2
      manager.removeFromPathManager(agent1.agentId, RemovalReason.TERMINATION)

      manager.pathMapSize shouldBe 10
      for (i in 1..10) {
        val info = manager.getAgentContextInfo("/shared$i")
        info.shouldNotBeNull()
        info.agentContexts.shouldHaveSize(1)
        info.agentContexts[0].agentId shouldBe agent2.agentId
      }
    }

    // ==================== AgentContextInfo.isNotValid() (Bug #8) ====================

    "non-consolidated path should be invalid when single agent is invalid" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()

      // Register while valid, then the agent becomes invalid (disconnect/eviction) while the path is
      // still mapped -- addValidatedPath now rejects an already-invalid context (finding 7, Fix 1).
      manager.addPath("/metrics", """{"job":"test"}""", context)
      every { context.isNotValid() } returns true

      val info = manager.getAgentContextInfo("/metrics")
      info.shouldNotBeNull()
      info.isNotValid().shouldBeTrue()
    }

    "non-consolidated path should be valid when single agent is valid" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()
      // isNotValid() returns false by default from createMockAgentContext

      manager.addPath("/metrics", """{"job":"test"}""", context)

      val info = manager.getAgentContextInfo("/metrics")
      info.shouldNotBeNull()
      info.isNotValid().shouldBeFalse()
    }

    // Bug #8: The old code had `fun isNotValid() = !isConsolidated && agentContexts[0].isNotValid()`
    // which always returned false for consolidated paths. This meant consolidated paths with all
    // invalid agents were still considered valid, causing requests to time out instead of getting
    // an immediate error response.
    "consolidated path should be invalid when all agents are invalid" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context1 = createMockAgentContext(consolidated = true)
      val context2 = createMockAgentContext(consolidated = true)

      // Register both while valid, then both agents become invalid (finding 7, Fix 1 rejects adding an
      // already-invalid context, so invalidate after registration).
      manager.addPath("/metrics", """{"job":"test"}""", context1)
      manager.addPath("/metrics", """{"job":"test"}""", context2)
      every { context1.isNotValid() } returns true
      every { context2.isNotValid() } returns true

      val info = manager.getAgentContextInfo("/metrics")
      info.shouldNotBeNull()
      info.isConsolidated.shouldBeTrue()
      // Before the fix, this returned false even with all agents invalid
      info.isNotValid().shouldBeTrue()
    }

    "consolidated path should be valid when at least one agent is valid" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context1 = createMockAgentContext(consolidated = true)
      val context2 = createMockAgentContext(consolidated = true)

      // Register both while valid, then only context1 becomes invalid (finding 7, Fix 1).
      manager.addPath("/metrics", """{"job":"test"}""", context1)
      manager.addPath("/metrics", """{"job":"test"}""", context2)
      every { context1.isNotValid() } returns true
      every { context2.isNotValid() } returns false

      val info = manager.getAgentContextInfo("/metrics")
      info.shouldNotBeNull()
      info.isConsolidated.shouldBeTrue()
      info.isNotValid().shouldBeFalse()
    }

    // ==================== toPlainText ====================

    "toPlainText should return message when no agents connected" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)

      val text = manager.toPlainText()

      text shouldBe "No agents connected."
    }

    "toPlainText should return formatted path map" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()

      manager.addPath("/metrics", """{"job":"test"}""", context)

      val text = manager.toPlainText()

      text shouldContain "Proxy Path Map"
      text shouldContain "/metrics"
    }

    // ==================== Consolidated/Non-Consolidated Mismatch Tests ====================

    // Bug #8: addPath now rejects consolidated/non-consolidated mismatch instead of
    // silently allowing mixed types, which could cause unexpected fan-out behavior.
    "addPath should reject consolidated agent on non-consolidated path" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val nonConsolidatedContext = createMockAgentContext(consolidated = false)
      val consolidatedContext = createMockAgentContext(consolidated = true)

      manager.addPath("/metrics", """{"job":"test"}""", nonConsolidatedContext).shouldBeNull()
      // Consolidated agent should be rejected on a non-consolidated path
      val rejection = manager.addPath("/metrics", """{"job":"test"}""", consolidatedContext)
      rejection.shouldNotBeNull().cause shouldBe PathRejectionCause.CONSOLIDATION_MISMATCH

      manager.pathMapSize shouldBe 1
      val info = manager.getAgentContextInfo("/metrics")
      info.shouldNotBeNull()
      // Only the original non-consolidated agent should be present
      info.agentContexts.shouldHaveSize(1)
      info.agentContexts[0].agentId shouldBe nonConsolidatedContext.agentId
    }

    "addPath should reject non-consolidated agent on consolidated path" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val consolidatedContext = createMockAgentContext(consolidated = true)
      val nonConsolidatedContext = createMockAgentContext(consolidated = false)

      // First register as consolidated
      manager.addPath("/metrics", """{"job":"test"}""", consolidatedContext).shouldBeNull()
      // Non-consolidated should be rejected on a consolidated path
      val rejection = manager.addPath("/metrics", """{"job":"test2"}""", nonConsolidatedContext)
      rejection.shouldNotBeNull().cause shouldBe PathRejectionCause.CONSOLIDATION_MISMATCH

      manager.pathMapSize shouldBe 1
      val info = manager.getAgentContextInfo("/metrics")
      info.shouldNotBeNull()
      // Original consolidated path should be unchanged
      info.isConsolidated.shouldBeTrue()
      info.agentContexts.shouldHaveSize(1)
      info.agentContexts[0].agentId shouldBe consolidatedContext.agentId
    }

    // Bug #11: addPath returns a descriptive reason string on failure instead of just false
    "addPath should return reason containing 'Consolidated' when consolidated agent rejected" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val nonConsolidatedContext = createMockAgentContext(consolidated = false)
      val consolidatedContext = createMockAgentContext(consolidated = true)

      manager.addPath("/metrics", """{"job":"test"}""", nonConsolidatedContext)
      val reason = manager.addPath("/metrics", """{"job":"test"}""", consolidatedContext)?.reason

      reason.shouldNotBeNull()
      reason shouldContain "Consolidated"
      reason shouldContain "/metrics"
    }

    "addPath should return reason containing 'Non-consolidated' when non-consolidated agent rejected" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val consolidatedContext = createMockAgentContext(consolidated = true)
      val nonConsolidatedContext = createMockAgentContext(consolidated = false)

      manager.addPath("/metrics", """{"job":"test"}""", consolidatedContext)
      val reason = manager.addPath("/metrics", """{"job":"test2"}""", nonConsolidatedContext)?.reason

      reason.shouldNotBeNull()
      reason shouldContain "Non-consolidated"
      reason shouldContain "/metrics"
    }

    "addPath should return null on success" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()

      val result = manager.addPath("/metrics", """{"job":"test"}""", context)

      result.shouldBeNull()
    }

    // ==================== Per-path metric series and path keys ====================

    // A path's per-path metric series go when its last registration does, so a retired path stops holding series
    // in memory and on /metrics.
    "removePath should remove the path's metric series when its last registration goes away" {
      val proxy = createMockProxy()
      val metrics = mockk<ProxyMetrics>(relaxed = true)
      routeMetrics(proxy, metrics)
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()
      manager.addPath("metrics", "{}", context)

      manager.removePath("metrics", context.agentId)

      verify(exactly = 1) { metrics.removePathSeries("metrics") }
    }

    "removePath should keep a consolidated path's metric series while another agent still serves it" {
      val proxy = createMockProxy()
      val metrics = mockk<ProxyMetrics>(relaxed = true)
      routeMetrics(proxy, metrics)
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context1 = createMockAgentContext(consolidated = true)
      val context2 = createMockAgentContext(consolidated = true)
      manager.addPath("metrics", "{}", context1)
      manager.addPath("metrics", "{}", context2)

      manager.removePath("metrics", context1.agentId)
      verify(exactly = 0) { metrics.removePathSeries(any()) }

      manager.removePath("metrics", context2.agentId)
      verify(exactly = 1) { metrics.removePathSeries("metrics") }
    }

    // ProxyMetrics records a path's series only while the path is registered, so a scrape finishing after its path
    // is gone can't re-create them. Registration is what starts that.
    "addPath should start recording the path's metric series" {
      val proxy = createMockProxy()
      val metrics = mockk<ProxyMetrics>(relaxed = true)
      routeMetrics(proxy, metrics)
      val manager = ProxyPathManager(proxy, isTestMode = true)

      manager.addPath("metrics", "{}", createMockAgentContext())

      verify(exactly = 1) { metrics.pathRegistered("metrics", "", manager.pathBytes) }
    }

    "a rejected addPath should not start recording metric series" {
      val proxy = createMockProxy()
      val metrics = mockk<ProxyMetrics>(relaxed = true)
      routeMetrics(proxy, metrics)
      val manager = ProxyPathManager(proxy, isTestMode = true)

      manager.addPath("app/metrics", "{}", createMockAgentContext()).shouldNotBeNull()

      verify(exactly = 0) { metrics.pathRegistered(any(), any(), any()) }
    }

    // addPath strips one leading slash and the multi-segment check then stripped another, so "//foo" passed as "foo"
    // and was stored under "/foo", a key no scrape can look up -- the bug stored-key normalization fixed, back again.
    "a path with two leading slashes should be rejected as an invalid path" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)

      for (path in ["//foo", "//"]) {
        withClue(path) {
          manager.addPath(path, "{}", AgentContext("remote-1")).shouldNotBeNull().cause shouldBe
            PathRejectionCause.INVALID_PATH
        }
      }
      manager.pathMapSize shouldBe 0
    }

    // ==================== Path limits ====================

    // An identity limited to team-a-* could still register unlimited matching paths, each adding a path-map entry, a
    // service-discovery target, and per-path metric series. The cap bounds what one agent connection can add.
    "an agent at maxPathsPerAgent should be refused another path, as PATH_LIMIT_REACHED" {
      val manager = ProxyPathManager(createLimitedProxy(maxPathsPerAgent = 3), isTestMode = true)
      val context = createMockAgentContext()
      ["a", "b", "c"].forEach { manager.addPath(it, "{}", context).shouldBeNull() }

      val rejection = manager.addPath("d", "{}", context)

      rejection.shouldNotBeNull().cause shouldBe PathRejectionCause.PATH_LIMIT_REACHED
      rejection.reason shouldContain "3"
      manager.pathMapSize shouldBe 3
    }

    "re-registering a path the agent already serves should not count against its cap" {
      val manager = ProxyPathManager(createLimitedProxy(maxPathsPerAgent = 2), isTestMode = true)
      val context = createMockAgentContext()
      manager.addPath("a", "{}", context).shouldBeNull()
      manager.addPath("b", "{}", context).shouldBeNull()

      manager.addPath("a", "{}", context).shouldBeNull()
    }

    "other agents' paths should not count toward an agent's cap" {
      val manager = ProxyPathManager(createLimitedProxy(maxPathsPerAgent = 1), isTestMode = true)
      manager.addPath("a", "{}", createMockAgentContext()).shouldBeNull()

      manager.addPath("b", "{}", createMockAgentContext()).shouldBeNull()
    }

    // The count follows every way a path leaves an agent, or a full agent could never register again.
    "a path that leaves an agent by unregister, displacement, or disconnect should make room again" {
      val manager = ProxyPathManager(createLimitedProxy(maxPathsPerAgent = 2), isTestMode = true)
      val agent = createMockAgentContext()
      manager.addPath("a", "{}", agent).shouldBeNull()
      manager.addPath("b", "{}", agent).shouldBeNull()

      manager.removePath("a", agent.agentId)
      manager.addPath("c", "{}", agent).shouldBeNull()

      // Another agent of the same (empty) identity takes path b over.
      manager.addPath("b", "{}", createMockAgentContext()).shouldBeNull()
      manager.addPath("d", "{}", agent).shouldBeNull()

      manager.removeFromPathManager(agent.agentId, RemovalReason.TERMINATION)
      manager.addPath("e", "{}", agent).shouldBeNull()
      manager.addPath("f", "{}", agent).shouldBeNull()
    }

    "leaving a consolidated path should make room again" {
      val manager = ProxyPathManager(createLimitedProxy(maxPathsPerAgent = 1), isTestMode = true)
      val agent = createMockAgentContext(consolidated = true)
      manager.addPath("shared", "{}", createMockAgentContext(consolidated = true)).shouldBeNull()
      manager.addPath("shared", "{}", agent).shouldBeNull()

      manager.removePath("shared", agent.agentId)

      manager.addPath("other", "{}", agent).shouldBeNull()
    }

    "a maxPathsPerAgent of 0 should mean no limit" {
      val manager = ProxyPathManager(createLimitedProxy(maxPathsPerAgent = 0), isTestMode = true)
      val context = createMockAgentContext()

      repeat(50) { manager.addPath("p$it", "{}", context).shouldBeNull() }
    }

    // So an operator hears about an agent nearing the cap before its registrations start failing.
    "an agent reaching 80% of maxPathsPerAgent should be warned about once" {
      val manager = ProxyPathManager(createLimitedProxy(maxPathsPerAgent = 5), isTestMode = true)
      val context = createMockAgentContext()

      val warnings =
        captureLogs<ProxyPathManager>(Level.WARN) {
          repeat(5) { manager.addPath("p$it", "{}", context) }
        }.map { it.formattedMessage }.filter { "maxPathsPerAgent" in it }

      warnings shouldHaveSize 1
      warnings.single() shouldContain "4 of 5"
    }

    // An agent whose discovery file churns unregisters a path and registers another, and each such swap at the
    // threshold warned again. It warns again only once the count has fallen below 70%, and an agent that leaves starts
    // over.
    "an agent's 80% warning for maxPathsPerAgent should come once, until its count falls below 70%" {
      val manager = ProxyPathManager(createLimitedProxy(maxPathsPerAgent = 10), isTestMode = true)
      val agent = createMockAgentContext()

      val warnings =
        captureLogs<ProxyPathManager>(Level.WARN) {
          (1..8).forEach { manager.addPath("p$it", "{}", agent) }
          // Down to 7 and back to 8: still warned of.
          manager.removePath("p8", agent.agentId)
          manager.addPath("p9", "{}", agent)
          // Down to 6, below 70%, and back to 8: warned again.
          manager.removePath("p9", agent.agentId)
          manager.removePath("p7", agent.agentId)
          manager.addPath("p7", "{}", agent)
          manager.addPath("p8", "{}", agent)
          // Gone, and back with 8: warned again.
          manager.removeFromPathManager(agent.agentId, RemovalReason.TERMINATION)
          (1..8).forEach { manager.addPath("p$it", "{}", agent) }
        }.map { it.formattedMessage }.filter { "maxPathsPerAgent" in it }

      warnings shouldHaveSize 3
      warnings.forEach { it shouldContain "serves 8 of 10" }
    }

    "a path longer than maxPathLength should be rejected as an invalid path" {
      val manager = ProxyPathManager(createLimitedProxy(maxPathLength = 8), isTestMode = true)
      val context = createMockAgentContext()

      manager.addPath("/12345678", "{}", context).shouldBeNull()
      val rejection = manager.addPath("123456789", "{}", context)

      rejection.shouldNotBeNull().cause shouldBe PathRejectionCause.INVALID_PATH
      rejection.reason shouldContain "maxPathLength"
    }

    "labels larger than maxLabelsSizeBytes should be rejected as an invalid path" {
      val manager = ProxyPathManager(createLimitedProxy(maxLabelsSizeBytes = 16), isTestMode = true)
      val context = createMockAgentContext()

      manager.addPath("small", """{"a":"b"}""", context).shouldBeNull()
      val rejection = manager.addPath("large", """{"team":"abcdefghijklmnop"}""", context)

      rejection.shouldNotBeNull().cause shouldBe PathRejectionCause.INVALID_PATH
      rejection.reason shouldContain "maxLabelsSizeBytes"
      manager.pathMapSize shouldBe 1
    }

    // Within maxLabelsSizeBytes' 8 KiB, about 900 one-character labels kept over 130 KiB a path once parsed, so a few
    // thousand registrations exhausted a small heap. Every label counts, those service discovery leaves out included,
    // since the proxy parses them all.
    "labels with more than maxLabelsPerPath labels should be rejected as an invalid path" {
      val manager = ProxyPathManager(createLimitedProxy(maxLabelsPerPath = 2), isTestMode = true)
      val context = createMockAgentContext()

      manager.addPath("two", """{"a":"1","b":"2"}""", context).shouldBeNull()
      for (labels in ["""{"a":"1","b":"2","c":"3"}""", """{"__a":"1","b":2,"c":null}"""]) {
        val rejection = manager.addPath("three", labels, context)
        rejection.shouldNotBeNull().cause shouldBe PathRejectionCause.INVALID_PATH
        rejection.reason shouldContain "3 labels"
        rejection.reason shouldContain "maxLabelsPerPath (2)"
      }
      // Labels that aren't a JSON object hold none, and are left out of service discovery as before.
      manager.addPath("not-an-object", "[1, 2, 3, 4]", context).shouldBeNull()
      manager.pathMapSize shouldBe 2
    }

    "a maxLabelsPerPath of 0 should mean no limit" {
      val manager = ProxyPathManager(createLimitedProxy(maxLabelsPerPath = 0), isTestMode = true)
      val labels = (1..200).joinToString(",", "{", "}") { """"l$it":"v"""" }

      manager.addPath("many", labels, createMockAgentContext()).shouldBeNull()
      manager.getAgentContextInfo("many").shouldNotBeNull().labels.size shouldBe 200
    }

    // The entry kept the labels as sent beside a parsed copy, and the dashboard parsed them again on each collect.
    "an accepted path's entry should keep one copy of its labels, parsed" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)

      manager.addPath("metrics", """{ "team": "web",  "env": "prod" }""", createMockAgentContext()).shouldBeNull()

      val info = manager.getAgentContextInfo("metrics").shouldNotBeNull()
      info.labels shouldBe JsonObject(mapOf("team" to JsonPrimitive("web"), "env" to JsonPrimitive("prod")))
      // Service discovery serves every label, so it reads the same object.
      info.sdLabels shouldBeSameInstanceAs info.labels
      // /debug prints the labels once.
      info.toString() shouldContain """labels={"team":"web","env":"prod"}"""
      info.toString() shouldNotContain "sdLabels"
    }

    // ==================== Agents per path ====================

    // Each scrape of a consolidated path goes to every agent on it, and takes an in-flight slot for each (December 4
    // audit, #11).
    "a consolidated path with maxAgentsPerPath live agents should refuse another, as PATH_FULL, until one leaves" {
      val manager = ProxyPathManager(createLimitedProxy(maxAgentsPerPath = 2), isTestMode = true)
      val first = createAgentContext(consolidated = true)
      val second = createAgentContext(consolidated = true)
      manager.addPath("shared", "{}", first).shouldBeNull()
      manager.addPath("shared", "{}", second).shouldBeNull()

      val third = createAgentContext(consolidated = true)
      val rejection = manager.addPath("shared", "{}", third)

      rejection.shouldNotBeNull().cause shouldBe PathRejectionCause.PATH_FULL
      rejection.reason shouldContain "Path /shared already has 2 agents"
      rejection.reason shouldContain "maxAgentsPerPath limit (2)"
      manager.getAgentContextInfo("shared").shouldNotBeNull().agentContexts shouldBe [first, second]
      // An agent already on the path registers it again, and a gone agent leaves room before it's swept.
      manager.addPath("shared", "{}", second).shouldBeNull()
      first.invalidate()
      manager.addPath("shared", "{}", third).shouldBeNull()
      manager.getAgentContextInfo("shared").shouldNotBeNull().agentContexts shouldBe [second, third]
      // The gone agent's count and bytes went with it, so its sweep, which finds it serving nothing, has nothing left
      // to give back (finding 8).
      manager.pathCountFor(first.agentId) shouldBe 0
      manager.pathBytes.held shouldBe 2 * chargeOf("shared")
      manager.removeFromPathManager(first.agentId, RemovalReason.TERMINATION) shouldBe 0
      manager.pathBytes.held shouldBe 2 * chargeOf("shared")
    }

    "maxAgentsPerPath should leave an exclusive path's takeover alone, and 0 should mean no limit" {
      val limited = ProxyPathManager(createLimitedProxy(maxAgentsPerPath = 1), isTestMode = true)
      limited.addPath("solo", "{}", createAgentContext()).shouldBeNull()
      limited.addPath("solo", "{}", createAgentContext()).shouldBeNull()

      val unlimited = ProxyPathManager(createLimitedProxy(maxAgentsPerPath = 0), isTestMode = true)
      repeat(5) { unlimited.addPath("shared", "{}", createAgentContext(consolidated = true)).shouldBeNull() }
      unlimited.getAgentContextInfo("shared").shouldNotBeNull().agentContexts shouldHaveSize 5
    }

    // ==================== Paths per identity ====================

    // maxPathsPerAgent counts one connection, and an identity may open any number, each with a quota of its own.
    "agents of one identity should together be refused past maxPathsPerIdentity, as PATH_LIMIT_REACHED" {
      val manager = ProxyPathManager(createLimitedProxy(maxPathsPerIdentity = 3), isTestMode = true)
      val first = createMockAgentContext()
      val second = createMockAgentContext()
      manager.addPath("a", "{}", first, asIdentity("team_a")).shouldBeNull()
      manager.addPath("b", "{}", first, asIdentity("team_a")).shouldBeNull()
      manager.addPath("c", "{}", second, asIdentity("team_a")).shouldBeNull()

      val rejection = manager.addPath("d", "{}", second, asIdentity("team_a"))

      rejection.shouldNotBeNull().cause shouldBe PathRejectionCause.PATH_LIMIT_REACHED
      rejection.reason shouldContain "identity 'team_a'"
      rejection.reason shouldContain "maxPathsPerIdentity limit (3)"
      manager.identityPathCountFor("team_a") shouldBe 3
      // Another identity has a limit of its own.
      manager.addPath("d", "{}", createMockAgentContext(), asIdentity("team_b")).shouldBeNull()
      manager.identityPathCountFor("team_b") shouldBe 1
    }

    // As for maxAgentsPerIdentity: with agent auth off, or only the legacy agentToken, every agent has one identity.
    "agents with no auth identity should share one maxPathsPerIdentity limit" {
      val manager = ProxyPathManager(createLimitedProxy(maxPathsPerIdentity = 2), isTestMode = true)
      manager.addPath("a", "{}", createMockAgentContext()).shouldBeNull()
      manager.addPath("b", "{}", createMockAgentContext()).shouldBeNull()

      val rejection = manager.addPath("c", "{}", createMockAgentContext())

      rejection.shouldNotBeNull().cause shouldBe PathRejectionCause.PATH_LIMIT_REACHED
      rejection.reason shouldContain "with no auth identity"
      manager.identityPathCountFor("") shouldBe 2
    }

    // The identity's count follows every way a path leaves one of its agents, or a full identity could never register
    // again.
    "a path that leaves an identity's agent by unregister, displacement, or disconnect should make room again" {
      val manager = ProxyPathManager(createLimitedProxy(maxPathsPerIdentity = 2), isTestMode = true)
      val agent = createMockAgentContext()
      manager.addPath("a", "{}", agent, asIdentity("team_a")).shouldBeNull()
      manager.addPath("b", "{}", agent, asIdentity("team_a")).shouldBeNull()

      manager.removePath("a", agent.agentId)
      manager.identityPathCountFor("team_a") shouldBe 1
      manager.addPath("c", "{}", agent, asIdentity("team_a")).shouldBeNull()

      // An agent of the same identity takes b over, which leaves the identity's count as it was.
      val other = createMockAgentContext()
      manager.addPath("b", "{}", other, asIdentity("team_a")).shouldBeNull()
      manager.identityPathCountFor("team_a") shouldBe 2

      manager.removeFromPathManager(agent.agentId, RemovalReason.TERMINATION)
      manager.identityPathCountFor("team_a") shouldBe 1
      manager.removeFromPathManager(other.agentId, RemovalReason.TERMINATION)
      manager.identityPathCountFor("team_a") shouldBe 0
      manager.addPath("e", "{}", createMockAgentContext(), asIdentity("team_a")).shouldBeNull()
      manager.addPath("f", "{}", createMockAgentContext(), asIdentity("team_a")).shouldBeNull()
    }

    // A redeploy at the limit takes over its own paths: each takeover adds a path to the new agent and takes one from
    // the old, so the identity's count doesn't change. A consolidated join adds one.
    "an identity at maxPathsPerIdentity should still take over its own exclusive paths, but not join another" {
      val manager = ProxyPathManager(createLimitedProxy(maxPathsPerIdentity = 2), isTestMode = true)
      val old = createMockAgentContext()
      manager.addPath("a", "{}", old, asIdentity("team_a")).shouldBeNull()
      manager.addPath("b", "{}", old, asIdentity("team_a")).shouldBeNull()

      val redeployed = createMockAgentContext()
      manager.addPath("a", "{}", redeployed, asIdentity("team_a")).shouldBeNull()
      manager.addPath("b", "{}", redeployed, asIdentity("team_a")).shouldBeNull()
      manager.identityPathCountFor("team_a") shouldBe 2

      val consolidated = ProxyPathManager(createLimitedProxy(maxPathsPerIdentity = 1), isTestMode = true)
      consolidated.addPath("shared", "{}", createMockAgentContext(consolidated = true), asIdentity("team_a"))
        .shouldBeNull()
      consolidated.addPath("shared", "{}", createMockAgentContext(consolidated = true), asIdentity("team_a"))
        .shouldNotBeNull().cause shouldBe PathRejectionCause.PATH_LIMIT_REACHED
    }

    // A client may present another identity's token on a later call. Its paths still come off the identity they were
    // counted against, and so do their bytes, so neither drifts: added to team_b and given back from team_a, which
    // drops what would go below 0, the bytes would hold team_b's budget for good (finding 26).
    "an agent's paths should count against the identity its first path registered as" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val one = chargeOf("a")
      val agent = createMockAgentContext()
      manager.addPath("a", "{}", agent, asIdentity("team_a")).shouldBeNull()
      manager.addPath("b", "{}", agent, asIdentity("team_b")).shouldBeNull()

      manager.identityPathCountFor("team_a") shouldBe 2
      manager.identityPathCountFor("team_b") shouldBe 0
      manager.pathBytes.heldBy("team_a") shouldBe 2 * one
      manager.pathBytes.heldBy("team_b") shouldBe 0
      manager.removePath("b", agent.agentId)
      manager.identityPathCountFor("team_a") shouldBe 1
      manager.pathBytes.heldBy("team_a") shouldBe one
      manager.pathBytes.heldBy("team_b") shouldBe 0
      manager.removeFromPathManager(agent.agentId, RemovalReason.TERMINATION)
      manager.identityPathCountFor("team_a") shouldBe 0
      manager.pathBytes.snapshot() shouldBe emptyMap()

      // Once it serves none, the identity it counts against is its next path's.
      manager.addPath("c", "{}", agent, asIdentity("team_b")).shouldBeNull()
      manager.identityPathCountFor("team_b") shouldBe 1
      manager.pathBytes.snapshot() shouldBe mapOf("team_b" to one)
    }

    "a maxPathsPerIdentity of 0 should mean no limit" {
      val manager = ProxyPathManager(createLimitedProxy(maxPathsPerIdentity = 0), isTestMode = true)

      repeat(50) { manager.addPath("p$it", "{}", createMockAgentContext(), asIdentity("team_a")).shouldBeNull() }
      manager.identityPathCountFor("team_a") shouldBe 50
    }

    // ==================== Path budgets ====================

    // The path limits count paths, while a path's labels alone can take 18 KiB, so the proxy also bounds what the paths
    // hold, in bytes, as PathFootprint estimates it (December 4 audit, #4).
    "an identity's registrations past maxPathMBytesPerIdentity should be refused as PATH_BUDGET_FULL" {
      val one = chargeOf("a")
      val manager =
        ProxyPathManager(
          createMockProxy(),
          isTestMode = true,
          budgets = Budgets(total = 10 * one, perIdentity = 2 * one + one / 2),
        )
      val agent = createMockAgentContext()
      manager.addPath("a", "{}", agent, asIdentity("team_a")).shouldBeNull()
      manager.addPath("b", "{}", agent, asIdentity("team_a")).shouldBeNull()

      val rejection = manager.addPath("c", "{}", agent, asIdentity("team_a"))

      rejection.shouldNotBeNull().cause shouldBe PathRejectionCause.PATH_BUDGET_FULL
      rejection.reason shouldContain "/c"
      rejection.reason shouldContain "identity 'team_a'"
      rejection.reason shouldContain "maxPathMBytesPerIdentity"
      manager.pathBytes.heldBy("team_a") shouldBe 2 * one
      manager.identityPathCountFor("team_a") shouldBe 2
      // Another identity has a budget of its own.
      manager.addPath("c", "{}", createMockAgentContext(), asIdentity("team_b")).shouldBeNull()
    }

    "registrations past maxPathMBytes should be refused, whatever the identity" {
      val one = chargeOf("a")
      val manager =
        ProxyPathManager(
          createMockProxy(),
          isTestMode = true,
          budgets = Budgets(total = 2 * one + one / 2, perIdentity = 10 * one),
        )
      manager.addPath("a", "{}", createMockAgentContext(), asIdentity("team_a")).shouldBeNull()
      manager.addPath("b", "{}", createMockAgentContext(), asIdentity("team_b")).shouldBeNull()

      var refused: PathRejection? = null
      val logged =
        rejectionLogs("of memory, refused") {
          refused = manager.addPath("c", "{}", createMockAgentContext(), asIdentity("team_c"))
        }.map { it.formattedMessage }

      val rejection = refused.shouldNotBeNull()
      rejection.cause shouldBe PathRejectionCause.PATH_BUDGET_FULL
      rejection.reason shouldContain "proxy.internal.maxPathMBytes allows"
      // Every identity's paths count toward the total, so its figures stay in the proxy's log (December 4 audit, #30).
      rejection.reason shouldNotContain IdentityBytes.shown(2 * one)
      logged.single() shouldContain IdentityBytes.shown(2 * one)
      manager.pathBytes.held shouldBe 2 * one
      manager.pathMapSize shouldBe 2
    }

    // Re-registering a path it serves doesn't count against an agent's path limits, but registering every path with no
    // labels, and then again with many, mustn't get past the budgets.
    "a re-registration holding more than before should be refused past the budget, and one holding as much accepted" {
      val one = chargeOf("a")
      val manager =
        ProxyPathManager(createMockProxy(), isTestMode = true, budgets = Budgets(total = one, perIdentity = one))
      val agent = createMockAgentContext()
      manager.addPath("a", "{}", agent).shouldBeNull()

      val labeled = """{"team":"${"x".repeat(200)}"}"""
      val rejection = manager.addPath("a", labeled, agent)

      rejection.shouldNotBeNull().cause shouldBe PathRejectionCause.PATH_BUDGET_FULL
      manager.pathBytes.held shouldBe one
      manager.getAgentContextInfo("a").shouldNotBeNull().labels shouldBe Proxy.NO_LABELS
      manager.addPath("a", "{}", agent).shouldBeNull()
      manager.pathBytes.held shouldBe one
    }

    "a re-registration should change what the path holds by what its new registration holds past its old one" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val agent = createMockAgentContext()
      val labeled = """{"team":"${"x".repeat(200)}"}"""

      manager.addPath("a", labeled, agent).shouldBeNull()
      manager.pathBytes.held shouldBe chargeOf("a", labeled)
      manager.addPath("a", "{}", agent).shouldBeNull()
      manager.pathBytes.held shouldBe chargeOf("a")
    }

    // A redeploy at its budget takes over its own exclusive paths: each takeover gives back what the old agent's
    // registration held.
    "an identity at maxPathMBytesPerIdentity should still take over its own exclusive paths" {
      val one = chargeOf("a")
      val manager =
        ProxyPathManager(
          createMockProxy(),
          isTestMode = true,
          budgets = Budgets(total = 10 * one, perIdentity = 2 * one),
        )
      val old = createMockAgentContext()
      manager.addPath("a", "{}", old, asIdentity("team_a")).shouldBeNull()
      manager.addPath("b", "{}", old, asIdentity("team_a")).shouldBeNull()

      val redeployed = createMockAgentContext()
      manager.addPath("a", "{}", redeployed, asIdentity("team_a")).shouldBeNull()
      manager.addPath("b", "{}", redeployed, asIdentity("team_a")).shouldBeNull()

      manager.pathBytes.heldBy("team_a") shouldBe 2 * one
      manager.addPath("c", "{}", redeployed, asIdentity("team_a")).shouldNotBeNull().cause shouldBe
        PathRejectionCause.PATH_BUDGET_FULL
    }

    // A consolidated path keeps its first agent's labels, whatever a joining agent sends, and keeps them after that
    // agent leaves. Charged for its own labels, a joiner with none would leave the labels uncounted once it was alone.
    "an agent joining a consolidated path should be charged for the labels the path keeps" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val labeled = """{"team":"${"x".repeat(200)}"}"""
      val first = createMockAgentContext(consolidated = true)
      val joiner = createMockAgentContext(consolidated = true)
      manager.addPath("shared", labeled, first).shouldBeNull()
      val held = manager.pathBytes.held

      manager.addPath("shared", "{}", joiner).shouldBeNull()
      manager.pathBytes.held shouldBe 2 * held
      manager.removePath("shared", first.agentId)

      manager.getAgentContextInfo("shared").shouldNotBeNull().labels.keys shouldBe setOf("team")
      manager.pathBytes.held shouldBe held
    }

    // The kept labels are what the joiner is charged for, so they're what the budget refuses: a budget with room for
    // the joiner's own labels, none, and not for the path's refuses it, and the path stays as it was.
    "an agent joining a consolidated path should be refused past a budget the labels the path keeps take it past" {
      val labeled = """{"team":"${"x".repeat(200)}"}"""
      val keptCharge = chargeOf("shared", labeled)
      val ownCharge = chargeOf("shared")
      val manager =
        ProxyPathManager(
          createMockProxy(),
          isTestMode = true,
          budgets = Budgets(total = keptCharge + ownCharge, perIdentity = keptCharge + ownCharge),
        )
      val first = createMockAgentContext(consolidated = true)
      val joiner = createMockAgentContext(consolidated = true)
      manager.addPath("shared", labeled, first).shouldBeNull()

      manager.addPath("shared", "{}", joiner).shouldNotBeNull().cause shouldBe PathRejectionCause.PATH_BUDGET_FULL

      manager.getAgentContextInfo("shared").shouldNotBeNull().agentContexts shouldBe [first]
      manager.pathCountFor(joiner.agentId) shouldBe 0
      manager.pathBytes.held shouldBe keptCharge
    }

    // What a path holds follows every way it leaves an agent, or a full budget could never take a registration again.
    "a path that leaves an agent by unregister, displacement, or disconnect should give back what it held" {
      val one = chargeOf("a")
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val agent = createMockAgentContext()
      manager.addPath("a", "{}", agent, asIdentity("team_a")).shouldBeNull()
      manager.addPath("b", "{}", agent, asIdentity("team_a")).shouldBeNull()
      manager.pathBytes.heldBy("team_a") shouldBe 2 * one

      manager.removePath("a", agent.agentId)
      manager.pathBytes.heldBy("team_a") shouldBe one

      val other = createMockAgentContext()
      manager.addPath("b", "{}", other, asIdentity("team_a")).shouldBeNull()
      manager.pathBytes.heldBy("team_a") shouldBe one

      manager.removeFromPathManager(agent.agentId, RemovalReason.TERMINATION)
      manager.pathBytes.heldBy("team_a") shouldBe one
      manager.removeFromPathManager(other.agentId, RemovalReason.TERMINATION)
      manager.pathBytes.held shouldBe 0
      manager.pathBytes.snapshot() shouldBe emptyMap()
    }

    // A registration's ring of recent scrapes, kept with the dashboard on, counts as the path registers.
    "a path should be charged for its ring of recent scrapes with the dashboard on" {
      val proxy = createMockProxy()
      every { proxy.pathHistory } returns mockk<PathHistory>(relaxed = true) { every { historySize } returns 20 }
      val manager = ProxyPathManager(proxy, isTestMode = true)

      manager.addPath("a", "{}", createMockAgentContext()).shouldBeNull()

      manager.pathBytes.held shouldBe chargeOf("a") + PathFootprint.RING + 20 * PathFootprint.RECORD
    }

    // An exclusive path keeps up to PathWaiters.MAX_PER_PATH of the agents it was taken from waiting to take it back, a
    // full list about twice what a path with no labels holds, and counted nothing (December 16 #8). The list now counts
    // against the path's identity as it changes, and gives back what it held as agents leave it or the path goes.
    "a path's waiting list should count against its identity, and give back what it held as agents leave it" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val team = asIdentity("team_a")
      val teamReclaim = PathMetadata(identityName = "team_a", reclaim = true)
      val holder = noticed("launch-holder")
      val taker = noticed("launch-taker")
      val reclaimer = noticed("launch-reclaimer")
      manager.addPath("metrics", "{}", holder, team).shouldBeNull()
      val one = manager.pathBytes.heldBy("team_a")

      // The agent the path was taken from waits on it, and so does one whose reclaim the path refused.
      manager.addPath("metrics", "{}", taker, team).shouldBeNull()
      manager.pathBytes.heldBy("team_a") shouldBe one + PathFootprint.waiting("metrics", 1)
      manager.addPath("metrics", "{}", reclaimer, teamReclaim).shouldNotBeNull().cause shouldBe
        PathRejectionCause.HELD_BY_ANOTHER_AGENT
      manager.getAgentContextInfo("metrics").shouldNotBeNull().waiting shouldBe [holder, reclaimer]
      manager.pathBytes.heldBy("team_a") shouldBe one + PathFootprint.waiting("metrics", 2)

      manager.removePath("metrics", reclaimer.agentId)
      manager.pathBytes.heldBy("team_a") shouldBe one + PathFootprint.waiting("metrics", 1)
      manager.disconnect(holder)
      manager.pathBytes.heldBy("team_a") shouldBe one

      // A path that goes gives back its list with it.
      manager.addPath("metrics", "{}", reclaimer, teamReclaim).shouldNotBeNull()
      manager.pathBytes.heldBy("team_a") shouldBe one + PathFootprint.waiting("metrics", 1)
      manager.removePath("metrics", taker.agentId)
      manager.pathBytes.held shouldBe 0
      manager.pathBytes.snapshot() shouldBe emptyMap()
    }

    // PathFootprint.waiting charges an empty waiting list nothing, as it is the one every entry shares. The last agent
    // to leave a list, by unregistering the path or by disconnecting, left the entry a new empty list of its own, which
    // no budget counted.
    "an entry whose last waiting agent leaves should hold the empty list every entry shares" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val shared = AgentContextInfo(isConsolidated = false, agentContexts = []).waiting
      val holder = noticed("launch-holder")
      val unregistering = noticed("launch-unregistering")
      val disconnecting = noticed("launch-disconnecting")
      manager.addPath("a_metrics", "{}", unregistering).shouldBeNull()
      manager.addPath("a_metrics", "{}", holder).shouldBeNull()
      manager.addPath("b_metrics", "{}", disconnecting).shouldBeNull()
      manager.addPath("b_metrics", "{}", holder).shouldBeNull()
      manager.getAgentContextInfo("a_metrics").shouldNotBeNull().waiting shouldBe [unregistering]
      manager.getAgentContextInfo("b_metrics").shouldNotBeNull().waiting shouldBe [disconnecting]

      manager.removePath("a_metrics", unregistering.agentId).valid.shouldBeFalse()
      manager.disconnect(disconnecting)

      manager.getAgentContextInfo("a_metrics").shouldNotBeNull().waiting shouldBeSameInstanceAs shared
      manager.getAgentContextInfo("b_metrics").shouldNotBeNull().waiting shouldBeSameInstanceAs shared
    }

    // Past a budget, an agent is left off the list, as one past PathWaiters.MAX_PER_PATH is: the latest are kept, and
    // one left off isn't told once the path is free, so its reclaim loop takes the path back without the notice.
    "an agent the path budgets have no room for should be left off the path's waiting list" {
      val budget = chargeOf("metrics") + PathFootprint.waiting("metrics", 1)
      val manager =
        ProxyPathManager(createMockProxy(), isTestMode = true, budgets = Budgets(total = budget, perIdentity = budget))
      val holder = noticed("launch-holder")
      val taker = noticed("launch-taker")
      val reclaimer = noticed("launch-reclaimer")
      manager.addPath("metrics", "{}", holder).shouldBeNull()
      manager.addPath("metrics", "{}", taker).shouldBeNull()

      manager.addPath("metrics", "{}", reclaimer, reclaim).shouldNotBeNull().cause shouldBe
        PathRejectionCause.HELD_BY_ANOTHER_AGENT

      manager.getAgentContextInfo("metrics").shouldNotBeNull().waiting shouldBe [reclaimer]
      manager.pathBytes.held shouldBe budget
      waitingNotices(holder)
      waitingNotices(reclaimer)
      manager.removePath("metrics", taker.agentId)
      waitingNotices(holder).shouldBeEmpty()
      waitingNotices(reclaimer) shouldBe [noticeOf("metrics")]
    }

    // A takeover's waiting list was checked against the budgets before the takeover was counted, beside the displaced
    // agent's registration rather than the new one's: a list fitted that a larger registration then took past a budget,
    // and one a smaller registration had room for was cut. It's now checked as the takeover leaves the budgets.
    "a takeover's waiting list should be checked against the budgets as the takeover leaves them" {
      val labeled = """{"team":"${"x".repeat(200)}"}"""
      val large = chargeOf("metrics", labeled)
      val small = chargeOf("metrics")
      // The small registration and one waiter fit within the large registration's bytes, which the budgets are.
      (small + PathFootprint.waiting("metrics", 1) < large).shouldBeTrue()
      val growing =
        ProxyPathManager(createMockProxy(), isTestMode = true, budgets = Budgets(total = large, perIdentity = large))
      val shrinking =
        ProxyPathManager(createMockProxy(), isTestMode = true, budgets = Budgets(total = large, perIdentity = large))
      val smallHolder = noticed("launch-small")
      val largeHolder = noticed("launch-large")
      growing.addPath("metrics", "{}", smallHolder).shouldBeNull()
      shrinking.addPath("metrics", labeled, largeHolder).shouldBeNull()

      growing.addPath("metrics", labeled, noticed("launch-larger")).shouldBeNull()
      shrinking.addPath("metrics", "{}", noticed("launch-smaller")).shouldBeNull()

      assertSoftly {
        withClue("a larger registration, which leaves no room for the list") {
          growing.getAgentContextInfo("metrics")?.waiting.orEmpty().shouldBeEmpty()
          growing.pathBytes.held shouldBe large
        }
        withClue("a smaller registration, which leaves room for it") {
          shrinking.getAgentContextInfo("metrics")?.waiting shouldBe [largeHolder]
          shrinking.pathBytes.held shouldBe small + PathFootprint.waiting("metrics", 1)
        }
      }
    }

    // Service discovery shows an agent's name only for its paths: a fresh connection, which registers before its paths,
    // has it build nothing again.
    "noteAgentChanged should move the path map's version only for an agent serving a path" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val agentContext = createAgentContext()
      val fresh = manager.pathMapVersion

      manager.noteAgentChanged(agentContext.agentId)
      manager.pathMapVersion shouldBe fresh

      manager.addPath("a", "{}", agentContext).shouldBeNull()
      val serving = manager.pathMapVersion
      manager.noteAgentChanged(agentContext.agentId)
      manager.pathMapVersion shouldBe serving + 1
    }

    // What proxy_identity_paths, proxy_agent_paths_max, and proxy_consolidated_path_agents report.
    "the snapshots should give each identity's paths, the busiest agent's, and each consolidated path's agents" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      manager.pathCountSnapshot() shouldBe PathCounts.Snapshot(emptyMap(), 0)

      val busy = createAgentContext()
      ["a", "b", "c"].forEach { manager.addPath(it, "{}", busy, asIdentity("team_a")).shouldBeNull() }
      manager.addPath("d", "{}", createAgentContext(), asIdentity("team_b")).shouldBeNull()
      val first = createAgentContext(consolidated = true)
      val second = createAgentContext(consolidated = true)
      manager.addPath("shared", "{}", first).shouldBeNull()
      manager.addPath("shared", "{}", second).shouldBeNull()

      manager.pathCountSnapshot() shouldBe PathCounts.Snapshot(mapOf("team_a" to 3, "team_b" to 1, "" to 2), 3)
      manager.consolidatedPathAgents() shouldBe mapOf("shared" to 2)
      manager.removeFromPathManager(first.agentId, RemovalReason.TERMINATION)
      manager.consolidatedPathAgents() shouldBe mapOf("shared" to 1)
      manager.removeFromPathManager(second.agentId, RemovalReason.TERMINATION)
      manager.consolidatedPathAgents() shouldBe emptyMap()
      manager.removeFromPathManager(busy.agentId, RemovalReason.TERMINATION)
      manager.pathCountSnapshot() shouldBe PathCounts.Snapshot(mapOf("team_b" to 1), 1)
    }

    // The gauges take these snapshots on each scrape while agents register. Each is copied under the path map's lock,
    // so it never reads the counts while another thread changes them, and only grows while paths only register.
    "the snapshots should stay whole while agents register concurrently" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      // Every consolidated agent is of one identity, as agents joining a consolidated path must be.
      val consolidated = List(12) { createAgentContext(consolidated = true) }
      val exclusive = List(12) { createAgentContext() }
      val identityOf = exclusive.mapIndexed { i, agent -> agent.agentId to if (i % 2 == 0) "team_b" else "" }.toMap()
      val registering = AtomicInt(consolidated.size + exclusive.size)
      val failures = ConcurrentLinkedQueue<Throwable>()

      // Started first, and reading at least once more after the last writer, so it reads while they register.
      val reader =
        thread {
          var lastTotal = 0
          var lastAgents = emptyMap<String, Int>()
          runCatching {
            do {
              val writing = registering.load() > 0
              val counts = manager.pathCountSnapshot()
              val agents = manager.consolidatedPathAgents()
              counts.byIdentity.values.sum() shouldBeGreaterThanOrEqual lastTotal
              counts.mostByAgent shouldBeLessThanOrEqual PATHS_EACH
              agents.forEach { (path, count) -> count shouldBeGreaterThanOrEqual (lastAgents[path] ?: 0) }
              lastTotal = counts.byIdentity.values.sum()
              lastAgents = agents
            } while (writing)
          }.onFailure { failures += it }
        }
      val writers =
        consolidated.map { agent ->
          thread {
            repeat(PATHS_EACH) { manager.addPath("shared_$it", "{}", agent, asIdentity("team_a")) }
            registering.decrementAndFetch()
          }
        } + exclusive.map { agent ->
          thread {
            repeat(PATHS_EACH) {
              manager.addPath("${agent.agentId}_$it", "{}", agent, asIdentity(identityOf.getValue(agent.agentId)))
            }
            registering.decrementAndFetch()
          }
        }
      (writers + reader).forEach { it.join() }

      failures.shouldBeEmpty()
      manager.pathCountSnapshot() shouldBe
        PathCounts.Snapshot(
          mapOf("team_a" to 12 * PATHS_EACH, "team_b" to 6 * PATHS_EACH, "" to 6 * PATHS_EACH),
          PATHS_EACH,
        )
      manager.consolidatedPathAgents() shouldBe (0 until PATHS_EACH).associate { "shared_$it" to 12 }
    }

    // So an operator hears about an identity nearing the limit before its registrations start failing, once, rather
    // than on each registration while its count hovers there.
    "an identity reaching 80% of maxPathsPerIdentity should be warned about once, until it falls below 70%" {
      val manager = ProxyPathManager(createLimitedProxy(maxPathsPerIdentity = 10), isTestMode = true)
      val agent = createMockAgentContext()

      val warnings =
        captureLogs<ProxyPathManager>(Level.WARN) {
          (1..8).forEach { manager.addPath("p$it", "{}", agent, asIdentity("team_a")) }
          // Down to 7 and back to 8: still warned of.
          manager.removePath("p8", agent.agentId)
          manager.addPath("p8", "{}", agent, asIdentity("team_a"))
          // Down to 6, below 70%, and back to 8: warned again.
          manager.removePath("p8", agent.agentId)
          manager.removePath("p7", agent.agentId)
          manager.addPath("p7", "{}", agent, asIdentity("team_a"))
          manager.addPath("p8", "{}", agent, asIdentity("team_a"))
        }.map { it.formattedMessage }.filter { "maxPathsPerIdentity" in it }

      warnings shouldHaveSize 2
      warnings.forEach { it shouldContain "identity 'team_a' serve 8 of 10" }
    }

    // October #23: the lines logged for each path a registration adds, takes over, or removes printed the whole agent
    // context, with its self-reported name and host, or, on removal, the path's whole entry with its labels. Repeated
    // for up to maxPathsPerAgent paths, that multiplied whatever an agent sent. They now name the agentId.
    "per-path INFO lines should name the agentId, not the agent's own fields or the path's labels" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = false)
      val first =
        AgentContext("remote-first").apply { assignProperties(registerAgentRequest { agentName = "FIRST-NAME" }) }
      val second =
        AgentContext("remote-second").apply { assignProperties(registerAgentRequest { hostName = "SECOND-HOST" }) }
      val labels = """{"marker":"LABELS-MARKER"}"""

      val messages =
        captureLogs<ProxyPathManager>(Level.INFO) {
          manager.addPath("metrics", labels, first)
          manager.addPath("metrics", labels, second)
          manager.removeFromPathManager(second.agentId, RemovalReason.TERMINATION)
        }.map { it.formattedMessage }

      fun line(start: String) = messages.single { it.startsWith(start) }
      line("Added path /metrics for agentId ${first.agentId}")
      line("Added path /metrics for agentId ${second.agentId}")
      line("Overwriting path /metrics") shouldContain first.agentId
      line("Removing orphaned") shouldContain first.agentId
      line("Removed path /metrics") shouldContain second.agentId
      for (marker in ["FIRST-NAME", "SECOND-HOST", "LABELS-MARKER"]) {
        messages.filter { marker in it }.shouldBeEmpty()
      }
    }

    // registerPath runs these checks before it authorizes a path (October #22), so they see whatever the agent sent.
    // With maxPathLength off, the multi-segment reason, which is also logged, shows only the start of a long path.
    "formRejection should show a long multi-segment path truncated" {
      val manager = ProxyPathManager(createLimitedProxy(maxPathLength = 0), isTestMode = true)
      val path = "app/" + "x".repeat(10_000)

      val rejection = manager.formRejection(path, "{}", createMockAgentContext())

      rejection.shouldNotBeNull().cause shouldBe PathRejectionCause.INVALID_PATH
      rejection.reason shouldContain "is one segment"
      rejection.reason shouldContain "/app/xxx"
      rejection.reason.length shouldBeLessThan 200
    }

    // November #16: no scrape's request path can carry a control character, whitespace, '?', or '#', so a path with one
    // was advertised in service discovery but never scraped, and a line break in it forged lines in the proxy's log.
    "formRejection should refuse a path with a character no scrape's request path can carry" {
      val manager = ProxyPathManager(createLimitedProxy(maxPathLength = 512), isTestMode = true)

      for (path in ["a\nb", "a\rb", "a\tb", "a b", " metrics", "a\u0000b", "a\u007fb", "a\u2028b", "a?b=1", "a#b"]) {
        val rejection = manager.formRejection(path, "{}", createMockAgentContext())

        withClue(path) {
          rejection.shouldNotBeNull().cause shouldBe PathRejectionCause.INVALID_PATH
          rejection.reason shouldContain "can't appear in a scrape's request path"
          rejection.reason.none { it.isISOControl() || it == '\u2028' }.shouldBeTrue()
        }
      }
    }

    // December 4 audit, #31. Service discovery advertises a path after an sdTargetPrefix's own, as "/prom/..", which a
    // server or reverse proxy on the way resolves to another path of its host, sending the scrape, and the job's
    // credentials, there: Tomcat drops a segment's ';' parameters before it resolves it, and a server may decode "%2f"
    // or take a backslash as a slash. U+202E shows the text after it reversed, so a path could read as another in the
    // proxy's log and on the dashboards; the reason shows the character escaped.
    "formRejection should refuse a dot segment, a backslash or encoded slash, and a formatting character" {
      val manager = ProxyPathManager(createLimitedProxy(maxPathLength = 512), isTestMode = true)
      val dot = "can't be '.' or '..'"
      val separator = "is one segment"
      val format = "invisible formatting character"
      val refusals =
        [
          "." to dot,
          ".." to dot,
          "/.." to dot,
          "%2e%2e" to dot,
          ".%2E" to dot,
          "..;" to dot,
          "..;jsessionid=1" to dot,
          "%2e%2e;x" to dot,
          "a\\b" to separator,
          "a%2fb" to separator,
          "..%2Fadmin" to separator,
          "a%5Cb" to separator,
          "a\u202eb" to format,
          "a\u200bb" to format,
          "a\u2066b" to format,
          "\ufeffmetrics" to format,
          "a\udb40\udc41b" to format,
        ]

      for ((path, reason) in refusals) {
        val rejection = manager.formRejection(path, "{}", createMockAgentContext())

        withClue(path.codePoints().toArray().joinToString()) {
          rejection.shouldNotBeNull().cause shouldBe PathRejectionCause.INVALID_PATH
          rejection.reason shouldContain reason
          rejection.reason.codePoints().noneMatch { Character.getType(it) == Character.FORMAT.toInt() }.shouldBeTrue()
        }
      }
      for (path in ["...", ".metrics", "a..b", "a;..", "%2e%2e%2e"]) {
        withClue(path) { manager.formRejection(path, "{}", createMockAgentContext()).shouldBeNull() }
      }
    }

    // An agent retrying a multi-segment path logged an ERROR at each registration, so one agent could flood the log;
    // it's logged as the other form rejections are, at WARN the first time.
    "a multi-segment path refused again should be logged at WARN once" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val agent = AgentContext("remote-agent")

      val events =
        captureLogs<ProxyPathManager>(Level.WARN) {
          repeat(3) { manager.addPath("app/metrics", "{}", agent).shouldNotBeNull() }
        }.filter { "Invalid path: /app/metrics" in it.formattedMessage }

      events.map { it.level } shouldBe [Level.WARN]
    }

    // Narrowed no further: a path that a client sending it as registered can scrape still registers, '/' aside.
    "formRejection should accept the path characters a scrape can carry" {
      val manager = ProxyPathManager(createLimitedProxy(maxPathLength = 512), isTestMode = true)

      val paths = ["app1_metrics", "team-a.metrics~1", $$"a!b$c&d'e(f)g*h+i,j;k=l:m@n", "m%C3%A9triques", "métriques"]
      for (path in paths) {
        withClue(path) { manager.formRejection(path, "{}", createMockAgentContext()).shouldBeNull() }
      }
    }

    "formRejection should accept a single-segment path of allowed size" {
      val manager = ProxyPathManager(createLimitedProxy(maxPathLength = 8), isTestMode = true)

      manager.formRejection("/metrics", "{}", createMockAgentContext()).shouldBeNull()
      manager.pathMapSize shouldBe 0
    }

    // An agent disconnect retires every path it alone served, and only those.
    "removeFromPathManager should remove the metric series of each path the disconnect retires" {
      val proxy = createMockProxy()
      val metrics = mockk<ProxyMetrics>(relaxed = true)
      routeMetrics(proxy, metrics)
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val leaving = createMockAgentContext()
      val staying = createMockAgentContext()
      manager.addPath("a", "{}", leaving)
      manager.addPath("b", "{}", leaving)
      manager.addPath("c", "{}", staying)

      manager.removeFromPathManager(leaving.agentId, RemovalReason.TERMINATION)

      verify(exactly = 1) { metrics.removePathSeries("a") }
      verify(exactly = 1) { metrics.removePathSeries("b") }
      verify(exactly = 0) { metrics.removePathSeries("c") }
    }

    "removeFromPathManager should throw when agentId is empty" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)

      val exception = shouldThrow<IllegalArgumentException> {
        manager.removeFromPathManager("", RemovalReason.TERMINATION)
      }

      exception.message shouldContain "Blank agentId"
    }

    // An agent that never registered a path, or whose paths were swept already, has nothing to give back.
    "removeFromPathManager should remove nothing for an agent that serves no path" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val other = createMockAgentContext()
      manager.addPath("metrics", "{}", other).shouldBeNull()
      val held = manager.pathBytes.held

      manager.removeFromPathManager("missing-agent", RemovalReason.TERMINATION) shouldBe 0

      manager.getAgentContextInfo("metrics").shouldNotBeNull().agentContexts shouldBe [other]
      manager.pathCountFor(other.agentId) shouldBe 1
      manager.pathBytes.held shouldBe held
    }

    // Finding 7: registerPath checks the agent context validity outside the pathMap lock, so agent
    // removal can interleave and leave a path pointing at an invalidated context that no cleanup sweeps.
    // Fix 1: addValidatedPath re-checks validity inside the lock and rejects an invalidated context.
    "Finding 7: addPath should reject an already-invalidated agent context" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()
      // Simulate the context being invalidated by a racing removal between the caller's check and here.
      every { context.isNotValid() } returns true

      val rejection = manager.addPath("/metrics", """{"job":"test"}""", context)

      rejection.shouldNotBeNull().reason shouldContain "invalidated"
      rejection.cause shouldBe PathRejectionCause.INVALID_AGENT
      manager.pathMapSize shouldBe 0
      manager.getAgentContextInfo("/metrics").shouldBeNull()
    }

    // Fix 2: removeFromPathManager sweeps the path map by agentId even when the context is already gone from the
    // manager, and invalidated, as Proxy.removeAgentContext leaves it before the sweep, so a path stranded by the race
    // above is still cleaned up, with its count and bytes.
    "Finding 7: removeFromPathManager sweeps a stranded path even when the context is gone" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val context = AgentContext("remote-stranded")
      manager.addPath("/metrics", """{"job":"test"}""", context, asIdentity("team_a")).shouldBeNull()

      manager.disconnect(context) shouldBe 1

      manager.getAgentContextInfo("/metrics").shouldBeNull()
      manager.pathCountFor(context.agentId) shouldBe 0
      manager.identityPathCountFor("team_a") shouldBe 0
      manager.pathBytes.held shouldBe 0
    }

    // ==================== getAgentContextInfo Immutable Entries ====================

    // getAgentContextInfo returns the stored entry, not a copy: entries are immutable, and a registration replaces
    // the path's entry rather than changing it.
    "getAgentContextInfo should return an entry that later registrations don't change" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context1 = createMockAgentContext(consolidated = true)
      val context2 = createMockAgentContext(consolidated = true)

      manager.addPath("/metrics", """{"job":"test"}""", context1)

      // Take a snapshot
      val info1 = manager.getAgentContextInfo("/metrics")
      info1.shouldNotBeNull()
      info1.agentContexts.shouldHaveSize(1)

      // Mutate the path map by adding another agent
      manager.addPath("/metrics", """{"job":"test"}""", context2)

      // Original snapshot should be unaffected
      info1.agentContexts.shouldHaveSize(1)

      // New retrieval should reflect the update
      val info2 = manager.getAgentContextInfo("/metrics")
      info2.shouldNotBeNull()
      info2.agentContexts.shouldHaveSize(2)
    }

    // Bug #7: addPath logged agentContexts[0] without an empty-list guard when
    // overwriting a non-consolidated path. The fix uses firstOrNull() to prevent a
    // potential IndexOutOfBoundsException. This test exercises the overwrite log path
    // with many rapid overwrites to verify it is safe.
    "rapid non-consolidated overwrites should not crash" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = false)

      // Register and overwrite the same non-consolidated path many times in
      // succession. Each overwrite hits the log line that previously used [0].
      repeat(20) { i ->
        val context = createMockAgentContext()
        manager.addPath("/metrics", """{"job":"test-$i"}""", context)
      }

      // After all overwrites, only the last registration should remain
      manager.pathMapSize shouldBe 1
      val info = manager.getAgentContextInfo("/metrics")
      info.shouldNotBeNull()
      info.agentContexts.shouldHaveSize(1)
    }

    // ==================== toPlainText with Multiple Paths ====================

    "toPlainText should format paths with different lengths correctly" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)

      manager.addPath("/a", """{}""", createMockAgentContext())
      manager.addPath("/very-long-metrics-path", """{}""", createMockAgentContext())
      manager.addPath("/medium", """{}""", createMockAgentContext())

      val text = manager.toPlainText()

      text shouldContain "Proxy Path Map"
      text shouldContain "/a"
      text shouldContain "/very-long-metrics-path"
      text shouldContain "/medium"
    }

    // ==================== AgentContextInfo Tests ====================

    "AgentContextInfo toString should include key fields" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val context = createMockAgentContext()

      manager.addPath("/metrics", """{"job":"test"}""", context)

      val info = manager.getAgentContextInfo("/metrics")
      info.shouldNotBeNull()

      val str = info.toString()
      str shouldContain "AgentContextInfo"
      str shouldContain "isConsolidated"
      str shouldContain "labels"
    }

    // ==================== Bug #6: Displaced Agent Invalidation Tests ====================

    // Bug #6: When a non-consolidated agent overwrites a path, the old agent context(s)
    // were left orphaned — still in the agentContextManager but with no paths in the
    // pathMap. The fix invalidates a displaced context left with no paths when it is of the
    // taker's own launch, a copy the agent has already left; one of another launch stays
    // connected. Contexts built without a launch id all share the default one.

    // A takeover from an agent whose connection died before its sweep gives back what its registration held, so the
    // sweep, which then finds it serving nothing, has nothing left to give back, and removes the context as an orphan.
    "overwriting non-consolidated path should settle a displaced agent that is already disconnected" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val oldAgent = AgentContext("remote-old")
      val newAgent = AgentContext("remote-new")
      manager.addPath("/metrics", """{"job":"test"}""", oldAgent).shouldBeNull()
      oldAgent.invalidate()

      manager.addPath("/metrics", """{"job":"test"}""", newAgent).shouldBeNull()

      manager.getAgentContextInfo("/metrics").shouldNotBeNull().agentContexts shouldBe [newAgent]
      manager.pathCountFor(oldAgent.agentId) shouldBe 0
      manager.pathBytes.held shouldBe chargeOf("/metrics", """{"job":"test"}""")
      verify(exactly = 1) { proxy.removeAgentContextIfCurrent(oldAgent, RemovalReason.REPLACED) }
      manager.removeFromPathManager(oldAgent.agentId, RemovalReason.TERMINATION) shouldBe 0
      newAgent.isValid().shouldBeTrue()
    }

    // Bug #8 fix: a displaced context left with no paths is invalidated when it is a stale copy of the agent that took
    // the path over. An agent keeps its launch id across reconnects, so the old context of the same launch is one the
    // agent has already left, which would otherwise stay registered until evicted.
    "overwriting path should invalidate a displaced context of the same launch even if still connected" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)

      val oldAgent = launched("remote-old", "launch-1")
      val newAgent = launched("remote-new", "launch-1")

      oldAgent.isValid().shouldBeTrue()

      manager.addPath("/metrics", """{"job":"test"}""", oldAgent)

      // Old agent is still connected (valid) but has no other paths
      manager.addPath("/metrics", """{"job":"test"}""", newAgent)

      // Old agent IS invalidated because it has zero remaining paths
      oldAgent.isValid().shouldBeFalse()
      newAgent.isValid().shouldBeTrue()

      // Path should now belong to the new agent
      val info = manager.getAgentContextInfo("/metrics")
      info.shouldNotBeNull()
      info.agentContexts.shouldHaveSize(1)
      info.agentContexts[0].agentId shouldBe newAgent.agentId
    }

    // Invalidating a live agent of another launch freed nothing: it reconnected within seconds, registered its paths
    // again, and displaced the agent that had taken them, which was invalidated in turn. Two agents configured with the
    // same exclusive path displaced each other every few seconds without end. The later registration now keeps the
    // path, and the agent it displaced stays connected without it.
    "a live agent displaced by another launch should keep its connection without paths" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val oldAgent = launched("remote-old", "launch-old")
      val newAgent = launched("remote-new", "launch-new")

      manager.addPath("/metrics", """{"job":"test"}""", oldAgent)
      manager.addPath("/metrics", """{"job":"test"}""", newAgent)

      oldAgent.isValid().shouldBeTrue()
      newAgent.isValid().shouldBeTrue()
      manager.getAgentContextInfo("/metrics").shouldNotBeNull().agentContexts.map { it.agentId } shouldBe
        [newAgent.agentId]

      // It is not displaced again, by its own registration or the other's, so the two settle.
      manager.addPath("/metrics", """{"job":"test"}""", newAgent)
      oldAgent.isValid().shouldBeTrue()
      newAgent.isValid().shouldBeTrue()
    }

    // The agent left without paths still answers what it was sent before the path moved.
    "a live agent displaced by another launch should keep its backlog" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val oldAgent = launched("remote-old", "launch-old")
      val newAgent = launched("remote-new", "launch-new")

      manager.addPath("/metrics", """{"job":"test"}""", oldAgent)
      oldAgent.writeScrapeRequest(mockk(relaxed = true))
      manager.addPath("/metrics", """{"job":"test"}""", newAgent)

      oldAgent.scrapeRequestBacklogSize shouldBe 1
    }

    // One line per displaced agent, naming both agentIds and none of either agent's own fields (October #23), so an
    // operator can tell an agent with no paths from one that never registered any.
    "an agent left without paths by another launch should be logged by agentId" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = false)
      val oldAgent = launched("remote-old", "launch-old", name = "OLD-NAME")
      val newAgent = launched("remote-new", "launch-new", name = "NEW-NAME")

      val messages =
        captureLogs<ProxyPathManager>(Level.INFO) {
          manager.addPath("metrics", """{"job":"test"}""", oldAgent)
          manager.addPath("metrics", """{"job":"test"}""", newAgent)
        }.map { it.formattedMessage }

      val line = messages.single { it.startsWith("agentId ${oldAgent.agentId} ") }
      line shouldContain "agentId ${newAgent.agentId}"
      // With consolidated mode alone, Prometheus drops the second agent's series as duplicates of the first's.
      line shouldContain "set agent.consolidated = true on each, and give each one's series a label"
      messages.filter { it.startsWith("Removing orphaned") }.shouldBeEmpty()
      messages.filter { "OLD-NAME" in it || "NEW-NAME" in it }.shouldBeEmpty()
    }

    // ==================== Path Notice and Reclaim Tests ====================

    // Nothing told the displaced agent, so its dashboard showed the path as registered for as long as the other agent
    // held it, and it never took the path back once that agent left.
    "a displaced agent of another launch that reads path notices should be told who took the path" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val oldAgent = noticed("launch-old")
      val newAgent = noticed("launch-new", name = "NEW-NAME")

      manager.addPath("metrics", "{}", oldAgent)
      manager.addPath("metrics", "{}", newAgent)

      waitingNotices(oldAgent) shouldBe [noticeOf("metrics", newAgent)]
      waitingNotices(newAgent).shouldBeEmpty()
    }

    // A context of the taker's own launch is a stale copy of it, and an agent predating notices never reads them.
    "a displaced agent of the same launch, or one that doesn't read path notices, should not be told" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val stale = launched("remote-stale", "launch-1", pathNotices = true)
      val fresh = launched("remote-fresh", "launch-1", pathNotices = true)
      val older = launched("remote-older", "launch-older")
      val taker = noticed("launch-taker")

      manager.addPath("a", "{}", stale)
      manager.addPath("a", "{}", fresh)
      manager.addPath("b", "{}", older)
      manager.addPath("b", "{}", taker)

      waitingNotices(stale).shouldBeEmpty()
      waitingNotices(older).shouldBeEmpty()
    }

    // Taking the path back from a live agent is what made two such agents swap it every few seconds.
    "a reclaim should be refused while a live agent of another launch serves the path" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val oldAgent = noticed("launch-old")
      val newAgent = noticed("launch-new")
      manager.addPath("metrics", "{}", oldAgent)
      manager.addPath("metrics", "{}", newAgent)

      val rejection = manager.addPath("metrics", "{}", oldAgent, reclaim).shouldNotBeNull()

      rejection.cause shouldBe PathRejectionCause.HELD_BY_ANOTHER_AGENT
      rejection.reason shouldContain newAgent.agentId
      manager.getAgentContextInfo("metrics").shouldNotBeNull().agentContexts shouldBe [newAgent]
      manager.pathCountFor(oldAgent.agentId) shouldBe 0
      manager.pathCountFor(newAgent.agentId) shouldBe 1
    }

    // A holder of its own launch is a stale connection, opened before the reclaimer's; a newer one refuses it.
    "a reclaim should be accepted over an invalid holder, an older holder of its own launch, or itself" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)

      val gone = noticed("launch-gone")
      val stale = launched("remote-stale", "launch-reclaimer", pathNotices = true)
      val reclaimer = noticed("launch-reclaimer")
      manager.addPath("a", "{}", gone)
      gone.invalidate()
      manager.addPath("a", "{}", reclaimer, reclaim).shouldBeNull()

      manager.addPath("b", "{}", stale)
      manager.addPath("b", "{}", reclaimer, reclaim).shouldBeNull()
      stale.isValid().shouldBeFalse()

      manager.addPath("a", "{}", reclaimer, reclaim).shouldBeNull()
      manager.pathCountFor(reclaimer.agentId) shouldBe 2
    }

    // A consolidated path is served by every agent that joins it, so a reclaim of one, a discovery edit's or a
    // reconnect's, joins it beside the live agents of other launches, as a registration does, and nobody waits on it.
    "a consolidated reclaim should join a path live agents of other launches serve" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val holder = launched("remote-holder", "launch-holder", consolidated = true, pathNotices = true)
      val reclaimer = launched("remote-reclaimer", "launch-reclaimer", consolidated = true, pathNotices = true)
      manager.addPath("metrics", "{}", holder).shouldBeNull()

      manager.addPath("metrics", "{}", reclaimer, reclaim).shouldBeNull()

      manager.getAgentContextInfo("metrics").shouldNotBeNull().apply {
        agentContexts shouldBe [holder, reclaimer]
        waiting.shouldBeEmpty()
      }
      manager.pathCountFor(reclaimer.agentId) shouldBe 1
      waitingNotices(reclaimer).shouldBeEmpty()
    }

    // The identity rule decides first, so the agent is told no more than its refusal says: not which agent holds the
    // path, only once none does. An agent moved to another identity never had the path, while its old launch still
    // serves it; only one taking a path back was told, so the other came for it only at its next paced try.
    listOf("whose reclaim" to true, "whose first registration" to false).forEach { (request, reclaim) ->
      "an agent $request another identity holds off should be told once the path is free, not who holds it" {
        val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
        val teamA = asIdentity("team-a")
        val holder = noticed("launch-holder", identity = "team-a")
        val nextHolder = noticed("launch-next-holder", identity = "team-a")
        val refused = noticed("launch-refused", identity = "team-b")
        manager.addPath("metrics", "{}", holder, teamA).shouldBeNull()

        manager.addPath("metrics", "{}", refused, PathMetadata(identityName = "team-b", reclaim = reclaim))
          .shouldNotBeNull().cause shouldBe PathRejectionCause.HELD_BY_ANOTHER_IDENTITY
        waitingNotices(refused).shouldBeEmpty()

        // Taken by another of team-a's agents, which only the displaced one is told, and the refused one still waits.
        manager.addPath("metrics", "{}", nextHolder, teamA).shouldBeNull()
        waitingNotices(holder) shouldBe [noticeOf("metrics", nextHolder)]
        waitingNotices(refused).shouldBeEmpty()

        manager.removePath("metrics", nextHolder.agentId)
        waitingNotices(holder) shouldBe [noticeOf("metrics")]
        waitingNotices(refused) shouldBe [noticeOf("metrics")]
      }
    }

    // The path went to consolidated agents once it was free, before the agent took it back, so no reclaim of it can
    // succeed until the last of them leaves.
    "an agent whose reclaim a consolidated path refuses should be told once the path is free" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val first = launched("remote-first", "launch-first", consolidated = true, pathNotices = true)
      val second = launched("remote-second", "launch-second", consolidated = true, pathNotices = true)
      val reclaimer = noticed("launch-reclaimer")
      manager.addPath("metrics", "{}", first).shouldBeNull()

      manager.addPath("metrics", "{}", reclaimer, reclaim).shouldNotBeNull().cause shouldBe
        PathRejectionCause.CONSOLIDATION_MISMATCH
      manager.addPath("metrics", "{}", second).shouldBeNull()
      manager.removePath("metrics", first.agentId)
      waitingNotices(reclaimer).shouldBeEmpty()

      manager.removePath("metrics", second.agentId)
      waitingNotices(reclaimer) shouldBe [noticeOf("metrics")]
    }

    // A join that leaves none of the path's earlier agents on it starts the path afresh, without its waiting list.
    "a consolidated path should keep its waiting agents when its only agent reconnects" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val old = launched("remote-old", "launch-holder", consolidated = true, pathNotices = true)
      val reconnected = launched("remote-new", "launch-holder", consolidated = true, pathNotices = true)
      val reclaimer = noticed("launch-reclaimer")
      manager.addPath("metrics", "{}", old).shouldBeNull()
      manager.addPath("metrics", "{}", reclaimer, reclaim).shouldNotBeNull()

      manager.addPath("metrics", "{}", reconnected).shouldBeNull()

      manager.getAgentContextInfo("metrics").shouldNotBeNull().waiting shouldBe [reclaimer]
      manager.removePath("metrics", reconnected.agentId)
      waitingNotices(reclaimer) shouldBe [noticeOf("metrics")]
    }

    // The holder's connection closes when its agent restarts, or a gateway retires it, and the agent is back within
    // seconds. Told at once, an agent the path had been refused registered it first, and scrapes got that agent's
    // metrics, with a 200, for as long as it stayed (December 27 review, #1).
    listOf(
      "another identity" to { noticed("launch-waiting", identity = "team-b") },
      "the other mode" to { noticed("launch-waiting", identity = "team-a", consolidated = true) },
    ).forEach { (kind, waitingAgent) ->
      "an agent of $kind should be told a path is free once it has stayed free for the delay" {
        val clock = TestTimeSource()
        val manager = delayingManager(clock)
        val holder = noticed("launch-holder", identity = "team-a")
        val waiting = waitingAgent()
        manager.register(holder).shouldBeNull()
        manager.register(waiting).shouldNotBeNull()

        manager.disconnect(holder)
        clock += FREED_DELAY - 1.seconds
        manager.tellOfFreedPaths()
        waitingNotices(waiting).shouldBeEmpty()

        clock += 1.seconds
        manager.tellOfFreedPaths()
        waitingNotices(waiting) shouldBe [noticeOf("metrics")]
        // Told once
        clock += FREED_DELAY
        manager.tellOfFreedPaths()
        waitingNotices(waiting).shouldBeEmpty()
      }
    }

    // It serves the same metrics as the agent that left, as an old version does once the new one stops, so a delay
    // would only leave the path down.
    "an agent of the holder's identity and mode should be told a path is free at once, others waiting or not" {
      val manager = delayingManager(TestTimeSource())
      val displaced = noticed("launch-displaced", identity = "team-a")
      val holder = noticed("launch-holder", identity = "team-a")
      val other = noticed("launch-other", identity = "team-b")
      manager.register(displaced).shouldBeNull()
      manager.register(holder).shouldBeNull()
      manager.register(other).shouldNotBeNull()
      waitingNotices(displaced)

      manager.disconnect(holder)

      waitingNotices(displaced) shouldBe [noticeOf("metrics")]
      waitingNotices(other).shouldBeEmpty()
    }

    "a path whose agent comes back within the delay should keep its waiting agents, untold, and delay afresh" {
      val clock = TestTimeSource()
      val manager = delayingManager(clock)
      val waiting = noticed("launch-waiting", identity = "team-b")
      val holders = (1..3).map { noticed("launch-holder-$it", identity = "team-a") }
      manager.register(holders[0]).shouldBeNull()
      manager.register(waiting).shouldNotBeNull()

      holders.zipWithNext().forEach { (holder, restarted) ->
        manager.disconnect(holder)
        clock += FREED_DELAY - 1.seconds
        manager.register(restarted).shouldBeNull()
        manager.getAgentContextInfo("metrics").shouldNotBeNull().waiting shouldBe [waiting]
        clock += 1.seconds
        manager.tellOfFreedPaths()
      }
      waitingNotices(waiting).shouldBeEmpty()

      manager.disconnect(holders.last())
      clock += FREED_DELAY
      manager.tellOfFreedPaths()
      waitingNotices(waiting) shouldBe [noticeOf("metrics")]
    }

    // An older agent unregisters a consolidated path to change its labels, and registers it again a round trip later.
    "a consolidated path its agent unregisters and registers again should not go to an agent the mode kept off" {
      val manager = delayingManager(TestTimeSource())
      val holder = noticed("launch-holder", consolidated = true)
      val exclusive = noticed("launch-exclusive")
      manager.addPath("metrics", "{}", holder).shouldBeNull()
      manager.addPath("metrics", "{}", exclusive).shouldNotBeNull().cause shouldBe
        PathRejectionCause.CONSOLIDATION_MISMATCH

      manager.removePath("metrics", holder.agentId)
      waitingNotices(exclusive).shouldBeEmpty()
      manager.addPath("metrics", """{"rev":"2"}""", holder, reclaim).shouldBeNull()

      manager.getAgentContextInfo("metrics").shouldNotBeNull().waiting shouldBe [exclusive]
    }

    "an agent that takes a freed path within the delay should have the others wait on it" {
      val clock = TestTimeSource()
      val manager = delayingManager(clock)
      val waiting = manager.freeWithTwoWaiting()

      manager.register(waiting[0]).shouldBeNull()

      manager.getAgentContextInfo("metrics").shouldNotBeNull().waiting shouldBe [waiting[1]]
      clock += FREED_DELAY
      manager.tellOfFreedPaths()
      waitingNotices(waiting[1]).shouldBeEmpty()
    }

    // Kept off by the mode, it may have had the path before, so its dashboard names the agent that has it, as it does
    // when a path that others wait on is taken over.
    "an agent still waiting on a freed path that one of its identity takes should be told who holds it" {
      val manager = delayingManager(TestTimeSource())
      val consolidated = launched("remote-consolidated", "launch-consolidated", consolidated = true)
      val waiting = noticed("launch-waiting")
      val taker = noticed("launch-taker")
      manager.addPath("metrics", "{}", consolidated).shouldBeNull()
      manager.addPath("metrics", "{}", waiting, reclaim).shouldNotBeNull()
      manager.disconnect(consolidated)

      manager.addPath("metrics", "{}", taker).shouldBeNull()

      waitingNotices(waiting) shouldBe [noticeOf("metrics", taker)]
    }

    // Two agents set to consolidated, one after the other: the exclusive one had kept the first off the path until it
    // restarted as the second. Told only who holds a path it never had, which an agent ignores, the first joined at its
    // next paced try, up to 5 minutes later, and scrapes got only the second's metrics until then.
    "a consolidated agent waiting on a freed path should be told to join one of its identity that registers it" {
      val manager = delayingManager(TestTimeSource())
      val exclusive = noticed("launch-exclusive", identity = "team-a")
      val waiting = noticed("launch-waiting", identity = "team-a", consolidated = true)
      val other = noticed("launch-other", identity = "team-b", consolidated = true)
      val taker = noticed("launch-taker", identity = "team-a", consolidated = true)
      manager.register(exclusive).shouldBeNull()
      manager.register(waiting).shouldNotBeNull().cause shouldBe PathRejectionCause.CONSOLIDATION_MISMATCH
      manager.register(other).shouldNotBeNull()
      manager.disconnect(exclusive)

      manager.register(taker).shouldBeNull()

      waitingNotices(waiting) shouldBe [noticeOf("metrics")]
      waitingNotices(other).shouldBeEmpty()
      manager.getAgentContextInfo("metrics").shouldNotBeNull().waiting shouldBe [other]
      manager.addPath("metrics", "{}", waiting, PathMetadata(identityName = "team-a", reclaim = true)).shouldBeNull()
      manager.getAgentContextInfo("metrics").shouldNotBeNull().agentContexts shouldBe [taker, waiting]
    }

    // The path's agent is gone, but not yet swept, so the path is never freed. Its list, left empty, is the one every
    // entry shares, as when the last waiting agent leaves.
    "a consolidated agent another identity held off should be told to join one of its own that starts the path afresh" {
      val manager = delayingManager(TestTimeSource())
      val gone = noticed("launch-gone", identity = "team-a", consolidated = true)
      val waiting = noticed("launch-waiting", identity = "team-b", consolidated = true)
      val taker = noticed("launch-taker", identity = "team-b", consolidated = true)
      manager.register(gone).shouldBeNull()
      manager.register(waiting).shouldNotBeNull().cause shouldBe PathRejectionCause.HELD_BY_ANOTHER_IDENTITY
      gone.invalidate()

      manager.register(taker).shouldBeNull()

      waitingNotices(waiting) shouldBe [noticeOf("metrics")]
      val shared = AgentContextInfo(isConsolidated = false, agentContexts = []).waiting
      manager.getAgentContextInfo("metrics").shouldNotBeNull().waiting shouldBeSameInstanceAs shared
    }

    // It gave the path up, as one that unregisters a path others serve does.
    "an agent that unregisters a freed path within the delay should not be told it's free" {
      val clock = TestTimeSource()
      val manager = delayingManager(clock)
      val waiting = manager.freeWithTwoWaiting()

      manager.removePath("metrics", waiting[0].agentId).valid.shouldBeFalse()

      clock += FREED_DELAY
      manager.tellOfFreedPaths()
      waitingNotices(waiting[0]).shouldBeEmpty()
      waitingNotices(waiting[1]) shouldBe [noticeOf("metrics")]
    }

    // Two agents of one launch, or of two identities, could otherwise free paths without end, each keeping its list. In
    // a budget with no room to spare, a freed path kept nobody, so the waiting agent was told nothing, and the path was
    // down until its next paced try.
    "the agents a freed path keeps waiting should count against its identity's budget, even a full one, until told" {
      val clock = TestTimeSource()
      val manager = delayingManager(clock, perIdentity = chargeWaitedOn("metrics"))
      val (holder, waiting) = manager.heldWithOneWaiting()

      manager.disconnect(holder)
      manager.pathBytes.heldBy("team-a") shouldBe PathFootprint.freed("metrics", 1)

      clock += FREED_DELAY
      manager.tellOfFreedPaths()
      waitingNotices(waiting) shouldBe [noticeOf("metrics")]
      manager.pathBytes.held shouldBe 0L
    }

    // What a freed path keeps goes back as it's registered, so an agent's path fits again wherever it did.
    "a freed path registered again should fit the budget it filled, its waiting agents still on it" {
      val full = chargeWaitedOn("metrics")
      val manager = delayingManager(TestTimeSource(), perIdentity = full)
      val (holder, waiting) = manager.heldWithOneWaiting()

      fun registersAgain(context: AgentContext) {
        manager.register(context).shouldBeNull()
        manager.getAgentContextInfo("metrics").shouldNotBeNull().waiting shouldBe [waiting]
        manager.pathBytes.heldBy("team-a") shouldBe full
      }

      manager.removePath("metrics", holder.agentId).valid.shouldBeTrue()
      registersAgain(holder)
      manager.disconnect(holder)
      registersAgain(noticed("launch-restarted", identity = "team-a"))
    }

    // It goes back to every path's budget, but to the identity it was charged to, not the one that registers the path.
    "what a freed path keeps should not make room in another identity's budget" {
      val clock = TestTimeSource()
      val manager = delayingManager(clock, perIdentity = chargeOf("metrics") + chargeOf("other") - 1)
      val (holder, waiting) = manager.heldWithOneWaiting()
      manager.addPath("other", "{}", waiting, asIdentity("team-b")).shouldBeNull()
      manager.disconnect(holder)
      val held = manager.pathBytes.held

      manager.register(waiting).shouldNotBeNull().cause shouldBe PathRejectionCause.PATH_BUDGET_FULL

      // Refused, it leaves the path free, and itself waiting on it.
      manager.pathBytes.held shouldBe held
      clock += FREED_DELAY
      manager.tellOfFreedPaths()
      waitingNotices(waiting) shouldBe [noticeOf("metrics")]
    }

    "an agent of another identity should register a freed path when that and its waiting list fill the total" {
      val manager = delayingManager(TestTimeSource(), total = chargeWaitedOn("metrics"))
      val (holder, waiting) = manager.heldWithOneWaiting()
      manager.disconnect(holder)

      manager.register(waiting).shouldBeNull()

      manager.pathBytes.held shouldBe chargeOf("metrics")
    }

    // Charged for the freed path while still charged for the agent's registration, its identity neared a budget that
    // the disconnect had just taken it further from.
    "a disconnect that frees a path should not warn that its identity nears its budget" {
      // 80% of it, which is warned of, is more than the path held, and less than that and what a freed one adds
      val budget = (chargeWaitedOn("metrics") + PathFootprint.FREED / 2) * 5 / 4
      val manager = delayingManager(TestTimeSource(), perIdentity = budget)
      val (holder) = manager.heldWithOneWaiting()

      captureLogs<ProxyPathManager>(Level.WARN) { manager.disconnect(holder) }.shouldBeEmpty()
    }

    // It has no other agent to wait out: its next try goes by the limit.
    "an agent refused a path for a limit should not wait on the path" {
      val manager = ProxyPathManager(createLimitedProxy(maxAgentsPerPath = 1), isTestMode = true)
      val first = launched("remote-first", "launch-first", consolidated = true, pathNotices = true)
      val second = launched("remote-second", "launch-second", consolidated = true, pathNotices = true)
      manager.addPath("metrics", "{}", first).shouldBeNull()

      manager.addPath("metrics", "{}", second).shouldNotBeNull().cause shouldBe PathRejectionCause.PATH_FULL

      manager.getAgentContextInfo("metrics").shouldNotBeNull().waiting.shouldBeEmpty()
    }

    // The one it kept was the first refused, so once that one left, as in a rolling redeploy, nobody of its identity
    // waited, though its replacement had been refused the path meanwhile, and got it only at its next try.
    "a path should keep the agent of another identity that asked for it last" {
      val clock = TestTimeSource()
      val manager = delayingManager(clock)
      val (holder, replaced) = manager.heldWithOneWaiting()
      val replacement = noticed("launch-replacement", identity = "team-b")
      manager.register(replacement).shouldNotBeNull().cause shouldBe PathRejectionCause.HELD_BY_ANOTHER_IDENTITY

      manager.getAgentContextInfo("metrics").shouldNotBeNull().waiting shouldBe [replacement]

      manager.disconnect(replaced)
      manager.disconnect(holder)
      clock += FREED_DELAY
      manager.tellOfFreedPaths()

      waitingNotices(replacement) shouldBe [noticeOf("metrics")]
    }

    // The list counts against the path's identity, so another's agents mustn't fill it; see PathWaiters.of.
    "a path should keep one waiting agent of each other identity, and none in place of its own identity's" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val teamA = asIdentity("team-a")
      val others = ["team-b", "team-b", "team-c"].mapIndexed { i, team -> noticed("launch-other-$i", identity = team) }
      val own = (0..PathWaiters.MAX_PER_PATH).map { noticed("launch-own-$it", identity = "team-a") }

      fun reclaimAll() =
        others.forEach {
          manager.addPath("metrics", "{}", it, PathMetadata(identityName = it.identityName, reclaim = true))
            .shouldNotBeNull().cause shouldBe PathRejectionCause.HELD_BY_ANOTHER_IDENTITY
        }

      fun waiting() = manager.getAgentContextInfo("metrics").shouldNotBeNull().waiting

      own.take(2).forEach { manager.addPath("metrics", "{}", it, teamA).shouldBeNull() }
      reclaimAll()
      waiting() shouldBe [others[1], others[2], own[0]]

      own.drop(2).forEach { manager.addPath("metrics", "{}", it, teamA).shouldBeNull() }
      reclaimAll()
      waiting() shouldBe own.dropLast(1)
    }

    // The holder's name is the agent's own words, so a line break in it could forge a log line.
    "a refused reclaim should show the holder's name escaped" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val oldAgent = noticed("launch-old")
      val newAgent = noticed("launch-new", name = "evil\nINFO forged")
      manager.addPath("metrics", "{}", oldAgent)
      manager.addPath("metrics", "{}", newAgent)

      val rejection = manager.addPath("metrics", "{}", oldAgent, reclaim).shouldNotBeNull()

      rejection.reason shouldNotContain "\n"
      rejection.reason shouldContain "evil"
    }

    // A waiting state, not a fault: logged once at INFO, and left out of the activity feed, which has the takeover.
    "a refused reclaim should log once at INFO and stay out of the activity feed" {
      val (manager, log) = managerWithActivity()
      val oldAgent = noticed("launch-old")
      val newAgent = noticed("launch-new")
      manager.addPath("metrics", "{}", oldAgent)
      manager.addPath("metrics", "{}", newAgent)

      val logs =
        rejectionLogs(newAgent.agentId) {
          manager.addPath("metrics", "{}", oldAgent, reclaim)
          manager.addPath("metrics", "{}", oldAgent, reclaim)
        }.filter { "takes it back" in it.formattedMessage }

      logs.map { it.level } shouldBe [Level.INFO, Level.DEBUG]
      log.entries().map { it.kind } shouldBe [ActivityKind.PATH_TAKEN_OVER, ActivityKind.PATH_REGISTERED]
    }

    "an agent waiting on a path should be told it's free when its holder unregisters it" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val oldAgent = noticed("launch-old")
      val newAgent = noticed("launch-new")
      manager.addPath("metrics", "{}", oldAgent)
      manager.addPath("metrics", "{}", newAgent)
      waitingNotices(oldAgent)

      manager.removePath("metrics", newAgent.agentId)

      waitingNotices(oldAgent) shouldBe [noticeOf("metrics")]
    }

    // A displaced agent unregistering the path another agent took is expected, as is one unregistering a path that's
    // gone: the agent's view is stale, not the proxy's. Both were logged at ERROR.
    "removePath should log why it can't remove a path at INFO once a minute for each agent" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val oldAgent = noticed("launch-old")
      val newAgent = noticed("launch-new")
      manager.addPath("metrics", "{}", oldAgent)
      manager.addPath("metrics", "{}", newAgent)

      val events =
        captureLogs<ProxyPathManager>(Level.DEBUG) {
          manager.removePath("metrics", oldAgent.agentId).valid.shouldBeFalse()
          repeat(3) { manager.removePath("nonexistent$it", oldAgent.agentId).valid.shouldBeFalse() }
          manager.removePath("nonexistent", newAgent.agentId).valid.shouldBeFalse()
        }

      events.levelsOf("Unable to remove path /metrics - agentId ${oldAgent.agentId} doesn't serve it") shouldBe
        [Level.INFO]
      events.levelsOf("Unable to remove path /nonexistent") shouldBe
        [Level.DEBUG, Level.DEBUG, Level.DEBUG, Level.INFO]
    }

    // It gave the path up, so it isn't told the path is free once the holder leaves.
    "an agent that unregisters a path it waits on should stop waiting on it" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val oldAgent = noticed("launch-old")
      val newAgent = noticed("launch-new")
      manager.addPath("metrics", "{}", oldAgent)
      manager.addPath("metrics", "{}", newAgent)
      waitingNotices(oldAgent)

      manager.removePath("metrics", oldAgent.agentId)
      manager.removePath("metrics", newAgent.agentId)

      waitingNotices(oldAgent).shouldBeEmpty()
    }

    "an agent waiting on a path should be told it's free when its holder disconnects" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val oldAgent = noticed("launch-old")
      val newAgent = noticed("launch-new")
      manager.addPath("metrics", "{}", oldAgent)
      manager.addPath("metrics", "{}", newAgent)
      waitingNotices(oldAgent)

      manager.disconnect(newAgent)

      waitingNotices(oldAgent) shouldBe [noticeOf("metrics")]
    }

    // Freed, the path can go to a third agent before the waiting one takes it back. Refused, the waiting agent waits
    // on the new holder, and is told when that one leaves too.
    "an agent whose reclaim is refused should be told when the path's new holder leaves" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val waiting = noticed("launch-waiting")
      val first = noticed("launch-first")
      val second = noticed("launch-second")
      manager.addPath("metrics", "{}", waiting)
      manager.addPath("metrics", "{}", first)
      manager.removePath("metrics", first.agentId)
      manager.addPath("metrics", "{}", second)
      waitingNotices(waiting)

      manager.addPath("metrics", "{}", waiting, reclaim).shouldNotBeNull()
      manager.removePath("metrics", second.agentId)

      waitingNotices(waiting) shouldBe [noticeOf("metrics")]
    }

    // The first agent's dashboard named the second as the path's holder after the third had taken it.
    "the agents waiting on a path should be told who holds it when a third agent takes it, and still wait" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val first = noticed("launch-first")
      val second = noticed("launch-second")
      val third = noticed("launch-third")
      manager.addPath("metrics", "{}", first)
      manager.addPath("metrics", "{}", second)
      manager.addPath("metrics", "{}", third)

      waitingNotices(first) shouldBe [noticeOf("metrics", third)]
      waitingNotices(second) shouldBe [noticeOf("metrics", third)]
      manager.removePath("metrics", third.agentId)

      waitingNotices(first) shouldBe [noticeOf("metrics")]
      waitingNotices(second) shouldBe [noticeOf("metrics")]
    }

    // Freed, the path went to another agent before this one took it back, so the holder it was told of is gone.
    "a refused reclaim should tell the agent who holds the path now" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val waiting = noticed("launch-waiting")
      val first = noticed("launch-first")
      val second = noticed("launch-second")
      manager.addPath("metrics", "{}", waiting)
      manager.addPath("metrics", "{}", first)
      manager.removePath("metrics", first.agentId)
      manager.addPath("metrics", "{}", second)
      waitingNotices(waiting)

      manager.addPath("metrics", "{}", waiting, reclaim).shouldNotBeNull()

      waitingNotices(waiting) shouldBe [noticeOf("metrics", second)]
    }

    // The notice was about a path it now holds again, so the agent mustn't read it after its registration.
    "an agent that takes a path back should stop waiting on it, and lose its unread notice" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val oldAgent = noticed("launch-old")
      val newAgent = noticed("launch-new")
      manager.addPath("metrics", "{}", oldAgent)
      manager.addPath("metrics", "{}", newAgent)
      manager.removePath("metrics", newAgent.agentId)

      manager.addPath("metrics", "{}", oldAgent, reclaim).shouldBeNull()
      waitingNotices(oldAgent).shouldBeEmpty()
      manager.removePath("metrics", oldAgent.agentId)

      waitingNotices(oldAgent).shouldBeEmpty()
    }

    // A waiting list kept a disconnected agent's context, and all it holds, until the path's entry next changed.
    "an agent that disconnects should no longer wait on any path" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val oldAgent = noticed("launch-old")
      val newAgent = noticed("launch-new")
      manager.addPath("metrics", "{}", oldAgent)
      manager.addPath("metrics", "{}", newAgent)
      manager.getAgentContextInfo("metrics").shouldNotBeNull().waiting shouldBe [oldAgent]

      manager.disconnect(oldAgent)

      manager.getAgentContextInfo("metrics").shouldNotBeNull().waiting.shouldBeEmpty()
    }

    "a path should keep at most PathWaiters.MAX_PER_PATH waiting agents, the latest displaced" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val max = PathWaiters.MAX_PER_PATH
      val agents = (0..max + 1).map { noticed("launch-$it") }
      agents.forEach { manager.addPath("metrics", "{}", it) }
      agents.forEach { waitingNotices(it) }

      manager.removePath("metrics", agents.last().agentId)

      waitingNotices(agents.first()).shouldBeEmpty()
      agents.drop(1).dropLast(1).forEach { waitingNotices(it) shouldBe [noticeOf("metrics")] }
    }

    "overwriting path should not invalidate displaced agent that has other paths" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)

      val oldAgent = AgentContext("remote-old")
      val newAgent = AgentContext("remote-new")

      // Old agent has two paths
      manager.addPath("/metrics", """{"job":"test"}""", oldAgent)
      manager.addPath("/health", """{"job":"test"}""", oldAgent)

      oldAgent.isValid().shouldBeTrue()

      // Overwrite only /metrics
      manager.addPath("/metrics", """{"job":"test"}""", newAgent)

      // Old agent should still be valid because it still has /health
      oldAgent.isValid().shouldBeTrue()
      newAgent.isValid().shouldBeTrue()

      // /metrics now points to newAgent
      val metricsInfo = manager.getAgentContextInfo("/metrics")
      metricsInfo.shouldNotBeNull()
      metricsInfo.agentContexts[0].agentId shouldBe newAgent.agentId

      // /health still points to oldAgent
      val healthInfo = manager.getAgentContextInfo("/health")
      healthInfo.shouldNotBeNull()
      healthInfo.agentContexts[0].agentId shouldBe oldAgent.agentId
    }

    "non-consolidated overwrite of consolidated path should be rejected" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)

      val consolidated1 = AgentContext("remote-c1")
      consolidated1.assignProperties(
        mockk<RegisterAgentRequest> {
          every { launchId } returns "l1"
          every { agentName } returns "c1"
          every { hostName } returns "h1"
          every { consolidated } returns true
          every { proxyEndpointsList } returns LazyStringArrayList()
          every { currentEndpointIndex } returns 0
          every { pathNotices } returns false
          every { streamKeepalives } returns false
          every { dashboardRelay } returns false
        },
      )
      val consolidated2 = AgentContext("remote-c2")
      consolidated2.assignProperties(
        mockk<RegisterAgentRequest> {
          every { launchId } returns "l2"
          every { agentName } returns "c2"
          every { hostName } returns "h2"
          every { consolidated } returns true
          every { proxyEndpointsList } returns LazyStringArrayList()
          every { currentEndpointIndex } returns 0
          every { pathNotices } returns false
          every { streamKeepalives } returns false
          every { dashboardRelay } returns false
        },
      )
      val newAgent = AgentContext("remote-new")

      // Two consolidated agents share a path
      manager.addPath("/metrics", """{"job":"test"}""", consolidated1)
      manager.addPath("/metrics", """{"job":"test"}""", consolidated2)

      consolidated1.isValid().shouldBeTrue()
      consolidated2.isValid().shouldBeTrue()

      // Non-consolidated agent should be rejected (Bug #8 fix)
      manager.addPath("/metrics", """{"job":"test"}""", newAgent).shouldNotBeNull()

      // Consolidated agents should remain valid and unchanged
      consolidated1.isValid().shouldBeTrue()
      consolidated2.isValid().shouldBeTrue()

      val info = manager.getAgentContextInfo("/metrics")
      info.shouldNotBeNull()
      info.isConsolidated.shouldBeTrue()
      info.agentContexts.shouldHaveSize(2)
    }

    // Bug #8 fix: a displaced context of the taker's own launch, left with zero paths, is
    // invalidated even if it still has a backlog, which invalidation drains. Both contexts
    // here share the default launch id, so the old one is a copy the agent has already left.
    "overwriting should invalidate a displaced live context of the same launch and drain its backlog" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)

      val oldAgent = AgentContext("remote-old")
      val newAgent = AgentContext("remote-new")

      manager.addPath("/metrics", """{"job":"test"}""", oldAgent)

      // Build up backlog on old agent
      oldAgent.writeScrapeRequest(mockk(relaxed = true))
      oldAgent.writeScrapeRequest(mockk(relaxed = true))
      oldAgent.scrapeRequestBacklogSize shouldBe 2

      // Old agent is still connected but has zero remaining paths after overwrite
      manager.addPath("/metrics", """{"job":"test"}""", newAgent)

      // Old agent should be invalidated (same launch, zero paths remaining)
      oldAgent.isValid().shouldBeFalse()
      // Backlog should be drained by invalidation
      oldAgent.scrapeRequestBacklogSize shouldBe 0
    }

    // ==================== Activity feed ====================

    // The same connection registering a path it already serves, as a discovery edit made in place does, is not news.
    "a new registration, but not a repeat of it, should go in the activity feed" {
      val (manager, log) = managerWithActivity()
      val agent = launched("remote-a", "launch-a", name = "agent-east")

      manager.addPath("orders_metrics", "{}", agent).shouldBeNull()
      manager.addPath("orders_metrics", "{}", agent).shouldBeNull()

      log.entries().single().apply {
        kind shouldBe ActivityKind.PATH_REGISTERED
        agentName shouldBe "agent-east"
        paths shouldBe ["orders_metrics"]
        count shouldBe 1
      }
    }

    "a take-over should go in the activity feed as one, naming the agent it displaced, rather than as a registration" {
      val (manager, log) = managerWithActivity()

      manager.addPath("orders_metrics", "{}", launched("remote-a", "launch-a", name = "agent-old")).shouldBeNull()
      manager.addPath("orders_metrics", "{}", launched("remote-b", "launch-b", name = "agent-new")).shouldBeNull()

      log.entries().map { it.kind } shouldBe [ActivityKind.PATH_TAKEN_OVER, ActivityKind.PATH_REGISTERED]
      log.entries().first().apply {
        agentName shouldBe "agent-new"
        detail shouldBe "From agent-old"
      }
    }

    // However often an agent sends a rejected path, the feed, like the log's WARN, says it once.
    "a rejection should go in the activity feed the first time the agent is told it" {
      val (manager, log) = managerWithActivity()
      val agent = launched("remote-a", "launch-a", name = "agent-east")

      repeat(3) { manager.addPath("bad path", "{}", agent).shouldNotBeNull() }

      log.entries().single().apply {
        kind shouldBe ActivityKind.PATH_REJECTED
        paths shouldBe ["bad path"]
        detail shouldContain "Invalid path: /bad path"
        group shouldBe PathRejectionCause.INVALID_PATH.name
      }
    }

    // As every form rejection does, however often the agent retries it.
    "a path with more than one segment should go in the activity feed once" {
      val (manager, log) = managerWithActivity()
      val agent = launched("remote-a", "launch-a", name = "agent-east")

      repeat(2) { manager.addPath("app/metrics", "{}", agent).shouldNotBeNull() }

      log.entries().single().apply {
        kind shouldBe ActivityKind.PATH_REJECTED
        paths shouldBe ["app/metrics"]
        detail shouldContain "Invalid path: /app/metrics"
      }
    }

    "an agent removing a path should go in the activity feed" {
      val (manager, log) = managerWithActivity()
      val agent = launched("remote-a", "launch-a", name = "agent-east")

      manager.addPath("orders_metrics", "{}", agent).shouldBeNull()
      manager.removePath("orders_metrics", agent.agentId).valid.shouldBeTrue()

      log.entries().map { it.kind } shouldBe [ActivityKind.PATH_UNREGISTERED, ActivityKind.PATH_REGISTERED]
      log.entries().first().paths shouldBe ["orders_metrics"]
    }

    // The activity feed reports how many paths a departing agent served, consolidated ones included.
    "removing an agent should return how many paths it served" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val agent = launched("remote-a", "launch-a")

      manager.addPath("a_metrics", "{}", agent).shouldBeNull()
      manager.addPath("b_metrics", "{}", agent).shouldBeNull()

      manager.removeFromPathManager(agent.agentId, RemovalReason.TERMINATION) shouldBe 2
      manager.removeFromPathManager(agent.agentId, RemovalReason.TERMINATION) shouldBe 0
    }

    // ==================== Departures for the dashboard ====================

    // Follow-up #5: the dashboard's gone rows came only from scrapes, so a path that left before its first scrape had
    // no row, and none had a target. The path manager records the departure from the entry as it leaves.
    "a path whose last agent unregisters it should be recorded as departed, with what its entry showed" {
      val (manager, history) = managerWithHistory()
      val agent = launched("remote-a", "launch-a", name = "warehouse-01")
      val metadata = PathMetadata("http://warehouse/metrics", "STATIC", "team-a")

      manager.addPath("orders_metrics", "{}", agent, metadata).shouldBeNull()
      history.snapshot([]).departures.keys.shouldBeEmpty()
      manager.removePath("orders_metrics", agent.agentId).valid.shouldBeTrue()

      history.snapshot([]).departures.getValue("orders_metrics").apply {
        agentName shouldBe "warehouse-01"
        identity shouldBe "team-a"
        targetUrl shouldBe "http://warehouse/metrics"
        pathSource shouldBe "STATIC"
      }
    }

    // A consolidated path that loses one of its agents is still served, so it isn't gone; it is once the last one goes,
    // and it names that agent.
    "a disconnect should leave departed each path no other agent serves, naming the agent that left last" {
      val (manager, history) = managerWithHistory()
      val leaving = launched("remote-a", "launch-a", name = "agent-leaving", consolidated = true)
      val staying = launched("remote-b", "launch-b", name = "agent-staying", consolidated = true)
      manager.addPath("solo_metrics", "{}", leaving).shouldBeNull()
      manager.addPath("shared_metrics", "{}", leaving).shouldBeNull()
      manager.addPath("shared_metrics", "{}", staying).shouldBeNull()

      manager.removeFromPathManager(leaving.agentId, RemovalReason.TERMINATION) shouldBe 2
      history.snapshot([]).departures.keys shouldBe ["solo_metrics"]

      manager.removeFromPathManager(staying.agentId, RemovalReason.TERMINATION) shouldBe 1
      history.snapshot([]).departures.mapValues { it.value.agentName } shouldBe
        mapOf("solo_metrics" to "agent-leaving", "shared_metrics" to "agent-staying")
    }

    "a departed path that registers again should no longer be departed" {
      val (manager, history) = managerWithHistory()
      val first = launched("remote-a", "launch-a")
      manager.addPath("orders_metrics", "{}", first).shouldBeNull()
      manager.removePath("orders_metrics", first.agentId).valid.shouldBeTrue()

      manager.addPath("orders_metrics", "{}", launched("remote-b", "launch-b")).shouldBeNull()

      history.snapshot(["orders_metrics"]).departures.keys.shouldBeEmpty()
    }

    // Both are called under the pathMap lock, which is what orders a departure with the path's next registration. A
    // consolidated path losing one of its agents hasn't departed.
    "the path manager should record a departure only as a path's last agent goes, and forget one on each registration" {
      val history = mockk<PathHistory>(relaxed = true)
      val manager = ProxyPathManager(createMockProxy().also { every { it.pathHistory } returns history }, true)
      val first = createAgentContext(consolidated = true)
      val second = createAgentContext(consolidated = true)
      manager.addPath("shared_metrics", "{}", first).shouldBeNull()
      manager.addPath("shared_metrics", "{}", second).shouldBeNull()

      manager.removePath("shared_metrics", first.agentId).valid.shouldBeTrue()
      verify(exactly = 0) { history.recordDeparture(any(), any()) }

      manager.removePath("shared_metrics", second.agentId).valid.shouldBeTrue()
      verify(exactly = 2) { history.forgetDeparture("shared_metrics") }
      verify(exactly = 1) {
        history.recordDeparture("shared_metrics", match { it.agentContexts.single().agentId == second.agentId })
      }
    }

    // ==================== Agents that are gone, and contexts left behind ====================

    // removeAgentContext invalidates a context before it sweeps its paths, so a registration can come in between. On a
    // consolidated path whose agents were all gone, another identity's agent, or a redeploy with new labels, joined as
    // one more agent: the gone agent stayed first, so scrapes still went to it and the path showed its target, and the
    // path kept the gone agent's labels, which outlived its sweep. A registration now takes the gone agents off first.
    "an agent joining a consolidated path whose agents are gone should drop them and serve its own labels" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val gone = createAgentContext(consolidated = true)
      val newcomer = createAgentContext(consolidated = true)

      manager.addPath("metrics", """{"team":"a"}""", gone, PathMetadata("http://a", "", "team_a")).shouldBeNull()
      gone.invalidate()
      manager.addPath("metrics", """{"team":"b"}""", newcomer, PathMetadata("http://b", "", "team_b")).shouldBeNull()

      manager.getAgentContextInfo("metrics").shouldNotBeNull().apply {
        agentContexts shouldBe [newcomer]
        identityName shouldBe "team_b"
        labels shouldBe JsonObject(mapOf("team" to JsonPrimitive("b")))
        sdLabels shouldBe labels
        targetUrl shouldBe "http://b"
        agentTargets.keys shouldBe [newcomer.agentId]
      }
      manager.pathCountFor(gone.agentId) shouldBe 0
      manager.identityPathCountFor("team_a") shouldBe 0
      manager.pathCountFor(newcomer.agentId) shouldBe 1
      // The join gave back the gone agent's bytes with its count: its sweep, which finds a count of 0, gives back
      // nothing more, so bytes left behind here would hold team_a's budget for as long as the proxy runs (finding 8).
      val newcomerCharge = chargeOf("metrics", """{"team":"b"}""", "http://b")
      manager.pathBytes.heldBy("team_a") shouldBe 0
      manager.pathBytes.held shouldBe newcomerCharge

      // The gone agent's sweep, when it comes, finds the path no longer its own.
      manager.removeFromPathManager(gone.agentId, RemovalReason.TERMINATION) shouldBe 0
      manager.getAgentContextInfo("metrics").shouldNotBeNull().labels shouldBe
        JsonObject(mapOf("team" to JsonPrimitive("b")))
      manager.pathBytes.held shouldBe newcomerCharge
    }

    // The agents still serving the path keep it as it was, with its first registrant's labels; only the gone ones go.
    "an agent joining a consolidated path should drop the agents that are gone and keep those still serving it" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val live = createAgentContext(consolidated = true)
      val gone = createAgentContext(consolidated = true)
      val newcomer = createAgentContext(consolidated = true)
      manager.addPath("metrics", """{"team":"a"}""", live, PathMetadata("http://live", "", "team_a")).shouldBeNull()
      manager.addPath("metrics", """{"team":"a"}""", gone, PathMetadata("http://gone", "", "team_a")).shouldBeNull()

      gone.invalidate()
      manager.addPath("metrics", """{"team":"x"}""", newcomer, PathMetadata("http://new", "", "team_a")).shouldBeNull()

      manager.getAgentContextInfo("metrics").shouldNotBeNull().apply {
        agentContexts shouldBe [live, newcomer]
        labels shouldBe JsonObject(mapOf("team" to JsonPrimitive("a")))
        targetUrl shouldBe "http://live"
        agentTargets.keys shouldBe [live.agentId, newcomer.agentId]
      }
      manager.pathCountFor(gone.agentId) shouldBe 0
      manager.identityPathCountFor("team_a") shouldBe 2
      // team_a holds two registrations, the live agent's and the newcomer's, each charged for the labels the path
      // keeps: the gone agent's went back with it (finding 8).
      val kept = """{"team":"a"}"""
      manager.pathBytes.heldBy("team_a") shouldBe
        chargeOf("metrics", kept, "http://live") + chargeOf("metrics", kept, "http://new")
      manager.removeFromPathManager(gone.agentId, RemovalReason.TERMINATION) shouldBe 0
      manager.pathBytes.held shouldBe manager.pathBytes.heldBy("team_a")
    }

    // An agent that reconnects before the proxy sees its old connection close, as when a NAT drops it, registers its
    // consolidated paths again on the new connection. Joined beside the old one, which never answered, each scrape of
    // the path waited on it until the old one was evicted (December 16 #1). The new connection now takes the old one's
    // place on each path it registers, as on an exclusive path, and the old one, left with none, is removed.
    "a consolidated agent's new connection should take its stale connection's place on each path it registers" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val replica = launched("remote-replica", "launch-replica", consolidated = true)
      val stale = launched("remote-old", "launch-1", consolidated = true)
      val fresh = launched("remote-new", "launch-1", consolidated = true)
      manager.addPath("a_metrics", "{}", replica).shouldBeNull()
      manager.addPath("a_metrics", "{}", stale).shouldBeNull()
      manager.addPath("b_metrics", "{}", stale).shouldBeNull()
      val held = manager.pathBytes.held

      manager.addPath("a_metrics", "{}", fresh).shouldBeNull()

      manager.getAgentContextInfo("a_metrics").shouldNotBeNull().agentContexts shouldBe [replica, fresh]
      manager.pathCountFor(stale.agentId) shouldBe 1
      manager.pathBytes.held shouldBe held
      // It still serves b_metrics, so it stays until the agent registers that path again too.
      stale.isValid().shouldBeTrue()
      verify(exactly = 0) { proxy.removeAgentContextIfCurrent(any(), any()) }

      manager.addPath("b_metrics", "{}", fresh).shouldBeNull()

      manager.getAgentContextInfo("b_metrics").shouldNotBeNull().agentContexts shouldBe [fresh]
      manager.pathCountFor(stale.agentId) shouldBe 0
      manager.pathCountFor(fresh.agentId) shouldBe 2
      manager.pathBytes.held shouldBe held
      stale.isValid().shouldBeFalse()
      verify(exactly = 1) { proxy.removeAgentContextIfCurrent(stale, RemovalReason.REPLACED) }
      replica.isValid().shouldBeTrue()
    }

    // The stale connection held a maxAgentsPerPath slot and counted against its identity's paths and budget a second
    // time, so a reconnect at a limit was refused: past maxPathsPerIdentity as PATH_LIMIT_REACHED, which the agent
    // doesn't retry, and past the others until the proxy evicted the stale connection.
    "a consolidated agent's new connection should take its stale connection's place within the path limits" {
      val full = ProxyPathManager(createLimitedProxy(maxAgentsPerPath = 1), isTestMode = true)
      val counted = ProxyPathManager(createLimitedProxy(maxPathsPerIdentity = 1), isTestMode = true)
      val one = chargeOf("shared")
      val budgeted =
        ProxyPathManager(createMockProxy(), isTestMode = true, budgets = Budgets(total = one, perIdentity = one))

      assertSoftly {
        [full, counted, budgeted].forEachIndexed { i, manager ->
          val stale = launched("remote-old-$i", "launch-$i", consolidated = true)
          val fresh = launched("remote-new-$i", "launch-$i", consolidated = true)
          manager.addPath("shared", "{}", stale, asIdentity("team_a")).shouldBeNull()

          withClue("manager $i") {
            manager.addPath("shared", "{}", fresh, asIdentity("team_a")).shouldBeNull()
            manager.getAgentContextInfo("shared")?.agentContexts shouldBe [fresh]
            manager.identityPathCountFor("team_a") shouldBe 1
            manager.pathBytes.held shouldBe one
          }
        }
      }
    }

    // An agent keeps its launch ID across reconnects, so it tells a stale connection from a replica. Agents send one,
    // but a blank one names no launch: two such agents are two agents.
    // It guards that rule in ConsolidatedJoin.isOfLaunch, and fails if its launchId.isNotEmpty() check is dropped.
    "consolidated agents with no launch ID should not take each other off a path" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val first = createAgentContext(consolidated = true)
      val second = createAgentContext(consolidated = true)

      manager.addPath("shared", "{}", first).shouldBeNull()
      manager.addPath("shared", "{}", second).shouldBeNull()

      manager.getAgentContextInfo("shared").shouldNotBeNull().agentContexts shouldBe [first, second]
      first.isValid().shouldBeTrue()
    }

    // A registration the agent sent on its old connection, before it left it, can be handled after its new connection
    // registered the path. Taken off as a stale connection, the new one left the path to the old one, which never
    // answers, and the path went with it, while the agent, never told, served it on the new one. The old connection is
    // refused, as one going away, and the path keeps the new one.
    "a consolidated agent's old connection should be refused a path its new connection serves" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val old = launched("remote-old", "launch-1", consolidated = true)
      val fresh = launched("remote-new", "launch-1", consolidated = true)
      manager.addPath("a_metrics", "{}", fresh).shouldBeNull()
      manager.addPath("b_metrics", "{}", fresh).shouldBeNull()
      val held = manager.pathBytes.held

      manager.addPath("a_metrics", "{}", old).shouldNotBeNull().cause shouldBe PathRejectionCause.INVALID_AGENT

      manager.getAgentContextInfo("a_metrics").shouldNotBeNull().agentContexts shouldBe [fresh]
      manager.pathCountFor(old.agentId) shouldBe 0
      manager.pathCountFor(fresh.agentId) shouldBe 2
      manager.pathBytes.held shouldBe held
      // Its sweep leaves the path to the new connection.
      manager.disconnect(old)
      manager.getAgentContextInfo("a_metrics").shouldNotBeNull().agentContexts shouldBe [fresh]
    }

    // The same late registration of an exclusive path took the path from the new connection and, as a stale copy of
    // its launch left with no paths, orphaned and removed it, so each scrape of the path went to the old one, which
    // never answers, until its eviction, while the agent served the path, unaware, on the new one. The old connection
    // is refused, as one going away, its reclaim too, and the path stays with the new one, which isn't told it's taken.
    "an exclusive agent's old connection should be refused a path its new connection serves" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val old = launched("remote-old", "launch-1", pathNotices = true)
      val fresh = launched("remote-new", "launch-1", pathNotices = true)
      manager.addPath("a_metrics", "{}", fresh).shouldBeNull()
      val held = manager.pathBytes.held

      val causes = [PathMetadata(), reclaim].map { manager.addPath("a_metrics", "{}", old, it)?.cause }

      causes shouldBe [PathRejectionCause.INVALID_AGENT, PathRejectionCause.INVALID_AGENT]
      manager.getAgentContextInfo("a_metrics").shouldNotBeNull().agentContexts shouldBe [fresh]
      manager.pathCountFor(old.agentId) shouldBe 0
      manager.pathCountFor(fresh.agentId) shouldBe 1
      manager.pathBytes.held shouldBe held
      fresh.isValid().shouldBeTrue()
      verify(exactly = 0) { proxy.removeAgentContextIfCurrent(any(), any()) }
      waitingNotices(fresh).shouldBeEmpty()
      // Its sweep leaves the path to the new connection.
      manager.disconnect(old)
      manager.getAgentContextInfo("a_metrics").shouldNotBeNull().agentContexts shouldBe [fresh]
    }

    // A consolidated registration read its path's agents' validity once for the entry it stores, and the identity
    // check read it again. Validity changes without the path map's lock, so an agent of another identity that the
    // first read found live and the second found gone passed the check, and the path kept the first identity's labels
    // under the second's. The check now reads the registration's one read, and refuses the join.
    "a consolidated agent of another identity should be refused while the path's agent is live as it registers" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val owner = createMockAgentContext(consolidated = true)
      val joiner = createMockAgentContext(consolidated = true)
      manager.addPath("shared", """{"team":"a"}""", owner, asIdentity("team_a")).shouldBeNull()
      // Live as the joiner's registration first reads it, through either method, and gone from then on.
      var reads = 0
      every { owner.isNotValid() } answers { reads++ > 0 }

      manager.addPath("shared", "{}", joiner, asIdentity("team_b")).shouldNotBeNull().cause shouldBe
        PathRejectionCause.HELD_BY_ANOTHER_IDENTITY

      val info = manager.getAgentContextInfo("shared").shouldNotBeNull()
      info.agentContexts shouldBe [owner]
      info.identityName shouldBe "team_a"
      info.labels shouldBe JsonObject(mapOf("team" to JsonPrimitive("a")))
    }

    // Validity changes without the path map's lock. A joiner was charged for the path's labels on one read of the
    // path's agents' validity, and stored with its own labels on a second, when the path's last agent went between the
    // two, so the budgets understated what the path held until the joiner left (December 16 #7). A registration now
    // reads each agent's validity once, and is charged for the labels it is stored with.
    "a consolidated joiner should be charged for the labels it's stored with, though the path's last agent goes" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val labeled = """{"team":"${"x".repeat(200)}"}"""
      val first = createMockAgentContext(consolidated = true)
      val joiner = createMockAgentContext(consolidated = true)
      manager.addPath("shared", labeled, first).shouldBeNull()
      // Live as the joiner's registration first reads it, and gone from then on.
      every { first.isNotValid() } returnsMany [false, true]

      manager.addPath("shared", "{}", joiner).shouldBeNull()

      val info = manager.getAgentContextInfo("shared").shouldNotBeNull()
      info.bytesOf(joiner.agentId) shouldBe
        PathFootprint.registration(
          key = "shared",
          labels = info.labels,
          served = info.sdLabels,
          targetUrl = "",
          pathSource = "",
          historySize = 0,
        )
    }

    // An orphaned context of the agent's own launch was only invalidated: it stayed in the context manager, and a
    // scrape it had already been sent, or a chunked transfer it had begun, waited for its eviction or its timeout. The
    // registration that orphans it now removes it, as a disconnect would, once it has let go of the path map, since the
    // removal sweeps the context's paths under it.
    "a registration that orphans a context of its own launch should remove it, outside the path map's lock" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val oldAgent = launched("remote-old", "launch-1")
      val newAgent = launched("remote-new", "launch-1")
      // Whether another thread could read the path map while the orphan was removed.
      var lockFree = false
      every { proxy.removeAgentContextIfCurrent(oldAgent, RemovalReason.REPLACED) } answers {
        val reader = Thread { manager.pathMapSize }.apply { start() }
        reader.join(5_000)
        lockFree = !reader.isAlive
        true
      }

      manager.addPath("metrics", "{}", oldAgent).shouldBeNull()
      manager.addPath("metrics", "{}", newAgent).shouldBeNull()

      oldAgent.isValid().shouldBeFalse()
      verify(exactly = 1) { proxy.removeAgentContextIfCurrent(oldAgent, RemovalReason.REPLACED) }
      lockFree.shouldBeTrue()
    }

    // A displaced agent of another launch keeps its connection, and one with paths left isn't orphaned.
    "a registration should remove no displaced context but an orphan of its own launch" {
      val proxy = createMockProxy()
      val manager = ProxyPathManager(proxy, isTestMode = true)
      val otherLaunch = launched("remote-other", "launch-other")
      val busy = launched("remote-busy", "launch-1")
      val newAgent = launched("remote-new", "launch-1")
      manager.addPath("a_metrics", "{}", otherLaunch).shouldBeNull()
      manager.addPath("b_metrics", "{}", busy).shouldBeNull()
      manager.addPath("c_metrics", "{}", busy).shouldBeNull()

      manager.addPath("a_metrics", "{}", newAgent).shouldBeNull()
      manager.addPath("b_metrics", "{}", newAgent).shouldBeNull()

      verify(exactly = 0) { proxy.removeAgentContextIfCurrent(any(), any()) }
      otherLaunch.isValid().shouldBeTrue()
      busy.isValid().shouldBeTrue()
    }

    // ==================== A disconnect's sweep ====================

    // The transport filter makes a context for every connection to the agent port, a port scanner's and a bad token's
    // included, and removes it as the connection closes. Each removal scanned every entry of the path map twice under
    // its lock, for the paths the agent served and those it waited on, though it served and waited on none, stalling
    // every scrape's lookup on a proxy with many paths.
    "removing an agent that serves no path and waits on none should not scan the path map" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val contexts = (1..20).map { createMockAgentContext() }
      contexts.forEachIndexed { i, context -> manager.addPath("p$i", "{}", context).shouldBeNull() }
      clearMocks(
        contexts.first(),
        *contexts.drop(1).toTypedArray(),
        answers = false,
        recordedCalls = true,
        childMocks = false,
        verificationMarks = false,
        exclusionRules = false,
      )

      manager.removeFromPathManager("never-registered", RemovalReason.TERMINATION) shouldBe 0

      contexts.forEach { verify(exactly = 0) { it.agentId } }
      manager.pathMapSize shouldBe 20
    }

    // An agent waiting on paths is taken off those paths' waiting lists alone, which the manager indexes by agent. The
    // index changes with every waiting list, so it must name exactly the paths each agent waits on, whatever happens to
    // the paths: takeovers, refused reclaims, unregisters, and disconnects, in any order. The counts and what the paths
    // hold follow them too.
    "the paths each agent waits on should always be the paths whose waiting lists name it" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val random = Random(seed = 26)
      val paths = (1..4).map { "p$it" }
      val agents = (1..6).map { noticed("launch-$it") }.toMutableList()
      val everyone = agents.toMutableList()

      fun checkIndex() {
        val infos = manager.allPathContextInfos()
        agents.forEach { agent ->
          val waitedOn = infos.filterValues { info -> info.waiting.any { it.agentId == agent.agentId } }.keys
          withClue(agent.agentId) { manager.waitedPathsOf(agent.agentId) shouldBe waitedOn }
        }
      }

      repeat(400) { step ->
        val agent = agents.random(random)
        val path = paths.random(random)
        when (random.nextInt(6)) {
          0, 1 -> {
            manager.addPath(path, "{}", agent)
          }

          2 -> {
            manager.addPath(path, "{}", agent, reclaim)
          }

          3 -> {
            manager.removePath(path, agent.agentId)
          }

          else -> {
            manager.disconnect(agent)
            manager.waitedPathsOf(agent.agentId).shouldBeEmpty()
            // Its agent reconnects, as a connection of the same launch.
            agents[agents.indexOf(agent)] = noticed(agent.launchId).also { everyone += it }
          }
        }
        withClue("step $step") {
          checkIndex()
          manager.checkCounts(everyone)
        }
      }
      manager.sweepsClean(everyone)
    }

    // What the paths hold is what their registrations and waiting lists were charged, and each registration is charged
    // for the labels its path keeps, whatever happens to the paths: takeovers, refused reclaims, consolidated joins
    // beside agents that are gone and in place of an agent's stale connections, late registrations from connections
    // agents have left, unregisters, and disconnects, swept at once or later, in any order, by agents of two
    // identities. A charge never given back, or given back twice, leaves the budgets off for as long as the proxy runs,
    // and so does a count. No path keeps two live connections of one agent, and an agent's newest connection keeps the
    // consolidated paths it registered, and is never orphaned.
    "what the paths hold should always be what their registrations and waiting lists were charged" {
      val manager = ProxyPathManager(createMockProxy(), isTestMode = true)
      val random = Random(seed = 16)
      val exclusivePaths = ["e1", "e2", "e3"]
      val consolidatedPaths = ["c1", "c2"]

      // Each agent's latest connection; a reconnect replaces it, and a disconnect is swept now or later.
      // The agents of odd launches are team_a's, and of even ones team_b's, so each path and its waiting list count
      // against one of two identities, which take over and join each other's paths only once their agents are gone.
      fun team(launch: Int) = if (launch % 2 == 1) "team_a" else "team_b"
      val exclusive = (1..4).map { noticed("e-launch-$it", identity = team(it)) }.toMutableList()
      val consolidated =
        (1..3).map { launched("remote-c$it", "c-launch-$it", consolidated = true, identity = team(it)) }.toMutableList()
      val everyone = (exclusive + consolidated).toMutableList()
      val unswept = mutableListOf<AgentContext>()
      // Connections their agents have left, which the proxy still holds, and the consolidated paths each agent's newest
      // connection registered, by launch.
      val left = mutableListOf<AgentContext>()
      val served = HashMap<String, MutableSet<String>>()

      fun labels() = """{"team":"${"x".repeat(random.nextInt(0, 40))}"}"""

      // A new connection of [old]'s agent, of its launch and identity.
      fun reconnected(old: AgentContext): AgentContext =
        (
          if (old.consolidated)
            launched("remote-${old.launchId}", old.launchId, consolidated = true, identity = old.identityName)
          else
            noticed(old.launchId, identity = old.identityName)
        ).also { everyone += it }

      fun checkCharges() {
        val infos = manager.allPathContextInfos()
        infos.forEach { (path, info) ->
          info.agentTargets.keys shouldBe info.agentContexts.map { it.agentId }.toSet()
          info.agentTargets.values.forEach { target ->
            target.bytes shouldBe
              PathFootprint.registration(
                key = path,
                labels = info.labels,
                served = info.sdLabels,
                targetUrl = target.targetUrl,
                pathSource = target.pathSource,
                historySize = 0,
              )
          }
          info.agentContexts.filter { it.isValid() }.groupBy { it.launchId }.values.forEach { it shouldHaveSize 1 }
        }
        (exclusive + consolidated).forEach { withClue("agentId ${it.agentId}") { it.isValid().shouldBeTrue() } }
        served.forEach { (launch, paths) ->
          val newest = consolidated.first { it.launchId == launch }
          paths.forEach { manager.getAgentContextInfo(it)?.agentContexts.orEmpty() shouldContain newest }
        }
        manager.checkCounts(everyone)
      }

      repeat(600) { step ->
        when (random.nextInt(9)) {
          0, 1 -> {
            val agent = exclusive.random(random)
            manager.addPath(exclusivePaths.random(random), labels(), agent, asIdentity(agent.identityName))
          }

          2 -> {
            val agent = exclusive.random(random)
            val reclaim = PathMetadata(identityName = agent.identityName, reclaim = true)
            manager.addPath(exclusivePaths.random(random), labels(), agent, reclaim)
          }

          3 -> {
            val agent = consolidated.random(random)
            val path = consolidatedPaths.random(random)
            if (manager.addPath(path, labels(), agent, asIdentity(agent.identityName)) == null)
              served.getOrPut(agent.launchId) { HashSet() } += path
          }

          4 -> {
            val agent = (exclusive + consolidated).random(random)
            val path = (exclusivePaths + consolidatedPaths).random(random)
            manager.removePath(path, agent.agentId)
            served[agent.launchId]?.remove(path)
          }

          5 -> {
            // A reconnect before the proxy sees the old connection close: the old one stays as it was.
            val agents = if (random.nextBoolean()) exclusive else consolidated
            val i = random.nextInt(agents.size)
            left += agents[i]
            served.remove(agents[i].launchId)
            agents[i] = reconnected(agents[i])
          }

          6 -> {
            // A connection goes, invalidated now and swept later, and its agent reconnects.
            val agents = if (random.nextBoolean()) exclusive else consolidated
            val i = random.nextInt(agents.size)
            agents[i].invalidate()
            unswept += agents[i]
            served.remove(agents[i].launchId)
            agents[i] = reconnected(agents[i])
          }

          7 -> {
            // A registration the agent sent on a connection before it left it, handled only now.
            left.randomOrNull(random)?.also {
              val paths = if (it.consolidated) consolidatedPaths else exclusivePaths
              manager.addPath(paths.random(random), labels(), it, asIdentity(it.identityName))
            }
          }

          else -> {
            unswept.removeFirstOrNull()?.also { manager.removeFromPathManager(it.agentId, RemovalReason.TERMINATION) }
          }
        }
        withClue("step $step") { checkCharges() }
      }
      manager.sweepsClean(everyone)
    }
  }

  private companion object {
    // How many paths each agent registers in the concurrent snapshot test.
    const val PATHS_EACH = 40

    // How long a delayingManager waits before it says a freed path is free.
    val FREED_DELAY = 30.seconds
  }
}

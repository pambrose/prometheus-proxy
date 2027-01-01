@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.prometheus.common.CountingAgentMetrics
import ch.qos.logback.classic.Level
import com.pambrose.common.util.runCatchingCancellable
import io.grpc.Status
import io.grpc.StatusException
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotBeEmpty
import io.kotest.matchers.string.shouldNotContain
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.prometheus.Agent
import io.prometheus.agent.discovery.DiscoveredPath
import io.prometheus.common.agentOptionsFromConfig
import io.prometheus.common.testConfigVals
import io.prometheus.common.TestPorts.PROMETHEUS_PORT
import io.prometheus.common.TestPorts.PROXY_HTTP_PORT
import io.prometheus.grpc.PathNotice
import io.prometheus.grpc.PathRejectionCause
import io.prometheus.grpc.RegisterPathResponse
import io.prometheus.grpc.pathNotice
import io.prometheus.grpc.registerPathResponse
import io.prometheus.grpc.unregisterPathResponse
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.common.captureLogs
import io.prometheus.common.levelsOf
import io.prometheus.common.deadlineExceeded
import io.kotest.matchers.ints.shouldBeLessThan
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.concurrent.atomics.update
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue

@Suppress("LargeClass")
class AgentPathManagerTest : StringSpec() {
  // Captures the "Registered ..." lines recordRegistered emits, the only place the agent's log reports whether a
  // configured filter actually attached to a path.
  private suspend fun captureRegistrationLogs(block: suspend () -> Unit): List<String> =
    captureLogs<AgentPathManager> { block() }.map { it.formattedMessage }.filter { it.startsWith("Registered ") }

  // Runs [action] [times] times, advancing this clock by [step] before each -- how a retry or reconcile loop ticks.
  private suspend fun TestTimeSource.tick(
    times: Int,
    step: Duration,
    action: suspend () -> Unit,
  ) {
    repeat(times) {
      this += step
      action()
    }
  }

  // [filtersHocon] is spliced into `agent.filters` (empty means no filters), which is what makes the
  // path manager compile and attach a MetricFilter to a matching registered path; [pathConfigsHocon] into
  // `agent.pathConfigs`; and [agentHocon] into the `agent` block as is, for any other setting.
  private fun createMockAgent(
    filtersHocon: String = "",
    pathConfigsHocon: String = "",
    agentHocon: String = "",
  ): Agent {
    val mockGrpcService = mockk<AgentGrpcService>(relaxed = true)

    // Default happy-path stubs (valid=true, pathId=1); tests needing specific responses re-stub.
    coEvery { mockGrpcService.registerPathOnProxy(any(), any(), any(), any()) } returns registerPathResponse {
      valid = true
      pathId = 1L
    }
    coEvery { mockGrpcService.reclaimPathOnProxy(any(), any(), any(), any()) } returns registerPathResponse {
      valid = true
      pathId = 1L
    }
    coEvery { mockGrpcService.unregisterPathOnProxy(any()) } returns unregisterPathResponse { valid = true }

    // Create a real ConfigVals with minimal config
    val configVals = testConfigVals(
      """
      agent {
        pathConfigs = [$pathConfigsHocon]
        filters = [$filtersHocon]
        $agentHocon
      }
      proxy { auth = [] }
      """,
    )

    val mockAgent = mockk<Agent>(relaxed = true)
    every { mockAgent.grpcService } returns mockGrpcService
    every { mockAgent.configVals } returns configVals
    every { mockAgent.isTestMode } returns true
    // A running agent, whose failed calls are the proxy's or the network's; a relaxed mock's false is a stopping one.
    every { mockAgent.isRunning } returns true

    return mockAgent
  }

  // The `agent` HOCON that sets agent.internal.rejectedPathRetryMaxSecs, or nothing to keep the default.
  private fun retryMaxHocon(retryMaxSecs: Int?): String =
    retryMaxSecs?.let { "internal.rejectedPathRetryMaxSecs = $it" }.orEmpty()

  init {
    "registerPath should register path with proxy" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)

      coEvery { agent.grpcService.registerPathOnProxy(any(), any(), any(), any()) } returns registerPathResponse {
        valid = true
        pathId = 123L
      }

      manager.registerPath("metrics", "http://localhost:$PROXY_HTTP_PORT/metrics", """{"job":"test"}""")

      coVerify { agent.grpcService.registerPathOnProxy("metrics", """{"job":"test"}""", any(), any()) }

      val context = manager["metrics"]
      context.shouldNotBeNull()
      context.pathId shouldBe 123L
      context.path shouldBe "metrics"
      context.url shouldBe "http://localhost:$PROXY_HTTP_PORT/metrics"
    }

    "registerPath should strip leading slash from path" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)

      coEvery { agent.grpcService.registerPathOnProxy(any(), any(), any(), any()) } returns registerPathResponse {
        valid = true
        pathId = 456L
      }

      manager.registerPath("/metrics", "http://localhost:$PROXY_HTTP_PORT/metrics")

      coVerify { agent.grpcService.registerPathOnProxy("metrics", "{}", any(), any()) }

      val context = manager["metrics"]
      context.shouldNotBeNull()
      context.path shouldBe "metrics"
    }

    "registerPath should use default empty labels when not provided" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)

      coEvery { agent.grpcService.registerPathOnProxy(any(), any(), any(), any()) } returns registerPathResponse {
        valid = true
        pathId = 789L
      }

      manager.registerPath("health", "http://localhost:$PROXY_HTTP_PORT/health")

      coVerify { agent.grpcService.registerPathOnProxy("health", "{}", any(), any()) }
    }

    // A whitespace path can never be scraped, and the proxy refuses it, so it is refused here, before the call, as an
    // empty one is.
    "registerPath should throw when path or url is blank" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)

      shouldThrow<IllegalArgumentException> {
        manager.registerPath("   ", "http://localhost:$PROXY_HTTP_PORT/metrics")
      }.message shouldContain "Blank path"

      shouldThrow<IllegalArgumentException> { manager.registerPath("metrics", "   ") }
        .message shouldContain "Blank URL"
    }

    "unregisterPath should throw when path is blank" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)

      shouldThrow<IllegalArgumentException> { manager.unregisterPath("   ") }
        .message shouldContain "Blank path"
    }

    "registerPath should throw when path is empty" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)

      val exception = shouldThrow<IllegalArgumentException> {
        manager.registerPath("", "http://localhost:$PROXY_HTTP_PORT/metrics")
      }

      exception.message shouldContain "Blank path"
    }

    "registerPath should throw when url is empty" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)

      val exception = shouldThrow<IllegalArgumentException> {
        manager.registerPath("metrics", "")
      }

      exception.message shouldContain "Blank URL"
    }

    "unregisterPath should remove path from map" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)

      coEvery { agent.grpcService.registerPathOnProxy(any(), any(), any(), any()) } returns registerPathResponse {
        valid = true
        pathId = 123L
      }
      coEvery { agent.grpcService.unregisterPathOnProxy(any()) } returns unregisterPathResponse {
        valid = true
      }

      manager.registerPath("metrics", "http://localhost:$PROXY_HTTP_PORT/metrics")
      manager["metrics"].shouldNotBeNull()

      manager.unregisterPath("metrics")

      coVerify { agent.grpcService.unregisterPathOnProxy("metrics") }
      manager["metrics"].shouldBeNull()
    }

    "unregisterPath should strip leading slash from path" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)

      coEvery { agent.grpcService.registerPathOnProxy(any(), any(), any(), any()) } returns registerPathResponse {
        valid = true
        pathId = 123L
      }
      coEvery { agent.grpcService.unregisterPathOnProxy(any()) } returns unregisterPathResponse {
        valid = true
      }

      manager.registerPath("metrics", "http://localhost:$PROXY_HTTP_PORT/metrics")

      manager.unregisterPath("/metrics")

      coVerify { agent.grpcService.unregisterPathOnProxy("metrics") }
      manager["metrics"].shouldBeNull()
    }

    "unregisterPath should throw when path is empty" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)

      val exception = shouldThrow<IllegalArgumentException> {
        manager.unregisterPath("")
      }

      exception.message shouldContain "Blank path"
    }

    "unregisterPath should not throw when path not in map" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)

      coEvery { agent.grpcService.unregisterPathOnProxy(any()) } returns unregisterPathResponse {
        valid = true
      }

      // Should not throw
      manager.unregisterPath("nonexistent")

      coVerify { agent.grpcService.unregisterPathOnProxy("nonexistent") }
    }

    // The proxy rejects an unregister (valid=false) when it no longer maps the path to this agent: the path is
    // gone, or another agent now holds it. Either way the local entry is stale and must not be kept.
    "unregisterPath should remove the local entry when the proxy rejects the unregister" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)
      manager.registerPath("metrics", "http://localhost:$PROXY_HTTP_PORT/metrics")
      coEvery { agent.grpcService.unregisterPathOnProxy("metrics") } throws
        RequestFailureException("unregisterPathOnProxy() - Unable to remove path /metrics - path not found")

      manager.unregisterPath("metrics")

      manager["metrics"].shouldBeNull()
    }

    // A transport failure says nothing about the proxy's state, so the entry stays and the error propagates.
    "unregisterPath should keep the local entry when the unregister fails in transport" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)
      manager.registerPath("metrics", "http://localhost:$PROXY_HTTP_PORT/metrics")
      coEvery { agent.grpcService.unregisterPathOnProxy("metrics") } throws StatusException(Status.UNAVAILABLE)

      shouldThrow<StatusException> { manager.unregisterPath("metrics") }

      manager["metrics"].shouldNotBeNull()
    }

    "get operator should return null for non-existent path" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)

      manager["nonexistent"].shouldBeNull()
    }

    "get operator should return PathContext for registered path" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)

      coEvery { agent.grpcService.registerPathOnProxy(any(), any(), any(), any()) } returns registerPathResponse {
        valid = true
        pathId = 999L
      }

      manager.registerPath("test", "http://localhost:$PROMETHEUS_PORT/test", """{"env":"prod"}""")

      val context = manager["test"]
      context.shouldNotBeNull()
      context.pathId shouldBe 999L
      context.path shouldBe "test"
      context.url shouldBe "http://localhost:$PROMETHEUS_PORT/test"
      context.labels shouldBe """{"env":"prod"}"""
    }

    // A proxy older than #416 drops only the first of a request's leading slashes, so asked for //metrics it sends the
    // agent /metrics. Keys have no leading slash, so the lookup strips them all, and only them.
    "get operator should find a registered path asked for with leading slashes" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)
      manager.registerPath("metrics", "http://localhost:$PROXY_HTTP_PORT/metrics")

      ["metrics", "/metrics", "//metrics", "///metrics"].forEach { requested ->
        manager[requested].shouldNotBeNull().path shouldBe "metrics"
      }
      ["/", "//", "metrics/", "/other_metrics"].forEach { requested -> manager[requested].shouldBeNull() }
    }

    "clear should remove all paths" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)

      coEvery { agent.grpcService.registerPathOnProxy(any(), any(), any(), any()) } returns registerPathResponse {
        valid = true
        pathId = 1L
      }

      manager.registerPath("path1", "http://localhost:$PROXY_HTTP_PORT/path1")
      manager.registerPath("path2", "http://localhost:$PROXY_HTTP_PORT/path2")
      manager.registerPath("path3", "http://localhost:$PROXY_HTTP_PORT/path3")

      manager["path1"].shouldNotBeNull()
      manager["path2"].shouldNotBeNull()
      manager["path3"].shouldNotBeNull()

      manager.clear()

      manager["path1"].shouldBeNull()
      manager["path2"].shouldBeNull()
      manager["path3"].shouldBeNull()
    }

    "pathMapSize should return size from grpc service" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)

      coEvery { agent.grpcService.pathMapSize() } returns 42

      val size = manager.pathMapSize()

      size shouldBe 42
      coVerify { agent.grpcService.pathMapSize() }
    }

    "PathContext data class should have correct properties" {
      val context = AgentPathManager.PathContext(
        pathId = 123L,
        path = "metrics",
        url = "http://localhost:$PROXY_HTTP_PORT/metrics",
        labels = """{"job":"test"}""",
        source = PathSource.STATIC,
      )

      context.pathId shouldBe 123L
      context.path shouldBe "metrics"
      context.url shouldBe "http://localhost:$PROXY_HTTP_PORT/metrics"
      context.labels shouldBe """{"job":"test"}"""
      context.source shouldBe PathSource.STATIC
    }

    // ---- reconcileDiscoveredPaths ----
    // grpc is captured in a local so exactly-count verifies don't also count the grpcService getter.

    "reconcile registers new discovered paths tagged DISCOVERED" {
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)

      manager.reconcileDiscoveredPaths(
        [
          DiscoveredPath("a", "a_metrics", "http://a/m", "{}"),
          DiscoveredPath("b", "b_metrics", "http://b/m", "{}"),
        ],
      )

      manager["a_metrics"].shouldNotBeNull().source shouldBe PathSource.DISCOVERED
      manager["b_metrics"].shouldNotBeNull()
      coVerify(exactly = 1) { grpc.registerPathOnProxy("a_metrics", any(), any(), any()) }
    }

    "reconcile unregisters discovered paths no longer desired" {
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)

      manager.reconcileDiscoveredPaths(
        [
          DiscoveredPath("a", "a_metrics", "http://a/m", "{}"),
          DiscoveredPath("b", "b_metrics", "http://b/m", "{}"),
        ],
      )
      manager.reconcileDiscoveredPaths([DiscoveredPath("b", "b_metrics", "http://b/m", "{}")])

      manager["a_metrics"].shouldBeNull()
      manager["b_metrics"].shouldNotBeNull()
      coVerify(exactly = 1) { grpc.unregisterPathOnProxy("a_metrics") }
    }

    "reconcile leaves an unchanged discovered path alone (no re-register)" {
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)

      val desired = [DiscoveredPath("a", "a_metrics", "http://a/m", "{}")]
      manager.reconcileDiscoveredPaths(desired)
      manager.reconcileDiscoveredPaths(desired)

      // Registered exactly once across two identical reconciles.
      coVerify(exactly = 1) { grpc.registerPathOnProxy("a_metrics", any(), any(), any()) }
    }

    // Registered again as a reclaim, the edit never takes the path from an agent that took it meanwhile, and replaces
    // an exclusive path in place: unregistering it first let an agent waiting on the path take it in between.
    "reconcile should register an edited exclusive path again in place, as a reclaim" {
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)

      manager.reconcileDiscoveredPaths([DiscoveredPath("a", "a_metrics", "http://a/v1", "{}")])
      manager.reconcileDiscoveredPaths([DiscoveredPath("a", "a_metrics", "http://a/v2", "{}")])

      manager["a_metrics"].shouldNotBeNull().url shouldBe "http://a/v2"
      coVerify(exactly = 0) { grpc.unregisterPathOnProxy(any()) }
      coVerify(exactly = 1) { grpc.registerPathOnProxy("a_metrics", any(), any(), any()) }
      coVerify(exactly = 1) { grpc.reclaimPathOnProxy("a_metrics", any(), "http://a/v2", "DISCOVERED") }
    }

    // A proxy keeps a consolidated path's labels when an agent registers it again, so the edit unregisters it first.
    // Another agent took over the path, so the proxy rejects this agent's unregister. The new URL must still be
    // applied rather than blocked forever behind the failed unregister.
    "reconcile should apply a changed URL of a consolidated path when the proxy rejects the unregister" {
      val agent = createMockAgent()
      every { agent.options.consolidated } returns true
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)
      manager.reconcileDiscoveredPaths([DiscoveredPath("a", "a_metrics", "http://a/v1", "{}")])
      coEvery { grpc.unregisterPathOnProxy("a_metrics") } throws
        RequestFailureException(
          "unregisterPathOnProxy() - Unable to remove path /a_metrics - invalid agentId: 1 -- [2]",
        )

      manager.reconcileDiscoveredPaths([DiscoveredPath("a", "a_metrics", "http://a/v2", "{}")])

      manager["a_metrics"].shouldNotBeNull().url shouldBe "http://a/v2"
      coVerify(exactly = 1) { grpc.unregisterPathOnProxy("a_metrics") }
      coVerify(exactly = 1) { grpc.reclaimPathOnProxy("a_metrics", any(), "http://a/v2", any()) }
    }

    // An edited consolidated path is off the proxy for a moment, and a path registered meanwhile could take its place
    // under the proxy's limit on an agent's paths. That refusal isn't retried, so the edited path stayed off.
    "reconcile should finish its edits before it asks for new paths" {
      runTest {
        val agent = createMockAgent()
        every { agent.options.consolidated } returns true
        val grpc = agent.grpcService
        val held = mutableSetOf<String>()
        val edited = List(20) { "edited$it" }

        suspend fun register(path: String): RegisterPathResponse {
          delay(40.milliseconds)
          if (held.size == edited.size) {
            val cause = PathRejectionCause.PATH_LIMIT_REACHED
            throw RequestFailureException.fromProxy("registerPathOnProxy", "limit", cause)
          }
          held += path
          return registerPathResponse { valid = true }
        }
        coEvery { grpc.registerPathOnProxy(any(), any(), any(), any()) } coAnswers { register(firstArg()) }
        coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } coAnswers { register(firstArg()) }
        coEvery { grpc.unregisterPathOnProxy(any()) } coAnswers {
          delay(40.milliseconds)
          held -= firstArg<String>()
          unregisterPathResponse { valid = true }
        }
        val manager = AgentPathManager(agent)
        manager.reconcileDiscoveredPaths(edited.map { DiscoveredPath(it, it, "http://a/v1", "{}") })
        held shouldBe edited.toSet()

        val added = List(20) { DiscoveredPath("new$it", "new$it", "http://a/v1", "{}") }
        manager.reconcileDiscoveredPaths(edited.map { DiscoveredPath(it, it, "http://a/v2", "{}") } + added)

        held shouldBe edited.toSet()
        manager["edited0"].shouldNotBeNull().url shouldBe "http://a/v2"
      }
    }

    "reconcile should drop a stale discovered path the proxy no longer holds" {
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)
      manager.reconcileDiscoveredPaths([DiscoveredPath("a", "a_metrics", "http://a/m", "{}")])
      coEvery { grpc.unregisterPathOnProxy("a_metrics") } throws
        RequestFailureException("unregisterPathOnProxy() - Unable to remove path /a_metrics - path not found")

      manager.reconcileDiscoveredPaths([])

      manager["a_metrics"].shouldBeNull()
    }

    // Each path reconciles on its own: one the proxy rejects must not keep the rest of the desired set from
    // registering. The desired set keeps its order, so the failing path sits between two that must still register.
    "reconcile should still register the other discovered paths when one registration fails" {
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)
      coEvery { grpc.registerPathOnProxy("b_metrics", any(), any(), any()) } throws
        RequestFailureException("registerPathOnProxy() - path /b_metrics is not authorized")

      manager.reconcileDiscoveredPaths(
        [
          DiscoveredPath("a", "a_metrics", "http://a/m", "{}"),
          DiscoveredPath("b", "b_metrics", "http://b/m", "{}"),
          DiscoveredPath("c", "c_metrics", "http://c/m", "{}"),
        ],
      )

      manager["a_metrics"].shouldNotBeNull()
      manager["b_metrics"].shouldBeNull()
      manager["c_metrics"].shouldNotBeNull()
    }

    // What the agent dashboard's activity feed shows: a path registered and unregistered, static or discovered. A
    // registerPath call the proxy refuses throws to its caller and isn't recorded; registerPaths records a refusal (see
    // "a refusal should be recorded with the proxy's reason" below).
    "registering and unregistering a path should be recorded in the activity feed, and a refused registerPath not" {
      val log = AgentActivityLog(capacity = 20)
      val agent = createMockAgent()
      every { agent.activityLog } returns log
      val manager = AgentPathManager(agent)
      coEvery { agent.grpcService.registerPathOnProxy("denied_metrics", any(), any(), any()) } throws
        RequestFailureException(
          "registerPathOnProxy() - Agent identity 'team_a' is not authorized to register path /denied_metrics",
          rejectionCause = PathRejectionCause.NOT_AUTHORIZED,
        )

      manager.registerPath("kept_metrics", "http://kept/metrics")
      runCatchingCancellable { manager.registerPath("denied_metrics", "http://denied/metrics") }
      manager.unregisterPath("kept_metrics")
      manager.reconcileDiscoveredPaths(
        [DiscoveredPath(name = "d", path = "found_metrics", url = "http://found/m", labels = "{}")],
      )

      log.snapshot().entries.map { Triple(it.kind, it.paths, it.detail) }.reversed() shouldBe
        [
          Triple(AgentActivityKind.PATH_REGISTERED, ["kept_metrics"], "static"),
          Triple(AgentActivityKind.PATH_UNREGISTERED, ["kept_metrics"], "static"),
          Triple(AgentActivityKind.PATH_REGISTERED, ["found_metrics"], "discovered"),
        ]
    }

    // The log and the activity feed show a path's first refusal; agent_path_rejections_total counts every one, by
    // the cause the proxy gave.
    "every refusal of a path should be counted by its cause" {
      val agent = createMockAgent(pathConfigsHocon = """{ name = d, path = denied_metrics, url = "http://denied/m" }""")
      val counts = CountingAgentMetrics().also { it.installOn(agent) }
      val manager = AgentPathManager(agent)
      coEvery { agent.grpcService.registerPathOnProxy("denied_metrics", any(), any(), any()) } throws
        RequestFailureException(
          "registerPathOnProxy() - Agent identity 'team_a' is not authorized to register path /denied_metrics",
          rejectionCause = PathRejectionCause.NOT_AUTHORIZED,
        )

      // Registered on each connect, so a second connect is refused again.
      repeat(2) { runCatchingCancellable { manager.registerPaths() } }

      counts.pathRejections.labelValues(agent.launchId, "not_authorized").get() shouldBe 2.0
    }

    "a refusal should be recorded with the proxy's reason" {
      val log = AgentActivityLog(capacity = 20)
      val agent = createMockAgent(pathConfigsHocon = """{ name = d, path = denied_metrics, url = "http://denied/m" }""")
      every { agent.activityLog } returns log
      val manager = AgentPathManager(agent)
      coEvery { agent.grpcService.registerPathOnProxy("denied_metrics", any(), any(), any()) } throws
        RequestFailureException(
          "registerPathOnProxy() - Agent identity 'team_a' is not authorized to register path /denied_metrics",
          rejectionCause = PathRejectionCause.NOT_AUTHORIZED,
        )

      runCatchingCancellable { manager.registerPaths() }

      log.snapshot().entries.single().apply {
        kind shouldBe AgentActivityKind.PATH_REFUSED
        paths shouldBe ["denied_metrics"]
        detail shouldContain "is not authorized to register path /denied_metrics"
      }
    }

    // Each of the proxy's reasons names its path, so grouping by reason gave every refused path a line of its own, and
    // an identity refused all its paths filled the feed on every connect.
    "refusals of several paths for one cause should be one line, and two causes two" {
      val log = AgentActivityLog(capacity = 20)
      val agent =
        createMockAgent(
          pathConfigsHocon =
            """
            { name = a, path = a_metrics, url = "http://a/m" },
            { name = b, path = b_metrics, url = "http://b/m" },
            { name = c, path = c_metrics, url = "http://c/m" }
            """,
        )
      every { agent.activityLog } returns log
      val manager = AgentPathManager(agent)
      ["a_metrics" to PathRejectionCause.NOT_AUTHORIZED, "b_metrics" to PathRejectionCause.NOT_AUTHORIZED]
        .forEach { (path, cause) ->
          coEvery { agent.grpcService.registerPathOnProxy(path, any(), any(), any()) } throws
            RequestFailureException.fromProxy("registerPathOnProxy", "not authorized to register path /$path", cause)
        }
      coEvery { agent.grpcService.registerPathOnProxy("c_metrics", any(), any(), any()) } throws
        RequestFailureException.fromProxy(
          "registerPathOnProxy",
          "path /c_metrics is served by another identity",
          PathRejectionCause.HELD_BY_ANOTHER_IDENTITY,
        )

      runCatchingCancellable { manager.registerPaths() }

      log.snapshot().entries.map { it.paths to it.count }.reversed() shouldBe
        [["a_metrics", "b_metrics"] to 2, ["c_metrics"] to 1]
    }

    // Two paths' filters failing open for different reasons are two lines, each with its reason.
    "filters letting scrapes through for different reasons should be recorded apart" {
      val log = AgentActivityLog(capacity = 20)
      val agent =
        createMockAgent(
          filtersHocon =
            """
            { path = a_metrics, metricNameAllow = [], metricNameDeny = ["go_.*"] },
            { path = b_metrics, metricNameAllow = [], metricNameDeny = ["go_.*"] }
            """,
        )
      every { agent.activityLog } returns log
      val manager = AgentPathManager(agent)

      manager.filtersByPath.getValue("a_metrics").filterBytes("up 1\n".encodeToByteArray(), "application/json")
      manager.filtersByPath.getValue("b_metrics").filterBytes("up 1\n".encodeToByteArray(), "text/html")

      log.snapshot().entries.map { it.paths to it.detail }.reversed() shouldBe
        [
          ["a_metrics"] to "a scrape's content type, application/json, was not text",
          ["b_metrics"] to "a scrape's content type, text/html, was not text",
        ]
    }

    fun rejectPath(
      grpcService: AgentGrpcService,
      path: String,
      cause: PathRejectionCause,
    ) {
      coEvery { grpcService.registerPathOnProxy(path, any(), any(), any()) } throws
        RequestFailureException("registerPathOnProxy() - proxy rejected path /$path", rejectionCause = cause)
    }

    // A manager whose proxy rejects discovered path d_metrics for cause, and accepts every other registration.
    // [clock] is what the retry backoff is measured on, so a test can advance it instead of waiting.
    fun managerRejectingDiscovered(
      cause: PathRejectionCause,
      clock: TimeSource = TimeSource.Monotonic,
      retryMaxSecs: Int? = null,
    ): Pair<AgentPathManager, AgentGrpcService> {
      val agent = createMockAgent(agentHocon = retryMaxHocon(retryMaxSecs))
      rejectPath(agent.grpcService, "d_metrics", cause)
      return AgentPathManager(agent, clock) to agent.grpcService
    }

    val dMetrics: List<DiscoveredPath> = [DiscoveredPath("d", "d_metrics", "http://d/m", "{}")]
    val editedDMetrics: List<DiscoveredPath> = [DiscoveredPath("d", "d_metrics", "http://d/v2", "{}")]

    // Retrying a rejection that can't clear would only repeat it on the proxy every reconcile.
    "reconcile should not retry a discovered path the proxy rejects for a cause that can't clear" {
      val (manager, grpc) = managerRejectingDiscovered(PathRejectionCause.NOT_AUTHORIZED)

      repeat(3) { manager.reconcileDiscoveredPaths(dMetrics) }

      manager["d_metrics"].shouldBeNull()
      coVerify(exactly = 1) { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) }
    }

    "reconcile should retry a discovered path rejected for a cause that can clear, and register it once accepted" {
      val clock = TestTimeSource()
      val (manager, grpc) = managerRejectingDiscovered(PathRejectionCause.HELD_BY_ANOTHER_IDENTITY, clock)

      // The reconcile loop polls every agent.discovery.reconcileIntervalSecs, 30s by default.
      clock.tick(3, 30.seconds) { manager.reconcileDiscoveredPaths(dMetrics) }
      coVerify(exactly = 3) { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) }

      coEvery { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) } returns registerPathResponse {
        valid = true
        pathId = 2L
      }
      // Three rejections in, the next retry waits 60s rather than coming on the very next poll.
      clock += 60.seconds
      manager.reconcileDiscoveredPaths(dMetrics)
      manager["d_metrics"].shouldNotBeNull()
    }

    // Reconciling re-registered a rejected path on every poll, so a conflict that lasted cost the proxy a round trip
    // every interval for as long as it lasted.
    "reconcile should back off a discovered path the proxy keeps rejecting" {
      val clock = TestTimeSource()
      val (manager, grpc) = managerRejectingDiscovered(PathRejectionCause.HELD_BY_ANOTHER_IDENTITY, clock)

      clock.tick(6, 30.seconds) { manager.reconcileDiscoveredPaths(dMetrics) }

      // Tried on the first three polls, then once more at 150s -- four times over six polls, not six.
      coVerify(exactly = 4) { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) }
    }

    // It waited for the next poll, 30 seconds off by default, with no agent serving the path.
    "a refused discovered path the proxy says is free should be asked for at once, as a reclaim" {
      val clock = TestTimeSource()
      val (manager, grpc) = managerRejectingDiscovered(PathRejectionCause.HELD_BY_ANOTHER_IDENTITY, clock)
      clock.tick(3, 30.seconds) { manager.reconcileDiscoveredPaths(dMetrics) }

      manager.notePathNotice(freeNotice("d_metrics"))
      manager.reclaimTakenOverPaths()

      coVerify(exactly = 1) { grpc.reclaimPathOnProxy("d_metrics", "{}", "http://d/m", "DISCOVERED") }
      manager.registeredPaths.map { it.path } shouldBe ["d_metrics"]
      // Registered, so the next poll has nothing to do.
      manager.reconcileDiscoveredPaths(dMetrics)
      coVerify(exactly = 3) { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) }
    }

    "a notice that a discovered path is free which comes before the path's first refusal should have it reclaimed" {
      val (manager, grpc) = managerRejectingDiscovered(PathRejectionCause.HELD_BY_ANOTHER_IDENTITY)
      coEvery { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) } coAnswers {
        manager.notePathNotice(freeNotice("d_metrics"))
        throw heldRefusal(cause = PathRejectionCause.HELD_BY_ANOTHER_IDENTITY)
      }
      manager.reconcileDiscoveredPaths(dMetrics)

      manager.reclaimTakenOverPaths()

      manager.registeredPaths.map { it.path } shouldBe ["d_metrics"]
      coVerify(exactly = 1) { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) }
    }

    // It never had the path, so the agent's log and activity feed have nothing to say of it as it goes.
    "a freed discovered path that leaves the discovery file before the agent gets it should be forgotten" {
      val log = AgentActivityLog(capacity = 20)
      val agent = createMockAgent()
      every { agent.activityLog } returns log
      val grpc = agent.grpcService
      rejectPath(grpc, "d_metrics", PathRejectionCause.HELD_BY_ANOTHER_IDENTITY)
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws heldRefusal()
      val manager = AgentPathManager(agent)
      manager.reconcileDiscoveredPaths(dMetrics)
      manager.notePathNotice(freeNotice("d_metrics"))
      manager.reclaimTakenOverPaths()

      manager.reconcileDiscoveredPaths([])

      manager["d_metrics"].shouldBeNull()
      manager.takenOverContexts.shouldBeEmpty()
      manager.pathFailures.shouldBeEmpty()
      log.snapshot().entries.none { it.kind == AgentActivityKind.PATH_UNREGISTERED }.shouldBeTrue()
    }

    // The agent kept it, to take back, after the pass had listed the paths to unregister, and served a path no longer
    // in the file until the next reconcile.
    "a path that has left the discovery file, freed while the reconcile unregisters others, should be ignored" {
      val (manager, grpc) = managerRejectingDiscovered(PathRejectionCause.HELD_BY_ANOTHER_IDENTITY)
      manager.reconcileDiscoveredPaths(dMetrics + DiscoveredPath("a", "a_metrics", "http://a/m", "{}"))
      coEvery { grpc.unregisterPathOnProxy("a_metrics") } answers {
        manager.notePathNotice(freeNotice("d_metrics"))
        unregisterPathResponse { valid = true }
      }

      manager.reconcileDiscoveredPaths([])
      manager.reclaimTakenOverPaths()

      manager["d_metrics"].shouldBeNull()
      manager.takenOverContexts.shouldBeEmpty()
      coVerify(exactly = 0) { grpc.reclaimPathOnProxy(any(), any(), any(), any()) }
    }

    // The proxy sends one only to an agent waiting for the path, but the path may have left the discovery file since.
    "a notice that a path the agent isn't waiting for is free should be ignored" {
      val (manager, grpc) = managerRejectingDiscovered(PathRejectionCause.NOT_AUTHORIZED)
      manager.reconcileDiscoveredPaths(dMetrics)

      manager.notePathNotice(freeNotice("d_metrics"))
      manager.notePathNotice(freeNotice("unknown_metrics"))
      manager.reconcileDiscoveredPaths(dMetrics)

      coVerify(exactly = 1) { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) }
      manager["unknown_metrics"].shouldBeNull()
    }

    // As for static paths, a cap no longer than the loop's interval -- here the 30s reconcile -- turns the backoff off.
    "a retry cap at or below the reconcile interval should retry a discovered path on every poll" {
      val clock = TestTimeSource()
      val (manager, grpc) =
        managerRejectingDiscovered(PathRejectionCause.HELD_BY_ANOTHER_IDENTITY, clock, retryMaxSecs = 30)

      clock.tick(6, 30.seconds) { manager.reconcileDiscoveredPaths(dMetrics) }

      coVerify(exactly = 6) { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) }
    }

    // A rejection is the proxy's answer, not a fault, so it is logged once and without a stack trace. A retryable one
    // that repeats is logged at DEBUG.
    "reconcile should log a discovered path's rejection once, without a stack trace" {
      for (cause in [PathRejectionCause.NOT_AUTHORIZED, PathRejectionCause.HELD_BY_ANOTHER_IDENTITY]) {
        val (manager, _) = managerRejectingDiscovered(cause)

        val warnings =
          captureLogs<AgentPathManager>(Level.WARN) {
            repeat(3) { manager.reconcileDiscoveredPaths(dMetrics) }
          }.filter { "/d_metrics" in it.formattedMessage }

        withClue(cause) {
          warnings shouldHaveSize 1
          warnings.single().throwableProxy.shouldBeNull()
        }
      }
    }

    "reconcile should try a discovered path rejected for a cause that can't clear again once its entry changes" {
      val (manager, grpc) = managerRejectingDiscovered(PathRejectionCause.NOT_AUTHORIZED)

      repeat(2) { manager.reconcileDiscoveredPaths(dMetrics) }
      manager.reconcileDiscoveredPaths(editedDMetrics)

      coVerify(exactly = 2) { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) }
    }

    // An edited entry is a different registration, so it doesn't wait out the backoff the old one earned.
    "reconcile should try a discovered path waiting out its backoff at once when its entry changes" {
      val clock = TestTimeSource()
      val (manager, grpc) = managerRejectingDiscovered(PathRejectionCause.HELD_BY_ANOTHER_IDENTITY, clock)

      // Three rejections in, the next retry waits 60s (see "reconcile should back off ...").
      clock.tick(3, 30.seconds) { manager.reconcileDiscoveredPaths(dMetrics) }
      coVerify(exactly = 3) { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) }

      clock += 30.seconds
      manager.reconcileDiscoveredPaths(dMetrics)
      coVerify(exactly = 3) { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) }

      manager.reconcileDiscoveredPaths(editedDMetrics)
      coVerify(exactly = 4) { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) }

      manager.reconcileDiscoveredPaths([DiscoveredPath("d", "d_metrics", "http://d/v2", """{"env":"prod"}""")])
      coVerify(exactly = 5) { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) }
    }

    // The path answered scrapes all along, while its page went on saying the proxy had refused it, and the same edit
    // made again wasn't tried until the agent reconnected (December 27 #24).
    "a discovery edit the proxy refused should leave no failure once it's undone, and be tried when it's made again" {
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)
      manager.reconcileDiscoveredPaths(dMetrics)
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws notAuthorized()
      manager.reconcileDiscoveredPaths(editedDMetrics)
      manager.pathFailures.keys shouldBe setOf("d_metrics")

      manager.reconcileDiscoveredPaths(dMetrics)
      manager.pathFailures.shouldBeEmpty()
      manager.registeredPaths.single().url shouldBe "http://d/m"

      manager.reconcileDiscoveredPaths(editedDMetrics)
      coVerify(exactly = 2) { grpc.reclaimPathOnProxy("d_metrics", any(), any(), any()) }
    }

    // Leaving the file and returning, or reconnecting -- which clears the path manager first -- starts afresh.
    "reconcile should retry a rejected discovered path that leaves the file and returns, or after a reconnect" {
      val (manager, grpc) = managerRejectingDiscovered(PathRejectionCause.NOT_AUTHORIZED)

      manager.reconcileDiscoveredPaths(dMetrics)
      manager.reconcileDiscoveredPaths([])
      manager.reconcileDiscoveredPaths(dMetrics)
      coVerify(exactly = 2) { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) }

      manager.clear()
      manager.reconcileDiscoveredPaths(dMetrics)
      coVerify(exactly = 3) { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) }
    }

    // Likewise for removals. A transport failure keeps its path for the next reconcile to retry, but must not stop
    // the other stale paths being removed. The map's iteration order is unspecified, so the first unregister
    // attempted is the one that fails.
    "reconcile should still remove the other stale discovered paths when one unregister fails" {
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)
      val paths = ["a_metrics", "b_metrics", "c_metrics"]
      manager.reconcileDiscoveredPaths(paths.map { DiscoveredPath(it, it, "http://$it/m", "{}") })
      val failedOnce = AtomicBoolean(false)
      coEvery { grpc.unregisterPathOnProxy(any()) } answers {
        if (failedOnce.compareAndSet(expectedValue = false, newValue = true)) throw StatusException(Status.UNAVAILABLE)
        unregisterPathResponse { valid = true }
      }

      manager.reconcileDiscoveredPaths([])

      coVerify(exactly = 3) { grpc.unregisterPathOnProxy(any()) }
      paths.count { manager[it] != null } shouldBe 1
    }

    // A deploy that renames many targets waited a round trip for each old one before it registered a new one. In
    // virtual time.
    "reconcile should unregister several stale paths at once, but not too many, and all before it registers new ones" {
      runTest {
        val agent = createMockAgent()
        val grpc = agent.grpcService
        coEvery { grpc.unregisterPathOnProxy(any()) } coAnswers {
          delay(40.milliseconds)
          unregisterPathResponse { valid = true }
        }
        val manager = AgentPathManager(agent)
        manager.reconcileDiscoveredPaths(List(50) { DiscoveredPath("old$it", "old$it", "http://a/$it", "{}") })
        coEvery { grpc.registerPathOnProxy(any(), any(), any(), any()) } coAnswers {
          manager.registeredPaths.shouldBeEmpty()
          registerPathResponse { valid = true }
        }

        // 16, 16, 16, and 2: more at once would take fewer rounds
        manager.reconcileDiscoveredPaths([DiscoveredPath("new", "new", "http://a/new", "{}")])

        currentTime shouldBe 4 * 40
        manager.registeredPaths.map { it.path } shouldBe ["new"]
      }
    }

    "reconcile skips a discovered path colliding with a static path" {
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)

      // Register a static baseline path, then try to discover the same path with a different url.
      manager.registerPath("shared", "http://static/m")
      manager.reconcileDiscoveredPaths([DiscoveredPath("shared", "shared", "http://discovered/m", "{}")])

      val context = manager["shared"].shouldNotBeNull()
      context.source shouldBe PathSource.STATIC
      context.url shouldBe "http://static/m"
      // Only the initial static registration happened; the colliding discovered entry was skipped.
      coVerify(exactly = 1) { grpc.registerPathOnProxy("shared", any(), any(), any()) }
    }

    "reconcile with an empty desired set removes all discovered but keeps static" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)

      manager.registerPath("static_path", "http://static/m")
      manager.reconcileDiscoveredPaths([DiscoveredPath("d", "disc_path", "http://d/m", "{}")])
      manager.reconcileDiscoveredPaths([])

      manager["disc_path"].shouldBeNull()
      manager["static_path"].shouldNotBeNull().source shouldBe PathSource.STATIC
    }

    "multiple paths can be registered" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)

      coEvery { agent.grpcService.registerPathOnProxy(any(), any(), any(), any()) } returns registerPathResponse {
        valid = true
        pathId = 1L
      }

      manager.registerPath("metrics", "http://localhost:$PROXY_HTTP_PORT/metrics")
      manager.registerPath("health", "http://localhost:$PROXY_HTTP_PORT/health")
      manager.registerPath("info", "http://localhost:$PROXY_HTTP_PORT/info")

      manager["metrics"].shouldNotBeNull()
      manager["health"].shouldNotBeNull()
      manager["info"].shouldNotBeNull()
    }

    // ==================== toPlainText Tests ====================

    "toPlainText should return header when no paths configured" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)

      val text = manager.toPlainText()

      text shouldContain "Agent Path Configs"
    }

    "toPlainText with configured paths should include path details" {
      val configVals = testConfigVals(
        """
        agent {
          pathConfigs = [
            {
              name = "node_exporter"
              path = "metrics"
              url = "http://localhost:9100/metrics"
              labels = "{}"
            },
            {
              name = "app_metrics"
              path = "app"
              url = "http://localhost:$PROXY_HTTP_PORT/metrics"
              labels = "{}"
            }
          ]
          filters = []
        }
        proxy { auth = [] }
        """,
      )

      val mockGrpcService = mockk<AgentGrpcService>(relaxed = true)

      val mockAgent = mockk<Agent>(relaxed = true)
      every { mockAgent.grpcService } returns mockGrpcService
      every { mockAgent.configVals } returns configVals
      every { mockAgent.isTestMode } returns true

      val manager = AgentPathManager(mockAgent)

      val text = manager.toPlainText()

      text shouldContain "Agent Path Configs"
      text shouldContain "metrics"
      text shouldContain "app"
      text.shouldNotBeEmpty()
    }

    // AgentHttpService logs "Fetching $pathContext" at DEBUG on every scrape, next to an already-redacted URL, so the
    // data class's generated toString printed the raw target URL -- userinfo and query secrets included.
    "PathContext toString should redact credentials in the target URL" {
      val context =
        AgentPathManager.PathContext(
          pathId = 1L,
          path = "metrics",
          url = "http://admin:hunter2@target:9100/metrics?token=s3cr3t",
          labels = "{}",
          source = PathSource.STATIC,
        )

      val text = context.toString()

      text shouldNotContain "hunter2"
      text shouldNotContain "s3cr3t"
      text shouldContain "target:9100/metrics"
      text shouldContain "metrics"
    }

    // December 16 #28: the same DEBUG line names a discovered path's URL and labels, the discovery file writer's text.
    "PathContext toString should show the URL and labels escaped" {
      val context =
        AgentPathManager.PathContext(
          pathId = 1L,
          path = "metrics",
          url = "http://app1.local/m\n2026-12-17 INFO forged",
          labels = """{"a":${"\n"}"x"}""",
          source = PathSource.DISCOVERED,
        )

      context.toString() shouldBe
        """PathContext(pathId=1, path=metrics, url=http://app1.local/m\n2026-12-17 INFO forged, """ +
        """labels={"a":\n"x"}, source=DISCOVERED, filter=null)"""
    }

    // December 16 #28: the agent registers a discovered entry's URL and labels as its discovery file's writer wrote
    // them, which only a blank URL keeps from being usable, and JSON takes a line break between labels as whitespace.
    // The INFO lines as the path registers and unregisters named both raw, so either could forge lines in the log.
    "a discovered path's URL and labels should be logged escaped as it registers and unregisters" {
      val agent = createMockAgent()
      every { agent.isTestMode } returns false
      val manager = AgentPathManager(agent)
      val labels = """{"a":${"\n"}"x"}"""
      val entry = DiscoveredPath("d", "ok", "http://app1.local/m\n2026-12-17 INFO forged", labels)

      val events =
        captureLogs<AgentPathManager>(Level.INFO) {
          manager.reconcileDiscoveredPaths([entry])
          manager.reconcileDiscoveredPaths([])
        }

      val lines = events.map { it.formattedMessage }
      lines.single { it.startsWith("Registered ") } shouldBe
        """Registered http://app1.local/m\n2026-12-17 INFO forged as /ok with labels {"a":\n"x"} (discovered)"""
      lines.single { it.startsWith("Unregistered ") } shouldBe
        """Unregistered /ok for http://app1.local/m\n2026-12-17 INFO forged"""
      lines.forEach { it shouldNotContain "\n" }
    }

    // Path registration logs name the target URL at INFO, so its credentials must be redacted there too.
    "path registration logs should redact credentials in the target URL" {
      val agent = createMockAgent()
      every { agent.isTestMode } returns false
      val manager = AgentPathManager(agent)
      val events =
        captureLogs<AgentPathManager> {
          manager.registerPath("metrics", "http://admin:hunter2@localhost:9100/metrics?token=s3cr3t")
          manager.unregisterPath("metrics")
        }

      val output = events.joinToString("\n") { it.formattedMessage }
      output shouldContain "http://***@localhost:9100/metrics?token=***"
      output shouldNotContain "hunter2"
      output shouldNotContain "s3cr3t"
    }

    // Each configured path is logged once when the path manager is built.
    "the startup log of configured paths should redact credentials in the target URL" {
      val configVals = testConfigVals(
        """
        agent {
          pathConfigs = [
            {
              name = "secured"
              path = "metrics"
              url = "http://admin:hunter2@localhost:9100/metrics?token=s3cr3t"
              labels = "{}"
            }
          ]
          filters = []
        }
        proxy { auth = [] }
        """,
      )
      val mockAgent = mockk<Agent>(relaxed = true)
      every { mockAgent.grpcService } returns mockk<AgentGrpcService>(relaxed = true)
      every { mockAgent.configVals } returns configVals
      every { mockAgent.isTestMode } returns true
      val events = captureLogs<AgentPathManager> { AgentPathManager(mockAgent) }

      val output = events.joinToString("\n") { it.formattedMessage }
      output shouldContain "http://***@localhost:9100/metrics?token=***"
      output shouldNotContain "hunter2"
      output shouldNotContain "s3cr3t"
    }

    // toPlainText backs the agent's debug output, so a configured URL's credentials must not appear in it.
    "toPlainText should redact credentials in configured target URLs" {
      val configVals = testConfigVals(
        """
        agent {
          pathConfigs = [
            {
              name = "secured"
              path = "metrics"
              url = "http://admin:hunter2@localhost:9100/metrics?token=s3cr3t"
              labels = "{}"
            }
          ]
          filters = []
        }
        proxy { auth = [] }
        """,
      )
      val mockAgent = mockk<Agent>(relaxed = true)
      every { mockAgent.grpcService } returns mockk<AgentGrpcService>(relaxed = true)
      every { mockAgent.configVals } returns configVals
      every { mockAgent.isTestMode } returns true

      val text = AgentPathManager(mockAgent).toPlainText()

      text shouldContain "http://***@localhost:9100/metrics?token=***"
      text shouldNotContain "hunter2"
      text shouldNotContain "s3cr3t"
    }

    "toPlainText should include URL column for configured paths" {
      val configVals = testConfigVals(
        """
        agent {
          pathConfigs = [
            {
              name = "node_exporter"
              path = "metrics"
              url = "http://localhost:9100/metrics"
              labels = "{}"
            }
          ]
          filters = []
        }
        proxy { auth = [] }
        """,
      )

      val mockGrpcService = mockk<AgentGrpcService>(relaxed = true)

      val mockAgent = mockk<Agent>(relaxed = true)
      every { mockAgent.grpcService } returns mockGrpcService
      every { mockAgent.configVals } returns configVals
      every { mockAgent.isTestMode } returns true

      val manager = AgentPathManager(mockAgent)

      val text = manager.toPlainText()

      text shouldContain "URL"
      text shouldContain "http://localhost:9100/metrics"
    }

    // registerPath holds pathMutex across the proxy RPC and the write to the local path map, so the two can't
    // disagree; concurrent registrations therefore run one at a time.
    "concurrent registerPath calls are serialized for atomicity (finding 19)" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)
      val concurrentCalls = AtomicInt(0)
      val maxConcurrent = AtomicInt(0)

      coEvery { agent.grpcService.registerPathOnProxy(any(), any(), any(), any()) } coAnswers {
        val current = concurrentCalls.incrementAndFetch()
        maxConcurrent.update { max -> maxOf(max, current) }
        delay(100.milliseconds) // Simulate slow gRPC call
        concurrentCalls.decrementAndFetch()
        registerPathResponse {
          valid = true
          pathId = firstArg<String>().hashCode().toLong()
        }
      }

      coroutineScope {
        launch { manager.registerPath("path1", "http://localhost:$PROXY_HTTP_PORT/p1") }
        launch { manager.registerPath("path2", "http://localhost:$PROXY_HTTP_PORT/p2") }
      }

      manager["path1"].shouldNotBeNull()
      manager["path2"].shouldNotBeNull()
      // finding 19: the proxy RPC and the local map write are held under pathMutex together so the local
      // map and the proxy's view can't disagree, which serializes concurrent registrations.
      maxConcurrent.load() shouldBe 1
    }

    // "/" passed pathConfigs' check for a path and a url, then normalized to "", and the require() that rejects a blank
    // path threw out of registerPaths: the paths after it never registered, and every connect failed.
    "registerPaths should skip a path of just a slash and register the rest" {
      val agent =
        createMockAgent(
          pathConfigsHocon =
            """
            { name = "root", path = "/", url = "http://localhost:9100/metrics", labels = "{}" },
            { name = "ok", path = "ok", url = "http://localhost:9200/metrics", labels = "{}" }
            """,
        )
      val grpcService = agent.grpcService
      val manager = AgentPathManager(agent)

      manager.registerPaths()

      manager["ok"].shouldNotBeNull()
      // Only "ok" reaches the proxy; the real AgentGrpcService would throw for the blank path "/" normalizes to.
      coVerify(exactly = 1) { grpcService.registerPathOnProxy(any(), any(), any(), any()) }
      coVerify(exactly = 1) { grpcService.registerPathOnProxy("ok", any(), any(), any()) }
    }

    // Two entries for one normalized path both registered, and the second's URL silently replaced the first's, here
    // and on the proxy. agent.filters already rejected the same mistake.
    "construction should reject two pathConfigs entries for the same path, naming it" {
      val agent =
        createMockAgent(
          pathConfigsHocon =
            """
            { name = "a", path = "metrics", url = "http://localhost:9100/metrics", labels = "{}" },
            { name = "b", path = "/metrics", url = "http://localhost:9200/metrics", labels = "{}" }
            """,
        )

      shouldThrow<IllegalArgumentException> { AgentPathManager(agent) }.message shouldContain "/metrics"
    }

    // November #16: the proxy refuses a path with a character no scrape's request path can carry. Refused here too, a
    // pathConfigs entry with one fails at startup, naming it, rather than being refused at every connect. So does one
    // of more than one segment, which the proxy refuses too: "//foo" lost one slash here and one at the proxy, which
    // took it as "foo", while the agent kept it as "/foo", so every scrape of it 404ed (November 26 #11). So do a dot
    // segment and an invisible formatting character, which the proxy refuses too (December 4 audit, #31).
    "construction should reject a pathConfigs entry whose path the proxy refuses, naming it" {
      val character = "can't appear in a scrape's request path"
      val refusals =
        ["app metrics", "metrics?format=x", "a#b", """a\tb""", """a\nb"""].map { it to character } +
          ["//foo", "app/metrics", "/app/metrics", "//", "a%2fb"].map { it to "one segment" } +
          ["..", "/.", "%2e%2E", "..;x"].map { it to "'.' or '..'" } +
          ["""a\u202eb"""].map { it to "invisible formatting character" }
      for ((path, reason) in refusals) {
        val agent =
          createMockAgent(
            pathConfigsHocon =
              """
              { name = "ok", path = "metrics", url = "http://localhost:9100/metrics", labels = "{}" },
              { name = "bad", path = "$path", url = "http://localhost:9200/metrics", labels = "{}" }
              """,
          )

        val message = shouldThrow<IllegalArgumentException> { AgentPathManager(agent) }.message.orEmpty()

        withClue(path) {
          message shouldContain "\"bad\""
          message shouldContain reason
          message.none { it == '\n' || it == '\t' }.shouldBeTrue()
        }
      }
    }

    "construction should accept pathConfigs paths with the characters a scrape can carry" {
      val agent =
        createMockAgent(
          pathConfigsHocon =
            """
            { name = "a", path = "/team-a.metrics~1", url = "http://localhost:9100/metrics", labels = "{}" },
            { name = "b", path = "a:b@c!d", url = "http://localhost:9200/metrics", labels = "{}" }
            """,
        )

      AgentPathManager(agent).toPlainText() shouldContain "team-a.metrics~1"
    }

    // A discovered "//metrics" was keyed as "/metrics" and registered as "metrics", so each reconcile found the path it
    // had registered stale, unregistered it, and registered it again, and it took a static "metrics" over as it did
    // (November 26 #11). A discovery source drops such an entry (DiscoveredPath.usable); one that passes it on still
    // never reaches the proxy with it.
    "reconcile should neither register nor unregister a discovered path with a second leading slash" {
      val agent =
        createMockAgent(
          pathConfigsHocon = """{ name = "static", path = "metrics", url = "$METRICS_URL", labels = "{}" }""",
          agentHocon = "discovery.enabled = true",
        )
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)
      manager.registerPaths()

      repeat(2) {
        manager.reconcileDiscoveredPaths([DiscoveredPath("d", "//metrics", "http://other/metrics", "{}")])
      }

      coVerify(exactly = 1) { grpc.registerPathOnProxy(any(), any(), any(), any()) }
      coVerify(exactly = 0) { grpc.unregisterPathOnProxy(any()) }
      manager["metrics"].shouldNotBeNull().source shouldBe PathSource.STATIC
    }

    // The proxy leaves labels it can't serve out of service discovery, so a pathConfigs entry with them is reported at
    // startup, naming it, where it can be fixed. It still registers: labels matter only to service discovery.
    "construction should warn about a pathConfigs entry whose labels service discovery will leave out" {
      val agent =
        createMockAgent(
          pathConfigsHocon =
            """
            { name = "numeric", path = "metrics", url = "http://localhost:9100/metrics", labels = "{\"a\":1}" }
            """,
        )

      val warnings = captureLogs<AgentPathManager>(Level.WARN) { AgentPathManager(agent) }.map { it.formattedMessage }

      warnings.single() shouldContain "numeric"
      warnings.single() shouldContain "label 'a' must have a string value"
    }

    "registerPaths should register all configured paths" {
      val configVals = testConfigVals(
        """
        agent {
          pathConfigs = [
            {
              name = "exporter1"
              path = "metrics1"
              url = "http://localhost:9100/metrics"
              labels = "{}"
            },
            {
              name = "exporter2"
              path = "metrics2"
              url = "http://localhost:9200/metrics"
              labels = "{}"
            }
          ]
          filters = []
        }
        proxy { auth = [] }
        """,
      )

      val mockGrpcService = mockk<AgentGrpcService>(relaxed = true)

      val mockAgent = mockk<Agent>(relaxed = true)
      every { mockAgent.grpcService } returns mockGrpcService
      every { mockAgent.configVals } returns configVals
      every { mockAgent.isTestMode } returns true
      every { mockAgent.agentId } returns "test-agent"

      coEvery { mockGrpcService.registerPathOnProxy(any(), any(), any(), any()) } returns registerPathResponse {
        valid = true
        pathId = 1L
      }

      val manager = AgentPathManager(mockAgent)
      manager.registerPaths()

      coVerify { mockGrpcService.registerPathOnProxy("metrics1", "{}", any(), any()) }
      coVerify { mockGrpcService.registerPathOnProxy("metrics2", "{}", any(), any()) }

      manager["metrics1"].shouldNotBeNull()
      manager["metrics2"].shouldNotBeNull()
    }

    // A mock agent with a static pathConfigs entry for each of [paths].
    fun agentWithStaticPaths(
      vararg paths: String,
      agentHocon: String = "",
    ): Pair<Agent, AgentGrpcService> {
      val pathConfigsHocon =
        paths.joinToString(",\n") { path ->
          """{ name = "$path", path = "$path", url = "http://localhost:9100/$path", labels = "{}" }"""
        }
      val agent = createMockAgent(pathConfigsHocon = pathConfigsHocon, agentHocon = agentHocon)
      every { agent.agentId } returns "test-agent"
      return agent to agent.grpcService
    }

    // A blank entry in static pathConfigs is dropped at load: registerPaths does not catch the require(), so letting
    // it through would fail the connect attempt and reconnect-loop the agent over one config typo.
    "a blank static pathConfigs entry should be dropped, and the rest still register" {
      val (mockAgent, mockGrpcService) = agentWithStaticPaths("   ", "metrics2")
      val manager = AgentPathManager(mockAgent)

      manager.registerPaths()

      manager["metrics2"].shouldNotBeNull()
      coVerify(exactly = 1) { mockGrpcService.registerPathOnProxy(any(), any(), any(), any()) }
    }

    // Reconcile runs every reconcileIntervalSecs, and each one re-found the same collision or duplicate in the file and
    // warned again: about 2,880 WARN lines a day per problem at the default 30s interval.
    fun reconcileWarnings(
      manager: AgentPathManager,
      vararg desiredPerReconcile: List<DiscoveredPath>,
    ): suspend () -> List<String> =
      {
        captureLogs<AgentPathManager>(Level.WARN) {
          desiredPerReconcile.forEach { manager.reconcileDiscoveredPaths(it) }
        }.map { it.formattedMessage }
      }

    "a discovered path colliding with a static path should be warned about once" {
      val (agent, _) = agentWithStaticPaths("metrics")
      val manager = AgentPathManager(agent)
      val colliding = [DiscoveredPath("d", "metrics", "http://d/m", "{}")]

      val warnings = reconcileWarnings(manager, colliding, colliding, colliding)()

      warnings.filter { "collide" in it } shouldHaveSize 1
    }

    "a duplicate discovered path should be warned about once" {
      val manager = AgentPathManager(createMockAgent())
      val duplicated =
        [DiscoveredPath("a", "d_metrics", "http://a/m", "{}"), DiscoveredPath("b", "d_metrics", "http://b/m", "{}")]

      val warnings = reconcileWarnings(manager, duplicated, duplicated, duplicated)()

      warnings.filter { "Duplicate" in it } shouldHaveSize 1
    }

    // The warning names every current collision, so a new one is news -- and so is the file changing back after a fix.
    "a change in the discovered paths that collide should be warned about again" {
      val (agent, _) = agentWithStaticPaths("metrics", "health")
      val manager = AgentPathManager(agent)
      val one = [DiscoveredPath("d", "metrics", "http://d/m", "{}")]
      val two = one + DiscoveredPath("e", "health", "http://e/h", "{}")

      val warnings = reconcileWarnings(manager, one, one, two, two)()

      warnings.filter { "collide" in it } shouldHaveSize 2
      warnings.last { "collide" in it } shouldContain "/health"
    }

    // A reconnect clears the path manager, so the agent reports its discovery problems afresh on the new connection.
    "a collision should be warned about again after a reconnect" {
      val (agent, _) = agentWithStaticPaths("metrics")
      val manager = AgentPathManager(agent)
      val colliding = [DiscoveredPath("d", "metrics", "http://d/m", "{}")]

      reconcileWarnings(manager, colliding)()
      manager.clear()
      val warnings = reconcileWarnings(manager, colliding)()

      warnings.filter { "collide" in it } shouldHaveSize 1
    }

    // A proxy rejects a single path (valid=false, surfaced as RequestFailureException) when, for example,
    // the agent's identity isn't authorized for it. That rejection must not abort registration of the
    // agent's other paths -- previously it ended the whole connection and the agent reconnected forever
    // with every path down.
    "registerPaths should register the remaining paths when the proxy rejects one" {
      val (mockAgent, mockGrpcService) = agentWithStaticPaths("metrics1", "metrics2", "metrics3")
      coEvery { mockGrpcService.registerPathOnProxy("metrics2", any(), any(), any()) } throws
        RequestFailureException("registerPathOnProxy() - path /metrics2 not authorized")

      val manager = AgentPathManager(mockAgent)
      manager.registerPaths()

      manager["metrics1"].shouldNotBeNull()
      manager["metrics2"].shouldBeNull()
      manager["metrics3"].shouldNotBeNull()
    }

    // Static paths metrics1 and metrics2, where the proxy accepts metrics1 and rejects metrics2 -- by default because a
    // live agent of another identity serves it, a rejection that clears while the agent stays connected.
    fun managerRejectingMetrics2(
      cause: PathRejectionCause = PathRejectionCause.HELD_BY_ANOTHER_IDENTITY,
      clock: TimeSource = TimeSource.Monotonic,
      retryMaxSecs: Int? = null,
    ): Pair<AgentPathManager, AgentGrpcService> {
      val (mockAgent, mockGrpcService) =
        agentWithStaticPaths("metrics1", "metrics2", agentHocon = retryMaxHocon(retryMaxSecs))
      rejectPath(mockGrpcService, "metrics2", cause)
      return AgentPathManager(mockAgent, clock) to mockGrpcService
    }

    fun acceptMetrics2(grpcService: AgentGrpcService) {
      coEvery { grpcService.registerPathOnProxy("metrics2", any(), any(), any()) } returns registerPathResponse {
        valid = true
        pathId = 2L
      }
    }

    "registerPaths should remember a rejected static path until a later registerPaths registers it" {
      val (manager, grpcService) = managerRejectingMetrics2()
      manager.registerPaths()
      manager.hasRejectedStaticPaths.shouldBeTrue()

      acceptMetrics2(grpcService)
      manager.registerPaths()
      manager.hasRejectedStaticPaths.shouldBeFalse()
    }

    "retryRejectedStaticPaths should register a rejected static path once the proxy accepts it" {
      val (manager, grpcService) = managerRejectingMetrics2()
      manager.registerPaths()

      acceptMetrics2(grpcService)
      manager.retryRejectedStaticPaths()

      manager["metrics2"].shouldNotBeNull()
      manager.hasRejectedStaticPaths.shouldBeFalse()
    }

    // The connection's retry task ticked for the rest of the connection once a static path was rejected at connect,
    // even after every one had registered. Only registerPaths adds to the set, and it runs only at connect.
    "retryRejectedStaticPathsWhile should return once every rejected static path registers" {
      val (manager, grpcService) = managerRejectingMetrics2()
      manager.registerPaths()
      acceptMetrics2(grpcService)

      withTimeout(2.seconds) { manager.retryRejectedStaticPathsWhile(1.milliseconds) { true } }

      manager["metrics2"].shouldNotBeNull()
    }

    // With the backoff off (a cap at or below rejectedPathRetrySecs), every pass is due, so the loop's passes are real
    // retries. With the backoff on, only the first would reach the proxy, so counting passes proved nothing. Each pass
    // advances the clock by the 10s interval the real loop waits, which the test's 1ms delay stands in for.
    "retryRejectedStaticPathsWhile should keep retrying while a static path is still rejected" {
      val clock = TestTimeSource()
      val (manager, grpcService) = managerRejectingMetrics2(clock = clock, retryMaxSecs = 1)
      manager.registerPaths()
      var checks = 0

      manager.retryRejectedStaticPathsWhile(1.milliseconds) {
        clock += 10.seconds
        ++checks <= 3
      }

      // The connect-time registration, then one retry on each of the three passes.
      coVerify(exactly = 4) { grpcService.registerPathOnProxy("metrics2", any(), any(), any()) }
      manager.hasRejectedStaticPaths.shouldBeTrue()
    }

    // Registered as before, a freed path was taken from an agent of the same identity that got it first, as when the
    // proxy told several agents at once that it was free. The proxy takes a reclaim only while no other agent has it.
    "a refused static path the proxy says is free should be asked for at once, as a reclaim" {
      val clock = TestTimeSource()
      val (manager, grpcService) = managerRejectingMetrics2(clock = clock)
      manager.registerPaths()
      // Refused at connect and twice since, which leaves the next try 20 seconds off.
      clock.tick(2, 10.seconds) { manager.retryRejectedStaticPaths() }

      manager.notePathNotice(freeNotice("metrics2"))
      // The path is the reclaim task's now, and the connection still has it to wait for.
      manager.hasRejectedStaticPaths.shouldBeFalse()
      manager.servesNoStaticPath().shouldBeFalse()
      manager.retryRejectedStaticPaths()
      manager.reclaimTakenOverPaths()

      coVerify(exactly = 1) {
        grpcService.reclaimPathOnProxy("metrics2", "{}", "http://localhost:9100/metrics2", "STATIC")
      }
      coVerify(exactly = 3) { grpcService.registerPathOnProxy("metrics2", any(), any(), any()) }
      manager.registeredPaths.map { it.path } shouldContainExactlyInAnyOrder ["metrics1", "metrics2"]
      manager.pathFailures.shouldBeEmpty()
    }

    // The agent leaves the path to the other, and is told when it's free again.
    "a freed path another agent got first should be left to it, and shown as the other's" {
      val clock = TestTimeSource()
      val (manager, grpcService) = managerRejectingMetrics2(PathRejectionCause.CONSOLIDATION_MISMATCH, clock)
      manager.registerPaths()
      coEvery { grpcService.reclaimPathOnProxy("metrics2", any(), any(), any()) } throws
        heldRefusal("Path /metrics2 is served by agentId 7 (agent-b), of another launch")

      manager.notePathNotice(freeNotice("metrics2"))
      clock.tick(times = 4, step = 10.seconds) {
        manager.reclaimTakenOverPaths()
        manager.retryRejectedStaticPaths()
      }

      // Tried at once, then 10 and 20 seconds after each refusal, and never but as a reclaim.
      coVerify(exactly = 3) { grpcService.reclaimPathOnProxy("metrics2", any(), any(), any()) }
      coVerify(exactly = 1) { grpcService.registerPathOnProxy("metrics2", any(), any(), any()) }
      manager.takenOverContexts.map { it.path } shouldBe ["metrics2"]
      manager.pathFailures.getValue("metrics2").apply {
        takenOver.shouldBeTrue()
        reason.message shouldContain "agent-b"
      }

      // The other agent still has it, though the next try never reached the proxy to be told so.
      coEvery { grpcService.reclaimPathOnProxy("metrics2", any(), any(), any()) } throws
        StatusException(Status.UNAVAILABLE)
      clock.tick(times = 1, step = 1.minutes) { manager.reclaimTakenOverPaths() }
      coVerify(exactly = 4) { grpcService.reclaimPathOnProxy("metrics2", any(), any(), any()) }
      manager.pathFailures.getValue("metrics2").reason.message shouldNotContain "has left"
    }

    // The pass has a list of the paths it started with. Registered as before, the path would be asked for twice, and
    // taken from an agent that had just taken it over.
    "a retry pass should leave alone a path that was freed and reclaimed after it began" {
      val (agent, grpcService) = agentWithStaticPaths("metrics1", "metrics2")
      listOf("metrics1", "metrics2").forEach {
        rejectPath(grpcService, it, PathRejectionCause.HELD_BY_ANOTHER_IDENTITY)
      }
      val manager = AgentPathManager(agent)
      manager.registerPaths()
      val retried = mutableListOf<String>()

      coroutineScope {
        // The pass takes its paths in no set order, so the one freed is whichever it didn't try first.
        coEvery { grpcService.registerPathOnProxy(any(), any(), any(), any()) } coAnswers {
          retried += firstArg<String>()
          if (retried.size == 1) {
            manager.notePathNotice(freeNotice(if (retried.single() == "metrics1") "metrics2" else "metrics1"))
            // Waits for the pass's lock, so it goes next, before the pass's second path.
            launch(start = CoroutineStart.UNDISPATCHED) { manager.reclaimTakenOverPaths() }
          }
          throw heldRefusal(cause = PathRejectionCause.HELD_BY_ANOTHER_IDENTITY)
        }
        manager.retryRejectedStaticPaths()
      }

      manager.registeredPaths shouldHaveSize 1
      retried shouldHaveSize 1
    }

    // The proxy says only once that a path is free, so if the try that follows fails, the next mustn't wait as long as
    // one for a path still held.
    "a freed path whose reclaim fails should be asked for again after the first wait" {
      val clock = TestTimeSource()
      val (manager, grpcService) = managerRejectingMetrics2(clock = clock)
      manager.registerPaths()
      clock.tick(2, 10.seconds) { manager.retryRejectedStaticPaths() }
      coEvery { grpcService.reclaimPathOnProxy("metrics2", any(), any(), any()) } throws
        StatusException(Status.UNAVAILABLE)
      manager.notePathNotice(freeNotice("metrics2"))
      manager.reclaimTakenOverPaths()
      coEvery { grpcService.reclaimPathOnProxy(any(), any(), any(), any()) } returns
        registerPathResponse { valid = true }

      clock.tick(1, 8.seconds) { manager.reclaimTakenOverPaths() }
      manager.takenOverContexts.map { it.path } shouldBe ["metrics2"]
      clock.tick(1, 2.seconds) { manager.reclaimTakenOverPaths() }

      manager.takenOverContexts.shouldBeEmpty()
      manager["metrics2"].shouldNotBeNull()
    }

    // Registered as before on the new connection, it would be taken from an agent that got it meanwhile.
    "a freed path the agent hasn't got yet should still be reclaimed after a reconnect" {
      val (manager, grpcService) = managerRejectingMetrics2()
      manager.registerPaths()
      manager.notePathNotice(freeNotice("metrics2"))

      manager.clear()
      manager.registerPaths()
      manager.reclaimTakenOverPaths()

      coVerify(exactly = 1) { grpcService.registerPathOnProxy("metrics2", any(), any(), any()) }
      coVerify(exactly = 1) { grpcService.reclaimPathOnProxy("metrics2", any(), any(), any()) }
      manager["metrics2"].shouldNotBeNull()
    }

    // "Took back" is for a path the agent had.
    "a freed path's registration should be logged as one the proxy had rejected, not as taken back" {
      val (manager, grpcService) = managerRejectingMetrics2()
      manager.registerPaths()

      val lines =
        captureLogs<AgentPathManager>(Level.INFO) {
          manager.notePathNotice(freeNotice("metrics2"))
          manager.reclaimTakenOverPaths()
        }.map { it.formattedMessage }

      lines shouldContain "No agent serves path /metrics2 any more; registering it"
      lines shouldContain "Registered static path /metrics2 after the proxy had rejected it"
      lines.none { "back" in it }.shouldBeTrue()
    }

    // The path is refused at connect, and its next try fails before the proxy can answer.
    "a notice that a static path is free which comes before its next try fails should have it reclaimed" {
      val (manager, grpcService) = managerRejectingMetrics2()
      manager.registerPaths()
      coEvery { grpcService.registerPathOnProxy("metrics2", any(), any(), any()) } coAnswers {
        manager.notePathNotice(freeNotice("metrics2"))
        throw StatusException(Status.UNAVAILABLE)
      }

      manager.retryRejectedStaticPaths()

      manager.hasRejectedStaticPaths.shouldBeFalse()
      manager.takenOverContexts.map { it.path } shouldBe ["metrics2"]
      manager.reclaimTakenOverPaths()
      manager.takenOverContexts.shouldBeEmpty()
      manager["metrics2"].shouldNotBeNull()
    }

    // The notice and the answer come on different streams, so the notice can come first, even of a path's first
    // refusal. The path is reclaimed all the same, and not retried as one the proxy refused.
    "a notice that a static path is free which comes before its refusal at connect should have it reclaimed" {
      val (manager, grpcService) = managerRejectingMetrics2()
      coEvery { grpcService.registerPathOnProxy("metrics2", any(), any(), any()) } coAnswers {
        manager.notePathNotice(freeNotice("metrics2"))
        throw heldRefusal(cause = PathRejectionCause.HELD_BY_ANOTHER_IDENTITY)
      }

      manager.registerPaths()

      manager.hasRejectedStaticPaths.shouldBeFalse()
      manager.takenOverContexts.map { it.path } shouldBe ["metrics2"]
    }

    "the reclaim loop should ask for a refused path as soon as it's told that it's free" {
      val (manager, grpcService) = managerRejectingMetrics2()
      manager.registerPaths()

      coroutineScope {
        // Undispatched, so the loop sleeps, with nothing taken over, before the notice comes.
        val loop = launch(start = CoroutineStart.UNDISPATCHED) { manager.reclaimTakenOverPathsWhile { true } }
        manager.notePathNotice(freeNotice("metrics2"))
        eventually(5.seconds) { manager.registeredPaths.map { it.path } shouldContain "metrics2" }
        loop.cancelAndJoin()
      }
    }

    "retryRejectedStaticPaths should keep a path the proxy still rejects" {
      val (manager, _) = managerRejectingMetrics2()
      manager.registerPaths()

      manager.retryRejectedStaticPaths()

      manager["metrics2"].shouldBeNull()
      manager.hasRejectedStaticPaths.shouldBeTrue()
    }

    // Rejects metrics2 at connect, then runs ten ticks of the static retry loop, which runs every
    // agent.internal.rejectedPathRetrySecs (10s by default), with the backoff capped at [retryMaxSecs].
    suspend fun retriedOverTenTicks(retryMaxSecs: Int? = null): Pair<AgentPathManager, AgentGrpcService> {
      val clock = TestTimeSource()
      val (manager, grpcService) = managerRejectingMetrics2(clock = clock, retryMaxSecs = retryMaxSecs)
      manager.registerPaths()
      clock.tick(10, 10.seconds) { manager.retryRejectedStaticPaths() }
      return manager to grpcService
    }

    // A conflict that lasts used to cost the proxy a round trip for the path on every tick of the retry loop, for the
    // life of the connection. The first retry still comes one interval later; each further rejection doubles the wait.
    "retryRejectedStaticPaths should back off while the proxy keeps rejecting a static path" {
      val (manager, grpcService) = retriedOverTenTicks()

      // The connect attempt, then retries at 10s, 20s, 40s and 80s -- five round trips over ten ticks, not eleven.
      coVerify(exactly = 5) { grpcService.registerPathOnProxy("metrics2", any(), any(), any()) }
      manager.hasRejectedStaticPaths.shouldBeTrue()
    }

    // Doubling has to stop somewhere, or a conflict lasting a day would leave the path unregistered for hours after
    // it cleared.
    "a static path's retry wait should stop doubling at the cap" {
      val clock = TestTimeSource()
      val (manager, grpcService) = managerRejectingMetrics2(clock = clock)
      manager.registerPaths()

      // Well past the point where the doubling reaches the cap.
      clock.tick(20, 5.minutes) { manager.retryRejectedStaticPaths() }

      // Once the wait is capped every tick this long is due, so all twenty retry, plus the connect attempt.
      coVerify(exactly = 21) { grpcService.registerPathOnProxy("metrics2", any(), any(), any()) }
    }

    "a static path's retry wait should stop doubling at agent.internal.rejectedPathRetryMaxSecs" {
      val (_, grpcService) = retriedOverTenTicks(retryMaxSecs = 20)

      // The connect attempt, then retries at 10s and 20s, and every 20s once the wait reaches the cap: seven round
      // trips over ten ticks, where the default cap allows five.
      coVerify(exactly = 7) { grpcService.registerPathOnProxy("metrics2", any(), any(), any()) }
    }

    "a retry cap at or below the retry interval should retry a static path on every tick" {
      val (_, grpcService) = retriedOverTenTicks(retryMaxSecs = 10)

      coVerify(exactly = 11) { grpcService.registerPathOnProxy("metrics2", any(), any(), any()) }
    }

    // The "Retry backoff is off" lines an AgentPathManager built on [agent] logs.
    fun backoffOffLogs(agent: Agent): List<String> =
      captureLogs<AgentPathManager>(Level.INFO) { AgentPathManager(agent) }
        .map { it.formattedMessage }
        .filter { it.startsWith("Retry backoff is off") }

    // A cap at or below a loop's interval turns that loop's backoff off, which nothing else would show.
    "a retry cap at or below rejectedPathRetrySecs should log that the static backoff is off" {
      val (agent, _) = agentWithStaticPaths("metrics1", agentHocon = retryMaxHocon(10))
      backoffOffLogs(agent).single() shouldContain "static"
    }

    "a retry cap at or below the reconcile interval should log that the discovered backoff is off" {
      val agent = createMockAgent(agentHocon = "discovery.enabled = true\n${retryMaxHocon(30)}")
      // No static paths, and the cap is above their 10s interval anyway, so only the discovered backoff is off.
      backoffOffLogs(agent).single() shouldContain "discovered"
    }

    "the default retry cap should not log that a backoff is off" {
      val (agent, _) = agentWithStaticPaths("metrics1", agentHocon = "discovery.enabled = true")
      backoffOffLogs(agent).shouldBeEmpty()
    }

    // What an AgentPathManager for an agent with [options] warns of.
    fun startupWarnings(options: AgentOptions): List<String> {
      val agent = mockk<Agent>(relaxed = true)
      every { agent.options } returns options
      every { agent.configVals } returns options.configVals
      return captureLogs<AgentPathManager> { AgentPathManager(agent) }
        .filter { it.level == Level.WARN }
        .map { it.formattedMessage }
    }

    // Such an agent connects, and its log said only that, while every path answered 404
    "an agent with nothing to serve should say so, and where to look" {
      val target = """{ name = app, path = app_metrics, url = "http://localhost:$PROXY_HTTP_PORT/metrics" }"""
      val withNothing =
        mapOf(
          "settings outside agent" to agentOptionsFromConfig("pathConfigs = [$target]"),
          "a mistyped agent" to agentOptionsFromConfig("agents { pathConfigs = [$target] }"),
          "no paths" to agentOptionsFromConfig("agent { pathConfigs = [] }"),
          "embedded, with no path" to embeddedAgent { proxy("localhost") }.agentOptions(),
        )
      withNothing.forEach { (case, options) ->
        withClue(case) {
          startupWarnings(options).single().also {
            it shouldContain "The agent has nothing to serve"
            it shouldContain "under pathConfigs, inside agent { }"
          }
        }
      }
    }

    "an agent with anything to serve, now or once discovery finds it, should warn of nothing" {
      val withSomething =
        mapOf(
          "a path" to embeddedAgent { proxy("localhost").path("app", "http://localhost/metrics") }.agentOptions(),
          "a source" to embeddedAgent { proxy("localhost").source("app", PrometheusRegistry()) }.agentOptions(),
          "its metrics" to agentOptionsFromConfig("agent.metrics.proxyPath = agent_metrics"),
          "discovery, with no file yet" to
            agentOptionsFromConfig("""agent.discovery { enabled = true, file.path = "/nonexistent/targets.conf" }"""),
        )
      withSomething.forEach { (case, options) -> withClue(case) { startupWarnings(options).shouldBeEmpty() } }
    }

    // The wait belongs in the log: an operator reading a repeated rejection needs to know it is still coming back.
    "a repeated static rejection should log when the path will be retried" {
      val clock = TestTimeSource()
      val (manager, _) = managerRejectingMetrics2(clock = clock)

      val events =
        captureLogs<AgentPathManager>(Level.DEBUG) {
          manager.registerPaths()
          clock.tick(2, 10.seconds) { manager.retryRejectedStaticPaths() }
        }.filter { "/metrics2" in it.formattedMessage }

      // The first rejection is retried on the next tick, so it promises no particular wait; the repeat names one.
      events.first().formattedMessage shouldContain "retrying:"
      events.any { "retrying in 10s" in it.formattedMessage }.shouldBeTrue()
    }

    // Unlike registerPaths at connect, a retry isolates a transport failure: the connection's other tasks already end
    // the connection when it is really gone.
    "retryRejectedStaticPaths should keep the path, not throw, on a transport failure" {
      val (manager, grpcService) = managerRejectingMetrics2()
      manager.registerPaths()

      coEvery { grpcService.registerPathOnProxy("metrics2", any(), any(), any()) } throws
        StatusException(Status.UNAVAILABLE)
      manager.retryRejectedStaticPaths()

      manager["metrics2"].shouldBeNull()
      manager.hasRejectedStaticPaths.shouldBeTrue()
    }

    // Each path's call was isolated, JVM Errors included, so an agent out of heap or stack in one path's registration
    // logged a failed path and ran on, in the state the Error left it in (November #7). An Error now propagates, from
    // each of the four isolated calls, to fail the connection and stop the agent.
    "a JVM Error retrying a rejected static path should propagate" {
      val (manager, grpcService) = managerRejectingMetrics2()
      manager.registerPaths()
      coEvery { grpcService.registerPathOnProxy("metrics2", any(), any(), any()) } throws OutOfMemoryError("test")

      shouldThrow<OutOfMemoryError> { manager.retryRejectedStaticPaths() }
    }

    "a JVM Error registering a discovered path should propagate from the reconcile" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)
      coEvery { agent.grpcService.registerPathOnProxy(any(), any(), any(), any()) } throws StackOverflowError("test")

      shouldThrow<StackOverflowError> {
        manager.reconcileDiscoveredPaths([DiscoveredPath("a", "a_metrics", "http://a/m", "{}")])
      }
    }

    "a JVM Error unregistering a stale discovered path should propagate from the reconcile" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)
      manager.reconcileDiscoveredPaths([DiscoveredPath("a", "a_metrics", "http://a/m", "{}")])
      coEvery { agent.grpcService.unregisterPathOnProxy(any()) } throws OutOfMemoryError("test")

      shouldThrow<OutOfMemoryError> { manager.reconcileDiscoveredPaths([]) }
    }

    "a JVM Error reclaiming a taken-over path should propagate" {
      val clock = TestTimeSource()
      val agent = createMockAgent()
      val manager = AgentPathManager(agent, clock)
      manager.registerPath("metrics", METRICS_URL)
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
      coEvery { agent.grpcService.reclaimPathOnProxy(any(), any(), any(), any()) } throws OutOfMemoryError("test")
      clock += 10.seconds

      shouldThrow<OutOfMemoryError> { manager.reclaimTakenOverPaths() }
    }

    // A retry that kept timing out logged a WARN with its stack trace on every tick, since nothing compared it with the
    // last failure, and a deadline's description carries its elapsed time anyway (November #42). A failure with a gRPC
    // status is compared by its code, as #39 does for a discovered path; the full description is still logged.
    "a static path's retries failing with DEADLINE_EXCEEDED should log one WARN, then DEBUG" {
      val clock = TestTimeSource()
      val (manager, grpcService) = managerRejectingMetrics2(clock = clock)
      manager.registerPaths()
      coEvery { grpcService.registerPathOnProxy("metrics2", any(), any(), any()) } throws
        deadlineExceeded("29.999954000") andThenThrows deadlineExceeded("29.999961000") andThenThrows
        StatusException(Status.UNAVAILABLE.withDescription("io exception"))

      // Each tick is past the cap, so every retry is due whatever the backoff.
      val events =
        captureLogs<AgentPathManager>(Level.DEBUG) {
          clock.tick(3, 5.minutes) { manager.retryRejectedStaticPaths() }
        }.filter { "/metrics2" in it.formattedMessage }

      // A change of status code is still a change.
      events.map { it.level } shouldBe [Level.WARN, Level.DEBUG, Level.WARN]
      events[0].throwableProxy.shouldNotBeNull().message shouldContain "after 29.999954000s"
      events[1].formattedMessage shouldContain "after 29.999961000s"
      // The failed retry is backed off (see below), so the log says when the next one comes.
      events[0].formattedMessage shouldContain "retrying in 10s"
    }

    // A failed retry is backed off as a rejection is (November #42). It wasn't, so while a transport failure lasted the
    // path was retried on every tick, each time-out holding the retry loop for a whole unary deadline.
    "retryRejectedStaticPaths should back off a static path whose retries keep failing in transport" {
      val clock = TestTimeSource()
      val (manager, grpcService) = managerRejectingMetrics2(clock = clock)
      manager.registerPaths()
      coEvery { grpcService.registerPathOnProxy("metrics2", any(), any(), any()) } throws
        deadlineExceeded("30.000012000")

      clock.tick(10, 10.seconds) { manager.retryRejectedStaticPaths() }

      // As for a rejection: the connect attempt, then retries at 10s, 20s, 40s and 80s.
      coVerify(exactly = 5) { grpcService.registerPathOnProxy("metrics2", any(), any(), any()) }
      manager.hasRejectedStaticPaths.shouldBeTrue()
    }

    // A transport failure on one call needn't mean the connection is gone, so the path stays for retrying, rather than
    // waiting for a reconnect that may not come (November #42).
    "a static path whose retries failed in transport should register once the proxy accepts it" {
      val clock = TestTimeSource()
      val (manager, grpcService) = managerRejectingMetrics2(clock = clock)
      manager.registerPaths()
      coEvery { grpcService.registerPathOnProxy("metrics2", any(), any(), any()) } throws
        deadlineExceeded("30.000012000")
      clock.tick(3, 10.seconds) { manager.retryRejectedStaticPaths() }

      acceptMetrics2(grpcService)
      clock.tick(1, 5.minutes) { manager.retryRejectedStaticPaths() }

      manager["metrics2"].shouldNotBeNull()
      manager.hasRejectedStaticPaths.shouldBeFalse()
    }

    // The proxy answering ends a transport failure, so one that comes back is news again.
    "a static path's transport failure should be warned about again after the proxy answers in between" {
      val clock = TestTimeSource()
      val (manager, grpcService) = managerRejectingMetrics2(clock = clock)
      manager.registerPaths()
      val held =
        RequestFailureException(
          "registerPathOnProxy() - proxy rejected path /metrics2",
          rejectionCause = PathRejectionCause.HELD_BY_ANOTHER_IDENTITY,
        )
      coEvery { grpcService.registerPathOnProxy("metrics2", any(), any(), any()) } throws
        deadlineExceeded("29.999954000") andThenThrows held andThenThrows deadlineExceeded("29.999961000")

      val events =
        captureLogs<AgentPathManager>(Level.DEBUG) {
          clock.tick(3, 5.minutes) { manager.retryRejectedStaticPaths() }
        }.filter { "/metrics2" in it.formattedMessage }

      // The rejection in between is a repeat of the one at connect, so it is logged at DEBUG.
      events.map { it.level } shouldBe [Level.WARN, Level.DEBUG, Level.WARN]
      events[2].throwableProxy.shouldNotBeNull()
    }

    // Only a rejection by a live agent holding the path, or filling it, or by a full path budget, clears while the
    // agent stays connected. No other cause does, including none (a proxy predating the field) and one this agent
    // doesn't recognize.
    "registerPaths should keep a rejected static path for retrying only for a cause that can clear" {
      val clearing: Set<PathRejectionCause> =
        [
          PathRejectionCause.HELD_BY_ANOTHER_IDENTITY,
          PathRejectionCause.CONSOLIDATION_MISMATCH,
          PathRejectionCause.HELD_BY_ANOTHER_AGENT,
          PathRejectionCause.PATH_FULL,
          PathRejectionCause.PATH_BUDGET_FULL,
        ]
      for (cause in PathRejectionCause.entries) {
        val (manager, _) = managerRejectingMetrics2(cause)
        manager.registerPaths()
        withClue(cause) { manager.hasRejectedStaticPaths shouldBe (cause in clearing) }
      }
    }

    // Retrying a rejection that can't clear would only repeat it on the proxy every interval.
    "registerPaths should try and log once a static path rejected for a cause that can't clear" {
      val (manager, grpcService) = managerRejectingMetrics2(PathRejectionCause.NOT_AUTHORIZED)

      val warnings =
        captureLogs<AgentPathManager>(Level.WARN) {
          manager.registerPaths()
          repeat(3) { manager.retryRejectedStaticPaths() }
        }.filter { "/metrics2" in it.formattedMessage }

      manager.hasRejectedStaticPaths.shouldBeFalse()
      coVerify(exactly = 1) { grpcService.registerPathOnProxy("metrics2", any(), any(), any()) }
      warnings shouldHaveSize 1
    }

    "retryRejectedStaticPaths should stop retrying a path once the proxy rejects it for a cause that can't clear" {
      val (manager, grpcService) = managerRejectingMetrics2()
      manager.registerPaths()

      rejectPath(grpcService, "metrics2", PathRejectionCause.NOT_AUTHORIZED)
      manager.retryRejectedStaticPaths()
      manager.hasRejectedStaticPaths.shouldBeFalse()

      manager.retryRejectedStaticPaths()
      coVerify(exactly = 2) { grpcService.registerPathOnProxy("metrics2", any(), any(), any()) }
    }

    // A transport failure repeats every reconcile while it lasts. The first is worth a stack trace; the same failure
    // on every poll is not, which is the rule rejections already follow.
    "reconcile should log a repeating non-rejection failure in full once, then at DEBUG" {
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)
      coEvery { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) } throws
        StatusException(Status.UNAVAILABLE)

      val events =
        captureLogs<AgentPathManager>(Level.DEBUG) {
          repeat(3) { manager.reconcileDiscoveredPaths(dMetrics) }
        }.filter { "d_metrics" in it.formattedMessage }

      events.count { it.level == Level.WARN } shouldBe 1
      events.single { it.level == Level.WARN }.throwableProxy.shouldNotBeNull()
      events.count { it.level == Level.DEBUG } shouldBe 2
      // Still retried: the failure may clear, unlike a rejection whose cause cannot.
      coVerify(exactly = 3) { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) }
    }

    // gRPC's DEADLINE_EXCEEDED description carries the time the call took, so a registration that kept timing out
    // failed with a new message on every reconcile, and each logged a WARN with its stack trace (November #39). A
    // failure with a gRPC status is compared by its code; the full description is still logged.
    "reconcile should log one WARN for registrations failing with DEADLINE_EXCEEDED that differ only in elapsed time" {
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)
      coEvery { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) } throws
        deadlineExceeded("29.999954000") andThenThrows deadlineExceeded("29.999961000") andThenThrows
        StatusException(Status.UNAVAILABLE.withDescription("io exception"))

      val events =
        captureLogs<AgentPathManager>(Level.DEBUG) {
          repeat(3) { manager.reconcileDiscoveredPaths(dMetrics) }
        }.filter { "d_metrics" in it.formattedMessage }

      // A change of status code is still a change.
      events.map { it.level } shouldBe [Level.WARN, Level.DEBUG, Level.WARN]
      events[0].throwableProxy.shouldNotBeNull().message shouldContain "after 29.999954000s"
      events[1].formattedMessage shouldContain "after 29.999961000s"
    }

    // A stale discovered path whose unregister fails in transport stays for the next reconcile to retry, and each one
    // that failed logged a WARN with its stack trace (November #42). It is compared by gRPC status code, as above.
    "reconcile should log one WARN for unregisters of a stale path failing with DEADLINE_EXCEEDED" {
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)
      manager.reconcileDiscoveredPaths(dMetrics)
      coEvery { grpc.unregisterPathOnProxy("d_metrics") } throws
        deadlineExceeded("29.999954000") andThenThrows deadlineExceeded("29.999961000") andThenThrows
        StatusException(Status.UNAVAILABLE.withDescription("io exception"))

      val events =
        captureLogs<AgentPathManager>(Level.DEBUG) {
          repeat(3) { manager.reconcileDiscoveredPaths([]) }
        }.filter { "d_metrics" in it.formattedMessage }

      // A change of status code is still a change.
      events.map { it.level } shouldBe [Level.WARN, Level.DEBUG, Level.WARN]
      events[0].throwableProxy.shouldNotBeNull().message shouldContain "after 29.999954000s"
      events[1].formattedMessage shouldContain "after 29.999961000s"
      // Still retried on every reconcile, and kept until an unregister gets through.
      coVerify(exactly = 3) { grpc.unregisterPathOnProxy("d_metrics") }
      manager["d_metrics"].shouldNotBeNull()
    }

    // A stale path that returns to the file and then leaves it again is a new removal, so its failure is news again.
    "a stale path's unregister failure should be warned about again once the path has returned and left again" {
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)
      manager.reconcileDiscoveredPaths(dMetrics)
      coEvery { grpc.unregisterPathOnProxy("d_metrics") } throws deadlineExceeded("29.999954000")

      val warnings =
        captureLogs<AgentPathManager>(Level.WARN) {
          manager.reconcileDiscoveredPaths([])
          manager.reconcileDiscoveredPaths(dMetrics)
          manager.reconcileDiscoveredPaths([])
        }.filter { "d_metrics" in it.formattedMessage }

      warnings shouldHaveSize 2
    }

    // Guava sets STOPPING before Agent.triggerShutdown's shutdownNow() fails every call in flight, so a static path's
    // retry, a discovered path's registration, or a stale one's unregister that the stop catches failed through no
    // fault of the proxy's, as a connect or a heartbeat did: each logged a WARN with its stack trace, and the agent's
    // dashboard showed the stop's UNAVAILABLE as the path's failure (December 16 #27).
    "a path's retry, registration, or unregister the agent's stop cuts short should log no WARN, and record nothing" {
      val shutdownNow = StatusException(Status.UNAVAILABLE.withDescription("Channel shutdownNow invoked"))
      val (agent, grpc) = agentWithStaticPaths("metrics1", "metrics2")
      rejectPath(grpc, "metrics2", PathRejectionCause.HELD_BY_ANOTHER_IDENTITY)
      val manager = AgentPathManager(agent)
      manager.registerPaths()
      manager.reconcileDiscoveredPaths(dMetrics)
      val refusal = manager.pathFailures["metrics2"].shouldNotBeNull()
      coEvery { grpc.registerPathOnProxy(any(), any(), any(), any()) } throws shutdownNow
      coEvery { grpc.unregisterPathOnProxy(any()) } throws shutdownNow
      every { agent.isRunning } returns false

      val events =
        captureLogs<AgentPathManager>(Level.DEBUG) {
          manager.retryRejectedStaticPaths()
          manager.reconcileDiscoveredPaths([DiscoveredPath("e", "e_metrics", "http://e/m", "{}")])
        }

      events.filter { it.level.isGreaterOrEqual(Level.WARN) }.map { it.formattedMessage }.shouldBeEmpty()
      events.filter { "as the agent stops" in it.formattedMessage }.map { it.level } shouldBe List(3) { Level.DEBUG }
      // Each call was made, and none of the stop's failures became a path's: metrics2 still shows the proxy's refusal.
      coVerify(exactly = 2) { grpc.registerPathOnProxy("metrics2", any(), any(), any()) }
      coVerify(exactly = 1) { grpc.registerPathOnProxy("e_metrics", any(), any(), any()) }
      coVerify(exactly = 1) { grpc.unregisterPathOnProxy("d_metrics") }
      manager.pathFailures shouldBe mapOf("metrics2" to refusal)
    }

    // A rejection has no gRPC status, so it is still compared by its message, the proxy's reason, which carries no
    // timing: a path the proxy rejects again for another reason is news (November #39).
    "a discovered path rejected again for a different reason should be warned about again" {
      val clock = TestTimeSource()
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent, clock)
      val held =
        RequestFailureException(
          "registerPathOnProxy() - Path /d_metrics is served by identity 'a'; identity 'b' cannot take it over",
          rejectionCause = PathRejectionCause.HELD_BY_ANOTHER_IDENTITY,
        )
      val mismatch =
        RequestFailureException(
          "registerPathOnProxy() - Non-consolidated agent rejected for consolidated path /d_metrics",
          rejectionCause = PathRejectionCause.CONSOLIDATION_MISMATCH,
        )
      coEvery { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) } throws
        held andThenThrows held andThenThrows mismatch

      // Each poll is due: the first retry waits only for the next one, and the second 30s.
      val events =
        captureLogs<AgentPathManager>(Level.DEBUG) {
          clock.tick(3, 30.seconds) { manager.reconcileDiscoveredPaths(dMetrics) }
        }.filter { "/d_metrics" in it.formattedMessage }

      events.map { it.level } shouldBe [Level.WARN, Level.DEBUG, Level.WARN]
      events[2].formattedMessage shouldContain "Non-consolidated"
    }

    // A discovery-only agent showed nothing on its debug page, since toPlainText lists only the static config.
    "discoveredToPlainText should list the discovered paths, and say so when there are none" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)

      manager.discoveredToPlainText() shouldContain "none"

      manager.reconcileDiscoveredPaths(
        [DiscoveredPath("d", "d_metrics", "http://admin:hunter2@d.local/metrics?token=s3cr3t", "{}")],
      )

      val text = manager.discoveredToPlainText()
      text shouldContain "d_metrics"
      text shouldContain "http://***@d.local/metrics?token=***"
      text shouldNotContain "hunter2"
      text shouldNotContain "s3cr3t"
    }

    // The page has an entry a line, and a discovered path's URL is its discovery file writer's text, shown only
    // redacted: a line break in it forged an entry, as it forged lines in the log (December 16 #28).
    "discoveredToPlainText should show a discovered URL escaped, one entry a line" {
      val manager = AgentPathManager(createMockAgent())

      manager.reconcileDiscoveredPaths(
        [DiscoveredPath("d", "d_metrics", "http://d.local/m\n/forged http://evil.local/metrics", "{}")],
      )

      manager.discoveredToPlainText() shouldBe
        "Discovered Paths:\n" + """/d_metrics http://d.local/m\n/forged http://evil.local/metrics"""
    }

    // Static wins even while the proxy rejects the static path: discovery must not register the path in the meantime,
    // only for the retry to replace it.
    "reconcile skips a discovered path colliding with a static path the proxy rejected" {
      val (manager, grpcService) = managerRejectingMetrics2()
      manager.registerPaths()

      acceptMetrics2(grpcService)
      manager.reconcileDiscoveredPaths([DiscoveredPath("m2", "metrics2", "http://discovered/m", "{}")])
      manager["metrics2"].shouldBeNull()

      manager.retryRejectedStaticPaths()
      val context = manager["metrics2"].shouldNotBeNull()
      context.source shouldBe PathSource.STATIC
      context.url shouldBe "http://localhost:9100/metrics2"
    }

    // Only a proxy's rejection of an individual path is isolated. A transport failure means the
    // connection itself is gone, so it must still propagate and end the connection attempt.
    "registerPaths should propagate a transport failure" {
      val (mockAgent, mockGrpcService) = agentWithStaticPaths("metrics1", "metrics2")
      coEvery { mockGrpcService.registerPathOnProxy(any(), any(), any(), any()) } throws
        StatusException(Status.UNAVAILABLE)

      val manager = AgentPathManager(mockAgent)

      shouldThrow<StatusException> { manager.registerPaths() }
    }

    // An agent with thousands of paths took minutes to connect over a slow link, as each waited for the proxy's answer
    // to the one before. In virtual time.
    "an agent should ask for several of its paths at once, static or discovered, but not too many" {
      runTest {
        val (mockAgent, mockGrpcService) = agentWithStaticPaths(*Array(50) { "metrics$it" })
        var asked = 0
        var mostAtOnce = 0
        coEvery { mockGrpcService.registerPathOnProxy(any(), any(), any(), any()) } coAnswers {
          mostAtOnce = maxOf(mostAtOnce, ++asked)
          delay(40.milliseconds)
          asked--
          registerPathResponse { valid = true }
        }
        val manager = AgentPathManager(mockAgent)

        // 16, 16, 16, and 2
        manager.registerPaths()
        currentTime shouldBe 4 * 40

        manager.reconcileDiscoveredPaths(List(50) { DiscoveredPath("found$it", "found$it", "http://a/$it", "{}") })
        currentTime shouldBe 8 * 40

        manager.registeredPaths shouldHaveSize 100
        mostAtOnce shouldBe MAX_ASKED_AT_ONCE
      }
    }

    // As when the connection is gone, which fails every call in flight. Each would be logged with the first, as an
    // exception it suppressed.
    "registerPaths should throw its first failure alone, and ask for no more paths" {
      runTest {
        val (mockAgent, mockGrpcService) = agentWithStaticPaths(*Array(50) { "metrics$it" })
        coEvery { mockGrpcService.registerPathOnProxy(any(), any(), any(), any()) } coAnswers {
          delay(40.milliseconds)
          throw StatusException(Status.UNAVAILABLE.withDescription("no ${firstArg<String>()}"))
        }

        val e = shouldThrow<StatusException> { AgentPathManager(mockAgent).registerPaths() }

        e.status.description shouldBe "no metrics0"
        e.suppressed.toList().shouldBeEmpty()
        coVerify(exactly = MAX_ASKED_AT_ONCE) { mockGrpcService.registerPathOnProxy(any(), any(), any(), any()) }
      }
    }

    // One the proxy never answers ends only at its deadline, and the agent connects again only once this returns.
    "registerPaths should end the calls in flight once one fails" {
      runTest {
        val (mockAgent, mockGrpcService) = agentWithStaticPaths("metrics0", "metrics1", "metrics2")
        coEvery { mockGrpcService.registerPathOnProxy(any(), any(), any(), any()) } coAnswers {
          delay(30.seconds)
          throw StatusException(Status.DEADLINE_EXCEEDED)
        }
        coEvery { mockGrpcService.registerPathOnProxy("metrics1", any(), any(), any()) } coAnswers {
          delay(40.milliseconds)
          throw StatusException(Status.UNAVAILABLE)
        }

        val e = shouldThrow<StatusException> { AgentPathManager(mockAgent).registerPaths() }

        e.status.code shouldBe Status.Code.UNAVAILABLE
        currentTime shouldBe 40
      }
    }

    // A proxy that accepts the agent but rejects every one of its static paths isn't usable. Failing the
    // connection attempt (rather than staying connected with nothing registered) lets EndpointFailover move
    // on to the next proxy endpoint.
    "registerPaths should fail when the proxy rejects every static path" {
      val (mockAgent, mockGrpcService) = agentWithStaticPaths("metrics1", "metrics2")
      coEvery { mockGrpcService.registerPathOnProxy(any(), any(), any(), any()) } throws
        RequestFailureException("registerPathOnProxy() - not authorized")

      val manager = AgentPathManager(mockAgent)

      shouldThrow<RequestFailureException> { manager.registerPaths() }
    }

    // A rejection that can clear -- a live agent of another identity holds the path -- clears while the agent stays
    // connected, which is what the retry task is for. Failing the attempt instead reconnected the agent every
    // reconnectPauseSecs, and each reconnect cleared the backoff, so the path was retried without one and any
    // discovered paths, registered only on a connection that stays up, never registered at all.
    "registerPaths should stay connected when the proxy rejects every static path for a cause that can clear" {
      for (cause in [PathRejectionCause.HELD_BY_ANOTHER_IDENTITY, PathRejectionCause.CONSOLIDATION_MISMATCH]) {
        val (mockAgent, mockGrpcService) = agentWithStaticPaths("metrics1", "metrics2")
        rejectPath(mockGrpcService, "metrics1", cause)
        rejectPath(mockGrpcService, "metrics2", cause)
        val manager = AgentPathManager(mockAgent)

        withClue(cause) {
          manager.registerPaths()
          manager.hasRejectedStaticPaths.shouldBeTrue()
        }
      }
    }

    // One rejection that can clear is enough to stay connected for: the retry task registers that path once it does.
    "registerPaths should stay connected when one of every rejected static path can clear" {
      val (mockAgent, mockGrpcService) = agentWithStaticPaths("metrics1", "metrics2")
      rejectPath(mockGrpcService, "metrics1", PathRejectionCause.NOT_AUTHORIZED)
      rejectPath(mockGrpcService, "metrics2", PathRejectionCause.HELD_BY_ANOTHER_IDENTITY)
      val manager = AgentPathManager(mockAgent)

      manager.registerPaths()

      manager.hasRejectedStaticPaths.shouldBeTrue()
    }

    // An agent kept connected for a rejection that can clear (above) can be told on a later retry that it can't -- the
    // owner left and the proxy now finds the path unauthorized, say. The retry task then stops with no static path
    // registered, and Agent ends the connection rather than idle on a proxy that serves none of them.
    "servesNoStaticPath should report when retries end with every static path still unregistered" {
      val (mockAgent, mockGrpcService) = agentWithStaticPaths("metrics1")
      rejectPath(mockGrpcService, "metrics1", PathRejectionCause.HELD_BY_ANOTHER_IDENTITY)
      val manager = AgentPathManager(mockAgent)
      manager.registerPaths()
      manager.servesNoStaticPath().shouldBeTrue()

      rejectPath(mockGrpcService, "metrics1", PathRejectionCause.NOT_AUTHORIZED)
      manager.retryRejectedStaticPaths()

      manager.hasRejectedStaticPaths.shouldBeFalse()
      manager.servesNoStaticPath().shouldBeTrue()
    }

    "servesNoStaticPath should be false once a static path registers, and for an agent with none configured" {
      val (mockAgent, _) = agentWithStaticPaths("metrics1")
      AgentPathManager(mockAgent).also { it.registerPaths() }.servesNoStaticPath().shouldBeFalse()

      val (noStatic, _) = agentWithStaticPaths()
      AgentPathManager(noStatic).servesNoStaticPath().shouldBeFalse()
    }

    "registerPaths should fail when the proxy rejects every static path for a cause that can't clear" {
      val (mockAgent, mockGrpcService) = agentWithStaticPaths("metrics1", "metrics2")
      rejectPath(mockGrpcService, "metrics1", PathRejectionCause.NOT_AUTHORIZED)
      rejectPath(mockGrpcService, "metrics2", PathRejectionCause.INVALID_PATH)
      val manager = AgentPathManager(mockAgent)

      shouldThrow<RequestFailureException> { manager.registerPaths() }
    }

    // Discovery registers its paths only on a connection that stays up, and can register one at any reconcile, as
    // servesNothing says: an agent whose every static path, its own metrics path, say, the proxy refused for good
    // failed each connect, reconnected without end, and never registered a discovered path, though the same refusals
    // on a later retry kept the connection (December 16 #23).
    "registerPaths should keep the connection when the proxy refuses every static path for good, with discovery on" {
      val (mockAgent, mockGrpcService) =
        agentWithStaticPaths("metrics1", "metrics2", agentHocon = "discovery.enabled = true")
      rejectPath(mockGrpcService, "metrics1", PathRejectionCause.NOT_AUTHORIZED)
      rejectPath(mockGrpcService, "metrics2", PathRejectionCause.INVALID_PATH)
      val manager = AgentPathManager(mockAgent)

      manager.registerPaths()

      manager.servesNoStaticPath().shouldBeTrue()
      manager.hasRejectedStaticPaths.shouldBeFalse()
      manager.servesNothing.shouldBeFalse()
    }

    // An agent with no static paths (discovery-only, say) has nothing to reject, so it must still register.
    "registerPaths should succeed when there are no static paths" {
      val (mockAgent, mockGrpcService) = agentWithStaticPaths()
      coEvery { mockGrpcService.registerPathOnProxy(any(), any(), any(), any()) } throws
        RequestFailureException("registerPathOnProxy() - not authorized")

      AgentPathManager(mockAgent).registerPaths()
    }

    // Filters are keyed by normalized path, so a second entry for the same path silently replaced the first -- an
    // operator who split allow and deny rules across two entries lost one of them without a word.
    "two agent.filters entries for the same path should fail at startup" {
      val agent =
        createMockAgent(
          """
          { path = "metrics", metricNameAllow = [], metricNameDeny = ["go_.*"] },
          { path = "/metrics", metricNameAllow = ["http_.*"], metricNameDeny = [] }
          """,
        )

      val exception = shouldThrow<IllegalArgumentException> { AgentPathManager(agent) }

      exception.message shouldContain "metrics"
    }

    "an agent.filters entry's allowedQueryParams should limit the path's query with metric rules or without" {
      val url = "http://localhost:$PROXY_HTTP_PORT/metrics?a=1"
      val deny = """metricNameDeny = ["go_.*"]"""
      [
        // With no metric rule, a debug the list names is only a parameter; with one, it could get around the filter
        QueryLimitCase("""metricNameDeny = [], allowedQueryParams = ["b", "debug"]""", false, "b=2&debug=x"),
        QueryLimitCase("metricNameDeny = [], allowedQueryParams = []", false, ""),
        QueryLimitCase("""$deny, allowedQueryParams = ["b", "debug"]""", true, "b=2"),
        QueryLimitCase(deny, true, "b=2&c=3"),
        QueryLimitCase("metricNameDeny = []", false, null),
      ].forEach { (settings, filtersMetrics, sent) ->
        withClue(settings) {
          val manager = AgentPathManager(createMockAgent("""{ path = "/metrics", metricNameAllow = [], $settings }"""))
          manager.registerPath("metrics", url)
          manager.registerPath("other", url)

          val context = manager["metrics"].shouldNotBeNull()
          (context.filter != null) shouldBe filtersMetrics
          context.queryFilter?.sentTo(url, "a=2&b=2&c=3&debug=x") shouldBe sent
          manager["other"].shouldNotBeNull().queryFilter.shouldBeNull()
        }
      }
    }

    "registerPath should attach a configured filter to the path context" {
      val agent = createMockAgent("""{ path = "metrics", metricNameAllow = [], metricNameDeny = ["go_.*"] }""")
      val manager = AgentPathManager(agent)

      manager.registerPath("metrics", "http://localhost:$PROXY_HTTP_PORT/metrics")

      manager["metrics"].shouldNotBeNull().filter.shouldNotBeNull()
    }

    "registerPath should attach a filter configured with a leading slash" {
      // cfg.path normalization in AgentPathManager strips a leading "/" when building filtersByPath,
      // so a user writing path = "/metrics" in agent.filters must still attach to a path registered as
      // "metrics". Deleting that removePrefix("/") call passes every other test (no other test attaches
      // a filter configured with a leading slash), so it needs its own coverage.
      val agent = createMockAgent("""{ path = "/metrics", metricNameAllow = [], metricNameDeny = ["go_.*"] }""")
      val manager = AgentPathManager(agent)

      manager.registerPath("metrics", "http://localhost:$PROXY_HTTP_PORT/metrics")

      manager["metrics"].shouldNotBeNull().filter.shouldNotBeNull()
    }

    "registerPath should leave filter null for a path with no configured filter" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)

      manager.registerPath("metrics", "http://localhost:$PROXY_HTTP_PORT/metrics")

      manager["metrics"].shouldNotBeNull().filter.shouldBeNull()
    }

    // The registration log is the operator-facing signal that a configured filter found its path -- a
    // filter whose path does not match any registered path is otherwise silent. These three tests pin
    // that signal; isTestMode is flipped off because recordRegistered suppresses the line under test mode.
    "registerPath should report an attached filter in the registration log" {
      val agent = createMockAgent("""{ path = "metrics", metricNameAllow = [], metricNameDeny = ["go_.*"] }""")
      every { agent.isTestMode } returns false
      val manager = AgentPathManager(agent)

      val logs = captureRegistrationLogs {
        manager.registerPath("metrics", "http://localhost:$PROXY_HTTP_PORT/metrics")
      }

      logs.single() shouldContain "with a metric filter"
    }

    "registerPath should report an entry's allowedQueryParams in the registration log" {
      [
        "metricNameDeny = [], allowedQueryParams = []" to "(static) with allowedQueryParams",
        """metricNameDeny = ["go_.*"], allowedQueryParams = ["a"]""" to
          "(static) with a metric filter and allowedQueryParams",
        """metricNameDeny = ["go_.*"]""" to "(static) with a metric filter",
        "metricNameDeny = []" to "(static)",
      ].forEach { (settings, expected) ->
        withClue(settings) {
          val agent = createMockAgent("""{ path = "metrics", metricNameAllow = [], $settings }""")
          every { agent.isTestMode } returns false
          val manager = AgentPathManager(agent)

          val logs = captureRegistrationLogs { manager.registerPath("metrics", METRICS_URL) }

          logs.single() shouldEndWith expected
        }
      }
    }

    "registerPath should not mention a filter when none is configured" {
      val agent = createMockAgent()
      every { agent.isTestMode } returns false
      val manager = AgentPathManager(agent)

      val logs = captureRegistrationLogs {
        manager.registerPath("metrics", "http://localhost:$PROXY_HTTP_PORT/metrics")
      }

      logs.single() shouldNotContain "metric filter"
    }

    "reconcileDiscoveredPaths should report an attached filter for a discovered path" {
      // The signal has to work for discovered paths specifically: they do not exist at construction
      // time, so no startup-time cross-check against pathConfigs could ever cover this case.
      val agent = createMockAgent("""{ path = "discovered", metricNameAllow = [], metricNameDeny = ["go_.*"] }""")
      every { agent.isTestMode } returns false
      val manager = AgentPathManager(agent)

      val logs = captureRegistrationLogs {
        manager.reconcileDiscoveredPaths(
          [DiscoveredPath(name = "d", path = "discovered", url = "http://localhost:$PROMETHEUS_PORT/m", labels = "{}")],
        )
      }

      logs.single() shouldContain "with a metric filter"
    }

    "reconcileDiscoveredPaths should attach a configured filter to a discovered path" {
      val agent = createMockAgent("""{ path = "discovered", metricNameAllow = [], metricNameDeny = ["go_.*"] }""")
      val manager = AgentPathManager(agent)
      manager.reconcileDiscoveredPaths(
        [DiscoveredPath(name = "d", path = "discovered", url = "http://localhost:$PROMETHEUS_PORT/m", labels = "{}")],
      )

      manager["discovered"].shouldNotBeNull().filter.shouldNotBeNull()
    }
    // ==================== Taken-Over Path Tests ====================

    // Nothing told an agent the proxy gave its path to another agent, so its dashboard showed the path registered for
    // as long as the other held it. The path stays known, so a scrape sent before the takeover still finds it.
    "a takeover notice should show the path as taken over rather than registered" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)
      manager.registerPath("metrics", METRICS_URL)

      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))

      manager["metrics"].shouldNotBeNull()
      manager.registeredPaths.shouldBeEmpty()
      manager.takenOverContexts.map { it.path } shouldBe ["metrics"]
      val failure = manager.pathFailures.getValue("metrics")
      failure.takenOver.shouldBeTrue()
      failure.retrying.shouldBeTrue()
      failure.reason.message shouldContain "agent-east-copy"
    }

    "a takeover should be logged at WARN and recorded in the activity feed once, however often it's told" {
      val log = AgentActivityLog(capacity = 20)
      val agent = createMockAgent()
      every { agent.activityLog } returns log
      val manager = AgentPathManager(agent)
      manager.registerPath("metrics", METRICS_URL)

      val warnings =
        captureLogs<AgentPathManager>(Level.WARN) {
          manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
          manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
        }

      val warning = warnings.single().formattedMessage
      warning shouldContain "agent-east-copy"
      // With consolidated mode alone, Prometheus drops the second agent's series as duplicates of the first's.
      warning shouldContain "set agent.consolidated = true on each, and give each one's series a label"
      val takeovers = log.snapshot().entries.filter { it.kind == AgentActivityKind.PATH_TAKEN_OVER }
      takeovers.single().detail shouldContain "agent-east-copy"
    }

    // agent_path_takeovers_total counts what the WARN and the feed report: each takeover once, not each notice.
    "a takeover should be counted once, however often it's told, and a later one by another agent again" {
      val agent = createMockAgent()
      val counts = CountingAgentMetrics().also { it.installOn(agent) }
      val manager = AgentPathManager(agent)
      manager.registerPath("metrics", METRICS_URL)

      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
      // A path this agent doesn't serve
      manager.notePathNotice(takenNotice("other_metrics", "agent-east-copy"))
      counts.pathTakeovers.labelValues(agent.launchId).get() shouldBe 1.0

      // The holder left, so the path is free, and another agent took it before this one could.
      manager.notePathNotice(freeNotice("metrics"))
      counts.pathTakeovers.labelValues(agent.launchId).get() shouldBe 1.0
      manager.notePathNotice(takenNotice("metrics", "agent-west"))
      counts.pathTakeovers.labelValues(agent.launchId).get() shouldBe 2.0
    }

    // agent_paths_waiting's two reasons: a path another agent took over, and one waiting for the retry task, after a
    // refusal that can clear or a call the proxy never answered. A refusal that can't clear waits for nothing.
    "a taken-over path should wait as taken over, and a static path the retry task tries again as retrying" {
      val clock = TestTimeSource()
      val (agent, grpc) = agentWithStaticPaths("metrics1", "metrics2", "metrics3")
      rejectPath(grpc, "metrics2", PathRejectionCause.HELD_BY_ANOTHER_IDENTITY)
      rejectPath(grpc, "metrics3", PathRejectionCause.NOT_AUTHORIZED)
      val manager = AgentPathManager(agent, clock)
      manager.registerPaths()
      manager.notePathNotice(takenNotice("metrics1", "agent-east-copy"))

      manager.takenOverContexts.map { it.path } shouldBe ["metrics1"]
      manager.retryingPathCount shouldBe 1

      coEvery { grpc.registerPathOnProxy("metrics2", any(), any(), any()) } throws StatusException(Status.UNAVAILABLE)
      manager.retryRejectedStaticPaths()
      manager.retryingPathCount shouldBe 1

      acceptMetrics2(grpc)
      clock += 10.seconds
      manager.retryRejectedStaticPaths()
      manager["metrics2"].shouldNotBeNull()
      manager.retryingPathCount shouldBe 0
      manager.takenOverContexts.map { it.path } shouldBe ["metrics1"]
    }

    // The agent's dashboard shows a discovered path the proxy refused for a cause that can clear as retrying too, as
    // the next reconcile tries it again, until it registers or leaves the file.
    "a discovered path the proxy refuses for a cause that can clear should wait as retrying until it leaves the file" {
      val (manager, _) = managerRejectingDiscovered(PathRejectionCause.HELD_BY_ANOTHER_IDENTITY)
      manager.reconcileDiscoveredPaths(dMetrics)
      manager.retryingPathCount shouldBe 1

      manager.reconcileDiscoveredPaths([])
      manager.retryingPathCount shouldBe 0
    }

    // The holder's name is another agent's own words, so a line break in it could forge a log line.
    "a takeover should show the holder's name escaped" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)
      manager.registerPath("metrics", METRICS_URL)

      val warnings =
        captureLogs<AgentPathManager>(Level.WARN) {
          manager.notePathNotice(takenNotice("metrics", "evil\nINFO forged"))
        }

      warnings.single().formattedMessage shouldNotContain "\n"
      manager.pathFailures.getValue("metrics").reason.message shouldNotContain "\n"
    }

    // The proxy sends a notice with no path to keep the stream open.
    "a keepalive notice should be ignored" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)
      manager.registerPath("metrics", METRICS_URL)

      manager.notePathNotice(pathNotice {})

      manager.takenOverContexts.shouldBeEmpty()
      manager.registeredPaths.map { it.path } shouldBe ["metrics"]
    }

    "a notice about a path the agent doesn't serve should be ignored" {
      val manager = AgentPathManager(createMockAgent())

      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))

      manager.takenOverContexts.shouldBeEmpty()
      manager.pathFailures.shouldBeEmpty()
    }

    // Only a reclaim, which the proxy refuses while a live agent of another launch holds the path, keeps the two from
    // taking it from each other every few seconds.
    "a taken-over path should be registered again as a reclaim once its retry is due" {
      val clock = TestTimeSource()
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent, clock)
      manager.registerPath("metrics", METRICS_URL, """{"job":"j"}""")
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } returns
        registerPathResponse {
          valid = true
          pathId = 2L
        }

      // Due after rejectedPathRetrySecs (10s by default).
      manager.reclaimTakenOverPaths()
      coVerify(exactly = 0) { grpc.reclaimPathOnProxy(any(), any(), any(), any()) }
      clock += 10.seconds
      manager.reclaimTakenOverPaths()

      coVerify(exactly = 1) {
        grpc.reclaimPathOnProxy("metrics", """{"job":"j"}""", METRICS_URL, "STATIC")
      }
      manager.registeredPaths.map { it.path } shouldBe ["metrics"]
      manager.takenOverContexts.shouldBeEmpty()
      manager.pathFailures.shouldBeEmpty()
    }

    "a refused reclaim should keep the path taken over and wait longer before the next" {
      val clock = TestTimeSource()
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent, clock)
      manager.registerPath("metrics", METRICS_URL)
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws
        heldRefusal()

      clock.tick(times = 4, step = 10.seconds) { manager.reclaimTakenOverPaths() }

      // Due at 10s, then 20s later at 30s: the 40s tick doesn't try again.
      coVerify(exactly = 2) { grpc.reclaimPathOnProxy(any(), any(), any(), any()) }
      manager.takenOverContexts.map { it.path } shouldBe ["metrics"]
      manager.pathFailures.getValue("metrics").takenOver.shouldBeTrue()
    }

    // A reclaim that fails in transit, as when the connection drops mid-call, is no refusal: the path stays taken over,
    // its next try further off, with no WARN, and a reconnect still leaves it to the reclaim, never registering it the
    // usual way, which would take it from the agent holding it.
    "a reclaim that fails in transit should keep the path taken over, back off, and leave it to the next reclaim" {
      val clock = TestTimeSource()
      val (agent, grpc) = agentWithStaticPaths("metrics")
      val manager = AgentPathManager(agent, clock)
      manager.registerPaths()
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws StatusException(Status.UNAVAILABLE)

      clock += 10.seconds
      val events = captureLogs<AgentPathManager>(Level.DEBUG) { manager.reclaimTakenOverPaths() }

      coVerify(exactly = 1) { grpc.reclaimPathOnProxy("metrics", any(), any(), "STATIC") }
      events.filter { it.level.isGreaterOrEqual(Level.WARN) }.map { it.formattedMessage }.shouldBeEmpty()
      events.levelsOf("Failed to take back /metrics") shouldBe [Level.DEBUG]
      manager.takenOverContexts.map { it.path } shouldBe ["metrics"]
      manager.pathFailures.getValue("metrics").takenOver.shouldBeTrue()

      // Next due 20 seconds after the failed try, not 10.
      clock += 19.seconds
      manager.reclaimTakenOverPaths()
      coVerify(exactly = 1) { grpc.reclaimPathOnProxy(any(), any(), any(), any()) }
      clock += 1.seconds
      manager.reclaimTakenOverPaths()
      coVerify(exactly = 2) { grpc.reclaimPathOnProxy(any(), any(), any(), any()) }

      manager.clear()
      manager.registerPaths()
      coVerify(exactly = 1) { grpc.registerPathOnProxy("metrics", any(), any(), any()) }
      manager.takenOverContexts.map { it.path } shouldBe ["metrics"]
    }

    // The proxy says so as the holder leaves, so the agent takes the path back at once rather than after its backoff.
    "a notice that the path is free should make its reclaim due at once" {
      val clock = TestTimeSource()
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent, clock)
      manager.registerPath("metrics", METRICS_URL)
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } returns
        registerPathResponse { valid = true }

      manager.notePathNotice(freeNotice("metrics"))
      manager.reclaimTakenOverPaths()

      manager.registeredPaths.map { it.path } shouldBe ["metrics"]
    }

    // Has a taken-over path's wait grow while another agent holds the path, then checks that [startOver] makes its next
    // try due at once, and that when that try fails, the next comes after the first wait, 10 seconds.
    suspend fun shouldStartItsWaitOver(startOver: suspend (AgentPathManager) -> Unit) {
      val clock = TestTimeSource()
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent, clock)
      manager.registerPath("metrics", METRICS_URL)
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws heldRefusal()
      // Refused, which leaves the next try 20 seconds off.
      clock += 10.seconds
      manager.reclaimTakenOverPaths()

      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws StatusException(Status.UNAVAILABLE)
      startOver(manager)
      manager.reclaimTakenOverPaths()
      coVerify(exactly = 2) { grpc.reclaimPathOnProxy(any(), any(), any(), any()) }

      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } returns registerPathResponse { valid = true }
      // Not at once, which would try as fast as the calls fail.
      clock += 8.seconds
      manager.reclaimTakenOverPaths()
      coVerify(exactly = 2) { grpc.reclaimPathOnProxy(any(), any(), any(), any()) }
      clock += 2.seconds
      manager.reclaimTakenOverPaths()

      manager.registeredPaths.map { it.path } shouldBe ["metrics"]
    }

    // The proxy says only once that a path is free, and the wait had grown while its holder served it, so a reclaim
    // that failed then left the path with no agent for up to rejectedPathRetryMaxSecs, 5 minutes by default.
    "a reclaim of a freed path that fails should be tried again after the first wait, not the one it had grown to" {
      shouldStartItsWaitOver { manager -> manager.notePathNotice(freeNotice("metrics")) }
    }

    // The proxy may have freed the path while the agent was away, and doesn't tell the new connection, so a reclaim
    // that failed left the path with no agent for twice the wait it had grown to, up to 5 minutes by default.
    "after a reconnect, a reclaim that fails should be tried again after the first wait, not the one it had grown to" {
      shouldStartItsWaitOver { manager -> manager.clear() }
    }

    "a notice that the path is free should say its holder has left" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)
      manager.registerPath("metrics", METRICS_URL)
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))

      manager.notePathNotice(freeNotice("metrics"))

      manager.pathFailures.getValue("metrics").reason.message shouldContain "has left"
    }

    // The proxy names the current holder after each refused reclaim, and a notice naming it reset the wait to its
    // first, so the agent retried every rejectedPathRetrySecs for as long as the other agent held the path.
    "a notice naming a new holder should keep the reclaim's backoff" {
      val clock = TestTimeSource()
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent, clock)
      manager.registerPath("metrics", METRICS_URL)
      manager.notePathNotice(takenNotice("metrics", "agent-a"))
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws
        heldRefusal()
      clock += 10.seconds
      manager.reclaimTakenOverPaths()

      // Refused at 10s, so the next try is due at 30s, whoever holds the path.
      clock += 5.seconds
      manager.notePathNotice(takenNotice("metrics", "agent-b"))
      clock += 10.seconds
      manager.reclaimTakenOverPaths()

      coVerify(exactly = 1) { grpc.reclaimPathOnProxy(any(), any(), any(), any()) }
      manager.pathFailures.getValue("metrics").reason.message shouldContain "agent-b"
    }

    // The proxy names the holder on the notices stream before it answers the refused reclaim, so the notice can land
    // first. Taken as a new takeover, it left the refused try's backoff where it was, and the agent tried again at
    // once, as fast as the proxy could refuse it.
    "a notice naming the same holder during a refused reclaim should not keep the backoff from growing" {
      val clock = TestTimeSource()
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent, clock)
      manager.registerPath("metrics", METRICS_URL)
      manager.notePathNotice(takenNotice("metrics", "agent-a"))
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } answers {
        manager.notePathNotice(takenNotice("metrics", "agent-a"))
        throw heldRefusal()
      }

      // Due at 10s, then 20s later at 30s: the 20s tick doesn't try again.
      clock.tick(times = 2, step = 10.seconds) { manager.reclaimTakenOverPaths() }

      coVerify(exactly = 1) { grpc.reclaimPathOnProxy(any(), any(), any(), any()) }
    }

    // The proxy's notice after each refused reclaim wakes the reclaim task at once, and a pass then tried every path
    // due within the window: one just refused with a backoff no longer than the window, as every one is with
    // rejectedPathRetryMaxSecs = 1, was tried again at once, as fast as the proxy could refuse it (November 26 #12).
    "a reclaim pass should try no path until one is due" {
      val clock = TestTimeSource()
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent, clock)
      manager.registerPath("metrics", METRICS_URL)
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws heldRefusal()

      // Due at 10s (rejectedPathRetrySecs), so not yet at 9.5s, though within the window.
      clock += 9500.milliseconds
      manager.reclaimTakenOverPaths()
      coVerify(exactly = 0) { grpc.reclaimPathOnProxy(any(), any(), any(), any()) }
      clock += 500.milliseconds
      manager.reclaimTakenOverPaths()
      coVerify(exactly = 1) { grpc.reclaimPathOnProxy(any(), any(), any(), any()) }
    }

    // The window gathers the paths due soon after one that's due into its pass, so the reclaim task wakes once for
    // them.
    "a reclaim pass should take, with a path that's due, the paths due within a second of it" {
      val clock = TestTimeSource()
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent, clock)
      manager.registerPath("first", METRICS_URL)
      manager.registerPath("second", METRICS_URL)
      manager.notePathNotice(takenNotice("first", "agent-east-copy"))
      clock += 500.milliseconds
      manager.notePathNotice(takenNotice("second", "agent-east-copy"))
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws heldRefusal()

      // "first" is due at 10s, and "second" half a second later.
      clock += 9500.milliseconds
      manager.reclaimTakenOverPaths()

      coVerify(exactly = 1) { grpc.reclaimPathOnProxy("first", any(), any(), any()) }
      coVerify(exactly = 1) { grpc.reclaimPathOnProxy("second", any(), any(), any()) }
    }

    // An agent that took many paths frees them all as it leaves, and each went unserved until those before it were
    // taken back, a round trip each. In virtual time.
    "a reclaim pass should ask for several paths at once, but not too many" {
      runTest {
        val agent = createMockAgent()
        val grpc = agent.grpcService
        val manager = AgentPathManager(agent)
        val paths = List(50) { "metrics$it" }
        for (path in paths) {
          manager.registerPath(path, METRICS_URL)
          manager.notePathNotice(freeNotice(path))
        }
        coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } coAnswers {
          delay(40.milliseconds)
          registerPathResponse { valid = true }
        }

        // 16, 16, 16, and 2: more at once would take fewer rounds
        manager.reclaimTakenOverPaths()

        currentTime shouldBe 4 * 40
        manager.registeredPaths.map { it.path } shouldContainExactlyInAnyOrder paths
        manager.takenOverContexts.shouldBeEmpty()
      }
    }

    // Unlike at connect, where a call that fails ends the rest: each path here is tried again on its own.
    "a reclaim that fails should leave the others in its pass to finish" {
      runTest {
        val agent = createMockAgent()
        val grpc = agent.grpcService
        val manager = AgentPathManager(agent)
        val paths = List(20) { "metrics$it" }
        for (path in paths) {
          manager.registerPath(path, METRICS_URL)
          manager.notePathNotice(freeNotice(path))
        }
        coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } coAnswers {
          delay(80.milliseconds)
          registerPathResponse { valid = true }
        }
        coEvery { grpc.reclaimPathOnProxy("metrics3", any(), any(), any()) } coAnswers {
          delay(40.milliseconds)
          throw StatusException(Status.UNAVAILABLE)
        }

        manager.reclaimTakenOverPaths()

        manager.registeredPaths.map { it.path } shouldContainExactlyInAnyOrder paths - "metrics3"
        manager.takenOverContexts.map { it.path } shouldBe ["metrics3"]
      }
    }

    // The loop slept until a second before the next try was due, which with rejectedPathRetryMaxSecs = 1 was never, so
    // it sent reclaims as fast as the proxy refused them, and otherwise tried each a second early (November 26 #12).
    "the reclaim loop should wait out a one-second backoff between refused reclaims" {
      val agent = createMockAgent(agentHocon = "internal { rejectedPathRetrySecs = 1, rejectedPathRetryMaxSecs = 1 }")
      val grpc = agent.grpcService
      // Never advanced, so the next try stays a second away however long the test takes.
      val manager = AgentPathManager(agent, TestTimeSource())
      manager.registerPath("metrics", METRICS_URL)
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
      // As after a reconnect: the reclaim is due at once.
      manager.clear()
      // The proxy names the holder again with each refusal, which wakes the loop.
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } answers {
        manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
        throw heldRefusal()
      }
      val passes = AtomicInt(0)
      val active = AtomicBoolean(true)

      coroutineScope {
        // On a dispatcher of its own, so a loop that never suspends can't hold up this test's.
        val loop =
          launch(Dispatchers.Default) {
            manager.reclaimTakenOverPathsWhile {
              passes.incrementAndFetch()
              active.load()
            }
          }
        delay(100.milliseconds)
        active.store(false)
        val passesSeen = passes.load()
        loop.cancelAndJoin()

        withClue("loop passes in a tenth of a second") { passesSeen shouldBeLessThan 10 }
        coVerify(exactly = 1) { grpc.reclaimPathOnProxy(any(), any(), any(), any()) }
      }
    }

    // Freed, the path can go to an agent of another identity, which the proxy names as the reason, not a takeover.
    "a reclaim refused for another cause that can clear should show the proxy's reason, and warn once" {
      val clock = TestTimeSource()
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent, clock)
      manager.registerPath("metrics", METRICS_URL)
      manager.notePathNotice(freeNotice("metrics"))
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws
        RequestFailureException.fromProxy(
          "registerPathOnProxy",
          "Path /metrics is served by identity 'team-b'",
          PathRejectionCause.HELD_BY_ANOTHER_IDENTITY,
        )

      val warnings =
        captureLogs<AgentPathManager>(Level.WARN) {
          clock.tick(times = 4, step = 10.seconds) { manager.reclaimTakenOverPaths() }
        }

      warnings.filter { "team-b" in it.formattedMessage } shouldHaveSize 1
      manager.pathFailures.getValue("metrics").apply {
        reason.message shouldContain "team-b"
        takenOver.shouldBeFalse()
        retrying.shouldBeTrue()
      }
      manager.takenOverContexts.map { it.path } shouldBe ["metrics"]
    }

    "a reclaim refused for a cause that can't clear should drop the path, which shows refused" {
      val clock = TestTimeSource()
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent, clock)
      manager.registerPath("metrics", METRICS_URL)
      manager.notePathNotice(freeNotice("metrics"))
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws
        RequestFailureException.fromProxy("registerPathOnProxy", "limit", PathRejectionCause.PATH_LIMIT_REACHED)

      manager.reclaimTakenOverPaths()

      manager["metrics"].shouldBeNull()
      manager.takenOverContexts.shouldBeEmpty()
      val failure = manager.pathFailures.getValue("metrics")
      failure.retrying.shouldBeFalse()
      failure.takenOver.shouldBeFalse()
    }

    // INVALID_AGENT means the proxy has already dropped this connection's context, so the connection is ending. The
    // takeover stays for the next connection to reclaim, as ProxyRegistry.tla's told does: dropped, the reconnect
    // would register the path without reclaim, and take it from the agent serving it.
    "a reclaim refused for an invalid agent should keep the path taken over for the next connection" {
      val clock = TestTimeSource()
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent, clock)
      manager.registerPath("metrics", METRICS_URL)
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws
        RequestFailureException.fromProxy("registerPathOnProxy", "Invalid agentId", PathRejectionCause.INVALID_AGENT)

      clock.tick(times = 1, step = 10.seconds) { manager.reclaimTakenOverPaths() }

      coVerify(exactly = 1) { grpc.reclaimPathOnProxy(any(), any(), any(), any()) }
      manager.takenOverContexts.map { it.path } shouldBe ["metrics"]
      manager.clear()
      manager.takenOverContexts.map { it.path } shouldBe ["metrics"]
    }

    // The path is kept for the next connection's reclaim, but the refusal went the way of one that drops a path: a WARN
    // on every try saying the agent wasn't retrying it, and a refusal in the activity feed, while the dashboard showed
    // it retrying (December 16 #29).
    "a reclaim refused for an invalid agent should log once at INFO that the next connection takes it back, and count" {
      val clock = TestTimeSource()
      val log = AgentActivityLog(capacity = 20)
      val agent = createMockAgent()
      every { agent.activityLog } returns log
      val counts = CountingAgentMetrics().also { it.installOn(agent) }
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent, clock)
      manager.registerPath("metrics", METRICS_URL)
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws
        RequestFailureException.fromProxy("registerPathOnProxy", "Invalid agentId", PathRejectionCause.INVALID_AGENT)

      val events =
        captureLogs<AgentPathManager>(Level.DEBUG) {
          clock.tick(times = 2, step = 1.minutes) { manager.reclaimTakenOverPaths() }
        }

      coVerify(exactly = 2) { grpc.reclaimPathOnProxy(any(), any(), any(), any()) }
      events.filter { it.level == Level.WARN }.map { it.formattedMessage }.shouldBeEmpty()
      events.filter { it.level == Level.INFO }.map { it.formattedMessage }.single() shouldContain
        "taking back /metrics on the next connection"
      counts.pathRejections.labelValues(agent.launchId, "invalid_agent").get() shouldBe 2.0
      log.snapshot().entries.none { it.kind == AgentActivityKind.PATH_REFUSED }.shouldBeTrue()
      manager.takenOverContexts.map { it.path } shouldBe ["metrics"]
    }

    // Registered the usual way, a taken-over discovered path would be taken back at once, on every reconcile.
    "reconcile should leave a taken-over discovered path to its reclaim, and keep an edit for it" {
      val agent = createMockAgent(agentHocon = "discovery.enabled = true")
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)
      manager.reconcileDiscoveredPaths([DiscoveredPath("d", "discovered", METRICS_URL, "{}")])
      manager.notePathNotice(takenNotice("discovered", "agent-east-copy"))

      manager.reconcileDiscoveredPaths([DiscoveredPath("d", "discovered", METRICS_URL, "{}")])
      manager.reconcileDiscoveredPaths([DiscoveredPath("d", "discovered", "http://edited/metrics", "{}")])

      coVerify(exactly = 1) { grpc.registerPathOnProxy("discovered", any(), any(), any()) }
      coVerify(exactly = 0) { grpc.unregisterPathOnProxy(any()) }
      manager.takenOverContexts.single().url shouldBe "http://edited/metrics"
      manager.pathFailures.getValue("discovered").takenOver.shouldBeTrue()
    }

    // The agent's word that another agent took the path can be stale, as when a notice crossed its own registration,
    // and skipping the call left the proxy sending it scrapes for a path it had dropped. The proxy refuses to
    // unregister a path it no longer maps to the agent, which is no news for a path taken over.
    "unregistering a taken-over path should still ask the proxy, and not warn when the proxy no longer maps it" {
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)
      manager.registerPath("metrics", METRICS_URL)
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
      coEvery { grpc.unregisterPathOnProxy(any()) } throws
        RequestFailureException("unregisterPathOnProxy() - proxy no longer maps /metrics to this agent")

      val warnings = captureLogs<AgentPathManager>(Level.WARN) { manager.unregisterPath("metrics") }

      coVerify(exactly = 1) { grpc.unregisterPathOnProxy("metrics") }
      warnings.shouldBeEmpty()
      manager["metrics"].shouldBeNull()
      manager.takenOverContexts.shouldBeEmpty()
      manager.pathFailures.shouldBeEmpty()
    }

    // A notice handled while the path was being unregistered left a taken-over entry for a path the agent no longer
    // had, shown on its dashboard until the next retry dropped it.
    "a notice that lands while the path is unregistered should leave no taken-over entry" {
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)
      manager.registerPath("metrics", METRICS_URL)
      coEvery { grpc.unregisterPathOnProxy(any()) } answers {
        manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
        unregisterPathResponse { valid = true }
      }

      manager.unregisterPath("metrics")

      manager.takenOverContexts.shouldBeEmpty()
      manager.pathFailures.shouldBeEmpty()
    }

    // The proxy's notice and its answer to the registration come on different streams, so the notice can come first.
    // Dropped as a notice about a path the agent didn't have, it left the path shown registered while another agent
    // held it.
    "a notice that arrives before the registration's answer should still mark the path taken over" {
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)
      coEvery { grpc.registerPathOnProxy(any(), any(), any(), any()) } answers {
        manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
        registerPathResponse {
          valid = true
          pathId = 1L
        }
      }

      manager.registerPath("metrics", METRICS_URL)

      manager.registeredPaths.shouldBeEmpty()
      manager.takenOverContexts.map { it.path } shouldBe ["metrics"]
    }

    "a notice that arrives before the proxy refuses the registration should be dropped" {
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)
      coEvery { grpc.registerPathOnProxy(any(), any(), any(), any()) } answers {
        manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
        throw RequestFailureException("registerPathOnProxy() - proxy rejected path /metrics")
      }

      shouldThrow<RequestFailureException> { manager.registerPath("metrics", METRICS_URL) }

      manager["metrics"].shouldBeNull()
      manager.takenOverContexts.shouldBeEmpty()
    }

    // Registered the usual way, the edit took the path back from the agent that took it before its notice came.
    "a discovery edit refused because another agent took the path meanwhile should leave it taken over, with the edit" {
      val agent = createMockAgent(agentHocon = "discovery.enabled = true")
      val grpc = agent.grpcService
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws
        heldRefusal("Path /discovered is served by agentId 7 (agent-b), of another launch")
      val manager = AgentPathManager(agent)
      manager.reconcileDiscoveredPaths([DiscoveredPath("d", "discovered", METRICS_URL, "{}")])
      val edited = [DiscoveredPath("d", "discovered", "http://edited/metrics", "{}")]

      manager.reconcileDiscoveredPaths(edited)
      manager.reconcileDiscoveredPaths(edited)

      coVerify(exactly = 1) { grpc.registerPathOnProxy("discovered", any(), any(), any()) }
      coVerify(exactly = 1) { grpc.reclaimPathOnProxy(any(), any(), any(), any()) }
      manager.registeredPaths.shouldBeEmpty()
      manager.takenOverContexts.single().url shouldBe "http://edited/metrics"
      manager.pathFailures.getValue("discovered").apply {
        takenOver.shouldBeTrue()
        reason.message shouldContain "agent-b"
      }
    }

    // The takeover is news once, from the proxy's notice, which follows the refusal. The agent had the path until then.
    "a discovery edit refused because another agent took the path should be logged as a takeover, then as taken back" {
      val agent = createMockAgent(agentHocon = "discovery.enabled = true")
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)
      manager.reconcileDiscoveredPaths(dMetrics)
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws heldRefusal()

      val warnings =
        captureLogs<AgentPathManager>(Level.WARN) {
          manager.reconcileDiscoveredPaths(editedDMetrics)
          manager.notePathNotice(takenNotice("d_metrics", "agent-east-copy"))
        }
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } returns registerPathResponse { valid = true }
      val lines =
        captureLogs<AgentPathManager>(Level.INFO) {
          manager.notePathNotice(freeNotice("d_metrics"))
          manager.reclaimTakenOverPaths()
        }

      warnings.single().formattedMessage shouldContain "Proxy gave path /d_metrics to agent-east-copy"
      lines.map { it.formattedMessage } shouldContain
        "Took back path /d_metrics from the agent that had taken it over"
    }

    // Until the proxy's notice names the holder, the path's holder is unknown, not gone: a second refusal, before the
    // notice came, showed it as having left. The proxy's refusal names the holder, so it is shown instead.
    "a path refused again before the proxy names its holder should still show the proxy's refusal" {
      val clock = TestTimeSource()
      val agent = createMockAgent(agentHocon = "discovery.enabled = true")
      val grpc = agent.grpcService
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws
        heldRefusal("Path /discovered is served by agentId 7 (agent-b), of another launch")
      val manager = AgentPathManager(agent, clock)
      manager.reconcileDiscoveredPaths([DiscoveredPath("d", "discovered", METRICS_URL, "{}")])
      manager.reconcileDiscoveredPaths([DiscoveredPath("d", "discovered", "http://edited/metrics", "{}")])

      clock += 10.seconds
      manager.reclaimTakenOverPaths()

      coVerify(exactly = 2) { grpc.reclaimPathOnProxy(any(), any(), any(), any()) }
      manager.pathFailures.getValue("discovered").reason.message.apply {
        this shouldContain "agent-b"
        this shouldNotContain "has left"
      }
    }

    // Waiting to take a path back isn't refused for good, so the connection mustn't end as one serving nothing.
    "a taken-over static path should still count as served" {
      val agent = createMockAgent(pathConfigsHocon = """{ name = m, path = metrics, url = "$METRICS_URL" }""")
      val manager = AgentPathManager(agent)
      manager.registerPaths()

      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))

      manager.servesNoStaticPath().shouldBeFalse()
    }

    // Forgotten at a reconnect, a taken-over path was registered again the usual way on the new connection, taking it
    // back from the agent holding it, which then did the same at its own next reconnect: behind nginx, whose idle
    // timeout cut the agent left without paths every minute, the two swapped the path about every 30 seconds.
    "a reconnect should keep a taken-over path, and forget the rest" {
      val agent = createMockAgent()
      val manager = AgentPathManager(agent)
      manager.registerPath("metrics", METRICS_URL)
      manager.registerPath("other", METRICS_URL)
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))

      manager.clear()

      manager["other"].shouldBeNull()
      manager.registeredPaths.shouldBeEmpty()
      manager.takenOverContexts.map { it.path } shouldBe ["metrics"]
      manager.pathFailures.getValue("metrics").apply {
        takenOver.shouldBeTrue()
        reason.message shouldContain "agent-east-copy"
      }
    }

    // The proxy may have freed the path while the agent was away, and its notice saying so went with the connection.
    // Tried at once, the reclaim takes the path back if it's free, or puts the agent on the proxy's waiting list.
    "after a reconnect, a taken-over path should be tried at once as a reclaim" {
      val clock = TestTimeSource()
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent, clock)
      manager.registerPath("metrics", METRICS_URL)
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } returns
        registerPathResponse {
          valid = true
          pathId = 2L
        }

      manager.clear()
      manager.reclaimTakenOverPaths()

      coVerify(exactly = 1) { grpc.reclaimPathOnProxy("metrics", any(), METRICS_URL, "STATIC") }
      manager.registeredPaths.map { it.path } shouldBe ["metrics"]
      manager["metrics"].shouldNotBeNull().pathId shouldBe 2L
    }

    // The reclaim task owns a taken-over path: registered at connect too, it would be tried twice, and a refusal while
    // the other agent holds it would also start the static retry task.
    "after a reconnect, registerPaths should leave a taken-over static path to its reclaim" {
      val (agent, grpc) = agentWithStaticPaths("metrics", "other")
      val manager = AgentPathManager(agent)
      manager.registerPaths()
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))

      manager.clear()
      manager.registerPaths()

      coVerify(exactly = 1) { grpc.registerPathOnProxy("metrics", any(), any(), any()) }
      coVerify(exactly = 2) { grpc.registerPathOnProxy("other", any(), any(), any()) }
      coVerify(exactly = 0) { grpc.reclaimPathOnProxy(any(), any(), any(), any()) }
      manager.hasRejectedStaticPaths.shouldBeFalse()
      manager.takenOverContexts.map { it.path } shouldBe ["metrics"]
    }

    // An agent whose every path another agent took stays connected to wait for them, as it did before the reconnect.
    "after a reconnect, an agent with every static path taken over should stay connected" {
      val (agent, _) = agentWithStaticPaths("metrics")
      val manager = AgentPathManager(agent)
      manager.registerPaths()
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))

      manager.clear()
      manager.registerPaths()

      manager.servesNoStaticPath().shouldBeFalse()
    }

    "after a reconnect, reconcile should leave a taken-over discovered path to its reclaim" {
      val agent = createMockAgent(agentHocon = "discovery.enabled = true")
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)
      manager.reconcileDiscoveredPaths([DiscoveredPath("d", "discovered", METRICS_URL, "{}")])
      manager.notePathNotice(takenNotice("discovered", "agent-east-copy"))

      manager.clear()
      manager.reconcileDiscoveredPaths([DiscoveredPath("d", "discovered", METRICS_URL, "{}")])

      coVerify(exactly = 1) { grpc.registerPathOnProxy("discovered", any(), any(), any()) }
      manager.takenOverContexts.map { it.path } shouldBe ["discovered"]
    }

    // The refusal drops the path, and with it went that another agent took it: the next connection registered the path
    // the usual way, taking it from the agent that serves it.
    "a taken-over path the proxy refused for good should be asked for only as a reclaim on the next connection" {
      val (agent, grpc) = agentWithStaticPaths("metrics", "other")
      val manager = AgentPathManager(agent)
      manager.registerPaths()
      manager.notePathNotice(freeNotice("metrics"))
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws notAuthorized()
      manager.reclaimTakenOverPaths()
      manager.takenOverContexts.shouldBeEmpty()

      manager.clear()
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws heldRefusal()
      manager.registerPaths()

      coVerify(exactly = 1) { grpc.registerPathOnProxy("metrics", any(), any(), any()) }
      coVerify(exactly = 2) { grpc.reclaimPathOnProxy("metrics", any(), any(), "STATIC") }
      manager.takenOverContexts.map { it.path } shouldBe ["metrics"]
      manager.registeredPaths.map { it.path } shouldBe ["other"]
    }

    // The reconcile tries a dropped path again as soon as its entry in the file changes, on the same connection.
    "a taken-over discovered path the proxy refused for good should be asked for only as a reclaim once it's edited" {
      val agent = createMockAgent(agentHocon = "discovery.enabled = true")
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)
      manager.reconcileDiscoveredPaths(dMetrics)
      manager.notePathNotice(freeNotice("d_metrics"))
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws notAuthorized()
      manager.reclaimTakenOverPaths()
      manager.takenOverContexts.shouldBeEmpty()

      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws heldRefusal()
      manager.reconcileDiscoveredPaths(editedDMetrics)

      coVerify(exactly = 1) { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) }
      coVerify(exactly = 1) { grpc.reclaimPathOnProxy("d_metrics", any(), "http://d/v2", "DISCOVERED") }
      manager.takenOverContexts.single().url shouldBe "http://d/v2"
    }

    // The second proxy gives the agent the path, which another agent may still serve at the first. Registered the usual
    // way there, it was taken from that agent.
    "a path lost at one proxy should be asked for only as a reclaim there, though another has given it back" {
      val (agent, grpc) = agentWithStaticPaths("metrics")
      val manager = AgentPathManager(agent)
      every { agent.proxyHost } returns "first:50051"
      manager.registerPaths()
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))

      every { agent.proxyHost } returns "second:50051"
      manager.clear()
      manager.registerPaths()
      manager.reclaimTakenOverPaths()
      manager.registeredPaths.map { it.path } shouldBe ["metrics"]

      every { agent.proxyHost } returns "first:50051"
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws heldRefusal()
      manager.clear()
      manager.registerPaths()

      coVerify(exactly = 1) { grpc.registerPathOnProxy(any(), any(), any(), any()) }
      coVerify(exactly = 2) { grpc.reclaimPathOnProxy("metrics", any(), any(), any()) }
      manager.takenOverContexts.map { it.path } shouldBe ["metrics"]
    }

    // The proxy's notice that names the agent can come too late for the connection to read, and a gateway may not know
    // its stream at all. Only the notice marked the second proxy, so once the first had given the path back, the agent
    // took it from the one serving it at the second.
    "a path refused as another agent's should be asked for only as a reclaim at that proxy, with no notice of it" {
      val (agent, grpc) = agentWithStaticPaths("metrics")
      val manager = AgentPathManager(agent)
      every { agent.proxyHost } returns "first:50051"
      manager.registerPaths()
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))

      every { agent.proxyHost } returns "second:50051"
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws heldRefusal()
      manager.clear()
      manager.registerPaths()
      manager.reclaimTakenOverPaths()

      every { agent.proxyHost } returns "first:50051"
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } returns registerPathResponse { valid = true }
      manager.clear()
      manager.registerPaths()
      manager.reclaimTakenOverPaths()
      manager.registeredPaths.map { it.path } shouldBe ["metrics"]

      every { agent.proxyHost } returns "second:50051"
      manager.clear()
      manager.registerPaths()

      coVerify(exactly = 1) { grpc.registerPathOnProxy(any(), any(), any(), any()) }
      coVerify(exactly = 3) { grpc.reclaimPathOnProxy("metrics", any(), any(), any()) }
    }

    // Each return was counted as a takeover, though no agent had taken anything since the first. The refusal says why
    // the path, which the agent served at the other proxy, isn't served here.
    "a path still held as the agent returns from another proxy should be logged as refused, not as taken over again" {
      val log = AgentActivityLog(capacity = 20)
      val (agent, grpc) = agentWithStaticPaths("metrics")
      every { agent.activityLog } returns log
      val counts = CountingAgentMetrics().also { it.installOn(agent) }
      val manager = AgentPathManager(agent)
      every { agent.proxyHost } returns "first:50051"
      manager.registerPaths()
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))

      val warnings =
        captureLogs<AgentPathManager>(Level.WARN) {
          repeat(2) {
            every { agent.proxyHost } returns "second:50051"
            coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } returns
              registerPathResponse { valid = true }
            manager.clear()
            manager.registerPaths()
            manager.reclaimTakenOverPaths()
            manager.registeredPaths.map { it.path } shouldBe ["metrics"]

            every { agent.proxyHost } returns "first:50051"
            coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws heldRefusal("held by another")
            manager.clear()
            manager.registerPaths()
            manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
          }
        }

      warnings.map { it.formattedMessage }.forEach { it shouldContain "Proxy rejected static path /metrics" }
      warnings shouldHaveSize 2
      counts.pathTakeovers.labelValues(agent.launchId).get() shouldBe 1.0
      log.snapshot().entries.count { it.kind == AgentActivityKind.PATH_TAKEN_OVER } shouldBe 1
      manager.pathFailures.getValue("metrics").reason.message shouldContain "agent-east-copy"

      // Another agent has the path by now, which is news
      manager.notePathNotice(takenNotice("metrics", "agent-west"))
      counts.pathTakeovers.labelValues(agent.launchId).get() shouldBe 2.0
    }

    // The agent that took the path holds it at each proxy the two fail over to, and the path never came back between.
    "a takeover should be counted once, though the same agent holds the path at another proxy too" {
      val (agent, grpc) = agentWithStaticPaths("metrics")
      val counts = CountingAgentMetrics().also { it.installOn(agent) }
      val manager = AgentPathManager(agent)
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws heldRefusal()
      every { agent.proxyHost } returns "first:50051"
      manager.registerPaths()
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))

      ["second:50051", "first:50051"].forEach { proxy ->
        every { agent.proxyHost } returns proxy
        manager.clear()
        manager.registerPaths()
        manager.reclaimTakenOverPaths()
        manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
      }

      counts.pathTakeovers.labelValues(agent.launchId).get() shouldBe 1.0
    }

    // No agent took the path from this one, which never had it.
    "a path the proxy refuses again on the next connection should be logged as one it had rejected, not as taken back" {
      val (manager, grpcService) = managerRejectingMetrics2()
      manager.registerPaths()
      manager.notePathNotice(freeNotice("metrics2"))
      coEvery { grpcService.reclaimPathOnProxy(any(), any(), any(), any()) } throws notAuthorized()
      manager.reclaimTakenOverPaths()
      manager.clear()
      coEvery { grpcService.reclaimPathOnProxy(any(), any(), any(), any()) } throws heldRefusal()
      manager.registerPaths()
      coEvery { grpcService.reclaimPathOnProxy(any(), any(), any(), any()) } returns
        registerPathResponse { valid = true }

      val lines =
        captureLogs<AgentPathManager>(Level.INFO) {
          manager.notePathNotice(freeNotice("metrics2"))
          manager.reclaimTakenOverPaths()
        }.map { it.formattedMessage }

      lines shouldContain "No agent serves path /metrics2 any more; registering it"
      lines shouldContain "Registered static path /metrics2 after the proxy had rejected it"
      lines.none { "back" in it }.shouldBeTrue()
    }

    // Asked for only as a reclaim from then on, the path would go to the agent that lost it first at every outage.
    "a path the proxy it was lost at has given back should be registered as before on the next connection" {
      val (agent, grpc) = agentWithStaticPaths("metrics")
      val manager = AgentPathManager(agent)
      manager.registerPaths()
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
      manager.clear()
      manager.registerPaths()
      manager.reclaimTakenOverPaths()
      manager.registeredPaths.map { it.path } shouldBe ["metrics"]

      manager.clear()
      manager.registerPaths()

      coVerify(exactly = 2) { grpc.registerPathOnProxy("metrics", any(), any(), any()) }
      coVerify(exactly = 1) { grpc.reclaimPathOnProxy(any(), any(), any(), any()) }
    }

    "a lost discovered path that leaves the file and returns should be registered as a new one is" {
      val agent = createMockAgent(agentHocon = "discovery.enabled = true")
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws notAuthorized()

      // Left while it's taken over, and then after the proxy refused it for good
      listOf(takenNotice("d_metrics", "agent-east-copy"), freeNotice("d_metrics")).forEach { notice ->
        manager.reconcileDiscoveredPaths(dMetrics)
        manager.notePathNotice(notice)
        if (notice.heldByAgentId.isEmpty())
          manager.reclaimTakenOverPaths()
        manager.reconcileDiscoveredPaths([])
      }
      manager.reconcileDiscoveredPaths(dMetrics)

      coVerify(exactly = 3) { grpc.registerPathOnProxy("d_metrics", any(), any(), any()) }
      coVerify(exactly = 1) { grpc.reclaimPathOnProxy(any(), any(), any(), any()) }
      manager.registeredPaths.map { it.path } shouldBe ["d_metrics"]
    }

    // The retry ends with the path taken over, not registered.
    "a lost static path whose retry finds another agent serving it should wait for it, and not be logged registered" {
      val (agent, grpc) = agentWithStaticPaths("metrics", "other")
      val clock = TestTimeSource()
      val manager = AgentPathManager(agent, clock)
      manager.registerPaths()
      manager.notePathNotice(freeNotice("metrics"))
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws notAuthorized()
      manager.reclaimTakenOverPaths()
      manager.clear()
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws
        RequestFailureException.fromProxy("registerPathOnProxy", "full", PathRejectionCause.PATH_BUDGET_FULL)
      manager.registerPaths()
      manager.hasRejectedStaticPaths.shouldBeTrue()
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws heldRefusal()

      val lines =
        captureLogs<AgentPathManager>(Level.INFO) { clock.tick(1, 10.seconds) { manager.retryRejectedStaticPaths() } }

      lines.map { it.formattedMessage }.filter { "after the proxy had rejected it" in it }.shouldBeEmpty()
      manager.hasRejectedStaticPaths.shouldBeFalse()
      manager.takenOverContexts.map { it.path } shouldBe ["metrics"]
    }

    // The reclaim loop sleeps while nothing is taken over, and while a path is, until its try is due, and a notice
    // wakes it from either. With both notices in before the loop first ran, it found the path due at once, and woke
    // from neither sleep.
    "the reclaim loop should take a freed path back as soon as it's told" {
      val agent = createMockAgent()
      val grpc = agent.grpcService
      val manager = AgentPathManager(agent)
      manager.registerPath("metrics", METRICS_URL)
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } returns
        registerPathResponse { valid = true }
      val passes = AtomicInt(0)
      val active = AtomicBoolean(true)

      coroutineScope {
        // Runs until it sleeps, with nothing taken over, until a notice.
        val loop =
          launch(start = CoroutineStart.UNDISPATCHED) {
            manager.reclaimTakenOverPathsWhile {
              passes.incrementAndFetch()
              active.load()
            }
          }
        passes.load() shouldBe 1

        // Woken, it finds the path's try due after rejectedPathRetrySecs (10s), and sleeps until then.
        manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
        eventually(5.seconds) { passes.load() shouldBe 2 }
        coVerify(exactly = 0) { grpc.reclaimPathOnProxy(any(), any(), any(), any()) }

        // Woken again, it takes the path back long before that.
        manager.notePathNotice(freeNotice("metrics"))
        eventually(5.seconds) { manager.registeredPaths.map { it.path } shouldBe ["metrics"] }
        active.store(false)
        loop.cancel()
      }
    }

    // ==================== A Connection Left Serving Nothing ====================

    // A manager whose only taken-over path, of [paths], is metrics, as after a reconnect: registerPaths left metrics to
    // the reclaim, whose try is due at once, and the proxy refuses the reclaim for a cause that can't clear. [rejected]
    // are the other paths the proxy refuses at that reconnect, for a cause that can.
    suspend fun reconnectedWithMetricsTakenOver(
      vararg paths: String,
      rejected: List<String> = [],
      agentHocon: String = "",
    ): Pair<AgentPathManager, AgentGrpcService> {
      val (agent, grpc) = agentWithStaticPaths("metrics", *paths, agentHocon = agentHocon)
      val manager = AgentPathManager(agent)
      manager.registerPaths()
      manager.notePathNotice(takenNotice("metrics", "agent-east-copy"))
      manager.clear()
      rejected.forEach { rejectPath(grpc, it, PathRejectionCause.HELD_BY_ANOTHER_IDENTITY) }
      manager.registerPaths()
      coEvery { grpc.reclaimPathOnProxy(any(), any(), any(), any()) } throws notAuthorized()
      return manager to grpc
    }

    // Runs the reclaim loop until the proxy has refused metrics' reclaim, which drops the path, and says whether the
    // loop is still running a moment after: it parks waiting for a notice while nothing is taken over. It polls the
    // manager, not the mock: coVerify runs what this thread's event loop has waiting, which could be the loop, and
    // would take the loop's calls for calls to verify.
    suspend fun reclaimLoopKeepsRunning(manager: AgentPathManager): Boolean =
      coroutineScope {
        manager.takenOverContexts shouldHaveSize 1
        val loop = launch { manager.reclaimTakenOverPathsWhile { true } }
        eventually(5.seconds) { manager.takenOverContexts.shouldBeEmpty() }
        delay(100.milliseconds)
        loop.isActive.also { loop.cancelAndJoin() }
      }

    // A taken-over static path the proxy then refused to give back for good was dropped, and the reclaim loop parked
    // waiting for a notice that would never come: an agent with no other static path, none waiting to be retried, and
    // no discovery stayed connected to a proxy serving none of its paths, never reconnecting or failing over
    // (November 26 #13). The loop now returns, which ends the connection, as the static retry task does.
    "the reclaim loop should return once a refusal that can't clear leaves the connection serving nothing" {
      val (manager, _) = reconnectedWithMetricsTakenOver()

      val warnings =
        captureLogs<AgentPathManager>(Level.WARN) {
          withTimeout(5.seconds) { manager.reclaimTakenOverPathsWhile { true } }
        }

      manager.takenOverContexts.shouldBeEmpty()
      manager.servesNothing.shouldBeTrue()
      warnings.filter { "ending the connection" in it.formattedMessage } shouldHaveSize 1
    }

    // The same stall with a second static path: rejected at the reconnect for a cause that can clear, then, on its
    // retry, for one that can't, so the retry task stopped while metrics still counted as served, taken over, and
    // idled.
    "the reclaim loop should return when it drops the last static path after the retry task gave up on the rest" {
      val (manager, grpc) = reconnectedWithMetricsTakenOver("other", rejected = ["other"])
      rejectPath(grpc, "other", PathRejectionCause.NOT_AUTHORIZED)
      manager.retryRejectedStaticPaths()
      manager.hasRejectedStaticPaths.shouldBeFalse()

      manager.servesNothing.shouldBeFalse()

      withTimeout(5.seconds) { manager.reclaimTakenOverPathsWhile { true } }

      manager.servesNothing.shouldBeTrue()
    }

    // The proxy's notice doesn't wait for pathMutex, so it can come between servesNothing's two reads, as it does here.
    // With paths read first, both missed the freed path, and the connection ended (December 27 #25).
    "a path freed while servesNothing looks for one should keep the connection" {
      val (agent, grpc) = agentWithStaticPaths("metrics")
      rejectPath(grpc, "metrics", PathRejectionCause.HELD_BY_ANOTHER_IDENTITY)
      val manager = spyk(AgentPathManager(agent))
      manager.registerPaths()
      every { manager.servesNoStaticPath() } answers {
        callOriginal().also { manager.notePathNotice(freeNotice("metrics")) }
      }

      manager.servesNothing.shouldBeFalse()
    }

    "the reclaim loop should keep the connection while another static path is registered" {
      val (manager, _) = reconnectedWithMetricsTakenOver("other")

      reclaimLoopKeepsRunning(manager).shouldBeTrue()
      manager.registeredPaths.map { it.path } shouldBe ["other"]
      manager.servesNothing.shouldBeFalse()
    }

    // The retry task registers that path once its rejection clears, or ends the connection itself once it can't.
    "the reclaim loop should keep the connection while another static path waits to be retried" {
      val (manager, _) = reconnectedWithMetricsTakenOver("other", rejected = ["other"])

      reclaimLoopKeepsRunning(manager).shouldBeTrue()
      manager.hasRejectedStaticPaths.shouldBeTrue()
      manager.servesNothing.shouldBeFalse()
    }

    // Discovery can register a path on this connection at any reconcile.
    "the reclaim loop should keep the connection with discovery on" {
      val (manager, _) = reconnectedWithMetricsTakenOver(agentHocon = "discovery.enabled = true")

      reclaimLoopKeepsRunning(manager).shouldBeTrue()
      manager.servesNoStaticPath().shouldBeTrue()
      manager.servesNothing.shouldBeFalse()
    }
  }
}

private const val METRICS_URL = "http://localhost:$PROXY_HTTP_PORT/metrics"

private fun takenNotice(
  path: String,
  holderName: String,
): PathNotice =
  pathNotice {
    this.path = path
    heldByAgentId = "holder-id"
    heldByAgentName = holderName
  }

private fun freeNotice(path: String): PathNotice = pathNotice { this.path = path }

// The proxy's refusal of a path another agent holds, for [reason]; a reclaim's, unless [cause] is another.
private fun heldRefusal(
  reason: String = "held",
  cause: PathRejectionCause = PathRejectionCause.HELD_BY_ANOTHER_AGENT,
): RequestFailureException = RequestFailureException.fromProxy("registerPathOnProxy", reason, cause)

// The proxy's refusal of a path the agent's identity isn't authorized for, which can't clear while it stays connected.
private fun notAuthorized(): RequestFailureException =
  RequestFailureException.fromProxy("registerPathOnProxy", "not authorized", PathRejectionCause.NOT_AUTHORIZED)

// An agent.filters entry's settings, whether they filter the path's metrics, and what its target is sent of a query, or
// null when they leave it alone.
private data class QueryLimitCase(
  val settings: String,
  val filtersMetrics: Boolean,
  val sent: String?,
)

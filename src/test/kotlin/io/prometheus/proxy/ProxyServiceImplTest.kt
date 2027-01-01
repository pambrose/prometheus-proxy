@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import brave.Span
import brave.handler.MutableSpan
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import com.google.protobuf.ByteString
import io.grpc.Context
import io.grpc.kotlin.GrpcContextElement
import io.grpc.Status
import io.grpc.StatusException
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import io.ktor.http.HttpStatusCode
import io.prometheus.Proxy
import io.prometheus.metrics.core.datapoints.CounterDataPoint
import io.prometheus.metrics.core.metrics.Counter
import io.prometheus.common.Messages.BLANK_PATH_MSG
import io.prometheus.common.ScrapeResults
import io.prometheus.common.ScrapeTracing
import io.prometheus.common.collectingScrapeTracing
import io.prometheus.common.awaitOnDaemonThread
import io.prometheus.common.ConfigVals
import io.prometheus.common.CountingProxyMetrics
import io.prometheus.common.captureLogs
import io.prometheus.common.levelsOf
import io.prometheus.common.reachableAfterGc
import io.prometheus.common.testConfigVals
import io.prometheus.common.DefaultObjects.EMPTY_INSTANCE
import io.prometheus.grpc.ChunkedScrapeResponse
import io.prometheus.grpc.PathRejectionCause
import io.prometheus.grpc.RegisterPathResponse
import io.prometheus.grpc.ScrapeRequest
import io.prometheus.grpc.ScrapeResponse
import io.prometheus.grpc.agentInfo
import io.prometheus.grpc.dashboardUpdate
import io.prometheus.grpc.relayHeader
import io.prometheus.grpc.relayPath
import io.prometheus.grpc.relayPaths
import io.prometheus.grpc.relayStart
import io.prometheus.grpc.scrapeNowReply
import io.prometheus.proxy.relay.AgentRelayRegistry
import io.prometheus.proxy.relay.RelayPacer
import io.prometheus.proxy.relay.RelayStreams
import io.prometheus.proxy.relay.RelayUpdateLimit
import io.prometheus.proxy.relay.relayLimits
import kotlin.time.Clock
import io.prometheus.grpc.chunkData
import io.prometheus.grpc.chunkedScrapeResponse
import io.prometheus.grpc.headerData
import io.prometheus.grpc.heartBeatRequest
import io.prometheus.grpc.pathMapSizeRequest
import io.prometheus.grpc.pathNotice
import io.prometheus.grpc.registerAgentRequest
import io.prometheus.grpc.registerPathRequest
import io.prometheus.grpc.scrapeResponse
import io.prometheus.grpc.summaryData
import io.prometheus.grpc.unregisterPathRequest
import io.prometheus.proxy.ProxyPathManager.PathRejection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.CRC32
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

@Suppress("LargeClass")
class ProxyServiceImplTest : StringSpec() {
  // The chunk-failure counters, stubbed individually so a test can tell which counter and stage label moved.
  private class ChunkFailureCounters {
    // Real collectors for the counters these tests don't check: a relaxed mock's labeled counter can't be incremented.
    val metrics = CountingProxyMetrics().metrics
    val chunkStage = mockk<CounterDataPoint>(relaxed = true)
    val summaryStage = mockk<CounterDataPoint>(relaxed = true)
    val abandoned = mockk<Counter>(relaxed = true)

    init {
      val validationFailures = mockk<Counter>(relaxed = true)
      every { metrics.chunkValidationFailures } returns validationFailures
      every { validationFailures.labelValues(ProxyMetrics.STAGE_CHUNK) } returns chunkStage
      every { validationFailures.labelValues(ProxyMetrics.STAGE_SUMMARY) } returns summaryStage
      every { metrics.chunkedTransfersAbandoned } returns abandoned
    }
  }

  // A scrape sent to [agent], which the HTTP handler tracks (or is about to track); its scrapeId is the one an
  // intruder aims at when [agent] is another agent.
  private fun victimScrape(agent: AgentContext = AgentContext("victim-host")) =
    ScrapeRequestWrapper(agent, "metrics", "", "", null, false)

  // A tracked scrape sent to [owner], as a mocked ScrapeRequestManager returns it.
  private fun trackedScrape(owner: AgentContext = mockk(relaxed = true)): ScrapeRequestWrapper =
    mockk<ScrapeRequestWrapper>(relaxed = true).also { every { it.agentContext } returns owner }

  // A test that checks what really happens to a scrape or a chunked transfer passes real managers (or spies on them);
  // the rest get relaxed mocks.
  private fun createMockProxy(
    transportFilterDisabled: Boolean = false,
    dashboardAgentScreens: Boolean = false,
    isRunning: Boolean = true,
    // Still inside Proxy.startUp(): the gRPC server is up and taking agents, but the proxy isn't RUNNING yet.
    isStarting: Boolean = false,
    // Real collectors behind a relaxed mock: a relaxed mock's labeled counter can't be incremented.
    metrics: ProxyMetrics = CountingProxyMetrics().metrics,
    scrapeRequestManager: ScrapeRequestManager? = null,
    agentContextManager: AgentContextManager? = null,
    configVals: ConfigVals.Proxy2 = DEFAULT_CONFIG_VALS,
  ): Proxy {
    val mockProxy = mockk<Proxy>(relaxed = true)

    // The options and the mocked managers are the child mocks MockK makes for the proxy's properties, stubbed through
    // chains, so a test's own chained every { proxy.agentContextManager.x } adds to these stubs, and no read of a
    // property is recorded for a test's verify to count. Had this returned mocks of its own, every { proxy.x } returns
    // mock, each chain would swap in a fresh relaxed child without them (docs/TESTING.md).
    every { mockProxy.options.transportFilterDisabled } returns transportFilterDisabled
    every { mockProxy.options.dashboardAgentScreens } returns dashboardAgentScreens
    if (agentContextManager != null) {
      every { mockProxy.agentContextManager } returns agentContextManager
    } else {
      // A relaxed Boolean is false, which would read as a transfer already under way or already removed, or as a
      // connect over maxAgentsPerIdentity.
      every { mockProxy.agentContextManager.putChunkedContext(any(), any()) } returns true
      every { mockProxy.agentContextManager.removeChunkedContext(any(), any()) } returns true
      every { mockProxy.agentContextManager.addAgentContextWithinLimit(any(), any()) } returns true
    }
    // A relaxed mock answers a non-null rejection, which would refuse every path before addPath.
    every { mockProxy.pathManager.formRejection(any(), any(), any()) } returns null
    if (scrapeRequestManager != null) {
      every { mockProxy.scrapeRequestManager } returns scrapeRequestManager
    } else {
      every { mockProxy.scrapeRequestManager.containsScrapeRequest(any()) } returns true
      // Every scrapeId is tracked, for an agent with no bound identity, which a call with no connection agentId owns.
      every { mockProxy.scrapeRequestManager.getScrapeRequest(any()) } returns trackedScrape()
      // A relaxed Boolean is false, which would read as every chunk past the in-flight result budget.
      every { mockProxy.scrapeRequestManager.chargeChunk(any(), any()) } returns true
    }

    every { mockProxy.proxyConfigVals } returns configVals
    every { mockProxy.streamKeepalive } returns 30.seconds
    every { mockProxy.metrics(any<ProxyMetrics.() -> Unit>()) } answers {
      val block = firstArg<ProxyMetrics.() -> Unit>()
      block(metrics)
    }
    every { mockProxy.isRunning } returns isRunning
    every { mockProxy.isStartingOrRunning } returns (isRunning || isStarting)

    return mockProxy
  }

  // A mocked proxy whose path manager is real, with the given limits, and a real agent context it can find: what a
  // test of the path checks registerPath runs needs.
  private fun proxyWithRealPathManager(
    maxPathLength: Int = 0,
    maxTargetUrlLength: Int = 0,
    maxAgentFieldLength: Int = 0,
    scrapeRequestManager: ScrapeRequestManager? = null,
  ): Pair<Proxy, AgentContext> {
    val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager)
    every { proxy.maxPathLength } returns maxPathLength
    every { proxy.maxTargetUrlLength } returns maxTargetUrlLength
    every { proxy.maxAgentFieldLength } returns maxAgentFieldLength
    every { proxy.pathManager } returns ProxyPathManager(proxy, isTestMode = true)
    val agentContext = AgentContext("remote-addr")
    every { proxy.agentContextManager.getAgentContext(agentContext.agentId) } returns agentContext
    return proxy to agentContext
  }

  // A mocked proxy with the given agent field limits (0, a relaxed mock's answer, is unlimited) and a real agent
  // context it can find, so a test can read back what registerAgent stored.
  private fun proxyWithRealAgentContext(
    maxAgentFieldLength: Int = 0,
    maxAgentProxyEndpoints: Int = 0,
  ): Pair<Proxy, AgentContext> {
    val proxy = createMockProxy()
    every { proxy.maxAgentFieldLength } returns maxAgentFieldLength
    every { proxy.maxAgentProxyEndpoints } returns maxAgentProxyEndpoints
    val agentContext = AgentContext("remote-addr")
    every { proxy.agentContextManager.getAgentContext(agentContext.agentId) } returns agentContext
    return proxy to agentContext
  }

  // An agent context whose relay pacer lets two messages through at once, then ten a second, recording each wait.
  private class PacedAgent {
    private val clock = TestTimeSource()
    val waits = mutableListOf<Duration>()
    val context =
      AgentContext(
        remoteAddr = "paced",
        relayPacer =
          RelayPacer(perSecond = 10, burst = 2, timeSource = clock) {
            waits += it
            clock += it
          },
      )
  }

  // A mocked proxy with agent screens [on], a real relay registry, and a real context it can find, which is registered
  // with the registry as an agent that offers the relay.
  private fun proxyWithRelay(
    on: Boolean = true,
    transportFilterDisabled: Boolean = false,
  ): Triple<Proxy, AgentContext, AgentRelayRegistry> {
    val proxy = createMockProxy(transportFilterDisabled = transportFilterDisabled, dashboardAgentScreens = on)
    val registry = AgentRelayRegistry(relayLimits(0), 0, Clock.System)
    every { proxy.relayRegistry } returns registry
    val agentContext = AgentContext("remote-addr")
    every { proxy.agentContextManager.getAgentContext(agentContext.agentId) } returns agentContext
    return Triple(proxy, agentContext, registry)
  }

  private fun relayRequest(
    agentId: String,
    launch: String = "launch-1",
    relay: Boolean = true,
  ) = registerAgentRequest {
    this.agentId = agentId
    agentName = "relay-agent"
    launchId = launch
    dashboardRelay = relay
  }

  // A scrape request for [context]'s agent whose forward span is [span], queued for the agent's stream.
  private suspend fun forwardedRequest(
    context: AgentContext,
    span: Span,
  ): ScrapeRequestWrapper =
    ScrapeRequestWrapper(
      agentContext = context,
      pathVal = "metrics",
      encodedQueryParamsVal = "",
      authHeaderVal = "",
      acceptVal = null,
      debugEnabledVal = false,
      traceSpan = span,
    ).also { context.writeScrapeRequest(it) }

  // What each response stream logs at ERROR, up to its "(): ", when its flow ends with [failure] on [proxy].
  private suspend fun streamErrors(
    proxy: Proxy,
    failure: Throwable,
  ): List<String> {
    val service = ProxyServiceImpl(proxy)
    return captureLogs<ProxyServiceImpl> {
      service.writeResponsesToProxy(flow { throw failure }) shouldBe EMPTY_INSTANCE
      service.writeChunkedResponsesToProxy(flow { throw failure }) shouldBe EMPTY_INSTANCE
    }.filter { it.level == Level.ERROR }.map { it.formattedMessage.substringBefore("(): ") }
  }

  // A real activity feed for this mock proxy, which it returns.
  private fun Proxy.withActivityLog() = ActivityLog(100).also { every { activityLog } returns it }

  init {
    // Frees the calls MockK recorded, so many here that later specs would run short of heap (docs/TESTING.md).
    afterTest { clearAllMocks() }

    "connectAgent should succeed when transportFilterDisabled matches" {
      val proxy = createMockProxy(transportFilterDisabled = false)
      val service = ProxyServiceImpl(proxy)

      val result = service.connectAgent(EMPTY_INSTANCE)

      result shouldBe EMPTY_INSTANCE
      verify { proxy.metrics(any<ProxyMetrics.() -> Unit>()) }
    }

    // Announcing the connection's context moved to ProxyServerInterceptor, which sees every authenticated call, not
    // just this one (October #26); ProxyServerInterceptorTest and ProxyGrpcServiceTest cover it.

    "connectAgent should throw StatusException with FAILED_PRECONDITION when transportFilterDisabled mismatch" {
      val proxy = createMockProxy(transportFilterDisabled = true)
      val service = ProxyServiceImpl(proxy)

      // Before the fix, this threw RequestFailureException (a plain Exception), which gRPC
      // converted to Status.UNKNOWN on the wire. The agent never saw the RequestFailureException
      // type — it received StatusRuntimeException(UNKNOWN), taking the wrong error-handling path.
      // After the fix, a StatusException with FAILED_PRECONDITION is thrown, which gRPC preserves
      // on the wire so the agent receives the correct status code and description.
      val exception = shouldThrow<StatusException> {
        service.connectAgent(EMPTY_INSTANCE)
      }

      exception.status.code shouldBe Status.Code.FAILED_PRECONDITION
      exception.status.description shouldContain "do not have matching transportFilterDisabled config values"
    }

    // Tests the transport filter security mechanism: when transportFilterDisabled=true on both
    // proxy and agent, a direct gRPC connection is established without the transport filter.
    // This creates an AgentContext that tracks the agent's state throughout its connection lifetime.
    "connectAgentWithTransportFilterDisabled should create agent context" {
      val proxy = createMockProxy(transportFilterDisabled = true)
      val agentContextSlot = slot<AgentContext>()

      every { proxy.agentContextManager.addAgentContextWithinLimit(capture(agentContextSlot), any()) } returns true

      val service = ProxyServiceImpl(proxy)
      val result = service.connectAgentWithTransportFilterDisabled(EMPTY_INSTANCE)

      result.agentId.isNotEmpty().shouldBeTrue()
      agentContextSlot.isCaptured.shouldBeTrue()
      agentContextSlot.captured.agentId shouldBe result.agentId

      verify { proxy.agentContextManager.addAgentContextWithinLimit(any(), any()) }
      verify { proxy.metrics(any<ProxyMetrics.() -> Unit>()) }
    }

    "connectAgentWithTransportFilterDisabled should throw StatusException with FAILED_PRECONDITION when mismatch" {
      val proxy = createMockProxy(transportFilterDisabled = false)
      val service = ProxyServiceImpl(proxy)

      val exception = shouldThrow<StatusException> {
        service.connectAgentWithTransportFilterDisabled(EMPTY_INSTANCE)
      }

      exception.status.code shouldBe Status.Code.FAILED_PRECONDITION
      exception.status.description shouldContain "do not have matching transportFilterDisabled config values"
    }

    "registerAgent should succeed with valid agent context" {
      val proxy = createMockProxy()
      val mockAgentContext = mockk<AgentContext>(relaxed = true)
      val testAgentId = "test-agent-123"

      every { mockAgentContext.agentId } returns testAgentId
      every { proxy.agentContextManager.getAgentContext(testAgentId) } returns mockAgentContext

      val request = registerAgentRequest {
        agentId = testAgentId
        agentName = "test-agent"
        hostName = "test-host"
        launchId = "launch-123"
        consolidated = false
      }

      val service = ProxyServiceImpl(proxy)
      val response = service.registerAgent(request)

      response.valid.shouldBeTrue()
      response.agentId shouldBe testAgentId

      verify { mockAgentContext.assignProperties(request) }
      verify { mockAgentContext.markActivityTime(false) }
    }

    // Service discovery shows each path's agent name, and an agent registering again on a connection that serves paths
    // may name itself otherwise, so its response is built again; and the dashboard learns the agent's name from
    // AgentRegistered, since AgentConnected came before the agent said who it is.
    "registerAgent should have service discovery rebuilt for an agent serving paths, and announce it as registered" {
      val (proxy, agentContext) = proxyWithRealPathManager()
      // Read through a local: a chained verify would count every read of proxy.eventBus as a call.
      val eventBus = proxy.eventBus
      val service = ProxyServiceImpl(proxy)
      service.registerPath(
        registerPathRequest {
          agentId = agentContext.agentId
          path = "metrics"
        },
      ).valid.shouldBeTrue()
      val version = proxy.pathManager.pathMapVersion

      service.registerAgent(
        registerAgentRequest {
          agentId = agentContext.agentId
          agentName = "renamed"
        },
      ).valid.shouldBeTrue()

      proxy.pathManager.pathMapVersion shouldBe version + 1
      verify(exactly = 1) { eventBus.emit(ProxyEvent.AgentRegistered(agentContext.agentId)) }
    }

    // The dashboard names the identity an agent registered as. Recorded in either transport-filter mode, apart from
    // authIdentityName, which binds the context and is set only with the filter disabled.
    "registerAgent should record the identity the call authenticated as, without binding the context to it" {
      val (proxy, agentContext) = proxyWithRealAgentContext()
      val identity = AgentIdentity("east", ByteArray(0), [])
      val request = registerAgentRequest { agentId = agentContext.agentId }

      val response = withIdentity(identity) { ProxyServiceImpl(proxy).registerAgent(request) }

      response.valid.shouldBeTrue()
      agentContext.identityName shouldBe "east"
      agentContext.authIdentityName shouldBe ""
    }

    "registerAgent should put the agent's connect in the activity feed, with where it came from" {
      val (proxy, agentContext) = proxyWithRealAgentContext()
      val log = proxy.withActivityLog()
      val request =
        registerAgentRequest {
          agentId = agentContext.agentId
          agentName = "agent-east"
          hostName = "worker-3"
        }

      withIdentity(AgentIdentity("east", ByteArray(0), [])) {
        ProxyServiceImpl(proxy).registerAgent(request)
      }.valid.shouldBeTrue()

      log.entries().single().apply {
        kind shouldBe ActivityKind.AGENT_CONNECTED
        agentName shouldBe "agent-east"
        identity shouldBe "east"
        detail shouldBe "From remote-addr, host worker-3"
      }
    }

    // A denied path goes in the activity feed through the path manager's noteRejection, as every rejection does, which
    // says each once however often the agent retries.
    "a path an identity may not register should be noted as a rejection" {
      val (proxy, agentContext) = proxyWithRealAgentContext()
      val pathManager = proxy.pathManager
      val request =
        registerPathRequest {
          agentId = agentContext.agentId
          path = "team_b_metrics"
        }

      withIdentity(AgentIdentity("team_a", ByteArray(0), ["team_a_*"])) {
        ProxyServiceImpl(proxy).registerPath(request)
      }.rejectionCause shouldBe PathRejectionCause.NOT_AUTHORIZED

      verify {
        pathManager.noteRejection(
          agentContext,
          "team_b_metrics",
          "Agent identity 'team_a' is not authorized to register path /team_b_metrics",
          PathRejectionCause.NOT_AUTHORIZED,
        )
      }
    }

    "registerAgent with agent auth off should record no identity" {
      val (proxy, agentContext) = proxyWithRealAgentContext()

      ProxyServiceImpl(proxy).registerAgent(
        registerAgentRequest {
        agentId = agentContext.agentId
      },
      ).valid.shouldBeTrue()

      agentContext.identityName shouldBe ""
    }

    // December 16 review #2: a scrape's in-flight slot and result were charged to the identity its agent registered
    // as, which only registerAgent sets, so a connection that registered paths with its token and never called
    // registerAgent had its scrapes counted under no identity, outside its identity's share of either. A scrape counts
    // against the identity its path was registered under, which the path budgets count against too.
    "a scrape of a path registered without registerAgent should count against the path's identity" {
      val (proxy, agentContext) = proxyWithRealPathManager()
      val manager = ScrapeRequestManager()
      every { proxy.scrapeRequestManager } returns manager
      withIdentity(AgentIdentity("team_a", ByteArray(0), ["team_a_*"])) {
        ProxyServiceImpl(proxy).registerPath(
          registerPathRequest {
            agentId = agentContext.agentId
            path = "team_a_metrics"
          },
        )
      }.valid.shouldBeTrue()
      val info = proxy.pathManager.getAgentContextInfo("team_a_metrics").shouldNotBeNull()

      coroutineScope {
        val scrape =
          async {
            ScrapeBodies.of(proxy).use {
              ScrapeDispatch.submitScrapeRequests(info, proxy, ScrapeSpec("team_a_metrics"), it)
            }
          }
        val wrapper = agentContext.readScrapeRequest().shouldNotBeNull()
        val chunkKept = manager.chargeChunk(wrapper, 10L)
        val inFlight = ["team_a", ""].map { manager.inFlightFor(it) }
        val held = ["team_a", ""].map { manager.resultBytes.heldBy(it) }
        manager.assignScrapeResults(
          ScrapeResults(
            srAgentId = agentContext.agentId,
            srScrapeId = wrapper.scrapeId,
            srValidResponse = true,
            srStatusCode = 200,
            srContentAsText = "metric 1",
          ),
        ) { true }

        chunkKept.shouldBeTrue()
        inFlight shouldBe [1, 0]
        held shouldBe [10L, 0L]
        scrape.await().single().statusCode shouldBe HttpStatusCode.OK
      }
      manager.inFlightFor("team_a") shouldBe 0
    }

    // October #23: the name, host name, launch ID, and endpoint list an agent reports were stored whole, bounded only
    // by gRPC's 4 MiB message limit, and repeated for every path the agent serves: in logs, service discovery, the
    // dashboard, and /debug. They are now cut to proxy.internal limits; the agent stays registered.
    "registerAgent should cut over-long agent-reported fields to the proxy.internal limits" {
      val (proxy, agentContext) = proxyWithRealAgentContext(maxAgentFieldLength = 256, maxAgentProxyEndpoints = 4)
      val request =
        registerAgentRequest {
          agentId = agentContext.agentId
          agentName = "n".repeat(10_000)
          hostName = "h".repeat(10_000)
          launchId = "l".repeat(10_000)
          proxyEndpoints += List(100) { "proxy-$it:" + "9".repeat(1_000) }
          currentEndpointIndex = 1
        }

      val response = ProxyServiceImpl(proxy).registerAgent(request)

      response.valid.shouldBeTrue()
      agentContext.agentName shouldBe "n".repeat(256)
      agentContext.hostName shouldBe "h".repeat(256)
      agentContext.launchId shouldBe "l".repeat(256)
      agentContext.proxyEndpoints.size shouldBe 4
      agentContext.proxyEndpoints.forEach { it.length shouldBe 256 }
      agentContext.proxyEndpoints.first() shouldStartWith "proxy-0:"
      agentContext.currentEndpointIndex shouldBe 1
    }

    // Masked before the cut, which could drop the "@" the login ends at
    "registerAgent should keep no login in an endpoint, even one that's cut" {
      val (proxy, agentContext) = proxyWithRealAgentContext(maxAgentFieldLength = 16)
      val request =
        registerAgentRequest {
          agentId = agentContext.agentId
          proxyEndpoints +=
            ["proxy-a:50051", "[bob:hunter2@proxy-b:50051]:50051", "eve:${"hunter2".repeat(9)}@proxy-c:1"]
        }

      ProxyServiceImpl(proxy).registerAgent(request).valid.shouldBeTrue()

      agentContext.proxyEndpoints shouldBe ["proxy-a:50051", "***@proxy-b:5005", "***@proxy-c:1"]
    }

    "registerAgent should warn about the fields it cut without logging their values" {
      val (proxy, agentContext) = proxyWithRealAgentContext(maxAgentFieldLength = 16, maxAgentProxyEndpoints = 2)
      val longName = "agent-name-" + "x".repeat(5_000)
      val warnings =
        captureLogs<ProxyServiceImpl> {
          ProxyServiceImpl(proxy).registerAgent(
            registerAgentRequest {
              agentId = agentContext.agentId
              agentName = longName
              hostName = "short"
              proxyEndpoints += ["a:1", "b:2", "c:3"]
            },
          )
        }.filter { it.level == Level.WARN }.map { it.formattedMessage }

      val warning = warnings.single()
      warning shouldStartWith "Agent ${agentContext.agentId} registered with "
      warning shouldContain "agentName"
      warning shouldContain "5011"
      warning shouldContain "proxyEndpoints"
      warning shouldNotContain "hostName"
      warning shouldNotContain "x".repeat(16)
    }

    // November #16: the name, host name, and launch ID were cut (October #23) but not escaped, and "Connected to"
    // logged them at INFO, so an agent could forge whole log lines with CR/LF in its name.
    "registerAgent should log an agent name with CR/LF escaped, leaving no raw line break in any message" {
      val (proxy, agentContext) = proxyWithRealAgentContext(maxAgentFieldLength = 256)
      val messages =
        captureLogs("io.prometheus.proxy") {
          ProxyServiceImpl(proxy).registerAgent(
            registerAgentRequest {
              agentId = agentContext.agentId
              agentName = "agent\r\n12:00:00.000 INFO  [ProxyServiceImpl.kt:177] - Connected to forged"
              hostName = "host\nforged"
              launchId = "launch\rforged"
            },
          )
        }.map { it.formattedMessage }

      messages.single { it.startsWith("Connected to") } shouldContain "agent\\r\\n12:00:00.000"
      messages.filter { it.contains('\r') || it.contains('\n') }.shouldBeEmpty()
    }

    // A cut never ends on the first half of a surrogate pair, which would leave an unpaired surrogate to encode.
    "registerAgent should not split a surrogate pair when it cuts a field" {
      val (proxy, agentContext) = proxyWithRealAgentContext(maxAgentFieldLength = 4)
      ProxyServiceImpl(proxy).registerAgent(
        registerAgentRequest {
          agentId = agentContext.agentId
          agentName = "abc😀def"
        },
      )

      agentContext.agentName shouldBe "abc"
    }

    "registerAgent should keep agent-reported fields whole within the limits, or when the limits are off" {
      val within = "w".repeat(256)
      for (limit in [256, 0]) {
        val (proxy, agentContext) = proxyWithRealAgentContext(
          maxAgentFieldLength = limit,
          maxAgentProxyEndpoints = limit,
        )
        val warnings =
          captureLogs<ProxyServiceImpl> {
            ProxyServiceImpl(proxy).registerAgent(
              registerAgentRequest {
                agentId = agentContext.agentId
                agentName = within
                hostName = within
                launchId = within
                proxyEndpoints += List(16) { within }
              },
            )
          }.filter { it.level == Level.WARN }

        agentContext.agentName shouldBe within
        agentContext.hostName shouldBe within
        agentContext.launchId shouldBe within
        agentContext.proxyEndpoints shouldBe List(16) { within }
        warnings.shouldBeEmpty()
      }
    }

    "registerAgent should fail with missing agent context" {
      val proxy = createMockProxy()
      val testAgentId = "missing-agent-123"

      every { proxy.agentContextManager.getAgentContext(testAgentId) } returns null

      val request = registerAgentRequest {
        agentId = testAgentId
        agentName = "test-agent"
      }

      val service = ProxyServiceImpl(proxy)
      val response = service.registerAgent(request)

      response.valid.shouldBeFalse()
      response.reason shouldContain "Invalid agentId"
    }

    "registerPath should succeed with valid agent context" {
      val proxy = createMockProxy()
      val mockAgentContext = mockk<AgentContext>(relaxed = true)
      val testAgentId = "test-agent-123"
      val testPath = "/metrics"
      val testLabels = "job=\"test\""

      every { mockAgentContext.agentId } returns testAgentId
      every { proxy.agentContextManager.getAgentContext(testAgentId) } returns mockAgentContext
      val pathManager = proxy.pathManager
      every { pathManager.addPath(testPath, testLabels, mockAgentContext) } returns null
      // The answer is the agent's own count, never the proxy's (December 4 audit, #30).
      every { pathManager.pathCountFor(testAgentId) } returns 5
      every { pathManager.pathMapSize } returns 42

      val request = registerPathRequest {
        agentId = testAgentId
        path = testPath
        labels = testLabels
      }

      val service = ProxyServiceImpl(proxy)
      val response = service.registerPath(request)

      response.valid.shouldBeTrue()
      response.pathId shouldNotBe -1
      response.pathCount shouldBe 5

      verify { pathManager.addPath(testPath, testLabels, mockAgentContext) }
      verify { mockAgentContext.markActivityTime(false) }
    }

    // Bug #11: registerPath should propagate the actual failure reason from addPath,
    // not always say "Invalid agentId" which is misleading for consolidated mismatch.
    "registerPath should include addPath failure reason when path registration rejected" {
      val proxy = createMockProxy()
      val mockAgentContext = mockk<AgentContext>(relaxed = true)
      val testAgentId = "test-agent-consolidated"
      val testPath = "/metrics"
      val rejectionReason = "Consolidated agent rejected for non-consolidated path /metrics"

      every { mockAgentContext.agentId } returns testAgentId
      every { proxy.agentContextManager.getAgentContext(testAgentId) } returns mockAgentContext
      val pathManager = proxy.pathManager
      every { pathManager.addPath(testPath, any(), mockAgentContext) } returns
        PathRejection(rejectionReason, cause = PathRejectionCause.CONSOLIDATION_MISMATCH)
      every { pathManager.pathMapSize } returns 0

      val request = registerPathRequest {
        agentId = testAgentId
        path = testPath
      }

      val service = ProxyServiceImpl(proxy)
      val response = service.registerPath(request)

      response.valid.shouldBeFalse()
      response.pathId shouldBe -1
      // Before the fix, this was "Invalid agentId: test-agent-consolidated (registerPath)"
      response.reason shouldBe rejectionReason
      response.reason shouldContain "Consolidated"
      // The agent decides from the cause whether to retry, so addPath's cause must reach the response.
      response.rejectionCause shouldBe PathRejectionCause.CONSOLIDATION_MISMATCH
    }

    "registerPath should say Invalid agentId when agent context is missing" {
      val proxy = createMockProxy()
      val testAgentId = "missing-agent-456"

      every { proxy.agentContextManager.getAgentContext(testAgentId) } returns null
      every { proxy.pathManager.pathMapSize } returns 0

      val request = registerPathRequest {
        agentId = testAgentId
        path = "/metrics"
      }

      val service = ProxyServiceImpl(proxy)
      val response = service.registerPath(request)

      response.valid.shouldBeFalse()
      response.pathId shouldBe -1
      response.reason shouldContain "Invalid agentId"
      response.reason shouldContain testAgentId
      response.rejectionCause shouldBe PathRejectionCause.INVALID_AGENT
    }

    // Feature 3: when an identity is attached to the gRPC context, registerPath enforces its path
    // patterns. A path outside the identity's patterns is rejected before addPath is ever called.
    "registerPath should deny a path the agent identity is not authorized for" {
      val proxy = createMockProxy()
      val mockAgentContext = mockk<AgentContext>(relaxed = true)
      val testAgentId = "team-a-agent"
      val deniedPath = "team_b_metrics"

      // Capture the manager in a local so the exactly=0 verify checks addPath only, not the
      // pathManager getter (which is legitimately called for pathMapSize in the response).
      val pathManager = proxy.pathManager
      every { mockAgentContext.agentId } returns testAgentId
      every { proxy.agentContextManager.getAgentContext(testAgentId) } returns mockAgentContext
      every { pathManager.pathMapSize } returns 0

      val identity = AgentIdentity("team_a", ByteArray(0), ["team_a_*"])
      val request = registerPathRequest {
        agentId = testAgentId
        path = deniedPath
      }

      val response = withIdentity(identity) { ProxyServiceImpl(proxy).registerPath(request) }

      response.valid.shouldBeFalse()
      response.pathId shouldBe -1
      response.reason shouldContain "not authorized"
      response.reason shouldContain "team_a"
      response.rejectionCause shouldBe PathRejectionCause.NOT_AUTHORIZED
      // addPath must not be called when authorization fails.
      verify(exactly = 0) { pathManager.addPath(any(), any(), any(), any()) }
      verify { mockAgentContext.markActivityTime(false) }
    }

    "registerPath should allow a path the agent identity is authorized for" {
      val proxy = createMockProxy()
      val mockAgentContext = mockk<AgentContext>(relaxed = true)
      val testAgentId = "team-a-agent"
      val allowedPath = "team_a_metrics"

      every { mockAgentContext.agentId } returns testAgentId
      every { proxy.agentContextManager.getAgentContext(testAgentId) } returns mockAgentContext
      val pathManager = proxy.pathManager
      every {
        pathManager.addPath(allowedPath, any(), mockAgentContext, match { it.identityName == "team_a" })
      } returns null
      every { pathManager.pathMapSize } returns 1

      val identity = AgentIdentity("team_a", ByteArray(0), ["team_a_*"])
      val request = registerPathRequest {
        agentId = testAgentId
        path = allowedPath
      }

      val response = withIdentity(identity) { ProxyServiceImpl(proxy).registerPath(request) }

      response.valid.shouldBeTrue()
      // The caller's identity reaches addPath, which lets only the same identity take over a live agent's path.
      verify { pathManager.addPath(allowedPath, any(), mockAgentContext, match { it.identityName == "team_a" }) }
    }

    // October #22: the identity's globs saw the path before its length was checked, and a glob with several stars,
    // matched as a backtracking regex, took seconds on a 512-character path it didn't match. A path over
    // maxPathLength is now refused before any glob sees it.
    "registerPath should refuse an over-long path before the identity's globs see it".config(timeout = 10.seconds) {
      val (proxy, agentContext) = proxyWithRealPathManager(maxPathLength = 512)
      val identity = AgentIdentity("team_a", ByteArray(0), ["*_*_*_*_metrics"])
      val request =
        registerPathRequest {
          agentId = agentContext.agentId
          path = "_".repeat(4096)
        }

      val response =
        awaitOnDaemonThread { runBlocking { withIdentity(identity) { ProxyServiceImpl(proxy).registerPath(request) } } }

      response.valid.shouldBeFalse()
      response.rejectionCause shouldBe PathRejectionCause.INVALID_PATH
      response.reason shouldContain "maxPathLength"
    }

    // The cheap form checks run before authorization too, so a path no identity could register is refused for what
    // it is rather than as unauthorized.
    "registerPath should refuse a multi-segment path as INVALID_PATH before authorizing it" {
      val (proxy, agentContext) = proxyWithRealPathManager()
      val identity = AgentIdentity("team_a", ByteArray(0), ["team_a_*"])
      val response =
        withIdentity(identity) {
          ProxyServiceImpl(proxy).registerPath(
            registerPathRequest {
              agentId = agentContext.agentId
              path = "team_b/metrics"
            },
          )
        }

      response.rejectionCause shouldBe PathRejectionCause.INVALID_PATH
      response.reason shouldContain "is one segment"
    }

    // November #12: a path's target URL and source were stored whole, bounded only by gRPC's 4 MiB message limit, and
    // shown on every dashboard push and /debug page, so about 100 registrations exhausted the chart's heap. The URL is
    // now cut to maxTargetUrlLength and the source to maxAgentFieldLength; the path still registers.
    "registerPath should store a huge target URL and path source cut to the proxy.internal limits" {
      val (proxy, agentContext) = proxyWithRealPathManager(maxTargetUrlLength = 2048, maxAgentFieldLength = 256)
      val response =
        ProxyServiceImpl(proxy).registerPath(
          registerPathRequest {
            agentId = agentContext.agentId
            path = "metrics"
            targetUrl = "http://target:9100/" + "u".repeat(1 shl 20)
            pathSource = "s".repeat(1 shl 20)
          },
        )

      response.valid.shouldBeTrue()
      val info = proxy.pathManager.getAgentContextInfo("metrics").shouldNotBeNull()
      info.targetUrl.length shouldBe 2048
      info.targetUrl shouldStartWith "http://target:9100/uuu"
      info.pathSource shouldBe "s".repeat(256)
    }

    // November #16: a path with a line break passed every check -- a glob's '*' matches line terminators by design --
    // and was logged at INFO whole, so an agent could forge log lines. No scrape can reach such a path, so it's refused
    // as invalid before the identity's globs see it, and the refusal shows it escaped.
    "registerPath should refuse a path with a line break as INVALID_PATH, and log it escaped" {
      val (proxy, agentContext) = proxyWithRealPathManager(maxPathLength = 512)
      val identity = AgentIdentity("team_a", ByteArray(0), ["team_a_*"])
      lateinit var response: RegisterPathResponse
      val messages =
        captureLogs("io.prometheus.proxy") {
          response =
            withIdentity(identity) {
              ProxyServiceImpl(proxy).registerPath(
                registerPathRequest {
                  agentId = agentContext.agentId
                  path = "team_a_x\n12:00:00.000 WARN forged"
                },
              )
            }
        }.map { it.formattedMessage }

      response.valid.shouldBeFalse()
      response.rejectionCause shouldBe PathRejectionCause.INVALID_PATH
      response.reason shouldContain "team_a_x\\n12:00"
      response.reason shouldNotContain "\n"
      proxy.pathManager.pathMapSize shouldBe 0
      messages.single { "team_a_x" in it } shouldNotContain "\n"
    }

    // A blank path reached addPath, whose require() threw, and the agent got an UNKNOWN status instead of a rejection.
    "registerPath should refuse a blank path as INVALID_PATH" {
      val (proxy, agentContext) = proxyWithRealPathManager()
      val response =
        ProxyServiceImpl(proxy).registerPath(
          registerPathRequest {
            agentId = agentContext.agentId
            path = "  "
          },
        )

      response.valid.shouldBeFalse()
      response.rejectionCause shouldBe PathRejectionCause.INVALID_PATH
    }

    // With maxPathLength off, a denied path can still be long: the WARN and the reason show only its start, as the
    // path manager's own rejections do. Both used to carry the path whole, on every call.
    "registerPath should show a denied path truncated in its log line and reason" {
      val (proxy, agentContext) = proxyWithRealPathManager(maxPathLength = 0)
      val identity = AgentIdentity("team_a", ByteArray(0), ["team_a_*"])
      val deniedPath = "team_b_" + "x".repeat(10_000)
      lateinit var response: RegisterPathResponse
      val warnings =
        captureLogs<ProxyServiceImpl> {
          response =
            withIdentity(identity) {
              ProxyServiceImpl(proxy).registerPath(
                registerPathRequest {
                  agentId = agentContext.agentId
                  path = deniedPath
                },
              )
            }
        }.map { it.formattedMessage }.filter { "denied registration" in it }

      response.rejectionCause shouldBe PathRejectionCause.NOT_AUTHORIZED
      response.reason shouldContain "/team_b_xxx"
      response.reason shouldNotContain deniedPath
      response.reason.length shouldBeLessThan 200
      warnings.single().length shouldBeLessThan 200
    }

    // ==================== agentId / connection binding ====================
    //
    // Path authorization checks the identity against request.path, but the AgentContext being acted
    // on came from the caller-supplied request.agentId. agentIds are sequential integers that the
    // proxy echoes back to each client, so an authenticated agent could enumerate its neighbors and
    // pass a *victim's* agentId while presenting its own valid token — registering paths against the
    // victim's context, unregistering the victim's paths, or draining the victim's scrape queue.
    // The connection's true agentId now rides the gRPC Context and every RPC rejects a mismatch.

    "registerPath should reject a request whose agentId is not the connection's" {
      val proxy = createMockProxy()
      val victimContext = mockk<AgentContext>(relaxed = true)
      val attackerAgentId = "attacker-agent"
      val victimAgentId = "victim-agent"

      val pathManager = proxy.pathManager
      every { victimContext.agentId } returns victimAgentId
      every { proxy.agentContextManager.getAgentContext(victimAgentId) } returns victimContext
      every { pathManager.pathMapSize } returns 0
      every { pathManager.pathCountFor(victimAgentId) } returns 7

      // The attacker is authorized for team_a_* and asks for a team_a_* path, so the identity check
      // passes — only the agentId binding stands between it and the victim's context.
      val identity = AgentIdentity("team_a", ByteArray(0), ["team_a_*"])
      val request = registerPathRequest {
        agentId = victimAgentId
        path = "team_a_metrics"
      }

      val response =
        withIdentity(identity) { onConnection(attackerAgentId) { ProxyServiceImpl(proxy).registerPath(request) } }

      response.valid.shouldBeFalse()
      response.rejectionCause shouldBe PathRejectionCause.BINDING_MISMATCH
      response.pathId shouldBe -1
      response.reason shouldContain "does not match"
      // Nor is the attacker told how many paths the victim serves.
      response.pathCount shouldBe 0
      // The victim's context must never be handed to addPath.
      verify(exactly = 0) { pathManager.addPath(any(), any(), any(), any()) }
    }

    "registerPath should allow a request whose agentId is the connection's" {
      val proxy = createMockProxy()
      val mockAgentContext = mockk<AgentContext>(relaxed = true)
      val testAgentId = "own-agent"
      val allowedPath = "team_a_metrics"

      every { mockAgentContext.agentId } returns testAgentId
      every { mockAgentContext.hold } returns ConnectionHold()
      every { proxy.agentContextManager.getAgentContext(testAgentId) } returns mockAgentContext
      val pathManager = proxy.pathManager
      every { pathManager.addPath(allowedPath, any(), mockAgentContext) } returns null
      every { pathManager.pathMapSize } returns 1

      val request = registerPathRequest {
        agentId = testAgentId
        path = allowedPath
      }

      val response = onConnection(testAgentId) { ProxyServiceImpl(proxy).registerPath(request) }

      response.valid.shouldBeTrue()
      verify { pathManager.addPath(allowedPath, any(), mockAgentContext) }
    }

    "unregisterPath should reject a request whose agentId is not the connection's" {
      val proxy = createMockProxy()
      val victimContext = mockk<AgentContext>(relaxed = true)
      val pathManager = proxy.pathManager
      val victimAgentId = "victim-agent"

      every { proxy.agentContextManager.getAgentContext(victimAgentId) } returns victimContext

      val request = unregisterPathRequest {
        agentId = victimAgentId
        path = "team_b_metrics"
      }

      val response = onConnection("attacker-agent") { ProxyServiceImpl(proxy).unregisterPath(request) }

      response.valid.shouldBeFalse()
      response.reason shouldContain "does not match"
      // unregisterPath checks no path globs, and the victim's context has no bound identity, so the connection's
      // agentId check is the only guard here.
      coVerify(exactly = 0) { pathManager.removePath(any(), any()) }
    }

    // It answered the proxy's count, and then the victim's (December 4 audit, #30).
    "pathMapSize should answer 0 for a request whose agentId is not the connection's" {
      val proxy = createMockProxy()
      every { proxy.agentContextManager.getAgentContext("victim-agent") } returns mockk<AgentContext>(relaxed = true)
      every { proxy.pathManager.pathCountFor("victim-agent") } returns 7

      val response =
        onConnection("attacker-agent") {
          ProxyServiceImpl(proxy).pathMapSize(pathMapSizeRequest { agentId = "victim-agent" })
        }

      response.pathCount shouldBe 0
    }

    "registerAgent should reject a request whose agentId is not the connection's" {
      val proxy = createMockProxy()
      val victimContext = mockk<AgentContext>(relaxed = true)
      val victimAgentId = "victim-agent"

      every { proxy.agentContextManager.getAgentContext(victimAgentId) } returns victimContext

      val request = registerAgentRequest {
        agentId = victimAgentId
        agentName = "spoofed-name"
        hostName = "spoofed-host"
      }

      val response = onConnection("attacker-agent") { ProxyServiceImpl(proxy).registerAgent(request) }

      response.valid.shouldBeFalse()
      response.reason shouldContain "does not match"
      // The victim's identifying metadata must not be overwritten.
      verify(exactly = 0) { victimContext.assignProperties(any(), any()) }
    }

    "readRequestsFromProxy should reject a request whose agentId is not the connection's" {
      val proxy = createMockProxy()
      val victimContext = mockk<AgentContext>(relaxed = true)
      val victimAgentId = "victim-agent"

      every { victimContext.agentId } returns victimAgentId
      // Bounded so an unfixed build exits the stream loop instead of draining the queue forever.
      every { victimContext.isValid() } returnsMany [true, false]
      every { proxy.agentContextManager.getAgentContext(victimAgentId) } returns victimContext

      val request = agentInfo { agentId = victimAgentId }

      val exception =
        onConnection("attacker-agent") {
          shouldThrow<StatusException> { ProxyServiceImpl(proxy).readRequestsFromProxy(request).collect {} }
        }

      exception.status.code shouldBe Status.PERMISSION_DENIED.code
      // Draining the victim's scrape queue must not happen.
      coVerify(exactly = 0) { victimContext.readScrapeRequest() }
    }

    // ==================== Path Notice and Reclaim Tests ====================

    "registerPath should pass the reclaim flag to addPath" {
      val proxy = createMockProxy()
      val mockAgentContext = mockk<AgentContext>(relaxed = true)
      every { mockAgentContext.agentId } returns "reclaiming-agent"
      every { proxy.agentContextManager.getAgentContext("reclaiming-agent") } returns mockAgentContext
      val pathManager = proxy.pathManager
      every { pathManager.addPath("metrics", any(), mockAgentContext, any()) } returns null

      ProxyServiceImpl(proxy).registerPath(
        registerPathRequest {
          agentId = "reclaiming-agent"
          path = "metrics"
          reclaim = true
        },
      )

      verify { pathManager.addPath("metrics", any(), mockAgentContext, match { it.reclaim }) }
    }

    "registerAgent should grant the relay only to an agent that offers it, on a proxy with agent screens on" {
      // Agent screens on, the agent offering the relay, and whether it's granted.
      [Triple(true, true, true), Triple(true, false, false), Triple(false, true, false)].forEach {
        val (on, offers, granted) = it
        val (proxy, context, registry) = proxyWithRelay(on = on)
        val response = ProxyServiceImpl(proxy).registerAgent(relayRequest(context.agentId, relay = offers))
        response.dashboardRelay shouldBe granted
        registry.tabs().map { tab -> tab.launch } shouldBe if (granted) ["launch-1"] else []
      }
    }

    "registerAgent should not grant the relay to a context removed while it registered" {
      val (proxy, context, _) = proxyWithRelay()
      val registry = spyk(AgentRelayRegistry(relayLimits(0), 0, Clock.System))
      every { proxy.relayRegistry } returns registry
      every { registry.register(any(), any(), any(), any()) } answers {
        callOriginal().also { context.invalidate() }
      }

      val response = ProxyServiceImpl(proxy).registerAgent(relayRequest(context.agentId))

      response.dashboardRelay.shouldBeFalse()
      registry.tabs().shouldBeEmpty()
      verify { registry.removed(context.agentId) }
    }

    "registerAgent should refuse the relay when the registry refuses the launch" {
      val (proxy, context, registry) = proxyWithRelay()

      val response = ProxyServiceImpl(proxy).registerAgent(relayRequest(context.agentId, "not a launch id!"))

      response.valid.shouldBeTrue()
      response.dashboardRelay.shouldBeFalse()
      registry.tabs().shouldBeEmpty()
    }

    // With agent auth off, an agent reconnecting after its connection went half-open registers while the proxy still
    // holds the old one. Refused the relay at registration, it had none for the whole new connection; granted it, its
    // streams wait out the old one, each ending at once, normally, so its relay counts and logs no failure, and the
    // relay comes up once it's gone (December 16 review, #16).
    "registerAgent should grant the relay to an agent whose launch its earlier connection still holds" {
      val (proxy, old, registry) = proxyWithRelay()
      val service = ProxyServiceImpl(proxy)
      service.registerAgent(relayRequest(old.agentId)).dashboardRelay.shouldBeTrue()
      val reconnected = AgentContext("remote-addr")
      every { proxy.agentContextManager.getAgentContext(reconnected.agentId) } returns reconnected

      service.registerAgent(relayRequest(reconnected.agentId)).dashboardRelay.shouldBeTrue()

      // While the old connection is held, the request stream ends at once, and the update stream too, unread.
      withTimeoutOrNull(2.seconds) {
        service.readDashboardRequestsFromProxy(agentInfo { agentId = reconnected.agentId }).toList()
      }.shouldNotBeNull().shouldBeEmpty()
      var collected = false
      onConnection(reconnected.agentId) {
        service.writeDashboardUpdatesToProxy(flow { collected = true })
      } shouldBe EMPTY_INSTANCE
      collected.shouldBeFalse()

      // The old connection goes, and the relay's next streams take the launch.
      registry.removed(old.agentId)
      registry.viewers(mapOf("launch-1" to 1))
      withTimeoutOrNull(2.seconds) {
        service.readDashboardRequestsFromProxy(agentInfo { agentId = reconnected.agentId }).first()
      }.shouldNotBeNull().hasWatch().shouldBeTrue()
      registry.page("launch-1").shouldNotBeNull().connected.shouldBeTrue()
    }

    "readDashboardRequestsFromProxy should send the registry's requests, and a keepalive when idle" {
      val (proxy, context, registry) = proxyWithRelay()
      every { proxy.streamKeepalive } returns 50.milliseconds
      ProxyServiceImpl(proxy).registerAgent(relayRequest(context.agentId))
      registry.viewers(mapOf("launch-1" to 1))
      val service = ProxyServiceImpl(proxy)

      val seen =
        withTimeoutOrNull(2.seconds) {
          service.readDashboardRequestsFromProxy(agentInfo { agentId = context.agentId }).take(2).toList()
        }.shouldNotBeNull()

      seen[0].hasWatch().shouldBeTrue()
      seen[1].keepalive.shouldBeTrue()
    }

    "readDashboardRequestsFromProxy should end when the agent is removed" {
      val (proxy, context, registry) = proxyWithRelay()
      ProxyServiceImpl(proxy).registerAgent(relayRequest(context.agentId))
      val flow = ProxyServiceImpl(proxy).readDashboardRequestsFromProxy(agentInfo { agentId = context.agentId })

      coroutineScope {
        val ended = launch { flow.collect {} }
        registry.openUpdates(context.agentId)
        eventually(5.seconds) { registry.page("launch-1")?.relayUp shouldBe true }
        registry.removed(context.agentId)
        withTimeoutOrNull(2.seconds) { ended.join() }.shouldNotBeNull()
      }
    }

    "readDashboardRequestsFromProxy should end the relay for a launch it never registered" {
      val (proxy, context, _) = proxyWithRelay()

      withTimeoutOrNull(2.seconds) {
        ProxyServiceImpl(proxy).readDashboardRequestsFromProxy(agentInfo { agentId = context.agentId }).toList()
      }.shouldNotBeNull().shouldBeEmpty()
    }

    "writeDashboardUpdatesToProxy should apply updates for the connection's agent and skip keepalives" {
      val (proxy, context, registry) = proxyWithRelay()
      ProxyServiceImpl(proxy).registerAgent(relayRequest(context.agentId))
      registry.viewers(mapOf("launch-1" to 1))
      val update = dashboardUpdate { start = relayStart { header = relayHeader { } } }
      val end = dashboardUpdate { this.end = com.google.protobuf.Empty.getDefaultInstance() }
      val keepalive = dashboardUpdate { keepalive = true }
      registry.openRequests(context.agentId)

      onConnection(context.agentId) {
        ProxyServiceImpl(proxy).writeDashboardUpdatesToProxy(flowOf(keepalive, update, end, keepalive)) shouldBe
          EMPTY_INSTANCE
      }

      registry.page("launch-1").shouldNotBeNull().stateAt.shouldNotBeNull()
      // The stream's end took the relay down.
      registry.page("launch-1")!!.relayUp.shouldBeFalse()
    }

    // Paced, a stream past its burst waits for its rate, holding its next message unread, so gRPC slows the agent
    // (December 4 audit, #2); its keepalives count, each a parse.
    // The pacer is the agent's (AgentContext.relayPacer), given here through a context of its own that the streams'
    // lookup returns, with a burst of two at ten a second, its waits recorded.
    "a dashboard update stream should be paced, its opening and keepalives and all" {
      val (proxy, context, _) = proxyWithRelay()
      ProxyServiceImpl(proxy).registerAgent(relayRequest(context.agentId))
      val paced = PacedAgent()
      val streams = RelayStreams(proxy, 30.seconds, { _, _ -> paced.context }, { "" })

      onConnection(context.agentId) {
        streams.writeUpdates(List(4) { dashboardUpdate { keepalive = true } }.asFlow())
      }

      // The opening and the first keepalive take the burst; each keepalive after waits its tenth of a second.
      paced.waits shouldBe [100.milliseconds, 100.milliseconds, 100.milliseconds]
    }

    // An agent closing its stream and opening another, in a loop, would otherwise have a fresh burst each time.
    "an update stream opened again should start no new burst, the agent's streams sharing its pacer" {
      val (proxy, context, _) = proxyWithRelay()
      ProxyServiceImpl(proxy).registerAgent(relayRequest(context.agentId))
      val paced = PacedAgent()
      val streams = RelayStreams(proxy, 30.seconds, { _, _ -> paced.context }, { "" })

      onConnection(context.agentId) {
        streams.writeUpdates(flowOf(dashboardUpdate { keepalive = true }))
        paced.waits.shouldBeEmpty()
        streams.writeUpdates(flowOf(dashboardUpdate { keepalive = true }))
      }

      paced.waits shouldBe [100.milliseconds, 100.milliseconds]
    }

    "writeDashboardUpdatesToProxy should bring the relay up when the stream opens, before any update" {
      val (proxy, context, registry) = proxyWithRelay()
      ProxyServiceImpl(proxy).registerAgent(relayRequest(context.agentId))
      registry.openRequests(context.agentId)
      var upDuringStream = false

      onConnection(context.agentId) {
        ProxyServiceImpl(proxy).writeDashboardUpdatesToProxy(
          flow {
            emit(dashboardUpdate { keepalive = true })
            upDuringStream = registry.page("launch-1")?.relayUp == true
          },
        )
      }

      upDuringStream.shouldBeTrue()
    }

    "writeDashboardUpdatesToProxy should end with INVALID_ARGUMENT on an update the registry refuses" {
      val (proxy, context, _) = proxyWithRelay()
      ProxyServiceImpl(proxy).registerAgent(relayRequest(context.agentId))
      // A reply to a Scrape now nobody asked for is dropped, so an update the registry refuses is one for a gone agent:
      // removed as the stream's first update arrives.
      val exception =
        onConnection(context.agentId) {
          shouldThrow<StatusException> {
            ProxyServiceImpl(proxy).writeDashboardUpdatesToProxy(
              flow {
                proxy.relayRegistry.removed(context.agentId)
                emit(dashboardUpdate { scrapeNow = scrapeNowReply { requestId = 1 } })
              },
            )
          }
        }

      exception.status.code shouldBe Status.Code.INVALID_ARGUMENT
    }

    // A stream the proxy granted no relay ends before gRPC parses an update (December 4 audit, #1): the flow is never
    // collected, so no message is asked for.
    "writeDashboardUpdatesToProxy should refuse the stream, reading no update, with agent screens off" {
      val (proxy, context, _) = proxyWithRelay(on = false)
      var collected = false

      val exception =
        onConnection(context.agentId) {
          shouldThrow<StatusException> {
            ProxyServiceImpl(proxy).writeDashboardUpdatesToProxy(flow { collected = true })
          }
        }

      exception.status.code shouldBe Status.Code.FAILED_PRECONDITION
      collected.shouldBeFalse()
    }

    "writeDashboardUpdatesToProxy should refuse the stream, reading no update, for an agent granted no relay" {
      val (proxy, context, registry) = proxyWithRelay()
      ProxyServiceImpl(proxy).registerAgent(relayRequest(context.agentId, relay = false))
      var collected = false

      val exception =
        onConnection(context.agentId) {
          shouldThrow<StatusException> {
            ProxyServiceImpl(proxy).writeDashboardUpdatesToProxy(flow { collected = true })
          }
        }

      exception.status.code shouldBe Status.Code.FAILED_PRECONDITION
      collected.shouldBeFalse()
      registry.tabs().shouldBeEmpty()
    }

    "writeDashboardUpdatesToProxy without a transport filter should refuse an agent granted no relay" {
      val (proxy, context, _) = proxyWithRelay(transportFilterDisabled = true)

      val exception =
        shouldThrow<StatusException> {
          ProxyServiceImpl(proxy).writeDashboardUpdatesToProxy(
            flowOf(
              dashboardUpdate {
                agentId = context.agentId
                keepalive = true
              },
            ),
          )
        }

      exception.status.code shouldBe Status.Code.FAILED_PRECONDITION
    }

    "writeDashboardUpdatesToProxy should refuse an update past the relay's message limit" {
      val (proxy, context, registry) = proxyWithRelay()
      ProxyServiceImpl(proxy).registerAgent(relayRequest(context.agentId))
      registry.openRequests(context.agentId)

      val exception =
        onConnection(context.agentId) {
          shouldThrow<StatusException> {
            ProxyServiceImpl(proxy).writeDashboardUpdatesToProxy(flowOf(RelayUpdateLimit.OVERSIZED))
          }
        }

      exception.status.code shouldBe Status.Code.RESOURCE_EXHAUSTED
    }

    // Without the filter, the first message, the agent's opening keepalive, fixes the agent and brings the relay up.
    "writeDashboardUpdatesToProxy without a filter should bring the relay up at a first keepalive naming the agent" {
      val (proxy, context, registry) = proxyWithRelay(transportFilterDisabled = true)
      ProxyServiceImpl(proxy).registerAgent(relayRequest(context.agentId))
      registry.openRequests(context.agentId)
      var relayedDuringStream = false

      ProxyServiceImpl(proxy).writeDashboardUpdatesToProxy(
        flow {
          emit(
            dashboardUpdate {
              agentId = context.agentId
              keepalive = true
            },
          )
          relayedDuringStream = registry.isRelayed("launch-1")
        },
      )

      relayedDuringStream.shouldBeTrue()
      registry.isRelayed("launch-1").shouldBeFalse()
    }

    // Every agent names itself in every message, so a stream whose first names none isn't an agent's, and would go on
    // with its messages parsed for nothing (December 4 audit, #1).
    "writeDashboardUpdatesToProxy without a filter should refuse a first message naming no agent, a keepalive too" {
      listOf(
        dashboardUpdate { keepalive = true },
        dashboardUpdate { paths = relayPaths { paths += relayPath { path = "metrics" } } },
      ).forEach { first ->
        val (proxy, context, registry) = proxyWithRelay(transportFilterDisabled = true)
        ProxyServiceImpl(proxy).registerAgent(relayRequest(context.agentId))
        registry.openRequests(context.agentId)

        val exception =
          shouldThrow<StatusException> {
            ProxyServiceImpl(proxy).writeDashboardUpdatesToProxy(flowOf(first))
          }

        exception.status.code shouldBe Status.Code.INVALID_ARGUMENT
        registry.page("launch-1").shouldNotBeNull().relayUp.shouldBeFalse()
      }
    }

    "writeDashboardUpdatesToProxy without a transport filter should refuse a second agent's update" {
      val (proxy, context, _) = proxyWithRelay(transportFilterDisabled = true)
      val other = AgentContext("other-addr")
      every { proxy.agentContextManager.getAgentContext(other.agentId) } returns other
      ProxyServiceImpl(proxy).registerAgent(relayRequest(context.agentId))

      val exception =
        shouldThrow<StatusException> {
          ProxyServiceImpl(proxy).writeDashboardUpdatesToProxy(
            flowOf(
              dashboardUpdate {
                agentId = context.agentId
                keepalive = true
              },
              dashboardUpdate {
                agentId = context.agentId
                scrapeNow = scrapeNowReply { requestId = 1 }
              },
              dashboardUpdate {
                agentId = other.agentId
                scrapeNow = scrapeNowReply { requestId = 2 }
              },
            ),
          )
        }

      exception.status.code shouldBe Status.Code.PERMISSION_DENIED
    }

    "writeDashboardUpdatesToProxy without a transport filter should refuse an agent the caller is not bound to" {
      val (proxy, _, _) = proxyWithRelay(transportFilterDisabled = true)
      val context = AgentContext("bound-addr", authIdentityName = "owner")
      every { proxy.agentContextManager.getAgentContext(context.agentId) } returns context
      val exception =
        shouldThrow<StatusException> {
          ProxyServiceImpl(proxy).writeDashboardUpdatesToProxy(
            flowOf(
              dashboardUpdate {
              agentId = context.agentId
              scrapeNow = scrapeNowReply { requestId = 1 }
            },
            ),
          )
        }

      // Answered as an agent the proxy doesn't know (December 4 audit, #30).
      exception.status.code shouldBe Status.Code.NOT_FOUND
    }

    "readPathNoticesFromProxy should emit the context's path notices" {
      val proxy = createMockProxy()
      val context = AgentContext("remote")
      every { proxy.agentContextManager.getAgentContext(context.agentId) } returns context
      val notice = pathNotice {
        path = "metrics"
        heldByAgentId = "taker"
        heldByAgentName = "taker-name"
      }
      context.queuePathNotice(notice)

      ProxyServiceImpl(proxy).readPathNoticesFromProxy(agentInfo { agentId = context.agentId }).first() shouldBe notice
    }

    // A stream that sends nothing is closed by a reverse proxy in front of the proxy, such as nginx after its
    // grpc_read_timeout, and its end ends the agent's connection. A notice with no path keeps it open.
    "readPathNoticesFromProxy should send a keepalive while no notice comes" {
      val proxy = createMockProxy()
      val context = AgentContext("remote")
      every { proxy.agentContextManager.getAgentContext(context.agentId) } returns context

      val first =
        ProxyServiceImpl(proxy.also { every { it.streamKeepalive } returns 50.milliseconds })
          .readPathNoticesFromProxy(agentInfo { agentId = context.agentId })
          .first()

      first.path shouldBe ""
    }

    // Between scrapes this stream carries nothing, so a reverse proxy in front of the proxy, such as nginx with its
    // default 60s timeouts, closed it and ended the agent's connection: one not scraped for a minute reconnected each
    // minute.
    "readRequestsFromProxy should send a keepalive to an agent that takes them while no scrape request comes" {
      val (proxy, context) = proxyWithRealAgentContext()
      context.assignProperties(registerAgentRequest { streamKeepalives = true })

      val first =
        ProxyServiceImpl(proxy.also { every { it.streamKeepalive } returns 50.milliseconds })
          .readRequestsFromProxy(agentInfo { agentId = context.agentId })
          .first()

      first.keepalive.shouldBeTrue()
    }

    // An agent predating them would take a keepalive for a scrape request.
    "readRequestsFromProxy should send no keepalive to an agent that predates them" {
      val (proxy, context) = proxyWithRealAgentContext()

      val first =
        withTimeoutOrNull(300.milliseconds) {
          ProxyServiceImpl(proxy.also { every { it.streamKeepalive } returns 50.milliseconds })
            .readRequestsFromProxy(agentInfo { agentId = context.agentId })
            .first()
        }

      first.shouldBeNull()
    }

    // A keepalive is for the reverse proxy alone: nothing to assign, and no agent activity.
    "writeResponsesToProxy should ignore a keepalive" {
      val proxy = createMockProxy()

      ProxyServiceImpl(proxy).writeResponsesToProxy(flowOf(scrapeResponse { keepalive = true }))

      verify(exactly = 0) { proxy.scrapeRequestManager.assignScrapeResults(any(), any()) }
    }

    "writeChunkedResponsesToProxy should ignore a keepalive, without warning about a message with no part" {
      val proxy = createMockProxy()

      val warnings =
        captureLogs<ProxyServiceImpl>(Level.WARN) {
          ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(flowOf(chunkedScrapeResponse { keepalive = true }))
        }

      warnings.shouldBeEmpty()
    }

    // The agent sends its keepalives as often as the proxy says, so whoever runs the reverse proxy in front of the
    // proxy tunes both directions with proxy.internal.streamKeepAliveSecs.
    "registerAgent should tell the agent how often to send keepalives, as the proxy is configured" {
      val (proxy, context) = proxyWithRealAgentContext()
      every { proxy.streamKeepalive } returns 20.seconds

      val response = ProxyServiceImpl(proxy).registerAgent(registerAgentRequest { agentId = context.agentId })

      response.valid.shouldBeTrue()
      response.streamKeepaliveMillis shouldBe 20_000L
    }

    // proxy.internal.streamKeepAliveSecs = 0: nothing on either stream to the agent, and the agent is told to send
    // none.
    "with keepalives off, the proxy should send none and tell the agent to send none" {
      val (proxy, context) = proxyWithRealAgentContext()
      context.assignProperties(registerAgentRequest { streamKeepalives = true })
      val service = ProxyServiceImpl(proxy.also { every { it.streamKeepalive } returns Duration.ZERO })

      service.registerAgent(registerAgentRequest { agentId = context.agentId }).streamKeepaliveMillis shouldBe 0L
      val agentInfo = agentInfo { agentId = context.agentId }
      withTimeoutOrNull(300.milliseconds) { service.readRequestsFromProxy(agentInfo).first() }.shouldBeNull()
      withTimeoutOrNull(300.milliseconds) { service.readPathNoticesFromProxy(agentInfo).first() }.shouldBeNull()
    }

    // The stream ends with the context; with the transport filter disabled, readRequestsFromProxy removes it.
    "readPathNoticesFromProxy should end once the context is invalidated, without removing it" {
      val proxy = createMockProxy(transportFilterDisabled = true)
      val context = AgentContext("remote")
      every { proxy.agentContextManager.getAgentContext(context.agentId) } returns context
      context.invalidate()

      ProxyServiceImpl(proxy).readPathNoticesFromProxy(agentInfo { agentId = context.agentId }).toList().shouldBeEmpty()

      verify(exactly = 0) { proxy.removeAgentContext(any(), any()) }
      verify(exactly = 0) { proxy.removeAgentContextIfCurrent(any(), any()) }
    }

    "readPathNoticesFromProxy should reject a request whose agentId is not the connection's" {
      val proxy = createMockProxy()
      val victimContext = AgentContext("victim")
      every { proxy.agentContextManager.getAgentContext(victimContext.agentId) } returns victimContext

      val exception =
        onConnection("attacker-agent") {
          shouldThrow<StatusException> {
            ProxyServiceImpl(proxy).readPathNoticesFromProxy(agentInfo { agentId = victimContext.agentId }).collect {}
          }
        }

      exception.status.code shouldBe Status.PERMISSION_DENIED.code
      exception.status.description shouldContain "readPathNoticesFromProxy"
    }

    "readPathNoticesFromProxy should throw NOT_FOUND when agent context is missing" {
      val proxy = createMockProxy()
      every { proxy.agentContextManager.getAgentContext("missing-agent") } returns null

      val exception =
        shouldThrow<StatusException> {
          ProxyServiceImpl(proxy).readPathNoticesFromProxy(agentInfo { agentId = "missing-agent" }).collect {}
        }

      exception.status.code shouldBe Status.NOT_FOUND.code
    }

    "unregisterPath should succeed with valid agent context" {
      val proxy = createMockProxy()
      val mockAgentContext = mockk<AgentContext>(relaxed = true)
      val testAgentId = "test-agent-123"
      val testPath = "/metrics"

      every { proxy.agentContextManager.getAgentContext(testAgentId) } returns mockAgentContext
      coEvery { proxy.pathManager.removePath(testPath, testAgentId) } returns mockk(relaxed = true) {
        every { valid } returns true
      }

      val request = unregisterPathRequest {
        agentId = testAgentId
        path = testPath
      }

      val service = ProxyServiceImpl(proxy)
      val response = service.unregisterPath(request)

      response.valid.shouldBeTrue()

      coVerify { proxy.pathManager.removePath(testPath, testAgentId) }
      verify { mockAgentContext.markActivityTime(false) }
    }

    // registerPath refuses a blank path with a reason, but unregisterPath passed it to removePath, whose require threw,
    // so a client that sent one got Status.UNKNOWN and the proxy logged a server exception.
    "unregisterPath should refuse a blank path with a reason rather than throw" {
      val (proxy, agentContext) = proxyWithRealPathManager()
      val service = ProxyServiceImpl(proxy)

      ["", "   "].forEach { blank ->
        val response =
          service.unregisterPath(
            unregisterPathRequest {
              agentId = agentContext.agentId
              path = blank
            },
          )

        response.valid.shouldBeFalse()
        response.reason shouldBe BLANK_PATH_MSG
      }
    }

    "unregisterPath should fail with missing agent context" {
      val proxy = createMockProxy()
      val testAgentId = "missing-agent-123"

      every { proxy.agentContextManager.getAgentContext(testAgentId) } returns null

      val request = unregisterPathRequest {
        agentId = testAgentId
        path = "/metrics"
      }

      val service = ProxyServiceImpl(proxy)
      val response = service.unregisterPath(request)

      response.valid.shouldBeFalse()
      response.reason shouldContain "Invalid agentId"
    }

    // pathMapSize answered the proxy's count, so any agent learned how many paths every identity serves (December 4
    // audit, #30).
    "pathMapSize should answer the calling agent's own path count, not the proxy's" {
      val (proxy, agentContext) = proxyWithRealAgentContext()
      every { proxy.pathManager.pathCountFor(agentContext.agentId) } returns 3
      every { proxy.pathManager.pathMapSize } returns 42

      val response = ProxyServiceImpl(proxy).pathMapSize(pathMapSizeRequest { agentId = agentContext.agentId })

      response.pathCount shouldBe 3
    }

    "pathMapSize should answer 0 for an agent the proxy doesn't know" {
      val proxy = createMockProxy()
      every { proxy.agentContextManager.getAgentContext(any()) } returns null
      every { proxy.pathManager.pathCountFor(any()) } returns 7

      val response = ProxyServiceImpl(proxy).pathMapSize(pathMapSizeRequest { agentId = "unknown-agent" })

      response.pathCount shouldBe 0
    }

    // request.agentId is caller-supplied, up to gRPC's 4 MiB message limit, until it's matched to a context, and
    // each RPC's "missing AgentContext" ERROR line and reason wrote it whole (October #4, found while fixing #23). A
    // line break in it is escaped, so it can't forge a log line.
    "an agentId the proxy doesn't know should be cut to 64 characters, escaped, in the log and the reason" {
      val longAgentId = FORGED_LINE + "a".repeat(10_000)
      val proxy = createMockProxy()
      every { proxy.agentContextManager.getAgentContext(any()) } returns null
      val service = ProxyServiceImpl(proxy)
      val calls: List<Pair<String, suspend () -> String>> =
        [
          "registerAgent" to { service.registerAgent(registerAgentRequest { agentId = longAgentId }).reason },
          "registerPath" to {
            service.registerPath(
              registerPathRequest {
              agentId = longAgentId
              path = "metrics"
            },
            ).reason
          },
          "unregisterPath" to {
            service.unregisterPath(
              unregisterPathRequest {
              agentId = longAgentId
              path = "metrics"
            },
            ).reason
          },
          "sendHeartBeat" to { service.sendHeartBeat(heartBeatRequest { agentId = longAgentId }).reason },
        ]

      calls.forEach { (rpc, call) ->
        var reason = ""
        val events = captureLogs<ProxyServiceImpl> { reason = call() }
        withClue(rpc) {
          reason shouldContain ESCAPED_FORGED_LINE + "a".repeat(64 - FORGED_LINE.length) + "..."
          [reason, events.single().formattedMessage].forEach { it.shouldShowForgedLineEscaped() }
        }
      }
    }

    // With the transport filter off, a caller names its agent on every call, so one naming unknown agents in a loop
    // logged an ERROR for each (December 4 audit, #12). Each RPC's line is a WARN once a minute, the repeats DEBUG.
    "calls naming an unknown agent should warn once for each RPC, the repeats at DEBUG" {
      val proxy = createMockProxy()
      every { proxy.agentContextManager.getAgentContext(any()) } returns null
      val service = ProxyServiceImpl(proxy)

      val events =
        captureLogs<ProxyServiceImpl>(Level.DEBUG) {
          repeat(5) { service.sendHeartBeat(heartBeatRequest { agentId = "unknown-$it" }) }
          repeat(2) {
            service.registerPath(
              registerPathRequest {
                agentId = "unknown-$it"
                path = "metrics"
              },
            )
          }
        }.filter { "missing AgentContext" in it.formattedMessage }

      events.map { it.level } shouldBe
        [Level.WARN, Level.DEBUG, Level.DEBUG, Level.DEBUG, Level.DEBUG, Level.WARN, Level.DEBUG]
      events.first().formattedMessage shouldBe "sendHeartBeat() missing AgentContext agentId: unknown-0"
    }

    // The connection-mismatch WARN and reason wrote the caller's agentId whole too.
    "a mismatched agentId should be cut to 64 characters, escaped, in the log and the reason" {
      val longAgentId = FORGED_LINE + "b".repeat(10_000)
      val service = ProxyServiceImpl(createMockProxy())
      var reason = ""
      val events =
        captureLogs<ProxyServiceImpl> {
          reason = onConnection("connection-agent") {
            service.sendHeartBeat(heartBeatRequest { agentId = longAgentId }).reason
          }
        }

      reason shouldContain ESCAPED_FORGED_LINE + "b".repeat(64 - FORGED_LINE.length) + "..."
      events.single().level shouldBe Level.WARN
      [reason, events.single().formattedMessage].forEach { it.shouldShowForgedLineEscaped() }
    }

    "sendHeartBeat should succeed with valid agent context" {
      val proxy = createMockProxy()
      val mockAgentContext = mockk<AgentContext>(relaxed = true)
      val testAgentId = "test-agent-123"

      every { proxy.agentContextManager.getAgentContext(testAgentId) } returns mockAgentContext

      val request = heartBeatRequest {
        agentId = testAgentId
      }

      val service = ProxyServiceImpl(proxy)
      val response = service.sendHeartBeat(request)

      response.valid.shouldBeTrue()

      verify { proxy.metrics(any<ProxyMetrics.() -> Unit>()) }
      verify { mockAgentContext.markActivityTime(false) }
    }

    // Bug #5: reason was unconditionally set to the error message even on valid heartbeats
    "sendHeartBeat should not set reason when valid" {
      val proxy = createMockProxy()
      val mockAgentContext = mockk<AgentContext>(relaxed = true)
      val testAgentId = "test-agent-456"

      every { proxy.agentContextManager.getAgentContext(testAgentId) } returns mockAgentContext

      val request = heartBeatRequest {
        agentId = testAgentId
      }

      val service = ProxyServiceImpl(proxy)
      val response = service.sendHeartBeat(request)

      response.valid.shouldBeTrue()
      // Before the fix, this was "Invalid agentId: test-agent-456 (sendHeartBeat)"
      response.reason shouldBe ""
    }

    "sendHeartBeat should fail with missing agent context, its reason naming the agent and the RPC" {
      val proxy = createMockProxy()
      val testAgentId = "missing-agent-123"

      every { proxy.agentContextManager.getAgentContext(testAgentId) } returns null

      val request = heartBeatRequest {
        agentId = testAgentId
      }

      val service = ProxyServiceImpl(proxy)
      val response = service.sendHeartBeat(request)

      response.valid.shouldBeFalse()
      response.reason shouldBe "Invalid agentId: $testAgentId (sendHeartBeat)"
    }

    // Tests the gRPC streaming flow for scrape requests from proxy to agent.
    // The proxy continuously streams scrape requests to the agent while:
    // 1. The proxy is starting or running
    // 2. The agent context is valid
    // This test simulates the agent becoming invalid after processing one request,
    // which terminates the stream. The isValid() mock returns [true, false] to
    // simulate one iteration of the loop before the agent disconnects.
    "readRequestsFromProxy should emit scrape requests when agent is valid" {
      val proxy = createMockProxy(isRunning = true)
      val mockAgentContext = mockk<AgentContext>(relaxed = true)
      val mockScrapeRequestWrapper = mockk<ScrapeRequestWrapper>(relaxed = true)
      val mockScrapeRequest = mockk<ScrapeRequest>(relaxed = true)
      val testAgentId = "test-agent-123"

      every { mockAgentContext.agentId } returns testAgentId
      every { mockAgentContext.isValid() } returnsMany [true, false]
      coEvery { mockAgentContext.readScrapeRequest() } returns mockScrapeRequestWrapper andThen null
      every { mockScrapeRequestWrapper.scrapeRequest } returns mockScrapeRequest
      every { proxy.agentContextManager.getAgentContext(testAgentId) } returns mockAgentContext

      val request = agentInfo {
        agentId = testAgentId
      }

      val service = ProxyServiceImpl(proxy)
      val flow = service.readRequestsFromProxy(request)

      val emittedRequests: MutableList<ScrapeRequest> = []
      flow.collect { emittedRequests.add(it) }

      emittedRequests.size shouldBe 1
      emittedRequests[0] shouldBe mockScrapeRequest
    }

    // Prometheus times out or disconnects, and the proxy stops tracking the request -- but the request is still
    // queued for the agent. Delivering it would make the agent scrape the target for nobody and grow a slow
    // agent's backlog, so a request the proxy no longer tracks is skipped.
    "readRequestsFromProxy should skip a queued request the proxy no longer tracks" {
      val proxy = createMockProxy(isRunning = true)
      val scrapeRequestManager = proxy.scrapeRequestManager
      val agentContextManager = proxy.agentContextManager
      val agentContext = mockk<AgentContext>(relaxed = true)
      val testAgentId = "test-agent-123"

      val abandoned = mockk<ScrapeRequestWrapper>(relaxed = true)
      val abandonedRequest = mockk<ScrapeRequest>(relaxed = true)
      every { abandoned.scrapeId } returns 41L
      every { abandoned.scrapeRequest } returns abandonedRequest

      val awaited = mockk<ScrapeRequestWrapper>(relaxed = true)
      val awaitedRequest = mockk<ScrapeRequest>(relaxed = true)
      every { awaited.scrapeId } returns 42L
      every { awaited.scrapeRequest } returns awaitedRequest

      every { agentContext.agentId } returns testAgentId
      every { agentContext.isValid() } returnsMany [true, true, false]
      coEvery { agentContext.readScrapeRequest() } returns abandoned andThen awaited
      every { agentContextManager.getAgentContext(testAgentId) } returns agentContext
      every { scrapeRequestManager.containsScrapeRequest(41L) } returns false
      every { scrapeRequestManager.containsScrapeRequest(42L) } returns true

      val emitted: MutableList<ScrapeRequest> = []
      ProxyServiceImpl(proxy).readRequestsFromProxy(agentInfo { agentId = testAgentId }).collect { emitted.add(it) }

      emitted shouldBe [awaitedRequest]
    }

    // Sending a request suspends while gRPC's flow control holds an agent that stopped reading, and the scrape can time
    // out meanwhile, which finishes its forward span: whatever is written to the span afterwards is lost. The span was
    // tagged with the request's queue wait only after the send, so a timed-out forward span had no sign that its
    // request waited, or was sent at all.
    "a forward span should keep its queue wait when its scrape ends while the send waits" {
      val spans = CopyOnWriteArrayList<MutableSpan>()
      collectingScrapeTracing(spans).use { tracing ->
        val (proxy, context) = proxyWithRealAgentContext()
        val span = tracing.newTrace(ScrapeTracing.FORWARD_SPAN)
        val wrapper = forwardedRequest(context, span)
        var ended = false
        every { proxy.scrapeRequestManager.containsScrapeRequest(wrapper.scrapeId) } answers { !ended }

        ProxyServiceImpl(proxy).readRequestsFromProxy(agentInfo { agentId = context.agentId }).collect {
          // What a scrape that times out while the send waits does: stops tracking the request, and finishes the span.
          ended = true
          span.finish()
          context.invalidate()
        }

        spans.single().apply {
          tags().keys shouldContain ScrapeTracing.TAG_QUEUE_WAIT
          annotations().map { it.value } shouldNotContain ScrapeTracing.SENT_TO_AGENT
        }
      }
    }

    "a forward span should be annotated as sent once the agent's stream takes its request" {
      val spans = CopyOnWriteArrayList<MutableSpan>()
      collectingScrapeTracing(spans).use { tracing ->
        val (proxy, context) = proxyWithRealAgentContext()
        val span = tracing.newTrace(ScrapeTracing.FORWARD_SPAN)
        forwardedRequest(context, span)

        ProxyServiceImpl(proxy).readRequestsFromProxy(agentInfo { agentId = context.agentId }).collect {
          context.invalidate()
        }
        span.finish()

        spans.single().apply {
          tags().keys shouldContain ScrapeTracing.TAG_QUEUE_WAIT
          annotations().map { it.value } shouldContain ScrapeTracing.SENT_TO_AGENT
        }
      }
    }

    // A span is finished once its scrape stops awaiting the result, and Brave drops, without a word, what is written to
    // it after, so the annotation is written only while the scrape still awaits it.
    "a forward span should not be annotated once its scrape has stopped awaiting the result" {
      val (proxy, context) = proxyWithRealAgentContext()
      val span = mockk<Span>(relaxed = true)
      val wrapper = forwardedRequest(context, span)
      var ended = false
      every { proxy.scrapeRequestManager.containsScrapeRequest(wrapper.scrapeId) } answers { !ended }

      ProxyServiceImpl(proxy).readRequestsFromProxy(agentInfo { agentId = context.agentId }).collect {
        ended = true
        context.invalidate()
      }

      verify(exactly = 1) { span.tag(ScrapeTracing.TAG_QUEUE_WAIT, any()) }
      verify(exactly = 0) { span.annotate(any<String>()) }
    }

    // A request is polled out of the agent's queue before it's sent, and the send suspends while gRPC's flow control
    // holds an agent that reads nothing. When the agent disconnects then, its stream is cancelled with the request in
    // hand, which nothing else would deliver or fail: its scrape is failed at once as agent_disconnected, rather than
    // left to wait out scrapeRequestTimeoutSecs and be recorded as a timeout.
    "a scrape request stream cancelled mid-send should fail the scrape it was sending, and no other" {
      val scrapeRequestManager = ScrapeRequestManager()
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager)
      val context = AgentContext("remote-addr")
      every { proxy.agentContextManager.getAgentContext(context.agentId) } returns context
      val (sent, queued) =
        List(2) { forwardedRequest(context, mockk(relaxed = true)) }
          .onEach { scrapeRequestManager.tryAddToScrapeRequestMap(it, Int.MAX_VALUE) shouldBe true }
      val sending = CompletableDeferred<Long>()

      coroutineScope {
        val stream =
          launch {
            ProxyServiceImpl(proxy).readRequestsFromProxy(agentInfo { agentId = context.agentId }).collect {
              sending.complete(it.scrapeId)
              awaitCancellation()
            }
          }
        sending.await() shouldBe sent.scrapeId
        stream.cancelAndJoin()
      }

      sent.proxyFailure shouldBe ProxyFailure.AGENT_DISCONNECTED
      sent.scrapeResults.shouldNotBeNull().srFailureReason shouldBe "readRequestsFromProxy cancelled"
      // Still queued, never sent: the context's removal fails it with the agent's others.
      queued.scrapeResults.shouldBeNull()
      scrapeRequestManager.containsScrapeRequest(queued.scrapeId).shouldBeTrue()
    }

    "readRequestsFromProxy should throw NOT_FOUND when agent context is missing" {
      val proxy = createMockProxy()
      val testAgentId = "missing-agent-123"

      every { proxy.agentContextManager.getAgentContext(testAgentId) } returns null

      val request = agentInfo {
        agentId = testAgentId
      }

      val service = ProxyServiceImpl(proxy)
      val flow = service.readRequestsFromProxy(request)

      val exception = shouldThrow<StatusException> {
        flow.collect {}
      }

      exception.status.code shouldBe Status.NOT_FOUND.code
      exception.status.description shouldContain testAgentId
    }

    // ==================== Bug #11: CancellationException Import Tests ====================

    "writeResponsesToProxy should rethrow kotlinx CancellationException" {
      val proxy = createMockProxy()
      val service = ProxyServiceImpl(proxy)

      val failingFlow = flow<ScrapeResponse> {
        throw kotlinx.coroutines.CancellationException("coroutine cancelled")
      }

      shouldThrow<kotlinx.coroutines.CancellationException> {
        service.writeResponsesToProxy(failingFlow)
      }
    }

    // ==================== writeResponsesToProxy Tests ====================

    "writeResponsesToProxy should handle empty flow" {
      val proxy = createMockProxy()

      val service = ProxyServiceImpl(proxy)
      val result = service.writeResponsesToProxy(flowOf())

      result shouldBe EMPTY_INSTANCE
    }

    // ==================== writeChunkedResponsesToProxy Tests ====================

    "writeChunkedResponsesToProxy should handle empty flow" {
      val proxy = createMockProxy()

      val service = ProxyServiceImpl(proxy)
      val result = service.writeChunkedResponsesToProxy(flowOf())

      result shouldBe EMPTY_INSTANCE
    }

    // A whole transfer for a tracked scrape completes it with what its chunks carried, in order. Real managers, since a
    // relaxed AgentContextManager's getChunkedContext answers a transfer the stream never opened.
    "writeChunkedResponsesToProxy should complete a tracked scrape with its transfer's chunks, in order" {
      val owner = AgentContext("own-host")
      val single = victimScrape(owner)
      val multi = victimScrape(owner)
      val scrapeRequestManager =
        ScrapeRequestManager().apply { [single, multi].forEach { tryAddToScrapeRequestMap(it, Int.MAX_VALUE) } }
      val contextManager = AgentContextManager(isTestMode = true)
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager, agentContextManager = contextManager)
      val parts = ["chunk-one-data", "chunk-two-data"].map { it.toByteArray() }

      onConnection(owner.agentId) {
        ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(
          (
            transferFrom(owner.agentId, single.scrapeId) + chunkedHeaderFrom(owner.agentId, multi.scrapeId) +
            chunksFor(multi.scrapeId, parts) + summaryFor(multi.scrapeId, parts[0] + parts[1], count = 2)
          ).asFlow(),
        )
      }

      single.proxyFailure.shouldBeNull()
      single.scrapeResults.shouldNotBeNull().srContentAsZipped.decodeToString() shouldBe "metric 1"
      multi.proxyFailure.shouldBeNull()
      multi.scrapeResults.shouldNotBeNull().srContentAsZipped.decodeToString() shouldBe "chunk-one-datachunk-two-data"
      contextManager.chunkedContextMapView.shouldBeEmpty()
    }

    // ==================== readRequestsFromProxy Edge Case Tests ====================

    // Proxy.startUp() starts the gRPC server before the HTTP service, the dashboard, and the cleanup service, and
    // isRunning is false until startUp() returns. An agent that connected in that window had its stream end at once,
    // as if the proxy were stopping, and reconnected a pause later, as a second agent context.
    "readRequestsFromProxy should stream to an agent that connects while the proxy is still starting" {
      val proxy = createMockProxy(isRunning = false, isStarting = true)
      val agentContext = mockk<AgentContext>(relaxed = true)
      val wrapper = mockk<ScrapeRequestWrapper>(relaxed = true)
      val scrapeRequest = mockk<ScrapeRequest>(relaxed = true)
      val testAgentId = "test-agent-early"

      every { agentContext.agentId } returns testAgentId
      every { agentContext.isValid() } returnsMany [true, false]
      coEvery { agentContext.readScrapeRequest() } returns wrapper andThen null
      every { wrapper.scrapeRequest } returns scrapeRequest
      every { proxy.agentContextManager.getAgentContext(testAgentId) } returns agentContext

      val emitted: MutableList<ScrapeRequest> = []
      ProxyServiceImpl(proxy).readRequestsFromProxy(agentInfo { agentId = testAgentId }).collect { emitted.add(it) }

      emitted shouldBe [scrapeRequest]
    }

    "readRequestsFromProxy should stop when proxy stops running" {
      val proxy = createMockProxy(isRunning = true)
      val mockAgentContext = mockk<AgentContext>(relaxed = true)
      val testAgentId = "test-agent-proxy-stop"

      every { mockAgentContext.agentId } returns testAgentId
      every { mockAgentContext.isValid() } returns true
      // Simulate proxy stopping after first check
      every { proxy.isStartingOrRunning } returnsMany [true, false]
      coEvery { mockAgentContext.readScrapeRequest() } returns null
      every { proxy.agentContextManager.getAgentContext(testAgentId) } returns mockAgentContext

      val request = agentInfo { agentId = testAgentId }
      val service = ProxyServiceImpl(proxy)
      val flow = service.readRequestsFromProxy(request)

      val emittedRequests: MutableList<ScrapeRequest> = []
      flow.collect { emittedRequests.add(it) }

      emittedRequests.size shouldBe 0
    }

    "readRequestsFromProxy should skip null readScrapeRequest results" {
      val proxy = createMockProxy(isRunning = true)
      val mockAgentContext = mockk<AgentContext>(relaxed = true)
      val testAgentId = "test-agent-null-read"

      every { mockAgentContext.agentId } returns testAgentId
      // Valid for two iterations then invalid
      every { mockAgentContext.isValid() } returnsMany [true, true, false]
      // Return null both times, as readScrapeRequest does once the context is invalidated or its idle wait passes
      coEvery { mockAgentContext.readScrapeRequest() } returns null
      every { proxy.agentContextManager.getAgentContext(testAgentId) } returns mockAgentContext

      val request = agentInfo { agentId = testAgentId }
      val service = ProxyServiceImpl(proxy)
      val flow = service.readRequestsFromProxy(request)

      val emittedRequests: MutableList<ScrapeRequest> = []
      flow.collect { emittedRequests.add(it) }

      // readScrapeRequest returned null, so nothing emitted
      emittedRequests.size shouldBe 0
    }

    // ==================== readRequestsFromProxy Cleanup Tests ====================

    "readRequestsFromProxy should clean up after streaming a request when transportFilterDisabled" {
      val proxy = createMockProxy(transportFilterDisabled = true, isRunning = true)
      val mockAgentContext = mockk<AgentContext>(relaxed = true)
      val mockScrapeRequestWrapper = mockk<ScrapeRequestWrapper>(relaxed = true)
      val mockScrapeRequest = mockk<ScrapeRequest>(relaxed = true)
      val testAgentId = "test-agent-cancel-cleanup"

      every { mockAgentContext.agentId } returns testAgentId
      // Valid for one iteration, then invalid, which ends the stream
      every { mockAgentContext.isValid() } returnsMany [true, false]
      coEvery { mockAgentContext.readScrapeRequest() } returns mockScrapeRequestWrapper andThen null
      every { mockScrapeRequestWrapper.scrapeRequest } returns mockScrapeRequest
      every { proxy.agentContextManager.getAgentContext(testAgentId) } returns mockAgentContext

      val request = agentInfo { agentId = testAgentId }
      val service = ProxyServiceImpl(proxy)
      val flow = service.readRequestsFromProxy(request)

      flow.collect {}

      verify { proxy.removeAgentContextIfCurrent(mockAgentContext, any()) }
    }

    // ==================== Response Stream Error Handling Tests ====================

    // A response stream's failure is logged at ERROR, without throwing, while the proxy runs, or is still starting,
    // since an agent can connect, and its stream fail, before startUp() returns. Not once the proxy is stopping, which
    // fails every open stream, nor when the stream ended CANCELLED, as it does whenever its agent goes, the most common
    // way one ends.
    "a response stream's failure should be logged at ERROR only while the proxy runs and its agent didn't cancel it" {
      val failure = IllegalStateException("Simulated flow error")
      val logged = ["Error in writeResponsesToProxy", "Error in writeChunkedResponsesToProxy"]

      streamErrors(createMockProxy(isRunning = true), failure) shouldBe logged
      streamErrors(createMockProxy(isRunning = false, isStarting = true), failure) shouldBe logged
      streamErrors(createMockProxy(isRunning = true), StatusException(Status.UNAVAILABLE)) shouldBe logged
      streamErrors(createMockProxy(isRunning = false), failure).shouldBeEmpty()
      streamErrors(createMockProxy(isRunning = true), StatusException(Status.CANCELLED)).shouldBeEmpty()
    }

    "writeResponsesToProxy should continue processing after single message failure" {
      val proxy = createMockProxy()
      val scrapeRequestManager = proxy.scrapeRequestManager

      val goodResponse1 = scrapeResponse {
        agentId = "agent-1"
        scrapeId = 601L
        validResponse = true
        statusCode = 200
      }
      val goodResponse2 = scrapeResponse {
        agentId = "agent-1"
        scrapeId = 602L
        validResponse = true
        statusCode = 200
      }

      // Make assignScrapeResults throw on the first call, succeed on the second
      var callCount = 0
      every { scrapeRequestManager.assignScrapeResults(any(), any()) } answers {
        callCount++
        if (callCount == 1) error("Simulated processing failure")
        true
      }

      val service = ProxyServiceImpl(proxy)
      val result = service.writeResponsesToProxy(flowOf(goodResponse1, goodResponse2))

      result shouldBe EMPTY_INSTANCE
      // Both messages should have been attempted (stream not killed by first failure)
      verify(exactly = 2) { scrapeRequestManager.assignScrapeResults(any(), any()) }
    }

    // M2: Previously, writeChunkedResponsesToProxy used string-based dispatch on
    // ooc.name.lowercase() which would throw IllegalStateException on CHUNKONEOF_NOT_SET,
    // crashing the entire chunked stream. Now it uses enum constants and handles NOT_SET gracefully.
    "writeChunkedResponsesToProxy should skip message with no oneOf field set" {
      val proxy = createMockProxy()
      val contextManager = proxy.agentContextManager
      val service = ProxyServiceImpl(proxy)

      // A default ChunkedScrapeResponse has CHUNKONEOF_NOT_SET
      val emptyResponse = chunkedScrapeResponse {}

      val result = service.writeChunkedResponsesToProxy(flowOf(emptyResponse))

      result shouldBe EMPTY_INSTANCE
      // No chunked context should have been created
      verify(exactly = 0) { contextManager.putChunkedContext(any(), any()) }
    }

    "writeChunkedResponsesToProxy should continue processing after NOT_SET message" {
      val contextManager = spyk(AgentContextManager(isTestMode = true))
      val proxy = createMockProxy(agentContextManager = contextManager)
      val scrapeRequestManager = proxy.scrapeRequestManager
      val service = ProxyServiceImpl(proxy)

      val scrapeId = 300L
      val data = "test data".toByteArray()
      val crc = CRC32()
      crc.update(data)
      val checksum = crc.value

      val emptyResponse = chunkedScrapeResponse {}
      val header = chunkedScrapeResponse {
        header = headerData {
          headerScrapeId = scrapeId
          headerValidResponse = true
          headerAgentId = "agent-1"
          headerStatusCode = 200
          headerContentType = "text/plain"
        }
      }
      val chunk = chunkedScrapeResponse {
        chunk = chunkData {
          chunkScrapeId = scrapeId
          chunkBytes = ByteString.copyFrom(data)
          chunkByteCount = data.size
          chunkCount = 1
          chunkChecksum = checksum
        }
      }

      crc.reset()
      crc.update(data)
      val summary = chunkedScrapeResponse {
        summary = summaryData {
          summaryScrapeId = scrapeId
          summaryChunkCount = 1
          summaryByteCount = data.size
          summaryChecksum = checksum
        }
      }

      // NOT_SET message first, then a valid header-chunk-summary sequence
      val result = service.writeChunkedResponsesToProxy(flowOf(emptyResponse, header, chunk, summary))

      result shouldBe EMPTY_INSTANCE
      // The valid sequence should still be processed despite the NOT_SET message
      verify(exactly = 1) { contextManager.putChunkedContext(scrapeId, any()) }
      verify(exactly = 1) { scrapeRequestManager.assignScrapeResults(any(), any()) }
    }

    // ==================== writeChunkedResponsesToProxy Error Handling Tests ====================

    "writeChunkedResponsesToProxy should clean up orphaned contexts on stream failure" {
      val counters = ChunkFailureCounters()
      val contextManager = spyk(AgentContextManager(isTestMode = true))
      val proxy = createMockProxy(isRunning = true, metrics = counters.metrics, agentContextManager = contextManager)
      val scrapeRequestManager = proxy.scrapeRequestManager
      val scrapeId = 400L

      val header = chunkedScrapeResponse {
        header = headerData {
          headerValidResponse = true
          headerScrapeId = scrapeId
          headerAgentId = "agent-1"
          headerStatusCode = 200
          headerContentType = "text/plain"
          headerUrl = "http://test/metrics"
        }
      }

      // Flow emits a header then fails before sending a summary
      val failingFlow: Flow<ChunkedScrapeResponse> = flow {
        emit(header)
        error("Simulated agent disconnect")
      }

      val service = ProxyServiceImpl(proxy)
      val result = service.writeChunkedResponsesToProxy(failingFlow)

      result shouldBe EMPTY_INSTANCE

      // Verify the header was stored
      verify { contextManager.putChunkedContext(scrapeId, any()) }
      // Verify the orphaned context was cleaned up
      verify { contextManager.removeChunkedContext(scrapeId, any()) }
      contextManager.chunkedContextMapView.shouldBeEmpty()
      // Bug #4: Verify the waiting HTTP handler is notified via failScrapeRequest
      verify {
        scrapeRequestManager.failScrapeRequest(
          scrapeId,
          match {
          it.contains("abandoned")
        },
          ProxyFailure.AGENT_DISCONNECTED,
        )
      }
      // Counted as an abandoned transfer, not as a validation failure at either stage.
      verify(exactly = 1) { counters.abandoned.inc() }
      verify(exactly = 0) { counters.chunkStage.inc() }
      verify(exactly = 0) { counters.summaryStage.inc() }
    }

    "writeChunkedResponsesToProxy should clean up multiple orphaned contexts on stream failure" {
      val contextManager = spyk(AgentContextManager(isTestMode = true))
      val proxy = createMockProxy(isRunning = true, agentContextManager = contextManager)
      val scrapeRequestManager = proxy.scrapeRequestManager
      val scrapeId1 = 401L
      val scrapeId2 = 402L

      val header1 = chunkedScrapeResponse {
        header = headerData {
          headerValidResponse = true
          headerScrapeId = scrapeId1
          headerAgentId = "agent-1"
          headerStatusCode = 200
          headerContentType = "text/plain"
          headerUrl = "http://test/metrics1"
        }
      }
      val header2 = chunkedScrapeResponse {
        header = headerData {
          headerValidResponse = true
          headerScrapeId = scrapeId2
          headerAgentId = "agent-1"
          headerStatusCode = 200
          headerContentType = "text/plain"
          headerUrl = "http://test/metrics2"
        }
      }

      val failingFlow: Flow<ChunkedScrapeResponse> = flow {
        emit(header1)
        emit(header2)
        error("Simulated agent disconnect")
      }

      val service = ProxyServiceImpl(proxy)
      val result = service.writeChunkedResponsesToProxy(failingFlow)

      result shouldBe EMPTY_INSTANCE

      verify { contextManager.putChunkedContext(scrapeId1, any()) }
      verify { contextManager.putChunkedContext(scrapeId2, any()) }
      // Both orphaned contexts should be cleaned up
      verify { contextManager.removeChunkedContext(scrapeId1, any()) }
      verify { contextManager.removeChunkedContext(scrapeId2, any()) }
      contextManager.chunkedContextMapView.shouldBeEmpty()
      // Bug #4: Both orphaned scrape requests should be failed
      verify {
        scrapeRequestManager.failScrapeRequest(
          scrapeId1,
          match {
          it.contains("abandoned")
        },
          ProxyFailure.AGENT_DISCONNECTED,
        )
      }
      verify {
        scrapeRequestManager.failScrapeRequest(
          scrapeId2,
          match {
          it.contains("abandoned")
        },
          ProxyFailure.AGENT_DISCONNECTED,
        )
      }
    }

    "writeChunkedResponsesToProxy should not clean up completed contexts on stream failure" {
      val contextManager = spyk(AgentContextManager(isTestMode = true))
      val proxy = createMockProxy(isRunning = true, agentContextManager = contextManager)
      val scrapeRequestManager = proxy.scrapeRequestManager
      val completedScrapeId = 403L
      val orphanedScrapeId = 404L

      val data = "test data".toByteArray()
      val crc = CRC32()
      crc.update(data)

      val header1 = chunkedScrapeResponse {
        header = headerData {
          headerValidResponse = true
          headerScrapeId = completedScrapeId
          headerAgentId = "agent-1"
          headerStatusCode = 200
          headerContentType = "text/plain"
          headerUrl = "http://test/metrics"
        }
      }
      val chunk1 = chunkedScrapeResponse {
        chunk = chunkData {
          chunkScrapeId = completedScrapeId
          chunkCount = 1
          chunkByteCount = data.size
          chunkChecksum = crc.value
          chunkBytes = ByteString.copyFrom(data)
        }
      }
      val summary1 = chunkedScrapeResponse {
        summary = summaryData {
          summaryScrapeId = completedScrapeId
          summaryChunkCount = 1
          summaryByteCount = data.size
          summaryChecksum = crc.value
        }
      }
      val header2 = chunkedScrapeResponse {
        header = headerData {
          headerValidResponse = true
          headerScrapeId = orphanedScrapeId
          headerAgentId = "agent-1"
          headerStatusCode = 200
          headerContentType = "text/plain"
          headerUrl = "http://test/metrics2"
        }
      }

      val failingFlow: Flow<ChunkedScrapeResponse> = flow {
        // First transfer completes normally
        emit(header1)
        emit(chunk1)
        emit(summary1)
        // Second transfer starts but fails before summary
        emit(header2)
        error("Simulated agent disconnect")
      }

      val service = ProxyServiceImpl(proxy)
      val result = service.writeChunkedResponsesToProxy(failingFlow)

      result shouldBe EMPTY_INSTANCE

      // Completed context was removed by summary processing (assignScrapeResults called), and not again by the sweep
      verify(exactly = 1) { contextManager.removeChunkedContext(completedScrapeId, any()) }
      verify(exactly = 1) { scrapeRequestManager.assignScrapeResults(any(), any()) }
      // Orphaned context should be cleaned up and failed during cleanup phase
      verify { contextManager.removeChunkedContext(orphanedScrapeId, any()) }
      // Bug #4: Only the orphaned scrape should be failed, not the completed one
      verify {
        scrapeRequestManager.failScrapeRequest(
          orphanedScrapeId,
          match {
          it.contains("abandoned")
        },
          ProxyFailure.AGENT_DISCONNECTED,
        )
      }
      verify(exactly = 0) { scrapeRequestManager.failScrapeRequest(eq(completedScrapeId), any(), any(), any()) }
    }

    // Bug #2: Chunk validation failure left the HTTP handler waiting until timeout.
    // The fix calls failScrapeRequest() to notify the handler immediately.

    "writeChunkedResponsesToProxy should notify handler on chunk validation failure" {
      val counters = ChunkFailureCounters()
      val contextManager = spyk(AgentContextManager(isTestMode = true))
      val proxy = createMockProxy(metrics = counters.metrics, agentContextManager = contextManager)
      val scrapeRequestManager = proxy.scrapeRequestManager
      val scrapeId = 500L

      // Create a ChunkedContext from a real header, then set up the mock
      // to return it. Send a chunk with a bad checksum to trigger validation failure.
      val header = chunkedScrapeResponse {
        header = headerData {
          headerValidResponse = true
          headerScrapeId = scrapeId
          headerAgentId = "agent-1"
          headerStatusCode = 200
          headerContentType = "text/plain"
        }
      }

      val data = "test chunk data".toByteArray()
      val badChecksum = 12345L // Wrong checksum to trigger ChunkValidationException

      val chunk = chunkedScrapeResponse {
        chunk = chunkData {
          chunkScrapeId = scrapeId
          chunkCount = 1
          chunkByteCount = data.size
          chunkChecksum = badChecksum
          chunkBytes = ByteString.copyFrom(data)
        }
      }

      val service = ProxyServiceImpl(proxy)
      val result = service.writeChunkedResponsesToProxy(flowOf(header, chunk))

      result shouldBe EMPTY_INSTANCE

      // The waiting HTTP handler should have been notified via failScrapeRequest
      verify {
        scrapeRequestManager.failScrapeRequest(scrapeId, match { it.contains("Chunk") }, ProxyFailure.INVALID_RESPONSE)
      }
      // The context the chunk failed on should have been cleaned up
      verify { contextManager.removeChunkedContext(scrapeId, any()) }
      contextManager.chunkedContextMapView.shouldBeEmpty()
      // Counted at the chunk stage only: the failed transfer is not also counted as abandoned at stream end.
      verify(exactly = 1) { counters.chunkStage.inc() }
      verify(exactly = 0) { counters.summaryStage.inc() }
      verify(exactly = 0) { counters.abandoned.inc() }
    }

    "writeChunkedResponsesToProxy should notify handler on summary validation failure" {
      val counters = ChunkFailureCounters()
      val contextManager = spyk(AgentContextManager(isTestMode = true))
      val proxy = createMockProxy(metrics = counters.metrics, agentContextManager = contextManager)
      val scrapeRequestManager = proxy.scrapeRequestManager
      val scrapeId = 501L

      val data = "test chunk data".toByteArray()
      val crc = CRC32()
      crc.update(data)
      val correctChecksum = crc.value

      val header = chunkedScrapeResponse {
        header = headerData {
          headerValidResponse = true
          headerScrapeId = scrapeId
          headerAgentId = "agent-1"
          headerStatusCode = 200
          headerContentType = "text/plain"
        }
      }

      val chunk = chunkedScrapeResponse {
        chunk = chunkData {
          chunkScrapeId = scrapeId
          chunkCount = 1
          chunkByteCount = data.size
          chunkChecksum = correctChecksum
          chunkBytes = ByteString.copyFrom(data)
        }
      }

      // Summary with wrong checksum to trigger ChunkValidationException
      val summary = chunkedScrapeResponse {
        summary = summaryData {
          summaryScrapeId = scrapeId
          summaryChunkCount = 1
          summaryByteCount = data.size
          summaryChecksum = 99999L // Wrong checksum
        }
      }

      val service = ProxyServiceImpl(proxy)
      val result = service.writeChunkedResponsesToProxy(flowOf(header, chunk, summary))

      result shouldBe EMPTY_INSTANCE

      // The waiting HTTP handler should have been notified via failScrapeRequest
      verify {
        scrapeRequestManager.failScrapeRequest(
          scrapeId,
          match {
          it.contains("Summary")
        },
          ProxyFailure.INVALID_RESPONSE,
        )
      }
      // Counted at the summary stage only.
      verify(exactly = 1) { counters.summaryStage.inc() }
      verify(exactly = 0) { counters.chunkStage.inc() }
      verify(exactly = 0) { counters.abandoned.inc() }
    }

    // ==================== Bug #20: transportFilterDisabled cleanup Tests ====================

    // Bug #20: When transportFilterDisabled is true and readRequestsFromProxy is called,
    // the finally block should clean up the AgentContext it streamed via removeAgentContextIfCurrent: the context
    // streamed, not whatever the agentId names by then (November #14).
    "Bug #20: readRequestsFromProxy should cleanup on stream termination when transportFilterDisabled" {
      val proxy = createMockProxy(transportFilterDisabled = true)
      val agentContext = AgentContext("test-addr")
      val agentId = agentContext.agentId

      every { proxy.agentContextManager.getAgentContext(agentId) } returns agentContext
      every { proxy.removeAgentContextIfCurrent(agentContext, any()) } returns true

      val service = ProxyServiceImpl(proxy)
      val request = agentInfo { this.agentId = agentId }

      // Invalidate the agent context immediately so the loop exits
      agentContext.invalidate()

      val results: MutableList<ScrapeRequest> = []
      service.readRequestsFromProxy(request).collect { results.add(it) }

      // Verify cleanup was called because transportFilterDisabled is true
      verify { proxy.removeAgentContextIfCurrent(agentContext, RemovalReason.STREAM_TERMINATED) }
      verify(exactly = 0) { proxy.removeAgentContext(any(), any()) }
    }

    // Bug #20: When transportFilterDisabled is false, readRequestsFromProxy should NOT call removeAgentContext or
    // removeAgentContextIfCurrent (transport filter handles cleanup instead).
    "Bug #20: readRequestsFromProxy should not cleanup when transportFilterDisabled is false" {
      val proxy = createMockProxy(transportFilterDisabled = false)
      val agentContext = AgentContext("test-addr")
      val agentId = agentContext.agentId

      every { proxy.agentContextManager.getAgentContext(agentId) } returns agentContext

      val service = ProxyServiceImpl(proxy)
      val request = agentInfo { this.agentId = agentId }

      // Invalidate the agent context immediately so the loop exits
      agentContext.invalidate()

      val results: MutableList<ScrapeRequest> = []
      service.readRequestsFromProxy(request).collect { results.add(it) }

      // Verify cleanup was NOT called because transportFilterDisabled is false
      coVerify(exactly = 0) { proxy.removeAgentContext(any(), any()) }
      verify(exactly = 0) { proxy.removeAgentContextIfCurrent(any(), any()) }
    }

    "writeResponsesToProxy should call assignScrapeResults for each response" {
      val proxy = createMockProxy()
      val scrapeRequestManager = proxy.scrapeRequestManager
      val service = ProxyServiceImpl(proxy)

      val response1 = scrapeResponse {
        agentId = "agent-1"
        scrapeId = 501L
        validResponse = true
        statusCode = 200
      }
      val response2 = scrapeResponse {
        agentId = "agent-1"
        scrapeId = 502L
        validResponse = true
        statusCode = 200
      }

      service.writeResponsesToProxy(flowOf(response1, response2))

      verify(exactly = 2) { scrapeRequestManager.assignScrapeResults(any(), any()) }
    }

    // Item 7: a per-response processing error must fail the in-flight request immediately so the
    // waiting HTTP handler returns a 502 now, rather than blocking until scrapeRequestTimeoutSecs
    // and reporting a misleading timeout. Mirrors writeChunkedResponsesToProxy's failScrapeRequest.
    "Item 7: writeResponsesToProxy should fail the scrape request when processing throws" {
      val proxy = createMockProxy()
      val scrapeRequestManager = proxy.scrapeRequestManager
      every { scrapeRequestManager.assignScrapeResults(any(), any()) } answers { error("Simulated processing failure") }

      val response = scrapeResponse {
        agentId = "agent-1"
        scrapeId = 700L
        validResponse = true
        statusCode = 200
      }

      val service = ProxyServiceImpl(proxy)
      val result = service.writeResponsesToProxy(flowOf(response))

      result shouldBe EMPTY_INSTANCE
      // The waiting HTTP handler is notified via failScrapeRequest for the failed scrapeId, under the same owner check.
      verify {
        scrapeRequestManager.failScrapeRequest(
          700L,
          match {
          it.contains("Error processing")
        },
          ProxyFailure.INVALID_RESPONSE,
          any(),
        )
      }
    }

    // The failure reason, which the dashboards' Scrape now and /debug show, read "Error processing scrape response:
    // null" for an exception with no message.
    "writeResponsesToProxy's failure reason should name the exception, by its class alone without a message" {
      val proxy = createMockProxy()
      val scrapeRequestManager = proxy.scrapeRequestManager
      every { scrapeRequestManager.assignScrapeResults(any(), any()) } throws
        IllegalStateException("bad\r\nFORGED") andThenThrows IllegalStateException()
      val reasons = mutableListOf<String>()
      every { scrapeRequestManager.failScrapeRequest(any(), capture(reasons), any(), any()) } returns Unit

      ProxyServiceImpl(proxy).writeResponsesToProxy(flowOf(resultFrom("agent-1", 701L), resultFrom("agent-1", 702L)))

      reasons shouldBe
        [
          """Error processing scrape response: IllegalStateException: bad\r\nFORGED""",
          "Error processing scrape response: IllegalStateException",
        ]
    }

    // Item 30: a chunked HEADER for an unknown/stale scrapeId must be dropped, not turned into a
    // ChunkedContext (which would leak the entry). The shared createMockProxy() tracks every
    // scrapeId, so override it to untracked to exercise the drop branch.
    "Item 30: writeChunkedResponsesToProxy should drop header for unknown scrapeId" {
      val proxy = createMockProxy()
      val contextManager = proxy.agentContextManager
      val scrapeId = 800L
      every { proxy.scrapeRequestManager.getScrapeRequest(scrapeId) } returns null

      val header = chunkedScrapeResponse {
        header = headerData {
          headerValidResponse = true
          headerScrapeId = scrapeId
          headerAgentId = "agent-1"
          headerStatusCode = 200
          headerContentType = "text/plain"
        }
      }

      val service = ProxyServiceImpl(proxy)
      val result = service.writeChunkedResponsesToProxy(flowOf(header))

      result shouldBe EMPTY_INSTANCE
      // No ChunkedContext should be created for an unknown scrapeId.
      verify(exactly = 0) { contextManager.putChunkedContext(any(), any()) }
    }

    // ==================== scrape results bound to the requesting agent ====================
    //
    // Scrape IDs come from one process-wide counter, and the response RPCs look the waiting request up
    // by scrapeId alone. Without an ownership check, an authenticated agent could answer, fail, or hijack
    // the chunked transfer of a scrape that was sent to a different agent -- defeating per-agent path
    // authorization. Results are now accepted only from the agent the scrape was sent to.

    "writeResponsesToProxy should ignore a result for a scrape sent to another agent" {
      val victim = victimScrape()
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(victim, Int.MAX_VALUE) }
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager)

      val forged = scrapeResponse {
        agentId = "attacker-agent"
        scrapeId = victim.scrapeId
        validResponse = true
        statusCode = 200
        contentAsText = "forged_metric 1"
      }

      onConnection("attacker-agent") {
        ProxyServiceImpl(proxy).writeResponsesToProxy(flowOf(forged))
      }

      victim.scrapeResults.shouldBeNull()
    }

    "writeResponsesToProxy should accept a result for a scrape sent to the connection's agent" {
      val owner = AgentContext("own-host")
      val scrape = victimScrape(owner)
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(scrape, Int.MAX_VALUE) }
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager)

      val response = scrapeResponse {
        agentId = owner.agentId
        scrapeId = scrape.scrapeId
        validResponse = true
        statusCode = 200
      }

      onConnection(owner.agentId) {
        ProxyServiceImpl(proxy).writeResponsesToProxy(flowOf(response))
      }

      scrape.scrapeResults?.srScrapeId shouldBe scrape.scrapeId
      scrape.proxyFailure.shouldBeNull()
    }

    "writeResponsesToProxy should not fail a scrape sent to another agent when processing its result throws" {
      val victim = victimScrape()
      val scrapeRequestManager = spyk(ScrapeRequestManager()).apply { tryAddToScrapeRequestMap(victim, Int.MAX_VALUE) }
      every { scrapeRequestManager.assignScrapeResults(any(), any()) } answers { error("Simulated processing failure") }
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager)

      val malformed = scrapeResponse {
        agentId = "attacker-agent"
        scrapeId = victim.scrapeId
        validResponse = true
        statusCode = 200
      }

      onConnection("attacker-agent") {
        ProxyServiceImpl(proxy).writeResponsesToProxy(flowOf(malformed))
      }

      // The failure path reached failScrapeRequest, whose owner check left the victim's scrape alone.
      verify { scrapeRequestManager.failScrapeRequest(victim.scrapeId, any(), ProxyFailure.INVALID_RESPONSE, any()) }
      victim.scrapeResults.shouldBeNull()
    }

    "writeChunkedResponsesToProxy should not open a transfer for a scrape sent to another agent" {
      val victim = victimScrape()
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(victim, Int.MAX_VALUE) }
      val contextManager = AgentContextManager(isTestMode = true)
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager, agentContextManager = contextManager)

      val header = chunkedScrapeResponse {
        header = headerData {
          headerValidResponse = true
          headerScrapeId = victim.scrapeId
          headerAgentId = "attacker-agent"
          headerStatusCode = 200
          headerContentType = "text/plain"
        }
      }
      val opened = CompletableDeferred<Int>()

      onConnection("attacker-agent") {
        ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(
          flow {
            emit(header)
            opened.complete(contextManager.chunkedContextSize)
          },
        )
      }

      opened.await() shouldBe 0
      // Nor did the end-of-stream sweep fail the victim's scrape as abandoned.
      victim.scrapeResults.shouldBeNull()
    }

    "writeChunkedResponsesToProxy should open a transfer owned by the agent the scrape was sent to" {
      val proxy = createMockProxy()
      val contextManager = proxy.agentContextManager
      val scrapeRequestManager = proxy.scrapeRequestManager
      val owner = AgentContext("own-host")
      every { scrapeRequestManager.getScrapeRequest(906L) } returns trackedScrape(owner)

      val header = chunkedScrapeResponse {
        header = headerData {
          headerValidResponse = true
          headerScrapeId = 906L
          headerAgentId = owner.agentId
          headerStatusCode = 200
          headerContentType = "text/plain"
        }
      }

      onConnection(owner.agentId) {
        ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(flowOf(header))
      }

      verify(exactly = 1) { contextManager.putChunkedContext(906L, match { it.owner === owner }) }
    }

    "writeChunkedResponsesToProxy should keep the transfer under way when a second header arrives" {
      val owner = AgentContext("own-host")
      val scrape = victimScrape(owner)
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(scrape, Int.MAX_VALUE) }
      val contextManager = AgentContextManager(isTestMode = true)
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager, agentContextManager = contextManager)

      fun header(url: String) =
        chunkedScrapeResponse {
          header = headerData {
            headerValidResponse = true
            headerScrapeId = scrape.scrapeId
            headerAgentId = owner.agentId
            headerStatusCode = 200
            headerContentType = "text/plain"
            headerUrl = url
          }
        }
      val data = "metric 1".toByteArray()
      val crc = CRC32().apply { update(data) }
      val chunk = chunkedScrapeResponse {
        chunk = chunkData {
          chunkScrapeId = scrape.scrapeId
          chunkCount = 1
          chunkByteCount = data.size
          chunkChecksum = crc.value
          chunkBytes = ByteString.copyFrom(data)
        }
      }
      val summary = chunkedScrapeResponse {
        summary = summaryData {
          summaryScrapeId = scrape.scrapeId
          summaryChunkCount = 1
          summaryByteCount = data.size
          summaryChecksum = crc.value
        }
      }

      onConnection(owner.agentId) {
        ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(
          flowOf(header("http://first/metrics"), chunk, header("http://second/metrics"), summary),
        )
      }

      // The chunk received before the second header still completes the scrape, under the first header.
      scrape.proxyFailure.shouldBeNull()
      scrape.scrapeResults?.srUrl shouldBe "http://first/metrics"
      contextManager.chunkedContextMapView.shouldBeEmpty()
    }

    // A connection can carry more than one writeChunkedResponsesToProxy stream, and each passed the owner check, which
    // is the connection's, so a second stream could extend or finish a transfer the first had opened, and the two could
    // update its checksum, counts, and buffer at once (November 26 #1). Only the stream that opened a transfer may now.
    "writeChunkedResponsesToProxy should not let a second stream extend or finish a transfer another opened" {
      val owner = AgentContext("own-host")
      val scrape = victimScrape(owner)
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(scrape, Int.MAX_VALUE) }
      val contextManager = AgentContextManager(isTestMode = true)
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager, agentContextManager = contextManager)
      val service = ProxyServiceImpl(proxy)

      fun chunkAndSummary(text: String): List<ChunkedScrapeResponse> {
        val data = text.toByteArray()
        return [chunkFor(scrape.scrapeId, data), summaryFor(scrape.scrapeId, data)]
      }
      val header = chunkedHeaderFrom(owner.agentId, scrape.scrapeId)
      val opened = CompletableDeferred<Unit>()
      val resume = CompletableDeferred<Unit>()

      onConnection(owner.agentId) {
        coroutineScope {
          // The first stream opens the transfer, then waits; undispatched, so it reads this connection as it starts.
          val first =
            launch(start = CoroutineStart.UNDISPATCHED) {
              service.writeChunkedResponsesToProxy(
                flow {
                  emit(header)
                  opened.complete(Unit)
                  resume.await()
                  chunkAndSummary("first 1").forEach { emit(it) }
                },
              )
            }
          opened.await()
          service.writeChunkedResponsesToProxy(chunkAndSummary("second 2").asFlow())
          resume.complete(Unit)
          first.join()
        }
      }

      scrape.proxyFailure.shouldBeNull()
      scrape.scrapeResults?.srContentAsZipped?.decodeToString() shouldBe "first 1"
      contextManager.chunkedContextMapView.shouldBeEmpty()
    }

    // A chunk past the in-flight result budget fails its scrape and ends its transfer, whose later chunks and summary
    // find none (December 4 audit, #11).
    "writeChunkedResponsesToProxy should end a transfer whose chunk doesn't fit the in-flight result budget" {
      val contextManager = AgentContextManager(isTestMode = true)
      val scrapeRequestManager = ScrapeRequestManager(resultBytes = ResultBytes(maxTotal = 20, maxPerIdentity = 20))
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager, agentContextManager = contextManager)
      val wrapper = victimScrape(AgentContext("agent-host"))
      scrapeRequestManager.tryAddToScrapeRequestMap(wrapper, maxInFlight = 10) shouldBe true
      val scrapeId = wrapper.scrapeId
      val data = "sixteen bytes!!!".toByteArray()

      ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(
        flowOf(
          chunkedHeaderFrom(wrapper.agentContext.agentId, scrapeId),
          chunkFor(scrapeId, data, count = 1),
          chunkFor(scrapeId, data, count = 2),
          summaryFor(scrapeId, data),
        ),
      )

      wrapper.proxyFailure shouldBe ProxyFailure.RESULT_BYTES_LIMIT
      wrapper.scrapeResults.shouldNotBeNull().srFailureReason shouldContain "maxInFlightResultMBytes"
      contextManager.chunkedContextMapView.shouldBeEmpty()
      scrapeRequestManager.resultBytes.held shouldBe data.size
      scrapeRequestManager.removeFromScrapeRequestMap(scrapeId)
      scrapeRequestManager.resultBytes.held shouldBe 0
    }

    // One transfer is held to proxy.internal.maxZippedContentSizeMBytes as configured, here 1 MiB, in bytes, so a
    // hostile agent's transfer is bounded by the setting, not only by the in-flight result budgets, which have room.
    "a chunked transfer should fail its scrape at the chunk that takes it past maxZippedContentSizeMBytes" {
      val counters = ChunkFailureCounters()
      val owner = AgentContext("own-host")
      val scrape = victimScrape(owner)
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(scrape, Int.MAX_VALUE) }
      val contextManager = AgentContextManager(isTestMode = true)
      val proxy =
        createMockProxy(
          metrics = counters.metrics,
          scrapeRequestManager = scrapeRequestManager,
          agentContextManager = contextManager,
          configVals = proxyConfigVals("maxZippedContentSizeMBytes = 1"),
        )
      val data = ByteArray(600_000) { 'x'.code.toByte() }

      onConnection(owner.agentId) {
        ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(
          ([chunkedHeaderFrom(owner.agentId, scrape.scrapeId)] + chunksFor(scrape.scrapeId, [data, data])).asFlow(),
        )
      }

      scrape.proxyFailure shouldBe ProxyFailure.INVALID_RESPONSE
      scrape.scrapeResults.shouldNotBeNull().srFailureReason shouldContain
        "size 1200000 exceeds maximum allowed size ${1024 * 1024}"
      verify(exactly = 1) { counters.chunkStage.inc() }
      contextManager.chunkedContextMapView.shouldBeEmpty()
    }

    // The stream didn't open the victim's transfer, so it never extends it either way; the binding mismatch count is
    // what shows the connection's owner check refused it, rather than the check of which stream opened it.
    "writeChunkedResponsesToProxy should not apply a chunk to a transfer for another agent's scrape" {
      val counting = CountingProxyMetrics()
      val proxy = createMockProxy(metrics = counting.metrics)
      val contextManager = proxy.agentContextManager
      val scrapeRequestManager = proxy.scrapeRequestManager

      // The victim's in-progress transfer. A chunk with a bad checksum would fail validation, discard this
      // context, and fail the victim's scrape if it were ever applied.
      val victimHeader = chunkedScrapeResponse {
        header = headerData {
          headerValidResponse = true
          headerScrapeId = 904L
          headerAgentId = "victim-agent"
          headerStatusCode = 200
          headerContentType = "text/plain"
        }
      }
      every { contextManager.getChunkedContext(904L) } returns
        ChunkedContext(victimHeader, 1000000, AgentContext("victim-host"))

      val data = "forged chunk".toByteArray()
      val badChunk = chunkedScrapeResponse {
        chunk = chunkData {
          chunkScrapeId = 904L
          chunkCount = 1
          chunkByteCount = data.size
          chunkChecksum = 12345L
          chunkBytes = ByteString.copyFrom(data)
        }
      }

      onConnection("attacker-agent") {
        ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(flowOf(badChunk))
      }

      verify(exactly = 0) { contextManager.removeChunkedContext(904L) }
      verify(exactly = 0) { contextManager.removeChunkedContext(904L, any()) }
      verify(exactly = 0) { scrapeRequestManager.failScrapeRequest(904L, any(), any(), any()) }
      counting.bindingMismatches.labelValues("writeChunkedResponsesToProxy").get() shouldBe 1.0
    }

    "writeChunkedResponsesToProxy should not apply a summary to a transfer for another agent's scrape" {
      val counting = CountingProxyMetrics()
      val proxy = createMockProxy(metrics = counting.metrics)
      val contextManager = proxy.agentContextManager
      val scrapeRequestManager = proxy.scrapeRequestManager
      val victimHeader = chunkedScrapeResponse {
        header = headerData {
          headerValidResponse = true
          headerScrapeId = 905L
          headerAgentId = "victim-agent"
          headerStatusCode = 200
          headerContentType = "text/plain"
        }
      }
      every { contextManager.getChunkedContext(905L) } returns
        ChunkedContext(victimHeader, 1000000, AgentContext("victim-host"))

      val summary = chunkedScrapeResponse {
        summary = summaryData {
          summaryScrapeId = 905L
          summaryChunkCount = 1
          summaryByteCount = 10
          summaryChecksum = 12345L
        }
      }

      onConnection("attacker-agent") {
        ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(flowOf(summary))
      }

      // The victim's transfer must be left intact, and its scrape not completed.
      verify(exactly = 0) { contextManager.removeChunkedContext(905L, any()) }
      verify(exactly = 0) { scrapeRequestManager.assignScrapeResults(any(), any()) }
      counting.bindingMismatches.labelValues("writeChunkedResponsesToProxy").get() shouldBe 1.0
    }

    // ==================== ownership checked on the scrape the result completes ====================
    //
    // The ownership check and the completion used to be two lookups of the scrape map. A scrapeId not yet tracked
    // passed the check, so if the HTTP handler started tracking it for another agent before the second lookup, the
    // non-owner's result completed that agent's scrape. Scrape IDs are sequential, so an agent can aim at the next few.
    // There is now one lookup, which both the check and the act read; the seams below track the victim's scrape just
    // before it, or just after it.

    "writeResponsesToProxy should not let a non-owner complete a scrape tracked just before its result is applied" {
      val victim = victimScrape()
      val scrapeRequestManager = spyk(ScrapeRequestManager())
      every { scrapeRequestManager.assignScrapeResults(match { it.srScrapeId == victim.scrapeId }, any()) } answers {
        scrapeRequestManager.tryAddToScrapeRequestMap(victim, Int.MAX_VALUE)
        callOriginal()
      }
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager)

      val forged = scrapeResponse {
        agentId = "intruder-agent"
        scrapeId = victim.scrapeId
        validResponse = true
        statusCode = 200
        contentAsText = "forged_metric 1"
      }

      onConnection("intruder-agent") {
        ProxyServiceImpl(proxy).writeResponsesToProxy(flowOf(forged))
      }

      scrapeRequestManager.containsScrapeRequest(victim.scrapeId).shouldBeTrue()
      victim.scrapeResults.shouldBeNull()
    }

    // Through the chunked RPC the intruder couldn't fill the victim's scrape, since its chunks and summary were checked
    // once the scrape was tracked, but the transfer it opened was swept at the end of its stream, failing the victim's
    // scrape as abandoned.
    "writeChunkedResponsesToProxy should not let a non-owner open a transfer for a scrape tracked before its header" {
      val victim = victimScrape()
      val scrapeRequestManager = spyk(ScrapeRequestManager())
      every { scrapeRequestManager.getScrapeRequest(victim.scrapeId) } answers {
        scrapeRequestManager.tryAddToScrapeRequestMap(victim, Int.MAX_VALUE)
        callOriginal()
      }
      val contextManager = AgentContextManager(isTestMode = true)
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager, agentContextManager = contextManager)

      onConnection("intruder-agent") {
        ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(
          flowOf(chunkedHeaderFrom("intruder-agent", victim.scrapeId)),
        )
      }

      scrapeRequestManager.containsScrapeRequest(victim.scrapeId).shouldBeTrue()
      contextManager.chunkedContextMapView.shouldBeEmpty()
      victim.scrapeResults.shouldBeNull()
    }

    // The interleaving the old check lost: the scrapeId was untracked when looked up, and tracked for another agent
    // right after. An untracked scrapeId now has no owner to pass the check, so the header is dropped.
    "writeChunkedResponsesToProxy should drop a header for a scrape tracked just after its lookup" {
      val victim = victimScrape()
      val scrapeRequestManager = spyk(ScrapeRequestManager())
      every { scrapeRequestManager.getScrapeRequest(victim.scrapeId) } answers {
        callOriginal().also { scrapeRequestManager.tryAddToScrapeRequestMap(victim, Int.MAX_VALUE) }
      }
      val contextManager = AgentContextManager(isTestMode = true)
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager, agentContextManager = contextManager)

      onConnection("intruder-agent") {
        ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(
          flowOf(chunkedHeaderFrom("intruder-agent", victim.scrapeId)),
        )
      }

      scrapeRequestManager.containsScrapeRequest(victim.scrapeId).shouldBeTrue()
      contextManager.chunkedContextMapView.shouldBeEmpty()
      victim.scrapeResults.shouldBeNull()
    }

    // ==================== ownership never taken from the agent's own claim ====================
    //
    // A result's agentId and a chunked header's headerAgentId are what the agent says about itself. The tests above
    // set them to the intruder's own connection ID, so a check that trusted the claim instead of the connection would
    // still pass them. Here the intruder names the agent the scrape was sent to (November #33).

    "writeResponsesToProxy should ignore a result naming the scrape's agent from another connection" {
      val victim = victimScrape()
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(victim, Int.MAX_VALUE) }
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager)

      val forged = scrapeResponse {
        agentId = victim.agentContext.agentId
        scrapeId = victim.scrapeId
        validResponse = true
        statusCode = 200
        contentAsText = "forged_metric 1"
      }

      onConnection("attacker-agent") {
        ProxyServiceImpl(proxy).writeResponsesToProxy(flowOf(forged))
      }

      victim.scrapeResults.shouldBeNull()
    }

    "writeResponsesToProxy should not fail a scrape when a result naming its agent from another connection throws" {
      val victim = victimScrape()
      val scrapeRequestManager = spyk(ScrapeRequestManager()).apply { tryAddToScrapeRequestMap(victim, Int.MAX_VALUE) }
      every { scrapeRequestManager.assignScrapeResults(any(), any()) } answers { error("Simulated processing failure") }
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager)

      val malformed = scrapeResponse {
        agentId = victim.agentContext.agentId
        scrapeId = victim.scrapeId
        validResponse = true
        statusCode = 200
      }

      onConnection("attacker-agent") {
        ProxyServiceImpl(proxy).writeResponsesToProxy(flowOf(malformed))
      }

      // The failure path reached failScrapeRequest, whose owner check read the connection, not the response.
      verify { scrapeRequestManager.failScrapeRequest(victim.scrapeId, any(), ProxyFailure.INVALID_RESPONSE, any()) }
      victim.scrapeResults.shouldBeNull()
      victim.proxyFailure.shouldBeNull()
    }

    "writeChunkedResponsesToProxy should not open a transfer for a header naming the scrape's agent" {
      val victim = victimScrape()
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(victim, Int.MAX_VALUE) }
      val contextManager = AgentContextManager(isTestMode = true)
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager, agentContextManager = contextManager)
      val opened = CompletableDeferred<Int>()

      onConnection("attacker-agent") {
        ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(
          flow {
            emit(chunkedHeaderFrom(victim.agentContext.agentId, victim.scrapeId))
            opened.complete(contextManager.chunkedContextSize)
          },
        )
      }

      opened.await() shouldBe 0
      // Nor did the end-of-stream sweep fail the victim's scrape as abandoned.
      victim.scrapeResults.shouldBeNull()
      victim.proxyFailure.shouldBeNull()
    }

    // The whole transfer an intruder would send to fill another agent's scrape with its own metrics: the header names
    // that agent, and every count and checksum is right.
    "writeChunkedResponsesToProxy should not complete a scrape from a transfer naming its agent" {
      val victim = victimScrape()
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(victim, Int.MAX_VALUE) }
      val contextManager = AgentContextManager(isTestMode = true)
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager, agentContextManager = contextManager)

      val data = "forged_metric 1".toByteArray()
      val crc = CRC32().apply { update(data) }
      val chunk = chunkedScrapeResponse {
        chunk = chunkData {
          chunkScrapeId = victim.scrapeId
          chunkCount = 1
          chunkByteCount = data.size
          chunkChecksum = crc.value
          chunkBytes = ByteString.copyFrom(data)
        }
      }
      val summary = chunkedScrapeResponse {
        summary = summaryData {
          summaryScrapeId = victim.scrapeId
          summaryChunkCount = 1
          summaryByteCount = data.size
          summaryChecksum = crc.value
        }
      }

      onConnection("attacker-agent") {
        ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(
          flowOf(chunkedHeaderFrom(victim.agentContext.agentId, victim.scrapeId), chunk, summary),
        )
      }

      contextManager.chunkedContextMapView.shouldBeEmpty()
      victim.scrapeResults.shouldBeNull()
      victim.proxyFailure.shouldBeNull()
    }

    // ==================== chunked transfers swept when the stream is cancelled ====================

    // When an agent disconnects mid-transfer, grpc-kotlin cancels the RPC. The end-of-stream sweep ran after
    // runCatchingCancellable, which rethrows CancellationException, so it was skipped in the most common way a stream
    // ends, leaving the buffer to removeAgentContext's reclaim, which misses a transfer opened while it runs.
    "writeChunkedResponsesToProxy should sweep a transfer left unfinished when the stream is cancelled" {
      val owner = AgentContext("owner-host")
      val scrape = ScrapeRequestWrapper(owner, "metrics", "", "", null, false)
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(scrape, Int.MAX_VALUE) }
      val contextManager = AgentContextManager(isTestMode = true)
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager, agentContextManager = contextManager)

      val header = chunkedScrapeResponse {
        header = headerData {
          headerValidResponse = true
          headerScrapeId = scrape.scrapeId
          headerAgentId = owner.agentId
          headerStatusCode = 200
          headerContentType = "text/plain"
        }
      }
      val disconnected = flow {
        emit(header)
        throw kotlinx.coroutines.CancellationException("agent disconnected mid-transfer")
      }

      shouldThrow<kotlinx.coroutines.CancellationException> {
        onConnection(owner.agentId) {
          ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(disconnected)
        }
      }

      contextManager.chunkedContextMapView.shouldBeEmpty()
      scrape.proxyFailure shouldBe ProxyFailure.AGENT_DISCONNECTED
    }

    // ==================== chunked transfers end with their scrape (November #13) ====================
    //
    // A transfer stayed in the chunked map after its scrape's handler had returned, for as long as the agent kept its
    // stream open: an agent that answered a scrape on writeResponsesToProxy, and then sent that scrape's chunks but no
    // summary, kept up to maxZippedContentSizeMBytes, plus a header of up to 4 MiB, per scrape. Each check below runs
    // while the stream is still open, since the end-of-stream sweep removes whatever is left.

    "writeChunkedResponsesToProxy should drop a transfer whose scrape was answered on the other stream" {
      val owner = AgentContext("owner-host")
      val scrape = ScrapeRequestWrapper(owner, "metrics", "", "", null, false)
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(scrape, Int.MAX_VALUE) }
      val contextManager = AgentContextManager(isTestMode = true)
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager, agentContextManager = contextManager)
      val openAfterHeader = CompletableDeferred<Int>()
      val openAfterChunk = CompletableDeferred<Int>()

      onConnection(owner.agentId) {
        ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(
          flow {
            emit(chunkedHeaderFrom(owner.agentId, scrape.scrapeId))
            openAfterHeader.complete(contextManager.chunkedContextSize)
            // The agent answers the same scrape on writeResponsesToProxy, so its handler returns and stops tracking it.
            scrapeRequestManager.assignScrapeResults(
              ScrapeResults(srAgentId = owner.agentId, srScrapeId = scrape.scrapeId, srStatusCode = 200),
            ) { true }
            scrapeRequestManager.removeFromScrapeRequestMap(scrape.scrapeId)
            emit(chunkFor(scrape.scrapeId, "metric 1".toByteArray()))
            openAfterChunk.complete(contextManager.chunkedContextSize)
          },
        )
      }

      openAfterHeader.await() shouldBe 1
      openAfterChunk.await() shouldBe 0
    }

    // The handler's finally (ScrapeDispatch.dispatchScrapeRequest) runs between the header's lookup of the scrape and
    // the store of its transfer: it stops tracking the scrape, then finds no transfer to remove.
    "writeChunkedResponsesToProxy should not keep a transfer whose scrape ended just before it was stored" {
      val owner = AgentContext("owner-host")
      val scrape = ScrapeRequestWrapper(owner, "metrics", "", "", null, false)
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(scrape, Int.MAX_VALUE) }
      val contextManager = spyk(AgentContextManager(isTestMode = true))
      every { contextManager.putChunkedContext(scrape.scrapeId, any()) } answers {
        scrapeRequestManager.removeFromScrapeRequestMap(scrape.scrapeId)
        contextManager.removeChunkedContext(scrape.scrapeId)
        callOriginal()
      }
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager, agentContextManager = contextManager)
      val open = CompletableDeferred<Int>()

      onConnection(owner.agentId) {
        ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(
          flow {
            emit(chunkedHeaderFrom(owner.agentId, scrape.scrapeId))
            open.complete(contextManager.chunkedContextSize)
          },
        )
      }

      verify(exactly = 1) { contextManager.putChunkedContext(scrape.scrapeId, any()) }
      open.await() shouldBe 0
    }

    // The stream kept each transfer it opened until its next message for the scrape, 50 open transfers, or its end, so
    // an agent that stopped halfway through its transfers, and kept the stream open, held each one's chunks in the
    // proxy after the scrape had given back what they were charged against the in-flight result budgets.
    "writeChunkedResponsesToProxy should let go of an unfinished transfer's chunks as its scrape ends" {
      val owner = AgentContext("owner-host")
      val scrape = ScrapeRequestWrapper(owner, "metrics", "", "", null, false)
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(scrape, Int.MAX_VALUE) }
      val contextManager = AgentContextManager(isTestMode = true)
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager, agentContextManager = contextManager)
      val held = CompletableDeferred<Int>()

      onConnection(owner.agentId) {
        ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(
          flow {
            emit(chunkedHeaderFrom(owner.agentId, scrape.scrapeId))
            emit(chunkFor(scrape.scrapeId, "metric 1".toByteArray()))
            val transfer = WeakReference(contextManager.getChunkedContext(scrape.scrapeId).shouldNotBeNull())
            // The scrape times out: its handler stops tracking it, then removes its transfer. The stream stays open.
            scrapeRequestManager.removeFromScrapeRequestMap(scrape.scrapeId)
            contextManager.removeChunkedContext(scrape.scrapeId)
            held.complete(reachableAfterGc(listOf(transfer)))
          },
        )
      }

      held.await() shouldBe 0
    }

    // One stream may have at most twice scrapeRequestBacklogUnhealthySize transfers under way, the cap on an agent's
    // queue; here that is 2. The stock agent sends each transfer whole before the next, so it has one at a time.
    "writeChunkedResponsesToProxy should refuse a transfer beyond the most one stream may have under way" {
      val proxy =
        createMockProxy(
          agentContextManager = AgentContextManager(isTestMode = true),
          configVals = proxyConfigVals("scrapeRequestBacklogUnhealthySize = 1"),
        )
      val scrapeRequestManager = proxy.scrapeRequestManager
      val contextManager = proxy.agentContextManager
      val open = CompletableDeferred<Set<Long>>()

      ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(
        flow {
          (961L..963L).forEach { emit(chunkedHeaderFrom("agent-1", it)) }
          open.complete(contextManager.chunkedContextMapView.keys.toSet())
        },
      )

      open.await() shouldBe [961L, 962L]
      // The refused transfer's scrape is failed at once, rather than left to time out.
      verify(exactly = 1) {
        scrapeRequestManager.failScrapeRequest(963L, any(), ProxyFailure.INVALID_RESPONSE, any())
      }
      verify(exactly = 0) { scrapeRequestManager.failScrapeRequest(961L, any(), ProxyFailure.INVALID_RESPONSE, any()) }
    }

    // A transfer keeps its header until it ends; gRPC's 4 MiB message limit was the only bound on the header's strings.
    "writeChunkedResponsesToProxy should cut the header's strings when the transfer opens" {
      val owner = AgentContext("owner-host")
      val scrape = ScrapeRequestWrapper(owner, "metrics", "", "", null, false)
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(scrape, Int.MAX_VALUE) }
      val proxy =
        createMockProxy(
          scrapeRequestManager = scrapeRequestManager,
          agentContextManager = AgentContextManager(isTestMode = true),
        )
      val limit = ResultFields.MAX_RESULT_FIELD_LENGTH
      val long = "x".repeat(1_000_000)
      val data = "metric 1".toByteArray()
      val crc = CRC32().apply { update(data) }
      val header = chunkedScrapeResponse {
        header = headerData {
          headerValidResponse = true
          headerScrapeId = scrape.scrapeId
          headerAgentId = "agent-$long"
          headerStatusCode = 200
          headerContentType = "text/plain; $long"
          headerUrl = "http://target/metrics?$long"
          headerFailureReason = "reason $long"
        }
      }
      val summary = chunkedScrapeResponse {
        summary = summaryData {
          summaryScrapeId = scrape.scrapeId
          summaryChunkCount = 1
          summaryByteCount = data.size
          summaryChecksum = crc.value
        }
      }

      onConnection(owner.agentId) {
        ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(flowOf(header, chunkFor(scrape.scrapeId, data), summary))
      }

      val results = scrape.scrapeResults.shouldNotBeNull()
      results.srAgentId shouldBe "agent-$long".take(limit)
      results.srContentType shouldBe "text/plain; $long".take(limit)
      results.srUrl shouldBe "http://target/metrics?$long".take(limit)
      results.srFailureReason shouldBe "reason $long".take(limit)
    }

    // A result sent whole had no bound on its strings but gRPC's 4 MiB message limit, though a chunked transfer's
    // header was cut to the same strings' limit, so a content type of megabytes reached the scrape's response header.
    "writeResponsesToProxy should cut the result's strings as a chunked header's are, and leave its body whole" {
      val owner = AgentContext("owner-host")
      val scrape = ScrapeRequestWrapper(owner, "metrics", "", "", null, false)
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(scrape, Int.MAX_VALUE) }
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager)
      val limit = ResultFields.MAX_RESULT_FIELD_LENGTH
      val long = "x".repeat(1_000_000)
      val response = scrapeResponse {
        agentId = "agent-$long"
        scrapeId = scrape.scrapeId
        validResponse = true
        statusCode = 200
        contentType = "text/plain; $long"
        url = "http://target/metrics?$long"
        failureReason = "reason $long"
        contentAsText = "metric $long"
      }

      onConnection(owner.agentId) {
        ProxyServiceImpl(proxy).writeResponsesToProxy(flowOf(response))
      }

      val results = scrape.scrapeResults.shouldNotBeNull()
      results.srAgentId shouldBe "agent-$long".take(limit)
      results.srContentType shouldBe "text/plain; $long".take(limit)
      results.srUrl shouldBe "http://target/metrics?$long".take(limit)
      results.srFailureReason shouldBe "reason $long".take(limit)
      results.srContentAsText shouldBe "metric $long"
    }

    // An older agent masks fewer of them, and the proxy logs a failure's reason and shows it on its dashboard.
    "a result's URL and failure reason should have the logins in them masked, sent whole or chunked" {
      val sentUrl = "http://ops:Sek/ret2@host/metrics?token=abc"
      val shownUrl = "http://***@host/metrics?token=***"
      val sentReason = "Request timeout has expired [url=$sentUrl, request_timeout=5 ms]"
      val response = scrapeResponse {
        agentId = "agent-1"
        url = sentUrl
        failureReason = sentReason
        contentType = "text/plain"
      }
      val chunked = chunkedScrapeResponse {
        header = headerData {
          headerAgentId = "agent-1"
          headerUrl = sentUrl
          headerFailureReason = sentReason
          headerContentType = "text/plain"
        }
      }

      val whole = ResultFields.boundedResponse(response)
      val header = ResultFields.boundedHeader(chunked).header

      [whole.url, header.headerUrl].forEach { it shouldBe shownUrl }
      [whole.failureReason, header.headerFailureReason].forEach {
        it shouldBe "Request timeout has expired [url=$shownUrl, request_timeout=5 ms]"
      }
      [whole.agentId, header.headerAgentId] shouldBe ["agent-1", "agent-1"]
      // A newer agent's are masked already, and stay as they are
      ResultFields.boundedResponse(whole) shouldBe whole
    }

    // ==================== late results logged at DEBUG (November #3) ====================
    //
    // A scrape that hits Prometheus's timeout usually gets its answer just after the handler stopped tracking it, which
    // the client_cancelled and timed_out outcomes already record. Each such answer logged a WARN, and a chunked one a
    // WARN for its header, one for each chunk, and one for its summary.

    "a result, and a 10-chunk transfer, for a scrape no longer tracked should log nothing above DEBUG" {
      val proxy =
        createMockProxy(
          scrapeRequestManager = ScrapeRequestManager(),
          agentContextManager = AgentContextManager(isTestMode = true),
        )
      val lateId = 970L
      val data = "metric 1\n".toByteArray()
      val crc = CRC32()
      val chunks = (1..10).map { count -> chunkFor(lateId, data, count, crc.apply { update(data) }) }
      val summary = chunkedScrapeResponse {
        summary = summaryData {
          summaryScrapeId = lateId
          summaryChunkCount = 10
          summaryByteCount = data.size * 10
          summaryChecksum = crc.value
        }
      }
      val late = scrapeResponse {
        agentId = "agent-1"
        scrapeId = lateId + 1
        validResponse = true
        statusCode = 200
        contentAsText = "metric 1"
      }

      val events =
        captureLogs("io.prometheus.proxy", Level.DEBUG) {
          ProxyServiceImpl(proxy).writeResponsesToProxy(flowOf(late))
          ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(
            flowOf(chunkedHeaderFrom("agent-1", lateId), *chunks.toTypedArray(), summary),
          )
        }

      events.filter { it.level.isGreaterOrEqual(Level.INFO) }.map { it.formattedMessage }.shouldBeEmpty()
      // Logged once for the transfer, not once for each chunk.
      events.count { it.formattedMessage.startsWith("Missing chunked context for chunk") } shouldBe 1
    }

    "a transfer whose scrape ends partway should log nothing above DEBUG for the rest of it" {
      val owner = AgentContext("owner-host")
      val scrape = ScrapeRequestWrapper(owner, "metrics", "", "", null, false)
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(scrape, Int.MAX_VALUE) }
      val contextManager = AgentContextManager(isTestMode = true)
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager, agentContextManager = contextManager)
      val data = "metric 1\n".toByteArray()
      val crc = CRC32()
      val chunks = (1..10).map { count -> chunkFor(scrape.scrapeId, data, count, crc.apply { update(data) }) }
      val summary = chunkedScrapeResponse {
        summary = summaryData {
          summaryScrapeId = scrape.scrapeId
          summaryChunkCount = 10
          summaryByteCount = data.size * 10
          summaryChecksum = crc.value
        }
      }

      val events =
        captureLogs("io.prometheus.proxy", Level.DEBUG) {
          onConnection(owner.agentId) {
            ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(
              flow {
                emit(chunkedHeaderFrom(owner.agentId, scrape.scrapeId))
                emit(chunks.first())
                // The handler times out: it stops tracking the scrape, then removes the transfer.
                scrapeRequestManager.removeFromScrapeRequestMap(scrape.scrapeId)
                contextManager.removeChunkedContext(scrape.scrapeId)
                chunks.drop(1).forEach { emit(it) }
                emit(summary)
              },
            )
          }
        }

      events.filter { it.level.isGreaterOrEqual(Level.INFO) }.map { it.formattedMessage }.shouldBeEmpty()
      contextManager.chunkedContextMapView.shouldBeEmpty()
    }

    // ==================== heartbeats bound to the connection ====================

    "sendHeartBeat should reject a request whose agentId is not the connection's" {
      val proxy = createMockProxy()
      val agentContextManager = proxy.agentContextManager
      val victimContext = mockk<AgentContext>(relaxed = true)
      every { victimContext.agentId } returns "victim-agent"
      every { agentContextManager.getAgentContext("victim-agent") } returns victimContext

      val response =
        onConnection("attacker-agent") {
          ProxyServiceImpl(proxy).sendHeartBeat(heartBeatRequest { agentId = "victim-agent" })
        }

      response.valid.shouldBeFalse()
      response.reason shouldContain "does not match"
      // A spoofed heartbeat must not keep the victim's context from being evicted.
      verify(exactly = 0) { victimContext.markActivityTime(any()) }
    }

    "sendHeartBeat should accept a request whose agentId is the connection's" {
      val proxy = createMockProxy()
      val agentContextManager = proxy.agentContextManager
      val ownContext = mockk<AgentContext>(relaxed = true)
      every { ownContext.agentId } returns "own-agent"
      every { ownContext.hold } returns ConnectionHold()
      every { agentContextManager.getAgentContext("own-agent") } returns ownContext

      val response =
        onConnection("own-agent") {
          ProxyServiceImpl(proxy).sendHeartBeat(heartBeatRequest { agentId = "own-agent" })
        }

      response.valid.shouldBeTrue()
      verify { ownContext.markActivityTime(false) }
    }

    // ==================== identity binding with the transport filter disabled ====================
    //
    // With transportFilterDisabled (the nginx deployment) there is no transport-assigned agentId, so the
    // connection check above can't run. The only per-call signal is the auth identity the token resolved
    // to. connectAgentWithTransportFilterDisabled records it on the new AgentContext, and every later call
    // naming that agent must present the same identity -- otherwise an agent authenticated as one identity
    // could act on an agent that connected as another.

    suspend fun <T> asIdentity(
      identityName: String,
      block: suspend () -> T,
    ): T = withIdentity(AgentIdentity(identityName, ByteArray(0), []), block)

    "connectAgentWithTransportFilterDisabled should record the caller's identity on the new agent context" {
      val proxy = createMockProxy(transportFilterDisabled = true)
      val agentContextManager = proxy.agentContextManager

      asIdentity("team-a") {
        ProxyServiceImpl(proxy).connectAgentWithTransportFilterDisabled(EMPTY_INSTANCE)
      }

      val added = slot<AgentContext>()
      verify { agentContextManager.addAgentContextWithinLimit(capture(added), any()) }
      added.captured.authIdentityName shouldBe "team-a"
    }

    // Each connect created and announced a context, which lasted until its stream ended or it was evicted, with no
    // limit, so one caller could hold as many as it could make in ~70s (November #17).
    "10,000 connects by one identity should leave at most maxAgentsPerIdentity agents" {
      val contextManager = AgentContextManager(isTestMode = true)
      val proxy = createMockProxy(transportFilterDisabled = true, agentContextManager = contextManager)
      every { proxy.maxAgentsPerIdentity } returns 100
      val service = ProxyServiceImpl(proxy)

      val refusals =
        asIdentity("team-a") {
          (1..10_000).mapNotNull {
            runCatching { service.connectAgentWithTransportFilterDisabled(EMPTY_INSTANCE) }.exceptionOrNull()
          }
        }

      contextManager.agentContextSize shouldBe 100
      refusals.size shouldBe 9_900
      refusals.map { (it as? StatusException)?.status?.code }.toSet() shouldBe [Status.Code.RESOURCE_EXHAUSTED]
    }

    "maxAgentsPerIdentity should limit each identity separately, and free a slot when an agent goes" {
      val contextManager = AgentContextManager(isTestMode = true)
      val proxy = createMockProxy(transportFilterDisabled = true, agentContextManager = contextManager)
      every { proxy.maxAgentsPerIdentity } returns 2
      val service = ProxyServiceImpl(proxy)

      suspend fun connectAs(identity: String) =
        asIdentity(identity) { runCatching { service.connectAgentWithTransportFilterDisabled(EMPTY_INSTANCE) } }

      val teamA = [connectAs("team-a"), connectAs("team-a")]
      connectAs("team-a").isFailure.shouldBeTrue()
      // Another identity isn't held up by team-a's agents.
      connectAs("team-b").isSuccess.shouldBeTrue()

      contextManager.removeFromContextManager(teamA.first().getOrThrow().agentId, RemovalReason.TERMINATION)

      connectAs("team-a").isSuccess.shouldBeTrue()
      contextManager.agentContextSize shouldBe 3
    }

    "maxAgentsPerIdentity of 0 should not limit connects" {
      val contextManager = AgentContextManager(isTestMode = true)
      val proxy = createMockProxy(transportFilterDisabled = true, agentContextManager = contextManager)
      every { proxy.maxAgentsPerIdentity } returns 0
      val service = ProxyServiceImpl(proxy)

      asIdentity("team-a") { repeat(500) { service.connectAgentWithTransportFilterDisabled(EMPTY_INSTANCE) } }

      contextManager.agentContextSize shouldBe 500
    }

    // With agent auth off every agent has the empty identity, so the limit is a total.
    "maxAgentsPerIdentity should count every agent together when agent auth is off" {
      val contextManager = AgentContextManager(isTestMode = true)
      val proxy = createMockProxy(transportFilterDisabled = true, agentContextManager = contextManager)
      every { proxy.maxAgentsPerIdentity } returns 3
      val service = ProxyServiceImpl(proxy)

      val outcomes = (1..5).map { runCatching { service.connectAgentWithTransportFilterDisabled(EMPTY_INSTANCE) } }

      outcomes.count { it.isSuccess } shouldBe 3
      contextManager.agentContextSize shouldBe 3
    }

    "registerPath should reject an agentId whose context is bound to a different identity" {
      val proxy = createMockProxy(transportFilterDisabled = true)
      val agentContextManager = proxy.agentContextManager
      val pathManager = proxy.pathManager
      val victimContext = AgentContext("victim-host", authIdentityName = "team-a")
      every { agentContextManager.getAgentContext(victimContext.agentId) } returns victimContext
      // Stubbed to succeed so a rejection can only come from the identity check.
      every { pathManager.addPath(any(), any(), any(), any()) } returns null
      every { pathManager.pathCountFor(victimContext.agentId) } returns 7

      val response =
        asIdentity("team-b") {
          ProxyServiceImpl(proxy).registerPath(
            registerPathRequest {
              agentId = victimContext.agentId
              path = "any_metrics"
            },
          )
        }

      response.valid.shouldBeFalse()
      // Answered as an agent the proxy doesn't know (December 4 audit, #30).
      response.reason shouldBe "Invalid agentId: ${victimContext.agentId} (registerPath)"
      response.rejectionCause shouldBe PathRejectionCause.INVALID_AGENT
      response.pathCount shouldBe 0
      verify(exactly = 0) { pathManager.addPath(any(), any(), any(), any()) }
    }

    "registerPath should allow an agentId whose context is bound to the caller's identity" {
      val proxy = createMockProxy(transportFilterDisabled = true)
      val agentContextManager = proxy.agentContextManager
      val pathManager = proxy.pathManager
      val ownContext = AgentContext("own-host", authIdentityName = "team-a")
      every { agentContextManager.getAgentContext(ownContext.agentId) } returns ownContext
      every { pathManager.addPath(any(), any(), any(), match { it.identityName == "team-a" }) } returns null

      val response =
        asIdentity("team-a") {
          ProxyServiceImpl(proxy).registerPath(
            registerPathRequest {
              agentId = ownContext.agentId
              path = "any_metrics"
            },
          )
        }

      response.valid.shouldBeTrue()
      verify { pathManager.addPath("any_metrics", any(), ownContext, match { it.identityName == "team-a" }) }
    }

    // Contexts the transport filter creates, and contexts created without auth, record no identity. Binding
    // must not reject those, or enabling auth would break every filter-enabled deployment.
    "registerPath should allow a caller identity when the agent context has no bound identity" {
      val proxy = createMockProxy()
      val agentContextManager = proxy.agentContextManager
      val pathManager = proxy.pathManager
      val unboundContext = AgentContext("some-host")
      every { agentContextManager.getAgentContext(unboundContext.agentId) } returns unboundContext
      every { pathManager.addPath(any(), any(), any(), match { it.identityName == "team-a" }) } returns null

      val response =
        asIdentity("team-a") {
          ProxyServiceImpl(proxy).registerPath(
            registerPathRequest {
              agentId = unboundContext.agentId
              path = "any_metrics"
            },
          )
        }

      response.valid.shouldBeTrue()
    }

    "unregisterPath should reject an agentId whose context is bound to a different identity" {
      val proxy = createMockProxy(transportFilterDisabled = true)
      val agentContextManager = proxy.agentContextManager
      val pathManager = proxy.pathManager
      val victimContext = AgentContext("victim-host", authIdentityName = "team-a")
      every { agentContextManager.getAgentContext(victimContext.agentId) } returns victimContext

      val response =
        asIdentity("team-b") {
          ProxyServiceImpl(proxy).unregisterPath(
            unregisterPathRequest {
              agentId = victimContext.agentId
              path = "team_a_metrics"
            },
          )
        }

      response.valid.shouldBeFalse()
      coVerify(exactly = 0) { pathManager.removePath(any(), any()) }
    }

    "pathMapSize should answer 0 for an agentId whose context is bound to a different identity" {
      val proxy = createMockProxy(transportFilterDisabled = true)
      val victimContext = AgentContext("victim-host", authIdentityName = "team-a")
      every { proxy.agentContextManager.getAgentContext(victimContext.agentId) } returns victimContext
      every { proxy.pathManager.pathCountFor(victimContext.agentId) } returns 7

      val response =
        asIdentity("team-b") {
          ProxyServiceImpl(proxy).pathMapSize(pathMapSizeRequest { agentId = victimContext.agentId })
        }

      response.pathCount shouldBe 0
    }

    "registerAgent should reject an agentId whose context is bound to a different identity" {
      val proxy = createMockProxy(transportFilterDisabled = true)
      val agentContextManager = proxy.agentContextManager
      val victimContext = AgentContext("victim-host", authIdentityName = "team-a")
      every { agentContextManager.getAgentContext(victimContext.agentId) } returns victimContext

      val response =
        asIdentity("team-b") {
          ProxyServiceImpl(proxy).registerAgent(
            registerAgentRequest {
              agentId = victimContext.agentId
              agentName = "spoofed-name"
            },
          )
        }

      response.valid.shouldBeFalse()
      victimContext.agentName shouldBe "Unassigned"
    }

    "readRequestsFromProxy should reject an agentId whose context is bound to a different identity" {
      val proxy = createMockProxy(transportFilterDisabled = true)
      val agentContextManager = proxy.agentContextManager
      val victimContext = AgentContext("victim-host", authIdentityName = "team-a")
      // Invalidated so an unfixed build exits the read loop at once instead of waiting on the queue.
      victimContext.invalidate()
      every { agentContextManager.getAgentContext(victimContext.agentId) } returns victimContext

      val exception =
        asIdentity("team-b") {
          shouldThrow<StatusException> {
            ProxyServiceImpl(proxy).readRequestsFromProxy(agentInfo { agentId = victimContext.agentId }).collect {}
          }
        }

      exception.status.code shouldBe Status.NOT_FOUND.code
      // With the transport filter disabled, a stream's end removes the context it streamed, so a refused stream,
      // which streamed nothing, must remove nothing.
      verify(exactly = 0) { proxy.removeAgentContext(any(), any()) }
      verify(exactly = 0) { proxy.removeAgentContextIfCurrent(any(), any()) }
    }

    // The identity was checked on one lookup and the stream read from a second, so a caller that named an agentId
    // before it was assigned passed the check while it was free, and then streamed the context another identity
    // connected with under it: that agent's scrape requests, forwarded Authorization header included (November #14).
    "readRequestsFromProxy should not stream a context that appears after its lookup found none" {
      val proxy = createMockProxy(transportFilterDisabled = true)
      val victim = mockk<AgentContext>(relaxed = true)
      val victimRequest = mockk<ScrapeRequest>(relaxed = true)
      val queued = mockk<ScrapeRequestWrapper>(relaxed = true)
      every { victim.agentId } returns "7"
      every { victim.authIdentityName } returns "team-b"
      every { victim.isValid() } returnsMany [true, false]
      every { queued.scrapeRequest } returns victimRequest
      coEvery { victim.readScrapeRequest() } returns queued andThen null
      every { proxy.agentContextManager.getAgentContext("7") } returnsMany [null, victim]

      val emitted: MutableList<ScrapeRequest> = []
      val failure =
        asIdentity("team-a") {
          runCatching {
            ProxyServiceImpl(proxy).readRequestsFromProxy(agentInfo { agentId = "7" }).collect { emitted += it }
          }
        }.exceptionOrNull()

      emitted.shouldBeEmpty()
      (failure as? StatusException)?.status?.code shouldBe Status.Code.NOT_FOUND
    }

    // When the second lookup found nothing as well, the stream threw NOT_FOUND, and its finally then removed whatever
    // context had been added under that agentId in the meantime, though it belonged to another identity: the
    // victim's paths dropped and its scrapes failed (November #14).
    "readRequestsFromProxy should not remove a context added after its lookup found none" {
      val contextManager = spyk(AgentContextManager(isTestMode = true))
      val proxy = createMockProxy(transportFilterDisabled = true, agentContextManager = contextManager)
      // The mocked proxy removes for real, so a stream's finally removes what it names.
      every { proxy.removeAgentContext(any(), any()) } answers {
        contextManager.removeFromContextManager(firstArg(), secondArg())
      }
      every { proxy.removeAgentContextIfCurrent(any(), any()) } answers {
        contextManager.removeFromContextManagerIfCurrent(firstArg(), secondArg())
      }
      val victim = AgentContext("victim-host", authIdentityName = "team-b")
      // The victim connects just after the lookup finds nothing, and before the stream that named it ends.
      every { contextManager.getAgentContext(victim.agentId) } answers {
        contextManager.addAgentContext(victim)
        null
      } andThen null

      val failure =
        asIdentity("team-a") {
          runCatching {
            ProxyServiceImpl(proxy).readRequestsFromProxy(agentInfo { agentId = victim.agentId }).collect {}
          }
        }.exceptionOrNull()

      (failure as? StatusException)?.status?.code shouldBe Status.Code.NOT_FOUND
      contextManager.agentContextEntries.map { it.value } shouldBe [victim]
      victim.isValid().shouldBeTrue()
    }

    "sendHeartBeat should reject an agentId whose context is bound to a different identity" {
      val proxy = createMockProxy(transportFilterDisabled = true)
      val agentContextManager = proxy.agentContextManager
      val victimContext = AgentContext("victim-host", authIdentityName = "team-a")
      every { agentContextManager.getAgentContext(victimContext.agentId) } returns victimContext

      val response =
        asIdentity("team-b") {
          ProxyServiceImpl(proxy).sendHeartBeat(heartBeatRequest { agentId = victimContext.agentId })
        }

      response.valid.shouldBeFalse()
    }

    // An identity probing the sequential agentIds told other identities' agents from free agentIds by the answer:
    // "bound to a different agent identity" and PERMISSION_DENIED, against "Invalid agentId" and NOT_FOUND. Both are
    // answered alike; the proxy's WARN and binding mismatch count keep the difference (December 4 audit, #30).
    "a call naming another identity's agent should be answered as one naming an agent the proxy doesn't know" {
      val proxy = createMockProxy(transportFilterDisabled = true)
      val victimContext = AgentContext("victim-host", authIdentityName = "team-a")
      every { proxy.agentContextManager.getAgentContext(victimContext.agentId) } returns victimContext
      every { proxy.agentContextManager.getAgentContext("unknown-agent") } returns null
      val service = ProxyServiceImpl(proxy)

      // What team-b is told for each call naming [id], with [id] itself left out.
      suspend fun answersFor(id: String): List<String> =
        asIdentity("team-b") {
          val stream =
            runCatching { service.readRequestsFromProxy(agentInfo { agentId = id }).collect {} }.exceptionOrNull()
          val registered =
            service.registerPath(
              registerPathRequest {
                agentId = id
                path = "any_metrics"
              },
            )
          val unregistered =
            service.unregisterPath(
              unregisterPathRequest {
                agentId = id
                path = "any_metrics"
              },
            )
          [
            service.registerAgent(registerAgentRequest { agentId = id }).reason,
            "${registered.valid} ${registered.reason} ${registered.rejectionCause} ${registered.pathCount}",
            "${unregistered.valid} ${unregistered.reason}",
            service.pathMapSize(pathMapSizeRequest { agentId = id }).pathCount.toString(),
            service.sendHeartBeat(heartBeatRequest { agentId = id }).reason,
            (stream as StatusException).status.let { "${it.code} ${it.description}" },
          ].map { it.replace("agentId: $id", "agentId: <id>") }
        }

      answersFor(victimContext.agentId) shouldBe answersFor("unknown-agent")
      victimContext.agentName shouldBe "Unassigned"
    }

    // The identity is read off the owner the tracked scrape holds. It was looked up in the AgentContextManager by the
    // owner's agentId, and a context that was missing or had no bound identity let the result through; the relaxed
    // manager here answers that lookup with an unbound mock context.
    "writeResponsesToProxy should ignore a result from a different identity when the transport filter is disabled" {
      val victim = victimScrape(AgentContext("victim-host", authIdentityName = "team-a"))
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(victim, Int.MAX_VALUE) }
      val proxy = createMockProxy(transportFilterDisabled = true, scrapeRequestManager = scrapeRequestManager)

      val forged = scrapeResponse {
        agentId = victim.agentContext.agentId
        scrapeId = victim.scrapeId
        validResponse = true
        statusCode = 200
      }

      asIdentity("team-b") {
        ProxyServiceImpl(proxy).writeResponsesToProxy(flowOf(forged))
      }

      victim.scrapeResults.shouldBeNull()
    }

    "writeResponsesToProxy should accept a result from the owner's identity when the transport filter is disabled" {
      val scrape = victimScrape(AgentContext("own-host", authIdentityName = "team-a"))
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(scrape, Int.MAX_VALUE) }
      val proxy = createMockProxy(transportFilterDisabled = true, scrapeRequestManager = scrapeRequestManager)

      val response = scrapeResponse {
        agentId = scrape.agentContext.agentId
        scrapeId = scrape.scrapeId
        validResponse = true
        statusCode = 200
      }

      asIdentity("team-a") {
        ProxyServiceImpl(proxy).writeResponsesToProxy(flowOf(response))
      }

      scrape.scrapeResults?.srScrapeId shouldBe scrape.scrapeId
    }

    "writeChunkedResponsesToProxy should not open a transfer for another identity with the transport filter disabled" {
      val victim = victimScrape(AgentContext("victim-host", authIdentityName = "team-a"))
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(victim, Int.MAX_VALUE) }
      val contextManager = AgentContextManager(isTestMode = true)
      val proxy =
        createMockProxy(
          transportFilterDisabled = true,
          scrapeRequestManager = scrapeRequestManager,
          agentContextManager = contextManager,
        )
      val opened = CompletableDeferred<Int>()

      asIdentity("team-b") {
        ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(
          flow {
            emit(chunkedHeaderFrom(victim.agentContext.agentId, victim.scrapeId))
            opened.complete(contextManager.chunkedContextSize)
          },
        )
      }

      opened.await() shouldBe 0
      victim.scrapeResults.shouldBeNull()
    }

    // ==================== a busy agent stays connected ====================
    //
    // On a link too slow for Prometheus's scrape timeout, every result reached the proxy after its handler had stopped
    // tracking the scrape, so nothing marked the agent active. The agent heartbeats only after 5s with nothing sent,
    // and it was always sending, so the proxy evicted it after maxAgentInactivitySecs, over and over, while its data
    // kept arriving. Each message on a response stream now marks the agent that sent it, its scrape tracked or not.

    // How long an agent below has been idle when the next message arrives.
    val idle = 40.seconds

    // An agent context in [contextManager], as a connected agent's is, whose times are read on [clock].
    fun registeredAgent(
      contextManager: AgentContextManager,
      clock: TestTimeSource,
      authIdentityName: String = "",
    ) = AgentContext("busy-host", authIdentityName, clock).also { contextManager.addAgentContext(it) }

    // Sends [messages] on one writeChunkedResponsesToProxy stream, [idle] apart, and returns [agent]'s inactivity just
    // after each was read.
    suspend fun inactivityAfterEach(
      proxy: Proxy,
      clock: TestTimeSource,
      agent: AgentContext,
      messages: List<ChunkedScrapeResponse>,
    ): List<Duration> {
      val inactivity = mutableListOf<Duration>()
      ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(
        flow {
          messages.forEach { message ->
            clock += idle
            emit(message)
            inactivity += agent.inactivityDuration
          }
        },
      )
      return inactivity
    }

    "writeResponsesToProxy should mark the connection's agent active for a result its scrape no longer awaits" {
      val clock = TestTimeSource()
      val contextManager = AgentContextManager(isTestMode = true)
      val agent = registeredAgent(contextManager, clock)
      val neighbor = registeredAgent(contextManager, clock)
      // An empty ScrapeRequestManager tracks no scrape: Prometheus's timeout ended each one before its result arrived.
      val proxy = createMockProxy(scrapeRequestManager = ScrapeRequestManager(), agentContextManager = contextManager)
      clock += idle

      onConnection(agent.agentId) {
        // The second result names the neighbor, but the connection, not the result, says who sent it.
        ProxyServiceImpl(proxy).writeResponsesToProxy(
          flowOf(resultFrom(agent.agentId, 980L), resultFrom(neighbor.agentId, 981L)),
        )
      }

      agent.inactivityDuration shouldBe Duration.ZERO
      neighbor.inactivityDuration shouldBe idle
    }

    "writeChunkedResponsesToProxy should mark the connection's agent active for each part of a transfer not awaited" {
      val clock = TestTimeSource()
      val contextManager = AgentContextManager(isTestMode = true)
      val agent = registeredAgent(contextManager, clock)
      val proxy = createMockProxy(scrapeRequestManager = ScrapeRequestManager(), agentContextManager = contextManager)

      val inactivity =
        onConnection(agent.agentId) { inactivityAfterEach(proxy, clock, agent, transferFrom(agent.agentId, 982L)) }

      // The header, the chunk, and the summary each marked it.
      inactivity shouldBe List(3) { Duration.ZERO }
    }

    "with the transport filter disabled, a result should mark the agent it names when sent as that agent's identity" {
      val clock = TestTimeSource()
      val contextManager = AgentContextManager(isTestMode = true)
      val agent = registeredAgent(contextManager, clock, authIdentityName = "team-a")
      val proxy =
        createMockProxy(
          transportFilterDisabled = true,
          scrapeRequestManager = ScrapeRequestManager(),
          agentContextManager = contextManager,
        )
      clock += idle

      asIdentity("team-a") {
        ProxyServiceImpl(proxy).writeResponsesToProxy(flowOf(resultFrom(agent.agentId, 983L)))
      }

      agent.inactivityDuration shouldBe Duration.ZERO
    }

    "with the transport filter disabled, a result should not mark an agent of another identity, nor warn again" {
      val clock = TestTimeSource()
      val contextManager = AgentContextManager(isTestMode = true)
      val victim = registeredAgent(contextManager, clock, authIdentityName = "team-a")
      val scrape = victimScrape(victim)
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(scrape, Int.MAX_VALUE) }
      val proxy =
        createMockProxy(
          transportFilterDisabled = true,
          scrapeRequestManager = scrapeRequestManager,
          agentContextManager = contextManager,
        )
      clock += idle

      val events =
        captureLogs("io.prometheus.proxy", Level.DEBUG) {
          asIdentity("team-b") {
            // One result for the victim's tracked scrape, and one for a scrape no longer awaited.
            ProxyServiceImpl(proxy).writeResponsesToProxy(
              flowOf(resultFrom(victim.agentId, scrape.scrapeId), resultFrom(victim.agentId, scrape.scrapeId + 1)),
            )
          }
        }

      victim.inactivityDuration shouldBe idle
      scrape.scrapeResults.shouldBeNull()
      // Only the owner check's warning for the tracked scrape: the check of who may be marked active logs nothing.
      events.filter { it.level.isGreaterOrEqual(Level.WARN) }.size shouldBe 1
    }

    "with the transport filter disabled, a chunk and a summary should mark the agent an accepted header named" {
      val clock = TestTimeSource()
      val contextManager = AgentContextManager(isTestMode = true)
      val agent = registeredAgent(contextManager, clock, authIdentityName = "team-a")
      val proxy =
        createMockProxy(
          transportFilterDisabled = true,
          scrapeRequestManager = ScrapeRequestManager(),
          agentContextManager = contextManager,
        )

      val inactivity =
        asIdentity("team-a") { inactivityAfterEach(proxy, clock, agent, transferFrom(agent.agentId, 984L)) }

      inactivity shouldBe List(3) { Duration.ZERO }
    }

    "with the transport filter disabled, a chunk with no accepted header before it should mark nothing" {
      val clock = TestTimeSource()
      val contextManager = AgentContextManager(isTestMode = true)
      val agent = registeredAgent(contextManager, clock, authIdentityName = "team-a")
      val proxy =
        createMockProxy(
          transportFilterDisabled = true,
          scrapeRequestManager = ScrapeRequestManager(),
          agentContextManager = contextManager,
        )
      val (header, chunk, summary) = transferFrom(agent.agentId, 985L)

      // Another identity's header is refused, so the chunk and the summary after it mark nobody.
      val afterRefusedHeader =
        asIdentity("team-b") { inactivityAfterEach(proxy, clock, agent, [header, chunk, summary]) }
      // Nor do a chunk and a summary on a stream with no header before them, even from the agent's own identity.
      val withNoHeader = asIdentity("team-a") { inactivityAfterEach(proxy, clock, agent, [chunk, summary]) }

      afterRefusedHeader shouldBe [idle, idle * 2, idle * 3]
      withNoHeader shouldBe [idle * 4, idle * 5]
    }

    // The connection's context was removed, by an eviction say, while its streams were still delivering, and the
    // scrapes sent to it still await their results.
    "a response stream should go on delivering when the connection's agent context is gone" {
      val gone = AgentContext("gone-host")
      val result = victimScrape(gone)
      val transfer = victimScrape(gone)
      val scrapeRequestManager =
        ScrapeRequestManager().apply {
          tryAddToScrapeRequestMap(result, Int.MAX_VALUE)
          tryAddToScrapeRequestMap(transfer, Int.MAX_VALUE)
        }
      val proxy =
        createMockProxy(
          scrapeRequestManager = scrapeRequestManager,
          agentContextManager = AgentContextManager(isTestMode = true),
        )

      onConnection(gone.agentId) {
        val service = ProxyServiceImpl(proxy)
        service.writeResponsesToProxy(flowOf(resultFrom(gone.agentId, result.scrapeId)))
        service.writeChunkedResponsesToProxy(transferFrom(gone.agentId, transfer.scrapeId).asFlow())
      }

      result.scrapeResults?.srScrapeId shouldBe result.scrapeId
      result.proxyFailure.shouldBeNull()
      transfer.scrapeResults?.srScrapeId shouldBe transfer.scrapeId
      transfer.proxyFailure.shouldBeNull()
    }

    "with the transport filter disabled, a response stream should go on delivering when the named agent is gone" {
      val gone = AgentContext("gone-host", authIdentityName = "team-a")
      val result = victimScrape(gone)
      val transfer = victimScrape(gone)
      val scrapeRequestManager =
        ScrapeRequestManager().apply {
          tryAddToScrapeRequestMap(result, Int.MAX_VALUE)
          tryAddToScrapeRequestMap(transfer, Int.MAX_VALUE)
        }
      val proxy =
        createMockProxy(
          transportFilterDisabled = true,
          scrapeRequestManager = scrapeRequestManager,
          agentContextManager = AgentContextManager(isTestMode = true),
        )

      asIdentity("team-a") {
        val service = ProxyServiceImpl(proxy)
        service.writeResponsesToProxy(flowOf(resultFrom(gone.agentId, result.scrapeId)))
        service.writeChunkedResponsesToProxy(transferFrom(gone.agentId, transfer.scrapeId).asFlow())
      }

      result.scrapeResults?.srScrapeId shouldBe result.scrapeId
      result.proxyFailure.shouldBeNull()
      transfer.scrapeResults?.srScrapeId shouldBe transfer.scrapeId
      transfer.proxyFailure.shouldBeNull()
    }

    "a result its scrape no longer awaits should not count as a completed request, while a tracked one should" {
      val clock = TestTimeSource()
      val contextManager = AgentContextManager(isTestMode = true)
      val agent = registeredAgent(contextManager, clock)
      val scrape = victimScrape(agent)
      val scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(scrape, Int.MAX_VALUE) }
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager, agentContextManager = contextManager)
      // The agent's inactivity and time since its last completed request, after each result.
      val durations = mutableListOf<Pair<Duration, Duration>>()

      onConnection(agent.agentId) {
        ProxyServiceImpl(proxy).writeResponsesToProxy(
          flow {
            [scrape.scrapeId + 1, scrape.scrapeId].forEach { id ->
              clock += idle
              emit(resultFrom(agent.agentId, id))
              durations += agent.inactivityDuration to agent.lastRequestDuration
            }
          },
        )
      }

      // The late result marked the agent active and left its last request where it was; the tracked one moved both.
      durations shouldBe [Duration.ZERO to idle, Duration.ZERO to Duration.ZERO]
    }

    // A connect in the other transportFilterDisabled mode logged an ERROR on every call, and with auth off any peer
    // that can reach the port can make one in a loop. It's a WARN once a minute for each caller identity, the repeats
    // at DEBUG, and every call is still refused (December 16 review, #9). One service takes every call, so its one
    // throttle sees them all: the second identity's WARN is what shows the throttle's key is the identity.
    "a connect in the other transport filter mode should be warned of once a minute for each identity" {
      val service = ProxyServiceImpl(createMockProxy(transportFilterDisabled = true))
      val refusals = mutableListOf<Status.Code?>()

      // The status code a connect as [identityName] was refused with, or null when it wasn't.
      suspend fun refusalAs(identityName: String): Status.Code? =
        withIdentity(AgentIdentity(identityName, ByteArray(0), [])) {
          (runCatching { service.connectAgent(EMPTY_INSTANCE) }.exceptionOrNull() as? StatusException)?.status?.code
        }

      val events =
        captureLogs<ProxyServiceImpl>(Level.DEBUG) {
          repeat(2) { refusals += refusalAs("east") }
          refusals += refusalAs("west")
        }

      refusals shouldBe List(3) { Status.Code.FAILED_PRECONDITION }
      events.levelsOf("do not have matching transportFilterDisabled") shouldBe [Level.WARN, Level.DEBUG, Level.WARN]
    }

    // An agent can call registerAgent again and again on its connection, and each call logged a WARN for a field past
    // its limit and "Connected to" at INFO. Both are logged once a minute for the agent, the repeats at DEBUG, while
    // another agent's connect is logged at INFO as ever (December 16 review, #9).
    "registerAgent called again should log its cut fields and its connect once a minute, the repeats at DEBUG" {
      val (proxy, agentContext) = proxyWithRealAgentContext(maxAgentFieldLength = 16)
      val other = AgentContext("other-addr")
      every { proxy.agentContextManager.getAgentContext(other.agentId) } returns other
      val service = ProxyServiceImpl(proxy)
      val valid = mutableListOf<Boolean>()

      // Whether the proxy took [id]'s registration with a name past maxAgentFieldLength.
      suspend fun registerLongName(id: String): Boolean =
        service.registerAgent(
          registerAgentRequest {
            agentId = id
            agentName = "n".repeat(100)
          },
        ).valid

      val events =
        captureLogs<ProxyServiceImpl>(Level.DEBUG) {
          repeat(3) { valid += registerLongName(agentContext.agentId) }
          valid += registerLongName(other.agentId)
        }

      valid shouldBe [true, true, true, true]
      events.levelsOf("Agent ${agentContext.agentId} registered with") shouldBe [Level.WARN, Level.DEBUG, Level.DEBUG]
      // Another agent's cut fields are its own line, at WARN though the first agent's repeats are at DEBUG.
      events.levelsOf("Agent ${other.agentId} registered with") shouldBe [Level.WARN]
      events.levelsOf("Connected to") shouldBe [Level.INFO, Level.DEBUG, Level.DEBUG, Level.INFO]
    }

    // On a chunked response stream, a message with no part set, a second header for a transfer under way, and data for
    // a transfer another stream opened each logged a WARN for every message: an agent alternating the chunks of two
    // transfers another stream opened changed, with every message, the memo that kept the last to one line a
    // transfer. Each kind is a WARN once a minute for the connection, the repeats at DEBUG (December 16 review, #9).
    "a chunked stream's repeatable lines should be warned of once a minute for the connection" {
      val owner = AgentContext("own-host")
      val first = victimScrape(owner)
      val second = victimScrape(owner)
      val scrapeRequestManager =
        ScrapeRequestManager().apply {
          tryAddToScrapeRequestMap(first, Int.MAX_VALUE)
          tryAddToScrapeRequestMap(second, Int.MAX_VALUE)
        }
      val contextManager = AgentContextManager(isTestMode = true)
      val proxy = createMockProxy(scrapeRequestManager = scrapeRequestManager, agentContextManager = contextManager)
      val service = ProxyServiceImpl(proxy)
      val data = "metric 1".toByteArray()
      val opened = CompletableDeferred<Unit>()
      val resume = CompletableDeferred<Unit>()

      val events =
        captureLogs<ProxyServiceImpl>(Level.DEBUG) {
          onConnection(owner.agentId) {
            coroutineScope {
              // The first stream opens both transfers, repeats a header, and sends messages with no part set, then
              // waits; undispatched, so it reads this connection as it starts.
              val opener =
                launch(start = CoroutineStart.UNDISPATCHED) {
                  service.writeChunkedResponsesToProxy(
                    flow {
                      emit(chunkedHeaderFrom(owner.agentId, first.scrapeId))
                      emit(chunkedHeaderFrom(owner.agentId, second.scrapeId))
                      repeat(3) { emit(chunkedHeaderFrom(owner.agentId, first.scrapeId)) }
                      repeat(3) { emit(chunkedScrapeResponse {}) }
                      opened.complete(Unit)
                      resume.await()
                    },
                  )
                }
              opened.await()
              // A second stream of the connection alternates chunks of the two transfers the first opened.
              service.writeChunkedResponsesToProxy(
                [first, second, first, second].map { chunkFor(it.scrapeId, data) }.asFlow(),
              )
              resume.complete(Unit)
              opener.join()
            }
          }
          // Another connection's line is its own, at WARN though the first connection's repeats are at DEBUG.
          onConnection("other-agent") { service.writeChunkedResponsesToProxy([chunkedScrapeResponse {}].asFlow()) }
        }

      events.levelsOf("a second chunked header") shouldBe [Level.WARN, Level.DEBUG, Level.DEBUG]
      events.levelsOf("no field set") shouldBe [Level.WARN, Level.DEBUG, Level.DEBUG, Level.WARN]
      events.levelsOf("another stream opened") shouldBe [Level.WARN, Level.DEBUG, Level.DEBUG, Level.DEBUG]
    }

    // A chunk or a summary that failed its checks logged an ERROR with a stack trace, and a result past
    // maxZippedContentSizeMBytes fails one on every scrape, so a client of the scrape port could have one logged for
    // each request; a header past the transfers one stream may have, and a transfer a stream left unfinished, logged a
    // WARN each. Each kind is a WARN once a minute for the connection, the repeats at DEBUG, and the metrics still
    // count every one (December 16 review, #9).
    "a chunked stream's failed checks, refused headers, and unfinished transfers should be warned of once a minute" {
      val counters = ChunkFailureCounters()
      // Twice scrapeRequestBacklogUnhealthySize: two transfers under way on one stream.
      val proxy =
        createMockProxy(
          metrics = counters.metrics,
          agentContextManager = AgentContextManager(isTestMode = true),
          configVals = proxyConfigVals("scrapeRequestBacklogUnhealthySize = 1"),
        )
      val service = ProxyServiceImpl(proxy)
      val data = "metric 1".toByteArray()

      val events =
        captureLogs<ProxyServiceImpl>(Level.DEBUG) {
          service.writeChunkedResponsesToProxy(
            flow {
              // Three chunks whose checksum isn't their data's.
              (2001L..2003L).forEach {
                emit(chunkedHeaderFrom("agent-1", it))
                emit(chunkFor(it, data, checksum = CRC32()))
              }
              // Three summaries whose checksum isn't the chunk's.
              (2011L..2013L).forEach {
                emit(chunkedHeaderFrom("agent-1", it))
                emit(chunkFor(it, data))
                emit(summaryFor(it, "metric 2".toByteArray()))
              }
              // Two transfers under way, three headers refused, and the stream ends with the two unfinished.
              (2021L..2025L).forEach { emit(chunkedHeaderFrom("agent-1", it)) }
            },
          )
          // Another stream of the connection leaves a third unfinished.
          service.writeChunkedResponsesToProxy(flowOf(chunkedHeaderFrom("agent-1", 2031L)))
        }

      events.levelsOf("Chunk validation failed") shouldBe [Level.WARN, Level.DEBUG, Level.DEBUG]
      events.levelsOf("Summary validation failed") shouldBe [Level.WARN, Level.DEBUG, Level.DEBUG]
      events.levelsOf("chunked transfers under way") shouldBe [Level.WARN, Level.DEBUG, Level.DEBUG]
      events.levelsOf("Cleaned up orphaned ChunkedContext") shouldBe [Level.WARN, Level.DEBUG, Level.DEBUG]
      events.filter { it.level == Level.ERROR }.map { it.formattedMessage }.shouldBeEmpty()
      verify(exactly = 3) { counters.chunkStage.inc() }
      verify(exactly = 3) { counters.summaryStage.inc() }
      verify(exactly = 3) { counters.abandoned.inc() }
    }

    // "Connected to" has a throttle of its own, once a minute for each agent with no cap on the agents together, so a
    // fleet reconnecting at once after a proxy restart logs every agent's connect at INFO, as a warnings throttle,
    // twenty agents a minute, wouldn't (December 16 review, #9).
    "a fleet of agents connecting at once should each have its connect logged at INFO" {
      val proxy = createMockProxy()
      val agents = List(25) { AgentContext("fleet-$it") }
      agents.forEach { every { proxy.agentContextManager.getAgentContext(it.agentId) } returns it }
      val service = ProxyServiceImpl(proxy)
      val valid = mutableListOf<Boolean>()

      val events =
        captureLogs<ProxyServiceImpl>(Level.DEBUG) {
          agents.forEach { valid += service.registerAgent(registerAgentRequest { agentId = it.agentId }).valid }
        }

      valid shouldBe List(25) { true }
      events.levelsOf("Connected to") shouldBe List(25) { Level.INFO }
    }

    // An authenticated agent can make each of these calls at will, so each is a WARN once a minute for its key, the
    // repeats at DEBUG, and every one is still refused: an agentId that isn't its connection's, a call naming an agent
    // that connected as another identity, a path its identity may not register, and a result for a scrape sent to
    // another agent (December 4 audit, #12).
    "an agent's refused calls should each be warned of once a minute, the repeats at DEBUG" {
      val victim = AgentContext("victim-host", authIdentityName = "team-a")
      val scrape = victimScrape(victim)
      val (proxy, own) =
        proxyWithRealPathManager(
          scrapeRequestManager = ScrapeRequestManager().apply { tryAddToScrapeRequestMap(scrape, Int.MAX_VALUE) },
        )
      every { proxy.agentContextManager.getAgentContext(victim.agentId) } returns victim
      val service = ProxyServiceImpl(proxy)
      val teamB = AgentIdentity("team-b", ByteArray(0), ["team_b_*"])
      val accepted = mutableListOf<Boolean>()

      val events =
        captureLogs<ProxyServiceImpl>(Level.DEBUG) {
          repeat(5) {
            onConnection(own.agentId) {
              accepted += service.sendHeartBeat(heartBeatRequest { agentId = victim.agentId }).valid
              service.writeResponsesToProxy(flowOf(resultFrom(own.agentId, scrape.scrapeId)))
            }
            withIdentity(teamB) {
              accepted += service.sendHeartBeat(heartBeatRequest { agentId = victim.agentId }).valid
              accepted +=
                service.registerPath(
                  registerPathRequest {
                    agentId = own.agentId
                    path = "team_a_metrics"
                  },
                ).valid
            }
          }
        }

      accepted shouldBe List(15) { false }
      scrape.scrapeResults.shouldBeNull()
      val throttled = [Level.WARN] + List(4) { Level.DEBUG }
      events.levelsOf("sent agentId ${victim.agentId} to sendHeartBeat()") shouldBe throttled
      events.levelsOf("which connected as identity 'team-a'") shouldBe throttled
      events.levelsOf("denied registration of path /team_a_metrics") shouldBe throttled
      events.levelsOf("which was sent to agent ${victim.agentId}") shouldBe throttled
    }
  }

  companion object {
    // The start of an agentId that would forge a log line if a log line or a reason showed it unescaped, and how one
    // shows it.
    private const val FORGED_LINE = "x\r\n12:00:00.000 WARN forged"
    private const val ESCAPED_FORGED_LINE = "x\\r\\n12:00:00.000 WARN forged"

    // That this log line or reason shows an agentId starting with FORGED_LINE escaped, cut short, on one line.
    private fun String.shouldShowForgedLineEscaped() {
      this shouldContain ESCAPED_FORGED_LINE
      length shouldBeLessThan 200
      this shouldNotContain "\r"
      this shouldNotContain "\n"
    }

    // The proxy's settings, with [internal], HOCON settings of proxy.internal, set.
    private fun proxyConfigVals(internal: String) =
      testConfigVals(
        """
        proxy {
          auth = []
          internal { $internal }
        }
        agent {
          pathConfigs = []
          filters = []
        }
        """,
      ).proxy

    // What createMockProxy's proxy is configured with unless a test passes its own, built once.
    private val DEFAULT_CONFIG_VALS by lazy {
      proxyConfigVals("maxZippedContentSizeMBytes = 5, maxUnzippedContentSizeMBytes = 10")
    }
  }
}

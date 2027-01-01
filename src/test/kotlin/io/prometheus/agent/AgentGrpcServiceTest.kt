@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import brave.Span
import brave.Tracing
import brave.handler.MutableSpan
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import com.google.protobuf.Empty
import com.pambrose.common.concurrent.await
import com.pambrose.common.dsl.GrpcDsl
import com.pambrose.common.dsl.GrpcDsl.server
import com.pambrose.common.service.ZipkinReporterService
import com.pambrose.common.util.hostInfo
import com.pambrose.common.util.runCatchingCancellable
import com.pambrose.common.util.zip
import io.grpc.Attributes
import io.grpc.ConnectivityState
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.ServerBuilder
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.ServerInterceptors.intercept
import io.grpc.ServerTransportFilter
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import io.grpc.internal.PickFirstLoadBalancerProvider.GRPC_PF_USE_HAPPY_EYEBALLS
import io.grpc.netty.NettyChannelBuilder
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldNotThrow
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.system.OverrideMode
import io.kotest.extensions.system.withSystemProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeEmpty
import io.kotest.matchers.string.shouldNotContain
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import io.prometheus.Agent
import io.prometheus.common.CountingAgentMetrics
import io.prometheus.common.DefaultObjects.EMPTY_INSTANCE
import io.prometheus.common.GrpcConstants.META_AGENT_TOKEN_KEY
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.MetricBuilders.metricLabel
import io.prometheus.common.ScrapeResults
import io.prometheus.common.TestPorts.AGENT_HTTP_REFUSED_PORT
import io.prometheus.common.TestPorts.PROMETHEUS_PORT
import io.prometheus.common.TestPorts.PROXY_ADMIN_PORT
import io.prometheus.common.TestPorts.PROXY_AGENT_PORT
import io.prometheus.common.TestPorts.PROXY_HTTP_PORT
import io.prometheus.common.Utils.HostPort
import io.prometheus.common.captureLogs
import io.prometheus.common.collectInto
import io.prometheus.common.levelsOf
import io.prometheus.common.deadlineExceeded
import io.prometheus.common.scrapeTracingHolder
import io.prometheus.common.rawServer
import io.prometheus.common.withSilentPort
import io.prometheus.grpc.AgentInfo
import io.prometheus.grpc.ChunkedScrapeResponse
import io.prometheus.grpc.HeartBeatRequest
import io.prometheus.grpc.HeartBeatResponse
import io.prometheus.grpc.PathRejectionCause
import io.prometheus.grpc.ProxyServiceGrpc
import io.prometheus.grpc.ProxyServiceGrpcKt
import io.prometheus.grpc.RegisterAgentRequest
import io.prometheus.grpc.ScrapeRequest
import io.prometheus.grpc.ScrapeResponse
import io.prometheus.grpc.agentInfo
import io.prometheus.grpc.dashboardRequest
import io.prometheus.grpc.dashboardUpdate
import io.prometheus.grpc.heartBeatResponse
import io.prometheus.grpc.pathNotice
import io.prometheus.grpc.registerAgentResponse
import io.prometheus.grpc.registerPathResponse
import io.prometheus.grpc.scrapeRequest
import io.prometheus.grpc.unregisterPathResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.Channel.Factory.UNLIMITED
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.Logger
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.cert.CertificateException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.reflect.full.callSuspend
import kotlin.reflect.full.declaredMemberFunctions
import kotlin.reflect.jvm.isAccessible
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

@Suppress("LargeClass")
class AgentGrpcServiceTest : StringSpec() {
  private fun createMockAgent(
    proxyHostname: String,
    keepAliveTimeSecs: Long = -1L,
    keepAliveTimeoutSecs: Long = -1L,
    keepAliveWithoutCalls: Boolean = false,
    transportFilterDisabled: Boolean = false,
    activityLog: AgentActivityLog? = null,
    agentToken: String = "",
  ): Agent {
    val mockOptions = mockk<AgentOptions>(relaxed = true)

    every { mockOptions.proxyHostname } returns proxyHostname
    every { mockOptions.consolidated } returns false
    every { mockOptions.certChainFilePath } returns ""
    every { mockOptions.privateKeyFilePath } returns ""
    every { mockOptions.trustCertCollectionFilePath } returns ""
    every { mockOptions.transportFilterDisabled } returns transportFilterDisabled
    every { mockOptions.chunkContentSizeBytes } returns 32768
    every { mockOptions.keepAliveTimeSecs } returns keepAliveTimeSecs
    every { mockOptions.keepAliveTimeoutSecs } returns keepAliveTimeoutSecs
    every { mockOptions.keepAliveWithoutCalls } returns keepAliveWithoutCalls
    every { mockOptions.unaryDeadlineSecs } returns 30
    every { mockOptions.overrideAuthority } returns ""
    every { mockOptions.agentToken } returns agentToken

    val mockAgent = mockk<Agent>(relaxed = true)
    every { mockAgent.agentId } returns "test-agent-123"
    every { mockAgent.launchId } returns LAUNCH_ID
    every { mockAgent.agentName } returns "test-agent"
    every { mockAgent.options } returns mockOptions
    every { mockAgent.isRunning } returns true
    every { mockAgent.isZipkinEnabled } returns false
    every { mockAgent.proxyHost } returns proxyHostname
    every { mockAgent.activityLog } returns activityLog
    // metrics() is a no-op in tests; invoking the block with a relaxed mock
    // would cause ClassCastException because relaxed Counter mocks don't return Counter.Child
    every { mockAgent.metrics(any<AgentMetrics.() -> Unit>()) } answers {}

    return mockAgent
  }

  // try/finally so a failed assertion still tears the channel down -- a leaked service perturbs the
  // NEXT spec in the file, which turns one failure into a cascade.
  private suspend fun withService(
    proxySpec: String,
    transportFilterDisabled: Boolean = false,
    timeSource: TimeSource = TimeSource.Monotonic,
    activityLog: AgentActivityLog? = null,
    inProcessServerName: String = "test-server",
    agentToken: String = "",
    block: suspend (AgentGrpcService) -> Unit,
  ) {
    val agent =
      createMockAgent(
        proxySpec,
        transportFilterDisabled = transportFilterDisabled,
        activityLog = activityLog,
        agentToken = agentToken,
      )
    val service = AgentGrpcService(agent, agent.options, inProcessServerName, timeSource)
    try {
      block(service)
    } finally {
      service.shutDown()
    }
  }

  // Most specs then want a stubbed unary RPC, which is the same three lines every time. The deadline has
  // to go: with one set, unaryStub() derives a fresh stub per call via withDeadlineAfter(), so the mock
  // installed here would never be consulted.
  private suspend fun withStubbedService(
    proxySpec: String,
    transportFilterDisabled: Boolean = false,
    timeSource: TimeSource = TimeSource.Monotonic,
    activityLog: AgentActivityLog? = null,
    block: suspend (AgentGrpcService, ProxyServiceGrpcKt.ProxyServiceCoroutineStub) -> Unit,
  ) = withService(proxySpec, transportFilterDisabled, timeSource, activityLog) { service ->
    val stub = mockk<ProxyServiceGrpcKt.ProxyServiceCoroutineStub>(relaxed = true)
    service.grpcStub = stub
    service.unaryDeadlineSecs = 0
    block(service, stub)
  }

  private suspend fun registerWithKeepalive(
    service: AgentGrpcService,
    stub: ProxyServiceGrpcKt.ProxyServiceCoroutineStub,
    millis: Long,
  ) {
    coEvery { stub.registerAgent(any(), any<Metadata>()) } returns registerAgentResponse {
      valid = true
      streamKeepaliveMillis = millis
    }
    service.registerAgent(CountDownLatch(1))
  }

  // Has [send] run each stream the proxy sends on, whose argument sends a keepalive.
  private fun ProxyServiceGrpcKt.ProxyServiceCoroutineStub.streamsSending(
    send: suspend (emit: suspend () -> Unit) -> Unit,
  ) {
    every { readRequestsFromProxy(any(), any()) } returns flow { send { emit(scrapeRequest { keepalive = true }) } }
    every { readPathNoticesFromProxy(any(), any()) } returns flow { send { emit(pathNotice {}) } }
    every { readDashboardRequestsFromProxy(any(), any()) } returns
      flow { send { emit(dashboardRequest { keepalive = true }) } }
  }

  // The agent's read of each stream the proxy sends on.
  private fun AgentGrpcService.reads(): List<suspend () -> Unit> =
    [
      { readRequestsFromProxy(mockk(), AgentConnectionContext(128)) },
      { readPathNoticesFromProxy() },
      { relayTransport.requests().collect {} },
    ]

  // The log lines of a failed connect for each of [causes], in turn, which gRPC gives one status and description.
  private suspend fun failedConnects(
    service: AgentGrpcService,
    stub: ProxyServiceGrpcKt.ProxyServiceCoroutineStub,
    causes: List<Throwable>,
  ): List<ILoggingEvent> =
    captureLogs<AgentGrpcService>(Level.DEBUG) {
      causes.forEach { cause ->
        coEvery { stub.connectAgent(any(), any<Metadata>()) } throws
          StatusException(Status.UNAVAILABLE.withDescription("io exception").withCause(cause))
        service.connectAgent().shouldBeFalse()
      }
    }.filter { "Cannot connect to proxy" in it.formattedMessage }

  private suspend fun callProcessScrapeResults(
    service: AgentGrpcService,
    connectionContext: AgentConnectionContext,
    nonChunkedChannel: Channel<Outgoing<ScrapeResponse>>,
    chunkedChannel: Channel<Outgoing<ChunkedScrapeResponse>>,
  ) {
    val method = AgentGrpcService::class.declaredMemberFunctions.first { it.name == "processScrapeResults" }
    method.isAccessible = true
    method.callSuspend(service, connectionContext, nonChunkedChannel, chunkedChannel)
  }

  // The next message queued for the proxy, taken as gRPC takes it to send, which counts the result it completes.
  private fun <T> Channel<Outgoing<T>>.taken(agent: Agent): T = tryReceive().getOrThrow().sent(agent)

  // The first message the agent sends on each response stream, with no result to send, after a registration whose
  // answer gives [keepaliveMillis] as the keepalive interval, or null for none in a while.
  private suspend fun firstResponses(keepaliveMillis: Long): Pair<ScrapeResponse?, ChunkedScrapeResponse?> {
    var sent: Pair<ScrapeResponse?, ChunkedScrapeResponse?> = null to null
    withStubbedService("localhost:$PROXY_AGENT_PORT") { service, stub ->
      val nonChunked = CompletableDeferred<ScrapeResponse>()
      val chunked = CompletableDeferred<ChunkedScrapeResponse>()
      // Each stream reads on after its first message, as the proxy does: one that ended would end the connection,
      // and with it the other stream, perhaps before its own first message.
      coEvery { stub.writeResponsesToProxy(any(), any()) } coAnswers {
        arg<Flow<ScrapeResponse>>(0).collect { nonChunked.complete(it) }
        EMPTY_INSTANCE
      }
      coEvery { stub.writeChunkedResponsesToProxy(any(), any()) } coAnswers {
        arg<Flow<ChunkedScrapeResponse>>(0).collect { chunked.complete(it) }
        EMPTY_INSTANCE
      }
      registerWithKeepalive(service, stub, keepaliveMillis)
      coroutineScope {
        val writer =
          launch { service.writeResponsesToProxyUntilDisconnected(service.agent, AgentConnectionContext(128)) }
        sent = withTimeoutOrNull(1.seconds) { nonChunked.await() } to withTimeoutOrNull(1.seconds) { chunked.await() }
        writer.cancel()
      }
    }
    return sent
  }

  init {
    // ==================== Proxy Endpoint ====================

    // UtilsTest covers parseEndpointList's every case; these check the service takes the endpoint a spec gives, and
    // gives the parser the agent port as the default.
    "the proxy endpoint should be the host and port a spec gives, the default port without one" {
      [
        "proxy.example.org:$PROMETHEUS_PORT" to HostPort("proxy.example.org", PROMETHEUS_PORT),
        "https://example.com" to HostPort("example.com", PROXY_AGENT_PORT),
      ].forEach { (spec, endpoint) ->
        withService(spec) { service ->
          withClue(spec) { HostPort(service.agentHostName, service.agentPort) shouldBe endpoint }
        }
      }
    }

    // ==================== ShutDown Tests ====================

    "shutDown should be safe to call when service has started" {
      val agent = createMockAgent("localhost:$PROXY_AGENT_PORT")
      val service = AgentGrpcService(agent, agent.options, "test-server")

      // shutDown should not throw
      service.shutDown()
    }

    "shutDown should be safe to call multiple times" {
      val agent = createMockAgent("localhost:$PROXY_AGENT_PORT")
      val service = AgentGrpcService(agent, agent.options, "test-server")

      // Calling shutDown multiple times should not throw
      service.shutDown()
      service.shutDown()
    }

    // ==================== gRPC Stub Tests ====================

    "grpcStub should be initialized after construction" {
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        // grpcStub should be accessible (no UninitializedPropertyAccessException)
        service.grpcStub.toString().shouldNotBeEmpty()
      }
    }

    // ==================== Unary Deadline Tests ====================

    "unaryDeadlineSecs should default to 30" {
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        service.unaryDeadlineSecs shouldBe 30L
      }
    }

    // ==================== connectAgent Tests ====================

    "connectAgent should return true on successful connection" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } returns EMPTY_INSTANCE

        val result = service.connectAgent()

        result.shouldBeTrue()
      }
    }

    "connectAgent should return false on connection failure" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws RuntimeException("Connection refused")

        val result = service.connectAgent()

        result.shouldBeFalse()
      }
    }

    "an address should have a third of the connect call's deadline to take a connection, 10 seconds at most" {
      assertSoftly {
        // 0 or less is no deadline
        for ((deadlineSecs, timeoutSecs) in mapOf(30L to 10, 120L to 10, 9L to 3, 2L to 1, 0L to 10, -1L to 10)) {
          withClue("$deadlineSecs") { AgentGrpcService.connectTimeout(deadlineSecs) shouldBe timeoutSecs.seconds }
        }
      }
    }

    "a channel whose every connect fails should start over after two deadlines, a minute at most" {
      assertSoftly {
        for ((deadlineSecs, limitSecs) in mapOf(30L to 60, 120L to 60, 9L to 18, 0L to 60, -1L to 60)) {
          withClue("$deadlineSecs") { ConnectionBinding.heldLimit(deadlineSecs) shouldBe limitSecs.seconds }
        }
      }
    }

    "a proxy that never answers should be given up on before the connect call's deadline" {
      withSilentPort { port ->
        withService("$LOOPBACK_HOST:$port", inProcessServerName = "") { service ->
          service.unaryDeadlineSecs = 3
          service.resetGrpcStubs()
          service.connectAgent().shouldBeFalse()
          service.connectFailuresByEndpoint.values.single().message shouldContain "timed out after 1000 ms"
        }
      }
    }

    // gRPC refuses the name, as a Compose service or a container can have, so the agent never started.
    "a proxy whose name has an underscore should be connected to, and named as it is" {
      val proxy = InProcessProxy("agent-underscored-${System.nanoTime()}")
      val server = proxy.overNetty()
      try {
        withService("prom_proxy:$PROXY_AGENT_PORT", inProcessServerName = "") { service ->
          service.channel.authority() shouldBe "prom_proxy:$PROXY_AGENT_PORT"
          service.dialsEachOf(server.port)

          val lines = captureLogs("io.prometheus.agent") { service.connectAgent().shouldBeTrue() }
          service.sendHeartBeat()

          proxy.calls shouldBe ["connectAgent", "sendHeartBeat"]
          lines.map { it.formattedMessage }.single { it.startsWith("Connected to proxy") } shouldContain
            "prom_proxy:$PROXY_AGENT_PORT"
        }
      } finally {
        server.shutdownNow().awaitTermination()
      }
    }

    // As the standalone agent has gRPC do (AgentLauncher). The host that takes the connection and then says nothing is
    // still being tried as the other answers, so gRPC drops one connection as the agent gets its ID on another, which
    // ConnectionBinding mustn't take for a connection that was retired.
    "a name's address that takes a connection and says nothing should not hold up one that answers" {
      withSystemProperty(GRPC_PF_USE_HAPPY_EYEBALLS, "true", OverrideMode.SetOrOverride) {
        rawServer(respond = {}) { hungPort ->
          val proxy = InProcessProxy("agent-two-addresses-${System.nanoTime()}")
          val server = proxy.overNetty()
          try {
            withService("two-homed:$PROXY_AGENT_PORT", inProcessServerName = "") { service ->
              service.dialsEachOf(hungPort, server.port)

              service.connectAgent().shouldBeTrue()
              service.sendHeartBeat()

              proxy.calls shouldBe ["connectAgent", "sendHeartBeat"]
            }
          } finally {
            server.shutdownNow().awaitTermination()
          }
        }
      }
    }

    // The first address isn't ready within gRPC's 250 ms, so gRPC dials the second too, and closes it only 5 seconds
    // after the first is. It comes up in between, once the agent has its ID, and the agent took it for one in place of
    // its connection, which it gave up: every time, on a link whose delays bring that about, so it served nothing.
    "a name's second address that comes up once the agent has its ID should not end the agent's connection" {
      withSystemProperty(GRPC_PF_USE_HAPPY_EYEBALLS, "true", OverrideMode.SetOrOverride) {
        val proxy = InProcessProxy("agent-two-good-${System.nanoTime()}")
        val connections = AtomicInteger()
        val server = proxy.overNetty { addTransportFilter(countingTo(connections)) }
        val secondDialed = CountDownLatch(1)
        val hasId = CountDownLatch(1)
        try {
          rawServer(respond = { if (secondDialed.await(10, SECONDS)) it.relayTo(server.port) }) { first ->
            rawServer(
              respond = {
                secondDialed.countDown()
                if (hasId.await(10, SECONDS)) it.relayTo(server.port)
              },
            ) { second ->
              withService("two-homed:$PROXY_AGENT_PORT", inProcessServerName = "") { service ->
                service.dialsEachOf(first, second)
                service.connectAgent().shouldBeTrue()

                hasId.countDown()
                eventually(5.seconds) { connections.get() shouldBe 2 }
                // Until the agent's end of the second is up too
                delay(250.milliseconds)

                service.isConnectionRetired.shouldBeFalse()
                service.sendHeartBeat() shouldBe HeartBeatResult.SUCCESS
                proxy.calls shouldBe ["connectAgent", "sendHeartBeat"]
              }
            }
          }
        } finally {
          server.shutdownNow().awaitTermination()
        }
      }
    }

    // As above, but the agent's connection takes no more calls, as one past proxy.grpc.maxConnectionAgeSecs does, which
    // the agent still has to give up, as gRPC dials the other address in its place.
    "a connection that takes no more calls should be given up, though the name has another address" {
      withSystemProperty(GRPC_PF_USE_HAPPY_EYEBALLS, "true", OverrideMode.SetOrOverride) {
        val proxy = InProcessProxy("agent-aged-${System.nanoTime()}")
        val first = proxy.overNetty()
        val second = proxy.overNetty()
        try {
          withService("two-homed:$PROXY_AGENT_PORT", inProcessServerName = "") { service ->
            service.dialsEachOf(first.port, second.port)
            val connection = AgentConnectionContext(128)
            every { service.agent.currentConnection } returns connection
            service.connectAgent().shouldBeTrue()
            coroutineScope {
              // Holds the retired connection open, as the agent's streams do
              val requests = launch { runCatchingCancellable { service.readRequestsFromProxy(mockk(), connection) } }
              eventually(5.seconds) { ("readRequestsFromProxy" in proxy.calls).shouldBeTrue() }
              // It takes no more calls, as a retired connection does, and the open stream goes on
              first.shutdown()
              eventually(5.seconds) { service.channel.getState(false) shouldNotBe ConnectivityState.READY }
              requests.isActive.shouldBeTrue()

              service.sendHeartBeat() shouldBe HeartBeatResult.TRANSIENT_FAILURE
              requests.join()
            }

            service.isConnectionRetired.shouldBeTrue()
            proxy.calls shouldBe ["connectAgent", "readRequestsFromProxy"]
            connection.endedBy.shouldNotBeNull().message.shouldNotBeNull() shouldContain "takes no more calls"
          }
        } finally {
          [first, second].forEach { it.shutdownNow().awaitTermination() }
        }
      }
    }

    // A host that died just after it took the connection, or that a firewall answers for, and that's back. gRPC sets no
    // limit on how long a host it reached takes to answer, so the agent's every attempt waited on the first connection.
    // The third now makes another.
    "a proxy that's back after its host took a connection and said nothing should be dialed again" {
      val proxy = InProcessProxy("agent-recovered-${System.nanoTime()}")
      val server = proxy.overNetty()
      val connections = AtomicInteger()
      try {
        rawServer(respond = { if (connections.incrementAndGet() > 1) it.relayTo(server.port) }) { port ->
          withService("$LOOPBACK_HOST:$port", inProcessServerName = "") { service ->
            service.unaryDeadlineSecs = 1

            service.attemptsToConnect(most = 4) shouldBe 3
          }
        }
      } finally {
        server.shutdownNow().awaitTermination()
      }
    }

    // In most outages a connect fails before a host takes a connection and says nothing. gRPC then fails every connect
    // at once, with that failure, while it waits on the connection, so none times out, and the agent waited on it for
    // good. It now starts over once its connects have failed for a minute, whether the proxy's name has one address or
    // another that always refuses, whose failures keep coming.
    [1, 2].forEach { addresses ->
      val name = if (addresses == 1) "one address" else "another address that refuses"
      "a proxy with $name that's back after a failed connect and a silent host should be dialed again" {
        val proxy = InProcessProxy("agent-back-${System.nanoTime()}")
        val server = proxy.overNetty()
        val connections = AtomicInteger()
        val time = TestTimeSource()
        try {
          rawServer(respond = { it.close() }) { refusing ->
            rawServer(
              respond = {
                when (connections.incrementAndGet()) {
                  1 -> it.close()
                  2 -> Unit
                  else -> it.relayTo(server.port)
                }
              },
            ) { port ->
              withService("homed:$PROXY_AGENT_PORT", timeSource = time, inProcessServerName = "") { service ->
                if (addresses == 1) service.dialsEachOf(port) else service.dialsEachOf(refusing, port)
                service.connectAgent().shouldBeFalse()
                service.connectAgent().shouldBeFalse()
                eventually(5.seconds) { connections.get() shouldBe 2 }

                time += 59.seconds
                service.connectAgent().shouldBeFalse()
                connections.get() shouldBe 2
                time += 1.seconds
                // gRPC starts over on another thread when that one is busy with the channel, as with a failure of the
                // other address, so the connect right behind it can still get the last failure, and the next connects
                (service.connectAgent() || service.connectAgent()).shouldBeTrue()
              }
            }
          }
        } finally {
          server.shutdownNow().awaitTermination()
        }
      }
    }

    // Starting over says nothing the agent hasn't said, however long the proxy is down: a new channel for it would log
    // a WARN that it's plaintext each time.
    "an agent whose proxy is down should log one WARN, and one line in its feed, though it starts over each minute" {
      val log = AgentActivityLog(capacity = 20)
      val time = TestTimeSource()
      val proxy = "$LOOPBACK_HOST:$AGENT_HTTP_REFUSED_PORT"
      withService(proxy, timeSource = time, activityLog = log, inProcessServerName = "") { service ->
        val events =
          captureLogs(Logger.ROOT_LOGGER_NAME, Level.DEBUG) {
            repeat(9) {
              service.connectAgent().shouldBeFalse()
              time += 1.minutes
            }
          }.filter { proxy in it.formattedMessage }

        // Not each minute here: gRPC fails a connect just before its channel says that the proxy is down, and one the
        // agent looks at in between doesn't count
        events.count { "from its first address again" in it.formattedMessage } shouldBeGreaterThan 1
        events.filter { it.level.isGreaterOrEqual(Level.WARN) }.map { it.formattedMessage }.single() shouldContain
          "Connection refused"
        log.snapshot().entries.size shouldBe 1
      }
    }

    // An attempt has time for two of the name's addresses here, and gRPC goes on through them between attempts, which
    // starting over on each would have begin at the first, never getting to the proxy.
    "an attempt should go on from the address the last one got to" {
      val proxy = InProcessProxy("agent-fourth-address-${System.nanoTime()}")
      val server = proxy.overNetty()
      try {
        withSilentPort { first ->
          withSilentPort { second ->
            withSilentPort { third ->
              withService("four-homed:$PROXY_AGENT_PORT", inProcessServerName = "") { service ->
                service.unaryDeadlineSecs = 2
                service.dialsEachOf(first, second, third, server.port)

                service.attemptsToConnect(most = 4) shouldBe 2
              }
            }
          }
        }
      } finally {
        server.shutdownNow().awaitTermination()
      }
    }

    // The agent's dashboard: the latest failure per endpoint, its URLs redacted, until that endpoint connects, and
    // whether the latest attempt failed, which a success on any endpoint clears, so a failover isn't shown as failing.
    // A connect succeeds once the proxy has registered the agent and its paths, as Agent.registerAndServe says.
    "a failed connect should be kept for the dashboard, redacted, and a success should clear the failing flag" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws
          StatusRuntimeException(Status.UNAVAILABLE.withDescription("via http://ops:s3cret@lb/route"))

        service.connectAgent().shouldBeFalse()
        service.lastConnectFailed.shouldBeTrue()
        service.connectFailuresByEndpoint.values.single().message.apply {
          this shouldContain "UNAVAILABLE"
          this shouldNotContain "s3cret"
        }

        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } returns EMPTY_INSTANCE
        service.connectAgent().shouldBeTrue()
        service.registrationSucceeded()
        service.lastConnectFailed.shouldBeFalse()
        service.connectFailuresByEndpoint.keys.shouldBeEmpty()
        service.connects shouldBe 1
      }
    }

    // Guava sets STOPPING before triggerShutdown() fails every call in flight, so a connect the stop catches isn't the
    // proxy's failure, as registrationFailed already said of a registration: logged as one, it was a WARN with a stack
    // trace blaming the proxy, and a line in the stopping dashboard's feed (December 16 #27).
    "a connect the agent's stop cuts short should log no WARN, and be kept as no failed connect" {
      val log = AgentActivityLog(capacity = 20)
      withStubbedService("localhost:$PROXY_AGENT_PORT", activityLog = log) { service, mockStub ->
        every { service.agent.isRunning } returns false
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws
          StatusRuntimeException(Status.UNAVAILABLE.withDescription("Channel shutdownNow invoked"))

        val events = captureLogs<AgentGrpcService>(Level.DEBUG) { service.connectAgent().shouldBeFalse() }

        events.filter { it.level.isGreaterOrEqual(Level.WARN) }.map { it.formattedMessage }.shouldBeEmpty()
        events.count { it.level == Level.DEBUG && "cut short" in it.formattedMessage } shouldBe 1
        service.connectFailuresByEndpoint.keys.shouldBeEmpty()
        service.lastConnectFailed.shouldBeFalse()
      }
      log.snapshot().entries.shouldBeEmpty()
    }

    // With the 3s reconnect pause, a proxy outage wrote about 20 ERROR stack traces a minute (October #17).
    "repeated failures to connect to one proxy should log one WARN with the stack trace, and the rest at DEBUG" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws
          StatusRuntimeException(Status.UNAVAILABLE.withDescription("io exception"))

        val events = captureLogs<AgentGrpcService>(Level.DEBUG) { repeat(5) { service.connectAgent().shouldBeFalse() } }

        events.filter { it.level == Level.ERROR }.shouldBeEmpty()
        val warnings = events.filter { it.level == Level.WARN }
        warnings.map { it.formattedMessage }.single() shouldContain "Cannot connect to proxy"
        warnings.single().throwableProxy.shouldNotBeNull()
        events.count { it.level == Level.INFO && "Connecting to proxy" in it.formattedMessage } shouldBe 1
        events.count { it.level == Level.DEBUG && "Cannot connect to proxy" in it.formattedMessage } shouldBe 4
      }
    }

    "a different connect failure, or one after a connect succeeded, should log a WARN again" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        val unavailable = StatusRuntimeException(Status.UNAVAILABLE.withDescription("io exception"))
        val deadline = StatusRuntimeException(Status.DEADLINE_EXCEEDED.withDescription("too slow"))
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws
          unavailable andThenThrows unavailable andThenThrows deadline andThen EMPTY_INSTANCE andThenThrows deadline

        val events =
          captureLogs<AgentGrpcService>(Level.DEBUG) {
            repeat(5) { if (service.connectAgent()) service.registrationSucceeded() }
          }

        events.filter { it.level == Level.WARN }.map { it.formattedMessage }.let { warnings ->
          warnings.size shouldBe 3
          warnings[0] shouldContain "UNAVAILABLE"
          warnings[1] shouldContain "DEADLINE_EXCEEDED"
          warnings[2] shouldContain "DEADLINE_EXCEEDED"
        }
      }
    }

    // Logged once, a failure that won't clear by itself sat in the log's first lines while the agent went on
    // reconnecting every few seconds, each attempt below WARN.
    "a connect failure that persists should be logged at WARN again every 10 minutes, without its stack trace" {
      val time = TestTimeSource()
      withStubbedService("localhost:$PROXY_AGENT_PORT", timeSource = time) { service, mockStub ->
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws
          StatusRuntimeException(Status.PERMISSION_DENIED.withDescription("not on the list"))

        val events =
          captureLogs<AgentGrpcService>(Level.DEBUG) {
            repeat(3) { service.connectAgent().shouldBeFalse() }
            time += 10.minutes
            repeat(3) { service.connectAgent().shouldBeFalse() }
          }

        val warnings = events.filter { it.level == Level.WARN }
        warnings.size shouldBe 2
        warnings.forEach { it.formattedMessage shouldContain "PERMISSION_DENIED" }
        warnings[0].throwableProxy.shouldNotBeNull()
        warnings[1].throwableProxy.shouldBeNull()
        warnings[1].formattedMessage shouldContain "still failing"
        events.count { it.level == Level.DEBUG && "Cannot connect to proxy" in it.formattedMessage } shouldBe 4
      }
    }

    // gRPC gives a proxy that's down and a certificate the agent won't trust one status, so an agent whose proxy came
    // back with a bad certificate logged the new cause only at DEBUG, for up to 10 minutes.
    "a connect failure whose cause changes should log a WARN with its stack trace, and its repeats none" {
      val log = AgentActivityLog(capacity = 20)
      withStubbedService("localhost:$PROXY_AGENT_PORT", activityLog = log) { service, mockStub ->
        val failures = failedConnects(service, mockStub, [REFUSED, REFUSED, BAD_CERTIFICATE, BAD_CERTIFICATE])

        failures.map { it.level } shouldBe [Level.WARN, Level.DEBUG, Level.WARN, Level.DEBUG]
        failures[2].formattedMessage shouldContain "CertificateException: bad certificate"
        failures[2].throwableProxy.shouldNotBeNull()
      }

      log.snapshot().entries.map { it.kind to it.detail } shouldBe
        [
          AgentActivityKind.CONNECT_FAILED to
            "localhost:$PROXY_AGENT_PORT: CertificateException: bad certificate",
          AgentActivityKind.CONNECT_FAILED to "localhost:$PROXY_AGENT_PORT: ConnectException: Connection refused",
        ]
    }

    // The feed's lines are told apart by their failure's cause, and an agent shown on the proxy sends it that too.
    "a failed connect's cause should be in the activity feed with no URL's password" {
      val log = AgentActivityLog(capacity = 20)
      withStubbedService("localhost:$PROXY_AGENT_PORT", activityLog = log) { service, mockStub ->
        failedConnects(service, mockStub, [IOException("no route through http://agent:s3cret@squid:3128")])
      }

      log.snapshot().entries.single().apply {
        group shouldContain "no route through"
        "$detail $group" shouldNotContain "s3cret"
      }
    }

    // As with a proxy whose name has two addresses, one refusing and one timing out: warned of at each change, it was a
    // WARN with a stack trace every few seconds.
    "a connect failure that goes back and forth between causes should log each once every 10 minutes" {
      val time = TestTimeSource()
      withStubbedService("localhost:$PROXY_AGENT_PORT", timeSource = time) { service, mockStub ->
        val backAndForth = [REFUSED, BAD_CERTIFICATE, REFUSED, BAD_CERTIFICATE]
        val expected = [Level.WARN, Level.WARN, Level.DEBUG, Level.DEBUG]

        failedConnects(service, mockStub, backAndForth).map { it.level } shouldBe expected
        time += 10.minutes
        failedConnects(service, mockStub, backAndForth).map { it.level } shouldBe expected
      }
    }

    // As with a proxy whose name has several addresses that never answer: each time the agent starts over with them, a
    // connect runs out of time, and the next is told that they timed out.
    "connects that time out and are refused by turns should be news once each every 10 minutes" {
      val time = TestTimeSource()
      val log = AgentActivityLog(capacity = 20)
      withStubbedService("localhost:$PROXY_AGENT_PORT", timeSource = time, activityLog = log) { service, mockStub ->
        suspend fun levels() =
          captureLogs<AgentGrpcService>(Level.DEBUG) {
            repeat(3) {
              [deadlineExceeded("29.99"), StatusException(Status.UNAVAILABLE.withCause(REFUSED))].forEach { e ->
                coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws e
                service.connectAgent().shouldBeFalse()
              }
            }
          }.filter { "Cannot connect to proxy" in it.formattedMessage }.map { it.level }
        val expected = List(2) { Level.WARN } + List(4) { Level.DEBUG }

        levels() shouldBe expected
        log.snapshot().entries.size shouldBe 2
        time += 10.minutes
        levels() shouldBe expected
      }
    }

    // As when the proxy is restarted with a token the agent still doesn't have. The last line above DEBUG has to say
    // why the agent can't connect now, not that the proxy was down.
    "a refused token should log an ERROR, and be recorded, again once the proxy was down in between" {
      val time = TestTimeSource()
      val log = AgentActivityLog(capacity = 20, timeSource = time)
      withStubbedService("localhost:$PROXY_AGENT_PORT", timeSource = time, activityLog = log) { service, mockStub ->
        val refused = StatusException(Status.UNAUTHENTICATED.withDescription("Missing or invalid agent token"))
        val down = StatusException(Status.UNAVAILABLE.withCause(REFUSED))
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throwsMany
          [refused, refused, down, deadlineExceeded("29.99"), down, refused, refused]

        captureLogs<AgentGrpcService>(Level.DEBUG) {
          repeat(7) {
            service.connectAgent().shouldBeFalse()
            time += 30.seconds
          }
        }.map { it.level }.filter { it.isGreaterOrEqual(Level.WARN) } shouldBe
          [Level.ERROR, Level.WARN, Level.WARN, Level.ERROR]
      }

      log.snapshot().entries.size shouldBe 4
    }

    // A cause whose message differs each time, as one that gives a time or a port does, is a new cause each time.
    "a connect failure whose cause is new every time should log five at most every 10 minutes" {
      val time = TestTimeSource()
      withStubbedService("localhost:$PROXY_AGENT_PORT", timeSource = time) { service, mockStub ->
        val causes = (1..16).map { IOException("reset after ${it}ms") }.chunked(8)
        val expected = List(5) { Level.WARN } + List(3) { Level.DEBUG }

        failedConnects(service, mockStub, causes[0]).map { it.level } shouldBe expected
        time += 10.minutes
        failedConnects(service, mockStub, causes[1]).map { it.level } shouldBe expected
      }
    }

    // A wrong token was a WARN among the connect failures, easy to miss in an app whose metrics never arrived: it's the
    // agent's own setting, so it's an ERROR that names it. The agent keeps retrying, as the proxy's token may change.
    "a connect the proxy refuses for the agent's token should log one ERROR naming the setting, the rest at DEBUG" {
      val time = TestTimeSource()
      withStubbedService("localhost:$PROXY_AGENT_PORT", timeSource = time) { service, mockStub ->
        service.agent.options.also { every { it.agentToken } returns "wrong-token" }
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws
          StatusException(Status.UNAUTHENTICATED.withDescription("Missing or invalid agent token"))

        val events =
          captureLogs<AgentGrpcService>(Level.DEBUG) {
            repeat(4) { service.connectAgent().shouldBeFalse() }
            time += 10.minutes
            service.connectAgent().shouldBeFalse()
          }

        events.filter { it.level == Level.WARN }.shouldBeEmpty()
        val errors = events.filter { it.level == Level.ERROR }
        errors.map { it.formattedMessage } shouldBe
          [
            TOKEN_REFUSED,
            "$TOKEN_REFUSED (still refused)",
          ]
        errors.forEach { it.throwableProxy.shouldBeNull() }
        events.count { it.level == Level.DEBUG && "Cannot connect to proxy" in it.formattedMessage } shouldBe 3
      }
    }

    "a connect refused for want of a token should say the agent sends none" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        service.agent.options.also { every { it.agentToken } returns "" }
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws
          StatusException(Status.UNAUTHENTICATED.withDescription("Missing or invalid agent token"))

        val errors =
          captureLogs<AgentGrpcService>(Level.DEBUG) { service.connectAgent().shouldBeFalse() }
            .filter { it.level == Level.ERROR }

        errors.single().formattedMessage shouldBe
          "The proxy at localhost:$PROXY_AGENT_PORT requires an agent token, and the agent sends none " +
          "(StatusException: UNAUTHENTICATED: Missing or invalid agent token). Give the agent a token the proxy " +
          "accepts: $TOKEN_SETTINGS"
      }
    }

    // As a token rotated on the proxy refuses an agent that was connected: the rejection is news again, at ERROR, and
    // in the activity feed once, not once a retry.
    "a refused token should log an ERROR again, and be recorded again, only after a connect since" {
      val log = AgentActivityLog(capacity = 20)
      withStubbedService("first:$PROXY_AGENT_PORT,second:$PROXY_HTTP_PORT", activityLog = log) { service, mockStub ->
        service.agent.options.also { every { it.agentToken } returns "wrong-token" }
        val refused = StatusException(Status.UNAUTHENTICATED.withDescription("Missing or invalid agent token"))
        val errors =
          captureLogs<AgentGrpcService>(Level.DEBUG) {
            every { service.agent.proxyHost } returns "first:$PROXY_AGENT_PORT"
            coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws refused
            repeat(3) { service.connectAgent().shouldBeFalse() }
            every { service.agent.proxyHost } returns "second:$PROXY_HTTP_PORT"
            coEvery { mockStub.connectAgent(any(), any<Metadata>()) } returns EMPTY_INSTANCE
            service.connectAgent().shouldBeTrue()
            service.registrationSucceeded()
            every { service.agent.proxyHost } returns "first:$PROXY_AGENT_PORT"
            coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws refused
            repeat(3) { service.connectAgent().shouldBeFalse() }
          }.filter { it.level == Level.ERROR }

        errors.size shouldBe 2
        errors.forEach { it.formattedMessage shouldContain "refused the agent's token" }
      }

      log.snapshot().entries.map { it.kind } shouldBe
        [AgentActivityKind.CONNECT_FAILED, AgentActivityKind.CONNECTED, AgentActivityKind.CONNECT_FAILED]
    }

    // gRPC's DEADLINE_EXCEEDED description carries the time the call took, so against a proxy that accepts TCP but
    // never answers -- a hung process, an L4 load balancer with no backend -- each attempt failed with a new message,
    // and each logged a WARN with its stack trace (November #9). The full description is still logged.
    "DEADLINE_EXCEEDED connect failures whose descriptions differ only in the elapsed time should log one WARN" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws
          deadlineExceeded("29.999954000") andThenThrows deadlineExceeded("29.999961000") andThenThrows
          StatusException(Status.UNAVAILABLE.withDescription("io exception"))

        val failures =
          captureLogs<AgentGrpcService>(Level.DEBUG) { repeat(3) { service.connectAgent().shouldBeFalse() } }
            .filter { "Cannot connect to proxy" in it.formattedMessage }

        // A change of status code is still a change.
        failures.map { it.level } shouldBe [Level.WARN, Level.DEBUG, Level.WARN]
        failures[0].formattedMessage shouldContain "after 29.999954000s"
        failures[1].formattedMessage shouldContain "after 29.999961000s"
      }
    }

    // A failure without a gRPC status is keyed on its class, so a message that differs each time doesn't defeat the
    // dedupe, and another class is still a change.
    "connect failures without a gRPC status should log a WARN only when their class changes" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws
          IllegalStateException("attempt 1") andThenThrows IllegalStateException("attempt 2") andThenThrows
          IllegalArgumentException("attempt 3")

        val failures =
          captureLogs<AgentGrpcService>(Level.DEBUG) { repeat(3) { service.connectAgent().shouldBeFalse() } }
            .filter { "Cannot connect to proxy" in it.formattedMessage }

        failures.map { it.level } shouldBe [Level.WARN, Level.DEBUG, Level.WARN]
      }
    }

    // The same through a real channel, to a port that completes the TCP handshake but never answers HTTP/2, as a hung
    // proxy does: gRPC builds each attempt's description from that attempt's own timings.
    "connects to a proxy that accepts TCP but never answers should log one WARN" {
      ServerSocket(0, 0, InetAddress.getLoopbackAddress()).use { blackhole ->
        val agent = createMockAgent("127.0.0.1:${blackhole.localPort}")
        // A network channel rather than the in-process one, so the failure is the one a blackholed proxy gives.
        val service = AgentGrpcService(agent, agent.options, "")
        service.unaryDeadlineSecs = 1
        try {
          val failures =
            captureLogs<AgentGrpcService>(Level.DEBUG) { repeat(2) { service.connectAgent().shouldBeFalse() } }
              .filter { "Cannot connect to proxy" in it.formattedMessage }

          failures.map { it.level } shouldBe [Level.WARN, Level.DEBUG]
          failures.forEach { it.formattedMessage shouldContain "DEADLINE_EXCEEDED" }
        } finally {
          service.shutDown()
        }
      }
    }

    // A dead primary in a failover list failed once every cycle, between connects to the secondary that succeeded.
    "a dead primary in a failover list should log one WARN, though connects to the secondary succeed in between" {
      withStubbedService("primary:1,secondary:1") { service, mockStub ->
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws
          StatusRuntimeException(Status.UNAVAILABLE) andThen EMPTY_INSTANCE andThenThrows
          StatusRuntimeException(Status.UNAVAILABLE) andThen EMPTY_INSTANCE

        val events =
          captureLogs<AgentGrpcService>(Level.DEBUG) {
            ["primary:1", "secondary:1", "primary:1", "secondary:1"].forEach { host ->
              every { service.agent.proxyHost } returns host
              service.connectAgent()
            }
          }

        events.filter { it.level == Level.WARN }.map { it.formattedMessage }.single() shouldContain "primary:1"
      }
    }

    // An agent with one proxy keeps its channel between attempts, and once a connect failed, the channel dialed again
    // only on gRPC's backoff, which grows to 2 minutes, failing each call in between at once: after a long outage the
    // agent found its proxy up to 2 minutes after it was back, though it tried every reconnectPauseSecs (November #60).
    "a connect after failed ones should dial the proxy at once, not wait out gRPC's backoff" {
      val serverName = "agent-connect-backoff-${System.nanoTime()}"
      val agent = createMockAgent("localhost:$PROXY_AGENT_PORT")
      val service = AgentGrpcService(agent, agent.options, serverName)
      val proxy = InProcessProxy(serverName).server
      try {
        // No proxy yet: the first call's dial fails, the channel backs off for about a second, and the calls made
        // while it waits fail at once.
        repeat(3) { service.connectAgent().shouldBeFalse() }
        proxy.start()

        service.connectAgent().shouldBeTrue()
      } finally {
        service.shutDown()
        proxy.shutdownNow().awaitTermination()
      }
    }

    // A channel EndpointFailover just built, as on the first attempt or after a connection that registered, has no
    // backoff to reset; one whose connect failed has.
    "connectAgent should reset the channel's connect backoff only after a failed connect" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        val builtChannel = service.channel
        val channel = mockk<ManagedChannel>(relaxed = true)
        service.channel = channel
        try {
          service.connectAgent().shouldBeTrue()
          verify(exactly = 0) { channel.resetConnectBackoff() }

          coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws StatusException(Status.UNAVAILABLE)
          service.connectAgent().shouldBeFalse()
          verify(exactly = 0) { channel.resetConnectBackoff() }

          service.connectAgent().shouldBeFalse()
          verify(exactly = 1) { channel.resetConnectBackoff() }
        } finally {
          service.channel = builtChannel
        }
      }
    }

    // ConnectionBinding's KDoc says why.
    "a call its connection no longer takes should go out on no other, and end the connection" {
      withTwoProxies { service, first, second ->
        val counts = CountingAgentMetrics().also { it.installOn(service.agent) }
        val connection = AgentConnectionContext(128)
        every { service.agent.currentConnection } returns connection
        every { service.agent.grpcService } returns service
        service.connectAgent().shouldBeTrue()
        val requests = async { runCatchingCancellable { service.readRequestsFromProxy(mockk(), connection) } }
        first.retire(second, lastCall = "readRequestsFromProxy")

        // The whole agent's: the heartbeat's and the stream's failures are its own doing, so neither is a WARN, and the
        // heartbeat isn't counted
        val events =
          captureLogs("io.prometheus.agent", Level.INFO) {
            service.sendHeartBeat() shouldBe HeartBeatResult.TRANSIENT_FAILURE
            withTimeout(5.seconds) { requests.await() }.isFailure.shouldBeTrue()
          }

        second.calls.shouldBeEmpty()
        counts.heartbeats.collect().dataPoints.size shouldBe 0
        connection.endedBy.shouldNotBeNull().message.shouldNotBeNull() shouldContain "takes no more calls"
        events.map { it.level to it.formattedMessage } shouldBe
          [Level.INFO to "The connection to proxy at localhost:$PROXY_AGENT_PORT takes no more calls; connecting again"]
      }
    }

    // Behind a reverse proxy such as nginx, which retires a connection after an hour, each call names its agent.
    "a call its connection no longer takes should go out on another with transportFilterDisabled" {
      withTwoProxies(transportFilterDisabled = true) { service, first, second ->
        service.connectAgent().shouldBeTrue()
        val requests = launch { service.readRequestsFromProxy(mockk(), AgentConnectionContext(128)) }
        first.retire(second, lastCall = "readRequestsFromProxy")

        service.sendHeartBeat() shouldBe HeartBeatResult.SUCCESS
        second.calls shouldBe ["sendHeartBeat"]
        requests.isActive.shouldBeTrue()
        requests.cancel()
      }
    }

    // The agent isn't registered, so it's a failed connect, as any before that is, and a proxy whose connections never
    // last through it isn't tried for good. But the call it cuts short says only "Channel shutdownNow invoked", which
    // is the agent's own doing, and read as the proxy's.
    "a connection retired as the agent registers should be a failed connect, for that reason" {
      withTwoProxies { service, first, second ->
        val log = AgentActivityLog(capacity = 20)
        every { service.agent.activityLog } returns log
        service.connectAgent().shouldBeTrue()
        first.retire(second, lastCall = "connectAgent")

        val warnings =
          captureLogs<AgentGrpcService>(Level.WARN) {
            val e = shouldThrow<StatusException> { service.registerAgent(CountDownLatch(1)) }
            service.registrationFailed("registerAgent", e, null)
          }

        second.calls.shouldBeEmpty()
        val reason = "IOException: The connection takes no more calls"
        warnings.map { it.formattedMessage } shouldBe
          ["Cannot connect to proxy at localhost:$PROXY_AGENT_PORT using plaintext - $reason"]
        service.lastConnectFailed.shouldBeTrue()
        service.connectFailuresByEndpoint.values.map { it.message } shouldBe [reason]
        log.snapshot().entries.first().detail shouldBe "localhost:$PROXY_AGENT_PORT: $reason"
      }
    }

    // An agent with one proxy keeps its channel after a failed connect, whose next connect can need a new connection.
    "a connect after a failed one should go out on another connection" {
      withTwoProxies { service, first, second ->
        first.refusesConnects = true
        service.connectAgent().shouldBeFalse()
        first.retire(second, lastCall = "connectAgent")

        service.connectAgent().shouldBeTrue()
        second.calls shouldBe ["connectAgent"]
      }
    }

    "connectAgent with transportFilterDisabled should assign agentId" {
      withStubbedService("localhost:$PROXY_AGENT_PORT", transportFilterDisabled = true) { service, mockStub ->
        coEvery { mockStub.connectAgentWithTransportFilterDisabled(any(), any<Metadata>()) } returns agentInfo {
          agentId = "assigned-agent-id"
        }

        val result = service.connectAgent()

        result.shouldBeTrue()
        verify { service.agent.agentId = "assigned-agent-id" }
      }
    }

    // A proxy with the transport filter disabled refuses a connect past proxy.internal.maxAgentsPerIdentity with
    // RESOURCE_EXHAUSTED (November #17). The connect fails like any other, so Agent.run pauses and tries again, rather
    // than the agent stopping.
    "connectAgent with transportFilterDisabled should report a RESOURCE_EXHAUSTED refusal as a failed connect" {
      withStubbedService("localhost:$PROXY_AGENT_PORT", transportFilterDisabled = true) { service, mockStub ->
        coEvery { mockStub.connectAgentWithTransportFilterDisabled(any(), any<Metadata>()) } throws
          StatusException(Status.RESOURCE_EXHAUSTED.withDescription("maxAgentsPerIdentity limit"))

        val events = captureLogs<AgentGrpcService>(Level.DEBUG) { service.connectAgent().shouldBeFalse() }

        verify(exactly = 0) { service.agent.agentId = any() }
        events.single { it.level == Level.WARN }.formattedMessage shouldContain "RESOURCE_EXHAUSTED"
      }
    }

    // December 16 #28: the agent kept whatever agentId the proxy answered and logged it raw, so a hostile proxy, or
    // anyone on a plaintext connection, could forge lines in the agent's log with one holding a line break, or make
    // each line naming it as long as it liked; a blank one failed only the registration after. Each fails the connect,
    // as the interceptor fails one in its header, and the agent keeps none.
    "connectAgent with transportFilterDisabled should fail, keeping no agentId, on one the agent can't take" {
      val unusable = ["", "  ", "7\n2026-12-16 INFO forged", "7".repeat(AssignedAgentId.MAX_CHARS + 1)]
      unusable.forEach { assigned ->
        withStubbedService("localhost:$PROXY_AGENT_PORT", transportFilterDisabled = true) { service, mockStub ->
          coEvery { mockStub.connectAgentWithTransportFilterDisabled(any(), any<Metadata>()) } returns
            agentInfo { agentId = assigned }

          val events = captureLogs<AgentGrpcService>(Level.DEBUG) { service.connectAgent().shouldBeFalse() }

          verify(exactly = 0) { service.agent.agentId = any() }
          val warning = events.single { it.level == Level.WARN }.formattedMessage
          warning shouldContain "the proxy's agentId"
          warning shouldNotContain "\n"
        }
      }
    }

    "connectAgent with transportFilterDisabled should keep an agentId as long as the agent takes" {
      val longest = "7".repeat(AssignedAgentId.MAX_CHARS)
      withStubbedService("localhost:$PROXY_AGENT_PORT", transportFilterDisabled = true) { service, mockStub ->
        coEvery { mockStub.connectAgentWithTransportFilterDisabled(any(), any<Metadata>()) } returns
          agentInfo { agentId = longest }

        service.connectAgent().shouldBeTrue()
        verify { service.agent.agentId = longest }
      }
    }

    // ==================== registerAgent Tests ====================

    // The proxy shows the agent by its name, whether it shares its paths, and its failover list with the endpoint in
    // use, which a failover changes, as the registration after it says.
    "registerAgent should send the agent's details and its endpoints, with the one in use" {
      withStubbedService("first:$PROXY_AGENT_PORT,second:$PROXY_HTTP_PORT") { service, mockStub ->
        val request = slot<RegisterAgentRequest>()
        coEvery { mockStub.registerAgent(capture(request), any<Metadata>()) } returns
          registerAgentResponse { valid = true }
        service.agent.options.also { every { it.consolidated } returns true }
        service.advanceEndpoint().shouldBeTrue()

        val latch = CountDownLatch(1)
        service.registerAgent(latch)

        request.captured.apply {
          agentId shouldBe "test-agent-123"
          launchId shouldBe LAUNCH_ID
          agentName shouldBe "test-agent"
          consolidated.shouldBeTrue()
          proxyEndpointsList shouldBe ["first:$PROXY_AGENT_PORT", "second:$PROXY_HTTP_PORT"]
          currentEndpointIndex shouldBe 1
        }
        latch.count shouldBe 0L
      }
    }

    // What makes the proxy keep notices for the agent, which only an agent that reads them may say.
    "registerAgent should say the agent reads path notices" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.registerAgent(any(), any<Metadata>()) } returns registerAgentResponse { valid = true }

        service.registerAgent(CountDownLatch(1))

        coVerify { mockStub.registerAgent(match { it.pathNotices }, any<Metadata>()) }
      }
    }

    // What makes the proxy send keepalives on readRequestsFromProxy, which only an agent that ignores them may say.
    "registerAgent should say the agent takes stream keepalives" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.registerAgent(any(), any<Metadata>()) } returns registerAgentResponse { valid = true }

        service.registerAgent(CountDownLatch(1))

        coVerify { mockStub.registerAgent(match { it.streamKeepalives }, any<Metadata>()) }
      }
    }

    // The proxy sets the interval, so the agent's log is where its operator sees it.
    "registerAgent should log the stream keepalive interval the proxy gives, or that it gives none" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        suspend fun keepaliveLines(millis: Long): List<String> =
          captureLogs<AgentGrpcService>(Level.INFO) { registerWithKeepalive(service, mockStub, millis) }
            .filter { it.level == Level.INFO && "stream keepalives" in it.formattedMessage }
            .map { it.formattedMessage }

        keepaliveLines(30_000).single() shouldContain "after 30s without a result"
        keepaliveLines(0).single() shouldContain "no stream keepalives"
      }
    }

    // The proxy keeping the stream open: nothing to scrape.
    "readRequestsFromProxy should ignore a keepalive" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, stub ->
        val request = scrapeRequest {
          agentId = "test-agent-123"
          scrapeId = 1L
          path = "/metrics"
        }
        every { stub.readRequestsFromProxy(any(), any()) } returns flowOf(scrapeRequest { keepalive = true }, request)
        val connectionContext = AgentConnectionContext(128)

        service.readRequestsFromProxy(mockk<AgentHttpService>(relaxed = true), connectionContext)

        val channel = connectionContext.scrapeRequestActions()
        channel.tryReceive().isSuccess.shouldBeTrue()
        channel.tryReceive().isSuccess.shouldBeFalse()
      }
    }

    // Between scrapes the response streams carry nothing, so a reverse proxy in front of the proxy, such as nginx with
    // its default 60s timeouts, closed them and ended the agent's connection.
    "the response streams should send a keepalive as often as the proxy says while no result comes" {
      val (nonChunked, chunked) = firstResponses(keepaliveMillis = 50)

      nonChunked.shouldNotBeNull().keepalive.shouldBeTrue()
      chunked.shouldNotBeNull().keepalive.shouldBeTrue()
    }

    // A proxy predating them gives no interval, and would take a keepalive for a result; one with keepalives off gives
    // 0.
    "the response streams should send no keepalive when the proxy gives no interval" {
      firstResponses(keepaliveMillis = 0) shouldBe (null to null)
    }

    // ==================== Dashboard Relay ====================

    // What makes a proxy with agent screens on ask for the agent's dashboard, which only an agent showing it may say.
    "registerAgent should offer the relay while the agent shows on the proxy" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        val requests = mutableListOf<RegisterAgentRequest>()
        coEvery { mockStub.registerAgent(capture(requests), any<Metadata>()) } returns
          registerAgentResponse { valid = true }

        every { service.agent.showsOnProxy } returns true
        service.registerAgent(CountDownLatch(1))
        every { service.agent.showsOnProxy } returns false
        service.registerAgent(CountDownLatch(1))

        requests.map { it.dashboardRelay } shouldBe [true, false]
      }
    }

    // The proxy decides at each registration, so a reconnect to a proxy that doesn't want it opens no relay stream; its
    // grant turns the scrape history's recording on, which the relayed dashboard reads.
    "registerAgent should note whether the proxy wants the relay" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        val history = AgentScrapeHistory(historySize = 5, pathCount = { 1 }, recording = false)
        every { service.agent.scrapeHistory } returns history

        // Whether the agent notes the proxy wants the relay after a registration the proxy answers so.
        suspend fun register(
          valid: Boolean = true,
          relay: Boolean = false,
        ): Boolean {
          val response =
            registerAgentResponse {
              this.valid = valid
              dashboardRelay = relay
            }
          coEvery { mockStub.registerAgent(any(), any<Metadata>()) } returns response
          runCatchingCancellable { service.registerAgent(CountDownLatch(1)) }
          return service.proxyWantsRelay
        }

        register().shouldBeFalse()
        history.recording.shouldBeFalse()

        register(relay = true).shouldBeTrue()
        history.recording.shouldBeTrue()

        register().shouldBeFalse()

        // A refused registration grants nothing, though an earlier one did.
        register(relay = true).shouldBeTrue()
        register(valid = false, relay = true).shouldBeFalse()
      }
    }

    "the relay transport should read the requests and write the updates on the connection's stub" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, stub ->
        every { stub.readDashboardRequestsFromProxy(any(), any()) } returns
          flowOf(dashboardRequest { keepalive = true })
        coEvery { stub.writeDashboardUpdatesToProxy(any(), any()) } returns EMPTY_INSTANCE

        service.relayTransport.requests().toList().single().keepalive.shouldBeTrue()
        // A verify block records the call, so the flow it returns goes unused.
        @Suppress("UnusedFlow")
        verify { stub.readDashboardRequestsFromProxy(match { it.agentId == "test-agent-123" }, any()) }

        val updates = flowOf(dashboardUpdate { keepalive = true })
        service.relayTransport.write(updates)
        coVerify { stub.writeDashboardUpdatesToProxy(updates, any()) }
      }
    }

    "the stream keepalive should be the interval the proxy gave at registration" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        suspend fun keepaliveAfter(millis: Long): Duration {
          registerWithKeepalive(service, mockStub, millis)
          return service.streamKeepalive
        }

        keepaliveAfter(30_000) shouldBe 30.seconds
        keepaliveAfter(0) shouldBe Duration.INFINITE
      }
    }

    "registerAgent should throw RequestFailureException on invalid response" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.registerAgent(any(), any<Metadata>()) } returns registerAgentResponse {
          valid = false
          reason = "Agent already registered"
        }

        val latch = CountDownLatch(1)
        shouldThrow<RequestFailureException> {
          service.registerAgent(latch)
        }
      }
    }

    // ==================== Channel Termination Tests (M9) ====================

    "shutDown should fully terminate the channel" {
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        // Before shutdown, channel should not be terminated
        service.channel.isTerminated.shouldBeFalse()

        val warnings = captureLogs<AgentGrpcService>(Level.WARN) { service.shutDown() }

        // After shutdown with awaitTermination, channel should be fully terminated
        service.channel.isTerminated.shouldBeTrue()
        warnings.shouldBeEmpty()
      }
    }

    // A leftover call on a channel that outlives its wait can have its late onHeaders assign a stale agentId to the
    // next connection (finding 20), so the wait's end is logged rather than ignored.
    "a channel that doesn't terminate in time should be logged at WARN" {
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        val built = service.channel
        val stuck = mockk<ManagedChannel>(relaxed = true)
        every { stuck.awaitTermination(any(), any()) } returns false
        service.channel = stuck
        try {
          val warnings = captureLogs<AgentGrpcService>(Level.WARN) { service.shutDown() }

          verify { stuck.shutdownNow() }
          warnings.single().formattedMessage shouldContain "did not terminate"
        } finally {
          service.channel = built
        }
      }
    }

    "resetGrpcStubs should terminate old channel before creating new one" {
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        val oldChannel = service.channel
        oldChannel.isTerminated.shouldBeFalse()

        // resetGrpcStubs should shut down the old channel and create a new one
        service.resetGrpcStubs()

        // Old channel should be fully terminated
        oldChannel.isTerminated.shouldBeTrue()

        // New channel should be a different instance and not terminated
        val newChannel = service.channel
        (newChannel !== oldChannel).shouldBeTrue()
        newChannel.isTerminated.shouldBeFalse()
      }
    }

    // ==================== Terminal shutdown must latch out later channel creation ====================

    // Agent.triggerShutdown() tears down whatever channel exists at that instant, but Guava invokes it
    // exactly once. A run-loop iteration that read `while (isRunning)` as true just before stopAsync()
    // flipped it can then reach resetGrpcStubs() and build a brand-new live channel that nothing will
    // ever break -- leaving run() parked in the idle readRequestsFromProxy collect and reinstating the
    // very deadlock triggerShutdown() exists to prevent. The terminal teardown and resetGrpcStubs() both
    // take grpcLock, so latching the terminal case makes the ordering decisive: whichever runs first, no
    // live channel survives a requested stop.

    "shutDownChannelPermanently prevents resetGrpcStubs from building another channel" {
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        // The Agent.triggerShutdown() path, racing a run-loop iteration that is about to reconnect.
        service.shutDownChannelPermanently()
        val terminatedChannel = service.channel

        service.resetGrpcStubs()

        (service.channel === terminatedChannel).shouldBeTrue()
        service.channel.isShutdown.shouldBeTrue()
      }
    }

    // ==================== Finding 8: Zipkin tracing lifecycle across reconnects ====================

    // Agent.tracing is one-shot. resetGrpcStubs() runs on every reconnect and must NOT close it, or every
    // channel built after the first reconnect installs an interceptor over a closed Tracing and tracing
    // silently dies for the rest of the agent's life. The agent closes it as it stops, after the services
    // that trace; the gRPC service's own shutDown doesn't.
    "Finding 8: tracing survives reconnects and the gRPC service's shutDown" {
      val agent = createMockAgent("localhost:$PROXY_AGENT_PORT")
      every { agent.isZipkinEnabled } returns true
      val tracing = spyk(Tracing.newBuilder().build())
      val zipkinService = mockk<ZipkinReporterService>(relaxed = true)
      every { agent.zipkinReporterService } returns zipkinService
      every { zipkinService.newTracing(any()) } returns tracing
      agent.tracesFromReporter()

      // Construction builds the first channel, and its first call creates `tracing` (November #7). No server answers to
      // the channel's name, so the call fails, but only after the tracing interceptor has seen it.
      val service = AgentGrpcService(agent, agent.options, "test-server")
      shouldThrow<StatusRuntimeException> {
        ProxyServiceGrpc.newBlockingStub(service.channel).connectAgent(EMPTY_INSTANCE)
      }
      verify(exactly = 1) { zipkinService.newTracing(any()) }

      // Each reconnect swaps the channel but must NOT close the one-shot tracing, and nor does stopping.
      repeat(3) { service.resetGrpcStubs() }
      service.shutDown()
      verify(exactly = 0) { tracing.close() }
    }

    // ==================== November #7: Zipkin tracing built on the first call ====================

    // The constructor's resetGrpcStubs() runs before Agent's initServletService assigns zipkinReporterService, and
    // reading it there threw UninitializedPropertyAccessException, so an agent with Zipkin on could not be built. The
    // tracing interceptor now looks the reporter up on the first call. Every channel a reconnect builds must still
    // trace, through the one Tracing.
    "November #7: the channel should be built before zipkinReporterService is assigned and trace once it is" {
      val agent = createMockAgent("localhost:$PROXY_AGENT_PORT")
      every { agent.isZipkinEnabled } returns true
      every { agent.zipkinReporterService } throws
        UninitializedPropertyAccessException("lateinit property zipkinReporterService has not been initialized")
      agent.tracesFromReporter()

      val service = AgentGrpcService(agent, agent.options, "zipkin-${System.nanoTime()}")
      try {
        // What initServletService does after the constructor returns.
        val spans = LinkedBlockingQueue<MutableSpan>()
        val tracing = Tracing.newBuilder().addSpanHandler(collectInto(spans)).build()
        val zipkinService = mockk<ZipkinReporterService>(relaxed = true)
        every { zipkinService.newTracing(any()) } returns tracing
        every { agent.zipkinReporterService } returns zipkinService

        repeat(3) { attempt ->
          if (attempt > 0)
            service.resetGrpcStubs()
          // No server answers to the channel's name, so the call fails, but only after the tracing interceptor has
          // started a span for it.
          shouldThrow<StatusRuntimeException> {
            ProxyServiceGrpc.newBlockingStub(service.channel).connectAgent(EMPTY_INSTANCE)
          }
          spans.poll(5, SECONDS).shouldNotBeNull().kind() shouldBe Span.Kind.CLIENT
        }
        verify(exactly = 1) { zipkinService.newTracing(any()) }
      } finally {
        service.shutDown()
      }
    }

    // ==================== Concurrent shutDown / resetGrpcStubs Tests ====================

    "concurrent shutDown and resetGrpcStubs should not deadlock" {
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        // Run resetGrpcStubs and shutDown concurrently on separate threads.
        // Before the fix, resetGrpcStubs held grpcLock and called shutDown(),
        // which also acquired grpcLock. With ReentrantLock the self-call was fine,
        // but a concurrent external shutDown() call would block for the entire
        // duration of channel creation + awaitTermination (up to 5s).
        // After the fix, resetGrpcStubs calls shutDownChannelLocked() under the lock it already holds
        // (no nested lock acquisition), so the lock is held for the minimum
        // necessary time and concurrent callers are not blocked excessively.

        val completedWithinTimeout = AtomicBoolean(false)
        val iterations = 10
        val latch = CountDownLatch(2)

        val thread1 = Thread {
          repeat(iterations) {
            service.resetGrpcStubs()
          }
          latch.countDown()
        }

        val thread2 = Thread {
          repeat(iterations) {
            service.shutDown()
          }
          latch.countDown()
        }

        thread1.start()
        thread2.start()

        // Both threads should complete well within 10 seconds.
        // Before the fix, each resetGrpcStubs iteration could block shutDown
        // for up to 5s (awaitTermination) with the redundant nested lock.
        completedWithinTimeout.store(latch.await(10.seconds))

        completedWithinTimeout.load().shouldBeTrue()
      }
    }

    "resetGrpcStubs called multiple times should not deadlock" {
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        // Before the fix, each resetGrpcStubs call internally called shutDown(),
        // which redundantly re-acquired grpcLock. While ReentrantLock allowed this,
        // it was unnecessary overhead. After the fix, shutDownChannelLocked() is called
        // under the lock resetGrpcStubs already holds, without the extra acquisition.

        val completedWithinTimeout = AtomicBoolean(false)
        val iterations = 20
        val latch = CountDownLatch(1)

        val thread = Thread {
          repeat(iterations) {
            service.resetGrpcStubs()
          }
          latch.countDown()
        }

        thread.start()
        completedWithinTimeout.store(latch.await(10.seconds))

        completedWithinTimeout.load().shouldBeTrue()
        service.channel.isTerminated.shouldBeFalse()
      }
    }

    "concurrent resetGrpcStubs from multiple threads should not deadlock" {
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        val threadCount = 4
        val iterationsPerThread = 5
        val latch = CountDownLatch(threadCount)

        val threads = (1..threadCount).map {
          Thread {
            repeat(iterationsPerThread) {
              service.resetGrpcStubs()
            }
            latch.countDown()
          }
        }

        threads.forEach { it.start() }

        val completed = latch.await(15.seconds)
        completed.shouldBeTrue()

        // After all concurrent resets, channel should still be usable
        service.channel.isTerminated.shouldBeFalse()
        service.grpcStub.toString().shouldNotBeEmpty()
      }
    }

    // ==================== sendHeartBeat Tests ====================

    "sendHeartBeat should skip when agentId is empty" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        every { service.agent.agentId } returns ""

        val result = service.sendHeartBeat()

        result shouldBe HeartBeatResult.SUCCESS
        coVerify(exactly = 0) { mockStub.sendHeartBeat(any(), any<Metadata>()) }
      }
    }

    "sendHeartBeat should send request when agentId is set" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.sendHeartBeat(any(), any<Metadata>()) } returns heartBeatResponse { valid = true }

        val result = service.sendHeartBeat()

        result shouldBe HeartBeatResult.SUCCESS
        coVerify { mockStub.sendHeartBeat(match { it.agentId == "test-agent-123" }, any<Metadata>()) }
      }
    }

    // ==================== reclaimPathOnProxy Tests ====================

    // A reclaim is a registration the proxy refuses while a live agent of another launch serves the path.
    "reclaimPathOnProxy should send the registration as a reclaim, and registerPathOnProxy not" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.registerPath(any(), any<Metadata>()) } returns registerPathResponse { valid = true }

        service.reclaimPathOnProxy("metrics", "{}", "http://ops:s3cret@t/metrics", "DISCOVERED")
        service.registerPathOnProxy("other", "{}", "http://t/metrics", "STATIC")

        coVerify {
          mockStub.registerPath(
            match {
              it.path == "metrics" && it.reclaim && it.pathSource == "DISCOVERED" && "s3cret" !in it.targetUrl
            },
            any<Metadata>(),
          )
        }
        coVerify { mockStub.registerPath(match { it.path == "other" && !it.reclaim }, any<Metadata>()) }
      }
    }

    "reclaimPathOnProxy should throw the proxy's refusal, with its cause" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.registerPath(any(), any<Metadata>()) } returns
          registerPathResponse {
            valid = false
            reason = "held"
            rejectionCause = PathRejectionCause.HELD_BY_ANOTHER_AGENT
          }

        val e =
          shouldThrow<RequestFailureException> { service.reclaimPathOnProxy("metrics", "{}", "http://t/m", "STATIC") }

        e.rejectionCause shouldBe PathRejectionCause.HELD_BY_ANOTHER_AGENT
      }
    }

    // ==================== readPathNoticesFromProxy Tests ====================

    "readPathNoticesFromProxy should hand each notice to the path manager" {
      val agent = createMockAgent("localhost:$PROXY_AGENT_PORT")
      val pathManager = mockk<AgentPathManager>(relaxed = true)
      every { agent.pathManager } returns pathManager
      val service = AgentGrpcService(agent, agent.options, "test-server")
      val mockStub = mockk<ProxyServiceGrpcKt.ProxyServiceCoroutineStub>(relaxed = true)
      val notice = pathNotice {
        path = "metrics"
        heldByAgentId = "holder"
      }
      every { mockStub.readPathNoticesFromProxy(any(), any()) } returns flowOf(notice)
      service.grpcStub = mockStub

      try {
        service.readPathNoticesFromProxy()
      } finally {
        service.shutDown()
      }

      verify { pathManager.notePathNotice(notice) }
      @Suppress("UnusedFlow")
      verify { mockStub.readPathNoticesFromProxy(match { it.agentId == "test-agent-123" }, any()) }
    }

    // A proxy predating notices has no such method. Ending the task would end the connection, and the agent would
    // reconnect to that proxy without end.
    "readPathNoticesFromProxy should wait out the connection on a proxy that predates it" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        every { mockStub.readPathNoticesFromProxy(any(), any()) } returns
          flow { throw StatusException(Status.UNIMPLEMENTED) }

        withTimeoutOrNull(300.milliseconds) { service.readPathNoticesFromProxy() }.shouldBeNull()
      }
    }

    "readPathNoticesFromProxy should end the connection on any other failure" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        every { mockStub.readPathNoticesFromProxy(any(), any()) } returns
          flow { throw StatusException(Status.UNAVAILABLE) }

        shouldThrow<StatusException> { service.readPathNoticesFromProxy() }.status.code shouldBe Status.Code.UNAVAILABLE
      }
    }

    // ==================== Streams That Go Quiet ====================

    // In virtual time, as the agent waits a minute past the keepalive. See failingOnceQuiet for why.
    "a stream the proxy sends on should fail once a keepalive is a minute overdue" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, stub ->
        registerWithKeepalive(service, stub, 30_000)
        stub.streamsSending { emit ->
          repeat(3) {
            delay(30.seconds)
            emit()
          }
          awaitCancellation()
        }

        service.reads().forEach { read ->
          runTest {
            val e = shouldThrow<StatusException> { read() }

            e.status.code shouldBe Status.Code.UNAVAILABLE
            e.status.description shouldBe "the proxy sent nothing in 1m 30s, not even a keepalive"
            currentTime shouldBe (90 + 90).seconds.inWholeMilliseconds
          }
        }
      }
    }

    // Off, or a proxy predating keepalives.
    "a stream the proxy sends no keepalives on should be let be, however quiet" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, stub ->
        registerWithKeepalive(service, stub, 0)
        stub.streamsSending { awaitCancellation() }

        service.reads().forEach { read ->
          runTest { withTimeoutOrNull(1.days) { read() }.shouldBeNull() }
        }
      }
    }

    // ==================== readRequestsFromProxy Tests ====================

    "readRequestsFromProxy should forward scrape requests to connectionContext" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        val request1 = scrapeRequest {
          agentId = "test-agent-123"
          scrapeId = 1L
          path = "/metrics"
        }
        val request2 = scrapeRequest {
          agentId = "test-agent-123"
          scrapeId = 2L
          path = "/health"
        }
        // readRequestsFromProxy is not a suspend function, so use every (not coEvery)
        every { mockStub.readRequestsFromProxy(any(), any()) } returns flowOf(request1, request2)

        val connectionContext = AgentConnectionContext(128)
        val mockHttpService = mockk<AgentHttpService>(relaxed = true)

        service.readRequestsFromProxy(mockHttpService, connectionContext)

        // After readRequestsFromProxy completes, items are buffered in the request channel, which holds
        // backlogCapacity (128) of them. Use tryReceive to read them without cancelling the channel.
        val channel = connectionContext.scrapeRequestActions()
        channel.tryReceive().isSuccess.shouldBeTrue()
        channel.tryReceive().isSuccess.shouldBeTrue()
        channel.tryReceive().isSuccess.shouldBeFalse()
      }
    }

    // A scrape request carries the Authorization header Prometheus sent, so the DEBUG trace of each request must
    // not dump the whole message.
    "readRequestsFromProxy should not log the scrape request's auth header" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        val request = scrapeRequest {
          agentId = "test-agent-123"
          scrapeId = 7L
          path = "/metrics"
          authHeader = "Bearer s3cr3t-token"
        }
        every { mockStub.readRequestsFromProxy(any(), any()) } returns flowOf(request)

        val events =
          captureLogs<AgentGrpcService>(Level.DEBUG) {
            service.readRequestsFromProxy(mockk<AgentHttpService>(relaxed = true), AgentConnectionContext(128))
          }

        val output = events.joinToString("\n") { it.formattedMessage }
        // Guards against a vacuous pass: the request must actually have been traced.
        output shouldContain "readRequestsFromProxy"
        output shouldNotContain "s3cr3t-token"
      }
    }

    // December 16 #28: a scrape request's path is the proxy's text, so its DEBUG line shows it escaped.
    "readRequestsFromProxy should log the scrape request's path escaped" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        val request = scrapeRequest {
          agentId = "test-agent-123"
          scrapeId = 8L
          path = "metrics\n2026-12-16 INFO forged"
        }
        every { mockStub.readRequestsFromProxy(any(), any()) } returns flowOf(request)

        val events =
          captureLogs<AgentGrpcService>(Level.DEBUG) {
            service.readRequestsFromProxy(mockk<AgentHttpService>(relaxed = true), AgentConnectionContext(128))
          }

        events.single { it.formattedMessage.startsWith("readRequestsFromProxy") }.formattedMessage shouldBe
          """readRequestsFromProxy(): scrapeId=8 path=metrics\n2026-12-16 INFO forged"""
      }
    }

    "readRequestsFromProxy should handle empty flow from proxy" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        every { mockStub.readRequestsFromProxy(any(), any()) } returns flowOf()

        val connectionContext = AgentConnectionContext(128)
        val mockHttpService = mockk<AgentHttpService>(relaxed = true)

        // Should complete without error
        service.readRequestsFromProxy(mockHttpService, connectionContext)

        // No items should be in the channel
        connectionContext.scrapeRequestActions().tryReceive().isSuccess.shouldBeFalse()
      }
    }

    // ==================== processScrapeResults Tests ====================
    // processScrapeResults is private, so we test it via Kotlin reflection.
    // It routes ScrapeResults to either nonChunkedChannel or chunkedChannel based on
    // whether the content is zipped and whether the zipped size is at least chunkContentSizeBytes.

    "processScrapeResults should route non-zipped result to nonChunkedChannel" {
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        val agent = service.agent
        val connectionContext = AgentConnectionContext(128)
        val nonChunkedChannel = Channel<Outgoing<ScrapeResponse>>(UNLIMITED)
        val chunkedChannel = Channel<Outgoing<ChunkedScrapeResponse>>(UNLIMITED)

        connectionContext.sendScrapeResults(
          ScrapeResults(
            srAgentId = "test-agent-123",
            srScrapeId = 42L,
            srValidResponse = true,
            srStatusCode = 200,
            srContentType = "text/plain",
            srZipped = false,
            srContentAsText = "metric_name 1.0",
          ),
        )
        connectionContext.close()

        callProcessScrapeResults(service, connectionContext, nonChunkedChannel, chunkedChannel)

        // Queued, not yet counted: it counts once gRPC takes it to send.
        verify(exactly = 0) { agent.countScrapeResult(any()) }
        val result = nonChunkedChannel.taken(agent)
        result.scrapeId shouldBe 42L
        result.contentAsText shouldBe "metric_name 1.0"
        result.zipped shouldBe false

        // Chunked channel should be empty
        chunkedChannel.tryReceive().isSuccess.shouldBeFalse()
        // Counted through agent.countScrapeResult; the gRPC service leaves out the result of a scrape the dashboard
        // asked for.
        verify(exactly = 1) { agent.countScrapeResult(AgentMetrics.RESULT_NON_GZIPPED) }
      }
    }

    "processScrapeResults should route zipped small result to nonChunkedChannel" {
      // chunkContentSizeBytes defaults to 32768 in mock
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        val agent = service.agent
        val connectionContext = AgentConnectionContext(128)
        val nonChunkedChannel = Channel<Outgoing<ScrapeResponse>>(UNLIMITED)
        val chunkedChannel = Channel<Outgoing<ChunkedScrapeResponse>>(UNLIMITED)

        val smallContent = "small metric data"
        val zippedContent = smallContent.zip()

        connectionContext.sendScrapeResults(
          ScrapeResults(
            srAgentId = "test-agent-123",
            srScrapeId = 99L,
            srValidResponse = true,
            srStatusCode = 200,
            srContentType = "text/plain",
            srZipped = true,
            srContentAsZipped = zippedContent,
          ),
        )
        connectionContext.close()

        callProcessScrapeResults(service, connectionContext, nonChunkedChannel, chunkedChannel)

        verify(exactly = 0) { agent.countScrapeResult(any()) }
        val result = nonChunkedChannel.taken(agent)
        result.scrapeId shouldBe 99L
        result.zipped shouldBe true

        // Chunked channel should be empty
        chunkedChannel.tryReceive().isSuccess.shouldBeFalse()
        verify(exactly = 1) { agent.countScrapeResult(AgentMetrics.RESULT_GZIPPED) }
      }
    }

    // The producer hands a chunked result over whole, so the results behind it go on to the other stream rather than
    // wait for its chunks to be sent; the channel is bounded all the same (December 4 audit, #7).
    "the chunked stream should have room for every message of the largest result the agent reads" {
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        val mockOptions = service.agent.options
        every { mockOptions.maxContentLengthMBytes } returns 10
        // 320 chunks of 32 KiB, the header, the summary, and a last chunk partly full
        service.chunkedCapacity() shouldBe 323

        // Never less than the stream of results sent whole has
        every { mockOptions.chunkContentSizeBytes } returns 10 * 1024 * 1024
        service.chunkedCapacity() shouldBe 16
      }
    }

    "processScrapeResults should route zipped large result to chunkedChannel with CRC32" {
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        val agent = service.agent
        // Set a very small chunk size so our test data gets chunked
        // Access the mock options directly to avoid MockK chain-mock issues
        val mockOptions = agent.options
        every { mockOptions.chunkContentSizeBytes } returns 10

        val connectionContext = AgentConnectionContext(128)
        val nonChunkedChannel = Channel<Outgoing<ScrapeResponse>>(UNLIMITED)
        val chunkedChannel = Channel<Outgoing<ChunkedScrapeResponse>>(UNLIMITED)

        val largeContent = "a]".repeat(500)
        val zippedContent = largeContent.zip()
        (zippedContent.size >= 10).shouldBeTrue()

        connectionContext.sendScrapeResults(
          ScrapeResults(
            srAgentId = "test-agent-123",
            srScrapeId = 200L,
            srValidResponse = true,
            srStatusCode = 200,
            srContentType = "text/plain",
            srZipped = true,
            srContentAsZipped = zippedContent,
          ),
        )
        connectionContext.close()

        callProcessScrapeResults(service, connectionContext, nonChunkedChannel, chunkedChannel)

        // Non-chunked channel should be empty
        nonChunkedChannel.tryReceive().isSuccess.shouldBeFalse()

        // Drain chunked channel
        val capturedChunked: MutableList<ChunkedScrapeResponse> = []
        while (true) {
          val item = chunkedChannel.tryReceive()
          if (item.isSuccess) capturedChunked.add(item.getOrThrow().sent(agent)) else break
        }

        // Should have: 1 header + N chunks + 1 summary
        (capturedChunked.size >= 3).shouldBeTrue()

        // First item should be a header
        capturedChunked[0].hasHeader().shouldBeTrue()
        capturedChunked[0].header.headerScrapeId shouldBe 200L
        capturedChunked[0].header.headerStatusCode shouldBe 200

        // Last item should be a summary
        val summary = capturedChunked.last()
        summary.hasSummary().shouldBeTrue()
        summary.summary.summaryScrapeId shouldBe 200L
        summary.summary.summaryByteCount shouldBe zippedContent.size

        // Middle items should be chunks
        val chunks = capturedChunked.drop(1).dropLast(1)
        chunks.forEach { it.hasChunk().shouldBeTrue() }

        // Verify total bytes from chunks equals zipped content size
        val totalBytes = chunks.sumOf { it.chunk.chunkByteCount }
        totalBytes shouldBe zippedContent.size

        // Verify CRC32 checksum in summary matches computed checksum
        val crc = java.util.zip.CRC32()
        chunks.forEach { chunk ->
          crc.update(chunk.chunk.chunkBytes.toByteArray())
        }
        summary.summary.summaryChecksum shouldBe crc.value
        verify(exactly = 1) { agent.countScrapeResult(AgentMetrics.RESULT_CHUNKED) }
      }
    }

    "processScrapeResults should handle multiple results in sequence" {
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        val agent = service.agent
        val connectionContext = AgentConnectionContext(128)
        val nonChunkedChannel = Channel<Outgoing<ScrapeResponse>>(UNLIMITED)
        val chunkedChannel = Channel<Outgoing<ChunkedScrapeResponse>>(UNLIMITED)

        repeat(3) { i ->
          connectionContext.sendScrapeResults(
            ScrapeResults(
              srAgentId = "test-agent-123",
              srScrapeId = i.toLong(),
              srValidResponse = true,
              srStatusCode = 200,
              srContentType = "text/plain",
              srZipped = false,
              srContentAsText = "metric_$i 1.0",
            ),
          )
        }
        connectionContext.close()

        callProcessScrapeResults(service, connectionContext, nonChunkedChannel, chunkedChannel)

        val scrapeIds = mutableSetOf<Long>()
        repeat(3) {
          scrapeIds.add(nonChunkedChannel.taken(agent).scrapeId)
        }
        scrapeIds shouldBe [0L, 1L, 2L]

        // No more items
        nonChunkedChannel.tryReceive().isSuccess.shouldBeFalse()
        chunkedChannel.tryReceive().isSuccess.shouldBeFalse()
      }
    }

    // A scrape the proxy's dashboard asked for counts in agent_dashboard_scrapes_total alone, so its result, sent
    // whole, gzipped, or in chunks, or dropped unsent, counts under no type of agent_scrape_result_count_total, while
    // the same result of Prometheus's scrape counts under its type.
    "a result of a scrape the proxy's dashboard asked for should count under no result type, sent or dropped" {
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        val agent = service.agent
        val options = agent.options
        // A gzipped body under it is sent whole, and one past it in chunks.
        every { options.chunkContentSizeBytes } returns 100
        val small = ByteArray(10)
        val large = ByteArray(1000)

        // One result of each type, marked as the dashboard's or not, forwarded by the producer into channels that
        // count what they can't deliver as dropped, then every message taken, as gRPC takes each to send, or left
        // unsent, as when the connection ends first.
        suspend fun forward(
          dashboard: Boolean,
          sent: Boolean,
        ) {
          val nonChunked = AgentGrpcService.outgoingChannel<ScrapeResponse>(agent, UNLIMITED)
          val chunked = AgentGrpcService.outgoingChannel<ChunkedScrapeResponse>(agent, UNLIMITED)
          val connectionContext = AgentConnectionContext(128)
          [
            ScrapeResults(srAgentId = "test-agent-123", srScrapeId = 1L, srContentAsText = "metric 1"),
            ScrapeResults(srAgentId = "test-agent-123", srScrapeId = 2L, srZipped = true, srContentAsZipped = small),
            ScrapeResults(srAgentId = "test-agent-123", srScrapeId = 3L, srZipped = true, srContentAsZipped = large),
          ].forEach { connectionContext.sendScrapeResults(if (dashboard) it.asDashboardScrape() else it) }
          connectionContext.close()
          callProcessScrapeResults(service, connectionContext, nonChunked, chunked)
          if (sent) {
            generateSequence { nonChunked.tryReceive().getOrNull() }.forEach { it.sent(agent) }
            generateSequence { chunked.tryReceive().getOrNull() }.forEach { it.sent(agent) }
          } else {
            nonChunked.cancel()
            chunked.cancel()
          }
        }

        forward(dashboard = true, sent = true)
        forward(dashboard = false, sent = true)
        forward(dashboard = true, sent = false)

        verify(exactly = 1) { agent.countScrapeResult(AgentMetrics.RESULT_NON_GZIPPED) }
        verify(exactly = 1) { agent.countScrapeResult(AgentMetrics.RESULT_GZIPPED) }
        verify(exactly = 1) { agent.countScrapeResult(AgentMetrics.RESULT_CHUNKED) }
        verify(exactly = 3) { agent.countScrapeResult(any()) }
      }
    }

    // A slow link takes a large result a message at a time, and each it takes shows the connection is alive. A
    // keepalive isn't word from the agent, since the proxy evicts one that sends only those.
    "each message of a result should be noted as sent as gRPC takes it, and a keepalive not" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        val agent = service.agent
        registerWithKeepalive(service, mockStub, millis = 50)
        val options = agent.options
        every { options.chunkContentSizeBytes } returns 100
        val noted = AtomicInteger()
        every { agent.markMsgSent() } answers { noted.incrementAndGet() }
        val keepalives = AtomicInteger()
        coEvery { mockStub.writeResponsesToProxy(any(), any()) } coAnswers {
          arg<Flow<ScrapeResponse>>(0).collect()
          EMPTY_INSTANCE
        }
        coEvery { mockStub.writeChunkedResponsesToProxy(any(), any()) } coAnswers {
          arg<Flow<ChunkedScrapeResponse>>(0).collect { if (it.keepalive) keepalives.incrementAndGet() }
          EMPTY_INSTANCE
        }
        val connectionContext = AgentConnectionContext(128)
        connectionContext.sendScrapeResults(
          ScrapeResults(
            srAgentId = "test-agent-123",
            srScrapeId = 1L,
            srZipped = true,
            srContentAsZipped = ByteArray(1000),
          ),
        ).shouldBeTrue()

        coroutineScope {
          launch { service.writeResponsesToProxyUntilDisconnected(agent, connectionContext) }
          eventually(10.seconds) { keepalives.get() shouldBeGreaterThan 2 }
          connectionContext.close()
        }

        // Its header, ten chunks, and summary
        noted.get() shouldBe 12
      }
    }

    // ==================== sendHeartBeat Error Handling Tests ====================

    "sendHeartBeat should return EVICTED when the proxy reports the agent invalid" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.sendHeartBeat(any(), any<Metadata>()) } returns heartBeatResponse {
          valid = false
          reason = "Agent not found"
        }

        // An invalid response means the proxy evicted this agent's context. sendHeartBeat classifies it
        // as EVICTED so startHeartBeat() tears the connection down and reconnects, instead of swallowing
        // it into a zombie state (finding 2).
        service.sendHeartBeat() shouldBe HeartBeatResult.EVICTED
      }
    }

    // December 16 #28: the agentId is the proxy's text, so the WARN naming it shows it escaped and can't forge a line.
    "a heartbeat the proxy refuses should log the agentId escaped" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        every { service.agent.agentId } returns "7\n2026-12-16 INFO forged"
        coEvery { mockStub.sendHeartBeat(any(), any<Metadata>()) } returns heartBeatResponse { valid = false }

        val events =
          captureLogs<AgentGrpcService>(Level.WARN) { service.sendHeartBeat() shouldBe HeartBeatResult.EVICTED }

        events.single { it.level == Level.WARN }.formattedMessage shouldBe
          """Heartbeat: agentId 7\n2026-12-16 INFO forged not found on proxy"""
      }
    }

    "sendHeartBeat should return SUCCESS when the proxy validates the heartbeat" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.sendHeartBeat(any(), any<Metadata>()) } returns heartBeatResponse { valid = true }

        service.sendHeartBeat() shouldBe HeartBeatResult.SUCCESS
      }
    }

    // The heartbeat deadline is passed in rather than inherited from the unary deadline, so a half-open
    // connection is detected within a few heartbeat intervals instead of three 30s unary deadlines.
    "sendHeartBeat should apply the deadline it is given" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        val deadlineStub = mockk<ProxyServiceGrpcKt.ProxyServiceCoroutineStub>(relaxed = true)
        every { mockStub.withDeadlineAfter(5L, SECONDS) } returns deadlineStub
        coEvery { deadlineStub.sendHeartBeat(any(), any<Metadata>()) } returns heartBeatResponse { valid = true }

        service.sendHeartBeat(deadlineSecs = 5L) shouldBe HeartBeatResult.SUCCESS

        verify { mockStub.withDeadlineAfter(5L, SECONDS) }
      }
    }

    "sendHeartBeat should return TRANSIENT_FAILURE on an RPC exception without throwing" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.sendHeartBeat(any(), any<Metadata>()) } throws RuntimeException("Network error")

        // A transient RPC failure is classified (not thrown) so the caller can tolerate a bounded number
        // of consecutive failures before forcing a reconnect (finding 2).
        service.sendHeartBeat() shouldBe HeartBeatResult.TRANSIENT_FAILURE
      }
    }

    // An exception with no message was logged "Heartbeat failure: IOException - ", its separator dangling.
    "a failed heartbeat should be logged with its exception's message escaped, or its class alone without one" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.sendHeartBeat(any(), any<Metadata>()) } throws
          java.io.IOException("reset\r\nFORGED") andThenThrows java.io.IOException()

        val events = captureLogs<AgentGrpcService>(Level.WARN) { repeat(2) { service.sendHeartBeat() } }

        events.map { it.formattedMessage } shouldBe
          ["""Heartbeat failure: IOException - reset\r\nFORGED""", "Heartbeat failure: IOException"]
      }
    }

    // A heartbeat's JVM Error read as a transient failure, so an agent out of heap reconnected rather than stop
    // (November #7).
    "sendHeartBeat should rethrow a JVM Error rather than report a transient failure" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.sendHeartBeat(any(), any()) } throws OutOfMemoryError("test")

        shouldThrow<OutOfMemoryError> { service.sendHeartBeat() }
      }
    }

    // A response stream's JVM Error, where the large allocations are, ended only the connection, and the agent
    // reconnected (November #7).
    "a JVM Error in a response stream should propagate, and still end the connection's streams" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.writeResponsesToProxy(any(), any()) } throws OutOfMemoryError("test")
        coEvery { mockStub.writeChunkedResponsesToProxy(any(), any()) } coAnswers {
          arg<Flow<ChunkedScrapeResponse>>(0).collect()
          EMPTY_INSTANCE
        }
        val connectionContext = AgentConnectionContext(128)

        shouldThrow<OutOfMemoryError> {
          withTimeout(10.seconds) { service.writeResponsesToProxyUntilDisconnected(service.agent, connectionContext) }
        }
        connectionContext.connected.shouldBeFalse()
      }
    }

    // The Error cancels the connection's tasks, and a producer cancelled before it had run never reached the finally
    // block that ends the connection: on a busy machine, the spec above found it still open. Cancelled before any task
    // runs, the producer never does.
    "a connection whose tasks are cancelled before the producer runs should still end, dropping its queued results" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, _ ->
        val agent = service.agent.countsDroppedResults()
        val connectionContext = countingConnectionContext(agent).withResults(2)

        coroutineScope {
          launch {
            cancel()
            service.writeResponsesToProxyUntilDisconnected(agent, connectionContext)
          }
        }

        connectionContext.connected.shouldBeFalse()
        verify(exactly = 2) { agent.countScrapeResult(AgentMetrics.RESULT_DROPPED) }
      }
    }

    "registerAgent should throw on empty agentId" {
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        every { service.agent.agentId } returns ""

        shouldThrow<IllegalArgumentException> { service.registerAgent(CountDownLatch(1)) }
      }
    }

    // ==================== Empty-argument guards ====================
    // registerAgent has this test above; every other agentId-bearing RPC carries the same require() and
    // must fail the same way, before a request is ever built for the stub.

    val target = "http://target:9100/metrics"
    val emptyArgGuards: List<Triple<String, Boolean, suspend AgentGrpcService.() -> Unit>> =
      [
        Triple("pathMapSize on an empty agentId", true) { pathMapSize() },
        Triple("registerPathOnProxy on an empty agentId", true) {
          registerPathOnProxy("metrics", "{}", target, "STATIC")
        },
        Triple("registerPathOnProxy on an empty path", false) { registerPathOnProxy("", "{}", target, "STATIC") },
        Triple("registerPathOnProxy on a blank path", false) {
          registerPathOnProxy("   ", "{}", target, "STATIC")
        },
        Triple("unregisterPathOnProxy on an empty agentId", true) { unregisterPathOnProxy("metrics") },
        Triple("unregisterPathOnProxy on an empty path", false) { unregisterPathOnProxy("") },
        Triple("unregisterPathOnProxy on a blank path", false) { unregisterPathOnProxy("   ") },
        Triple("readRequestsFromProxy on an empty agentId", true) {
          readRequestsFromProxy(mockk(relaxed = true), AgentConnectionContext(128))
        },
      ]

    emptyArgGuards.forEach { (name, blankAgentId, invocation) ->
      "$name should throw IllegalArgumentException" {
        withService("localhost:$PROXY_AGENT_PORT") { service ->
          if (blankAgentId) every { service.agent.agentId } returns ""
          shouldThrow<IllegalArgumentException> { service.invocation() }
        }
      }
    }

    // ==================== Path RPC responses ====================

    "registerPathOnProxy should send the path's target and source and mark a message sent" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.registerPath(any(), any<Metadata>()) } returns registerPathResponse { valid = true }

        val response = service.registerPathOnProxy("metrics", "{}", "http://target:9100/metrics", "DISCOVERED")

        response.valid.shouldBeTrue()
        // The target and its origin exist nowhere on the proxy except via this request.
        coVerify {
          mockStub.registerPath(
            match {
              it.agentId == "test-agent-123" &&
                it.path == "metrics" &&
                it.labels == "{}" &&
                it.targetUrl == "http://target:9100/metrics" &&
                it.pathSource == "DISCOVERED"
            },
            any<Metadata>(),
          )
        }
        verify { service.agent.markMsgSent() }
      }
    }

    // The target URL is shown on the proxy's dashboard and /debug page, so credentials in it must not leave
    // the agent.
    "registerPathOnProxy should send the target URL with credentials redacted" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.registerPath(any(), any<Metadata>()) } returns registerPathResponse { valid = true }

        service.registerPathOnProxy("metrics", "{}", "http://admin:hunter2@target:9100/metrics?token=s3cr3t", "STATIC")

        coVerify {
          mockStub.registerPath(
            match { it.targetUrl == "http://***@target:9100/metrics?token=***" },
            any<Metadata>(),
          )
        }
      }
    }

    "registerPathOnProxy should throw RequestFailureException on invalid response" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.registerPath(any(), any<Metadata>()) } returns registerPathResponse {
          valid = false
          reason = "not authorized to register path /metrics"
        }

        val exception =
          shouldThrow<RequestFailureException> {
            service.registerPathOnProxy("metrics", "{}", "http://target:9100/metrics", "STATIC")
          }
        exception.message shouldContain "registerPathOnProxy()"
        exception.message shouldContain "not authorized"
        // A proxy predating the field sends no cause.
        exception.rejectionCause shouldBe PathRejectionCause.REJECTION_CAUSE_UNSPECIFIED
      }
    }

    "registerPathOnProxy should carry the response's rejection cause on the RequestFailureException" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.registerPath(any(), any<Metadata>()) } returns registerPathResponse {
          valid = false
          reason = "Path /metrics is served by identity 'team_a'"
          rejectionCause = PathRejectionCause.HELD_BY_ANOTHER_IDENTITY
        }

        shouldThrow<RequestFailureException> {
          service.registerPathOnProxy("metrics", "{}", "http://target:9100/metrics", "STATIC")
        }.rejectionCause shouldBe PathRejectionCause.HELD_BY_ANOTHER_IDENTITY
      }
    }

    "unregisterPathOnProxy should send the path and mark a message sent" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.unregisterPath(any(), any<Metadata>()) } returns unregisterPathResponse { valid = true }

        val response = service.unregisterPathOnProxy("metrics")

        response.valid.shouldBeTrue()
        coVerify {
          mockStub.unregisterPath(match { it.agentId == "test-agent-123" && it.path == "metrics" }, any<Metadata>())
        }
        verify { service.agent.markMsgSent() }
      }
    }

    "unregisterPathOnProxy should throw RequestFailureException on invalid response" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.unregisterPath(any(), any<Metadata>()) } returns unregisterPathResponse {
          valid = false
          reason = "Invalid agentId: test-agent-123 (unregisterPath)"
        }

        val exception = shouldThrow<RequestFailureException> { service.unregisterPathOnProxy("metrics") }
        exception.message shouldContain "unregisterPathOnProxy()"
        exception.message shouldContain "Invalid agentId"
        // The round trip still happened, so the heartbeat clock was still bumped.
        verify { service.agent.markMsgSent() }
      }
    }

    // ==================== connectAgent Error propagation ====================

    "connectAgent should rethrow a JVM Error rather than report a failed connection" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws StackOverflowError("simulated")

        // handleConnectionFailure() has the matching test (Bug #8). Here the Error must not collapse into a
        // routine "could not connect" false, or the run loop would keep retrying on a corrupted JVM.
        shouldThrow<StackOverflowError> { service.connectAgent() }
      }
    }

    // ==================== Backlog and drop accounting ====================

    "readRequestsFromProxy should roll back the backlog increment when the connection context is closed" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        every { mockStub.readRequestsFromProxy(any(), any()) } returns
          flowOf(
            scrapeRequest {
              agentId = "test-agent-123"
              scrapeId = 1L
              path = "/metrics"
            },
          )

        // Closed before the request arrives, as when the connection drops between the proxy sending a
        // request and the agent queueing it.
        val connectionContext = AgentConnectionContext(128).apply { close() }

        shouldThrow<ClosedSendChannelException> {
          service.readRequestsFromProxy(mockk(relaxed = true), connectionContext)
        }
        // The increment for the undeliverable request is reversed, so the gauge does not drift upward.
        verify(exactly = 1) { service.agent.decrementBacklog(1) }
      }
    }

    // The connection is over, which isn't the producer's own failure: it returns, where the exception it threw logged
    // an ERROR with a stack trace (November #6).
    "processScrapeResults should count a result as dropped, and return, when the response channel has closed" {
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        val connectionContext = AgentConnectionContext(128)
        // A sibling writer's closeAll() has already closed the response channels.
        val nonChunkedChannel = AgentGrpcService.outgoingChannel<ScrapeResponse>(service.agent).apply { close() }
        val chunkedChannel = AgentGrpcService.outgoingChannel<ChunkedScrapeResponse>(service.agent)

        connectionContext.sendScrapeResults(
          ScrapeResults(
            srAgentId = "test-agent-123",
            srScrapeId = 42L,
            srValidResponse = true,
            srStatusCode = 200,
            srContentType = "text/plain",
            srZipped = false,
            srContentAsText = "metric_name 1.0",
          ),
        )
        connectionContext.close()

        callProcessScrapeResults(service, connectionContext, nonChunkedChannel, chunkedChannel)

        // The only count is the "dropped" one, which the channel makes of the message it couldn't take.
        verify(exactly = 1) { service.agent.countScrapeResult(any()) }
        verify(exactly = 1) { service.agent.countScrapeResult(AgentMetrics.RESULT_DROPPED) }
      }
    }

    // ==================== Keepalive channel options ====================

    // An idle connection through a NAT or a load balancer is dropped without the keepalives these set. A real builder
    // keeps them where nothing reads them, so the block resetGrpcStubs gives GrpcDsl.channel is applied to a mock one
    // too.
    "keepalive options should be applied when the channel is built, and none left at -1" {
      val builder = keepaliveCalls(keepAliveTimeSecs = 30L, keepAliveTimeoutSecs = 10L, keepAliveWithoutCalls = true)
      verify { builder.keepAliveTime(30L, SECONDS) }
      verify { builder.keepAliveTimeout(10L, SECONDS) }
      verify { builder.keepAliveWithoutCalls(true) }

      val unset = keepaliveCalls(keepAliveTimeSecs = -1L, keepAliveTimeoutSecs = -1L, keepAliveWithoutCalls = false)
      verify(exactly = 0) { unset.keepAliveTime(any(), any()) }
      verify(exactly = 0) { unset.keepAliveTimeout(any(), any()) }
      verify(exactly = 0) { unset.keepAliveWithoutCalls(any()) }
    }

    // ==================== Agent token ====================

    // The token goes on every call whether or not the transport filter is disabled, as it is behind an L7 reverse
    // proxy such as nginx, which strips the transport's attributes: installed only with the agent ID's interceptor, in
    // the filter's mode, it would be left off every call there, and the proxy would refuse the agent for good.
    "the agent's token should reach the proxy whether or not the transport filter is disabled, and none without one" {
      tokenSent(transportFilterDisabled = true, token = "t") shouldBe "t"
      tokenSent(transportFilterDisabled = false, token = "t") shouldBe "t"
      tokenSent(transportFilterDisabled = true, token = "").shouldBeNull()
    }

    // ==================== Bug #6: grpcStarted should only be true after channel is initialized ====================

    // Bug #6: Before the fix, resetGrpcStubs() set grpcStarted=true (via an else branch)
    // BEFORE the channel was assigned. If channel() threw on the first call,
    // grpcStarted was true but channel was an uninitialized lateinit var.
    // The next call to resetGrpcStubs() would enter shutDownLocked() (because
    // grpcStarted was true) and crash with UninitializedPropertyAccessException
    // when accessing channel.shutdownNow().
    //
    // The fix moves grpcStarted=true to AFTER channel is successfully assigned.
    //
    // The cases below check the state only after a construction that succeeded, so they don't guard that order: the
    // first channel is built in the constructor, whose throw leaves no instance to call again, and on a reconnect
    // grpcStarted is already true, so with the flag set first no caller can reach the uninitialized channel.

    "Bug #6: after construction channel and grpcStub should be initialized" {
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        // channel is accessible (no UninitializedPropertyAccessException)
        service.channel.isTerminated.shouldBeFalse()

        // grpcStub is accessible
        service.grpcStub.toString().shouldNotBeEmpty()

        // shutDown accesses channel via shutDownLocked — should succeed
        service.shutDown()
        service.channel.isTerminated.shouldBeTrue()
      }
    }

    "Bug #6: resetGrpcStubs should recover after shutDown" {
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        // Shut down the service
        service.shutDown()
        service.channel.isTerminated.shouldBeTrue()

        // resetGrpcStubs should create a new channel and restore the service
        service.resetGrpcStubs()

        service.channel.isTerminated.shouldBeFalse()
        service.grpcStub.toString().shouldNotBeEmpty()
      }
    }

    // A reconnect whose channel can't be built throws to the run loop, which tries again: the failed build must leave
    // nothing the next one trips over, so it builds a channel that reaches the proxy.
    "a reconnect after one whose channel couldn't be built should build a working channel" {
      val serverName = "channel-rebuild-${System.nanoTime()}"
      val proxy = InProcessProxy(serverName).server.start()
      try {
        withService("localhost:$PROXY_AGENT_PORT", inProcessServerName = serverName) { service ->
          mockkObject(GrpcDsl) {
            every { GrpcDsl.channel(any(), any(), any(), any(), any(), any(), any(), any()) } throws
              IllegalStateException("simulated channel build failure") andThenAnswer { callOriginal() }
            shouldThrow<IllegalStateException> { service.resetGrpcStubs() }
            service.resetGrpcStubs()
          }

          service.connectAgent().shouldBeTrue()
        }
      } finally {
        proxy.shutdownNow().awaitTermination()
      }
    }

    // ==================== Bug #6 (channel close): Producer-side close is sufficient ====================

    // Bug #6 (channel close): an outer finally in writeResponsesToProxyUntilDisconnected closed both channels after the
    // producer had closed them, which obscured which code path owned the close. The producer owns it: as it ends,
    // however it ends, its runStreamTask's closeAll() and its endConnection() close the channels, which ends the
    // writers' flows, and a writer's runStreamTask closes them when its stream fails. The outer finally there now
    // runs only once every task has stopped. The case below runs writeResponsesToProxyUntilDisconnected itself, with
    // writers that read their flows to the end, as gRPC's do, so it ends only if the producer's close ends those
    // flows: a writer that returned at once would close the channels itself, in its own runStreamTask, whatever the
    // producer did.

    "Bug #6 (channel close): writeResponsesToProxyUntilDisconnected should complete with closed connectionContext" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        val agent = service.agent
        // Each writer reads its flow until it ends, which only a close of its channel does.
        coEvery { mockStub.writeResponsesToProxy(any(), any()) } coAnswers {
          arg<Flow<ScrapeResponse>>(0).collect()
          EMPTY_INSTANCE
        }
        coEvery { mockStub.writeChunkedResponsesToProxy(any(), any()) } coAnswers {
          arg<Flow<ChunkedScrapeResponse>>(0).collect()
          EMPTY_INSTANCE
        }

        val connectionContext = AgentConnectionContext(128)
        // Closed at once, so processScrapeResults ends at once, and the producer's close is what ends the writers'
        // flows.
        connectionContext.close()

        // Times out when the producer ends without closing the channels, which leaves both writers reading.
        withTimeout(10.seconds) { service.writeResponsesToProxyUntilDisconnected(agent, connectionContext) }

        // Verify the streaming calls were invoked (consumers received the flows)
        coVerify { mockStub.writeResponsesToProxy(any(), any()) }
        coVerify { mockStub.writeChunkedResponsesToProxy(any(), any()) }
      }
    }

    "writeResponsesToProxyUntilDisconnected should close streams when a writer fails" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        val agent = service.agent
        coEvery { mockStub.writeResponsesToProxy(any(), any()) } throws IllegalStateException("boom")
        coEvery { mockStub.writeChunkedResponsesToProxy(any(), any()) } answers {
          runBlocking {
            arg<kotlinx.coroutines.flow.Flow<ChunkedScrapeResponse>>(0).collect()
          }
          EMPTY_INSTANCE
        }

        val connectionContext = AgentConnectionContext(128)

        shouldNotThrow<Throwable> {
          coroutineScope {
            val job = launch { service.writeResponsesToProxyUntilDisconnected(agent, connectionContext) }
            withTimeout(5.seconds) {
              while (connectionContext.connected) {
                delay(10.milliseconds)
              }
            }
            job.cancel()
            job.join()
          }
        }
      }
    }

    "Bug #6: grpcStarted should be true, with the channel initialized, after construction" {
      // Verify the invariant: grpcStarted=true implies channel is initialized.
      // We use reflection to read the grpcStarted delegate and verify
      // it was set correctly after construction.
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        // Read grpcStarted via the delegate field
        val delegateField = service.javaClass.getDeclaredField($$"grpcStarted$delegate")
        delegateField.isAccessible = true
        val delegate = delegateField.get(service)

        // The delegate wraps a java.util.concurrent.atomic.AtomicBoolean in a field named "atomicVal"
        // (the AtomicDelegates library uses the Java type), so this interop cast stays on the Java atomic
        // and keeps .get() even though the rest of the file now uses kotlin.concurrent.atomics.
        val atomicValField = delegate.javaClass.getDeclaredField("atomicVal")
        atomicValField.isAccessible = true
        val atomicBool = atomicValField.get(delegate) as java.util.concurrent.atomic.AtomicBoolean

        // After successful construction, grpcStarted should be true
        atomicBool.get().shouldBeTrue()

        // And channel should be initialized
        service.channel.isTerminated.shouldBeFalse()
      }
    }

    // ==================== registerAgent Request Contents ====================

    // The proxy stores this on AgentContext and publishes it as the reserved `hostName`
    // service-discovery label, documented as "hostnames of agents serving this path" -- and its own
    // tests (AgentContextTest, ProxyTest) are written against that meaning. Sending agentHostName
    // instead would report the PROXY endpoint: identical across every target, and with failover it
    // would change on rotation, altering Prometheus target identity and churning the series.
    "registerAgent should report the agent's own host, not the proxy endpoint" {
      val agent = createMockAgent("proxy-endpoint-host:$PROXY_AGENT_PORT")
      val service = AgentGrpcService(agent, agent.options, "test-server")

      try {
        val mockStub = mockk<ProxyServiceGrpcKt.ProxyServiceCoroutineStub>()
        val request = slot<RegisterAgentRequest>()
        coEvery { mockStub.registerAgent(capture(request), any()) } returns registerAgentResponse { valid = true }

        service.grpcStub = mockStub
        // Bypass withDeadlineAfter so unaryStub() hands back the mock itself.
        service.unaryDeadlineSecs = 0

        service.registerAgent(CountDownLatch(1))

        request.captured.hostName shouldBe hostInfo.hostName
        request.captured.hostName shouldNotBe "proxy-endpoint-host"
        request.captured.hostName shouldNotBe service.agentHostName
      } finally {
        service.shutDown()
      }
    }

    // ==================== Activity Feed ====================

    // The feed records what the log says at WARN or INFO: a connect, and a failure when it is new or changes, not
    // each repeat of one, which would fill the feed through a long outage.
    "connectAgent should record a connect, and a failure only when it is new or changes" {
      val log = AgentActivityLog(capacity = 20)
      withStubbedService("localhost:$PROXY_AGENT_PORT", activityLog = log) { service, mockStub ->
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws
          StatusException(Status.UNAVAILABLE.withDescription("proxy down"))
        repeat(3) { service.connectAgent().shouldBeFalse() }
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws
          StatusException(Status.UNAUTHENTICATED.withDescription("bad token"))
        service.connectAgent().shouldBeFalse()
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } returns EMPTY_INSTANCE
        service.connectAgent().shouldBeTrue()
      }

      log.snapshot().entries.map { it.kind to it.detail }.apply {
        this shouldBe
          [
            AgentActivityKind.CONNECTED to "localhost:$PROXY_AGENT_PORT",
            AgentActivityKind.CONNECT_FAILED to
              "localhost:$PROXY_AGENT_PORT: StatusException: UNAUTHENTICATED: bad token",
            AgentActivityKind.CONNECT_FAILED to
              "localhost:$PROXY_AGENT_PORT: StatusException: UNAVAILABLE: proxy down",
          ]
      }
    }

    // nginx answering with a 504 gives a status whose description carries its whole HTML error page: the feed and the
    // Connection view show its first line, and the log has the rest.
    "a connect failure should be shown as the first line of its status" {
      val log = AgentActivityLog(capacity = 20)
      withStubbedService("localhost:$PROXY_AGENT_PORT", activityLog = log) { service, mockStub ->
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws
          StatusException(
            Status.UNAVAILABLE.withDescription(
              "HTTP status code 504\ninvalid content-type: text/html\n<html>\r\n<title>504 Gateway Time-out</title>",
            ),
          )
        service.connectAgent().shouldBeFalse()

        service.connectFailuresByEndpoint.values.single().message shouldBe
          "StatusException: UNAVAILABLE: HTTP status code 504"
      }

      log.snapshot().entries.single().detail shouldBe
        "localhost:$PROXY_AGENT_PORT: StatusException: UNAVAILABLE: HTTP status code 504"
    }

    // gRPC calls any connection it can't open an "io exception", with why in its cause: the log line, the Connection
    // view, and the feed said that alone of a proxy that was down and of a certificate the agent won't trust.
    "a failed connect should be named by its last cause, and logged with the whole chain" {
      val log = AgentActivityLog(capacity = 20)
      val why = "CertificateException: No subject alternative DNS name matching localhost found."
      withStubbedService("localhost:$PROXY_AGENT_PORT", activityLog = log) { service, mockStub ->
        val handshake =
          SSLHandshakeException("General OpenSslEngine problem")
            .initCause(CertificateException("No subject alternative DNS name matching localhost found."))
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws
          StatusException(Status.UNAVAILABLE.withDescription("io exception").withCause(handshake))

        val warning =
          captureLogs<AgentGrpcService>(Level.WARN) { service.connectAgent().shouldBeFalse() }.single()

        warning.formattedMessage shouldBe
          "Cannot connect to proxy at localhost:$PROXY_AGENT_PORT using plaintext - $why"
        warning.throwableProxy.message shouldBe "UNAVAILABLE: io exception"
        service.connectFailuresByEndpoint.values.single().message shouldBe why
      }

      log.snapshot().entries.single().detail shouldBe "localhost:$PROXY_AGENT_PORT: $why"
    }

    // A failure the endpoint still holds from before is news again once the agent has connected elsewhere since: after
    // a failback to a primary that is still down, the feed says why it failed this time.
    "a failure should be recorded again after a connect elsewhere, though its endpoint never connected" {
      val log = AgentActivityLog(capacity = 20)
      withStubbedService("first:$PROXY_AGENT_PORT,second:$PROXY_HTTP_PORT", activityLog = log) { service, mockStub ->
        val down = StatusException(Status.UNAVAILABLE.withDescription("proxy down"))
        every { service.agent.proxyHost } returns "first:$PROXY_AGENT_PORT"
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws down
        service.connectAgent().shouldBeFalse()
        every { service.agent.proxyHost } returns "second:$PROXY_HTTP_PORT"
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } returns EMPTY_INSTANCE
        service.connectAgent().shouldBeTrue()
        service.registrationSucceeded()
        every { service.agent.proxyHost } returns "first:$PROXY_AGENT_PORT"
        coEvery { mockStub.connectAgent(any(), any<Metadata>()) } throws down
        repeat(2) { service.connectAgent().shouldBeFalse() }
      }

      log.snapshot().entries.map { it.kind } shouldBe
        [AgentActivityKind.CONNECT_FAILED, AgentActivityKind.CONNECTED, AgentActivityKind.CONNECT_FAILED]
    }

    // A proxy that takes the connect call and then refuses the agent, as Agent.registerAndServe reports it: the
    // agent is failing, with the proxy's reason, on its dashboard, until a registration succeeds, which counts as the
    // connect.
    "a refused registration should be kept as the endpoint's failure until a registration succeeds" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, _ ->
        service.connectAgent().shouldBeTrue()
        service.registrationFailed(
          "registerAgent",
          RequestFailureException.fromProxy("registerAgent", "Invalid agentId: agent-1 (registerAgent)"),
          null,
        )

        service.lastConnectFailed.shouldBeTrue()
        service.connects shouldBe 0
        service.connectFailuresByEndpoint.values.single().message shouldContain "Invalid agentId"

        service.connectAgent().shouldBeTrue()
        service.registrationSucceeded()

        service.lastConnectFailed.shouldBeFalse()
        service.connects shouldBe 1
        service.connectFailuresByEndpoint.keys.shouldBeEmpty()
      }
    }

    // Each attempt the proxy refuses again connects, and its refusal names the agent ID that connect gave it: the feed
    // keeps the first attempt's lines and those of one that fails for another reason, and drops the rest, held until
    // then, so a proxy that keeps refusing the agent is not three lines every reconnectPauseSecs.
    "a refused registration should be in the feed with its attempt's lines when it's news, and drop them when not" {
      val log = AgentActivityLog(capacity = 20)
      withStubbedService("localhost:$PROXY_AGENT_PORT", activityLog = log) { service, _ ->
        suspend fun refusedAttempt(
          step: String,
          e: Throwable,
        ) {
          val attempt = log.holdAttempt()
          service.connectAgent().shouldBeTrue()
          service.registrationFailed(step, e, attempt)
        }
        (1..3).forEach { i ->
          refusedAttempt(
            "registerAgent",
            RequestFailureException.fromProxy("registerAgent", "Invalid agentId: agent-$i (registerAgent)"),
          )
        }
        repeat(2) { refusedAttempt("registerPaths", RequestFailureException("Proxy rejected all 1 static paths")) }
        val attempt = log.holdAttempt()
        service.connectAgent().shouldBeTrue()
        service.registrationSucceeded()
        attempt.release()
      }

      log.snapshot().entries.map { it.kind to it.detail } shouldBe
        [
          AgentActivityKind.CONNECTED to "localhost:$PROXY_AGENT_PORT",
          AgentActivityKind.CONNECT_FAILED to
            "localhost:$PROXY_AGENT_PORT: RequestFailureException: Proxy rejected all 1 static paths",
          AgentActivityKind.CONNECTED to "localhost:$PROXY_AGENT_PORT",
          AgentActivityKind.CONNECT_FAILED to
            "localhost:$PROXY_AGENT_PORT: RequestFailureException: registerAgent() - Invalid agentId: agent-1 " +
            "(registerAgent)",
          AgentActivityKind.CONNECTED to "localhost:$PROXY_AGENT_PORT",
        ]
    }

    // The proxy's refusal is its answer, not a fault: one WARN, without a stack trace, and the repeats at DEBUG, as a
    // connect call's failure is logged. Each attempt logged a WARN.
    "a refused registration that repeats should log one WARN, without its stack trace, and the rest at DEBUG" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, _ ->
        val events =
          captureLogs<AgentGrpcService>(Level.DEBUG) {
            (1..3).forEach { i ->
              service.connectAgent().shouldBeTrue()
              service.registrationFailed(
                "registerAgent",
                RequestFailureException.fromProxy("registerAgent", "Invalid agentId: agent-$i (registerAgent)"),
                null,
              )
            }
          }

        events.single { it.level == Level.WARN }.apply {
          formattedMessage shouldContain "Invalid agentId: agent-1"
          throwableProxy.shouldBeNull()
        }
        events.count { it.level == Level.DEBUG && "Cannot connect to proxy" in it.formattedMessage } shouldBe 2
      }
    }

    // The stop fails a registration's calls as it does a connect's, so their failure isn't the proxy's: kept as the
    // endpoint's failure, it was a WARN blaming the proxy, and a line in the stopping dashboard's feed.
    "a registration the agent's stop cuts short should log no WARN, and be kept as no failed connect" {
      val log = AgentActivityLog(capacity = 20)
      withStubbedService("localhost:$PROXY_AGENT_PORT", activityLog = log) { service, _ ->
        every { service.agent.isRunning } returns false

        captureLogs<AgentGrpcService>(Level.WARN) {
          service.registrationFailed("registerAgent", StatusException(Status.UNAVAILABLE), null)
        }.shouldBeEmpty()
        service.lastConnectFailed.shouldBeFalse()
        service.connectFailuresByEndpoint.keys.shouldBeEmpty()
      }
      log.snapshot().entries.shouldBeEmpty()
    }

    // Leaving the primary is the news; cycling on through the backups during the same outage is not.
    "failing over from the primary, and back to it, should be recorded, and cycling through the backups not" {
      val log = AgentActivityLog(capacity = 20)
      withService("first:$PROXY_AGENT_PORT,second:$PROXY_HTTP_PORT,third:$PROXY_ADMIN_PORT", activityLog = log) {
        it.advanceEndpoint()
        it.advanceEndpoint()
        it.resetEndpoint()
        it.resetEndpoint()
      }

      log.snapshot().entries.map { it.kind to it.detail } shouldBe
        [
          AgentActivityKind.FAILED_BACK to "to first:$PROXY_AGENT_PORT",
          AgentActivityKind.FAILED_OVER to "from first:$PROXY_AGENT_PORT to second:$PROXY_HTTP_PORT",
        ]
    }

    // ==================== Failover Endpoint Rotation ====================

    // The whole feature must be inert for a single-endpoint agent -- i.e. every deployment that existed
    // before failover. advanceEndpoint() returns false, which is what tells EndpointFailover.beforeAttempt not to
    // rebuild the channel for a new endpoint, so the retry path stays byte-for-byte what it was.
    "a single endpoint should report no failover and refuse to rotate" {
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        service.failoverEndpointsDesc.shouldBeNull()
        service.advanceEndpoint().shouldBeFalse()
        service.currentEndpoint shouldBe HostPort("localhost", PROXY_AGENT_PORT)

        // Failback on a single endpoint is a no-op rather than an error.
        service.resetEndpoint()
        service.currentEndpoint shouldBe HostPort("localhost", PROXY_AGENT_PORT)
      }
    }

    "a comma-separated list should select the first endpoint and report failover available" {
      withService("first:$PROXY_AGENT_PORT,second:$PROXY_HTTP_PORT") { service ->
        service.currentEndpoint shouldBe HostPort("first", PROXY_AGENT_PORT)
        service.failoverEndpointsDesc shouldBe "first:$PROXY_AGENT_PORT, second:$PROXY_HTTP_PORT"
      }
    }

    "advanceEndpoint should move to the next endpoint and wrap around" {
      withService("first:$PROXY_AGENT_PORT,second:$PROXY_HTTP_PORT") { service ->
        service.advanceEndpoint().shouldBeTrue()
        service.currentEndpoint shouldBe HostPort("second", PROXY_HTTP_PORT)

        service.advanceEndpoint().shouldBeTrue()
        service.currentEndpoint shouldBe HostPort("first", PROXY_AGENT_PORT)
      }
    }

    // resetEndpoint is the entire failback mechanism: without it the agent would stay on whichever
    // endpoint answered last and never re-probe a recovered primary.
    "resetEndpoint should return to the primary" {
      withService("first:$PROXY_AGENT_PORT,second:$PROXY_HTTP_PORT") { service ->
        service.advanceEndpoint().shouldBeTrue()
        service.currentEndpoint shouldBe HostPort("second", PROXY_HTTP_PORT)

        service.resetEndpoint()
        service.currentEndpoint shouldBe HostPort("first", PROXY_AGENT_PORT)
      }
    }

    // Rotation must never resurrect a channel after a requested stop. advanceEndpoint moves the cursor,
    // but only resetGrpcStubs builds channels, and its shutDownRequested latch has to keep winning --
    // bypassing it would reinstate the run-loop deadlock that latch was added to fix.
    "rotation after a permanent shutdown must not build another channel" {
      withService("first:$PROXY_AGENT_PORT,second:$PROXY_HTTP_PORT") { service ->
        val originalChannel = service.channel

        service.shutDownChannelPermanently()
        originalChannel.isShutdown.shouldBeTrue()

        service.advanceEndpoint().shouldBeTrue()
        service.resetGrpcStubs()

        // Same terminated channel: no new one was created for the rotated-to endpoint.
        (service.channel === originalChannel).shouldBeTrue()
        service.channel.isShutdown.shouldBeTrue()
      }
    }
    // Agent.stop() shuts the channel down on its caller's thread (Agent.triggerShutdown), where the wait for the
    // channel to terminate threw an interrupted caller's InterruptedException, clearing its flag (December 16 #26).
    "shutDownChannelPermanently should wait for the channel through an interrupt, and keep it" {
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        var failure: Throwable? = null
        var keptInterrupt = false

        thread {
          Thread.currentThread().interrupt()
          failure = runCatching { service.shutDownChannelPermanently() }.exceptionOrNull()
          keptInterrupt = Thread.currentThread().isInterrupted
        }.join()

        failure.shouldBeNull()
        keptInterrupt.shouldBeTrue()
        service.channel.isTerminated.shouldBeTrue()
      }
    }

    // ==================== what the agent counts ====================

    "advanceEndpoint should count each move to the next endpoint, and a single endpoint none" {
      withService("first:$PROXY_AGENT_PORT,second:$PROXY_HTTP_PORT") { service ->
        val counts = CountingAgentMetrics().also { it.installOn(service.agent) }

        repeat(3) { service.advanceEndpoint().shouldBeTrue() }

        counts.endpointAdvances.labelValues(LAUNCH_ID).get() shouldBe 3.0
      }
      withService("localhost:$PROXY_AGENT_PORT") { service ->
        val counts = CountingAgentMetrics().also { it.installOn(service.agent) }

        service.advanceEndpoint().shouldBeFalse()

        counts.endpointAdvances.collect().dataPoints.size shouldBe 0
      }
    }

    "each heartbeat sent should count by its outcome" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        val counts = CountingAgentMetrics().also { it.installOn(service.agent) }
        coEvery { mockStub.sendHeartBeat(any(), any<Metadata>()) } returnsMany
          [heartBeatResponse { valid = true }, heartBeatResponse { valid = false }]

        service.sendHeartBeat()
        service.sendHeartBeat()
        coEvery { mockStub.sendHeartBeat(any(), any<Metadata>()) } throws StatusException(Status.UNAVAILABLE)
        service.sendHeartBeat()

        HeartBeatResult.entries.associateWith {
          counts.heartbeats.labelValues(LAUNCH_ID, it.metricLabel).get()
        } shouldBe
          mapOf(
            HeartBeatResult.SUCCESS to 1.0,
            HeartBeatResult.EVICTED to 1.0,
            HeartBeatResult.TRANSIENT_FAILURE to 1.0,
          )
      }
    }

    // Guava sets STOPPING before triggerShutdown() fails every call in flight, so a heartbeat the stop catches fails
    // through no fault of the proxy's: it was a WARN with a stack trace, and a failed heartbeat (December 16 #27).
    "a heartbeat the agent's stop cuts short should log no WARN, and not count" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        val counts = CountingAgentMetrics().also { it.installOn(service.agent) }
        every { service.agent.isRunning } returns false
        coEvery { mockStub.sendHeartBeat(any(), any<Metadata>()) } throws
          StatusException(Status.UNAVAILABLE.withDescription("Channel shutdownNow invoked"))

        val events =
          captureLogs<AgentGrpcService>(Level.DEBUG) {
            service.sendHeartBeat() shouldBe HeartBeatResult.TRANSIENT_FAILURE
          }

        events.filter { it.level.isGreaterOrEqual(Level.WARN) }.map { it.formattedMessage }.shouldBeEmpty()
        events.count { it.level == Level.DEBUG && "cut short" in it.formattedMessage } shouldBe 1
        counts.heartbeats.collect().dataPoints.size shouldBe 0
      }
    }

    // A heartbeat with no agentId isn't sent, so it isn't one.
    "a heartbeat skipped for an empty agentId should not count" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, _ ->
        val counts = CountingAgentMetrics().also { it.installOn(service.agent) }
        every { service.agent.agentId } returns ""

        service.sendHeartBeat() shouldBe HeartBeatResult.SUCCESS

        counts.heartbeats.collect().dataPoints.size shouldBe 0
      }
    }

    "a scrape request should record how long it waited to start, unless a dashboard asked for it" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        val counts = CountingAgentMetrics().also { it.installOn(service.agent) }
        every { mockStub.readRequestsFromProxy(any(), any()) } returns
          flowOf(
            scrapeRequest { scrapeId = 1L },
            scrapeRequest {
              scrapeId = 2L
              dashboardScrape = true
            },
          )
        val connectionContext = AgentConnectionContext(128)

        service.readRequestsFromProxy(mockk(relaxed = true), connectionContext)
        counts.queueWaitCount shouldBe 0L

        val actions = connectionContext.scrapeRequestActions()
        repeat(2) { actions.tryReceive().getOrThrow().invoke() }

        counts.queueWaitCount shouldBe 1L
      }
    }

    // A result counts as sent once gRPC takes it from its channel; what a failed stream left queued, which gRPC
    // cancels, discarding it, counts as dropped. Counted as it was queued, a result the failure discarded counted as
    // sent, and draining the channels afterward found nothing: the cancel had already emptied the failed stream's.
    "a result should count as sent once a writer takes it, and one a failed writer left queued as dropped" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        val agent = service.agent
        coEvery { mockStub.writeResponsesToProxy(any(), any()) } coAnswers {
          // Takes the first result, then fails, as a stream does when its connection breaks.
          arg<Flow<ScrapeResponse>>(0).first()
          throw StatusException(Status.UNAVAILABLE)
        }
        coEvery { mockStub.writeChunkedResponsesToProxy(any(), any()) } coAnswers {
          arg<Flow<ChunkedScrapeResponse>>(0).collect()
          EMPTY_INSTANCE
        }
        val connectionContext = AgentConnectionContext(128)
        repeat(2) { id ->
          connectionContext.sendScrapeResults(
            ScrapeResults(srAgentId = "test-agent-123", srScrapeId = id.toLong(), srContentAsText = "metric 1"),
          )
        }
        connectionContext.close()

        withTimeout(10.seconds) { service.writeResponsesToProxyUntilDisconnected(agent, connectionContext) }

        verify(exactly = 1) { agent.countScrapeResult(AgentMetrics.RESULT_NON_GZIPPED) }
        verify(exactly = 1) { agent.countScrapeResult(AgentMetrics.RESULT_DROPPED) }
      }
    }

    // What the scrapes finished just before a writer's stream failed, still queued for the producer, counted neither as
    // sent nor as dropped: the producer ended at the first send to the cancelled channel, leaving the rest unread, and
    // agent_scrape_result_count_total fell short of agent_scrape_request_count_total (November #6).
    "results the producer hadn't forwarded when a writer failed should each count as dropped" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        val agent = service.agent.countsDroppedResults()
        coEvery { mockStub.writeResponsesToProxy(any(), any()) } coAnswers {
          arg<Flow<ScrapeResponse>>(0).first()
          throw StatusException(Status.UNAVAILABLE)
        }
        coEvery { mockStub.writeChunkedResponsesToProxy(any(), any()) } coAnswers {
          arg<Flow<ChunkedScrapeResponse>>(0).collect()
          EMPTY_INSTANCE
        }
        val connectionContext = countingConnectionContext(agent)
        // The producer forwards the first result, then waits until the writer's failure has ended the connection.
        connectionContext.withResults(3) { awaitDisconnect(connectionContext) }

        withTimeout(10.seconds) { service.writeResponsesToProxyUntilDisconnected(agent, connectionContext) }

        verify(exactly = 1) { agent.countScrapeResult(AgentMetrics.RESULT_NON_GZIPPED) }
        verify(exactly = 2) { agent.countScrapeResult(AgentMetrics.RESULT_DROPPED) }
      }
    }

    // When the other writer is the one that failed, the producer's send to the closed channel threw a
    // ClosedSendChannelException, which read as an UNKNOWN status and logged an ERROR with a stack trace for an
    // ordinary disconnect (November #6).
    "a result the producer can't forward after the other writer failed should count as dropped, and log no ERROR" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        val agent = service.agent.countsDroppedResults()
        val forwarded = CompletableDeferred<Unit>()
        coEvery { mockStub.writeResponsesToProxy(any(), any()) } coAnswers {
          arg<Flow<ScrapeResponse>>(0).collect()
          EMPTY_INSTANCE
        }
        coEvery { mockStub.writeChunkedResponsesToProxy(any(), any()) } coAnswers {
          forwarded.await()
          throw StatusException(Status.UNAVAILABLE)
        }
        val connectionContext = countingConnectionContext(agent)
        connectionContext.withResults(3) {
          forwarded.complete(Unit)
          awaitDisconnect(connectionContext)
        }
        // A scrape request still queued has the failed writer's closeAll() decrement the backlog, slowly here. With the
        // response channels closed after the connection, the producer, going on once the connection read as closed,
        // forwarded the other two results while they were still open, and the other writer sent all three.
        connectionContext.sendScrapeRequestAction { error("never run") }
        every { agent.decrementBacklog(1) } answers { Thread.sleep(500) }

        val errors =
          captureLogs<AgentGrpcService> {
            withTimeout(10.seconds) { service.writeResponsesToProxyUntilDisconnected(agent, connectionContext) }
          }.filter { it.level == Level.ERROR }

        errors.map { it.formattedMessage } shouldBe []
        verify(exactly = 1) { agent.countScrapeResult(AgentMetrics.RESULT_NON_GZIPPED) }
        verify(exactly = 2) { agent.countScrapeResult(AgentMetrics.RESULT_DROPPED) }
      }
    }

    // A result the producer had queued for a writer whose stream failed before reading it stayed in the closed channel:
    // only the flow gRPC collects drops what's left in it, so it counted neither as sent nor as dropped.
    "a result queued for a writer whose stream failed before reading any should count as dropped" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        val agent = service.agent.countsDroppedResults()
        val forwarded = CompletableDeferred<Unit>()
        coEvery { mockStub.writeResponsesToProxy(any(), any()) } coAnswers {
          forwarded.await()
          throw StatusException(Status.UNAVAILABLE)
        }
        coEvery { mockStub.writeChunkedResponsesToProxy(any(), any()) } coAnswers {
          arg<Flow<ChunkedScrapeResponse>>(0).collect()
          EMPTY_INSTANCE
        }
        val connectionContext = countingConnectionContext(agent)
        connectionContext.withResults(2) {
          forwarded.complete(Unit)
          awaitDisconnect(connectionContext)
        }

        withTimeout(10.seconds) { service.writeResponsesToProxyUntilDisconnected(agent, connectionContext) }

        // The one queued, and the one the producer had yet to forward
        verify(exactly = 0) { agent.countScrapeResult(AgentMetrics.RESULT_NON_GZIPPED) }
        verify(exactly = 2) { agent.countScrapeResult(AgentMetrics.RESULT_DROPPED) }
      }
    }

    // The failure of a connection's task is what its disconnect line in the activity feed names. A response stream's
    // failure ended the connection without being noted, so the line gave no reason.
    "a response stream's failure should be what ended the connection" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        val failure = StatusException(Status.UNAVAILABLE.withDescription("proxy went away"))
        coEvery { mockStub.writeResponsesToProxy(any(), any()) } coAnswers {
          arg<Flow<ScrapeResponse>>(0).collect()
          EMPTY_INSTANCE
        }
        coEvery { mockStub.writeChunkedResponsesToProxy(any(), any()) } throws failure
        val connectionContext = AgentConnectionContext(128)

        withTimeout(10.seconds) { service.writeResponsesToProxyUntilDisconnected(service.agent, connectionContext) }

        connectionContext.endedBy shouldBe failure
      }
    }

    // The stop fails every call in flight, a response stream's too, so its failure isn't the proxy's: logged and noted
    // as the stream's own, it was a WARN blaming the proxy, and the reason the stopping dashboard's feed gave for the
    // disconnect.
    "a response stream the agent's stop cuts short should log no WARN, and not be what ended the connection" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        every { service.agent.isRunning } returns false
        coEvery { mockStub.writeResponsesToProxy(any(), any()) } coAnswers {
          arg<Flow<ScrapeResponse>>(0).collect()
          EMPTY_INSTANCE
        }
        coEvery { mockStub.writeChunkedResponsesToProxy(any(), any()) } throws
          StatusException(Status.UNAVAILABLE.withDescription("Channel shutdownNow invoked"))
        val connectionContext = AgentConnectionContext(128)

        val events =
          captureLogs<AgentGrpcService>(Level.DEBUG) {
            withTimeout(10.seconds) { service.writeResponsesToProxyUntilDisconnected(service.agent, connectionContext) }
          }

        events.filter { it.level.isGreaterOrEqual(Level.WARN) }.map { it.formattedMessage }.shouldBeEmpty()
        events.levelsOf("writeChunkedResponsesToProxy() as the agent stops") shouldBe [Level.DEBUG]
        connectionContext.connected.shouldBeFalse()
        connectionContext.endedBy.shouldBeNull()
      }
    }

    // The proxy ends a response stream it can't read with an answer, not a failure. The agent went on with the other
    // stream and its scrapes, each result forwarded to the ended one lost, until a send to its channel failed.
    "a response stream the proxy ends should end the connection" {
      withStubbedService("localhost:$PROXY_AGENT_PORT") { service, mockStub ->
        coEvery { mockStub.writeResponsesToProxy(any(), any()) } returns EMPTY_INSTANCE
        coEvery { mockStub.writeChunkedResponsesToProxy(any(), any()) } coAnswers {
          arg<Flow<ChunkedScrapeResponse>>(0).collect()
          EMPTY_INSTANCE
        }
        val connectionContext = AgentConnectionContext(128)

        withTimeout(10.seconds) { service.writeResponsesToProxyUntilDisconnected(service.agent, connectionContext) }

        connectionContext.connected.shouldBeFalse()
        connectionContext.endedBy.shouldBeNull()
      }
    }
  }

  // The mock builder [AgentGrpcService.resetGrpcStubs]'s block configured, for an agent with these keepalive options.
  // The service builds a real network channel with them too, which a value gRPC refuses would fail; nothing dials it.
  private fun keepaliveCalls(
    keepAliveTimeSecs: Long,
    keepAliveTimeoutSecs: Long,
    keepAliveWithoutCalls: Boolean,
  ): ManagedChannelBuilder<*> {
    val block = slot<ManagedChannelBuilder<*>.() -> Unit>()
    mockkObject(GrpcDsl) {
      every { GrpcDsl.channel(any(), any(), any(), any(), any(), any(), any(), capture(block)) } answers {
        callOriginal()
      }
      val agent =
        createMockAgent("localhost:$PROXY_AGENT_PORT", keepAliveTimeSecs, keepAliveTimeoutSecs, keepAliveWithoutCalls)
      AgentGrpcService(agent, agent.options, "").shutDown()
    }
    return mockk<ManagedChannelBuilder<*>>(relaxed = true).also { block.captured(it) }
  }

  // The agent token header the agent's connect sent an in-process proxy, with the transport filter disabled or not, or
  // null when it sent none.
  private suspend fun tokenSent(
    transportFilterDisabled: Boolean,
    token: String,
  ): String? {
    val serverName = "agent-token-${System.nanoTime()}"
    val headers = LinkedBlockingQueue<Metadata>()
    val recorder =
      object : ServerInterceptor {
        override fun <ReqT, RespT> interceptCall(
          call: ServerCall<ReqT, RespT>,
          requestHeaders: Metadata,
          next: ServerCallHandler<ReqT, RespT>,
        ): ServerCall.Listener<ReqT> {
          headers += requestHeaders
          return next.startCall(call, requestHeaders)
        }
      }
    val proxy = InProcessProxy(serverName, recorder).server.start()
    try {
      withService(
        "localhost:$PROXY_AGENT_PORT",
        transportFilterDisabled = transportFilterDisabled,
        inProcessServerName = serverName,
        agentToken = token,
      ) { it.connectAgent().shouldBeTrue() }
    } finally {
      proxy.shutdownNow().awaitTermination()
    }
    return headers.single().get(META_AGENT_TOKEN_KEY)
  }

  // Runs [block] with a service, the in-process proxy it reaches, and the one that takes the proxy's place once the
  // block retires it.
  private suspend fun withTwoProxies(
    transportFilterDisabled: Boolean = false,
    block: suspend CoroutineScope.(AgentGrpcService, InProcessProxy, InProcessProxy) -> Unit,
  ) {
    val serverName = "agent-two-proxies-${System.nanoTime()}"
    val first = InProcessProxy(serverName)
    val second = InProcessProxy(serverName)
    first.server.start()
    try {
      withService(
        "localhost:$PROXY_AGENT_PORT",
        transportFilterDisabled = transportFilterDisabled,
        inProcessServerName = serverName,
      ) { service ->
        coroutineScope { block(service, first, second) }
      }
    } finally {
      listOf(first, second).forEach { it.server.shutdownNow().awaitTermination() }
    }
  }

  // An in-process proxy, its [server] not yet started, that answers an agent's connect, in either transport filter
  // mode, and its heartbeats, and keeps a scrape request stream open, through [interceptors]. It keeps the names of the
  // [calls] it gets.
  private class InProcessProxy(
    serverName: String,
    vararg interceptors: ServerInterceptor,
  ) : ProxyServiceGrpcKt.ProxyServiceCoroutineImplBase() {
    val calls = CopyOnWriteArrayList<String>()

    @Volatile
    var refusesConnects = false

    val server: Server =
      server(inProcessServerName = serverName) { addService(intercept(this@InProcessProxy, *interceptors)) }

    // Has this proxy take no more calls once it has [lastCall], though its open streams go on, as a server's shutdown()
    // does, and [next] take its place.
    suspend fun retire(
      next: InProcessProxy,
      lastCall: String,
    ) {
      eventually(5.seconds) { (lastCall in calls).shouldBeTrue() }
      server.shutdown()
      next.server.start()
    }

    override suspend fun connectAgent(request: Empty): Empty {
      calls += "connectAgent"
      if (refusesConnects)
        throw StatusException(Status.UNAUTHENTICATED)
      return EMPTY_INSTANCE
    }

    override suspend fun connectAgentWithTransportFilterDisabled(request: Empty): AgentInfo {
      calls += "connectAgentWithTransportFilterDisabled"
      return agentInfo { agentId = "7" }
    }

    override suspend fun sendHeartBeat(request: HeartBeatRequest): HeartBeatResponse {
      calls += "sendHeartBeat"
      return heartBeatResponse { valid = true }
    }

    override fun readRequestsFromProxy(request: AgentInfo): Flow<ScrapeRequest> =
      flow {
        calls += "readRequestsFromProxy"
        awaitCancellation()
      }
  }

  // Starts [this] proxy on a free port here, over a real network transport, its server configured by [settings].
  private fun InProcessProxy.overNetty(settings: ServerBuilder<*>.() -> Unit = {}): Server =
    server(port = 0, bindAddress = LOOPBACK_HOST) {
      addService(this@overNetty)
      settings()
    }.start()

  // Counts each connection a server has up in [connections].
  private fun countingTo(connections: AtomicInteger) =
    object : ServerTransportFilter() {
      override fun transportReady(transportAttrs: Attributes): Attributes {
        connections.incrementAndGet()
        return transportAttrs
      }
    }

  // How many attempts, of [most], [this] service takes to connect, each prepared as the agent prepares it.
  private suspend fun AgentGrpcService.attemptsToConnect(most: Int): Int {
    val failover = EndpointFailover(this)
    val attempts =
      (1..most).firstOrNull {
        failover.beforeAttempt(previousAttemptConnected = false)
        connectAgent()
      }
    return checkNotNull(attempts) { "Not connected in $most attempts" }
  }

  // Passes on what [this] connection and one to [port] here send each other, until either ends.
  private fun Socket.relayTo(port: Int) {
    Socket(LOOPBACK_HOST, port).use { other ->
      thread(isDaemon = true) { runCatching { other.getInputStream().copyTo(getOutputStream()) } }
      getInputStream().copyTo(other.getOutputStream())
    }
  }

  // Has the channel of [this] service, which must have one endpoint, dial [ports] here, as the addresses of its name.
  @Suppress("DEPRECATION")
  private fun AgentGrpcService.dialsEachOf(vararg ports: Int) {
    val addresses = ports.map { InetSocketAddress(LOOPBACK_HOST, it) }
    val route = mockk<HttpConnectProxy>()
    every { route.routeTo(any(), any(), any()) } answers {
      secondArg<NettyChannelBuilder>().nameResolverFactory(ProxyNameResolver.Factory { addresses })
    }
    // The mock the service holds: stubbed through agent.options, agent would get another
    val options = agent.options
    every { options.httpProxies } returns mapOf(currentEndpoint to route)
    resetGrpcStubs()
  }

  // Has [this] mocked agent count a result updateScrapeResultCounter is given, as the Agent does, so a spec can verify
  // each result's count through countScrapeResult, however it was counted.
  private fun Agent.countsDroppedResults(): Agent =
    also { every { it.updateScrapeResultCounter(any(), any()) } answers { callOriginal() } }

  // A connection context that counts a result it can't send as dropped, as newConnectionContext builds one.
  private fun countingConnectionContext(agent: Agent): AgentConnectionContext =
    AgentConnectionContext(128) { agent.updateScrapeResultCounter(it, AgentMetrics.RESULT_DROPPED) }

  // [this] connection context with [count] non-gzipped results queued for the proxy. The producer runs [atSecond] as it
  // takes up the second, so once it has forwarded the first.
  private suspend fun AgentConnectionContext.withResults(
    count: Int,
    atSecond: () -> Unit = {},
  ): AgentConnectionContext =
    also {
      repeat(count) { id ->
        val results =
          spyk(ScrapeResults(srAgentId = "test-agent-123", srScrapeId = id.toLong(), srContentAsText = "metric 1"))
        if (id == 1) {
          every { results.srZipped } answers {
            atSecond()
            false
          }
        }
        sendScrapeResults(results).shouldBeTrue()
      }
    }

  // Blocks the calling thread, as a producer busy with a result does, until [connectionContext] is closed.
  private fun awaitDisconnect(connectionContext: AgentConnectionContext) {
    val deadline = TimeSource.Monotonic.markNow() + 5.seconds
    while (connectionContext.connected && deadline.hasNotPassedNow()) {
      Thread.sleep(10)
    }
  }

  // Has [this] mocked agent build its tracing from its reporter on first use, as Agent.tracing does.
  private fun Agent.tracesFromReporter() {
    val tracing = scrapeTracingHolder(1.0)
    every { this@tracesFromReporter.tracing } answers { tracing.value }
  }

  private companion object {
    // createMockAgent's launch ID, the first label of every agent series.
    const val LAUNCH_ID = "launch-123"

    // Two causes of a failed connect that gRPC gives one status, UNAVAILABLE
    val REFUSED = ConnectException("Connection refused")
    val BAD_CERTIFICATE = CertificateException("bad certificate")

    // Where the ERROR for a refused token says the token is set
    const val TOKEN_SETTINGS =
      "it's given with --agent_token, AGENT_TOKEN, or agent.agentToken, in that order of precedence, which an " +
        "embedded agent's token() sets, and fromEnvironment() reads from PROMETHEUS_AGENT_TOKEN. The agent keeps " +
        "retrying"

    // The ERROR for a token the proxy at localhost refused
    const val TOKEN_REFUSED =
      "The proxy at localhost:$PROXY_AGENT_PORT refused the agent's token (StatusException: " +
        "UNAUTHENTICATED: Missing or invalid agent token). Check that the agent has a token the proxy accepts: " +
        TOKEN_SETTINGS
  }
}

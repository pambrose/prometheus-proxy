@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import brave.Span
import brave.Tracing
import brave.handler.MutableSpan
import com.pambrose.common.dsl.GrpcDsl.channel
import com.pambrose.common.service.ZipkinReporterService
import com.pambrose.common.utils.TlsContext.Companion.PLAINTEXT_CONTEXT
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.ServerBuilder
import io.grpc.netty.NettyServerBuilder
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.reflection.v1.ServerReflectionGrpc
import io.grpc.reflection.v1.ServerReflectionRequest
import io.grpc.reflection.v1.ServerReflectionResponse
import io.grpc.stub.MetadataUtils
import io.grpc.stub.StreamObserver
import com.google.common.util.concurrent.Service
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.mockk.verifyAll
import io.prometheus.Proxy
import io.prometheus.agent.AgentTokenClientInterceptor
import io.prometheus.agent.relay.RelayCodec
import io.prometheus.common.DefaultObjects.EMPTY_INSTANCE
import io.prometheus.common.GrpcConstants.MAX_INBOUND_MESSAGE_BYTES
import io.prometheus.common.GrpcConstants.META_AGENT_ID_KEY
import io.prometheus.common.MetricBuilders.metricLabel
import io.prometheus.common.TestCerts.SERVER_CERT
import io.prometheus.common.TestCerts.SERVER_KEY
import io.prometheus.common.TestPorts.PROXY_GRPC_TLS_PORT
import io.prometheus.common.TlsSource
import io.prometheus.common.CountingProxyMetrics
import io.prometheus.common.TestPorts.PROXY_AGENT_PORT
import io.prometheus.common.collectInto
import io.prometheus.common.scrapeTracingHolder
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.PathRejectionCause
import io.prometheus.grpc.ProxyServiceGrpc
import io.prometheus.grpc.ProxyServiceGrpcKt
import io.prometheus.grpc.RegisterPathResponse
import io.prometheus.grpc.dashboardUpdate
import io.prometheus.grpc.registerPathRequest
import io.prometheus.proxy.AgentAuthManager.AuthEntry
import io.prometheus.proxy.ProxyGrpcService.Companion.MAX_CALLS_PER_CONNECTION
import io.prometheus.proxy.ProxyGrpcService.Companion.MAX_RST_FRAMES_PER_WINDOW
import io.prometheus.proxy.ProxyGrpcService.Companion.RST_FRAMES_WINDOW_SECS
import io.prometheus.proxy.ProxyGrpcService.Companion.applyConnectionLimits
import io.prometheus.proxy.ProxyGrpcService.Companion.applyConnectionOptions
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class ProxyGrpcServiceTest : StringSpec() {
  private fun createMockProxy(
    transportFilterDisabled: Boolean = true,
    reflectionDisabled: Boolean = true,
    handshakeTimeoutSecs: Long = -1L,
    keepAliveTimeSecs: Long = -1L,
    keepAliveTimeoutSecs: Long = -1L,
    permitKeepAliveWithoutCalls: Boolean = false,
    permitKeepAliveTimeSecs: Long = -1L,
    maxConnectionIdleSecs: Long = -1L,
    maxConnectionAgeSecs: Long = -1L,
    maxConnectionAgeGraceSecs: Long = -1L,
    dashboardAgentScreens: Boolean = false,
    authManager: AgentAuthManager? = null,
  ): Proxy {
    val mockOptions = mockk<ProxyOptions>(relaxed = true)
    every { mockOptions.certChainFilePath } returns ""
    every { mockOptions.privateKeyFilePath } returns ""
    every { mockOptions.trustCertCollectionFilePath } returns ""
    every { mockOptions.transportFilterDisabled } returns transportFilterDisabled
    every { mockOptions.reflectionDisabled } returns reflectionDisabled
    every { mockOptions.handshakeTimeoutSecs } returns handshakeTimeoutSecs
    every { mockOptions.keepAliveTimeSecs } returns keepAliveTimeSecs
    every { mockOptions.keepAliveTimeoutSecs } returns keepAliveTimeoutSecs
    every { mockOptions.permitKeepAliveWithoutCalls } returns permitKeepAliveWithoutCalls
    every { mockOptions.permitKeepAliveTimeSecs } returns permitKeepAliveTimeSecs
    every { mockOptions.maxConnectionIdleSecs } returns maxConnectionIdleSecs
    every { mockOptions.maxConnectionAgeSecs } returns maxConnectionAgeSecs
    every { mockOptions.maxConnectionAgeGraceSecs } returns maxConnectionAgeGraceSecs
    every { mockOptions.dashboardAgentScreens } returns dashboardAgentScreens

    val mockProxy = mockk<Proxy>(relaxed = true)
    every { mockProxy.options } returns mockOptions
    every { mockProxy.isZipkinEnabled } returns false
    if (authManager != null)
      every { mockProxy.agentAuthManager } returns authManager
    return mockProxy
  }

  // A mocked proxy with every handshake, keepalive, and connection-age option set, each to a different value.
  private fun createConnectionOptionsProxy(): Proxy =
    createMockProxy(
      handshakeTimeoutSecs = 60L,
      keepAliveTimeSecs = 120L,
      keepAliveTimeoutSecs = 20L,
      permitKeepAliveWithoutCalls = true,
      permitKeepAliveTimeSecs = 300L,
      maxConnectionIdleSecs = 600L,
      maxConnectionAgeSecs = 3600L,
      maxConnectionAgeGraceSecs = 30L,
    )

  // Starts an in-process ProxyGrpcService for [proxy] and runs [block] with a plaintext channel to it.
  private fun withChannelTo(
    proxy: Proxy,
    block: (ManagedChannel) -> Unit,
  ) {
    val serverName = "reflection-test-${System.nanoTime()}"
    val service = ProxyGrpcService(proxy, inProcessName = serverName)
    service.startAsync().awaitRunning()
    val channel = channel(tlsContext = PLAINTEXT_CONTEXT, inProcessServerName = serverName) {}
    try {
      block(channel)
    } finally {
      channel.shutdownNow()
      service.stopAsync().awaitTerminated()
    }
  }

  // Sends [updates] on a dashboard update stream over [channel], as the agent does, then ends it, and returns the code
  // of the status the proxy refused the stream with.
  private fun dashboardUpdatesRefusal(
    channel: ManagedChannel,
    vararg updates: DashboardUpdate,
  ): Status.Code {
    val outcome =
      runCatching {
        runBlocking {
          withTimeout(10.seconds) {
            ProxyServiceGrpcKt.ProxyServiceCoroutineStub(channel).writeDashboardUpdatesToProxy(updates.asFlow())
          }
        }
      }
    return Status.fromThrowable(outcome.exceptionOrNull().shouldNotBeNull()).code
  }

  // Sends one list_services request over the reflection stream, presenting [token] through the agent's own token
  // interceptor when given, and returns the listed service names or the status the call failed with.
  private fun listServices(
    channel: ManagedChannel,
    token: String? = null,
  ): Result<List<String>> {
    val names = CompletableFuture<List<String>>()
    val stub =
      ServerReflectionGrpc.newStub(channel).let { stub ->
        if (token == null) stub else stub.withInterceptors(AgentTokenClientInterceptor(token))
      }
    val requests =
      stub.serverReflectionInfo(
        object : StreamObserver<ServerReflectionResponse> {
          override fun onNext(value: ServerReflectionResponse) {
            names.complete(value.listServicesResponse.serviceList.map { it.name })
          }

          override fun onError(t: Throwable) {
            names.completeExceptionally(t)
          }

          override fun onCompleted() {
            names.completeExceptionally(IllegalStateException("Reflection stream completed without a response"))
          }
        },
      )
    requests.onNext(ServerReflectionRequest.newBuilder().setListServices("").build())
    requests.onCompleted()
    return runCatching { names.get(5, TimeUnit.SECONDS) }
  }

  init {
    // ==================== toString Tests ====================

    "toString for InProcess server should indicate InProcess type" {
      val mockProxy = createMockProxy()
      val service = ProxyGrpcService(mockProxy, inProcessName = "test-server")

      val str = service.toString()
      str shouldContain "InProcess"
      str shouldContain "test-server"
    }

    "toString for Netty server should indicate Netty type and port" {
      val mockProxy = createMockProxy()
      val service = ProxyGrpcService(mockProxy, port = PROXY_AGENT_PORT)

      val str = service.toString()
      str shouldContain "Netty"
      str shouldContain "$PROXY_AGENT_PORT"
      str shouldNotContain "InProcess"
    }

    // ==================== Server Configuration Tests ====================

    "should create InProcess server without throwing" {
      val mockProxy = createMockProxy()

      shouldNotThrowAny { ProxyGrpcService(mockProxy, inProcessName = "config-test") }
    }

    "should create Netty server without throwing" {
      val mockProxy = createMockProxy()

      shouldNotThrowAny { ProxyGrpcService(mockProxy, port = 0) }
    }

    // ==================== HealthCheck Result Tests ====================

    "healthCheck should be healthy before shutdown" {
      ProxyGrpcService(createMockProxy(), inProcessName = "health-check-test").whileRunning {
        healthCheck.execute().isHealthy shouldBe true
      }
    }

    "healthCheck should be unhealthy after shutdown" {
      val mockProxy = createMockProxy()
      val service = ProxyGrpcService(mockProxy, inProcessName = "health-shutdown-test")

      service.startAsync().awaitRunning()
      service.stopAsync().awaitTerminated()

      val result = service.healthCheck.execute()
      result.isHealthy shouldBe false
      result.message shouldContain "not running"
    }

    // ==================== Server Lifecycle Tests ====================

    "InProcess server should start and stop gracefully" {
      val service = ProxyGrpcService(createMockProxy(), inProcessName = "lifecycle-test")

      service.whileRunning { isRunning shouldBe true }

      service.state() shouldBe Service.State.TERMINATED
    }

    "Netty server should start and stop gracefully on ephemeral port" {
      val service = ProxyGrpcService(createMockProxy(), port = 0)

      service.whileRunning { isRunning shouldBe true }

      service.state() shouldBe Service.State.TERMINATED
    }

    // ==================== Server Configuration Branch Tests ====================

    "should create server with transport filter enabled without throwing" {
      val mockProxy = createMockProxy(transportFilterDisabled = false)

      shouldNotThrowAny { ProxyGrpcService(mockProxy, inProcessName = "transport-filter-test") }
    }

    // Must use Netty (port) rather than InProcess, which does not support keepalive. This shows only that the Netty
    // builder takes every option; the tests below check that each one reaches it.
    "should create Netty server with keepalive settings without throwing" {
      val mockProxy = createConnectionOptionsProxy()

      shouldNotThrowAny { ProxyGrpcService(mockProxy, port = 0) }
    }

    // ==================== Connection Option Tests ====================
    // The tests above checked only that the server was built, so an option dropped on its way to the builder went
    // unnoticed (October #45). Each option has its own value, so one passed to the wrong setter fails too.

    "each configured handshake, keepalive, and connection-age option should reach the server builder" {
      val builder = mockk<ServerBuilder<*>>(relaxed = true)

      builder.applyConnectionOptions(createConnectionOptionsProxy().options)

      verifyAll {
        builder.handshakeTimeout(60L, TimeUnit.SECONDS)
        builder.keepAliveTime(120L, TimeUnit.SECONDS)
        builder.keepAliveTimeout(20L, TimeUnit.SECONDS)
        builder.permitKeepAliveWithoutCalls(true)
        builder.permitKeepAliveTime(300L, TimeUnit.SECONDS)
        builder.maxConnectionIdle(600L, TimeUnit.SECONDS)
        builder.maxConnectionAge(3600L, TimeUnit.SECONDS)
        builder.maxConnectionAgeGrace(30L, TimeUnit.SECONDS)
      }
    }

    "connection options left unset should leave gRPC's defaults" {
      val builder = mockk<ServerBuilder<*>>(relaxed = true)

      builder.applyConnectionOptions(createMockProxy().options)

      verify { builder wasNot Called }
    }

    // With the transport filter on, a connection is one agent, so its calls and its stream resets are limited (December
    // 4 audit, #10); with it off, a reverse proxy may carry many agents on one connection.
    "with the transport filter on, a Netty server should limit messages, calls, and stream resets" {
      val builder = mockk<NettyServerBuilder>(relaxed = true)

      builder.applyConnectionLimits(transportFilterDisabled = false)

      verifyAll {
        builder.maxInboundMessageSize(MAX_INBOUND_MESSAGE_BYTES)
        builder.maxConcurrentCallsPerConnection(MAX_CALLS_PER_CONNECTION)
        builder.maxRstFramesPerWindow(MAX_RST_FRAMES_PER_WINDOW, RST_FRAMES_WINDOW_SECS)
      }
    }

    "with the transport filter off, a Netty server should limit only its messages" {
      val builder = mockk<NettyServerBuilder>(relaxed = true)

      builder.applyConnectionLimits(transportFilterDisabled = true)

      verifyAll { builder.maxInboundMessageSize(MAX_INBOUND_MESSAGE_BYTES) }
    }

    "an in-process server should limit only its messages" {
      val builder = mockk<ServerBuilder<*>>(relaxed = true)

      builder.applyConnectionLimits(transportFilterDisabled = false)

      verifyAll { builder.maxInboundMessageSize(MAX_INBOUND_MESSAGE_BYTES) }
    }

    // The tests above give applyConnectionLimits literal flags, so a server that dropped the call, or passed it a fixed
    // or inverted flag, would pass them. Each setting must reach it as it is.
    "the server should apply the connection limits for its transport filter setting" {
      mockkObject(ProxyGrpcService.Companion)
      try {
        val applied =
          [false, true].map { disabled ->
            val flags = mutableListOf<Boolean>()
            every { any<ServerBuilder<*>>().applyConnectionLimits(capture(flags)) } answers { callOriginal() }
            ProxyGrpcService(createMockProxy(transportFilterDisabled = disabled), port = 0)
            flags
          }

        applied shouldBe [[false], [true]]
      } finally {
        unmockkObject(ProxyGrpcService.Companion)
      }
    }

    // ==================== Metrics Wiring Tests ====================
    // A refusal reaches its counter through the proxy's metrics block, which a relaxed mock proxy never runs, so these
    // route it to real counters (CountingProxyMetrics).

    "a refused agent token should be counted by why it was refused" {
      val counting = CountingProxyMetrics()
      val authManager = AgentAuthManager.create([AuthEntry("team_a", "s3cret", ["team_a_*"])], legacyToken = "")
      val proxy = counting.installOn(createMockProxy(authManager = authManager))

      withChannelTo(proxy) { channel ->
        // One call with no token and two with a wrong one, so swapped reasons can't pass.
        [null, "wrong", "wrong"].forEach { token ->
          val failure = shouldThrow<StatusRuntimeException> { PathRegistrar(channel, token).registerPath("1", "x") }
          failure.status.code shouldBe Status.Code.UNAUTHENTICATED
        }
      }

      counting.authFailures.labelValues(ProxyMetrics.AUTH_MISSING_TOKEN).get() shouldBe 1.0
      counting.authFailures.labelValues(ProxyMetrics.AUTH_UNKNOWN_TOKEN).get() shouldBe 2.0
    }

    "a client that doesn't speak TLS to a TLS agent port should be counted as not_tls" {
      val counting = CountingProxyMetrics()
      val proxy = counting.installOn(createMockProxy())
      // Through a local: a chained every on proxy.options would swap in a mock of its own.
      val options = proxy.options
      every { options.isTlsEnabled } returns true
      every { options.certChainSource } returns TlsSource("certChain", SERVER_CERT, "")
      every { options.privateKeySource } returns TlsSource("privateKey", SERVER_KEY, "")
      every { options.trustCertCollectionSource } returns TlsSource("trustCertCollection", "", "")

      ProxyGrpcService(proxy, port = PROXY_GRPC_TLS_PORT).whileRunning {
        Socket("localhost", PROXY_GRPC_TLS_PORT).use { socket ->
          socket.soTimeout = 5_000
          socket.getOutputStream().write("GET / HTTP/1.1\r\n\r\n".toByteArray())
          // The proxy closes the connection once it has read a record that isn't TLS.
          socket.getInputStream().read() shouldBe -1
        }
        eventually(5.seconds) {
          counting.tlsHandshakeFailures.labelValues(HandshakeFailure.NOT_TLS.metricLabel).get() shouldBe 1.0
        }
      }
    }

    // ==================== Dashboard Relay Limit Tests ====================
    // A dashboard update larger than any an agent sends ends its stream before it's parsed (December 4 audit, #1).

    "a dashboard update past the relay's limit should end its stream with RESOURCE_EXHAUSTED" {
      withChannelTo(createMockProxy(dashboardAgentScreens = true)) { channel ->
        val oversized = dashboardUpdate { agentId = "a".repeat(RelayCodec.MAX_MESSAGE_BYTES) }
        dashboardUpdatesRefusal(channel, oversized) shouldBe Status.Code.RESOURCE_EXHAUSTED
      }
    }

    "a dashboard update within the relay's limit should reach the stream" {
      withChannelTo(createMockProxy(dashboardAgentScreens = true)) { channel ->
        // Without the transport filter, the stream itself refuses a first message naming no agent.
        dashboardUpdatesRefusal(channel, dashboardUpdate { keepalive = true }) shouldBe Status.Code.INVALID_ARGUMENT
      }
    }

    // ==================== Reflection Tests ====================
    // Reflection lists and describes every service on the agent port, so it is served only when enabled, and then only
    // to callers that pass the same agent authentication as ProxyService.

    "reflection should not be served when disabled" {
      withChannelTo(createMockProxy()) { channel ->
        val failure = listServices(channel).exceptionOrNull().shouldNotBeNull()
        Status.fromThrowable(failure).code shouldBe Status.Code.UNIMPLEMENTED
      }
    }

    "reflection should list ProxyService when enabled without agent auth" {
      withChannelTo(createMockProxy(reflectionDisabled = false)) { channel ->
        listServices(channel).getOrThrow() shouldContain ProxyServiceGrpc.SERVICE_NAME
      }
    }

    "reflection should require a valid agent token when agent auth is configured" {
      val authManager =
        AgentAuthManager.create(
          authEntries = [AuthEntry("team_a", "s3cret", ["team_a_*"])],
          legacyToken = "",
        )

      withChannelTo(createMockProxy(reflectionDisabled = false, authManager = authManager)) { channel ->
        val missingToken = listServices(channel).exceptionOrNull().shouldNotBeNull()
        val wrongToken = listServices(channel, token = "wrong").exceptionOrNull().shouldNotBeNull()
        val validToken = listServices(channel, token = "s3cret")

        Status.fromThrowable(missingToken).code shouldBe Status.Code.UNAUTHENTICATED
        Status.fromThrowable(wrongToken).code shouldBe Status.Code.UNAUTHENTICATED
        validToken.getOrThrow() shouldContain ProxyServiceGrpc.SERVICE_NAME
      }
    }

    // ==================== Announcing a connection's agent ====================
    //
    // October #26: the transport filter adds each connection's context pending, and only connectAgent announced it, so
    // a client that skipped connectAgent, learning its agentId from the agent-id header any call returns, served paths
    // while missing from the dashboard's agent list, proxy_agent_map_size, the health checks, and the connected and
    // disconnected events. Any call that passes authentication now announces it.

    "a connection that skips connectAgent should be announced by its first call" {
      val (proxy, manager) = proxyWithRealManagers()
      withChannelTo(proxy) { channel ->
        val stub = PathRegistrar(channel)

        // The first call names no agentId it could know, and is refused, but its response headers give it away.
        stub.registerPath("unknown", "metrics").rejectionCause shouldBe PathRejectionCause.BINDING_MISMATCH
        manager.agentContextSize shouldBe 1

        val response = stub.registerPath(stub.agentId, "metrics")
        response.valid.shouldBeTrue()
        manager.agentContextSize shouldBe 1
        manager.agentContextEntries.single().key shouldBe stub.agentId
      }
    }

    "a connection should stay pending until a call passes agent authentication" {
      val authManager = AgentAuthManager.create([AuthEntry("team_a", "s3cret", ["team_a_*"])], legacyToken = "")
      val (proxy, manager) = proxyWithRealManagers(authManager)
      withChannelTo(proxy) { channel ->
        val failure =
          shouldThrow<StatusRuntimeException> { PathRegistrar(channel, token = "wrong").registerPath("1", "x") }
        failure.status.code shouldBe Status.Code.UNAUTHENTICATED
        manager.agentContextSize shouldBe 0

        PathRegistrar(channel, token = "s3cret").registerPath("unknown", "team_a_metrics")
        manager.agentContextSize shouldBe 1
      }
    }

    "connectAgent should announce the connection's agent" {
      val (proxy, manager) = proxyWithRealManagers()
      withChannelTo(proxy) { channel ->
        ProxyServiceGrpc.newBlockingStub(channel).connectAgent(EMPTY_INSTANCE)
        manager.agentContextSize shouldBe 1
      }
    }

    // ==================== November #7: Zipkin tracing built on the first call ====================

    // The proxy builds this service, and with it the gRPC server and its interceptors, before its initServletService
    // assigns zipkinReporterService, and reading it there threw UninitializedPropertyAccessException, so a proxy with
    // Zipkin on could not be built. The tracing interceptor now looks the reporter up when the first call arrives.
    "November #7: the server should be built before zipkinReporterService is assigned and trace once it is" {
      val (proxy, _) = proxyWithRealManagers()
      every { proxy.isZipkinEnabled } returns true
      every { proxy.zipkinReporterService } throws
        UninitializedPropertyAccessException("lateinit property zipkinReporterService has not been initialized")
      // As Proxy.tracing is: built from the reporter on first use.
      val proxyTracing = proxy.scrapeTracingHolder(1.0)
      every { proxy.tracing } answers { proxyTracing.value }

      val spans = LinkedBlockingQueue<MutableSpan>()
      val tracing = Tracing.newBuilder().addSpanHandler(collectInto(spans)).build()
      val zipkinService = mockk<ZipkinReporterService>(relaxed = true)
      every { zipkinService.newTracing(any()) } returns tracing

      withChannelTo(proxy) { channel ->
        // What initServletService does after the service is built.
        every { proxy.zipkinReporterService } returns zipkinService

        repeat(2) {
          ProxyServiceGrpc.newBlockingStub(channel).connectAgent(EMPTY_INSTANCE)
          spans.poll(5, TimeUnit.SECONDS).shouldNotBeNull().kind() shouldBe Span.Kind.SERVER
        }
        verify(exactly = 1) { zipkinService.newTracing(any()) }
      }
    }
  }

  // A mocked proxy, with the transport filter on, whose agent-context and path managers are real, so a test can see
  // what a call over the wire does to them.
  // Starts this service, runs [block] on it, and stops it, whatever [block] did.
  private suspend fun ProxyGrpcService.whileRunning(block: suspend ProxyGrpcService.() -> Unit) {
    startAsync().awaitRunning()
    try {
      block()
    } finally {
      stopAsync().awaitTerminated()
    }
  }

  private fun proxyWithRealManagers(authManager: AgentAuthManager? = null): Pair<Proxy, AgentContextManager> {
    val proxy = createMockProxy(transportFilterDisabled = false, authManager = authManager)
    val manager = AgentContextManager(isTestMode = true)
    every { proxy.agentContextManager } returns manager
    every { proxy.pathManager } returns ProxyPathManager(proxy, isTestMode = true)
    return proxy to manager
  }

  // A client that registers paths over [channel] without calling connectAgent, presenting [token] when given, and
  // keeps the agentId the proxy's last response header named.
  private class PathRegistrar(
    channel: ManagedChannel,
    token: String? = null,
  ) {
    private val headers = AtomicReference<Metadata>()
    private val stub =
      ProxyServiceGrpc.newBlockingStub(channel)
        .withInterceptors(MetadataUtils.newCaptureMetadataInterceptor(headers, AtomicReference()))
        .let { if (token == null) it else it.withInterceptors(AgentTokenClientInterceptor(token)) }

    val agentId: String get() = headers.get().shouldNotBeNull().get(META_AGENT_ID_KEY).shouldNotBeNull()

    fun registerPath(
      agentId: String,
      path: String,
    ): RegisterPathResponse =
      stub.registerPath(
        registerPathRequest {
          this.agentId = agentId
          this.path = path
        },
      )
  }
}

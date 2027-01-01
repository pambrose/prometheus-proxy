package io.prometheus.proxy

import com.codahale.metrics.health.HealthCheck
import com.pambrose.common.concurrent.GenericIdleService
import com.pambrose.common.concurrent.genericServiceListener
import com.pambrose.common.dsl.GrpcDsl.server
import com.pambrose.common.dsl.GuavaDsl.toStringElements
import com.pambrose.common.dsl.MetricsDsl.healthCheck
import com.pambrose.common.utils.TlsContext
import com.pambrose.common.utils.TlsContext.Companion.PLAINTEXT_CONTEXT
import com.pambrose.common.utils.shutdownGracefully
import com.google.common.util.concurrent.MoreExecutors
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.grpc.Server
import io.grpc.ServerBuilder
import io.grpc.ServerInterceptor
import io.grpc.ServerInterceptors
import io.grpc.netty.NettyServerBuilder
import io.grpc.protobuf.services.ProtoReflectionServiceV1
import io.prometheus.Proxy
import io.prometheus.common.DeferredServerInterceptor
import io.prometheus.common.GrpcConstants.MAX_INBOUND_MESSAGE_BYTES
import io.prometheus.common.MetricBuilders.metricLabel
import io.prometheus.common.TlsMaterial
import io.prometheus.proxy.relay.RelayUpdateLimit
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.time.Duration.Companion.seconds

/**
 * Manages the gRPC server lifecycle for the proxy.
 *
 * Configures and runs the gRPC server that agents connect to for scrape request streaming.
 * Handles TLS setup, server interceptors, transport filters, keepalive settings, and
 * optional Zipkin tracing. Supports both Netty (network) and in-process transports.
 *
 * @param proxy the parent [Proxy] instance
 * @param port the gRPC listen port (-1 for in-process mode)
 * @param inProcessName the in-process server name (empty for Netty mode)
 * @see ProxyServiceImpl
 * @see io.prometheus.Proxy
 */
internal class ProxyGrpcService(
  private val proxy: Proxy,
  private val port: Int = -1,
  private val inProcessName: String = "",
) : GenericIdleService() {
  private val grpcServer: Server
  private val tlsContext: TlsContext
  val healthCheck: HealthCheck

  /** How agents reach the proxy: plaintext, TLS, or TLS with mutual auth, as the startup log names it. */
  val tlsDescription: String get() = tlsContext.desc()

  /**
   * When each TLS collection the proxy uses first expires, in Unix seconds, by its `material` label: its certificate
   * chain, and with mutual TLS its trust collection; none with TLS off. Read once, as the material is, beside the
   * context, which reads it first, so a file it can't use fails there.
   */
  val tlsExpiries: Map<String, Double>

  init {
    val options = proxy.options
    tlsContext =
      if (options.isTlsEnabled)
        TlsMaterial.serverContext(
          certChain = options.certChainSource,
          privateKey = options.privateKeySource,
          trust = options.trustCertCollectionSource,
        )
      else
        PLAINTEXT_CONTEXT
    tlsExpiries =
      if (options.isTlsEnabled)
        TlsMaterial.expiries(certChain = options.certChainSource, trust = options.trustCertCollectionSource)
      else
        emptyMap()

    // No JVM shutdown hook of its own: one added here was never removed, and held the server, and through it the whole
    // Proxy, until the JVM exited. The Proxy's own hook, added at startup and removed at shutdown, stops this service.
    grpcServer = createGrpcServer(tlsContext, options)
    addListener(genericServiceListener(logger), MoreExecutors.directExecutor())

    healthCheck = healthCheck {
      if (grpcServer.isShutdown || grpcServer.isTerminated)
        HealthCheck.Result.unhealthy("gRPC server is not running")
      else
        HealthCheck.Result.healthy()
    }
  }

  // A TLS port's Netty server is built here, not by common-utils' server(), to watch each handshake (TlsHandshakes):
  // its builder's sslContext() sets a negotiator that can't be wrapped once set.
  private fun createGrpcServer(
    tlsContext: TlsContext,
    options: ProxyOptions,
  ): Server {
    val sslContext = tlsContext.sslContext
    return if (inProcessName.isEmpty() && sslContext != null) {
      logger.info { "Listening for gRPC traffic on port $port using ${tlsContext.desc()}" }
      val handshakes =
        TlsHandshakes { failure -> proxy.metrics { tlsHandshakeFailureCount.labelValues(failure.metricLabel).inc() } }
      NettyServerBuilder.forPort(port, handshakes.credentials(sslContext)).apply { configure(options) }.build()
    } else {
      server(port = port, tlsContext = tlsContext, inProcessServerName = inProcessName) { configure(options) }
    }
  }

  private fun ServerBuilder<*>.configure(options: ProxyOptions) {
    val proxyService = ProxyServiceImpl(proxy)

    // Added before the authentication, since gRPC runs the last one added first. It covers every service too, each of
    // which has to be added as marked() gives it.
    intercept(UnreadableMessages())

    // Agent authentication covers every service on the agent port, reflection included, so a service registered
    // here later cannot be left open. gRPC runs server-wide interceptors before per-service ones, so an
    // unrecognized token is rejected (call.close) before any other interceptor or handler runs.
    if (proxy.agentAuthManager.isEnabled)
      intercept(
        AgentAuthServerInterceptor(proxy.agentAuthManager, proxy.activityLog) { missing ->
          val reason = if (missing) ProxyMetrics.AUTH_MISSING_TOKEN else ProxyMetrics.AUTH_UNKNOWN_TOKEN
          proxy.metrics { agentAuthFailureCount.labelValues(reason).inc() }
        },
      )

    val interceptors: List<ServerInterceptor> =
      buildList {
        if (!options.transportFilterDisabled)
          add(ProxyServerInterceptor(proxy))
        // The Proxy builds this service, and with it the server, before its tracing can be: see Proxy.tracing.
        if (proxy.isZipkinEnabled)
          add(DeferredServerInterceptor { checkNotNull(proxy.tracing).grpcTracing.newServerInterceptor() })
      }

    val service = UnreadableMessages.marked(RelayUpdateLimit.limited(proxyService.bindService()))
    addService(ServerInterceptors.intercept(service, interceptors))

    if (!options.transportFilterDisabled)
      addTransportFilter(ProxyServerTransportFilter(proxy))

    // Reflection lists and describes every service on the agent port, so it is off by default (security doc
    // remediation item 3); when enabled, the server-wide agent authentication above covers it.
    if (!options.reflectionDisabled)
      addService(UnreadableMessages.marked(ProtoReflectionServiceV1.newInstance().bindService()))

    applyConnectionLimits(options.transportFilterDisabled)
    applyConnectionOptions(options)
  }

  override fun startUp() {
    grpcServer.start()
  }

  override fun shutDown() {
    grpcServer.shutdownGracefully(SHUTDOWN_GRACE)
  }

  override fun toString() =
    toStringElements {
      if (inProcessName.isNotEmpty()) {
        add("serverType", "InProcess")
        add("serverName", inProcessName)
      } else {
        add("serverType", "Netty")
        add("port", port)
      }
    }

  companion object {
    private val logger = logger {}

    // Grace period for gRPC server shutdown before forcing termination (finding 28).
    private val SHUTDOWN_GRACE = 2.seconds

    // The calls a connection may have open at once, and the stream resets it may send in a window, with the transport
    // filter on. An agent holds six streams open, makes a few calls beside them, and resets streams as it reconnects.
    internal const val MAX_CALLS_PER_CONNECTION = 64
    internal const val MAX_RST_FRAMES_PER_WINDOW = 200
    internal const val RST_FRAMES_WINDOW_SECS = 30

    // The limits the agent port has whatever the proxy is configured with (December 4 audit, #1 and #10): the largest
    // message, gRPC's default, set so a change of the default can't move it, and with the transport filter on, where
    // a connection is one agent, its open calls and its stream resets (HTTP/2's rapid reset), which gRPC leaves
    // unlimited. With the filter off, a reverse proxy may carry many agents' calls on one connection, so those two are
    // left to gRPC. An in-process server has neither.
    internal fun ServerBuilder<*>.applyConnectionLimits(transportFilterDisabled: Boolean) {
      maxInboundMessageSize(MAX_INBOUND_MESSAGE_BYTES)
      if (!transportFilterDisabled && this is NettyServerBuilder) {
        maxConcurrentCallsPerConnection(MAX_CALLS_PER_CONNECTION)
        maxRstFramesPerWindow(MAX_RST_FRAMES_PER_WINDOW, RST_FRAMES_WINDOW_SECS)
      }
    }

    // Sets each handshake, keepalive, and connection-age option the proxy is configured with, and leaves gRPC's
    // default for one left at -1 (or false). Its own function so a test can check that each option reaches the
    // builder, since a built Server doesn't expose them (October #45).
    internal fun ServerBuilder<*>.applyConnectionOptions(options: ProxyOptions) {
      if (options.handshakeTimeoutSecs > -1L)
        handshakeTimeout(options.handshakeTimeoutSecs, SECONDS)

      if (options.keepAliveTimeSecs > -1L)
        keepAliveTime(options.keepAliveTimeSecs, SECONDS)

      if (options.keepAliveTimeoutSecs > -1L)
        keepAliveTimeout(options.keepAliveTimeoutSecs, SECONDS)

      if (options.permitKeepAliveWithoutCalls)
        permitKeepAliveWithoutCalls(options.permitKeepAliveWithoutCalls)

      if (options.permitKeepAliveTimeSecs > -1L)
        permitKeepAliveTime(options.permitKeepAliveTimeSecs, SECONDS)

      if (options.maxConnectionIdleSecs > -1L)
        maxConnectionIdle(options.maxConnectionIdleSecs, SECONDS)

      if (options.maxConnectionAgeSecs > -1L)
        maxConnectionAge(options.maxConnectionAgeSecs, SECONDS)

      if (options.maxConnectionAgeGraceSecs > -1L)
        maxConnectionAgeGrace(options.maxConnectionAgeGraceSecs, SECONDS)
    }
  }
}

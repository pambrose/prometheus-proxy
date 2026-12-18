package io.prometheus.proxy

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.grpc.ServerCredentials
import io.grpc.internal.GrpcUtil
import io.grpc.internal.ObjectPool
import io.grpc.internal.SharedResourcePool
import io.grpc.netty.GrpcHttp2ConnectionHandler
import io.grpc.netty.InternalProtocolNegotiator
import io.grpc.netty.InternalNettyServerCredentials
import io.grpc.netty.NettySslContextServerCredentials
import io.netty.channel.ChannelHandler
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.handler.ssl.NotSslRecordException
import io.netty.handler.ssl.SslContext
import io.netty.handler.ssl.SslHandler
import io.netty.handler.ssl.SslHandshakeTimeoutException
import io.netty.util.AsciiString
import io.prometheus.common.KeyedThrottles
import io.prometheus.common.Utils.causeChain
import io.prometheus.common.shownSummary
import io.prometheus.common.warnThrottled
import io.prometheus.proxy.ProxyServiceImpl.Companion.UNKNOWN_ADDRESS
import java.net.SocketAddress
import java.nio.channels.ClosedChannelException
import java.util.concurrent.Executor

/**
 * Why a TLS handshake on the agent port failed, its `reason` in `proxy_tls_handshake_failures_total`, whether its log
 * line is a WARN ([warns]) or a DEBUG, as a TCP health check's or a port scanner's connection is, and what the line
 * says of it ([detail]), the cause's own summary when null.
 */
internal enum class HandshakeFailure(
  val warns: Boolean,
  val detail: String? = null,
) {
  /**
   * The client didn't speak TLS, as an agent with TLS off doesn't. Its bytes, which NotSslRecordException's message
   * shows in hex, aren't worth a line.
   */
  NOT_TLS(warns = true, detail = "the client didn't speak TLS; is its TLS off?"),

  /**
   * One side refused the other: the agent's certificate missing or untrusted, the proxy's untrusted by the agent, or no
   * TLS version or cipher suite in common.
   */
  REFUSED(warns = true),

  /** The client sent no handshake within Netty's time for one, 10 seconds. */
  TIMEOUT(warns = false, detail = "the client sent no handshake in time"),

  /** The connection closed mid-handshake, from either side, the proxy's `handshakeTimeoutSecs` included. */
  CLOSED(warns = false, detail = "the connection closed first"),
  ;

  companion object {
    fun of(cause: Throwable): HandshakeFailure {
      val chain = cause.causeChain().toList()
      return when {
        chain.any { it is NotSslRecordException } -> NOT_TLS

        // A subclass of SSLHandshakeException, so before REFUSED.
        chain.any { it is SslHandshakeTimeoutException } -> TIMEOUT

        chain.any { it is ClosedChannelException } -> CLOSED

        else -> REFUSED
      }
    }
  }
}

/**
 * The agent port's failed TLS handshakes, which grpc-netty logs only at FINE and never tells a transport filter of, so
 * a proxy that authenticates agents by mutual TLS couldn't see the clients it refused (December 4 audit, #23). Each is
 * told to [onFailure], for `proxy_tls_handshake_failures_total`, and logged: at WARN, at most once a minute for each
 * client host, and twenty a minute in all for each reason ([warnings], a throttle for each reason, keyed by host), so a
 * scanner's flood of one reason can't hide an agent refused for another; else at DEBUG, as a reason that doesn't warn
 * ([HandshakeFailure.warns]) always is.
 */
internal class TlsHandshakes(
  private val warnings: KeyedThrottles<HandshakeFailure> = KeyedThrottles(HandshakeFailure::class),
  private val onFailure: (HandshakeFailure) -> Unit,
) {
  /**
   * The credentials of a Netty server, `NettyServerBuilder.forPort(port, credentials)`, that negotiates TLS with
   * [sslContext] as one given `sslContext()` does, watching each connection's handshake. Its handshakes' delegated
   * tasks run on [executorPool]'s executor, by default the one gRPC gives them, from the server's default executor's
   * pool, or with none, on the connection's event loop.
   *
   * gRPC takes a negotiator from Kotlin only this way, fixed: Kotlin casts what it passes to `protocolNegotiator()`, or
   * returns from a factory's `newNegotiator()`, to grpc-netty's package-private `ProtocolNegotiator`, which the JVM
   * refuses with an IllegalAccessError.
   */
  fun credentials(
    sslContext: SslContext,
    executorPool: ObjectPool<out Executor>? = SERVER_EXECUTOR_POOL,
  ): ServerCredentials {
    val tls = InternalNettyServerCredentials.toNegotiator(NettySslContextServerCredentials.create(sslContext))
    return InternalNettyServerCredentials.create(WatchingNegotiator(tls.newNegotiator(executorPool)))
  }

  /** Counts and logs a handshake from [remote] that failed with [cause]. */
  fun failed(
    remote: SocketAddress?,
    cause: Throwable,
  ) {
    val failure = HandshakeFailure.of(cause)
    onFailure(failure)
    val host = remote?.let(ProxyServerTransportFilter::displayHost) ?: UNKNOWN_ADDRESS
    // Built only once the line is logged, as most handshakes that fail, a scanner's, aren't.
    val message = { "A TLS handshake on the agent port from $host failed: ${failure.detail ?: cause.shownSummary}" }
    if (failure.warns)
      logger.warnThrottled(warnings[failure], host, message = message)
    else
      logger.debug(message)
  }

  private inner class WatchingNegotiator(
    private val tls: InternalProtocolNegotiator.ProtocolNegotiator,
  ) : InternalProtocolNegotiator.ProtocolNegotiator {
    override fun scheme(): AsciiString = tls.scheme()

    override fun newHandler(grpcHandler: GrpcHttp2ConnectionHandler): ChannelHandler =
      HandshakeWatch(tls.newHandler(grpcHandler))

    override fun close() = tls.close()
  }

  /**
   * Goes before the negotiator's handler, [next], which puts its SslHandler between the two once the connection is
   * active and gRPC's negotiation event comes. After passing on each of those, it looks for the SslHandler, and once
   * it's there, listens to its handshake and leaves the pipeline.
   */
  private inner class HandshakeWatch(
    private val next: ChannelHandler,
  ) : ChannelInboundHandlerAdapter() {
    override fun handlerAdded(ctx: ChannelHandlerContext) {
      ctx.pipeline().addAfter(ctx.name(), null, next)
    }

    override fun channelActive(ctx: ChannelHandlerContext) {
      ctx.fireChannelActive()
      watch(ctx)
    }

    override fun userEventTriggered(
      ctx: ChannelHandlerContext,
      evt: Any,
    ) {
      ctx.fireUserEventTriggered(evt)
      watch(ctx)
    }

    private fun watch(ctx: ChannelHandlerContext) {
      val sslHandler = ctx.pipeline().get(SslHandler::class.java)
      if (sslHandler != null && !ctx.isRemoved) {
        // Read now: a channel that closes before its address was read can't say it.
        val remote = ctx.channel().remoteAddress()
        sslHandler.handshakeFuture().addListener { handshake ->
          if (!handshake.isSuccess) failed(remote, handshake.cause())
        }
        ctx.pipeline().remove(this)
      }
    }
  }

  companion object {
    private val logger = logger {}

    // ServerImplBuilder's default executor pool, which a server without an executor() of its own gives its negotiator.
    private val SERVER_EXECUTOR_POOL = SharedResourcePool.forResource(GrpcUtil.SHARED_CHANNEL_EXECUTOR)
  }
}

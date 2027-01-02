package io.prometheus.agent

import io.grpc.EquivalentAddressGroup
import io.grpc.NameResolver
import io.grpc.Status
import io.grpc.StatusOr
import io.grpc.netty.NettyChannelBuilder
import io.prometheus.common.runCatchingNonFatal
import java.net.SocketAddress
import java.net.URI

/** Has the channel dial each address [lookUp] gives, in turn until one gets there ([ProxyNameResolver]). */
internal fun NettyChannelBuilder.dialEachOf(lookUp: () -> List<SocketAddress>) {
  // Deprecated in favor of a registry for the whole JVM, which an embedded agent's host shares
  @Suppress("DEPRECATION")
  nameResolverFactory(ProxyNameResolver.Factory(lookUp))
}

/**
 * Has a gRPC channel dial every address [lookUp] gives, in turn until one gets there, in place of its target's own,
 * which it never looks up. [lookUp] looks up an HTTP proxy's name ([HttpConnectProxy]), or a proxy's that gRPC refuses
 * ([lookedUpChannel]). gRPC's own resolver, given a `ProxyDetector`, takes one address from it, and can't look the HTTP
 * proxy's name up instead: it refuses one with an underscore, as a Compose service's can have.
 *
 * [lookUp] may block. It runs as the channel first connects, and again each time gRPC asks, as it does once every
 * address has failed, and when the agent tries again. What it throws fails the calls waiting for the channel.
 */
internal class ProxyNameResolver private constructor(
  private val authority: String,
  private val args: Args,
  private val lookUp: () -> List<SocketAddress>,
) : NameResolver() {
  // gRPC makes each call to a resolver in its synchronization context, and these two are read and set only there
  private var isLookingUp = false
  private var isShutDown = false

  private lateinit var listener: Listener2

  override fun getServiceAuthority() = authority

  override fun start(listener: Listener2) {
    this.listener = listener
    refresh()
  }

  override fun refresh() {
    if (isLookingUp || isShutDown)
      return
    isLookingUp = true
    checkNotNull(args.offloadExecutor) { "A channel gives its resolver an executor" }.execute {
      try {
        val result = ResolutionResult.newBuilder().setAddressesOrError(addresses()).build()
        args.synchronizationContext.execute {
          if (!isShutDown)
            listener.onResult2(result)
        }
      } finally {
        // Whatever the lookup threw, a JVM Error too, or the channel would never look the name up again
        args.synchronizationContext.execute { isLookingUp = false }
      }
    }
  }

  private fun addresses(): StatusOr<List<EquivalentAddressGroup>> =
    runCatchingNonFatal(lookUp).fold(
      onSuccess = { found -> StatusOr.fromValue(found.map { EquivalentAddressGroup(it) }) },
      onFailure = { e ->
        StatusOr.fromStatus(Status.UNAVAILABLE.withDescription("Unable to resolve the name to dial").withCause(e))
      },
    )

  override fun shutdown() {
    isShutDown = true
  }

  /** Makes a channel's resolver, whose authority is the channel's target's, as gRPC's own has it. */
  class Factory(
    private val lookUp: () -> List<SocketAddress>,
  ) : NameResolver.Factory() {
    override fun getDefaultScheme() = "dns"

    override fun newNameResolver(
      targetUri: URI,
      args: Args,
    ): NameResolver = ProxyNameResolver(targetUri.path.removePrefix("/"), args, lookUp)
  }
}

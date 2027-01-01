package io.prometheus.agent

import com.pambrose.common.dsl.GrpcDsl.channel
import com.pambrose.common.utils.TlsContext
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.grpc.LoadBalancerRegistry
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.grpc.NameResolverRegistry
import io.grpc.internal.DnsNameResolverProvider
import io.grpc.internal.PickFirstLoadBalancerProvider
import io.grpc.netty.NettyChannelBuilder
import io.prometheus.common.Utils.HostPort
import io.prometheus.common.isUrlHost
import java.net.InetAddress
import java.net.InetSocketAddress

private val logger = logger("io.prometheus.agent.ProxyChannel")

/** A channel to the proxy at [endpoint], or to the in-process one [inProcessServerName] names, if it does. */
internal fun proxyChannel(
  endpoint: HostPort,
  tlsContext: TlsContext,
  overrideAuthority: String,
  inProcessServerName: String,
  configure: ManagedChannelBuilder<*>.() -> Unit,
): ManagedChannel {
  registerPickFirst()
  val isInProcess = inProcessServerName.isNotEmpty()
  return if (isInProcess || isUrlHost(endpoint.host))
    channel(
      hostName = endpoint.host,
      port = endpoint.port,
      // Retry, which with no retry policy gives only transparent retries, makes gRPC buffer each message a call
      // sends until the call commits. A client stream commits once that buffer passes its per-RPC limit, counted
      // from the message sizes the transport reports, and the in-process transport reports none, so in-process
      // the agent's result streams kept every message they sent for the whole connection. In-process has no
      // network for a transparent retry to help with, so retry is on only for a real transport (November #43).
      enableRetry = !isInProcess,
      tlsContext = tlsContext,
      overrideAuthority = overrideAuthority,
      inProcessServerName = inProcessServerName,
    ) {
      if (this is NettyChannelBuilder)
        resolveWithDns()
      configure()
    }
  else
    lookedUpChannel(endpoint, tlsContext, overrideAuthority, configure = configure)
}

// gRPC looks for its DNS resolver and its pick_first load balancer in files under META-INF/services. Several of the
// agent's libraries have files of the same names, and an app packed into one JAR may keep only one of each, so an agent
// that connected in development couldn't once packed. So the agent brings what gRPC hasn't found. Its app's gRPC shares
// the JVM's registries, which stay as the app has them: the resolver goes to the agent's channel alone, and the load
// balancer, which a channel takes only from its registry, is added only where there's none.
@Suppress("DEPRECATION")
private fun NettyChannelBuilder.resolveWithDns() {
  if (NameResolverRegistry.getDefaultRegistry().getProviderForScheme("dns") == null)
    nameResolverFactory(DnsNameResolverProvider())
}

private fun registerPickFirst() {
  val registry = LoadBalancerRegistry.getDefaultRegistry()
  // The registry's own lock, so that agents started at once add one
  synchronized(registry) {
    if (registry.getProvider("pick_first") == null)
      registry.register(PickFirstLoadBalancerProvider())
  }
}

/**
 * A channel to [endpoint], whose name gRPC refuses before it looks it up, since a URL can't have it ([isUrlHost]), such
 * as `prom_proxy`, which a Docker Compose service or a container can be called. This one looks the name up with
 * [lookUp] as it connects, as gRPC does any other, and dials it through the HTTP proxy the JVM's own settings name, if
 * they do. [configure] can have it go through the agent's HTTP proxy instead.
 *
 * Neither gRPC nor Java can check a certificate for such a name, so TLS needs an [overrideAuthority].
 */
@Suppress("DEPRECATION")
internal fun lookedUpChannel(
  endpoint: HostPort,
  tlsContext: TlsContext,
  overrideAuthority: String,
  lookUp: (String) -> Array<InetAddress> = InetAddress::getAllByName,
  configure: ManagedChannelBuilder<*>.() -> Unit,
): ManagedChannel {
  logger.info { "Creating connection for gRPC server at ${endpoint.spec} using ${tlsContext.desc()}" }
  // The target gives the calls their authority, and nothing in it is looked up, as the resolver is the agent's
  val builder = NettyChannelBuilder.forTarget("dns:///${endpoint.spec}")
  val sslContext = tlsContext.sslContext
  if (sslContext != null) {
    builder.sslContext(sslContext)
  } else {
    builder.usePlaintext()
    logger.warn { "gRPC channel to ${endpoint.spec} uses plaintext: its traffic, a token included, isn't encrypted" }
  }
  if (overrideAuthority.isNotBlank())
    builder.overrideAuthority(overrideAuthority.trim())

  // nameResolverFactory is deprecated in favor of a registry for the whole JVM, which an embedded agent's host shares
  builder.nameResolverFactory(
    ProxyNameResolver.Factory {
      HttpConnectProxy.ofJvm(endpoint)?.addressesFor(endpoint, lookUp)
        ?: lookUp(endpoint.host).map { InetSocketAddress(it, endpoint.port) }
    },
  )
  return builder.apply(configure).build()
}

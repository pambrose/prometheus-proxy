@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import com.pambrose.common.dsl.GrpcDsl.attributes
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.grpc.Attributes
import io.grpc.Grpc
import io.grpc.ServerTransportFilter
import io.prometheus.Proxy
import io.prometheus.proxy.ProxyServiceImpl.Companion.UNKNOWN_ADDRESS
import java.net.InetSocketAddress
import java.net.SocketAddress

internal class ProxyServerTransportFilter(
  private val proxy: Proxy,
) : ServerTransportFilter() {
  override fun transportReady(attributes: Attributes): Attributes {
    val remoteAddress = attributes.get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR)?.let(::displayAddress) ?: UNKNOWN_ADDRESS
    return attributes {
      set(CONNECTION_KEY, AgentConnection(proxy, remoteAddress))
      setAll(attributes)
    }
  }

  // Null when the connection closed before its transport was ready, as one that fails its TLS handshake, or a port
  // probe, does: transportReady never ran, so there is no context to remove. The parameter is nullable for it; declared
  // non-null, the override threw a NullPointerException, which Netty logged at WARN for each such connection.
  override fun transportTerminated(attributes: Attributes?) {
    if (attributes == null) {
      logger.debug { "A connection closed before its transport was ready" }
      super.transportTerminated(null)
      return
    }
    attributes.get(CONNECTION_KEY)?.close()?.also { closed ->
      val context = proxy.removeAgentContext(closed.agentId, RemovalReason.TERMINATION)
      when {
        // Once the cleanup service has evicted it, the manager can't say whether it was announced.
        context == null -> logAlreadyRemoved(closed.agentId, closed.announced)

        // A connection that never made an authenticated call was never reported as connected.
        !context.announced -> logger.debug { "Closed unannounced connection $context" }

        else -> logger.info { "Disconnected from $context" }
      }
    } ?: logger.error { "Missing connection in transportTerminated()" }
    super.transportTerminated(attributes)
  }

  // The cleanup service evicted the context first, and logged that at INFO only for an announced agent, as this does. A
  // pending connection logged this at INFO, the noise October #4 removed elsewhere (November #4).
  private fun logAlreadyRemoved(
    agentId: String,
    announced: Boolean,
  ) {
    val message = "Agent $agentId already removed before transport terminated"
    if (announced) logger.info { message } else logger.debug { message }
  }

  companion object {
    private val logger = logger {}

    /** The connection a call came on, which transportReady made. */
    internal val CONNECTION_KEY: Attributes.Key<AgentConnection> = Attributes.Key.create("agent-connection")

    // host:port without a reverse DNS lookup (see displayHost), an IPv6 host in brackets.
    private fun displayAddress(address: SocketAddress): String =
      if (address is InetSocketAddress) {
        val host = displayHost(address)
        if (':' in host) "[$host]:${address.port}" else "$host:${address.port}"
      } else {
        displayHost(address)
      }

    // The host alone, without a reverse DNS lookup (hostString, not hostName), and any other address type (the
    // in-process transport's) as it prints itself.
    private fun displayHost(address: SocketAddress): String =
      if (address is InetSocketAddress) address.hostString else address.toString()

    // The host a log line names for [address], a connection's.
    internal fun hostOrUnknown(address: SocketAddress?): String = address?.let(::displayHost) ?: UNKNOWN_ADDRESS
  }
}

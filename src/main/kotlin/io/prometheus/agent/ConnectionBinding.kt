package io.prometheus.agent

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.grpc.Attributes
import io.grpc.ClientTransportFilter
import io.grpc.ManagedChannel
import io.prometheus.Agent
import java.io.IOException

/**
 * Keeps the calls of the [agent]'s [channel] on the connection the agent got its agentId on, by shutting the channel
 * down once it has made another.
 *
 * A connection can stop taking calls while its open streams go on (HTTP/2's GOAWAY), as one past the proxy's
 * `proxy.grpc.maxConnectionAgeSecs` does, and the channel then dials again for the next call by itself. A proxy with
 * its transport filter on knows an agent by its connection, so it refuses the agentId on another, and counts the call
 * in `proxy_binding_mismatches_total` as one agent posing as another. gRPC runs this filter before it hands a new
 * connection any call, so the one waiting for it never goes out.
 */
internal class ConnectionBinding(
  private val agent: Agent,
) : ClientTransportFilter() {
  /** The channel this filter is on, set once it's built, before its first call has it connect. */
  lateinit var channel: ManagedChannel

  @Volatile
  private var isBound = false

  /**
   * The agent has its agentId, so the channel may make no other connection. Until then any will do, as a channel
   * outlives a failed connect.
   */
  fun bind() {
    isBound = true
  }

  /** Why a running agent's call failed with [e], which says only that the channel was shut down if this did that. */
  fun causeOf(e: Throwable): Throwable = if (channel.isShutdown) retired() else e

  override fun transportReady(transportAttrs: Attributes): Attributes {
    if (isBound)
      retire()
    return transportAttrs
  }

  // Shutting the channel down fails the call waiting for another connection, and the open streams of the one the agent
  // has, so the agent connects again, on a channel EndpointFailover builds. Those failures are its own doing (see
  // cutShort), so the activity feed's disconnect gets the reason here. Runs on gRPC's thread, so it mustn't wait for
  // AgentGrpcService's grpcLock, which shutDownChannelLocked holds as it waits for that thread.
  private fun retire() {
    logger.info { "The connection to proxy at ${agent.proxyHost} takes no more calls; connecting again" }
    agent.currentConnection?.noteFailure(retired())
    // For its effect: it returns the channel
    val _ = channel.shutdownNow()
  }

  private fun retired() = IOException("The connection takes no more calls")

  companion object {
    private val logger = logger {}
  }
}

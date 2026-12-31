package io.prometheus.agent

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.grpc.Attributes
import io.grpc.ClientTransportFilter
import io.grpc.ConnectivityState.READY
import io.grpc.ConnectivityState.TRANSIENT_FAILURE
import io.grpc.ManagedChannel
import io.grpc.Status
import io.prometheus.Agent
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Keeps the calls of the [agent]'s [channel] on the connection the agent got its agentId on, by shutting the channel
 * down once it has made another in its place.
 *
 * A connection can stop taking calls while its open streams go on (HTTP/2's GOAWAY), as one past the proxy's
 * `proxy.grpc.maxConnectionAgeSecs` does, and the channel then dials again for the next call by itself. A proxy with
 * its transport filter on knows an agent by its connection, so it refuses the agentId on another, and counts the call
 * in `proxy_binding_mismatches_total` as one agent posing as another. gRPC runs this filter before it hands a new
 * connection any call, so the one waiting for it never goes out.
 *
 * Not every connection made after the agent's replaces it. With gRPC's Happy Eyeballs on (see AgentLauncher), the
 * channel dials a name's next address too when the first takes over 250 ms, keeps the first to answer, and closes the
 * other only 5 seconds later, so the other can still come up once the agent has its agentId. The channel is then ready,
 * on the agent's connection. When that takes no more calls, the channel stops being ready before it dials again.
 *
 * It also says when a connection the channel is still making holds the channel ([isHeld]).
 */
internal class ConnectionBinding(
  private val agent: Agent,
  private val timeSource: TimeSource,
) : ClientTransportFilter() {
  /** The channel this filter is on, set once it's built, before its first call has it connect. */
  lateinit var channel: ManagedChannel

  @Volatile
  private var isBound = false

  // How many connects in a row have timed out on the channel, and since when each has failed with every address down,
  // as gRPC sees it: null if the last one didn't. Only the agent's run loop reads and changes them.
  private var timedOutConnects = 0
  private var downSince: TimeMark? = null

  /**
   * Whether the channel may be held by a host that took its connection and then said nothing, as one that died just
   * then, or a firewall that answers for one that's down. gRPC sets no limit on that, and resetting the channel's
   * connect backoff does nothing for an address it's still connecting to, so the agent would wait on that connection
   * until it closed, though the proxy was back. Either of these says so, given the connect call's deadline, 0 or less
   * for none:
   *
   * - Two connects in a row have timed out. After one, gRPC may still be going through the name's addresses, which it
   *   goes on with in the next attempt, and starting over would begin at the first again.
   * - Every connect for as long as two deadlines has failed with every address down ([heldLimit]). Once each has
   *   failed, gRPC fails a connect at once, with the last failure, as it dials them all again behind it, and does so
   *   until one answers. So no connect times out on a connection a host has taken since, and nothing tells it from an
   *   address that's still down.
   */
  private fun isHeld(deadlineSecs: Long): Boolean =
    timedOutConnects >= 2 || downSince?.let { it.elapsedNow() >= heldLimit(deadlineSecs) } == true

  /** A connect on the channel failed with [e]. */
  fun connectFailed(e: Throwable) {
    val timedOut = Status.fromThrowable(e).code == Status.Code.DEADLINE_EXCEEDED
    timedOutConnects = if (timedOut) timedOutConnects + 1 else 0
    val isDown = channel.getState(false) == TRANSIENT_FAILURE
    downSince = if (isDown) downSince ?: timeSource.markNow() else null
  }

  /**
   * Has a channel that may be held ([isHeld], given [deadlineSecs]) let go of the connections it's making, look its
   * name up again, and dial from the first address on the next connect, as a new channel does, and returns whether it
   * did. A new one would log a WARN each time that it's plaintext, for as long as the proxy is down.
   */
  fun startOverIfHeld(deadlineSecs: Long): Boolean =
    isHeld(deadlineSecs).also { held ->
      if (held) {
        logger.debug { "Dialing the proxy at ${agent.proxyHost} from its first address again" }
        timedOutConnects = 0
        downSince = null
        channel.enterIdle()
      }
    }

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
    if (isBound && channel.getState(false) != READY)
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

    // Two of the connect call's deadlines, as two connects that time out take, but a minute at most, which it is at the
    // default, and with no deadline
    internal fun heldLimit(deadlineSecs: Long): Duration =
      if (deadlineSecs > 0) (2 * deadlineSecs).seconds.coerceAtMost(1.minutes) else 1.minutes
  }
}

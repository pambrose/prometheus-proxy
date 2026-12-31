package io.prometheus.proxy

import io.prometheus.Proxy
import kotlin.time.TimeSource
import kotlin.time.TimeSource.Monotonic

/**
 * One connection to the agent port, with the transport filter on, and the agent it stands for now, [agentContext].
 *
 * An agent opens a connection of its own each time it connects, so one that connects directly, or through a TCP load
 * balancer, has one context for its connection's whole life. A reverse proxy or a service mesh can keep its connection
 * to the proxy open instead, for the next agent, or the same one again, so a connect that comes after the connection's
 * agent has left, or been evicted, gets a new context ([agentForConnect]).
 *
 * @param remoteAddress the connection's remote address, which each of its contexts shows
 * @param clock where its contexts measure their activity, as [AgentContext]'s does
 */
internal class AgentConnection(
  private val proxy: Proxy,
  private val remoteAddress: String,
  private val clock: TimeSource = Monotonic,
) {
  private var closed = false

  @Volatile
  var agentContext = AgentContext(remoteAddress, clock = clock)
    private set

  init {
    // Pending until ProxyServerInterceptor sees the connection's first authenticated call: none has been made yet.
    proxy.agentContextManager.addAgentContext(agentContext, announce = false)
  }

  /**
   * Gives a connect the connection's context, or a new one in its place when its agent has gone. An agent that left is
   * removed only here, not as its stream ends, since the connection of one that connected directly closes then too,
   * which removes it. A connection that has closed gets no more, as nothing would remove them.
   */
  @Synchronized
  fun agentForConnect() {
    val current = agentContext
    if (closed || current.isUsable())
      return
    proxy.removeAgentContextIfCurrent(current, RemovalReason.TERMINATION)
    // Announced, as the connect it's for is an authenticated call.
    agentContext = AgentContext(remoteAddress, clock = clock).also { proxy.agentContextManager.addAgentContext(it) }
  }

  // Whether a connect may have this context: its agent wasn't evicted, and hasn't left or gone quiet.
  private fun AgentContext.isUsable() = isValid() && !hold.isOver(inactivityDuration, proxy.maxAgentInactivity)

  /** Notes that the connection has closed, and returns its context, for the caller to remove. */
  @Synchronized
  fun close(): AgentContext {
    closed = true
    return agentContext
  }
}

package io.prometheus.proxy

import kotlinx.coroutines.Job
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Which agent holds the connection an [AgentContext] stands for, with the transport filter on, where a connection is
 * one agent's.
 *
 * A reverse proxy or a service mesh that shares a connection among agents has them all given the one context, so the
 * calls that follow say whose it is: the first that names it binds it to the auth identity it presents ([admits]), and
 * the first registration to its launch ([register]). It stays that agent's until the agent leaves, which its request
 * stream's end tells, as every agent reads that stream for as long as it's connected; then the connection's next
 * connect gets a context of its own ([AgentConnection.agentForConnect]). Unused with the transport filter off, where
 * each connect has a context of its own, bound by [AgentContext.authIdentityName].
 */
internal class ConnectionHold {
  /** The auth identity the agent's calls present, empty with agent auth off, or null while no call has named it. */
  @get:Synchronized
  var identity: String? = null
    private set
  private var launchId: String? = null

  // What runs the agent's open streams of its scrape requests and of its path notices. requests is null with none open.
  private var requests: Job? = null
  private var notices: Job? = null

  // Whether the agent's scrape request stream has ended since it last registered.
  private var hasLeft = false

  /** Whether a call presenting [identity], empty with agent auth off, may act for the agent. The first one may. */
  @Synchronized
  fun admits(identity: String): Boolean = identity == (this.identity ?: identity.also { this.identity = it })

  /**
   * Whether the agent of [launchId], presenting [identity], may register: it's the first, or registers again, as it
   * does when it reconnects before its older streams have ended. The agent has left those, and would never get the
   * scrape requests and path notices they went on taking, so they end here, which isn't its leaving. What comes before
   * it opens its newer ones, once it has registered its paths, waits for those.
   */
  fun register(
    identity: String,
    launchId: String,
  ): Boolean {
    val older =
      synchronized(this) {
        if (!admits(identity) || launchId != (this.launchId ?: launchId))
          return false
        this.launchId = launchId
        hasLeft = false
        listOfNotNull(requests, notices).also {
          requests = null
          notices = null
        }
      }
    older.forEach { it.cancel() }
    return true
  }

  /** Notes the agent's scrape request stream, which [stream] runs, and ends its older one, if that's still open. */
  fun streamOpened(stream: Job) {
    synchronized(this) {
      hasLeft = false
      requests.also { requests = stream }
    }?.cancel()
  }

  /** Notes the agent's path notices stream, which [stream] runs, and ends its older one, if that's still open. */
  fun noticesOpened(stream: Job) {
    synchronized(this) { notices.also { notices = stream } }?.cancel()
  }

  /**
   * Notes the end of [stream], a scrape request stream: the agent has left, unless it has opened a newer one, or
   * registered again.
   */
  @Synchronized
  fun streamEnded(stream: Job) {
    if (requests === stream) {
      requests = null
      hasLeft = true
    }
  }

  /**
   * Whether the agent, last heard from [quietFor] ago, no longer holds the connection: it left, or went quiet, for
   * [maxQuiet] with its stream open, or for [STREAM_WAIT] before it opened one, as it registers all its paths first.
   * Never while no call has named it.
   */
  @Synchronized
  fun isOver(
    quietFor: Duration,
    maxQuiet: Duration,
  ): Boolean =
    when {
      hasLeft -> true
      requests != null -> quietFor > maxQuiet
      else -> identity != null && quietFor > STREAM_WAIT
    }

  companion object {
    // The most an agent may go without a call between connecting and opening its request stream. One that stops in
    // between leaves nothing that ends, and shouldn't keep the connection until it's evicted, a minute later.
    internal val STREAM_WAIT = 10.seconds
  }
}

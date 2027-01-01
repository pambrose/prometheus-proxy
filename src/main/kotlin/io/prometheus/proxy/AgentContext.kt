package io.prometheus.proxy

import com.pambrose.common.delegate.AtomicDelegates.atomicBoolean
import com.pambrose.common.delegate.AtomicDelegates.nonNullableReference
import com.pambrose.common.dsl.GuavaDsl.toStringElements
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.common.ScrapeResults
import io.prometheus.common.receiveCatchingWithin
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.grpc.PathNotice
import io.prometheus.grpc.PathRejectionCause
import io.prometheus.grpc.RegisterAgentRequest
import io.prometheus.proxy.relay.RelayPacer
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.Channel.Factory.CONFLATED
import kotlinx.coroutines.channels.Channel.Factory.UNLIMITED
import kotlinx.coroutines.channels.ClosedSendChannelException
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.concurrent.atomics.minusAssign
import kotlin.concurrent.atomics.update
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.time.TimeSource.Monotonic

/**
 * Represents a single connected agent on the proxy side.
 *
 * Each agent connection creates an [AgentContext] that holds the agent's identity (ID, name,
 * hostname), validity state, activity timestamps, and a queue of pending scrape requests.
 * The proxy writes scrape requests into the queue and the gRPC streaming RPC drains them.
 * When the agent disconnects or is evicted, the context is invalidated and all pending
 * requests are drained and closed.
 *
 * @param remoteAddr the remote address of the connected agent
 * @param authIdentityName the per-agent auth identity the agent connected as, or empty when unbound
 * @see AgentContextManager
 * @see ProxyPathManager
 */
internal class AgentContext(
  // Readable: the operational dashboard shows which machine an agent is actually on, which a self-reported
  // agentName cannot establish.
  val remoteAddr: String,
  // The per-agent auth identity the agent connected as. Recorded only when the transport filter is disabled,
  // where there is no transport-assigned agentId to bind later calls to. Empty when unbound -- auth disabled,
  // or a context created by the transport filter, which hold binds. Identity names are never empty, so "" can't
  // collide.
  val authIdentityName: String = "",
  // Where activity and request times are measured; injectable so tests advance time instead of sleeping, as
  // HttpClientCache and AgentPathManager do.
  private val clock: TimeSource = Monotonic,
  // Paces every dashboard update stream the agent opens, together, so a stream opened again starts no new burst
  // (RelayStreams). Injectable so a spec can record its waits.
  val relayPacer: RelayPacer = RelayPacer(),
) {
  val agentId = AGENT_ID_GENERATOR.incrementAndFetch().toString()

  /** Which agent holds the context's connection, with the transport filter on. */
  val hold = ConnectionHold()

  private val scrapeRequestQueue = ConcurrentLinkedQueue<ScrapeRequestWrapper>()

  // Admission counter for the per-agent backlog cap. Tracks the queue's contents, but is claimed atomically
  // before a request is queued, so concurrent writers cannot overshoot the cap.
  private val queuedCount = AtomicInt(0)
  private val scrapeRequestNotifier = Channel<Unit>(UNLIMITED)

  // The rejection cause this connection was last told for each path; see ProxyPathManager.rejectPath. Dies with
  // the connection, so a reconnect is told afresh.
  private val loggedPathRejections = ConcurrentHashMap<String, PathRejectionCause>()

  // The notices about paths other agents hold (see PathNotice) that its readPathNoticesFromProxy stream hasn't sent
  // yet, the latest for each path; see PathWaiters. Guarded by its own monitor, a leaf, since the path manager queues
  // them under pathMap. The signal wakes the stream; it's conflated, as one wake reads them all.
  private val pendingPathNotices = LinkedHashMap<String, PathNotice>()
  private val pathNoticeSignal = Channel<Unit>(CONFLATED)

  // Whether the unread notices filled up and the proxy has said so; see queuePathNotice. Cleared as the agent reads
  // them, so filling up again is said again. Guarded by pendingPathNotices' monitor.
  private var pathNoticesFull = false

  // When the context was created, i.e. when the agent connected, by [clock], which a wall clock set back or forward
  // doesn't move: the dashboard's uptime and proxy_agent_connection_duration_seconds read it. Measured from a
  // wall-clock Instant, both went to zero, or below, for an agent that connected before the wall clock was set back.
  private val connectMark = clock.markNow()
  private var lastActivityTimeMark: TimeMark by nonNullableReference(clock.markNow())
  private var lastRequestTimeMark: TimeMark by nonNullableReference(clock.markNow())

  // Whether the context is valid and whether it has been announced as a connected agent (see
  // AgentContextManager.announceAgentContext), as one state, so each changes knowing the other. As two flags, an
  // announcement that found the context valid just before a removal invalidated it still marked it announced just
  // after, and the removal, having read it unannounced, emitted no AgentDisconnected for the AgentConnected that
  // followed, and counted the eviction where the cleanup service didn't.
  private val state = AtomicReference(State.PENDING)

  private val valid: Boolean
    get() = state.load().isValid

  /**
   * True once the agent made its first authenticated call; until then the context is a pending connection. Fixed once
   * the context is invalidated, so whoever removed it reads what every other reader will.
   */
  val announced: Boolean
    get() = state.load().isAnnounced

  // Marks the context announced, returning true only for the call that did it, and never once it is invalidated.
  internal fun markAnnounced(): Boolean = state.compareAndSet(expectedValue = State.PENDING, newValue = State.ANNOUNCED)

  // Readable rather than private: the dashboard displays it to distinguish two runs of the same agent name.
  var launchId: String by nonNullableReference(UNASSIGNED)
    private set
  var hostName: String by nonNullableReference(UNASSIGNED)
    private set
  var agentName: String by nonNullableReference(UNASSIGNED)
    private set
  var consolidated: Boolean by atomicBoolean(false)
    private set

  /** Whether the agent reads the path notices stream, so the proxy keeps notices for it; see [queuePathNotice]. */
  var acceptsPathNotices: Boolean by atomicBoolean(false)
    private set

  /** Whether the agent ignores a keepalive on its scrape request stream, so the proxy sends it one while idle. */
  var acceptsStreamKeepalives: Boolean by atomicBoolean(false)
    private set

  /**
   * The auth identity the agent registered as, which the dashboard shows; empty with agent auth off. The agent's
   * scrapes count against the identity each path was registered under instead (`ScrapeRequestWrapper.identity`), since
   * nothing makes an agent call `registerAgent` before it registers paths.
   *
   * Separate from [authIdentityName]: that one is set only with the transport filter disabled, where it binds the
   * context to the identity, as [hold] does with the filter on, from the first call that names the agent. This one is
   * recorded at `registerAgent` in either mode, from the identity that call authenticated as, which a bound context's
   * `registerAgent` requires to be the one it's bound to.
   */
  var identityName: String by nonNullableReference("")
    private set

  /**
   * The agent's configured failover endpoints and which one this connection uses.
   *
   * Reported at registration, which is exactly when it changes: a failover is a reconnect, so an agent
   * appearing here on its secondary endpoint has, by definition, just failed over to this proxy. Empty
   * for an agent predating the fields, and a single entry for one with no failover configured.
   */
  var proxyEndpoints: List<String> by nonNullableReference([])
    private set

  var currentEndpointIndex: Int by nonNullableReference(0)
    private set

  internal val lastRequestDuration
    get() = lastRequestTimeMark.elapsedNow()

  val inactivityDuration
    get() = lastActivityTimeMark.elapsedNow()

  /** How long the agent has been connected, since the context was created. */
  val connectedFor: Duration
    get() = connectMark.elapsedNow()

  val scrapeRequestBacklogSize: Int
    get() = scrapeRequestQueue.size

  init {
    markActivityTime(true)
  }

  // Copies the fields as given: ProxyServiceImpl.registerAgent first cuts them to the proxy.internal limits, since each
  // is repeated for every path the agent serves (October #23).
  fun assignProperties(
    request: RegisterAgentRequest,
    identityName: String = "",
  ) {
    this.identityName = identityName
    launchId = request.launchId
    agentName = request.agentName
    hostName = request.hostName
    consolidated = request.consolidated
    acceptsPathNotices = request.pathNotices
    acceptsStreamKeepalives = request.streamKeepalives
    proxyEndpoints = request.proxyEndpointsList.toList()
    currentEndpointIndex = request.currentEndpointIndex
  }

  /**
   * Queues [scrapeRequest] for this agent unless [maxBacklog] requests are already queued.
   *
   * Returns false, without queueing, when the cap is reached, so one slow agent cannot pile up requests without
   * bound. Throws [ClosedSendChannelException] once the agent has disconnected, even when the cap is reached.
   */
  @Suppress("TooGenericExceptionCaught")
  suspend fun writeScrapeRequest(
    scrapeRequest: ScrapeRequestWrapper,
    maxBacklog: Int = Int.MAX_VALUE,
  ): Boolean {
    if (queuedCount.incrementAndFetch() > maxBacklog) {
      queuedCount -= 1
      // Writers failing on a closed channel hold a slot until their send throws, so on a disconnected agent the cap
      // can be reached with nothing queued. Report the disconnect rather than a full backlog, as the send would.
      if (scrapeRequestNotifier.isClosedForSend)
        throw ClosedSendChannelException("Agent $agentId disconnected")
      return false
    }
    scrapeRequestQueue.add(scrapeRequest)
    try {
      scrapeRequestNotifier.send(Unit)
    } catch (e: Exception) {
      // Release the slot only if this request was still queued; invalidate() may have drained it already.
      if (scrapeRequestQueue.remove(scrapeRequest))
        queuedCount -= 1
      throw e
    }
    return true
  }

  /**
   * Waits for the next scrape request, at most [idle], and takes it, or returns null once the context is invalidated,
   * or when [idle] passes with none, while it stays valid. A signal that comes as the wait ends isn't lost (see
   * receiveCatchingWithin), which would leave its request queued unread.
   */
  suspend fun readScrapeRequest(idle: Duration = Duration.INFINITE): ScrapeRequestWrapper? {
    while (true) {
      val signal = scrapeRequestNotifier.receiveCatchingWithin(idle) ?: return null
      if (signal.isClosed)
        return null
      scrapeRequestQueue.poll()?.let {
        queuedCount -= 1
        return it
      }
    }
  }

  fun isValid() = valid && !scrapeRequestNotifier.isClosedForReceive

  fun isNotValid() = !isValid()

  // Records that this connection was told [cause] for [path], returning true when that is news: the first
  // rejection of the path, or a different cause than last time. Once the memo holds MAX_REMEMBERED_REJECTIONS paths,
  // a new one isn't remembered and isn't news, so an agent sending new paths without end can't grow it without end
  // (October #4).
  fun recordRejection(
    path: String,
    cause: PathRejectionCause,
  ): Boolean {
    if (!loggedPathRejections.containsKey(path) && loggedPathRejections.size >= MAX_REMEMBERED_REJECTIONS)
      return false
    val previous = loggedPathRejections.put(path, cause)
    return previous != cause
  }

  // Forgets [path]'s rejection once it registers, so a conflict that re-forms later is reported again.
  fun forgetRejection(path: String) {
    loggedPathRejections.remove(path)
  }

  /**
   * Queues [notice] for the agent's path notices stream, in place of any unread notice for the same path.
   *
   * Returns false, without queueing, once the context is invalidated, or when [MAX_PENDING_PATH_NOTICES] other paths
   * are already waiting: an agent that stops reading them can't grow them without end. A notice dropped for that
   * leaves the agent showing a path another agent took as registered, so the first one is logged at WARN.
   */
  fun queuePathNotice(notice: PathNotice): Boolean {
    var justFilled = false
    val queued =
      synchronized(pendingPathNotices) {
        if (!valid)
          return false
        val room = notice.path in pendingPathNotices || pendingPathNotices.size < MAX_PENDING_PATH_NOTICES
        if (room) {
          pendingPathNotices[notice.path] = notice
        } else {
          justFilled = !pathNoticesFull
          pathNoticesFull = true
        }
        room
      }
    if (queued)
      pathNoticeSignal.trySend(Unit)
    else if (justFilled)
      logger.warn {
        "agentId $agentId (${shownValue(agentName)}) has $MAX_PENDING_PATH_NOTICES unread path notices, the most the " +
          "proxy keeps; dropping the one about /${shownValue(notice.path)}, and any more until the agent reads them"
      }
    return queued
  }

  // Drops [path]'s unread notice once the agent registers the path again, which makes the notice stale.
  fun forgetPathNotice(path: String) {
    synchronized(pendingPathNotices) { pendingPathNotices.remove(path) }
  }

  /**
   * Waits for unread path notices and takes them all, or returns null once the context is invalidated, or none once
   * [timeout] passes with no notice. A wake that comes as the wait ends isn't lost (see receiveCatchingWithin), which
   * left the notices unread until the next one woke it.
   */
  suspend fun awaitPathNotices(timeout: Duration = Duration.INFINITE): List<PathNotice>? {
    while (true) {
      val signal = pathNoticeSignal.receiveCatchingWithin(timeout) ?: return []
      if (signal.isClosed)
        return null
      val notices =
        synchronized(pendingPathNotices) {
          pathNoticesFull = false
          pendingPathNotices.values.toList().also { pendingPathNotices.clear() }
        }
      if (notices.isNotEmpty())
        return notices
    }
  }

  fun invalidate() {
    state.update { it.invalidated }
    scrapeRequestNotifier.close()
    pathNoticeSignal.close()
    synchronized(pendingPathNotices) { pendingPathNotices.clear() }
    // Drain any buffered scrape requests and FAIL them with an agent-disconnected result (not a bare
    // channel close) so a waiting HTTP handler's awaitCompleted() sees a truthful agent_disconnected instead of a
    // null result that submitScrapeRequest would mislabel as timed_out (finding 15).
    val failure = ProxyFailure.AGENT_DISCONNECTED
    generateSequence { scrapeRequestQueue.poll()?.also { queuedCount -= 1 } }.forEach { wrapper ->
      wrapper.complete(
        ScrapeResults(
          srAgentId = agentId,
          srScrapeId = wrapper.scrapeId,
          srStatusCode = failure.statusCode.value,
          srFailureReason = "Agent disconnected",
        ),
        failure,
      )
    }
  }

  fun markActivityTime(isRequest: Boolean) {
    val now = clock.markNow()
    lastActivityTimeMark = now

    if (isRequest)
      lastRequestTimeMark = now
  }

  // Logged as the agent connects, disconnects, or is removed or evicted, so the fields the agent reports are shown with
  // their control characters escaped: with its CR/LF intact, an agent name could forge log lines (November #16). They
  // aren't cut again here; ProxyServiceImpl.registerAgent cut them to proxy.internal.maxAgentFieldLength.
  override fun toString() =
    toStringElements {
      add("agentId", agentId)
      add("launchId", shownValue(launchId, 0))
      add("consolidated", consolidated)
      add("valid", valid)
      add("agentName", shownValue(agentName, 0))
      add("hostName", shownValue(hostName, 0))
      add("remoteAddr", remoteAddr)
      add("lastRequestDuration", lastRequestDuration)
    }

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (javaClass != other?.javaClass) return false
    other as AgentContext
    return agentId == other.agentId
  }

  override fun hashCode() = agentId.hashCode()

  // Valid or not, announced or not. A context starts valid and pending; it may be announced while valid, and is
  // invalidated once, keeping whether it was announced.
  private enum class State(
    val isValid: Boolean,
    val isAnnounced: Boolean,
  ) {
    PENDING(isValid = true, isAnnounced = false),
    ANNOUNCED(isValid = true, isAnnounced = true),
    INVALIDATED_PENDING(isValid = false, isAnnounced = false),
    INVALIDATED_ANNOUNCED(isValid = false, isAnnounced = true),
    ;

    val invalidated: State
      get() = if (isAnnounced) INVALIDATED_ANNOUNCED else INVALIDATED_PENDING
  }

  companion object {
    private val logger = logger {}

    /** An agent's name, its host's, and its launch ID, until it registers. */
    internal const val UNASSIGNED = "Unassigned"

    // Counts up from a random number, not 0, so an agentId one proxy gave out names no agent of the proxy that takes
    // its place: counted from 0, it named another agent there, whose context the first one's calls then acted on, with
    // the transport filter off. Below 2^52, so it stays a whole number in JSON and JavaScript, with room to count up.
    private val AGENT_ID_GENERATOR = AtomicLong(Random.nextLong(1L shl 48, 1L shl 52))

    // How many rejected paths one connection's memo keeps; see recordRejection.
    internal const val MAX_REMEMBERED_REJECTIONS = 1_000

    // How many paths' notices one connection holds unread; see queuePathNotice. An agent can lose every path at once,
    // up to proxy.internal.maxPathsPerAgent's default, and reads them as fast as they come.
    internal const val MAX_PENDING_PATH_NOTICES = 20_000
  }
}

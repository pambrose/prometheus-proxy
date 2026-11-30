/*
 * Copyright © 2026 Paul Ambrose
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.prometheus.proxy.relay

import io.ktor.http.HttpStatusCode
import io.prometheus.agent.dashboard.AgentSnapshot
import io.prometheus.common.ConfigVals
import io.prometheus.common.dashboard.ScrapeNowResult
import io.prometheus.grpc.DashboardRequest
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.ScrapeNowReply
import io.prometheus.grpc.dashboardRequest
import io.prometheus.grpc.scrapeNowRequest
import io.prometheus.proxy.dashboard.ProxyDashboardHtml.agentLabel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * What the proxy holds of the agents that relay their dashboards: for each launch, the agent now serving it, the
 * [RelayCopy] of its state while a viewer has the page open, the channel of requests to the agent, and the Scrape nows
 * waiting for an answer.
 *
 * One lock guards it all, and it is a leaf: nothing is called out while it is held. A channel is only ever sent to with
 * `trySend`, and what must wake someone (a [changes] emission, a waiting Scrape now) is done once the lock is released.
 *
 * A launch's entry outlives its agent: it is kept, disconnected, while a viewer has its page open, and for
 * [KEEP] after the last viewer left, at most [MAX_DISCONNECTED] of them, the oldest dropped first. Entries are swept
 * by `register`, `removed`, `viewers`, `tabs`, and `page`, so no timer runs. An evicted entry of a non-empty identity
 * leaves a tombstone for [KEEP], at most [MAX_TOMBSTONES_PER_IDENTITY] for each identity, the identity's own oldest
 * dropped first, so no other identity can take its launch by pushing it out. An entry's identity is pinned for its
 * whole life, so a launch ID can't be taken over by an agent of another identity, as long as the entry or its
 * tombstone is kept.
 *
 * The relay is up while the agent has a current request channel ([openRequests]) and a current update generation
 * ([openUpdates]), and neither has ended. A generation is never 0, which marks none.
 *
 * The copies share one total, [maxTotalBytes], as [RelayFootprint] estimates what each holds, so what the proxy holds
 * is bounded in all, not only for each agent: every copy counts, connected or not, the state it shows and one being
 * built beside it. A copy that would grow past what the total leaves has the registry let go of disconnected launches'
 * copies, those nobody watches first, the longest idle first, then those still watched, the longest idle first, whose
 * pages then say the proxy let go of the agent's state ([Page.released]); and past that the growing copy is held in
 * part ([RelayCopy.truncated]), as one past its own budget is. A connected agent's copy that a page shows is never let
 * go of for another's, and no stream ends for it. What each copy holds is counted under the lock, after each update it
 * applies ([heldBytes]), and let go of with it, whenever it is dropped.
 *
 * @param limits the longest each kind of agent-supplied string is kept
 * @param maxPaths the most paths a copy holds, where 0 is unlimited
 * @param maxCopyBytes the most a copy holds, as [RelayFootprint] estimates it (see [RelayCopy])
 * @param maxTotalBytes the most every copy holds together, as [RelayFootprint] estimates it,
 *   `proxy.dashboard.agentScreensMaxMBytes`
 */
internal class AgentRelayRegistry(
  limits: RelayFieldLimits,
  private val maxPaths: Int,
  private val clock: Clock = Clock.System,
  private val maxCopyBytes: Long = RelayLimits.MAX_COPY_BYTES,
  private val maxTotalBytes: Long = Long.MAX_VALUE,
) {
  /**
   * A connected launch's tab on the screens page: its [title], which adds the start of the launch ID to the agent's
   * [name] while another connected tab has the same name, and the [name], which a link into the page names it by.
   */
  data class Tab(
    val launch: String,
    val title: String,
    val relayUp: Boolean,
    val name: String,
  )

  /**
   * A launch's page: what its copy shows, whether the agent is there to update it, whether the copy holds only part
   * of the agent's state ([RelayCopy.truncated]), and whether the registry let go of a disconnected agent's copy to
   * make room for another's ([released]).
   */
  data class Page(
    val title: String,
    val snapshot: AgentSnapshot?,
    val connected: Boolean,
    val relayUp: Boolean,
    val stateAt: Instant?,
    val version: Long,
    val truncated: Boolean = false,
    val released: Boolean = false,
  )

  private class Entry(
    val launch: String,
    val identity: String,
    var name: String,
    var agentId: String?,
    var idleSince: Instant,
  ) {
    // The current update stream's generation, 0 for none.
    var generation = 0L
    var requests: Channel<DashboardRequest>? = null
    var copy: RelayCopy? = null

    // What [copy] holds, as the total last counted it.
    var copyBytes = 0L

    // Whether the registry let go of the copy of this disconnected launch for another's room.
    var released = false
    var version = 0L

    val connected: Boolean get() = agentId != null

    val relayUp: Boolean get() = requests != null && generation != 0L
  }

  private class Tombstone(
    val identity: String,
    val droppedAt: Instant,
  )

  private class Pending(
    val agentId: String,
    val reply: CompletableDeferred<ScrapeNowResult>,
  )

  // What is done after the lock is released.
  private class Effects {
    val changed = mutableListOf<String>()
    val done = mutableListOf<Pair<CompletableDeferred<ScrapeNowResult>, ScrapeNowResult>>()
  }

  private val lock = Any()
  private val byLaunch = LinkedHashMap<String, Entry>()
  private val byAgent = HashMap<String, Entry>()
  private val tombstones = LinkedHashMap<String, Tombstone>()
  private val pending = HashMap<Long, Pending>()

  // The open sockets of each launch's page as last told, those of a launch not yet registered included, so an agent
  // that registers while its page is open, as after a proxy restart, is told to watch.
  private var sockets: Map<String, Int> = emptyMap()

  // What the copies hold together, as each was last counted.
  private var held = 0L
  private var lastGeneration = 0L
  private var lastRequestId = 0L
  private val cut = RelayCut(limits)

  // A change is a launch to look at again, not a state: a subscriber too slow to keep up loses the oldest launches
  // named, and every page it shows is read whole (with its version) when it does look. tryEmit never suspends.
  private val changeFlow =
    MutableSharedFlow<String>(extraBufferCapacity = CHANGE_BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)

  /** A launch whose page changed. */
  val changes: Flow<String> = changeFlow.asSharedFlow()

  /**
   * What the copies hold together, as [RelayFootprint] estimates it: at most [maxTotalBytes], but for a copy's header
   * and settings past what the total leaves it alone, a message's worth each at most, as a copy's own budget allows.
   */
  val heldBytes: Long get() = synchronized(lock) { held }

  /**
   * Registers [agentId] as the agent serving [launch]; false when the launch ID isn't one, or an entry (or the
   * tombstone of one) of another identity holds it. An agent of the same identity takes the launch over: the newest
   * context wins.
   */
  fun register(
    agentId: String,
    launch: String,
    name: String,
    identity: String,
  ): Boolean {
    if (!LAUNCH_ID.matches(launch)) return false
    val fx = Effects()
    val accepted =
      synchronized(lock) {
        sweep(fx)
        val held = byLaunch[launch]
        val tomb = tombstones[launch]
        if (heldByAnother(held, tomb, identity)) {
          false
        } else {
          takeLaunch(held, agentId, launch, name, identity, fx)
          true
        }
      }
    flush(fx)
    return accepted
  }

  // Whether the launch is held, or was held until lately, by an identity other than the one registering.
  private fun heldByAnother(
    held: Entry?,
    tomb: Tombstone?,
    identity: String,
  ): Boolean =
    if (held != null) {
      held.identity.isNotEmpty() && held.identity != identity
    } else {
      tomb != null && tomb.identity != identity
    }

  private fun takeLaunch(
    held: Entry?,
    agentId: String,
    launch: String,
    name: String,
    identity: String,
    fx: Effects,
  ) {
    // An agent ID serves one launch: a registration under a new launch lets go of the old one.
    byAgent[agentId]?.takeIf { it.launch != launch }?.also { disconnect(it, fx) }
    // A page already open is counted in sockets, so the new entry's first request channel queues the watch.
    val entry =
      held ?: Entry(launch, identity, "", null, clock.now()).also {
        byLaunch[launch] = it
        tombstones.remove(launch)
      }
    // The old connection's state isn't shown as the new one's when nobody was watching it.
    if (socketsOf(entry) == 0) dropCopy(entry)
    entry.released = false
    entry.takeIf { it.agentId != agentId }?.also { disconnect(it, fx) }
    entry.name = cut.field(name)
    entry.agentId = agentId
    byAgent[agentId] = entry
    bump(entry, fx)
  }

  /** [agentId]'s connection ended: its launch is disconnected, and its Scrape nows fail. */
  fun removed(agentId: String) {
    val fx = Effects()
    synchronized(lock) {
      byAgent[agentId]?.also { disconnect(it, fx) }
      sweep(fx)
    }
    flush(fx)
  }

  /** A new channel of requests to [agentId], the previous one closed; null for an agent not registered. */
  fun openRequests(agentId: String): ReceiveChannel<DashboardRequest>? {
    val fx = Effects()
    val channel =
      synchronized(lock) {
        byAgent[agentId]?.let { entry ->
          entry.requests?.close()
          // What was asked of the old channel is never answered.
          failPending(agentId, fx, "The agent's dashboard relay restarted")
          val fresh = Channel<DashboardRequest>(REQUEST_CAPACITY)
          entry.requests = fresh
          if (socketsOf(entry) > 0) fresh.trySend(WATCH)
          bump(entry, fx)
          fresh
        }
      }
    flush(fx)
    return channel
  }

  /** A new generation of [agentId]'s update stream; an older stream's updates are refused from now on. */
  fun openUpdates(agentId: String): Long {
    val fx = Effects()
    val generation =
      synchronized(lock) {
        // An agent not registered gets a generation nothing is applied under, and none is kept.
        byAgent[agentId]?.let { entry ->
          (++lastGeneration).also {
            entry.generation = it
            bump(entry, fx)
          }
        } ?: 0L
      }
    flush(fx)
    return generation
  }

  /**
   * Applies what [agentId]'s update stream of [generation] sent: a Scrape now's reply to the one waiting for it, or a
   * state's part to the launch's copy. False when the stream should end: it was superseded, the agent is gone, or the
   * copy refuses the update.
   */
  fun apply(
    agentId: String,
    generation: Long,
    update: DashboardUpdate,
  ): Boolean {
    val fx = Effects()
    val accepted =
      synchronized(lock) {
        val entry = byAgent[agentId]
        when {
          entry == null || generation == 0L || entry.generation != generation -> false
          update.hasScrapeNow() -> answer(agentId, update.scrapeNow, fx)
          else -> applyState(entry, update, fx)
        }
      }
    flush(fx)
    return accepted
  }

  /**
   * The request stream [requests] of [agentId] ended: when it is the current one, the relay is down, though the launch
   * stays connected, and the Scrape nows waiting on the agent fail at once. A superseded stream's end does nothing.
   */
  fun requestsEnded(
    agentId: String,
    requests: ReceiveChannel<DashboardRequest>,
  ) {
    val fx = Effects()
    synchronized(lock) {
      byAgent[agentId]?.takeIf { it.requests === requests }?.also {
        it.requests?.close()
        it.requests = null
        failPending(agentId, fx, "The agent's dashboard relay ended")
        bump(it, fx)
      }
    }
    flush(fx)
  }

  /** The update stream of [generation] of [agentId] ended: when it is the current one, the relay is down. */
  fun updatesEnded(
    agentId: String,
    generation: Long,
  ) {
    val fx = Effects()
    synchronized(lock) {
      byAgent[agentId]?.takeIf { generation != 0L && it.generation == generation }?.also {
        it.generation = 0L
        bump(it, fx)
      }
    }
    flush(fx)
  }

  /**
   * The open sockets of each launch's page: `watch` goes to the agent with the first one, and `unwatch` with the last,
   * whose copy a connected agent's launch then lets go of. A launch not named has none, and one not registered yet is
   * watched as its agent registers.
   */
  fun viewers(socketsByLaunch: Map<String, Int>) {
    val fx = Effects()
    synchronized(lock) {
      val before = sockets
      sockets = socketsByLaunch.toMap()
      byLaunch.values.forEach { watchers(it, before[it.launch] ?: 0, socketsOf(it), fx) }
      sweep(fx)
    }
    flush(fx)
  }

  /**
   * Has the agent serving [launch] scrape [path] for [client], and waits up to [timeout] for its summary. Refused
   * when the launch isn't a connected, relayed one, the agent's queue is full, it goes before it answers, or it
   * doesn't answer in time.
   */
  suspend fun scrapeNow(
    launch: String,
    path: String,
    client: String,
    timeout: Duration = DEFAULT_SCRAPE_TIMEOUT,
  ): ScrapeNowResult {
    val reply = CompletableDeferred<ScrapeNowResult>()
    val (id, refused) = synchronized(lock) { enqueue(launch, path, client, reply) }
    if (refused != null) return refused
    try {
      return withTimeoutOrNull(timeout) { reply.await() }
        ?: if (synchronized(lock) { pending.remove(id) } == null) {
          // The reply was taken as the timeout fired: its result is on its way.
          reply.await()
        } else {
          ScrapeNowResult.Refused(HttpStatusCode.GatewayTimeout, "The agent didn't answer in time")
        }
    } finally {
      // A wait that was cancelled leaves nothing behind.
      synchronized(lock) { pending.remove(id) }
    }
  }

  /** The tabs of connected agents, by title. */
  fun tabs(): List<Tab> {
    val fx = Effects()
    val tabs =
      synchronized(lock) {
        sweep(fx)
        val counts = labelCounts()
        byLaunch.values
          .filter { it.connected }
          .map { Tab(it.launch, titleOf(it, counts), relayUp = it.relayUp, name = agentLabel(it.name)) }
          .sortedBy { it.title }
      }
    flush(fx)
    return tabs
  }

  /** [launch]'s page, or null when it isn't kept. */
  fun page(launch: String): Page? {
    val fx = Effects()
    val page =
      synchronized(lock) {
        sweep(fx)
        byLaunch[launch]?.let {
          Page(
            title = titleOf(it, labelCounts()),
            snapshot = it.copy?.snapshot,
            connected = it.connected,
            relayUp = it.relayUp,
            stateAt = it.copy?.stateAt,
            version = it.version,
            truncated = it.copy?.truncated == true,
            released = it.released,
          )
        }
      }
    flush(fx)
    return page
  }

  /** True while [launch]'s agent is connected and its relay is up. */
  fun isRelayed(launch: String): Boolean = synchronized(lock) { byLaunch[launch]?.relayUp == true }

  // The open sockets of the entry's page, as last told.
  private fun socketsOf(entry: Entry): Int = sockets[entry.launch] ?: 0

  // How many connected tabs carry each label.
  private fun labelCounts(): Map<String, Int> =
    byLaunch.values.filter { it.connected }.groupingBy { agentLabel(it.name) }.eachCount()

  // The title of the launch's tab, with the start of its ID when another connected tab has the same name.
  private fun titleOf(
    entry: Entry,
    counts: Map<String, Int>,
  ): String {
    val title = agentLabel(entry.name)
    val others = (counts[title] ?: 0) - if (entry.connected) 1 else 0
    return if (others > 0) "$title (${entry.launch.take(SHORT_LAUNCH)})" else title
  }

  private fun bump(
    entry: Entry,
    fx: Effects,
  ) {
    entry.version++
    fx.changed += entry.launch
  }

  // Makes the entry's agent let go of it: its requests and waiting Scrape nows end, and its copy lets go of a full
  // state no stream will end now.
  private fun disconnect(
    entry: Entry,
    fx: Effects,
  ) {
    val agentId = entry.agentId ?: return
    byAgent.remove(agentId)
    entry.agentId = null
    entry.generation = 0L
    entry.requests?.close()
    entry.requests = null
    entry.idleSince = clock.now()
    entry.copy?.dropUnfinished()
    recount(entry)
    failPending(agentId, fx)
    bump(entry, fx)
  }

  // Lets go of the entry's copy, and of what it held in the total.
  private fun dropCopy(entry: Entry) {
    held -= entry.copyBytes
    entry.copyBytes = 0L
    entry.copy = null
  }

  // Counts in the total what the entry's copy holds now.
  private fun recount(entry: Entry) {
    val bytes = entry.copy?.bytes ?: 0L
    held += bytes - entry.copyBytes
    entry.copyBytes = bytes
  }

  // The copies the registry lets go of for another's room, in order: disconnected launches' that nobody watches, the
  // longest idle first, then those still watched, the longest idle first. A connected agent's is never one.
  private fun spareCopies(): List<Entry> =
    byLaunch.values
      .filter { !it.connected && it.copy != null }
      .sortedWith(compareBy({ socketsOf(it) > 0 }, { it.idleSince }))

  // Lets go of a disconnected launch's copy for another's room; its page says so.
  private fun release(
    entry: Entry,
    fx: Effects,
  ) {
    dropCopy(entry)
    entry.released = true
    bump(entry, fx)
  }

  private fun failPending(
    agentId: String,
    fx: Effects,
    reason: String = "The agent disconnected",
  ) {
    pending.entries.removeAll { (_, waiting) ->
      (waiting.agentId == agentId).also {
        if (it) {
          fx.done += waiting.reply to ScrapeNowResult.Refused(HttpStatusCode.ServiceUnavailable, reason)
        }
      }
    }
  }

  // The entry's page went from [before] open sockets to [count].
  private fun watchers(
    entry: Entry,
    before: Int,
    count: Int,
    fx: Effects,
  ) {
    when {
      before == 0 && count > 0 -> {
        entry.requests?.trySend(WATCH)
      }

      before > 0 && count == 0 -> {
        entry.idleSince = clock.now()
        entry.requests?.trySend(UNWATCH)
        if (entry.connected) {
          dropCopy(entry)
          bump(entry, fx)
        }
      }
    }
  }

  private fun applyState(
    entry: Entry,
    update: DashboardUpdate,
    fx: Effects,
  ): Boolean {
    if (isStale(entry, update)) return true
    val copy = entry.copy ?: RelayCopy(cut, maxPaths, clock, maxCopyBytes).also { entry.copy = it }
    val before = copy.snapshot
    val accepted = copy.apply(update, Allowance(entry, fx))
    recount(entry)
    // Each change the copy shows is a new snapshot.
    if (accepted && copy.snapshot !== before) bump(entry, fx)
    return accepted
  }

  // What the total leaves [entry]'s copy as it applies an update: what the other copies don't hold, counting the copy's
  // own as it was before the update, with room made by letting go of the copies the registry can spare.
  private inner class Allowance(
    private val entry: Entry,
    private val fx: Effects,
  ) : RelayAllowance {
    // Whether a call let go of every copy the registry could spare, so none is left for the rest of the update: a copy
    // past the total asks for each row it refuses, and the copies aren't looked through again for each.
    private var spent = false

    override fun room(): Long = maxTotalBytes - (held - entry.copyBytes)

    override fun makeRoom(wanted: Long) {
      if (spent) return
      val spare = spareCopies().iterator()
      while (room() < wanted && spare.hasNext()) release(spare.next(), fx)
      spent = room() < wanted
    }
  }

  // A state still in flight when the last viewer left isn't held; and with no copy, only the start of a full state
  // makes one, anything else is from before it was dropped.
  private fun isStale(
    entry: Entry,
    update: DashboardUpdate,
  ): Boolean {
    if (entry.copy != null) return false
    return (socketsOf(entry) == 0 && entry.connected) || !update.hasStart()
  }

  // The reply to a Scrape now goes to the one waiting for it, if the agent it was sent to is the one answering.
  private fun answer(
    agentId: String,
    reply: ScrapeNowReply,
    fx: Effects,
  ): Boolean {
    pending[reply.requestId]?.takeIf { it.agentId == agentId }?.also {
      // The result first, so one that throws leaves the waiter to its timeout with nothing half done.
      val result = resultOf(reply)
      pending.remove(reply.requestId)
      fx.done += it.reply to result
    }
    return true
  }

  private fun resultOf(reply: ScrapeNowReply): ScrapeNowResult =
    if (reply.hasSummary()) {
      ScrapeNowResult.Done(RelayDecoder.summaryOf(reply.summary, cut))
    } else {
      val status = reply.refusedStatus
      ScrapeNowResult.Refused(
        if (status in MIN_REFUSED..MAX_REFUSED) HttpStatusCode.fromValue(status) else HttpStatusCode.BadGateway,
        cut.text(reply.refusedReason),
      )
    }

  // Sends the request, and returns its ID, or the refusal when it can't be sent.
  private fun enqueue(
    launch: String,
    path: String,
    client: String,
    reply: CompletableDeferred<ScrapeNowResult>,
  ): Pair<Long, ScrapeNowResult?> {
    val entry = byLaunch[launch]
    val requests = entry?.takeIf { it.relayUp }?.requests
    val agentId = entry?.agentId
    if (requests == null || agentId == null) return 0L to unavailable(entry?.connected == true)
    if (pending.values.count { it.agentId == agentId } >= MAX_PENDING) return 0L to tooMany()
    val id = ++lastRequestId
    val request =
      dashboardRequest {
        scrapeNow =
          scrapeNowRequest {
            requestId = id
            this.path = path
            this.client = client
          }
      }
    pending[id] = Pending(agentId, reply)
    val sent = requests.trySend(request)
    if (!sent.isSuccess) pending.remove(id)
    return id to
      when {
        sent.isSuccess -> null
        sent.isClosed -> unavailable()
        else -> tooMany()
      }
  }

  private fun tooMany() =
    ScrapeNowResult.Refused(HttpStatusCode.TooManyRequests, "The agent has too many requests waiting")

  private fun unavailable(connected: Boolean = false) =
    ScrapeNowResult.Refused(
      HttpStatusCode.ServiceUnavailable,
      if (connected) "The agent's dashboard relay is down" else "The agent isn't connected",
    )

  // Drops what has been kept too long: disconnected entries nobody has watched for KEEP, and the oldest past the cap.
  private fun sweep(fx: Effects) {
    val now = clock.now()
    val gone =
      byLaunch.values.filter { !it.connected && socketsOf(it) == 0 && now - it.idleSince >= KEEP }.toMutableList()
    val kept = byLaunch.values.filter { !it.connected && it !in gone }
    val excess = kept.size - MAX_DISCONNECTED
    if (excess > 0) gone += kept.filter { socketsOf(it) == 0 }.sortedBy { it.idleSince }.take(excess)
    gone.forEach {
      dropCopy(it)
      byLaunch.remove(it.launch)
      if (it.identity.isNotEmpty()) tombstone(it, now)
      fx.changed += it.launch
    }
    dropOldTombstones(now)
  }

  // Oldest first, since a tombstone is put at the end.
  private fun dropOldTombstones(now: Instant) {
    val old = tombstones.entries.iterator()
    while (old.hasNext() && now - old.next().value.droppedAt >= KEEP) old.remove()
  }

  // Leaves a tombstone of the entry, dropping its identity's oldest when the identity is over its quota.
  private fun tombstone(
    entry: Entry,
    now: Instant,
  ) {
    tombstones.remove(entry.launch)
    tombstones[entry.launch] = Tombstone(entry.identity, now)
    val own = tombstones.entries.filter { it.value.identity == entry.identity }
    own.take((own.size - MAX_TOMBSTONES_PER_IDENTITY).coerceAtLeast(0)).forEach { tombstones.remove(it.key) }
  }

  private fun flush(fx: Effects) {
    fx.done.forEach { (reply, result) -> reply.complete(result) }
    fx.changed.forEach { changeFlow.tryEmit(it) }
  }

  companion object {
    /**
     * A registry of the [proxy]'s settings: each kind of relayed string's limit as [RelayFieldLimits.of] reads it from
     * `proxy.internal`, at most [RelayLimits.TEXT] characters, its `maxPathsPerAgent`, whose 0 is unlimited, and the
     * copies' total, `proxy.dashboard.agentScreensMaxMBytes`.
     */
    fun of(
      proxy: ConfigVals.Proxy2,
      clock: Clock = Clock.System,
    ): AgentRelayRegistry =
      AgentRelayRegistry(
        RelayFieldLimits.of(proxy.internal),
        proxy.internal.maxPathsPerAgent,
        clock,
        maxTotalBytes = proxy.dashboard.agentScreensMaxMBytes * BYTES_PER_MBYTE,
      )

    /** The most disconnected launches kept. */
    const val MAX_DISCONNECTED = 100

    /** The most tombstones kept of launches one identity held. */
    const val MAX_TOMBSTONES_PER_IDENTITY = 1_000
    private const val MAX_PENDING = 32
    private const val REQUEST_CAPACITY = 64
    private const val CHANGE_BUFFER = 256
    private const val SHORT_LAUNCH = 6
    private const val MIN_REFUSED = 400
    private const val MAX_REFUSED = 599
    private const val BYTES_PER_MBYTE = 1024L * 1024L
  }
}

/** How long a disconnected launch is kept after its last viewer left. */
private val KEEP = 10.minutes
private val DEFAULT_SCRAPE_TIMEOUT = 12.seconds

/** What a launch ID the proxy accepts is: an agent's own are 15 random alphanumerics. */
internal val LAUNCH_ID = Regex("^[A-Za-z0-9_-]{1,64}$")
private val WATCH = dashboardRequest { watch = com.google.protobuf.Empty.getDefaultInstance() }
private val UNWATCH = dashboardRequest { unwatch = com.google.protobuf.Empty.getDefaultInstance() }

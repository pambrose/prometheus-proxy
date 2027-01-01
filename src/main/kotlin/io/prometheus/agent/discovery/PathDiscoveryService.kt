package io.prometheus.agent.discovery

import io.prometheus.common.summary
import io.prometheus.common.AgentValues.shownMessage
import io.prometheus.common.ShownThrowable
import io.prometheus.common.runCatchingNonFatal
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.agent.AgentPathManager
import io.prometheus.agent.ShownFailure
import io.prometheus.common.Utils.failureKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import io.prometheus.agent.AgentActivityKind
import io.prometheus.agent.AgentActivityLog

/**
 * Polls a [PathDiscoverySource] on an interval and reconciles the agent's discovered paths.
 *
 * Launched by [io.prometheus.Agent] as a per-connection task, so it starts on each connect and is cancelled on
 * disconnect. A connect clears every path but one another agent took over, and registers the static ones, and the
 * first tick registers the discovered set again. A successful read, an empty one included, is reconciled and kept as
 * the last good read. A failed read is logged, and the last good read is reconciled instead: a no-op while its paths
 * are still registered, and it registers them again after a reconnect cleared them, so an agent that reconnects while
 * the file is unreadable still serves the paths it last read (November #11). The agent keeps one instance across
 * connections, so the last good read outlives a reconnect; before the first one, a failed read reconciles nothing.
 *
 * A read that outlasts its limit, as one from a network mount whose server is away can for good, counts as failed, but
 * goes on, on a thread of its own, and holds up neither the connection's end nor the agent's stop ([readSource]).
 *
 * @param pathManager the manager whose discovered paths are reconciled
 * @param source the discovery source to poll
 * @param intervalSecs seconds between poll-and-reconcile ticks (and the full-resync interval)
 * @see PathDiscoverySource
 * @see io.prometheus.agent.AgentPathManager.reconcileDiscoveredPaths
 */
internal class PathDiscoveryService(
  private val pathManager: AgentPathManager,
  private val source: PathDiscoverySource,
  private val intervalSecs: Int,
  // The agent dashboard's activity feed, when the dashboard is on, told of a failure when it is new or changes, and of
  // the read that works after it.
  private val activityLog: AgentActivityLog? = null,
  // How long a read has, unless the last one took longer (see readSource); shorter in tests.
  private val readLimit: Duration = READ_LIMIT,
  // Told how each reconcile went, for the agent's metrics: true for a success.
  private val onReconcile: (succeeded: Boolean) -> Unit = {},
) {
  // The last reconcile's failure, as the agent's dashboard shows it, or null after a success, and what tells whether
  // the next is news; see noteFailure. Volatile, since the dashboard reads it from another thread.
  private class LastFailure(
    val shown: ShownFailure,
    // The last failure since a success that wasn't an OverdueReadException, as Utils.failureKey gives it, or null
    val key: String?,
    // Whether there was an OverdueReadException since a success
    val wasOverdue: Boolean,
  )

  // Why a tick failed whose read hadn't ended
  private class OverdueReadException :
    IOException("A read of the discovery file hasn't returned, as when its mount doesn't answer")

  @Volatile
  private var lastFailure: LastFailure? = null

  // Whether the last reconcile failed, which the next that works says it recovered from. Kept across connections, as
  // lastFailure isn't: the last connection's failure is still the log's and the activity feed's newest word on
  // discovery. Volatile, as each connection's loop may run on another thread.
  @Volatile
  private var failedLast = false

  // The paths the source last read successfully, or null before the first good read. The live path map can't be the
  // last-known-good set: every connect clears it, so a reconnect while the file was unreadable registered nothing.
  // Volatile, since the agent's dashboard reads it from another thread.
  @Volatile
  private var lastGoodPaths: List<DiscoveredPath>? = null

  // Where the source is read, apart from the connection's tasks; see readSource. Its threads are daemons, so a read
  // that never returns doesn't keep the JVM from exiting.
  private val readScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  // A read of the source that began at [began], and may use up [limit].
  private class SourceRead(
    val paths: Deferred<List<DiscoveredPath>>,
    val limit: Duration,
  ) {
    val began = TimeSource.Monotonic.markNow()
  }

  // The read under way, kept until a tick uses it, or null. Volatile, as each connection's loop may run on another
  // thread.
  @Volatile
  private var currentRead: SourceRead? = null

  // How long the last read used took. Volatile, as currentRead is.
  @Volatile
  private var lastReadTook = Duration.ZERO

  /** Whether a read no tick has used has ended, as one that outlasted its limit does. Internal for its tests. */
  internal val hasUnusedRead: Boolean get() = currentRead?.paths?.isCompleted == true

  /** The entries the source last read successfully, empty before the first good read. */
  val discoveredEntries: List<DiscoveredPath> get() = lastGoodPaths.orEmpty()

  /** The last reconcile's failure, or null after a success, and before the first reconcile. */
  val reconcileFailure: ShownFailure? get() = lastFailure?.shown

  // The entries the last read dropped as unusable, empty for a source that does not report them.
  val skippedEntries: List<DiscoveredPath>
    get() = (source as? SkippedEntryReporter)?.skippedEntries.orEmpty()

  /**
   * The entries the last read dropped as unusable, for the agent's debug page, one a line, as the log shows them.
   */
  fun skippedToPlainText(): String {
    val skipped = skippedEntries
    if (skipped.isEmpty())
      return "Skipped Discovery Entries: none"
    return "Skipped Discovery Entries (a single-segment path and a url are required):\n" +
      skipped.joinToString("\n") { it.shown }
  }

  /**
   * Polls and reconciles until it is cancelled or [keepRunning] returns false.
   *
   * The Agent ends it by cancelling it: `Agent.launchConnectionTask` cancels every sibling connection task when any
   * one ends, as one does on a disconnect or a shutdown (November #11). [keepRunning], which the Agent passes as
   * `{ isRunning && connectionContext.connected }`, is only a backstop: the loop checks it before each tick, and the
   * interval wait, which is sliced into short polls, before each slice, so discovery still ends within a slice of the
   * connection closing or the agent stopping, rather than a full interval later, if nothing cancels it.
   */
  suspend fun run(keepRunning: () -> Boolean) {
    logger.info { "Path discovery reconciling every ${intervalSecs.seconds}" }
    // Each connection starts with no discovered paths, so a failure left over from the last one is news again.
    lastFailure = null
    dropUnusedRead()
    while (keepRunning()) {
      reconcileOnce()
      sleepInterval(keepRunning)
    }
    logger.info { "Path discovery completed" }
  }

  // One poll-and-reconcile tick. runCatchingNonFatal rethrows CancellationException (so disconnect/shutdown ends the
  // loop), and a JVM Error, which stops the agent (November #7), but swallows a read/parse or per-reconcile failure, so
  // a bad tick logs rather than killing discovery. A failed read reconciles the last list read successfully instead: a
  // no-op while those paths are still registered, and it registers them again after a reconnect cleared them. The first
  // success after a failure is logged at INFO, the new connection's first included, and is in the activity feed, as the
  // failure is, so the failure doesn't look current.
  internal suspend fun reconcileOnce() {
    val read = runCatchingNonFatal { readSource() }.onSuccess { lastGoodPaths = it }
    runCatchingNonFatal {
      (read.getOrNull() ?: lastGoodPaths)?.let { pathManager.reconcileDiscoveredPaths(it) }
      read.getOrThrow()
    }.onSuccess { entries ->
      if (failedLast) {
        logger.info { "Path discovery reconcile succeeded again" }
        val entriesRead = if (entries.size == 1) "1 entry read" else "${entries.size} entries read"
        activityLog?.record(AgentActivityKind.DISCOVERY_RECOVERED, detail = entriesRead)
      }
      lastFailure = null
      failedLast = false
      onReconcile(true)
    }.onFailure { noteFailure(it) }
  }

  // Counts a tick's failure, logs it, and keeps it for the dashboard. A missing or malformed file fails every tick, so
  // a failure is logged in full at WARN only when it differs from the last one, and at DEBUG while it repeats. One with
  // a gRPC status is compared by its code, since a deadline's description carries its elapsed time, and comparing whole
  // messages logged a WARN on every poll (November #39). One without a status is compared by class and message: a
  // file's parse error names its line, so an edit that trades one error for another is news.
  // A read that hasn't ended is news once, until a success, and the failures before and after it are compared as if it
  // weren't there. A mount that fails each read, but only after longer than the longest limit, has the two in turn, and
  // would otherwise log a WARN for each, for as long as its server is away.
  private fun noteFailure(e: Throwable) {
    failedLast = true
    onReconcile(false)
    val last = lastFailure
    val isOverdue = e is OverdueReadException
    val key = if (isOverdue) last?.key else failureKey(e, withMessage = true)
    val isRepeat = if (isOverdue) last?.wasOverdue == true else key == last?.key
    val shown = ShownFailure.of(e, ::withoutLogins)
    if (isRepeat) {
      logger.debug {
        "Path discovery reconcile failed again; keeping the paths last read: " +
          e.summary { shownMessage(withoutLogins(it)) }
      }
    } else {
      logger.warn(ShownThrowable.of(e, ::withoutLogins)) {
        "Path discovery reconcile failed; keeping the paths last read"
      }
      // In the activity feed as at WARN: when it is new or changes, not while it repeats. Its group is the shown text
      // too, never the raw message, which can quote a target's URL: the feed goes to the proxy, group and all.
      activityLog?.record(AgentActivityKind.DISCOVERY_FAILED, detail = shown.message, group = shown.message)
    }
    lastFailure = LastFailure(shown, key, wasOverdue = isOverdue || last?.wasOverdue == true)
  }

  // What the source lists now. The read has a thread of its own, since one from a mount whose server is away may never
  // return, and a connection's end, and so the next connection and the agent's stop, waits for this loop, which a
  // blocking call held. One that outlasts its limit fails this tick and each after it until it returns, with no other
  // started beside it. What it then returns is used at once (see sleepInterval), so a slow mount still works. The limit
  // is twice what the last read took, if that's more than readLimit, up to MAX_READ_LIMIT, so such a mount isn't a
  // failure, and a WARN, at every read.
  private suspend fun readSource(): List<DiscoveredPath> {
    val read =
      currentRead ?: SourceRead(
        paths = readScope.async { source.read() },
        limit = maxOf(readLimit, minOf(lastReadTook * 2, MAX_READ_LIMIT)),
      ).also { currentRead = it }
    val _ = withTimeoutOrNull(read.limit - read.began.elapsedNow()) { read.paths.join() }
    if (!read.paths.isCompleted)
      throw OverdueReadException()
    currentRead = null
    lastReadTook = read.began.elapsedNow()
    return read.paths.await()
  }

  // Has a new connection read the source afresh: a read the last one left behind may have ended long ago, and its paths
  // would be registered for an interval before the next replaced them. They're still the last good ones, for a tick
  // whose read fails, and an Error still stops the agent. One that hasn't ended is left for the first tick.
  private suspend fun dropUnusedRead() {
    val read = currentRead?.paths?.takeIf { it.isCompleted } ?: return
    currentRead = null
    val _ = runCatchingNonFatal { read.await() }.onSuccess { lastGoodPaths = it }
  }

  // Waits out one reconcile interval in short slices, bailing early once keepRunning() is false, or a read that
  // outlasted its tick has ended.
  private suspend fun sleepInterval(keepRunning: () -> Boolean) {
    var remaining = intervalSecs.seconds
    while (remaining > Duration.ZERO && keepRunning()) {
      if (hasUnusedRead)
        return
      val slice = minOf(remaining, POLL_SLICE)
      delay(slice)
      remaining -= slice
    }
  }

  companion object {
    private val logger = logger {}
    private val POLL_SLICE = 500.milliseconds
    private val READ_LIMIT = 10.seconds
    private val MAX_READ_LIMIT = 1.minutes
    private const val SCHEME_END = "://"

    // [text], a failure's message, with the login of any URL in it masked, all from the first "://" to the last '@': it
    // can quote the file where its parse stopped. shownMessage alone ends a URL in text at a space, and its login at a
    // '/', '?', '#', or backslash, so it showed the rest of a password that holds one. A slash escaped as "\/", as PHP
    // writes JSON, is read as a slash.
    private fun withoutLogins(text: String): String {
      val unescaped = text.replace("\\/", "/")
      val start = unescaped.indexOf(SCHEME_END)
      val end = unescaped.lastIndexOf('@')
      return if (start in 0..<end) unescaped.replaceRange(start + SCHEME_END.length, end, "***") else unescaped
    }
  }
}

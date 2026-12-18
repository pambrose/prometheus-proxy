package io.prometheus.agent.discovery

import io.prometheus.common.shownSummary
import io.prometheus.common.ShownThrowable
import io.prometheus.common.runCatchingNonFatal
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.agent.AgentPathManager
import io.prometheus.agent.ShownFailure
import io.prometheus.common.AgentValues.shownTargetUrl
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.Utils.failureKey
import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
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
  // Told how each reconcile went, for the agent's metrics: true for a success.
  private val onReconcile: (succeeded: Boolean) -> Unit = {},
) {
  // The last reconcile's failure, as Utils.failureKey gives it to compare with the next, and as the agent's dashboard
  // shows it, or null after a success; see reconcileOnce. Volatile, since the dashboard reads it from another thread.
  private class LastFailure(
    val key: String,
    val shown: ShownFailure,
  )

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

  /** The entries the source last read successfully, empty before the first good read. */
  val discoveredEntries: List<DiscoveredPath> get() = lastGoodPaths.orEmpty()

  /** The last reconcile's failure, or null after a success, and before the first reconcile. */
  val reconcileFailure: ShownFailure? get() = lastFailure?.shown

  // The entries the last read dropped as unusable, empty for a source that does not report them.
  val skippedEntries: List<DiscoveredPath>
    get() = (source as? SkippedEntryReporter)?.skippedEntries.orEmpty()

  /**
   * The entries the last read dropped as unusable, for the agent's debug page, one a line: each path and url as a log
   * line shows it, escaped and cut. The discovery file's writer chooses both, and the entry was dropped for what it
   * holds, so a line break in either forged entries.
   */
  fun skippedToPlainText(): String {
    val skipped = skippedEntries
    if (skipped.isEmpty())
      return "Skipped Discovery Entries: none"
    return "Skipped Discovery Entries (a path and a url are required):\n" +
      skipped.joinToString("\n") { "path='${shownValue(it.path)}' url='${shownTargetUrl(it.url)}'" }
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
    while (keepRunning()) {
      reconcileOnce()
      sleepInterval(keepRunning)
    }
    logger.info { "Path discovery completed" }
  }

  // One poll-and-reconcile tick. runCatchingNonFatal rethrows CancellationException (so disconnect/shutdown ends the
  // loop), and a JVM Error, which stops the agent (November #7), but swallows a read/parse or per-reconcile failure, so
  // a bad tick logs rather than killing discovery. A failed read reconciles the last list read successfully instead: a
  // no-op while those paths are still registered, and it registers them again after a reconnect cleared them.
  // A missing or malformed file fails every tick, so a failure is logged in full at WARN only when it differs from
  // the last one, and at DEBUG while it repeats; the next success is logged at INFO, the new connection's first
  // included, and is in the activity feed, as the failure is, so the failure doesn't look current. A failure with a
  // gRPC status is compared by its code, since a deadline's description carries its elapsed time, and comparing whole
  // messages logged a WARN on every poll (November #39). One without a status is compared by class and message: a
  // file's parse error names its line, so an edit that trades one error for another is news.
  internal suspend fun reconcileOnce() {
    val read = runCatchingNonFatal { source.read() }.onSuccess { lastGoodPaths = it }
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
    }.onFailure { e ->
      failedLast = true
      onReconcile(false)
      val failure = failureKey(e, withMessage = true)
      val shown = ShownFailure.of(e)
      if (failure == lastFailure?.key) {
        logger.debug {
          "Path discovery reconcile failed again; keeping the paths last read: ${e.shownSummary}"
        }
      } else {
        logger.warn(ShownThrowable.of(e)) { "Path discovery reconcile failed; keeping the paths last read" }
        // In the activity feed as at WARN: when it is new or changes, not while it repeats.
        activityLog?.record(AgentActivityKind.DISCOVERY_FAILED, detail = shown.message, group = failure)
      }
      lastFailure = LastFailure(failure, shown)
    }
  }

  // Waits out one reconcile interval in short slices, bailing early once keepRunning() is false.
  private suspend fun sleepInterval(keepRunning: () -> Boolean) {
    var remaining = intervalSecs.seconds
    while (remaining > Duration.ZERO && keepRunning()) {
      val slice = minOf(remaining, POLL_SLICE)
      delay(slice)
      remaining -= slice
    }
  }

  companion object {
    private val logger = logger {}
    private val POLL_SLICE = 500.milliseconds
  }
}

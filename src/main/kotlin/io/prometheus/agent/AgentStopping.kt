package io.prometheus.agent

import io.github.oshai.kotlinlogging.KLogger
import io.prometheus.Agent
import io.prometheus.common.Utils.logStreamFailure
import io.prometheus.common.shownSummary

/**
 * Whether the agent has left RUNNING, so a call that fails now failed as the agent stops. Guava sets STOPPING before
 * Agent.triggerShutdown's shutdownNow() fails every call in flight, so such a failure is the stop's doing, not the
 * proxy's: it's no failed connect, heartbeat, or path call, and the connection it ends is no disconnect. It's counted
 * in no metric, recorded in no activity feed, whose dashboard is stopping too, and logged at DEBUG at most (see
 * [cutShort]). Counted and logged as a failure, it put a WARN with a stack trace blaming the proxy, and a line
 * in the stopping dashboard's feed, on nearly every stop (December 16 #27).
 *
 * An extension, not a member, so a test's mock of [Agent.isRunning] answers it.
 */
internal val Agent.isStopping: Boolean get() = !isRunning

/**
 * Why the agent itself ended its connection, failing every call in flight, in the words of [cutShort]'s log line: it
 * stops (see [isStopping]), or the connection takes no more calls ([AgentGrpcService.isConnectionRetired], which is
 * logged once, there). Null while it hasn't. Such a failure isn't the proxy's, so it's no failed call to count. The end
 * of a connection that takes no more calls is still a disconnect, though, or a failed connect if the agent hadn't
 * registered on it yet (see [AgentGrpcService.registrationFailed]), where a stop's is neither.
 */
internal val Agent.endedConnectionBecause: String?
  get() =
    when {
      isStopping -> "the agent stops"
      grpcService.isConnectionRetired -> "its connection takes no more calls"
      else -> null
    }

/**
 * Whether the agent itself failed the call [e] came from, by ending its connection (see [endedConnectionBecause]).
 * Logs [e] with the caller's [logger] at DEBUG if so, as "<what> as <why>: <summary>", where [what] says what became of
 * the call, such as "Heartbeat cut short". The caller handles [e] as a failure only when this is false. Only a failure
 * that runCatchingNonFatal let through comes here: a JVM Error or a cancellation was rethrown before it.
 */
internal fun Agent.cutShort(
  logger: KLogger,
  e: Throwable,
  what: String,
): Boolean {
  val why = endedConnectionBecause ?: return false
  logger.debug { "$what as $why: ${e.shownSummary}" }
  return true
}

/**
 * A connection task's or stream's failure, [e]: logged, tagged with [name], and noted in [connectionContext] as what
 * ended the connection, for the activity feed's disconnect, or, when the agent itself ended it, logged at DEBUG alone
 * ([cutShort]).
 */
internal fun Agent.streamFailed(
  logger: KLogger,
  name: String,
  e: Throwable,
  connectionContext: AgentConnectionContext,
) {
  if (cutShort(logger, e, "$name()"))
    return
  logger.logStreamFailure(name, e)
  connectionContext.noteFailure(e)
}

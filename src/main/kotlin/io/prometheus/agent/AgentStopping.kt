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
 * Whether the agent itself failed the call [e] came from, by shutting its channel down: as it stops (see [isStopping]),
 * or as its connection takes no more calls ([AgentGrpcService.isConnectionRetired]), which is logged once, there. Logs
 * [e] with the caller's [logger] at DEBUG if so, as "<what> as the agent stops: <summary>", where [what] says what
 * became of the call, such as "Heartbeat cut short". The caller handles [e] as a failure only when this is false. Only
 * a failure that runCatchingNonFatal let through comes here: a JVM Error or a cancellation was rethrown before it.
 */
internal fun Agent.cutShort(
  logger: KLogger,
  e: Throwable,
  what: String,
): Boolean {
  val because =
    when {
      isStopping -> "the agent stops"
      grpcService.isConnectionRetired -> "its connection takes no more calls"
      else -> return false
    }
  logger.debug { "$what as $because: ${e.shownSummary}" }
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

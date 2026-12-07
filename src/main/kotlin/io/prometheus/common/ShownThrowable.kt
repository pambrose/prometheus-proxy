package io.prometheus.common

import com.pambrose.common.util.simpleClassName
import io.prometheus.common.AgentValues.shownMessage

/**
 * A throwable as a log shows it, to pass a logger in place of the one caught. A message can carry text from outside the
 * process, such as a request's URI or a reason the proxy sent, and a logger prints a throwable's message and its
 * causes' whole, so a raw one could forge lines in the log, or hide what it holds on a terminal (December 4 audit, #13,
 * #14).
 *
 * [of] gives the throwable itself when every message in its chain is one [shownMessage] leaves as it is, so an ordinary
 * failure logs as it always did. Otherwise it gives a ShownThrowable for it and each of its causes, each with the
 * original's stack and, as its message, the original's class and its message as [shownMessage] shows it, URLs'
 * credentials redacted, cut, and control characters escaped. A logger names this class in front of that, as in
 * `io.prometheus.common.ShownThrowable: java.lang.IllegalStateException: ...`. Suppressed exceptions are left out.
 */
internal class ShownThrowable private constructor(
  shown: String,
  cause: ShownThrowable?,
) : Throwable(shown, cause) {
  // The header line printStackTrace() prints, which is the message alone, the original's class already in it
  override fun toString(): String = message.orEmpty()

  // The stack comes from the throwable shown, so none is captured here
  override fun fillInStackTrace(): Throwable = this

  companion object {
    // How many of a throwable's causes are shown, a guard against a chain that loops
    private const val MAX_CAUSES = 16

    /** [e] as a log should show it: itself when its chain's messages need nothing done, or else a ShownThrowable. */
    fun of(e: Throwable): Throwable {
      val chain = generateSequence(e) { it.cause.takeUnless { cause -> cause === it } }.take(MAX_CAUSES).toList()
      if (chain.all { it.message.let { message -> message == null || shownMessage(message) == message } })
        return e
      return chain
        .foldRight<Throwable, ShownThrowable?>(null) { throwable, shownCause ->
          ShownThrowable(header(throwable), shownCause).apply { stackTrace = throwable.stackTrace }
        }
        .let(::checkNotNull)
    }

    // The line a logger prints for [throwable], its class and its message, shown
    private fun header(throwable: Throwable): String {
      val message = throwable.message
      return if (message == null) throwable.javaClass.name else "${throwable.javaClass.name}: ${shownMessage(message)}"
    }
  }
}

/** This throwable as one log line names it: its class's simple name and its message as [shownMessage] shows one. */
internal val Throwable.shownSummary: String
  get() = "$simpleClassName: ${shownMessage(message)}"

package io.prometheus.common

import com.pambrose.common.util.simpleClassName
import io.prometheus.common.AgentValues.shownMessage
import io.prometheus.common.Utils.causeChain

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
  cause: Throwable?,
) : Throwable(shown, cause) {
  // The header line printStackTrace() prints, which is the message alone, the original's class already in it
  override fun toString(): String = message.orEmpty()

  // The stack comes from the throwable shown, so none is captured here
  override fun fillInStackTrace(): Throwable = this

  companion object {
    /**
     * [e] as a log should show it: itself when its chain's messages need nothing done, or else a ShownThrowable. Each
     * message goes through [redact] first, for a secret [shownMessage] can't find.
     */
    fun of(
      e: Throwable,
      redact: (String) -> String = { it },
    ): Throwable =
      e.withMessagesShown({ shownMessage(redact(it)) }) { original, shown, cause ->
        // The line a logger prints for the original, its class and its message
        ShownThrowable(listOfNotNull(original.javaClass.name, shown).joinToString(": "), cause)
      }
  }
}

// How many throwables of a cause chain withMessagesShown keeps, a guard against a chain that loops
private const val MAX_CAUSES = 16

/**
 * This throwable with each message in its cause chain put through [show]: itself when [show] changes none, or else a
 * stand-in for it and each of its causes, made by [standIn] from the original, its message as [show] gives it, and the
 * stand-in for its cause, with the original's stack. A chain longer than [MAX_CAUSES], or one that loops, is cut there.
 */
internal fun Throwable.withMessagesShown(
  show: (String) -> String,
  standIn: (original: Throwable, shown: String?, cause: Throwable?) -> Throwable,
): Throwable {
  val chain = causeChain().take(MAX_CAUSES + 1).toList()
  val shown = chain.map { it.message?.let(show) }
  if (chain.size <= MAX_CAUSES && chain.indices.all { shown[it] == chain[it].message })
    return this
  return chain
    .zip(shown)
    .take(MAX_CAUSES)
    .foldRight<Pair<Throwable, String?>, Throwable?>(null) { (original, message), cause ->
      standIn(original, message, cause).also { it.stackTrace = original.stackTrace }
    }
    .let(::checkNotNull)
}

/**
 * This throwable as one line names it: its class's simple name, then [separator] and its message put through [show],
 * or its class alone when its message is null or blank.
 */
internal fun Throwable.summary(
  separator: String = ": ",
  show: (String) -> String = { shownMessage(it) },
): String = message?.takeIf { it.isNotBlank() }?.let { "$simpleClassName$separator${show(it)}" } ?: simpleClassName

/** [summary] with its defaults: the class and the message as [shownMessage] shows one, as one log line names it. */
internal val Throwable.shownSummary: String
  get() = summary()

/** [shownSummary], its message put through [redact] first, for a secret [shownMessage] can't find. */
internal fun Throwable.shownSummary(redact: (String) -> String): String = summary { shownMessage(redact(it)) }

/**
 * This throwable's [rootCause], which says why where a wrapper doesn't, as [shownSummary] names it, its message put
 * through [redact] first, as for a config URL's password where its parse ends the user info early.
 */
internal fun Throwable.shownRootCause(redact: (String) -> String = { it }): String = rootCause.shownSummary(redact)

/**
 * The last throwable of this one's cause chain, itself when it has no cause. A chain longer than [MAX_CAUSES], or one
 * that loops, is cut there, as [withMessagesShown] cuts it.
 */
internal val Throwable.rootCause: Throwable
  get() = causeChain().take(MAX_CAUSES).last()

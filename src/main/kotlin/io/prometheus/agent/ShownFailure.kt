package io.prometheus.agent

import com.pambrose.common.util.simpleClassName
import io.prometheus.common.AgentValues.shownMessage
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * A failure as the agent's dashboard shows it: what it was, and when. The dashboard may have no login, so every
 * failure is kept through [of], which redacts any URL's credentials and query values (a discovery file's parse error
 * can quote a target's URL), escapes control characters, and cuts it: an exception to the first line of its message,
 * and a reason to a sentence or two.
 */
internal data class ShownFailure(
  val message: String,
  val at: Instant,
) {
  companion object {
    // How much of an exception the dashboard shows: its class and the first line of its message, which says what
    // failed. The agent's log has the rest.
    internal const val SHOWN_EXCEPTION_CHARS = 200

    /** [text], redacted, escaped, and cut to a sentence or two, as [shownMessage] shows it, failing now. */
    fun of(text: String): ShownFailure = ShownFailure(shownMessage(text), Clock.System.now())

    /**
     * [e], as its class and the first line of its message with text, redacted, escaped, and cut at
     * [SHOWN_EXCEPTION_CHARS], failing now; its class alone when no line has text. A message can run on for pages:
     * nginx answering a gRPC stream with a 504 gives a status whose description carries its whole HTML error page.
     * The message goes through [redact] first, whole, for a secret [shownMessage] can't find.
     */
    fun of(
      e: Throwable,
      redact: (String) -> String = { it },
    ): ShownFailure {
      val shown = listOfNotNull(e.simpleClassName, e.message?.let { firstLine(redact(it)) }).joinToString(": ")
      return ShownFailure(shownMessage(shown, SHOWN_EXCEPTION_CHARS), Clock.System.now())
    }

    // The first line of [message] with anything on it, or null when none has.
    private fun firstLine(message: String): String? = message.lineSequence().firstOrNull { it.isNotBlank() }
  }
}

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.prometheus.common.AgentValues.shownMessage
import io.prometheus.grpc.PathRejectionCause

internal class RequestFailureException(
  message: String,
  // Why the proxy rejected a registerPath (RegisterPathResponse.rejection_cause); unspecified for any other failure.
  val rejectionCause: PathRejectionCause = PathRejectionCause.REJECTION_CAUSE_UNSPECIFIED,
  // The proxy's own words, without the call the message names, for the agent's dashboard.
  val reason: String = message,
) : Exception(message) {
  companion object {
    /**
     * The proxy's refusal of [operation], for [reason], as the message names it and the dashboard shows it. The
     * message, which the agent logs, shows the reason as [shownMessage] does, since it's the proxy's text (December 4
     * audit, #14).
     */
    fun fromProxy(
      operation: String,
      reason: String,
      rejectionCause: PathRejectionCause = PathRejectionCause.REJECTION_CAUSE_UNSPECIFIED,
    ) = RequestFailureException("$operation() - ${shownMessage(reason)}", rejectionCause, reason)

    private const val serialVersionUID = 8748724180953791199L
  }
}

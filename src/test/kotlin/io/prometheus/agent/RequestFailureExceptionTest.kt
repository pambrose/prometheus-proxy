@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.prometheus.grpc.PathRejectionCause

// What RequestFailureException adds to an Exception: the proxy's own reason and rejection cause, which the agent's
// dashboard and its path retries read, beside a message the agent logs.
class RequestFailureExceptionTest : StringSpec() {
  init {
    "a failure of the agent's own should give its message as its reason, with no rejection cause" {
      RequestFailureException("Proxy rejected all 2 static paths").apply {
        message shouldBe "Proxy rejected all 2 static paths"
        reason shouldBe "Proxy rejected all 2 static paths"
        rejectionCause shouldBe PathRejectionCause.REJECTION_CAUSE_UNSPECIFIED
      }
    }

    // The reason is the proxy's text, which the agent logs as the message: shown cut and escaped there, so a proxy
    // can't forge a log line (December 4 audit, #14), and kept as the proxy sent it in `reason`, for the dashboard.
    "a proxy's refusal should name the call, show the proxy's reason escaped, and keep it whole" {
      val reason = "path /x refused\nFORGED log line"
      val cause = PathRejectionCause.HELD_BY_ANOTHER_IDENTITY

      RequestFailureException.fromProxy("registerPathOnProxy", reason, cause).apply {
        message shouldBe """registerPathOnProxy() - path /x refused\nFORGED log line"""
        this.reason shouldBe reason
        rejectionCause shouldBe cause
      }
      RequestFailureException.fromProxy("registerAgent", "refused").rejectionCause shouldBe
        PathRejectionCause.REJECTION_CAUSE_UNSPECIFIED
    }
  }
}

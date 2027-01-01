package io.prometheus.common

import ch.qos.logback.classic.Level
import io.github.oshai.kotlinlogging.KotlinLogging
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.prometheus.common.Utils.logStreamFailure
import java.io.IOException

// A throwable whose message carries text from outside the process, a request's URI or a reason the proxy sent, is
// logged as ShownThrowable shows it, since a logger prints a throwable's message and its causes' whole (December 4
// audit, #13, #14).
class ShownThrowableTest : StringSpec() {
  init {
    "a message should be shown with its class, its URL's credentials redacted and its control characters escaped" {
      val e = IllegalStateException("Can't decode /x?a=%zz\u0001\u0007\r\nFORGED for https://user:pass@host/m")

      val shown = ShownThrowable.of(e)

      shown.message shouldBe
        """java.lang.IllegalStateException: Can't decode /x?a=%zz\u0001\u0007\r\nFORGED for https://***@host/m"""
      shown.toString() shouldBe shown.message
      shown.message.orEmpty().none { it.isISOControl() }.shouldBeTrue()
    }

    "each message should be redacted as the caller says too" {
      val e = IllegalStateException("bad entry s3cret", IOException("s3cret at http://user:pass@host/m"))

      val shown = ShownThrowable.of(e) { it.replace("s3cret", "***") }

      shown.message shouldBe "java.lang.IllegalStateException: bad entry ***"
      shown.cause.shouldNotBeNull().message shouldBe "java.io.IOException: *** at http://***@host/m"
    }

    "the stack should be the throwable's own" {
      val e = IllegalStateException("failed\r\nFORGED")

      ShownThrowable.of(e).stackTrace.toList() shouldBe e.stackTrace.toList()
    }

    // So an ordinary failure logs as it always did, named by its own class.
    "a throwable whose messages need nothing done should be given back as it is" {
      val plain = RuntimeException("connect failed", IOException("refused"))
      val noMessage = IllegalStateException()

      ShownThrowable.of(plain) shouldBeSameInstanceAs plain
      ShownThrowable.of(noMessage) shouldBeSameInstanceAs noMessage
    }

    "each cause should be shown too, with its own stack, when any message in the chain needs it" {
      val inner = IOException("closed\r\nFORGED", IllegalStateException())
      val e = RuntimeException("outer", inner)

      val shown = ShownThrowable.of(e)
      val cause = shown.cause.shouldNotBeNull()

      shown.message shouldBe "java.lang.RuntimeException: outer"
      cause.message shouldBe """java.io.IOException: closed\r\nFORGED"""
      cause.stackTrace.toList() shouldBe inner.stackTrace.toList()
      cause.cause.shouldNotBeNull().message shouldBe "java.lang.IllegalStateException"
    }

    // A cause chain can loop, which a walk to its end would follow forever.
    "a cause chain that loops should be shown to a bound" {
      val first = RuntimeException("first\r\nFORGED")
      val second = RuntimeException("second", first)
      first.initCause(second)

      generateSequence<Throwable>(ShownThrowable.of(first)) { it.cause }.toList() shouldHaveSize 16
    }

    // A config URL that fails to load logs why with it, the reason Typesafe's "Cannot load config from URL" wraps
    "shownRootCause should name the chain's last cause, shown, redacted first as it's given, and stop on a loop" {
      val wrapped =
        IllegalStateException("Cannot load config", IOException("Server returned 401 for https://ops:pw@host/a.conf"))
      val first = RuntimeException("first")
      first.initCause(RuntimeException("second", first))
      // A '/' in the password ends the user info where the URL redaction looks for it
      val early = IOException("Server returned 401 for https://ops:p/w@host/a.conf?token=x")

      assertSoftly {
        wrapped.shownRootCause() shouldBe "IOException: Server returned 401 for https://***@host/a.conf"
        IOException("alone\r\nFORGED").shownRootCause() shouldBe """IOException: alone\r\nFORGED"""
        first.shownRootCause() shouldBe "RuntimeException: second"
        early.shownRootCause { it.replace("ops:p/w", "***") } shouldBe
          "IOException: Server returned 401 for https://***@host/a.conf?token=***"
      }
    }

    // An exception with no message, such as an EOFException, or a blank one, read "EOFException: " in a log line, and
    // "EOFException: null" where a line interpolated the message itself.
    "shownSummary and shownRootCause should name a throwable with no message, or a blank one, by its class alone" {
      assertSoftly {
        java.io.EOFException().shownSummary shouldBe "EOFException"
        IllegalStateException(" \n").shownSummary shouldBe "IllegalStateException"
        IOException("closed\r\nFORGED").shownSummary shouldBe """IOException: closed\r\nFORGED"""
        RuntimeException("Cannot load config", java.io.EOFException()).shownRootCause() shouldBe "EOFException"
        RuntimeException("outer", IOException("")).shownRootCause() shouldBe "IOException"
      }
    }

    "summary should join the class and the message with its separator, shown as it's told, or give the class alone" {
      assertSoftly {
        IOException("closed\nFORGED").summary(" - ") shouldBe """IOException - closed\nFORGED"""
        IOException("closed\nFORGED").summary { it.uppercase() } shouldBe "IOException: CLOSED\nFORGED"
        IOException().summary(" - ") shouldBe "IOException"
        IOException("").summary { it.uppercase() } shouldBe "IOException"
      }
    }

    "a logged ShownThrowable should carry no control character from the throwable's message" {
      val logger = KotlinLogging.logger(LOGGER_NAME)
      val e = IllegalArgumentException("bad\u001b[2J\r\nFORGED", IOException("cause\u0007"))

      val event = captureLogs(LOGGER_NAME, Level.WARN) {
        logger.warn(ShownThrowable.of(e)) { "Throwable caught" }
      }.single()

      val rendered = generateSequence(event.throwableProxy) { it.cause }.joinToString("\n") { it.message.orEmpty() }
      rendered shouldContain """java.lang.IllegalArgumentException: bad\u001b[2J\r\nFORGED"""
      rendered shouldContain """java.io.IOException: cause\u0007"""
      rendered shouldNotContain "\r"
      rendered.none { it.isISOControl() && it != '\n' }.shouldBeTrue()
    }

    // A stream's status and its exception's message are the proxy's, or a reverse proxy's, which the agent logged
    // whole, in the line and in the stack trace's messages (December 4 audit, #14).
    "logStreamFailure should log the status's description and the exception's message escaped" {
      val streamLogger = KotlinLogging.logger(LOGGER_NAME)
      val said = "bad\u001b[2J\r\nFORGED"

      val events =
        captureLogs(LOGGER_NAME) {
          streamLogger.logStreamFailure(
            "readRequestsFromProxy",
            StatusRuntimeException(Status.UNAVAILABLE.withDescription(said)),
          )
          streamLogger.logStreamFailure(
            "readRequestsFromProxy",
            StatusRuntimeException(Status.INTERNAL.withDescription(said)),
          )
        }

      val shown = """bad\u001b[2J\r\nFORGED"""
      events.map { it.formattedMessage } shouldBe
        [
          "readRequestsFromProxy(): UNAVAILABLE $shown StatusRuntimeException - UNAVAILABLE: $shown",
          "readRequestsFromProxy(): INTERNAL $shown StatusRuntimeException - INTERNAL: $shown",
        ]
      events.last().throwableProxy.shouldNotBeNull().message shouldBe "io.grpc.StatusRuntimeException: INTERNAL: $shown"
    }
  }

  private companion object {
    const val LOGGER_NAME = "io.prometheus.common.ShownThrowableTest"
  }
}

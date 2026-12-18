@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import ch.qos.logback.classic.Level
import io.github.oshai.kotlinlogging.KotlinLogging
import io.grpc.Status
import io.grpc.StatusException
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.prometheus.Agent
import io.prometheus.common.captureLogs

/**
 * [isStopping] and [failedAsItStops], which every site that handles a call's failure asks whether the agent's own stop
 * failed it: a stopping agent's failure logged at DEBUG with the caller's logger, as what became of the call, and a
 * running one's left to the caller, unlogged; and [streamFailed], the connection tasks' and streams' handling of one.
 */
class AgentStoppingTest : StringSpec() {
  // An agent whose isRunning answers [running] in turn, as a MockK mock.
  private fun agentRunning(vararg running: Boolean): Agent =
    mockk<Agent> { every { isRunning } returnsMany running.toList() }

  init {
    "an agent should be stopping once it has left RUNNING, and not while it runs" {
      val agent = agentRunning(true, false)

      agent.isStopping.shouldBeFalse()
      agent.isStopping.shouldBeTrue()
    }

    "a running agent's failure should be left to the caller, logged nowhere" {
      val events =
        captureLogs(CALLER, Level.DEBUG) {
          agentRunning(true).failedAsItStops(callerLogger, SHUTDOWN_NOW, "Heartbeat cut short").shouldBeFalse()
        }

      events.shouldBeEmpty()
    }

    // The specs of AgentGrpcService and AgentPathManager capture each class's own logger, so the line goes there.
    "a stopping agent's failure should be logged once, at DEBUG, with the caller's logger, as what became of the call" {
      val events =
        captureLogs(CALLER, Level.DEBUG) {
          agentRunning(false).failedAsItStops(callerLogger, SHUTDOWN_NOW, "Heartbeat cut short").shouldBeTrue()
        }

      events shouldHaveSize 1
      events.single().run {
        level shouldBe Level.DEBUG
        loggerName shouldBe CALLER
        formattedMessage shouldBe
          "Heartbeat cut short as the agent stops: StatusException: UNAVAILABLE: Channel shutdownNow invoked"
      }
    }

    // A status's description can come from the proxy, so a line break in it would forge a log line.
    "a stopping agent's failure should be logged on one line, its message escaped" {
      val events =
        captureLogs(CALLER, Level.DEBUG) {
          agentRunning(false)
            .failedAsItStops(callerLogger, IllegalStateException("gone\nINFO forged line"), "Retry of static path /m")
            .shouldBeTrue()
        }

      events.single().formattedMessage shouldNotContain "\n"
    }

    // A running agent's stream failure is logged and ends the connection with it as the cause; a stopping one's is
    // only a DEBUG line, and ends nothing it would show.
    "a stream's failure should be logged and noted while the agent runs, and only logged at DEBUG as it stops" {
      val running = mockk<AgentConnectionContext>(relaxed = true)
      val stopping = mockk<AgentConnectionContext>(relaxed = true)

      val events =
        captureLogs(CALLER, Level.DEBUG) {
          agentRunning(true).streamFailed(callerLogger, "readRequestsFromProxy", SHUTDOWN_NOW, running)
          agentRunning(false).streamFailed(callerLogger, "readRequestsFromProxy", SHUTDOWN_NOW, stopping)
        }

      verify(exactly = 1) { running.noteFailure(SHUTDOWN_NOW) }
      verify(exactly = 0) { stopping.noteFailure(any()) }
      events.map { it.level } shouldBe [Level.WARN, Level.DEBUG]
      events.last().formattedMessage shouldStartWith "readRequestsFromProxy() as the agent stops: "
    }
  }

  private companion object {
    const val CALLER = "io.prometheus.agent.AgentStoppingTest.Caller"
    val callerLogger = KotlinLogging.logger(CALLER)
    val SHUTDOWN_NOW = StatusException(Status.UNAVAILABLE.withDescription("Channel shutdownNow invoked"))
  }
}

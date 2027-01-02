@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import ch.qos.logback.classic.Level
import com.google.common.util.concurrent.RateLimiter
import com.google.common.util.concurrent.Service
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.prometheus.Agent
import io.prometheus.common.DefaultObjects.EMPTY_INSTANCE
import io.prometheus.common.TestPorts.AGENT_HTTP_REFUSED_PORT
import io.prometheus.common.TestPorts.PROXY_AGENT_PORT
import io.prometheus.common.captureLogs
import io.prometheus.grpc.PathRejectionCause
import io.prometheus.grpc.ProxyServiceGrpcKt.ProxyServiceCoroutineStub
import io.prometheus.grpc.registerAgentResponse
import io.prometheus.grpc.registerPathResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration.Companion.seconds

/**
 * How a started agent's connection ends, through a mocked stub: a JVM `Error` from registering the agent or its paths
 * stops the agent; a connection task's failure while the agent runs ends the connection, with the failure as what
 * ended it, in the activity feed's disconnect; and a static path's retry that finds its refusal can't clear, with no
 * discovery, ends a connection that serves nothing. The run loop's reconnect pause holds the agent once a connection
 * ends, so each spec reads the ended connection before another begins.
 */
class AgentConnectionEndingTest : StringSpec() {
  // The run loop's reconnect pause, held until released: [paused] counts the pauses begun.
  private class HeldPause {
    val paused = AtomicInt(0)
    private val release = CountDownLatch(1)
    val limiter: RateLimiter =
      mockk<RateLimiter>().also { limiter ->
        every { limiter.acquire() } answers {
          paused.incrementAndFetch()
          release.await(STOP_WAIT_SECS, TimeUnit.SECONDS)
          0.0
        }
      }

    fun release() = release.countDown()
  }

  private val started = mutableListOf<Pair<Agent, HeldPause>>()

  // An agent of [settings], never connected: its proxy is [PROXY_AGENT_PORT] on localhost, its heartbeat off, so a
  // connection ends only as a spec has it end.
  private fun agentOf(settings: EmbeddedAgentConfig.Builder.() -> Unit = {}): Agent =
    Agent(
      options =
        embeddedAgent {
          proxy = "localhost:$PROXY_AGENT_PORT"
          setting("internal.heartbeatEnabled", false)
          settings()
        }.agentOptions(),
      inProcessServerName = "agent-connection-ending-${System.nanoTime()}",
      testMode = true,
    ).apply {
      // No JVM shutdown hook, and a daemon thread, which can't hold the JVM up if a spec fails before it stops it
      isEmbedded = true
      grpcService.unaryDeadlineSecs = 0
    }

  // A stub that connects [agent] and registers it, whose streams stay open until the connection ends; a spec stubs
  // again what it has fail.
  private fun stubFor(agent: Agent): ProxyServiceCoroutineStub =
    mockk<ProxyServiceCoroutineStub>().also { stub ->
      coEvery { stub.connectAgent(any(), any()) } answers {
        // As the proxy's assigned ID reaches the agent, through AgentClientInterceptor
        agent.agentId = AGENT_ID
        EMPTY_INSTANCE
      }
      coEvery { stub.registerAgent(any(), any()) } returns registerAgentResponse { valid = true }
      every { stub.readRequestsFromProxy(any(), any()) } returns flow { awaitCancellation() }
      every { stub.readPathNoticesFromProxy(any(), any()) } returns flow { awaitCancellation() }
      coEvery { stub.writeResponsesToProxy(any(), any()) } coAnswers { awaitCancellation() }
      coEvery { stub.writeChunkedResponsesToProxy(any(), any()) } coAnswers { awaitCancellation() }
    }

  // Has [stub]'s stream of scrape requests fail, as one the proxy resets does, once what this returns is completed.
  private fun failingRequests(stub: ProxyServiceCoroutineStub): CompletableDeferred<Unit> =
    CompletableDeferred<Unit>().also { fail ->
      every { stub.readRequestsFromProxy(any(), any()) } returns
        flow {
          fail.await()
          throw IOException("stream reset by proxy")
        }
    }

  // Starts [agent] through [stub], with its reconnect pause held, and returns the pause.
  private fun start(
    agent: Agent,
    stub: ProxyServiceCoroutineStub,
  ): HeldPause =
    HeldPause().also { pause ->
      agent.reconnectLimiter = pause.limiter
      agent.grpcService.grpcStub = stub
      started += agent to pause
      agent.startAsync().awaitRunning()
    }

  // A path the agent registers at connect, whose target nothing scrapes here.
  private fun EmbeddedAgentConfig.Builder.staticPath() =
    path(path = PATH, url = "http://localhost:$AGENT_HTTP_REFUSED_PORT")

  init {
    afterTest {
      // Stopped before the pause is released, so the run loop, which a held pause keeps from reading isRunning, ends
      // rather than connecting again.
      started.forEach { (agent, pause) ->
        agent.stopAsync()
        pause.release()
        runCatching { agent.awaitTerminated(STOP_WAIT_SECS, TimeUnit.SECONDS) }
      }
      started.clear()
    }

    // A connect, and registerAndServe's two registrations, run through runCatchingNonFatal, which rethrows a JVM Error,
    // so it reaches handleConnectionFailure, which stops the agent: there's no reconnect to pace, so the run loop's
    // pause isn't waited out first, as it was while the service still read as running. Through runCatching, an
    // OutOfMemoryError from a registration logged as a failed connect, and the agent reconnected for good.
    "a JVM Error from connecting, or registering the agent or its paths, should stop the agent, with no reconnect" {
      val failing: Map<String, (ProxyServiceCoroutineStub, Error) -> Unit> =
        mapOf(
          "connectAgent" to { stub, e -> coEvery { stub.connectAgent(any(), any()) } throws e },
          "registerAgent" to { stub, e -> coEvery { stub.registerAgent(any(), any()) } throws e },
          "registerPathOnProxy" to { stub, e -> coEvery { stub.registerPath(any(), any()) } throws e },
        )
      failing.forEach { (step, fail) ->
        val agent = agentOf { staticPath() }
        val stub = stubFor(agent).also { fail(it, OutOfMemoryError("$step failed")) }

        val pause = start(agent, stub)

        withClue(step) {
          eventually(5.seconds) { agent.state() shouldBe Service.State.FAILED }
          // By its message: coroutines' stack trace recovery can rethrow a copy
          agent.failureCause().shouldBeInstanceOf<OutOfMemoryError>().message shouldBe "$step failed"
          pause.paused.load() shouldBe 0
        }
      }
    }

    // A task's failure while the agent runs is logged under the task's name and noted as what ended the connection, so
    // the activity feed's disconnect names it; only as the agent stops is a failure a DEBUG line alone (streamFailed).
    "a connection task's failure while the agent runs should end the connection, naming it in the disconnect" {
      val agent = agentOf()
      val stub = stubFor(agent)
      val fail = failingRequests(stub)

      val errors =
        captureLogs<Agent>(Level.WARN) {
          val pause = start(agent, stub)
          val connection = eventually(5.seconds) { agent.currentConnection.shouldNotBeNull() }
          fail.complete(Unit)
          eventually(5.seconds) { pause.paused.load() shouldBe 1 }

          connection.connected.shouldBeFalse()
          connection.endedBy.shouldBeInstanceOf<IOException>().message shouldBe "stream reset by proxy"
          agent.currentConnection.shouldBeNull()
        }

      errors.map { it.level to it.formattedMessage.substringBefore(": ") } shouldBe
        [Level.ERROR to "readRequestsFromProxy()"]
      agent.disconnects() shouldBe ["localhost:$PROXY_AGENT_PORT: IOException: stream reset by proxy"]
    }

    // The requests that wait are the connection's, so none does once it has ended, through an outage of the proxy too.
    "a connection's end should leave no scrape request counted as waiting, before the agent connects again" {
      val agent = agentOf()
      val stub = stubFor(agent)
      val fail = failingRequests(stub)
      val pause = start(agent, stub)
      val connection = eventually(5.seconds) { agent.currentConnection.shouldNotBeNull() }
      // One runs, at the default of one at a time, and two wait for it
      repeat(3) { connection.sendScrapeRequestAction { awaitCancellation() } }
      eventually(5.seconds) { agent.scrapeRequestBacklogSize shouldBe 2 }

      fail.complete(Unit)

      eventually(5.seconds) { pause.paused.load() shouldBe 1 }
      agent.scrapeRequestBacklogSize shouldBe 0
    }

    // ConnectionBinding shuts the channel down, which fails every stream at once, before any task's end closes the
    // connection. The dashboard relay, which asks this of each failure, logged and counted that one as its own.
    "a connection the agent has given up should be live no more, though nothing has closed it yet" {
      val agent = agentOf()
      val _ = start(agent, stubFor(agent))
      eventually(5.seconds) { agent.currentConnection.shouldNotBeNull() }
      // Not the agent's, which its heartbeat task closes when it next looks whether it's live, within half a second of
      // the shutdown: a slow run saw it closed.
      val connection = AgentConnectionContext(1)
      agent.isConnectionLive(connection).shouldBeTrue()

      val _ = agent.grpcService.channel.shutdownNow()

      agent.isConnectionLive(connection).shouldBeFalse()
    }

    // Each rejection that could clear is retried; once the last retried path's rejection can't, and no discovery runs
    // to register another, the proxy serves the agent nothing, so the retry task ends the connection, for the agent to
    // reconnect or fail over, rather than idle on it for good.
    "a static path's retry that finds its refusal can't clear should end a connection that serves nothing" {
      val agent =
        agentOf {
          staticPath()
          setting("internal.rejectedPathRetrySecs", 1)
        }
      val stub = stubFor(agent)
      coEvery { stub.registerPath(any(), any()) } returnsMany
        [
          registerPathResponse {
            valid = false
            reason = "Path /$PATH is full"
            rejectionCause = PathRejectionCause.PATH_FULL
          },
          registerPathResponse {
            valid = false
            reason = "Agent may not register /$PATH"
            rejectionCause = PathRejectionCause.NOT_AUTHORIZED
          },
        ]

      val warnings =
        captureLogs<Agent>(Level.WARN) {
          val pause = start(agent, stub)
          val connection = eventually(5.seconds) { agent.currentConnection.shouldNotBeNull() }
          eventually(10.seconds) { pause.paused.load() shouldBe 1 }

          connection.connected.shouldBeFalse()
          connection.endedBy.shouldBeNull()
        }

      warnings.map { it.formattedMessage } shouldBe
        ["Proxy rejected every static path for a cause that can't clear; ending the connection"]
      agent.disconnects() shouldBe ["localhost:$PROXY_AGENT_PORT"]
    }
  }

  // The activity feed's disconnects' details, oldest first.
  private fun Agent.disconnects(): List<String> =
    activityLog.shouldNotBeNull().snapshot().entries
      .filter { it.kind == AgentActivityKind.DISCONNECTED }
      .map { it.detail }
      .reversed()

  private companion object {
    const val AGENT_ID = "agent-1"
    const val PATH = "app_metrics"
    const val STOP_WAIT_SECS = 10L
  }
}

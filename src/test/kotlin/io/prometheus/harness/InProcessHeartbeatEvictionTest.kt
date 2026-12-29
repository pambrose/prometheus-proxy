@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import io.grpc.Metadata
import io.grpc.Status
import io.grpc.StatusException
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotBeEmpty
import io.mockk.coEvery
import io.mockk.spyk
import io.prometheus.common.TestPorts
import io.prometheus.grpc.HeartBeatResponse
import io.prometheus.grpc.ProxyServiceGrpcKt.ProxyServiceCoroutineStub
import io.prometheus.grpc.heartBeatResponse
import io.prometheus.harness.HarnessConstants.FAST_RECONNECT_ARGS
import io.prometheus.harness.support.HarnessSetup
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

// The heartbeat loop's teardown (findings 1 & 2): when a heartbeat reports the agent evicted, the loop
// ends, which cancels the idle request stream so the run loop reconnects, instead of the agent
// lingering as a zombie. InProcessReconnectTest cannot reach that branch: dropping the
// proxy-side context ends the request stream, which reconnects the agent before a heartbeat gets a say.
// Here the stream stays healthy and only the heartbeat's answer changes, so the teardown is the sole
// route back to the run loop.
class InProcessHeartbeatEvictionTest : StringSpec() {
  companion object : HarnessSetup() {
    private const val SERVER_NAME = "hb-eviction"
    private const val HTTP_PORT = TestPorts.HEARTBEAT_EVICTION_HTTP_PORT
  }

  init {
    beforeSpec {
      setupProxyAndAgent(
        proxyPort = HTTP_PORT,
        proxySetup = { startProxy(SERVER_NAME, proxyPort = HTTP_PORT) },
        agentSetup = {
          startAgent(
            serverName = SERVER_NAME,
            // A heartbeat at every check, whether or not the agent has just sent something
            args = FAST_RECONNECT_ARGS + "-Dagent.internal.heartbeatMaxInactivitySecs=0",
          )
        },
      )
    }

    afterSpec {
      takeDownProxyAndAgent()
    }

    "an evicted heartbeat should tear the connection down so the agent reconnects with a fresh id" {
      val originalAgentId = agent.agentId
      originalAgentId.shouldNotBeEmpty()

      val evictingStub =
        answerHeartbeats {
          heartBeatResponse {
            valid = false
            reason = "test: evicted"
          }
        }

      eventually(30.seconds) {
        agent.agentId.shouldNotBeEmpty()
        agent.agentId shouldNotBe originalAgentId
        proxy.agentContextManager.getAgentContext(agent.agentId).shouldNotBeNull()
      }

      // The reconnect rebuilt the stub, so the spy is gone and later heartbeats are real again.
      (agent.grpcService.grpcStub !== evictingStub).shouldBeTrue()
      eventually(10.seconds) {
        proxy.pathManager.getAgentContextInfo("agent1_metrics").shouldNotBeNull()
      }
    }

    // A heartbeat waits behind a result that a slow link is still taking, and shows nothing by failing.
    "heartbeats that fail should end the connection only once nothing else is going out" {
      val originalAgentId = agent.agentId
      val isSendingResult = AtomicBoolean(true)
      val failures = AtomicInteger()
      answerHeartbeats {
        if (isSendingResult.get()) agent.markMsgSent()
        failures.incrementAndGet()
        throw StatusException(Status.DEADLINE_EXCEEDED)
      }

      // Twice as many as end a connection
      eventually(30.seconds) { failures.get() shouldBeGreaterThanOrEqual 6 }
      agent.agentId shouldBe originalAgentId

      isSendingResult.set(false)
      eventually(30.seconds) {
        agent.agentId.shouldNotBeEmpty()
        agent.agentId shouldNotBe originalAgentId
      }
    }
  }

  // Answers the connection's heartbeats with [answer], and returns the stub that does. Every other RPC still reaches
  // the real proxy.
  private fun answerHeartbeats(answer: () -> HeartBeatResponse): ProxyServiceCoroutineStub {
    val grpcService = agent.grpcService
    val stub = spyk(grpcService.grpcStub)
    coEvery { stub.sendHeartBeat(any(), any<Metadata>()) } answers { answer() }
    // With a deadline set, sendHeartBeat derives a fresh stub per call (stubWithDeadline) and the spy would never be
    // consulted. A unary deadline of 0 gives heartbeats none either (Agent.heartbeatDeadlineSecs).
    grpcService.unaryDeadlineSecs = 0
    grpcService.grpcStub = stub
    return stub
  }
}

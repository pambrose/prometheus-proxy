@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.prometheus.Agent
import io.prometheus.common.TestPorts.PROXY_AGENT_PORT
import io.prometheus.common.agentOptions
import io.prometheus.grpc.ProxyServiceGrpcKt
import io.prometheus.grpc.ScrapeRequest
import io.prometheus.grpc.scrapeRequest
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.flow.flowOf

// AgentGrpcService.readRequestsFromProxy has each scrape request it forwards counted in the connection's backlog, but
// no keepalive, and one that arrives as the connection closes must leave none waiting. A count that drifted upward had
// the agent report itself unhealthy in the end. These drive the real method on a real Agent; only the gRPC stub is
// replaced.
class AgentBacklogDriftTest : StringSpec() {
  private val agents = mutableListOf<Agent>()

  // A real Agent whose proxy stream delivers [requests].
  private fun agentStreaming(vararg requests: ScrapeRequest): Agent =
    Agent(
      options = agentOptions(["--proxy", "localhost:$PROXY_AGENT_PORT"], exitOnMissingConfig = false),
      inProcessServerName = "backlog-drift-test",
      testMode = true,
    ).also { agent ->
      agents += agent
      agent.agentId = "backlog-agent"
      agent.grpcService.grpcStub =
        mockk<ProxyServiceGrpcKt.ProxyServiceCoroutineStub>(relaxed = true).also { stub ->
          every { stub.readRequestsFromProxy(any(), any()) } returns flowOf(*requests)
        }
    }

  private fun request(id: Long) =
    scrapeRequest {
      agentId = "backlog-agent"
      scrapeId = id
      path = "metrics"
    }

  init {
    afterTest {
      agents.forEach { it.grpcService.shutDown() }
      agents.clear()
    }

    "readRequestsFromProxy should count each forwarded request in the backlog" {
      val agent = agentStreaming(request(1), request(2))
      val context = AgentConnectionContext(2)

      agent.grpcService.readRequestsFromProxy(mockk(relaxed = true), context)

      context.backlog shouldBe 2
    }

    // The proxy's keepalive on a quiet stream is no scrape, so it takes no slot: one counted and then skipped would
    // never give its slot back, as no scrape runs to finish it, and the backlog would climb with every keepalive.
    "readRequestsFromProxy should count no keepalive in the backlog" {
      val agent = agentStreaming(scrapeRequest { keepalive = true }, request(1))
      val context = AgentConnectionContext(2)

      agent.grpcService.readRequestsFromProxy(mockk(relaxed = true), context)

      context.backlog shouldBe 1
    }

    // The connection is closing, so the request can't be handed on: the failure propagates, ending the stream, and
    // the request waits for nothing.
    "readRequestsFromProxy should end, and leave no request waiting, when the connection has closed" {
      val agent = agentStreaming(request(1))
      val closed = AgentConnectionContext(1).also { it.close() }

      shouldThrow<ClosedSendChannelException> {
        agent.grpcService.readRequestsFromProxy(mockk(relaxed = true), closed)
      }

      closed.backlog shouldBe 0
    }
  }
}

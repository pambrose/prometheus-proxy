@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.prometheus.Agent
import io.prometheus.common.TestPorts.PROXY_AGENT_PORT

class EndpointFailoverTest : StringSpec() {
  // advanceEndpoint() reports whether there was another endpoint to move to, so a single-endpoint agent
  // returns false -- which is what tells the caller not to rebuild the channel.
  private fun grpcServiceWithEndpoints(count: Int): AgentGrpcService =
    mockk<AgentGrpcService>(relaxed = true).also { every { it.advanceEndpoint() } returns (count > 1) }

  // A real service for a mock agent whose failover list is [endpoints]. Its channels are never dialed.
  private fun grpcServiceFor(vararg endpoints: String): AgentGrpcService {
    val options = mockk<AgentOptions>(relaxed = true)
    every { options.proxyHostname } returns endpoints.joinToString(",")
    every { options.certChainFilePath } returns ""
    every { options.privateKeyFilePath } returns ""
    every { options.trustCertCollectionFilePath } returns ""
    every { options.keepAliveTimeSecs } returns -1L
    every { options.keepAliveTimeoutSecs } returns -1L
    every { options.overrideAuthority } returns ""
    every { options.agentToken } returns ""
    val agent = mockk<Agent>(relaxed = true)
    every { agent.options } returns options
    every { agent.isZipkinEnabled } returns false
    every { agent.activityLog } returns null
    every { agent.metrics(any<AgentMetrics.() -> Unit>()) } answers {}
    return AgentGrpcService(agent, options, "")
  }

  init {
    "the first attempt should use the existing channel without rotating or rebuilding" {
      val grpc = grpcServiceWithEndpoints(2)

      EndpointFailover(grpc).beforeAttempt(previousAttemptConnected = false)

      verify(exactly = 0) { grpc.advanceEndpoint() }
      verify(exactly = 0) { grpc.resetEndpoint() }
      verify(exactly = 0) { grpc.resetGrpcStubs() }
    }

    "a failed connect should move to the next endpoint and rebuild the channel" {
      val grpc = grpcServiceWithEndpoints(2)
      val failover = EndpointFailover(grpc)

      failover.beforeAttempt(previousAttemptConnected = false)
      failover.beforeAttempt(previousAttemptConnected = false)

      verify(exactly = 1) { grpc.advanceEndpoint() }
      verify(exactly = 1) { grpc.resetGrpcStubs() }
      verify(exactly = 0) { grpc.resetEndpoint() }
    }

    "a failed connect with a single endpoint should keep the existing channel" {
      val grpc = grpcServiceWithEndpoints(1)
      val failover = EndpointFailover(grpc)

      failover.beforeAttempt(previousAttemptConnected = false)
      failover.beforeAttempt(previousAttemptConnected = false)

      verify(exactly = 0) { grpc.resetGrpcStubs() }
    }

    "a registered connection that later drops should return to the primary endpoint" {
      val grpc = grpcServiceWithEndpoints(2)
      val failover = EndpointFailover(grpc)

      failover.beforeAttempt(previousAttemptConnected = false)
      failover.registrationSucceeded()
      failover.beforeAttempt(previousAttemptConnected = true)

      verify(exactly = 1) { grpc.resetEndpoint() }
      verify(exactly = 1) { grpc.resetGrpcStubs() }
      verify(exactly = 0) { grpc.advanceEndpoint() }
    }

    // A proxy that accepts the connection but rejects registration (for example, a different auth config)
    // never became usable. Returning to the primary would retry that same proxy forever and never reach a
    // healthy endpoint later in the list.
    "a connection whose registration was rejected should move to the next endpoint" {
      val grpc = grpcServiceWithEndpoints(2)
      val failover = EndpointFailover(grpc)

      failover.beforeAttempt(previousAttemptConnected = false)
      // Connected, but registration threw, so registrationSucceeded() was never called.
      failover.beforeAttempt(previousAttemptConnected = true)

      verify(exactly = 1) { grpc.advanceEndpoint() }
      verify(exactly = 0) { grpc.resetEndpoint() }
      verify(exactly = 1) { grpc.resetGrpcStubs() }
    }

    "a rejected registration on a single endpoint should still rebuild the spent channel" {
      val grpc = grpcServiceWithEndpoints(1)
      val failover = EndpointFailover(grpc)

      failover.beforeAttempt(previousAttemptConnected = false)
      failover.beforeAttempt(previousAttemptConnected = true)

      verify(exactly = 1) { grpc.resetGrpcStubs() }
    }

    "a successful registration should count only for the attempt that registered" {
      val grpc = grpcServiceWithEndpoints(2)
      val failover = EndpointFailover(grpc)

      failover.beforeAttempt(previousAttemptConnected = false)
      failover.registrationSucceeded()
      failover.beforeAttempt(previousAttemptConnected = true)
      clearMocks(grpc, answers = false)

      // This attempt connected but did not register.
      failover.beforeAttempt(previousAttemptConnected = true)

      verify(exactly = 1) { grpc.advanceEndpoint() }
      verify(exactly = 0) { grpc.resetEndpoint() }
    }

    // The specs above count each attempt's calls, not their order: a rebuild before the move, or a move without one,
    // has the attempt dial the endpoint the agent just left. Against a real service, each attempt's channel has to be
    // bound to the endpoint the attempt uses, the one its registration names.
    "each attempt's channel should be bound to the endpoint the attempt uses" {
      val (primary, backup, standby) = ["primary", "backup", "standby"].map { "$it:$PROXY_AGENT_PORT" }
      val grpc = grpcServiceFor(primary, backup, standby)
      try {
        val failover = EndpointFailover(grpc)

        fun attempt(
          previousAttemptConnected: Boolean,
          expected: String,
        ) {
          failover.beforeAttempt(previousAttemptConnected)
          withClue(expected) {
            grpc.channel.authority() shouldBe expected
            grpc.currentEndpoint.spec shouldBe expected
          }
        }

        attempt(previousAttemptConnected = false, expected = primary)
        // The connect failed.
        attempt(previousAttemptConnected = false, expected = backup)
        // Connected, and the proxy refused the registration.
        attempt(previousAttemptConnected = true, expected = standby)
        // Registered, then dropped.
        failover.registrationSucceeded()
        attempt(previousAttemptConnected = true, expected = primary)
      } finally {
        grpc.shutDown()
      }
    }
  }
}

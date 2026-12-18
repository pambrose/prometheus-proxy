@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.prometheus.Agent
import io.prometheus.common.GrpcConstants.META_AGENT_ID_KEY

class AgentClientInterceptorTest : StringSpec() {
  // A mock agent whose agentId starts as [agentId] and keeps what's assigned to it, as the Agent's does.
  private fun mockAgent(agentId: String = ""): Agent {
    var current = agentId
    return mockk<Agent>(relaxed = true).also {
      every { it.agentId } answers { current }
      every { it.agentId = any() } answers { current = firstArg() }
    }
  }

  // A call through an AgentClientInterceptor for [agent], started with [original] as its listener: the call the
  // interceptor made on the next channel, and the listener it wrapped around [original], which gRPC hands the proxy's
  // headers.
  private fun startedCall(
    agent: Agent,
    original: ClientCall.Listener<Any> = mockk(relaxed = true),
  ): Pair<ClientCall<Any, Any>, ClientCall.Listener<Any>> {
    val listener = slot<ClientCall.Listener<Any>>()
    val underlying = mockk<ClientCall<Any, Any>>(relaxed = true)
    every { underlying.start(capture(listener), any()) } answers {}
    val next = mockk<Channel>(relaxed = true)
    every { next.newCall(any<MethodDescriptor<Any, Any>>(), any()) } returns underlying

    AgentClientInterceptor(agent)
      .interceptCall(mockk<MethodDescriptor<Any, Any>>(relaxed = true), CallOptions.DEFAULT, next)
      .start(original, Metadata())
    return underlying to listener.captured
  }

  private fun agentIdHeader(agentId: String) = Metadata().apply { put(META_AGENT_ID_KEY, agentId) }

  init {
    // ==================== Interceptor Call Tests ====================

    // The interceptor is installed on the channel the call goes through, which the agent replaces at each reconnect,
    // so it must go on through the channel it's given, and it assigns the agentId only from the proxy's headers.
    "interceptCall should make its call on the next channel, never the agent's, and assign no agentId" {
      ["", "existing-id"].forEach { agentId ->
        withClue("agentId '$agentId'") {
          val agent = mockAgent(agentId)
          val method = mockk<MethodDescriptor<Any, Any>>(relaxed = true)
          val next = mockk<Channel>(relaxed = true)

          AgentClientInterceptor(agent).interceptCall(method, CallOptions.DEFAULT, next).shouldNotBeNull()

          verify { next.newCall(method, CallOptions.DEFAULT) }
          verify(exactly = 0) { agent.grpcService }
          verify(exactly = 0) { agent.agentId = any() }
        }
      }
    }

    // ==================== onHeaders Tests ====================

    "onHeaders should assign agentId when header is present" {
      val agent = mockAgent()
      val original = mockk<ClientCall.Listener<Any>>(relaxed = true)
      val (_, listener) = startedCall(agent, original)

      val headers = agentIdHeader("test-agent-42")
      listener.onHeaders(headers)

      agent.agentId shouldBe "test-agent-42"
      verify { original.onHeaders(headers) }
    }

    // Every call on the connection goes through the interceptor, so the ID the proxy assigned at connect has to
    // survive the headers of every later call, whatever they carry: one with another ID, or none, which would cancel
    // the call were the agent still waiting for its ID.
    "onHeaders should keep an agentId already assigned, whatever a later call's headers say" {
      val agent = mockAgent(agentId = "first-id")
      val original = mockk<ClientCall.Listener<Any>>(relaxed = true)
      val (underlying, listener) = startedCall(agent, original)

      val otherId = agentIdHeader("second-id")
      listener.onHeaders(otherId)
      val noId = Metadata()
      listener.onHeaders(noId)

      agent.agentId shouldBe "first-id"
      verify(exactly = 0) { underlying.cancel(any(), any()) }
      verify { original.onHeaders(otherId) }
      verify { original.onHeaders(noId) }
    }

    // A header that's missing, empty, or holding an ID the agent can't take cancels the call, and none reaches the
    // agent, so the connect fails. Throwing from onHeaders breaks gRPC's ClientCall.Listener contract, leaving the
    // transport's behavior undefined, and an empty ID once reached the agent before a check() threw, so it believed
    // it registered under an ID the proxy refuses on every later RPC. December 16 #28: an ID holding a line break let a
    // hostile proxy, or anyone on a plaintext connection, forge lines in the agent's log, which logs the ID it's
    // assigned, and one of any length made each line naming it as long.
    "onHeaders should cancel with INTERNAL, assigning no agentId, for a header missing, empty, or one it can't take" {
      [null, "", "7\n2026-12-16 INFO forged", "7".repeat(AssignedAgentId.MAX_CHARS + 1)].forEach { assigned ->
        withClue("header '$assigned'") {
          val agent = mockAgent()
          val original = mockk<ClientCall.Listener<Any>>(relaxed = true)
          val (underlying, listener) = startedCall(agent, original)
          val cause = slot<StatusRuntimeException>()
          every { underlying.cancel(match { "AGENT_ID" in it }, capture(cause)) } answers {}

          shouldNotThrowAny { listener.onHeaders(assigned?.let { agentIdHeader(it) } ?: Metadata()) }

          cause.isCaptured shouldBe true
          cause.captured.status.code shouldBe Status.Code.INTERNAL
          cause.captured.status.description shouldContain "AGENT_ID"
          verify(exactly = 0) { original.onHeaders(any()) }
          verify(exactly = 0) { agent.agentId = any() }
        }
      }
    }
  }
}

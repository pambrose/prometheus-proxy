@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.prometheus.Agent
import io.prometheus.common.GrpcConstants

class AgentClientInterceptorTest : StringSpec() {
  private fun createMockAgent(agentId: String = ""): Agent {
    val mockChannel = mockk<ManagedChannel>(relaxed = true)

    val mockGrpcService = mockk<AgentGrpcService>(relaxed = true)
    every { mockGrpcService.channel } returns mockChannel

    val mockAgent = mockk<Agent>(relaxed = true)
    every { mockAgent.agentId } returns agentId
    every { mockAgent.grpcService } returns mockGrpcService

    return mockAgent
  }

  init {
    // ==================== Interceptor Call Tests ====================

    "interceptCall should return a non-null client call" {
      val mockAgent = createMockAgent()
      val interceptor = AgentClientInterceptor(mockAgent)

      val mockMethod = mockk<MethodDescriptor<Any, Any>>(relaxed = true)
      val mockChannel = mockk<Channel>(relaxed = true)

      val result = interceptor.interceptCall(mockMethod, CallOptions.DEFAULT, mockChannel)

      result.shouldNotBeNull()
    }

    "interceptCall should use next channel parameter" {
      val mockAgent = createMockAgent()
      val interceptor = AgentClientInterceptor(mockAgent)

      val mockMethod = mockk<MethodDescriptor<Any, Any>>(relaxed = true)
      val mockChannel = mockk<Channel>(relaxed = true)

      interceptor.interceptCall(mockMethod, CallOptions.DEFAULT, mockChannel)

      // The interceptor should delegate to the next channel, not agent.grpcService.channel
      verify { mockChannel.newCall(mockMethod, CallOptions.DEFAULT) }
      verify(exactly = 0) { mockAgent.grpcService }
    }

    "interceptCall should not modify agent id when already set" {
      val mockAgent = createMockAgent(agentId = "existing-id")
      val interceptor = AgentClientInterceptor(mockAgent)

      val mockMethod = mockk<MethodDescriptor<Any, Any>>(relaxed = true)
      val mockChannel = mockk<Channel>(relaxed = true)

      interceptor.interceptCall(mockMethod, CallOptions.DEFAULT, mockChannel)

      // When agentId is already set, the interceptor should not overwrite it during call setup
      verify(exactly = 0) { mockAgent.agentId = any() }
    }

    "interceptCall with empty agentId should create forwarding call" {
      val mockAgent = createMockAgent(agentId = "")
      val interceptor = AgentClientInterceptor(mockAgent)

      val mockMethod = mockk<MethodDescriptor<Any, Any>>(relaxed = true)
      val mockChannel = mockk<Channel>(relaxed = true)

      val call = interceptor.interceptCall(mockMethod, CallOptions.DEFAULT, mockChannel)

      // Interceptor should create a forwarding call successfully even with empty agentId
      // The agentId extraction happens in onHeaders callback, not during interceptCall
      call.shouldNotBeNull()
    }

    // ==================== onHeaders Tests ====================

    "interceptCall with empty agentId should use next channel parameter" {
      val mockAgent = mockk<Agent>(relaxed = true)
      every { mockAgent.agentId } returns ""

      val interceptor = AgentClientInterceptor(mockAgent)
      val mockMethod = mockk<MethodDescriptor<Any, Any>>(relaxed = true)
      val mockNextChannel = mockk<Channel>(relaxed = true)

      val call = interceptor.interceptCall(mockMethod, CallOptions.DEFAULT, mockNextChannel)

      call.shouldNotBeNull()
      // The interceptor should delegate to the next channel in the chain
      verify { mockNextChannel.newCall(mockMethod, CallOptions.DEFAULT) }
      verify(exactly = 0) { mockAgent.grpcService }
    }

    "starting a call should not assign agentId when one is already set" {
      val mockAgent = mockk<Agent>(relaxed = true)
      every { mockAgent.agentId } returns "existing-id"

      val interceptor = AgentClientInterceptor(mockAgent)
      val mockMethod = mockk<MethodDescriptor<Any, Any>>(relaxed = true)
      val mockNextChannel = mockk<Channel>(relaxed = true)

      val call = interceptor.interceptCall(mockMethod, CallOptions.DEFAULT, mockNextChannel)

      // Start the call
      call.start(mockk(relaxed = true), Metadata())

      // The relaxed underlying call never calls the listener, so onHeaders doesn't run here: this checks only that
      // starting the call assigns no agentId
      verify(exactly = 0) { mockAgent.agentId = any() }
    }

    "onHeaders should assign agentId when header is present" {
      // Use a backing variable so the mock tracks agentId state across get/set
      var currentAgentId = ""
      val mockAgent = mockk<Agent>(relaxed = true)
      every { mockAgent.agentId } answers { currentAgentId }
      every { mockAgent.agentId = any() } answers { currentAgentId = firstArg() }

      val interceptor = AgentClientInterceptor(mockAgent)
      val mockMethod = mockk<MethodDescriptor<Any, Any>>(relaxed = true)

      // Capture the wrapped listener when start is called on the underlying call
      val listenerSlot = slot<ClientCall.Listener<Any>>()
      val mockUnderlyingCall = mockk<ClientCall<Any, Any>>(relaxed = true)
      every { mockUnderlyingCall.start(capture(listenerSlot), any()) } answers {}

      val mockNextChannel = mockk<Channel>(relaxed = true)
      every { mockNextChannel.newCall(any<MethodDescriptor<Any, Any>>(), any()) } returns mockUnderlyingCall

      val call = interceptor.interceptCall(mockMethod, CallOptions.DEFAULT, mockNextChannel)
      call.start(mockk(relaxed = true), Metadata())

      // Trigger onHeaders with a valid AGENT_ID header
      val headers = Metadata()
      headers.put(GrpcConstants.META_AGENT_ID_KEY, "test-agent-42")
      listenerSlot.captured.onHeaders(headers)

      // The agentId should have been assigned
      currentAgentId shouldBe "test-agent-42"
      verify { mockAgent.agentId = "test-agent-42" }
    }

    "onHeaders should cancel call when agent ID key is missing from headers" {
      val mockAgent = mockk<Agent>(relaxed = true)
      every { mockAgent.agentId } returns ""

      val interceptor = AgentClientInterceptor(mockAgent)
      val mockMethod = mockk<MethodDescriptor<Any, Any>>(relaxed = true)

      // Capture the wrapped listener when start is called on the underlying call
      val listenerSlot = slot<ClientCall.Listener<Any>>()
      val mockUnderlyingCall = mockk<ClientCall<Any, Any>>(relaxed = true)
      every { mockUnderlyingCall.start(capture(listenerSlot), any()) } answers {}

      val mockNextChannel = mockk<Channel>(relaxed = true)
      every { mockNextChannel.newCall(any<MethodDescriptor<Any, Any>>(), any()) } returns mockUnderlyingCall

      val originalListener = mockk<ClientCall.Listener<Any>>(relaxed = true)
      val call = interceptor.interceptCall(mockMethod, CallOptions.DEFAULT, mockNextChannel)
      call.start(originalListener, Metadata())

      // Before the fix, this threw StatusRuntimeException from inside onHeaders,
      // violating the gRPC ClientCall.Listener contract and causing undefined transport behavior.
      // After the fix, it cancels the underlying call instead of throwing.
      listenerSlot.captured.onHeaders(Metadata())

      // The underlying call should have been cancelled with the error details
      verify { mockUnderlyingCall.cancel(match { it.contains("AGENT_ID") }, any<StatusRuntimeException>()) }
      // The original listener's onHeaders should NOT have been called
      verify(exactly = 0) { originalListener.onHeaders(any()) }
      // agentId should not have been assigned
      verify(exactly = 0) { mockAgent.agentId = any() }
    }

    // A header that is present but empty must take the same cancel path as a missing one. Letting it through
    // reached a check() inside onHeaders, and throwing from a listener callback is exactly what the cancel
    // path exists to avoid -- the gRPC ClientCall.Listener contract forbids it and the transport behavior is
    // undefined. It also assigned the empty id to the agent before throwing, so the agent was left believing
    // it had registered under an id the proxy would reject on every later RPC.
    "onHeaders should cancel rather than throw when the agent ID header is present but empty" {
      var currentAgentId = ""
      val mockAgent = mockk<Agent>(relaxed = true)
      every { mockAgent.agentId } answers { currentAgentId }
      every { mockAgent.agentId = any() } answers { currentAgentId = firstArg() }

      val interceptor = AgentClientInterceptor(mockAgent)
      val mockMethod = mockk<MethodDescriptor<Any, Any>>(relaxed = true)

      val listenerSlot = slot<ClientCall.Listener<Any>>()
      val mockUnderlyingCall = mockk<ClientCall<Any, Any>>(relaxed = true)
      every { mockUnderlyingCall.start(capture(listenerSlot), any()) } answers {}

      val mockNextChannel = mockk<Channel>(relaxed = true)
      every { mockNextChannel.newCall(any<MethodDescriptor<Any, Any>>(), any()) } returns mockUnderlyingCall

      val originalListener = mockk<ClientCall.Listener<Any>>(relaxed = true)
      val call = interceptor.interceptCall(mockMethod, CallOptions.DEFAULT, mockNextChannel)
      call.start(originalListener, Metadata())

      val headers = Metadata()
      headers.put(GrpcConstants.META_AGENT_ID_KEY, "")
      shouldNotThrowAny { listenerSlot.captured.onHeaders(headers) }

      verify { mockUnderlyingCall.cancel(match { it.contains("AGENT_ID") }, any<StatusRuntimeException>()) }
      verify(exactly = 0) { originalListener.onHeaders(any()) }
      // The empty id must never reach the agent, so a later reconnect still sees an unassigned agentId.
      currentAgentId shouldBe ""
    }

    // December 16 #28: an agentId holding a line break let a hostile proxy, or anyone on a plaintext connection, forge
    // lines in the agent's log, which logs the ID it's assigned, and one of any length made each line naming it as
    // long. Neither reaches the agent: the call is cancelled, as for a missing header, so the connect fails.
    "onHeaders should cancel, assigning no agentId, when the header holds one the agent can't take" {
      ["7\n2026-12-16 INFO forged", "7".repeat(AssignedAgentId.MAX_CHARS + 1)].forEach { assigned ->
        var currentAgentId = ""
        val mockAgent = mockk<Agent>(relaxed = true)
        every { mockAgent.agentId } answers { currentAgentId }
        every { mockAgent.agentId = any() } answers { currentAgentId = firstArg() }

        val listenerSlot = slot<ClientCall.Listener<Any>>()
        val mockUnderlyingCall = mockk<ClientCall<Any, Any>>(relaxed = true)
        every { mockUnderlyingCall.start(capture(listenerSlot), any()) } answers {}
        val mockNextChannel = mockk<Channel>(relaxed = true)
        every { mockNextChannel.newCall(any<MethodDescriptor<Any, Any>>(), any()) } returns mockUnderlyingCall

        val originalListener = mockk<ClientCall.Listener<Any>>(relaxed = true)
        val call =
          AgentClientInterceptor(mockAgent)
            .interceptCall(mockk<MethodDescriptor<Any, Any>>(relaxed = true), CallOptions.DEFAULT, mockNextChannel)
        call.start(originalListener, Metadata())

        val headers = Metadata()
        headers.put(GrpcConstants.META_AGENT_ID_KEY, assigned)
        listenerSlot.captured.onHeaders(headers)

        verify { mockUnderlyingCall.cancel(match { it.contains("AGENT_ID") }, any<StatusRuntimeException>()) }
        verify(exactly = 0) { originalListener.onHeaders(any()) }
        currentAgentId shouldBe ""
      }
    }

    "onHeaders missing agent ID should cancel with INTERNAL status and descriptive message" {
      val mockAgent = mockk<Agent>(relaxed = true)
      every { mockAgent.agentId } returns ""

      val interceptor = AgentClientInterceptor(mockAgent)
      val mockMethod = mockk<MethodDescriptor<Any, Any>>(relaxed = true)

      val listenerSlot = slot<ClientCall.Listener<Any>>()
      val causeSlot = slot<StatusRuntimeException>()
      val msgSlot = slot<String>()
      val mockUnderlyingCall = mockk<ClientCall<Any, Any>>(relaxed = true)
      every { mockUnderlyingCall.start(capture(listenerSlot), any()) } answers {}
      every { mockUnderlyingCall.cancel(capture(msgSlot), capture(causeSlot)) } answers {}

      val mockNextChannel = mockk<Channel>(relaxed = true)
      every { mockNextChannel.newCall(any<MethodDescriptor<Any, Any>>(), any()) } returns mockUnderlyingCall

      val call = interceptor.interceptCall(mockMethod, CallOptions.DEFAULT, mockNextChannel)
      call.start(mockk(relaxed = true), Metadata())

      // Should not throw — cancels the call instead
      listenerSlot.captured.onHeaders(Metadata())

      // Verify the cancel was called with the correct status and message
      msgSlot.captured shouldContain "AGENT_ID"
      causeSlot.captured.status.code shouldBe Status.Code.INTERNAL
      causeSlot.captured.status.description.shouldContain("AGENT_ID")
    }
  }
}

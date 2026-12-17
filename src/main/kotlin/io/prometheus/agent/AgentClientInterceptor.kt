@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.ClientInterceptor
import io.grpc.ForwardingClientCall
import io.grpc.ForwardingClientCallListener
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.prometheus.Agent
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.GrpcConstants.META_AGENT_ID_KEY

internal class AgentClientInterceptor(
  private val agent: Agent,
) : ClientInterceptor {
  override fun <ReqT, RespT> interceptCall(
    method: MethodDescriptor<ReqT, RespT>,
    callOptions: CallOptions,
    next: Channel,
  ): ClientCall<ReqT, RespT> {
    val delegate = next.newCall(method, callOptions)
    return object : ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(delegate) {
      override fun start(
        responseListener: Listener<RespT>,
        metadata: Metadata,
      ) {
        super.start(
          object : ForwardingClientCallListener.SimpleForwardingClientCallListener<RespT>(responseListener) {
            override fun onHeaders(headers: Metadata) {
              // Grab agent_id from headers if not already assigned
              synchronized(agent) {
                if (agent.agentId.isEmpty()) {
                  // Every ID the agent can't take (AssignedAgentId), a missing or empty one, an overlong one, or one
                  // holding a control character, cancels the call, so the agent never keeps it: an empty one once
                  // reached a check() that threw from this callback, leaving the agent believing it had registered
                  // under an id the proxy rejects on every later RPC, and one holding a line break forged lines in
                  // the agent's log (December 16 #28).
                  val agentId = headers.get(META_AGENT_ID_KEY).orEmpty()
                  val problem = AssignedAgentId.problem(agentId)
                  if (problem != null) {
                    // Cancel the call instead of throwing from the listener callback.
                    // Throwing from onHeaders violates the gRPC ClientCall.Listener contract
                    // and can cause undefined transport behavior.
                    val msg = "The proxy's agentId in the AGENT_ID header $problem"
                    logger.error { msg }
                    delegate.cancel(msg, StatusRuntimeException(Status.INTERNAL.withDescription(msg)))
                    return
                  }
                  agent.agentId = agentId
                  logger.info { "Assigned agentId: ${shownValue(agentId)} to $agent" }
                }
              }

              super.onHeaders(headers)
            }
          },
          metadata,
        )
      }
    }
  }

  companion object {
    private val logger = logger {}
  }
}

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
                  // takeIf sends a present-but-empty header down the same cancel path as a missing one.
                  // It used to reach the ?.also branch, which assigned the empty id and only then failed a
                  // check() -- throwing from the callback the cancel path below exists to avoid, and leaving
                  // the agent believing it had registered under an id the proxy rejects on every later RPC.
                  headers.get(META_AGENT_ID_KEY)
                    ?.takeIf { it.isNotEmpty() }
                    ?.also { agentId ->
                      agent.agentId = agentId
                      logger.info { "Assigned agentId: $agentId to $agent" }
                    } ?: run {
                    // Cancel the call instead of throwing from the listener callback.
                    // Throwing from onHeaders violates the gRPC ClientCall.Listener contract
                    // and can cause undefined transport behavior.
                    val msg = "Headers missing or empty AGENT_ID key"
                    logger.error { msg }
                    delegate.cancel(msg, StatusRuntimeException(Status.INTERNAL.withDescription(msg)))
                    return
                  }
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

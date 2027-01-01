package io.prometheus.proxy

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.grpc.ForwardingServerCall.SimpleForwardingServerCall
import io.grpc.ForwardingServerCallListener.SimpleForwardingServerCallListener
import io.grpc.Grpc
import io.grpc.Metadata
import io.grpc.MethodDescriptor.Marshaller
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.ServerMethodDefinition
import io.grpc.ServerServiceDefinition
import io.grpc.ServiceDescriptor
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.prometheus.common.KeyedThrottle
import io.prometheus.common.warnThrottled
import io.prometheus.proxy.ProxyServerTransportFilter.Companion.displayHost
import io.prometheus.proxy.ProxyServiceImpl.Companion.UNKNOWN_ADDRESS
import java.io.IOException
import java.io.InputStream
import kotlin.concurrent.atomics.AtomicBoolean

/**
 * Refuses a call whose message gRPC can't read, such as one that isn't valid protobuf, which no agent sends.
 *
 * gRPC reads a message before the call's handler sees it, and logs one it can't read at SEVERE, with a stack trace. So
 * a service added as [marked] gives such a message as a mark instead, and this interceptor ends its call, with the
 * status gRPC has for it. The handler never sees the message, so it's no sign of an agent's activity, and counts as
 * nothing an agent sent. It's logged at WARN once a minute for each host and identity, and twenty times in all
 * ([KeyedThrottle.forWarnings]), and otherwise at DEBUG.
 *
 * It also keeps a handler from closing a call gRPC has already ended, such as one whose message is too large, since
 * gRPC takes the second close for an error of the connection, which other calls share.
 *
 * It goes around every interceptor but the authentication, whose refusals come first, so the others, such as tracing,
 * see each call's end.
 *
 * @param warnings which hosts and identities may have such a call logged at WARN now
 */
internal class UnreadableMessages(
  private val warnings: KeyedThrottle<String> = KeyedThrottle.forWarnings(),
) : ServerInterceptor {
  override fun <ReqT, RespT> interceptCall(
    call: ServerCall<ReqT, RespT>,
    requestHeaders: Metadata,
    handler: ServerCallHandler<ReqT, RespT>,
  ): ServerCall.Listener<ReqT> {
    val endingOnce = EndingOnce(call)
    return object : SimpleForwardingServerCallListener<ReqT>(handler.startCall(endingOnce, requestHeaders)) {
      override fun onMessage(message: ReqT) {
        if (message !is Unreadable) {
          super.onMessage(message)
        } else if (endingOnce.end()) {
          warn(call, message.status)
          call.close(message.status, Metadata())
          // gRPC tells a handler only of an end that isn't the server's
          super.onCancel()
        }
      }

      override fun onCancel() {
        endingOnce.end()
        super.onCancel()
      }
    }
  }

  private fun warn(
    call: ServerCall<*, *>,
    status: Status,
  ) {
    val host = call.attributes.get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR)?.let(::displayHost) ?: UNKNOWN_ADDRESS
    val identity = AgentAuthManager.AGENT_IDENTITY_KEY.get()?.let { " (identity '${it.name}')" }.orEmpty()
    logger.warnThrottled(warnings, "$host$identity") {
      "Refused a ${call.methodDescriptor.bareMethodName}() call from $host$identity, whose message gRPC can't read: " +
        "${status.code}: ${status.description}"
    }
  }

  // [call], which ends once: a close that comes after its end, by this interceptor, its client, or gRPC, does nothing.
  private class EndingOnce<ReqT, RespT>(
    call: ServerCall<ReqT, RespT>,
  ) : SimpleForwardingServerCall<ReqT, RespT>(call) {
    private val ended = AtomicBoolean(false)

    // Whether this ends the call, which had not ended yet.
    fun end(): Boolean = ended.compareAndSet(expectedValue = false, newValue = true)

    override fun close(
      status: Status,
      trailers: Metadata,
    ) {
      if (end())
        super.close(status, trailers)
    }
  }

  // What a message gRPC can't read is given as, in the message's place, with the status its call ends with.
  private class Unreadable(
    val status: Status,
  )

  private class MarkingMarshaller<T>(
    private val inner: Marshaller<T>,
  ) : Marshaller<T> {
    override fun stream(value: T): InputStream = inner.stream(value)

    // The mark isn't a T, which gRPC never finds out: it hands what it gets here to the call's listener as it is, and
    // that's the interceptor's.
    @Suppress("UNCHECKED_CAST")
    override fun parse(stream: InputStream): T =
      try {
        inner.parse(stream)
      } catch (e: StatusRuntimeException) {
        Unreadable(e.status) as T
      } catch (e: IOException) {
        // A compressed message that can't be decompressed, read before it's parsed, as RelayUpdateLimit does
        Unreadable(Status.INTERNAL.withDescription("Can't read the message").withCause(e)) as T
      }
  }

  companion object {
    private val logger = logger {}

    /** [definition], with a message gRPC can't read given as a mark: for a server with this interceptor only. */
    fun marked(definition: ServerServiceDefinition): ServerServiceDefinition =
      definition.mapMethods { method -> method.withRequestMarshaller { MarkingMarshaller(it) } }
  }
}

/** This service with each of its methods as [transform] gives it, which keeps its name. */
internal fun ServerServiceDefinition.mapMethods(
  transform: (ServerMethodDefinition<*, *>) -> ServerMethodDefinition<*, *>,
): ServerServiceDefinition {
  // gRPC checks that a service's methods are the very descriptors its service descriptor lists, so the descriptor is
  // built again from the methods, in its order, and with its schema, which reflection reads.
  val original = serviceDescriptor
  val methods = original.methods.map { transform(getMethod(it.fullMethodName)) }
  val descriptor =
    ServiceDescriptor
      .newBuilder(original.name)
      .setSchemaDescriptor(original.schemaDescriptor)
      .apply { methods.forEach { addMethod(it.methodDescriptor) } }
      .build()
  return ServerServiceDefinition
    .builder(descriptor)
    .apply { methods.forEach { addMethod(it) } }
    .build()
}

/** This method, its requests read by the marshaller [transform] makes of its own. */
internal fun <ReqT, RespT> ServerMethodDefinition<ReqT, RespT>.withRequestMarshaller(
  transform: (Marshaller<ReqT>) -> Marshaller<ReqT>,
): ServerMethodDefinition<ReqT, RespT> =
  methodDescriptor.let {
    ServerMethodDefinition.create(
      it.toBuilder(transform(it.requestMarshaller), it.responseMarshaller).build(),
      serverCallHandler,
    )
  }

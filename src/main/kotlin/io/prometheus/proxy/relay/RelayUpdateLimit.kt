package io.prometheus.proxy.relay

import com.google.common.io.ByteStreams
import com.google.protobuf.Empty
import io.grpc.KnownLength
import io.grpc.MethodDescriptor
import io.grpc.ServerMethodDefinition
import io.grpc.ServerServiceDefinition
import io.grpc.ServiceDescriptor
import io.prometheus.agent.relay.RelayCodec
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.ProxyServiceGrpc
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * The size limit on each message of an agent's dashboard update stream, checked before the message is parsed.
 *
 * gRPC parses every message it takes, up to the 4 MiB the agent port takes, before the handler sees it, and a
 * [DashboardUpdate] of empty path rows parses to some 83 times its size, so a few such messages at once could fill the
 * proxy's heap (December 4 audit, #1). No agent sends one larger than [RelayCodec.MAX_MESSAGE_BYTES]: `RelayDiffer`
 * splits its batches to fit, and [RelayCopy] refuses one past it. So a larger message parses to [OVERSIZED], which the
 * stream refuses. It returns a mark rather than throwing, since gRPC logs a message it can't parse at SEVERE, with a
 * stack trace, which any caller could repeat.
 */
internal object RelayUpdateLimit {
  /** What an update past the limit parses to: never a message an agent sent, as only this instance is it. */
  val OVERSIZED: DashboardUpdate = DashboardUpdate.newBuilder().setAgentId("(oversized)").build()

  /** [definition], the proxy's service, with its dashboard update stream's messages limited. */
  fun limited(definition: ServerServiceDefinition): ServerServiceDefinition {
    val name = ProxyServiceGrpc.getWriteDashboardUpdatesToProxyMethod().fullMethodName

    @Suppress("UNCHECKED_CAST")
    val updates = definition.getMethod(name) as ServerMethodDefinition<DashboardUpdate, Empty>
    val limitedUpdates =
      updates.methodDescriptor.let {
        ServerMethodDefinition.create(
          it.toBuilder(LimitedMarshaller(it.requestMarshaller), it.responseMarshaller).build(),
          updates.serverCallHandler,
        )
      }

    // gRPC checks that a service's methods are the very descriptors its service descriptor lists, so the descriptor
    // is built again from the same methods, in its order, and with its schema, which reflection reads.
    val original = definition.serviceDescriptor
    val methods =
      original.methods
        .map { definition.getMethod(it.fullMethodName) }
        .map { if (it === updates) limitedUpdates else it }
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

  // Parses a message within the limit with [inner], and any larger to [OVERSIZED]. gRPC hands over an uncompressed
  // message, as every agent sends, as a stream that knows its length, which goes to [inner] unread, so it keeps its
  // fast path; a compressed one is read, at most a byte past the limit, to learn its size.
  private class LimitedMarshaller(
    private val inner: MethodDescriptor.Marshaller<DashboardUpdate>,
  ) : MethodDescriptor.Marshaller<DashboardUpdate> {
    override fun stream(value: DashboardUpdate): InputStream = inner.stream(value)

    override fun parse(stream: InputStream): DashboardUpdate =
      if (stream is KnownLength) {
        if (stream.available() > RelayCodec.MAX_MESSAGE_BYTES) OVERSIZED else inner.parse(stream)
      } else {
        val bytes = ByteStreams.toByteArray(ByteStreams.limit(stream, RelayCodec.MAX_MESSAGE_BYTES + 1L))
        if (bytes.size > RelayCodec.MAX_MESSAGE_BYTES) OVERSIZED else inner.parse(ByteArrayInputStream(bytes))
      }
  }
}

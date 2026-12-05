package io.prometheus.proxy.relay

import com.google.common.io.ByteStreams
import com.google.protobuf.Empty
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
 * splits its batches to fit, and [RelayCopy] refuses one past it. So the update stream's marshaller reads no further,
 * and a larger message parses to [OVERSIZED], which the stream refuses. It returns a mark rather than throwing, since
 * gRPC logs a message it can't parse at SEVERE, with a stack trace, which any caller could repeat.
 */
internal object RelayUpdateLimit {
  /** What an update past the limit parses to: never a message an agent sent, as only this instance is it. */
  val OVERSIZED: DashboardUpdate = DashboardUpdate.newBuilder().setAgentId("(oversized)").build()

  /** [definition], the proxy's service, with its dashboard update stream's messages limited to [maxBytes] each. */
  fun limited(
    definition: ServerServiceDefinition,
    maxBytes: Int = RelayCodec.MAX_MESSAGE_BYTES,
  ): ServerServiceDefinition {
    val name = ProxyServiceGrpc.getWriteDashboardUpdatesToProxyMethod().fullMethodName
    val original = definition.serviceDescriptor

    @Suppress("UNCHECKED_CAST")
    val updates = original.methods.single { it.fullMethodName == name } as MethodDescriptor<DashboardUpdate, Empty>
    val limitedUpdates =
      updates.toBuilder(LimitedMarshaller(updates.requestMarshaller, maxBytes), updates.responseMarshaller).build()

    // gRPC checks that a service's methods are the very descriptors its service descriptor lists, so the descriptor
    // is built again, with the limited method in place of the original and the same schema, which reflection reads.
    val descriptor =
      ServiceDescriptor
        .newBuilder(original.name)
        .setSchemaDescriptor(original.schemaDescriptor)
        .apply { original.methods.forEach { addMethod(if (it === updates) limitedUpdates else it) } }
        .build()
    return ServerServiceDefinition
      .builder(descriptor)
      .apply {
        definition.methods.forEach { method ->
          if (method.methodDescriptor === updates) {
            @Suppress("UNCHECKED_CAST")
            addMethod(limitedUpdates, (method as ServerMethodDefinition<DashboardUpdate, Empty>).serverCallHandler)
          } else {
            addMethod(method)
          }
        }
      }.build()
  }

  // Reads at most one byte past [maxBytes] of a message, and parses it with [inner] only when it's within them.
  private class LimitedMarshaller(
    private val inner: MethodDescriptor.Marshaller<DashboardUpdate>,
    private val maxBytes: Int,
  ) : MethodDescriptor.Marshaller<DashboardUpdate> {
    override fun stream(value: DashboardUpdate): InputStream = inner.stream(value)

    override fun parse(stream: InputStream): DashboardUpdate {
      val bytes = ByteStreams.toByteArray(ByteStreams.limit(stream, maxBytes + 1L))
      return if (bytes.size > maxBytes) OVERSIZED else inner.parse(ByteArrayInputStream(bytes))
    }
  }
}

package io.prometheus.proxy.relay

import com.google.common.io.ByteStreams
import com.google.protobuf.Empty
import io.grpc.KnownLength
import io.grpc.MethodDescriptor
import io.grpc.ServerMethodDefinition
import io.grpc.ServerServiceDefinition
import io.prometheus.agent.relay.RelayCodec
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.ProxyServiceGrpc
import io.prometheus.proxy.mapMethods
import io.prometheus.proxy.withRequestMarshaller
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
    return definition.mapMethods { method ->
      if (method.methodDescriptor.fullMethodName == name) limitedUpdates(method) else method
    }
  }

  @Suppress("UNCHECKED_CAST")
  private fun limitedUpdates(method: ServerMethodDefinition<*, *>): ServerMethodDefinition<*, *> =
    (method as ServerMethodDefinition<DashboardUpdate, Empty>).withRequestMarshaller { LimitedMarshaller(it) }

  // Parses a message within the limit with [inner], and any larger to [OVERSIZED]. gRPC hands over an uncompressed
  // message, as every agent sends, as a stream that knows its length, which goes to [inner] unread, so it keeps its
  // fast path; a compressed one is read, at most a byte past the limit, to learn its size.
  private class LimitedMarshaller(
    private val inner: MethodDescriptor.Marshaller<DashboardUpdate>,
  ) : MethodDescriptor.Marshaller<DashboardUpdate> {
    override fun stream(value: DashboardUpdate): InputStream = inner.stream(value)

    override fun parse(stream: InputStream): DashboardUpdate {
      val sized =
        if (stream is KnownLength)
          stream
        else
          ByteArrayInputStream(ByteStreams.toByteArray(ByteStreams.limit(stream, RelayCodec.MAX_MESSAGE_BYTES + 1L)))
      return if (sized.available() > RelayCodec.MAX_MESSAGE_BYTES) OVERSIZED else inner.parse(sized)
    }
  }
}

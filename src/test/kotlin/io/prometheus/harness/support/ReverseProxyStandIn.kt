package io.prometheus.harness.support

import io.grpc.CallOptions
import io.grpc.ClientCall
import io.grpc.Grpc
import io.grpc.HandlerRegistry
import io.grpc.InsecureChannelCredentials
import io.grpc.InsecureServerCredentials
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Server
import io.grpc.ServerCall
import io.grpc.ServerMethodDefinition
import io.grpc.Status
import io.prometheus.common.LOOPBACK_HOST
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.timer
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * A gRPC relay on [port], in front of the proxy's agent port, [proxyPort], standing in for a reverse proxy such as
 * nginx: it passes each call on as it is, knowing nothing of its messages, and ends one that has carried no message
 * either way for [idleTimeout], as nginx's `grpc_read_timeout` and `client_body_timeout` do. A case can also end one
 * stream itself ([end]), and count what the agent has sent on one ([sentByAgent]).
 *
 * It holds one connection to the proxy for every agent, as nginx can, and keeps it open when they go, so the proxy and
 * the agent both need their transport filter disabled, but where a case shows what the proxy does when they don't.
 */
internal class ReverseProxyStandIn(
  port: Int,
  proxyPort: Int,
  private val idleTimeout: Duration = Duration.INFINITE,
) : AutoCloseable {
  private val calls: MutableSet<RelayedCall> = ConcurrentHashMap.newKeySet()
  private val sent = ConcurrentHashMap<String, Int>()
  private val channel: ManagedChannel =
    Grpc.newChannelBuilderForAddress(LOOPBACK_HOST, proxyPort, InsecureChannelCredentials.create()).build()
  private val server: Server =
    Grpc.newServerBuilderForPort(port, InsecureServerCredentials.create())
      .fallbackHandlerRegistry(Registry())
      .build()
      .start()
  private val idleCheck =
    timer("relay-idle", daemon = true, period = CHECK_MILLIS) {
      calls.filter { it.quietFor > idleTimeout }.forEach { it.end() }
    }

  /** Ends the calls to [method] that are open, and returns how many there were. */
  fun end(method: String): Int = calls.filter { it.method == method }.onEach { it.end() }.size

  /** How many messages agents have sent on calls to [method]. */
  fun sentByAgent(method: String): Int = sent[method] ?: 0

  override fun close() {
    idleCheck.cancel()
    server.shutdownNow().awaitTermination(CLOSE_WAIT_SECS, TimeUnit.SECONDS)
    channel.shutdownNow().awaitTermination(CLOSE_WAIT_SECS, TimeUnit.SECONDS)
  }

  // Takes a call to any method, its messages as bytes.
  private inner class Registry : HandlerRegistry() {
    override fun lookupMethod(
      methodName: String,
      authority: String?,
    ): ServerMethodDefinition<ByteArray, ByteArray> =
      ServerMethodDefinition.create(
        MethodDescriptor
          .newBuilder(BytesMarshaller, BytesMarshaller)
          .setFullMethodName(methodName)
          .setType(MethodDescriptor.MethodType.UNKNOWN)
          .build(),
      ) { call, headers ->
        RelayedCall(call, channel.newCall(call.methodDescriptor, CallOptions.DEFAULT)).start(headers)
      }
  }

  // One call, relayed: what the agent sends goes to [toProxy], and what the proxy answers to [toAgent]. Only the
  // proxy's listener sends to the agent or closes its call, so ending a call cancels it at the proxy, whose listener
  // then closes the agent's. The timer ends a call while the agent may be sending on it, and gRPC takes nothing on a
  // cancelled call, so what goes to the proxy goes under a lock, and only until the call has ended.
  private inner class RelayedCall(
    private val toAgent: ServerCall<ByteArray, ByteArray>,
    private val toProxy: ClientCall<ByteArray, ByteArray>,
  ) {
    val method: String = toAgent.methodDescriptor.bareMethodName.orEmpty()

    @Volatile
    private var lastMessage = TimeSource.Monotonic.markNow()
    private var ended = false

    val quietFor: Duration get() = lastMessage.elapsedNow()

    private val fromAgent =
      object : ServerCall.Listener<ByteArray>() {
        override fun onMessage(message: ByteArray) {
          lastMessage = TimeSource.Monotonic.markNow()
          sent.merge(method, 1, Int::plus)
          unlessEnded { sendMessage(message) }
          toAgent.request(1)
        }

        override fun onHalfClose() = unlessEnded { halfClose() }

        override fun onCancel() = end()
      }

    private val fromProxy =
      object : ClientCall.Listener<ByteArray>() {
        override fun onHeaders(headers: Metadata) = toAgent.sendHeaders(headers)

        override fun onMessage(message: ByteArray) {
          lastMessage = TimeSource.Monotonic.markNow()
          toAgent.sendMessage(message)
          toProxy.request(1)
        }

        override fun onClose(
          status: Status,
          trailers: Metadata,
        ) {
          calls -= this@RelayedCall
          // A call this relay ended reads to the agent as nginx's timeout does: the gateway gave up on it
          toAgent.close(if (status.code == Status.Code.CANCELLED) ENDED else status, trailers)
        }
      }

    // Begins the call at the proxy, and returns what takes the agent's side of it
    fun start(headers: Metadata): ServerCall.Listener<ByteArray> {
      calls += this
      toProxy.start(fromProxy, headers)
      toProxy.request(1)
      toAgent.request(1)
      return fromAgent
    }

    fun end() =
      unlessEnded {
        ended = true
        cancel("Ended by the reverse proxy", null)
      }

    private fun unlessEnded(send: ClientCall<ByteArray, ByteArray>.() -> Unit) =
      synchronized(this) { if (!ended) toProxy.send() }
  }

  // Messages sent and read as they are.
  object BytesMarshaller : MethodDescriptor.Marshaller<ByteArray> {
    override fun stream(value: ByteArray): InputStream = value.inputStream()

    override fun parse(stream: InputStream): ByteArray = stream.readBytes()
  }

  companion object {
    private const val CHECK_MILLIS = 100L
    private const val CLOSE_WAIT_SECS = 5L
    private val ENDED = Status.UNAVAILABLE.withDescription("Ended by the reverse proxy")
  }
}

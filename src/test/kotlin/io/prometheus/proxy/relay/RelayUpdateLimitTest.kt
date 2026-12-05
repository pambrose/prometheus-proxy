@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.relay

import com.google.protobuf.Empty
import io.grpc.MethodDescriptor
import io.grpc.ServerServiceDefinition
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import io.mockk.mockk
import io.prometheus.agent.relay.RelayCodec
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.ProxyServiceGrpc
import io.prometheus.grpc.dashboardUpdate
import io.prometheus.proxy.ProxyServiceImpl

class RelayUpdateLimitTest : StringSpec() {
  private val updatesName = ProxyServiceGrpc.getWriteDashboardUpdatesToProxyMethod().fullMethodName

  private fun service(): ServerServiceDefinition = ProxyServiceImpl(mockk(relaxed = true)).bindService()

  @Suppress("UNCHECKED_CAST")
  private fun ServerServiceDefinition.updatesMethod(): MethodDescriptor<DashboardUpdate, Empty> =
    getMethod(updatesName).methodDescriptor as MethodDescriptor<DashboardUpdate, Empty>

  // An update of [size] bytes on the wire: a tag byte, the agent ID's length, of one to three bytes, and the agent ID.
  private fun updateOfSize(size: Int): DashboardUpdate =
    (size - 2 downTo 0)
      .asSequence()
      .map { length -> dashboardUpdate { agentId = "a".repeat(length) } }
      .first { it.serializedSize <= size }
      .also { it.serializedSize shouldBe size }

  // What [method] parses [update] to, sent through its own marshaller, as the agent's channel sends it.
  private fun MethodDescriptor<DashboardUpdate, Empty>.roundTrip(update: DashboardUpdate): DashboardUpdate =
    parseRequest(streamRequest(update))

  init {
    "an update at the limit should parse as sent, and one a byte past it to OVERSIZED" {
      val method = RelayUpdateLimit.limited(service(), maxBytes = 64).updatesMethod()

      method.roundTrip(updateOfSize(64)) shouldBe updateOfSize(64)
      method.roundTrip(updateOfSize(65)) shouldBeSameInstanceAs RelayUpdateLimit.OVERSIZED
    }

    "the limit should default to the largest update an agent sends" {
      val method = RelayUpdateLimit.limited(service()).updatesMethod()

      method.roundTrip(updateOfSize(RelayCodec.MAX_MESSAGE_BYTES)) shouldBe updateOfSize(RelayCodec.MAX_MESSAGE_BYTES)
      method.roundTrip(updateOfSize(RelayCodec.MAX_MESSAGE_BYTES + 1)) shouldBeSameInstanceAs
        RelayUpdateLimit.OVERSIZED
    }

    // gRPC refuses a service whose methods aren't the descriptors its service descriptor lists, and reflection lists
    // only a service whose descriptor keeps its schema.
    "every other method, and the service's schema, should be kept as they were" {
      val original = service()
      val limited = RelayUpdateLimit.limited(original)

      limited.serviceDescriptor.schemaDescriptor shouldBeSameInstanceAs original.serviceDescriptor.schemaDescriptor
      limited.methods shouldHaveSize original.methods.size
      original.methods.forEach { method ->
        val kept = limited.getMethod(method.methodDescriptor.fullMethodName)
        kept.serverCallHandler shouldBeSameInstanceAs method.serverCallHandler
        if (method.methodDescriptor.fullMethodName == updatesName)
          kept.methodDescriptor shouldNotBeSameInstanceAs method.methodDescriptor
        else
          kept.methodDescriptor shouldBeSameInstanceAs method.methodDescriptor
      }
    }
  }
}

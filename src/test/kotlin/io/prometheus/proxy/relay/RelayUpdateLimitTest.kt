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
import java.io.ByteArrayInputStream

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

  private val atLimit = updateOfSize(RelayCodec.MAX_MESSAGE_BYTES)
  private val pastLimit = updateOfSize(RelayCodec.MAX_MESSAGE_BYTES + 1)

  init {
    // The marshaller's own stream knows its length, as gRPC's stream of an uncompressed message does.
    "an update of the largest size an agent sends should parse as sent, and one a byte larger to OVERSIZED" {
      val method = RelayUpdateLimit.limited(service()).updatesMethod()

      method.parseRequest(method.streamRequest(atLimit)) shouldBe atLimit
      method.parseRequest(method.streamRequest(pastLimit)) shouldBeSameInstanceAs RelayUpdateLimit.OVERSIZED
    }

    // As gRPC's stream of a compressed message, which only reading tells the length of.
    "the limit should hold for a stream that doesn't know its length" {
      val method = RelayUpdateLimit.limited(service()).updatesMethod()

      method.parseRequest(ByteArrayInputStream(atLimit.toByteArray())) shouldBe atLimit
      method.parseRequest(ByteArrayInputStream(pastLimit.toByteArray())) shouldBeSameInstanceAs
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

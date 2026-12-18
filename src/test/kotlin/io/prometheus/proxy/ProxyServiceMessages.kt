@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import com.google.protobuf.ByteString
import io.grpc.Context
import io.grpc.kotlin.GrpcContextElement
import io.prometheus.grpc.ChunkedScrapeResponse
import io.prometheus.grpc.chunkData
import io.prometheus.grpc.chunkedScrapeResponse
import io.prometheus.grpc.headerData
import io.prometheus.grpc.scrapeResponse
import io.prometheus.grpc.summaryData
import kotlinx.coroutines.withContext
import java.util.zip.CRC32

// What an agent sends ProxyServiceImpl, for the specs that call its RPCs directly: a result, a chunked transfer or its
// parts, and the connection and identity a call arrives with.

// The calls below run [block] with a value on the gRPC Context, as a server call does. GrpcContextElement carries the
// Context, which is thread-local, across the block's suspensions, so the block may resume on another thread.

/** Runs [block] as a call on the connection the transport filter assigned [connectionAgentId] to. */
internal suspend fun <T> onConnection(
  connectionAgentId: String,
  block: suspend () -> T,
): T = withContextValue(ProxyServerInterceptor.CONNECTION_AGENT_ID_KEY, connectionAgentId, block)

/** Runs [block] as a call that authenticated as [identity], as AgentAuthServerInterceptor attaches it. */
internal suspend fun <T> withIdentity(
  identity: AgentIdentity,
  block: suspend () -> T,
): T = withContextValue(AgentAuthManager.AGENT_IDENTITY_KEY, identity, block)

private suspend fun <V, T> withContextValue(
  key: Context.Key<V>,
  value: V,
  block: suspend () -> T,
): T = withContext(GrpcContextElement(Context.current().withValue(key, value))) { block() }

/** A successful plain-text result for scrape [id] from agent [sender]. */
internal fun resultFrom(
  sender: String,
  id: Long,
) = scrapeResponse {
  agentId = sender
  scrapeId = id
  validResponse = true
  statusCode = 200
  contentAsText = "metric 1"
}

/** The header of a chunked transfer for [scrapeId] from [agentId]. */
internal fun chunkedHeaderFrom(
  agentId: String,
  scrapeId: Long,
) = chunkedScrapeResponse {
  header = headerData {
    headerValidResponse = true
    headerScrapeId = scrapeId
    headerAgentId = agentId
    headerStatusCode = 200
    headerContentType = "text/plain"
  }
}

/** A chunk of [data] for [scrapeId], numbered [count], whose checksum is [checksum]'s. */
internal fun chunkFor(
  scrapeId: Long,
  data: ByteArray,
  count: Int = 1,
  checksum: CRC32 = CRC32().apply { update(data) },
) = chunkedScrapeResponse {
  chunk = chunkData {
    chunkScrapeId = scrapeId
    chunkCount = count
    chunkByteCount = data.size
    chunkChecksum = checksum.value
    chunkBytes = ByteString.copyFrom(data)
  }
}

/** The chunks of a transfer for [scrapeId] that sends [parts] in order, each checksum taken over the parts so far. */
internal fun chunksFor(
  scrapeId: Long,
  parts: List<ByteArray>,
): List<ChunkedScrapeResponse> {
  val checksum = CRC32()
  return parts.mapIndexed { index, part -> chunkFor(scrapeId, part, index + 1, checksum.apply { update(part) }) }
}

/** The summary of a transfer for [scrapeId] whose [count] chunks were [data]. */
internal fun summaryFor(
  scrapeId: Long,
  data: ByteArray,
  count: Int = 1,
) = chunkedScrapeResponse {
  summary = summaryData {
    summaryScrapeId = scrapeId
    summaryChunkCount = count
    summaryByteCount = data.size
    summaryChecksum = CRC32().apply { update(data) }.value
  }
}

/** A whole chunked transfer for [id] from [sender]: its header, one chunk, and its summary. */
internal fun transferFrom(
  sender: String,
  id: Long,
): List<ChunkedScrapeResponse> {
  val data = "metric 1".toByteArray()
  return [chunkedHeaderFrom(sender, id), chunkFor(id, data), summaryFor(id, data)]
}

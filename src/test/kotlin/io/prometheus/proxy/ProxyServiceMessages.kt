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
// parts, and the connection a call arrives on.

/**
 * Runs [block] as a call on the connection the transport filter assigned [connectionAgentId] to. GrpcContextElement
 * carries the gRPC Context, which is thread-local, across the block's suspensions, as it does for a server call, so the
 * block may resume on another thread, as an attached Context, detached when the block ends, didn't allow.
 */
internal suspend fun <T> onConnection(
  connectionAgentId: String,
  block: suspend () -> T,
): T {
  val context = Context.current().withValue(ProxyServerInterceptor.CONNECTION_AGENT_ID_KEY, connectionAgentId)
  return withContext(GrpcContextElement(context)) { block() }
}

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

/** The summary of a transfer for [scrapeId] whose one chunk was [data]. */
internal fun summaryFor(
  scrapeId: Long,
  data: ByteArray,
) = chunkedScrapeResponse {
  summary = summaryData {
    summaryScrapeId = scrapeId
    summaryChunkCount = 1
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

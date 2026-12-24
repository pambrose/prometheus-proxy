package io.prometheus.proxy

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.ktor.http.ContentType
import io.ktor.http.ContentType.Text
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.prometheus.Proxy
import io.prometheus.Proxy.ScrapeWarning
import io.prometheus.common.warnThrottled
import io.prometheus.proxy.ProxyConstants.CACHE_CONTROL_VALUE
import io.prometheus.proxy.ProxyConstants.MISSING_PATH_MSG
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream

internal object ProxyUtils {
  private val logger = logger {}

  // The scrape outcomes these responses record in proxy_scrape_requests_total's type label.
  internal const val INVALID_AGENT_CONTEXT_LABEL = "invalid_agent_context"
  internal const val INVALID_PATH_LABEL = "invalid_path"
  internal const val MISSING_PATH_LABEL = "missing_path"

  /**
   * Decoded scrape content plus its byte length, already counted during decompression: [text], its length in UTF-8, or
   * for a protobuf body [binary], [text] then being empty.
   */
  data class DecodedContent(
    val text: String,
    val byteCount: Long,
    val binary: BinaryBody? = null,
  )

  // How much of a body unzip decodes between the parts it gives its take, so a large body is charged as it grows in a
  // few hundred steps rather than once for each read, which can yield as little as one input buffer inflates to.
  private const val TAKE_STEP = 64L * 1024L

  // Decompress and return both the text and its byte length. The byte count is the running total
  // computed for the zip-bomb guard anyway, so callers can record the response-size metric without
  // re-encoding the (potentially multi-MB) decoded String with a throwaway toByteArray() call. Each part of the body is
  // given to [take] as it's decoded, before it's kept, a step at a time and the rest at the end, so a caller can
  // charge it, or stop the decoding by throwing, before the body is held whole.
  fun ByteArray.unzip(
    maxSize: Long,
    take: (Long) -> Unit = {},
  ): DecodedContent {
    val decoded = ByteArrayOutputStream()
    val byteCount = unzipTo(decoded, maxSize, take)
    return DecodedContent(decoded.toString(Charsets.UTF_8), byteCount)
  }

  // Decompresses a protobuf body as unzip does a text one, and returns its bytes, which no charset decodes without
  // loss.
  fun ByteArray.unzipBinary(
    maxSize: Long,
    take: (Long) -> Unit = {},
  ): DecodedContent {
    val decoded = ByteArrayOutputStream()
    val byteCount = unzipTo(decoded, maxSize, take)
    return DecodedContent("", byteCount, BinaryBody(decoded.toByteArray()))
  }

  // Decompresses into [out], as copyWithin copies, and returns how many bytes it held; an empty array holds none.
  private fun ByteArray.unzipTo(
    out: ByteArrayOutputStream,
    maxSize: Long,
    take: (Long) -> Unit,
  ): Long = if (isEmpty()) 0L else GZIPInputStream(ByteArrayInputStream(this)).use { it.copyWithin(out, maxSize, take) }

  // Copies this stream into [out], giving each part to [take] before it's kept, and returns how many bytes it copied;
  // throws ContentTooLargeException past [maxSize], which the scrape logs, throttled (ScrapeDispatch), as an agent can
  // send such a body every scrape.
  private fun InputStream.copyWithin(
    out: ByteArrayOutputStream,
    maxSize: Long,
    take: (Long) -> Unit,
  ): Long {
    val buffer = ByteArray(1024)
    var totalBytes = 0L
    var taken = 0L
    while (true) {
      val len = read(buffer)
      if (len <= 0) break
      totalBytes += len
      if (totalBytes > maxSize)
        throw ContentTooLargeException("Unzipped content size exceeds limit of $maxSize bytes")
      if (totalBytes - taken >= TAKE_STEP) {
        take(totalBytes - taken)
        taken = totalBytes
      }
      out.write(buffer, 0, len)
    }
    if (totalBytes > taken)
      take(totalBytes - taken)
    return totalBytes
  }

  // A body the agent sent plain, and its UTF-8 byte length, held to the [maxSize] an unzipped body is held to: it is
  // unzipped content already, so proxy.internal.maxUnzippedContentSizeMBytes bounds it too. Only gRPC's message limit
  // bounded it before, so a limit below that, 0 (refuse all content) included, let it through. Throws
  // ContentTooLargeException past it, which the scrape logs, throttled, as unzip's caller does.
  fun String.toDecodedContent(maxSize: Long): DecodedContent {
    val byteCount = toByteArray().size.toLong()
    if (byteCount > maxSize)
      throw ContentTooLargeException("Content size $byteCount exceeds limit of $maxSize bytes")
    return DecodedContent(this, byteCount)
  }

  // A body past proxy.internal.maxUnzippedContentSizeMBytes, unzipped or sent plain.
  class ContentTooLargeException(
    message: String,
  ) : RuntimeException(message)

  fun invalidAgentContextResponse(
    path: String,
    proxy: Proxy,
  ): ResponseResults {
    val message = "Invalid AgentContext for /$path"
    proxy.logActivity(message)
    logger.warnThrottled(proxy.scrapeWarnings[ScrapeWarning.PATH], message) { message }
    return ResponseResults(
      statusCode = HttpStatusCode.NotFound,
      updateMsgs = [INVALID_AGENT_CONTEXT_LABEL],
    )
  }

  fun invalidPathResponse(
    path: String,
    proxy: Proxy,
  ): ResponseResults {
    // Any client of the scrape port names the path, so it's shown cut and escaped, as an agent's is (November #40).
    val message = "Invalid path request /${ProxyPathManager.shownPath(path)}"
    proxy.logActivity(message)
    logger.warnThrottled(proxy.scrapeWarnings[ScrapeWarning.PATH], message) { message }
    return ResponseResults(
      statusCode = HttpStatusCode.NotFound,
      updateMsgs = [INVALID_PATH_LABEL],
    )
  }

  fun emptyPathResponse(proxy: Proxy): ResponseResults {
    proxy.logActivity(MISSING_PATH_MSG)
    logger.info { MISSING_PATH_MSG }
    return ResponseResults(
      statusCode = HttpStatusCode.NotFound,
      updateMsgs = [MISSING_PATH_LABEL],
    )
  }

  fun proxyNotRunningResponse(): ResponseResults {
    logger.info { "Proxy stopped" }
    return ResponseResults(
      statusCode = HttpStatusCode.ServiceUnavailable,
      updateMsgs = [ProxyFailure.PROXY_STOPPED.label],
    )
  }

  fun incrementScrapeRequestCount(
    proxy: Proxy,
    type: String,
  ) {
    if (type.isNotEmpty()) proxy.metrics { scrapeRequestCount.labelValues(type).inc() }
  }

  // Answers with [text], or with [binary] when there is one, a protobuf body's bytes.
  suspend fun ApplicationCall.respondWith(
    text: String,
    contentType: ContentType = Text.Plain.withCharset(Charsets.UTF_8),
    status: HttpStatusCode = HttpStatusCode.OK,
    binary: BinaryBody? = null,
  ) {
    response.header(HttpHeaders.CacheControl, CACHE_CONTROL_VALUE)
    // The scrape port serves agent-supplied bodies from the proxy's origin: a browser must not sniff one into a
    // runnable type, and one opened directly runs sandboxed, without access to that origin.
    response.header("X-Content-Type-Options", "nosniff")
    response.header("Content-Security-Policy", "sandbox")
    if (binary != null)
      respondBytes(binary.bytes, contentType, status)
    else
      respondText(text, contentType, status)
  }
}

/**
 * A scrape's body in protobuf, the one exposition format that isn't text: [bytes], carried and served as the target
 * wrote them. Whatever holds one holds an empty text beside it, so nothing that reads a body as text reads it.
 */
internal class BinaryBody(
  val bytes: ByteArray,
) {
  companion object {
    /**
     * [bodies] as one, a single one uncopied, or null for none. The delimited format is one metric family after
     * another, each led by its length, with nothing before the first or after the last, so bodies end to end make one.
     * Only a consolidated path's agents give more than one, and only when their targets answer in protobuf unasked,
     * since [ScrapeDispatch.submitScrapeRequests] asks for text there.
     */
    fun joined(bodies: List<BinaryBody>): BinaryBody? {
      if (bodies.size < 2)
        return bodies.firstOrNull()
      val joined = ByteArrayOutputStream(bodies.sumOf { it.bytes.size })
      bodies.forEach { joined.writeBytes(it.bytes) }
      return BinaryBody(joined.toByteArray())
    }
  }
}

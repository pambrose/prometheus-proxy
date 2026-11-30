/*
 * Copyright © 2026 Paul Ambrose
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.prometheus.common.dashboard

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parseHeaderValue
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.content.suppressCompression
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/**
 * An asset a dashboard serves at a versioned URL, a script or a brand mark: its [bytes], read once, and the same bytes
 * [gzipped], compressed once, when the asset is made, never per request. The port may have no login, so a request loop
 * must cost no more than writing bytes already in memory.
 */
internal class StaticAsset(
  val bytes: ByteArray,
) {
  /** [bytes] gzipped, for a client whose `Accept-Encoding` allows gzip (see [respondAsset]). */
  val gzipped: ByteArray = gzip(bytes)

  companion object {
    private const val GZIP = "gzip"

    private fun gzip(bytes: ByteArray): ByteArray =
      ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

    /**
     * Whether an `Accept-Encoding` of [header] allows gzip: its quality for gzip, or, where it doesn't name gzip, for
     * `*`, is above zero (RFC 9110 12.5.3), as Ktor's Compression plugin reads it. No header allows none.
     */
    fun acceptsGzip(header: String?): Boolean {
      val codings = parseHeaderValue(header)
      val quality =
        codings.firstOrNull { it.value.equals(GZIP, ignoreCase = true) }?.quality
          ?: codings.firstOrNull { it.value == "*" }?.quality
      return quality != null && quality > 0.0
    }

    /**
     * Answers with [asset] as [type], or with a plain 404 for a name an asset route's allowlist lacks: its gzipped
     * bytes, with `Content-Encoding: gzip`, to a client whose `Accept-Encoding` allows gzip, and its bytes to any
     * other, both with `Vary: Accept-Encoding`, so a shared cache keeps the two apart. The server's Compression plugin,
     * which compresses a page per request, is kept off it, so a client that takes deflate alone gets the bytes as they
     * are.
     */
    suspend fun ApplicationCall.respondAsset(
      asset: StaticAsset?,
      type: ContentType,
    ) {
      if (asset == null) {
        respondText("Not found", ContentType.Text.Plain, HttpStatusCode.NotFound)
        return
      }
      suppressCompression()
      response.header(HttpHeaders.Vary, HttpHeaders.AcceptEncoding)
      val gzip = acceptsGzip(request.headers[HttpHeaders.AcceptEncoding])
      if (gzip) response.header(HttpHeaders.ContentEncoding, GZIP)
      respondBytes(if (gzip) asset.gzipped else asset.bytes, type, HttpStatusCode.OK)
    }
  }
}

package io.prometheus.agent

import com.pambrose.common.util.simpleClassName
import io.prometheus.agent.GzipMembers.Companion.isGzipped
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.Exposition
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import java.io.IOException
import java.nio.charset.CharacterCodingException

/**
 * Undoes a target's `Content-Encoding`. The agent asks a target for none, but some gzip every answer. Nothing read the
 * header, so such a body went on as it was, and Prometheus got bytes it can't parse, or, with a metric filter, none of
 * the metrics.
 *
 * The header alone isn't believed, as plain text is often marked with one by mistake, its charset (`utf-8`) among them,
 * and Prometheus, which looks only for `gzip`, reads that text. So a body is unzipped only when it begins as gzip does,
 * and refused only when it isn't text.
 */
internal object TargetEncoding {
  private val GZIP_NAMES = ["gzip", "x-gzip"]
  private const val IDENTITY = "identity"

  // How much is unzipped between two looks at the size and at whether the scrape goes on
  private const val CHUNK_BYTES = 64 * 1024

  // How much of a header a failure shows
  private const val SHOWN_ENCODING_CHARS = 64

  /**
   * [bytes], a body of [contentType] sent with the `Content-Encoding` header [encoding], with that undone. Unzipping
   * stops just past [maxSize] bytes, so a result larger than that is one to refuse. Throws an [IOException] that names
   * the encoding when the body is gzipped but damaged or cut short, or encoded as the agent can't undo. [ensureActive],
   * called as it unzips, throws to stop it: the scrape's, so its timeout can.
   */
  fun decoded(
    bytes: ByteArray,
    encoding: String,
    contentType: String,
    maxSize: Long,
    ensureActive: () -> Unit,
  ): ByteArray {
    val names = encoding.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() && it != IDENTITY }
    return when {
      names.isEmpty() -> bytes

      names.singleOrNull() in GZIP_NAMES -> if (isGzipped(bytes)) unzipped(bytes, maxSize, ensureActive) else bytes

      // A protobuf body isn't text either way, so it goes on as it is, to be read by what reads protobuf
      Exposition.isProtobufContentType(contentType) || isText(bytes) -> bytes

      else -> throw IOException("The agent can't undo the Content-Encoding of the target's body: ${shown(encoding)}")
    }
  }

  private fun shown(encoding: String): String = shownValue(encoding, SHOWN_ENCODING_CHARS)

  // Whether [bytes] can be metrics in text, if not in UTF-8: a compressed body is neither valid UTF-8 nor free of the
  // control characters no text uses, where one in another charset, such as Latin-1, has none of those.
  private fun isText(bytes: ByteArray): Boolean = bytes.none(::isControl) || isUtf8(bytes)

  private fun isControl(byte: Byte): Boolean = byte in 0..<' '.code && byte.toInt().toChar() !in "\t\n\r"

  private fun isUtf8(bytes: ByteArray): Boolean =
    try {
      val _ = bytes.decodeToString(throwOnInvalidSequence = true)
      true
    } catch (expected: CharacterCodingException) {
      false
    }

  // Every gzip member of [bytes], unzipped, up to a chunk past [maxSize]. Its size counts as it comes, since a small
  // body can unzip to a thousand times its size.
  private fun unzipped(
    bytes: ByteArray,
    maxSize: Long,
    ensureActive: () -> Unit,
  ): ByteArray {
    val text = Buffer()
    val chunk = ByteArray(CHUNK_BYTES)
    try {
      GzipMembers(bytes).use { members ->
        while (text.size <= maxSize) {
          ensureActive()
          val count = members.read(chunk)
          if (count < 0)
            break
          text.write(chunk, 0, count)
        }
      }
    } catch (e: IOException) {
      throw IOException("The target's gzipped body can't be unzipped: ${e.message ?: e.simpleClassName}", e)
    }
    return text.readByteArray()
  }
}

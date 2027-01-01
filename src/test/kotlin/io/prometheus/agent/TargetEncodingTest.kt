@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeInRange
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.prometheus.common.Exposition
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CancellationException
import kotlin.random.Random

class TargetEncodingTest : StringSpec() {
  private fun ByteArray.gzipped(): ByteArray =
    ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(this) } }.toByteArray()

  private fun ByteArray.deflated(): ByteArray =
    ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(this) } }.toByteArray()

  private fun decoded(
    bytes: ByteArray,
    encoding: String,
    contentType: String = "text/plain",
    maxSize: Long = 1024L * 1024L,
    ensureActive: () -> Unit = {},
  ): ByteArray = TargetEncoding.decoded(bytes, encoding, contentType, maxSize, ensureActive)

  init {
    "a gzipped body should be unzipped, whatever its content type" {
      for (encoding in ["gzip", "GZIP", "x-gzip", " gzip ", "identity, gzip"]) {
        for (contentType in ["text/plain", "", Exposition.PROTOBUF_MEDIA_TYPE]) {
          withClue("$encoding $contentType") { decoded(METRICS.gzipped(), encoding, contentType) shouldBe METRICS }
        }
      }
    }

    // A server can send each part of its answer gzipped by itself, one after another
    "every member of a gzipped body should be unzipped" {
      val parts = [METRICS.copyOf(10), METRICS.copyOfRange(10, METRICS.size), byteArrayOf()]

      decoded(parts.map { it.gzipped() }.reduce(ByteArray::plus), "gzip") shouldBe METRICS

      // Parts larger than what's unzipped at once, and one just as large
      val large = [150_000, 64 * 1024, 1].map { Random(it).nextBytes(it) + ByteArray(it) }
      decoded(large.map { it.gzipped() }.reduce(ByteArray::plus), "gzip") shouldBe large.reduce(ByteArray::plus)
    }

    // The gzip command writes the file's name in the header, which a web server that keeps its files gzipped sends
    "a gzipped body should be unzipped whatever fields its header has" {
      val unnamed = METRICS.gzipped()

      // [unnamed], with the header's fields that [flags] tells of, and its checksum when they include that
      fun withFields(
        flags: Int,
        fields: ByteArray,
      ): ByteArray {
        val header = unnamed.copyOf(10).also { it[3] = flags.toByte() } + fields
        val crc = CRC32().also { it.update(header) }.value.toInt()
        val checksum = if (flags and 2 != 0) byteArrayOf(crc.toByte(), (crc shr 8).toByte()) else byteArrayOf()
        return header + checksum + unnamed.copyOfRange(10, unnamed.size)
      }

      val extra = byteArrayOf(0x04, 0x01) + ByteArray(0x104) { it.toByte() }
      val name = "metrics.txt\u0000".encodeToByteArray()
      val comment = "nightly\u0000".encodeToByteArray()
      val headers =
        mapOf(
          2 to byteArrayOf(),
          4 to extra,
          8 to name,
          16 to comment,
          30 to extra + name + comment,
        )
      for ((flags, fields) in headers) {
        val body = withFields(flags, fields)
        withClue(flags) {
          decoded(body + body, "gzip") shouldBe METRICS + METRICS
          for (cut in 10..<10 + fields.size) {
            shouldThrow<IOException> { decoded(body + body.copyOf(cut), "gzip") }.message shouldContain "it's cut short"
          }
        }
      }
      val damaged = withFields(30, extra + name + comment).also { it[20] = (it[20] + 1).toByte() }
      shouldThrow<IOException> { decoded(damaged, "gzip") }.message shouldContain "it's damaged"
    }

    // Read in a loop: a call for each part, as GZIPInputStream makes, would run out of stack here
    "a gzipped body of very many empty parts should be unzipped, with a look at the scrape at each" {
      val empty = byteArrayOf().gzipped()
      val parts = 200_000
      val body = ByteArray(parts * empty.size) { empty[it % empty.size] } + METRICS.gzipped()
      var looks = 0

      decoded(body, "gzip") { looks++ } shouldBe METRICS
      // Each look is a chance to stop, so a scrape that's over doesn't wait for the rest
      looks shouldBeGreaterThan parts
    }

    // Prometheus takes an answer with any encoding but gzip as it is, and targets mark plain text with its charset, or
    // say gzip and send it plain. None of those bodies may be lost, in whatever charset, or empty.
    "a body that isn't encoded should come back as it is, whatever it's marked with" {
      val bodies =
        [
          METRICS,
          METRICS.decodeToString().toByteArray(Charsets.ISO_8859_1),
          // A label can hold any character, a control character too
          "up{a=\"\u0001\u001bü\"} 1\n".encodeToByteArray(),
          byteArrayOf(),
          byteArrayOf(0x1f),
        ]
      for (encoding in ["", "identity", "gzip", "utf-8", "UTF-8", "deflate", "br", "text/plain", ","]) {
        for (body in bodies) {
          withClue("$encoding ${body.decodeToString()}") { decoded(body, encoding) shouldBeSameInstanceAs body }
        }
      }
    }

    "a body in an encoding the agent can't undo should be refused, naming it cut and escaped" {
      for (encoding in ["deflate", "br", "gzip, deflate", "utf-8"]) {
        val failure = withClue(encoding) { shouldThrow<IOException> { decoded(METRICS.deflated(), encoding) } }
        failure.message shouldContain "can't undo the Content-Encoding of the target's body: $encoding"
      }
      val shown = shouldThrow<IOException> { decoded(METRICS.deflated(), "x\u001b[2J" + "y".repeat(500)) }.message
      shown shouldContain "x\\u001b[2Jyyy"
      shown shouldNotContain "y".repeat(100)
    }

    // Its bytes say nothing of whether it's encoded, and it can't be read by what reads protobuf if it is
    "a protobuf body marked with another encoding should come back as it is" {
      val body = METRICS.deflated()

      decoded(body, "utf-8", Exposition.PROTOBUF_MEDIA_TYPE) shouldBeSameInstanceAs body
    }

    // Served in part, as a 200, it would leave out metrics with nothing logged
    "a gzipped body that's damaged or cut short, in any part, should be refused" {
      val whole = METRICS.gzipped()

      fun damagedAt(index: Int) = whole.copyOf().also { it[index] = (it[index] + 1).toByte() }

      val checksum = whole.size - 8
      val length = whole.size - 4
      val broken =
        [1, 2, checksum, length].associate { "damaged at byte $it" to damagedAt(it) } +
          (1..<whole.size).associate { "cut to $it bytes" to whole.copyOf(it) }

      for ((how, part) in broken) {
        // The first part's first two bytes are what says that the body is gzipped
        val bodies = if (part.size < 2 || part[1] != whole[1]) [whole + part] else [part, whole + part]
        for (body in bodies) {
          withClue("$how, of ${body.size}") {
            shouldThrow<IOException> { decoded(body, "gzip") }.message shouldContain
              "The target's gzipped body can't be unzipped: "
          }
        }
      }
      // Data that no compressor writes, its first block of a kind there isn't
      shouldThrow<IOException> { decoded(whole + whole.copyOf().also { it[10] = 7 }, "gzip") }.message shouldContain
        "it's damaged: "
    }

    // A gzipped body can hold a thousand times its size, so the limit is on what has been unzipped so far.
    "unzipping should stop once the result is past the limit" {
      val limit = 100_000L
      val body = ByteArray(50_000_000).gzipped()

      decoded(body, "gzip", maxSize = limit).size.toLong() shouldBeInRange (limit + 1)..(limit + 64 * 1024)
      decoded(ByteArray(limit.toInt()).gzipped(), "gzip", maxSize = limit).size.toLong() shouldBe limit
    }

    "unzipping should stop when the scrape does" {
      var looks = 0

      shouldThrow<CancellationException> {
        decoded(ByteArray(1_000_000).gzipped(), "gzip") { if (++looks == 3) throw CancellationException("scrape over") }
      }.message shouldBe "scrape over"
      looks shouldBe 3
    }
  }

  private companion object {
    val METRICS = "# TYPE up gauge\nup{city=\"Zürich\"} 1\n".encodeToByteArray()
  }
}

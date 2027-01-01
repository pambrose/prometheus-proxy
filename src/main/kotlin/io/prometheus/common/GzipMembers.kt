package io.prometheus.common

import java.io.IOException
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Unzips [bytes], the members of a gzipped body (RFC 1952), one after another, as a server writes them that gzips each
 * part of its answer by itself. Every byte has to belong to a whole member, as it does for Prometheus.
 *
 * It's here in place of `GZIPInputStream`, which takes a member whose header it can't read for the body's end, and so
 * leaves out the metrics from there on and says nothing. That class also goes from a member that holds nothing to the
 * next by calling itself, where this one returns, so its caller sees each. The agent reads a target's body with it, and
 * the proxy an agent's result.
 */
internal class GzipMembers(
  private val bytes: ByteArray,
) : AutoCloseable {
  private val source = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
  private val inflater = Inflater(true)
  private val crc = CRC32()
  private var inMember = false

  /**
   * Unzips at most [chunk]'s size into it, and returns how much, or -1 once every member has been read. It's 0 for a
   * member that holds nothing, since a call reads from one member alone, so its caller can stop between any two. Throws
   * an [IOException] when the bytes are damaged or cut short.
   */
  fun read(chunk: ByteArray): Int =
    try {
      if (!inMember && source.hasRemaining())
        startMember()
      if (inMember) inflate(chunk) else -1
    } catch (e: BufferUnderflowException) {
      throw IOException("it's cut short", e)
    } catch (e: DataFormatException) {
      throw IOException("it's damaged: ${e.message}", e)
    }

  override fun close() = inflater.end()

  private fun startMember() {
    skipHeader()
    crc.reset()
    inflater.reset()
    inflater.setInput(source)
    inMember = true
  }

  // The inflater moves [source] on, and leaves it at the member's checksum and length once it has read the member
  private fun inflate(chunk: ByteArray): Int {
    val count = inflater.inflate(chunk)
    crc.update(chunk, 0, count)
    if (inflater.finished()) {
      requireIntact(source.int == crc.value.toInt() && source.int == inflater.bytesWritten.toInt())
      inMember = false
    } else if (count == 0) {
      throw BufferUnderflowException()
    }
    return count
  }

  // The header's fields, of which a file the gzip command wrote has its name
  private fun skipHeader() {
    val start = source.position()
    requireIntact(source.short == MAGIC && source.get() == DEFLATE)
    val flags = source.get().toInt()
    skip(TIME_AND_SYSTEM_BYTES)
    if (flags and EXTRA != 0)
      skip(source.short.toUShort().toInt())
    if (flags and NAME != 0)
      skipString()
    if (flags and COMMENT != 0)
      skipString()
    if (flags and HEADER_CRC != 0) {
      crc.reset()
      crc.update(bytes, start, source.position() - start)
      requireIntact(source.short == crc.value.toShort())
    }
  }

  private fun skip(count: Int) = repeat(count) { source.get() }

  private fun skipString() {
    do {
      val byte = source.get()
    } while (byte != 0.toByte())
  }

  private fun requireIntact(isIntact: Boolean) {
    if (!isIntact)
      throw IOException("it's damaged")
  }

  companion object {
    // What every member begins with, 1f 8b, as a little-endian number, and the one compression there is
    private const val MAGIC = 0x8b1f.toShort()
    private const val DEFLATE: Byte = 8

    private const val TIME_AND_SYSTEM_BYTES = 6

    // The header's flags, each for a field it has
    private const val HEADER_CRC = 2
    private const val EXTRA = 4
    private const val NAME = 8
    private const val COMMENT = 16

    /** Whether [bytes] begin as every gzipped body does, and as no text does, since they aren't valid UTF-8. */
    fun isGzipped(bytes: ByteArray): Boolean = bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()
  }
}

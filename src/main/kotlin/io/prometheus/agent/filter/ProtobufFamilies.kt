package io.prometheus.agent.filter

import com.google.protobuf.CodedInputStream
import com.google.protobuf.WireFormat
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Reads the families of a body in Prometheus's protobuf format, for [MetricFilter]: a list of
 * `io.prometheus.client.MetricFamily` messages, each with its length in front.
 *
 * It reads a family's name and type and skips the rest, and keeps or drops the family's bytes whole. So what's kept is
 * what the target sent, native histograms and fields the agent doesn't know included, and the filter needs neither
 * Prometheus's message classes nor an object for every sample.
 */
internal object ProtobufFamilies {
  // What a content type's parameters have to be, where it gives them: the one message and encoding Prometheus reads
  private val REQUIRED_PARAMETERS =
    mapOf("proto" to "io.prometheus.client.MetricFamily", "encoding" to "delimited")

  // The tags of a MetricFamily's name, field 1 and a string, type, field 3 and an enum, and metrics, field 4 and a
  // message each: number shl 3 or wire type
  private const val NAME_TAG = (1 shl 3) or WireFormat.WIRETYPE_LENGTH_DELIMITED
  private const val TYPE_TAG = (3 shl 3) or WireFormat.WIRETYPE_VARINT
  private const val METRIC_TAG = (4 shl 3) or WireFormat.WIRETYPE_LENGTH_DELIMITED

  // MetricType.COUNTER, which a family that gives no type is
  private const val COUNTER = 0

  /**
   * The families of [bytes] that [keep], given each one's name and whether it's a counter, keeps: [bytes] itself when
   * that's all of them. One with neither a name nor metrics, which the Prometheus Java client writes for a summary with
   * nothing in it and Prometheus skips, is dropped. [ensureActive], called at each family, throws to stop it.
   *
   * Throws when [contentType], one in the protobuf format, is for another encoding or message, or when a family is cut
   * off, malformed, or has metrics and no name, since nothing then says whether to keep it.
   */
  fun filter(
    bytes: ByteArray,
    contentType: String,
    ensureActive: () -> Unit,
    keep: (name: String, isCounter: Boolean) -> Boolean,
  ): ByteArray {
    requireDelimited(contentType)
    val input = CodedInputStream.newInstance(bytes)
    val kept = ByteArrayOutputStream()
    // Where the families kept since the last one dropped start, which are copied as one
    var keptFrom = 0
    while (!input.isAtEnd) {
      ensureActive()
      val start = input.totalBytesRead
      if (!input.readFamily().isKept(keep)) {
        kept.write(bytes, keptFrom, start - keptFrom)
        keptFrom = input.totalBytesRead
      }
    }
    if (keptFrom == 0)
      return bytes
    kept.write(bytes, keptFrom, bytes.size - keptFrom)
    return kept.toByteArray()
  }

  // Throws unless [contentType] is for delimited MetricFamily messages, as it is when it names no encoding or message.
  // A scrape can ask some targets for the messages' text form, which [filter] can't read.
  private fun requireDelimited(contentType: String) {
    contentType.split(';').drop(1).forEach { parameter ->
      val name = parameter.substringBefore('=').trim().lowercase()
      val required = REQUIRED_PARAMETERS[name]
      val value = parameter.substringAfter('=').trim().trim('"')
      if (required != null && !value.equals(required, ignoreCase = true))
        throw IOException("its content type's $name isn't $required")
    }
  }

  // Reads the family that starts here, its length first
  private fun CodedInputStream.readFamily(): Family {
    val outer = pushLimit(readRawVarint32())
    val family = Family()
    var tag = readTag()
    while (tag != 0) {
      family.readField(tag, this)
      tag = readTag()
    }
    popLimit(outer)
    return family
  }

  // What the filter needs of a family. As protobuf has it, its fields come in any order, and the last of a repeated one
  // wins.
  private class Family {
    private var name = ""
    private var type = COUNTER
    private var hasMetrics = false

    fun readField(
      tag: Int,
      input: CodedInputStream,
    ) {
      when (tag) {
        NAME_TAG -> name = input.readStringRequireUtf8()
        TYPE_TAG -> type = input.readEnum()
        else -> if (!input.skipField(tag)) throw IOException("a metric family ends a group it didn't start")
      }
      if (tag == METRIC_TAG)
        hasMetrics = true
    }

    // [keep]'s verdict on the family, or false for one with neither a name nor metrics
    fun isKept(keep: (name: String, isCounter: Boolean) -> Boolean): Boolean {
      if (name.isEmpty() && hasMetrics)
        throw IOException("a metric family has no name")
      return name.isNotEmpty() && keep(name, type == COUNTER)
    }
  }
}

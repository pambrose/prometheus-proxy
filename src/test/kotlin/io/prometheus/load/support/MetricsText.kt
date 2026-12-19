@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

/**
 * The samples of a page in the Prometheus text format, as the proxy's metrics port serves it: enough of the format to
 * read the gauges the load harness watches (`proxy_agent_map_size`, `jvm_memory_used_bytes{area="heap"}`, …). Comment
 * lines are skipped, and a sample's timestamp, when it has one, is ignored.
 */
class MetricsText(
  text: String,
) {
  data class Sample(
    val name: String,
    val labels: Map<String, String>,
    val value: Double,
  )

  val samples: List<Sample> = text.lineSequence().mapNotNull { parseLine(it.trim()) }.toList()

  /** The value of the first sample of [name] whose labels include [labels], or null when there's none. */
  fun value(
    name: String,
    labels: Map<String, String> = emptyMap(),
  ): Double? = matching(name, labels).firstOrNull()?.value

  /** The sum of every sample of [name] whose labels include [labels], or null when there's none. */
  fun sum(
    name: String,
    labels: Map<String, String> = emptyMap(),
  ): Double? = matching(name, labels).takeIf { it.isNotEmpty() }?.sumOf { it.value }

  private fun matching(
    name: String,
    labels: Map<String, String>,
  ) = samples.filter { sample -> sample.name == name && labels.all { (k, v) -> sample.labels[k] == v } }

  companion object {
    internal fun parseLine(line: String): Sample? {
      if (line.isEmpty() || line.startsWith("#")) return null
      val brace = line.indexOf('{')
      val firstSpace = line.indexOf(' ')
      val labelled = brace in 0 until (if (firstSpace < 0) line.length else firstSpace)
      return if (labelled) labelledSample(line, brace) else plainSample(line, firstSpace)
    }

    // A sample with labels: its name, the label set opened at [brace], and its value.
    private fun labelledSample(
      line: String,
      brace: Int,
    ): Sample? =
      closingBrace(line, brace)?.let { close ->
        parseValue(line.substring(close + 1).trim())?.let { value ->
          Sample(line.substring(0, brace), parseLabels(line.substring(brace + 1, close)), value)
        }
      }

    // A sample with no labels: its name, up to [space], and its value.
    private fun plainSample(
      line: String,
      space: Int,
    ): Sample? =
      if (space < 0)
        null
      else
        parseValue(line.substring(space + 1).trim())?.let { Sample(line.substring(0, space), emptyMap(), it) }

    // The index of the brace that closes the label set opened at [open], skipping braces inside quoted values.
    private fun closingBrace(
      line: String,
      open: Int,
    ): Int? {
      var quoted = false
      var i = open + 1
      while (i < line.length) {
        when {
          quoted && line[i] == '\\' -> i++
          line[i] == '"' -> quoted = !quoted
          !quoted && line[i] == '}' -> return i
        }
        i++
      }
      return null
    }

    // name="value" pairs, separated by commas, with \\, \", and \n escapes in the values.
    internal fun parseLabels(text: String): Map<String, String> {
      val labels = linkedMapOf<String, String>()
      var i = 0
      while (i < text.length) {
        val eq = text.indexOf('=', i)
        if (eq < 0 || eq + 1 >= text.length || text[eq + 1] != '"') break
        val name = text.substring(i, eq).trim().trimStart(',').trim()
        val value = StringBuilder()
        var j = eq + 2
        while (j < text.length && text[j] != '"') {
          if (text[j] == '\\' && j + 1 < text.length) {
            j++
            value.append(if (text[j] == 'n') '\n' else text[j])
          } else {
            value.append(text[j])
          }
          j++
        }
        labels[name] = value.toString()
        i = j + 1
        while (i < text.length && (text[i] == ',' || text[i] == ' ')) i++
      }
      return labels
    }

    private fun parseValue(text: String): Double? =
      when (val token = text.substringBefore(' ')) {
        "+Inf", "Inf" -> Double.POSITIVE_INFINITY
        "-Inf" -> Double.NEGATIVE_INFINITY
        else -> token.toDoubleOrNull()
      }
  }
}

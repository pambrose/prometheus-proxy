package io.prometheus.agent.ktor

import java.io.File
import java.net.ServerSocket

// A port nothing listens on, taken from the OS, then closed: a proxy an agent starts with, and keeps trying to reach
internal fun closedPort(): Int = ServerSocket(0).use { it.localPort }

// A name the plugin's sources read: string("proxy") from its section, or target.string("url") from a paths entry. A
// section's, such as stringMap("labels"), holds keys of its own, so FileSettings reads a key inside it.
internal class SourceRead(
  val name: String,
  val inEntry: Boolean,
  val isSection: Boolean,
) {
  // A key FileSettings reads for the name
  val key get() = if (isSection) "$name.x" else name
}

// Every name the plugin's sources read, by the calls that read them, which FileSettings lists apart from them
internal fun sourceReads(): List<SourceRead> {
  val sources =
    File(PLUGIN_SOURCES)
      .listFiles { file -> file.extension == "kt" }
      .orEmpty()
      .joinToString("\n") { it.readText() }
  return READ_CALL
    .findAll(sources)
    .map { read ->
      val (target, reader, name) = read.destructured
      SourceRead(name = name, inEntry = target.isNotEmpty(), isSection = reader in SECTION_READERS)
    }.toList()
}

private const val PLUGIN_SOURCES = "src/main/kotlin/io/prometheus/agent/ktor"

// A call that reads a name of the plugin's section, or, through target, of a paths entry: string("proxy")
private val READ_CALL =
  Regex("""(target\.)?\b(string|boolean|int|positiveDuration|stringMap|section|has)\("([a-z.-]+)"\)""")
private val SECTION_READERS = setOf("stringMap", "section", "has")

@file:Suppress("UndocumentedPublicFunction")

package io.prometheus.evals

import com.charleskorn.kaml.AnchorsAndAliases
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlScalar

// The parser for every YAML file the checks read. kaml's default refuses anchors and aliases, which compose files and
// Helm values use, so they're permitted.
private val YAML = Yaml(configuration = YamlConfiguration(anchorsAndAliases = AnchorsAndAliases.Permitted()))

private val DOCUMENT_START = Regex("""(?m)^---[ \t]*$""")

// The documents of [text], each parsed, for a file of one, of several joined by `---`, or of none: kaml parses one
// document, and throws on none, so each is split off first, and a document that's empty or only comments is an empty
// map. Throws what kaml does on a document that doesn't parse.
fun yamlDocuments(text: String): List<YamlNode> {
  val documents = DOCUMENT_START.split(text).filter { chunk -> chunk.lines().any { isContent(it) } }
  return if (documents.isEmpty()) [YAML.parseToYamlNode("{}")] else documents.map { YAML.parseToYamlNode(it) }
}

private fun isContent(line: String): Boolean = line.isNotBlank() && !line.trimStart().startsWith("#")

// A map's entries by key, with a `<<` merge key's maps (one, or a list of them) folded in, the map's own keys winning.
fun YamlMap.resolvedEntries(): Map<String, YamlNode> {
  val own = entries.entries.filter { it.key.content != MERGE_KEY }.associate { it.key.content to it.value }
  val merged =
    entries.entries
      .filter { it.key.content == MERGE_KEY }
      .flatMap { (_, value) ->
        when (value) {
          is YamlMap -> [value]
          is YamlList -> value.items.filterIsInstance<YamlMap>()
          else -> []
        }
      }.map { it.resolvedEntries() }
      .fold(emptyMap<String, YamlNode>()) { all, next -> next + all }
  return merged + own
}

fun YamlMap.resolved(key: String): YamlNode? = resolvedEntries()[key]

fun YamlNode.scalarContent(): String? = (this as? YamlScalar)?.content

private const val MERGE_KEY = "<<"

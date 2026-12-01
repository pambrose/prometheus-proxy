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

package io.prometheus.common

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigList
import com.typesafe.config.ConfigObject
import com.typesafe.config.ConfigValue
import io.github.oshai.kotlinlogging.KotlinLogging.logger

// The settings the agent and the proxy read: config/config.conf, the tscfg schema ConfigVals is generated from, which
// the build packages as RESOURCE. HOCON ignores a key it doesn't know, so a misspelled or made-up setting has no
// effect; this finds the keys of a config's agent or proxy section the schema doesn't declare.
internal object SettingsSchema {
  const val RESOURCE = "io/prometheus/common/settings-schema.conf"

  // Read with this class's loader, so an app's own, such as Spring Boot's or Ktor's in development mode, finds it.
  val schema: ConfigObject by lazy {
    ConfigFactory.parseResources(SettingsSchema::class.java.classLoader, RESOURCE).root()
  }

  // A key a config gives that the schema doesn't declare, by its path. [declared] means the schema has the path, with
  // another shape, such as a value where it has an object, which ConfigVals rejects as it reads the config.
  data class Finding(
    val path: String,
    val declared: Boolean,
  )

  // The settings [value] gives under [path] that [schema] doesn't declare, or gives with another shape, such as a value
  // where the schema has an object. tscfg describes a list's entries by its schema's one element: an object of an
  // entry's fields, as for proxy.auth and agent.pathConfigs, or a type name, such as String for a list of strings.
  fun findings(
    path: String,
    value: ConfigValue,
    schema: ConfigValue?,
  ): List<Finding> =
    when {
      schema == null -> {
        [Finding(path = path, declared = false)]
      }

      schema is ConfigList -> {
        listFindings(path, value, schema)
      }

      value is ConfigObject && schema is ConfigObject -> {
        value.flatMap { (key, child) -> findings(if (path.isEmpty()) key else "$path.$key", child, schema[key]) }
      }

      value is ConfigObject || value is ConfigList || schema is ConfigObject -> {
        [Finding(path = path, declared = true)]
      }

      else -> {
        []
      }
    }

  // The findings of a list's entries, each checked against [schema]'s one element. The list may be an object of
  // numbered keys, as a .properties file or -D gives one, which HOCON reads as a list where one is wanted; anything
  // else is a declared key of another shape.
  private fun listFindings(
    path: String,
    value: ConfigValue,
    schema: ConfigList,
  ): List<Finding> {
    val entries =
      (value as? ConfigList)?.mapIndexed { i, entry -> i to entry }
        ?: numberedEntries(value)
        ?: return [Finding(path = path, declared = true)]
    return entries.flatMap { (i, entry) -> findings("$path[$i]", entry, schema.firstOrNull()) }
  }

  // [value]'s entries by their numbers, if it's an object whose every key is a number, or null.
  private fun numberedEntries(value: ConfigValue): List<Pair<Int, ConfigValue>>? {
    val entries = (value as? ConfigObject)?.entries ?: return null
    val numbered = entries.mapNotNull { (key, entry) -> key.toIntOrNull()?.let { it to entry } }
    return numbered.takeIf { it.size == entries.size }?.sortedBy { it.first }
  }

  // The keys [config]'s [section], agent or proxy, gives that the schema doesn't declare, by their full paths, a list
  // entry's with its index: agent.pathConfigs[0].urll. Its other roots, and a key the schema declares with another
  // shape, aren't among them. A schema without the section, as in a build that didn't copy it, checks nothing, rather
  // than call the whole section unknown.
  fun unknownKeys(
    config: Config,
    section: String,
    against: ConfigObject = schema,
  ): List<String> {
    val sectionSchema = against[section]
    return if (sectionSchema != null && config.hasPath(section))
      findings(section, config.getValue(section), sectionSchema).filterNot { it.declared }.map { it.path }
    else
      []
  }

  // Logs a warning for each of [config]'s unknown keys under [section], once the options have read the config, unless
  // WARN is off, when it reads neither the schema nor the config. A key a list's entries repeat, as a config made from
  // a template does, is told once, with how many more entries have it.
  fun warnAboutUnknownKeys(
    config: Config,
    section: String,
  ) {
    if (!logger.isWarnEnabled()) return
    unknownKeys(config, section)
      .groupBy { it.replace(INDEX, LIST_ENTRY) }
      .values
      .forEach { keys -> logger.warn { warning(keys.first(), keys.size - 1) } }
  }

  // What an unknown [key] is told with: that it does nothing, the nearest setting, if one is near, and how many [more]
  // of a list's entries have the same key.
  fun warning(
    key: String,
    more: Int = 0,
  ): String {
    val nearest = suggestion(key)
    val warning = "$key isn't a setting, so it has no effect" + nearest?.let { "; did you mean $it?" }.orEmpty()
    if (more == 0) return warning
    val entries = if (more == 1) "entry" else "entries"
    return warning + (if (nearest == null) "." else "") + " The same key is in $more more $entries."
  }

  // The declared key nearest an unknown [key], a full path whose first segment is its section, ignoring case and a
  // list entry's index: the only one with the same last segment, as for a setting given in the wrong section, or else
  // the nearest by edit distance. A list entry's field is matched against that entry's fields alone, so a field another
  // section shares the name of isn't suggested. A list entry's index is put back, as in agent.pathConfigs[0].url.
  fun suggestion(key: String): String? {
    val wanted = key.replace(INDEX, LIST_ENTRY).lowercase()
    val lastSegment = wanted.substringAfterLast('.')
    val candidates = candidatesFor(wanted)
    val nearest =
      candidates.singleOrNull { it.substringAfterLast('.').lowercase() == lastSegment } ?: nearest(wanted, candidates)
    return nearest?.let { withIndices(it, key) }
  }

  // The candidate at the least edit distance from [wanted], ignoring case, if that's small for the length of its last
  // segment, or null.
  private fun nearest(
    wanted: String,
    candidates: List<String>,
  ): String? {
    val best = candidates.minByOrNull { distance(it.lowercase(), wanted) } ?: return null
    val limit = maxOf(2, wanted.substringAfterLast('.').length / 4)
    return best.takeIf { distance(it.lowercase(), wanted) <= limit }
  }

  // The declared paths a suggestion for [wanted], its indices written list[], picks from: for a list entry's field,
  // that entry's fields, and for any other key, every path under its section.
  private fun candidatesFor(wanted: String): List<String> {
    val entry = wanted.substringBeforeLast("$LIST_ENTRY.", missingDelimiterValue = "")
    val declared = declaredPaths[wanted.substringBefore('.')].orEmpty()
    return if (entry.isEmpty()) declared else declared.filter { it.lowercase().startsWith("$entry$LIST_ENTRY.") }
  }

  // Every path the schema declares under each of its sections, objects' and list entries' fields included, a list's
  // entries written list[], in order, so a tie goes the same way every time.
  private val declaredPaths: Map<String, List<String>> by lazy {
    schema.mapValues { (section, value) -> paths(section, value).filter { it != section }.sorted() }
  }

  private fun paths(
    path: String,
    value: ConfigValue,
  ): List<String> {
    val children =
      when (value) {
        is ConfigObject -> value.flatMap { (key, child) -> paths("$path.$key", child) }
        is ConfigList -> (value.firstOrNull() as? ConfigObject)?.let { paths("$path$LIST_ENTRY", it) }.orEmpty()
        else -> []
      }
    return [path] + children
  }

  // [path] with each list[] given the index [key] has in its place.
  private fun withIndices(
    path: String,
    key: String,
  ): String {
    val indices = INDEX.findAll(key).map { it.value }.iterator()
    return LIST_ENTRY_PATTERN.replace(path) { if (indices.hasNext()) indices.next() else LIST_ENTRY }
  }

  // The Levenshtein distance between [a] and [b]: the fewest single-character edits that turn one into the other.
  private fun distance(
    a: String,
    b: String,
  ): Int {
    var previous = IntArray(b.length + 1) { it }
    for (i in 1..a.length) {
      val current = IntArray(b.length + 1)
      current[0] = i
      for (j in 1..b.length) {
        val substitution = previous[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
        current[j] = minOf(previous[j] + 1, current[j - 1] + 1, substitution)
      }
      previous = current
    }
    return previous[b.length]
  }

  private val logger = logger {}
  private val INDEX = Regex("""\[\d+]""")
  private const val LIST_ENTRY = "[]"
  private val LIST_ENTRY_PATTERN = Regex(Regex.escape(LIST_ENTRY))
}

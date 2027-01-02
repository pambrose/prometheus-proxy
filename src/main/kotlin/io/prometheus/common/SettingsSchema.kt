package io.prometheus.common

import com.typesafe.config.Config
import com.typesafe.config.ConfigException
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigList
import com.typesafe.config.ConfigObject
import com.typesafe.config.ConfigValue
import com.typesafe.config.ConfigValueFactory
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
  // numbered keys, as a .properties file or -D gives one, which HOCON reads as a list where one is wanted: it takes the
  // keys that are indices and drops the others, so each of those is an unknown key. An object with no index, or a
  // value, is a declared key of another shape.
  private fun listFindings(
    path: String,
    value: ConfigValue,
    schema: ConfigList,
  ): List<Finding> {
    val keyed = (value as? ConfigObject)?.entries.orEmpty()
    val entries =
      (value as? ConfigList)?.mapIndexed { i, entry -> i to entry }
        ?: keyed.mapNotNull { (key, entry) -> index(key)?.let { it to entry } }.sortedBy { it.first }
    if (value !is ConfigList && entries.isEmpty()) return [Finding(path = path, declared = true)]
    val dropped = keyed.filter { index(it.key) == null }.map { Finding(path = "$path.${it.key}", declared = false) }
    return entries.flatMap { (i, entry) -> findings("$path[$i]", entry, schema.firstOrNull()) } + dropped
  }

  // [key] as a list index, a number of 0 or more, as HOCON reads an object's keys where it wants a list, or null.
  private fun index(key: String): Int? = key.toIntOrNull()?.takeIf { it >= 0 }

  // What [schema] declares for the value under [key] of an object given where [schema] is, or null: for a section, its
  // setting of that name, in any spelling (simplified), and for a list, its entry, when the key is an index.
  fun declared(
    schema: ConfigValue?,
    key: String,
  ): ConfigValue? =
    when (schema) {
      is ConfigObject -> schema[key] ?: schema.entries.find { simplified(it.key) == simplified(key) }?.value
      is ConfigList -> index(key)?.let { schema.firstOrNull() }
      else -> null
    }

  // [key] in lower case, with no hyphen or underscore. A key that differs from a setting's in those alone has no
  // effect, but still says which setting it's for: Spring Boot lowercases one read from an environment variable, and an
  // app may write its keys with hyphens.
  fun simplified(key: String): String = key.lowercase().filterNot { it == '-' || it == '_' }

  // [config] with an empty list for each empty string it gives where the schema declares a list, as Spring Boot gives a
  // YAML file's []. HOCON takes no string for a list, so only what would have been refused changes. The schema, which
  // takes 20 ms to read, is read only for a config with such a string, since an app with no proxy set gets here too. A
  // value with a substitution stays as it is: nothing can read it until the agent resolves it, as it loads the config.
  fun withEmptyLists(config: Config): Config =
    if (hasEmptyString(config.root())) (emptyLists(config.root(), schema) as ConfigObject).toConfig() else config

  private fun hasEmptyString(value: ConfigValue): Boolean =
    when (value) {
      is ConfigObject -> ifResolved { value.values.any(::hasEmptyString) } ?: false
      is ConfigList -> value.any(::hasEmptyString)
      else -> isEmptyString(value)
    }

  private fun isEmptyString(value: ConfigValue): Boolean = ifResolved { value.unwrapped() } == ""

  // What [read] reads of a value, or null when a substitution has to be resolved first. An object merged from several,
  // one of them a substitution, has no keys until then, and only reading it tells.
  private fun <T> ifResolved(read: () -> T): T? =
    try {
      read()
    } catch (_: ConfigException.NotResolved) {
      null
    }

  private fun emptyLists(
    value: ConfigValue,
    schema: ConfigValue?,
  ): ConfigValue =
    when {
      schema is ConfigList && isEmptyString(value) -> {
        ConfigValueFactory.fromIterable(emptyList<Any>())
      }

      value is ConfigObject -> {
        ifResolved {
          ConfigValueFactory.fromMap(value.mapValues { (key, child) -> emptyLists(child, declared(schema, key)) })
        } ?: value
      }

      value is ConfigList && schema is ConfigList -> {
        ConfigValueFactory.fromIterable(value.map { emptyLists(it, schema.firstOrNull()) })
      }

      else -> {
        value
      }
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

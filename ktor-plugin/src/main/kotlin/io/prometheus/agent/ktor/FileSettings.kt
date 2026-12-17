package io.prometheus.agent.ktor

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.ktor.server.config.ApplicationConfig
import io.prometheus.agent.EmbeddedAgentConfig
import io.prometheus.common.ConfigLoadException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// The prometheus-proxy.agent section of the app's configuration file, or one of its paths entries, read through Ktor's
// ApplicationConfig, so HOCON, YAML, and a MapApplicationConfig read alike. Each value is read as text, as YAML and a
// MapApplicationConfig hold it, and a blank one counts as unset, as an unset environment variable gives.
internal class FileSettings(
  private val config: ApplicationConfig,
) {
  fun string(key: String): String? = config.propertyOrNull(key)?.getString()?.takeUnless { it.isBlank() }

  // HOCON's booleans, as Typesafe Config's getBoolean reads them, the agent's own settings among them, ignoring
  // case, as Spring Boot's relaxed binding does: in HOCON, an unquoted yes or on is a string, so enabled = yes, or an
  // ${?AGENT_ENABLED} of on, failed the app's install (December 16 review, #41)
  fun boolean(key: String): Boolean? =
    string(key)?.let {
      when (it.lowercase()) {
        "true", "yes", "on" -> true
        "false", "no", "off" -> false
        else -> invalid("$SECTION.$key must be true, false, yes, no, on, or off: $it")
      }
    }

  fun int(key: String): Int? = string(key)?.let { it.toIntOrNull() ?: invalid("$SECTION.$key must be a number: $it") }

  // A duration of more than zero: a number of seconds, as the Spring Boot starter's properties read one, or a duration
  // in Kotlin's format or ISO 8601's, such as 10s or PT10S
  fun positiveDuration(key: String): Duration? =
    string(key)?.let { value ->
      (value.toLongOrNull()?.seconds ?: Duration.parseOrNull(value))?.takeIf { it.isPositive() }
        ?: invalid("$SECTION.$key must be a duration of more than zero, such as 10s: $value")
    }

  // A section of keys and values, such as labels, its nested keys joined with dots
  fun stringMap(key: String): Map<String, String> = section(key).mapValues { it.value.toString() }

  // The file's settings, as the Spring Boot starter applies its properties: who the agent is and how it reaches the
  // proxy, what it serves of its own, the targets it scrapes, then settings, any other agent setting by its key.
  fun applyTo(builder: EmbeddedAgentConfig.Builder) {
    connection(builder)
    features(builder)
    targets().forEach { target ->
      builder.path(
        path = target.string("path").orEmpty(),
        url = target.string("url").orEmpty(),
        username = target.string("username"),
        password = target.string("password"),
        labels = target.stringMap("labels"),
      )
    }
    section("settings").forEach { (key, value) -> builder.setting(key = key, value = value) }
  }

  private fun connection(builder: EmbeddedAgentConfig.Builder) {
    string("name")?.also { builder.name = it }
    string("proxy")?.also { builder.proxy = it }
    string("token")?.also { builder.token = it }
    boolean("tls")?.also { builder.tls = it }
    string("trust-certificate")?.also { builder.trustCertificatePem(pem = it, authority = string("authority")) }
    val clientCertificate = string("client-certificate")
    val clientKey = string("client-key")
    if (clientCertificate != null || clientKey != null)
      builder.clientCertificatePem(certChainPem = clientCertificate.orEmpty(), privateKeyPem = clientKey.orEmpty())
  }

  private fun features(builder: EmbeddedAgentConfig.Builder) {
    positiveDuration("stop-timeout")?.also { builder.stopTimeout = it }
    boolean("consolidated")?.also { builder.consolidated = it }
    int("metrics-port")?.also { builder.agentMetricsPort = it }
    metricsProxyPath(builder)
    int("dashboard.port")?.also { builder.dashboard(port = it, host = string("dashboard.host")) }
    string("dashboard.password")?.also {
      builder.dashboardLogin(password = it, username = string("dashboard.username") ?: "admin")
    }
  }

  // The agent's own metrics at a proxy path, with its labels, which do nothing without it, as the log then says
  private fun metricsProxyPath(builder: EmbeddedAgentConfig.Builder) {
    val labels = stringMap("metrics-proxy-path-labels")
    val path = string("metrics-proxy-path")
    if (path != null)
      builder.agentMetricsAt(path = path, labels = labels)
    else if (labels.isNotEmpty())
      logger.warn { "$SECTION.metrics-proxy-path-labels is set without metrics-proxy-path, so it does nothing" }
  }

  // The paths list's targets, or none when the file has no paths
  private fun targets(): List<FileSettings> =
    if (has("paths")) config.configList("paths").map(::FileSettings) else emptyList()

  // A section's values by their keys, its nested sections' joined with dots, as the agent's settings take them
  private fun section(key: String): Map<String, Any> =
    if (has(key)) flattened(config.config(key).toMap()) else emptyMap()

  // Whether the file has a value or a section at key: Ktor's configs differ in whether a missing one throws
  private fun has(key: String): Boolean = config.keys().any { it == key || it.startsWith("$key.") }

  // Logs a warning for each key of the section the plugin doesn't read, which has no effect, with the nearest name it
  // reads, when one is near. The agent warns about a settings key it doesn't know itself.
  fun warnAboutUnknownKeys() = unknowns().forEach { unknown -> logger.warn { unknown.warning() } }

  // The keys of the section, and of each paths entry (paths[0].urll), that the plugin doesn't read
  fun unknownKeys(): List<String> = unknowns().map { it.path }

  private fun unknowns(): List<UnknownKey> {
    // The paths list's keys, which a MapApplicationConfig numbers, are its entries', each checked against an entry's
    val (paths, own) = config.keys().partition { it == PATHS || it.startsWith("$PATHS.") }
    // An entry the plugin can't read is reported as the agent starts, with the rest of the section's values
    val entries = runCatching { targets() }.getOrDefault(emptyList())
    // HOCON reads an object of numbered keys as the list, dropping its keys that aren't indices
    val dropped = if (entries.isEmpty()) emptyList() else paths.filterNot { it == PATHS || isInEntry(it) }
    return SECTION_SCOPE.unknown(own + dropped, prefix = "") +
      entries.flatMapIndexed { i, entry -> ENTRY_SCOPE.unknown(entry.config.keys(), prefix = "$PATHS[$i].") }
  }

  // Whether a paths key is in a numbered entry, as paths.0.url is: HOCON takes a number of 0 or more as an index
  private fun isInEntry(key: String): Boolean =
    (key.removePrefix("$PATHS.").substringBefore('.').toIntOrNull() ?: -1) >= 0

  private companion object {
    const val SECTION = "prometheus-proxy.agent"
    val logger = logger {}

    const val PATHS = "paths"

    // Where the plugin reads names, the section or a paths entry: the names it reads there, and the sections whose
    // keys aren't its names, such as labels, and the agent's settings, which the agent checks.
    // PrometheusProxyAgentConfigTest fails on a name the plugin's sources read that isn't here, so a new setting can't
    // be warned about as unknown.
    class Scope(
      val names: Set<String>,
      val sections: Set<String>,
    ) {
      // The [keys] the plugin doesn't read here, each with the [prefix] that places it in the section
      fun unknown(
        keys: Collection<String>,
        prefix: String,
      ): List<UnknownKey> =
        keys
          .filterNot { it in names || it.substringBefore('.') in sections }
          .sorted()
          .map { UnknownKey(prefix = prefix, key = it, scope = this) }

      // The names a suggestion for [key] picks from: the names here, and, for a key in a misspelled section, such as
      // lables.team, the same key in each section here
      fun candidates(key: String): Set<String> {
        val rest = key.substringAfter('.', missingDelimiterValue = "")
        return if (rest.isEmpty()) names else names + sections.map { "$it.$rest" }
      }
    }

    // A key the plugin doesn't read, at [prefix] in the section
    class UnknownKey(
      val prefix: String,
      val key: String,
      val scope: Scope,
    ) {
      val path get() = "$prefix$key"

      fun warning(): String {
        val nearest = nearest(key, scope.candidates(key))?.let { "; did you mean $SECTION.$prefix$it?" }
        return "$SECTION.$path isn't a setting, so it has no effect" + nearest.orEmpty()
      }
    }

    val SECTION_SCOPE =
      Scope(
        names =
          setOf(
            "enabled",
            "required",
            "path",
            "name",
            "proxy",
            "token",
            "tls",
            "trust-certificate",
            "authority",
            "client-certificate",
            "client-key",
            "stop-timeout",
            "consolidated",
            "metrics-port",
            "metrics-proxy-path",
            "dashboard.port",
            "dashboard.host",
            "dashboard.password",
            "dashboard.username",
            PATHS,
          ),
        sections = setOf("labels", "metrics-proxy-path-labels", "settings"),
      )
    val ENTRY_SCOPE = Scope(names = setOf("path", "url", "username", "password"), sections = setOf("labels"))

    // The name in [names] at the least edit distance from [name], ignoring case, if that's small for the length of its
    // last segment. The agent's suggestion is internal to it, so the plugin has its own; the plugin's names are few and
    // flat, so it needs neither the agent's rule for a name several sections share nor its list entries' scoping.
    fun nearest(
      name: String,
      names: Set<String>,
    ): String? {
      val wanted = name.lowercase()
      val best = names.minByOrNull { distance(it.lowercase(), wanted) } ?: return null
      val limit = maxOf(2, wanted.substringAfterLast('.').length / 4)
      return best.takeIf { distance(it.lowercase(), wanted) <= limit }
    }

    // The Levenshtein distance between [a] and [b]: the fewest single-character edits that turn one into the other
    fun distance(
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

    fun flattened(
      values: Map<String, Any?>,
      prefix: String = "",
    ): Map<String, Any> =
      buildMap {
        values.forEach { (key, value) ->
          when (value) {
            null -> {}

            is Map<*, *> -> {
              putAll(flattened(value.entries.associate { it.key.toString() to it.value }, "$prefix$key."))
            }

            else -> {
              put("$prefix$key", value)
            }
          }
        }
      }

    fun invalid(message: String): Nothing = throw ConfigLoadException(message)
  }
}

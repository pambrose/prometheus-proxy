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

  fun boolean(key: String): Boolean? =
    string(key)?.let { it.toBooleanStrictOrNull() ?: invalid("$SECTION.$key must be true or false: $it") }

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
  fun warnAboutUnknownKeys() = unknownKeys().forEach { key -> logger.warn { unknownKeyWarning(key) } }

  // The keys of the section, and of each paths entry (paths[0].urll), that the plugin doesn't read
  fun unknownKeys(): List<String> {
    val own = config.keys().filterNot { isRead(it, SECTION_KEYS, SECTION_FREE) }.sorted()
    // An entry the plugin can't read is reported as the agent starts, with the rest of the section's values
    val entries = runCatching { targets() }.getOrDefault(emptyList())
    return own +
      entries.flatMapIndexed { i, entry ->
        entry.config.keys().filterNot { isRead(it, PATH_KEYS, PATH_FREE) }.sorted().map { "$PATHS[$i].$it" }
      }
  }

  private companion object {
    const val SECTION = "prometheus-proxy.agent"
    val logger = logger {}

    const val PATHS = "paths"

    // The names the plugin reads in its section, and in a paths entry. PrometheusProxyAgentConfigTest fails on a name
    // the plugin's sources read that isn't here, so a new setting can't be warned about as unknown.
    val SECTION_KEYS =
      setOf(
        "enabled",
        "required",
        "path",
        "name",
        "proxy",
        "token",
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
      )
    val PATH_KEYS = setOf("path", "url", "username", "password")

    // Sections whose keys aren't the plugin's names: labels, and the agent's settings, which the agent checks
    val SECTION_FREE = setOf("labels", "metrics-proxy-path-labels", "settings", PATHS)
    val PATH_FREE = setOf("labels")

    // Whether the plugin reads [key]: one of [names], or a key in one of [free]'s sections
    fun isRead(
      key: String,
      names: Set<String>,
      free: Set<String>,
    ): Boolean = key in names || key.substringBefore('.') in free

    // The warning for an unknown [key], with the nearest name the plugin reads, if one is near: one of its names, or,
    // for a key in a misspelled section, such as lables.team, the same key in the section it's near
    fun unknownKeyWarning(key: String): String {
      val entry = ENTRY_PREFIX.find(key)?.value.orEmpty()
      val own = key.removePrefix(entry)
      val nearest = nearest(own, candidates(own, entry.isEmpty()))?.let { "; did you mean $SECTION.$entry$it?" }
      return "$SECTION.$key isn't a setting, so it has no effect" + nearest.orEmpty()
    }

    // The names a suggestion for [key], of the section or of a paths entry, picks from
    fun candidates(
      key: String,
      ofSection: Boolean,
    ): Set<String> {
      val names = if (ofSection) SECTION_KEYS else PATH_KEYS
      val sections = if (ofSection) SECTION_FREE - PATHS else PATH_FREE
      val rest = key.substringAfter('.', missingDelimiterValue = "")
      return if (rest.isEmpty()) names else names + sections.map { "$it.$rest" }
    }

    // The name in [names] at the least edit distance from [name], ignoring case, if that's small for its length, as
    // the agent's settings are matched. The agent's is internal to it, so the plugin has its own.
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

    val ENTRY_PREFIX = Regex("""^$PATHS\[\d+]\.""")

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

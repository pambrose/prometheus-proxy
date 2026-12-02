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

@file:Suppress("UndocumentedPublicFunction")

package io.prometheus.evals

import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlScalar
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigIncludeContext
import com.typesafe.config.ConfigIncluder
import com.typesafe.config.ConfigIncluderClasspath
import com.typesafe.config.ConfigIncluderFile
import com.typesafe.config.ConfigIncluderURL
import com.typesafe.config.ConfigParseOptions
import com.typesafe.config.ConfigObject
import com.typesafe.config.ConfigValue
import com.typesafe.config.ConfigValueType
import io.prometheus.common.SettingsSchema
import java.io.File
import java.net.URL
import java.util.Properties

// The settings, variables, properties, and chart values the files under [dir] give that [release] doesn't have, each
// as "<relative path>: <name>", sorted.
fun unknownSettings(
  dir: File,
  release: Release,
): List<String> =
  dir
    .walkTopDown()
    .filter { it.isFile }
    .flatMap { file ->
      val path = file.relativeTo(dir).invariantSeparatorsPath
      unknownIn(file, release).map { "$path: $it" }
    }.toSortedSet()
    .toList()

private fun unknownIn(
  file: File,
  release: Release,
): List<String> {
  val name = file.name
  val text = file.readText()
  return when {
    name.endsWith(".conf") -> confUnknowns(text, release)

    name.endsWith(".kt") || name.endsWith(".java") -> settingCallUnknowns(text, release)

    name == "application.properties" -> propertiesUnknowns(text, release)

    name == "application.yml" || name == "application.yaml" -> yamlUnknowns(text) { springUnknowns(it, release) }

    COMPOSE_FILE.matches(name) -> yamlUnknowns(text) { composeUnknowns(it, release) }

    name.endsWith("values.yaml") || name.endsWith("values.yml") -> yamlUnknowns(text) {
      valuesUnknowns(name, it, release)
    }

    else -> []
  }
}

private fun yamlUnknowns(
  text: String,
  check: (YamlNode) -> List<String>,
): List<String> = runCatching { yamlDocuments(text) }.getOrNull()?.flatMap(check) ?: [DOESNT_PARSE]

// A HOCON config's agent and proxy sections against the schema, and its Ktor plugin section against the starter's
// properties. A config that doesn't parse is itself the finding.
private fun confUnknowns(
  text: String,
  release: Release,
): List<String> {
  // Read unresolved: a substitution, such as ${PROMETHEUS_PROXY}, is the process's to resolve from its environment.
  val root = runCatching { ConfigFactory.parseString(text, NO_INCLUDES).root() }.getOrNull() ?: return [DOESNT_PARSE]
  val sections =
    ["agent", "proxy"].flatMap { section ->
      val sectionSchema = release.schema[section]
      val value = root[section]
      if (sectionSchema != null && value != null)
        SettingsSchema.findings(section, value, sectionSchema).filterNot { it.declared }.map { it.path }
      else
        []
    }
  val plugin = (root[PLUGIN_ROOT] as? ConfigObject)?.get("agent")?.let {
    starterUnknowns(leaves(it), release)
  }.orEmpty()
  return sections + plugin
}

// The dotted paths of [value]'s leaves, an empty object or a list or a substitution being one, but for an empty
// section as a whole, which has none.
private fun leaves(
  value: ConfigValue,
  path: String = "",
): List<String> =
  if (value is ConfigObject && value.isNotEmpty())
    value.flatMap { (key, child) -> leaves(child, if (path.isEmpty()) key else "$path.$key") }
  else if (path.isEmpty())
    []
  else
    [path]

private fun settingCallUnknowns(
  text: String,
  release: Release,
): List<String> =
  SETTING_CALL.findAll(text).map {
    it.groupValues[1]
  }.filterNot { settingDeclared(it, release) }.map { "agent.$it" }.toList()

// Whether the schema declares [key] under agent, as setting() takes it: a value, or a list, which setting() takes
// whole.
private fun settingDeclared(
  key: String,
  release: Release,
): Boolean {
  val config = runCatching { ConfigFactory.parseMap(mapOf("agent.$key" to "x")) }.getOrNull() ?: return false
  return SettingsSchema.unknownKeys(config, "agent", release.schema).isEmpty() ||
    release.schema.toConfig().let {
      it.hasPath("agent.$key") && it.getValue("agent.$key").valueType() == ConfigValueType.LIST
    }
}

// The keys of a Spring Boot config under prometheus-proxy.agent, as dotted paths without a list's indices, against the
// starter's properties by their canonical form, and a settings.<key> as an agent setting.
private fun starterUnknowns(
  keys: List<String>,
  release: Release,
): List<String> {
  val known = release.starterProperties.filter {
    it.startsWith(STARTER_PREFIX)
  }.map { canonical(it.removePrefix(STARTER_PREFIX)) }
  return keys
    .map { it.replace(INDEX, "") }
    .distinct()
    .mapNotNull { key ->
      when {
        canonical(key.substringBefore('.')) == "settings" && '.' in key -> {
          val setting = key.substringAfter('.')
          if (settingDeclared(setting, release)) null else "agent.$setting"
        }

        canonical(key) in known || known.any { canonical(key).startsWith("$it.") } -> {
          null
        }

        else -> {
          "$STARTER_PREFIX$key"
        }
      }
    }
}

// Spring Boot's canonical form of a property name: lowercase, with no '-' or '_'.
private fun canonical(name: String): String = name.lowercase().replace("-", "").replace("_", "")

private fun springUnknowns(
  root: YamlNode,
  release: Release,
): List<String> =
  starterUnknowns(
    flatten(root).keys.filter { it.startsWith(STARTER_PREFIX) }.map { it.removePrefix(STARTER_PREFIX) },
    release,
  )

private fun propertiesUnknowns(
  text: String,
  release: Release,
): List<String> =
  runCatching { Properties().apply { load(text.reader()) } }
    .getOrNull()
    ?.let { properties ->
      starterUnknowns(
        properties.stringPropertyNames().filter {
          it.startsWith(STARTER_PREFIX)
        }.map { it.removePrefix(STARTER_PREFIX) },
        release,
      )
    } ?: [DOESNT_PARSE]

// A YAML document's scalar, list, and empty-map values by their dotted paths.
private fun flatten(
  node: YamlNode,
  path: String = "",
): Map<String, YamlNode> =
  if (node is YamlMap && node.resolvedEntries().isNotEmpty())
    node.resolvedEntries().entries.fold(emptyMap()) { all, (key, child) ->
      all + flatten(child, if (path.isEmpty()) key else "$path.$key")
    }
  else if (path.isEmpty())
    emptyMap()
  else
    mapOf(path to node)

// The variables of each Prometheus Proxy container a compose file's services set, in a map or a list of NAME=value.
private fun composeUnknowns(
  root: YamlNode,
  release: Release,
): List<String> {
  val services = ((root as? YamlMap)?.resolved("services") as? YamlMap)?.resolvedEntries()?.values.orEmpty()
  return services
    .filterIsInstance<YamlMap>()
    .filter { (it.resolved("image")?.scalarContent()).orEmpty().startsWith(IMAGE_PREFIX) }
    .flatMap { service ->
      when (val environment = service.resolved("environment")) {
        is YamlMap -> environment.resolvedEntries().keys.toList()
        is YamlList -> environment.items.filterIsInstance<YamlScalar>().map { it.content.substringBefore('=') }
        else -> []
      }
    }.filter { unknownVariable(it, release) }
}

private fun unknownVariable(
  name: String,
  release: Release,
): Boolean = !name.startsWith("JAVA_") && name !in release.envVars

// A Helm values file: the names of its env entries, its keys against its chart's values for proxy-values.yaml and
// agent-values.yaml, and its config string as a HOCON config.
private fun valuesUnknowns(
  fileName: String,
  root: YamlNode,
  release: Release,
): List<String> {
  val env = ((root as? YamlMap)?.resolved("env") as? YamlList)?.items.orEmpty()
  val variables =
    env.filterIsInstance<YamlMap>().mapNotNull {
      it.resolved("name")?.scalarContent()
    }.filter { unknownVariable(it, release) }
  val chartName = CHARTS[fileName]
  val chart = chartName?.let { release.chartValues[it] } ?: return variables
  val config = (root as? YamlMap)?.resolved("config")?.scalarContent()?.let { confUnknowns(it, release) }.orEmpty()
  val freeForm = release.chartFreeForm[chartName].orEmpty()
  return variables + unknownValues(root, chart, "", freeForm) + config
}

// The keys of [values] [chart]'s values don't have: a key is unknown when the chart gives its parent as a map with
// entries and no such key. Under an empty map, a list, or a scalar, no key is.
// A value the chart's templates pass through toYaml, [freeForm], is a Kubernetes object, whose keys its defaults
// needn't have, so none under it is unknown.
private fun unknownValues(
  values: YamlNode,
  chart: YamlNode,
  path: String,
  freeForm: Set<String>,
): List<String> {
  if (path in freeForm || values !is YamlMap || chart !is YamlMap) return []
  val declared = chart.resolvedEntries()
  if (declared.isEmpty()) return []
  return values.resolvedEntries().flatMap { (key, child) ->
    val name = if (path.isEmpty()) key else "$path.$key"
    val chartChild = declared[key]
    if (chartChild == null) [name] else unknownValues(child, chartChild, name, freeForm)
  }
}

// Parses a run's HOCON with every include refused, so an `include url(...)` fetches nothing and an `include file(...)`
// reads nothing: the check only reads what a run wrote.
internal val NO_INCLUDES: ConfigParseOptions =
  ConfigParseOptions.defaults().setIncluder(
    object : ConfigIncluder, ConfigIncluderFile, ConfigIncluderURL, ConfigIncluderClasspath {
      override fun withFallback(fallback: ConfigIncluder): ConfigIncluder = this

      override fun include(
        context: ConfigIncludeContext,
        what: String,
      ): ConfigObject = ConfigFactory.empty().root()

      override fun includeFile(
        context: ConfigIncludeContext,
        what: File,
      ): ConfigObject = ConfigFactory.empty().root()

      override fun includeURL(
        context: ConfigIncludeContext,
        what: URL,
      ): ConfigObject = ConfigFactory.empty().root()

      override fun includeResources(
        context: ConfigIncludeContext,
        what: String,
      ): ConfigObject = ConfigFactory.empty().root()
    },
  )

private const val DOESNT_PARSE = "doesn't parse"
private const val PLUGIN_ROOT = "prometheus-proxy"
private const val KTOR_SECTION = "$PLUGIN_ROOT.agent"
private const val STARTER_PREFIX = "$KTOR_SECTION."
private const val IMAGE_PREFIX = "pambrose/prometheus-"
private val CHARTS = mapOf("proxy-values.yaml" to "prometheus-proxy", "agent-values.yaml" to "prometheus-agent")
private val COMPOSE_FILE = Regex("""(docker-)?compose.*\.ya?ml""")
private val INDEX = Regex("""\[\d+]""")

// A setting() call with its key spelled out: the call, then the key's string literal, named or not, as
// ConfigFileKeysTest finds them.
private val SETTING_CALL = Regex("""\bsetting\(\s*(?:key\s*=\s*)?"([^"$]+)"""")

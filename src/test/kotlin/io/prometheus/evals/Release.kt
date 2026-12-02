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

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.evals

import com.charleskorn.kaml.YamlNode
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.zip.ZipFile

// What a release has for the settings its users write: the agent's and the proxy's HOCON schema, the variables its
// containers read, the Spring Boot starter's properties, and each chart's default values.
data class Release(
  val version: String,
  val schema: ConfigObject,
  val envVars: Set<String>,
  val starterProperties: Set<String>,
  val chartValues: Map<String, YamlNode>,
  // Per chart, the values its templates pass through toYaml: Kubernetes objects whose keys the defaults needn't have.
  val chartFreeForm: Map<String, Set<String>> = emptyMap(),
) {
  companion object
}

// A release from the text of its files; the names of chartValues are the charts'.
fun Release.Companion.of(
  version: String,
  configConf: String,
  envVarsKt: String,
  environmentSettingKt: String,
  starterMetadata: String,
  chartValues: Map<String, String>,
  chartTemplates: Map<String, List<String>> = emptyMap(),
): Release =
  Release(
    version = version,
    schema = ConfigFactory.parseString(configConf).root(),
    envVars = envVarNames(envVarsKt) + environmentVariables(environmentSettingKt),
    starterProperties =
      Json.parseToJsonElement(starterMetadata).jsonObject["properties"]!!
        .jsonArray
        .map { it.jsonObject["name"]!!.jsonPrimitive.content }
        .toSet(),
    chartValues = chartValues.mapValues { (_, text) -> yamlDocuments(text).first() },
    chartFreeForm = chartTemplates.mapValues { (_, templates) -> templates.flatMap { freeFormValues(it) }.toSet() },
  )

// The release tagged [version], read from this checkout's git history, and the starter's metadata from [starterJar].
fun Release.Companion.at(
  version: String,
  starterJar: File,
): Release =
  of(
    version = version,
    configConf = gitShow(version, "config/config.conf"),
    envVarsKt = gitShow(version, "src/main/kotlin/io/prometheus/common/EnvVars.kt"),
    environmentSettingKt = gitShow(version, "src/main/kotlin/io/prometheus/agent/EnvironmentSetting.kt"),
    starterMetadata =
      ZipFile(starterJar).use { zip ->
        zip.getInputStream(zip.getEntry(STARTER_METADATA)).readBytes().decodeToString()
      },
    chartValues =
      CHART_NAMES.associateWith { gitShow(version, "charts/$it/values.yaml") },
    chartTemplates =
      CHART_NAMES.associateWith { chart ->
        gitTemplates(version, chart).map { gitShow(version, it) }
      },
  )

private val CHART_NAMES = ["prometheus-proxy", "prometheus-agent"]

private fun gitTemplates(
  version: String,
  chart: String,
): List<String> {
  val process =
    ProcessBuilder("git", "ls-tree", "-r", "--name-only", version, "charts/$chart/templates")
      .redirectErrorStream(true)
      .start()
  val text = process.inputStream.readBytes().decodeToString()
  check(process.waitFor() == 0) { "git ls-tree $version charts/$chart/templates failed: $text" }
  return text.lines().filter { it.endsWith(".yaml") || it.endsWith(".tpl") }
}

// The values a template passes through toYaml: `toYaml .Values.<path>`, and `toYaml .` inside the nearest
// `with .Values.<path>` before it.
internal fun freeFormValues(template: String): Set<String> {
  val direct = TO_YAML_VALUES.findAll(template).map { it.groupValues[1] }
  val withs = WITH_VALUES.findAll(template).toList()
  val dotted =
    TO_YAML_DOT.findAll(template).mapNotNull { call ->
      withs.lastOrNull { it.range.first < call.range.first }?.groupValues?.get(1)
    }
  return (direct + dotted).toSet()
}

private const val STARTER_METADATA = "META-INF/spring-configuration-metadata.json"

private fun gitShow(
  version: String,
  path: String,
): String {
  val process = ProcessBuilder("git", "show", "$version:$path").redirectErrorStream(true).start()
  val text = process.inputStream.readBytes().decodeToString()
  check(process.waitFor() == 0) { "git show $version:$path failed: $text" }
  return text
}

// The entries of the EnvVars enum: its constants come first, each on a line of its own ending in a comma, up to the
// semicolon that ends them.
private fun envVarNames(envVarsKt: String): Set<String> =
  ENUM_ENTRY.findAll(envVarsKt.substringAfter("enum class EnvVars {").substringBefore("\n  ;")).map {
    it.groupValues[1]
  }.toSet()

private fun environmentVariables(environmentSettingKt: String): Set<String> =
  PROMETHEUS_VARIABLE.findAll(environmentSettingKt).map { it.groupValues[1] }.toSet()

private val TO_YAML_VALUES = Regex("""toYaml\s+\.Values\.([\w.]+)""")
private val TO_YAML_DOT = Regex("""toYaml\s+\.(?!\w)""")
private val WITH_VALUES = Regex("""\{\{-?\s*with\s+\.Values\.([\w.]+)""")
private val ENUM_ENTRY = Regex("^ {2}([A-Z][A-Z0-9_]*),", RegexOption.MULTILINE)
private val PROMETHEUS_VARIABLE = Regex("\"(PROMETHEUS_[A-Z_]+)\"")

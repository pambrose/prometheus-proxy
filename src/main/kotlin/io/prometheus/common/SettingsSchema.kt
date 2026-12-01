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

      value is ConfigObject && schema is ConfigObject -> {
        value.flatMap { (key, child) -> findings(if (path.isEmpty()) key else "$path.$key", child, schema[key]) }
      }

      value is ConfigList && schema is ConfigList -> {
        value.flatMapIndexed { i, entry -> findings("$path[$i]", entry, schema.firstOrNull()) }
      }

      value is ConfigObject || value is ConfigList || schema is ConfigObject || schema is ConfigList -> {
        [Finding(path = path, declared = true)]
      }

      else -> {
        []
      }
    }

  // The keys [config]'s [section], agent or proxy, gives that the schema doesn't declare, by their full paths, a list
  // entry's with its index: agent.pathConfigs[0].urll. Its other roots, and a key the schema declares with another
  // shape, aren't among them.
  fun unknownKeys(
    config: Config,
    section: String,
  ): List<String> =
    if (config.hasPath(section))
      findings(section, config.getValue(section), schema[section]).filterNot { it.declared }.map { it.path }
    else
      []
}

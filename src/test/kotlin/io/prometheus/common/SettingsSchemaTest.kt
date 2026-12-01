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

package io.prometheus.common

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import java.io.File

// The settings the agent and the proxy read are the ones config/config.conf, the schema ConfigVals is generated from,
// declares; HOCON ignores any other key. SettingsSchema reads that schema from the jar and finds the keys of a config's
// agent or proxy section that it doesn't declare, which ConfigFileKeysTest checks the repository's configs with too.
class SettingsSchemaTest : StringSpec() {
  private fun parse(text: String): Config = ConfigFactory.parseString(text)

  init {
    "the packaged schema should be config/config.conf" {
      val packaged =
        SettingsSchema::class.java.classLoader
          .getResource(SettingsSchema.RESOURCE)!!
          .readText()
      packaged shouldBe File(SCHEMA_FILE).readText()
    }

    "a key the schema doesn't declare should be reported by its full path" {
      SettingsSchema.unknownKeys(parse("agent { http { maxConcurrentClient = 2 } }"), AGENT) shouldBe
        ["agent.http.maxConcurrentClient"]
    }

    "a list entry's unknown field should be reported with its index" {
      val config = parse("""agent { pathConfigs = [{ name = a, path = a, url = "http://x", urll = y }] }""")
      SettingsSchema.unknownKeys(config, AGENT) shouldBe ["agent.pathConfigs[0].urll"]
    }

    "an unknown section should be reported once, not each key in it" {
      val config = parse("agent { htttp { maxConcurrentClients = 2, clientTimeoutSecs = 5 } }")
      SettingsSchema.unknownKeys(config, AGENT) shouldBe ["agent.htttp"]
    }

    "declared keys, other sections, and other roots should report nothing" {
      val config =
        parse("proxyMetricsHost = h, proxy { foo = 1 }, agent { scrapeTimeoutSecs = 5 }, akka { x = 1 }")
      SettingsSchema.unknownKeys(config, AGENT) shouldBe []
      SettingsSchema.unknownKeys(config, PROXY) shouldBe ["proxy.foo"]
      SettingsSchema.unknownKeys(parse("akka { x = 1 }"), AGENT) shouldBe []
    }

    "a declared key of another shape should be no unknown key" {
      val config = parse("agent { http = 5 }")
      SettingsSchema.unknownKeys(config, AGENT) shouldBe []
      SettingsSchema.findings(AGENT, config.getValue(AGENT), SettingsSchema.schema[AGENT]) shouldContain
        SettingsSchema.Finding(path = "agent.http", declared = true)
    }
  }

  companion object {
    private const val SCHEMA_FILE = "config/config.conf"
    private const val AGENT = "agent"
    private const val PROXY = "proxy"
  }
}

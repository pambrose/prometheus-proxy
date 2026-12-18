@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import ch.qos.logback.classic.Level
import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigParseOptions
import com.typesafe.config.ConfigSyntax
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.Called
import io.mockk.mockk
import io.mockk.verify
import io.prometheus.agent.AgentOptions
import io.prometheus.agent.embeddedAgent
import java.io.File

// The settings the agent and the proxy read are the ones config/config.conf, the schema ConfigVals is generated from,
// declares; HOCON ignores any other key. SettingsSchema reads that schema from the jar and finds the keys of a config's
// agent or proxy section that it doesn't declare, which ConfigFileKeysTest checks the repository's configs with too.
class SettingsSchemaTest : StringSpec() {
  private fun parse(text: String): Config = ConfigFactory.parseString(text)

  // The warnings SettingsSchema logs while [block] runs.
  private fun warnings(block: () -> Unit): List<String> =
    captureLogs<SettingsSchema>(Level.WARN, block).map { it.formattedMessage }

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

    // HOCON reads an object of numbered keys as a list where one is wanted, as a .properties file or -D gives a list
    "a list given as numbered keys should have its entries' fields checked" {
      val hocon = parse("""agent { pathConfigs { 0 { name = a, path = a, url = "http://x", urll = y } } }""")
      SettingsSchema.unknownKeys(hocon, AGENT) shouldBe ["agent.pathConfigs[0].urll"]

      val properties =
        ConfigFactory.parseString(
          "agent.pathConfigs.1.url = http://x\nagent.pathConfigs.1.urll = y",
          ConfigParseOptions.defaults().setSyntax(ConfigSyntax.PROPERTIES),
        )
      SettingsSchema.unknownKeys(properties, AGENT) shouldBe ["agent.pathConfigs[1].urll"]
    }

    // HOCON's list of numbered keys takes the keys that are indices, a number of 0 or more, and drops the others
    "a list given as numbered keys should have its keys that aren't indices reported" {
      val properties =
        ConfigFactory.parseString(
          "agent.pathConfigs.0.url = http://x\nagent.pathConfigs.url = y\nagent.pathConfigs.-1.url = z",
          ConfigParseOptions.defaults().setSyntax(ConfigSyntax.PROPERTIES),
        )
      properties.getConfigList("agent.pathConfigs").map { it.getString("url") } shouldBe ["http://x"]
      SettingsSchema.unknownKeys(properties, AGENT) shouldContainExactlyInAnyOrder
        ["agent.pathConfigs.url", "agent.pathConfigs.-1"]
    }

    // A config generated from a template repeats a mistake in each entry, which one line tells
    "a key repeated across a list's entries should warn once, with how many more entries have it" {
      val entries = (0..2).joinToString(", ") { """{ name = a$it, path = a$it, url = "http://x", urll = y }""" }
      warnings { SettingsSchema.warnAboutUnknownKeys(parse("agent { pathConfigs = [$entries] }"), AGENT) } shouldBe
        [
          "agent.pathConfigs[0].urll isn't a setting, so it has no effect; did you mean agent.pathConfigs[0].url? " +
            "The same key is in 2 more entries.",
        ]

      val two = """agent { pathConfigs = [{ zzzzzz = 1 }, { zzzzzz = 2 }] }"""
      warnings { SettingsSchema.warnAboutUnknownKeys(parse(two), AGENT) } shouldBe
        ["agent.pathConfigs[0].zzzzzz isn't a setting, so it has no effect. The same key is in 1 more entry."]
    }

    // The walk reads the whole section, every start, for warnings that go nowhere with WARN off, as an app that quiets
    // the agent's loggers has it, so it's skipped then and the config isn't read at all. With WARN on, the same config
    // is read, so this can't pass by a walk that reads nothing.
    "with WARN off, the unknown keys should not be looked for" {
      val config = mockk<Config>(relaxed = true)

      captureLogs<SettingsSchema>(Level.ERROR) { SettingsSchema.warnAboutUnknownKeys(config, AGENT) }
      verify { config wasNot Called }

      captureLogs<SettingsSchema>(Level.WARN) { SettingsSchema.warnAboutUnknownKeys(config, AGENT) }
      verify { config.hasPath(AGENT) }
    }

    // An app built without the copied schema, as by an IDE that doesn't run the Gradle task, would otherwise warn
    // that the whole section isn't a setting, at every start
    "a schema without the section should report nothing, not the section itself" {
      val config = parse("agent { scrapeTimeoutSecs = 5 }")
      SettingsSchema.unknownKeys(config, AGENT, against = ConfigFactory.empty().root()) shouldBe []
    }

    "a declared key of another shape should be no unknown key" {
      val config = parse("agent { http = 5 }")
      SettingsSchema.unknownKeys(config, AGENT) shouldBe []
      SettingsSchema.findings(AGENT, config.getValue(AGENT), SettingsSchema.schema[AGENT]) shouldContain
        SettingsSchema.Finding(path = "agent.http", declared = true)
    }

    "the suggestion should be the nearest declared key" {
      val expected =
        mapOf(
          "agent.http.maxConcurrentClient" to "agent.http.maxConcurrentClients",
          "agent.maxConcurrentClients" to "agent.http.maxConcurrentClients",
          "agent.scrapeTimeoutSec" to "agent.scrapeTimeoutSecs",
          "agent.scrapetimeoutsecs" to "agent.scrapeTimeoutSecs",
          "agent.pathConfigs[0].urll" to "agent.pathConfigs[0].url",
          "agent.htttp" to "agent.http",
          "proxy.dashboard.passwrd" to "proxy.dashboard.password",
          "agent.zzzzzz" to null,
          // A list entry's field is matched only against that entry's fields, never another section's of the same name
          "proxy.auth[1].tokn" to "proxy.auth[1].token",
          "agent.pathConfigs[0].password" to null,
          "agent.pathConfigs[0].username" to null,
          "agent.pathConfigs[0].enabled" to null,
          // A name several sections share points to none of them
          "agent.port" to null,
          "agent.http.port" to null,
        )
      expected.keys.associateWith { SettingsSchema.suggestion(it) } shouldBe expected
    }

    "the warning should name the key and the suggestion" {
      SettingsSchema.warning("agent.http.maxConcurrentClient") shouldBe
        "agent.http.maxConcurrentClient isn't a setting, so it has no effect; " +
        "did you mean agent.http.maxConcurrentClients?"
      SettingsSchema.warning("agent.zzzzzz") shouldBe "agent.zzzzzz isn't a setting, so it has no effect"
    }

    "an agent loading a config with an unknown key should warn once" {
      warnings { agentOptionsFromConfig("agent { scrapeTimeoutSec = 5 }") } shouldBe
        [SettingsSchema.warning("agent.scrapeTimeoutSec")]
    }

    "a proxy loading a config with an unknown key should warn" {
      warnings { proxyOptionsFromConfig("proxy { dashboard { passwrd = x } }") } shouldBe
        [SettingsSchema.warning("proxy.dashboard.passwrd")]
    }

    "a -D setting the schema doesn't declare should warn" {
      warnings { agentOptionsFromConfig("agent {}", extraArgs = ["-Dagent.http.maxConcurrentClient=2"]) } shouldBe
        [SettingsSchema.warning("agent.http.maxConcurrentClient")]
    }

    "an embedded agent's setting() the schema doesn't declare should warn" {
      val config =
        embeddedAgent {
          proxy = "localhost"
          setting(key = "http.maxConcurrentClient", value = 2)
        }.toConfig()
      warnings { AgentOptions(config) } shouldBe [SettingsSchema.warning("agent.http.maxConcurrentClient")]
    }

    // simple.conf holds both sections and a root of its own, proxyMetricsHost, and each side checks only its own.
    "the shipped example configs should warn about nothing" {
      val examples =
        File(EXAMPLES_DIR)
          .listFiles { file -> file.extension == "conf" && file.name != DISCOVERY_TARGETS }
          .orEmpty()
          .sortedBy { it.name }
      examples.shouldNotBeEmpty()

      examples
        .flatMap { file ->
          warnings {
            agentOptions(["--config", file.path], exitOnMissingConfig = false)
            proxyOptions(["--config", file.path])
          }.map { "${file.name}: $it" }
        }.shouldBeEmpty()
    }
  }

  companion object {
    private const val SCHEMA_FILE = "config/config.conf"
    private const val EXAMPLES_DIR = "examples"
    private const val DISCOVERY_TARGETS = "discovery-targets.conf"
    private const val AGENT = "agent"
    private const val PROXY = "proxy"
  }
}

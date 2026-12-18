package io.prometheus.agent.ktor

import com.typesafe.config.ConfigFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.server.config.MapApplicationConfig
import io.prometheus.common.ConfigVals
import java.io.File

// The docs site's Ktor Plugin page gives a table of the keys the plugin reads from prometheus-proxy.agent, with their
// defaults. Nothing else ties it to FileSettings, so a key renamed or removed, or the stop timeout's default changed,
// left the page behind (December 16 tests review, #55). The build makes the page an input of this task.
class KtorPluginPageTest : StringSpec() {
  // A row of the page's table: the keys it names, its Default cell, and what it says of them
  private class Row(
    val keys: List<String>,
    val default: String,
    val text: String,
  ) {
    // The row's keys as FileSettings reads them: a section's, such as labels.<name>, by its name
    val names get() = keys.map { it.substringBefore(".<") }
  }

  private val rows by lazy { tableRows(File(PAGE).readLines()) }

  private fun row(name: String) = rows.single { name in it.names }

  init {
    "every key the page's table gives should be one the plugin reads" {
      rows.size shouldBeGreaterThan 15

      val section = rows.flatMap { it.keys }.map { it.replace(".<name>", ".x").replace(".<key>", ".x") to "1" }
      FileSettings(MapApplicationConfig(*section.toTypedArray())).unknownKeys().shouldBeEmpty()

      // The paths row names its entries' keys in its text
      val entry = arrayOf("paths.size" to "1") + entryKeys().map { "paths.0.$it" to "1" }
      FileSettings(MapApplicationConfig(*entry)).unknownKeys().shouldBeEmpty()
    }

    "every key the plugin reads should have a row of the page's table" {
      val reads = sourceReads()
      reads.size shouldBeGreaterThan 20
      val (entryReads, sectionReads) = reads.partition { it.inEntry }

      val named = rows.flatMap { it.names }
      sectionReads
        .map { it.name }
        .distinct()
        .filterNot { it in named || it in DESCRIBED_IN_ROW }
        .shouldBeEmpty()
      DESCRIBED_IN_ROW.forEach { (name, owner) -> row(owner).text shouldContain "`$name`" }
      entryReads.map { it.name }.distinct().filterNot { it in entryKeys() }.shouldBeEmpty()
    }

    // A Default cell of one value in backticks, as `30s`, is a default the plugin or the agent gives the key; one
    // described in words, as the agent's name's, isn't checked.
    "each default the page's table gives should be the one the key takes" {
      val given = rows.filter { DEFAULT_VALUE.matches(it.default) }.associate { it.keys.single() to it.default }
      val config = PrometheusProxyAgentConfig(MapApplicationConfig())
      // The agent's own defaults, for the keys the plugin passes on only when they're set
      val agent = ConfigVals(ConfigFactory.load()).agent
      val defaults =
        mapOf(
          "enabled" to config.enabled,
          "required" to config.required,
          "stop-timeout" to config.builder().build().stopTimeout,
          "tls" to agent.tls.enabled,
          "consolidated" to agent.consolidated,
        )

      given shouldBe defaults.mapValues { (_, value) -> "`$value`" }
    }

    "the table's rows should be read as the page writes them, a key after a comma relative to the one before it" {
      row("dashboard.host").keys shouldBe listOf("dashboard.port", "dashboard.host")
      row("labels").keys shouldBe listOf("labels.<name>")
      entryKeys() shouldContain "url"
    }
  }

  // The keys of a paths entry, which the paths row names in its text
  private fun entryKeys() = CODE.findAll(row(PATHS).text).map { it.groupValues[1] }.toSet()

  // The rows of the table whose header's first cell is Key, each key in its first cell in backticks; a key that starts
  // with a dot, as `.host` after `dashboard.port`, replaces the last part of the key before it.
  private fun tableRows(lines: List<String>): List<Row> =
    lines
      .dropWhile { !TABLE_HEADER.matches(it) }
      .drop(2)
      .takeWhile { it.startsWith("|") }
      .map { line ->
        val cells = line.trim().removeSurrounding("|").split("|").map { it.trim() }
        val keys =
          CODE.findAll(cells[0]).map { it.groupValues[1] }.toList().runningReduce { before, key ->
            if (key.startsWith(".")) before.substringBeforeLast('.') + key else key
          }
        Row(keys = keys, default = cells[1], text = cells[2])
      }

  private companion object {
    const val PAGE = "../website/prometheus-proxy/docs/ktor-plugin.md"
    const val PATHS = "paths"
    val TABLE_HEADER = Regex("""\|\s*Key\s*\|\s*Default\s*\|.*""")
    val CODE = Regex("`([^`]+)`")
    val DEFAULT_VALUE = Regex("`[^`]+`")

    // A key the table describes in another key's row, by that key: the login's username, in its password's
    val DESCRIBED_IN_ROW = mapOf("dashboard.username" to "dashboard.password")
  }
}

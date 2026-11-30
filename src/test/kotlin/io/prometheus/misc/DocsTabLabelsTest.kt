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

package io.prometheus.misc

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import java.io.File

// The docs site links its tab sets by their labels' text (zensical.toml's content.tabs.link): a reader who picks
// Command line on one page sees it picked on every page with a tab of that label. A set labeled otherwise, as CLI and
// Config File once were, doesn't follow, and the reader picks again on each page. So every label is one this spec
// lists, a variant of one fails with the label to use, and the build tools and languages come in one order everywhere.
class DocsTabLabelsTest : StringSpec() {
  private data class Tab(
    val page: String,
    val line: Int,
    val label: String,
  ) {
    override fun toString() = "$page:$line \"$label\""
  }

  private val tabSets by lazy {
    val root = File(DOCS_DIR)
    root
      .walkTopDown()
      .filter { it.isFile && it.extension == "md" }
      .sortedBy { it.path }
      .flatMap { page -> tabSets(page.relativeTo(root).invariantSeparatorsPath, page.readLines()) }
      .toList()
  }

  private val tabs by lazy { tabSets.flatten() }

  init {
    // So a change to how the pages write their tabs can't leave the checks below passing on nothing.
    "the docs should have tab sets, one with both build tools" {
      tabSets.size shouldBeGreaterThan 20
      tabSets.count { set -> set.map { it.label }.containsAll(BUILD_TOOLS) } shouldBeGreaterThan 0
    }

    // pymdownx.tabbed groups consecutive tabs at one indent into a set, which other content at that indent or less
    // ends, and which a tab marked with ! ends too, starting another.
    "tabs should be grouped into sets as the site groups them" {
      val fixture =
        """
        === "A"
            one
        === "B"

            two
        Between the sets.
        === "C"
            === "D"
                nested
            === "E"
        ===! "F"
        """.trimIndent()

      tabSets("page.md", fixture.lines()).map { set -> set.map { it.label } } shouldBe
        listOf(listOf("A", "B"), listOf("C"), listOf("D", "E"), listOf("F"))
    }

    "no tab label should be a variant of a label the docs use" {
      tabs.mapNotNull { tab ->
        preferred(tab.label)?.let { label ->
          if (tab.label.normalized() in PREFERRED) {
            "$tab: use \"$label\""
          } else {
            "$tab: use \"$label\" in a set of its own, since a qualified label doesn't link with it"
          }
        }
      } shouldBe emptyList()
    }

    "every tab label should be one this spec lists" {
      tabs
        .filter { it.label !in LABELS && preferred(it.label) == null }
        .map { "$it: add it to DocsTabLabelsTest's labels if it names something new, or use one of them" }
        .shouldBe(emptyList())
    }

    "a tab set's build tools should come Gradle first, and its languages Kotlin first" {
      tabSets
        .flatMap { set ->
          ORDERED.mapNotNull { order ->
            val labels = set.map { it.label }.filter { it in order }
            val ordered = labels.sortedBy(order::indexOf)
            val where = "${set.first().page}:${set.first().line}"
            "$where: ${labels.joinToString(" before ")}, where ${ordered.firstOrNull()} comes first"
              .takeUnless { labels == ordered }
          }
        }.shouldBe(emptyList())
    }
  }

  companion object {
    private const val DOCS_DIR = "website/prometheus-proxy/docs"

    // A tab's marker, === "Label", with its indent, and ! when it starts a set of its own, + when it's picked first.
    private val TAB_MARKER = Regex("""^([ \t]*)===([!+]*)[ \t]+"([^"]*)"[ \t]*$""")

    // Where a setting can be given, in the order the pages give them, with an embedded agent's code among them on the
    // Agent Dashboard page. Not checked for order, since a set may lead with the one it recommends.
    private val SETTING_SOURCES = listOf("Config file", "Command line", "Environment", "Embedded agent", "Helm")

    // How the Quick Start installs the proxy and the agent.
    private val INSTALL_METHODS = listOf("JAR", "Homebrew", "Docker", "Helm")

    private val BUILD_TOOLS = listOf("Gradle (Kotlin DSL)", "Maven")
    private val LANGUAGES = listOf("Kotlin", "Java")

    // A page's own sets: the component, the file, or the form each tab shows.
    private val PAGE_LABELS =
      listOf(
        "Proxy",
        "Agent",
        "Scrape config",
        "ServiceMonitor (Operator)",
        "Scraped from the target",
        "Sent to the proxy",
        "docker-compose.yml",
        "proxy.conf",
        "prometheus.yml",
      )

    private val LABELS = (SETTING_SOURCES + INSTALL_METHODS + BUILD_TOOLS + LANGUAGES + PAGE_LABELS).toSet()

    // The orders a set gives the labels of each list in, whichever of them it has.
    private val ORDERED = listOf(BUILD_TOOLS, LANGUAGES)

    // Labels the pages have used, or might, for one of the labels above. A label that differs from one of those only in
    // case or punctuation, such as Config File, is a variant too, without being listed here.
    private val VARIANTS =
      mapOf(
        "CLI" to "Command line",
        "CLI flags" to "Command line",
        "Flags" to "Command line",
        "Arguments" to "Command line",
        "Config" to "Config file",
        "Configuration" to "Config file",
        "Configuration file" to "Config file",
        "HOCON" to "Config file",
        "Env" to "Environment",
        "Env vars" to "Environment",
        "Environment variables" to "Environment",
        "Variables" to "Environment",
        "Helm chart" to "Helm",
        "Gradle" to "Gradle (Kotlin DSL)",
        "Gradle Kotlin DSL" to "Gradle (Kotlin DSL)",
        "Kotlin DSL" to "Gradle (Kotlin DSL)",
        "build.gradle.kts" to "Gradle (Kotlin DSL)",
        "pom.xml" to "Maven",
      )

    private fun String.normalized() = lowercase().filter { it.isLetterOrDigit() }

    private val PREFERRED = LABELS.associateBy { it.normalized() } + VARIANTS.mapKeys { it.key.normalized() }

    // The label a tab should have in place of its own, or null when its own is listed or isn't a variant of a listed
    // one. A label that qualifies another, as CLI (Mutual Auth) did, is a variant of the label it qualifies.
    private fun preferred(label: String): String? =
      if (label in LABELS) {
        null
      } else {
        listOf(label, label.substringBefore(" (")).firstNotNullOfOrNull { PREFERRED[it.normalized()] }
      }

    // The tab sets on a page, each its tabs in order. A non-blank line ends every set it isn't inside: those at a
    // deeper indent, and the one at its own unless it's a tab of that set.
    private fun tabSets(
      page: String,
      lines: List<String>,
    ): List<List<Tab>> {
      val sets = mutableListOf<MutableList<Tab>>()
      val open = mutableMapOf<Int, MutableList<Tab>>()
      lines.forEachIndexed { index, line ->
        val indent = line.length - line.trimStart().length
        val marker = TAB_MARKER.matchEntire(line)
        if (line.isNotBlank()) open.keys.removeAll { it > indent || (it == indent && marker == null) }
        if (marker != null) {
          val tab = Tab(page, index + 1, marker.groupValues[3])
          val set = open[indent]?.takeUnless { '!' in marker.groupValues[2] }
          if (set != null) set += tab else open[indent] = mutableListOf(tab).also { sets += it }
        }
      }
      return sets
    }
  }
}

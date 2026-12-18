@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import java.io.File

// docs/packages.md, the Dokka module page, links each type of the public API, and AGENTS.md says to add a link when a
// type is made public and to remove it when it's made internal again, which nothing checked (December 16 tests review,
// #72): a type made public without one is left off the API's own page, and a link to one made internal dangles. So the
// types and functions the main sources declare public at the top level are the ones the page links, no more.
class PackagesDocTest : StringSpec() {
  init {
    "docs/packages.md should link every public top-level type and function of the main sources, and only those" {
      val declared = publicDeclarations()
      declared shouldContainAll ["io.prometheus.Agent", "io.prometheus.agent.MetricsSource", EMBEDDED_AGENT_DSL]

      linkedDeclarations(File(PACKAGES_DOC).readText()) shouldBe declared
    }

    "the declaration reader should take public declarations whatever their modifiers, and leave the rest" {
      val source =
        """
        package io.example

        public class Shown
        data class Data(val x: Int)
        fun interface Source
        abstract class Base
        enum class Kinds { A }
        fun <T> T.extended(): T = this
        suspend fun waited() = Unit
        const val LIMIT = 1
        internal class Hidden
        private fun helper() = Unit
        internal fun other() = Unit
          class Nested
        """.trimIndent()

      declarations(source) shouldBe
        ["Shown", "Data", "Source", "Base", "Kinds", "extended", "waited", "LIMIT"].map { "io.example.$it" }.toSet()
    }

    "the link reader should take each link's top-level type or function" {
      val doc =
        """
        [Agent][io.prometheus.Agent] and [start][io.prometheus.Agent.Companion.startSyncAgent],
        [builder][io.prometheus.agent.EmbeddedAgentConfig.Builder.source], [dsl][$EMBEDDED_AGENT_DSL]
        """.trimIndent()

      linkedDeclarations(doc) shouldBe
        setOf("io.prometheus.Agent", "io.prometheus.agent.EmbeddedAgentConfig", EMBEDDED_AGENT_DSL)
    }
  }

  // The public top-level declarations of every main source, by their qualified names.
  private fun publicDeclarations(): Set<String> =
    File(MAIN_SOURCES)
      .walkTopDown()
      .filter { it.isFile && it.extension == "kt" }
      .flatMap { declarations(it.readText()) }
      .toSortedSet()

  // The declarations a Kotlin source makes public at the top level, at the start of a line with no visibility but
  // public's, which is Kotlin's default.
  private fun declarations(source: String): Set<String> {
    val pkg = PACKAGE.find(source)?.groupValues?.get(1).orEmpty()
    return TOP_LEVEL_DECLARATION.findAll(source).map { "$pkg.${it.groupValues[1]}" }.toSet()
  }

  // The top-level declaration each link of a Dokka page names: the type, for a link to one of its members, as
  // io.prometheus.Agent for io.prometheus.Agent.Companion.startSyncAgent, or the function a link of lowercase names
  // names, as io.prometheus.agent.embeddedAgent.
  private fun linkedDeclarations(doc: String): Set<String> =
    DOKKA_LINK
      .findAll(doc)
      .map { link ->
        val names = link.groupValues[1].split('.')
        val type = names.indexOfFirst { it.first().isUpperCase() }
        if (type < 0) names.joinToString(".") else names.take(type + 1).joinToString(".")
      }.toSortedSet()

  private companion object {
    const val PACKAGES_DOC = "docs/packages.md"
    const val MAIN_SOURCES = "src/main/kotlin"
    const val EMBEDDED_AGENT_DSL = "io.prometheus.agent.embeddedAgent"
    val PACKAGE = Regex("""(?m)^package ([\w.]+)""")
    val DOKKA_LINK = Regex("""]\[(io\.prometheus[\w.]*)]""")

    // A top-level declaration with public visibility, said or not: modifiers, then its kind, its type parameters,
    // and an extension's receiver, then its name.
    const val MODIFIERS =
      "data|sealed|abstract|open|fun|enum|annotation|value|inline|const|suspend|operator|infix|tailrec"
    val TOP_LEVEL_DECLARATION =
      Regex(
        """(?m)^(?:public )?(?:(?:$MODIFIERS) )*(?:class|interface|object|fun|val|var|typealias) """ +
          """(?:<[^>]*> )?(?:[\w<>?*]+\.)?(\w+)""",
      )
  }
}

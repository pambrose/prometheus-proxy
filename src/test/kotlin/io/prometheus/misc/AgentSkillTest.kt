@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlScalar
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldMatch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

// The plugin's skill is what a user's coding assistant reads to build with the project, and copies code from, so what
// it shows has to be what the project ships. Each of its code blocks is a section of an example the build compiles or
// tests, named in the comment above the block, as the docs site's pages include them; its links to the site and to its
// own files reach a page and the section they name; its front matter is what the Agent Skills format requires; and the
// marketplace lists the plugin, whose manifest names it as the skill is named, at the release the docs give.
// WebsitePages adds its pages to those whose config keys, defaults, and metric names the website's specs check, and
// ConfigFileKeysTest checks its HOCON blocks.
class AgentSkillTest : StringSpec() {
  private val skillFiles get() = WebsitePages.skillFiles

  private fun json(path: String): JsonObject = Json.parseToJsonElement(File(path).readText()).jsonObject

  private fun JsonObject.string(key: String): String? = get(key)?.jsonPrimitive?.content

  // The skill's front matter, between the --- lines that open SKILL.md.
  private fun frontMatter(): YamlMap {
    val text = File(SKILL_DIR, SKILL_FILE).readText()
    val yaml = text.removePrefix("---\n").substringBefore("\n---\n")
    return Yaml.default.parseToYamlNode(yaml) as YamlMap
  }

  // The release the docs give, as the embedded agent's Maven coordinate in their snippet.
  private fun docsVersion(): String =
    RELEASE_COORDINATE.find(File(DEPENDENCY_SNIPPETS).readText())?.groupValues?.get(1).orEmpty()

  init {
    "every code block in the skill should be the section of a compiled or tested example the comment above it names" {
      val blocks = skillFiles.flatMap(WebsitePages::codeBlocks)
      blocks.shouldNotBeEmpty()

      blocks.filter { it.source == null }.map { it.location }.shouldBeEmpty()
      blocks
        .filter { it.source != null }
        .filterNot { block -> WebsitePages.snippet(block.source!!)?.trimIndent() == block.code.trimIndent() }
        .map { "${it.location}: not ${it.source} as it is" }
        .shouldBeEmpty()
    }

    "the code block reader should find a block a list item indents, with the comment above it" {
      val file = tempfile(suffix = ".md")
      file.writeText(
        listOf(
          "1. Add the agent:",
          "",
          "   <!-- snippet: Example.kt:add-agent -->",
          "   ${FENCE}kotlin",
          "   val agent = 1",
          "     .start()",
          "   $FENCE",
          "",
          "$FENCE",
          "unindented",
          FENCE,
        ).joinToString("\n"),
      )

      val blocks = WebsitePages.codeBlocks(file)
      blocks.map { it.source } shouldBe ["Example.kt:add-agent", null]
      blocks.map { it.code } shouldBe ["val agent = 1\n  .start()", "unindented"]
    }

    "every link the skill makes to the docs site should reach a page it has, and the section it names" {
      val links = skillFiles.flatMap { file -> WebsitePages.SITE_LINK.findAll(file.readText()).map { file to it } }
      links.shouldNotBeEmpty()

      links
        .filterNot { (_, link) -> link.groupValues[1].substringBefore('/') == KDOCS || WebsitePages.reaches(link) }
        .map { (file, link) -> "${file.name}: ${link.value}" }
        .shouldBeEmpty()
    }

    "every link the skill makes to a file of its own should reach the file, and the section it names" {
      val links = skillFiles.flatMap { file -> LOCAL_LINK.findAll(file.readText()).map { file to it } }
      links.shouldNotBeEmpty()

      links
        .filterNot { (file, link) ->
          val (path, anchor) = link.destructured
          val target = File(file.parentFile, path)
          target.isFile && (anchor.isEmpty() || anchor in WebsitePages.anchors(target.readText()))
        }.map { (file, link) -> "${file.name}: ${link.value}" }
        .shouldBeEmpty()
    }

    // The Agent Skills format's limits, and the guide's: a name that's the skill's directory's, of lowercase words, a
    // description an assistant reads to decide when to use the skill, and a SKILL.md short enough to read whole.
    "the skill's front matter should name it as its directory is named, and describe it within the format's limits" {
      val front = frontMatter()
      val name = front.get<YamlScalar>("name")?.content.orEmpty()
      name shouldBe File(SKILL_DIR).name
      name shouldMatch SKILL_NAME
      name.length shouldBeLessThanOrEqual MAX_NAME_LENGTH

      val description = front.get<YamlScalar>("description")?.content.orEmpty()
      description shouldNotBe ""
      description.length shouldBeLessThanOrEqual MAX_DESCRIPTION_LENGTH
      File(SKILL_DIR, SKILL_FILE).readLines().size shouldBeLessThanOrEqual MAX_SKILL_LINES
    }

    "the marketplace should list the plugin, whose manifest names it as the skill, at the release the docs give" {
      val marketplace = json(MARKETPLACE)
      val manifest = json(PLUGIN_MANIFEST)
      val name = manifest.string("name")
      name shouldBe File(SKILL_DIR).name

      val entry = marketplace["plugins"]!!.jsonArray.map { it.jsonObject }.single { it.string("name") == name }
      File(entry.string("source")!!).canonicalFile shouldBe File(PLUGIN_DIR).canonicalFile

      val version = docsVersion()
      version shouldNotBe ""
      manifest.string("version") shouldBe version
    }
  }

  companion object {
    private const val PLUGIN_DIR = "plugins/prometheus-proxy"
    private const val SKILL_DIR = WebsitePages.SKILL_DIR
    private const val SKILL_FILE = "SKILL.md"
    private const val PLUGIN_MANIFEST = "$PLUGIN_DIR/.claude-plugin/plugin.json"
    private const val MARKETPLACE = ".claude-plugin/marketplace.json"
    private const val DEPENDENCY_SNIPPETS = "src/test/kotlin/website/EmbeddedAgentExamples.txt"
    private const val KDOCS = "kdocs"
    private const val FENCE = "```"
    private const val MAX_NAME_LENGTH = 64
    private const val MAX_DESCRIPTION_LENGTH = 1024
    private const val MAX_SKILL_LINES = 500

    // A link to a Markdown file of the skill's, perhaps to a section of it: references/embedding.md#ktor
    private val LOCAL_LINK = Regex("""]\((?!https?:)([^)#\s]+\.md)(?:#([A-Za-z0-9_-]+))?\)""")
    private val SKILL_NAME = Regex("""[a-z0-9]+(-[a-z0-9]+)*""")
    private val RELEASE_COORDINATE = Regex("""com\.pambrose:prometheus-proxy:([0-9][0-9A-Za-z.-]*)"""")
  }
}

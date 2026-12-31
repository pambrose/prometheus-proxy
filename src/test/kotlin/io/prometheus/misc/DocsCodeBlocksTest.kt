@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.prometheus.common.TestPorts.PROXY_HTTP_PORT
import io.prometheus.evals.resolved
import io.prometheus.evals.scalarContent
import io.prometheus.evals.yamlDocuments
import java.io.File

// The code blocks in the docs that readers copy or that describe a drawing, checked for what reading them alone misses.
class DocsCodeBlocksTest : StringSpec() {
  init {
    // It's off by default, so the path the block registers would get the agent's 503 (November 23 review, #35).
    "every HOCON block in the docs that scrapes the agent's metrics port should turn the port on" {
      val scraping = blocks("hocon").filter { (_, block) -> SCRAPES_OWN_PORT.containsMatchIn(block) }

      scraping.shouldNotBeEmpty()
      scraping.filterNot { (_, block) -> TURNS_PORT_ON.containsMatchIn(block) }.map { it.first } shouldBe []
    }

    // A diagram's description is the text a screen reader gives for it, and a line break in it is a space, so a name
    // split at its hyphen reads as two words, "agent- west-2" (November 23 review, #65).
    "no line of a diagram's description should end with a word broken at its hyphen" {
      val descriptions =
        blocks("mermaid").flatMap { (file, block) -> ACC_DESCR.findAll(block).map { file to it.groupValues[1] } }

      descriptions.shouldNotBeEmpty()
      descriptions
        .flatMap { (file, description) -> description.lines().filter { BROKEN_WORD.containsMatchIn(it) }.map { file } }
        .shouldBe([])
    }

    // GitHub shows these, and can only hold a copy: the docs site's pages include theirs from the program itself.
    "the code a demo's README shows should be its program's, as it is" {
      val shown =
        File("demos").listFiles { file -> File(file, "README.md").isFile }!!.sorted().flatMap { demo ->
          WebsitePages.codeBlocks(File(demo, "README.md"))
            .filter { it.language in PROGRAM_LANGUAGES }
            .map { it to sources(File(demo, "app"), PROGRAM_LANGUAGES.getValue(it.language)) }
        }

      shown.shouldNotBeEmpty()
      shown.filterNot { (block, sources) -> sources.any { block.code in it } }.map { it.first.location } shouldBe []
    }

    // The proxy serves an agent's paths, not Prometheus's default, /metrics, so a job without one gets its 404.
    "every scrape job in the docs that lists the proxy's scrape port should name a path" {
      val jobs = scrapeJobs().filter { job -> job.targets().any { it.endsWith(":$PROXY_HTTP_PORT") } }

      jobs.shouldNotBeEmpty()
      jobs.filter { it.yaml.resolved("metrics_path") == null }.map { it.location } shouldBe []
    }

    // Every target has the proxy's address, and Prometheus drops __metrics_path__ after relabeling, so without the
    // label two paths of one agent write to one series, with no error. Not the demos' pages, whose jobs or agents tell
    // the paths apart another way.
    "every service discovery job in the docs should keep the path as the metrics_path label" {
      val jobs =
        scrapeJobs().filter { it.yaml.resolved("http_sd_configs") != null && "-demo.md:" !in it.location }

      jobs.shouldNotBeEmpty()
      jobs.filterNot { job ->
        job.maps("relabel_configs").any { rule ->
          rule.strings("source_labels") == ["__metrics_path__"] &&
            rule.resolved("target_label")?.scalarContent() == PATH_LABEL
        }
      }.map { it.location } shouldBe []
    }

    "the Prometheus link on the Proxy Dashboard page should select on the label that job keeps" {
      val link = PATH_LINK.find(WebsitePages.page("web-dashboard").shouldNotBeNull().readText()).shouldNotBeNull()

      link.groupValues[1] shouldBe PATH_LABEL
    }

    // A rule with no regex also overwrites the instance that metrics bring with them under honor_labels.
    "a scrape job in the docs that renames its series' instance should rename only its targets'" {
      val renames =
        scrapeJobs().flatMap { job ->
          job.maps("metric_relabel_configs")
            .filter { it.resolved("target_label")?.scalarContent() == "instance" }
            .map { job to it }
        }

      renames.shouldNotBeEmpty()
      renames.filterNot { (job, rule) ->
        val renamed = rule.resolved("regex")?.scalarContent()?.toRegex()
        rule.strings("source_labels") == ["instance"] && renamed != null &&
          job.targets().all { renamed.matches(it) } && !renamed.matches("batch-1")
      }.map { it.first.location } shouldBe []
    }
  }

  // A job of a Prometheus config in the docs, with the file and line of its block.
  private class ScrapeJob(
    val location: String,
    val yaml: YamlMap,
  ) {
    fun maps(key: String): List<YamlMap> = (yaml.resolved(key) as? YamlList)?.items.orEmpty().map { it as YamlMap }

    fun targets(): List<String> = maps("static_configs").flatMap { it.strings("targets") }
  }

  companion object {
    // The languages of the demos' programs, as a fence names each, with its files' extension
    private val PROGRAM_LANGUAGES = mapOf("go" to "go", "kotlin" to "kt", "rust" to "rs")

    private val SCRAPES_OWN_PORT = Regex("""localhost:8083/metrics""")
    private val TURNS_PORT_ON = Regex("""metrics\.enabled\s*[=:]\s*true|metrics\s*\{[^}]*\benabled\s*[=:]\s*true""")
    private val ACC_DESCR = Regex("""accDescr\s*\{(.*?)}""", RegexOption.DOT_MATCHES_ALL)
    private val BROKEN_WORD = Regex("""\p{L}-\s*$""")

    // The label that holds a path found through service discovery, and a query on it in a link
    private const val PATH_LABEL = "metrics_path"
    private val PATH_LINK = Regex("""up%7B(\w+)%3D%22%2F\{path}%22%7D""")

    // A line of a code block that includes a snippet, and the snippet it names
    private val INCLUDE = Regex("""^[ \t]*--8<-- "([^"]+:[a-z0-9-]+)"$""", RegexOption.MULTILINE)

    // The Markdown readers follow: the docs site's pages, the maintainer docs, and the READMEs. Not the code and test
    // reviews (`*_REVIEW_*.md`), which quote what they find.
    private fun markdown(): List<File> =
      (
        File("website/prometheus-proxy/docs").walkTopDown().toList() +
          File("docs").listFiles().orEmpty() +
          File("demos").walkTopDown().maxDepth(2).toList() +
          File("README.md")
      ).filter { it.isFile && it.extension == "md" && "_REVIEW_" !in it.name }

    // The text of each source file in [app], a demo's program, without what its builds leave there.
    private fun sources(
      app: File,
      extension: String,
    ): List<String> =
      app.walkTopDown()
        .onEnter { it.name !in ["build", "target"] }
        .filter { it.extension == extension }
        .map { it.readText() }
        .toList()

    private fun YamlMap.strings(key: String): List<String> =
      (resolved(key) as? YamlList)?.items.orEmpty().mapNotNull { it.scalarContent() }

    // Each job of the Prometheus configs that those files, the plugin's skill, llms.txt, and the release notes show, a
    // snippet's as the site shows it.
    private fun scrapeJobs(): List<ScrapeJob> =
      (markdown() + WebsitePages.skillFiles + File("llms.txt") + File("RELEASE_NOTES.md"))
        .flatMap { WebsitePages.codeBlocks(it) }
        .filter { it.language == "yaml" }
        .map { block ->
          block.location to INCLUDE.replace(block.code) { WebsitePages.snippet(it.groupValues[1]).orEmpty() }
        }.filter { (_, code) -> code.lines().any { it == "scrape_configs:" } }
        .flatMap { (location, code) ->
          val jobs = (yamlDocuments(code).single() as YamlMap).resolved("scrape_configs") as YamlList
          jobs.items.map { ScrapeJob(location, it as YamlMap) }
        }

    // Each fenced block of [language] in those files, with the file it's in. The docs site's pages put a space after
    // the fence, as in ``` mermaid, and the READMEs don't.
    private fun blocks(language: String): List<Pair<String, String>> {
      val fenced =
        Regex(
          """^[ \t]*```[ \t]*$language\b[^\n]*\n(.*?)^[ \t]*```""",
          [RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL],
        )
      return markdown().flatMap { file -> fenced.findAll(file.readText()).map { file.path to it.groupValues[1] } }
    }
  }
}

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.File

// The Go agent's docs against its code. The docs site includes its code from go/examples/docs, which `make go-check`
// compiles and tests, but GitHub and pkg.go.dev can't, so the READMEs and the package comment hold copies. The Go Agent
// page's tables, limits, and log lines are the agent's too, which nothing else ties to it: they aren't config keys,
// which WebsiteConfigKeysTest checks.
class GoAgentDocsTest : StringSpec() {
  private val page by lazy { File(PAGE).readText() }

  // The agent's code, less its tests, which could hold a line the agent no longer logs
  private val agent by lazy {
    File(AGENT_DIR).listFiles { file -> file.extension == "go" && !file.name.endsWith("_test.go") }!!
      .sorted()
      .joinToString("\n") { it.readText() }
  }

  // The sections of the code the examples' module compiles
  private val sections by lazy {
    File(EXAMPLES_DIR).listFiles { file -> file.extension == "go" }!!.sorted().flatMap { file ->
      SECTION_START.findAll(file.readText()).map { marker ->
        WebsitePages.snippet("$EXAMPLES_DIR/${file.name}:${marker.groupValues[1]}")!!.trimIndent()
      }
    }
  }

  // What tells a user how to add the agent: the docs site's pages, the skill, and the files GitHub shows
  private val docs by lazy {
    val pages = File("website/prometheus-proxy/docs").walkTopDown().filter { it.extension == "md" }
    pages.toList() + WebsitePages.skillFiles + GITHUB_FILES.map(::File)
  }

  // The cells of each row of the page's table whose header starts with the [header] cell
  private fun rows(header: String): List<List<String>> =
    page
      .lines()
      .dropWhile { !it.startsWith("| $header ") }
      .drop(2)
      .takeWhile { it.startsWith("|") }
      .map { row -> row.trim().removeSurrounding("|").split("|").map { it.trim() } }

  // What the first cell of each of those rows names
  private fun names(header: String) = rows(header).map { it.first().removeSurrounding("`") }

  // How many of [unit] the agent's constant [name] is, or null when it isn't given in that unit
  private fun amount(
    name: String,
    unit: String,
  ): String? =
    Regex("""\b$name\s*= (\d+) \* ${Regex.escape(unit)}$""", RegexOption.MULTILINE).find(agent)?.groupValues?.get(1)

  init {
    "every copy of the Go example should be a section of the code the examples' module compiles" {
      val blocks = GITHUB_FILES.flatMap { WebsitePages.codeBlocks(File(it)) }.filter { it.language == "go" }
      blocks.shouldNotBeEmpty()
      blocks.filterNot { it.code.trimIndent() in sections }.map { it.location }.shouldBeEmpty()

      // The package comment's, which pkg.go.dev shows: its indented lines
      val comment = File(AGENT_DIR, "agent.go").readLines().takeWhile { it.startsWith("//") }
      val code = comment.filter { it.startsWith(COMMENT_INDENT) }.joinToString("\n") { it.removePrefix(COMMENT_INDENT) }
      code shouldBeIn sections
    }

    // go get of the module alone leaves out its dependencies' checksums, and the program then doesn't build.
    "every go get of the agent should name its package, not its module" {
      val commands = docs.flatMap { file -> GO_GET.findAll(file.readText()).map { "${file.path}: ${it.value}" } }
      commands.shouldNotBeEmpty()
      commands.filterNot { it.endsWith("/go/agent") }.shouldBeEmpty()
    }

    "the Go version the docs ask for should be the module's" {
      val version = MODULE_GO_VERSION.find(File("go/go.mod").readText())!!.groupValues[1]
      val given = docs.flatMap { file -> GO_VERSION.findAll(file.readText()).map { file.path to it.groupValues[1] } }
      given.shouldNotBeEmpty()
      given.filterNot { (_, asked) -> asked == version }.shouldBeEmpty()
    }

    "the page's settings should be the fields of the agent's Config, with their defaults" {
      val struct = agent.substringAfter("type Config struct {").substringBefore("\n}")
      names("Field") shouldContainExactlyInAnyOrder CONFIG_FIELD.findAll(struct).map { it.groupValues[1] }.toList()

      val settings = rows("Field").associateBy { it.first().removeSurrounding("`") }
      val port = Regex("""\bdefaultPort\s*= "(\d+)"""").find(agent)?.groupValues?.get(1)
      val scrapes = Regex("""\bdefaultMaxConcurrentScrapes\s*= (\d+)""").find(agent)?.groupValues?.get(1)
      settings.getValue("Proxies").last() shouldContain "`host` for port $port,"
      settings.getValue("ScrapeTimeout")[1] shouldBe "${amount("defaultScrapeTimeout", "time.Second")} seconds"
      settings.getValue("MaxConcurrentScrapes")[1] shouldBe scrapes
    }

    "the page's variables should be the ones ConfigFromEnv reads" {
      val read = Regex(""""(PROMETHEUS_\w+)"""").findAll(agent).map { it.groupValues[1] }.distinct().toList()
      names("Variable") shouldContainExactlyInAnyOrder read
    }

    "the page's limits and times should be the agent's" {
      val text = page.replace(Regex("""\s+"""), " ")
      text shouldContain "A body can be up to ${amount("maxBodySize", "1024 * 1024")} MiB,"
      text shouldContain "it tries again every ${amount("reconnectPause", "time.Second")} seconds"
      text shouldContain "The same failure within ${amount("warningInterval", "time.Minute")} minutes"
    }

    "each log line the page gives should be one the agent writes" {
      val lines = names("The log line") + CONNECTED_LINE.find(page)!!.groupValues[1]
      lines.size shouldBeGreaterThan 1
      lines.filterNot { "\"$it\"" in agent }.shouldBeEmpty()
    }
  }

  companion object {
    private const val PAGE = "website/prometheus-proxy/docs/go-agent.md"
    private const val AGENT_DIR = "go/agent"
    private const val EXAMPLES_DIR = "go/examples/docs"
    private const val COMMENT_INDENT = "//\t"
    private val GITHUB_FILES: List<String> = ["README.md", "RELEASE_NOTES.md", "go/README.md", "llms.txt"]
    private val SECTION_START = Regex("""--8<-- \[start:([a-z0-9-]+)]""")
    private val GO_GET = Regex("""go get github\.com/pambrose/prometheus-proxy/go[\w/-]*""")
    private val GO_VERSION = Regex("""\bGo\s+(\d+\.\d+)""")
    private val MODULE_GO_VERSION = Regex("""^go (\d+\.\d+)""", RegexOption.MULTILINE)
    private val CONNECTED_LINE = Regex("""^INFO (.+?) proxy=""", RegexOption.MULTILINE)
    private val CONFIG_FIELD = Regex("""^\t([A-Z]\w*) """, RegexOption.MULTILINE)
  }
}

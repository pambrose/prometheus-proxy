@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.File

// The Go agent's docs against its code. The docs site includes its code from go/examples/docs, which `make go-check`
// compiles and tests, but GitHub and pkg.go.dev can't, so the READMEs and the package comment hold copies. The tables,
// limits, and log lines of the Go Agent page and of the skill's Go reference are the agent's too, which nothing else
// ties to it: they aren't config keys, which WebsiteConfigKeysTest checks.
class GoAgentDocsTest : StringSpec() {
  private val moduleGoVersion by lazy { MODULE_GO_VERSION.find(File("go/go.mod").readText())!!.groupValues[1] }

  // The agent's code, less its tests, which could hold a line the agent no longer logs
  private val agent by lazy {
    File(AGENT_DIR).listFiles { file -> file.extension == "go" && !file.name.endsWith("_test.go") }!!
      .sorted()
      .joinToString("\n") { it.readText() }
  }

  private val docs by lazy {
    AgentDocs("website/prometheus-proxy/docs/go-agent.md", "references/go.md", "go/README.md", agent)
  }

  // How many of [unit] the agent's constant [name] is, or null when it isn't given in that unit
  private fun amount(
    name: String,
    unit: String,
  ): String? =
    Regex("""\b$name\s*= (\d+) \* ${Regex.escape(unit)}$""", RegexOption.MULTILINE).find(agent)?.groupValues?.get(1)

  init {
    "every copy of the Go example should be a section of the code the examples' module compiles" {
      val sections = WebsitePages.sections(EXAMPLES_DIR)
      val blocks = docs.githubFiles.flatMap(WebsitePages::codeBlocks).filter { it.language == "go" }
      blocks.shouldNotBeEmpty()
      blocks.filterNot { it.code in sections }.map { it.location }.shouldBeEmpty()

      // The package comment's, which pkg.go.dev shows: its indented lines
      val comment = File(AGENT_DIR, "agent.go").readLines().takeWhile { it.startsWith("//") }
      val code = comment.filter { it.startsWith(COMMENT_INDENT) }.joinToString("\n") { it.removePrefix(COMMENT_INDENT) }
      code shouldBeIn sections
    }

    // go get of the module alone leaves out its dependencies' checksums, and the program then doesn't build.
    "every go get of the agent should name its package, not its module" {
      val commands = docs.files.flatMap { file -> GO_GET.findAll(file.readText()).map { "${file.path}: ${it.value}" } }
      commands.shouldNotBeEmpty()
      commands.filterNot { it.endsWith("/go/agent") }.shouldBeEmpty()
    }

    "the Go version the docs ask for should be the module's" {
      docs.shouldAskForVersion(GO_VERSION, moduleGoVersion)
    }

    // CI builds the Go demo's truck with the module's Go, never its image, so an image left behind fails only make up.
    "the Go demo's image should build with the module's Go version" {
      IMAGE_GO_VERSION.find(File(TRUCK_DOCKERFILE).readText())?.groupValues?.get(1) shouldBe moduleGoVersion
    }

    "the settings the docs give should be the fields of the agent's Config, with their defaults" {
      val struct = agent.substringAfter("type Config struct {").substringBefore("\n}")
      val fields = CONFIG_FIELD.findAll(struct).map { it.groupValues[1] }.toList()
      val port = Regex("""\bdefaultPort\s*= "(\d+)"""").find(agent)?.groupValues?.get(1)
      val scrapes = Regex("""\bdefaultMaxConcurrentScrapes\s*= (\d+)""").find(agent)?.groupValues?.get(1)

      docs.both.forEach { doc ->
        val settings = WebsitePages.table(doc, "Field")
        settings.keys shouldContainExactlyInAnyOrder fields
        settings.getValue("Proxies").last() shouldContain "`host` for port $port,"
        settings.getValue("ScrapeTimeout")[1] shouldBe "${amount("defaultScrapeTimeout", "time.Second")} seconds"
        settings.getValue("MaxConcurrentScrapes")[1] shouldBe scrapes
      }
    }

    "the variables the docs give should be the ones ConfigFromEnv reads" {
      docs.shouldGiveVariables(
        Regex(""""(PROMETHEUS_\w+)"""").findAll(agent).map { it.groupValues[1] }.distinct().toList(),
      )
    }

    "the limits and times the docs give should be the agent's" {
      val (pageText, referenceText) = docs.both.map { it.replace(Regex("""\s+"""), " ") }
      val pause = "${amount("reconnectPause", "time.Second")} seconds"
      val interval = "${amount("warningInterval", "time.Minute")} minutes"
      pageText shouldContain "A body can be up to ${amount("maxBodySize", "1024 * 1024")} MiB,"
      pageText shouldContain "it tries again every $pause"
      referenceText shouldContain "reconnecting every $pause"
      [pageText, referenceText].forEach {
        it shouldContain "The same failure within $interval"
      }
      // The Go demo gives them too: its page, its README, and its tour, whose text is in quoted pieces.
      val demo = DEMO_FILES.map { File(it).readText().replace(Regex("""["\\\s]+"""), " ") }
      demo.forEach { it shouldContain "tries again every $pause" }
      demo.last() shouldContain "a repeat within $interval"
    }

    "each log line the docs give should be one the agent writes" {
      docs.shouldGiveLogLines()
    }
  }

  companion object {
    private const val AGENT_DIR = "go/agent"
    private const val EXAMPLES_DIR = "go/examples/docs"
    private val DEMO_FILES: List<String> =
      ["website/prometheus-proxy/docs/go-demo.md", "demos/go/README.md", "demos/go/demo.sh"]
    private const val TRUCK_DOCKERFILE = "demos/go/app/Dockerfile"
    private const val COMMENT_INDENT = "//\t"
    private val GO_GET = Regex("""go get github\.com/pambrose/prometheus-proxy/go[\w/-]*""")
    private val GO_VERSION = Regex("""\bGo\s+(\d+\.\d+)""")
    private val MODULE_GO_VERSION = Regex("""^go (\d+\.\d+)""", RegexOption.MULTILINE)
    private val IMAGE_GO_VERSION = Regex("""^FROM golang:(\d+\.\d+)""", RegexOption.MULTILINE)
    private val CONFIG_FIELD = Regex("""^\t([A-Z]\w*) """, RegexOption.MULTILINE)
  }
}

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.File

// The Rust agent's docs against its code, as GoAgentDocsTest has the Go agent's. The docs site includes its code from
// rust/examples/docs, which `make rust-check` compiles and tests, as it does the crate's README. The repository's
// README, which GitHub shows, can only hold a copy.
class RustAgentDocsTest : StringSpec() {
  private val page by lazy { File(PAGE).readText() }

  // The skill's reference on the Rust agent, whose code AgentSkillTest checks
  private val reference by lazy { File(WebsitePages.SKILL_DIR, "references/rust.md").readText() }

  private val manifest by lazy { File("rust/Cargo.toml").readText() }

  // The agent's code, less its tests, which are in src/tests
  private val agent by lazy {
    File(AGENT_DIR).listFiles { file -> file.extension == "rs" }!!.sorted().joinToString("\n") { it.readText() }
  }

  // The code cargo compiles that the docs may show: the examples' sections, and the crate's README's
  private val compiled by lazy {
    WebsitePages.sections(EXAMPLES_DIR, "rs") + rustBlocks(CRATE_README).map { it.code }
  }

  // What tells a user how to add the agent: the docs site's pages, the skill, and the files GitHub shows
  private val docs by lazy {
    val pages = File("website/prometheus-proxy/docs").walkTopDown().filter { it.extension == "md" }
    pages.toList() + WebsitePages.skillFiles + (GITHUB_FILES + CRATE_README).map(::File)
  }

  private fun rustBlocks(path: String) = WebsitePages.codeBlocks(File(path)).filter { it.language == "rust" }

  // The value of the agent's constant [name], as [pattern]'s group reads it
  private fun constant(
    name: String,
    pattern: String,
  ): String = Regex("""\bconst $name: \w+ = $pattern;""").find(agent)!!.groupValues[1]

  init {
    "every copy of a Rust example should be code cargo compiles" {
      val blocks = GITHUB_FILES.flatMap(::rustBlocks)
      blocks.shouldNotBeEmpty()
      blocks.filterNot { it.code in compiled }.map { it.location }.shouldBeEmpty()
    }

    // prometheus-client's version is the one that matters most: another's Registry isn't the type Path::registry takes.
    "each crate the docs have a user add should be at the version this one uses, and the agent at its own" {
      val versions =
        DEPENDENCY.findAll(manifest).associate { it.groupValues[1] to it.groupValues[2] } +
          (CRATE to VERSION.find(manifest)!!.groupValues[1].substringBeforeLast('.'))
      val blocks = docs.flatMap { WebsitePages.codeBlocks(it) }.filter { it.language == "toml" && CRATE in it.code }
      blocks.map { it.location.substringBeforeLast(':') } shouldContainExactlyInAnyOrder
        [PAGE, "README.md", "llms.txt", CRATE_README]
      val added = blocks.flatMap { block -> DEPENDENCY.findAll(block.code).map { block.location to it } }
      // The skill's reference gives them in prose
      val told = CRATE_IN_PROSE.findAll(reference).map { "references/rust.md" to it }.toList()
      told.map { (_, crate) -> crate.groupValues[1] } shouldContainExactlyInAnyOrder
        [CRATE, "prometheus-client", "tokio", "tracing-subscriber", "tracing"]
      (added + told)
        .filterNot { (_, crate) -> versions[crate.groupValues[1]] == crate.groupValues[2] }
        .map { (location, crate) -> "$location: ${crate.value}" }
        .shouldBeEmpty()
    }

    "the Rust version the docs ask for should be the crate's" {
      val rust = Regex("""^rust-version = "(.+)"""", RegexOption.MULTILINE).find(manifest)!!.groupValues[1]
      val given = docs.flatMap { file -> RUST_VERSION.findAll(file.readText()).map { file.path to it.groupValues[1] } }
      given.shouldNotBeEmpty()
      given.filterNot { (_, asked) -> asked == rust }.shouldBeEmpty()
    }

    "the settings the docs give should be the methods of the agent's builder, with their defaults" {
      val builder = agent.substringAfter("\nimpl Builder {").substringBefore("\n}")
      val methods = SETTER.findAll(builder).map { it.groupValues[1] }.toList()

      [page, reference].forEach { doc ->
        WebsitePages.names(doc, "Method") shouldContainExactlyInAnyOrder methods
        val settings = WebsitePages.rows(doc, "Method").associateBy { it.first().removeSurrounding("`") }
        settings.getValue("proxy").last() shouldContain "`host` for port ${constant("DEFAULT_PORT", NUMBER)}."
        settings.getValue("scrape_timeout")[1] shouldBe "${constant("DEFAULT_SCRAPE_TIMEOUT", SECONDS)} seconds"
        settings.getValue("max_concurrent_scrapes")[1] shouldBe constant("DEFAULT_MAX_CONCURRENT_SCRAPES", NUMBER)
      }
    }

    "the variables the docs give should be the ones from_env reads" {
      val read = Regex("""var\("(PROMETHEUS_\w+)"\)""").findAll(agent).map { it.groupValues[1] }.toList()
      WebsitePages.names(page, "Variable") shouldContainExactlyInAnyOrder read
      val listed = Regex("^- `(PROMETHEUS_\\w+)`", RegexOption.MULTILINE).findAll(reference).map { it.groupValues[1] }
      listed.toList() shouldContainExactlyInAnyOrder read
    }

    "the limits and times the docs give should be the agent's" {
      val (pageText, referenceText) = [page, reference].map { it.replace(Regex("""\s+"""), " ") }
      val pause = "${constant("RECONNECT_PAUSE", SECONDS)} seconds"
      pageText shouldContain "A body can be up to ${constant("MAX_BODY_SIZE", """(\d+) \* 1024 \* 1024""")} MiB,"
      pageText shouldContain "it tries again every $pause"
      pageText shouldContain "The agent asks again by itself, within ${constant("MAX_RETRY_WAIT", MINUTES)} minutes."
      referenceText shouldContain "reconnecting every $pause"
      [pageText, referenceText].forEach {
        it shouldContain "The same failure within ${constant("WARNING_INTERVAL", MINUTES)} minutes"
      }
    }

    "each log line the docs give should be one the agent writes" {
      [page, reference].forEach { doc ->
        val lines = WebsitePages.names(doc, "The log line") + CONNECTED_LINE.find(doc)!!.groupValues[1]
        lines.size shouldBeGreaterThan 1
        lines.filterNot { "\"$it\"" in agent }.shouldBeEmpty()
      }
    }
  }

  companion object {
    private const val PAGE = "website/prometheus-proxy/docs/rust-agent.md"
    private const val AGENT_DIR = "rust/src"
    private const val EXAMPLES_DIR = "rust/examples/docs"
    private const val CRATE_README = "rust/README.md"
    private const val CRATE = "prometheus-proxy-agent"
    private val GITHUB_FILES: List<String> = ["README.md", "RELEASE_NOTES.md", "llms.txt"]

    // A dependency in a Cargo.toml: name = "version", or name = { version = "version", … }
    private val DEPENDENCY =
      Regex("""^([\w-]+) = (?:\{ version = )?"(\d[\d.]*)"""", RegexOption.MULTILINE)
    private val VERSION = Regex("""^version = "(.+)"""", RegexOption.MULTILINE)

    // `tokio` 1, `prometheus-client` `0.26`, or `prometheus-proxy-agent`, version `0.1`
    private val CRATE_IN_PROSE = Regex("""`([a-z-]+)`(?:, version)? `?(\d[\d.]*)\b""")
    private val RUST_VERSION = Regex("""\bRust\s+(\d+\.\d+)""")
    private val SETTER = Regex("""^    pub fn (\w+)\(mut self""", RegexOption.MULTILINE)
    private val CONNECTED_LINE = Regex("""(The agent is connected) proxy=""")
    private const val NUMBER = """(\d+)"""
    private const val SECONDS = """Duration::from_secs\((\d+)\)"""
    private const val MINUTES = """Duration::from_secs\((\d+) \* 60\)"""
  }
}

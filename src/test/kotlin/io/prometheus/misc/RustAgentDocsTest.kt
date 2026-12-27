@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.File

// The Rust agent's docs against its code, as GoAgentDocsTest has the Go agent's. The docs site includes its code from
// rust/examples/docs, which `make rust-check` compiles and tests, as it does the crate's README. The repository's
// README, which GitHub shows, can only hold a copy.
class RustAgentDocsTest : StringSpec() {
  // What the crate's Cargo.toml gives in quotes: its version and Rust's, and its dependencies' versions
  private val versions by lazy {
    VERSION.findAll(File("rust/Cargo.toml").readText()).associate { it.groupValues[1] to it.groupValues[2] }
  }

  // The agent's code, less its tests, which are in src/tests
  private val agent by lazy {
    File(AGENT_DIR).listFiles { file -> file.extension == "rs" }!!.sorted().joinToString("\n") { it.readText() }
  }

  private val docs by lazy {
    AgentDocs("website/prometheus-proxy/docs/rust-agent.md", "references/rust.md", CRATE_README, agent)
  }

  private fun rustBlocks(file: File) = WebsitePages.codeBlocks(file).filter { it.language == "rust" }

  // The value of the agent's constant [name], as [pattern]'s group reads it
  private fun constant(
    name: String,
    pattern: String,
  ): String = Regex("""\bconst $name: \w+ = $pattern;""").find(agent)!!.groupValues[1]

  init {
    "every copy of a Rust example should be code cargo compiles" {
      val compiled = WebsitePages.sections(EXAMPLES_DIR) + rustBlocks(File(CRATE_README)).map { it.code }
      val blocks = AgentDocs.ROOT_FILES.flatMap(::rustBlocks)
      blocks.shouldNotBeEmpty()
      blocks.filterNot { it.code in compiled }.map { it.location }.shouldBeEmpty()
    }

    // prometheus-client's version is the one that matters most: another's Registry isn't the type Path::registry takes.
    // The page's are the skill's, copies of one snippet, but for the crate only one of its examples uses.
    "each crate the docs have a user add should be at the version this one uses, and the agent at its own" {
      val expected = versions + (CRATE to versions.getValue("version").substringBeforeLast('.'))
      (docs.both + ["README.md", "llms.txt", CRATE_README].map { File(it).readText() })
        .map { doc -> ADDED_CRATE.findAll(doc).map { it.groupValues[1] to it.groupValues[2] }.toList() }
        .onEach { added -> added.shouldNotBeEmpty() }
        .flatten()
        .filterNot { (crate, version) -> expected[crate] == version }
        .shouldBeEmpty()
    }

    "the Rust version the docs ask for should be the crate's" {
      docs.shouldAskForVersion(RUST_VERSION, versions.getValue("rust-version"))
    }

    // CI builds the Rust demo's machine with the crate's Rust, never its image, so an image left behind fails only make
    // up.
    "the Rust demo's image should build with the crate's Rust version" {
      IMAGE_RUST_VERSION.find(File(MACHINE_DOCKERFILE).readText())?.groupValues?.get(1) shouldBe
        versions.getValue("rust-version")
    }

    "the settings the docs give should be the methods of the agent's builder, with their defaults" {
      val builder = agent.substringAfter("\nimpl Builder {").substringBefore("\n}")
      val methods = SETTER.findAll(builder).map { it.groupValues[1] }.toList()

      docs.both.forEach { doc ->
        val settings = WebsitePages.table(doc, "Method")
        settings.keys shouldContainExactlyInAnyOrder methods
        settings.getValue("proxy").last() shouldContain "`host` for port ${constant("DEFAULT_PORT", NUMBER)}."
        settings.getValue("scrape_timeout")[1] shouldBe "${constant("DEFAULT_SCRAPE_TIMEOUT", SECONDS)} seconds"
        settings.getValue("max_concurrent_scrapes")[1] shouldBe constant("DEFAULT_MAX_CONCURRENT_SCRAPES", NUMBER)
      }
    }

    "the variables the docs give should be the ones from_env reads" {
      docs.shouldGiveVariables(
        Regex("""var\("(PROMETHEUS_\w+)"\)""").findAll(agent).map { it.groupValues[1] }.toList(),
      )
    }

    "the limits and times the docs give should be the agent's" {
      val (pageText, referenceText) = docs.both.map { it.replace(Regex("""\s+"""), " ") }
      val pause = "${constant("RECONNECT_PAUSE", SECONDS)} seconds"
      pageText shouldContain "A body can be up to ${constant("MAX_BODY_SIZE", """(\d+) \* 1024 \* 1024""")} MiB,"
      pageText shouldContain "it tries again every $pause"
      referenceText shouldContain "reconnecting every $pause"
      [pageText, referenceText].forEach {
        it shouldContain "The same failure within ${constant("WARNING_INTERVAL", MINUTES)} minutes"
      }
      // The Rust demo gives it too: its page, its README, and its tour, whose text is in quoted pieces.
      DEMO_FILES.map { File(it).readText().replace(Regex("""["\\\s]+"""), " ") }.forEach {
        it shouldContain "tries again every $pause"
      }
      // What both agents' pages link to for an older proxy
      WebsitePages.prose.getValue("upgrading.md") shouldContain
        "at most ${constant("MAX_RETRY_WAIT", MINUTES)} minutes after the path is free"
    }

    "each log line the docs give should be one the agent writes" {
      docs.shouldGiveLogLines()
    }
  }

  companion object {
    private const val AGENT_DIR = "rust/src"
    private const val EXAMPLES_DIR = "rust/examples/docs"
    private const val CRATE_README = "rust/README.md"
    private const val CRATE = "prometheus-proxy-agent"
    private val DEMO_FILES: List<String> =
      ["website/prometheus-proxy/docs/rust-demo.md", "demos/rust/README.md", "demos/rust/demo.sh"]
    private const val MACHINE_DOCKERFILE = "demos/rust/app/Dockerfile"

    // name = "version", or name = { version = "version", … }
    private const val GIVEN_VERSION = """([\w-]+) = (?:\{ version = )?"(\d[\d.]*)""""
    private val VERSION = Regex("^$GIVEN_VERSION", RegexOption.MULTILINE)
    private val ADDED_CRATE = Regex(GIVEN_VERSION)
    private val RUST_VERSION = Regex("""\bRust\s+(\d+\.\d+)""")
    private val IMAGE_RUST_VERSION = Regex("""^FROM rust:(\d+\.\d+)""", RegexOption.MULTILINE)
    private val SETTER = Regex("""^    pub fn (\w+)\(mut self""", RegexOption.MULTILINE)
    private const val NUMBER = """(\d+)"""
    private const val SECONDS = """Duration::from_secs\((\d+)\)"""
    private const val MINUTES = """Duration::from_secs\((\d+) \* 60\)"""
  }
}

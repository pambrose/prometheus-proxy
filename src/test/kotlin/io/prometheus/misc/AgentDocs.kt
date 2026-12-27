package io.prometheus.misc

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.File

// The docs of the Go or the Rust agent, for GoAgentDocsTest and RustAgentDocsTest: its page on the docs site and the
// skill's reference on it, whose tables, variables, and log lines are laid out alike, and are what [code], the agent's
// own, has. The [language], "go" or "rust", names them all, and the agent's demo.
internal class AgentDocs(
  private val language: String,
  private val code: String,
) {
  val page = File("$PAGES_DIR/$language-agent.md").readText()

  // Its code is AgentSkillTest's to check
  val reference = File(WebsitePages.SKILL_DIR, "references/$language.md").readText()

  val both: List<String> = [page, reference]

  // The files GitHub shows that hold copies of the agent's code, its README among them
  val githubFiles: List<File> = ROOT_FILES + File("$language/README.md")

  // The demo's page, its README, and its tour, whose text is in quoted pieces, each as words with one space between
  val demo: List<String> by lazy {
    ["$PAGES_DIR/$language-demo.md", "demos/$language/README.md", "demos/$language/demo.sh"]
      .map { File(it).readText().replace(Regex("""["\\\s]+"""), " ") }
  }

  // What tells a user how to add the agent: the docs site's pages, the skill, and the files GitHub shows
  val files: List<File> by lazy { WebsitePages.pages + WebsitePages.skillFiles + githubFiles }

  // [asked] finds the language version a file asks for.
  fun shouldAskForVersion(
    asked: Regex,
    version: String,
  ) {
    val given = files.flatMap { file -> asked.findAll(file.readText()).map { file.path to it.groupValues[1] } }
    given.shouldNotBeEmpty()
    given.filterNot { (_, asks) -> asks == version }.shouldBeEmpty()
  }

  // CI builds the demo's program with the agent's version of the language, never its image, which is from [image] on
  // Docker Hub, so an image left behind fails only make up.
  fun shouldBuildDemoWith(
    image: String,
    version: String,
  ) {
    val from = Regex("""^FROM $image:(\d+\.\d+)""", RegexOption.MULTILINE)
    from.find(File("demos/$language/app/Dockerfile").readText())?.groupValues?.get(1) shouldBe version
  }

  fun shouldGiveVariables(read: List<String>) {
    WebsitePages.table(page, "Variable").keys shouldContainExactlyInAnyOrder read
    LISTED_VARIABLE.findAll(reference).map { it.groupValues[1] }.toList() shouldContainExactlyInAnyOrder read
  }

  fun shouldGiveLogLines() {
    both.forEach { doc ->
      doc shouldContain "$CONNECTED proxy="
      val failures = WebsitePages.table(doc, "The log line").keys
      failures.shouldNotBeEmpty()
      (failures + CONNECTED).filterNot { "\"$it\"" in code }.shouldBeEmpty()
    }
  }

  companion object {
    // The ones at the repository's root
    val ROOT_FILES: List<File> = ["README.md", "RELEASE_NOTES.md", "llms.txt"].map(::File)
    private const val PAGES_DIR = "website/prometheus-proxy/docs"
    private const val CONNECTED = "The agent is connected"
    private val LISTED_VARIABLE = Regex("^- `(PROMETHEUS_\\w+)`", RegexOption.MULTILINE)
  }
}

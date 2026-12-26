package io.prometheus.misc

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.string.shouldContain
import java.io.File

// The docs of the Go or the Rust agent, for GoAgentDocsTest and RustAgentDocsTest: its page on the docs site and the
// skill's reference on it, whose tables, variables, and log lines are laid out alike, and are what [code], the agent's
// own, has.
internal class AgentDocs(
  pagePath: String,
  referencePath: String,
  readme: String,
  private val code: String,
) {
  val page = File(pagePath).readText()

  // Its code is AgentSkillTest's to check
  val reference = File(WebsitePages.SKILL_DIR, referencePath).readText()

  val both: List<String> = [page, reference]

  // The files GitHub shows that hold copies of the agent's code, its README among them
  val githubFiles: List<File> = ROOT_FILES + File(readme)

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
    private const val CONNECTED = "The agent is connected"
    private val LISTED_VARIABLE = Regex("^- `(PROMETHEUS_\\w+)`", RegexOption.MULTILINE)
  }
}

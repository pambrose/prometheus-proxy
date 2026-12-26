package io.prometheus.misc

import java.io.File

// The docs site's pages, and the plugin's skill, llms.txt, and the Using a Coding Agent page's block for an app's
// AGENTS.md, which a user's coding agent reads as a reader reads the pages, for the specs that check the metric names,
// config keys, and defaults their prose gives; the links to the pages; and a Markdown file's code blocks, the snippets
// they show, and its tables.
internal object WebsitePages {
  private const val DOCS_DIR = "website/prometheus-proxy/docs"
  const val SKILL_DIR = "plugins/prometheus-proxy/skills/prometheus-proxy"

  // The snippet file of the block the Using a Coding Agent page gives for an app's AGENTS.md, and its section's name.
  const val CODING_AGENT_BLOCK = "src/test/kotlin/website/CodingAgent.txt"
  private const val CODING_AGENT_SECTION = "agents-md"

  // The file a coding agent without the skill reads first, which the site serves at /llms.txt.
  private const val LLMS_TXT = "llms.txt"

  // A link to a page of the docs site, by its path, perhaps to a section of it: https://prometheus-proxy.com/<path>/
  // or .../<path>/#<section>, the path empty for the home page. A link to a page's Markdown, .../<path>/index.md, gives
  // the path <path>/index.
  val SITE_LINK = Regex("""https://prometheus-proxy\.com/([a-z0-9/-]*)(?:#([A-Za-z0-9_-]+))?""")
  private val HEADING = Regex("""^#{2,6} (.+?)(?: \{ #([a-z0-9-]+) })?$""", RegexOption.MULTILINE)
  private val ELEMENT_ID = Regex("""\bid="([A-Za-z0-9_-]+)"""")
  private val PUNCTUATION = Regex("""[^a-z0-9 _-]""")

  // A fenced code block, indented when it sits in a tab or an admonition. Its fences would otherwise pair with the
  // inline code around them, and its contents are configs, commands, and snippets rather than prose.
  private val FENCED_BLOCK =
    Regex("""^[ \t]*```.*?^[ \t]*```""", [RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL])
  private val INLINE_CODE = Regex("""`([^`]+)`""")

  private const val FENCE = "```"
  private val OPENING_FENCE = Regex("""( *)```(\w*).*""")

  // Where a snippet's file is found, as zensical.toml's pymdownx.snippets base_path has it.
  private val SNIPPET_BASES: List<String> = ["src/test/kotlin/website", "src/test/java/website", "."]

  // The comment that names a code block's snippet: <!-- snippet: GettingStarted.txt:quick-start-agent -->
  private val SNIPPET_COMMENT = Regex("""<!-- snippet: (\S+:[a-z0-9-]+) -->""")
  private val SECTION_MARKER = Regex("""--8<-- \[(start|end):""")
  private val SEPARATOR_CELL = Regex(""":?-+:?""")
  private val SECTION_START = Regex("""--8<-- \[start:([a-z0-9-]+)]""")

  // A fenced code block of a Markdown file, with the snippet the comment on the line above it names, if any.
  class CodeBlock(
    val location: String,
    val language: String,
    val source: String?,
    val code: String,
  )

  // The Markdown file of each page
  val pages: List<File> by lazy {
    File(DOCS_DIR).walkTopDown().filter { it.isFile && it.extension == "md" }.sortedBy { it.path }.toList()
  }

  // Each page without its fenced code blocks, keyed by the page's path under the docs directory, then each of the
  // skill's files, llms.txt, and the coding agent block, keyed by its path in the repository.
  val prose: Map<String, String> by lazy {
    val root = File(DOCS_DIR)
    pages.associate { page -> page.relativeTo(root).invariantSeparatorsPath to withoutCode(page) } +
      skillFiles.associate { file -> file.invariantSeparatorsPath to withoutCode(file) } +
      (LLMS_TXT to withoutCode(File(LLMS_TXT))) + (CODING_AGENT_BLOCK to codingAgentBlock)
  }

  // The text of [file], a Markdown one, without its fenced code blocks.
  fun withoutCode(file: File) = file.readText().replace(FENCED_BLOCK, "")

  // The block the Using a Coding Agent page gives for an app's AGENTS.md, as the page includes it.
  val codingAgentBlock: String by lazy {
    val source = "$CODING_AGENT_BLOCK:$CODING_AGENT_SECTION"
    requireNotNull(snippet(source)) { "No snippet $source" }
  }

  // Each fenced code block in [file], at any indent, as a list item's is, its lines without the fence's indent: read
  // only unindented, a block in a list item went unchecked.
  fun codeBlocks(file: File): List<CodeBlock> {
    val lines = file.readLines()
    val blocks = mutableListOf<CodeBlock>()
    var index = 0
    while (index < lines.size) {
      val fence = OPENING_FENCE.matchEntire(lines[index])
      if (fence != null) {
        val (indent, language) = fence.destructured
        val end = (index + 1 until lines.size).firstOrNull { lines[it] == indent + FENCE } ?: lines.size
        val source = lines.getOrNull(index - 1)?.let { SNIPPET_COMMENT.matchEntire(it.trim())?.groupValues?.get(1) }
        val code = lines.subList(index + 1, end).joinToString("\n") { it.removePrefix(indent) }
        blocks += CodeBlock("${file.invariantSeparatorsPath}:${index + 1}", language, source, code)
        index = end
      }
      index++
    }
    return blocks
  }

  // The section a snippet names, file:section, as the docs site resolves it: the lines between its start and end
  // markers, less the indent they share, without the markers of the sections inside it. The file is found from the
  // snippet base paths, in order.
  fun snippet(source: String): String? {
    val path = source.substringBeforeLast(':')
    val section = source.substringAfterLast(':')
    val file = SNIPPET_BASES.map { File(it, path) }.firstOrNull { it.isFile } ?: return null
    val lines = file.readLines()
    val start = lines.indexOfFirst { "--8<-- [start:$section]" in it }
    val end = lines.indexOfFirst { "--8<-- [end:$section]" in it }
    if (start < 0 || end < start) return null
    return lines
      .subList(start + 1, end)
      .filterNot { SECTION_MARKER.containsMatchIn(it) }
      .joinToString("\n")
      .trimIndent()
  }

  // Each section marked in the files of [dir], as the docs show it
  fun sections(dir: String): List<String> =
    File(dir).listFiles { file -> file.isFile }!!.flatMap { file ->
      SECTION_START.findAll(file.readText()).map { snippet("${file.path}:${it.groupValues[1]}")!! }
    }

  // Each data row of the Markdown tables in [text], as its cells, with its table's header.
  fun tableRows(text: String): List<Pair<List<String>, List<String>>> {
    val rows = mutableListOf<Pair<List<String>, List<String>>>()
    var header: List<String>? = null
    for (line in text.lines()) {
      val cells = line.trim().removeSurrounding("|").split("|").map { it.trim() }
      val columns = header
      when {
        !line.startsWith("|") -> header = null
        columns == null -> header = cells
        cells.all { SEPARATOR_CELL.matches(it) } -> Unit
        else -> rows += cells to columns
      }
    }
    return rows
  }

  // The rows of the table in [text] whose first column is [column], by what each names there
  fun table(
    text: String,
    column: String,
  ): Map<String, List<String>> =
    tableRows(text)
      .filter { (_, header) -> header.first() == column }
      .associate { (cells, _) -> cells.first().removeSurrounding("`") to cells }

  // The skill's Markdown files: its SKILL.md and the references it reads as it needs them.
  val skillFiles: List<File> by lazy {
    File(SKILL_DIR).walkTopDown().filter { it.isFile && it.extension == "md" }.sortedBy { it.path }.toList()
  }

  // The inline code in each page's prose.
  val inlineCode: Map<String, List<String>> by lazy {
    prose.mapValues { (_, text) -> inlineCodeIn(text) }
  }

  // The inline code in [text], prose without its fenced code blocks.
  fun inlineCodeIn(text: String): List<String> = INLINE_CODE.findAll(text).map { it.groupValues[1] }.toList()

  // The Markdown file the site builds its page at [path] from, <path>.md or <path>/index.md, or none. The path of a
  // page's Markdown, <path>/index, is the page's.
  fun page(path: String): File? {
    val name = path.trim('/').removeSuffix("/index").let { if (it == "index") "" else it }
    return ["$name.md", "$name/index.md"]
      .map { File(DOCS_DIR, it.removePrefix("/")) }
      .firstOrNull { it.isFile }
  }

  // Whether a SITE_LINK match reaches a page the site has, and the section it names, if any.
  fun reaches(link: MatchResult): Boolean {
    val (path, anchor) = link.destructured
    val page = page(path)
    return page != null && (anchor.isEmpty() || anchor in anchors(page.readText()))
  }

  // The anchors in [text]: each heading's own, as { #name } gives it, or its slug, and each element's id.
  fun anchors(text: String): Set<String> =
    HEADING.findAll(text).map { it.groups[2]?.value ?: slug(it.groupValues[1]) }.toSet() +
      ELEMENT_ID.findAll(text).map { it.groupValues[1] }

  // A heading's anchor as GitHub and the docs site make one: lowercase, without punctuation, spaces as hyphens.
  fun slug(heading: String) = heading.trim().lowercase().replace(PUNCTUATION, "").replace(' ', '-')
}

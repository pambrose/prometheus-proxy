/*
 * Copyright © 2026 Paul Ambrose
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.prometheus.misc

import java.io.File

// The docs site's pages, and the plugin's skill and the Using a Coding Agent page's block for an app's AGENTS.md, which
// a user's coding agent reads as a reader reads the pages, for the specs that check the metric names, config keys, and
// defaults their prose gives; and the links to the pages.
internal object WebsitePages {
  private const val DOCS_DIR = "website/prometheus-proxy/docs"
  const val SKILL_DIR = "plugins/prometheus-proxy/skills/prometheus-proxy"

  // The snippet file of the block the Using a Coding Agent page gives for an app's AGENTS.md, and its section's name.
  const val CODING_AGENT_BLOCK = "src/test/kotlin/website/CodingAgent.txt"
  private const val CODING_AGENT_SECTION = "agents-md"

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

  // Each page without its fenced code blocks, keyed by the page's path under the docs directory, then each of the
  // skill's files and the coding agent block, keyed by its path in the repository.
  val prose: Map<String, String> by lazy {
    val root = File(DOCS_DIR)
    val pages =
      root
        .walkTopDown()
        .filter { it.isFile && it.extension == "md" }
        .sortedBy { it.path }
        .associate { page -> page.relativeTo(root).invariantSeparatorsPath to withoutCode(page) }
    pages + skillFiles.associate { file -> file.invariantSeparatorsPath to withoutCode(file) } +
      (CODING_AGENT_BLOCK to codingAgentBlock)
  }

  private fun withoutCode(file: File) = file.readText().replace(FENCED_BLOCK, "")

  // The block the Using a Coding Agent page gives for an app's AGENTS.md, as the page includes it: the lines of its
  // snippet section, without the section's markers.
  val codingAgentBlock: String by lazy {
    val lines = File(CODING_AGENT_BLOCK).readLines()
    val start = lines.indexOfFirst { "--8<-- [start:$CODING_AGENT_SECTION]" in it }
    val end = lines.indexOfFirst { "--8<-- [end:$CODING_AGENT_SECTION]" in it }
    require(start in 0..<end) { "No section $CODING_AGENT_SECTION in $CODING_AGENT_BLOCK" }
    lines.subList(start + 1, end).joinToString("\n")
  }

  // The skill's Markdown files: its SKILL.md and the references it reads as it needs them.
  val skillFiles: List<File> by lazy {
    File(SKILL_DIR).walkTopDown().filter { it.isFile && it.extension == "md" }.sortedBy { it.path }.toList()
  }

  // The inline code in each page's prose.
  val inlineCode: Map<String, List<String>> by lazy {
    prose.mapValues { (_, text) -> INLINE_CODE.findAll(text).map { it.groupValues[1] }.toList() }
  }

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

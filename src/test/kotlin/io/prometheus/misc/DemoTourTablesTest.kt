@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.io.File

// Each demo's README and its page on the docs site have a table of the demo's tour, a row for each part with what it
// shows and why that matters, which make up and make tour link to. The parts are the tour's TOUR_PARTS in demo.sh, so a
// part renamed, added, or dropped there fails here until both tables, and the README's Guided Tour, follow. The table
// reads as a table of contents for what follows it, so a page's row links only to a section below the table, and a
// README's to its part's section of its Guided Tour. The tour links each part to the same section of the page as the
// page's row does, the #<section> its TOUR_PARTS entry ends with. A demo's bin/screenshots.sh that announces a scene by
// the tour part it shows names that part as TOUR_PARTS does, so it follows a rename too.
class DemoTourTablesTest : StringSpec() {
  private class Row(
    val number: Int,
    val name: String,
    val anchor: String?,
  )

  // A part of a demo's tour: its title, and the section of the demo's page it links to, if any.
  private class Part(
    val name: String,
    val section: String?,
  )

  private class Demo(
    val dir: File,
  ) {
    val name: String get() = dir.name
    val script: String by lazy { File(dir, "demo.sh").readText() }

    // What its demo.sh can print: its own code and the code it sources from bin/demo-lib.sh, which every demo shares.
    val code: String by lazy { script + "\n" + File(DEMO_LIB).readText() }
    val readme: String by lazy { File(dir, "README.md").readText() }
    val page: File get() = File(SITE_DIR, "$name-demo.md")
    val screenshots: String by lazy { File(dir, "bin/screenshots.sh").takeIf { it.isFile }?.readText().orEmpty() }

    // The tour's parts, in order, without the minutes each entry starts with.
    val parts: List<Part> by lazy {
      val block = requireNotNull(TOUR_PARTS.find(script)) { "$name/demo.sh has no TOUR_PARTS" }.groupValues[1]
      TOUR_PART.findAll(block).map { Part(it.groupValues[1], it.groupValues[2].ifEmpty { null }) }.toList()
    }
  }

  private val demos by lazy {
    File(DEMOS_DIR)
      .listFiles { file -> File(file, "demo.sh").isFile }
      .orEmpty()
      .sortedBy { it.name }
      .map { Demo(it) }
  }

  init {
    "every demo with a demo.sh should have a tour" {
      demos.shouldNotBeEmpty()
      demos.forEach { demo -> withClue(demo.name) { demo.parts.shouldNotBeEmpty() } }
    }

    "each demo's README and website page should list its tour's parts, in order" {
      demos.forEach { demo ->
        ["README.md" to demo.readme, demo.page.name to demo.page.readText()].forEach { (doc, text) ->
          withClue("${demo.name}: $doc") {
            val rows = rows(text)
            rows.map { it.number } shouldContainExactly (1..demo.parts.size).toList()
            rows.map { it.name } shouldContainExactly demo.parts.map { it.name }
          }
        }
      }
    }

    // make tour prints a part's section after its title, so the reader finds the part's screenshots and its fuller
    // account on the page, and a part whose row links nowhere links nowhere in the tour either.
    "each part of a tour should link to the section its page's table links it to" {
      demos.forEach { demo ->
        withClue(demo.name) {
          demo.parts.map { it.section } shouldContainExactly rows(demo.page.readText()).map { it.anchor }
        }
      }
    }

    // The docs site's Demos page lists, for each feature, the demo parts that show it, each linking to the part's
    // section of its demo's page, or, for a part with none, to the page's What This Demo Shows table, so a part moved
    // to another section, or renumbered, fails here until the Demos page follows.
    "every part the Demos page links to should land where the part's tour links" {
      val byName = demos.associateBy { it.name }
      val links = DEMOS_PAGE_PART.findAll(File(SITE_DIR, DEMOS_PAGE).readText()).toList()
      links.shouldNotBeEmpty()

      links
        .filterNot { link ->
          val (number, name, anchor) = link.destructured
          val part = byName[name]?.parts?.getOrNull(number.toInt() - 1)
          val label = link.groupValues[4]
          part != null && anchor == (part.section ?: "what-this-demo-shows") && label.endsWith(", part $number")
        }.map { "$DEMOS_PAGE: ${it.value}" } shouldBe []
    }

    // The home page and Getting Started count the demos beside the Basics Demo, and the apps among them that embed the
    // agent: the demos that build an image of their app, where the rest run a script as the services their agents
    // scrape. The Demos page counts them all. The Go and Rust demos were added with the first two still at six more,
    // three of them apps.
    "every page that counts the demos should count the ones there are" {
      val apps = demos.count { File(it.dir, "app/Dockerfile").isFile }
      ["index.md", "getting-started.md"].forEach { page ->
        withClue(page) {
          MORE_DEMOS.find(File(SITE_DIR, page).readText())?.destructured?.toList() shouldBe
            [NUMBERS[demos.size - 1], NUMBERS[apps]]
        }
      }
      withClue(DEMOS_PAGE) {
        ALL_DEMOS.find(File(SITE_DIR, DEMOS_PAGE).readText())?.groupValues?.get(1)?.lowercase() shouldBe
          NUMBERS[demos.size]
      }
    }

    // The section is the part's: its heading is the part's name, title-cased, so a part renamed in TOUR_PARTS and both
    // tables fails here until its README section follows, as does a row linked to another part's section.
    "each part in a README's table should link to the part's section of its Guided Tour" {
      demos.forEach { demo ->
        rows(demo.readme).forEach { row ->
          withClue("${demo.name}: part ${row.number}") {
            val heading = Regex("""^### ${row.number}\. (.+)$""", RegexOption.MULTILINE).find(demo.readme)
            heading shouldNotBe null
            val title = heading!!.groupValues[1]
            title.lowercase() shouldBe row.name.lowercase()
            row.anchor shouldBe WebsitePages.slug("${row.number}. $title")
          }
        }
      }
    }

    "each part in a website page's table should link to a section below the table, if it links" {
      demos.forEach { demo ->
        val text = demo.page.readText()
        val below = WebsitePages.anchors(text.substring(text.indexOf(TABLE_HEADING).coerceAtLeast(0)))
        withClue(demo.page.name) {
          rows(text).mapNotNull { it.anchor }.filterNot { it in below }.shouldBeEmpty()
        }
      }
    }

    // The network, nginx, and Kubernetes scripts announce a scene with step "Part <n>: <name>", the tour's own part
    // number and name, on one line; the other demos' scenes don't follow the tour's parts, and name none.
    "each tour part a demo's screenshots script names should be that part of its tour, by its name" {
      val steps = demos.flatMap { demo -> PART_STEP.findAll(demo.screenshots).map { demo to it }.toList() }
      steps.shouldNotBeEmpty()

      steps
        .filterNot { (demo, step) ->
          val (number, rest) = step.destructured
          rest == "${demo.parts.getOrNull(number.toInt() - 1)?.name}\""
        }.map { (demo, step) -> "${demo.name}/bin/screenshots.sh: ${step.value.trim()}" } shouldBe []
    }

    "each demo's PAGE_URL should be its website page, which make up and make tour link to" {
      demos.forEach { demo ->
        withClue(demo.name) {
          PAGE_URL.find(demo.script)?.groupValues?.get(1) shouldBe "${demo.name}-demo"
          demo.page.isFile.shouldBeTrue()
        }
      }
    }

    // A Markdown file isn't readable without a viewer, so a demo points its reader only to its page on the site:
    // make up and the tour printed the README's path beside it. A comment, for whoever edits the script, may name one.
    "each demo should point to its website page, never to a Markdown file" {
      demos.forEach { demo ->
        withClue(demo.name) {
          demo.code
            .lines()
            .filterNot { it.trimStart().startsWith("#") }
            .filter { MARKDOWN_FILE.containsMatchIn(it) }
            .shouldBeEmpty()
        }
      }
    }

    // demo.sh prints links to sections of its page, ${PAGE_URL}#running-it among them, and a section renamed on the
    // page leaves the link landing at the page's top.
    "every section of its page a demo.sh links to should be one the page has" {
      val links = demos.flatMap { demo -> PAGE_ANCHOR.findAll(demo.code).map { demo to it.groupValues[1] } }
      links.map { (_, anchor) -> anchor } shouldContain "what-this-demo-shows"

      links
        .filterNot { (demo, anchor) -> anchor in WebsitePages.anchors(demo.page.readText()) }
        .map { (demo, anchor) -> "${demo.name}/demo.sh: #$anchor" } shouldBe []
    }

    // A demo.sh prints links to other pages of the docs site too, a page that covers a setting in full, or another
    // demo's, and a page moved or a section renamed leaves such a link landing nowhere, or at its page's top.
    "every page of the docs site a demo.sh links to should be one the site has, with the section it names" {
      val links = demos.flatMap { demo -> WebsitePages.SITE_LINK.findAll(demo.code).map { demo to it }.toList() }
      links.shouldNotBeEmpty()

      links
        .filterNot { (_, link) -> WebsitePages.reaches(link) }
        .map { (demo, link) -> "${demo.name}/demo.sh: ${link.value}" } shouldBe []
    }
  }

  // The rows of the page's What This Demo Shows table, or none.
  private fun rows(text: String): List<Row> {
    val start = text.indexOf(TABLE_HEADING)
    if (start < 0) return []
    val end = text.indexOf("\n## ", start + 1).takeIf { it >= 0 } ?: text.length
    return ROW
      .findAll(text.substring(start, end))
      .map { match ->
        val groups = match.groupValues
        Row(
          number = groups[1].toInt(),
          name = groups[2].ifEmpty { groups[4] },
          anchor = groups[3].ifEmpty { null },
        )
      }.toList()
  }

  companion object {
    private const val DEMOS_DIR = "demos"
    private const val DEMO_LIB = "bin/demo-lib.sh"
    private const val SITE_DIR = "website/prometheus-proxy/docs"
    private const val TABLE_HEADING = "\n## What This Demo Shows\n"
    private const val DEMOS_PAGE = "demos/index.md"
    private val TOUR_PARTS =
      Regex("""^TOUR_PARTS=\(\n(.*?)\n\)""", [RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL])

    // A TOUR_PARTS entry: "<minutes> <title>", perhaps followed by " #<section>", the section of the page it links to.
    private val TOUR_PART = Regex("""^\s+"\d+ (.+?)(?: #([a-z0-9-]+))?"$""", RegexOption.MULTILINE)

    // A screenshots step that names a tour part, with the rest of its line after the part's number: the part's name and
    // the closing quote, so a name continued on the next line doesn't match the part's.
    private val PART_STEP = Regex("""^\s*step "Part (\d+): (.*)$""", RegexOption.MULTILINE)
    private val MARKDOWN_FILE = Regex("""\.md\b""")
    private val PAGE_URL = Regex("""^PAGE_URL="https://prometheus-proxy\.com/([a-z-]+)/"$""", RegexOption.MULTILINE)

    // A link to a section of the demo's page: ${PAGE_URL}#running-it, or $PAGE_URL#running-it
    private val PAGE_ANCHOR = Regex("""\$\{?PAGE_URL}?#([A-Za-z0-9_-]+)""")

    // A link on the Demos page to a part of a demo's tour, [<n>](../<demo>-demo.md#<section>), with its aria-label
    private val DEMOS_PAGE_PART =
      Regex("""\[(\d+)]\(\.\./([a-z-]+)-demo\.md#([a-z0-9-]+)\)\{ \.pp-part aria-label="([^"]+)" }""")
    private val ROW = Regex("""^\| (\d+)\. (?:\[(.+?)]\(#([^)]+)\)|([^|\[]+?)) \|""", RegexOption.MULTILINE)

    // The Demos page's count of the demos, and another page's of those beside the Basics Demo and the apps among them
    private val ALL_DEMOS = Regex("""^(\w+) self-contained demos """, RegexOption.MULTILINE)
    private val MORE_DEMOS = Regex("""the Demos page lists (\w+) more:[^.]*? and (\w+) apps that embed\s+the""")
    private val NUMBERS =
      ["zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve"]
  }
}

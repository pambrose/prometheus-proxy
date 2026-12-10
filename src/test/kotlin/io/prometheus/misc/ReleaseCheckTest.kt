@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldNotBeZero
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotContain
import io.prometheus.misc.MakeRecipes.recipe
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory

// The parts of make release-check that read the checkout, run as make runs them (November 23 #25, #61, #62): the
// bumped files' stale-version check, the changelogs' release date, and the demos' NEEDS_RELEASE_AFTER; the notes make
// github-release gives the GitHub release; the bumped files the release docs list, against the check's (#70); and how
// a release is signed and what it publishes to be verified by (December 4 audit, #8 and #9).
class ReleaseCheckTest : StringSpec() {
  private class MakeResult(
    val exitCode: Int,
    val output: String,
    val errors: String,
  )

  private class CheckedInputs(
    val files: Set<String>,
    val trees: Set<String>,
  )

  // A release whose sections both changelogs date the same day: the newest one below the top, which is released.
  private class Release(
    val version: String,
    val date: String,
    val previous: String,
  )

  // The version the bumped files give, which the docs site gives too: gradle.properties can hold a -SNAPSHOT.
  private val siteVersion by lazy { make("site-version").also { it.exitCode shouldBe 0 }.output }

  private val releaseVersionFiles by lazy { makeVariable("RELEASE_VERSION_FILES").split(Regex("""\s+""")) }

  // What checkedFiles() in build.gradle.kts makes inputs of unitTest, which runs these specs: the files it names, and
  // the directories it takes whole with fileTree.
  private val checkedInputs by lazy {
    val script = File(BUILD_SCRIPT).readText()
    require(CHECKED_FILES in script) { "no checkedFiles() in $BUILD_SCRIPT" }
    val list = script.substringAfter(CHECKED_FILES).substringBefore("\n  )\n")
    CheckedInputs(
      files = CHECKED_FILE.findAll(list).map { it.groupValues[1] }.toSet(),
      trees = CHECKED_TREE.findAll(list).map { it.groupValues[1] }.toSet(),
    )
  }

  private val released by lazy {
    val sections = CHANGELOG_SECTION.findAll(File(CHANGELOG).readText()).map { it.groupValues }.toList()
    val notes = File(RELEASE_NOTES).readText()
    val index =
      (1 until sections.size - 1).first { i ->
        val (_, version, date) = sections[i]
        "## $version\n\n_Released ${date}_" in notes
      }
    Release(version = sections[index][1], date = sections[index][2], previous = sections[index + 1][1])
  }

  init {
    // Given the version as the previous one, the check pretends a bump changed nothing, so it has to name every line
    // a bump changes. A mention it misses is one a bump can skip and still pass.
    "the stale-version check should name every line of the bumped files that gives the version, but its history" {
      val version = siteVersion
      val result = make("_check-version-files", "VERSION=$version", "PREVIOUS_RELEASE=$version")
      result.exitCode.shouldNotBeZero()

      val named = STALE_LINE.findAll(result.errors).map { it.groupValues[1] }.toSet()
      named.shouldNotBeEmpty()
      val token = Regex("""(^|[^0-9.])${Regex.escape(version)}([^0-9]|$)""")
      val history = historyPatterns(version)
      val missed =
        releaseVersionFiles.flatMap { path ->
          File(path)
            .readLines()
            .withIndex()
            .filter { (_, line) -> token.containsMatchIn(line) && history.none { it.containsMatchIn(line) } }
            .map { (i, line) -> "$path:${i + 1}" to line }
        }.filterNot { (location, _) -> location in named }
          .map { (location, line) -> "$location: $line" }
      withClue("lines a bump could leave at the previous release and pass release-check") { missed.shouldBeEmpty() }
    }

    "the stale-version check should name the Quick Start's JAR release page and download links" {
      val version = siteVersion
      val result = make("_check-version-files", "VERSION=$version", "PREVIOUS_RELEASE=$version")
      val jarLines =
        File(GETTING_STARTED)
          .readLines()
          .withIndex()
          .filter { (_, line) -> "/releases/tag/$version" in line || "/releases/download/$version" in line }
          .map { (i, _) -> "$GETTING_STARTED:${i + 1}" }
      jarLines.size shouldBe 2
      STALE_LINE.findAll(result.errors).map { it.groupValues[1] }.toList() shouldContainAll jarLines
    }

    // The security guide gives users the fingerprint to check Maven Central's signatures and the GitHub release's
    // SHA256SUMS.asc by, the key the release targets sign with.
    "the security guide should give the fingerprint of the key a release is signed with" {
      val fingerprint = makeVariable("RELEASE_KEY_FINGERPRINT")
      fingerprint shouldMatch Regex("[0-9A-F]{40}")
      val guide = File(SECURITY_GUIDE).readText()
      guide shouldContain "fingerprint is `$fingerprint`"
      guide shouldContain "--recv-keys $fingerprint"
    }

    // The Quick Start, where the JARs are downloaded, shows the security guide's check of them, so the two stay alike.
    "the Quick Start should check the JARs it downloads as the security guide does" {
      val check =
        File(SECURITY_GUIDE)
          .readText()
          .substringAfter("To check what you downloaded from a release")
          .substringAfter("```bash\n")
          .substringBefore("```")
          .lines()
          .filter { it.isNotBlank() }
      check shouldContain "gpg --verify SHA256SUMS.asc SHA256SUMS"
      val quickStart = File(GETTING_STARTED).readLines().map { it.trim() }
      quickStart.windowed(check.size).any { it == check }.shouldBeTrue()
    }

    // gpg signs, through bin/release-gpg.sh, with the passphrase gpg-agent holds, so the Gradle build that publishes,
    // and the third-party plugins in it, are given only the key's fingerprint. The build runs without a daemon, so the
    // Maven Central credentials it's given leave with it.
    "a release should be signed by gpg, never giving the build the key or its passphrase" {
      val makefile = File(MAKEFILE).readText()
      makefile shouldNotContain "export-secret-keys"
      makefile shouldNotContain IN_MEMORY_KEY
      val signing = makeVariable("GPG_SIGNING")
      signing shouldContain "-PsignAllPublications=true"
      signing shouldContain "-Psigning.gnupg.keyName=${makeVariable("RELEASE_KEY_FINGERPRINT")}"
      signing shouldContain Regex("""-Psigning\.gnupg\.executable="[^"]*/bin/release-gpg\.sh"""")
      ["publish-maven-central", "publish-snapshot"].forEach { target ->
        withClue(target) { recipe(makefile, target) shouldContain "--no-daemon $(GPG_SIGNING)" }
      }
      File(BUILD_SCRIPT).readText() shouldContain GPG_EVERYWHERE
      PUBLISHING_SCRIPTS.forEach { path -> withClue(path) { File(path).readText() shouldNotContain IN_MEMORY_KEY } }
    }

    // Nothing stores the release key's passphrase, as the keychain once did: every target that signs runs
    // _unlock-gpg first, which asks for it in the terminal, so gpg-agent holds it for the Gradle build, which has no
    // terminal to ask on. Without a terminal, it refuses rather than waiting for an answer that can't come.
    "a release should ask for the signing key's passphrase, storing it nowhere" {
      val makefile = File(MAKEFILE).readText()
      [makefile, File(RELEASE_GPG).readText()].forEach { text ->
        text shouldNotContain "gradle-signing-password"
        text shouldNotContain "--passphrase"
        text shouldNotContain "--pinentry-mode"
      }
      ["publish-maven-central", "publish-snapshot", "release-sums"].forEach { target ->
        withClue(target) { makefile shouldContain Regex("""(?m)^$target: [^#\n]*\b_unlock-gpg\b""") }
      }
      make("-o", "_check-gpg-env", "_unlock-gpg").apply {
        exitCode.shouldNotBeZero()
        errors shouldContain "signing asks for the release key's passphrase in a terminal"
      }
    }

    // What the security guide's Verifying a Release section checks: each image's SBOM and provenance, which its digest
    // covers, and the GitHub release's IMAGE_DIGESTS, its SHA256SUMS, of the JARs and IMAGE_DIGESTS, and its signature,
    // which github-release checks on a release published already.
    "a release should publish its images' attestations and its signed SHA256SUMS" {
      val makefile = File(MAKEFILE).readText()
      makeVariable("IMAGE_ATTESTATIONS") shouldBe "--sbom=true --provenance=mode=max"
      val builds = recipe(makefile, "docker-push").lines().filter { "docker buildx build" in it }
      builds shouldHaveSize 2
      builds.filterNot { "$(IMAGE_ATTESTATIONS)" in it }.shouldBeEmpty()

      makefile shouldContain Regex("""(?m)^github-release: [^#\n]*\brelease-sums\b""")
      val release = recipe(makefile, "github-release")
      release shouldContain RELEASE_FILES
      release shouldContain SIGNED_UPLOAD
      release shouldContain "$(call release_signature_ok,"
      val sums = recipe(makefile, "release-sums")
      sums shouldContain "> $(RELEASE_IMAGES).tmp"
      sums shouldContain "bin/release-gpg.sh --local-user $(RELEASE_KEY_FINGERPRINT)"
    }

    "the stale-version check should pass a tree bumped to the version" {
      make("_check-version-files", "VERSION=$siteVersion").exitCode shouldBe 0
    }

    "the changelog check should pass only on the day both changelogs give the release" {
      val release = released
      make("_check-changelogs", "VERSION=${release.version}", "RELEASE_DATE=${release.date}").exitCode shouldBe 0

      make("_check-changelogs", "VERSION=${release.version}", "RELEASE_DATE=2000-01-01").apply {
        exitCode.shouldNotBeZero()
        errors shouldContain "CHANGELOG.md dates ${release.version} ${release.date}, not 2000-01-01"
      }
      make("_check-changelogs", "VERSION=0.0.1", "RELEASE_DATE=${release.date}").apply {
        exitCode.shouldNotBeZero()
        errors shouldContain "no dated '## [0.0.1] - YYYY-MM-DD' section"
      }
    }

    "the changelog check should fail when the release notes give another day than the changelog" {
      val release = released
      withCopies(CHANGELOG, RELEASE_NOTES) { dir ->
        val notes = File(dir, RELEASE_NOTES)
        notes.writeText(notes.readText().replace("_Released ${release.date}_", "_Released 2000-01-01_"))
        make("_check-changelogs", "VERSION=${release.version}", "RELEASE_DATE=${release.date}", dir = dir).apply {
          exitCode.shouldNotBeZero()
          errors shouldContain "RELEASE_NOTES.md dates ${release.version} 2000-01-01, not ${release.date}"
        }
      }
    }

    "the demos check should refuse a release at or below a demo's NEEDS_RELEASE_AFTER" {
      val values =
        demoScripts().associate { script ->
          val value = NEEDS_RELEASE_AFTER.find(script.readText())
          requireNotNull(value) { "no NEEDS_RELEASE_AFTER in $script" }
          script.path to value.groupValues[1]
        }
      values.keys.shouldNotBeEmpty()
      val highest = values.values.maxWith(compareBy { version(it) })

      make("_check-demos-pull-release", "VERSION=99.0.0").exitCode shouldBe 0
      make("_check-demos-pull-release", "VERSION=$highest").apply {
        exitCode.shouldNotBeZero()
        values.filterValues { it == highest }.keys.forEach { script ->
          errors shouldContain "$script: NEEDS_RELEASE_AFTER=$highest"
        }
      }
    }

    // A value it can't read once passed unchecked.
    "the demos check should refuse a demo whose NEEDS_RELEASE_AFTER it can't read" {
      val scripts = demoScripts().map { it.path }
      ["readonly NEEDS_RELEASE_AFTER=4.6.0", "NEEDS_RELEASE_AFTER=next", ""].forEach { assignment ->
        withCopies(*scripts.toTypedArray()) { dir ->
          val edited = File(dir, scripts.first())
          edited.writeText(edited.readText().replace(NEEDS_RELEASE_AFTER, assignment))
          make("_check-demos-pull-release", "VERSION=99.0.0", dir = dir).apply {
            withClue(assignment) {
              exitCode.shouldNotBeZero()
              errors shouldContain "${scripts.first()}: no NEEDS_RELEASE_AFTER=x.y.z line"
            }
          }
        }
      }
    }

    // Step 2 of docs/RELEASE.md and the publishing-release skill list the files a bump edits, for whoever bumps the
    // version, and RELEASE_VERSION_FILES lists them for release-check. #546 took the home page, which names no version
    // now, out of the first and the last but not the skill, which sent the next bump to look for one there. The
    // website's pages are compared, which each list names in its own way: step 2 by a page's name, the skill in braces.
    "step 2 of docs/RELEASE.md and the publishing-release skill should name the pages RELEASE_VERSION_FILES lists" {
      val listed = releaseVersionFiles.filter { it.startsWith(WEBSITE_DOCS) }.toSortedSet()
      listed.shouldNotBeEmpty()

      val step = listedSection(RELEASE_GUIDE, RELEASE_STEP)
      val stepPages =
        BACKTICKED
          .findAll(step)
          .map { it.groupValues[1] }
          .mapNotNull { name ->
            when {
              name.startsWith(WEBSITE_DOCS) -> name
              '/' !in name && name.endsWith(".md") && File(WEBSITE_DOCS, name).isFile -> "$WEBSITE_DOCS$name"
              else -> null
            }
          }.toSortedSet()
      withClue("the website pages step 2 of $RELEASE_GUIDE names") { stepPages shouldBe listed }

      val bump = listedSection(SKILL, SKILL_BUMP)
      val skillPages =
        BACKTICKED
          .findAll(bump)
          .map { it.groupValues[1] }
          .filter { it.startsWith(WEBSITE_DOCS) }
          .flatMap { expandBraces(it) }
          .toSortedSet()
      withClue("the website pages $SKILL names") { skillPages shouldBe listed }
    }

    // Gradle reruns unitTest when one of its inputs changes, not when a file its specs open does, so a file these
    // specs read that isn't one let an edit to it pass on the run before's result, up to date or from the build
    // cache: the charts' Chart.yaml files and the publishing-release skill, which release-check reads too.
    "every file the release checks read should be an input of unitTest, so an edit to one reruns them" {
      val inputs = checkedInputs
      inputs.files shouldContainAll [MAKEFILE, CHANGELOG]
      inputs.trees shouldContainAll ["docs", "demos"]

      val read =
        releaseVersionFiles + demoScripts().map { it.path } +
          listOf(MAKEFILE, CHANGELOG, RELEASE_NOTES, GRADLE_PROPERTIES, RELEASE_GUIDE, SKILL)
      read
        .distinct()
        .filterNot { path -> path in inputs.files || inputs.trees.any { path.startsWith("$it/") } }
        .shouldBeEmpty()
    }

    // GitHub shows a release's line breaks as written, so a paragraph or list item wrapped over lines would show
    // broken there.
    "the GitHub release notes should be the release notes' section, unwrapped, then the full changelog's link" {
      val release = released
      val result = make("github-release-notes", "VERSION=${release.version}")
      result.exitCode shouldBe 0

      val lines = result.output.lines()
      val section = releaseNotesSection(release.version)
      lines.filter { it.startsWith("- ") }.size shouldBe section.count { it.startsWith("- ") }
      lines.filter { it.startsWith("## ") } shouldBe section.filter { it.startsWith("### ") }.map { it.drop(1) }
      lines.filter { it.startsWith(" ") && !it.startsWith("  - ") }.shouldBeEmpty()
      result.output shouldNotContain "_Released"
      lines.last() shouldBe
        "**Full Changelog**: https://github.com/pambrose/prometheus-proxy/compare/${release.previous}...${release.version}"
    }
  }

  // The mentions of a version step 2 of docs/RELEASE.md leaves alone: release annotations, such as the README's New
  // Features summary, which each release rewrites.
  private fun historyPatterns(version: String): List<Regex> {
    val v = Regex.escape(version)
    return [Regex("""Since $v\b"""), Regex("""\($v\)"""), Regex("""Version $v adds""")]
  }

  // The list of bumped files in the release doc at path: from the line that starts it to the paragraph that says
  // RELEASE_VERSION_FILES lists them too.
  private fun listedSection(
    path: String,
    start: String,
  ): String {
    val text = File(path).readText()
    text shouldContain start
    text shouldContain VERSION_FILES_NOTE
    return text.substringAfter(start).substringBefore(VERSION_FILES_NOTE)
  }

  // A path with a {a,b} group, as the skill writes several files in one, as each file.
  private fun expandBraces(path: String): List<String> {
    val group = BRACES.find(path) ?: return [path]
    val (prefix, alternatives, suffix) = group.destructured
    return alternatives.split(',').flatMap { expandBraces(prefix + it + suffix) }
  }

  // RELEASE_NOTES.md's lines for a version, from its heading to the next release's.
  private fun releaseNotesSection(version: String): List<String> =
    File(RELEASE_NOTES)
      .readLines()
      .dropWhile { it != "## $version" }
      .drop(1)
      .takeWhile { !it.startsWith("## ") && it != "---" }

  private fun demoScripts(): List<File> =
    File(DEMOS_DIR)
      .listFiles { file -> File(file, "demo.sh").isFile }
      .orEmpty()
      .sortedBy { it.name }
      .map { File(DEMOS_DIR, "${it.name}/demo.sh") }

  private fun version(text: String) = text.split('.').fold(0L) { acc, part -> acc * VERSION_RADIX + part.toLong() }

  // Copies the files into a temporary directory, as the repository has them, and runs the block with it.
  private fun withCopies(
    vararg paths: String,
    block: (File) -> Unit,
  ) {
    val dir = createTempDirectory("release-check").toFile()
    try {
      (paths.toList() + GRADLE_PROPERTIES).forEach { path -> File(path).copyTo(File(dir, path)) }
      block(dir)
    } finally {
      dir.deleteRecursively()
    }
  }

  // A Makefile variable's value, as make expands it.
  private fun makeVariable(name: String): String {
    val result = make("-p", "-n", "_require-version")
    return requireNotNull(Regex("""(?m)^$name := (.*)$""").find(result.output)) { "no $name in the Makefile" }
      .groupValues[1]
      .trim()
  }

  // Runs the project's Makefile from dir, with a parent make's flags left out, since the build can run under one (make
  // ci-build).
  private fun make(
    vararg args: String,
    dir: File? = null,
  ): MakeResult {
    val makefile = File(MAKEFILE).absolutePath
    val process =
      ProcessBuilder(["make", "-s", "--no-print-directory", "-f", makefile] + args)
        .apply {
          dir?.let { directory(it) }
          environment().keys.removeAll(["MAKEFLAGS", "MAKELEVEL", "MFLAGS"])
        }.start()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    val errors = process.errorStream.bufferedReader().use { it.readText() }
    process.waitFor(MAKE_TIMEOUT_SECS, TimeUnit.SECONDS).shouldBeTrue()
    return MakeResult(process.exitValue(), output.trim(), errors)
  }

  companion object {
    private const val MAKEFILE = "Makefile"
    private const val BUILD_SCRIPT = "build.gradle.kts"
    private const val RELEASE_GPG = "bin/release-gpg.sh"
    private const val CHANGELOG = "CHANGELOG.md"
    private const val RELEASE_NOTES = "RELEASE_NOTES.md"
    private const val GRADLE_PROPERTIES = "gradle.properties"
    private const val GETTING_STARTED = "website/prometheus-proxy/docs/getting-started.md"
    private const val SECURITY_GUIDE = "website/prometheus-proxy/docs/security/index.md"
    private const val IN_MEMORY_KEY = "signingInMemoryKey"
    private val PUBLISHING_SCRIPTS =
      ["build.gradle.kts", "spring-boot-starter/build.gradle.kts", "ktor-plugin/build.gradle.kts"]

    // The root build script's signing of every project with gpg, and the files github-release uploads to the GitHub
    // release's draft, the signature with them (GithubReleaseTest runs it).
    private val GPG_EVERYWHERE = Regex("""allprojects \{[^\n]*\buseGpgCmd\(\)""")
    private const val RELEASE_FILES = "files=\"$(GITHUB_RELEASE_ASSETS) $(RELEASE_IMAGES) $(RELEASE_SUMS)\""
    private const val SIGNED_UPLOAD = "\$\$files $(RELEASE_SUMS_SIGNATURE)"
    private const val RELEASE_GUIDE = "docs/RELEASE.md"
    private const val SKILL = ".claude/skills/publishing-release/SKILL.md"
    private const val WEBSITE_DOCS = "website/prometheus-proxy/docs/"
    private const val RELEASE_STEP = "\n2) Update "
    private const val SKILL_BUMP = "\n## Bumping the version\n"
    private const val VERSION_FILES_NOTE = "`RELEASE_VERSION_FILES` in the `Makefile`"
    private const val DEMOS_DIR = "demos"
    private const val MAKE_TIMEOUT_SECS = 60L
    private const val VERSION_RADIX = 1000L
    private val CHANGELOG_SECTION = Regex("""(?m)^## \[([0-9]+\.[0-9]+\.[0-9]+)] - ([0-9]{4}-[0-9]{2}-[0-9]{2})$""")
    private val STALE_LINE = Regex("""(?m)^ {2}([^:\s]+:[0-9]+):""")
    private val NEEDS_RELEASE_AFTER = Regex("""(?m)^NEEDS_RELEASE_AFTER=([0-9.]+)$""")
    private val BACKTICKED = Regex("""`([^`\s]+)`""")
    private val BRACES = Regex("""^([^{]*)\{([^}]*)}(.*)$""")

    // checkedFiles()'s list in build.gradle.kts, a file it names on a line of its own, and a directory it takes whole.
    private const val CHECKED_FILES = "fun Project.checkedFiles(): FileCollection =\n  files(\n"
    private val CHECKED_FILE = Regex("""(?m)^\s+"([^"]+)",$""")
    private val CHECKED_TREE = Regex("""fileTree\("([^"]+)"\)""")
  }
}

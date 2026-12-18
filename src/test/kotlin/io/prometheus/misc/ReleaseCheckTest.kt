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
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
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
// github-release gives the GitHub release; the bumped files the release docs list, against the check's (#70), and the
// files off it that give the release (December 16 tests review, #56); and how a release is signed and what it
// publishes to be verified by (December 4 audit, #8 and #9).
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

    // A release signs as the maintainer's other projects do: make exports the key, which has gpg ask for its
    // passphrase in the terminal, and gives it to Gradle in memory with its passphrase from the keychain. Every
    // published project signs only when given the key, so a local publish is unsigned. The build runs without a
    // daemon, so the key and the Maven Central credentials it's given leave with it.
    "a release should sign with the key make exports, as the maintainer's other projects do" {
      val makefile = File(MAKEFILE).readText()
      makefile shouldContain IN_MEMORY_EXPORT
      makefile shouldContain KEYCHAIN_PASSPHRASE
      ["publish-maven-central", "publish-snapshot"].forEach { target ->
        withClue(target) {
          makefile shouldContain Regex("""(?m)^$target: [^#\n]*\b_check-gpg-env\b""")
          recipe(makefile, target) shouldContain "\t$(GPG_ENV) $(MAVEN_CENTRAL_ENV) $(GRADLE) --no-daemon "
        }
      }
      PUBLISHING_SCRIPTS.forEach { path ->
        withClue(path) { File(path).readText() shouldContain SIGNED_WITH_KEY }
      }
    }

    // The key GPG_SIGNING_KEY_ID names signs what goes to Maven Central, so _check-gpg-env passes it only when it names
    // the release key and no other, by its primary key's fingerprint, never a subkey's.
    "the GPG check should pass only a signing key ID that names the release key" {
      val release = makeVariable("RELEASE_KEY_FINGERPRINT")
      checkGpgEnv(release.takeLast(16), release).exitCode shouldBe 0

      val other = checkGpgEnv(OTHER_KEY.takeLast(16), OTHER_KEY)
      other.exitCode.shouldNotBeZero()
      other.errors shouldContain "names $OTHER_KEY, not the release key, $release,"

      val both = checkGpgEnv("Release Key", release, OTHER_KEY)
      both.exitCode.shouldNotBeZero()
      both.errors shouldContain "names $release $OTHER_KEY, not the release key"

      val none = checkGpgEnv(OTHER_KEY.takeLast(16))
      none.exitCode.shouldNotBeZero()
      none.errors shouldContain "no GPG secret key found for GPG_SIGNING_KEY_ID=${OTHER_KEY.takeLast(16)}"

      checkGpgEnv("", release).errors shouldContain "GPG_SIGNING_KEY_ID is not set"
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
      sums shouldContain "gpg --local-user $(RELEASE_KEY_FINGERPRINT)"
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
    // now, out of the first and the last but not the skill, which sent the next bump to look for one there. Every
    // entry is compared, each list naming a file in its own way: step 2 by its path, or its name in the directory the
    // list names it in, the skill in braces too.
    "step 2 of docs/RELEASE.md and the publishing-release skill should name the files RELEASE_VERSION_FILES lists" {
      val listed = releaseVersionFiles.toSortedSet()
      listed.size shouldBeGreaterThan 30

      withClue("the files step 2 of $RELEASE_GUIDE names") { namedFiles(RELEASE_GUIDE, RELEASE_STEP) shouldBe listed }
      withClue("the files $SKILL names") { namedFiles(SKILL, SKILL_BUMP) shouldBe listed }
    }

    // A file a bump doesn't edit that gives the release's version where a bump changes it, as an image tag, a Maven
    // coordinate, a git clone's --branch, or a release's link, which _check-version-files finds, still gives it after
    // the next release: a new demo README, plugin reference, or compose file. So every file that does, but the
    // history the release docs keep, is on RELEASE_VERSION_FILES. A file git ignores isn't read; one not yet added is.
    "every file that gives the release's version where a bump changes it should be on RELEASE_VERSION_FILES" {
      val version = siteVersion
      val unlisted = filesNaming(version).filterNot { it in releaseVersionFiles || isHistory(it) }

      if (unlisted.isNotEmpty()) {
        val files = unlisted.joinToString(" ")
        val result =
          make("_check-version-files", "VERSION=$version", "PREVIOUS_RELEASE=$version", "RELEASE_VERSION_FILES=$files")
        withClue("lines of files off RELEASE_VERSION_FILES a bump would leave at $version\n${result.errors}") {
          STALE_LINE.findAll(result.errors).map { it.groupValues[1] }.toList().shouldBeEmpty()
          result.exitCode shouldBe 0
        }
      }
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

  // The files a release doc's list of bumped files names, the doc itself among them, which step 2 names as "this step"
  // and the skill as "this line": each backticked file, a {a,b} group as each of its files, found from the
  // repository's root or the first directory the lists name files in that has it; but those it names without listing
  // them for release-check.
  private fun namedFiles(
    path: String,
    start: String,
  ) = (
    BACKTICKED
      .findAll(listedSection(path, start))
      .map { it.groupValues[1] }
      .flatMap { expandBraces(it) }
      .filter { FILE_NAME.matches(it) }
      .map { name ->
        NAMING_DIRS.map { if (it.isEmpty()) name else "$it/$name" }.firstOrNull { File(it).isFile } ?: "$name?"
      }.filterNot { it in NAMED_NOT_LISTED } + path
  ).toSortedSet()

  // The files, tracked or not yet added, that hold [version]: those git ignores, and binary files, aren't read.
  private fun filesNaming(version: String): List<String> {
    val process =
      ProcessBuilder(["git", "grep", "-l", "-I", "-F", "--untracked", "-e", version]).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    process.waitFor(MAKE_TIMEOUT_SECS, TimeUnit.SECONDS).shouldBeTrue()
    // git grep exits 1 when nothing matches
    withClue(output) { process.exitValue() shouldBeLessThanOrEqual 1 }
    return output.lines().filter { it.isNotBlank() }
  }

  // The files that name releases on purpose: the changelogs, the upgrade notes, the product notes, the version itself,
  // the archived docs, and the code and test reviews, which quote what they found.
  private fun isHistory(path: String) =
    path in HISTORY_FILES || path.startsWith(ARCHIVED_DOCS) || "_REVIEW_" in path.substringAfterLast('/')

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

  // Runs make _check-gpg-env for keyId with a gpg and a security, the keychain's command, first on the PATH, so it
  // never reads the machine's: gpg lists a secret key with each of these primary fingerprints, as
  // gpg --with-colons --list-secret-keys does, and the keychain holds a passphrase.
  private fun checkGpgEnv(
    keyId: String,
    vararg fingerprints: String,
  ): MakeResult {
    val dir = createTempDirectory("gpg-check").toFile()
    try {
      val bin = File(dir, "bin").apply { mkdirs() }
      File(bin, "gpg").writeStub(GPG_STUB)
      File(bin, "security").writeStub(KEYCHAIN_STUB)
      val keys = File(dir, "keys").apply { writeText(fingerprints.joinToString("") { secretKey(it) }) }
      val env =
        mapOf(
          "PATH" to "${bin.path}${File.pathSeparator}${System.getenv("PATH")}",
          "STUB_KEYS" to keys.path,
          "GPG_SIGNING_KEY_ID" to keyId,
        )
      return make("_check-gpg-env", env = env)
    } finally {
      dir.deleteRecursively()
    }
  }

  // gpg --with-colons --list-secret-keys's records for a secret key with this primary fingerprint and a subkey, whose
  // fingerprint follows its ssb record.
  private fun secretKey(fingerprint: String) =
    """
    sec:u:255:22:${fingerprint.takeLast(16)}:1700000000:::u:::scESC:::+:::ed25519:::0:
    fpr:::::::::$fingerprint:
    uid:u::::1700000000::0::Release Key <release@example.invalid>::::::::::0:
    ssb:u:255:18:${SUBKEY.takeLast(16)}:1700000000::::::e:::+:::cv25519::
    fpr:::::::::$SUBKEY:
    """.trimIndent() + "\n"

  private fun File.writeStub(text: String) {
    writeText(text)
    setExecutable(true).shouldBeTrue()
  }

  // Runs the project's Makefile from dir, with a parent make's flags left out, since the build can run under one (make
  // ci-build), and env's variables set.
  private fun make(
    vararg args: String,
    dir: File? = null,
    env: Map<String, String> = emptyMap(),
  ): MakeResult {
    val makefile = File(MAKEFILE).absolutePath
    val process =
      ProcessBuilder(["make", "-s", "--no-print-directory", "-f", makefile] + args)
        .apply {
          dir?.let { directory(it) }
          environment().keys.removeAll(["MAKEFLAGS", "MAKELEVEL", "MFLAGS"])
          environment().putAll(env)
        }.start()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    val errors = process.errorStream.bufferedReader().use { it.readText() }
    process.waitFor(MAKE_TIMEOUT_SECS, TimeUnit.SECONDS).shouldBeTrue()
    return MakeResult(process.exitValue(), output.trim(), errors)
  }

  companion object {
    private const val MAKEFILE = "Makefile"
    private const val BUILD_SCRIPT = "build.gradle.kts"
    private const val CHANGELOG = "CHANGELOG.md"
    private const val RELEASE_NOTES = "RELEASE_NOTES.md"
    private const val GRADLE_PROPERTIES = "gradle.properties"
    private const val GETTING_STARTED = "website/prometheus-proxy/docs/getting-started.md"
    private const val SECURITY_GUIDE = "website/prometheus-proxy/docs/security/index.md"
    private val PUBLISHING_SCRIPTS =
      ["build.gradle.kts", "spring-boot-starter/build.gradle.kts", "ktor-plugin/build.gradle.kts"]

    // The key GPG_ENV exports, and its passphrase, the keychain's; each published project's signing, given that key;
    // and the files github-release uploads to the GitHub release's draft, the signature with them (GithubReleaseTest
    // runs it).
    private const val IN_MEMORY_EXPORT =
      """ORG_GRADLE_PROJECT_signingInMemoryKey="$$(gpg --armor --export-secret-keys"""
    private const val KEYCHAIN_PASSPHRASE =
      """ORG_GRADLE_PROJECT_signingInMemoryKeyPassword="$$(security find-generic-password """ +
        """-a "gpg-signing" -s "gradle-signing-password" -w)""""
    private val SIGNED_WITH_KEY =
      Regex("""if \(project\.findProperty\("signingInMemoryKey"\) != null\) \{\s*signAllPublications\(\)""")

    // _check-gpg-env's gpg, which lists the secret keys in $STUB_KEYS when asked for GPG_SIGNING_KEY_ID's, failing as
    // gpg does when there are none, and its keychain, which holds a passphrase; a key that isn't the release key, and a
    // subkey's fingerprint.
    private val GPG_STUB =
      $$"""
      #!/bin/sh
      [ "$*" = "--with-colons --list-secret-keys $GPG_SIGNING_KEY_ID" ] && [ -s "$STUB_KEYS" ] || exit 2
      cat "$STUB_KEYS"
      """.trimIndent() + "\n"
    private const val KEYCHAIN_STUB = "#!/bin/sh\necho stub-passphrase\n"
    private const val OTHER_KEY = "0123456789ABCDEF0123456789ABCDEF01234567"
    private const val SUBKEY = "FEDCBA9876543210FEDCBA9876543210FEDCBA98"
    private const val RELEASE_FILES = "files=\"$(GITHUB_RELEASE_ASSETS) $(RELEASE_IMAGES) $(RELEASE_SUMS)\""
    private const val SIGNED_UPLOAD = "\$\$files $(RELEASE_SUMS_SIGNATURE)"
    private const val RELEASE_GUIDE = "docs/RELEASE.md"
    private const val SKILL = ".claude/skills/publishing-release/SKILL.md"
    private const val SITE_DOCS = "website/prometheus-proxy/docs"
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

    // A backticked name in a release doc that's a file's, its {a,b} group expanded: a path or a name, with a file
    // extension the bumped files have.
    private val FILE_NAME = Regex("""[\w./-]+\.(md|txt|ya?ml|json|xml)""")

    // Where the release docs' lists name files from, besides the repository's root: the docs site's pages, the snippet
    // sources, the plugin, its skill, and its evals.
    private val NAMING_DIRS =
      [
        "",
        SITE_DOCS,
        "src/test/kotlin/website",
        "plugins/prometheus-proxy",
        "plugins/prometheus-proxy/skills/prometheus-proxy",
        "plugins/prometheus-proxy/evals",
      ]

    // Files the lists name that release-check doesn't read: the release notes, where the README's summary of the last
    // release goes, and gradle.properties, the version itself, which can be a -SNAPSHOT.
    private val NAMED_NOT_LISTED: Set<String> = [RELEASE_NOTES, GRADLE_PROPERTIES]

    // The files that name releases on purpose, as history (isHistory).
    private val HISTORY_FILES: Set<String> =
      [CHANGELOG, RELEASE_NOTES, GRADLE_PROPERTIES, "$SITE_DOCS/upgrading.md", "docs/PRODUCT.md"]
    private const val ARCHIVED_DOCS = "docs/archive/"

    private val BRACES = Regex("""^([^{]*)\{([^}]*)}(.*)$""")

    // checkedFiles()'s list in build.gradle.kts, a file it names on a line of its own, and a directory it takes whole.
    private const val CHECKED_FILES = "fun Project.checkedFiles(): FileCollection =\n  files(\n"
    private val CHECKED_FILE = Regex("""(?m)^\s+"([^"]+)",$""")
    private val CHECKED_TREE = Regex("""fileTree\("([^"]+)"\)""")
  }
}

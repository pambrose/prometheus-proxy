@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldNotBeZero
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory

// make github-release, run in a temporary directory against a gh and a gpg on the PATH that answer as GitHub and gpg
// would. The stub gh keeps the release in files, and can drop an upload, as a broken connection does, or keep a file
// and fail anyway, as gh does when an upload's reply is lost and its retry finds the file there; both stopped the
// 4.10.0 release's run, whose gh release create then deleted its draft.
class GithubReleaseTest : StringSpec() {
  private class MakeResult(
    val exitCode: Int,
    val output: String,
    val errors: String,
  )

  // The release's files in dir, where make runs, and the stub gh's copy of the release in dir/stub.
  private class Release(
    val dir: File,
    val files: List<File>,
  ) {
    val stub = File(dir, "stub")

    fun state() = File(stub, "state").takeIf { it.exists() }?.readText()?.trim() ?: "none"

    fun setState(state: String) = File(stub, "state").writeText(state)

    fun calls() = File(stub, "calls").takeIf { it.exists() }?.readLines().orEmpty()

    fun uploads(name: String) = calls().count { it == "upload $name" }

    fun asset(name: String) = File(stub, "assets/$name")

    // A file the release has, with this text.
    fun put(
      name: String,
      text: String,
    ) = asset(name).writeText(text)

    // A file the release has only as the start of an upload that didn't finish.
    fun starter(name: String) = File(stub, "starter/$name").writeText("")

    // How many uploads of a file the stub drops, storing nothing, and how many it stores but fails anyway.
    fun drop(
      name: String,
      times: Int,
    ) = File(stub, "drop/$name").writeText("$times")

    fun lose(
      name: String,
      times: Int,
    ) = File(stub, "lose/$name").writeText("$times")
  }

  // The newest release both changelogs have, which github-release-notes can give notes for.
  private val version by lazy {
    requireNotNull(RELEASED.find(File(CHANGELOG).readText())) { "no released section in $CHANGELOG" }.groupValues[1]
  }

  private val fingerprint by lazy { makeVariable("RELEASE_KEY_FINGERPRINT") }

  // The files github-release puts on the release, as the Makefile names them for version: the JARs, IMAGE_DIGESTS,
  // SHA256SUMS, and its signature, last.
  private val releasePaths by lazy {
    val assets = makeVariable("GITHUB_RELEASE_ASSETS").split(Regex("""\s+"""))
    val sums = ["RELEASE_IMAGES", "RELEASE_SUMS", "RELEASE_SUMS_SIGNATURE"].map { makeVariable(it) }
    (assets + sums).map { it.replace("$(VERSION)", version) }
  }

  init {
    "github-release should create a draft, finish it through a dropped upload and a lost reply, then publish it" {
      withRelease { release ->
        release.drop(PROXY_JAR, 1)
        release.lose(IMAGE_DIGESTS, 1)
        val result = release.run()

        withClue(result.errors) { result.exitCode shouldBe 0 }
        result.output shouldContain "Published the GitHub release $version with its files"
        result.errors shouldContain "Uploading $PROXY_JAR failed or wasn't confirmed (try 1 of 3)"
        release.state() shouldBe "published"
        release.calls().first() shouldBe "create --draft"
        release.calls().last() shouldBe "publish"
        release.uploads(PROXY_JAR) shouldBe 2
        release.uploads(IMAGE_DIGESTS) shouldBe 1
        release.files.forEach { file -> release.asset(file.name).readText() shouldBe file.readText() }
      }
    }

    "github-release should finish a draft a stopped run left, uploading only what it lacks or holds otherwise" {
      withRelease { release ->
        release.setState("draft")
        val agentJar = release.files.first { it.name == AGENT_JAR }
        release.put(AGENT_JAR, agentJar.readText())
        release.starter(PROXY_JAR)
        release.put(SIGNATURE, "an earlier run's signature")
        val result = release.run()

        withClue(result.errors) { result.exitCode shouldBe 0 }
        release.state() shouldBe "published"
        release.calls().filter { it.startsWith("create") }.shouldBeEmpty()
        release.uploads(AGENT_JAR) shouldBe 0
        release.uploads(PROXY_JAR) shouldBe 1
        release.uploads(SIGNATURE) shouldBe 1
        release.files.forEach { file -> release.asset(file.name).readText() shouldBe file.readText() }
      }
    }

    "github-release should leave the draft unpublished when a file's uploads never land" {
      withRelease { release ->
        release.drop(PROXY_JAR, NEVER)
        val result = release.run()

        result.exitCode.shouldNotBeZero()
        result.errors shouldContain "could not upload $PROXY_JAR to the GitHub release $version"
        release.uploads(PROXY_JAR) shouldBe UPLOAD_TRIES
        release.state() shouldBe "draft"
        release.calls() shouldNotContain "publish"
      }
    }

    "github-release should only check a release published already" {
      withRelease { release ->
        release.setState("published")
        release.files.forEach { file -> release.put(file.name, file.readText()) }
        release.run().apply {
          withClue(errors) { exitCode shouldBe 0 }
          output shouldContain "The GitHub release $version was published already, with these files"
        }
        release.calls().shouldBeEmpty()

        release.put(PROXY_JAR, "another build's JAR")
        release.run().apply {
          exitCode.shouldNotBeZero()
          errors shouldContain "the published GitHub release $version has another $PROXY_JAR than"
        }

        release.put(PROXY_JAR, release.files.first { it.name == PROXY_JAR }.readText())
        release.put(SIGNATURE, "another key's signature")
        release.run().apply {
          exitCode.shouldNotBeZero()
          errors shouldContain "has no release key's signature of"
        }
        release.calls().shouldBeEmpty()
      }
    }
  }

  // A temporary directory where make github-release runs: a link to the Makefile, which its notes' make reads too,
  // copies of the changelogs the notes come from, the release's files, and the stubs' directories.
  private fun withRelease(block: (Release) -> Unit) {
    val dir = createTempDirectory("github-release").toFile()
    try {
      Files.createSymbolicLink(File(dir, MAKEFILE).toPath(), File(MAKEFILE).absoluteFile.toPath())
      [CHANGELOG, RELEASE_NOTES].forEach { File(it).copyTo(File(dir, it)) }
      val files = releasePaths.map { File(dir, it) }
      files.dropLast(1).forEach { file ->
        file.parentFile.mkdirs()
        file.writeText("${file.name} of $version\n")
      }
      val sums = files.first { it.name == SUMS }
      files.last().writeText("signed ${sha256(sums)}")
      val release = Release(dir, files)
      ["bin", "assets", "starter", "drop", "lose"].forEach { File(release.stub, it).mkdirs() }
      File(release.stub, "bin/gh").writeStub(GH_STUB)
      File(release.stub, "bin/gpg").writeStub(GPG_STUB)
      block(release)
    } finally {
      dir.deleteRecursively()
    }
  }

  // Runs make github-release for version in the release's directory, with the stubs first on the PATH and the
  // signing left out (-o release-sums), since the release's files are already there.
  private fun Release.run(): MakeResult {
    val process =
      ProcessBuilder("make", "-s", "--no-print-directory", "-o", "release-sums", "github-release", "VERSION=$version")
        .directory(dir)
        .apply {
          environment().keys.removeAll(["MAKEFLAGS", "MAKELEVEL", "MFLAGS"])
          environment()["PATH"] = "${File(stub, "bin").path}${File.pathSeparator}${System.getenv("PATH")}"
          environment()["STUB_GH"] = stub.path
          environment()["STUB_FINGERPRINT"] = fingerprint
        }.start()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    val errors = process.errorStream.bufferedReader().use { it.readText() }
    process.waitFor(MAKE_TIMEOUT_SECS, TimeUnit.SECONDS).shouldBeTrue()
    return MakeResult(process.exitValue(), output.trim(), errors)
  }

  // A Makefile variable's value, as make -p prints it: expanded for a := variable, and as written for an = one.
  private fun makeVariable(name: String): String {
    val process =
      ProcessBuilder("make", "-s", "--no-print-directory", "-p", "-n", "_require-version")
        .apply { environment().keys.removeAll(["MAKEFLAGS", "MAKELEVEL", "MFLAGS"]) }
        .start()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    process.errorStream.bufferedReader().use { it.readText() }
    process.waitFor(MAKE_TIMEOUT_SECS, TimeUnit.SECONDS).shouldBeTrue()
    return requireNotNull(Regex("""(?m)^$name :?= (.*)$""").find(output)) { "no $name in the Makefile" }
      .groupValues[1]
      .trim()
  }

  private fun File.writeStub(text: String) {
    writeText(text)
    setExecutable(true).shouldBeTrue()
  }

  private fun sha256(file: File) =
    MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

  companion object {
    private const val MAKEFILE = "Makefile"
    private const val CHANGELOG = "CHANGELOG.md"
    private const val RELEASE_NOTES = "RELEASE_NOTES.md"
    private const val AGENT_JAR = "prometheus-agent.jar"
    private const val PROXY_JAR = "prometheus-proxy.jar"
    private const val IMAGE_DIGESTS = "IMAGE_DIGESTS"
    private const val SUMS = "SHA256SUMS"
    private const val SIGNATURE = "SHA256SUMS.asc"
    private const val UPLOAD_TRIES = 3
    private const val NEVER = 99
    private const val MAKE_TIMEOUT_SECS = 60L
    private val RELEASED = Regex("""(?m)^## \[([0-9]+\.[0-9]+\.[0-9]+)] - [0-9]{4}-[0-9]{2}-[0-9]{2}$""")

    // gh as github-release calls it, keeping the release in $STUB_GH: its state (draft or published), its files in
    // assets/, the uploads that didn't finish in starter/, and the calls that change it in calls. drop/<name> and
    // lose/<name> hold how many uploads of the file fail: a dropped one stores nothing, as a broken connection does,
    // and a lost one stores the file, then fails, as gh's retry of an upload whose reply was lost does. It runs the
    // --jq filters with jq, which gh has built in.
    private val GH_STUB =
      $$"""
      #!/bin/sh
      s=$STUB_GH
      command -v jq >/dev/null || { echo "the stub gh needs jq" >&2; exit 2; }
      state=$(cat "$s/state" 2>/dev/null || echo none)
      log() { echo "$*" >>"$s/calls"; }
      take() { [ -f "$1" ] && [ "$(cat "$1")" -gt 0 ] && echo $(($(cat "$1") - 1)) >"$1"; }
      assets() {
        sep=
        printf '{"assets": ['
        for f in "$s"/assets/*; do
          [ -f "$f" ] || continue
          printf '%s{"name": "%s", "state": "uploaded", "digest": "sha256:%s"}' "$sep" "${f##*/}" \
            "$(shasum -a 256 "$f" | cut -d' ' -f1)"
          sep=,
        done
        for f in "$s"/starter/*; do
          [ -f "$f" ] || continue
          printf '%s{"name": "%s", "state": "starter", "digest": null}' "$sep" "${f##*/}"
          sep=,
        done
        printf ']}'
      }
      [ "$1" = release ] || { echo "stub gh: $*" >&2; exit 2; }
      sub=$2
      shift 3
      json= jqf= pattern= dir= draft= files=
      while [ $# -gt 0 ]; do
        case "$1" in
        --json) json=$2; shift 2 ;;
        --jq) jqf=$2; shift 2 ;;
        --pattern) pattern=$2; shift 2 ;;
        --dir) dir=$2; shift 2 ;;
        --title | --notes-file) shift 2 ;;
        --draft) draft=yes; shift ;;
        --draft=false) draft=no; shift ;;
        --verify-tag | --clobber) shift ;;
        -*) echo "stub gh: unknown option $1" >&2; exit 2 ;;
        *) files="$files $1"; shift ;;
        esac
      done
      case "$sub" in
      view)
        [ "$state" != none ] || { echo "release not found" >&2; exit 1; }
        case "$json" in
        isDraft) printf '{"isDraft": %s}' "$([ "$state" = draft ] && echo true || echo false)" | jq -r "$jqf" ;;
        assets) assets | jq -r "$jqf" ;;
        *) echo "stub gh: unknown --json $json" >&2; exit 2 ;;
        esac
        ;;
      create)
        [ "$state" = none ] || { echo "a $state release exists" >&2; exit 1; }
        log "create${draft:+ --draft}${files:+ with files}"
        if [ "$draft" = yes ]; then echo draft; else echo published; fi >"$s/state"
        ;;
      upload)
        [ "$state" = draft ] || { echo "HTTP 422: Cannot upload assets to an immutable release." >&2; exit 1; }
        for f in $files; do
          name=${f##*/}
          log "upload $name"
          if take "$s/drop/$name"; then
            rm -f "$s/assets/$name"
            touch "$s/starter/$name"
            echo "remote error: tls: bad record MAC" >&2
            exit 1
          fi
          rm -f "$s/starter/$name"
          cp "$f" "$s/assets/$name"
          if take "$s/lose/$name"; then
            echo "HTTP 422: Validation Failed: ReleaseAsset.name already exists" >&2
            exit 1
          fi
        done
        ;;
      edit)
        if [ "$draft" = no ]; then
          echo published >"$s/state"
          log publish
        fi
        ;;
      download) cp "$s/assets/$pattern" "$dir/" ;;
      *) echo "stub gh: unknown command $sub" >&2; exit 2 ;;
      esac
      """.trimIndent() + "\n"

    // gpg --status-fd 1 --verify SIGNATURE DATA, as release_signature_ok calls it: a signature is the release key's,
    // $STUB_FINGERPRINT, when it's "signed" and the data's SHA-256.
    private val GPG_STUB =
      $$"""
      #!/bin/sh
      [ "$(cat "$4")" = "signed $(shasum -a 256 "$5" | cut -d' ' -f1)" ] || exit 1
      echo "[GNUPG:] VALIDSIG 0 0 0 0 0 0 0 0 0 $STUB_FINGERPRINT"
      """.trimIndent() + "\n"
  }
}

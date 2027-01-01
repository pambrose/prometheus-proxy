package io.prometheus.misc

import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldNotBeZero
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory

// The checkout a release is made from, an agent's for GoReleaseTest and RustReleaseTest, and the proxy's for
// ReleaseCommitTest: a clone of origin, a repository made for the test, on develop, which origin has, as it has
// master, with the Makefile committed. A gh on the PATH answers for GitHub's CI, and the spec adds the stubs of what
// its release publishes with.
internal class ReleaseCheckout private constructor(
  root: File,
  private val target: String,
  private val versionVariable: String,
) {
  class Result(
    val exitCode: Int,
    val output: String,
    val errors: String,
  )

  val origin = File(root, "origin.git")
  val dir = File(root, "checkout")

  // The stubs' directory, $STUB_DIR to them: the CI jobs gh gives, one <workflow file>/<job> <conclusion> to a line,
  // and what the spec's stubs keep there.
  val stub = File(root, "stub")

  fun jobs(vararg jobs: String) = File(stub, "jobs").writeText(jobs.joinToString("") { "$it\n" })

  // Puts the program [name] on the PATH, a shell script
  fun stubProgram(
    name: String,
    script: String,
  ) {
    writeScript(File(stub, "bin/$name"), script)
  }

  fun writeScript(
    file: File,
    script: String,
  ) {
    file.parentFile.mkdirs()
    file.writeText(script)
    file.setExecutable(true).shouldBeTrue()
  }

  // What the spec's stub was asked, a line each, as it writes them to $STUB_DIR/asked
  fun asked() = File(stub, "asked").takeIf { it.exists() }?.readLines().orEmpty()

  fun head() = git("rev-parse", "HEAD")

  // The commit origin has the tag on, or none
  fun published(tag: String) = git("ls-remote", "origin", "refs/tags/$tag").substringBefore('\t')

  // Runs the release of [version], and gives [answer] when it asks whether to go on.
  fun release(
    version: String = VERSION,
    answer: String = "y\n",
  ) = make(target, "$versionVariable=$version", answer = answer)

  // Answers yes, so that only the refusal keeps the version from being published.
  fun shouldRefuse(
    error: String,
    version: String = VERSION,
  ) {
    val result = release(version)
    result.exitCode.shouldNotBeZero()
    result.errors shouldContain error
    publishedTags() shouldBe ""
    asked().shouldBeEmpty()
  }

  // Every tag origin has
  fun publishedTags() = git("ls-remote", "--tags", "origin")

  fun commit(message: String) {
    git("commit", "-q", "--allow-empty", "-m", message)
  }

  // Commits this text as the file at [path], under the message "Change <path>".
  fun commitFile(
    path: String,
    text: String,
  ) {
    File(dir, path).apply { parentFile.mkdirs() }.writeText(text)
    git("add", path)
    commit("Change $path")
  }

  fun git(vararg args: String): String {
    val result = run(["git"] + args)
    withClue(result.errors) { result.exitCode shouldBe 0 }
    return result.output
  }

  fun make(
    vararg args: String,
    answer: String = "",
  ) = run(["make", "-s", "--no-print-directory"] + args, answer)

  private fun run(
    command: List<String>,
    input: String = "",
  ): Result {
    val process =
      ProcessBuilder(command)
        .directory(dir)
        .apply {
          environment().keys.removeAll(["MAKEFLAGS", "MAKELEVEL", "MFLAGS"])
          environment()["PATH"] = "${File(stub, "bin").path}${File.pathSeparator}${System.getenv("PATH")}"
          environment()["STUB_DIR"] = stub.path
          environment()["STUB_ORIGIN"] = origin.path
          // Neither the machine's git settings, such as signed tags, nor its user
          environment()["GIT_CONFIG_GLOBAL"] = File(stub, "gitconfig").path
          environment()["GIT_CONFIG_NOSYSTEM"] = "1"
        }.start()
    process.outputStream.bufferedWriter().use { it.write(input) }
    val output = process.inputStream.bufferedReader().use { it.readText() }
    val errors = process.errorStream.bufferedReader().use { it.readText() }
    process.waitFor(TIMEOUT_SECS, TimeUnit.SECONDS).shouldBeTrue()
    return Result(process.exitValue(), output.trim(), errors)
  }

  private fun create(files: Map<String, String>) {
    stub.mkdirs()
    File(stub, "gitconfig").writeText("[user]\n\tname = Releaser\n\temail = releaser@example.invalid\n")
    stubProgram("gh", GH_STUB)
    (files + (MAKEFILE to File(MAKEFILE).readText())).forEach { (path, text) ->
      File(dir, path).apply { parentFile.mkdirs() }.writeText(text)
    }
    git("init", "-q", "-b", "develop")
    git("init", "-q", "--bare", origin.path)
    git("remote", "add", "origin", origin.path)
    git("add", ".")
    commit("The release")
    git("push", "-q", "origin", "develop", "develop:master")
  }

  companion object {
    const val VERSION = "v0.1.0"
    private const val MAKEFILE = "Makefile"
    private const val TIMEOUT_SECS = 60L

    // Runs [block] with a checkout whose release is make's [target], which takes the version in [versionVariable], and
    // which holds [files] too, the text of each by its path
    fun with(
      target: String,
      versionVariable: String,
      files: Map<String, String> = emptyMap(),
      block: (ReleaseCheckout) -> Unit,
    ) {
      val root = createTempDirectory("agent-release").toFile()
      try {
        block(ReleaseCheckout(root, target, versionVariable).apply { create(files) })
      } finally {
        root.deleteRecursively()
      }
    }

    // gh api, as _check-ci-jobs calls it: a workflow run for each workflow file in $STUB_DIR/jobs, whose ID is its
    // place among them, and each run's jobs. It runs the --jq filters with jq, which gh has built in.
    private val GH_STUB =
      $$"""
      #!/bin/sh
      command -v jq >/dev/null || { echo "the stub gh needs jq" >&2; exit 2; }
      [ "$1" = api ] && [ "$3" = --jq ] || { echo "stub gh: $*" >&2; exit 2; }
      jobs=$STUB_DIR/jobs
      files=$(cut -d/ -f1 "$jobs" | sort -u)
      case "$2" in
      */actions/runs\?head_sha=$(git rev-parse HEAD)\&*)
        echo "$files" | jq -R -s '{workflow_runs: (split("\n") | map(select(. != "")) | to_entries
          | map({id: (.key + 1), path: (".github/workflows/" + .value)}))}' | jq -r "$4"
        ;;
      */actions/runs/*/jobs\?*)
        id=${2#*/actions/runs/}
        file=$(echo "$files" | sed -n "${id%%/*}p")
        sed -n "s|^$file/||p" "$jobs" | jq -R -s '{jobs: (split("\n") | map(select(. != "") | split(" ")
          | {name: .[0], conclusion: .[1]}))}' | jq -r "$4"
        ;;
      *) echo "stub gh: $*" >&2; exit 2 ;;
      esac
      """.trimIndent() + "\n"
  }
}

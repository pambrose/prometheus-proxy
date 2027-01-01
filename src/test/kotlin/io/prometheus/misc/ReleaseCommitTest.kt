@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldNotBeZero
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.File

// The commit make release-check passes, and the targets that publish from the checkout, run in a ReleaseCheckout with
// stand-ins on the PATH for all they publish with. What they publish can't be replaced, and the tests run for long
// between the check and them, so each may take only that commit, as it was.
class ReleaseCommitTest : StringSpec() {
  init {
    "release-check should let the commit it passed be published" {
      withCheckout { checkout ->
        checkout.shouldPassReleaseCheck()

        checkout.shouldPublish()
      }
    }

    "a release should refuse a commit checked out since release-check, and go on once the one it passed is back" {
      withCheckout { checkout ->
        checkout.shouldPassReleaseCheck()
        val passed = checkout.head()
        checkout.commit("Pulled since")

        checkout.shouldRefuseToPublish("make release-check passed $passed, but ${checkout.head()} is checked out")
        checkout.shouldRefuseToPublish("git switch --detach $passed, then this target")

        checkout.git("switch", "-q", "--detach", passed)
        checkout.shouldPublish()
      }
    }

    // What release-check looked at isn't what it would have found at its end.
    "a release should refuse a commit checked out while release-check ran" {
      withCheckout { checkout ->
        val passed = checkout.head()
        checkout.commitMeanwhile()
        checkout.shouldPassReleaseCheck()

        checkout.head() shouldNotBe passed
        checkout.shouldRefuseToPublish("make release-check passed $passed, but ${checkout.head()} is checked out")
      }
    }

    // One make runs a prerequisite once, for the first target that needs it, so a check that was one wouldn't look
    // again for the targets after it.
    "targets given to one make should each refuse a commit checked out while the one before ran" {
      withCheckout { checkout ->
        checkout.shouldPassReleaseCheck()
        val passed = checkout.head()

        [
          "publish-maven-central" to "docker-push",
          "docker-push" to "release-tag",
          "docker-push" to "release-sums",
        ].forEach { (first, next) ->
          withClue("$first $next") {
            checkout.git("switch", "-q", "--detach", passed)
            checkout.commitMeanwhile()
            val result = checkout.make(first, next, *SETTINGS)
            result.exitCode.shouldNotBeZero()
            result.errors shouldContain "make release-check passed $passed, but ${checkout.head()} is checked out"
          }
        }
        checkout.asked().map { it.substringBefore(" of ") } shouldBe
          [PUBLISH, BUILT_JARS, IMAGE, IMAGE, BUILT_JARS, IMAGE, IMAGE]
        checkout.published(VERSION) shouldBe ""

        checkout.git("switch", "-q", "--detach", passed)
        val result = checkout.make(*PUBLISHING.toTypedArray(), *SETTINGS)
        withClue(result.errors) { result.exitCode shouldBe 0 }
        checkout.published(VERSION) shouldBe passed
      }
    }

    "a release should refuse a file edited or added since release-check, and name it" {
      withCheckout { checkout ->
        checkout.shouldPassReleaseCheck()
        val added = File(checkout.dir, "Added.kt").apply { writeText("") }
        checkout.shouldRefuseToPublish("?? Added.kt")
        added.delete().shouldBeTrue()

        val readme = File(checkout.dir, README)
        readme.appendText("Edited\n")
        checkout.shouldRefuseToPublish(" M $README")
        checkout.git("restore", README)

        checkout.shouldPublish()
      }
    }

    // Another clone, where release-check refuses the version once some of it is published. A worktree's git directory
    // isn't the checkout's, so a worktree is one too.
    "a release another clone began should be finished only from the commit it's given" {
      withCheckout { checkout ->
        checkout.shouldRefuseToPublish("make release-check hasn't passed in this checkout")

        val begun = checkout.head()
        checkout.commit("Pulled since")
        checkout.shouldRefuseToPublish("make release-check passed $begun", "RELEASE_COMMIT=$begun")

        checkout.git("switch", "-q", "--detach", begun)
        checkout.shouldPublish("RELEASE_COMMIT=${begun.take(SHORT_HASH)}")
      }
    }
  }

  private fun ReleaseCheckout.shouldPassReleaseCheck() {
    val head = head()
    val result = make("release-check", *SETTINGS)
    withClue(result.errors) { result.exitCode shouldBe 0 }
    result.output shouldContain "Ready to release $VERSION from ${head.take(SHORT_HASH)}"
  }

  // Has the stand-ins commit once, as release-check asks whether Docker runs, or as a target that publishes builds
  private fun ReleaseCheckout.commitMeanwhile() = File(stub, "commit").writeText("")

  // Every target that publishes from the checkout publishes HEAD, the GitHub release's JARs too, though another
  // commit's are in build/libs, as they can be once a release that stopped is finished.
  private fun ReleaseCheckout.shouldPublish(vararg args: String) {
    val head = head()
    val jar = File(dir, JAR).apply { parentFile.mkdirs() }
    jar.writeText("Another commit's")

    (["_confirm-release"] + PUBLISHING).forEach { target ->
      val result = make(target, *SETTINGS, *args, answer = "y\n")
      withClue("$target: ${result.errors}") { result.exitCode shouldBe 0 }
      if (target == "_confirm-release") result.output shouldContain "About to publish $VERSION from commit $head."
    }

    asked() shouldBe [PUBLISH, BUILT_JARS, IMAGE, IMAGE, SUMMED_JARS].map { "$it of $head" }
    published(VERSION) shouldBe head
    jar.readText() shouldBe "$head\n"
  }

  // Answers yes, so that only the refusal keeps the version from being published.
  private fun ReleaseCheckout.shouldRefuseToPublish(
    error: String,
    vararg args: String,
  ) {
    (["_confirm-release"] + PUBLISHING).forEach { target ->
      withClue(target) {
        val result = make(target, *SETTINGS, *args, answer = "y\n")
        result.exitCode.shouldNotBeZero()
        result.errors shouldContain error
        result.output shouldNotContain "About to publish"
      }
    }
    asked().shouldBeEmpty()
    published(VERSION) shouldBe ""
  }

  // A checkout that release-check passes, its agents released
  private fun withCheckout(block: (ReleaseCheckout) -> Unit) =
    ReleaseCheckout.with("release", "VERSION", FILES) { checkout ->
      STUBS.forEach { (name, script) -> checkout.stubProgram(name, script.trimIndent() + "\n") }
      ["go", "rust"].forEach { checkout.git("push", "-q", "origin", "HEAD:refs/tags/$it/v0.1.0") }
      block(checkout)
    }

  companion object {
    private const val VERSION = "1.2.3"
    private const val DATE = "2026-01-02"
    private const val README = "README.md"
    private const val JAR = "build/libs/prometheus-agent.jar"
    private const val SHORT_HASH = 7

    // In the order make release runs them, release-sums as part of github-release
    private val PUBLISHING = ["publish-maven-central", "docker-push", "release-tag", "release-sums"]

    // What the stand-ins are asked for, each with the commit checked out by then
    private const val PUBLISH = "--no-daemon publishAndReleaseToMavenCentral"
    private const val BUILT_JARS = "agentJar proxyJar"
    private const val IMAGE = "buildx build"
    private const val SUMMED_JARS = ":agentJar :proxyJar :sourcesJar"

    private val FILES =
      mapOf(
        ".gitignore" to "build/\n",
        "gradle.properties" to "version=$VERSION\n",
        README to "Version $VERSION adds:\n",
        "CHANGELOG.md" to "## [$VERSION] - $DATE\n\n## [1.2.2] - 2026-01-01\n",
        "RELEASE_NOTES.md" to "## $VERSION\n\n_Released ${DATE}_\n",
        "rust/Cargo.toml" to "version = \"0.1.0\"\n",
      )

    // What the Makefile takes from the repository or the machine, as this checkout has it
    private val SETTINGS =
      arrayOf(
        "GRADLE=gradlew",
        "LAKE=lake",
        "DEMOS=",
        "GPG_SIGNING_KEY_ID=key",
        "RELEASE_KEY_FINGERPRINT=KEY",
        "RELEASE_DATE=$DATE",
        "RELEASE_VERSION_FILES=$README",
        "RELEASE_REQUIRED_JOBS=ci.yml/build",
        "GITHUB_RELEASE_ASSETS=$JAR",
      )

    // gradlew and docker write what they're asked to build or publish to $STUB_DIR/asked, with the commit checked out.
    // gradlew builds a JAR that holds the commit. Once it has, it commits if $STUB_DIR/commit is there, which it
    // removes, and so does docker when release-check asks whether it runs. No image or artifact is published until
    // docker has pushed one.
    private val STUBS =
      mapOf(
        "gradlew" to
          $$"""
          #!/bin/sh
          echo "$* of $(git rev-parse HEAD)" >>"$STUB_DIR/asked"
          mkdir -p build/libs && git rev-parse HEAD >build/libs/prometheus-agent.jar
          ! rm "$STUB_DIR/commit" 2>/dev/null || git commit -q --allow-empty -m "While a target ran"
          """,
        "docker" to
          $$"""
          #!/bin/sh
          case "$*" in
          info) ! rm "$STUB_DIR/commit" 2>/dev/null || git commit -q --allow-empty -m "While release-check ran" ;;
          "buildx use buildx") ;;
          "buildx build "*) echo "buildx build of $(git rev-parse HEAD)" >>"$STUB_DIR/asked" ;;
          "buildx imagetools inspect "*) grep -q "^buildx build" "$STUB_DIR/asked" 2>/dev/null && echo sha256:0 ;;
          *) echo "stub docker: $*" >&2; exit 2 ;;
          esac
          """,
        "gh" to
          $$"""
          #!/bin/sh
          case "$2" in
          */check-runs) echo "completed success build" ;;
          */actions/runs\?*) echo "1 ci.yml" ;;
          */actions/runs/1/jobs\?*) echo "ci.yml/build success" ;;
          *) echo "stub gh: $*" >&2; exit 2 ;;
          esac
          """,
        "curl" to
          $$"""
          #!/bin/sh
          case "$*" in
          *" https://index.crates.io/"*) echo '{"vers":"0.1.0","yanked":false}' ;;
          *" https://repo1.maven.org/"*) exit 22 ;;
          *) echo "stub curl: $*" >&2; exit 2 ;;
          esac
          """,
        "gpg" to
          $$"""
          #!/bin/sh
          case "$*" in
          "--with-colons --list-secret-keys key") printf 'sec:\nfpr:::::::::KEY:\n' ;;
          "--armor --export-secret-keys key") echo "a stand-in key" ;;
          *" --detach-sign "*) ;;
          *) echo "stub gpg: $*" >&2; exit 2 ;;
          esac
          """,
        "security" to
          """
          #!/bin/sh
          echo "a stand-in secret"
          """,
      )
  }
}

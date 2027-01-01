@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldNotBeZero
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.prometheus.misc.MakeRecipes.recipe
import java.io.File

// make go-release, run in a ReleaseCheckout, with a go on the PATH that answers for Go's module proxy. A Go version is
// published by its tag, and can't be changed or taken back, so nothing may be tagged that a check refuses, or before
// the user says yes. make release-tag, which tags as it does, is here too, as are the checks of the checkout, which
// make rust-release shares, and release-check's of the version published.
class GoReleaseTest : StringSpec() {
  init {
    "go-release should tag HEAD, push the tag, and then have Go's module proxy fetch the version" {
      withCheckout { checkout ->
        checkout.git("tag", "go/v0.0.9")
        val result = checkout.release()

        withClue(result.errors) { result.exitCode shouldBe 0 }
        result.output shouldContain "About to publish $MODULE $VERSION (the last tag: go/v0.0.9)"
        result.output shouldContain "Published the Go agent $VERSION"
        checkout.published(TAG) shouldBe checkout.head()
        // The stub writes whether origin had the tag when it was asked
        checkout.asked() shouldBe ["$MODULE@$VERSION from https://proxy.golang.org, tagged"]
      }
    }

    "go-release should publish nothing unless its user says yes" {
      withCheckout { checkout ->
        ["n\n", "\n", ""].forEach { answer ->
          checkout.release(answer = answer).exitCode.shouldNotBeZero()
          checkout.published(TAG) shouldBe ""
          checkout.git("tag") shouldBe ""
          checkout.asked().shouldBeEmpty()
        }
      }
    }

    "go-release should refuse a version Go wouldn't take, a pre-release, and one that needs another module path" {
      withCheckout { checkout ->
        ["", "0.1.0", "v0.1", "v00.1.0", "v0.1.0-rc.1", "v2.0.0", "go/v0.1.0"].forEach { version ->
          checkout.shouldRefuse("GO_VERSION must be a version such as v0.1.0, not '$version'", version)
        }
      }
    }

    "go-release should refuse a commit CI's go job hasn't passed for" {
      withCheckout { checkout ->
        checkout.jobs("ci.yml/build success", "ci.yml/go failure")
        checkout.shouldRefuse("required CI jobs have not passed for HEAD:\n  ci.yml/go")
        checkout.jobs("ci.yml/build success", "other.yml/go success")
        checkout.shouldRefuse("required CI jobs have not passed for HEAD:\n  ci.yml/go")
      }
    }

    "go-release should refuse a checkout that isn't origin's develop as it is" {
      withCheckout { checkout ->
        val edited = File(checkout.dir, "edited").apply { writeText("") }
        checkout.shouldRefuse("the working tree is dirty")
        edited.delete().shouldBeTrue()

        checkout.commit("Not pushed")
        checkout.shouldRefuse("HEAD is not origin/develop")

        checkout.git("switch", "-q", "-c", "feature")
        checkout.shouldRefuse("releases are cut from develop, not feature")
      }
    }

    "go-release should refuse a version origin has on another commit, though the checkout doesn't have its tag" {
      withCheckout { checkout ->
        checkout.git("push", "-q", "origin", "HEAD:refs/tags/$TAG")
        val released = checkout.head()
        checkout.commit("Since the version")
        checkout.git("push", "-q", "origin", "develop")

        val result = checkout.release()
        result.exitCode.shouldNotBeZero()
        result.errors shouldContain "tag $TAG points at another commit"
        checkout.published(TAG) shouldBe released
      }
    }

    "go-release should say the version is tagged when the module proxy doesn't give it, and finish it when run again" {
      withCheckout { checkout ->
        val lost = File(checkout.stub, "lost").apply { writeText("") }
        val result = checkout.release()
        result.exitCode.shouldNotBeZero()
        result.errors shouldContain "the tag is pushed, but Go's module proxy didn't give the version"
        result.errors shouldContain "GOPROXY=https://proxy.golang.org go list -m $MODULE@$VERSION"
        checkout.published(TAG) shouldBe checkout.head()

        lost.delete().shouldBeTrue()
        checkout.release().exitCode shouldBe 0
      }
    }

    // The docs make release deploys tell users to add the agent with go get, which gives the last version tagged.
    "release-check should refuse a release whose Go agent has no version, or one that origin doesn't have" {
      withCheckout { checkout ->
        checkout.make(AGENT_CHECK).shouldFailWith("the Go agent has no version")
        checkout.git("tag", TAG)
        checkout.make(AGENT_CHECK).shouldFailWith("origin has no tag $TAG")

        // The release's machine may not have the tag that another pushed
        checkout.git("push", "-q", "origin", "refs/tags/$TAG")
        checkout.git("tag", "-d", TAG)
        checkout.make(AGENT_CHECK).shouldPass()
      }
      recipe(File("Makefile").readText(), "release-check") shouldContain "$(MAKE) --no-print-directory $AGENT_CHECK\n"
    }

    // The docs and release notes describe this checkout's agent, which go get gives a user only if it's the version's.
    "release-check should refuse a release whose Go agent changed since its last version" {
      withCheckout { checkout ->
        checkout.commitFile("go/go.mod", "module $MODULE\n")
        checkout.commitFile(SOURCE, "package agent\n")
        checkout.git("push", "-q", "origin", "HEAD:refs/tags/$TAG")

        [
          "go/README.md",
          "go/go.sum",
          "go/agent/agent_test.go",
          "go/agent/testdata/no_proxy.txt",
          "go/examples/orders/main.go",
          "go/internal/conformance/main.go",
          "go/internal/loadfarm/testdata/body.txt",
          "go/internal/pb/generate.sh",
          "rust/src/lib.rs",
        ].forEach { checkout.commitFile(it, "Nothing a program with the agent in it gets\n") }
        checkout.make(AGENT_CHECK).shouldPass()

        [SOURCE, "go/internal/pb/client.go", "go/go.mod", "go/another/package.go"].forEach { path ->
          val published = checkout.head()
          checkout.commitFile(path, "// Changed\n")
          val changed = checkout.make(AGENT_CHECK)
          changed.shouldFailWith("the Go agent has changed since $TAG")
          changed.errors shouldContain "Change $path"
          changed.errors shouldNotContain "Change go/README.md"
          checkout.git("reset", "-q", "--hard", published)
        }
      }
    }

    // A hotfix is released from master, which has neither the agent develop has gone on to nor its version.
    "release-check should go by the newest version HEAD has, compared by number" {
      withCheckout { checkout ->
        ["v0.9.0", "v0.10.0", "v0.11.0"].forEach { version ->
          checkout.commitFile(SOURCE, "package agent // $version\n")
          checkout.git("push", "-q", "origin", "HEAD:refs/tags/go/$version")
        }
        checkout.make(AGENT_CHECK).shouldPass()
        checkout.git("reset", "-q", "--hard", "HEAD~1")
        checkout.make(AGENT_CHECK).shouldPass()

        checkout.commitFile(SOURCE, "package agent // A hotfix\n")
        checkout.make(AGENT_CHECK).shouldFailWith("the Go agent has changed since go/v0.10.0")
      }
    }

    "release-tag should tag HEAD and push the tag, again when it's there, but never move one" {
      withCheckout { checkout ->
        val released = checkout.head()
        repeat(2) {
          checkout.make("release-tag", "VERSION=1.2.3", "RELEASE_COMMIT=$released").apply {
            withClue(errors) { exitCode shouldBe 0 }
            output shouldContain "as 1.2.3 and pushed the tag"
          }
        }
        checkout.published("1.2.3") shouldBe released

        checkout.commit("Since the release")
        checkout.make("release-tag", "VERSION=1.2.3", "RELEASE_COMMIT=${checkout.head()}").apply {
          exitCode.shouldNotBeZero()
          errors shouldContain "tag 1.2.3 points at another commit"
        }
        checkout.published("1.2.3") shouldBe released
      }
    }
  }

  private fun ReleaseCheckout.Result.shouldPass() = withClue(errors) { exitCode shouldBe 0 }

  private fun ReleaseCheckout.Result.shouldFailWith(error: String) {
    exitCode.shouldNotBeZero()
    errors shouldContain error
  }

  // A checkout that CI's go job passed for, with the stub go
  private fun withCheckout(block: (ReleaseCheckout) -> Unit) =
    ReleaseCheckout.with("go-release", "GO_VERSION") { checkout ->
      checkout.stubProgram("go", GO_STUB)
      checkout.jobs("ci.yml/build failure", "ci.yml/go success")
      block(checkout)
    }

  companion object {
    private const val MODULE = "github.com/pambrose/prometheus-proxy/go"
    private const val VERSION = ReleaseCheckout.VERSION
    private const val TAG = "go/$VERSION"
    private const val SOURCE = "go/agent/agent.go"
    private const val AGENT_CHECK = "_check-go-agent"

    // go list -m <module>@<version>, as go-release asks Go's module proxy for the version: it writes what it was asked,
    // where, and whether origin had the version's tag by then, and fails when the version is lost.
    private val GO_STUB =
      $$"""
      #!/bin/sh
      [ "$1 $2" = "list -m" ] || { echo "stub go: $*" >&2; exit 2; }
      git --git-dir="$STUB_ORIGIN" rev-parse -q --verify "refs/tags/go/${3#*@}" >/dev/null && tagged=tagged
      echo "$3 from $GOPROXY, ${tagged:-not tagged}" >>"$STUB_DIR/asked"
      [ ! -f "$STUB_DIR/lost" ] || { echo "go: $3: unknown revision" >&2; exit 1; }
      echo "$3" | tr '@' ' '
      """.trimIndent() + "\n"
  }
}

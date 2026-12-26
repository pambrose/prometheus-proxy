@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldNotBeZero
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.File

// make rust-release, run in a ReleaseCheckout, with a cargo on the PATH that publishes nothing. crates.io never lets a
// version be replaced, so nothing may be published that a check refuses, or before the user says yes, nor tagged that
// crates.io didn't take. GoReleaseTest has the checks of the checkout, which the two releases share.
class RustReleaseTest : StringSpec() {
  init {
    "rust-release should build the package, publish it, and then tag HEAD and push the tag" {
      withCheckout { checkout ->
        checkout.git("tag", "rust/v0.0.9")
        val result = checkout.release()

        withClue(result.errors) { result.exitCode shouldBe 0 }
        result.output shouldContain "About to publish $CRATE $VERSION to crates.io (the last tag: rust/v0.0.9)."
        result.output shouldContain "https://crates.io/crates/$CRATE/0.1.0"
        checkout.published(TAG) shouldBe checkout.head()
        // The stub writes whether origin had the tag when it was asked
        checkout.asked() shouldBe ["$PUBLISH --dry-run, not tagged", "$PUBLISH, not tagged"]
      }
    }

    "rust-release should publish nothing unless its user says yes" {
      withCheckout { checkout ->
        ["n\n", "\n", ""].forEach { answer ->
          val result = checkout.release(answer = answer)
          result.exitCode.shouldNotBeZero()
          result.output shouldContain "(the last tag: none)"
        }
        checkout.publishedTags() shouldBe ""
        checkout.git("tag") shouldBe ""
        checkout.asked().distinct() shouldBe ["$PUBLISH --dry-run, not tagged"]
      }
    }

    "rust-release should refuse a malformed version, a pre-release, and one that isn't the crate's" {
      withCheckout { checkout ->
        ["", "0.1.0", "v0.1", "v00.1.0", "v0.1.0-rc.1", "rust/v0.1.0"].forEach { version ->
          checkout.shouldRefuse("RUST_VERSION must be a version such as v0.1.0, not '$version'", version)
        }
        checkout.shouldRefuse("rust/Cargo.toml doesn't give the crate the version 0.2.0", "v0.2.0")
      }
    }

    "rust-release should refuse a commit CI's rust job hasn't passed for" {
      withCheckout { checkout ->
        checkout.jobs("ci.yml/go success", "ci.yml/rust failure")
        checkout.shouldRefuse("required CI jobs have not passed for HEAD:\n  ci.yml/rust")
      }
    }

    "rust-release should refuse a version another commit has the tag of, on origin alone" {
      withCheckout { checkout ->
        checkout.git("push", "-q", "origin", "HEAD:refs/tags/$TAG")
        val released = checkout.head()
        checkout.commit("Since the version")
        checkout.git("push", "-q", "origin", "develop")

        val result = checkout.release()
        result.exitCode.shouldNotBeZero()
        result.errors shouldContain "tag $TAG points at another commit"
        checkout.published(TAG) shouldBe released
        checkout.asked().shouldBeEmpty()
      }
    }

    "rust-release should ask nothing when the package doesn't build, and tag nothing crates.io refuses" {
      withCheckout { checkout ->
        val refused = File(checkout.stub, "refused")
        ["--dry-run", "publish"].forEach { step ->
          refused.writeText(step)
          val result = checkout.release()
          result.exitCode.shouldNotBeZero()
          result.output.contains("About to publish") shouldBe (step == "publish")
          checkout.publishedTags() shouldBe ""
          checkout.git("tag") shouldBe ""
        }
      }
    }

    "rust-release should say the version is published when its tag can't be pushed, and give what pushes it" {
      withCheckout { checkout ->
        val hook = File(checkout.origin, "hooks/pre-receive")
        hook.parentFile.mkdirs()
        hook.writeText("#!/bin/sh\nexit 1\n")
        hook.setExecutable(true).shouldBeTrue()
        val result = checkout.release()
        result.exitCode.shouldNotBeZero()
        result.errors shouldContain "the version is published, but its tag isn't pushed"
        val command = Regex("""^ {2}make (_tag-head TAG=\S+)$""", RegexOption.MULTILINE).find(result.errors)!!
        checkout.published(TAG) shouldBe ""

        hook.delete().shouldBeTrue()
        checkout.make(*command.groupValues[1].split(" ").toTypedArray()).exitCode shouldBe 0
        checkout.published(TAG) shouldBe checkout.head()
      }
    }
  }

  private fun ReleaseCheckout.release(
    version: String = VERSION,
    answer: String = "y\n",
  ) = make("rust-release", "RUST_VERSION=$version", answer = answer)

  // Answers yes, so that only the refusal keeps the version from being published.
  private fun ReleaseCheckout.shouldRefuse(
    error: String,
    version: String = VERSION,
  ) {
    val result = release(version)
    result.exitCode.shouldNotBeZero()
    result.errors shouldContain error
    publishedTags() shouldBe ""
    asked().shouldBeEmpty()
  }

  // A checkout with the crate's manifest that CI's rust job passed for, with the stub cargo
  private fun withCheckout(block: (ReleaseCheckout) -> Unit) =
    ReleaseCheckout.with(mapOf(MANIFEST to CRATE_MANIFEST)) { checkout ->
      checkout.stubProgram("cargo", CARGO_STUB)
      checkout.jobs("ci.yml/build failure", "ci.yml/rust success")
      block(checkout)
    }

  companion object {
    private const val CRATE = "prometheus-proxy-agent"
    private const val MANIFEST = "rust/Cargo.toml"
    private const val VERSION = "v0.1.0"
    private const val TAG = "rust/$VERSION"
    private const val PUBLISH = "publish -p $CRATE --locked --all-features"

    // The crate's version, and a dependency's that isn't
    private val CRATE_MANIFEST =
      """
      [package]
      name = "$CRATE"
      version = "0.1.0"

      [dependencies.other]
      version = "0.1"
      """.trimIndent() + "\n"

    // cargo publish, run where the crate is: it writes what it was asked, and whether origin had the version's tag by
    // then, and fails at the step $STUB_DIR/refused names, --dry-run or publish.
    private val CARGO_STUB =
      $$"""
      #!/bin/sh
      [ "$1" = publish ] && [ -f Cargo.toml ] || { echo "stub cargo: $*" >&2; exit 2; }
      git --git-dir="$STUB_ORIGIN" rev-parse -q --verify refs/tags/rust/v0.1.0 >/dev/null && tagged=tagged
      echo "$*, ${tagged:-not tagged}" >>"$STUB_DIR/asked"
      case "$*" in *--dry-run) step=--dry-run ;; *) step=publish ;; esac
      [ "$(cat "$STUB_DIR/refused" 2>/dev/null)" != "$step" ] || { echo "error: refused" >&2; exit 101; }
      """.trimIndent() + "\n"
  }
}

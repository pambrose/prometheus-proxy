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
import io.prometheus.misc.MakeRecipes.recipe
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
        checkout.writeScript(hook, "#!/bin/sh\nexit 1\n")
        val result = checkout.release()
        result.exitCode.shouldNotBeZero()
        result.errors shouldContain "the version is published, but its tag isn't pushed"
        checkout.published(TAG) shouldBe ""

        hook.delete().shouldBeTrue()
        checkout.shouldTagWithCommandIn(result.errors)
      }
    }

    // cargo waits for the version it uploaded to be in crates.io's index, and fails if it can't read the index.
    "rust-release should say crates.io may have the version when cargo fails to publish it, and give what tags it" {
      withCheckout { checkout ->
        File(checkout.stub, "refused").writeText("publish")
        val result = checkout.release()
        result.exitCode.shouldNotBeZero()
        result.errors shouldContain "crates.io may have taken the version even so"
        result.errors shouldContain "https://crates.io/crates/$CRATE/0.1.0"
        checkout.publishedTags() shouldBe ""

        checkout.shouldTagWithCommandIn(result.errors)
      }
    }

    // The docs make release deploys tell users to add the crate, whose name is anyone's until it's published.
    "release-check should refuse a release whose Rust crate isn't on crates.io, is yanked there, or isn't tagged" {
      withCheckout { checkout ->
        checkout.stubProgram("curl", CURL_STUB)
        val index = File(checkout.stub, "index")
        val missing = "crates.io doesn't give $CRATE 0.1.0"

        checkout.make(CRATE_CHECK).errors shouldContain missing
        index.writeText(indexLine("0.1.1") + indexLine("0.1.0", yanked = true))
        checkout.make(CRATE_CHECK).errors shouldContain missing
        index.writeText(indexLine("0.1.0") + indexLine("0.1.1"))
        val untagged = checkout.make(CRATE_CHECK)
        untagged.exitCode.shouldNotBeZero()
        untagged.errors shouldContain "origin has no tag $TAG"

        checkout.git("push", "-q", "origin", "HEAD:refs/tags/$TAG")
        checkout.make(CRATE_CHECK).exitCode shouldBe 0
        index.delete().shouldBeTrue()
        checkout.make(CRATE_CHECK).exitCode.shouldNotBeZero()
      }
      recipe(File("Makefile").readText(), "release-check") shouldContain "$(MAKE) --no-print-directory $CRATE_CHECK\n"
    }

    // The docs and release notes a release publishes describe this checkout's agent, which cargo add gives a user only
    // if it's the published version's (December 27 #19). The crate's tests and dev dependencies aren't a user's.
    "release-check should refuse a release whose Rust agent changed since the version it's published at" {
      withCheckout { checkout ->
        checkout.stubProgram("curl", CURL_STUB)
        File(checkout.stub, "index").writeText(indexLine("0.1.0"))
        checkout.commitFile("rust/src/lib.rs", "pub fn run() {}\n")
        // The release's machine may not have the tag that another pushed
        checkout.git("push", "-q", "origin", "HEAD:refs/tags/$TAG")

        checkout.commitFile("rust/src/tests/lib.rs", "// A test\n")
        checkout.commitFile("rust/README.md", "# The agent\n")
        checkout.commitFile(MANIFEST, "$CRATE_MANIFEST\n[dev-dependencies]\nrcgen = \"0.14\"\n")
        checkout.make(CRATE_CHECK).apply { withClue(errors) { exitCode shouldBe 0 } }

        [
          "rust/src/lib.rs" to "pub fn run() {}\npub fn stop() {}\n",
          MANIFEST to CRATE_MANIFEST.replace("version = \"0.1\"", "version = \"0.2\""),
        ].forEach { (path, text) ->
          val published = File(checkout.dir, path).readText()
          checkout.commitFile(path, text)
          val changed = checkout.make(CRATE_CHECK)
          withClue(path) { changed.exitCode.shouldNotBeZero() }
          changed.errors shouldContain "the Rust agent has changed since $TAG"
          changed.errors shouldContain "Change $path"
          checkout.commitFile(path, published)
          checkout.make(CRATE_CHECK).exitCode shouldBe 0
        }
      }
    }

    // cargo's --locked, which the checks, the demo's image build, and the release use, fails on a lock file that gives
    // the crate another version, and CI's rust job, which skips the repository owner's own pull requests, would find it
    // only on develop (December 27 #18). docs/RELEASE.md's steps for the crate's next version change both.
    "each lock file with the crate in it should give the version its Cargo.toml does" {
      val version = CRATE_VERSION.find(File(MANIFEST).readText())?.groupValues?.get(1)
      version shouldNotBe null
      val steps = File("docs/RELEASE.md").readText().substringAfter("- For the next version, ").substringBefore("\n- ")

      ["rust", "demos/rust/app"].forEach { dir ->
        withClue(dir) {
          LOCKED_VERSION.find(File(dir, "Cargo.lock").readText())?.groupValues?.get(1) shouldBe version
          steps shouldContain "`$dir`"
        }
      }
    }
  }

  // Commits this text as the file at [path], under the message "Change <path>".
  private fun ReleaseCheckout.commitFile(
    path: String,
    text: String,
  ) {
    File(dir, path).apply { parentFile.mkdirs() }.writeText(text)
    git("add", path)
    commit("Change $path")
  }

  // Runs the make command that [errors] give, which tags the commit and pushes the tag.
  private fun ReleaseCheckout.shouldTagWithCommandIn(errors: String) {
    val command = Regex("""^ {2}make (_tag-head TAG=\S+)$""", RegexOption.MULTILINE).find(errors)!!
    make(*command.groupValues[1].split(" ").toTypedArray()).exitCode shouldBe 0
    published(TAG) shouldBe head()
  }

  // A checkout with the crate's manifest that CI's rust job passed for, with the stub cargo
  private fun withCheckout(block: (ReleaseCheckout) -> Unit) =
    ReleaseCheckout.with("rust-release", "RUST_VERSION", mapOf(MANIFEST to CRATE_MANIFEST)) { checkout ->
      checkout.stubProgram("cargo", CARGO_STUB)
      checkout.jobs("ci.yml/build failure", "ci.yml/rust success")
      block(checkout)
    }

  companion object {
    private const val CRATE = "prometheus-proxy-agent"
    private const val MANIFEST = "rust/Cargo.toml"
    private const val VERSION = ReleaseCheckout.VERSION
    private const val TAG = "rust/$VERSION"
    private const val PUBLISH = "publish -p $CRATE --locked --all-features --target-dir target"

    private const val CRATE_CHECK = "_check-rust-crate"

    // The crate's version, the first in its Cargo.toml, and in a Cargo.lock
    private val CRATE_VERSION = Regex("""(?m)^version = "([^"]+)"$""")
    private val LOCKED_VERSION = Regex("""name = "$CRATE"\nversion = "([^"]+)"""")

    // A version's line of the crate's file in crates.io's index
    private fun indexLine(
      version: String,
      yanked: Boolean = false,
    ) = """{"name":"$CRATE","vers":"$version","deps":[{"name":"tokio","req":"^1"}],"yanked":$yanked,"v":2}""" + "\n"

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

    // curl of the crate's file in crates.io's index: $STUB_DIR/index, or the failure -f gives a crate it doesn't have
    private val CURL_STUB =
      $$"""
      #!/bin/sh
      case "$*" in *" https://index.crates.io/pr/om/prometheus-proxy-agent") ;; *) echo "stub curl: $*" >&2; exit 2 ;; esac
      [ -f "$STUB_DIR/index" ] || { echo "curl: (22) The requested URL returned error: 404" >&2; exit 22; }
      cat "$STUB_DIR/index"
      """.trimIndent() + "\n"
  }
}

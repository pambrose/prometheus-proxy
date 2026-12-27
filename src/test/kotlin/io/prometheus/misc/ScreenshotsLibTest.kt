@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// Each demo's bin/screenshots.sh sources bin/screenshots-lib.sh, the code the screenshot scripts share. This runs it in
// bash, in a copy of the repository's layout with a stub demo, and with stubs on the PATH for the programs it calls,
// for what the November 28 review of the demo scripts found it getting wrong.
class ScreenshotsLibTest : StringSpec() {
  // How a run ended: its exit code, its output, and what it left in build/screenshots.
  private class Run(
    val exitCode: Int,
    val output: String,
    val leftInBuild: List<String>,
  )

  init {
    // A CHROME that named nothing usable was passed over without a word, for another Chrome or for none.
    "a CHROME that names no program should fail, rather than be passed over" {
      bash("check_tools", env = mapOf("CHROME" to "/no/such/chrome")).apply {
        exitCode shouldBe 1
        output shouldContain "CHROME is '/no/such/chrome', which is neither an executable file nor a program"
      }
      // A directory, such as the .app bundle around macOS's Chrome, isn't one either.
      bash($$"mkdir Chrome.app; CHROME=\"$PWD/Chrome.app\" check_tools").apply {
        exitCode shouldBe 1
        output shouldContain "which is neither an executable file nor a program on the PATH"
      }
      bash($$"check_tools; echo \"$CHROME_BIN\"", env = mapOf("CHROME" to "chrome")).apply {
        withClue(output) { exitCode shouldBe 0 }
        output.trim() shouldBe "chrome"
      }
    }

    // Each demo's make screenshots runs check_tools in a bash -c with no set -e, where find_chrome's failure, in a
    // command substitution, ended only the subshell.
    "check_tools should end a caller without set -e when Chrome isn't there" {
      bash("check_tools && echo passed", errexit = false, env = mapOf("CHROME" to "/no/such/chrome")).apply {
        exitCode shouldBe 1
        output shouldNotContain "passed"
      }
    }

    "every curl should give up after a time" {
      bash("curl -fsS http://localhost/").apply {
        withClue(output) { exitCode shouldBe 0 }
        output.trim() shouldBe "--max-time 10 -fsS http://localhost/"
      }
    }

    // In mktemp's $TMPDIR, Ubuntu's Chromium, a snap with a /tmp of its own, couldn't write a shot.
    "the shots should be taken in build/screenshots, which the exit trap clears" {
      val script = $$"""answers() { :; }; start_shots http://localhost/; echo "$WORK"; touch "$WORK/a.png""""
      bash(script, env = mapOf("CHROME" to "chrome")).apply {
        withClue(output) { exitCode shouldBe 0 }
        output.trim() shouldStartWith "build/screenshots/fake."
        leftInBuild.shouldBeEmpty()
      }
    }

    // A Chrome that failed ended the script under set -e without a word, and left its profile in $TMPDIR.
    "a capture that writes no shot should say so, with what Chrome said, even over an old shot" {
      val script =
        $$"""echo old >"$WORK/a.png"; (capture http://x/ "$WORK/a.png" dark) || echo "failed: $?"; ls "$WORK""""
      bash(script, env = mapOf("CHROME_MODE" to "fail")).apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldContain "[ERROR] cannot write the screenshot"
        output shouldContain "Error: Chrome wrote no screenshot for http://x/, and exited with status 1"
        output shouldContain "failed: 1"
        // Neither the old shot nor the profile is left.
        output shouldNotContain "a.png"
        output shouldNotContain "profile."
      }
      // Whether Chrome wrote the shot decides, whatever its status.
      val written = $$"""capture http://x/ "$WORK/a.png" light; cat "$WORK/a.png""""
      bash(written, env = mapOf("CHROME_MODE" to "status")).apply {
        withClue(output) { exitCode shouldBe 0 }
        output.trim() shouldBe "png"
      }
    }

    // A page that never finished loading held a capture, and the run, for ever.
    "a capture that runs past CAPTURE_SECS should be stopped, and fail" {
      bash($$"CAPTURE_SECS=1; capture http://x/ \"$WORK/a.png\" dark", env = mapOf("CHROME_MODE" to "hang")).apply {
        exitCode shouldBe 1
        output shouldContain "Error: Chrome took more than 1s to capture http://x/, and was stopped"
      }
    }

    // release_relay sent a TERM and waited for Chrome with no limit, which a Chrome that lost the TERM, as one still
    // starting can, held for ever. A Chrome that takes the TERM goes at once; one that doesn't, 5 seconds on.
    "release_relay should stop hold_relay's Chrome, even one that ignores a TERM" {
      ["hang" to 2, "deaf" to 7].forEach { (mode, limit) ->
        withClue(mode) {
          val script =
            $$"""
            export CHROME_READY="$WORK/ready"
            chrome >/dev/null 2>&1 &
            RELAY_PID=$!; pid=$RELAY_PID
            RELAY_PROFILE="$WORK/relay-profile"; mkdir "$RELAY_PROFILE"
            until [[ -e $CHROME_READY ]]; do sleep 0.1; done
            start=$SECONDS; release_relay; echo "released in $((SECONDS - start))s"
            if kill -0 "$pid" 2>/dev/null; then echo running; else echo gone; fi
            [[ -z "$RELAY_PID" && ! -e "$RELAY_PROFILE" ]] && echo cleared
            """.trimIndent()
          bash(script, env = mapOf("CHROME_MODE" to mode)).apply {
            withClue(output) { exitCode shouldBe 0 }
            val secs = requireNotNull(Regex("""released in (\d+)s""").find(output)).groupValues[1].toInt()
            (secs <= limit).shouldBeTrue()
            output shouldContain "gone\ncleared"
          }
        }
      }
    }

    // Grafana's refresh every 5 seconds ran twice in the virtual time a shot gives it, which takes about a second, so
    // the last one's graphs ended 10 seconds past Prometheus's last scrape, and their rates fell at the right edge.
    "a Grafana pane should be drawn once, with no refresh in the virtual time a shot gives it" {
      val script =
        $$"""
        SCREENS_URL=http://localhost/screens; THEMES=(dark); capture() { echo "$1 $4"; }
        shoot_screens a "proxy/paths+$(grafana_pane bakery 5m)"
        """.trimIndent()
      bash(script).apply {
        withClue(output) { exitCode shouldBe 0 }
        val (url, timing) = output.trim().split(" ")
        url shouldBe
          "http://localhost/screens#proxy/paths+grafana/d/bakery?orgId=1&kiosk&from=now-5m&to=now&refresh=30s&theme=dark"
        val refresh = requireNotNull(Regex("""refresh=(\d+)s""").find(url)).groupValues[1].toInt().seconds
        val virtualTime = timing.toInt().milliseconds
        refresh shouldBeGreaterThan virtualTime
        // At 15 seconds, one shot in four had a graph Chrome hadn't painted yet, which no later draw made up for.
        virtualTime shouldBeGreaterThan 25.seconds
      }
    }

    "each demo's script should take its links to Grafana from grafana_pane" {
      val scripts = File(DEMOS_DIR).listFiles().orEmpty().map { File(it, "bin/screenshots.sh") }.filter { it.isFile }
      scripts.shouldNotBeEmpty()
      scripts.forEach { script ->
        withClue(script.path) {
          script.readLines().filter { "grafana/d/" in it && !it.trimStart().startsWith("#") }.shouldBeEmpty()
        }
      }
    }

    // demo.sh's reason for a failure went to /dev/null, so a scene ended the run after its heading with none.
    "run_demo should keep a command quiet, and print what a failed one said" {
      bash("run_demo recover; echo done", demo = "echo noise; echo more noise >&2").apply {
        withClue(output) { exitCode shouldBe 0 }
        output.trim() shouldBe "done"
      }
      val failing = "echo started; echo 'Error: no such service' >&2; exit 2"
      bash("run_demo outage; echo not reached", demo = failing).apply {
        exitCode shouldBe 1
        output shouldContain "started\nError: no such service\nError: ./demo.sh outage failed"
        output shouldNotContain "not reached"
      }
      bash("run_demo reset || echo kept going", demo = "exit 1").output shouldContain "kept going"
    }

    "wait_for_history should wait at least its limit for Grafana's graphs, or not at all when told to skip it" {
      val script =
        $$"""
        check() { echo "waited up to $WAIT_SECS"; }
        wait_for_history "Waiting for the graphs" 200 "some scrapes" check
        echo "then $WAIT_SECS"
        """.trimIndent()
      bash(script).output.apply {
        this shouldContain "Waiting for the graphs"
        this shouldContain "waited up to 200\nthen 150"
      }
      bash(script, env = mapOf("WAIT_SECS" to "400")).output shouldContain "waited up to 400"
      bash(script, env = mapOf("SKIP_HISTORY_WAIT" to "1")).output.apply {
        this shouldContain "SKIP_HISTORY_WAIT=1"
        this shouldNotContain "waited"
      }
    }

    // up-local, a prerequisite, built for minutes before bin/screenshots.sh found a tool missing.
    "each demo's make screenshots should check the tools before up-local's build" {
      val demos = File(DEMOS_DIR).listFiles { file -> File(file, "Makefile").isFile }.orEmpty().toList()
      demos.shouldNotBeEmpty()
      demos.forEach { demo ->
        withClue(demo.name) {
          val target = requireNotNull(SCREENSHOTS_TARGET.find(File(demo, "Makefile").readText()))
          target.groupValues[1].trim() shouldBe ""
          val recipe = target.groupValues[2].lines().filter { it.isNotBlank() }
          recipe.size shouldBe 3
          recipe[0] shouldContain "check_tools"
          recipe[1] shouldContain "up-local"
          recipe[2] shouldContain "./bin/screenshots.sh"
          // The check as the recipe runs it, from the demo's directory, which fails for a missing Chrome and passes
          // with the tools there.
          val check = recipe[0].removePrefix("\t@").replace("$(DEMO_DIR)", demo.absolutePath)
          shell(check, mapOf("CHROME" to "/no/such/chrome")) shouldBe 1
          shell(check, mapOf("CHROME" to "chrome")) shouldBe 0
        }
      }
    }
  }

  // Runs [script] in bash, under set -euo pipefail unless not [errexit], once it has sourced a copy of
  // bin/screenshots-lib.sh in a new directory laid out as the repository is, with DEMO_DIR its demos/fake, whose
  // demo.sh runs [demo], WORK a directory in it, and CHROME_BIN the stub chrome. Its stubs of chrome, magick, cwebp,
  // and curl come first on the PATH, and [env] adds to its environment. Paths in the output are from the directory.
  private fun bash(
    script: String,
    errexit: Boolean = true,
    demo: String = "exit 0",
    env: Map<String, String> = emptyMap(),
  ): Run {
    val root = createTempDirectory("screenshots-lib").toFile()
    try {
      File(LIB).copyTo(File(root, LIB))
      stub(File(root, "demos/fake"), "demo.sh", demo)
      val prelude =
        (if (errexit) "set -euo pipefail; " else "") +
          $$"""DEMO_DIR="$PWD/demos/fake"; source $$LIB; """ +
          $$"""WORK="$(mktemp -d "$PWD/work.XXXXXX")"; CHROME_BIN=chrome; """
      val (exitCode, output) = run(ProcessBuilder("bash", "-c", prelude + script).directory(root), root, env)
      val left = File(root, "build/screenshots").list().orEmpty().toList()
      return Run(exitCode, output.replace("${root.canonicalPath}/", "").replace("${root.path}/", ""), left)
    } finally {
      root.deleteRecursively()
    }
  }

  // Runs a command in sh, with the stubs first on the PATH and [env] added to its environment: its exit code.
  private fun shell(
    command: String,
    env: Map<String, String>,
  ): Int {
    val root = createTempDirectory("screenshots-check").toFile()
    try {
      val (exitCode, output) = run(ProcessBuilder("sh", "-c", command), root, env)
      return exitCode.also { if (it != 0) println(output) }
    } finally {
      root.deleteRecursively()
    }
  }

  // Starts a process with the stubs, written under root, first on its PATH, and [env] added to its environment, and
  // waits for it: its exit code and output.
  private fun run(
    builder: ProcessBuilder,
    root: File,
    env: Map<String, String>,
  ): Pair<Int, String> {
    val stubs = File(root, "stubs")
    stub(stubs, "chrome", STUB_CHROME)
    stub(stubs, "magick", "exit 0")
    stub(stubs, "cwebp", "exit 0")
    stub(stubs, "curl", "echo \"$@\"")
    val process =
      builder
        .redirectErrorStream(true)
        .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
        .apply {
          val environment = environment()
          environment.keys.removeAll(["CHROME", "CHROME_MODE", "WAIT_SECS", "MAKEFLAGS", "MAKELEVEL", "MFLAGS"])
          environment["PATH"] = stubs.path + File.pathSeparator + environment["PATH"].orEmpty()
          environment.putAll(env)
        }.start()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    process.waitFor(TIMEOUT_SECS, TimeUnit.SECONDS).shouldBeTrue()
    return process.exitValue() to output
  }

  private fun stub(
    dir: File,
    name: String,
    body: String,
  ) = File(dir.apply { mkdirs() }, name).apply {
    writeText("#!/bin/sh\n$body\n")
    setExecutable(true).shouldBeTrue()
  }

  companion object {
    private const val LIB = "bin/screenshots-lib.sh"
    private const val DEMOS_DIR = "demos"
    private const val TIMEOUT_SECS = 30L

    // A demo Makefile's screenshots target: its prerequisites, then its recipe.
    private val SCREENSHOTS_TARGET = Regex("""(?m)^screenshots:(.*)\n((?:\t.*\n?)+)""")

    // Headless Chrome, as capture runs it, by CHROME_MODE: it writes the shot (the default), fails without one,
    // writes it and exits with a status, hangs, or hangs ignoring a TERM. Where CHROME_READY names a file, a hanging
    // one makes it once it's running as it will.
    private val STUB_CHROME =
      $$"""
      for arg in "$@"; do
        case "$arg" in --screenshot=*) png="${arg#--screenshot=}" ;; esac
      done
      case "${CHROME_MODE:-}" in
        fail) echo "[ERROR] cannot write the screenshot" >&2; exit 1 ;;
        status) echo png >"$png"; exit 3 ;;
        hang) [ -z "${CHROME_READY:-}" ] || : >"$CHROME_READY"; exec sleep 30 ;;
        deaf) trap '' TERM; [ -z "${CHROME_READY:-}" ] || : >"$CHROME_READY"; while :; do sleep 1; done ;;
        *) echo png >"$png" ;;
      esac
      """.trimIndent()
  }
}

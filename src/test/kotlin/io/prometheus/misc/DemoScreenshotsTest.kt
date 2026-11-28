/*
 * Copyright © 2026 Paul Ambrose
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory

// The root Makefile's make screenshots runs bin/screenshots-all.sh, which starts each demo in turn, since they share
// the :local images and this checkout's Gradle build, and takes every demo's screenshots at once. This runs the script
// in a copy of the repository's layout, with stub demos, a stub make, and stub tools, and checks the order it starts
// the demos in, that their shots overlap, and how it reports a demo that fails.
class DemoScreenshotsTest : StringSpec() {
  // How a run ended: its exit code, its output, the calls the stubs recorded, in order, and each demo's log, by demo.
  private class Run(
    val exitCode: Int,
    val output: String,
    val calls: List<String>,
    val logs: Map<String, String>,
  ) {
    val errors: List<String> get() = output.lines().filter { it.startsWith("Error: ") }

    fun log(demo: String) = logs[demo].orEmpty()
  }

  init {
    "make screenshots should start the demos one at a time and take their shots at once" {
      val run = screenshots(listOf("one", "two"), barrier = true)
      withClue(run.output) {
        run.exitCode shouldBe 0
        run.calls.filter { it.startsWith("up ") } shouldBe
          listOf("up one start", "up one end", "up two start", "up two end")
        run.calls.indexOf("shots one start") shouldBeGreaterThan run.calls.indexOf("up one end")
        run.calls.indexOf("shots two start") shouldBeGreaterThan run.calls.indexOf("up two end")
        // Each demo's shots wait for the other's to begin, which they'd wait for in vain one after another.
        run.calls shouldContainAll listOf("shots one end", "shots two end")
        run.log("one") shouldContain "one is up"
        run.log("one") shouldContain "shooting one"
        run.output shouldContain "Every demo's screenshots are taken"
      }
    }

    "a demo that fails to start or to take its shots should fail the run, and not stop the rest" {
      val run = screenshots(listOf("one", "two", "three"), failUp = setOf("two"), failShots = setOf("three"))
      withClue(run.output) {
        run.exitCode shouldBe 1
        run.calls shouldContain "shots one end"
        run.calls shouldNotContain "shots two start"
        run.calls shouldContain "shots three start"
        run.errors shouldBe
          listOf(
            "Error: two didn't start; see build/screenshots/two.log",
            "Error: three's screenshots failed; see build/screenshots/three.log",
          )
      }
    }

    "a demo with no screenshots script should stop the run before any demo starts" {
      val run = screenshots(listOf("one", "nope"), missing = setOf("nope"))
      withClue(run.output) {
        run.exitCode shouldBe 1
        run.errors shouldBe listOf("Error: demos/nope has no bin/screenshots.sh")
        run.calls.shouldBeEmpty()
      }
    }

    "the Makefile's DEMOS should list every demo, and make screenshots should take theirs" {
      val makefile = File(MAKEFILE).readText()
      val listed =
        requireNotNull(DEMOS_LIST.find(makefile)) { "no DEMOS in the Makefile" }
          .groupValues[1]
          .split(' ')
          .filter { it.isNotBlank() }
      val demos =
        File(DEMOS_DIR)
          .listFiles { file -> File(file, "demo.sh").isFile }
          .orEmpty()
          .map { it.name }
      listed.sorted() shouldBe demos.sorted()
      listed.forEach { demo ->
        withClue(demo) { File(DEMOS_DIR, "$demo/$DEMO_SCRIPT").canExecute().shouldBeTrue() }
      }
      val recipe = requireNotNull(SCREENSHOTS_RECIPE.find(makefile)) { "no screenshots target in the Makefile" }
      recipe.groupValues[1] shouldContain """DEMOS="$(DEMOS)""""
      // make -n runs a recipe line that names $(MAKE), as a recursive make's, so make -n screenshots would take them.
      recipe.groupValues[1] shouldNotContain "$(MAKE)"
    }
  }

  // Runs bin/screenshots-all.sh on these demos in a copy of the layout. Each demo's start and shots record when they
  // begin and end; with barrier, each demo's shots wait for every other demo's to begin. A demo in failUp fails to
  // start, one in failShots fails its shots, and one in missing has no screenshots script.
  private fun screenshots(
    demos: List<String>,
    barrier: Boolean = false,
    failUp: Set<String> = emptySet(),
    failShots: Set<String> = emptySet(),
    missing: Set<String> = emptySet(),
  ): Run {
    val root = createTempDirectory("screenshots-all").toFile()
    try {
      listOf(SCRIPT, LIB).forEach { File(it).copyTo(File(root, it)) }
      val tools = File(root, "tools").apply { mkdirs() }
      listOf("magick", "cwebp", "chrome").forEach { tool(tools, it, "exit 0") }
      tool(tools, "make", STUB_MAKE)
      demos.forEach { demo ->
        val dir = File(root, "demos/$demo").apply { mkdirs() }
        if (demo !in missing) tool(File(dir, "bin").apply { mkdirs() }, "screenshots.sh", STUB_SHOTS)
        if (demo in failUp) File(dir, "fail-up").createNewFile()
        if (demo in failShots) File(dir, "fail-shots").createNewFile()
      }
      val calls = File(root, "calls.log")
      val process =
        ProcessBuilder("bash", File(root, SCRIPT).path)
          .redirectErrorStream(true)
          .apply {
            environment().keys.removeAll(listOf("MAKEFLAGS", "MAKELEVEL", "MFLAGS", "LOG_DIR", "WAIT_SECS"))
            environment()["PATH"] = "${tools.path}${File.pathSeparator}${System.getenv("PATH")}"
            environment()["DEMOS"] = demos.joinToString(" ")
            environment()["MAKE"] = File(tools, "make").path
            environment()["CHROME"] = File(tools, "chrome").path
            environment()["CALLS"] = calls.path
            environment()["BARRIER"] = if (barrier) demos.joinToString(" ") else ""
          }.start()
      val output = process.inputStream.bufferedReader().use { it.readText() }
      process.waitFor(TIMEOUT_SECS, TimeUnit.SECONDS).shouldBeTrue()
      val recorded = if (calls.isFile) calls.readLines() else emptyList()
      val logs =
        File(root, "build/screenshots")
          .listFiles()
          .orEmpty()
          .associate { it.nameWithoutExtension to it.readText() }
      return Run(process.exitValue(), output, recorded, logs)
    } finally {
      root.deleteRecursively()
    }
  }

  private fun tool(
    dir: File,
    name: String,
    body: String,
  ) = File(dir, name).apply {
    writeText("#!/usr/bin/env bash\n$body\n")
    setExecutable(true)
  }

  companion object {
    private const val MAKEFILE = "Makefile"
    private const val DEMOS_DIR = "demos"
    private const val DEMO_SCRIPT = "bin/screenshots.sh"
    private const val SCRIPT = "bin/screenshots-all.sh"
    private const val LIB = "bin/screenshots-lib.sh"
    private const val TIMEOUT_SECS = 60L
    private val DEMOS_LIST = Regex("""(?m)^DEMOS := (.*)$""")
    private val SCREENSHOTS_RECIPE = Regex("""(?m)^screenshots:.*\n(\t.*)$""")

    // make --no-print-directory -C <demo's directory> up-local: records the start, and fails for a demo with fail-up.
    private val STUB_MAKE =
      """
      [[ "${'$'}4" == up-local ]] || { echo "unexpected make ${'$'}*"; exit 2; }
      demo="${'$'}(basename "${'$'}3")"
      echo "up ${'$'}demo start" >>"${'$'}CALLS"
      sleep 0.2
      echo "${'$'}demo is up"
      echo "up ${'$'}demo end" >>"${'$'}CALLS"
      [[ ! -e "${'$'}3/fail-up" ]]
      """.trimIndent()

    // A demo's bin/screenshots.sh, run from its demo's directory: records its shots, waits for every demo in BARRIER to
    // begin its own, and fails for a demo with fail-shots.
    private val STUB_SHOTS =
      """
      demo="${'$'}(basename "${'$'}PWD")"
      echo "shots ${'$'}demo start" >>"${'$'}CALLS"
      echo "shooting ${'$'}demo"
      touch "${'$'}CALLS.${'$'}demo"
      for other in ${'$'}BARRIER; do
        for ((i = 0; i < 100; i++)); do [[ -e "${'$'}CALLS.${'$'}other" ]] && break; sleep 0.1; done
        [[ -e "${'$'}CALLS.${'$'}other" ]] || { echo "shot without ${'$'}other"; exit 3; }
      done
      echo "shots ${'$'}demo end" >>"${'$'}CALLS"
      [[ ! -e fail-shots ]]
      """.trimIndent()
  }
}

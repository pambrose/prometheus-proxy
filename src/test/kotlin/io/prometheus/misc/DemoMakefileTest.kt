@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory

// Each demo's Makefile runs the demo's scripts from the demo's directory, which it works out from where it is itself,
// since make can be run from elsewhere. make's functions take a path with a space for two paths, which once left a
// clone in a folder such as "My Projects" with no demo that started. This runs every Makefile in a copy of the
// repository's layout in such a folder, with stand-ins for the scripts that print the directory they ran in.
class DemoMakefileTest : StringSpec() {
  private val demos by lazy {
    File("demos")
      .listFiles()
      .orEmpty()
      .filter { File(it, "Makefile").isFile }
      .map { it.name }
      .sorted()
  }

  // GNU make under both of its names, since macOS's make is 3.81, and its gmake, where there is one, 4.
  private val makes by lazy {
    ["make"] + ["gmake"].filter { name ->
      System.getenv("PATH").split(File.pathSeparator).any { File(it, name).canExecute() }
    }
  }

  init {
    "a demo's make should find the demo in a clone whose path has a space, wherever it's run from" {
      demos.shouldNotBeEmpty()
      inClone { clone ->
        demos.forEach { demo ->
          val dir = File(clone, "demos/$demo")
          val ways: List<Pair<File, List<String>>> =
            [
              dir to [],
              clone to ["-C", "demos/$demo"],
              clone to ["-f", "demos/$demo/Makefile"],
              clone.parentFile to ["-C", dir.path],
            ]
          for (make in makes) {
            for ((from, options) in ways) {
              make(from, [make] + options + TARGETS) shouldBe RAN.map { "$it in $dir" }
            }
          }
        }
      }
    }

    "the root's make demos-up should find every demo in a clone whose path has a space" {
      inClone { clone ->
        makes.forEach { make ->
          make(clone, [make, "demos-up"]).sorted() shouldBe demos.map { "demo.sh up in ${File(clone, "demos/$it")}" }
        }
      }
    }
  }

  // Gives [block] a copy of the repository's Makefiles, with stand-ins for the demos' scripts, in a path with a space.
  private fun inClone(block: (File) -> Unit) {
    val root = createTempDirectory("demo-makefile").toRealPath().toFile()
    try {
      val clone = File(root, "My Projects/prometheus-proxy")
      (["Makefile", "gradle.properties", "gradle/libs.versions.toml"] + demos.map { "demos/$it/Makefile" }).forEach {
        File(it).copyTo(File(clone, it))
      }
      standIn(File(clone, "bin/screenshots-lib.sh"), $$"check_tools() { echo \"check_tools in $(pwd -P)\"; }")
      demos.forEach { demo ->
        standIn(File(clone, "demos/$demo/demo.sh"), $$"echo \"demo.sh $* in $(pwd -P)\"")
        standIn(File(clone, "demos/$demo/bin/screenshots.sh"), $$"echo \"screenshots.sh in $(pwd -P)\"")
      }
      block(clone)
    } finally {
      root.deleteRecursively()
    }
  }

  private fun standIn(
    script: File,
    body: String,
  ) {
    script.parentFile.mkdirs()
    script.writeText("#!/usr/bin/env bash\n$body\n")
    script.setExecutable(true).shouldBeTrue()
  }

  // The lines the stand-ins printed, in order, as this make command ran them in this directory. A parent make's flags
  // are left out, since the build can run under one (make ci-build).
  private fun make(
    from: File,
    command: List<String>,
  ): List<String> {
    val process =
      ProcessBuilder(command)
        .directory(from)
        .redirectErrorStream(true)
        .apply { environment().keys.removeAll(["MAKEFLAGS", "MAKELEVEL", "MFLAGS"]) }
        .start()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    process.waitFor(TIMEOUT_SECS, TimeUnit.SECONDS).shouldBeTrue()
    withClue("${command.joinToString(" ")}, in $from:\n$output") { process.exitValue() shouldBe 0 }
    return output.lines().filter { STAND_IN_LINE.containsMatchIn(it) }
  }

  companion object {
    private const val TIMEOUT_SECS = 60L

    // Between them, these run a demo's scripts in each way its recipes do, and what they run.
    private val TARGETS: List<String> = ["up", "screenshots"]
    private val RAN = ["demo.sh up", "check_tools", "demo.sh up-local", "screenshots.sh"]
    private val STAND_IN_LINE = Regex("""^(demo\.sh|check_tools|screenshots\.sh)\b.* in /""")
  }
}

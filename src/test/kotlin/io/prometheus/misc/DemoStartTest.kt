@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory

// What each compose demo's make up does once it has chosen a release or this checkout, a choice DemoReleaseGateTest
// checks: its start_demo, run in a copy of its script and of bin/demo-lib.sh, so a docker/.env it writes isn't the
// checkout's, with stubs for docker and the build tools that record each call. The Kubernetes demo has no compose
// services, so its start is its own.
class DemoStartTest : StringSpec() {
  private class Demo(
    val dir: File,
  ) {
    val name: String get() = dir.name
    val script: String by lazy { File(dir, "demo.sh").readText() }
    val compose: String by lazy { File(dir, COMPOSE_FILE).readText() }
    val runsGrafana: Boolean get() = "\n  grafana:\n" in compose
  }

  // The Grafana container before compose brings the demo up, and after, each a container's ID, or "" for none.
  private enum class Grafana(
    val before: String,
    val after: String,
  ) {
    KEPT("grafana1", "grafana1"),
    REPLACED("grafana1", "grafana2"),
    CREATED("", "grafana1"),
  }

  private val demos by lazy {
    File("demos").listFiles().orEmpty().filter { File(it, COMPOSE_FILE).isFile }.sorted().map { Demo(it) }
  }

  init {
    // Noted too late, neither would fail: old images would pile up, and Grafana would keep showing its old dashboards.
    "a demo's start should note its images and its Grafana before it changes any, then reload and remove the old" {
      demos.shouldNotBeEmpty()
      demos.forEach { demo ->
        ["", RELEASE].forEach { release ->
          withClue("${demo.name} ${release.ifEmpty { "from the checkout" }}") {
            val calls = start(demo, Grafana.KEPT, release)
            val changes = calls.filter { call -> CHANGES.any { it in call } }
            val before = calls.takeWhile { it != changes.first() }
            val after = calls.takeLastWhile { " up " !in it }

            before.count { it.startsWith("docker $IMAGE_IDS") } shouldBe 1
            after.count { it.endsWith("kill --signal SIGHUP prometheus") } shouldBe 1
            after shouldContain "docker image rm $OLD_IMAGE"
            if (demo.runsGrafana) {
              before.count { it.endsWith("ps --quiet grafana") } shouldBe 1
              after.count { it.endsWith("restart grafana") } shouldBe 1
            }
          }
        }
      }
    }

    "a demo's start should leave alone a Grafana it has just created, which read its files as they are" {
      demos.count { it.runsGrafana } shouldBeGreaterThan 1
      demos.forEach { demo ->
        [Grafana.CREATED, Grafana.REPLACED].forEach { grafana ->
          withClue("${demo.name} $grafana") {
            start(demo, grafana, RELEASE).filter { it.endsWith("restart grafana") }.shouldBeEmpty()
          }
        }
      }
    }

    // The copies five of the demos had of these had drifted apart.
    "a demo's script should leave the steps of make up that every demo takes to bin/demo-lib.sh" {
      demos.forEach { demo ->
        withClue(demo.name) {
          val code = demo.script.lines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
          code shouldContain "\n  bring_up "
          SHARED_STEPS.filter { Regex("""\b$it\b""").containsMatchIn(code) }.shouldBeEmpty()
          Regex("""(?m)^cmd_up(_local)?\(\)""").findAll(code).map { it.value }.toList().shouldBeEmpty()
        }
      }
    }
  }

  // The commands [demo]'s start_demo runs, in order, given [release], or from the checkout with none, each with its
  // program first, up to its waits for the demo's URLs. Its two images are $OLD_IMAGE and another, which nothing tags
  // once it's up.
  private fun start(
    demo: Demo,
    grafana: Grafana,
    release: String,
  ): List<String> {
    val root = createTempDirectory("demo-start").toFile()
    try {
      val files = LIBRARY_FILES + ["demo.sh", COMPOSE_FILE].map { "demos/${demo.name}/$it" }
      files.forEach { File(it).copyTo(File(root, it)) }
      val log = File(root, "calls.log")
      (BUILD_TOOLS.associateWith { "" } + mapOf("docker" to DOCKER, "java" to JAVA)).forEach { (name, body) ->
        // The wrapper is the checkout's, and the rest are on the PATH.
        File(root, if (name == "gradlew") name else "stubs/$name").apply {
          parentFile.mkdirs()
          writeText("#!/bin/sh\n" + $$"""echo "$$name $*" >>"$CALLS"""" + "\n$body\n")
          setExecutable(true).shouldBeTrue()
        }
      }
      val process =
        ProcessBuilder("bash", "-c", HARNESS)
          .redirectErrorStream(true)
          .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
          .apply {
            val env = environment()
            env.keys.removeAll(["JAVA_HOME", "MAKEFLAGS", "MAKELEVEL", "MFLAGS"])
            env["PATH"] = File(root, "stubs").path + File.pathSeparator + env["PATH"].orEmpty()
            env["MAKE"] = "make"
            env["DEMO_SH"] = File(root, "demos/${demo.name}/demo.sh").path
            env["RELEASE"] = release
            env["CALLS"] = log.path
            env["UP"] = File(root, "up").path
            env["GRAFANA_BEFORE"] = grafana.before
            env["GRAFANA_AFTER"] = grafana.after
          }.start()
      val output = process.inputStream.bufferedReader().use { it.readText() }
      process.waitFor(TIMEOUT_SECS, TimeUnit.SECONDS).shouldBeTrue()
      withClue(output) { process.exitValue() shouldBe 0 }
      return log.readLines()
    } finally {
      root.deleteRecursively()
    }
  }

  companion object {
    private const val COMPOSE_FILE = "docker/compose.yml"
    private const val RELEASE = "9.9.9"
    private const val TIMEOUT_SECS = 60L
    private const val IMAGE_IDS = "image inspect -f {{.Id}}"
    private const val OLD_IMAGE = "old1"

    // What a demo's script reads outside its directory
    private val LIBRARY_FILES =
      ["bin/demo-lib.sh", "gradle.properties"] + ["ca.pem", "server1.pem", "server1.key"].map { "testing/certs/$it" }
    private val BUILD_TOOLS = ["gradlew", "make", "mvn"]

    // What changes an image or a container
    private val CHANGES = ["gradlew ", "make ", "mvn ", "docker pull ", "docker tag ", " build ", " up "]

    // What bring_up does around a demo's own part, and the notes it takes first
    private val SHARED_STEPS = ["image_ids", "remove_untagged", "reload_configs", "save_ports"]

    private const val JAVA = """echo 'openjdk version "25.0.1"' >&2"""

    // A docker with the demo's images, and a Grafana that's the one after once compose has brought the demo up
    private val DOCKER =
      $$"""
      case "$*" in
      "$$IMAGE_IDS "*) printf '$$OLD_IMAGE\nold2\n' ;;
      *" up "*) touch "$UP" ;;
      *"ps --quiet grafana") if [ -f "$UP" ]; then echo "$GRAFANA_AFTER"; else echo "$GRAFANA_BEFORE"; fi ;;
      *"ps --quiet "*) echo running1 ;;
      esac
      """.trimIndent()

    // What a demo does once it's up, stubbed: its waits, and what puts its scenarios' changes back.
    private val HARNESS =
      $$"""
      set -euo pipefail
      source "$DEMO_SH" help >/dev/null
      for step in wait_for wait_until print_urls reset_wan reset_demo send_home set_sensor; do
        eval "$step() { :; }"
      done
      start_demo ${RELEASE:+"$RELEASE"}
      """.trimIndent()
  }
}

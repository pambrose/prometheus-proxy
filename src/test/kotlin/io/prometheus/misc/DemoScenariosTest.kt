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
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory

// The scenarios of the basics, Ktor, Spring Boot, and plain Kotlin demos, each demo.sh's own functions, run in bash
// with docker and curl stubbed on the PATH, for what the November 28 review of the demo scripts found them getting
// wrong. Nothing reaches a real Docker or a port.
class DemoScenariosTest : StringSpec() {
  // How the script ended, what it printed, and the docker commands it ran, each as docker was given it.
  private class Run(
    val exitCode: Int,
    val output: String,
    val dockerCalls: List<String>,
  ) {
    fun called(text: String) = dockerCalls.any { text in it }
  }

  init {
    // Part 9 opens agent-rogue's tab on the screens page, which comes only while the agent is connected, and only part
    // 8 started it.
    "a basics tour that begins at part 9 should start agent-rogue first, and wait until it's connected" {
      runDemo("basics", "$TOUR_STUBS; cmd_tour 9", curl = ROGUE_THIRD_TIME).apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldContain "Starting agent-rogue"
        dockerCalls.filter { " up " in it }.map { it.substringAfter("compose.yml ") } shouldContainExactly
          listOf("--profile rogue up --detach --no-deps agent-rogue")
        output shouldContain "discovery asked 3 times"
      }
      runDemo("basics", "$TOUR_STUBS; cmd_tour 8", curl = ROGUE_THIRD_TIME).apply {
        withClue(output) { exitCode shouldBe 0 }
        called(" up ") shouldBe false
      }
    }

    "basics' logs should follow the services only a scenario starts too" {
      runDemo("basics", "main logs").called("--profile rogue --profile duplicate logs --follow").shouldBeTrue()
    }

    // RHEL 8's curl, 7.61, and Ubuntu 20.04's, 7.68, predate --fail-with-body, which came in 7.76.
    "the Ktor demo's knobs should work with a curl that has no --fail-with-body" {
      runDemo("ktor", "main rush", curl = OLD_CURL).apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldContain "A rush: customers now order three times as often"
      }
      runDemo("ktor", "shop '/admin/baristas?count=99'", curl = OLD_CURL).apply {
        exitCode shouldBe 1
        output shouldContain "the coffee shop refused /admin/baristas?count=99: count must be from 1 to 12"
      }
      runDemo("ktor", "shop '/admin/machine?broken=x'", curl = OLD_CURL).apply {
        exitCode shouldBe 1
        output shouldContain "the coffee shop refused /admin/machine?broken=x: it answered 503"
      }
      runDemo("ktor", "main calm").apply {
        exitCode shouldBe 1
        output shouldContain "the coffee shop didn't answer /admin/rush?on=false"
      }
    }

    "peek should say how to start a demo that isn't running" {
      runDemo("ktor", "main peek").apply {
        exitCode shouldBe 1
        output shouldContain "the demo isn't running; start it with 'make up' in demos/ktor"
      }
      listOf("peek", "settings", "proxy-stop").forEach { command ->
        withClue(command) {
          runDemo("spring-boot", "main $command").apply {
            exitCode shouldBe 1
            output shouldContain "the demo isn't running; start it with 'make up' in demos/spring-boot"
          }
        }
      }
    }

    "the Spring Boot demo's stop-app should say how to start a roastery it already stopped" {
      runDemo("spring-boot", "main stop-app", curl = PROXY_ONLY).apply {
        exitCode shouldBe 1
        output shouldContain "the roastery isn't running; start it with"
        output shouldContain "start-app"
        called(" stop ") shouldBe false
      }
    }

    // An unhealthy agent's /healthcheck answers 500, with the JSON all the same, which curl -f dropped.
    "the Ktor demo's debug should show an unhealthy check" {
      runDemo("ktor", "main debug", curl = OLD_CURL).apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldContain "grpc_service: unhealthy"
        output shouldContain "scrape: healthy"
      }
    }

    "the Ktor demo's secrets should read version 1.1 after a finished deploy, and a stopped proxy" {
      runDemo("ktor", "main secrets", docker = DEPLOYED_PROXY_STOPPED, curl = OLD_CURL).apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldContain "PROMETHEUS_PROXY"
        output shouldContain "coffee-shop.jar"
        output shouldContain "PRIVATE_KEY_PEM"
      }
    }

    // Compose's numbers can have gaps: with ovens 3, 4, and 6, scale 1 keeps oven 3.
    "the plain Kotlin demo's scale-in should keep the first ovens by number" {
      listOf(1 to "stop --time 30 ddd eee", 2 to "stop --time 30 eee").forEach { (count, stop) ->
        withClue(count) {
          runDemo("plain-kotlin", "$SCALE_STUBS; scale_down $count", docker = OVEN_LOG).apply {
            withClue(output) { exitCode shouldBe 0 }
            dockerCalls.filter { it.startsWith("stop ") } shouldContainExactly listOf(stop)
          }
        }
      }
    }

    // Under pipefail, grep finding none of the stop's lines in an oven's log ended the script with no word.
    "the plain Kotlin demo's scale-in should go on when a stopped oven logged none of the stop's lines" {
      runDemo("plain-kotlin", "$SCALE_STUBS; scale_down 2; echo finished").apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldContain "It logged none of the lines a stop prints."
        output shouldContain "finished"
      }
    }

    "a misconfigured oven whose scenario gives up should be removed, its last lines shown" {
      runDemo("plain-kotlin", "wait_until() { return 1; }; main no-proxy", docker = OVEN_LOG, curl = ANSWERS).apply {
        exitCode shouldBe 1
        output shouldContain "Stopping the oven"
        output shouldContain "oven-no-proxy didn't log what was expected within 60s; its last lines are above"
        called("rm --stop --force oven-no-proxy").shouldBeTrue()
      }
    }

    "a misconfigured oven's scenario should remove its oven once, and keep compose's errors" {
      runDemo("plain-kotlin", "main no-proxy", docker = NO_PROXY_LOG, curl = ANSWERS).apply {
        withClue(output) { exitCode shouldBe 0 }
        dockerCalls.count { "rm --stop --force oven-no-proxy" in it } shouldBe 1
      }
      runDemo("plain-kotlin", "main bad-cert", docker = NO_IMAGE, curl = ANSWERS).apply {
        exitCode shouldBe 1
        output shouldContain "no such image: prometheus-proxy-demo/plain-kotlin-app:local"
        output shouldNotContain "within 60s"
        called("rm --stop --force oven-bad-cert").shouldBeTrue()
      }
    }
  }

  // Sources demos/<demo>/demo.sh, which defines its functions and prints its help, then runs [script] in the same
  // bash. Before the system's on the PATH are a docker that logs each call, then runs [docker], a curl that runs
  // [curl], and a sleep that returns at once. STUB_DIR is a directory a stub may keep its state in.
  private fun runDemo(
    demo: String,
    script: String,
    docker: String = "",
    curl: String = REFUSED,
  ): Run {
    val dir = createTempDirectory("demo-scenarios").toFile()
    try {
      val bin = File(dir, "stubs").apply { mkdirs() }
      val log = File(dir, "docker.log")
      mapOf("docker" to "echo \"\$*\" >>\"\$STUB_LOG\"\n$docker", "curl" to curl, "sleep" to "exit 0")
        .forEach { (name, body) ->
          File(bin, name).apply {
            writeText("#!/bin/sh\n$body\n")
            setExecutable(true).shouldBeTrue()
          }
        }
      val process =
        ProcessBuilder("bash", "-c", "set -euo pipefail; source \"\$DEMO_SH\" help >/dev/null; $script")
          .redirectErrorStream(true)
          .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
          .apply {
            val env = environment()
            env.keys.removeAll(listOf("MAKEFLAGS", "MAKELEVEL", "MFLAGS"))
            env["PATH"] = bin.path + File.pathSeparator + env["PATH"].orEmpty()
            env["MAKE"] = "make"
            env["DEMO_SH"] = File(DEMOS_DIR, "$demo/demo.sh").path
            env["STUB_LOG"] = log.path
            env["STUB_DIR"] = dir.path
          }.start()
      val output = process.inputStream.bufferedReader().use { it.readText() }
      process.waitFor(TIMEOUT_SECS, TimeUnit.SECONDS).shouldBeTrue()
      val calls = if (log.exists()) log.readLines() else emptyList()
      return Run(process.exitValue(), output, calls)
    } finally {
      dir.deleteRecursively()
    }
  }

  companion object {
    private const val DEMOS_DIR = "demos"
    private const val TIMEOUT_SECS = 30L

    // A curl that reaches nothing, as with the demo down, and one that every URL answers.
    private const val REFUSED = "exit 7"
    private const val ANSWERS = "printf ok"

    // The basics tour's steps that run a scenario, stubbed so the tour goes on without one, and its check that the
    // demo is running.
    private const val TOUR_STUBS =
      "answers() { return 0; }; step() { :; }; put_back() { :; }; " +
        "trap 'echo \"discovery asked \$(cat \"\$STUB_DIR/tries\" 2>/dev/null || echo 0) times\"' EXIT"

    // The proxy's service discovery, which lists agent-rogue's path from the third time it's asked.
    private val ROGUE_THIRD_TIME =
      $$"""
      case "$*" in
      */discovery)
        n=$(cat "$STUB_DIR/tries" 2>/dev/null || echo 0)
        echo $((n + 1)) >"$STUB_DIR/tries"
        if [ "$n" -lt 2 ]; then echo '[]'; else echo '[{"labels": {"__metrics_path__": "/contractor_metrics"}}]'; fi
        ;;
      *) exit 7 ;;
      esac
      """.trimIndent()

    // A curl that predates --fail-with-body, as curl 7.68 refuses it, before the coffee shop's and its agent's
    // answers: a body, then the status code, for a -w '%{http_code}'. The agent's /healthcheck answers 500, which
    // -f, as in -fsS, turns into an error with no body.
    private val OLD_CURL =
      $$"""
      fail=""
      for arg in "$@"; do
        [ "$arg" != --fail-with-body ] || { echo "curl: option --fail-with-body: is unknown" >&2; exit 2; }
        case "$arg" in --*) ;; -*f*) fail=1 ;; esac
        url="$arg"
      done
      case "$url" in
      *count=99) printf 'count must be from 1 to 12\n400' ;;
      *broken=x) printf '503' ;;
      */healthcheck)
        [ -z "$fail" ] || { echo "curl: (22) The requested URL returned error: 500" >&2; exit 22; }
        printf '{"grpc_service":{"healthy":false,"message":"down"},"scrape":{"healthy":true}}'
        ;;
      *) printf 'ok\n200' ;;
      esac
      """.trimIndent()

    // The Spring Boot demo after stop-app: the proxy answers, and the roastery doesn't.
    private val PROXY_ONLY =
      $$"""
      for arg in "$@"; do url="$arg"; done
      case "$url" in */screens) printf ok ;; *) exit 7 ;; esac
      """.trimIndent()

    // The Ktor demo after finish-deploy and proxy-stop: only version 1.1 runs, and the proxy's container is stopped,
    // so ps lists it only with --all.
    private val DEPLOYED_PROXY_STOPPED =
      $$"""
      case "$*" in
      *"ps --quiet --status running coffee-shop-next") echo next123 ;;
      *"ps --quiet --status running coffee-shop") ;;
      *"ps --all --quiet proxy") echo proxy123 ;;
      *"ps --quiet proxy") ;;
      *"exec -T coffee-shop-next printenv") printf 'PROMETHEUS_PROXY=proxy:50051\nPATH=/bin\n' ;;
      *"exec -T coffee-shop-next ls /app") echo coffee-shop.jar ;;
      *"exec -T coffee-shop "*) echo "service coffee-shop is not running" >&2; exit 1 ;;
      "inspect --format "*" proxy123") printf 'AGENT_TOKEN=x\nCERT_CHAIN_PEM=y\nPRIVATE_KEY_PEM=z\n' ;;
      inspect*) echo "Error: No such object" >&2; exit 1 ;;
      *" logs "*) echo "privateKeyPem: (set)" ;;
      esac
      """.trimIndent()

    // What scale_down reads besides docker: three ovens, numbered with gaps, and Prometheus and the proxy, stubbed.
    private const val SCALE_STUBS =
      "ovens() { printf '3 ccc\\n4 ddd\\n6 eee\\n'; }; wait_until() { return 1; }; prom_number() { echo 1; }; " +
        "print_targets() { :; }"

    // An oven's log, for docker logs and compose logs.
    private const val OVEN_LOG = "echo 'Stopping the oven'"

    // The no-proxy oven's log, with what its scenario waits for.
    private val NO_PROXY_LOG =
      $$"""
      case "$*" in *" logs "*) printf 'No proxy is set\nBaked the first order\n' ;; esac
      """.trimIndent()

    // A compose that can't start the oven, which says why.
    private val NO_IMAGE =
      $$"""
      case "$*" in
      *" up "*) echo "no such image: prometheus-proxy-demo/plain-kotlin-app:local" >&2; exit 1 ;;
      esac
      """.trimIndent()
  }
}

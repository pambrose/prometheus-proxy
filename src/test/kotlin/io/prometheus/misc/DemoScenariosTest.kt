@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.prometheus.common.TestCerts
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory

// The scenarios of the basics, Ktor, Spring Boot, plain Kotlin, Go, and Rust demos, each demo.sh's own functions, run
// in bash with docker and curl stubbed on the PATH, for what the November 28 review of the demo scripts found the first
// four getting wrong, for a number the Go demo's couldn't print, and for what the Rust demo's have to put back. Nothing
// reaches a real Docker or a port.
class DemoScenariosTest : StringSpec() {
  // How the script ended, what it printed, and the docker commands it ran, each as docker was given it.
  private class Run(
    val exitCode: Int,
    val output: String,
    val dockerCalls: List<String>,
  ) {
    fun called(text: String) = dockerCalls.any { text in it }

    // The compose commands that changed something, in order, without what comes before each one's name.
    fun composeChanges(): List<String> =
      dockerCalls.map { it.substringAfter("compose.yml ") }.filterNot { it.startsWith("ps ") }
  }

  init {
    // Part 9 opens agent-rogue's tab on the screens page, which comes only while the agent is connected, and only part
    // 8 started it.
    "a basics tour that begins at part 9 should start agent-rogue first, and wait until it's connected" {
      runDemo("basics", "$TOUR_STUBS; cmd_tour 9", curl = ROGUE_THIRD_TIME).apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldContain "Starting agent-rogue"
        dockerCalls.filter { " up " in it }.map { it.substringAfter("compose.yml ") } shouldContainExactly
          ["--profile rogue up --detach --no-deps agent-rogue"]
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
      ["peek", "settings", "proxy-stop"].forEach { command ->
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
      [1 to "stop --time 30 ddd eee", 2 to "stop --time 30 eee"].forEach { (count, stop) ->
        withClue(count) {
          runDemo("plain-kotlin", "$SCALE_STUBS; scale_down $count", docker = OVEN_LOG).apply {
            withClue(output) { exitCode shouldBe 0 }
            dockerCalls.filter { it.startsWith("stop ") } shouldContainExactly [stop]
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

    // bash's printf refuses a number with a point where the locale's decimal separator is a comma, which ended the
    // script (December 27 #14).
    "a demo should read curl's times and Prometheus's values in a locale with a decimal comma"
      .config(enabled = COMMA_LOCALE != null) {
        val script = "export LC_ALL=$COMMA_LOCALE; show_scrape taco_truck_fridge truck_fridge; prom_number up"
        runDemo("go", script, curl = FRACTIONS).apply {
          withClue(output) { exitCode shouldBe 0 }
          output.lines().filter { it.isNotEmpty() } shouldBe
            ["  /taco_truck_fridge      200 in 2.1s  truck_fridge_celsius 3.5", "13"]
        }
      }

    "a thief whose scenario gives up should be removed, its last lines shown" {
      val script = "wait_until() { return 1; }; main thief office"
      runDemo("rust", script, docker = refusedBy("proxy"), curl = ANSWERS).apply {
        exitCode shouldBe 1
        output shouldContain "NOT_AUTHORIZED"
        output shouldContain "thief-office didn't log what was expected within 60s; its last lines are above"
        called("rm --stop --force thief-office").shouldBeTrue()
      }
    }

    // The wait is where a Ctrl-C mostly comes, with the thief running and its agent trying every 3 seconds.
    "a Ctrl-C while a thief's scenario waits should remove its thief, then end the script" {
      val script = "wait_until() { kill -INT $$; }; main thief office; echo went on"
      runDemo("rust", script, docker = refusedBy("proxy"), curl = ANSWERS).apply {
        withClue(output) { exitCode shouldBe INTERRUPTED }
        output shouldNotContain "went on"
        composeChanges().map { it.removePrefix("--profile thief ") } shouldContainExactly
          ["up --detach --no-deps --force-recreate thief-office", "rm --stop --force thief-office"]
      }
    }

    "a thief's scenario should remove its thief once" {
      runDemo("rust", "main thief office", docker = refusedBy("proxy"), curl = ANSWERS).apply {
        withClue(output) { exitCode shouldBe 0 }
        dockerCalls.count { "rm --stop --force thief-office" in it } shouldBe 1
      }
      runDemo("rust", "main thief gym", curl = ANSWERS).apply {
        exitCode shouldBe 1
        output shouldContain "say which thief to send: no-cert or office"
        called(" up ") shouldBe false
      }
    }

    // With the primary stopped, as proxy-stop leaves it, the standby is the one that refuses the thief, and logs it.
    "a thief's scenario should show what the proxy that refused the thief logged" {
      runDemo("rust", "main thief office", docker = refusedBy("proxy-standby"), curl = ANSWERS).apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldContain "'gym' on proxy-standby denied registration of path /office_machine_metrics"
        output shouldContain "/screens#proxy/activity"
        output shouldNotContain "#primary/activity"
      }
      runDemo("rust", "main thief office", docker = refusedBy("proxy"), curl = ANSWERS).apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldContain "'gym' on proxy denied registration of path /office_machine_metrics"
        output shouldContain "/screens#primary/activity"
      }
      runDemo("rust", "main thief no-cert", docker = refusedBy("proxy-standby"), curl = ANSWERS).apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldContain "proxy-standby: A TLS handshake on the agent port from 172.18.0.7 failed"
      }
    }

    // An agent goes back to its first proxy only once its connection to the standby ends.
    "sending the machines home should start a stopped primary before it restarts the standby" {
      runDemo("rust", "$RUST_URLS; send_home", curl = MACHINES_ON_STANDBY).apply {
        withClue(output) { exitCode shouldBe 0 }
        composeChanges() shouldContainExactly ["start proxy", "restart proxy-standby"]
      }
    }

    "machines already on the primary should be left alone" {
      runDemo("rust", "$RUST_URLS; send_home", docker = PROXY_RUNNING, curl = MACHINES_ON_PRIMARY).apply {
        withClue(output) { exitCode shouldBe 0 }
        composeChanges().shouldBeEmpty()
      }
    }

    // A machine that found only the standby up would settle there.
    "the Rust demo's machines should start only once both proxies answer" {
      runDemo("rust", $$"PORTS_FILE=$STUB_DIR/env; wait_for() { return 1; }; start_demo 4.11.0").apply {
        exitCode shouldBe 1
        val started = dockerCalls.filter { " up " in it }.joinToString("\n")
        started shouldContain "proxy proxy-standby"
        started shouldNotContain "-machine"
      }
    }

    "starting the Rust demo should save the CA its machines trust, and keep the ports saved with it" {
      val script =
        $$"""
        PORTS_FILE=$STUB_DIR/env
        printf 'RUST_DEMO_PROXY_PORT=8899\nPROXY_CA_PEM=old' >"$PORTS_FILE"
        save_ca
        cat "$PORTS_FILE"
        """.trimIndent()
      runDemo("rust", script).apply {
        withClue(output) { exitCode shouldBe 0 }
        val ca = TestCerts.base64(TestCerts.CA_CERT)
        output.trim().lines() shouldBe ["RUST_DEMO_PROXY_PORT=8899", "PROXY_CA_PEM=$ca"]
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
      mapOf("docker" to $$"""echo "$*" >>"$STUB_LOG"""" + "\n$docker", "curl" to curl, "sleep" to "exit 0")
        .forEach { (name, body) ->
          File(bin, name).apply {
            writeText("#!/bin/sh\n$body\n")
            setExecutable(true).shouldBeTrue()
          }
        }
      val process =
        ProcessBuilder("bash", "-c", $$"set -euo pipefail; source \"$DEMO_SH\" help >/dev/null; $$script")
          .redirectErrorStream(true)
          .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
          .apply {
            val env = environment()
            env.keys.removeAll(["MAKEFLAGS", "MAKELEVEL", "MFLAGS"])
            env["PATH"] = bin.path + File.pathSeparator + env["PATH"].orEmpty()
            env["MAKE"] = "make"
            env["DEMO_SH"] = File(DEMOS_DIR, "$demo/demo.sh").path
            env["STUB_LOG"] = log.path
            env["STUB_DIR"] = dir.path
          }.start()
      val output = process.inputStream.bufferedReader().use { it.readText() }
      process.waitFor(TIMEOUT_SECS, TimeUnit.SECONDS).shouldBeTrue()
      val calls = if (log.exists()) log.readLines() else []
      return Run(process.exitValue(), output, calls)
    } finally {
      dir.deleteRecursively()
    }
  }

  companion object {
    private const val DEMOS_DIR = "demos"
    private const val TIMEOUT_SECS = 30L

    // The status of a script a SIGINT ended
    private const val INTERRUPTED = 130

    // A curl that reaches nothing, as with the demo down, and one that every URL answers.
    private const val REFUSED = "exit 7"
    private const val ANSWERS = "printf ok"

    // A locale this machine has whose decimal separator is a comma, if it has any, as CI's Linux doesn't
    private val COMMA_LOCALE =
      ProcessBuilder("locale", "-a").start().inputStream.bufferedReader().useLines { names ->
        names.firstOrNull { it.matches(Regex("""(de_DE|es_ES|fr_FR)\.(utf8|UTF-8)""")) }
      }

    // A fridge's scrape, with the status and time -w adds, and a query's value
    private val FRACTIONS =
      """
      case "$*" in
      */taco_truck_fridge) printf 'truck_fridge_celsius 3.5\n\n200 2.104321' ;;
      *) echo '{"data":{"result":[{"metric":{},"value":[1766600000.5,"12.7"]}]}}' ;;
      esac
      """.trimIndent()

    // The basics tour's steps that run a scenario, stubbed so the tour goes on without one, and its check that the
    // demo is running.
    private const val TOUR_STUBS =
      "answers() { return 0; }; step() { :; }; put_back() { :; }; " +
        $$"""trap 'echo "discovery asked $(cat "$STUB_DIR/tries" 2>/dev/null || echo 0) times"' EXIT"""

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
      """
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
      """ovens() { printf '3 ccc\n4 ddd\n6 eee\n'; }; wait_until() { return 1; }; prom_number() { echo 1; }; """ +
        "print_targets() { :; }"

    // An oven's log, for docker logs and compose logs.
    private const val OVEN_LOG = "echo 'Stopping the oven'"

    // The no-proxy oven's log, with what its scenario waits for.
    private val NO_PROXY_LOG =
      """
      case "$*" in *" logs "*) printf 'No proxy is set\nBaked the first order\n' ;; esac
      """.trimIndent()

    // Where the two proxies' stubs below answer, whatever ports docker/.env moves the demo's to.
    private const val RUST_URLS = "PROXY_URL=http://primary; STANDBY_URL=http://standby"

    private const val MACHINES =
      """[{"__metrics_path__": "/gym_machine_metrics"}, {"__metrics_path__": "/office_machine_metrics"}, """ +
        """{"__metrics_path__": "/station_machine_metrics"}]"""

    // The Rust demo with its machines on the standby until that restarts, and then on the primary.
    private val MACHINES_ON_STANDBY =
      $$"""
      home=http://standby
      if grep -q 'restart proxy-standby' "$STUB_LOG"; then home=http://primary; fi
      case "$*" in *"$home/discovery"*) echo '$$MACHINES' ;; *) echo '[]' ;; esac
      """.trimIndent()

    private const val MACHINES_ON_PRIMARY =
      $$"""case "$*" in *http://primary/discovery*) echo '$$MACHINES' ;; *) echo '[]' ;; esac"""

    private const val PROXY_RUNNING = $$"""case "$*" in *"ps --quiet proxy") echo proxy123 ;; esac"""

    // The logs of a thief that one of the two proxies refused, and of that proxy.
    private fun refusedBy(proxy: String) =
      $$"""
      case "$*" in
      *" logs "*" thief-office") echo 'The proxy refused a path cause="NOT_AUTHORIZED" proxy="$${proxy}:50051"' ;;
      *" logs "*" thief-no-cert") echo 'error="received fatal alert: CertificateRequired" proxy="$${proxy}:50051"' ;;
      *" logs "*" $${proxy}")
        echo "$${proxy}: A TLS handshake on the agent port from 172.18.0.7 failed: no certificate"
        echo "Agent identity 'gym' on $${proxy} denied registration of path /office_machine_metrics"
        ;;
      esac
      """.trimIndent()

    // A compose that can't start the oven, which says why.
    private val NO_IMAGE =
      """
      case "$*" in
      *" up "*) echo "no such image: prometheus-proxy-demo/plain-kotlin-app:local" >&2; exit 1 ;;
      esac
      """.trimIndent()
  }
}

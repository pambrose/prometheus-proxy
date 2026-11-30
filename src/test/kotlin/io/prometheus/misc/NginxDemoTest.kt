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
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory

// The nginx demo's demo.sh stops nginx while it recreates the proxy, and changes nginx's config in its container. This
// runs its functions with a stubbed docker, which keeps the containers' state in files and records what the script asks
// compose to do, for what the November 28 review of the demo scripts found it getting wrong: a failure or a Ctrl-C left
// nginx stopped, a failed recreate claimed the new interval, an interval past the proxy's int passed, a refused config
// stayed in place unexplained, and make up left nginx with a recreated proxy's old address.
class NginxDemoTest : StringSpec() {
  private class Run(
    val exitCode: Int,
    val output: String,
    val calls: List<String>,
    val nginxRunning: Boolean,
  )

  init {
    "keepalive should refuse an interval the proxy can't take, before it stops nginx" {
      // 18446744073709551617 wraps around to 1 in bash's arithmetic.
      listOf("3000000000", "2147483648", "18446744073709551617", "ten").forEach { secs ->
        withClue(secs) {
          run("main keepalive $secs").apply {
            exitCode shouldBe 1
            output shouldContain "keepalive takes a number of seconds from 0, which turns the keepalives off, to " +
              "2147483647, the most the proxy takes"
            calls shouldBe emptyList()
          }
        }
      }
    }

    "keepalive should read its interval in base 10, up to the most the proxy takes" {
      mapOf("0002147483647" to "2147483647", "08" to "8", "000" to "0").forEach { (secs, read) ->
        withClue(secs) {
          run("main keepalive $secs").apply {
            withClue(output) { exitCode shouldBe 0 }
            calls shouldContain "up proxy $read"
          }
        }
      }
    }

    "keepalive should fail, not claim the interval, and start nginx again, when the proxy can't be recreated" {
      run("main keepalive 10", setup = listOf("fail.up")).apply {
        exitCode shouldBe 1
        output shouldContain "couldn't recreate the proxy with a keepalive interval of 10 seconds"
        output shouldNotContain "The proxy now sends"
        calls shouldBe listOf("stop nginx", "up proxy 10", "start nginx")
        nginxRunning.shouldBeTrue()
      }
    }

    "start_proxy should start nginx again when the new proxy doesn't answer" {
      run("main keepalive 10", setup = listOf("fail.wait")).apply {
        exitCode shouldBe 1
        output shouldContain "is started again"
        calls.last() shouldBe "start nginx"
        nginxRunning.shouldBeTrue()
      }
    }

    "start_proxy should start nginx again on a Ctrl-C" {
      run("main keepalive 10", setup = listOf("interrupt.up")).apply {
        exitCode shouldBe INTERRUPTED
        calls.last() shouldBe "start nginx"
        nginxRunning.shouldBeTrue()
      }
    }

    "reset should start nginx before it runs anything in nginx's container" {
      run("main reset", setup = listOf("nginx.stopped")).apply {
        withClue(output) { exitCode shouldBe 0 }
        calls.first() shouldBe "start nginx"
        output shouldContain "nginx and the proxy are as make up starts them"
      }
    }

    "a config scenario should say nginx isn't running, rather than that nginx refused the config" {
      listOf("nginx-stock", "nginx-short-timeouts", "dashboard-host").forEach { scenario ->
        withClue(scenario) {
          run("main $scenario", setup = listOf("nginx.stopped")).apply {
            exitCode shouldBe 1
            output shouldContain "nginx isn't running. To start it, run './demo.sh reset'"
            output shouldNotContain "refused"
          }
        }
      }
    }

    "a config nginx refuses should show nginx's reason" {
      run("main dashboard-host", setup = listOf("refuses")).apply {
        exitCode shouldBe 1
        output shouldContain "nginx refused nginx/dashboard-host.conf, so it runs on with the config it had"
        output shouldContain "  $REFUSAL"
        output shouldNotContain "logs nginx"
      }
    }

    "make up should restart nginx when it recreated the proxy and not nginx" {
      val script = "reset_demo() { echo \"reset_demo:$1\"; }; start_demo 1.0.0"
      mapOf(
        listOf("recreates.proxy") to "reset_demo:1",
        listOf("recreates.proxy", "recreates.nginx") to "reset_demo:0",
        emptyList<String>() to "reset_demo:0",
      ).forEach { (setup, expected) ->
        withClue(setup) {
          run(script, setup = setup).apply {
            withClue(output) { exitCode shouldBe 0 }
            output.lines() shouldContain expected
          }
        }
      }
      // The first make up: neither container is there before it.
      run(script, setup = listOf("new", "recreates.proxy", "recreates.nginx")).output.lines() shouldContain
        "reset_demo:0"
    }

    "make up should restart nginx once, with whatever else reset_demo puts back" {
      run("start_demo 1.0.0", setup = listOf("recreates.proxy")).apply {
        withClue(output) { exitCode shouldBe 0 }
        calls.count { it == "restart nginx" } shouldBe 1
        calls shouldNotContain "stop nginx"
      }
    }
  }

  // Sources the nginx demo's script, with docker a function that answers from files in a new directory, set up with
  // nginx and the proxy running, the proxy at the default keepalive, and [setup]'s flags, then runs [script].
  private fun run(
    script: String,
    setup: List<String> = emptyList(),
  ): Run {
    val state = createTempDirectory("nginx-demo").toFile()
    try {
      if ("new" !in setup) {
        File(state, "proxy.started").writeText("1\n")
        File(state, "nginx.started").writeText("1\n")
      }
      File(state, "proxy.running").writeText("")
      if ("nginx.stopped" !in setup) File(state, "nginx.running").writeText("")
      setup.forEach { File(state, it).writeText("") }
      val process =
        ProcessBuilder("bash", "-c", HARNESS, "./demo.sh")
          .redirectErrorStream(true)
          .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
          .apply {
            val env = environment()
            env.keys.removeAll(listOf("MAKEFLAGS", "MAKELEVEL", "MFLAGS", "NGINX_DEMO_KEEPALIVE_SECS"))
            env["MAKE"] = "make"
            env["STATE"] = state.path
            env["DEMO_SH"] = DEMO_SH
            env["SCRIPT"] = script
            env["REFUSAL"] = REFUSAL
          }.start()
      val output = process.inputStream.bufferedReader().use { it.readText() }
      process.waitFor(TIMEOUT_SECS, TimeUnit.SECONDS).shouldBeTrue()
      val calls = File(state, "calls").takeIf { it.exists() }?.readLines().orEmpty()
      return Run(process.exitValue(), output, calls, File(state, "nginx.running").exists())
    } finally {
      state.deleteRecursively()
    }
  }

  companion object {
    private const val DEMO_SH = "demos/nginx/demo.sh"
    private const val TIMEOUT_SECS = 30L
    private const val INTERRUPTED = 130

    // What nginx -t says of a config it refuses.
    private const val REFUSAL = "nginx: [emerg] unknown directive \"proxy_set_headr\" in dashboard.conf:5"

    // The stub: ps lists a running container, or with --all any container; inspect gives the proxy's keepalive from
    // its command line, and a container's ID and start; stop, start, restart, and up change the files and are recorded,
    // up recreating each service a recreates.<service> flag names; exec answers conf_in_use with stock, and use_conf
    // with its status. A flag fail.<command> fails that command, interrupt.up sends the script SIGINT as compose up
    // runs, as a Ctrl-C does, and fail.wait fails each wait for a URL.
    private val HARNESS =
      $$"""
      set -euo pipefail
      docker() {
        if [[ "$1" == inspect ]]; then
          case "$3" in
          *Config.Cmd*) echo "-Dproxy.internal.streamKeepAliveSecs=$(cat "$STATE/keepalive" 2>/dev/null || echo 30)" ;;
          *StartedAt*) echo "$4 $(cat "$STATE/${4#id-}.started")" ;;
          esac
          return 0
        fi
        [[ "$1" == compose ]] || return 0
        shift 3
        [[ "$1" != --progress ]] || shift 2
        local service="${*: -1}"
        case "$1" in
        ps)
          if [[ "$2" == --all ]]; then
            [[ ! -f "$STATE/$service.started" ]] || echo "id-$service"
          elif [[ -f "$STATE/$service.running" ]]; then
            echo "id-$service"
          fi
          ;;
        stop)
          echo "stop $service" >>"$STATE/calls"
          rm -f "$STATE/$service.running"
          ;;
        start)
          echo "start $service" >>"$STATE/calls"
          [[ ! -f "$STATE/fail.start" ]] || return 1
          touch "$STATE/$service.running"
          ;;
        restart) echo "restart $service" >>"$STATE/calls" ;;
        up)
          echo "up $service ${NGINX_DEMO_KEEPALIVE_SECS:-}" >>"$STATE/calls"
          [[ ! -f "$STATE/interrupt.up" ]] || kill -INT "${$}"
          [[ ! -f "$STATE/fail.up" ]] || return 1
          echo "${NGINX_DEMO_KEEPALIVE_SECS:-30}" >"$STATE/keepalive"
          for service in proxy nginx; do
            [[ ! -f "$STATE/recreates.$service" ]] || echo 2 >"$STATE/$service.started"
          done
          ;;
        exec)
          if [[ "$*" == *'cmp -s'* ]]; then
            echo stock
          elif [[ "$*" == *'workers()'* ]]; then
            [[ -f "$STATE/refuses" ]] || return 0
            echo "$REFUSAL" >&2
            return 3
          fi
          ;;
        esac
      }
      source "$DEMO_SH" help >/dev/null
      wait_for() {
        echo "wait_for $2" >>"$STATE/calls"
        [[ ! -f "$STATE/fail.wait" ]] || die "$2 did not answer within 120s"
      }
      keepalive_line_since() { :; }
      print_urls() { :; }
      save_ports() { :; }
      eval "$SCRIPT"
      """.trimIndent()
  }
}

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
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.TimeUnit

// The network demo's demo.sh drives its WAN, Toxiproxy, with toxiproxy-cli in the wan container. This sources it and
// runs its functions in bash with a stub of the CLI that keeps the links and their toxics in files, for what the
// November 28 review of the demo scripts found: a Ctrl-C between recreate_link's delete and its create left the WAN
// without a link, which heal, make up, and make tour then died on, and proxy-down on a proxy stopped already
// described a change that never happened.
class NetworkDemoTest : StringSpec() {
  private class Run(
    val exitCode: Int,
    val output: String,
  )

  init {
    "every link the demo expects should be one config/toxiproxy.json gives, as link_config reads it" {
      val links =
        Json.parseToJsonElement(File(TOXIPROXY_JSON).readText()).jsonArray.associate { element ->
          val link = element.jsonObject
          val field = { name: String -> link.getValue(name).jsonPrimitive.content }
          field("name") to "${field("listen")} ${field("upstream")}"
        }
      bash("for link in \"\${LINKS[@]}\"; do echo \"\$link=\$(link_config \"\$link\")\"; done").apply {
        withClue(output) { exitCode shouldBe 0 }
        output.lines().filter { it.isNotEmpty() } shouldContainExactlyInAnyOrder
          links.map { (name, config) -> "$name=$config" }
      }
    }

    "heal should create a link a Ctrl-C in recreate_link left the WAN without, as config/toxiproxy.json gives it" {
      val script =
        """
        seed_all
        seed_toxic branch-to-proxy cut-hold-up slow_close
        seed_toxic hq-to-proxy far-up latency
        (WAN_CREATE_FAILS=1 recreate_link branch-to-proxy) || echo interrupted
        listed branch-to-proxy || echo missing
        reset_wan
        grep '^create ' "${'$'}WAN_DIR/calls"
        echo links:; cut -f1,4 "${'$'}WAN_DIR/links" | sort
        echo toxics:; cat "${'$'}WAN_DIR"/toxics.* 2>/dev/null || true
        """.trimIndent()
      bash(script).apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldContain "interrupted\nmissing\n"
        output shouldContain "create --listen 0.0.0.0:50053 --upstream proxy:50051 branch-to-proxy\n"
        val links = listOf("branch-to-proxy", "branch-to-standby", "hq-to-proxy", "hq-to-standby")
        output shouldContain links.joinToString("", prefix = "links:\n", postfix = "toxics:\n") { "$it\tenabled\n" }
        output shouldNotContain "type="
      }
    }

    "a command that needs a link the WAN lacks should say heal creates it again" {
      val heal = "heal', which creates it again from config/toxiproxy.json"
      val missing = "seed_all; drop_link branch-to-proxy"
      bash("$missing; set_link branch-to-proxy disabled").apply {
        exitCode shouldBe 1
        output shouldContain "the WAN has no link named branch-to-proxy; run '"
        output shouldContain heal
      }
      bash("$missing; add_toxic branch-to-proxy far-up upstream latency latency=250").apply {
        exitCode shouldBe 1
        output shouldContain heal
      }
      bash("$missing; COMPOSE=(echo compose); running() { true; }; print_urls() { :; }; cmd_status").apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldContain "branch-to-proxy    missing; bash heal creates it again"
        output shouldContain "hq-to-proxy        enabled   no toxics"
      }
    }

    "proxy-down should say a proxy is stopped already, and stop nothing" {
      val stubs = "COMPOSE=(echo compose); lists_agent() { return 1; }"
      bash("$stubs; running() { [[ \$1 == wan || \$1 == proxy ]]; }; main proxy-down proxy-standby").apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldContain "proxy-standby is stopped already, so nothing changes"
        output shouldContain "bash proxy-up proxy-standby"
        output shouldNotContain "compose stop"
        output shouldNotContain "The standby had no agents"
      }
      bash("$stubs; running() { [[ \$1 == wan ]]; }; main proxy-down").apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldContain "proxy is stopped already, so nothing changes"
        output shouldNotContain "compose stop"
      }
      bash("$stubs; running() { true; }; main proxy-down proxy-standby").apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldContain "compose stop proxy-standby"
        output shouldContain "The standby had no agents"
      }
    }

    "proxy-up should say a proxy is running already, and start nothing" {
      bash("COMPOSE=(echo compose); running() { true; }; main proxy-up; main proxy-up proxy-standby").apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldContain "proxy is running already, so nothing changes"
        output shouldContain "proxy-standby is running already, so nothing changes"
        output shouldNotContain "compose start"
      }
    }
  }

  // Runs [script] in bash once it has sourced the demo's script, which defines its functions and runs its help, with
  // the stub of toxiproxy-cli in place of its wan.
  private fun bash(script: String): Run {
    val process =
      ProcessBuilder("bash", "-c", "$HARNESS\n$script")
        .redirectErrorStream(true)
        .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
        .apply {
          environment().keys.removeAll(listOf("MAKEFLAGS", "MAKELEVEL", "MFLAGS"))
          environment()["DEMO_SH"] = File(DEMO_SH).absolutePath
        }.start()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    process.waitFor(TIMEOUT_SECS, TimeUnit.SECONDS).shouldBeTrue()
    return Run(process.exitValue(), output)
  }

  companion object {
    private const val DEMO_SH = "demos/network/demo.sh"
    private const val TOXIPROXY_JSON = "demos/network/config/toxiproxy.json"
    private const val TIMEOUT_SECS = 30L

    // toxiproxy-cli as the demo calls it: links in $WAN_DIR/links, a line each as list prints them (name, listen,
    // upstream, state, toxics), and each link's toxics in $WAN_DIR/toxics.<link>, a line each as inspect prints them.
    // Every call goes in $WAN_DIR/calls. A create with WAN_CREATE_FAILS set fails as a Ctrl-C would end it.
    private val HARNESS =
      $$"""
      source "$DEMO_SH" help >/dev/null
      WAN_DIR="$(mktemp -d)"
      trap 'rm -rf "$WAN_DIR"' EXIT
      : >"$WAN_DIR/calls"
      seed_link() { printf '%s\t[::]:%s\t%s\t%s\t0\n' "$1" "$2" "$3" "$4" >>"$WAN_DIR/links"; }
      seed_toxic() { printf '%s\ttype=%s\tstream=upstream\n' "$2" "$3" >>"$WAN_DIR/toxics.$1"; }
      seed_all() {
        : >"$WAN_DIR/links"
        seed_link hq-to-proxy 50051 proxy:50051 enabled
        seed_link hq-to-standby 50052 proxy-standby:50051 enabled
        seed_link branch-to-proxy 50053 proxy:50051 enabled
        seed_link branch-to-standby 50054 proxy-standby:50051 enabled
      }
      listed() { grep -q "^$1"$'\t' "$WAN_DIR/links"; }
      drop_link() {
        grep -v "^$1"$'\t' "$WAN_DIR/links" >"$WAN_DIR/tmp" || true
        mv "$WAN_DIR/tmp" "$WAN_DIR/links"
        rm -f "$WAN_DIR/toxics.$1"
      }
      wan() {
        local link="${!#}"
        echo "$*" >>"$WAN_DIR/calls"
        case "$1" in
        list) cat "$WAN_DIR/links" ;;
        create)
          [[ -z "${WAN_CREATE_FAILS:-}" ]] || return 130
          seed_link "$link" "${3##*:}" "$5" enabled
          ;;
        *)
          listed "$link" || { echo "Failed to retrieve proxy $link: 404 Not Found: proxy not found" >&2; return 1; }
          case "$1 ${2:-}" in
          "inspect "*) cat "$WAN_DIR/toxics.$link" 2>/dev/null || true ;;
          "toxic remove")
            { grep -v "^$4"$'\t' "$WAN_DIR/toxics.$link" 2>/dev/null || true; } >"$WAN_DIR/tmp"
            mv "$WAN_DIR/tmp" "$WAN_DIR/toxics.$link"
            ;;
          "toxic add") seed_toxic "$link" "$6" "$4" ;;
          "delete "*) drop_link "$link" ;;
          "toggle "*)
            awk -F'\t' -v OFS='\t' -v link="$link" '$1 == link { $4 = ($4 == "enabled" ? "disabled" : "enabled") } 1' \
              "$WAN_DIR/links" >"$WAN_DIR/tmp"
            mv "$WAN_DIR/tmp" "$WAN_DIR/links"
            ;;
          esac
          ;;
        esac
      }
      """.trimIndent()
  }
}

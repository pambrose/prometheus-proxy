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
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory

// The Kubernetes demo's demo.sh, run in bash with stubs on the PATH for docker, kind, kubectl, and helm, for what the
// November 28 review of the demo scripts found it getting wrong. The certificates are made with the real openssl, in a
// directory of the spec's own; nothing here reaches a cluster.
class KubernetesDemoTest : StringSpec() {
  private class Run(
    val exitCode: Int,
    val output: String,
  )

  init {
    "help should answer without asking Docker for the cluster's ports, and status should ask" {
      val stubs = mapOf("docker" to DOCKER, "kind" to KIND)
      bash($$"""bash "$DEMO_SH" help >/dev/null; cat calls 2>/dev/null || true""", stubs).apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldNotContain "docker port"
      }
      bash($$"""bash "$DEMO_SH" status""", stubs).apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldContain "All screens:      http://localhost:18294/"
      }
    }

    // Piped into grep -q, kind died of SIGPIPE once grep had its match, and under pipefail the cluster wasn't there.
    "cluster_exists should find a cluster when kind lists more after it" {
      val script = "$SOURCED; cluster_exists pp-monitoring && echo found; cluster_exists pp || echo 'no prefix'"
      bash(script, mapOf("kind" to KIND), mapOf("KIND_CLUSTERS" to "pp-monitoring", "KIND_FLOOD" to "1")).apply {
        withClue(output) { exitCode shouldBe 0 }
        output.lines().filter { it.isNotEmpty() } shouldBe listOf("found", "no prefix")
      }
    }

    // Run as an if's condition, it took a kubectl that failed for an object that didn't change.
    "apply_files should name the object kubectl couldn't create or update" {
      val apply = $$"""apply_files "${MK[@]}" -- secret monitoring proxy-tls "key.pem=$WORK/$KEY""""
      val script = "$SOURCED; echo key >key.pem; if $apply; then echo changed; else echo unchanged; fi"
      val stubs = mapOf("kubectl" to KUBECTL)
      bash(script, stubs, mapOf("KEY" to "key.pem", "APPLY_RESULT" to "secret/proxy-tls configured")).apply {
        withClue(output) { exitCode shouldBe 0 }
        output.trim() shouldBe "changed"
      }
      bash(script, stubs, mapOf("KEY" to "missing-key.pem")).apply {
        exitCode shouldBe 1
        output shouldContain "kubectl couldn't create or update the secret proxy-tls in monitoring"
        output shouldNotContain "unchanged"
      }
    }

    // Run as an if's condition, a failed upgrade went on to wait three minutes for a pod that never came.
    "switch_agent_config should stop when helm can't upgrade the agent" {
      val script =
        $$"""
        $$SOURCED
        installed_agent_config() { echo old; }
        agent_pod() { echo prometheus-agent-1; }
        watch_replacement() { echo watching; }
        echo new >agent.conf
        if switch_agent_config agent.conf config/agent.conf; then echo switched; fi
        """.trimIndent()
      bash(script, mapOf("helm" to HELM), mapOf("HELM_FAILS" to "1")).apply {
        exitCode shouldBe 1
        output shouldContain "another operation (install/upgrade/rollback) is in progress"
        output shouldContain "helm couldn't upgrade the prometheus-agent release in pp-target"
        output shouldNotContain "watching"
      }
    }

    "ensure_tls should keep its keys private, and issue a certificate again when it can't be kept" {
      bash(ENSURE_TLS).apply {
        withClue(output) { exitCode shouldBe 0 }
        output.lines().filter { it.isNotEmpty() } shouldBe
          listOf(
            "keys -rw-------",
            "umask 0022",
            "kept",
            "missing key: proxy issued again",
            "key of another certificate: agent issued again",
            "address changed: proxy issued again",
            "certificate ending: proxy issued again",
            "CA ending: all issued again, 2 signed by it",
            "readable key: -rw-------",
          )
      }
    }

    // It took only the first two lines naming either, so a refusal logged after another failure went unseen.
    "agent-without-cert should show the refusal wherever the log names it, after the try's WARN" {
      bash("$SOURCED\nrefusal_lines <<'EOF'\n$AGENT_LOG\nEOF").apply {
        withClue(output) { exitCode shouldBe 0 }
        output.lines().filter { it.isNotEmpty() } shouldBe
          listOf(
            "01:05:50.934 WARN  [AgentGrpcService.kt:572] - Cannot connect to proxy at 172.20.0.2:32510 using " +
              "TLS (no mutual auth) - StatusException: UNAVAILABLE: ssl exception",
            "  Caused by: io.netty.handler.ssl.ReferenceCountedOpenSslEngine\$OpenSslException: " +
              "error:1000045c:SSL routines:OPENSSL_internal:TLSV1_ALERT_CERTIFICATE_REQUIRED",
          )
      }
    }

    // Three failed checks of 0.9 seconds each fail scrapes for 2.7 seconds, which counting half seconds called 2.
    "watch_replacement should time the scrapes' gap by the clock" {
      bash(WATCH_REPLACEMENT).apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldContain "new-pod is on the dashboard with its paths"
        output shouldContain "Scrapes of orders_metrics through the proxy failed for about 3s."
      }
    }

    // It said so only after the build. MAKE=false keeps a check that doesn't fire from building anything.
    "up should refuse a port the running cluster doesn't publish before it builds anything" {
      val stubs = mapOf("docker" to DOCKER, "kind" to KIND, "kubectl" to KUBECTL, "helm" to HELM)
      val env = mapOf("KIND_CLUSTERS" to "pp-monitoring", "KUBERNETES_DEMO_PROMETHEUS_PORT" to "9291")
      bash($$"""bash "$DEMO_SH" up-local""", stubs, env).apply {
        exitCode shouldBe 1
        output shouldContain "pp-monitoring publishes port 18290 where KUBERNETES_DEMO_PROMETHEUS_PORT asks for 9291"
        output shouldNotContain "Building"
      }
    }

    // Created before the ConfigMap it mounts, targets-sync's pod waited on the kubelet's backoff.
    "install_target should apply targets-sync's Deployment once its script's ConfigMap is there" {
      val script =
        $$"""
        $$SOURCED
        run_helm() { :; }
        AGENT_IMAGE_VALUES=(--set image.tag=1.0.0)
        install_target 172.20.0.2 >/dev/null
        grep -oE 'targets-sync-script|k8s/targets-sync.yaml|restart deployment/targets-sync' calls
        """.trimIndent()
      val env = mapOf("APPLY_RESULT" to "configmap/targets-sync-script configured")
      bash(script, mapOf("kubectl" to KUBECTL), env).apply {
        withClue(output) { exitCode shouldBe 0 }
        output.lines().filter { it.isNotEmpty() } shouldBe
          listOf("targets-sync-script", "k8s/targets-sync.yaml", "restart deployment/targets-sync")
      }
    }
  }

  // Runs [script] in bash, in a new directory, WORK, where the stubs log their calls to calls, with each of [stubs] a
  // program on the PATH before the system's, a shell script, and [env] set. DEMO_SH is the demo's script; SOURCED
  // sources it, as for its help, for its functions. MAKE is false, so nothing reaches the repository's build.
  private fun bash(
    script: String,
    stubs: Map<String, String> = emptyMap(),
    env: Map<String, String> = emptyMap(),
  ): Run {
    val dir = createTempDirectory("kubernetes-demo").toFile()
    try {
      val bin = File(dir, "stubs").apply { mkdirs() }
      stubs.forEach { (name, body) ->
        File(bin, name).apply {
          writeText("#!/bin/sh\n$body\n")
          setExecutable(true).shouldBeTrue()
        }
      }
      val process =
        ProcessBuilder("bash", "-c", "set -euo pipefail; $script")
          .directory(dir)
          .redirectErrorStream(true)
          .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
          .apply {
            val environment = environment()
            environment.keys.removeAll(listOf("MAKEFLAGS", "MAKELEVEL", "MFLAGS"))
            environment.keys.removeAll { it.startsWith("KUBERNETES_DEMO_") }
            environment["PATH"] = bin.path + File.pathSeparator + environment["PATH"].orEmpty()
            environment["MAKE"] = "false"
            environment["WORK"] = dir.path
            environment["DEMO_SH"] = File(DEMO_SH).absolutePath
            environment.putAll(env)
          }.start()
      val output = process.inputStream.bufferedReader().use { it.readText() }
      process.waitFor(TIMEOUT_SECS, TimeUnit.SECONDS).shouldBeTrue()
      return Run(process.exitValue(), output)
    } finally {
      dir.deleteRecursively()
    }
  }

  companion object {
    private const val DEMO_SH = "demos/kubernetes/demo.sh"
    private const val TIMEOUT_SECS = 120L
    private const val SOURCED = $$"""source "$DEMO_SH" help >/dev/null"""

    // The node container's port mappings: the ports a pp-monitoring created with KUBERNETES_DEMO_*_PORT publishes.
    private val DOCKER =
      $$"""
      echo "docker $*" >>"$WORK/calls"
      case "$1 $3" in
      "port 30094/tcp") echo 127.0.0.1:18294 ;;
      "port 30090/tcp") echo 127.0.0.1:18290 ;;
      "port 30080/tcp") echo 127.0.0.1:18280 ;;
      esac
      exit 0
      """.trimIndent()

    // KIND_CLUSTERS are the clusters it lists, and with KIND_FLOOD, a long list after them, which it dies writing,
    // of SIGPIPE, once its reader has stopped reading.
    private val KIND =
      $$"""
      case "$1" in
      version) echo 'kind v0.33.0 go1.25.0 linux/amd64' ;;
      get)
        printf '%s\n' ${KIND_CLUSTERS:-}
        if [ -n "${KIND_FLOOD:-}" ]; then yes other-cluster | head -n 100000; exit $?; fi
        ;;
      *) echo "kind $*" >>"$WORK/calls" ;;
      esac
      """.trimIndent()

    // A create of a ConfigMap or Secret fails for a file it can't read; an apply prints APPLY_RESULT.
    private val KUBECTL =
      $$"""
      echo "kubectl $*" >>"$WORK/calls"
      for arg in "$@"; do
        case "$arg" in
        --from-file=*)
          file="${arg#--from-file=}"
          file="${file#*=}"
          [ -r "$file" ] || { echo "error: error reading $file: no such file or directory" >&2; exit 1; }
          ;;
        esac
      done
      case " $* " in
      *" get service prometheus-proxy-agents "*) echo 32510 ;;
      *" --dry-run=client "*) echo 'kind: ConfigMap' ;;
      *" apply -f - "*)
        [ -n "$(cat)" ] || { echo 'error: no objects passed to apply' >&2; exit 1; }
        echo "${APPLY_RESULT:-configmap/x unchanged}"
        ;;
      esac
      exit 0
      """.trimIndent()

    // With HELM_FAILS, every command but version fails, as for a release an upgrade cut short left pending.
    private val HELM =
      $$"""
      echo "helm $*" >>"$WORK/calls"
      [ "$1" != version ] || { echo v3.17.0; exit 0; }
      if [ -n "${HELM_FAILS:-}" ]; then
        echo 'Error: UPGRADE FAILED: another operation (install/upgrade/rollback) is in progress' >&2
        exit 1
      fi
      """.trimIndent()

    // ensure_tls in a directory of its own, as a make up after each change to it would run it, with the real openssl.
    private val ENSURE_TLS =
      $$"""
      $$SOURCED
      TLS_DIR="$WORK/tls"
      apply_files() { return 1; }
      sum() { cksum <"$TLS_DIR/$1" | cut -d' ' -f1; }
      sums() { echo "$(sum ca.pem) $(sum proxy.pem) $(sum agent.pem)"; }
      umask 022
      ensure_tls 172.20.0.2 >/dev/null
      echo "keys $(ls -l "$TLS_DIR" | awk '/-key\.pem$/ { print substr($1, 1, 10) }' | sort -u)"
      echo "umask $(umask)"
      before="$(sums)"; ensure_tls 172.20.0.2; [[ "$(sums)" == "$before" ]] && echo kept
      ca="$(sum ca.pem)" agent="$(sum agent.pem)" proxy="$(sum proxy.pem)"
      rm "$TLS_DIR/proxy-key.pem"
      ensure_tls 172.20.0.2
      [[ "$(sum proxy.pem)" != "$proxy" && "$(sum agent.pem)" == "$agent" ]] && echo "missing key: proxy issued again"
      proxy="$(sum proxy.pem)"
      openssl genrsa -out "$TLS_DIR/agent-key.pem" 2048 2>/dev/null
      ensure_tls 172.20.0.2
      [[ "$(sum agent.pem)" != "$agent" && "$(sum proxy.pem)" == "$proxy" ]] &&
        echo "key of another certificate: agent issued again"
      ensure_tls 172.20.0.20
      [[ "$(sum proxy.pem)" != "$proxy" ]] && echo "address changed: proxy issued again"
      TLS_DAYS=10 issue_cert proxy prometheus-proxy "subjectAltName=IP:172.20.0.20"
      proxy="$(sum proxy.pem)"
      ensure_tls 172.20.0.20
      [[ "$(sum proxy.pem)" != "$proxy" && "$(sum ca.pem)" == "$ca" ]] && echo "certificate ending: proxy issued again"
      rm -rf "$TLS_DIR"
      TLS_DAYS=10 ensure_tls 172.20.0.2 >/dev/null
      before="$(sums)"
      ensure_tls 172.20.0.2 >/dev/null
      signed="$(openssl verify -CAfile "$TLS_DIR/ca.pem" "$TLS_DIR/proxy.pem" "$TLS_DIR/agent.pem" | grep -c ': OK$')"
      after="$(sums)"
      [[ "${after%% *}" != "${before%% *}" && "${after#* }" != "${before#* }" ]] &&
        echo "CA ending: all issued again, $signed signed by it"
      chmod 644 "$TLS_DIR/agent-key.pem"
      ensure_tls 172.20.0.2
      echo "readable key: $(ls -l "$TLS_DIR/agent-key.pem" | cut -c1-10)"
      """.trimIndent()

    // What agent-without-cert logs when its first try fails otherwise, and a later one is refused.
    private val AGENT_LOG =
      """
      01:05:47.100 INFO  [Agent.kt:300] - Agent agent-without-cert started [Agent agent-without-cert]
      01:05:47.900 WARN  [AgentGrpcService.kt:572] - Cannot connect to proxy at 172.20.0.2:32510 using TLS (no mutual auth) - StatusException: DEADLINE_EXCEEDED: deadline exceeded [Agent agent-without-cert]
      io.grpc.StatusException: DEADLINE_EXCEEDED: deadline exceeded
      01:05:48.000 WARN  [Agent.kt:728] - Cannot connect to proxy at 172.20.0.2:32510 StatusException DEADLINE_EXCEEDED: deadline exceeded [Agent agent-without-cert]
      01:05:50.934 WARN  [AgentGrpcService.kt:572] - Cannot connect to proxy at 172.20.0.2:32510 using TLS (no mutual auth) - StatusException: UNAVAILABLE: ssl exception [Agent agent-without-cert]
      io.grpc.StatusException: UNAVAILABLE: ssl exception
      Caused by: io.netty.handler.codec.DecoderException: io.netty.handler.ssl.ReferenceCountedOpenSslEngine${'$'}OpenSslException: error:1000045c:SSL routines:OPENSSL_internal:TLSV1_ALERT_CERTIFICATE_REQUIRED
      Caused by: io.netty.handler.ssl.ReferenceCountedOpenSslEngine${'$'}OpenSslException: error:1000045c:SSL routines:OPENSSL_internal:TLSV1_ALERT_CERTIFICATE_REQUIRED
      01:05:54.000 INFO  [Agent.kt:722] - Disconnected from proxy at 172.20.0.2:32510 - Status{code=UNAVAILABLE} [Agent agent-without-cert]
      """.trimIndent()

    // watch_replacement on a stubbed clock, each check taking 0.9 seconds of it: the 2nd to 4th scrapes fail, and the
    // new pod's agent is listed from the 3rd check.
    private val WATCH_REPLACEMENT =
      $$"""
      $$SOURCED
      echo 0 >clock
      echo 0 >scraped
      now_ms() { cat clock; }
      sleep() { echo $(($(cat clock) + 900)) >clock; }
      scrapes() {
        local n=$(($(cat scraped) + 1))
        echo "$n" >scraped
        ((n < 2 || n > 4))
      }
      agent_pods() {
        echo old-pod
        if (($(cat scraped) >= 3)); then echo new-pod; fi
      }
      lists_agent() { [[ "$1" == new-pod ]]; }
      watch_replacement old-pod "$SECONDS"
      """.trimIndent()
  }
}

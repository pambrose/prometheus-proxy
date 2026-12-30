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

// Each demo's demo.sh sources bin/demo-lib.sh, the helpers every demo shares. This runs them in bash, with stubs on the
// PATH for the programs they call, for what the November 28 review of the demo scripts found them getting wrong.
class DemoLibTest : StringSpec() {
  private class Run(
    val exitCode: Int,
    val output: String,
  )

  init {
    "check_jdk should read the version after a line JAVA_TOOL_OPTIONS adds" {
      val java = """echo 'Picked up JAVA_TOOL_OPTIONS: -Xmx1g' >&2; echo 'openjdk version "25.0.1" 2025-10-21' >&2"""
      bash("check_jdk && echo checked", stubs = mapOf("java" to java)).apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldContain "checked"
      }
    }

    "check_jdk should refuse an older Java by its version" {
      bash("check_jdk", stubs = mapOf("java" to """echo 'java version "1.8.0_292"' >&2""")).apply {
        exitCode shouldBe 1
        output shouldContain "takes a JDK 17 or later, not Java 8"
      }
    }

    // macOS's /usr/bin/java with no JDK installed: pipefail ended the script silently before the message.
    "check_jdk should say so when java gives no version" {
      val java = "echo 'Unable to locate a Java Runtime.' >&2; exit 1"
      bash("check_jdk", stubs = mapOf("java" to java)).apply {
        exitCode shouldBe 1
        output shouldContain "java -version gives no Java version"
      }
    }

    "load_saved_ports should read a port as compose does, and leave one the environment sets" {
      val env = "A_PORT=1001\r\nexport B_PORT=\"1002\"\nC_PORT='1003' # moved\nTOKEN=secret\n# D_PORT=1004\n"
      val script = $$"C_PORT=2003; load_saved_ports; echo \"$A_PORT $B_PORT $C_PORT ${D_PORT:-unset}\""
      bash(script, files = mapOf(ENV_FILE to env)).apply {
        withClue(output) { exitCode shouldBe 0 }
        output.trim() shouldBe "1001 1002 2003 unset"
      }
    }

    "load_saved_ports should refuse a port line with no number" {
      bash("load_saved_ports", files = mapOf(ENV_FILE to "A_PORT=80a\n")).apply {
        exitCode shouldBe 1
        output shouldContain "gives A_PORT no port number"
      }
    }

    "save_ports should replace a port's line in any form compose reads, and keep the file's other lines" {
      val files =
        mapOf(
          ENV_FILE to "export A_PORT=1\nTOKEN=secret\n",
          "docker/compose.yml" to $$"""ports: ["${A_PORT:-8080}:8080", "${B_PORT:-9090}:9090"]""" + "\n",
        )
      bash($$"A_PORT=5; B_PORT=6; save_ports; cat \"$PORTS_FILE\"", files = files).apply {
        withClue(output) { exitCode shouldBe 0 }
        output.lines().filter { it.isNotEmpty() } shouldBe ["TOKEN=secret", "A_PORT=5", "B_PORT=6"]
      }
    }

    "version_after should compare three numbers in base 10" {
      val script =
        """
        version_after 4.10.0 4.9.0 && echo later
        version_after 4.8.0 4.8.0 || echo same
        version_at_least 4.08.0 4.8.0 && echo base10
        """.trimIndent()
      bash(script).apply {
        withClue(output) { exitCode shouldBe 0 }
        output.lines().filter { it.isNotEmpty() } shouldBe ["later", "same", "base10"]
      }
    }

    "version_after should refuse a version that isn't three numbers" {
      bash("version_after 4.8.0-SNAPSHOT 4.7.0").apply {
        exitCode shouldBe 1
        output shouldContain "can't compare the versions '4.8.0-SNAPSHOT' and '4.7.0'"
      }
    }

    "check_tour_from should read a part in base 10" {
      val script =
        $$"""
        TOUR_PARTS=(1 2 3 4 5 6 7 8 9 10)
        check_tour_from 08 && echo "$TOUR_FROM"
        check_tour_from 010 && echo "$TOUR_FROM"
        check_tour_from 0
        """.trimIndent()
      bash(script).apply {
        exitCode shouldBe 1
        output shouldContain "8\n10\n"
        output shouldContain "the part to start from is a number from 1 to 10"
      }
    }

    // A TOUR_PARTS entry may end with the section of the demo's page that covers the part, which the part links to, and
    // which neither its title nor the contents show.
    "a part should link to the section of the demo's page its entry names, and keep it out of its title" {
      val script =
        """
        PAGE_URL=https://prometheus-proxy.com/basics-demo/
        TOUR_PARTS=("2 How it works" "3 An outage and a timeout #one-service-fails")
        tour_contents "basics demo" </dev/null
        part 1 "The first part." </dev/null
        part 2 "The second part." </dev/null
        """.trimIndent()
      bash(script).apply {
        withClue(output) { exitCode shouldBe 0 }
        output shouldContain " 2. An outage and a timeout (3 min)\n"
        output shouldContain "Part 2 of 2: An outage and a timeout\u001b"
        val link = "https://prometheus-proxy.com/basics-demo/#one-service-fails"
        output shouldContain "The demo's page covers this part: $link\n"
        output.substringBefore("Part 2 of 2") shouldNotContain "covers this part"
      }
    }

    // bash 3.2, macOS's, gave "${*:3}" a DEL character for an empty argument among two or more.
    "wrap should pass over an empty argument" {
      bash("wrap '' '' one '' two").apply {
        exitCode shouldBe 0
        output shouldBe "one two\n"
      }
    }

    "a step whose scenario fails should end the tour saying so" {
      val script = "TOUR_PARTS=(x x); TOUR_PART=2; step 'Break it.' -- outage </dev/null"
      bash(script, files = mapOf("demo.sh" to FAILING_DEMO)).apply {
        exitCode shouldBe 1
        output shouldContain "./demo.sh outage failed, which ends the tour"
        output shouldNotContain "To start part"
      }
      bash("TOUR_HEALS=1; $script", files = mapOf("demo.sh" to FAILING_DEMO)).apply {
        exitCode shouldBe 1
        output shouldContain "To start part 2 again, which puts the demo back first, run make tour PART=2"
      }
    }

    // Debian's and Ubuntu's /usr/bin/open is openvt.
    "cmd_open should run open only on macOS" {
      val stubs = mapOf("open" to "echo open \"$1\"", "xdg-open" to "echo xdg-open \"$1\"")
      val script = "SCREENS_HOME_URL=http://localhost:8094/; cmd_open"
      bash(script, stubs = stubs + ("uname" to "echo Linux")).output.trim() shouldBe "xdg-open http://localhost:8094/"
      bash(script, stubs = stubs + ("uname" to "echo Darwin")).output.trim() shouldBe "open http://localhost:8094/"
    }

    "every curl should give up after a time, and need should look only on the PATH" {
      bash("need curl x; curl -fsS http://localhost/", stubs = mapOf("curl" to "echo \"$@\"")).apply {
        withClue(output) { exitCode shouldBe 0 }
        output.trim() shouldBe "--max-time 10 -fsS http://localhost/"
      }
      bash("need no-such-program 'install it'").apply {
        exitCode shouldBe 1
        output shouldContain "no-such-program is not on the PATH; install it"
      }
    }

    "discovered_paths should read the proxy's paths, and prom_number a query's value, or 0 with none" {
      val curl =
        """
        case "$*" in
        */discovery*) echo '[{"labels": {"__metrics_path__": "/b_metrics"}}, {"labels": {"__metrics_path__": "/a"}}]' ;;
        *query=up*) echo '{"data":{"result":[{"metric":{},"value":[1766600000.5,"12.7"]}]}}' ;;
        *) echo '{"data":{"result":[]}}' ;;
        esac
        """.trimIndent()
      val urls = "PROXY_URL=http://proxy PROMETHEUS_URL=http://prometheus"
      bash("$urls; discovered_paths; prom_number up; prom_number down", stubs = mapOf("curl" to curl)).apply {
        withClue(output) { exitCode shouldBe 0 }
        output.trim().lines() shouldBe ["a", "b_metrics", "13", "0"]
      }
    }

    // bash's printf refuses a number with a point where the locale's decimal separator is a comma, which ended the Go
    // demo's fridge scenarios (December 27 #14). On a machine without this locale, such as CI's, bash warns of it
    // first, and this shows only that the settings are right.
    "a number another program printed should be read in a locale with a decimal comma" {
      val script = $$"""printf '%.1f\n' 2.104; echo "$LC_NUMERIC $LANG ${LC_ALL-unset}""""
      bash(script, variables = mapOf("LC_ALL" to "de_DE.UTF-8")).apply {
        withClue(output) { exitCode shouldBe 0 }
        output.trim().lines().takeLast(2) shouldBe ["2.1", "C de_DE.UTF-8 unset"]
      }
    }

    // The Rust demo has two proxies.
    "discovered_paths should read another proxy's paths, given its URL" {
      val curl = $$"""case "$*" in *http://standby/discovery*) echo '{"__metrics_path__": "/a"}' ;; *) exit 7 ;; esac"""
      bash("PROXY_URL=http://proxy; discovered_paths http://standby", stubs = mapOf("curl" to curl)).apply {
        withClue(output) { exitCode shouldBe 0 }
        output.trim() shouldBe "a"
      }
    }

    "reload_configs should restart only a Grafana that was already running" {
      val docker = $$"""case "$*" in *"ps --quiet grafana") echo new1 ;; *) echo "$*" >&2 ;; esac"""
      bash("COMPOSE=(docker); reload_configs new1; reload_configs old1; reload_configs ''", mapOf("docker" to docker))
        .apply {
          withClue(output) { exitCode shouldBe 0 }
          output.lines().count { it.endsWith("kill --signal SIGHUP prometheus") } shouldBe 3
          output.lines().count { it.endsWith("restart grafana") } shouldBe 1
        }
    }

    "bring_up should run a demo's start between noting what it replaces and dealing with that" {
      val script =
        $$"""
        start() { echo "start $*" >"$DEMO_DIR/changes"; }
        $$BRING_UP
        bring_up start 1.2.3
        cat "$DEMO_DIR/changes"
        """.trimIndent()
      bash(script, mapOf("docker" to REPLACED_BY_START), COMPOSE_YML).apply {
        withClue(output) { exitCode shouldBe 0 }
        output.trim().lines() shouldBe
          ["start 1.2.3", "kill --signal SIGHUP prometheus", "restart grafana", "image rm old1"]
      }
    }

    "bring_up should end the script when a demo's start fails, before it touches what ran" {
      val script = $$"trap 'ls \"$DEMO_DIR\"' EXIT; start() { false; echo went on; }; $$BRING_UP; bring_up start"
      bash(script, mapOf("docker" to REPLACED_BY_START), COMPOSE_YML).apply {
        exitCode shouldBe 1
        output shouldNotContain "went on"
        output shouldNotContain "changes"
      }
    }

    "remove_untagged should remove the images nothing tags any more" {
      val docker =
        $$"""
        case "$*" in
        *"image inspect"*tagged) echo demo:local ;;
        *"image inspect"*) echo ;;
        *) echo "$*" >>"$DEMO_DIR/removals"; echo "in use" >&2; exit 1 ;;
        esac
        """.trimIndent()
      // Docker refuses to remove one a container still runs, which fails nothing.
      bash($$"remove_untagged 'tagged old1 old2'; cat \"$DEMO_DIR/removals\"", mapOf("docker" to docker)).apply {
        withClue(output) { exitCode shouldBe 0 }
        output.trim().lines() shouldBe ["image rm old1", "image rm old2"]
      }
    }

    "wait_until should run a command until it succeeds, and fail once its time is up" {
      val script = "tries=0; third() { ((++tries == 3)); }; wait_until 30 third; echo \$tries; wait_until 0 false"
      bash(script, NO_SLEEP).apply {
        output.trim() shouldBe "3"
        exitCode shouldBe 1
      }
    }

    // Prometheus's image keeps its data in an unnamed volume, which five of the demos' downs left behind.
    "cmd_down should remove a demo's volumes, and the services only a scenario starts" {
      bash("COMPOSE=(echo compose); cmd_down; ON_DEMAND=(--profile a --profile b); cmd_down").apply {
        withClue(output) { exitCode shouldBe 0 }
        output.trim().lines() shouldBe
          [
            "compose down --volumes --remove-orphans",
            "compose --profile a --profile b down --volumes --remove-orphans",
          ]
      }
    }

    "pull_images should tag each of a release's images, and pull only those Docker doesn't have" {
      val docker =
        """
        case "$*" in
        "image inspect hub/agent:1.2.3") exit 1 ;;
        "image inspect "*) ;;
        *) echo "$*" >&2 ;;
        esac
        """.trimIndent()
      val images = "RELEASED_IMAGES=(hub/proxy hub/agent) IMAGES=(demo/proxy:local demo/agent:local demo/app:local)"
      bash("$images; pull_images 1.2.3", stubs = mapOf("docker" to docker)).apply {
        withClue(output) { exitCode shouldBe 0 }
        output.trim().lines() shouldBe
          [
            "tag hub/proxy:1.2.3 demo/proxy:local",
            "pull --quiet hub/agent:1.2.3",
            "tag hub/agent:1.2.3 demo/agent:local",
          ]
      }
    }

    "print_sockets should name each port a service listens on, and each it's connected to" {
      bash("COMPOSE=(docker compose); print_sockets app 50051 'the proxy'", stubs = mapOf("docker" to sockets(OPEN)))
        .apply {
          withClue(output) { exitCode shouldBe 0 }
          output.trimEnd().lines() shouldBe
            [
              "  Listening:   TCP port 8080",
              "  Listening:   UDP port 5353",
              "  Connected:   to port 443",
              "  Connected:   out to the proxy, on port 50051",
            ]
        }
    }

    // Docker's DNS resolver listens on 127.0.0.11 in every container's network, and isn't the service's.
    "print_sockets should say so when a service listens on nothing, and leave out Docker's resolver" {
      bash("COMPOSE=(docker compose); print_sockets app 50051 'the proxy'", stubs = mapOf("docker" to sockets("")))
        .apply {
          withClue(output) { exitCode shouldBe 0 }
          output.trimEnd() shouldBe "  Listening:   nothing: no TCP port, and no UDP one"
        }
    }

    "print_sockets should say so when the service isn't running" {
      bash("COMPOSE=(docker compose); print_sockets app 50051 'the proxy'", stubs = mapOf("docker" to ":")).apply {
        exitCode shouldBe 1
        output shouldContain "Error: app isn't running"
      }
    }

    "check_docker should say why docker info failed" {
      val docker =
        """
        [ "$1" = info ] || exit 0
        echo 'Client: Docker Engine'
        echo 'permission denied while trying to connect to the Docker daemon socket' >&2
        exit 1
        """.trimIndent()
      bash("check_docker", stubs = mapOf("docker" to docker)).apply {
        exitCode shouldBe 1
        output shouldContain "docker info said: permission denied while trying to connect"
      }
    }
  }

  // Runs [script] in bash once it has sourced bin/demo-lib.sh, with DEMO_DIR a new directory holding [files], and
  // PORTS_FILE its docker/.env, as a compose demo sets them, and each of [stubs] a program on the PATH before the
  // system's, a shell script. JAVA_HOME is unset, so check_jdk runs the java on the PATH, and [variables] are set.
  private fun bash(
    script: String,
    stubs: Map<String, String> = emptyMap(),
    files: Map<String, String> = emptyMap(),
    variables: Map<String, String> = emptyMap(),
  ): Run {
    val dir = createTempDirectory("demo-lib").toFile()
    try {
      val bin = File(dir, "stubs").apply { mkdirs() }
      stubs.forEach { (name, body) ->
        File(bin, name).apply {
          writeText("#!/bin/sh\n$body\n")
          setExecutable(true).shouldBeTrue()
        }
      }
      files.forEach { (path, text) ->
        File(dir, path).apply {
          parentFile.mkdirs()
          writeText(text)
          setExecutable(true)
        }
      }
      val process =
        ProcessBuilder("bash", "-c", "set -euo pipefail; source \"\$DEMO_LIB\"; $script")
          .redirectErrorStream(true)
          .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
          .apply {
            val env = environment()
            env.keys.removeAll(["JAVA_HOME", "MAKEFLAGS", "MAKELEVEL", "MFLAGS"])
            env["PATH"] = bin.path + File.pathSeparator + env["PATH"].orEmpty()
            env["MAKE"] = "make"
            env["DEMO_LIB"] = File(DEMO_LIB).absolutePath
            env["DEMO_DIR"] = dir.path
            env["PORTS_FILE"] = File(dir, ENV_FILE).path
            env.putAll(variables)
          }.start()
      val output = process.inputStream.bufferedReader().use { it.readText() }
      process.waitFor(TIMEOUT_SECS, TimeUnit.SECONDS).shouldBeTrue()
      return Run(process.exitValue(), output)
    } finally {
      dir.deleteRecursively()
    }
  }

  companion object {
    private const val DEMO_LIB = "bin/demo-lib.sh"
    private const val ENV_FILE = "docker/.env"
    private const val TIMEOUT_SECS = 30L

    // A docker with two running services, app and prometheus, whose image a container on app's network runs, printing
    // /proc/net's tables: Docker's resolver's sockets, then [open], the service's.
    private fun sockets(open: String): String =
      """
      case "$*" in
      *"ps --quiet app") echo app123 ;;
      *"ps --quiet prometheus") echo prom123 ;;
      inspect*prom123) echo prom/prometheus ;;
      "run --rm --network container:app123 --entrypoint sh prom/prometheus "*)
        echo '== tcp'
        echo '  sl  local_address rem_address   st'
        echo '   0: 0B00007F:A2D1 00000000:0000 0A'
        echo '== udp'
        echo '   0: 0B00007F:9C40 00000000:0000 07'
        echo '$open'
        ;;
      esac
      """.trimIndent()

    // A TCP and a UDP port listened on, a connection to the proxy, and one to another port, twice, on IPv4 and IPv6.
    private val OPEN =
      """
      == tcp
      0: 00000000:1F90 00000000:0000 0A
      1: 0200A8C0:D431 0300A8C0:C383 01
      2: 0200A8C0:D432 0400A8C0:01BB 01
      == tcp6
      0: 0000000000000000FFFF00000200A8C0:D433 0000000000000000FFFF00000400A8C0:01BB 01
      == udp
      0: 00000000:14E9 00000000:0000 07
      """.trimIndent()

    // What a demo sets for bring_up, and the compose file it reads the ports from
    private const val BRING_UP = "COMPOSE=(docker compose) IMAGES=(demo/app:local)"
    private val COMPOSE_YML = mapOf("docker/compose.yml" to $$"ports: [\"${A_PORT:-8080}:8080\"]\n")

    // A docker whose image is another once the demo's start has run, and whose Grafana is the one it had. What changes
    // something goes in the file the start writes, since bring_up hides what these print.
    private val REPLACED_BY_START =
      $$"""
      case "$*" in
      "image inspect -f {{.Id}} "*) if [ -f "$DEMO_DIR/changes" ]; then echo new1; else echo old1; fi ;;
      "image inspect "*) echo ;;
      *"ps --quiet grafana") echo grafana1 ;;
      *) echo "$*" | sed 's/^compose --progress quiet //' >>"$DEMO_DIR/changes" ;;
      esac
      """.trimIndent()

    // Has a wait try again at once.
    private val NO_SLEEP: Map<String, String> = mapOf("sleep" to ":")

    // A demo.sh whose every scenario fails, which step runs as ./demo.sh from DEMO_DIR.
    private const val FAILING_DEMO = "#!/bin/sh\nexit 3\n"
  }
}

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

package io.prometheus.evals

import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.assertions.throwables.shouldThrow
import java.io.File
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// The checks that run a tool on a coding agent's files. The specs read what each would run, and run only `sh` and
// `true`, so they need no Maven, Docker, or Helm, but for the two that run the real tools, which resolve Ktor, Netty,
// and the Kotlin compiler from Maven Central from cold and so run only with RUN_LLM_EVAL_TOOL_TESTS=true, as the
// container specs do with RUN_CONTAINER_TESTS, never in CI's build.
private const val NANOS_PER_SECOND = 1_000_000_000L

class ToolChecksTest : StringSpec() {
  private val tools =
    Tools(
      repoRoot = File("/repo"),
      release = "4.8.0",
      versions = mapOf("kotlin" to "2.0.0", "ktor" to "3.0.0", "micrometer" to "1.0.0", "prometheus" to "1.0.0"),
      helmImage = "helm:img",
      kubeconformImage = "kubeconform:img",
      kubernetesVersion = "1.30.0",
      crdSchemas = "https://example.com/{{.Group}}.json",
      prometheusImage = "prom:img",
      composeImage = "compose:img",
    )

  private fun files(vararg entries: Pair<String, String>): File {
    val dir = tempdir()
    entries.forEach { (name, text) -> File(dir, name).apply { parentFile.mkdirs() }.writeText(text) }
    return dir
  }

  // The checkout's own catalog and the 4.8.0 release, for the specs that run a tool.
  private fun realTools(): Tools {
    val root = File(".").canonicalFile
    val composeImage =
      Regex("^COMPOSE_IMAGE := (.+)$", RegexOption.MULTILINE).find(File(root, "Makefile").readText())!!.groupValues[1]
    return tools.copy(repoRoot = root, release = "4.8.0", versions = catalogVersions(root), composeImage = composeImage)
  }

  private fun available(vararg command: String): Boolean =
    System.getenv("RUN_LLM_EVAL_TOOL_TESTS") == "true" &&
      runCatching {
        ProcessBuilder(*command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
          .waitFor() == 0
      }.getOrDefault(false)

  init {
    "compileSources should copy only the sources under src/main, never a build file" {
      val dir =
        files(
          "build.gradle.kts" to "x",
          "pom.xml" to "x",
          "src/main/kotlin/App.kt" to "fun main() {}",
          "src/main/resources/application.conf" to "x",
          "src/test/kotlin/T.kt" to "x",
        )
      val into = tempdir()
      compileSources(dir, into) shouldBe ["kotlin/App.kt"]
      File(into, "kotlin/App.kt").readText() shouldBe "fun main() {}"
      File(into, "pom.xml").exists() shouldBe false
    }

    "a compile should build the copied sources in the repo's project, with the case's profile and the release" {
      val dir = tempdir()
      val work = tempdir()
      val command = Compile("ktor").commands(dir, work, tools).single()
      command.take(2) shouldBe ["mvn", "-B"]
      command shouldContainAll
        [
          "-f",
          "/repo/etc/llm-evals/pom.xml",
          "-Pktor",
          "-Dprometheus-proxy.version=4.8.0",
          "-Dcase.dir=${File(work, "sources")}",
          "-Dkotlin.version=2.0.0",
          "-Dktor.version=3.0.0",
          "-Dmicrometer.version=1.0.0",
          "-Dprometheus.version=1.0.0",
        ]
    }

    "promtool should read the file read-only, with no network, in the Makefile's Prometheus image" {
      val dir = tempdir()
      Promtool("prometheus.yml").commands(dir, tempdir(), tools).single() shouldBe
        [
          "docker", "run", "--rm", "--network", "none", "--entrypoint", "promtool", "-v", "$dir:/w:ro", "prom:img",
          "check", "config", "/w/prometheus.yml",
        ]
    }

    "a check whose file the run didn't write should be missing" {
      Promtool("prometheus.yml").run(tempdir(), tempdir(), tools) shouldBe Missing("prometheus.yml")
      Compile(
        "ktor",
      ).run(files("build.gradle.kts" to "x", "src/main/resources/a.conf" to "x"), tempdir(), tools) shouldBe
        Missing("src/main")
      HelmValues("prometheus-proxy", "proxy-values.yaml").run(tempdir(), tempdir(), tools) shouldBe
        Missing("proxy-values.yaml")
      ComposeConfig("compose.yml").run(tempdir(), tempdir(), tools) shouldBe Missing("compose.yml")
    }

    "a command that fails should fail the check with its output" {
      val outcome = runCommand(["sh", "-c", "echo bad; exit 3"], tempdir(), 1.minutes)
      (outcome as Failed).reason shouldContain "bad"
      runCommand(["true"], tempdir(), 1.minutes) shouldBe Passed
    }

    "a command that runs past its limit should fail naming the limit, and take its descendants with it" {
      val pidFile = File(tempdir(), "pid")
      val script = "sleep 31 & echo \$! > ${pidFile.path}; wait"
      val started = System.nanoTime()
      val outcome = runCommand(["sh", "-c", script], tempdir(), 1.seconds)
      val seconds = (System.nanoTime() - started) / NANOS_PER_SECOND
      (seconds < 10) shouldBe true
      (outcome as Failed).reason shouldContain "1s"
      val pid = pidFile.readText().trim().toLong()
      var alive = true
      repeat(50) {
        alive = alive && ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
        if (alive) Thread.sleep(100)
      }
      alive shouldBe false
    }

    "a check should name the images it runs, for run to pull first" {
      HelmValues("prometheus-proxy", "v.yaml").images(tools) shouldBe ["helm:img", "kubeconform:img"]
      Promtool("p.yml").images(tools) shouldBe ["prom:img"]
      Compile("ktor").images(tools) shouldBe []
      ComposeConfig("c.yaml").images(tools) shouldBe ["compose:img"]
    }

    "requiredVariables should name every variable a compose file requires, and leave defaults and optional ones" {
      val compose =
        """
        a: ${'$'}{AGENT_TOKEN:?set it}
        b: ${'$'}{PROXY_CA_PEM?}
        c: ${'$'}{WITH_DEFAULT:-x}
        d: ${'$'}{OPTIONAL}
        e: ${'$'}{HOME:?}
        f: ${'$'}{AGENT_TOKEN:?again}
        """.trimIndent()
      requiredVariables(compose) shouldBe ["AGENT_TOKEN", "PROXY_CA_PEM", "HOME"]
    }

    "ktorExtras should take the io.ktor artifacts and the serialization plugin from a build file, and nothing else" {
      val build =
        """
        plugins { kotlin("jvm") version "2.4.21"; kotlin("plugin.serialization") version "2.4.21" }
        dependencies {
          implementation("io.ktor:ktor-server-content-negotiation:${'$'}ktorVersion")
          implementation("io.ktor:ktor-serialization-kotlinx-json:3.0.0")
          implementation("io.ktor:ktor-server-netty-jvm:${'$'}ktorVersion")
          implementation("org.evil:ktor-server-evil:1.0")
          implementation("com.pambrose:prometheus-proxy-ktor:4.8.0")
        }
        """.trimIndent()
      ktorExtras(build) shouldBe
        KtorExtras(["ktor-serialization-kotlinx-json-jvm", "ktor-server-content-negotiation-jvm"].toSet(), true)
      ktorExtras(
        """implementation(platform("io.ktor:ktor-bom:3.0.0")); implementation("io.ktor:ktor-server-core:3.0.0")""",
      ).artifacts shouldBe ["ktor-server-core-jvm"].toSet()
      ktorExtras("""plugins { id("org.jetbrains.kotlin.plugin.serialization") }""").serialization shouldBe true
      ktorExtras("""implementation("org.evil:ktor-x:1")""") shouldBe KtorExtras()
    }

    "a generated pom should add the artifacts at the catalog's Ktor version, and the serialization plugin" {
      val pom = File("etc/llm-evals/pom.xml").readText()
      val generated = generatePom(pom, KtorExtras(["ktor-server-content-negotiation-jvm"].toSet(), true))
      generated shouldContain "<artifactId>ktor-server-content-negotiation-jvm</artifactId>"
      generated shouldContain "<artifactId>kotlin-maven-serialization</artifactId>"
      generated shouldContain "<plugin>kotlinx-serialization</plugin>"
      generated shouldNotContain "llm-evals:"
      generatePom(pom, KtorExtras()) shouldNotContain "kotlin-maven-serialization"
    }

    "a compose file that requires its secrets from the host should pass".config(
      enabled = available("docker", "info"),
    ) {
      val dir =
        files(
          "compose.yaml" to
            """
            services:
              agent:
                image: x
                environment:
                  AGENT_TOKEN: ${'$'}{LLM_EVALS_TEST_TOKEN:?set it}
                  CA: ${'$'}{LLM_EVALS_TEST_CA?}
            """.trimIndent(),
        )
      ComposeConfig("compose.yaml").run(dir, tempdir(), realTools()) shouldBe Passed
    }

    "a compose file should never read a host file it names outside the run".config(
      enabled = available("docker", "info"),
    ) {
      val host = File(tempdir(), "host.env").apply { writeText("SECRET=from-the-host\n") }
      val dir =
        files(
          "compose.yaml" to
            """
            services:
              agent:
                image: x
                env_file: ${host.absolutePath}
            """.trimIndent(),
        )
      val outcome = ComposeConfig("compose.yaml").run(dir, tempdir(), realTools())
      (outcome as Failed).reason shouldContain host.absolutePath
      outcome.reason shouldNotContain "from-the-host"
    }

    "a ktor app with content negotiation and kotlinx JSON should compile through the generated pom".config(
      enabled = available("mvn", "-v"),
    ) {
      val dir =
        files(
          "build.gradle.kts" to
            """
            plugins { kotlin("jvm"); kotlin("plugin.serialization") }
            dependencies {
              implementation("io.ktor:ktor-server-content-negotiation:${'$'}ktorVersion")
              implementation("io.ktor:ktor-serialization-kotlinx-json:${'$'}ktorVersion")
            }
            """.trimIndent(),
          "src/main/kotlin/App.kt" to
            """
            import io.ktor.serialization.kotlinx.json.json
            import io.ktor.server.application.Application
            import io.ktor.server.application.install
            import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
            import kotlinx.serialization.Serializable

            @Serializable
            data class Reply(val ok: Boolean)

            fun Application.module() {
              install(ContentNegotiation) { json() }
            }
            """.trimIndent(),
        )
      Compile("ktor").run(dir, tempdir(), realTools()) shouldBe Passed
    }

    "every case should have its checks, as the table gives them" {
      CASE_CHECKS.keys shouldBe
        setOf(
          "ktor-plugin",
          "spring-boot-starter",
          "plain-java",
          "docker-tls",
          "helm-two-clusters",
          "ha-pair",
          "metric-filter",
          "scrape-config",
        )
      CASE_CHECKS["helm-two-clusters"] shouldBe
        [HelmValues("prometheus-proxy", "proxy-values.yaml"), HelmValues("prometheus-agent", "agent-values.yaml")]
    }

    "a compose check should run in a container with no network, the copy alone mounted, and no host variable" {
      val work = tempdir()
      File(work, "compose").mkdirs()
      File(work, "compose/compose.yml").writeText(
        """
        services:
          agent:
            image: x
            environment:
              AGENT_TOKEN: ${'$'}{AGENT_TOKEN:?set it}
              PORT: ${'$'}{PORT:-8080}
        """.trimIndent(),
      )
      ComposeConfig("compose.yml").commands(tempdir(), work, tools).single() shouldBe
        [
          "docker", "run", "--rm", "--network", "none", "--entrypoint", "docker",
          "-v", "${File(work, "compose")}:/w:ro", "-w", "/w", "-e", "AGENT_TOKEN=1", "compose:img",
          "compose", "-f", "/w/compose.yml", "config", "--quiet",
        ]
    }

    "a compose check should parse only, in a copy that has the env files the run left uncommitted" {
      val dir =
        files(
          "compose.yml" to
            """
            services:
              proxy:
                image: x
                env_file: .env
              agent:
                image: x
                env_file:
                  - agent.env
                  - path: ./secrets/opt.env
                    required: false
            """.trimIndent(),
          "agent.env" to "A=1",
        )
      val work = tempdir()
      prepareCompose(dir, File(work, "compose"), "compose.yml")
      File(work, "compose/agent.env").readText() shouldBe "A=1"
      File(work, "compose/.env").readText() shouldBe ""
      File(work, "compose/secrets/opt.env").readText() shouldBe ""
      File(dir, ".env").exists() shouldBe false
    }

    "a helm check should extract the release's charts once, then lint, template, and validate them" {
      val dir = files("proxy-values.yaml" to "x: 1")
      val work = tempdir()
      val commands = HelmValues("prometheus-proxy", "proxy-values.yaml").commands(dir, work, tools)
      commands.size shouldBe 4
      commands[0].joinToString(" ") shouldContain "git archive 4.8.0 charts"
      commands[1] shouldContainAll
        ["helm:img", "lint", "--strict", "/charts/prometheus-proxy", "-f", "/w/proxy-values.yaml"]
      commands[2].joinToString(" ") shouldContain "template ci /charts/prometheus-proxy"
      commands[3] shouldContainAll ["kubeconform:img", "1.30.0", "https://example.com/{{.Group}}.json"]
      File(work, "charts").mkdirs()
      HelmValues("prometheus-proxy", "proxy-values.yaml").commands(dir, work, tools).size shouldBe 3
    }

    "catalogVersions should read the catalog as check.sh does, and fail naming a version it lacks" {
      val root = tempdir()
      File(root, "gradle").mkdirs()
      File(root, "gradle/libs.versions.toml").writeText(
        """
        [versions]
        kotlin = "2.4.21"
        ktor = "3.6.2"
        micrometer = "1.18.0"
        prometheus = "1.10.0"
        """.trimIndent(),
      )
      catalogVersions(root) shouldBe
        mapOf("kotlin" to "2.4.21", "ktor" to "3.6.2", "micrometer" to "1.18.0", "prometheus" to "1.10.0")
      File(root, "gradle/libs.versions.toml").writeText("[versions]\nkotlin = \"2.4.21\"\n")
      shouldThrow<IllegalStateException> { catalogVersions(root) }.message shouldContain "ktor"
    }
  }
}

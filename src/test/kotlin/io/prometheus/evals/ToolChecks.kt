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

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction", "UndocumentedPublicProperty")

package io.prometheus.evals

import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlScalar
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration

// The checks that run a tool on the files a coding agent wrote. What a run wrote is never run: the compile reads only
// the sources copied from src/main, `docker compose config` only parses, Helm only lints and templates, and promtool
// only reads the file. Compose and promtool run in containers with no network that see only the run's files, mounted
// read-only, so a file the run names outside them, or a URL, reaches nothing of the host's, and compose sees none of
// the host's variables.
sealed interface Check {
  data class Compile(
    val profile: String,
  ) : Check

  data class ComposeConfig(
    val file: String,
  ) : Check

  data class HelmValues(
    val chart: String,
    val file: String,
  ) : Check

  data class Promtool(
    val file: String,
  ) : Check
}

typealias Compile = Check.Compile
typealias ComposeConfig = Check.ComposeConfig
typealias HelmValues = Check.HelmValues
typealias Promtool = Check.Promtool

// Which tool checks each case's files; the settings check applies to every case, so isn't listed.
val CASE_CHECKS: Map<String, List<Check>> =
  mapOf(
    "ktor-plugin" to [Compile("ktor")],
    "spring-boot-starter" to [Compile("spring-boot")],
    "plain-java" to [Compile("plain")],
    "docker-tls" to [ComposeConfig("compose.yaml")],
    "helm-two-clusters" to
      [HelmValues("prometheus-proxy", "proxy-values.yaml"), HelmValues("prometheus-agent", "agent-values.yaml")],
    "ha-pair" to [Promtool("prometheus.yml")],
    "metric-filter" to [],
    "scrape-config" to [Promtool("prometheus.yml")],
  )

// What the checks need from the checkout and the Makefile: [versions] are gradle/libs.versions.toml's kotlin, ktor,
// micrometer, and prometheus, and the images and Kubernetes settings are the Makefile's, for `make helm-lint`'s
// commands; [composeImage] is the Docker CLI image, with its compose plugin, that the compose check runs in.
data class Tools(
  val repoRoot: File,
  val release: String,
  val versions: Map<String, String>,
  val helmImage: String,
  val kubeconformImage: String,
  val kubernetesVersion: String,
  val crdSchemas: String,
  val prometheusImage: String,
  val composeImage: String,
)

sealed interface Outcome {
  data object Passed : Outcome

  data class Failed(
    val reason: String,
  ) : Outcome

  data class Missing(
    val file: String,
  ) : Outcome
}

typealias Passed = Outcome.Passed
typealias Failed = Outcome.Failed
typealias Missing = Outcome.Missing

private val CATALOG_VERSIONS = ["kotlin", "ktor", "micrometer", "prometheus"]
private val COMPILE_TIMEOUT = 10.minutes
private val TOOL_TIMEOUT = 2.minutes
private val PULL_TIMEOUT = 5.minutes
private const val CONTAINER_VARIABLE = "LLM_EVALS_CONTAINER"
private const val CONTAINER_REFERENCE = "\$$CONTAINER_VARIABLE"
private const val OUTPUT_LINES = 30

// The versions etc/llm-evals/pom.xml takes from the catalog, read as etc/consumer-check/check.sh does.
fun catalogVersions(repoRoot: File): Map<String, String> {
  val catalog = File(repoRoot, "gradle/libs.versions.toml")
  val text = catalog.readText()
  return CATALOG_VERSIONS.associateWith { name ->
    Regex("^${Regex.escape(name)} = \"(.*)\"", RegexOption.MULTILINE).find(text)?.groupValues?.get(1)
      ?: error("No $name version in $catalog")
  }
}

// Copies the *.kt and *.java files under [files]/src/main into [into], keeping their paths below src/main, and returns
// those paths, sorted. Nothing else comes across, so no build file of the run's reaches Maven.
fun compileSources(
  files: File,
  into: File,
): List<String> {
  val main = File(files, "src/main")
  if (!main.isDirectory) return []
  return main
    .walkTopDown()
    .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) && it.extension in ["kt", "java"] }
    .map { it.relativeTo(main).invariantSeparatorsPath }
    .sorted()
    .toList()
    .onEach { path -> File(main, path).copyTo(File(into, path).apply { parentFile.mkdirs() }, overwrite = true) }
}

fun Check.commands(
  files: File,
  work: File,
  tools: Tools,
): List<List<String>> =
  when (this) {
    is Compile -> {
      listOf(compileCommand(this, files, work, tools))
    }

    is ComposeConfig -> {
      listOf(composeCommand(this, work, tools))
    }

    is HelmValues -> {
      helmCommands(this, files, work, tools)
    }

    is Promtool -> {
      listOf(
        [
          "docker", "run", "--rm", "--network", "none", "--entrypoint", "promtool", "-v", "$files:/w:ro",
          tools.prometheusImage,
          "check", "config", "/w/$file",
        ],
      )
    }
  }

fun Check.run(
  files: File,
  work: File,
  tools: Tools,
): Outcome {
  val missing =
    when (this) {
      is Compile -> null
      is ComposeConfig -> file.takeUnless { File(files, it).isFile }
      is HelmValues -> file.takeUnless { File(files, it).isFile }
      is Promtool -> file.takeUnless { File(files, it).isFile }
    }
  if (missing != null) return Missing(missing)
  work.mkdirs()
  val problem = prepare(files, work, tools)
  if (problem != null) return problem
  val timeout = if (this is Compile) COMPILE_TIMEOUT else TOOL_TIMEOUT
  val pulls = images(tools).asSequence().map { pull(it, tools.repoRoot) }
  val runs = commands(files, work, tools).asSequence().map { runNamed(it, tools.repoRoot, timeout) }
  return (pulls + runs).firstOrNull { it !is Passed } ?: Passed
}

// The images the check's commands run, which run pulls first, once per JVM, under a limit of its own, so a cold pull
// isn't counted against a check's.
internal fun Check.images(tools: Tools): List<String> =
  when (this) {
    is Compile -> []
    is ComposeConfig -> [tools.composeImage]
    is HelmValues -> [tools.helmImage, tools.kubeconformImage]
    is Promtool -> [tools.prometheusImage]
  }

private val PULLED = ConcurrentHashMap.newKeySet<String>()

private fun pull(
  image: String,
  dir: File,
): Outcome {
  if (!PULLED.add(image)) return Passed
  val outcome = runCommand(["docker", "pull", "-q", image], dir, PULL_TIMEOUT)
  if (outcome is Failed) PULLED.remove(image)
  return if (outcome is Failed) Failed("docker pull $image: ${outcome.reason}") else outcome
}

// Runs a command that starts a container under a name of its own, so a timeout can remove the container, which killing
// the client leaves running: a `docker run` gets `--name`, and a script takes it from LLM_EVALS_CONTAINER.
private fun runNamed(
  command: List<String>,
  dir: File,
  timeout: Duration,
): Outcome {
  val name = "llm-evals-${UUID.randomUUID()}"
  val named =
    if (command.take(2) == ["docker", "run"]) {
      command.take(2) + listOf("--name", name) + command.drop(2)
    } else {
      command
    }
  return runCommand(named, dir, timeout, name)
}

// What a check needs in place before its commands run: a Compile's sources copied, a ComposeConfig's files copied. An
// outcome that ends the check, if there is one.
private fun Check.prepare(
  files: File,
  work: File,
  tools: Tools,
): Outcome? =
  when (this) {
    is Compile -> {
      val sources = File(work, "sources").apply { deleteRecursively() }
      val extras = extras(files)
      if (!extras.isEmpty()) {
        generatedPom(work).writeText(generatePom(File(tools.repoRoot, "etc/llm-evals/pom.xml").readText(), extras))
      }
      Missing("src/main").takeIf { compileSources(files, sources).isEmpty() }
    }

    is ComposeConfig -> {
      prepareCompose(files, composeCopy(work), file)
      null
    }

    else -> {
      null
    }
  }

// Runs [command] in [dir] with its output merged and a time limit, and fails with the last lines of the output.
fun runCommand(
  command: List<String>,
  dir: File,
  timeout: Duration,
  container: String? = null,
): Outcome {
  val log = File.createTempFile("llm-evals-", ".log")
  try {
    val process =
      try {
        ProcessBuilder(command)
          .directory(dir)
          .redirectErrorStream(true)
          .redirectOutput(log)
          .apply { if (container != null) environment()[CONTAINER_VARIABLE] = container }
          .start()
      } catch (e: java.io.IOException) {
        return Failed("${command.first()} didn't start: ${e.message}")
      }
    if (!process.waitFor(timeout.toJavaDuration().toMillis(), TimeUnit.MILLISECONDS)) {
      val descendants = process.descendants().toList()
      process.destroyForcibly().waitFor()
      descendants.forEach { it.destroyForcibly() }
      if (container != null) removeContainer(container, dir)
      return Failed("${command.first()} took longer than $timeout\n${tail(log)}")
    }
    return if (process.exitValue() == 0) Passed else Failed("exit ${process.exitValue()}\n${tail(log)}")
  } finally {
    log.delete()
  }
}

// Best effort: the container may never have started.
private fun removeContainer(
  name: String,
  dir: File,
) {
  runCatching {
    ProcessBuilder("docker", "rm", "-f", name)
      .directory(dir)
      .redirectErrorStream(true)
      .redirectOutput(ProcessBuilder.Redirect.DISCARD)
      .start()
      .waitFor(PULL_TIMEOUT.inWholeSeconds, TimeUnit.SECONDS)
  }
}

private fun tail(log: File): String = log.readLines().takeLast(OUTPUT_LINES).joinToString("\n")

private fun composeCopy(work: File) = File(work, "compose")

// The variables a compose file requires from the host, `${NAME:?message}` and `${NAME?message}`, which the compose
// container, seeing none of the host's, is given placeholders for.
internal fun requiredVariables(compose: String): List<String> =
  REQUIRED_VARIABLE
    .findAll(compose)
    .map { it.groupValues[1] }
    .distinct()
    .toList()

private val REQUIRED_VARIABLE = Regex("""\$\{([A-Za-z_][A-Za-z0-9_]*):?\?""")

// A value that passes as a string, a PEM-ish text, or a number, for a required variable the run left to the host.
private const val PLACEHOLDER = "1"

// `docker compose config` on the copy, in the Docker CLI image with no network: the copy, mounted read-only, is all of
// the host it sees, and its variables are only a placeholder for each one the copied file requires, so an `env_file`,
// `extends`, or `include` outside the copy, or a URL, finds nothing, and no host variable reaches the file.
private fun composeCommand(
  check: ComposeConfig,
  work: File,
  tools: Tools,
): List<String> {
  val copy = composeCopy(work)
  val text = runCatching { File(copy, check.file).readText() }.getOrDefault("")
  val container: List<String> =
    ["docker", "run", "--rm", "--network", "none", "--entrypoint", "docker", "-v", "$copy:/w:ro", "-w", "/w"]
  val variables = requiredVariables(text).flatMap { ["-e", "$it=$PLACEHOLDER"] }
  val compose: List<String> = [tools.composeImage, "compose", "-f", "/w/${check.file}", "config", "--quiet"]
  return container + variables + compose
}

private fun compileCommand(
  check: Compile,
  files: File,
  work: File,
  tools: Tools,
): List<String> =
  [
    "mvn", "-B", "-q",
    "-f", if (check.extras(files).isEmpty()) "${tools.repoRoot}/etc/llm-evals/pom.xml" else "${generatedPom(work)}",
    "-P${check.profile}",
    "-Dprometheus-proxy.version=${tools.release}",
    "-Dcase.dir=${File(work, "sources")}",
    "-Dbuild.dir=${File(work, "target")}",
  ] + CATALOG_VERSIONS.map { "-D$it.version=${tools.versions.getValue(it)}" }

private fun generatedPom(work: File) = File(work, "llm-evals-pom.xml")

// What the run's build file adds to the ktor profile. The file is read as text and never run, and only io.ktor:ktor-*
// artifacts and the kotlinx serialization plugin come across, so a run can't name other coordinates. Gradle resolves a
// Ktor module's platform artifact by its metadata, which Maven lacks, so each comes as its -jvm artifact.
data class KtorExtras(
  val artifacts: Set<String> = [],
  val serialization: Boolean = false,
) {
  fun isEmpty() = artifacts.isEmpty() && !serialization
}

// The artifacts the ktor profile has already.
private val KTOR_PROFILE_ARTIFACTS = ["ktor-server-netty-jvm", "ktor-server-metrics-micrometer-jvm"]
private val KTOR_ARTIFACT = Regex("""io\.ktor:(ktor-[A-Za-z0-9._-]+)""")
private val SERIALIZATION_PLUGIN =
  Regex("""kotlin\(\s*"plugin\.serialization"\s*\)|org\.jetbrains\.kotlin\.plugin\.serialization""")

fun ktorExtras(buildFile: String): KtorExtras =
  KtorExtras(
    artifacts =
      KTOR_ARTIFACT
        .findAll(buildFile)
        .map { it.groupValues[1].trimEnd('.', '-', '_') }
        .filterNot { it.endsWith("-bom") }
        .map { if (it.endsWith("-jvm")) it else "$it-jvm" }
        .filter { it !in KTOR_PROFILE_ARTIFACTS }
        .toSortedSet(),
    serialization = SERIALIZATION_PLUGIN.containsMatchIn(buildFile),
  )

private fun Compile.extras(files: File): KtorExtras =
  if (profile != "ktor") {
    KtorExtras()
  } else {
    ["build.gradle.kts", "build.gradle"]
      .map { File(files, it) }
      .firstOrNull { it.isFile }
      ?.let { ktorExtras(it.readText()) } ?: KtorExtras()
  }

// The profile's pom with the markers in etc/llm-evals/pom.xml filled in.
internal fun generatePom(
  pom: String,
  extras: KtorExtras,
): String {
  val dependencies =
    extras.artifacts.joinToString("\n") {
      """
      |        <dependency>
      |          <groupId>io.ktor</groupId>
      |          <artifactId>$it</artifactId>
      |          <version>${'$'}{ktor.version}</version>
      |        </dependency>
      """.trimMargin()
    }
  val serializationDependency =
    """
    |<dependencies>
    |              <dependency>
    |                <groupId>org.jetbrains.kotlin</groupId>
    |                <artifactId>kotlin-maven-serialization</artifactId>
    |                <version>${'$'}{kotlin.version}</version>
    |              </dependency>
    |            </dependencies>
    """.trimMargin()
  val compilerPlugins =
    "<compilerPlugins><plugin>kotlinx-serialization</plugin></compilerPlugins>"
  return pom
    .replace("<!-- llm-evals:ktor-dependencies -->", dependencies)
    .replace("<!-- llm-evals:kotlin-plugin-dependencies -->", if (extras.serialization) serializationDependency else "")
    .replace("<!-- llm-evals:kotlin-compiler-plugins -->", if (extras.serialization) compilerPlugins else "")
}

// `make helm-lint`'s commands for one values file: the release's charts, extracted once, then lint --strict, template,
// and kubeconform on the manifests.
private fun helmCommands(
  check: HelmValues,
  files: File,
  work: File,
  tools: Tools,
): List<List<String>> {
  val charts = File(work, "charts")
  val manifests = File(work, "manifests-${check.chart}-${check.file.replace('/', '_')}.yaml")
  val extract =
    [
      "sh", "-c", """cd "$1" && git archive ${tools.release} charts | tar -x -C "$2" """.trim(),
      "sh", "${tools.repoRoot}", "$work",
    ]
  val mounts = ["-v", "$charts:/charts:ro", "-v", "$files:/w:ro"]
  return listOfNotNull(
    extract.takeUnless { charts.isDirectory },
    listOf("docker", "run", "--rm") + mounts +
      listOf(tools.helmImage, "lint", "--strict", "/charts/${check.chart}", "-f", "/w/${check.file}"),
    [
      "sh", "-c",
      """docker run --rm --name "${CONTAINER_REFERENCE}" "$1" "$2" "$3" "$4" "$5" """ +
        """template ci /charts/${check.chart} -f /w/${check.file} > "$6"""",
      "sh", mounts[0], mounts[1], mounts[2], mounts[3], tools.helmImage, "$manifests",
    ],
    [
      "sh", "-c",
      """docker run --rm -i --name "${CONTAINER_REFERENCE}" "$1" -strict -summary -kubernetes-version "$2" """ +
        """-schema-location default -schema-location "$3" - < "$4"""",
      "sh", tools.kubeconformImage, tools.kubernetesVersion, tools.crdSchemas, "$manifests",
    ],
  )
}

// Copies the run's files to [into] and creates empty each env_file a service of [file] names that the run didn't write,
// since it leaves its secrets uncommitted and `docker compose config` fails without them.
internal fun prepareCompose(
  files: File,
  into: File,
  file: String,
) {
  into.deleteRecursively()
  files
    .walkTopDown()
    .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }
    .forEach { it.copyTo(File(into, it.relativeTo(files).path).apply { parentFile.mkdirs() }) }
  val compose = File(into, file)
  val text = runCatching { compose.readText() }.getOrNull() ?: return
  val root = runCatching { yamlDocuments(text) }.getOrNull()?.firstOrNull() as? YamlMap ?: return
  val services = root.resolved("services") as? YamlMap ?: return
  val base = into.canonicalFile
  services.resolvedEntries().values
    .filterIsInstance<YamlMap>()
    .flatMap { envFiles(it.resolved("env_file")) }
    .map { File(compose.parentFile, it).canonicalFile }
    .filter { it.path.startsWith(base.path + File.separator) && !it.exists() }
    .forEach {
      it.parentFile.mkdirs()
      it.createNewFile()
    }
}

private fun envFiles(node: YamlNode?): List<String> =
  when (node) {
    is YamlScalar -> listOf(node.content)

    is YamlList -> node.items.flatMap { item ->
      if (item is YamlMap) envFiles(item.resolved("path")) else envFiles(item)
    }

    else -> []
  }

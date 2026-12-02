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

@file:Suppress("MatchingDeclarationName", "UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.evals

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.Locale
import kotlin.time.Duration.Companion.minutes

// Checks what the coding agent wrote in each run of an eval pass (`make llm-evals`), which `claude plugin eval
// --keep-temp` kept: copies each run's files, checks their settings against the skill's release, runs the case's tool
// checks, and prints a table of the outcomes.

// A run, the files it wrote, the settings among them its release doesn't have, and what each tool check made of them.
data class RunResult(
  val run: EvalRun,
  val files: List<String>,
  val settings: List<String>,
  val checks: List<Pair<Check, Outcome>>,
  // What threw while checking the run, which fails it whatever else it has.
  val error: String? = null,
) {
  // The suite passed it, it wrote files, none of them has an unknown setting, and every check passed.
  val passed: Boolean
    get() = error == null && run.passed && files.isNotEmpty() && settings.isEmpty() &&
      checks.all { it.second is Passed }
}

private fun Check.label(): String =
  when (this) {
    is Compile -> "compile $profile"
    is ComposeConfig -> "compose $file"
    is HelmValues -> "helm $file"
    is Promtool -> "promtool $file"
  }

private fun Outcome.word(): String =
  when (this) {
    is Passed -> "passed"
    is Failed -> "failed"
    is Missing -> "missing"
  }

private fun RunResult.cells(): List<String> {
  val outcomes =
    (
      if (error != null)
      ["error"]
      else if (files.isEmpty())
        ["no files"]
        else
        []
    ) +
      checks.map { (check, outcome) -> "${check.label()} ${outcome.word()}" }
  return [
    run.case,
    run.arm,
    run.index.toString(),
    "${if (run.passed) "passed" else "failed"} (${"%.2f".format(Locale.ROOT, run.score)})",
    if (settings.isEmpty()) "ok" else "${settings.size} unknown",
    outcomes.joinToString(", ").ifEmpty { "none" },
    if (passed) "yes" else "no",
  ]
}

private fun row(cells: List<String>) = cells.joinToString(" | ", "| ", " |")

private fun separator(columns: Int) = "|" + "---|".repeat(columns)

private fun RunResult.failures(): List<String> {
  val who = "${run.case}, ${run.arm}, run ${run.index}"
  val thrown = listOfNotNull(error?.let { "- $who: error `$it`" })
  val unknown = settings.map { "- $who: unknown setting `$it`" }
  val failed =
    checks.mapNotNull { (check, outcome) ->
      (outcome as? Failed)?.let { failure ->
        val reason = failure.reason.trimEnd().lines().joinToString("\n") { "  $it" }
        "- $who: ${check.label()} failed\n  ```\n$reason\n  ```"
      }
    }
  return thrown + unknown + failed
}

// A row per run, then a row per case with each arm's passes over its runs, then each failure's reason, which goes below
// the tables since a tool's multi-line error would break a cell.
fun summaryTable(results: List<RunResult>): String {
  val arms = results.map { it.run.arm }.distinct()
  val runs =
    [
      row(["case", "arm", "run", "suite", "settings", "checks", "pass"]),
      separator(7),
    ] + results.map { row(it.cells()) }
  val rates =
    [row(["case"] + arms), separator(arms.size + 1)] +
      results.groupBy { it.run.case }.map { (case, caseRuns) ->
        row(
          [case] +
            arms.map { arm ->
              val armRuns = caseRuns.filter { it.run.arm == arm }
              "${armRuns.count { it.passed }}/${armRuns.size}"
            },
        )
      }
  val failures = results.flatMap { it.failures() }
  return listOfNotNull(
    runs.joinToString("\n"),
    rates.joinToString("\n"),
    if (failures.isEmpty()) null else "Failures:\n\n" + failures.joinToString("\n"),
  ).joinToString("\n\n")
}

private const val RESULTS_ROOT = "plugins/prometheus-proxy/evals/results"
private val MVN_TIMEOUT = 10.minutes

private fun pluginVersion(repoRoot: File): String =
  Json
    .parseToJsonElement(File(repoRoot, "plugins/prometheus-proxy/.claude-plugin/plugin.json").readText())
    .jsonObject
    .getValue("version")
    .jsonPrimitive.content

// The starter's jar of [version] in the local Maven repository, fetched from Maven Central first.
private fun starterJar(
  repoRoot: File,
  version: String,
): File {
  val artifact = "prometheus-proxy-spring-boot-starter"
  val get =
    runCommand(
      ["mvn", "-B", "-q", "-U", "dependency:get", "-Dartifact=com.pambrose:$artifact:$version"],
      repoRoot,
      MVN_TIMEOUT,
    )
  check(get is Passed) { "mvn couldn't fetch the $artifact $version jar: $get" }
  val jar =
    File(System.getProperty("user.home"), ".m2/repository/com/pambrose/$artifact/$version/$artifact-$version.jar")
  check(jar.isFile) { "No starter jar at $jar" }
  return jar
}

private fun resultsDir(
  repoRoot: File,
  given: String?,
): File =
  given?.let(::File)
    ?: File(repoRoot, RESULTS_ROOT).listFiles { it.isDirectory }.orEmpty().maxByOrNull { it.lastModified() }
    ?: error("No eval results under $RESULTS_ROOT; run `make llm-evals` first")

// A check that throws fails alone, so the run's other checks still give their outcomes.
private fun guarded(
  check: Check,
  files: File,
  work: File,
  tools: Tools,
): Outcome =
  try {
    check.run(files, work, tools)
  } catch (e: Exception) {
    Failed("${e::class.simpleName}: ${e.message}")
  }

// Each run checked by [checkOne]; one that throws gets a failing result with the error, and the rest are still checked,
// so a pass's table never goes missing for one run's failure. A JVM Error still ends the pass.
fun checkRuns(
  runs: List<EvalRun>,
  checkOne: (EvalRun) -> RunResult,
): List<RunResult> =
  runs.map { run ->
    try {
      checkOne(run)
    } catch (e: Exception) {
      RunResult(run, [], [], [], "${e::class.simpleName}: ${e.message}")
    }
  }

private fun checkRun(
  run: EvalRun,
  out: File,
  work: File,
  release: Release,
  tools: Tools,
): RunResult {
  val key = "${run.case}/${run.arm}-${run.index}"
  val files = File(out, key).apply { deleteRecursively() }
  val written = gatherFiles(run, files)
  val settings = if (written.isEmpty()) [] else unknownSettings(files, release)
  val checks =
    if (written.isEmpty())
      []
      else
      CASE_CHECKS[run.case].orEmpty().map {
        it to
      guarded(it, files, File(work, key), tools)
      }
  return RunResult(run, written, settings, checks)
}

fun main(args: Array<String>) {
  val options =
    // The Makefile's recipe continues across lines inside --args, whose leading tabs reach here with the words.
    args.map { it.trim() }.filter { it.isNotEmpty() }.chunked(2).associate { (name, value) ->
      require(name.startsWith("--")) { "Unexpected argument $name" }
      name.removePrefix("--") to value
    }

  fun option(name: String) = requireNotNull(options[name]) { "Missing --$name" }

  val repoRoot = File(".").canonicalFile
  val results = resultsDir(repoRoot, options["results"])
  val version = pluginVersion(repoRoot)
  val release = Release.at(version, starterJar(repoRoot, version))
  val tools =
    Tools(
      repoRoot = repoRoot,
      release = version,
      versions = catalogVersions(repoRoot),
      helmImage = option("helm-image"),
      kubeconformImage = option("kubeconform-image"),
      kubernetesVersion = option("kubernetes-version"),
      crdSchemas = option("crd-schemas"),
      prometheusImage = option("prometheus-image"),
      composeImage = option("compose-image"),
    )
  val out = File(repoRoot, "build/llm-evals/${results.name}").apply { mkdirs() }
  val work = File(out, "work").apply { deleteRecursively() }
  val table =
    summaryTable(
      checkRuns(evalRuns(File(results, "aggregate-result.json"))) {
      checkRun(it, out, work, release, tools)
    },
    )
  File(out, "summary.md").writeText(table + "\n")
  println(table)
}

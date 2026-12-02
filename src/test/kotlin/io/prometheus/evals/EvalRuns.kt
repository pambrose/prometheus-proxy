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

@file:Suppress("MatchingDeclarationName")

package io.prometheus.evals

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * One run of one case in one arm of an eval pass, and the directory `--keep-temp` kept for it, if it has one. It
 * [passed] when the suite's scored graders passed it: the run has grader results, every grader whose `scored` isn't
 * `false` passed, and the cost ceiling skipped none of its paid graders.
 */
data class EvalRun(
  val case: String,
  val arm: String,
  val index: Int,
  val passed: Boolean,
  val score: Double,
  val runDir: File?,
)

/** The runs `aggregate-result.json` lists, cases in its order and arms as its `arms` keys give them. */
fun evalRuns(aggregate: File): List<EvalRun> {
  val root = Json.parseToJsonElement(aggregate.readText()).jsonObject
  return root.getValue("cases").jsonArray.flatMap { caseElement ->
    val case = caseElement.jsonObject
    val name = case.getValue("name").jsonPrimitive.content
    case.getValue("arms").jsonObject.flatMap { (arm, runs) ->
      runs.jsonArray.mapIndexed { i, run -> toRun(name, arm, i + 1, run.jsonObject) }
    }
  }
}

private fun toRun(
  case: String,
  arm: String,
  index: Int,
  run: JsonObject,
): EvalRun {
  // The trace is <run>/out/trace.jsonl, so the run's directory is two levels above it.
  val trace = run["tracePath"]?.jsonPrimitive?.content
  return EvalRun(
    case = case,
    arm = arm,
    index = index,
    passed = scoredGradersPassed(run),
    score = run.getValue("score").jsonPrimitive.double,
    runDir = trace?.let { File(it).parentFile?.parentFile },
  )
}

// The run's own `passed` isn't read: the docs don't define it, and `make llm-evals` passes `--threshold 0`, under
// which a field derived from the threshold would pass every run. A run that ended on an API error has no grader
// results, so it fails. A grader the two-arm run doesn't score, such as the skill's indicator, is `scored: false`, and
// doesn't count; one that gives no `scored` does. A run whose paid graders, its judges, `--max-cost-usd` skipped is
// `skippedPaidGraders: true`, and may leave them out, so it fails, or it would pass on its free graders alone.
private fun scoredGradersPassed(run: JsonObject): Boolean {
  val graders = (run["graders"] as? JsonArray).orEmpty().map { it.jsonObject }
  return run.flag("skippedPaidGraders") != true &&
    graders.isNotEmpty() &&
    graders.all { it.flag("scored") == false || it.flag("passed") == true }
}

private fun JsonObject.flag(key: String): Boolean? = get(key)?.jsonPrimitive?.booleanOrNull

/**
 * Copies the files the coding agent wrote in [run]'s `cwd` into [into], returning their relative paths, sorted.
 * The harness leaves the run directory read-only and its `sealed` directory at mode 000, so this opens both to their
 * owner first. A symlink is skipped, never followed out of the run.
 */
fun gatherFiles(
  run: EvalRun,
  into: File,
): List<String> {
  val runDir = run.runDir ?: return []
  val sealed = File(runDir, "sealed")
  for (dir in [runDir, sealed]) {
    dir.setReadable(true, true)
    dir.setExecutable(true, true)
  }
  val cwd = File(sealed, "home/cwd").toPath()
  if (!Files.isDirectory(cwd, NOFOLLOW_LINKS)) return []
  return Files.walk(cwd).use { paths ->
    paths
      .filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }
      .map { path ->
        val relative = cwd.relativize(path).toString()
        val target = File(into, relative).toPath()
        Files.createDirectories(target.parent)
        Files.copy(path, target, REPLACE_EXISTING)
        relative
      }.toList()
      .sorted()
  }
}

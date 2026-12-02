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
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.shouldBe
import java.io.File
import java.nio.file.Files

// What a `claude plugin eval --keep-temp` pass leaves: aggregate-result.json names each run's trace, and the run's
// directory, two levels above it, holds the coding agent's files in sealed/home/cwd.
class EvalRunsTest : StringSpec() {
  private fun keptRun(
    files: Map<String, String>,
    links: Map<String, File> = emptyMap(),
  ): EvalRun {
    val dir = tempdir()
    val cwd = File(dir, "sealed/home/cwd").apply { mkdirs() }
    files.forEach { (name, text) -> File(cwd, name).apply { parentFile.mkdirs() }.writeText(text) }
    links.forEach { (name, target) -> Files.createSymbolicLink(File(cwd, name).toPath(), target.toPath()) }
    File(dir, "sealed").setExecutable(false, false)
    File(dir, "sealed").setReadable(false, false)
    File(dir, "sealed").setWritable(false, false)
    dir.setWritable(false, false)
    return EvalRun("c", "with", 1, true, 1.0, dir)
  }

  init {
    "evalRuns should read each case's runs in each arm, with the directory two levels above the run's trace" {
      val aggregate = tempfile().apply { writeText(AGGREGATE) }
      evalRuns(aggregate) shouldBe
        [
          EvalRun(
            case = "scrape-config",
            arm = "with",
            index = 1,
            passed = true,
            score = 1.0,
            runDir = File("/tmp/e-aaa"),
          ),
          EvalRun(
            case = "scrape-config",
            arm = "without",
            index = 1,
            passed = false,
            score = 0.5,
            runDir = File("/tmp/e-bbb"),
          ),
          EvalRun(case = "scrape-config", arm = "without", index = 2, passed = false, score = 0.0, runDir = null),
        ]
    }

    "evalRuns should pass a run only when its scored graders passed, whatever the run's own passed says" {
      val aggregate = tempfile().apply { writeText(GRADED) }
      evalRuns(aggregate).map { it.passed } shouldBe [false, true, false, false]
    }

    "evalRuns should fail a run whose paid graders the cost ceiling skipped, though its free graders passed" {
      val aggregate = tempfile().apply { writeText(SKIPPED_PAID) }
      evalRuns(aggregate).map { it.passed } shouldBe [false, true]
    }

    "gatherFiles should copy what the coding agent wrote, opening the run's sealed directory" {
      val run = keptRun(files = mapOf("prometheus.yml" to "scrape_configs: []", "conf/agent.conf" to "agent {}"))
      val into = tempdir()
      gatherFiles(run, into) shouldBe ["conf/agent.conf", "prometheus.yml"]
      File(into, "prometheus.yml").readText() shouldBe "scrape_configs: []"
    }

    "gatherFiles should skip a symlink, never following it out of the run" {
      val outside = tempfile().apply { writeText("secret") }
      val run = keptRun(files = mapOf("a.conf" to "agent {}"), links = mapOf("leak.conf" to outside))
      gatherFiles(run, tempdir()) shouldBe ["a.conf"]
    }

    "gatherFiles should find nothing for a run with no directory" {
      gatherFiles(EvalRun("c", "with", 1, false, 0.0, null), tempdir()) shouldBe []
    }
  }

  companion object {
    private val AGGREGATE =
      """
      {"schemaVersion":1,"cases":[{"name":"scrape-config","dir":"evals/x","arms":{
        "with":[{"score":1,"passed":true,"error":null,"tracePath":"/tmp/e-aaa/out/trace.jsonl","graders":[
          {"name":"exists","passed":true,"scored":true}]}],
        "without":[
          {"score":0.5,"passed":false,"error":null,"tracePath":"/tmp/e-bbb/out/trace.jsonl","graders":[
            {"name":"exists","passed":true,"scored":true},{"name":"criteria","passed":false,"scored":true}]},
          {"score":0,"passed":false,"error":"timed out"}]}}]}
      """.trimIndent()

    // Two runs whose graders all passed: one whose judges `--max-cost-usd` skipped, which leaves them out, and one
    // that says it skipped none.
    private val SKIPPED_PAID =
      """
      {"schemaVersion":1,"cases":[{"name":"scrape-config","dir":"evals/x","arms":{"with":[
        {"score":1,"passed":true,"error":null,"skippedPaidGraders":true,"graders":[
          {"name":"exists","passed":true,"weight":1,"explanation":"","withOnly":false,"scored":true}]},
        {"score":1,"passed":true,"error":null,"skippedPaidGraders":false,"graders":[
          {"name":"exists","passed":true,"weight":1,"explanation":"","withOnly":false,"scored":true},
          {"name":"criteria","passed":true,"weight":1,"explanation":"","withOnly":false,"scored":true}]}]}}]}
      """.trimIndent()

    // Four runs, each of which the JSON calls passed: one whose scored grader failed; one whose only failure is a
    // grader the two-arm run doesn't score, beside one that gives no `scored`; one with no grader results; and one that
    // ended on an API error, with none at all.
    private val GRADED =
      """
      {"schemaVersion":1,"cases":[{"name":"scrape-config","dir":"evals/x","arms":{"with":[
        {"score":1,"passed":true,"error":null,"graders":[
          {"name":"exists","passed":true,"weight":1,"explanation":"","withOnly":false,"scored":true},
          {"name":"criteria","passed":false,"weight":1,"explanation":"","withOnly":false,"scored":true}]},
        {"score":1,"passed":true,"error":null,"graders":[
          {"name":"exists","passed":true,"weight":1,"explanation":""},
          {"name":"skill","passed":false,"weight":1,"explanation":"","withOnly":true,"scored":false}]},
        {"score":1,"passed":true,"error":null,"graders":[]},
        {"score":0,"passed":true,"error":"API Error: 529"}]}}]}
      """.trimIndent()
  }
}

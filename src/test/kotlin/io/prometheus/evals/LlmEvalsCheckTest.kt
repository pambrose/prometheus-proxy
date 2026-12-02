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
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

// The table the check prints: a row per run, the passes of each case in each arm, and below them each failure's reason,
// which a multi-line tool error would break a table cell with.
class LlmEvalsCheckTest : StringSpec() {
  private fun result(
    suite: Boolean = true,
    files: List<String> = ["f"],
    settings: List<String> = [],
    checks: List<Pair<Check, Outcome>> = [],
    arm: String = "with",
  ) = RunResult(EvalRun("scrape-config", arm, 1, suite, if (suite) 1.0 else 0.0, null), files, settings, checks)

  init {
    "a run should pass only when the suite passed it and every check did" {
      result(suite = true, checks = [Promtool("p") to Passed]).passed shouldBe true
      result(suite = false, checks = [Promtool("p") to Passed]).passed shouldBe false
      result(suite = true, settings = ["agent.conf: agent.x"]).passed shouldBe false
      result(suite = true, checks = [Promtool("p") to Missing("p")]).passed shouldBe false
      result(suite = true, checks = [Promtool("p") to Failed("bad")]).passed shouldBe false
      result(suite = true, files = []).passed shouldBe false
    }

    "the summary should give each run a row, each case its pass rate in each arm, and each failure its reason" {
      summaryTable(TWO_RUNS) shouldBe TWO_RUNS_TABLE
    }

    "a summary of passes alone should have no failures list" {
      summaryTable([result(checks = [Promtool("p") to Passed])]) shouldBe
        """
        | case | arm | run | suite | settings | checks | pass |
        |---|---|---|---|---|---|---|
        | scrape-config | with | 1 | passed (1.00) | ok | promtool p passed | yes |

        | case | with |
        |---|---|
        | scrape-config | 1/1 |
        """.trimIndent()
    }

    "a run whose check throws should still yield a failing row with the error listed, and the next run be checked" {
      val first = EvalRun("scrape-config", "with", 1, true, 1.0, null)
      val second = first.copy(index = 2)
      val results =
        checkRuns([first, second]) { run ->
          if (run.index == 1) error("disk on fire")
          result(checks = [Promtool("p") to Passed])
        }
      results.map { it.passed } shouldBe [false, true]
      results[0].run shouldBe first
      val table = summaryTable(results)
      table.lines()[2] shouldBe "| scrape-config | with | 1 | passed (1.00) | ok | error | no |"
      table.lines()[3] shouldBe "| scrape-config | with | 1 | passed (1.00) | ok | promtool p passed | yes |"
      table shouldContain "- scrape-config, with, run 1: error `IllegalStateException: disk on fire`"
    }

    "a run that kept nothing and a check whose file is missing should say so in their cells" {
      val table = summaryTable([result(files = [], checks = [Promtool("prometheus.yml") to Missing("prometheus.yml")])])
      table.lines()[2] shouldBe
        "| scrape-config | with | 1 | passed (1.00) | ok | no files, promtool prometheus.yml missing | no |"
    }

    "a run's suite cell should show the suite's score beside its verdict" {
      val partial = RunResult(EvalRun("scrape-config", "without", 2, false, 0.73, null), ["f"], [], [])
      summaryTable([partial]).lines()[2] shouldBe "| scrape-config | without | 2 | failed (0.73) | ok | none | no |"
    }
  }

  companion object {
    private val TWO_RUNS =
      [
        RunResult(
          EvalRun("scrape-config", "with", 1, true, 1.0, null),
          ["prometheus.yml"],
          [],
          [Promtool("prometheus.yml") to Passed],
        ),
        RunResult(
          EvalRun("scrape-config", "without", 1, true, 1.0, null),
          ["prometheus.yml"],
          ["prometheus.yml: scrape_timeout"],
          [Promtool("prometheus.yml") to Failed("exit 1\nbad yaml\nline 3")],
        ),
      ]

    private val TWO_RUNS_TABLE =
      """
      | case | arm | run | suite | settings | checks | pass |
      |---|---|---|---|---|---|---|
      | scrape-config | with | 1 | passed (1.00) | ok | promtool prometheus.yml passed | yes |
      | scrape-config | without | 1 | passed (1.00) | 1 unknown | promtool prometheus.yml failed | no |

      | case | with | without |
      |---|---|---|
      | scrape-config | 1/1 | 0/1 |

      Failures:

      - scrape-config, without, run 1: unknown setting `prometheus.yml: scrape_timeout`
      - scrape-config, without, run 1: promtool prometheus.yml failed
        ```
        exit 1
        bad yaml
        line 3
        ```
      """.trimIndent()
  }
}

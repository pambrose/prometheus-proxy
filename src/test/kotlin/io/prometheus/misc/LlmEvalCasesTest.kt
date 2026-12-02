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

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.prometheus.evals.CASE_CHECKS
import java.io.File

// The cases `make llm-evals` runs with the prometheus-proxy skill and without it, under the plugin's evals/. Each is
// one the check (`make llm-evals-check`) knows, and the check knows no case that isn't here. Each has a prompt, a
// judge, and the indicator that the skill fired. A prompt reads as a user's request, so it names no setting, artifact
// coordinate, page of the docs site, or the skill: any of them would tell the run without the skill what the skill
// would have.
class LlmEvalCasesTest : StringSpec() {
  // Each case's directory: every directory under evals/ but the results `claude plugin eval` writes there.
  private val caseDirs by lazy {
    File(EVALS_DIR).listFiles().orEmpty().filter { it.isDirectory && it.name != RESULTS }.sortedBy { it.name }
  }

  private fun graders(case: File): List<String> =
    case.resolve("graders").listFiles().orEmpty().filter { it.extension == "md" }.map { it.readText() }

  init {
    "every case should be one the check knows, and the check should know no case that isn't here" {
      caseDirs.map { it.name }.toSet() shouldBe CASE_CHECKS.keys
    }

    "every case should have a prompt, a judge, and the skill indicator" {
      caseDirs
        .filterNot {
          it.resolve("prompt.md").isFile &&
            graders(it).any { "type: llm" in it } &&
            graders(it).any { "tool: Skill" in it }
        }.map { it.name } shouldBe []
    }

    "no prompt should give the answer away" {
      caseDirs.flatMap { case ->
        val prompt = case.resolve("prompt.md").readText().substringAfter("\n---\n")
        GIVEAWAYS.filter { it.containsMatchIn(prompt) }.map { "${case.name}: ${it.pattern}" }
      } shouldBe []
    }
  }

  companion object {
    private const val EVALS_DIR = "plugins/prometheus-proxy/evals"
    private const val RESULTS = "results"

    // The docs site and its LLM index, the artifacts' group and the plugin's and starter's coordinates, the skill, and
    // a config key, such as agent.proxy.endpoints: a dotted name under proxy or agent whose last part isn't a file's
    // extension, so agent.conf isn't one, an API's name, and the variables the agent and the proxy read.
    private val GIVEAWAYS: List<Regex> =
      [
        Regex("""prometheus-proxy\.com""", RegexOption.IGNORE_CASE),
        Regex("""llms\.txt""", RegexOption.IGNORE_CASE),
        Regex("""com\.pambrose""", RegexOption.IGNORE_CASE),
        Regex("""\bskill\b""", RegexOption.IGNORE_CASE),
        Regex("""prometheus-proxy-(ktor|spring)""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:proxy|agent)(?:\.[A-Za-z][A-Za-z0-9]*)+\b(?<!\.(?:conf|json|kts?|java|xml|ya?ml|properties))"""),
        Regex("""\b(?:EmbeddedAgentConfig|PrometheusProxyAgent|fromEnvironment|embeddedAgent)\b"""),
        Regex("""\bPROMETHEUS_(?:PROXY|AGENT)\w*"""),
        Regex("""\b(?:PROXY_HOSTNAME|AGENT_TOKEN)\b"""),
      ]
  }
}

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

package io.prometheus.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.prometheus.Agent
import io.prometheus.common.agentOptions
import com.pambrose.common.util.runCatchingCancellable

/**
 * What an agent keeps for its dashboard and for a proxy's view of it: the activity feed and the scrape history while
 * the dashboard is on or `agent.dashboard.showOnProxy` is, and the one Scrape now both share.
 */
class AgentDashboardWiringTest : StringSpec() {
  private val created = mutableListOf<Agent>()

  private fun agent(vararg args: String): Agent =
    Agent(
      agentOptions(args.toList(), exitOnMissingConfig = false),
      inProcessServerName = "agent-wiring-${System.nanoTime()}",
      testMode = true,
    ).also { created += it }

  init {
    afterTest {
      created.forEach { agent ->
        runCatching { agent.grpcService.shutDown() }
        runCatchingCancellable { agent.agentHttpService.close() }
      }
      created.clear()
    }

    "an agent should keep its activity feed and scrape history with its dashboard off while it shows on the proxy" {
      agent().run {
        showsOnProxy shouldBe true
        activityLog.shouldNotBeNull()
        scrapeHistory.shouldNotBeNull()
        dashboardService.shouldBeNull()
      }
    }

    "an agent with showOnProxy off and its dashboard off should keep neither" {
      agent("-Dagent.dashboard.showOnProxy=false").run {
        activityLog.shouldBeNull()
        scrapeHistory.shouldBeNull()
      }
    }

    "the agent's dashboard and the relay should share one Scrape now" {
      val withDashboard = agent("--dashboard")
      withDashboard.scrapeNow.shouldNotBeNull()
      withDashboard.dashboardService.shouldNotBeNull()
      agent("-Dagent.dashboard.scrapeNowEnabled=false").scrapeNow.shouldBeNull()
    }
  }
}

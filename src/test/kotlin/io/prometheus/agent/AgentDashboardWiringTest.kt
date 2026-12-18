@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.prometheus.Agent
import io.prometheus.common.agentOptions
import com.pambrose.common.util.runCatchingCancellable

/**
 * What an agent keeps for its dashboard and for a proxy's view of it: the activity feed and the scrape history while
 * the dashboard is on or `agent.dashboard.showOnProxy` is, the history recording from the start only with the dashboard
 * on, the relay only while it shows on the proxy, and the one Scrape now both share.
 */
class AgentDashboardWiringTest : StringSpec() {
  private val created = mutableListOf<Agent>()

  private fun agent(vararg args: String): Agent =
    Agent(
      agentOptions(args.toList(), exitOnMissingConfig = false),
      inProcessServerName = "agent-wiring-${System.nanoTime()}",
      testMode = true,
    ).also { created += it }

  // The Scrape now [owner], the agent's dashboard or its relay, serves its scrapes with: a private field of each
  private fun scrapeNowOf(owner: Any): Any? =
    owner.javaClass.getDeclaredField("scrapeNow").apply { isAccessible = true }.get(owner)

  init {
    afterTest {
      created.forEach { agent ->
        runCatching { agent.grpcService.shutDown() }
        runCatchingCancellable { agent.agentHttpService.close() }
      }
      created.clear()
    }

    // The history records only once a proxy grants the relay (AgentGrpcService.registerAgent).
    "an agent should keep its activity feed and scrape history with its dashboard off while it shows on the proxy" {
      agent().run {
        showsOnProxy shouldBe true
        activityLog.shouldNotBeNull()
        scrapeHistory.shouldNotBeNull().recording.shouldBeFalse()
        relay.shouldNotBeNull()
        dashboardService.shouldBeNull()
      }
    }

    "an agent with its dashboard on should record its scrape history from the start" {
      agent("--dashboard").scrapeHistory.shouldNotBeNull().recording.shouldBeTrue()
    }

    "an agent with showOnProxy off and its dashboard off should keep neither, and have no relay" {
      agent("-Dagent.dashboard.showOnProxy=false").run {
        activityLog.shouldBeNull()
        scrapeHistory.shouldBeNull()
        relay.shouldBeNull()
      }
    }

    // One, so its limits, four at once and a cooldown by path, hold across the agent's page and the proxy's view of it
    "the agent's dashboard and the relay should share one Scrape now" {
      agent("--dashboard").run {
        val shared = scrapeNow.shouldNotBeNull()
        scrapeNowOf(dashboardService.shouldNotBeNull()) shouldBeSameInstanceAs shared
        scrapeNowOf(relay.shouldNotBeNull()) shouldBeSameInstanceAs shared
      }
      agent("-Dagent.dashboard.scrapeNowEnabled=false").scrapeNow.shouldBeNull()
    }
  }
}

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent.dashboard

import com.pambrose.common.util.runCatchingCancellable
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.prometheus.Agent
import io.prometheus.agent.AgentActivityKind
import io.prometheus.common.agentOptionsFromConfig
import io.prometheus.common.dashboard.RowFilter
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

/**
 * [AgentDashboardService]'s site as the push loop reads it: a write to the agent's activity feed is one of its changes,
 * each of which wakes the loop and retires the cached snapshot, and the feed's count at the start is not; and a page's
 * views compared without their message count. How a change reaches the pages is `DashboardPushTest`'s, and the pages a
 * real agent serves `AgentWebDashboardTest`'s.
 */
class AgentDashboardServiceTest : StringSpec() {
  // An agent with its dashboard, built and never started, for [block]; its services closed after it.
  private suspend fun withAgent(block: suspend (Agent) -> Unit) {
    val agent =
      Agent(
        agentOptionsFromConfig("agent.dashboard.enabled = true"),
        inProcessServerName = "agent-dashboard-service-${System.nanoTime()}",
        testMode = true,
      )
    try {
      block(agent)
    } finally {
      runCatching { agent.grpcService.shutDown() }
      runCatchingCancellable { agent.agentHttpService.close() }
    }
  }

  init {
    // Replaced with no changes at all, the agent's pages were pushed to on the tick alone, and its page GETs rendered a
    // snapshot up to an interval old, with no test failing.
    "a write to the activity feed should be one of the site's changes, and the feed's count at the start none" {
      withAgent { agent ->
        val changes = agent.dashboardService.shouldNotBeNull().site.changes
        coroutineScope {
          // Started at once, so it has read the feed's count at the start, and is waiting, before anything is recorded.
          val first = async(start = CoroutineStart.UNDISPATCHED) { changes.first() }
          first.isCompleted.shouldBeFalse()

          agent.activityLog.shouldNotBeNull().record(AgentActivityKind.CONNECTED)

          withTimeout(5.seconds) { first.await() } shouldBe 1L
        }
      }
    }

    // Every message carries the page's count of messages, so compared whole, a page sending a new count in a loop had
    // the agent render its whole frame every interval, though the page showed the same thing.
    "a page's views should be compared without its message count" {
      withAgent { agent ->
        val site = agent.dashboardService.shouldNotBeNull().site
        val shown = AgentView(seq = 3)

        site.unstamped(AgentView(seq = 4)) shouldBe site.unstamped(shown)
        site.unstamped(AgentView(layout = AgentLayout.ACTIVITY, seq = 3)) shouldNotBe site.unstamped(shown)
        site.unstamped(AgentView(selectedPath = "app_metrics", seq = 3)) shouldNotBe site.unstamped(shown)
        site.unstamped(AgentView(filter = RowFilter.of("east", problemsOnly = false), seq = 3)) shouldNotBe
          site.unstamped(shown)
      }
    }
  }
}

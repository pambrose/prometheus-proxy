@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import com.pambrose.common.dsl.KtorDsl.get
import com.pambrose.common.dsl.KtorDsl.withHttpClient
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.prometheus.common.ScrapeResults
import io.prometheus.common.TestPorts
import io.prometheus.harness.support.HarnessSetup
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.withPrefix
import io.prometheus.proxy.AgentContext
import io.prometheus.proxy.RemovalReason
import io.prometheus.proxy.ScrapeRequestWrapper
import kotlinx.coroutines.CompletableDeferred
import kotlin.time.Duration.Companion.seconds

// The backlog health checks on both sides exist so Kubernetes can take an overloaded agent or proxy out
// of rotation, and neither unhealthy branch had ever been evaluated: the registries are protected, so the
// admin /healthcheck servlet is the supported way to read them. Dropwizard's servlet answers 200 when every
// check passes and 500 when any fails, with each check's message in the body.
class InProcessHealthCheckTest : StringSpec() {
  companion object : HarnessSetup() {
    private const val SERVER_NAME = "health-check"
    private const val HTTP_PORT = TestPorts.HEALTH_CHECK_HTTP_PORT
    private const val PROXY_ADMIN_PORT = TestPorts.HEALTH_CHECK_PROXY_ADMIN_PORT
    private const val AGENT_ADMIN_PORT = TestPorts.HEALTH_CHECK_AGENT_ADMIN_PORT
    private const val DASHBOARD_PORT = TestPorts.HEALTH_CHECK_DASHBOARD_PORT

    // Low so the proxy-side check can be tripped with a couple of queued requests.
    private const val PROXY_BACKLOG_THRESHOLD = 2
  }

  // Dropwizard's servlet answers 200 when every check passes and 500 when any fails, with each check's
  // message in the body, so a status plus a substring is the whole assertion at every call site.
  private suspend fun healthCheck(
    port: Int,
    expected: HttpStatusCode,
    vararg contains: String,
  ) = withHttpClient {
    get("$port/healthcheck".withPrefix()) { response ->
      response.status shouldBe expected
      val body = response.bodyAsText()
      contains.forEach { body shouldContain it }
    }
  }

  init {
    beforeSpec {
      setupProxyAndAgent(
        proxyPort = HTTP_PORT,
        proxySetup = {
          startProxy(
            serverName = SERVER_NAME,
            adminEnabled = true,
            proxyPort = HTTP_PORT,
            args = [
              "-Dproxy.admin.port=$PROXY_ADMIN_PORT",
              "-Dproxy.internal.scrapeRequestBacklogUnhealthySize=$PROXY_BACKLOG_THRESHOLD",
              // The dashboard registers its own check, which is otherwise never evaluated.
              "--dashboard",
              "--dashboard_port",
              "$DASHBOARD_PORT",
            ],
          )
        },
        agentSetup = {
          startAgent(
            serverName = SERVER_NAME,
            adminEnabled = true,
            args = ["-Dagent.admin.port=$AGENT_ADMIN_PORT"],
          )
        },
      )
    }

    afterSpec {
      takeDownProxyAndAgent()
    }

    "the proxy health check should report every registered check healthy, the dashboard's included" {
      healthCheck(
        PROXY_ADMIN_PORT,
        HttpStatusCode.OK,
        "\"dashboard_service\"",
        "\"agent_scrape_request_backlog\"",
      )
    }

    "the agent backlog check should turn unhealthy at the threshold and recover below it" {
      val threshold = agent.agentConfigVals.internal.scrapeRequestBacklogUnhealthySize
      val connection = eventually(5.seconds) { agent.currentConnection.shouldNotBeNull() }
      val gate = CompletableDeferred<Unit>()
      try {
        // As many scrapes as the agent runs at once, each waiting at the gate, and the threshold's worth behind them
        repeat(agent.options.maxConcurrentHttpClients + threshold) {
          connection.sendScrapeRequestAction {
            gate.await()
            ScrapeResults(srAgentId = agent.agentId, srScrapeId = -1)
          }
        }
        eventually(5.seconds) { agent.scrapeRequestBacklogSize shouldBe threshold }
        healthCheck(
          AGENT_ADMIN_PORT,
          HttpStatusCode.InternalServerError,
          "Scrape request backlog size $threshold >= threshold $threshold",
        )
      } finally {
        gate.complete(Unit)
      }

      eventually(5.seconds) { agent.scrapeRequestBacklogSize shouldBe 0 }
      healthCheck(AGENT_ADMIN_PORT, HttpStatusCode.OK, "\"scrape_request_backlog_check\"")
    }

    "the proxy backlog check should name an agent whose queue reaches the threshold and recover once it is gone" {
      // A context nothing ever reads from, so its queue only grows.
      val backlogged = AgentContext("backlogged").also { proxy.agentContextManager.addAgentContext(it) }
      try {
        repeat(PROXY_BACKLOG_THRESHOLD) {
          backlogged.writeScrapeRequest(ScrapeRequestWrapper(backlogged, "metrics", "", "", "", false))
        }
        healthCheck(PROXY_ADMIN_PORT, HttpStatusCode.InternalServerError, "Large agent scrape request backlog")
      } finally {
        proxy.removeAgentContext(backlogged.agentId, RemovalReason.TERMINATION)
      }

      healthCheck(PROXY_ADMIN_PORT, HttpStatusCode.OK)
    }

    // The scrape map's threshold was 25, so 100 in-flight scrapes, far below the 1000 the proxy admits, turned the
    // proxy unhealthy (October #2). It now defaults to 80% of maxInFlightScrapeRequests.
    "with the default thresholds, 100 in-flight scrapes should leave the scrape map check healthy" {
      val context = AgentContext("in-flight").also { proxy.agentContextManager.addAgentContext(it) }
      val scrapeIds =
        List(100) {
          ScrapeRequestWrapper(context, "metrics", "", "", "", false)
            .also { proxy.scrapeRequestManager.tryAddToScrapeRequestMap(it, Int.MAX_VALUE) }
            .scrapeId
        }
      try {
        healthCheck(PROXY_ADMIN_PORT, HttpStatusCode.OK, "\"scrape_response_map_check\"")
      } finally {
        scrapeIds.forEach { proxy.scrapeRequestManager.removeFromScrapeRequestMap(it) }
        proxy.removeAgentContext(context.agentId, RemovalReason.TERMINATION)
      }
    }
  }
}

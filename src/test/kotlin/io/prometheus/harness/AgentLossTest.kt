@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import ch.qos.logback.classic.Level
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldExist
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.prometheus.Agent
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.TestPorts
import io.prometheus.common.captureLogs
import io.prometheus.common.serving
import io.prometheus.harness.support.TestUtils.ownerOf
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.TestUtils.withServices
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.proxy.AgentContextCleanupService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

// An agent lost while the proxy relies on it, end to end (December 16 tests review, #15, #51, and #71's eviction). The
// pieces are unit-tested against a spy proxy or a context planted in the manager; these run the wiring that joins them:
// a connection's end to the removal of its agent's context, and that removal to the scrapes waiting on the agent, the
// path's other agents, and the agent's next connection.
class AgentLossTest : StringSpec() {
  init {
    // Over Netty, so the removal comes from the transport ending, as it does when an agent goes away. Without it the
    // scrape would wait out its target's delay or the proxy's scrapeRequestTimeoutSecs, holding its in-flight slot.
    "a scrape in flight as its agent stops should fail at once, and a new launch of the agent serve the path" {
      PrometheusRegistry.defaultRegistry.clear()
      val atTarget = CompletableDeferred<Unit>()
      val routes: Routing.() -> Unit = {
        get("/slow") {
          atTarget.complete(Unit)
          delay(SLOW_TARGET_DELAY)
          call.respondText("slow_metric 1\n")
        }
        get("/fast") { call.respondText(FAST_BODY) }
      }
      serving(routes) { targetPort ->
        HttpClient(CIO).use { client ->
        withServices { stopAfter ->
          val proxy =
            startProxy(
              proxyPort = AGENT_LOSS_HTTP_PORT,
              // The path's history is kept only with the dashboard on. The proxy would wait a minute for the answer.
              args = [
                "--agent_port", "$AGENT_LOSS_GRPC_PORT",
                "--dashboard", "--dashboard_port", "$AGENT_LOSS_DASHBOARD_PORT",
                "-Dproxy.internal.scrapeRequestTimeoutSecs=60",
              ],
            ).also(stopAfter)
          val agent = nettyAgent(AGENT_LOSS_GRPC_PORT).also(stopAfter)
          agent.awaitInitialConnection(10.seconds).shouldBeTrue()
          agent.pathManager.registerPath(PATH, "http://$LOOPBACK_HOST:$targetPort/slow")

          coroutineScope {
            val scrape = async { client.get("http://$LOOPBACK_HOST:$AGENT_LOSS_HTTP_PORT/$PATH") }
            withTimeout(10.seconds) { atTarget.await() }
            val stopping = TimeSource.Monotonic.markNow()
            withContext(Dispatchers.IO) { agent.stopSync(10.seconds) }
            val response = scrape.await()
            response.status shouldBe HttpStatusCode.ServiceUnavailable
            // Far inside the target's delay and the proxy's timeout, either of which a lost removal would wait out.
            stopping.elapsedNow() shouldBeLessThan PROMPT_FAILURE
          }

          eventually(5.seconds) {
            val history = proxy.pathHistory.shouldNotBeNull().snapshot([PATH]).scrapes[PATH].orEmpty()
            history.map { it.outcome } shouldContain "agent_disconnected"
          }
          proxy.scrapeRequestManager.scrapeMapSize shouldBe 0

          val next = nettyAgent(AGENT_LOSS_GRPC_PORT).also(stopAfter)
          next.awaitInitialConnection(10.seconds).shouldBeTrue()
          next.launchId shouldNotBe agent.launchId
          next.pathManager.registerPath(PATH, "http://$LOOPBACK_HOST:$targetPort/fast")
          eventually(10.seconds) {
            val answer = client.get("http://$LOOPBACK_HOST:$AGENT_LOSS_HTTP_PORT/$PATH")
            answer.status shouldBe HttpStatusCode.OK
            answer.bodyAsText() shouldBe FAST_BODY
          }
        }
        }
      }
    }

    // A consolidated path answers with the bodies of the agents that answered OK, so a member whose target fails, or a
    // member that leaves, must leave the path served by the others rather than failing it.
    "a consolidated path should serve the agent left when the other's target fails, and when the other leaves" {
      PrometheusRegistry.defaultRegistry.clear()
      val targetBFails = AtomicBoolean(false)
      val routes: Routing.() -> Unit = {
        get("/a") { call.respondText(BODY_A) }
        get("/b") {
          if (targetBFails.load())
            call.respondText("Target B is down", status = HttpStatusCode.ServiceUnavailable)
          else
            call.respondText(BODY_B)
        }
      }
      serving(routes) { targetPort ->
        HttpClient(CIO).use { client ->
          withServices { stopAfter ->
            val proxy =
              startProxy(
                proxyPort = CONSOLIDATED_LOSS_HTTP_PORT,
                args = ["--agent_port", "$CONSOLIDATED_LOSS_GRPC_PORT"],
              )
                .also(stopAfter)
            val agentA = nettyAgent(CONSOLIDATED_LOSS_GRPC_PORT, consolidated = true).also(stopAfter)
            val agentB = nettyAgent(CONSOLIDATED_LOSS_GRPC_PORT, consolidated = true).also(stopAfter)
            agentA.awaitInitialConnection(10.seconds).shouldBeTrue()
            agentB.awaitInitialConnection(10.seconds).shouldBeTrue()
            agentA.pathManager.registerPath(PATH, "http://$LOOPBACK_HOST:$targetPort/a")
            agentB.pathManager.registerPath(PATH, "http://$LOOPBACK_HOST:$targetPort/b")

            suspend fun scrape(): String {
              val answer = client.get("http://$LOOPBACK_HOST:$CONSOLIDATED_LOSS_HTTP_PORT/$PATH")
              answer.status shouldBe HttpStatusCode.OK
              return answer.bodyAsText()
            }

            eventually(10.seconds) {
              scrape().apply {
                this shouldContain BODY_A
                this shouldContain BODY_B
              }
            }

            // Agent B's target fails, so its scrape does, but the path is A's to serve.
            targetBFails.store(true)
            scrape().apply {
              this shouldContain BODY_A
              this shouldNotContain BODY_B
            }
            proxy.pathManager.getAgentContextInfo(PATH).shouldNotBeNull().agentContexts.size shouldBe 2

            agentB.stopSync(10.seconds)
            eventually(10.seconds) {
              proxy.pathManager.getAgentContextInfo(PATH).shouldNotBeNull().agentContexts.map { it.agentId } shouldBe
                [agentA.agentId]
            }
            scrape() shouldBe BODY_A
          }
        }
      }
    }

    // InProcessStaleAgentCleanupTest plants a bare context, and InProcessHeartbeatEvictionTest fakes the heartbeat.
    // Here a real agent, connected with its static path and heartbeats off, goes quiet past maxAgentInactivitySecs: the
    // proxy evicts it, which ends its connection, and it reconnects and registers its path again.
    "an idle agent with heartbeats off should be evicted, then reconnect and register its static path again" {
      PrometheusRegistry.defaultRegistry.clear()
      val serverName = "agent-loss-eviction-${System.nanoTime()}"
      withServices { stopAfter ->
        val proxy =
          startProxy(
            serverName = serverName,
            proxyPort = EVICTION_HTTP_PORT,
            args = [
              "-Dproxy.internal.staleAgentCheckEnabled=true",
              "-Dproxy.internal.maxAgentInactivitySecs=2",
              "-Dproxy.internal.staleAgentCheckPauseSecs=1",
            ],
          ).also(stopAfter)
        var firstAgentId = ""
        val evictions =
          captureLogs<AgentContextCleanupService>(Level.INFO) {
            val agent =
              startAgent(
                serverName = serverName,
                args = ["-Dagent.internal.heartbeatEnabled=false", "-Dagent.internal.reconnectPauseSecs=1"],
              ).also(stopAfter)
            agent.awaitInitialConnection(10.seconds).shouldBeTrue()
            firstAgentId = agent.agentId
            eventually(10.seconds) { proxy.ownerOf(STATIC_PATH) shouldBe firstAgentId }

            eventually(15.seconds) { proxy.agentContextManager.getAgentContext(firstAgentId).shouldBeNull() }
            // Each connection after it is evicted in turn as it goes quiet, so the agentId it has now is read with the
            // proxy's owner of the path.
            eventually(15.seconds) {
              val current = agent.agentId
              current shouldNotBe firstAgentId
              proxy.ownerOf(STATIC_PATH) shouldBe current
            }
          }
        // Evicted, rather than gone for another reason.
        evictions.shouldExist { "Evicting agentId $firstAgentId after" in it.formattedMessage }
      }
    }
  }

  // An agent dialing the proxy over Netty on [grpcPort], with no static paths and its ports off.
  private fun nettyAgent(
    grpcPort: Int,
    consolidated: Boolean = false,
  ): Agent =
    startAgent(
      // Longer than the slow target's delay, so the agent's own scrape timeout doesn't end the scrape first.
      scrapeTimeoutSecs = 60,
      args = ["--proxy", "localhost:$grpcPort", "-Dagent.consolidated=$consolidated"],
      configArgs = [],
    )

  companion object {
    private const val AGENT_LOSS_HTTP_PORT = TestPorts.AGENT_LOSS_HTTP_PORT
    private const val AGENT_LOSS_GRPC_PORT = TestPorts.AGENT_LOSS_GRPC_PORT
    private const val AGENT_LOSS_DASHBOARD_PORT = TestPorts.AGENT_LOSS_DASHBOARD_PORT
    private const val CONSOLIDATED_LOSS_HTTP_PORT = TestPorts.CONSOLIDATED_LOSS_HTTP_PORT
    private const val CONSOLIDATED_LOSS_GRPC_PORT = TestPorts.CONSOLIDATED_LOSS_GRPC_PORT
    private const val EVICTION_HTTP_PORT = TestPorts.EVICTION_HTTP_PORT

    private const val PATH = "agent_loss_metrics"

    // harness.conf's static path, which the agent registers on each connect.
    private const val STATIC_PATH = "agent1_metrics"

    private const val FAST_BODY = "fast_metric 1\n"
    private const val BODY_A = "metric_a 1"
    private const val BODY_B = "metric_b 2"
    private val SLOW_TARGET_DELAY = 30.seconds
    private val PROMPT_FAILURE = 5.seconds
  }
}

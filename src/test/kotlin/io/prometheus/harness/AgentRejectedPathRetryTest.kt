@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import io.kotest.assertions.nondeterministic.continually
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.prometheus.Agent
import io.prometheus.Proxy
import io.prometheus.agent.discovery.DiscoveryTestSupport.discoveryPathsHocon
import io.prometheus.grpc.pathNotice
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.common.TestPorts
import io.prometheus.common.captureLogs
import io.prometheus.harness.HarnessConstants.FREED_AT_ONCE
import io.prometheus.harness.support.TestUtils.ownerOf
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.TestUtils.stopAll
import io.prometheus.harness.support.TestUtils.waitersOf
import io.prometheus.harness.support.TestUtils.withServices
import io.prometheus.harness.support.TestUtils.withTeardown
import io.prometheus.proxy.ProxyServiceImpl
import java.io.File
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// How an agent handles the proxy rejecting its paths, with two per-agent identities. A static path rejected because a
// live agent of another identity serves it registers soon after that agent is gone, with no reconnect, whether or not
// the agent had it before: the proxy tells it, once the path's agent has had time to come back, so it needn't wait for
// its next paced retry. A path the agent's identity may never register can't clear, so the agent tries it once, whether
// it is static or discovered. Netty, so each agent's token crosses the wire and resolves to its own identity.
class AgentRejectedPathRetryTest : StringSpec() {
  init {
    // Moving an agent to another identity goes this way: the new one starts while the old one still serves the path. It
    // retries every 60s here, so registering the path within seconds shows the proxy told it that the path was free.
    "a rejected static path should register as soon as the agent of another identity that held it disconnects" {
      PrometheusRegistry.defaultRegistry.clear()

      val proxy = startRetryProxy(FREED_SOON)
      val agents = mutableListOf<Agent>()
      // One capture of the proxy's loggers: the denial comes from ProxyServiceImpl and the takeover rejection
      // from ProxyPathManager.
      val proxyWarnings =
        captureLogs(PROXY_LOGGERS, Level.WARN) {
          withTeardown({ stopAll(proxy, *agents.toTypedArray()) }) {
            val agentA = startAgentWithToken(TOKEN_A).also { agents += it }
            agentA.awaitInitialConnection(10.seconds).shouldBeTrue()
            eventually(10.seconds) { proxy.ownerOf(SHARED_PATH) shouldBe agentA.agentId }

            val agentB = startAgentWithToken(TOKEN_B, *SLOW_RETRY_ARGS).also { agents += it }
            agentB.awaitInitialConnection(10.seconds).shouldBeTrue()
            val agentBId = agentB.agentId
            eventually(10.seconds) { proxy.ownerOf(B_PATH) shouldBe agentBId }
            // team_b may register shared_metrics, but team_a's live agent serves it, so agent B's registration of
            // it was rejected.
            proxy.ownerOf(SHARED_PATH) shouldBe agentA.agentId

            agentA.stopSync(10.seconds)

            eventually(5.seconds) { proxy.ownerOf(SHARED_PATH) shouldBe agentBId }
            // shared_metrics left agent B's retries before it was asked for, and a_metrics, which team_b may never
            // register, was never among them.
            agentB.pathManager.hasRejectedStaticPaths.shouldBeFalse()
            // With nothing left to retry, the retry task must idle rather than end: a connection task ending ends the
            // connection, which would drop the path and re-register it under a new agentId.
            continually(3.seconds) { proxy.ownerOf(SHARED_PATH) shouldBe agentBId }
          }
        }

      // team_b may never register a_metrics, so agent B's attempt at connect is its only one.
      proxyWarnings.deniedCount("team_b", A_PATH) shouldBe 1
      // The proxy reported the conflict over shared_metrics once.
      proxyWarnings.count { "cannot take it over" in it.formattedMessage } shouldBe 1
    }

    // Freed by the agent that took it, a path can go to another identity's before the agent it was taken from asks for
    // it back. Refused for the identity, that agent wasn't put on the path's waiting list, so it wasn't told once the
    // path was free again. It retries every 60s here, so taking the path back within seconds shows the proxy told it.
    "an agent whose path went to another identity's agent should take it back as soon as that agent leaves" {
      PrometheusRegistry.defaultRegistry.clear()

      val proxy = startRetryProxy(FREED_AT_ONCE)
      val agents = mutableListOf<Agent>()
      withTeardown({ stopAll(proxy, *agents.toTypedArray()) }) {
        val agentB = startAgentWithToken(TOKEN_B, *SLOW_RETRY_ARGS).also { agents += it }
        agentB.awaitInitialConnection(10.seconds).shouldBeTrue()
        val agentBId = agentB.agentId
        eventually(10.seconds) { proxy.ownerOf(SHARED_PATH) shouldBe agentBId }

        // Agent B's path, taken from it and freed, is agent A's by the time agent B reads that it's free.
        proxy.pathManager.removePath(SHARED_PATH, agentBId)
        val agentA = startAgentWithToken(TOKEN_A, "-Dagent.name=$AGENT_A_NAME").also { agents += it }
        agentA.awaitInitialConnection(10.seconds).shouldBeTrue()
        eventually(10.seconds) { proxy.ownerOf(SHARED_PATH) shouldBe agentA.agentId }
        val contextB = proxy.agentContextManager.getAgentContext(agentBId).shouldNotBeNull()
        contextB.queuePathNotice(pathNotice { path = SHARED_PATH })

        // Refused, agent B waits on the path, and is told that another identity serves it, not which agent.
        eventually(5.seconds) {
          proxy.waitersOf(SHARED_PATH) shouldBe [agentBId]
          agentB.pathManager.pathFailures.getValue(SHARED_PATH).reason.message.also {
            it shouldContain "another identity"
            it shouldNotContain AGENT_A_NAME
          }
        }
        proxy.ownerOf(SHARED_PATH) shouldBe agentA.agentId

        agentA.stopSync(10.seconds)

        eventually(5.seconds) {
          proxy.ownerOf(SHARED_PATH) shouldBe agentBId
          agentB.pathManager.takenOverContexts.shouldBeEmpty()
        }
      }
    }

    // Told the moment the path was free, agent B registered it before agent A was back, and scrapes got agent B's
    // metrics for as long as it stayed. Agent B retries every 60s here, so only the proxy's notice could bring it.
    "a path whose agent restarts should go back to it, not to a waiting agent of another identity" {
      PrometheusRegistry.defaultRegistry.clear()

      withServices { stopAfter ->
        val proxy = startRetryProxy().also(stopAfter)
        val agentA = startAgentWithToken(TOKEN_A).also(stopAfter)
        eventually(10.seconds) { proxy.ownerOf(SHARED_PATH) shouldBe agentA.agentId }
        val agentB = startAgentWithToken(TOKEN_B, *SLOW_RETRY_ARGS).also(stopAfter)
        eventually(10.seconds) { proxy.waitersOf(SHARED_PATH) shouldBe [agentB.agentId] }

        agentA.stopSync(10.seconds)
        eventually(5.seconds) { proxy.ownerOf(A_PATH).shouldBeNull() }
        // Told at once, agent B has the path within milliseconds
        continually(500.milliseconds) { proxy.ownerOf(SHARED_PATH).shouldBeNull() }
        val restarted = startAgentWithToken(TOKEN_A).also(stopAfter)

        eventually(10.seconds) {
          proxy.ownerOf(SHARED_PATH) shouldBe restarted.agentId
          proxy.waitersOf(SHARED_PATH) shouldBe [agentB.agentId]
        }
      }
    }

    // Two agents that share a path, set to consolidated one after the other. The first retries every 60s here, and
    // never had the path, so joining it within seconds shows the proxy told it that it could.
    "agents switched to consolidated one at a time should both serve their path as soon as the second restarts" {
      PrometheusRegistry.defaultRegistry.clear()

      withServices { stopAfter ->
        val proxy = startRetryProxy().also(stopAfter)
        val exclusive = startAgentWithToken(TOKEN_A).also(stopAfter)
        eventually(10.seconds) { proxy.ownerOf(SHARED_PATH) shouldBe exclusive.agentId }
        val first = startAgentWithToken(TOKEN_A, "--consolidated", *SLOW_RETRY_ARGS).also(stopAfter)
        eventually(10.seconds) { proxy.waitersOf(SHARED_PATH) shouldBe [first.agentId] }

        exclusive.stopSync(10.seconds)
        val second = startAgentWithToken(TOKEN_A, "--consolidated").also(stopAfter)

        eventually(10.seconds) {
          val info = proxy.pathManager.getAgentContextInfo(SHARED_PATH).shouldNotBeNull()
          info.agentContexts.map { it.agentId } shouldBe [second.agentId, first.agentId]
        }
      }
    }

    "a discovered path the agent's identity may never register should reach the proxy once" {
      PrometheusRegistry.defaultRegistry.clear()

      val discoveryFile = File.createTempFile("discovery", ".conf").apply { deleteOnExit() }
      discoveryFile.writeText(discoveryPathsHocon(DISCOVERED_DENIED_PATH to TARGET_URL))

      val proxy = startRetryProxy()
      val agents = mutableListOf<Agent>()
      val proxyWarnings =
        captureLogs<ProxyServiceImpl>(Level.WARN) {
          withTeardown({ stopAll(proxy, *agents.toTypedArray()) }) {
            val agent =
              startAgentWithToken(
                TOKEN_B,
                "-Dagent.discovery.enabled=true",
                "-Dagent.discovery.file.path=${discoveryFile.absolutePath}",
                "-Dagent.discovery.reconcileIntervalSecs=1",
              ).also { agents += it }
            agent.awaitInitialConnection(10.seconds).shouldBeTrue()

            // Each rewrite keeps the denied path and adds one team_b may register. Seeing it registered proves
            // another reconcile ran with the denied path still listed.
            for (allowed in ["b_discovered_1", "b_discovered_2", "b_discovered_3"]) {
              discoveryFile.writeText(discoveryPathsHocon(DISCOVERED_DENIED_PATH to TARGET_URL, allowed to TARGET_URL))
              eventually(10.seconds) { agent.pathManager[allowed].shouldNotBeNull() }
            }
          }
        }

      proxyWarnings.deniedCount("team_b", DISCOVERED_DENIED_PATH) shouldBe 1
    }
  }

  // How many times the proxy logged denying identity's registration of path.
  private fun List<ILoggingEvent>.deniedCount(
    identity: String,
    path: String,
  ): Int = count { "identity '$identity' denied registration of path /$path" in it.formattedMessage }

  private fun startRetryProxy(vararg extraArgs: String): Proxy =
    startProxy(args = ["--agent_port", "$AGENT_PORT"] + extraArgs, proxyPort = HTTP_PORT, configArgs = CONFIG_ARG)

  private fun startAgentWithToken(
    token: String,
    vararg extraArgs: String,
  ): Agent =
    startAgent(args = ["--proxy", "localhost:$AGENT_PORT", "--agent_token", token] + extraArgs, configArgs = CONFIG_ARG)

  companion object {
    private const val TOKEN_A = "team-a-token"
    private const val TOKEN_B = "team-b-token"

    // Must match path-retry.conf: shared_metrics is registrable by both identities, a_* paths only by team_a, and b_*
    // paths only by team_b.
    private const val SHARED_PATH = "shared_metrics"
    private const val A_PATH = "a_metrics"
    private const val B_PATH = "b_metrics"
    private const val DISCOVERED_DENIED_PATH = "a_discovered"
    private const val TARGET_URL = "http://localhost:9100/metrics"
    private const val AGENT_A_NAME = "team-a-agent"

    // In place of path-retry.conf's retries, seconds apart
    private val SLOW_RETRY_ARGS =
      arrayOf("-Dagent.internal.rejectedPathRetrySecs=60", "-Dagent.internal.rejectedPathRetryMaxSecs=60")

    // Has the proxy tell an agent of another identity that a path is free after a second, not 30
    private const val FREED_SOON = "-Dproxy.internal.freedPathNoticeDelaySecs=1"

    private const val PROXY_LOGGERS = "io.prometheus.proxy"

    private val CONFIG_ARG = ["--config", "config/test-configs/path-retry.conf"]

    private const val HTTP_PORT = TestPorts.REJECTED_PATH_RETRY_HTTP_PORT
    private const val AGENT_PORT = TestPorts.REJECTED_PATH_RETRY_AGENT_PORT
  }
}

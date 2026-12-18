@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.prometheus.Agent
import io.prometheus.Proxy
import io.prometheus.agent.AgentOptions
import io.prometheus.agent.RequestFailureException
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.common.TestPorts
import io.prometheus.grpc.PathRejectionCause
import io.prometheus.harness.support.TestUtils.withServices
import io.prometheus.proxy.ProxyOptions
import kotlin.time.Duration.Companion.seconds

// Per-agent identity and path authorization (Feature 3). The proxy is configured with two identities
// via a `proxy.auth` override; each may only register paths matching its glob patterns. The Netty
// transport (empty serverName) is used so the token metadata header crosses the wire and is resolved
// to an identity by the proxy's AgentAuthServerInterceptor. A regression that stopped enforcing path
// authorization — a security boundary — would let the "team_a" agent register a "team_b_*" path.
class AgentPathAuthTest : StringSpec() {
  init {
    "an agent may register a path its identity is authorized for and is denied others" {
      PrometheusRegistry.defaultRegistry.clear()

      withServices { started ->
        started += startAuthProxy(HTTP_PORT, AGENT_PORT)
        // The agent presents team_a's token; auto-registration is suppressed so paths are driven below.
        val agent = startAgent(AGENT_PORT, token = TOKEN_A).also { started += it }
        agent.awaitInitialConnection(10.seconds).shouldBeTrue()

        // team_a_* is authorized for the team_a identity => registration succeeds.
        agent.pathManager.registerPath("team_a_metrics", TARGET_URL)

        // team_b_* is not authorized for the team_a identity => the proxy rejects the registration, which the agent
        // surfaces as a RequestFailureException naming the cause: any other refusal, as a failed call, would throw one
        // too (December 16 tests review, #71).
        val refusal =
          shouldThrow<RequestFailureException> {
            agent.pathManager.registerPath("team_b_metrics", TARGET_URL)
          }
        refusal.rejectionCause shouldBe PathRejectionCause.NOT_AUTHORIZED
        refusal.reason shouldBe "Agent identity 'team_a' is not authorized to register path /team_b_metrics"
      }
    }
  }

  private fun startAuthProxy(
    httpPort: Int,
    agentPort: Int,
  ): Proxy {
    val proxyOptions =
      ProxyOptions(
        buildList {
          addAll(CONFIG_ARG)
          addAll(["--agent_port", agentPort.toString()])
          add("-Dproxy.admin.enabled=false")
          add("-Dproxy.metrics.enabled=false")
        },
      )
    // Empty inProcessServerName => Netty transport => the token header crosses the wire.
    return Proxy(options = proxyOptions, proxyPort = httpPort, testMode = true) { startSync() }
  }

  private fun startAgent(
    agentPort: Int,
    token: String,
  ): Agent {
    val agentOptions =
      AgentOptions(
        args =
          buildList {
            addAll(CONFIG_ARG)
            addAll(["--proxy", "localhost:$agentPort"])
            addAll(["--agent_token", token])
            add("-Dagent.admin.enabled=false")
            add("-Dagent.metrics.enabled=false")
          },
        exitOnMissingConfig = false,
      )
    return Agent(options = agentOptions, testMode = true) { startSync() }
  }

  companion object {
    // Only team_a's token is exercised here: the deny path is driven by having the team_a agent
    // attempt a team_b_* registration. Resolving a *different* token to a different identity is
    // covered at unit level by AgentAuthManagerTest.
    private const val TOKEN_A = "team-a-token"
    private const val TARGET_URL = "http://localhost:9100/metrics"

    // The `proxy.auth` identity list is a HOCON list, which the -D property mechanism cannot express,
    // so it lives in a dedicated config file, read from the checkout like the shared harness config.
    private const val AUTH_CONFIG_FILE = "config/test-configs/path-auth.conf"

    private val CONFIG_ARG = ["--config", HarnessConstants.localConfigFile(AUTH_CONFIG_FILE)]

    // Dedicated ports to avoid clashing with the shared harness ports and the other auth tests.
    private const val HTTP_PORT = TestPorts.PATH_AUTH_HTTP_PORT
    private const val AGENT_PORT = TestPorts.PATH_AUTH_AGENT_PORT
  }
}

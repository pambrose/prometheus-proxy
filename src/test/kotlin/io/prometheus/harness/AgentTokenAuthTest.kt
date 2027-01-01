@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.string.shouldContain
import io.prometheus.Agent
import io.prometheus.Proxy
import io.prometheus.agent.AgentOptions
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.common.TestPorts
import io.prometheus.harness.HarnessConstants.CONFIG_ARG
import io.prometheus.harness.support.TestUtils.withServices
import io.prometheus.proxy.ProxyOptions
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// Pre-shared agent-token authentication (security doc item #1). Every case uses the Netty transport
// (empty serverName) so the token metadata header actually crosses the wire and is validated by the
// proxy's AgentAuthServerInterceptor (the legacy shared token is honored as an allow-all identity).
// A regression that stopped enforcing the token — a security boundary — would let the wrong-token
// agent connect and fail the reject case.
class AgentTokenAuthTest : StringSpec() {
  init {
    "agent presenting the matching token connects to a token-protected proxy" {
      PrometheusRegistry.defaultRegistry.clear()

      withServices { stopAfter ->
        stopAfter(startTokenProxy(HTTP_PORT_OK, AGENT_PORT_OK, token = TOKEN))
        val agent = startAgent(AGENT_PORT_OK, token = TOKEN).also(stopAfter)
        // Matching token => connectAgent passes the interceptor and the agent registers.
        agent.awaitInitialConnection(10.seconds).shouldBeTrue()
      }
    }

    // As each side reads one from a file: a header can't carry a line break, so with either side's kept, the agent
    // never connected.
    "tokens that end in different line breaks match" {
      PrometheusRegistry.defaultRegistry.clear()

      withServices { stopAfter ->
        stopAfter(startTokenProxy(HTTP_PORT_LINE_BREAK, AGENT_PORT_LINE_BREAK, token = "$TOKEN\n"))
        val agent = startAgent(AGENT_PORT_LINE_BREAK, token = "$TOKEN\r\n").also(stopAfter)
        agent.awaitInitialConnection(10.seconds).shouldBeTrue()
      }
    }

    "agent presenting the wrong token is rejected by a token-protected proxy" {
      PrometheusRegistry.defaultRegistry.clear()

      withServices { stopAfter ->
        stopAfter(startTokenProxy(HTTP_PORT_BAD, AGENT_PORT_BAD, token = TOKEN))
        val agent = startAgent(AGENT_PORT_BAD, token = "wrong-token").also(stopAfter)
        // Wrong token => every RPC is rejected with UNAUTHENTICATED, so the agent keeps retrying and never registers.
        // Waiting for the first refusal, rather than a fixed 5s without a connect, also shows the agent tried.
        eventually(10.seconds) {
          agent.grpcService.connectFailuresByEndpoint.values.single().message shouldContain "UNAUTHENTICATED"
        }
        agent.awaitInitialConnection(Duration.ZERO).shouldBeFalse()
      }
    }
  }

  private fun startTokenProxy(
    httpPort: Int,
    agentPort: Int,
    token: String,
  ): Proxy {
    val proxyOptions =
      ProxyOptions(
        buildList {
          addAll(CONFIG_ARG)
          addAll(["--agent_port", agentPort.toString()])
          addAll(["--agent_token", token])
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
    private const val TOKEN = "harness-secret-token"

    // Dedicated ports to avoid clashing with the shared harness ports and the TLS tests.
    private const val HTTP_PORT_OK = TestPorts.TOKEN_AUTH_HTTP_PORT_OK
    private const val AGENT_PORT_OK = TestPorts.TOKEN_AUTH_AGENT_PORT_OK
    private const val HTTP_PORT_BAD = TestPorts.TOKEN_AUTH_HTTP_PORT_BAD
    private const val AGENT_PORT_BAD = TestPorts.TOKEN_AUTH_AGENT_PORT_BAD
    private const val HTTP_PORT_LINE_BREAK = TestPorts.TOKEN_AUTH_HTTP_PORT_LINE_BREAK
    private const val AGENT_PORT_LINE_BREAK = TestPorts.TOKEN_AUTH_AGENT_PORT_LINE_BREAK
  }
}

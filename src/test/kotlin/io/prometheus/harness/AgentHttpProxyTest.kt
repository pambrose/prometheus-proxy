@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.prometheus.agent.AgentGrpcService
import io.prometheus.common.TestCerts
import io.prometheus.common.TestPorts
import io.prometheus.common.watchLogs
import io.prometheus.common.withConnectProxy
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.TestUtils.withServices
import io.prometheus.harness.support.withEmbeddedAgentScraped
import kotlin.time.Duration.Companion.seconds

/**
 * An agent that reaches its proxy through an HTTP proxy, `agent.proxy.httpProxy`, over the Netty transport: an
 * in-process channel dials nothing, so nothing there would be proxied. HttpConnectProxyTest covers which HTTP proxy an
 * endpoint gets, HTTPS_PROXY's included, which can't be set in-process.
 */
class AgentHttpProxyTest : StringSpec() {
  init {
    "an agent should reach its proxy, and be scraped, through an HTTP proxy it logs in to" {
      withConnectProxy(login = "$USER:$PASSWORD") { httpProxy, address ->
        withEmbeddedAgentScraped(
          httpPort = HTTP_PORT,
          agentPort = GRPC_PORT,
          configure = { setting("proxy.httpProxy", "http://$USER:p%40ss@$address") },
        )
        // The one tunnel is the agent's to the proxy: its scrapes of its target don't go through it
        httpProxy.tunnels shouldBe ["localhost:$GRPC_PORT"]
        httpProxy.refused.shouldBeEmpty()
      }
    }

    // The HTTP proxy passes the bytes on, so the handshake is with the proxy, by its own name
    "an agent should reach its proxy over TLS through an HTTP proxy" {
      withConnectProxy { httpProxy, address ->
        withEmbeddedAgentScraped(
          httpPort = HTTP_PORT,
          agentPort = GRPC_PORT,
          proxyArgs = ["--cert", TestCerts.SERVER_CERT, "--key", TestCerts.SERVER_KEY],
          configure = {
            setting("proxy.httpProxy", "http://$address")
            setting("tls.trustCertCollectionFilePath", TestCerts.CA_CERT)
            setting("tls.overrideAuthority", TestCerts.SERVER_AUTHORITY)
          },
        )
        httpProxy.tunnels shouldBe ["localhost:$GRPC_PORT"]
      }
    }

    // A refusal is the HTTP proxy's answer, not the endpoint's, so the agent has to say which one gave it, and why:
    // gRPC calls it an "io exception", which was all the log line and the dashboard said.
    "an agent whose login the HTTP proxy refuses should say so, without the login, and stay disconnected" {
      withConnectProxy(login = "$USER:$PASSWORD") { httpProxy, address ->
        withServices { stopAfter ->
          startProxy(args = ["--agent_port", "$GRPC_PORT"], proxyPort = HTTP_PORT).also(stopAfter)
          watchLogs(AgentGrpcService::class.java.name) { events ->
            val agent =
              startAgent(
                args = [
                  "--proxy",
                  "localhost:$GRPC_PORT",
                  "-Dagent.proxy.httpProxy=http://$USER:$WRONG_PASSWORD@$address",
                  // The agent's stop waits out the pause between its connects
                  "-Dagent.internal.reconnectPauseSecs=1",
                ],
              ).also(stopAfter)
            val failure =
              eventually(20.seconds) {
                events().firstOrNull { "Cannot connect to proxy" in it.formattedMessage }.shouldNotBeNull()
              }.formattedMessage

            failure shouldContain "through the HTTP proxy at $address (agent.proxy.httpProxy)"
            failure shouldContain "407 Proxy Authentication Required"
            agent.grpcService.connectFailuresByEndpoint.values.single().message shouldContain "407"
            httpProxy.refused.shouldNotBeEmpty()
            httpProxy.tunnels.shouldBeEmpty()
            agent.connectedProxyEndpoint.shouldBeNull()
            events().forEach { it.formattedMessage shouldNotContain WRONG_PASSWORD }
          }
        }
      }
    }
  }

  companion object {
    private const val HTTP_PORT = TestPorts.AGENT_HTTP_PROXY_HTTP_PORT
    private const val GRPC_PORT = TestPorts.AGENT_HTTP_PROXY_GRPC_PORT
    private const val USER = "agent"
    private const val PASSWORD = "p@ss"
    private const val WRONG_PASSWORD = "not-the-password"
  }
}

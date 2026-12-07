@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import ch.qos.logback.classic.Level
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldExist
import io.kotest.matchers.maps.shouldNotBeEmpty
import io.prometheus.Agent
import io.prometheus.Proxy
import io.prometheus.agent.AgentOptions
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.common.TestPorts
import io.prometheus.common.captureLogs
import io.prometheus.harness.HarnessConstants.CONFIG_ARG
import io.prometheus.harness.support.exceptionHandler
import io.prometheus.proxy.ProxyOptions
import io.prometheus.proxy.TlsHandshakes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// Item 28: negative-path coverage for mutual TLS. TlsWithMutualAuthTest and TlsNoMutualAuthTest cover
// handshakes that succeed; this one covers a client certificate that is missing.
//
// Like them, it uses an empty serverName, which selects the Netty transport and performs an actual TLS
// handshake. The proxy requires a client certificate (--trust enables mutual auth); the agent is
// started WITHOUT --cert/--key, so the handshake is rejected and the agent never registers. A
// regression that silently stopped enforcing client-cert verification — a security boundary — would
// let the agent connect and fail this test.
class TlsMutualAuthRejectionTest : StringSpec() {
  init {
    "agent without a client certificate is rejected by a mutual-auth proxy" {
      PrometheusRegistry.defaultRegistry.clear()

      val proxyOptions =
        ProxyOptions(
          buildList {
            addAll(CONFIG_ARG)
            addAll(["--agent_port", AGENT_PORT.toString()])
            addAll(["--cert", "testing/certs/server1.pem"])
            addAll(["--key", "testing/certs/server1.key"])
            addAll(["--trust", "testing/certs/ca.pem"])
            add("-Dproxy.admin.enabled=false")
            add("-Dproxy.metrics.enabled=false")
          },
        )
      // Empty inProcessServerName => Netty transport => a real TLS handshake is performed.
      val proxy = Proxy(options = proxyOptions, proxyPort = HTTP_PORT, testMode = true) { startSync() }

      val agentOptions =
        AgentOptions(
          args =
            buildList {
              addAll(CONFIG_ARG)
              addAll(["--proxy", "localhost:$AGENT_PORT"])
              // Trust the proxy's server cert, but present NO client certificate (no --cert/--key).
              addAll(["--trust", "testing/certs/ca.pem"])
              addAll(["--override", "foo.test.google.fr"])
              add("-Dagent.admin.enabled=false")
              add("-Dagent.metrics.enabled=false")
            },
          exitOnMissingConfig = false,
        )
      val agent = Agent(options = agentOptions, testMode = true) { startSync() }

      try {
        // The handshake fails (no client cert), so the agent keeps retrying and never registers. Waiting for the first
        // refusal, rather than a fixed 5s without a connect, also shows the agent tried. The proxy logs the handshake
        // it refused (December 4 audit, #23), which gRPC alone logs only at FINE.
        val warnings =
          captureLogs<TlsHandshakes>(Level.WARN) {
            eventually(10.seconds) { agent.grpcService.connectFailuresByEndpoint.shouldNotBeEmpty() }
          }
        agent.awaitInitialConnection(Duration.ZERO).shouldBeFalse()
        warnings.map { it.formattedMessage }.shouldExist { "failed: " in it && "HandshakeException: " in it }
      } finally {
        // The test block is itself a suspend function, so suspend via coroutineScope rather than
        // blocking the thread with runBlocking (mirrors the teardown in HarnessTests).
        coroutineScope {
          for (service in [proxy, agent]) {
            launch(Dispatchers.IO + exceptionHandler(logger)) { service.stopSync() }
          }
        }
      }
    }
  }

  companion object {
    private val logger = logger {}

    // Dedicated ports, so this Netty spec never binds a port another harness spec uses.
    private const val HTTP_PORT = TestPorts.TLS_REJECTION_HTTP_PORT
    private const val AGENT_PORT = TestPorts.TLS_REJECTION_AGENT_PORT
  }
}

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.IThrowableProxy
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldExist
import io.kotest.matchers.maps.shouldNotBeEmpty
import io.prometheus.Agent
import io.prometheus.Proxy
import io.prometheus.agent.AgentGrpcService
import io.prometheus.agent.AgentOptions
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.common.TestPorts
import io.prometheus.common.captureLogs
import io.prometheus.harness.HarnessConstants.CONFIG_ARG
import io.prometheus.harness.support.TestUtils.withServices
import io.prometheus.proxy.ProxyOptions
import io.prometheus.proxy.TlsHandshakes
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// Item 28: negative-path coverage for TLS. TlsWithMutualAuthTest and TlsNoMutualAuthTest cover handshakes that succeed;
// this one covers the handshakes each side must refuse: the proxy's, of an agent with no client certificate, and the
// agent's, of a proxy certificate it shouldn't trust (December 16 tests review, #3).
//
// Like them, it uses an empty serverName, which selects the Netty transport and performs an actual TLS handshake. A
// regression that stopped enforcing either check -- a client certificate the proxy no longer requires, or an agent
// channel built with a trust manager that accepts everything or a forced override authority, which leaves the agent
// open to a man in the middle -- would let the agent connect and fail this test.
class TlsMutualAuthRejectionTest : StringSpec() {
  init {
    "agent without a client certificate is rejected by a mutual-auth proxy" {
      PrometheusRegistry.defaultRegistry.clear()

      withServices { started ->
        // The proxy requires a client certificate (--trust enables mutual auth).
        started += tlsProxy(HTTP_PORT, AGENT_PORT, "--trust", CA_CERT)
        // Trust the proxy's server cert, but present NO client certificate (no --cert/--key).
        val agent = tlsAgent(AGENT_PORT, "--trust", CA_CERT, "--override", CERT_NAME).also { started += it }

        // The handshake fails (no client cert), so the agent keeps retrying and never registers. Waiting for the first
        // refusal, rather than a fixed 5s without a connect, also shows the agent tried. The proxy logs the handshake
        // it refused (December 4 audit, #23), which gRPC alone logs only at FINE.
        val warnings =
          captureLogs<TlsHandshakes>(Level.WARN) {
            eventually(10.seconds) { agent.grpcService.connectFailuresByEndpoint.shouldNotBeEmpty() }
          }
        agent.awaitInitialConnection(Duration.ZERO).shouldBeFalse()
        warnings.map { it.formattedMessage }.shouldExist { "failed: " in it && "HandshakeException: " in it }
      }
    }

    // agent.tls.enabled with no --trust has the agent check the proxy's certificate against the JVM's trust store,
    // which doesn't hold the test CA. The name is overridden to one the certificate gives, so trust alone is refused.
    "an agent trusting only the JVM's trust store refuses a proxy certificate from another CA" {
      PrometheusRegistry.defaultRegistry.clear()

      withServices { started ->
        started += tlsProxy(UNTRUSTED_HTTP_PORT, UNTRUSTED_AGENT_PORT)
        val agent =
          tlsAgent(UNTRUSTED_AGENT_PORT, "-Dagent.tls.enabled=true", "--override", CERT_NAME).also { started += it }

        agent.shouldRefuseTheProxy(UNTRUSTED_AGENT_PORT)
      }
    }

    // The agent trusts the test CA but dials localhost, which the proxy's certificate doesn't name, with no --override.
    "an agent refuses a proxy certificate that doesn't name the host it dials" {
      PrometheusRegistry.defaultRegistry.clear()

      withServices { started ->
        started += tlsProxy(WRONG_NAME_HTTP_PORT, WRONG_NAME_AGENT_PORT)
        val agent = tlsAgent(WRONG_NAME_AGENT_PORT, "--trust", CA_CERT).also { started += it }

        agent.shouldRefuseTheProxy(WRONG_NAME_AGENT_PORT)
      }
    }
  }

  // A TLS proxy on [agentPort], presenting server1.pem, which the test CA signed for *.test.google.fr and a few other
  // names, none of them localhost; with [args] added.
  private fun tlsProxy(
    httpPort: Int,
    agentPort: Int,
    vararg args: String,
  ): Proxy {
    val proxyOptions =
      ProxyOptions(
        buildList {
          addAll(CONFIG_ARG)
          addAll(["--agent_port", agentPort.toString()])
          addAll(["--cert", "testing/certs/server1.pem"])
          addAll(["--key", "testing/certs/server1.key"])
          addAll(args)
          add("-Dproxy.admin.enabled=false")
          add("-Dproxy.metrics.enabled=false")
        },
      )
    // Empty inProcessServerName => Netty transport => a real TLS handshake is performed.
    return Proxy(options = proxyOptions, proxyPort = httpPort, testMode = true) { startSync() }
  }

  // An agent dialing localhost:[agentPort] over Netty, with [args] for its TLS settings.
  private fun tlsAgent(
    agentPort: Int,
    vararg args: String,
  ): Agent {
    val agentOptions =
      AgentOptions(
        args =
          buildList {
            addAll(CONFIG_ARG)
            addAll(["--proxy", "localhost:$agentPort"])
            addAll(args)
            add("-Dagent.admin.enabled=false")
            add("-Dagent.metrics.enabled=false")
          },
        exitOnMissingConfig = false,
      )
    return Agent(options = agentOptions, testMode = true) { startSync() }
  }

  // The agent fails to connect to the proxy on [agentPort], for its own check of the proxy's certificate: its first
  // failed connect is logged at WARN with the handshake's failure in its causes, and it never connects. A connect
  // that failed for another reason, a refused connection or a deadline, has no such cause.
  private suspend fun Agent.shouldRefuseTheProxy(agentPort: Int) {
    val warnings =
      captureLogs<AgentGrpcService>(Level.WARN) {
        eventually(10.seconds) { grpcService.connectFailuresByEndpoint.shouldNotBeEmpty() }
      }
    awaitInitialConnection(Duration.ZERO).shouldBeFalse()
    val failures = warnings.filter { "Cannot connect to proxy at localhost:$agentPort" in it.formattedMessage }
    withClue("The causes of the agent's failed connects: ${failures.map { it.causes() }}") {
      failures.shouldExist { event -> event.causes().any { "SSLHandshakeException" in it } }
    }
  }

  // The class names and messages of the throwable logged with this event and each of its causes.
  private fun ILoggingEvent.causes(): List<String> =
    generateSequence(throwableProxy, IThrowableProxy::getCause).map { "${it.className}: ${it.message}" }.toList()

  companion object {
    // Dedicated ports, so this Netty spec never binds a port another harness spec uses.
    private const val HTTP_PORT = TestPorts.TLS_REJECTION_HTTP_PORT
    private const val AGENT_PORT = TestPorts.TLS_REJECTION_AGENT_PORT
    private const val UNTRUSTED_HTTP_PORT = TestPorts.TLS_UNTRUSTED_HTTP_PORT
    private const val UNTRUSTED_AGENT_PORT = TestPorts.TLS_UNTRUSTED_AGENT_PORT
    private const val WRONG_NAME_HTTP_PORT = TestPorts.TLS_WRONG_NAME_HTTP_PORT
    private const val WRONG_NAME_AGENT_PORT = TestPorts.TLS_WRONG_NAME_AGENT_PORT

    private const val CA_CERT = "testing/certs/ca.pem"

    // A name server1.pem gives, which the agent checks the certificate against in place of the host it dials.
    private const val CERT_NAME = "foo.test.google.fr"
  }
}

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
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import io.prometheus.Agent
import io.prometheus.Proxy
import io.prometheus.agent.AgentGrpcService
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.common.TestCerts.CA_CERT
import io.prometheus.common.TestCerts.SERVER_AUTHORITY
import io.prometheus.common.TestCerts.SERVER_CERT
import io.prometheus.common.TestCerts.SERVER_KEY
import io.prometheus.common.TestPorts
import io.prometheus.common.captureLogs
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.TestUtils.withServices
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

      withServices { stopAfter ->
        // The proxy requires a client certificate (--trust enables mutual auth).
        stopAfter(tlsProxy(HTTP_PORT, AGENT_PORT, "--trust", CA_CERT))
        // Trust the proxy's server cert, but present NO client certificate (no --cert/--key).
        val agent = tlsAgent(AGENT_PORT, "--trust", CA_CERT, "--override", SERVER_AUTHORITY).also(stopAfter)

        // The handshake fails (no client cert), so the agent keeps retrying and never registers. Waiting for the first
        // refusal, rather than a fixed 5s without a connect, also shows the agent tried. The proxy logs the handshake
        // it refused (December 4 audit, #23), which gRPC alone logs only at FINE.
        val warnings =
          captureLogs<TlsHandshakes>(Level.WARN) {
            eventually(10.seconds) { agent.grpcService.connectFailuresByEndpoint.shouldNotBeEmpty() }
          }
        agent.awaitInitialConnection(Duration.ZERO).shouldBeFalse()
        warnings.map { it.formattedMessage }.shouldExist { "failed: " in it && "HandshakeException: " in it }
        // The agent's side says why too, in the proxy's alert, where gRPC says only "ssl exception"
        agent.grpcService.connectFailuresByEndpoint.values.single().message shouldContain "CERTIFICATE_REQUIRED"
      }
    }

    // agent.tls.enabled with no --trust has the agent check the proxy's certificate against the JVM's trust store,
    // which doesn't hold the test CA. The name is overridden to one the certificate gives, so trust alone is refused.
    "an agent trusting only the JVM's trust store refuses a proxy certificate from another CA" {
      PrometheusRegistry.defaultRegistry.clear()

      withServices { stopAfter ->
        stopAfter(tlsProxy(UNTRUSTED_HTTP_PORT, UNTRUSTED_AGENT_PORT))
        val agent =
          tlsAgent(UNTRUSTED_AGENT_PORT, "-Dagent.tls.enabled=true", "--override", SERVER_AUTHORITY).also(stopAfter)

        agent.shouldRefuseTheProxy(UNTRUSTED_AGENT_PORT, "unable to find valid certification path")
      }
    }

    // The agent trusts the test CA but dials localhost, which the proxy's certificate doesn't name, with no --override.
    "an agent refuses a proxy certificate that doesn't name the host it dials" {
      PrometheusRegistry.defaultRegistry.clear()

      withServices { stopAfter ->
        stopAfter(tlsProxy(WRONG_NAME_HTTP_PORT, WRONG_NAME_AGENT_PORT))
        val agent = tlsAgent(WRONG_NAME_AGENT_PORT, "--trust", CA_CERT).also(stopAfter)

        agent.shouldRefuseTheProxy(WRONG_NAME_AGENT_PORT, "No subject alternative DNS name matching localhost")
      }
    }

    // Both failures are gRPC's UNAVAILABLE, so the second was logged only at DEBUG. Each is logged at WARN once, though
    // the agent tries every second, so neither's cause differs from one attempt to the next.
    "an agent whose proxy comes up with a certificate it refuses logs that at WARN, after the proxy being down" {
      PrometheusRegistry.defaultRegistry.clear()

      withServices { stopAfter ->
        val failures =
          captureLogs<AgentGrpcService>(Level.DEBUG) {
            val agent = tlsAgent(LATE_AGENT_PORT, "--trust", CA_CERT).also(stopAfter)
            agent.awaitFailedConnects("Connection refused")
            stopAfter(tlsProxy(LATE_HTTP_PORT, LATE_AGENT_PORT))
            agent.awaitFailedConnects("No subject alternative DNS name matching localhost")
            agent.awaitAnotherFailedConnect()
          }.filter { "Cannot connect to proxy at localhost:$LATE_AGENT_PORT" in it.formattedMessage }

        val warnings = failures.filter { it.level == Level.WARN }.map { it.formattedMessage }
        withClue("The agent's failed connects: ${failures.map { "${it.level} ${it.formattedMessage}" }}") {
          warnings.count { "Connection refused" in it } shouldBe 1
          warnings.count { "No subject alternative DNS name matching localhost" in it } shouldBe 1
          failures.last().level shouldBe Level.DEBUG
        }
      }
    }
  }

  // A TLS proxy on [agentPort], presenting server1.pem, which the test CA signed for *.test.google.fr and a few other
  // names, none of them localhost; with [args] added. The empty server name is Netty, so a real handshake is performed.
  private fun tlsProxy(
    httpPort: Int,
    agentPort: Int,
    vararg args: String,
  ): Proxy =
    startProxy(
      proxyPort = httpPort,
      args = ["--agent_port", "$agentPort", "--cert", SERVER_CERT, "--key", SERVER_KEY] + args,
    )

  // An agent dialing localhost:[agentPort] over Netty, with [args] for its TLS settings. Its stop waits out the pause
  // between its failed connects, so the pause is the shortest the agent takes.
  private fun tlsAgent(
    agentPort: Int,
    vararg args: String,
  ): Agent = startAgent(args = ["--proxy", "localhost:$agentPort", "-Dagent.internal.reconnectPauseSecs=1"] + args)

  // The agent fails to connect to the proxy on [agentPort], for its own check of the proxy's certificate: its first
  // failed connect is logged at WARN with the handshake's failure in its causes, and it never connects. A connect
  // that failed for another reason, a refused connection or a deadline, has no such cause. The line itself says [why],
  // as the dashboard does, where gRPC says only "io exception".
  private suspend fun Agent.shouldRefuseTheProxy(
    agentPort: Int,
    why: String,
  ) {
    val warnings =
      captureLogs<AgentGrpcService>(Level.WARN) {
        eventually(10.seconds) { grpcService.connectFailuresByEndpoint.shouldNotBeEmpty() }
      }
    awaitInitialConnection(Duration.ZERO).shouldBeFalse()
    val failures = warnings.filter { "Cannot connect to proxy at localhost:$agentPort" in it.formattedMessage }
    withClue("The causes of the agent's failed connects: ${failures.map { it.causes() }}") {
      failures.shouldExist { event -> event.causes().any { "SSLHandshakeException" in it } }
    }
    failures.first().formattedMessage shouldContain why
    grpcService.connectFailuresByEndpoint.values.single().message shouldContain why
  }

  // The agent's latest connect failed for [why], as its dashboard shows it.
  private suspend fun Agent.awaitFailedConnects(why: String) {
    eventually(20.seconds) { grpcService.connectFailuresByEndpoint.values.single().message shouldContain why }
  }

  // The agent has failed to connect once more: each attempt's failure is an object of its own.
  private suspend fun Agent.awaitAnotherFailedConnect() {
    val last = grpcService.connectFailuresByEndpoint.values.single()
    eventually(20.seconds) { grpcService.connectFailuresByEndpoint.values.single() shouldNotBeSameInstanceAs last }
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
    private const val LATE_HTTP_PORT = TestPorts.TLS_LATE_PROXY_HTTP_PORT
    private const val LATE_AGENT_PORT = TestPorts.TLS_LATE_PROXY_AGENT_PORT
  }
}

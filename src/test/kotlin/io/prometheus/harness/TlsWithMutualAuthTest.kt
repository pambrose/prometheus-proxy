@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import com.pambrose.common.util.simpleClassName
import io.prometheus.common.TestPorts
import io.prometheus.common.TestPorts.HARNESS_PROXY_METRICS_PORT
import io.prometheus.harness.HarnessConstants.DEFAULT_CHUNK_SIZE_KBS
import io.prometheus.harness.HarnessConstants.DEFAULT_SCRAPE_TIMEOUT_SECS
import io.prometheus.harness.HarnessConstants.HARNESS_CONFIG
import io.prometheus.harness.HarnessConstants.PROXY_PORT
import io.prometheus.harness.support.AbstractHarnessTests
import io.prometheus.harness.support.BasicHarnessTests
import io.prometheus.harness.support.HarnessSetup
import io.prometheus.harness.support.ProxyCallTestArgs
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy

private const val PROXY_TLS_EXPIRY = "proxy_tls_cert_expiry_timestamp_seconds"
private const val AGENT_TLS_EXPIRY = "agent_tls_cert_expiry_timestamp_seconds"
private const val AGENT_PORT = TestPorts.TLS_MUTUAL_AUTH_AGENT_PORT

// Over Netty, so every call in the suite crosses a real mutual-TLS channel: the agent verifies the proxy's certificate
// against ca.pem, under the name the certificate was issued for (--override), and the proxy requires the agent's
// client certificate. TlsMutualAuthRejectionTest covers an agent that presents none.
class TlsWithMutualAuthTest :
  AbstractHarnessTests(
    argsProvider = {
      ProxyCallTestArgs(
        agent = agent,
        proxyPort = PROXY_PORT,
        startPort = TestPorts.TLS_MUTUAL_AUTH_START_PORT,
        caller = simpleClassName,
      )
    },
  ) {
  companion object : HarnessSetup()

  init {
    beforeSpec {
      setupProxyAndAgent(
        proxyPort = PROXY_PORT,
        proxySetup = {
          startProxy(
            metricsEnabled = true,
            args = [
              "--agent_port",
              "$AGENT_PORT",
              "--cert",
              "testing/certs/server1.pem",
              "--key",
              "testing/certs/server1.key",
              "--trust",
              "testing/certs/ca.pem",
            ],
          )
        },
        agentSetup = {
          startAgent(
            metricsEnabled = true,
            scrapeTimeoutSecs = DEFAULT_SCRAPE_TIMEOUT_SECS,
            chunkContentSizeKbs = DEFAULT_CHUNK_SIZE_KBS,
            maxConcurrentClients = HARNESS_CONFIG.concurrentClients,
            args = [
              "--proxy",
              "localhost:$AGENT_PORT",
              "--cert",
              "testing/certs/client.pem",
              "--key",
              "testing/certs/client.key",
              "--trust",
              "testing/certs/ca.pem",
              "--override",
              "foo.test.google.fr",
            ],
          )
        },
      )
    }

    afterSpec {
      takeDownProxyAndAgent()
    }

    "the metrics should give the expiry of each side's certificate chain and trust collection" {
      BasicHarnessTests.tlsExpiryTest(
        metricsPort = HARNESS_PROXY_METRICS_PORT,
        expected = [
          PROXY_TLS_EXPIRY to "cert", PROXY_TLS_EXPIRY to "trust", AGENT_TLS_EXPIRY to "cert", AGENT_TLS_EXPIRY to
          "trust",
        ],
        caller = simpleClassName,
      )
    }
  }
}

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import com.pambrose.common.util.simpleClassName
import io.prometheus.common.TestPorts
import io.prometheus.harness.HarnessConstants.DEFAULT_CHUNK_SIZE_KBS
import io.prometheus.harness.HarnessConstants.DEFAULT_SCRAPE_TIMEOUT_SECS
import io.prometheus.harness.HarnessConstants.HARNESS_CONFIG
import io.prometheus.harness.HarnessConstants.PROXY_PORT
import io.prometheus.harness.support.AbstractHarnessTests
import io.prometheus.harness.support.HarnessSetup
import io.prometheus.harness.support.ProxyCallTestArgs
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy

private const val AGENT_PORT = TestPorts.TLS_NO_MUTUAL_AUTH_AGENT_PORT

// Over Netty, so every call in the suite crosses a real TLS channel: the agent verifies the proxy's certificate
// against ca.pem, under the name the certificate was issued for (--override). The test classpath carries
// netty-tcnative's natives, so the handshake runs on BoringSSL where they load, as in the fat JARs.
class TlsNoMutualAuthTest :
  AbstractHarnessTests(
    argsProvider = {
      ProxyCallTestArgs(
        agent = agent,
        proxyPort = PROXY_PORT,
        startPort = TestPorts.TLS_NO_MUTUAL_AUTH_START_PORT,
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
            args = [
              "--agent_port",
              "$AGENT_PORT",
              "--cert",
              "testing/certs/server1.pem",
              "--key",
              "testing/certs/server1.key",
            ],
          )
        },
        agentSetup = {
          startAgent(
            scrapeTimeoutSecs = DEFAULT_SCRAPE_TIMEOUT_SECS,
            chunkContentSizeKbs = DEFAULT_CHUNK_SIZE_KBS,
            maxConcurrentClients = HARNESS_CONFIG.concurrentClients,
            args = [
              "--proxy",
              "localhost:$AGENT_PORT",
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
  }
}

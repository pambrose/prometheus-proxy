@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.mockk.mockk
import java.security.cert.X509Certificate

// TrustAllX509TrustManager, which agent.http.enableTrustAllX509Certificates uses for HTTPS targets in development and
// tests: it trusts any chain, so it never throws, and names no CA as accepted. AgentHttpServiceTest checks that CIO
// still checks the host name with it.
class TrustAllX509TrustManagerTest : StringSpec() {
  init {
    "should trust any chain, a client's or a server's, whatever its auth type, an empty or missing one included" {
      val chain = arrayOf<X509Certificate?>(mockk(relaxed = true), mockk(relaxed = true))
      val chains: List<Array<X509Certificate?>?> = [null, arrayOfNulls(0), chain]

      shouldNotThrowAny {
        chains.forEach { certs ->
          [null, "RSA", "EC", "UNKNOWN"].forEach { authType ->
            TrustAllX509TrustManager.checkClientTrusted(certs, authType)
            TrustAllX509TrustManager.checkServerTrusted(certs, authType)
          }
        }
      }
    }

    "should name no accepted issuers" {
      TrustAllX509TrustManager.getAcceptedIssuers().shouldBeEmpty()
    }
  }
}

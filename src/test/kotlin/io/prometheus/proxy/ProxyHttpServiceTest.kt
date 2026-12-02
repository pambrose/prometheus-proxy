@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import com.typesafe.config.ConfigFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.prometheus.Proxy
import io.prometheus.common.ConfigVals
import kotlin.time.Duration.Companion.seconds

class ProxyHttpServiceTest : StringSpec() {
  private fun createMockProxy(): Proxy {
    val config = ConfigFactory.load()
    val configVals = ConfigVals(config)

    val mockProxy = mockk<Proxy>(relaxed = true)
    every { mockProxy.proxyConfigVals } returns configVals.proxy
    every { mockProxy.isZipkinEnabled } returns false
    return mockProxy
  }

  init {
    // ==================== toString Tests ====================

    "toString should include port" {
      val mockProxy = createMockProxy()
      val service = ProxyHttpService(mockProxy, httpPort = 0, isTestMode = true)

      val str = service.toString()
      str shouldContain "port"
    }

    // ==================== Construction Tests ====================

    "should create service with valid configuration" {
      val mockProxy = createMockProxy()

      val service = ProxyHttpService(mockProxy, httpPort = 0, isTestMode = true)
      service.httpPort shouldBe 0
    }

    "httpPort should reflect configured port" {
      val mockProxy = createMockProxy()
      val service = ProxyHttpService(mockProxy, httpPort = 9999, isTestMode = true)

      service.httpPort shouldBe 9999
    }

    // ==================== Server Lifecycle Tests ====================

    "should start and stop HTTP server" {
      val mockProxy = createMockProxy()
      val service = ProxyHttpService(mockProxy, httpPort = 0, isTestMode = true)

      service.startAsync().awaitRunning()
      service.isRunning shouldBe true

      service.stopAsync().awaitTerminated()
    }

    // ==================== Idle Timeout Tests ====================
    // These checked only that the service was built, so they passed even with idleTimeoutSecs ignored (October #45).

    "should use default idle timeout when configured as -1" {
      val config = ConfigFactory.parseString(
        """
        proxy {
          http {
            idleTimeoutSecs = -1
          }
        }
        """.trimIndent(),
      ).withFallback(ConfigFactory.load())
      val configVals = ConfigVals(config)

      val mockProxy = mockk<Proxy>(relaxed = true)
      every { mockProxy.proxyConfigVals } returns configVals.proxy
      every { mockProxy.isZipkinEnabled } returns false

      val service = ProxyHttpService(mockProxy, httpPort = 0, isTestMode = true)
      service.idleTimeout shouldBe 45.seconds
    }

    "should use configured idle timeout when not -1" {
      val config = ConfigFactory.parseString(
        """
        proxy {
          http {
            idleTimeoutSecs = 90
          }
        }
        """.trimIndent(),
      ).withFallback(ConfigFactory.load())
      val configVals = ConfigVals(config)

      val mockProxy = mockk<Proxy>(relaxed = true)
      every { mockProxy.proxyConfigVals } returns configVals.proxy
      every { mockProxy.isZipkinEnabled } returns false

      val service = ProxyHttpService(mockProxy, httpPort = 0, isTestMode = true)
      service.idleTimeout shouldBe 90.seconds
    }
  }
}

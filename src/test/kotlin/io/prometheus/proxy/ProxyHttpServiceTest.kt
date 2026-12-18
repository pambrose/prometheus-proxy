@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import com.typesafe.config.ConfigFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.prometheus.Proxy
import io.prometheus.common.ConfigVals
import io.prometheus.common.LOOPBACK_HOST
import java.net.Socket
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

class ProxyHttpServiceTest : StringSpec() {
  // A mock proxy whose config is [settings] over the defaults
  private fun createMockProxy(settings: String = ""): Proxy {
    val config = ConfigFactory.parseString(settings).withFallback(ConfigFactory.load())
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

    // The server's bind address and idle timeout were only put in its configuration, which no test read: it now has to
    // listen on proxy.http.host, and close a connection that sends nothing for idleTimeoutSecs, well before the 45s
    // default would.
    "the server should bind proxy.http.host and close a connection idle past idleTimeoutSecs" {
      val mockProxy = createMockProxy("""proxy.http { host = "$LOOPBACK_HOST", idleTimeoutSecs = 1 }""")
      val service = ProxyHttpService(mockProxy, httpPort = 0, isTestMode = true)

      service.startAsync().awaitRunning()
      try {
        val connector = service.httpServer.engine.resolvedConnectors().single()
        connector.host shouldBe LOOPBACK_HOST

        Socket(LOOPBACK_HOST, connector.port).use { socket ->
          socket.soTimeout = 15_000
          val closedAfter = measureTime { socket.getInputStream().read() shouldBe -1 }
          closedAfter shouldBeLessThan 10.seconds
        }
      } finally {
        service.stopAsync().awaitTerminated()
      }
    }

    // ==================== Idle Timeout Tests ====================
    // These checked only that the service was built, so they passed even with idleTimeoutSecs ignored (October #45).

    "should use default idle timeout when configured as -1" {
      val mockProxy = createMockProxy("proxy.http.idleTimeoutSecs = -1")

      val service = ProxyHttpService(mockProxy, httpPort = 0, isTestMode = true)
      service.idleTimeout shouldBe 45.seconds
    }

    "should use configured idle timeout when not -1" {
      val mockProxy = createMockProxy("proxy.http.idleTimeoutSecs = 90")

      val service = ProxyHttpService(mockProxy, httpPort = 0, isTestMode = true)
      service.idleTimeout shouldBe 90.seconds
    }
  }
}

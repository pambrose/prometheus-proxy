@file:Suppress("UnstableApiUsage")

package io.prometheus.proxy

import com.pambrose.common.concurrent.GenericIdleService
import com.pambrose.common.concurrent.genericServiceListener
import com.pambrose.common.dsl.GuavaDsl.toStringElements
import com.google.common.util.concurrent.MoreExecutors
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine.Configuration
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.prometheus.Proxy
import io.prometheus.proxy.ProxyHttpConfig.configureKtorServer
import io.prometheus.proxy.ProxyHttpRoutes.handleRequests
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit.SECONDS

/**
 * HTTP server that serves Prometheus scrape requests.
 *
 * Runs a Ktor CIO embedded server on a configurable port. Incoming HTTP GET requests are
 * routed by [ProxyHttpRoutes] to the appropriate agent via gRPC, and the scraped metrics
 * are returned to Prometheus. Also serves the optional service discovery endpoint.
 *
 * @param proxy the parent [Proxy] instance
 * @param httpPort the HTTP listen port for Prometheus scrape requests
 * @param isTestMode when true, suppresses verbose logging during tests
 * @see ProxyHttpRoutes
 * @see io.prometheus.Proxy
 */
internal class ProxyHttpService(
  private val proxy: Proxy,
  val httpPort: Int,
  isTestMode: Boolean,
) : GenericIdleService() {
  // Internal so a test can check the value the server is given (October #45). ProxyOptions refuses 0 and any other
  // negative value, which would close every connection unanswered (November #1).
  internal val idleTimeout =
    with(proxy.proxyConfigVals.http) {
      (if (idleTimeoutSecs == -1) DEFAULT_IDLE_TIMEOUT_SECS else idleTimeoutSecs).seconds
    }

  private fun getConfig(httpPort: Int): Configuration.() -> Unit =
    {
      connector {
        host = proxy.proxyConfigVals.http.host
        port = httpPort
      }
      connectionIdleTimeoutSeconds = idleTimeout.toInt(SECONDS)
    }

  // Internal so a test can read the address it bound and the connections it closes.
  internal val httpServer =
    embeddedServer(factory = CIO, configure = getConfig(httpPort)) {
      configureKtorServer(proxy, isTestMode)

      routing {
        handleRequests(proxy)
      }
    }

  init {
    addListener(genericServiceListener(logger), MoreExecutors.directExecutor())
  }

  override fun startUp() {
    httpServer.start()
  }

  override fun shutDown() {
    httpServer.stop(5.seconds.inWholeMilliseconds, 5.seconds.inWholeMilliseconds)
  }

  override fun toString() = toStringElements { add("port", httpPort) }

  companion object {
    private val logger = logger {}

    // Fallback Ktor server idle timeout (seconds) used when http.idleTimeoutSecs is the -1 sentinel (finding 28).
    // Internal so ProxyOptions can log it as the default.
    internal const val DEFAULT_IDLE_TIMEOUT_SECS = 45
  }
}

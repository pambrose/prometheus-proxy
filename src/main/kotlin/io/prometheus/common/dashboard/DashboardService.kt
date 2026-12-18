package io.prometheus.common.dashboard

import com.codahale.metrics.health.HealthCheck
import com.google.common.util.concurrent.MoreExecutors
import com.pambrose.common.concurrent.GenericIdleService
import com.pambrose.common.concurrent.genericServiceListener
import com.pambrose.common.dsl.GuavaDsl.toStringElements
import com.pambrose.common.dsl.MetricsDsl.healthCheck
import com.pambrose.common.util.simpleClassName
import io.github.oshai.kotlinlogging.KotlinLogging.logger

/**
 * A dashboard as a service of the proxy or the agent: its [server]'s lifecycle, its health check, and how it describes
 * itself. A dashboard's own part is its [server]'s [DashboardSite].
 */
internal abstract class DashboardService<V : Any, S : Any> : GenericIdleService() {
  /** The dashboard's server, serving its site. */
  protected abstract val server: DashboardServer<V, S, *>

  val healthCheck =
    healthCheck {
      if (isRunning)
        HealthCheck.Result.healthy()
      else
        HealthCheck.Result.unhealthy("$simpleClassName is not running")
    }

  /** How many browsers have the page open. */
  val sessionsOpen: Int get() = server.sessionsOpen

  init {
    addListener(genericServiceListener(logger), MoreExecutors.directExecutor())
  }

  // Guava calls shutDown() only after startUp() succeeds, and Ktor's start() registers a JVM shutdown hook and builds
  // the application before its engine binds the port, then leaves both when the bind fails. So a port that's taken
  // stops the server here, which disposes the application and removes the hook; left, the hook held the server, and
  // the proxy or agent it renders, for the life of the JVM.
  override fun startUp() {
    runCatching { server.start() }
      .onFailure { e ->
        runCatching { server.stop() }.exceptionOrNull()?.let(e::addSuppressed)
        throw e
      }
    logger.info { "Started $simpleClassName on ${server.settings.host}:${server.settings.port} at ${server.basePath}" }
  }

  override fun shutDown() {
    server.stop()
  }

  override fun toString() =
    toStringElements {
      add("host", server.settings.host)
      add("port", server.settings.port)
      add("path", server.basePath)
      add("login", if (server.loginEnabled) "on" else "off")
      add("sessions", server.sessionsOpen)
    }

  private companion object {
    private val logger = logger {}
  }
}

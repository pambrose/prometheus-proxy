@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness.support

import com.google.common.util.concurrent.Service
import com.pambrose.common.util.simpleClassName
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.Agent
import io.prometheus.Proxy
import io.prometheus.common.TestPorts.HARNESS_AGENT_ADMIN_PORT
import io.prometheus.common.TestPorts.HARNESS_AGENT_METRICS_PORT
import io.prometheus.common.TestPorts.HARNESS_PROXY_ADMIN_PORT
import io.prometheus.common.TestPorts.HARNESS_PROXY_AGENT_PORT
import io.prometheus.common.TestPorts.HARNESS_PROXY_METRICS_PORT
import io.prometheus.common.agentOptions
import io.prometheus.harness.HarnessConstants.CONFIG_ARG
import io.prometheus.harness.HarnessConstants.PROXY_PORT
import io.prometheus.common.proxyOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

object TestUtils {
  private val logger = logger {}

  /**
   * @param proxyPort HTTP port Prometheus scrapes. Override to stand up more than one proxy at a time.
   * @param configArgs the `--config` pair. Overridable rather than appendable because `--config` is a
   *   single-valued JCommander parameter, so a spec needing its own config file must *replace* the
   *   default rather than pass a second one through [args].
   */
  fun startProxy(
    serverName: String = "",
    adminEnabled: Boolean = false,
    debugEnabled: Boolean = false,
    metricsEnabled: Boolean = false,
    args: List<String> = [],
    proxyPort: Int = PROXY_PORT,
    configArgs: List<String> = CONFIG_ARG,
  ): Proxy {
    val proxyOptions = proxyOptions(
      buildList {
        addAll(configArgs)
        // Off the product defaults, which a proxy already running on this machine holds (see TestPorts). Ahead of
        // args, so a spec's own -D port wins: the last -D for a key is the one kept.
        add("-Dproxy.agent.port=$HARNESS_PROXY_AGENT_PORT")
        add("-Dproxy.admin.port=$HARNESS_PROXY_ADMIN_PORT")
        add("-Dproxy.metrics.port=$HARNESS_PROXY_METRICS_PORT")
        addAll(args)
        add("-Dproxy.admin.enabled=$adminEnabled")
        add("-Dproxy.admin.debugEnabled=$debugEnabled")
        add("-Dproxy.metrics.enabled=$metricsEnabled")
      },
    )
    return Proxy(
      options = proxyOptions,
      proxyPort = proxyPort,
      inProcessServerName = serverName,
      testMode = true,
    ) { startSync() }
  }

  // The agent of these settings, started unless [start] is false, for a spec that needs its launch ID before it
  // connects.
  fun startAgent(
    serverName: String = "",
    adminEnabled: Boolean = false,
    debugEnabled: Boolean = false,
    metricsEnabled: Boolean = false,
    scrapeTimeoutSecs: Int = -1,
    chunkContentSizeKbs: Int = -1,
    maxConcurrentClients: Int = -1,
    args: List<String> = [],
    configArgs: List<String> = CONFIG_ARG,
    start: Boolean = true,
  ): Agent {
    val agentOptions = agentOptions(
      args = buildList {
        addAll(configArgs)
        // As in startProxy: the harness proxy's gRPC port, and admin and metrics ports off the product defaults.
        add("-Dagent.proxy.port=$HARNESS_PROXY_AGENT_PORT")
        add("-Dagent.admin.port=$HARNESS_AGENT_ADMIN_PORT")
        add("-Dagent.metrics.port=$HARNESS_AGENT_METRICS_PORT")
        addAll(args)
        add("-Dagent.admin.enabled=$adminEnabled")
        add("-Dagent.admin.debugEnabled=$debugEnabled")
        add("-Dagent.metrics.enabled=$metricsEnabled")
        if (scrapeTimeoutSecs != -1)
          add("-Dagent.scrapeTimeoutSecs=$scrapeTimeoutSecs")
        // The key AgentOptions derives chunkContentSizeBytes from. The byte value isn't a key, so passing it did
        // nothing, and the specs that set it ran at the default 32 KB (November #41).
        if (chunkContentSizeKbs != -1)
          add("-Dagent.chunkContentSizeKbs=$chunkContentSizeKbs")
        if (maxConcurrentClients != -1)
          add("-Dagent.http.maxConcurrentClients=$maxConcurrentClients")
      },
      exitOnMissingConfig = false,
    )
    return Agent(options = agentOptions, inProcessServerName = serverName, testMode = true) { if (start) startSync() }
  }

  /**
   * Stops [services] concurrently, skipping any a test already stopped, and waits for every stop, whatever another
   * does, and even when the caller was cancelled, as a timeout cancels it: a teardown that left a service running
   * would leave its ports taken from the specs that follow. A stop that fails is thrown once every stop has ended, the
   * first in [services]' order, with the others' failures suppressed in it, to a cancelled caller too: the wait is a
   * `withContext(NonCancellable)` on the caller's own dispatcher, which kotlinx.coroutines doesn't cancel on its way
   * out, where one that changed the dispatcher threw the caller's cancellation in place of the failures.
   */
  suspend fun stopAll(vararg services: Service) {
    val failures =
      withContext(NonCancellable) {
        services
          .filter { it.isRunning }
          .map { service ->
            logger.info { "Stopping ${service.simpleClassName}" }
            async(Dispatchers.IO) {
              runCatching { service.stopAsync().awaitTerminated(STOP_TIMEOUT) }.exceptionOrNull()
            }
          }.awaitAll()
          .filterNotNull()
      }
    failures.firstOrNull()?.let { first ->
      failures.drop(1).forEach(first::addSuppressed)
      throw first
    }
  }

  /** The agentIds of the agents serving [path], in the order they joined it. */
  fun Proxy.agentsOf(path: String): List<String> =
    pathManager.getAgentContextInfo(path)?.agentContexts.orEmpty().map { it.agentId }

  /** The agentId of the one agent serving [path], or null when none, or more than one, does. */
  fun Proxy.ownerOf(path: String): String? = agentsOf(path).singleOrNull()

  /** The agentIds of the agents that wait on [path], which the proxy tells once it's free. */
  fun Proxy.waitersOf(path: String): List<String> =
    pathManager.getAgentContextInfo(path)?.waiting.orEmpty().map { it.agentId }

  /**
   * Runs [block] with `stopAfter`, which [block] gives each service as soon as it's built (`startAgent(...)
   * .also(stopAfter)`), and stops them all once [block] ends, however it ends, as [withTeardown] stops them. A service
   * built before the `try`, or handed over only once it had connected, leaked when a later one failed to start or
   * connect, and kept dialing the harness's ports into the specs after it (December 16 tests review, #71).
   */
  suspend inline fun <T> withServices(block: (stopAfter: (Service) -> Unit) -> T): T {
    val started = mutableListOf<Service>()
    return withTeardown({ stopAll(*started.toTypedArray()) }) { block { started += it } }
  }

  /**
   * Runs [block], then [teardown] however [block] ended, as a `try`/`finally` does, but a [teardown] that fails after
   * [block] failed has its failure suppressed in [block]'s, which is the one thrown: a `finally` throws the teardown's
   * in its place, so a stop that failed hid why the test failed (December 16 review, #76). A [teardown] that fails
   * after [block] succeeded is thrown.
   */
  inline fun <T> withTeardown(
    teardown: () -> Unit,
    block: () -> T,
  ): T {
    var failure: Throwable? = null
    try {
      return block()
    } catch (e: Throwable) {
      failure = e
      throw e
    } finally {
      val blockFailure = failure
      // Kotlin's addSuppressed, which this call is, skips the block's own failure, which a teardown can throw again, as
      // a cancelled coroutine's next suspension throws its cancellation. A `blockFailure::addSuppressed` reference
      // binds Throwable's own, which throws an IllegalArgumentException for it in place of the block's failure.
      if (blockFailure == null)
        teardown()
      else
        runCatching(teardown).onFailure { blockFailure.addSuppressed(it) }
    }
  }

  // As long as GenericService.stopSync() waits by default.
  private val STOP_TIMEOUT = 30.seconds.toJavaDuration()
}

fun String.withPrefix(prefix: String = "http://localhost:") = if (this.startsWith(prefix)) this else (prefix + this)

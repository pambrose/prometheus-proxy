@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.TestPorts.LOAD_PROXY_ADMIN_PORT
import io.prometheus.common.TestPorts.LOAD_PROXY_AGENT_PORT
import io.prometheus.common.TestPorts.LOAD_PROXY_HTTP_PORT
import io.prometheus.common.TestPorts.LOAD_PROXY_METRICS_PORT
import io.prometheus.containers.support.sampleValue
import io.prometheus.load.support.LoadHttp.Companion.OK
import io.prometheus.proxy.ProxyMetrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpResponse.BodyHandlers
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The proxy under load: the shipped fat JAR (`prometheus-proxy.jar`), in a JVM of its own so its CPU and heap are its
 * alone, with its metrics (every JVM group) and admin servlets on. Every limit stays at its default, so a pass shows
 * the defaults scale. Its output goes to `proxy.log` in the report directory.
 */
class ProxyProcess private constructor(
  private val process: Process,
  private val log: File,
) : AutoCloseable {
  private val http = LoadHttp()

  val isAlive: Boolean get() = process.isAlive

  /** The CPU time the proxy's JVM has used; null if it can't be read. */
  suspend fun cpu(): Duration? = runCatching { sample(CPU).seconds }.getOrNull()

  suspend fun threads(): Int = sample(THREADS).toInt()

  /** What the proxy's own path budget estimates its paths hold, which with auth off are all one identity's. */
  suspend fun pathBytes(): Double = sample(PATH_BYTES, """{identity="${ProxyMetrics.NO_IDENTITY}"}""")

  fun logTail(): String = ChildJvm.tail(log)

  /** How many lines the proxy has logged at ERROR. */
  fun errorLines(): Int = if (log.exists()) log.useLines { lines -> lines.count { ERROR_LINE in it } } else 0

  /** Whether the admin `/ping` answered 200 within [timeout]. */
  suspend fun ping(timeout: Duration): Boolean =
    withTimeoutOrNull(timeout) {
      runCatching { http.get(PING_URI, timeout, BodyHandlers.discarding()).statusCode() == OK }.getOrDefault(false)
    } ?: false

  /**
   * The metric families [names] of the proxy's metrics, and nothing else ([metricsUri]): the whole page holds series
   * for each path, hundreds of MiB at the large profile's 99,000, more than the driver's heap has room for, and serving
   * it over and over would be a share of the proxy's CPU the run would then measure.
   */
  suspend fun metrics(names: List<String>): String =
    http.get(metricsUri(names), REQUEST_TIMEOUT, BodyHandlers.ofString()).let { response ->
      check(response.statusCode() == OK) { "the proxy's metrics answered ${response.statusCode()}" }
      response.body()
    }

  // The value of [family]'s sample with [labels], as the page writes them.
  private suspend fun sample(
    family: String,
    labels: String = "",
  ): Double = metrics([family]).sampleValue(family + labels)

  /**
   * The size of the proxy's whole metrics page, as Prometheus scraping the proxy gets it, read a buffer at a time and
   * never held; null if it can't be read within [PAGE_TIMEOUT].
   */
  suspend fun metricsPageSize(): PageSize? =
    runCatching {
      val response = http.get(URI.create(METRICS_URL), PAGE_TIMEOUT, BodyHandlers.ofInputStream())
      withContext(Dispatchers.IO) {
        response.body().use { body ->
          check(response.statusCode() == OK) { "the proxy's metrics answered ${response.statusCode()}" }
          val buffer = ByteArray(PAGE_BUFFER)
          var bytes = 0L
          var lines = 0L
          while (true) {
            val n = body.read(buffer)
            if (n < 0) break
            bytes += n
            for (i in 0 until n) if (buffer[i] == NEWLINE) lines++
          }
          PageSize(bytes, lines)
        }
      }
    }.getOrNull()

  /** A metrics page's size: its bytes and lines. */
  data class PageSize(
    val bytes: Long,
    val lines: Long,
  )

  /** The heap in use right after a full GC, which `jcmd` asks the proxy's JVM for: what the proxy holds on to. */
  suspend fun heapAfterGc(): Long {
    jcmd("GC.run")
    return sample(HEAP, """{area="heap"}""").toLong()
  }

  /** The proxy's threads, by [threadGroups]. */
  suspend fun threadGroups(): Map<String, Int> = threadGroups(jcmd("Thread.print"))

  private suspend fun jcmd(command: String): String =
    withContext(Dispatchers.IO) { ChildJvm.jcmd(process.pid(), command) }

  /** Stops the proxy, as SIGTERM does, and kills it if it doesn't ([ChildJvm.awaitExit]). */
  override fun close() {
    process.destroy()
    ChildJvm.awaitExit(process)
  }

  companion object {
    const val HTTP_BASE = "http://$LOOPBACK_HOST:$LOAD_PROXY_HTTP_PORT"
    const val AGENT_ENDPOINT = "$LOOPBACK_HOST:$LOAD_PROXY_AGENT_PORT"
    private val PING_URI = URI.create("http://$LOOPBACK_HOST:$LOAD_PROXY_ADMIN_PORT/ping")
    private const val METRICS_URL = "http://$LOOPBACK_HOST:$LOAD_PROXY_METRICS_PORT/metrics"
    private const val HEAP = "jvm_memory_used_bytes"
    private const val THREADS = "jvm_threads_current"
    private const val CPU = "process_cpu_seconds_total"
    private const val PATH_BYTES = "proxy_identity_path_bytes"
    private const val NEWLINE = '\n'.code.toByte()
    private const val PAGE_BUFFER = 64 * 1024
    private val PAGE_TIMEOUT = 120.seconds
    private const val ERROR_LINE = " ERROR ["
    private val REQUEST_TIMEOUT = 5.seconds
    private val START_TIMEOUT = 60.seconds

    // The fat JAR `./gradlew proxyJar` builds, which `make load-tests` builds first.
    private val JAR = File("build/libs/prometheus-proxy.jar")

    /** The ports the proxy binds, which must be free before it starts. */
    val PORTS: List<Int> = [LOAD_PROXY_HTTP_PORT, LOAD_PROXY_AGENT_PORT, LOAD_PROXY_ADMIN_PORT, LOAD_PROXY_METRICS_PORT]

    // The harness's ports and the JVM metric groups, on loopback; no limit is changed.
    private val SETTINGS: List<String> =
      [
        "-Dproxy.http.port=$LOAD_PROXY_HTTP_PORT",
        "-Dproxy.http.host=$LOOPBACK_HOST",
        "-Dproxy.agent.port=$LOAD_PROXY_AGENT_PORT",
        "-Dproxy.admin.enabled=true",
        "-Dproxy.admin.host=$LOOPBACK_HOST",
        "-Dproxy.admin.port=$LOAD_PROXY_ADMIN_PORT",
        "-Dproxy.metrics.enabled=true",
        "-Dproxy.metrics.host=$LOOPBACK_HOST",
        "-Dproxy.metrics.port=$LOAD_PROXY_METRICS_PORT",
        "-Dproxy.metrics.standardExportsEnabled=true",
        "-Dproxy.metrics.memoryPoolsExportsEnabled=true",
        "-Dproxy.metrics.garbageCollectorExportsEnabled=true",
        "-Dproxy.metrics.threadExportsEnabled=true",
      ]

    // A thread dump's line for each thread starts with its quoted name.
    private val THREAD_NAME = Regex("""^"(.+?)"(?: #\d+)?""", RegexOption.MULTILINE)
    private val NUMBERS = Regex("""\d+""")

    /**
     * How many threads of each kind a `jcmd Thread.print` [dump] lists: each name with its numbers made `#`, so a
     * pool's threads count together.
     */
    fun threadGroups(dump: String): Map<String, Int> =
      THREAD_NAME.findAll(dump).map { NUMBERS.replace(it.groupValues[1], "#") }.groupingBy { it }.eachCount()

    /** The kinds of thread [after] holds more of than [before], with how many more, the most grown first. */
    fun threadGrowth(
      before: Map<String, Int>,
      after: Map<String, Int>,
    ): List<Pair<String, Int>> =
      after
        .map { (name, count) -> name to count - (before[name] ?: 0) }
        .filter { it.second > 0 }
        .sortedByDescending { it.second }

    /**
     * The metrics page with only the families [names] on it, through the `name[]` filter of the Prometheus client's
     * servlet, which also matches a counter's name with its `_total`. At least one, so no call fetches the whole page.
     */
    fun metricsUri(names: Collection<String>): URI {
      require(names.isNotEmpty()) { "name the metric families to fetch; the whole page grows with the paths" }
      val query = names.joinToString("&") { "name%5B%5D=" + URLEncoder.encode(it, Charsets.UTF_8) }
      return URI.create("$METRICS_URL?$query")
    }

    /** Starts the proxy, recording it in `proxy.jfr` when [record] is set, and returns once its `/ping` answers. */
    suspend fun start(
      heap: String,
      reportDir: File,
      logback: File,
      record: Boolean = false,
    ): ProxyProcess {
      require(JAR.exists()) { "${JAR.path} is missing; `make load-tests` builds it first (./gradlew proxyJar)" }
      val log = File(reportDir, "proxy.log")
      val command =
        ChildJvm.command(heap, logback, File(reportDir, "proxy.jfr").takeIf { record }) +
          listOf("-jar", JAR.path) + SETTINGS
      val process =
        ProcessBuilder(command)
          .redirectErrorStream(true)
          .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
          .start()
      val proxy = ProxyProcess(process, log)
      val started = TimeSource.Monotonic.markNow()
      while (!proxy.ping(1.seconds)) {
        if (!process.isAlive || started.elapsedNow() > START_TIMEOUT) {
          proxy.close()
          error("the proxy didn't answer /ping within $START_TIMEOUT; ${ChildJvm.tail(log)}")
        }
        delay(POLL)
      }
      return proxy
    }

    private val POLL = 250.milliseconds
  }
}

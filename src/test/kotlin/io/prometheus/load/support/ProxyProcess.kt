@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

import io.prometheus.common.TestPorts.LOAD_PROXY_ADMIN_PORT
import io.prometheus.common.TestPorts.LOAD_PROXY_AGENT_PORT
import io.prometheus.common.TestPorts.LOAD_PROXY_HTTP_PORT
import io.prometheus.common.TestPorts.LOAD_PROXY_METRICS_PORT
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration

/**
 * The proxy under load: the shipped fat JAR (`prometheus-proxy.jar`), in a JVM of its own so its CPU and heap are its
 * alone, with its metrics (every JVM group) and admin servlets on. Every limit stays at its default, so a pass shows
 * the defaults scale. Its output goes to `proxy.log` in the report directory.
 */
class ProxyProcess private constructor(
  private val process: Process,
  private val log: File,
) : AutoCloseable {
  // The JDK's client, which keeps its connections open between calls: Ktor's CIO client opens one for each call and
  // closes it first, which holds a local port for TIME_WAIT's 30 seconds on macOS, and under load, with every port
  // so held, the next call can't connect.
  private val client =
    HttpClient
      .newBuilder()
      .version(HttpClient.Version.HTTP_1_1)
      .connectTimeout(REQUEST_TIMEOUT.toJavaDuration())
      .build()

  val pid: Long get() = process.pid()

  val isAlive: Boolean get() = process.isAlive

  /** The CPU time the proxy's JVM has used, from its `process_cpu_seconds_total`; null if it can't be read. */
  suspend fun cpu(): Duration? = runCatching { metrics(CPU).value(CPU)?.seconds }.getOrNull()

  fun logTail(): String = ChildJvm.tail(log)

  /** How many lines the proxy has logged at ERROR. */
  fun errorLines(): Int = if (log.exists()) log.useLines { lines -> lines.count { ERROR_LINE in it } } else 0

  /** Whether the admin `/ping` answered 200 within [timeout]. */
  suspend fun ping(timeout: Duration): Boolean =
    withTimeoutOrNull(timeout) {
      runCatching { get(URI.create(PING_URL), timeout).statusCode() == OK }.getOrDefault(false)
    } ?: false

  /**
   * The metric families [names] of the proxy's metrics, and nothing else ([metricsUri]): the whole page holds series
   * for each path, hundreds of MiB at the large profile's 99,000, which parsed whole took the driver's heap, and served
   * whole, over and over, a share of the proxy's CPU the run would then measure.
   */
  suspend fun metrics(vararg names: String): MetricsText =
    get(metricsUri(names.toList()), REQUEST_TIMEOUT).let { response ->
      check(response.statusCode() == OK) { "the proxy's metrics answered ${response.statusCode()}" }
      MetricsText(response.body())
    }

  /**
   * The size of the proxy's whole metrics page, as Prometheus scraping the proxy gets it, read a buffer at a time and
   * never held; null if it can't be read within [timeout].
   */
  suspend fun metricsPageSize(timeout: Duration = PAGE_TIMEOUT): PageSize? =
    runCatching {
      val response =
        client
          .sendAsync(
            HttpRequest.newBuilder(URI.create(METRICS_URL)).timeout(timeout.toJavaDuration()).build(),
            BodyHandlers.ofInputStream(),
          ).await()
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

  private suspend fun get(
    uri: URI,
    timeout: Duration,
  ) = client.sendAsync(
      HttpRequest.newBuilder(uri).timeout(timeout.toJavaDuration()).build(),
      BodyHandlers.ofString(),
    ).await()

  /** The heap in use, without a GC first. */
  suspend fun heapBytes(): Long = heapBytes(metrics(HEAP))

  /** The heap in use right after a full GC, which `jcmd` asks the proxy's JVM for: what the proxy holds on to. */
  suspend fun heapAfterGc(): Long {
    jcmd("GC.run")
    return heapBytes()
  }

  /** The proxy's threads, by [threadGroups]. */
  suspend fun threadGroups(): Map<String, Int> = threadGroups(jcmd("Thread.print"))

  private suspend fun jcmd(command: String): String =
    withContext(Dispatchers.IO) {
      val jcmd = ProcessBuilder(ChildJvm.jcmd, "$pid", command).redirectErrorStream(true).start()
      val output = jcmd.inputStream.bufferedReader().readText()
      check(jcmd.waitFor(JCMD_TIMEOUT_SECS, TimeUnit.SECONDS) && jcmd.exitValue() == 0) {
        "jcmd $command failed: $output"
      }
      output
    }

  suspend fun threads(): Int =
    requireNotNull(metrics(THREADS).value(THREADS)) { "the proxy's metrics have no $THREADS" }.toInt()

  /** Stops the proxy, as SIGTERM does, and kills it if it hasn't stopped within a few seconds. */
  override fun close() {
    process.destroy()
    if (!process.waitFor(STOP_WAIT_SECS, TimeUnit.SECONDS))
      process.destroyForcibly().waitFor(STOP_WAIT_SECS, TimeUnit.SECONDS)
  }

  companion object {
    const val HTTP_BASE = "http://127.0.0.1:$LOAD_PROXY_HTTP_PORT"
    const val AGENT_ENDPOINT = "127.0.0.1:$LOAD_PROXY_AGENT_PORT"
    private const val PING_URL = "http://127.0.0.1:$LOAD_PROXY_ADMIN_PORT/ping"
    private const val METRICS_URL = "http://127.0.0.1:$LOAD_PROXY_METRICS_PORT/metrics"
    private const val HEAP = "jvm_memory_used_bytes"
    private const val THREADS = "jvm_threads_current"
    private const val CPU = "process_cpu_seconds_total"
    private const val OK = 200
    private const val NEWLINE = '\n'.code.toByte()
    private const val PAGE_BUFFER = 64 * 1024
    private val PAGE_TIMEOUT = 120.seconds
    private const val ERROR_LINE = " ERROR ["
    private const val JCMD_TIMEOUT_SECS = 30L

    // Long enough for a JVM recording with LOAD_JFR to write its recording as it exits.
    private const val STOP_WAIT_SECS = 60L
    private val REQUEST_TIMEOUT = 5.seconds
    private val START_TIMEOUT = 60.seconds

    /** The fat JAR `./gradlew proxyJar` builds, which `make load-tests` builds first. */
    val JAR = File("build/libs/prometheus-proxy.jar")

    /** The ports the proxy binds, which must be free before it starts. */
    val PORTS: List<Int> = [LOAD_PROXY_HTTP_PORT, LOAD_PROXY_AGENT_PORT, LOAD_PROXY_ADMIN_PORT, LOAD_PROXY_METRICS_PORT]

    // The harness's ports and the JVM metric groups, on loopback; no limit is changed.
    private val SETTINGS: List<String> =
      [
        "-Dproxy.http.port=$LOAD_PROXY_HTTP_PORT",
        "-Dproxy.http.host=127.0.0.1",
        "-Dproxy.agent.port=$LOAD_PROXY_AGENT_PORT",
        "-Dproxy.admin.enabled=true",
        "-Dproxy.admin.host=127.0.0.1",
        "-Dproxy.admin.port=$LOAD_PROXY_ADMIN_PORT",
        "-Dproxy.metrics.enabled=true",
        "-Dproxy.metrics.host=127.0.0.1",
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

    private fun heapBytes(metrics: MetricsText): Long =
      requireNotNull(metrics.sum(HEAP, mapOf("area" to "heap"))) { "the proxy's metrics have no $HEAP{area=\"heap\"}" }
        .toLong()

    /**
     * Starts the proxy from [jar] with a [heap] `-Xmx`, recording it in `proxy.jfr` when [record] is set, and returns
     * once its `/ping` answers.
     */
    suspend fun start(
      jar: File,
      heap: String,
      reportDir: File,
      logback: File,
      record: Boolean = false,
    ): ProxyProcess {
      require(jar.exists()) { "${jar.path} is missing; `make load-tests` builds it first (./gradlew proxyJar)" }
      val log = File(reportDir, "proxy.log")
      val command =
        listOf(ChildJvm.java, "-Xmx$heap") +
          ChildJvm.commonArgs(logback, File(reportDir, "proxy.jfr").takeIf { record }) +
          listOf("-jar", jar.path) + SETTINGS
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

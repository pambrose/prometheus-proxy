@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

import io.prometheus.proxy.ScrapeHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/** A path the driver scrapes through the proxy, and the sentinel line its body must hold. */
data class Target(
  val url: String,
  val sentinel: String,
  val agent: Int,
) {
  val uri: URI = URI.create(url)
}

/**
 * When an open-loop driver sends each scrape: the k-th at k / [rate] seconds, whatever is still in flight, as a
 * Prometheus server scrapes on its schedule rather than waiting for the last scrape to end.
 */
class ArrivalSchedule(
  val rate: Double,
) {
  init {
    require(rate > 0) { "rate must be positive: $rate" }
  }

  /** When the [k]-th scrape is due, in nanoseconds from the start. */
  fun dueAt(k: Long): Long = (k * NANOS_PER_SEC / rate).toLong()

  /** How many scrapes are due by [elapsedNanos]: those due at or before it. */
  fun dueBy(elapsedNanos: Long): Long = if (elapsedNanos < 0) 0 else (elapsedNanos * rate / NANOS_PER_SEC).toLong() + 1

  /** How many scrapes fall in a step of [duration]: those due before its end. */
  fun countWithin(duration: Duration): Long = dueBy(duration.inWholeNanoseconds - 1)

  companion object {
    private const val NANOS_PER_SEC = 1_000_000_000.0

    /**
     * The order [paths] paths are scraped in, a fixed shuffle: Prometheus spreads its targets' scrapes over the
     * interval by a hash of each, so an agent's paths aren't scraped back to back.
     */
    fun spread(
      paths: Int,
      seed: Int = 1,
    ): IntArray = IntArray(paths) { it }.apply { shuffle(Random(seed)) }
  }
}

/**
 * Drives load at the proxy and records what comes back in [StepStats]. Each request carries Prometheus's text-format
 * `Accept` header and a scrape timeout of [scrapeTimeoutSecs], and its body is checked for its path's sentinel line.
 * The open-loop scheduler runs on a thread of its own, so the responses it waits on can't hold it back, as one loop
 * that parks until each scrape is due: a coroutine that yielded or called `delay` between scrapes was dispatched again
 * for each, which, in the debug mode assertions turn on, renames its thread twice a time, and resumed from a delay
 * through kotlinx's one `DefaultExecutor` thread, which every `delay` in the JVM shares.
 *
 * Requests go through the JDK's HTTP client, which keeps its connections open for the next request, as Prometheus
 * does. Ktor's CIO client opens a connection for each request and closes it first, which holds the local port for
 * TIME_WAIT's 30 seconds on macOS: there, a few hundred requests a second take every port in its 16,384 within a
 * minute, and the next request can't connect.
 */
class LoadDriver(
  private val maxInFlight: Int = LoadProfile.DRIVER_MAX_IN_FLIGHT,
  private val scrapeTimeoutSecs: Int = LoadProfile.SCRAPE_TIMEOUT_SECS,
) : AutoCloseable {
  private val scheduler = Executors.newSingleThreadExecutor { Thread(it, "load-scheduler").apply { isDaemon = true } }
  private val schedulerDispatcher = scheduler.asCoroutineDispatcher()

  private val client =
    HttpClient
      .newBuilder()
      .version(HttpClient.Version.HTTP_1_1)
      .connectTimeout(CONNECT_TIMEOUT.toJavaDuration())
      .build()

  // As Prometheus does, the driver gives up on a scrape at its timeout, and a second for the trip.
  private val requestTimeout = (scrapeTimeoutSecs.seconds + REQUEST_TIMEOUT_SLACK).toJavaDuration()

  /** Which [StepStats] a scrape of [target], due at [dueNanos] and ended at [endNanos] (nanoTime both), goes in. */
  fun interface Sink {
    fun statsFor(
      target: Target,
      dueNanos: Long,
      endNanos: Long,
    ): StepStats
  }

  /**
   * Scrapes [targets] at [rate] for [duration], cycling through them in [ArrivalSchedule.spread] order, and returns
   * once every scrape sent has ended. A scrape due while [maxInFlight] are in flight isn't sent, and counts as shed.
   */
  suspend fun openLoop(
    targets: List<Target>,
    rate: Double,
    duration: Duration,
    stats: StepStats,
    sink: Sink = Sink { _, _, _ -> stats },
  ) {
    require(targets.isNotEmpty()) { "no targets to scrape" }
    val schedule = ArrivalSchedule(rate)
    val total = schedule.countWithin(duration)
    val order = ArrivalSchedule.spread(targets.size)
    val inFlight = AtomicInteger()
    withContext(schedulerDispatcher) {
      val start = System.nanoTime()
      var k = 0L
      while (k < total) {
        ensureActive()
        val due = minOf(schedule.dueBy(System.nanoTime() - start), total)
        while (k < due) {
          val dueNanos = start + schedule.dueAt(k)
          val target = targets[order[(k % targets.size).toInt()]]
          if (inFlight.get() >= maxInFlight) {
            stats.shed()
          } else {
            inFlight.incrementAndGet()
            stats.lag(System.nanoTime() - dueNanos)
            launchScrape(target, dueNanos, sink) { inFlight.decrementAndGet() }
          }
          k++
        }
        // Parked a slice at most, so a cancelled step stops within one, whatever the rate.
        val wait = start + schedule.dueAt(k) - System.nanoTime()
        if (k < total && wait > 0) LockSupport.parkNanos(minOf(wait, MAX_PARK_NANOS))
      }
    }
  }

  /** Has [workers] each scrape [targets] in turn, one at a time, for [duration]: as fast as the system answers. */
  suspend fun closedLoop(
    targets: List<Target>,
    workers: Int,
    duration: Duration,
    stats: StepStats,
  ) {
    require(targets.isNotEmpty()) { "no targets to scrape" }
    withContext(Dispatchers.Default) {
      val deadline = System.nanoTime() + duration.inWholeNanoseconds
      repeat(workers) { worker ->
        launch {
          var i = worker
          while (System.nanoTime() < deadline) {
            val now = System.nanoTime()
            scrape(targets[i % targets.size], now) { _, _ -> stats }
            i += workers
          }
        }
      }
    }
  }

  /** One scrape of [target], for a check outside a step: whether it came back 200 with its own body. */
  suspend fun scrapeOnce(target: Target): Boolean {
    val stats = StepStats()
    scrape(target, System.nanoTime()) { _, _ -> stats }
    return stats.result("", "", 0, 0, 0.0, 1.0).ok == 1L
  }

  private fun CoroutineScope.launchScrape(
    target: Target,
    dueNanos: Long,
    sink: Sink,
    done: () -> Unit,
  ) {
    launch(Dispatchers.Default) {
      try {
        scrape(target, dueNanos) { due, end -> sink.statsFor(target, due, end) }
      } finally {
        done()
      }
    }
  }

  private suspend fun scrape(
    target: Target,
    dueNanos: Long,
    statsFor: (Long, Long) -> StepStats,
  ) {
    try {
      val request =
        HttpRequest
          .newBuilder(target.uri)
          .header("Accept", PROMETHEUS_ACCEPT)
          .header(ScrapeHeaders.SCRAPE_TIMEOUT_HEADER, scrapeTimeoutSecs.toString())
          .timeout(requestTimeout)
          .build()
      val response = client.sendAsync(request, BodyHandlers.ofString()).await()
      val body = response.body()
      val end = System.nanoTime()
      statsFor(dueNanos, end).response(response.statusCode(), end - dueNanos, target.sentinel in body, body.length)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      val end = System.nanoTime()
      statsFor(dueNanos, end).error(e, end - dueNanos)
    }
  }

  // The JDK 17 client has no close(); its threads are daemons, and its connections close as it's collected.
  override fun close() {
    schedulerDispatcher.close()
  }

  companion object {
    const val PROMETHEUS_ACCEPT = "text/plain;version=0.0.4;q=0.5,*/*;q=0.1"
    private val CONNECT_TIMEOUT = 5.seconds
    private val REQUEST_TIMEOUT_SLACK = 1.seconds
    private const val MAX_PARK_NANOS = 50_000_000L
  }
}

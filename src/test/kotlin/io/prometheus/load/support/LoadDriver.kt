@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

import io.prometheus.common.dashboard.gunzip
import io.prometheus.common.runCatchingNonFatal
import io.prometheus.proxy.ScrapeHeaders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodyHandlers
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A path the driver scrapes through the proxy, and the sentinel line its body must hold. */
data class Target(
  val uri: URI,
  val sentinel: String,
  val agent: Int,
) {
  /** Whether [body] is this path's own. The sentinel is its last line, so it's looked for from the end. */
  fun owns(body: ByteArray): Boolean = body.decodeToString().lastIndexOf(sentinel) >= 0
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
    fun spread(paths: Int): IntArray = IntArray(paths) { it }.apply { shuffle(Random(1)) }
  }
}

/**
 * Drives load at the proxy and records what comes back in [StepStats]. Each request carries Prometheus's text-format
 * `Accept` header, its `Accept-Encoding: gzip`, so the proxy compresses its responses as it does for Prometheus, and a
 * scrape timeout of [scrapeTimeoutSecs], and its body, unzipped, is checked for its path's sentinel line.
 * The open-loop scheduler runs on a thread of its own, so the responses it waits on can't hold it back, as one loop
 * that parks that thread until each scrape is due. It never suspends between scrapes: a coroutine that did would wait
 * to be dispatched again for each, and one that called `delay` would resume through kotlinx's one `DefaultExecutor`
 * thread, which every `delay` in the JVM shares, so the scrapes would go out late.
 */
class LoadDriver(
  private val maxInFlight: Int = LoadProfile.DRIVER_MAX_IN_FLIGHT,
  private val scrapeTimeoutSecs: Int = LoadProfile.SCRAPE_TIMEOUT_SECS,
) : AutoCloseable {
  private val scheduler =
    Executors
      .newSingleThreadExecutor { Thread(it, "load-scheduler").apply { isDaemon = true } }
      .asCoroutineDispatcher()

  private val http = LoadHttp()

  // As Prometheus does, the driver gives up on a scrape at its timeout, and a second for the trip.
  private val requestTimeout = scrapeTimeoutSecs.seconds + REQUEST_TIMEOUT_SLACK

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
    withContext(scheduler) {
      val start = System.nanoTime()
      for (k in 0 until total) {
        val dueNanos = start + schedule.dueAt(k)
        parkUntil(dueNanos)
        if (inFlight.get() >= maxInFlight) {
          stats.shed()
        } else {
          inFlight.incrementAndGet()
          stats.lag(System.nanoTime() - dueNanos)
          launch(Dispatchers.Default) {
            try {
              scrape(targets[order[(k % targets.size).toInt()]], dueNanos, sink)
            } finally {
              inFlight.decrementAndGet()
            }
          }
        }
      }
    }
  }

  // Parks this thread until [nanos], a nanoTime, a slice at most at a time, so a cancelled step stops within one.
  private fun CoroutineScope.parkUntil(nanos: Long) {
    while (true) {
      ensureActive()
      val wait = nanos - System.nanoTime()
      if (wait <= 0) return
      LockSupport.parkNanos(minOf(wait, MAX_PARK_NANOS))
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
    val sink = Sink { _, _, _ -> stats }
    withContext(Dispatchers.Default) {
      val deadline = System.nanoTime() + duration.inWholeNanoseconds
      repeat(workers) { worker ->
        launch {
          var i = worker
          while (System.nanoTime() < deadline) {
            scrape(targets[i % targets.size], System.nanoTime(), sink)
            i += workers
          }
        }
      }
    }
  }

  /** One scrape of [target], for a check outside a step: whether it came back 200 with its own body. */
  suspend fun scrapeOnce(target: Target): Boolean =
    runCatchingNonFatal { fetch(target).let { it.statusCode() == LoadHttp.OK && target.owns(it.unzipped()) } }
      .getOrDefault(false)

  // Scrapes [target], and records how it ended in the StepStats [sink] picks for it. A scrape ends as its last byte
  // comes: unzipping and checking its body is the driver's own work, so it doesn't count as the proxy's latency.
  private suspend fun scrape(
    target: Target,
    dueNanos: Long,
    sink: Sink,
  ) {
    val fetched = runCatchingNonFatal { fetch(target) }
    val end = System.nanoTime()
    val stats = sink.statsFor(target, dueNanos, end)
    runCatchingNonFatal {
      val response = fetched.getOrThrow()
      val body = response.unzipped()
      stats.response(response.statusCode(), end - dueNanos, target.owns(body), body.size, response.body().size)
    }.onFailure { stats.error(it, end - dueNanos) }
  }

  private suspend fun fetch(target: Target): HttpResponse<ByteArray> =
    http.get(target.uri, requestTimeout, BodyHandlers.ofByteArray()) {
      header("Accept", PROMETHEUS_ACCEPT)
      header("Accept-Encoding", GZIP)
      header(ScrapeHeaders.SCRAPE_TIMEOUT_HEADER, scrapeTimeoutSecs.toString())
    }

  // The body as it was before the proxy compressed it, which it does only to one of 1 KiB or more.
  private fun HttpResponse<ByteArray>.unzipped(): ByteArray =
    if (headers().firstValue("Content-Encoding").orElse("") == GZIP) gunzip(body()) else body()

  override fun close() {
    scheduler.close()
  }

  companion object {
    const val PROMETHEUS_ACCEPT = "text/plain;version=0.0.4;q=0.5,*/*;q=0.1"
    private const val GZIP = "gzip"
    private val REQUEST_TIMEOUT_SLACK = 1.seconds
    private const val MAX_PARK_NANOS = 50_000_000L
  }
}

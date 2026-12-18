@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import io.github.oshai.kotlinlogging.KotlinLogging
import io.kotest.core.spec.style.StringSpec
import io.prometheus.Proxy
import io.prometheus.metrics.core.metrics.Histogram
import io.prometheus.common.Lincheck
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.StressOptions
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger

// Lincheck races ProxyMetrics' per-path histogram series: a path registering, scrapes of it finishing and recording
// latency and response size, and the path's last registration going away, which removes its series. A scrape that
// finishes just after the removal must not re-create series nothing would remove again, leaving a retired path on
// /metrics forever; observing and removing both run inside the per-key compute of ProxyMetrics' own map of each
// path's series to prevent that. After every run, validate removes each of the run's paths and checks that no series
// labelled with them is left in either histogram, and that the path budget their series counted against holds none.
//
// Every run shares one ProxyMetrics, rather than building a Proxy each time, and uses its own path names; the spec
// closes it at the end. Stress only, as the shared registry is more than model checking can replay.
class ProxyMetricsLincheckTest : StringSpec() {
  init {
    tags(Lincheck)

    afterSpec { ProxyMetricsOps.closeMetrics() }

    "per-path series never outlive their path's removal under stress" {
      // Lincheck 4.0 deprecates StressOptions for Lincheck.runConcurrentTest, which runs a block rather than
      // checking @Operation calls against a sequential run, so this spec keeps it until Lincheck drops it.
      @Suppress("DEPRECATION")
      StressOptions()
        .iterations(ITERATIONS)
        .invocationsPerIteration(INVOCATIONS)
        .threads(THREADS)
        .actorsPerThread(ACTORS_PER_THREAD)
        .check(ProxyMetricsOps::class)
    }
  }

  companion object {
    private const val ITERATIONS = 20
    private const val INVOCATIONS = 200
    private const val THREADS = 3
    private const val ACTORS_PER_THREAD = 3
  }
}

@Param(name = "path", gen = IntGen::class, conf = "0:2")
class ProxyMetricsOps {
  private val paths = List(PATH_COUNT) { "metrics_lincheck_${RUN_IDS.incrementAndGet()}_$it" }

  // The budget this run's paths count against, roomy enough that none is refused. A run's own, as its paths are:
  // Lincheck replays the operations on instances whose paths validate never removes, to check the results.
  private val budget = PathBytes(Long.MAX_VALUE / 4, Long.MAX_VALUE / 4, KotlinLogging.logger {})

  // ProxyPathManager.addValidatedPath, as a path registers.
  @Operation
  fun register(
    @Param(name = "path") path: Int,
  ) = METRICS.pathRegistered(paths[path], "", budget)

  // ProxyHttpRoutes, as a scrape of the path finishes.
  @Operation
  fun scrapeFinished(
    @Param(name = "path") path: Int,
  ) {
    METRICS.observeLatency(paths[path], "success", 0.1)
    METRICS.observeResponseBytes(paths[path], "gzip", 100.0)
  }

  // ProxyPathManager, as the path's last registration goes away.
  @Operation
  fun remove(
    @Param(name = "path") path: Int,
  ) = METRICS.removePathSeries(paths[path])

  @Validate
  fun validate() {
    paths.forEach { METRICS.removePathSeries(it) }
    val left = seriesFor(METRICS.scrapeRequestLatency) + seriesFor(METRICS.scrapeResponseBytes)
    check(left.isEmpty()) { "Series left for removed paths: $left" }
    // Every series a path recorded counted against its budget, and its removal gave each back.
    check(budget.held == 0L) { "Path budget left holding ${budget.held} bytes" }
  }

  // The label sets of this run's paths that histogram still holds.
  private fun seriesFor(histogram: Histogram): Set<String> =
    histogram.collect().dataPoints
      .filter { it.labels.get("path") in paths }
      .map { it.labels.toString() }
      .toSet()

  companion object {
    private const val PATH_COUNT = 3
    private val RUN_IDS = AtomicInteger()

    // One ProxyMetrics for every run, so a run doesn't build a Proxy of its own. The proxy metrics are shared by every
    // proxy in the JVM, so the spec closes it once every run is done, leaving the default registry as it found it.
    private val metricsHolder =
      lazy {
        Proxy(
          options = ProxyOptions(listOf()),
          inProcessServerName = "proxy-metrics-lincheck",
          testMode = true,
        ).metrics
      }
    private val METRICS: ProxyMetrics by metricsHolder

    fun closeMetrics() {
      if (metricsHolder.isInitialized()) METRICS.close()
    }
  }
}

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

import io.prometheus.common.Utils.causeChain
import io.prometheus.common.summary
import io.prometheus.load.support.LoadHttp.Companion.OK
import org.HdrHistogram.ConcurrentHistogram
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.LongAdder

/**
 * What one load step saw, recorded from many coroutines at once: each scrape's latency, measured from when it was due
 * rather than when it was sent, so a stalled driver or proxy shows as latency instead of hiding as fewer requests
 * (coordinated omission); how late the driver sent each one (its lag); every status and exception; the 200s whose body
 * lacked their path's sentinel line; and the scrapes the driver couldn't send for its own in-flight cap (shed).
 */
class StepStats {
  private val latency = ConcurrentHistogram(SIGNIFICANT_DIGITS)
  private val lag = ConcurrentHistogram(SIGNIFICANT_DIGITS)
  private val ok = LongAdder()
  private val statuses = ConcurrentHashMap<Int, LongAdder>()
  private val errors = ConcurrentHashMap<String, LongAdder>()
  private val errorMessages = ConcurrentHashMap<String, String>()
  private val sentinelMisses = LongAdder()
  private val shed = LongAdder()
  private val bytes = LongAdder()
  private val wireBytes = LongAdder()

  /**
   * A response: a 200 whose body has its path's sentinel counts as ok, a 200 without one as a sentinel miss. Its body
   * is [bodyBytes] long, and came as [wireBytes], fewer when the proxy gzipped it.
   */
  fun response(
    status: Int,
    latencyNanos: Long,
    sentinelFound: Boolean,
    bodyBytes: Int,
    wireBytes: Int = bodyBytes,
  ) {
    latency.recordValue(micros(latencyNanos))
    bytes.add(bodyBytes.toLong())
    this.wireBytes.add(wireBytes.toLong())
    when {
      status == OK && sentinelFound -> ok.increment()
      status == OK -> sentinelMisses.increment()
      else -> statuses.computeIfAbsent(status) { LongAdder() }.increment()
    }
  }

  /** A scrape that ended in an exception: a refused or reset connection, a client timeout. */
  fun error(
    e: Throwable,
    latencyNanos: Long,
  ) {
    latency.recordValue(micros(latencyNanos))
    val name = e::class.simpleName ?: "Throwable"
    errors.computeIfAbsent(name) { LongAdder() }.increment()
    errorMessages.computeIfAbsent(name) { describe(e) }
  }

  /** How long after it was due the driver sent a scrape. */
  fun lag(nanos: Long) = lag.recordValue(micros(nanos))

  /** A scrape the driver didn't send, at its own in-flight cap. */
  fun shed() = shed.increment()

  /** The step's numbers, for the [offeredRate] it was driven at over [seconds]. */
  fun result(
    scenario: String,
    label: String,
    agents: Int,
    paths: Int,
    offeredRate: Double,
    seconds: Double,
  ): StepResult =
    StepResult(
      scenario = scenario,
      label = label,
      agents = agents,
      paths = paths,
      offeredRate = offeredRate,
      seconds = seconds,
      ok = ok.sum(),
      statuses = statuses.mapValues { it.value.sum() }.toSortedMap(),
      errors = errors.mapValues { it.value.sum() }.toSortedMap(),
      errorMessages = errorMessages.toSortedMap(),
      sentinelMisses = sentinelMisses.sum(),
      shed = shed.sum(),
      bytes = bytes.sum(),
      wireBytes = wireBytes.sum(),
      p50Ms = percentileMs(latency, P50),
      p90Ms = percentileMs(latency, P90),
      p99Ms = percentileMs(latency, P99),
      p999Ms = percentileMs(latency, P999),
      maxMs = if (latency.totalCount == 0L) 0.0 else latency.maxValue / MICROS_PER_MS,
      lagP99Ms = percentileMs(lag, P99),
    )

  companion object {
    private const val MESSAGE_LENGTH = 80
    private const val MAX_CAUSES = 8

    /**
     * What the first [e] of its class said: the first message along its causes, which the JDK's HTTP client often
     * leaves off the exception it throws, named by the cause's class when that isn't [e]'s, and cut short.
     */
    fun describe(e: Throwable): String {
      val said = e.causeChain().take(MAX_CAUSES).firstOrNull { !it.message.isNullOrBlank() }
      val text =
        when {
          said == null -> ""
          said::class == e::class -> said.message.orEmpty()
          else -> said.summary { it }
        }
      return text.replace(Regex("\\s+"), " ").take(MESSAGE_LENGTH)
    }

    private const val SIGNIFICANT_DIGITS = 3
    private const val NANOS_PER_MICRO = 1_000L
    private const val MICROS_PER_MS = 1_000.0
    private const val P50 = 50.0
    private const val P90 = 90.0
    private const val P99 = 99.0
    private const val P999 = 99.9

    private fun micros(nanos: Long) = (nanos / NANOS_PER_MICRO).coerceAtLeast(0)

    private fun percentileMs(
      histogram: ConcurrentHistogram,
      percentile: Double,
    ) = if (histogram.totalCount == 0L) 0.0 else histogram.getValueAtPercentile(percentile) / MICROS_PER_MS
  }
}

/** A process's average CPU use over a step, in cores: 1.0 is one core busy throughout. */
data class ProcessCpu(
  val process: String,
  val cores: Double,
) {
  companion object {
    /** The machine's busy cores the run's own processes don't account for: an IDE, another build. */
    const val OTHER = "other"
  }
}

/** One step's numbers, as the report and the SLO gates read them. */
data class StepResult(
  val scenario: String,
  val label: String,
  val agents: Int,
  val paths: Int,
  val offeredRate: Double,
  val seconds: Double,
  val ok: Long,
  val statuses: Map<Int, Long>,
  val errors: Map<String, Long>,
  // The first of each class's messages, by its class's name, as [StepStats.describe] tells it.
  val errorMessages: Map<String, String> = mapOf(),
  val sentinelMisses: Long,
  val shed: Long,
  // The bodies' bytes, and those they came as, gzipped but for the small ones.
  val bytes: Long,
  val wireBytes: Long,
  val p50Ms: Double,
  val p90Ms: Double,
  val p99Ms: Double,
  val p999Ms: Double,
  val maxMs: Double,
  val lagP99Ms: Double,
  val cpu: List<ProcessCpu> = emptyList(),
  val proxyHeapAfterGcBytes: Long? = null,
  val proxyThreads: Int? = null,
  // The time the driver's own collectors stopped it during the step, which a driver that fell behind may owe to.
  val driverGcPauseSeconds: Double? = null,
  val registrationSeconds: Double? = null,
) {
  /** Every scrape the driver sent and saw end, whatever the outcome. */
  val sent: Long get() = ok + sentinelMisses + statuses.values.sum() + errors.values.sum()

  /** The share of the scrapes sent that came back 200 with their path's body. */
  val successRate: Double get() = if (sent == 0L) 0.0 else ok.toDouble() / sent

  /** Good scrapes per second. */
  val achievedRate: Double get() = if (seconds <= 0.0) 0.0 else ok / seconds
}

package io.prometheus.common.dashboard

import io.ktor.http.HttpStatusCode
import io.prometheus.common.KeyedThrottle
import io.prometheus.common.dashboard.ScrapeNowResult.Refused
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The limits a dashboard's scrape-now runs within, the proxy's (`ScrapeNow`) and the agent's (`AgentScrapeNow`) alike,
 * so clicks can't crowd out the scrapes Prometheus makes: at most [MAX_CONCURRENT] at once in each group, and each path
 * at most once every [COOLDOWN]. The proxy's and the agent's own buttons are one group each; the proxy's relayed agent
 * pages (`RelayPages`) count each agent's on their own, so one agent's never refuse another's.
 *
 * @param timeSource where the cooldowns' time comes from; injectable so tests move time instead of sleeping
 */
internal class ScrapeNowLimits(
  timeSource: TimeSource = TimeSource.Monotonic,
) {
  // How many scrapes each group has running: a group is kept only while it has one, so a group that's done, a relayed
  // agent's that has gone among them, leaves nothing behind.
  private val running = HashMap<String, Int>()

  // Which paths may be scraped from the dashboard now: each at most once every COOLDOWN. It remembers the
  // MAX_REMEMBERED_PATHS paths asked about most recently; one asked about less recently is long past its cooldown.
  private val cooldowns = KeyedThrottle<String>(COOLDOWN, MAX_REMEMBERED_PATHS, timeSource)

  /**
   * Runs [scrape] of the path keyed [key], shown as [shown], unless [MAX_CONCURRENT] scrapes of its [group] are running
   * or the path was scraped less than [COOLDOWN] ago, which it is refused for instead.
   */
  suspend fun within(
    key: String,
    shown: String,
    group: String = "",
    scrape: suspend () -> ScrapeNowResult,
  ): ScrapeNowResult {
    if (!claim(group))
      return Refused(HttpStatusCode.TooManyRequests, "$MAX_CONCURRENT dashboard scrapes are running")
    return try {
      if (cooldowns.tryAcquire(key))
        scrape()
      else
        Refused(HttpStatusCode.TooManyRequests, "/$shown was scraped from the dashboard less than $COOLDOWN ago")
    } finally {
      release(group)
    }
  }

  /**
   * Gives back the path's cooldown that [within] took for the scrape it runs of [key], for a scrape that was never
   * sent, as a relayed agent's whose relay went down meanwhile, so a retry isn't refused for a scrape that didn't
   * happen. Only that scrape may give it back: no other holds the path's cooldown while it runs.
   */
  fun giveBack(key: String) = cooldowns.forget(key)

  /** How many groups have a scrape running. */
  val runningGroups: Int get() = synchronized(running) { running.size }

  // Takes one of [group]'s places, if it has one free.
  private fun claim(group: String): Boolean =
    synchronized(running) {
      val count = running[group] ?: 0
      (count < MAX_CONCURRENT).also { if (it) running[group] = count + 1 }
    }

  private fun release(group: String) {
    synchronized(running) {
      val count = running.getValue(group) - 1
      if (count == 0) running.remove(group) else running[group] = count
    }
  }

  companion object {
    const val MAX_CONCURRENT = 4
    val COOLDOWN = 5.seconds

    private const val MAX_REMEMBERED_PATHS = 1000
  }
}

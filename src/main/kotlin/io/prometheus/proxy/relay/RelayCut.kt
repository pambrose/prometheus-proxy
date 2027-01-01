package io.prometheus.proxy.relay

import com.google.common.math.LongMath
import io.prometheus.common.AgentValues
import io.prometheus.common.ConfigVals
import io.prometheus.common.Utils.sanitizeUrl
import io.prometheus.common.Utils.sanitizeUrlsInText
import io.prometheus.common.dashboard.ScrapeSummary
import io.prometheus.common.shownEndpoint
import io.prometheus.common.withoutEndpointLogins
import kotlin.time.Instant

/**
 * The most characters the proxy keeps of each kind of string an agent relays: the proxy's own setting for that kind of
 * value, as it keeps the values an agent registers, but never more than [RelayLimits.TEXT], the 4,096 characters an
 * agent cuts every string it relays to. Made by [of], which reads a setting's 0 (or less), unlimited for what an agent
 * registers, as [RelayLimits.TEXT] too. A hostile agent doesn't cut its strings, and the relay's 1 MiB message limit
 * alone would let each one run to a mebibyte, a thousand of them in the activity feed alone. An honest agent loses
 * nothing to the cap, as it never sends more.
 *
 * @param field an agent's name and IDs, and every other name or word: `proxy.internal.maxAgentFieldLength`
 * @param path a path: `maxPathLength`
 * @param url a target URL: `maxTargetUrlLength`
 * @param labels a path's labels JSON, in characters: `maxLabelsSizeBytes`, more than a JSON within it can have
 */
internal class RelayFieldLimits private constructor(
  val field: Int,
  val path: Int,
  val url: Int,
  val labels: Int,
) {
  companion object {
    /** The limits of these settings, each at most [RelayLimits.TEXT], which a setting of 0 (or less) is. */
    fun of(
      field: Int,
      path: Int,
      url: Int,
      labels: Int,
    ): RelayFieldLimits = RelayFieldLimits(relayed(field), relayed(path), relayed(url), relayed(labels))

    /** The limits of the proxy's [internal] settings. */
    fun of(internal: ConfigVals.Proxy2.Internal2): RelayFieldLimits =
      of(internal.maxAgentFieldLength, internal.maxPathLength, internal.maxTargetUrlLength, internal.maxLabelsSizeBytes)

    // [setting], one of the proxy's limits, as a relayed string's: [RelayLimits.TEXT] for one above it, and for its 0,
    // unlimited, or less.
    private fun relayed(setting: Int): Int = if (setting in 1..RelayLimits.TEXT) setting else RelayLimits.TEXT
  }
}

/**
 * Cuts the strings the proxy keeps of an agent's, each kind to its limit in [limits], and shifts the agent's wall-clock
 * times by [skewMillis], the proxy's clock less the agent's, so they read in the proxy's time. A cut keeps a value
 * within its limit whole, and never ends in the middle of a surrogate pair.
 */
internal class RelayCut(
  val limits: RelayFieldLimits,
  val skewMillis: Long = 0L,
) {
  /** An agent's name or ID, or another name or word, such as an outcome, a content type, or a state. */
  fun field(value: String): String = AgentValues.truncate(value, limits.field)

  /** A path an agent's state names, as its activity feed and a Scrape now do; a path row's is [keepsPath]'s. */
  fun path(value: String): String = AgentValues.truncate(value, limits.path)

  /** A target URL, its userinfo and query values redacted again before it's cut, which could cut what hides them. */
  fun url(value: String): String = AgentValues.truncate(sanitizeUrl(value), limits.url)

  /** The address of one of the agent's proxies, a login in it masked before it's cut, as [url]'s is. */
  fun endpoint(value: String): String = field(shownEndpoint(value))

  /** Text that can quote such an address, as a failed connect's message does, masked and cut the same way. */
  fun endpointText(value: String): String = text(withoutEndpointLogins(value))

  /** A path's labels JSON. */
  fun labels(value: String): String = AgentValues.truncate(value, limits.labels)

  /** Why a scrape failed, which can quote the target's URL: that redacted again, as [url] is, before it's cut. */
  fun scrapeFailure(value: String): String = text(sanitizeUrlsInText(value))

  /** Free text: any other failure's message, an activity entry's detail, a setting's value, a filter's pattern, etc. */
  fun text(value: String): String = AgentValues.truncate(value, RelayLimits.TEXT)

  /** A Scrape now's excerpt, as long as the panel shows one ([ScrapeSummary.MAX_EXCERPT_CHARS]). */
  fun excerpt(value: String): String = AgentValues.truncate(value, ScrapeSummary.MAX_EXCERPT_CHARS)

  /** Whether the proxy keeps a row of [path]: not empty, within its limit, and with no character a path can't have. */
  fun keepsPath(path: String): Boolean =
    path.isNotEmpty() && path.length <= limits.path && AgentValues.pathCharacterProblem(path) == null

  /** The agent's [epochMillis] in the proxy's time, clamped to the end a sum that would wrap around overflowed. */
  fun instant(epochMillis: Long): Instant =
    Instant.fromEpochMilliseconds(LongMath.saturatedAdd(epochMillis, skewMillis))

  /** This cut with the clock skew [millis]. */
  fun withSkew(millis: Long): RelayCut = RelayCut(limits, millis)
}

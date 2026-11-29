/*
 * Copyright © 2026 Paul Ambrose
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.prometheus.proxy.relay

import io.prometheus.common.AgentValues
import io.prometheus.common.ConfigVals
import io.prometheus.common.Utils.sanitizeUrl
import io.prometheus.common.dashboard.ScrapeSummary
import kotlin.time.Instant

/**
 * The most characters the proxy keeps of each kind of string an agent relays, each the proxy's own setting for that
 * kind of value, as it keeps the values an agent registers. Made by [of], which reads a setting's 0, unlimited, as
 * [Int.MAX_VALUE]: the agent's own cut, at [RelayLimits.TEXT] characters, and the relay's 1 MiB message limit still
 * bound every string.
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
    /** The limits of these settings, each 0 (unlimited) as [Int.MAX_VALUE]. */
    fun of(
      field: Int,
      path: Int,
      url: Int,
      labels: Int,
    ): RelayFieldLimits =
      RelayFieldLimits(unlimitedAtZero(field), unlimitedAtZero(path), unlimitedAtZero(url), unlimitedAtZero(labels))

    /** The limits of the proxy's [internal] settings. */
    fun of(internal: ConfigVals.Proxy2.Internal2): RelayFieldLimits =
      of(internal.maxAgentFieldLength, internal.maxPathLength, internal.maxTargetUrlLength, internal.maxLabelsSizeBytes)
  }
}

/** [limit], one of the proxy's settings, or [Int.MAX_VALUE] for its 0, unlimited, or less. */
internal fun unlimitedAtZero(limit: Int): Int = if (limit <= 0) Int.MAX_VALUE else limit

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

  /** A path's labels JSON. */
  fun labels(value: String): String = AgentValues.truncate(value, limits.labels)

  /** Free text: a failure's message, an activity entry's detail, a setting's value, a filter's pattern, or the like. */
  fun text(value: String): String = AgentValues.truncate(value, RelayLimits.TEXT)

  /** A Scrape now's excerpt, as long as the panel shows one ([ScrapeSummary.MAX_EXCERPT_CHARS]). */
  fun excerpt(value: String): String = AgentValues.truncate(value, ScrapeSummary.MAX_EXCERPT_CHARS)

  /** Whether the proxy keeps a row of [path]: not empty, within its limit, and with no character a path can't have. */
  fun keepsPath(path: String): Boolean =
    path.isNotEmpty() && path.length <= limits.path && AgentValues.pathCharacterProblem(path) == null

  /** The agent's [epochMillis] in the proxy's time. */
  fun instant(epochMillis: Long): Instant {
    val shifted = epochMillis + skewMillis
    // A sum that wrapped around is clamped to the end it overflowed.
    val safe = if (((epochMillis xor shifted) and (skewMillis xor shifted)) < 0L) {
      if (skewMillis < 0L) Long.MIN_VALUE else Long.MAX_VALUE
    } else {
      shifted
    }
    return Instant.fromEpochMilliseconds(safe)
  }

  /** This cut with the clock skew [millis]. */
  fun withSkew(millis: Long): RelayCut = RelayCut(limits, millis)
}

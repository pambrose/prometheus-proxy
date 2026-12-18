package io.prometheus.proxy

import io.github.oshai.kotlinlogging.KLogger
import io.prometheus.Proxy
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.KeyedThrottles
import io.prometheus.common.warnThrottled

/**
 * Says, as a path registers, what of its registration won't be served as sent: the labels service discovery leaves out,
 * which each service-discovery request no longer repeats (November #15), and the metadata the path manager cut. Each
 * kind is logged at WARN once a minute for the agent and path, the repeats at DEBUG: an agent can call registerPath
 * again and again for a path it serves, and each call warned again, as registerAgent's calls did (December 16 review,
 * #9). A registration that changes the labels is warned of at WARN once its minute is over.
 *
 * Thread-safe: each throttle takes only its own monitor.
 *
 * @param proxy where the limits the metadata was cut to are read
 * @param logger the path manager's, which the warnings go to
 */
internal class RegistrationWarnings(
  private val proxy: Proxy,
  private val logger: KLogger,
) {
  // A throttle for each kind, so a flood of one can't use up the lines another's get.
  private val throttles = KeyedThrottles(Kind::class)

  // The kinds of warning, each by the agent and path ("agentId/path").
  private enum class Kind {
    /** Labels service discovery leaves out as reserved. */
    RESERVED_LABELS,

    /** The first problem service discovery has with the labels. */
    LABEL_PROBLEM,

    /** Metadata the path manager cut. */
    CUT_FIELDS,
  }

  /**
   * Warns of what [agentContext]'s registration of [path] won't serve as sent: its [labels]' reserved keys and the
   * first problem service discovery has with them, and the metadata fields [cut] names, with their sizes.
   */
  fun warn(
    path: String,
    agentContext: AgentContext,
    labels: Proxy.PathLabels,
    cut: List<String>,
  ) {
    val key = "${agentContext.agentId}/$path"
    if (labels.reserved.isNotEmpty())
      logger.warnThrottled(throttles, Kind.RESERVED_LABELS, key) {
        val reserved = labels.reserved.joinToString(prefix = "[", postfix = "]") { shownValue(it) }
        "Agent labels $reserved for path /$path are reserved and won't appear in service discovery"
      }
    // Left out of service discovery rather than refused: labels matter only there, and the path still serves scrapes.
    labels.problem?.also { problem ->
      logger.warnThrottled(throttles, Kind.LABEL_PROBLEM, key) {
        "Agent labels for path /$path won't all appear in service discovery: $problem"
      }
    }
    if (cut.isNotEmpty())
      logger.warnThrottled(throttles, Kind.CUT_FIELDS, key) {
        "Agent ${agentContext.agentId} registered path /$path with ${cut.joinToString()}, over " +
          "proxy.internal.maxTargetUrlLength (${proxy.maxTargetUrlLength}) or maxAgentFieldLength " +
          "(${proxy.maxAgentFieldLength}); keeping the start of each"
      }
  }
}

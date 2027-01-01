package io.prometheus.proxy

import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.Level
import io.prometheus.Proxy
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.KeyedThrottles
import io.prometheus.common.warnThrottled
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * Says, as a path registers, what of its registration won't be served as sent: the labels service discovery leaves out,
 * which each service-discovery request no longer repeats (November #15), and the metadata the path manager cut. Each
 * kind is logged at WARN once a minute for the agent and path, the repeats at DEBUG: an agent can call registerPath
 * again and again for a path it serves, and each call warned again, as registerAgent's calls did (December 16 review,
 * #9). A registration that changes the labels is warned of at WARN once its minute is over.
 *
 * Says too which paths agents add and remove, and why an unregistration was refused, which an agent can repeat as well.
 *
 * Thread-safe: each throttle, and the count of each path's changes, takes only a lock of its own.
 *
 * @param proxy where the limits the metadata was cut to are read
 * @param logger the path manager's, which the warnings go to
 */
internal class RegistrationWarnings(
  private val proxy: Proxy,
  private val logger: KLogger,
) {
  private val throttles = KeyedThrottles(Kind::class)

  // How many times each agent has had each path added or removed, by the agent and path, from the first until a minute
  // later. An edit of a config or a discovery file changes a path a few times, and a fleet that connects at once adds
  // many, each once, and every one of those is logged at INFO: only an agent that goes on adding and removing one path
  // has the rest logged at DEBUG.
  private val changes: Cache<String, AtomicInteger> =
    CacheBuilder.newBuilder().maximumSize(MAX_CHANGED_PATHS).expireAfterWrite(Duration.ofMinutes(1)).build()

  // The kinds of line, each with what its key is.
  private enum class Kind {
    /** Labels service discovery leaves out as reserved, by the agent and path ("agentId/path"). */
    RESERVED_LABELS,

    /** The first problem service discovery has with the labels, by the agent and path. */
    LABEL_PROBLEM,

    /** Metadata the path manager cut, by the agent and path. */
    CUT_FIELDS,

    /** An unregistration of a path the agent doesn't serve, by agentId: it can name any path. */
    REFUSED_UNREGISTER,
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
      logger.warnThrottled(throttles[Kind.RESERVED_LABELS], key) {
        val reserved = labels.reserved.joinToString(prefix = "[", postfix = "]") { shownValue(it) }
        "Agent labels $reserved for path /$path are reserved and won't appear in service discovery"
      }
    // Left out of service discovery rather than refused: labels matter only there, and the path still serves scrapes.
    labels.problem?.also { problem ->
      logger.warnThrottled(throttles[Kind.LABEL_PROBLEM], key) {
        "Agent labels for path /$path won't all appear in service discovery: $problem"
      }
    }
    if (cut.isNotEmpty())
      logger.warnThrottled(throttles[Kind.CUT_FIELDS], key) {
        "Agent ${agentContext.agentId} registered path /$path with ${cut.joinToString()}, over " +
          "proxy.internal.maxTargetUrlLength (${proxy.maxTargetUrlLength}) or maxAgentFieldLength " +
          "(${proxy.maxAgentFieldLength}); keeping the start of each"
      }
  }

  /**
   * Logs [line], which says that [agentId]'s [path] was added or removed: at INFO, and, once the path has changed
   * [MAX_CHANGES] times within a minute, at DEBUG until the minute is over. The last line at INFO says so, since it may
   * no longer be how things stand.
   */
  fun pathChanged(
    agentId: String,
    path: String,
    line: String,
  ) {
    val count = changes.get("$agentId/$path") { AtomicInteger() }.incrementAndGet()
    when {
      count < MAX_CHANGES -> logger.info { line }
      count == MAX_CHANGES -> logger.info { "$line (change $count of it within a minute: the rest go to DEBUG)" }
      else -> logger.debug { line }
    }
  }

  /**
   * Logs [message], why [agentId] can't unregister a path it doesn't serve: at INFO, since the agent's view of its
   * paths is stale, as after another agent took one.
   */
  fun refusedUnregister(
    agentId: String,
    message: String,
  ): Unit = logger.warnThrottled(throttles[Kind.REFUSED_UNREGISTER], agentId, Level.INFO) { message }

  companion object {
    // How many changes of an agent's path within a minute are logged at INFO: ten times added and removed
    private const val MAX_CHANGES = 20

    // How many paths' changes are counted; the next change of one it has dropped counts as its first.
    private const val MAX_CHANGED_PATHS = 1_000L
  }
}

package io.prometheus.agent.discovery

import io.prometheus.common.AgentValues.pathProblem
import io.prometheus.common.AgentValues.shownTargetUrl
import io.prometheus.common.AgentValues.shownValue

/**
 * A single target path discovered from a dynamic source, mirroring the shape of a static
 * `agent.pathConfigs` entry.
 */
internal data class DiscoveredPath(
  val name: String,
  val path: String,
  val url: String,
  val labels: String,
) {
  // The entry as the agent's log and debug page show it: its discovery file's writer chose the path and the url, so
  // each is escaped and cut, and the url redacted, as a line break in either forged lines (December 16 #28).
  val shown: String get() = "path='${shownValue(path)}', url='${shownTargetUrl(url)}'"

  // An entry missing either could never register -- AgentPathManager.contextOf requires both -- so a source
  // drops it rather than letting it fail on every reconcile.
  // A path of just "/" normalizes to "", so it is as unusable as a blank one. One the proxy refuses
  // (AgentValues.pathProblem) is unusable too: "//foo", more than one segment, dropped to "/foo" here and to "foo" when
  // registered, was registered on every reconcile, and took a static "foo" over (November 26 #11), and one with
  // whitespace or an invisible formatting character was sent on every reconcile to be refused.
  val usable: Boolean
    get() = path.removePrefix("/").let { it.isNotBlank() && pathProblem(it) == null } && url.isNotBlank()
}

/**
 * A source of dynamically discovered target paths for the agent to reconcile against.
 *
 * The MVP implementation is [FileDiscoverySource]; a Kubernetes or Docker source would implement
 * this same interface without any other change.
 *
 * @see io.prometheus.agent.discovery.PathDiscoveryService
 */
internal fun interface PathDiscoverySource {
  /**
   * Returns the current desired set of discovered paths.
   *
   * A valid source with no entries returns an empty list (which the reconciler treats as "remove all
   * discovered paths"). A read or parse **failure** must **throw** rather than return empty, so the
   * caller can tell failure apart from emptiness and preserve the last-known-good set.
   *
   * It may block: [PathDiscoveryService] gives each call a thread of its own, and makes one at a time.
   */
  fun read(): List<DiscoveredPath>
}

/**
 * A [PathDiscoverySource] that reports the entries its last [PathDiscoverySource.read] dropped as unusable, for the
 * agent's debug page and its dashboard.
 *
 * Separate from [PathDiscoverySource] on purpose: that stays a single-method interface, so a source can still be a
 * lambda, and a source with nothing to report need not implement this at all.
 */
internal interface SkippedEntryReporter {
  val skippedEntries: List<DiscoveredPath>
}

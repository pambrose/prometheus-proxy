package io.prometheus.agent

import io.prometheus.grpc.PathNotice
import java.util.concurrent.ConcurrentHashMap

/**
 * Gives the proxy's notices about paths to [apply], but never one about a path while the agent is registering it: the
 * latest that came meanwhile is given once the registration is over and what came of it is recorded. A notice and the
 * proxy's answer come on different streams, so the notice can come first, and applied at once it would find the path as
 * it was before the answer. A notice waits on nothing else, so one never waits for a call to the proxy.
 */
internal class PathNoticeGate(
  private val apply: (path: String, notice: PathNotice) -> Unit,
) {
  // The paths being registered, each with the latest notice about it, or NO_NOTICE. Every notice is applied under its
  // path's entry, so two of one path are applied in turn, and a registration starts before or after one, never amid it.
  private val held = ConcurrentHashMap<String, PathNotice>()

  /** Applies [notice], about [path], or holds it until the path's registration is over. */
  fun note(
    path: String,
    notice: PathNotice,
  ) {
    held.compute(path) { _, waiting ->
      if (waiting != null)
        return@compute notice
      apply(path, notice)
      null
    }
  }

  /** Whether [path]'s notices are held back now, as [holding] does while it runs. */
  fun isHolding(path: String): Boolean = held.containsKey(path)

  /**
   * Runs [register], which registers [path] and records what came of it, then applies the latest notice about the path
   * that came meanwhile, whether or not [register] threw. Fails if the path is being registered already: the two would
   * share one held notice, and the first to end would apply it before what came of the other was recorded.
   */
  suspend fun holding(
    path: String,
    register: suspend () -> Unit,
  ) {
    check(held.putIfAbsent(path, NO_NOTICE) == null) { "Path /$path is already being registered" }
    try {
      register()
    } finally {
      held.computeIfPresent(path) { _, notice ->
        if (notice !== NO_NOTICE)
          apply(path, notice)
        null
      }
    }
  }

  companion object {
    private val NO_NOTICE: PathNotice = PathNotice.getDefaultInstance()
  }
}

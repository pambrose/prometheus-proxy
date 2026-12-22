package io.prometheus.common

import java.lang.ref.WeakReference

private const val GC_ATTEMPTS = 10
private const val GC_PAUSE_MILLIS = 50L

/**
 * How many of [refs] stay reachable once the collector has had its chances; a weakly held object everything else has
 * let go of is cleared by the first full collection.
 */
internal fun reachableAfterGc(refs: List<WeakReference<*>>): Int {
  repeat(GC_ATTEMPTS) {
    if (refs.none { it.get() != null }) return 0
    System.gc()
    Thread.sleep(GC_PAUSE_MILLIS)
  }
  return refs.count { it.get() != null }
}

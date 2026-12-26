package io.prometheus.agent

import io.prometheus.common.runCatchingNonFatal
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlin.concurrent.atomics.AtomicReference

/**
 * How many of its paths the agent asks the proxy for at once, as the Go and Rust agents do. Asking for one after
 * another, an agent with thousands took minutes to connect over a slow link. The proxy allows a connection 64 open
 * calls, its streams and heartbeats among them.
 */
internal const val MAX_ASKED_AT_ONCE = 16

/**
 * Runs [ask], which asks the proxy for a path, for each of these, [MAX_ASKED_AT_ONCE] at a time and begun in order, and
 * returns once all have ended.
 *
 * Once one fails, no more begin, and its failure is thrown when those already begun have ended. It's thrown alone:
 * failing in a scope of their own, the calls a lost connection fails together would each be logged with it, as an
 * exception it suppressed. A JVM Error is thrown at once.
 */
internal suspend fun <T> Iterable<T>.askAtOnce(ask: suspend (T) -> Unit) {
  val failure = AtomicReference<Throwable?>(null)
  coroutineScope {
    val turns = Semaphore(MAX_ASKED_AT_ONCE)
    for (path in this@askAtOnce) {
      turns.acquire()
      ensureActive()
      if (failure.load() != null)
        break
      // Undispatched, so the calls go out in order, and a path with nothing to ask costs no dispatch
      launch(start = CoroutineStart.UNDISPATCHED) {
        try {
          runCatchingNonFatal { ask(path) }.onFailure { e -> val _ = failure.compareAndSet(null, e) }
        } finally {
          turns.release()
        }
      }
    }
  }
  failure.load()?.let { throw it }
}

package io.prometheus.common

import kotlinx.coroutines.future.await
import java.util.concurrent.CompletableFuture
import kotlin.concurrent.thread

// Runs [block] on a daemon thread and suspends until it returns, so a test's Kotest timeout can fail a call that runs
// far too long. A CPU-bound loop such as a backtracking regex ignores coroutine cancellation and Thread.interrupt
// alike, so run in the test's own thread it held the test, even with blockingTest, until it finished. Awaiting here is
// a suspension point the timeout cancels; the abandoned thread keeps running, but as a daemon it doesn't hold the JVM.
internal suspend fun <T> awaitOnDaemonThread(block: () -> T): T {
  val result = CompletableFuture<T>()
  thread(isDaemon = true, name = "awaitOnDaemonThread") {
    runCatching(block).fold(result::complete, result::completeExceptionally)
  }
  return result.await()
}

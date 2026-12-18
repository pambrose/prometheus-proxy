@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.ktor.client.HttpClient
import io.mockk.mockk
import io.mockk.verify
import io.prometheus.agent.HttpClientCache.ClientKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.hours

// AgentHttpService.fetchContent releases its cached client in a finally, which runs in an already-cancelled coroutine
// when the scrape is cancelled -- by its timeout, or the connection dropping. Kept apart from HttpClientCacheTest,
// which is at detekt's size limit.
class HttpClientCacheCancellationTest : StringSpec() {
  init {
    // If the cache is busy at that moment, the release must still happen, or the client's in-use count never returns
    // to zero and nothing ever closes it. Found by HttpClientCacheLincheckTest.
    "a scrape cancelled while the cache is busy should still release its client" {
      val cache = HttpClientCache(maxCacheSize = 2, cleanupInterval = 1.hours)
      val client = mockk<HttpClient>(relaxed = true)
      val entry = cache.getOrCreateClient(ClientKey(null, null)) { client }

      // Hold the cache's lock: a second key's client factory runs under it and blocks until released.
      val lockHeld = CountDownLatch(1)
      val releaseLock = CountDownLatch(1)
      val holder =
        launch(Dispatchers.IO) {
          cache.getOrCreateClient(ClientKey("user", "pass")) {
            lockHeld.countDown()
            releaseLock.await()
            mockk(relaxed = true)
          }
        }
      lockHeld.await()

      // The scrape runs on a test dispatcher, so the test runs its finally itself, and knows when it has reached the
      // held lock. Undispatched, so the scrape is inside its try before it is cancelled.
      val dispatcher = StandardTestDispatcher()
      val scrape =
        CoroutineScope(dispatcher).launch(start = CoroutineStart.UNDISPATCHED) {
          try {
            awaitCancellation()
          } finally {
            cache.onFinishedWithClient(entry)
          }
        }
      try {
        scrape.cancel()
        // The finally runs until it waits for the held lock, as a release must: one that gives up on a cancelled wait
        // ends here, with the client still marked in use.
        dispatcher.scheduler.runCurrent()
        scrape.isCompleted.shouldBeFalse()
      } finally {
        // However the test ends, or the spec would wait for the holder for good
        releaseLock.countDown()
      }
      holder.join()
      // The lock, once free, is the release's, which then finishes.
      dispatcher.scheduler.runCurrent()
      scrape.isCompleted.shouldBeTrue()

      cache.close()
      verify(exactly = 1) { client.close() }
    }
  }
}

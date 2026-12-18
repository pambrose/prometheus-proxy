@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import ch.qos.logback.classic.Level
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.prometheus.agent.HttpClientCache.ClientKey
import io.prometheus.common.captureLogs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeMark
import kotlin.time.TimeSource

// HttpClientCache's cleanup sweeper, run on a test dispatcher, so each sweep runs when a test moves the dispatcher's
// clock, and entry ages on a test clock, so nothing here waits on real time. Kept apart from HttpClientCacheTest, which
// is at detekt's size limit.
class HttpClientCacheSweeperTest : StringSpec() {
  // A cache whose sweeper runs on [dispatcher], every SWEEP, whose entries go idle after IDLE on [clock]
  private fun sweptCache(
    dispatcher: TestDispatcher,
    clock: TimeSource = TestTimeSource(),
  ) = HttpClientCache(
    maxIdleTime = IDLE,
    cleanupInterval = SWEEP,
    timeSource = clock,
    sweeperDispatcher = dispatcher,
  )

  // Runs the sweep due after one more interval, which the sweeper's first client queued
  private fun TestDispatcher.sweep() {
    scheduler.advanceTimeBy(SWEEP)
    scheduler.runCurrent()
  }

  // A client [cache] holds, which no scrape is using
  private suspend fun cachedClient(cache: HttpClientCache): HttpClient {
    val client = mockk<HttpClient>(relaxed = true)
    cache.onFinishedWithClient(cache.getOrCreateClient(ClientKey(null, null)) { client })
    return client
  }

  init {
    // Bug #3: the sweeper caught every exception from its sweep, a cancellation included, so a close() that cancelled
    // a sweep waiting for the cache's lock logged "Error during HTTP client cache cleanup" at ERROR on every shutdown.
    // The sweep is put at the lock, held by a client factory, before close() cancels it.
    "close should cancel a sweep waiting for the cache's lock without logging an error" {
      val dispatcher = StandardTestDispatcher()
      val cache = sweptCache(dispatcher)
      val lockHeld = CountDownLatch(1)
      val releaseLock = CountDownLatch(1)
      // A client factory runs under the cache's lock; the first client starts the sweeper.
      val holder =
        launch(Dispatchers.IO) {
          cache.getOrCreateClient(ClientKey(null, null)) {
            lockHeld.countDown()
            releaseLock.await()
            mockk(relaxed = true)
          }
        }
      lockHeld.await()
      val errors =
        try {
          // The sweep's interval passes, and it waits for the lock.
          dispatcher.sweep()
          cache.isSweeperRunning shouldBe true

          captureLogs<HttpClientCache>(Level.ERROR) {
            val closing = launch(Dispatchers.IO) { cache.close() }
            // close() cancels the sweeper, then waits for the lock itself.
            eventually(5.seconds) { cache.isSweeperRunning.shouldBeFalse() }
            // The cancellation ends the sweep's wait for the lock.
            dispatcher.scheduler.runCurrent()
            releaseLock.countDown()
            joinAll(holder, closing)
          }
        } finally {
          // However the test ends, or the spec would wait for the holder for good
          releaseLock.countDown()
        }

      errors.shouldBeEmpty()
    }

    // A sweep that throws is logged and the sweeper goes on: the next sweep still evicts an expired client. Its entry's
    // clock throws while `failing`, as an expiry check would that something unforeseen broke.
    "a sweep that throws should be logged as an error, and the next sweep should still evict" {
      val failing = AtomicBoolean(false)
      val clock = TestTimeSource()
      val failingClock =
        object : TimeSource {
          override fun markNow(): TimeMark {
            val mark = clock.markNow()
            return object : TimeMark {
              override fun elapsedNow(): Duration = if (failing.load()) error("clock failed") else mark.elapsedNow()
            }
          }
        }
      val dispatcher = StandardTestDispatcher()
      val cache = sweptCache(dispatcher, failingClock)
      try {
        val client = cachedClient(cache)

        failing.store(true)
        val errors = captureLogs<HttpClientCache>(Level.ERROR) { dispatcher.sweep() }
        errors.map { it.formattedMessage } shouldBe ["Error during HTTP client cache cleanup"]
        errors.single().throwableProxy.message shouldBe "clock failed"
        cache.currentCacheSize() shouldBe 1

        failing.store(false)
        clock += IDLE * 2
        dispatcher.sweep()
        cache.currentCacheSize() shouldBe 0
        verify(exactly = 1) { client.close() }
      } finally {
        cache.close()
      }
    }

    // Finding 9: the sweeper closes what it evicts outside its runCatchingCancellable, through closeQuietly, so a
    // close that throws is logged and the sweeper goes on. Reverting that site to `it.close()` ended the sweeper,
    // whose scope's handler only logs it, and the next expired client was never evicted.
    "a client whose close throws should not end the sweeper" {
      val clock = TestTimeSource()
      val dispatcher = StandardTestDispatcher()
      val cache = sweptCache(dispatcher, clock)
      try {
        val throwing = cachedClient(cache)
        every { throwing.close() } throws RuntimeException("close boom")
        clock += IDLE * 2
        dispatcher.sweep()
        verify(exactly = 1) { throwing.close() }

        val next = cachedClient(cache)
        clock += IDLE * 2
        dispatcher.sweep()
        cache.currentCacheSize() shouldBe 0
        verify(exactly = 1) { next.close() }
      } finally {
        cache.close()
      }
    }

    // closeQuietly rethrows a JVM Error, which ends the sweeper. Its handler makes that loud: expired clients are no
    // longer evicted, which the log says, rather than the default handler printing a trace nobody reads.
    "an Error closing an evicted client should end the sweeper with an error that says so" {
      val clock = TestTimeSource()
      val dispatcher = StandardTestDispatcher()
      val cache = sweptCache(dispatcher, clock)
      try {
        val client = cachedClient(cache)
        every { client.close() } throws NotImplementedError("close not done")
        clock += IDLE * 2

        val errors = captureLogs<HttpClientCache>(Level.ERROR) { dispatcher.sweep() }

        errors.map { it.formattedMessage } shouldBe
          ["HTTP client cache sweeper terminated: expired clients will no longer be evicted"]
        errors.single().throwableProxy.message shouldBe "close not done"
        cache.isSweeperRunning.shouldBeFalse()
      } finally {
        cache.close()
      }
    }
  }

  private companion object {
    // How often the sweeper sweeps, and how long an entry may sit idle, both on the tests' clocks
    val SWEEP = 1.minutes
    val IDLE = 10.minutes
  }
}

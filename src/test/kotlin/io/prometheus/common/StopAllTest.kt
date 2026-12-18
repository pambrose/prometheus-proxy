@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import com.google.common.util.concurrent.AbstractIdleService
import com.google.common.util.concurrent.Service
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.prometheus.harness.support.TestUtils.stopAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * The harness's teardown, `TestUtils.stopAll`, which every harness spec stops its proxy and agents with: each service
 * is stopped whatever another's stop does, and whether or not its caller was cancelled, so no spec leaves a service
 * holding its ports for the next. A stop that throws once cancelled the others, and a child's exception handler that
 * never ran made its failures look logged (December 16 review, #76). The services are plain Guava services, so no port
 * is bound.
 */
class StopAllTest : StringSpec() {
  // A service that starts at once and runs [stop] as its shutDown(), on a thread Guava starts for it.
  private class TestService(
    private val stop: () -> Unit,
  ) : AbstractIdleService() {
    override fun startUp() = Unit

    override fun shutDown() = stop()
  }

  private fun running(stop: () -> Unit = {}) = TestService(stop).apply { startAsync().awaitRunning() }

  init {
    "stopAll should stop every service when one's stop fails, and throw that failure" {
      val failure = IllegalStateException("stop failed")
      val failing = running { throw failure }
      val others = List(3) { running() }

      val thrown = runCatching { stopAll(failing, *others.toTypedArray()) }.exceptionOrNull()

      assertSoftly {
        // Guava's own exception, saying the service failed, whose cause is what its shutDown() threw.
        thrown?.cause shouldBeSameInstanceAs failure
        failing.state() shouldBe Service.State.FAILED
        others.map { it.state() } shouldBe List(3) { Service.State.TERMINATED }
      }
    }

    // The services are stopped at once, so the order their stops fail in is a race; the failure thrown is the first
    // service's, whatever the race, with the others' suppressed in it.
    "stopAll should throw the first service's failure, with the others' suppressed, whichever fails first" {
      val first = IllegalStateException("first stop failed")
      val second = IllegalStateException("second stop failed")
      val failsLate =
        running {
          Thread.sleep(200)
          throw first
        }
      val failsEarly = running { throw second }

      val thrown = runCatching { stopAll(failsLate, failsEarly) }.exceptionOrNull()
      val suppressedCauses = thrown?.suppressed.orEmpty().map { it.cause }

      assertSoftly {
        thrown?.cause shouldBeSameInstanceAs first
        suppressedCauses shouldBe [second]
      }
    }

    // A teardown in a finally runs in a coroutine a timeout may have cancelled, and must still stop what it was given.
    "stopAll should stop the services when the coroutine calling it was cancelled" {
      val services = List(2) { running() }

      coroutineScope {
        launch {
          cancel()
          stopAll(*services.toTypedArray())
        }
      }

      services.map { it.state() } shouldBe List(2) { Service.State.TERMINATED }
    }

    // A service a test stopped, or that failed in the test, isn't stopped again, which for a failed one would throw its
    // failure again from the teardown, in place of the test's.
    "stopAll should skip a service that already stopped or failed" {
      val stopped = running().apply { stopAsync().awaitTerminated() }
      val failed = running { error("stop failed") }.apply { stopAsync() }
      runCatching { failed.awaitTerminated() }

      val thrown = runCatching { stopAll(stopped, failed) }.exceptionOrNull()

      assertSoftly {
        thrown.shouldBeNull()
        stopped.state() shouldBe Service.State.TERMINATED
        failed.state() shouldBe Service.State.FAILED
      }
    }
  }
}

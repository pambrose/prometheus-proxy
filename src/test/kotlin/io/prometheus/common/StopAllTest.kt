@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import com.google.common.util.concurrent.AbstractIdleService
import com.google.common.util.concurrent.Service
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.prometheus.harness.support.TestUtils.stopAll
import io.prometheus.harness.support.TestUtils.withTeardown
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * The harness's teardown, `TestUtils.stopAll`, which every harness spec stops its proxy and agents with: each service
 * is stopped whatever another's stop does, and whether or not its caller was cancelled, so no spec leaves a service
 * holding its ports for the next. A stop that throws once cancelled the others, and a child's exception handler that
 * never ran made its failures look logged (December 16 review, #76). And `TestUtils.withTeardown`, which the harness
 * specs run their teardowns with, so a stop that fails doesn't hide the failure that ended the test, as one thrown from
 * a `finally` did. The services are plain Guava services, so no port is bound.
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

    // A caller a timeout cancelled gets what went wrong in the stop, not only its cancellation, which a wait that
    // changed the dispatcher threw on its way out in place of the failures it had collected.
    "stopAll should throw a stop's failure to a caller that was cancelled" {
      val failure = IllegalStateException("stop failed")
      val failing = running { throw failure }
      var thrown: Throwable? = null

      coroutineScope {
        launch {
          cancel()
          thrown = runCatching { stopAll(failing) }.exceptionOrNull()
        }
      }

      assertSoftly {
        thrown?.cause shouldBeSameInstanceAs failure
        failing.state() shouldBe Service.State.FAILED
      }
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

    "withTeardown should run the teardown after the block, and return the block's value" {
      val steps: MutableList<String> = []

      val value =
        withTeardown({ steps += "teardown" }) {
          steps += "block"
          42
        }

      value shouldBe 42
      steps shouldBe ["block", "teardown"]
    }

    // As a finally would: with nothing else failing, a stop that fails fails the test.
    "withTeardown should throw the teardown's failure after a block that succeeded" {
      val failure = IllegalStateException("stop failed")

      val thrown = runCatching { withTeardown({ throw failure }) { } }.exceptionOrNull()

      thrown shouldBeSameInstanceAs failure
    }

    // Where a finally would throw the teardown's failure and lose the block's, which says why the test failed.
    "withTeardown should throw the block's failure, with the teardown's suppressed in it" {
      val blockFailure = AssertionError("the test's assertion")
      val teardownFailure = IllegalStateException("stop failed")

      val thrown = runCatching { withTeardown({ throw teardownFailure }) { throw blockFailure } }.exceptionOrNull()

      assertSoftly {
        thrown shouldBeSameInstanceAs blockFailure
        thrown?.suppressed.orEmpty().toList() shouldBe [teardownFailure]
      }
    }

    // A teardown can throw the block's own failure, as a cancelled coroutine's next suspension throws its cancellation,
    // which Throwable's own addSuppressed won't suppress in itself, throwing an IllegalArgumentException in its place.
    "withTeardown should throw the block's failure when the teardown throws that same failure" {
      val failure = IllegalStateException("the test's failure")

      val thrown = runCatching { withTeardown({ throw failure }) { throw failure } }.exceptionOrNull()

      assertSoftly {
        thrown shouldBeSameInstanceAs failure
        thrown?.suppressed.orEmpty().toList().shouldBeEmpty()
      }
    }

    // As a finally would: the block of a test or helper can return from the function around it.
    "withTeardown should run the teardown when the block returns from the function around it" {
      var tornDown = false

      fun firstEven(values: List<Int>): Int? {
        withTeardown({ tornDown = true }) {
          values.forEach { if (it % 2 == 0) return it }
        }
        return null
      }

      firstEven([1, 2, 3]) shouldBe 2
      tornDown.shouldBeTrue()
    }
  }
}

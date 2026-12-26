@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.grpc.StatusException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// AgentGrpcServiceTest checks each stream the agent reads. All in virtual time.
class QuietStreamsTest : StringSpec() {
  init {
    // An agent whose scrapes are behind takes its time over a request.
    "the time a collector takes over a message should not count as the stream's quiet" {
      runTest {
        val read = mutableListOf<Int>()
        val stream =
          flow {
            emit(1)
            delay(89.seconds)
            emit(2)
            awaitCancellation()
          }

        shouldThrow<StatusException> {
          stream.failingOnceQuiet(30.seconds).collect {
            delay(5.minutes)
            read += it
          }
        }

        read shouldBe [1, 2]
        currentTime shouldBe (5.minutes + 5.minutes + 90.seconds).inWholeMilliseconds
      }
    }

    "a stream should end, or fail, as it would alone" {
      runTest {
        flowOf(1, 2).failingOnceQuiet(30.seconds).toList() shouldBe [1, 2]

        val failing = flow<Int> { throw IOException("gone") }
        shouldThrow<IOException> { failing.failingOnceQuiet(30.seconds).toList() }.message shouldBe "gone"
      }
    }

    // The proxy's notice that another agent took a path can be the last a connection brings. An agent that lost it took
    // the path back as it reconnected.
    "a stream that fails should first hand over the messages it sent, whether or not the collector is busy" {
      runTest {
        for (busy in [0.seconds, 5.seconds]) {
          val read = mutableListOf<Int>()
          val failing =
            flow {
              emit(1)
              delay(1.seconds)
              emit(2)
              throw IOException("gone")
            }

          shouldThrow<IOException> {
            failing.failingOnceQuiet(30.seconds).collect {
              delay(busy)
              read += it
            }
          }.message shouldBe "gone"

          withClue("a collector busy for $busy") { read shouldBe [1, 2] }
        }
      }
    }
  }
}

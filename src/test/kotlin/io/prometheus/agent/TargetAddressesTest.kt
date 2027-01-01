@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import com.google.common.base.Ticker
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.ktor.http.HttpStatusCode
import io.mockk.every
import io.mockk.mockk
import io.prometheus.Agent
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.agentOptions
import io.prometheus.common.rawServer
import java.net.UnknownHostException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

// How long a target's address is kept beside the JVM, which AgentLauncherTest covers, on a Docker network and off one.
// Each lookup of a name gives an address of its own here, so the address a call returns says which lookup found it.
class TargetAddressesTest : StringSpec() {
  private class Lookups {
    private var now = 0L
    private var lookups = 0
    val addresses =
      TargetAddresses(
        object : Ticker() {
          override fun read() = now
        },
      ) { ["10.0.0.${++lookups}"] }

    fun after(time: Duration) = apply { now += time.inWholeNanoseconds }

    fun of(host: String) = addresses.of(host).single()
  }

  init {
    "the JVM should be asked for every name's address each time, as it keeps them itself" {
      Lookups().run { List(2) { of(OUTSIDE) } + List(2) { of(CONTAINER) } } shouldBe
        ["10.0.0.1", "10.0.0.2", "10.0.0.3", "10.0.0.4"]
    }

    "where the JVM forgets an address soon, a name with a dot should keep its own for 30 seconds" {
      Lookups().run {
        addresses.keepsDotted = true

        of(OUTSIDE) shouldBe "10.0.0.1"
        after(29.seconds).of(OUTSIDE) shouldBe "10.0.0.1"
        // Counted from the lookup, not from the last scrape, or a target scraped often would never be followed
        after(1.seconds).of(OUTSIDE) shouldBe "10.0.0.2"
        of("other.example.com") shouldBe "10.0.0.3"
        of(OUTSIDE) shouldBe "10.0.0.2"
      }
    }

    "where the JVM forgets an address soon, a name without a dot, as a container's, should be asked for each time" {
      Lookups().run {
        addresses.keepsDotted = true

        List(2) { of(CONTAINER) } shouldBe ["10.0.0.1", "10.0.0.2"]
      }
    }

    "a lookup that fails should leave nothing kept" {
      var isUp = false
      val addresses = TargetAddresses { if (isUp) [LOOPBACK_HOST] else throw UnknownHostException(it) }
      addresses.keepsDotted = true

      shouldThrow<UnknownHostException> { addresses.of(OUTSIDE) }.message shouldBe OUTSIDE
      isUp = true
      addresses.of(OUTSIDE) shouldBe [LOOPBACK_HOST]
    }

    "the JVM's lookup should find a name's addresses" {
      TargetAddresses.lookUp("localhost") shouldContain LOOPBACK_HOST
    }

    // With a DNS server slower than every scrape's timeout, only an address a scrape before it waited for serves one
    "an address found too late for its scrape should serve a later one" {
      val agent =
        mockk<Agent>(relaxed = true) {
          every { options } returns agentOptions([], exitOnMissingConfig = false)
        }
      val service =
        AgentHttpService(agent) {
          sleepThroughInterrupts(SLOW_ANSWER)
          [LOOPBACK_HOST]
        }
      service.targetAddresses.keepsDotted = true
      try {
        rawServer(respond = { it.getOutputStream().write(METRICS) }) { port ->
          suspend fun scrape() =
            service.fetchForDashboard("http://$OUTSIDE:$port/metrics", filter = null, timeout = SLOW_ANSWER / 4)

          scrape().srStatusCode shouldBe HttpStatusCode.RequestTimeout.value
          eventually(20.seconds) { scrape().srStatusCode shouldBe HttpStatusCode.OK.value }
        }
      } finally {
        service.close()
      }
    }
  }

  // Blocks as the JVM's own lookup does, which an interrupt doesn't stop
  private fun sleepThroughInterrupts(time: Duration) {
    val started = TimeSource.Monotonic.markNow()
    while (started.elapsedNow() < time) {
      runCatching { Thread.sleep((time - started.elapsedNow()).inWholeMilliseconds.coerceAtLeast(1)) }
    }
  }

  companion object {
    private const val OUTSIDE = "app.example.com"
    private const val CONTAINER = "app"
    private val SLOW_ANSWER = 2.seconds
    private val METRICS =
      "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 5\r\n\r\nup 1\n".encodeToByteArray()
  }
}

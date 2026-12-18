@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common.dashboard

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * [LoginLimiter]: the dashboard's limit on wrong logins, so a guesser can't try passwords in parallel: so many within a
 * minute from one address, an IPv6 address counted by its /64, and so many from every address together, past which the
 * logins it covers are refused, but for an address that logged in rightly within the week.
 */
class LoginLimiterTest : StringSpec() {
  private fun limiter(clock: TestTimeSource = TestTimeSource()) =
    LoginLimiter(perAddress = 3, overall = 5, window = 1.minutes, knownFor = 7.days, timeSource = clock)

  init {
    "an address under the limit should not be refused" {
      limiter().apply {
        repeat(2) { recordFailure(A) }
        isBlocked(A).shouldBeFalse()
      }
    }

    // recordFailure's answer is what has the server warn, once, that it's refusing logins: true for the wrong login
    // that reaches a limit, and for no other, before it or after it.
    "only the wrong login that reaches the limit should say so" {
      val limiter =
        LoginLimiter(
          perAddress = DashboardServer.MAX_BAD_LOGINS_PER_ADDRESS,
          overall = DashboardServer.MAX_BAD_LOGINS_OVERALL,
        )

      val reached = (1..DashboardServer.MAX_BAD_LOGINS_PER_ADDRESS + 1).map { limiter.recordFailure(A) }

      reached shouldBe List(DashboardServer.MAX_BAD_LOGINS_PER_ADDRESS - 1) { false } + true + false
    }

    "an address at its limit should be refused, and no other" {
      limiter().apply {
        repeat(3) { recordFailure(A) }
        isBlocked(A).shouldBeTrue()
        isBlocked(B).shouldBeFalse()
      }
    }

    "an address should be let in again once its oldest wrong login is a minute old" {
      val clock = TestTimeSource()
      limiter(clock).apply {
        recordFailure(A)
        clock += 30.seconds
        repeat(2) { recordFailure(A) }
        isBlocked(A).shouldBeTrue()
        clock += 31.seconds
        isBlocked(A).shouldBeFalse()
      }
    }

    "every address should be refused once the overall limit is reached" {
      limiter().apply {
        [A, A, B, B, C].forEach { recordFailure(it) }
        isBlocked(D).shouldBeTrue()
      }
    }

    "the overall limit should lift once its oldest wrong login is a minute old" {
      val clock = TestTimeSource()
      limiter(clock).apply {
        [A, B, C, D, E].forEach { recordFailure(it) }
        isBlocked(F).shouldBeTrue()
        clock += 1.minutes
        isBlocked(F).shouldBeFalse()
      }
    }

    // Ten addresses, ten wrong logins each a minute, as one IPv6 /64 or the clients behind an untrusted reverse proxy
    // give, refused every login, the right ones and monitoring scripts' Basic Auth included. An address that logged in
    // rightly of late isn't a guesser's, so the overall limit lets it through, though not its own address's limit.
    "past the overall limit, an address that logged in rightly within the week should be let in, and no other" {
      val clock = TestTimeSource()
      limiter(clock).apply {
        recordSuccess(A)
        recordSuccess(F)
        [B, B, C, C, D].forEach { recordFailure(it) }
        isBlocked(A).shouldBeFalse()
        isBlocked(E).shouldBeTrue()
        repeat(3) { recordFailure(F) }
        isBlocked(F).shouldBeTrue()

        clock += 7.days
        recordSuccess(F)
        [B, C, D, E, E].forEach { recordFailure(it) }
        isBlocked(A).shouldBeTrue()
        isBlocked(F).shouldBeFalse()
      }
    }

    // A client given a /64 can take a fresh address from it for every guess.
    "the addresses of one IPv6 /64 should share its limit" {
      limiter().apply {
        ["2001:db8:1:2::1", "2001:db8:1:2:aaaa::2", "2001:db8:1:2:ffff:ffff:ffff:ffff"].forEach { recordFailure(it) }
        isBlocked("2001:db8:1:2::99").shouldBeTrue()
        isBlocked("2001:db8:1:3::1").shouldBeFalse()
        isBlocked(A).shouldBeFalse()
      }
    }

    "it should remember at most so many addresses, the least recent going first" {
      LoginLimiter(perAddress = 1, overall = 1_000, maxAddresses = 2).apply {
        recordFailure(A)
        recordFailure(B)
        recordFailure(C)
        isBlocked(A).shouldBeFalse()
        isBlocked(B).shouldBeTrue()
        isBlocked(C).shouldBeTrue()
      }
    }
  }

  private companion object {
    const val A = "10.0.0.1"
    const val B = "10.0.0.2"
    const val C = "10.0.0.3"
    const val D = "10.0.0.4"
    const val E = "10.0.0.5"
    const val F = "10.0.0.6"
  }
}

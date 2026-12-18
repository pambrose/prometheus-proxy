@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import ch.qos.logback.classic.Level
import io.github.oshai.kotlinlogging.KotlinLogging
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.prometheus.common.captureLogs
import io.prometheus.proxy.IdentityBytes.Budgets

// PathBytes counts what the proxy's paths hold, for each auth identity and for all of them, against the path budgets
// (December 4 audit, #4): the path limits count paths, and a path's labels alone can take 18 KiB.
class PathBytesTest : StringSpec() {
  private val loggerName = "io.prometheus.proxy.PathBytesTest.budget"

  private fun budget(
    maxTotal: Long,
    maxPerIdentity: Long = maxTotal,
  ) = PathBytes(maxTotal, maxPerIdentity, KotlinLogging.logger(loggerName))

  // The WARN lines [block] logs through a budget built by [budget].
  private fun warnings(block: () -> Unit): List<String> =
    captureLogs(loggerName, Level.WARN, block).map { it.formattedMessage }

  init {
    // ==================== Budgets ====================

    "a setting above 0 should be its budget, in MiB" {
      PathBytes.budgets(totalMBytes = 100, identityMBytes = 30, identityCount = 3, maxHeap = 1L shl 40) shouldBe
        Budgets(total = 100L * MIB, perIdentity = 30L * MIB)
    }

    // 0, the default, fits the budget to whatever heap the proxy has.
    "a total of 0 should be half the JVM's max heap" {
      PathBytes.budgets(totalMBytes = 0, identityMBytes = 0, identityCount = 0, maxHeap = 384 * MIB) shouldBe
        Budgets(total = 192 * MIB, perIdentity = 192 * MIB)
    }

    // With two identities or more, no one of them can fill the whole; with one, or none, every agent shares the one.
    "a per-identity budget of 0 should be half the total with two identities or more, and else all of it" {
      PathBytes.budgets(totalMBytes = 100, identityMBytes = 0, identityCount = 2, maxHeap = 0).perIdentity shouldBe
        50 * MIB
      PathBytes.budgets(totalMBytes = 100, identityMBytes = 0, identityCount = 1, maxHeap = 0).perIdentity shouldBe
        100 * MIB
      PathBytes.budgets(totalMBytes = 100, identityMBytes = 0, identityCount = 0, maxHeap = 0).perIdentity shouldBe
        100 * MIB
    }

    // A path holds about a KB, a budget hundreds of MB.
    "shown should give a size as the dashboards do, in bytes below a KB, and else in KB or MB" {
      IdentityBytes.shown(1_023) shouldBe "1023 bytes"
      IdentityBytes.shown(MIB * 3 / 2) shouldBe "1.5 MB"
    }

    // ==================== Counting ====================

    "what each identity's paths hold should add up, and an identity holding none should drop out" {
      val bytes = budget(maxTotal = 1_000)
      bytes.add("team_a", 100)
      bytes.add("team_b", 50)
      bytes.add("team_a", 20)

      bytes.held shouldBe 170
      bytes.heldBy("team_a") shouldBe 120
      bytes.snapshot() shouldBe mapOf("team_a" to 120L, "team_b" to 50L)

      bytes.release("team_a", 120)
      bytes.heldBy("team_a") shouldBe 0
      bytes.snapshot() shouldBe mapOf("team_b" to 50L)
      bytes.held shouldBe 50
    }

    // ==================== Rejections ====================

    "a registration past an identity's budget should be refused, naming the identity's setting" {
      val bytes = budget(maxTotal = 1_000, maxPerIdentity = 300)
      bytes.add("team_a", 250)

      val rejection = bytes.rejection("team_a", 51).shouldNotBeNull()
      rejection.reason shouldContain "identity 'team_a'"
      rejection.reason shouldContain "maxPathMBytesPerIdentity"
      // The identity's own figures, which the agent may be told.
      rejection.toAgent shouldBe rejection.reason
      bytes.rejection("team_a", 50).shouldBeNull()
      // Another identity has a budget of its own.
      bytes.rejection("team_b", 300).shouldBeNull()
    }

    // The total counts every identity's paths, so the agent is told the setting but not the figures, which the log
    // keeps (December 4 audit, #30).
    "a registration past the total should be refused, naming the total's setting, its figures only in the log" {
      val bytes = budget(maxTotal = 1_000, maxPerIdentity = 600)
      bytes.add("team_a", 500)
      bytes.add("team_b", 450)

      val rejection = bytes.rejection("team_c", 51).shouldNotBeNull()
      rejection.reason shouldContain "proxy.internal.maxPathMBytes allows"
      rejection.reason shouldContain IdentityBytes.shown(950)
      rejection.reason shouldNotContain "PerIdentity"
      rejection.toAgent shouldBe "the proxy's paths hold all that proxy.internal.maxPathMBytes allows"
      bytes.rejection("team_c", 50).shouldBeNull()
    }

    // A takeover gives back what the displaced registration held, and a re-registration what it held before.
    "what a change gives back should count before it is refused" {
      val bytes = budget(maxTotal = 1_000, maxPerIdentity = 300)
      bytes.add("team_a", 300)

      bytes.rejection("team_a", 100).shouldNotBeNull()
      bytes.rejection("team_a", 100, identityFreed = 100, totalFreed = 100).shouldBeNull()
      // Freed from another identity, it counts toward the total but not toward this identity's budget.
      bytes.rejection("team_a", 100, identityFreed = 0, totalFreed = 100).shouldNotBeNull()
    }

    // With one identity, or a per-identity budget no smaller than the whole, the whole is the only budget.
    "a per-identity budget no smaller than the total should not be checked or warned of on its own" {
      val bytes = budget(maxTotal = 100, maxPerIdentity = 100)

      val warned = warnings { bytes.add("", 80) }

      warned shouldHaveSize 1
      warned.single() shouldContain "proxy.internal.maxPathMBytes allows"
      bytes.rejection("", 21).shouldNotBeNull().reason shouldNotContain "PerIdentity"
    }

    // ==================== Metric series ====================

    "tryAdd should add bytes that fit, and refuse, without adding, those that don't" {
      val bytes = budget(maxTotal = 100)

      bytes.tryAdd("team_a", 60) { "series" }.shouldBeTrue()
      bytes.tryAdd("team_a", 60) { "series" }.shouldBeFalse()
      bytes.held shouldBe 60
    }

    // A path's new series past the budget aren't recorded: told once a minute an identity, not each scrape.
    "a refused series should be warned of once a minute for each identity" {
      val bytes = budget(maxTotal = 100)
      bytes.add("team_a", 100)

      val warned =
        warnings {
          repeat(5) { bytes.tryAdd("team_a", 10) { "A metric series of path /p, isn't recorded" } }
          bytes.tryAdd("team_b", 10) { "A metric series of path /q, isn't recorded" }
        }

      warned shouldHaveSize 2
      warned[0] shouldContain "A metric series of path /p, isn't recorded: "
      warned[0] shouldContain "maxPathMBytes"
      warned[1] shouldContain "/q"
    }

    // ==================== Warnings ====================

    "paths reaching 80% of a budget should be warned of once, until they fall below 70%" {
      val bytes = budget(maxTotal = 1_000, maxPerIdentity = 100)

      val first =
        warnings {
          bytes.add("team_a", 79)
          bytes.add("team_a", 1)
          bytes.add("team_a", 10)
        }
      val held =
        warnings {
          bytes.release("team_a", 20)
          bytes.add("team_a", 20)
        }
      val again =
        warnings {
          bytes.release("team_a", 21)
          bytes.add("team_a", 21)
        }

      first shouldHaveSize 1
      first.single() shouldContain "identity 'team_a' hold 80 bytes of the 100 bytes"
      first.single() shouldContain "maxPathMBytesPerIdentity"
      held.shouldBeEmpty()
      again shouldHaveSize 1
    }
  }

  companion object {
    private const val MIB = 1024L * 1024L
  }
}

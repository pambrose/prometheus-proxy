@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.core.spec.style.StringSpec

// ResultBytes counts what the results of the scrapes in flight hold, for each auth identity and for all of them,
// against the in-flight result budgets (December 4 audit, #11).
class ResultBytesTest : StringSpec() {
  init {
    "tryAdd should hold bytes that fit both budgets, for their identity and in all" {
      val budget = ResultBytes(maxTotal = 100, maxPerIdentity = 60)

      budget.tryAdd("team_a", 40) { REFUSED }.shouldBeNull()
      budget.tryAdd("team_b", 50) { REFUSED }.shouldBeNull()

      budget.heldBy("team_a") shouldBe 40
      budget.heldBy("team_b") shouldBe 50
      budget.held shouldBe 90
    }

    "tryAdd should refuse bytes past an identity's budget, naming it, and add nothing" {
      val budget = ResultBytes(maxTotal = 100, maxPerIdentity = 60)
      budget.tryAdd("team_a", 50) { REFUSED }.shouldBeNull()

      val refusal = budget.tryAdd("team_a", 20) { REFUSED }

      refusal.shouldNotBeNull() shouldContain "identity 'team_a' hold 50 bytes"
      refusal shouldContain "maxInFlightResultMBytesPerIdentity"
      budget.heldBy("team_a") shouldBe 50
      budget.held shouldBe 50
      // Another identity has a budget of its own.
      budget.tryAdd("team_b", 20) { REFUSED }.shouldBeNull()
    }

    "tryAdd should refuse bytes past the whole budget once the identities fill it together" {
      val budget = ResultBytes(maxTotal = 100, maxPerIdentity = 60)
      budget.tryAdd("team_a", 60) { REFUSED }.shouldBeNull()
      budget.tryAdd("team_b", 30) { REFUSED }.shouldBeNull()

      val refusal = budget.tryAdd("team_c", 20) { REFUSED }

      refusal.shouldNotBeNull() shouldContain "the in-flight results hold 90 bytes"
      refusal shouldContain "proxy.internal.maxInFlightResultMBytes allows"
      budget.heldBy("team_c") shouldBe 0
      budget.held shouldBe 90
    }

    // With one identity, the agents with no auth identity, every agent shares the whole.
    "with an identity budget no smaller than the whole, only the whole should be checked" {
      val budget = ResultBytes(maxTotal = 100, maxPerIdentity = 100)

      budget.tryAdd("", 100) { REFUSED }.shouldBeNull()

      budget.tryAdd("", 1) { REFUSED }.shouldNotBeNull() shouldContain "maxInFlightResultMBytes allows"
    }

    "release should give back an identity's bytes, forgetting it at none, and make room again" {
      val budget = ResultBytes(maxTotal = 100, maxPerIdentity = 60)
      budget.tryAdd("team_a", 60) { REFUSED }.shouldBeNull()

      budget.release("team_a", 25)
      budget.heldBy("team_a") shouldBe 35
      budget.release("team_a", 35)
      budget.release("team_a", 0)

      budget.heldBy("team_a") shouldBe 0
      budget.held shouldBe 0
      budget.tryAdd("team_a", 60) { REFUSED }.shouldBeNull()
    }

    "of should take the settings in MiB, and else a quarter of the heap, half of it for one of two identities or more" {
      val configured = ResultBytes.of(totalMBytes = 64, identityMBytes = 16, identityCount = 3, maxHeap = 1L shl 40)
      configured.maxTotal shouldBe 64 * MIB
      configured.maxPerIdentity shouldBe 16 * MIB

      val shared = ResultBytes.of(totalMBytes = 0, identityMBytes = 0, identityCount = 1, maxHeap = 512 * MIB)
      shared.maxTotal shouldBe 128 * MIB
      shared.maxPerIdentity shouldBe 128 * MIB

      ResultBytes.of(totalMBytes = 0, identityMBytes = 0, identityCount = 2, maxHeap = 512 * MIB)
        .maxPerIdentity shouldBe 64 * MIB
    }
  }

  private companion object {
    const val MIB = 1024L * 1024L
    const val REFUSED = "A result isn't kept"
  }
}

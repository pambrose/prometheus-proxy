@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.prometheus.grpc.PathNotice
import io.prometheus.grpc.pathNotice

class PathNoticeGateTest : StringSpec() {
  init {
    "a notice about a path that isn't being registered should be applied at once" {
      val applied = mutableListOf<Pair<String, String>>()
      val gate = gateAddingTo(applied)

      gate.note("metrics", heldBy("agent-b"))

      applied shouldBe ["metrics" to "agent-b"]
    }

    // The notice and the proxy's answer come on different streams, so it can come before the answer is recorded.
    "a notice about a path being registered should be applied once that's over, and only the latest" {
      val applied = mutableListOf<Pair<String, String>>()
      val gate = gateAddingTo(applied)

      gate.isHolding("metrics").shouldBeFalse()
      gate.holding("metrics") {
        gate.note("metrics", heldBy("agent-b"))
        gate.note("metrics", heldBy("agent-c"))
        applied.shouldBeEmpty()
        gate.isHolding("metrics").shouldBeTrue()
      }

      gate.isHolding("metrics").shouldBeFalse()
      applied shouldBe ["metrics" to "agent-c"]
      gate.note("metrics", heldBy("agent-d"))
      applied shouldBe ["metrics" to "agent-c", "metrics" to "agent-d"]
    }

    "a notice about another path should not wait for the one being registered" {
      val applied = mutableListOf<Pair<String, String>>()
      val gate = gateAddingTo(applied)

      gate.holding("metrics") {
        gate.note("other", heldBy("agent-b"))
        applied shouldBe ["other" to "agent-b"]
      }

      applied shouldBe ["other" to "agent-b"]
    }

    // Two at once would share one held notice, which the first to end applied before the other's answer was recorded.
    "a path being registered should not be registered again meanwhile, and its notice should still wait" {
      val applied = mutableListOf<Pair<String, String>>()
      val gate = gateAddingTo(applied)

      gate.holding("metrics") {
        gate.note("metrics", heldBy("agent-b"))
        shouldThrow<IllegalStateException> { gate.holding("metrics") { error("ran") } }
          .message shouldBe "Path /metrics is already being registered"
        applied.shouldBeEmpty()
      }

      applied shouldBe ["metrics" to "agent-b"]
    }

    // As when the call to the proxy fails: the path was refused before, or served, and the notice is still of it.
    "a registration that throws should still have its notice applied" {
      val applied = mutableListOf<Pair<String, String>>()
      val gate = gateAddingTo(applied)

      shouldThrow<IllegalStateException> {
        gate.holding("metrics") {
          gate.note("metrics", heldBy("agent-b"))
          error("failed")
        }
      }

      applied shouldBe ["metrics" to "agent-b"]
    }
  }

  // A gate that adds each notice it applies, as its path and holder, to [applied].
  private fun gateAddingTo(applied: MutableList<Pair<String, String>>) =
    PathNoticeGate { path, notice -> applied += path to notice.heldByAgentName }

  private fun heldBy(agentName: String): PathNotice = pathNotice { heldByAgentName = agentName }
}

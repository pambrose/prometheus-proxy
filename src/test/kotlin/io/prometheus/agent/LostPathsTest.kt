@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.prometheus.agent.LostPaths.Holder

class LostPathsTest : StringSpec() {
  init {
    "a path should be lost until every proxy it was lost at has accepted it" {
      val lost = LostPaths()
      ("metrics" in lost).shouldBeFalse()

      lost.lose("metrics", FIRST, Holder.Unnamed)
      lost.lose("metrics", SECOND, Holder.Unnamed)
      lost.accepted("metrics", SECOND)
      ("metrics" in lost).shouldBeTrue()

      lost.accepted("metrics", FIRST)
      ("metrics" in lost).shouldBeFalse()
    }

    "a path lost at a proxy more than once should need its word once" {
      val lost = LostPaths()

      repeat(3) { lost.lose("metrics", FIRST, Holder.Unnamed) }
      lost.accepted("metrics", FIRST)

      ("metrics" in lost).shouldBeFalse()
    }

    // As when the agent registers a path it never lost, which is most of them
    "a proxy's word on a path, or one it wasn't lost at, should change nothing else" {
      val lost = LostPaths()
      lost.lose("metrics", FIRST, Holder.Unnamed)

      lost.accepted("other", FIRST)
      lost.accepted("metrics", SECOND)

      lost.among("metrics", "other") shouldBe ["metrics"]
    }

    "who has a path should be known for each proxy, until that one accepts it" {
      val lost = LostPaths()

      lost.lose("metrics", FIRST, EAST).shouldBeNull()
      lost.lose("metrics", SECOND, WEST).shouldBeNull()
      lost.lose("metrics", SECOND, EAST) shouldBe WEST

      lost.accepted("metrics", SECOND)
      lost.lose("metrics", FIRST, WEST) shouldBe EAST
      lost.lose("metrics", SECOND, WEST).shouldBeNull()
    }

    // The proxy names the agent in a notice, and refuses the path because of it again and again after that
    "a refusal should leave the agent the proxy last named, until the proxy says another has the path, or none" {
      val lost = LostPaths()
      // Each thing the proxy says, and who had the path until then
      listOf(
        Holder.Unnamed to null,
        EAST to Holder.Unnamed,
        Holder.Unnamed to EAST,
        WEST to EAST,
        Holder.Nobody to WEST,
        Holder.Unnamed to Holder.Nobody,
        EAST to Holder.Unnamed,
      ).forEach { (said, known) -> lost.lose("metrics", FIRST, said) shouldBe known }
    }

    "a forgotten path should be lost at no proxy, and the others still lost" {
      val lost = LostPaths()
      ["metrics", "other", "third"].forEach {
        lost.lose(it, FIRST, Holder.Unnamed)
        lost.lose(it, SECOND, Holder.Unnamed)
      }

      lost.forget("metrics")
      lost.among("metrics", "other", "third") shouldBe ["other", "third"]

      lost.retain { it == "third" }
      lost.among("metrics", "other", "third") shouldBe ["third"]

      lost.retain { false }
      lost.among("metrics", "other", "third").shouldBeEmpty()
    }
  }

  private fun LostPaths.among(vararg paths: String): List<String> = paths.filter { it in this }

  private companion object {
    const val FIRST = "first:50051"
    const val SECOND = "second:50051"
    val EAST = Holder.Agent("agent-east")
    val WEST = Holder.Agent("agent-west")
  }
}

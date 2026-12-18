@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.relay

import io.kotest.core.spec.style.StringSpec
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.prometheus.agent.relay.RelayDiffer
import io.prometheus.common.proxyOptions
import io.prometheus.grpc.dashboardUpdate
import io.prometheus.grpc.relayChange
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// The total every copy shares, proxy.dashboard.agentScreensMaxMBytes: what the registry counts, what it lets go of to
// stay within it and in what order, and what it never lets go of.
class AgentRelayRegistryTotalTest : StringSpec() {
  private val clock = TestClock()

  // An agent's state of [count] rows of one length, so every agent's copy counts the same.
  private fun state(count: Int = 20) = relaySnapshot((1..count).map { relayView("p%05d".format(it)) })

  // What a copy of [state] holds, whole, and what one of its rows does.
  private val copyBytes = relayCopyBytes(state())
  private val rowBytes = RelayFootprint.row(relayView("p00001"))

  private fun registry(totalBytes: Long) =
    AgentRelayRegistry(relayLimits(1_000), 0, clock, maxTotalBytes = totalBytes, timeSource = clock.ticks)

  // Agent [agentId] serving [launch], its relay up and a page of it open, sends the whole of [state].
  private fun OpenPages.connect(
    agentId: String,
    launch: String,
  ) = connect(agentId, launch, state())

  // [launch]'s page, showing [rows] rows, and in part or not as [truncated] says.
  private fun AgentRelayRegistry.page(
    launch: String,
    rows: Int,
    truncated: Boolean = false,
  ) = page(launch).shouldNotBeNull().apply {
      this.truncated shouldBe truncated
      snapshot.shouldNotBeNull().paths.size shouldBe rows
    }

  init {
    "the copies of agents that come and go should together hold at most the proxy's total" {
      clock.at = relayAt
      val total = copyBytes * 3 + copyBytes / 2
      val r = registry(total)
      val pages = OpenPages(r)
      // Thirty agents, each shown as it sends its state and gone after, its page left open on its last state.
      (1..30).forEach {
        pages.connect("a$it", "L$it")
        r.heldBytes shouldBeLessThanOrEqual total
        r.removed("a$it")
        clock.advance(1.seconds)
      }
      // The newest three are held whole, and the rest were let go of for their room, the oldest first.
      r.heldBytes shouldBe copyBytes * 3
      (28..30).forEach { r.page("L$it", rows = 20) }
      (1..27).forEach {
        r.page("L$it").shouldNotBeNull().apply {
          released.shouldBeTrue()
          snapshot.shouldBeNull()
        }
      }
    }

    "a connected agent's copy that would pass the total should be held in part, and no shown copy let go of for it" {
      val total = copyBytes * 3 + copyBytes / 2
      val r = registry(total)
      val pages = OpenPages(r)
      (1..4).forEach { pages.connect("a$it", "L$it") }
      r.heldBytes shouldBeLessThanOrEqual total
      (1..3).forEach { r.page("L$it", rows = 20) }
      r.page("L4").shouldNotBeNull().apply {
        // The total, not the copy's own budget, is why.
        partial shouldBe RelayCopy.Partial.TOTAL_FULL
        released.shouldBeFalse()
        snapshot.shouldNotBeNull().paths.size.apply {
          this shouldBeGreaterThan 0
          this shouldBeLessThan 20
        }
      }

      // Its next full state, too, takes no room of the others'.
      r.feed("a4", r.openUpdates("a4"), RelayDiffer("a4").full(state()))
      r.heldBytes shouldBeLessThanOrEqual total
      (1..3).forEach { r.page("L$it", rows = 20) }
      r.page("L4").shouldNotBeNull().truncated.shouldBeTrue()
    }

    // Idle longest by the monotonic clock: by the wall clock, which was set back between the two leaving, B had been
    // idle longer, and its copy went first (December 16 review, #67).
    "the longest idle copy should go for room first, though the wall clock was set back" {
      clock.at = relayAt
      val r = registry(copyBytes * 2 + copyBytes / 2)
      val pages = OpenPages(r)
      ["A", "B"].forEach { pages.connect("a$it", "L$it") }
      r.removed("aA")
      clock.advance(1.seconds)
      clock.at -= 1.hours
      r.removed("aB")
      clock.advance(1.seconds)

      pages.connect("aC", "LC")
      ["LA", "LB"].filter { r.page(it).shouldNotBeNull().released } shouldBe ["LA"]
    }

    // Idle longest, not registered first: B's agent left before A's, so B's copy goes first, where the order the
    // registry holds the launches in would have let go of A's.
    "the copy idle longest should go for room first, whatever order its agent registered in" {
      clock.at = relayAt
      val r = registry(copyBytes * 2 + copyBytes / 2)
      val pages = OpenPages(r)
      ["A", "B"].forEach { pages.connect("a$it", "L$it") }
      ["B", "A"].forEach {
        r.removed("a$it")
        clock.advance(1.seconds)
      }

      pages.connect("aC", "LC")
      ["LA", "LB"].filter { r.page(it).shouldNotBeNull().released } shouldBe ["LB"]
    }

    "disconnected launches' copies should go for room, those nobody watches first, then the watched, oldest first" {
      clock.at = relayAt
      val r = registry(copyBytes * 4 + copyBytes / 2)
      val pages = OpenPages(r)
      ["A", "B", "C", "D"].forEach { pages.connect("a$it", "L$it") }
      // All four go, A first; then A's page closes, then C's, while B's and D's stay open on their last states. So
      // B and D have been idle longest, but are watched.
      ["A", "B", "C", "D"].forEach {
        r.removed("a$it")
        clock.advance(1.seconds)
      }
      pages.close("LA")
      clock.advance(1.seconds)
      pages.close("LC")
      clock.advance(1.seconds)

      fun released() = ["LA", "LB", "LC", "LD"].filter { r.page(it).shouldNotBeNull().released }

      pages.connect("aE", "LE")
      released() shouldBe ["LA"]
      pages.connect("aF", "LF")
      released() shouldBe ["LA", "LC"]
      pages.connect("aG", "LG")
      released() shouldBe ["LA", "LB", "LC"]
      pages.connect("aH", "LH")
      released() shouldBe ["LA", "LB", "LC", "LD"]
      r.page("LB").shouldNotBeNull().apply {
        connected.shouldBeFalse()
        snapshot.shouldBeNull()
      }
      r.heldBytes shouldBe copyBytes * 4

      // None left to spare: a fifth connected agent's copy is held in part, and the four shown are kept whole.
      pages.connect("aI", "LI")
      ["LE", "LF", "LG", "LH"].forAll { r.page(it, rows = 20) }
      r.page("LI").shouldNotBeNull().partial shouldBe RelayCopy.Partial.TOTAL_FULL
      r.heldBytes shouldBeLessThanOrEqual copyBytes * 4 + copyBytes / 2

      // A launch let go of says so only while disconnected: its agent's return shows its state again.
      pages.connect("aB2", "LB")
      r.page("LB").shouldNotBeNull().released.shouldBeFalse()
    }

    "what a copy held should leave the total on every path the copy goes by" {
      clock.at = relayAt
      val r = registry(Long.MAX_VALUE)
      val pages = OpenPages(r)

      // The last page of a connected agent closing.
      pages.connect("a1", "L1")
      r.heldBytes shouldBe copyBytes
      pages.close("L1")
      r.heldBytes shouldBe 0L

      // A disconnected launch swept 10 minutes after its last page closed.
      pages.connect("a2", "L2")
      r.removed("a2")
      r.heldBytes shouldBe copyBytes
      pages.close("L2")
      clock.advance(10.minutes)
      r.page("L2").shouldBeNull()
      r.heldBytes shouldBe 0L

      // A disconnected launch, its page closed, taken by its agent's next connection.
      pages.connect("a3", "L3")
      r.removed("a3")
      pages.close("L3")
      r.heldBytes shouldBe copyBytes
      r.register("a3-next", "L3", "agent-1", "").shouldBeNull()
      r.heldBytes shouldBe 0L
      r.removed("a3-next")

      // A full state its agent didn't end before going: the copy keeps only the state its page shows.
      val g4 = pages.connect("a4", "L4").generation
      r.feed("a4", g4, RelayDiffer("a4").full(state()).dropLast(1))
      r.heldBytes shouldBe copyBytes * 2
      r.removed("a4")
      r.heldBytes shouldBe copyBytes

      // An agent registering under a new launch: its old launch lets go of an unfinished state too.
      val g5 = pages.connect("a5", "L5").generation
      r.feed("a5", g5, RelayDiffer("a5").full(state()).dropLast(1))
      r.heldBytes shouldBe copyBytes * 3
      r.register("a5", "L6", "agent-1", "").shouldBeNull()
      r.heldBytes shouldBe copyBytes * 2

      // A copy whose stream ends on an update it refuses is still counted as it is.
      val g7 = pages.connect("a7", "L7").generation
      r.apply("a7", g7, RelayDiffer("a7").full(state()).first()).shouldBeNull()
      r.apply("a7", g7, dashboardUpdate { change = relayChange { } }).shouldNotBeNull()
      r.heldBytes shouldBe copyBytes * 3 + relayBaseBytes(state())

      // The rest, as their agents go, their pages close, and the sweep drops them.
      ["a1", "a5", "a7"].forEach { r.removed(it) }
      ["L4", "L5", "L7"].forEach { pages.close(it) }
      clock.advance(10.minutes)
      r.tabs().shouldBeEmpty()
      r.heldBytes shouldBe 0L
    }

    "a disconnected launch past the cap of 100 should take what its copy held with it" {
      clock.at = relayAt
      val r = registry(Long.MAX_VALUE)
      val pages = OpenPages(r)
      (0..100).forEach {
        pages.connect("a$it", "L$it", state(count = 1))
        r.removed("a$it")
        pages.close("L$it")
        clock.advance(1.seconds)
      }
      val one = relayCopyBytes(state(count = 1))
      r.page("L0").shouldBeNull()
      r.heldBytes shouldBe one * 100
      clock.advance(10.minutes)
      r.page("L100").shouldBeNull()
      r.heldBytes shouldBe 0L
    }

    "a copy's header past a full total should be held, as past its own budget, and none of its rows" {
      val r = registry(copyBytes * 2)
      val pages = OpenPages(r)
      (1..3).forEach { pages.connect("a$it", "L$it") }
      (1..2).forEach { r.page("L$it", rows = 20) }
      r.page("L3", rows = 0, truncated = true)
      r.heldBytes shouldBe copyBytes * 2 + relayBaseBytes(state())
    }

    "a registry of the proxy's settings should share proxy.dashboard.agentScreensMaxMBytes among its copies" {
      // About 1.2 MiB as the proxy counts it.
      val large = state(count = 6_000)
      val largeBytes = relayCopyBytes(large)
      largeBytes shouldBeGreaterThan MIB
      largeBytes shouldBeLessThanOrEqual MIB * 96

      fun held(vararg settings: String): AgentRelayRegistry =
        AgentRelayRegistry.of(proxyOptions(settings.toList()).configVals.proxy, clock, clock.ticks).apply {
          OpenPages(this).connect("1", "L1", large)
        }

      held().apply {
        heldBytes shouldBe largeBytes
        page("L1", rows = 6_000)
      }
      held("-Dproxy.dashboard.agentScreensMaxMBytes=1").apply {
        heldBytes shouldBeLessThanOrEqual MIB
        heldBytes shouldBeGreaterThan MIB - rowBytes
        page("L1").shouldNotBeNull().truncated.shouldBeTrue()
      }
    }
  }

  private companion object {
    const val MIB = 1024L * 1024L
  }
}

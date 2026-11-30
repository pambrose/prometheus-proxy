/*
 * Copyright © 2026 Paul Ambrose
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.relay

import com.google.protobuf.Empty
import io.kotest.core.spec.style.StringSpec
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.prometheus.agent.dashboard.AgentPathView
import io.prometheus.agent.relay.RelayCodec
import io.prometheus.agent.relay.RelayDiffer
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.dashboardUpdate
import io.prometheus.grpc.relayChange
import io.prometheus.grpc.relayPaths
import io.prometheus.grpc.relayStart

// A full state sent while the copy shows another: the two share the copy's budget and what the proxy's total leaves it,
// and the new one takes the shown one's room when it needs it, showing in part until its end.
class RelayCopyResendTest : StringSpec() {
  // Paths of one length, so every row counts the same.
  private fun rows(count: Int) = (1..count).map { relayView("p%03d".format(it)) }

  private val rowBytes = RelayFootprint.row(rows(1).single())

  // The full state of [rows] under [name], a message for each row, as an agent might send it.
  private fun fullState(
    rows: List<AgentPathView>,
    name: String = "agent-1",
  ): List<DashboardUpdate> {
    val header = RelayCodec.header(relaySnapshot(rows, agentName = name))
    return listOf(dashboardUpdate { start = relayStart { this.header = header } }) +
      rows.map { row -> dashboardUpdate { paths = relayPaths { paths.add(RelayCodec.path(row)) } } } +
      dashboardUpdate { end = Empty.getDefaultInstance() }
  }

  // What a copy holds of a full state but its rows: its header.
  private val baseBytes =
    RelayCopy(relayCut(1_000), 100, maxBytes = Long.MAX_VALUE).apply { feed(fullState(rows(0))) }.bytes

  // Applies each of [updates], within [maxBytes] after each.
  private fun RelayCopy.feedWithin(
    updates: List<DashboardUpdate>,
    maxBytes: Long,
    allowance: RelayAllowance? = null,
  ) = updates.forAll {
    apply(it, allowance).shouldBeTrue()
    bytes shouldBeLessThanOrEqual maxBytes
  }

  init {
    "a full state never ended should hold, with the state shown, at most the copy's budget, however often restarted" {
      val rows = rows(8)
      // Room for one state and two rows more, never two states.
      val maxBytes = baseBytes + rowBytes * 10
      val copy = RelayCopy(relayCut(1_000), 100, maxBytes = maxBytes)
      copy.feedWithin(fullState(rows), maxBytes)
      copy.truncated.shouldBeFalse()
      val first = copy.snapshot.shouldNotBeNull()

      // A hostile agent sends every row of a full state again, and starts another rather than end it.
      repeat(3) { copy.feedWithin(fullState(rows, name = "agent-$it").dropLast(1), maxBytes) }

      // The copy let go of the state it showed for the room, and shows the newest in part, its every row held.
      copy.truncated.shouldBeTrue()
      copy.snapshot.shouldNotBeNull().apply {
        this shouldNotBeSameInstanceAs first
        agentName shouldBe "agent-2"
        paths.map { it.path } shouldContainExactly rows.map { it.path }
      }
      copy.bytes shouldBe baseBytes + rowBytes * 8
    }

    "an honest agent's state sent again should show the old state, then the new one in part, and whole once it ends" {
      val rows = rows(6)
      // Room for the new state's header and three rows beside the state shown.
      val maxBytes = baseBytes * 2 + rowBytes * 9
      val copy = RelayCopy(relayCut(1_000), 100, maxBytes = maxBytes)
      copy.feedWithin(fullState(rows), maxBytes)
      val first = copy.snapshot.shouldNotBeNull()
      val again = fullState(rows)

      // The start and the rows that fit beside the state shown: the page keeps showing it, whole.
      copy.feedWithin(again.take(4), maxBytes)
      copy.snapshot shouldBeSameInstanceAs first
      copy.truncated.shouldBeFalse()
      copy.bytes shouldBe maxBytes

      // The next row needs the shown state's room: the copy shows the new state, in part, rather than drop the row.
      copy.feedWithin(again.subList(4, 5), maxBytes)
      copy.truncated.shouldBeTrue()
      copy.snapshot.shouldNotBeNull().paths.map { it.path } shouldContainExactly rows.take(4).map { it.path }
      copy.bytes shouldBe baseBytes + rowBytes * 4

      // A change is refused until the new state ends, as during any full state.
      copy.apply(dashboardUpdate { change = relayChange { } }).shouldBeFalse()

      copy.feedWithin(again.drop(5), maxBytes)
      copy.truncated.shouldBeFalse()
      copy.snapshot.shouldNotBeNull().paths.map { it.path } shouldContainExactly rows.map { it.path }
      copy.bytes shouldBe baseBytes + rowBytes * 6
    }

    "an honest agent at the defaults sending its state again, and never ending it, should stay within the budget" {
      val honest = honestSnapshot()
      val copy = RelayCopy(relayCut(0), maxPaths = 20_000)
      val full = RelayDiffer("a1").full(honest)
      copy.feed(full)
      val whole = copy.bytes

      // Two states of about 50 MiB each: the new one takes the room of the one shown, so the copy never holds both.
      copy.feedWithin(full.dropLast(1), RelayLimits.MAX_COPY_BYTES)
      copy.truncated.shouldBeTrue()
      copy.bytes shouldBe whole

      copy.apply(full.last()).shouldBeTrue()
      copy.truncated.shouldBeFalse()
      copy.snapshot.shouldNotBeNull().paths.size shouldBe 20_000
    }

    "a full state built within what the shown one leaves should never show in part" {
      val rows = rows(4)
      val maxBytes = baseBytes * 2 + rowBytes * 8
      val copy = RelayCopy(relayCut(1_000), 100, maxBytes = maxBytes)
      copy.feedWithin(fullState(rows), maxBytes)
      fullState(rows, name = "agent-2").forAll {
        copy.apply(it).shouldBeTrue()
        copy.truncated.shouldBeFalse()
      }
      copy.snapshot.shouldNotBeNull().agentName shouldBe "agent-2"
      copy.bytes shouldBe baseBytes + rowBytes * 4
    }

    "an unfinished full state should be let go of when its stream can't end it, but one the copy shows kept" {
      val rows = rows(6)
      val maxBytes = baseBytes * 2 + rowBytes * 9
      val copy = RelayCopy(relayCut(1_000), 100, maxBytes = maxBytes)
      copy.feedWithin(fullState(rows), maxBytes)
      val first = copy.snapshot.shouldNotBeNull()

      // Built beside the state shown, it goes, and the state shown stays.
      copy.feedWithin(fullState(rows).take(3), maxBytes)
      copy.dropUnfinished()
      copy.bytes shouldBe baseBytes + rowBytes * 6
      copy.snapshot shouldBeSameInstanceAs first

      // Shown in place of the state it let go of, it stays, in part, and a new full state still takes its place.
      copy.feedWithin(fullState(rows).take(5), maxBytes)
      copy.truncated.shouldBeTrue()
      copy.dropUnfinished()
      copy.bytes shouldBe baseBytes + rowBytes * 4
      copy.truncated.shouldBeTrue()
      copy.feedWithin(fullState(rows, name = "agent-2"), maxBytes)
      copy.truncated.shouldBeFalse()
      copy.snapshot.shouldNotBeNull().agentName shouldBe "agent-2"
    }

    "a copy should hold what the proxy's total leaves it, asking for room only for a row its own budget holds" {
      val rows = rows(6)
      val allowance = mockk<RelayAllowance>(relaxed = true) { every { room() } returns baseBytes + rowBytes * 3 }
      val copy = RelayCopy(relayCut(1_000), 100, maxBytes = baseBytes + rowBytes * 4)
      copy.feedWithin(fullState(rows), baseBytes + rowBytes * 3, allowance)
      copy.truncated.shouldBeTrue()
      copy.snapshot.shouldNotBeNull().paths.map { it.path } shouldContainExactly rows.take(3).map { it.path }
      // Each row past the third asked for the room of a fourth, which the copy's budget holds, and never more.
      verify(exactly = 3) { allowance.makeRoom(baseBytes + rowBytes * 4) }
      verify(exactly = 0) { allowance.makeRoom(more(baseBytes + rowBytes * 4)) }

      // With the copy's own budget what holds it back, it asks for nothing.
      val ample = mockk<RelayAllowance>(relaxed = true) { every { room() } returns Long.MAX_VALUE }
      val small = RelayCopy(relayCut(1_000), 100, maxBytes = baseBytes + rowBytes * 3)
      small.feedWithin(fullState(rows), baseBytes + rowBytes * 3, ample)
      small.truncated.shouldBeTrue()
      verify(exactly = 0) { ample.makeRoom(any()) }
    }

    "a full state sent again should take the shown state's room when the proxy's total, not the copy's, is full" {
      val rows = rows(6)
      // The copy's budget holds both states; the total, with nothing to spare, holds the shown state and two rows more.
      val total = baseBytes * 2 + rowBytes * 8
      val allowance = mockk<RelayAllowance>(relaxed = true) { every { room() } returns total }
      val copy = RelayCopy(relayCut(1_000), 100, maxBytes = baseBytes * 2 + rowBytes * 12)
      copy.feedWithin(fullState(rows), total, allowance)
      val again = fullState(rows, name = "agent-2")

      copy.feedWithin(again.take(3), total, allowance)
      copy.truncated.shouldBeFalse()
      copy.snapshot.shouldNotBeNull().agentName shouldBe "agent-1"

      // The third row: the total let go of nothing, so the new state takes the shown one's room, and every row fits.
      copy.feedWithin(again.drop(3).dropLast(1), total, allowance)
      copy.truncated.shouldBeTrue()
      copy.snapshot.shouldNotBeNull().apply {
        agentName shouldBe "agent-2"
        paths.size shouldBe 6
      }
      verify { allowance.makeRoom(baseBytes * 2 + rowBytes * 9) }

      copy.apply(again.last(), allowance).shouldBeTrue()
      copy.truncated.shouldBeFalse()
      copy.bytes shouldBe baseBytes + rowBytes * 6
    }
  }
}

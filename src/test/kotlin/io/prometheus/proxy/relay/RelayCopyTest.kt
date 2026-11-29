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
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import io.prometheus.agent.dashboard.AgentSnapshot
import io.prometheus.agent.dashboard.FilterView
import io.prometheus.agent.relay.RelayCodec
import io.prometheus.agent.relay.RelayDiffer
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.dashboardUpdate
import io.prometheus.agent.AgentActivityKind
import io.prometheus.agent.AgentActivityLog
import com.google.protobuf.UnknownFieldSet
import io.prometheus.grpc.relayEndpoint
import io.prometheus.grpc.relayActivityChange
import io.prometheus.grpc.relayActivityEntry
import io.prometheus.grpc.relayChange
import io.prometheus.grpc.relayPaths
import io.prometheus.grpc.relayStart
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

class RelayCopyTest : StringSpec() {
  private fun views(vararg names: String) = names.map { relayView(it) }

  private fun RelayCopy.feed(
    updates: List<DashboardUpdate>,
    clock: UpdateClock? = null,
  ) = updates.forAll {
    clock?.see(it)
    apply(it).shouldBeTrue()
  }

  init {
    "the copy should show nothing until a full state ends, then the whole of it" {
      val copy = RelayCopy(relayCut(1_000), 100)
      val updates = RelayDiffer("a1", maxMessageBytes = 4_096).full(relaySnapshot(views("a", "b", "c")))
      updates.dropLast(1).forAll { copy.apply(it).shouldBeTrue() }
      copy.snapshot.shouldBeNull()
      copy.apply(updates.last()).shouldBeTrue()
      copy.snapshot.shouldNotBeNull().paths.map { it.path } shouldContainExactly listOf("a", "b", "c")
    }

    "changes should replace, add, and remove paths, in a new snapshot" {
      val differ = RelayDiffer("a1")
      val copy = RelayCopy(relayCut(1_000), 100)
      copy.feed(differ.full(relaySnapshot(views("a", "b", "c"))))
      val before = copy.snapshot.shouldNotBeNull()
      copy.stateAt.shouldNotBeNull()
      val next = listOf(relayView("a", url = "http://other/m"), relayView("c"), relayView("d"))
      copy.feed(differ.changes(relaySnapshot(next)))
      val held = copy.snapshot.shouldNotBeNull()
      held.paths.map { it.path } shouldContainExactly listOf("a", "c", "d")
      held.paths.first().url shouldBe "http://other/m"
      held shouldNotBeSameInstanceAs before
    }

    "an activity change should replace the head over a kept tail" {
      val differ = RelayDiffer("a1")
      val copy = RelayCopy(relayCut(1_000), 100)
      copy.feed(differ.full(relaySnapshot(activity = relayActivity(2))))
      copy.feed(differ.changes(relaySnapshot(activity = relayActivity(3))))
      copy.snapshot.shouldNotBeNull().activity.map { it.detail } shouldContainExactly listOf("e3", "e2", "e1")
    }

    "a change before any start should be refused" {
      RelayCopy(relayCut(100), 10).apply(dashboardUpdate { change = relayChange { } }).shouldBeFalse()
    }

    "paths, and an end, before any start should be refused" {
      RelayCopy(relayCut(100), 10).apply(dashboardUpdate { paths = relayPaths { } }).shouldBeFalse()
      RelayCopy(relayCut(100), 10).apply(dashboardUpdate { end = Empty.getDefaultInstance() }).shouldBeFalse()
    }

    "a change during an unfinished full state should be refused" {
      val copy = RelayCopy(relayCut(100), 10)
      copy.apply(dashboardUpdate { start = relayStart { header = RelayCodec.header(relaySnapshot()) } }).shouldBeTrue()
      copy.apply(dashboardUpdate { change = relayChange { } }).shouldBeFalse()
    }

    "a message past the limit should be refused" {
      val big = dashboardUpdate {
        start =
        relayStart {
          header = RelayCodec.header(relaySnapshot())
          activityChangeCount = 1
        }
      }
      RelayCopy(relayCut(100), 10).apply(big).shouldBeTrue()
      val huge =
        dashboardUpdate {
          agentId = "x".repeat(RelayCodec.MAX_MESSAGE_BYTES + 1)
        }
      RelayCopy(relayCut(100), 10).apply(huge).shouldBeFalse()
    }

    "paths past maxPaths should be dropped, and the copy say it shows part of the state" {
      val copy = RelayCopy(relayCut(1_000), maxPaths = 2)
      copy.feed(RelayDiffer("a1").full(relaySnapshot(views("a", "b", "c", "d", "e"))))
      copy.snapshot.shouldNotBeNull().paths.size shouldBe 2
      copy.truncated.shouldBeTrue()
    }

    "a full state past the copy's budget should keep the rows that fit, go on, and say it shows part of the state" {
      RelayLimits.MAX_COPY_BYTES shouldBe 64L * 1024 * 1024
      val rows = views("p1", "p2", "p3", "p4", "p5", "p6")
      val rowBytes = RelayCodec.path(rows.first()).serializedSize.toLong()
      val differ = RelayDiffer("a1")
      val copy = RelayCopy(relayCut(1_000), maxPaths = 100, maxBytes = rowBytes * 4 + rowBytes / 2)
      // Every update is taken: the stream never ends over the budget, which would have the agent send it all again.
      copy.feed(differ.full(relaySnapshot(rows)))
      copy.snapshot.shouldNotBeNull().paths.map { it.path } shouldContainExactly listOf("p1", "p2", "p3", "p4")
      copy.truncated.shouldBeTrue()

      // A path removed makes room for a row that changes, and the copy still shows part of the state.
      val moved = rows.drop(1).map { if (it.path == "p5") it.copy(url = "http://other/m") else it }
      copy.feed(differ.changes(relaySnapshot(moved)))
      copy.snapshot.shouldNotBeNull().paths.map { it.path } shouldContainExactly listOf("p2", "p3", "p4", "p5")
      copy.truncated.shouldBeTrue()
    }

    "a copy within its budget should hold every row, and not say it shows part of the state" {
      val copy = RelayCopy(relayCut(1_000), 100)
      copy.feed(RelayDiffer("a1").full(relaySnapshot(views("a", "b", "c"))))
      copy.snapshot.shouldNotBeNull().paths.size shouldBe 3
      copy.truncated.shouldBeFalse()
    }

    "the feed and the settings should count against the budget beside the rows" {
      val rows = views("p1", "p2", "p3", "p4", "p5", "p6")
      val budget = RelayCodec.path(rows.first()).serializedSize.toLong() * rows.size

      fun held(snapshot: AgentSnapshot) =
        RelayCopy(relayCut(1_000), 100, maxBytes = budget).apply { feed(RelayDiffer("a1").full(snapshot)) }

      held(relaySnapshot(rows)).truncated.shouldBeFalse()
      held(relaySnapshot(rows, activity = relayActivity(3))).apply {
        truncated.shouldBeTrue()
        snapshot.shouldNotBeNull().paths.size shouldBeLessThan rows.size
      }
      held(relaySnapshot(rows, settings = relaySettings())).truncated.shouldBeTrue()
    }

    "a row should keep at most the header's history size of scrapes, and 100 of each filter's lists" {
      val many = List(300) { "pattern$it" }
      val row = relayView("a", history = 80).copy(filter = FilterView(many, many, 0, 0))
      val copy = RelayCopy(relayCut(1_000), 10)
      // relaySnapshot's history size is 50.
      copy.feed(RelayDiffer("a1").full(relaySnapshot(listOf(row))))
      copy.snapshot.shouldNotBeNull().paths.single().apply {
        history.size shouldBe 50
        filter.shouldNotBeNull().allow shouldBe many.take(RelayLimits.FILTER_PATTERNS)
        filter.shouldNotBeNull().deny.size shouldBe RelayLimits.FILTER_PATTERNS
      }

      // A history size past 100 is held as 100, as many as a row keeps.
      val big = RelayCopy(relayCut(1_000), 10)
      big.feed(RelayDiffer("a1").full(relaySnapshot(listOf(relayView("a", history = 150))).copy(pathHistorySize = 500)))
      big.snapshot.shouldNotBeNull().apply {
        pathHistorySize shouldBe RelayLimits.HISTORY
        paths.single().history.size shouldBe RelayLimits.HISTORY
      }
    }

    "a copy of limits at 0, unlimited, should keep every row and string" {
      val copy = RelayCopy(relayCut(0), maxPaths = 0)
      copy.feed(RelayDiffer("a1").full(relaySnapshot(views("a", "b", "c"), agentName = "agent-a")))
      copy.snapshot.shouldNotBeNull().apply {
        agentName shouldBe "agent-a"
        paths.map { it.path } shouldContainExactly listOf("a", "b", "c")
        paths.first().url shouldBe "http://localhost:9100/metrics"
      }
    }

    "an agent's 20,000 paths should all be held" {
      val copy = RelayCopy(relayCut(1_000), maxPaths = 20_000)
      copy.feed(RelayDiffer("a1").full(relaySnapshot((1..20_000).map { relayView("p$it", history = 5) })))
      copy.snapshot.shouldNotBeNull().paths.size shouldBe 20_000
    }

    "a feed change past the held feed should be refused" {
      val differ = RelayDiffer("a1")
      val copy = RelayCopy(relayCut(1_000), 100)
      copy.feed(differ.full(relaySnapshot(activity = relayActivity(2))))
      val bad =
        dashboardUpdate {
          change =
            relayChange {
              header = RelayCodec.header(relaySnapshot())
              activity = relayActivityChange { tailFrom = 3 }
            }
        }
      copy.apply(bad).shouldBeFalse()
      val ok =
        dashboardUpdate {
          change =
            relayChange {
              header = RelayCodec.header(relaySnapshot())
              activity = relayActivityChange { tailFrom = 2 }
            }
        }
      copy.apply(ok).shouldBeTrue()
    }

    "the held feed should keep entries of an unknown kind, which tail_from counts, and show only the known" {
      fun entry(
        kind: String,
        detail: String,
      ) = relayActivityEntry {
        this.kind = kind
        this.detail = detail
      }

      val known = AgentActivityKind.CONNECTED.name
      val copy = RelayCopy(relayCut(1_000), 100)
      val header = RelayCodec.header(relaySnapshot())
      copy.apply(
        dashboardUpdate {
          start =
            relayStart {
              this.header = header
              activity.addAll(listOf(entry(known, "one"), entry("WAT", "two"), entry(known, "three")))
            }
        },
      ).shouldBeTrue()
      copy.apply(dashboardUpdate { end = Empty.getDefaultInstance() }).shouldBeTrue()
      copy.snapshot.shouldNotBeNull().activity.map { it.detail } shouldContainExactly listOf("one", "three")

      fun change(tail: Int) =
        dashboardUpdate {
          change =
            relayChange {
              this.header = header
              activity =
                relayActivityChange {
                  head.add(entry(known, "new"))
                  tailFrom = tail
                }
            }
        }
      copy.apply(change(0)).shouldBeTrue()
      copy.snapshot.shouldNotBeNull().activity.map { it.detail } shouldContainExactly
        listOf("new", "one", "three")
      // The feed now holds four raw entries.
      copy.apply(change(5)).shouldBeFalse()
      copy.apply(change(4)).shouldBeTrue()
      copy.snapshot.shouldNotBeNull().activity.map { it.detail } shouldContainExactly listOf("new")
    }

    "a held activity entry should keep no field the proxy doesn't know, and an agent's few paths, but its count" {
      val unknown = UnknownFieldSet.newBuilder().addField(
        999,
        UnknownFieldSet.Field.newBuilder().addVarint(7).build(),
      ).build()
      val entry =
        relayActivityEntry {
          kind = AgentActivityKind.CONNECTED.name
          paths.addAll(List(300) { "p$it" })
          pathCount = 300
        }.toBuilder().setUnknownFields(unknown).build()
      entry.unknownFields.hasField(999).shouldBeTrue()
      val held = RelayDecoder.heldActivityOf(listOf(entry), relayCut(100)).single()
      held.unknownFields.asMap().isEmpty().shouldBeTrue()
      // As many as the agent's own feed names of an entry's paths.
      held.pathsList shouldContainExactly List(AgentActivityLog.MAX_SAMPLE_PATHS) { "p$it" }
      held.pathCount shouldBe 300
    }

    "a header should be held without any field the proxy doesn't know" {
      val unknown = UnknownFieldSet.newBuilder().addField(
        999,
        UnknownFieldSet.Field.newBuilder().addVarint(7).build(),
      ).build()
      val header = RelayCodec.header(relaySnapshot(discovery = relayDiscovery()))
      val dirty =
        header.toBuilder().setUnknownFields(unknown).apply {
          connectionBuilder.setUnknownFields(unknown)
          discoveryBuilder.setUnknownFields(unknown)
        }.build()
      RelayDecoder.headerOf(dirty, relayCut(100)).run {
        unknownFields.asMap().isEmpty().shouldBeTrue()
        connection.unknownFields.asMap().isEmpty().shouldBeTrue()
        discovery.unknownFields.asMap().isEmpty().shouldBeTrue()
      }
    }

    "a start without a header should be refused" {
      RelayCopy(relayCut(100), 10).apply(dashboardUpdate { start = relayStart { } }).shouldBeFalse()
    }

    "hostile retry times and send times should not throw, and a negative retry means none" {
      fun held(
        retry: Long,
        sentAt: Long,
      ): RelayCopy {
        val copy = RelayCopy(relayCut(100), 10)
        val row =
          RelayCodec.path(
            retryingView("p"),
          ).toBuilder().apply { failureBuilder.retryInMillis = retry }.build()
        val header = RelayCodec.header(relaySnapshot()).toBuilder().setSentAtMillis(sentAt).build()
        copy.apply(dashboardUpdate { start = relayStart { this.header = header } })
        copy.apply(dashboardUpdate { paths = relayPaths { paths.add(row) } })
        copy.apply(dashboardUpdate { end = Empty.getDefaultInstance() })
        return copy
      }
      held(
        Long.MAX_VALUE,
        1L,
      ).snapshot.shouldNotBeNull().paths.single().failure.shouldNotBeNull().retryAt.shouldNotBeNull()
      held(
        -5L,
        Long.MAX_VALUE,
      ).snapshot.shouldNotBeNull().paths.single().failure.shouldNotBeNull().retryAt.shouldBeNull()
      held(0L, 1L).snapshot.shouldNotBeNull().paths.size shouldBe 1
    }

    // The skew saturates rather than wrapping around: a send time near the lowest a long holds is a skew far into
    // the future, and the agent's times are clamped there, not wrapped to the far past.
    "a send time near the lowest a long holds should put the agent's times in the far future" {
      val copy = RelayCopy(relayCut(1_000), 10)
      val header = RelayCodec.header(relaySnapshot()).toBuilder().setSentAtMillis(Long.MIN_VALUE + 5).build()
      val row = RelayCodec.path(relayView("a").copy(history = listOf(relayScrape())))
      copy.apply(dashboardUpdate { start = relayStart { this.header = header } }).shouldBeTrue()
      copy.apply(dashboardUpdate { paths = relayPaths { paths.add(row) } }).shouldBeTrue()
      copy.apply(dashboardUpdate { end = Empty.getDefaultInstance() }).shouldBeTrue()
      copy.snapshot.shouldNotBeNull().paths.single().history.single().at shouldBeGreaterThan Clock.System.now()
    }

    "a change without a header should keep the last header, and still apply its paths" {
      val differ = RelayDiffer("a1")
      val copy = RelayCopy(relayCut(1_000), 10)
      copy.feed(differ.full(relaySnapshot(views("a"), agentName = "kept")))
      val change =
        differ.changes(relaySnapshot(views("a", "b"), agentName = "kept")).single().change
          .toBuilder()
          .clearHeader()
          .build()
      copy.apply(dashboardUpdate { this.change = change }).shouldBeTrue()
      val held = copy.snapshot.shouldNotBeNull()
      held.agentName shouldBe "kept"
      held.paths.map { it.path } shouldContainExactly listOf("a", "b")
    }

    "an over-long endpoint list should be capped" {
      val copy = RelayCopy(relayCut(100), 10)
      val header =
        RelayCodec.header(relaySnapshot()).toBuilder().apply {
          connectionBuilder.clearEndpoints().addAllEndpoints(List(5_000) { relayEndpoint { spec = "e$it" } })
        }.build()
      copy.apply(dashboardUpdate { start = relayStart { this.header = header } }).shouldBeTrue()
      copy.apply(dashboardUpdate { end = Empty.getDefaultInstance() }).shouldBeTrue()
      copy.snapshot.shouldNotBeNull().connection.endpoints.size shouldBe RelayLimits.LIST
    }

    "strings should be cut to maxFieldLength" {
      val copy = RelayCopy(relayCut(64), 10)
      copy.feed(RelayDiffer("a1").full(relaySnapshot(agentName = "n".repeat(5_000))))
      copy.snapshot.shouldNotBeNull().agentName.length shouldBe 64
    }

    "agent times should be shifted by the clock skew" {
      val clock = UpdateClock(skewMillis = 10_000L)
      val copy = RelayCopy(relayCut(1_000), 10, clock)
      val sent = relaySnapshot(views("a").map { it.copy(history = listOf(relayScrape())) })
      copy.feed(RelayDiffer("a1").full(sent), clock)
      val held = copy.snapshot.shouldNotBeNull()
      held.paths.single().history.single().at shouldBe relayAt + 10.seconds
      held.connection.since shouldBe relayAt + 10.seconds
    }
  }
}

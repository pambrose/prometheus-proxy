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
import io.prometheus.grpc.dashboardUpdate
import io.prometheus.agent.AgentActivityKind
import io.prometheus.grpc.relayEndpoint
import io.prometheus.grpc.relayActivityChange
import io.prometheus.grpc.relayActivityEntry
import io.prometheus.grpc.relayChange
import io.prometheus.grpc.relayPaths
import io.prometheus.grpc.relayStart
import io.prometheus.grpc.RelayPath
import io.prometheus.grpc.DashboardUpdate
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark

class RelayCopyTest : StringSpec() {
  private fun views(vararg names: String) = names.map { relayView(it) }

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

    "a change, paths, or an end before any start, or a start without a header, should be refused" {
      listOf(
        dashboardUpdate { change = relayChange { } },
        dashboardUpdate { paths = relayPaths { } },
        dashboardUpdate { end = Empty.getDefaultInstance() },
        dashboardUpdate { start = relayStart { } },
      ).forAll { RelayCopy(relayCut(100), 10).apply(it).shouldBeFalse() }
    }

    "a change during an unfinished full state should be refused" {
      val copy = RelayCopy(relayCut(100), 10)
      copy.apply(dashboardUpdate { start = relayStart { header = RelayCodec.header(relaySnapshot()) } }).shouldBeTrue()
      copy.apply(dashboardUpdate { change = relayChange { } }).shouldBeFalse()
    }

    "a message past the limit should be refused" {
      val start = relayStart {
        header = RelayCodec.header(relaySnapshot())
        activityChangeCount = 1
      }
      RelayCopy(relayCut(100), 10).apply(dashboardUpdate { this.start = start }).shouldBeTrue()
      val huge = dashboardUpdate { agentId = "x".repeat(RelayCodec.MAX_MESSAGE_BYTES + 1) }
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

    "a copy of limits at 0 should keep every row, and an agent's longest strings whole" {
      val longest = RelayLimits.TEXT
      val path = "p".repeat(longest)
      val url = "http://host/" + "u".repeat(longest - 12)
      val labels = """{"k":"${"v".repeat(longest - 8)}"}"""
      listOf(url, labels).forAll { it.length shouldBe longest }
      val copy = RelayCopy(relayCut(0), maxPaths = 0)
      val rows = views("a", "b", "c") + relayView(path, url).copy(name = "n".repeat(longest), labels = labels)
      copy.feed(RelayDiffer("a1").full(relaySnapshot(rows, agentName = "agent-a")))
      copy.snapshot.shouldNotBeNull().apply {
        agentName shouldBe "agent-a"
        paths.map { it.path } shouldContainExactly listOf("a", "b", "c", path)
        paths.first().url shouldBe "http://localhost:9100/metrics"
        paths.last().url shouldBe url
        paths.last().name.length shouldBe longest
        paths.last().labels shouldBe labels
      }
    }

    "a hostile agent's strings should be cut to 4,096 characters with limits at 0, and a longer path's row dropped" {
      // As long as a message allows, which a hostile agent sends uncut.
      val long = "h".repeat(RelayCodec.MAX_MESSAGE_BYTES - 1_024)

      // A paths update of row "a" as [block] changes it.
      fun row(block: RelayPath.Builder.() -> Unit): DashboardUpdate {
        val row = RelayCodec.path(relayView("a")).toBuilder().apply(block).build()
        return dashboardUpdate { paths = relayPaths { paths.add(row) } }
      }

      val header = RelayCodec.header(relaySnapshot()).toBuilder().setAgentName(long).build()
      val updates =
        listOf(
          dashboardUpdate { start = relayStart { this.header = header } },
          row { url = "http://host/$long" },
          row {
            path = "b"
            labels = long
          },
          row {
            path = "c"
            name = long
          },
          row { path = long },
          dashboardUpdate { end = Empty.getDefaultInstance() },
        )
      updates.forAll { it.serializedSize shouldBeLessThan RelayCodec.MAX_MESSAGE_BYTES }
      val copy = RelayCopy(relayCut(0), maxPaths = 0)
      copy.feed(updates)
      copy.snapshot.shouldNotBeNull().apply {
        agentName.length shouldBe RelayLimits.TEXT
        paths.map { it.path } shouldContainExactly listOf("a", "b", "c")
        paths[0].url.length shouldBe RelayLimits.TEXT
        paths[1].labels.length shouldBe RelayLimits.TEXT
        paths[2].name.length shouldBe RelayLimits.TEXT
      }
    }

    "a hostile feed grown a change at a time should hold at most 4,096 characters of each string, with limits at 0" {
      val copy = RelayCopy(relayCut(0), maxPaths = 0)
      copy.feed(RelayDiffer("a1").full(relaySnapshot()))
      // An entry whose path and group are as long as a message allows, the head of a change over the whole feed.
      val long = "h".repeat(RelayCodec.MAX_MESSAGE_BYTES / 2 - 1_024)
      val change =
        dashboardUpdate {
          change =
            relayChange {
              activity =
                relayActivityChange {
                  head.add(
                    relayActivityEntry {
                      kind = AgentActivityKind.CONNECTED.name
                      paths.add(long)
                      group = long
                    },
                  )
                  tailFrom = 0
                }
            }
        }
      change.serializedSize shouldBeLessThan RelayCodec.MAX_MESSAGE_BYTES
      repeat(RelayLimits.FEED + 10) { copy.apply(change).shouldBeTrue() }
      copy.snapshot.shouldNotBeNull().activity.apply {
        size shouldBe RelayLimits.FEED
        forAll {
          it.paths.single().length shouldBe RelayLimits.TEXT
          it.group.length shouldBe RelayLimits.TEXT
        }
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

    "hostile retry times and send times should not throw, and a negative retry means none" {
      // The path's retry mark, as the copy holds it, when the agent sends [retry] and [sentAt].
      fun retryAt(
        retry: Long,
        sentAt: Long,
      ): TimeMark? {
        val copy = RelayCopy(relayCut(100), 10)
        val row = RelayCodec.path(retryingView("p")).toBuilder().apply { failureBuilder.retryInMillis = retry }.build()
        val header = RelayCodec.header(relaySnapshot()).toBuilder().setSentAtMillis(sentAt).build()
        copy.apply(dashboardUpdate { start = relayStart { this.header = header } })
        copy.apply(dashboardUpdate { paths = relayPaths { paths.add(row) } })
        copy.apply(dashboardUpdate { end = Empty.getDefaultInstance() })
        return copy.snapshot.shouldNotBeNull().paths.single().failure.shouldNotBeNull().retryAt
      }
      retryAt(retry = Long.MAX_VALUE, sentAt = 1L).shouldNotBeNull()
      retryAt(retry = -5L, sentAt = Long.MAX_VALUE).shouldBeNull()
      retryAt(retry = 0L, sentAt = 1L).shouldNotBeNull()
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

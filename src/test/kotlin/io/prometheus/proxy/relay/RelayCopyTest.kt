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
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.prometheus.agent.dashboard.AgentSnapshot
import io.prometheus.agent.dashboard.FilterView
import io.prometheus.agent.relay.RelayCodec
import io.prometheus.agent.relay.RelayDiffer
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.dashboardUpdate
import io.prometheus.agent.AgentActivityKind
import io.prometheus.agent.AgentActivityLog
import io.prometheus.grpc.relayEndpoint
import io.prometheus.grpc.relayActivityChange
import io.prometheus.grpc.relayActivityEntry
import io.prometheus.grpc.relayChange
import io.prometheus.grpc.relayPaths
import io.prometheus.grpc.relayStart
import io.prometheus.grpc.RelayPath
import io.prometheus.grpc.relayFilter
import io.prometheus.grpc.relayPath
import io.prometheus.grpc.relayScrape
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark

class RelayCopyTest : StringSpec() {
  private fun views(vararg names: String) = names.map { relayView(it) }

  // What a copy holds of one of [relayActivity]'s entries, which are all of one size.
  private val entryBytes = RelayFootprint.entry(RelayCodec.activity(relayActivity(1)).single())

  // What the proxy's total leaves a copy: [room], with no other copy to let go of.
  private fun allowanceOf(room: Long) = mockk<RelayAllowance>(relaxed = true) { every { room() } returns room }

  // A change of the agent's feed alone: [head] over its feed from [tailFrom], with no header, which keeps the last.
  private fun feedChange(
    tailFrom: Int,
    vararg head: Int,
  ) = dashboardUpdate {
    change =
      relayChange {
        activity =
          relayActivityChange {
            this.head.addAll(RelayCodec.activity(head.flatMap { relayActivity(it).take(1) }))
            this.tailFrom = tailFrom
          }
      }
  }

  // The copy holds part of [rows], all within its budget on the wire, as the proxy once counted them, and as much of
  // them as the budget allows, as the proxy now counts them.
  private fun RelayCopy.shouldHoldPartOf(rows: List<RelayPath>) {
    rows.sumOf { it.serializedSize.toLong() } shouldBeLessThan RelayLimits.MAX_COPY_BYTES
    truncated.shouldBeTrue()
    bytes shouldBeLessThanOrEqual RelayLimits.MAX_COPY_BYTES
    val held = snapshot.shouldNotBeNull().paths
    held.size shouldBeLessThan rows.size
    // Full: the next row, of about the same size as the last, didn't fit.
    bytes shouldBeGreaterThan RelayLimits.MAX_COPY_BYTES - 2 * RelayFootprint.row(held.last())
  }

  init {
    "the copy should show nothing until a full state ends, then the whole of it" {
      val copy = RelayCopy(relayCut(1_000), 100)
      val updates = RelayDiffer("a1", maxMessageBytes = 4_096).full(relaySnapshot(views("a", "b", "c")))
      updates.dropLast(1).forAll { copy.apply(it).shouldBeTrue() }
      copy.snapshot.shouldBeNull()
      copy.apply(updates.last()).shouldBeTrue()
      copy.snapshot.shouldNotBeNull().paths.map { it.path } shouldContainExactly ["a", "b", "c"]
    }

    "changes should replace, add, and remove paths, in a new snapshot" {
      val differ = RelayDiffer("a1")
      val copy = RelayCopy(relayCut(1_000), 100)
      copy.feed(differ.full(relaySnapshot(views("a", "b", "c"))))
      val before = copy.snapshot.shouldNotBeNull()
      copy.stateAt.shouldNotBeNull()
      val next = [relayView("a", url = "http://other/m"), relayView("c"), relayView("d")]
      copy.feed(differ.changes(relaySnapshot(next)))
      val held = copy.snapshot.shouldNotBeNull()
      held.paths.map { it.path } shouldContainExactly ["a", "c", "d"]
      held.paths.first().url shouldBe "http://other/m"
      held shouldNotBeSameInstanceAs before
    }

    "an activity change should replace the head over a kept tail" {
      val differ = RelayDiffer("a1")
      val copy = RelayCopy(relayCut(1_000), 100)
      copy.feed(differ.full(relaySnapshot(activity = relayActivity(2))))
      copy.feed(differ.changes(relaySnapshot(activity = relayActivity(3))))
      copy.snapshot.shouldNotBeNull().activity.map { it.detail } shouldContainExactly ["e3", "e2", "e1"]
    }

    // A full feed drops its oldest line for each new one, and the copy kept the rest of its own feed under each new
    // line, growing by a line each time to RelayLimits.FEED, lines the agent had dropped.
    "the copy's feed should be the agent's after each new line of a full feed" {
      val clock = TestClock()
      val log = AgentActivityLog(capacity = 2, clock, clock.ticks)

      // A line of its own: later than a burst joins, and unlike the last.
      fun record(n: Int) {
        clock.advance(10.seconds)
        log.record(AgentActivityKind.PATH_REGISTERED, path = "p$n", detail = "e$n")
      }

      fun agent() = log.snapshot().let { relaySnapshot(activity = it.entries, changeCount = it.changeCount) }
      record(1)
      record(2)
      val differ = RelayDiffer("a1")
      val copy = RelayCopy(relayCut(1_000), 100)
      copy.feed(differ.full(agent()))
      for (n in 3..6) {
        record(n)
        copy.feed(differ.changes(agent()))
        copy.snapshot.shouldNotBeNull().activity.map { it.detail } shouldContainExactly ["e$n", "e${n - 1}"]
        copy.truncated.shouldBeFalse()
      }
    }

    // As an agent before tail_count sends a change, its 0.
    "a feed change without a tail count should keep the rest of the held feed" {
      val copy = RelayCopy(relayCut(1_000), 100)
      copy.feed(RelayDiffer("a1").full(relaySnapshot(activity = relayActivity(2))))
      copy.apply(feedChange(0, 3)).shouldBeTrue()
      copy.snapshot.shouldNotBeNull().activity.map { it.detail } shouldContainExactly ["e3", "e2", "e1"]
      copy.apply(feedChange(1, 4)).shouldBeTrue()
      copy.snapshot.shouldNotBeNull().activity.map { it.detail } shouldContainExactly ["e4", "e2", "e1"]
    }

    "a change, paths, or an end before any start, or a start without a header, should be refused" {
      [
        dashboardUpdate { change = relayChange { } },
        dashboardUpdate { paths = relayPaths { } },
        dashboardUpdate { end = Empty.getDefaultInstance() },
        dashboardUpdate { start = relayStart { } },
      ].forAll { RelayCopy(relayCut(100), 10).apply(it).shouldBeFalse() }
    }

    "a change during an unfinished full state should be refused" {
      val copy = RelayCopy(relayCut(100), 10)
      copy.apply(dashboardUpdate { start = relayStart { header = RelayCodec.header(relaySnapshot()) } }).shouldBeTrue()
      copy.apply(dashboardUpdate { change = relayChange { } }).shouldBeFalse()
    }

    // The rows of a full state being built, one byte past the limit and then at it: the first is refused, holding
    // nothing, and the second taken.
    "a message past the limit should be refused, and one at the limit taken" {
      val copy = RelayCopy(relayCut(100), 10)
      copy.apply(dashboardUpdate { start = relayStart { header = RelayCodec.header(relaySnapshot()) } }).shouldBeTrue()

      fun row(
        path: String,
        bytes: Int,
      ): DashboardUpdate {
        fun sized(urlChars: Int) =
          dashboardUpdate {
            paths =
              relayPaths {
                paths +=
                  relayPath {
                    this.path = path
                    url = "x".repeat(urlChars)
                  }
              }
          }
        return sized(bytes).let { sized(bytes - (it.serializedSize - bytes)) }.also { it.serializedSize shouldBe bytes }
      }
      copy.apply(row("past", RelayCodec.MAX_MESSAGE_BYTES + 1)).shouldBeFalse()
      copy.apply(row("at", RelayCodec.MAX_MESSAGE_BYTES)).shouldBeTrue()
      copy.apply(dashboardUpdate { end = Empty.getDefaultInstance() }).shouldBeTrue()
      copy.snapshot.shouldNotBeNull().paths.map { it.path } shouldContainExactly ["at"]
    }

    "paths past maxPaths should be dropped, and the copy say it shows part of the state" {
      val copy = RelayCopy(relayCut(1_000), maxPaths = 2)
      copy.feed(RelayDiffer("a1").full(relaySnapshot(views("a", "b", "c", "d", "e"))))
      copy.snapshot.shouldNotBeNull().paths.size shouldBe 2
      copy.truncated.shouldBeTrue()
      copy.partial shouldBe RelayCopy.Partial.TOO_LARGE
    }

    // A row the copy holds already is counted at the cap: counted as a new path, each change to a row of an agent with
    // maxPaths paths would drop it.
    "a changed row of a copy at its path cap should replace the one held" {
      val differ = RelayDiffer("a1")
      val copy = RelayCopy(relayCut(1_000), maxPaths = 2)
      copy.feed(differ.full(relaySnapshot(views("a", "b"))))
      copy.feed(differ.changes(relaySnapshot([relayView("a", url = "http://moved/m"), relayView("b")])))
      copy.snapshot.shouldNotBeNull().paths.associate { it.path to it.url } shouldBe
        mapOf("a" to "http://moved/m", "b" to relayView("b").url)
      copy.partial.shouldBeNull()
      copy.truncated.shouldBeFalse()
    }

    "a full state past the copy's budget should keep the rows that fit, go on, and say it shows part of the state" {
      RelayLimits.MAX_COPY_BYTES shouldBe 64L * 1024 * 1024
      val rows = views("p1", "p2", "p3", "p4", "p5", "p6")
      val rowBytes = RelayFootprint.row(rows.first())
      val differ = RelayDiffer("a1")
      val copy = RelayCopy(relayCut(1_000), maxPaths = 100, maxBytes = relayBaseBytes() + rowBytes * 4 + rowBytes / 2)
      // Every update is taken: the stream never ends over the budget, which would have the agent send it all again.
      copy.feed(differ.full(relaySnapshot(rows)))
      copy.snapshot.shouldNotBeNull().paths.map { it.path } shouldContainExactly ["p1", "p2", "p3", "p4"]
      copy.partial shouldBe RelayCopy.Partial.TOO_LARGE
      copy.bytes shouldBe relayBaseBytes() + rowBytes * 4

      // A path removed makes room for a row that changes, and the copy still shows part of the state.
      val moved = rows.drop(1).map { if (it.path == "p5") it.copy(url = "http://other/m") else it }
      copy.feed(differ.changes(relaySnapshot(moved)))
      copy.snapshot.shouldNotBeNull().paths.map { it.path } shouldContainExactly ["p2", "p3", "p4", "p5"]
      copy.truncated.shouldBeTrue()
    }

    // The agent can't know the proxy's limit on a path: such a row, which the proxy refuses to register, is the one
    // the agent's page shows refused, and the copy left it out and still said it showed the whole state.
    "a row whose path is past maxPathLength should be dropped, and the copy say it shows part of the state" {
      val maxPathLength = 512
      val cut = RelayCut(RelayFieldLimits.of(1_000, maxPathLength, 1_000, 1_000))
      val long = "p".repeat(maxPathLength + 1)
      val differ = RelayDiffer("a1")

      val full = RelayCopy(cut, 100)
      full.feed(differ.full(relaySnapshot(views("a", long))))
      full.snapshot.shouldNotBeNull().paths.map { it.path } shouldContainExactly ["a"]
      full.partial shouldBe RelayCopy.Partial.TOO_LARGE

      // One that comes in a change says so too, and a change that refuses it again shows nothing new.
      val changed = RelayCopy(cut, 100)
      changed.feed(differ.full(relaySnapshot(views("a"))))
      changed.truncated.shouldBeFalse()
      changed.feed(differ.changes(relaySnapshot(views("a", long))))
      changed.snapshot.shouldNotBeNull().paths.map { it.path } shouldContainExactly ["a"]
      changed.partial shouldBe RelayCopy.Partial.TOO_LARGE
      val revision = changed.revision
      changed.apply(dashboardUpdate { change = relayChange { paths += relayPath { path = long } } }).shouldBeTrue()
      changed.revision shouldBe revision

      // A path at the limit is held.
      RelayCopy(cut, 100).apply {
        feed(differ.full(relaySnapshot(views("p".repeat(maxPathLength)))))
        snapshot.shouldNotBeNull().paths.size shouldBe 1
        truncated.shouldBeFalse()
      }
    }

    "a copy within its budget should hold every row, and not say it shows part of the state" {
      val copy = RelayCopy(relayCut(1_000), 100)
      copy.feed(RelayDiffer("a1").full(relaySnapshot(views("a", "b", "c"))))
      copy.snapshot.shouldNotBeNull().paths.size shouldBe 3
      copy.truncated.shouldBeFalse()
      copy.partial.shouldBeNull()
    }

    "a copy cut by its own limits and by the proxy's total should name its own limits" {
      val rows = views("a", "b", "c")
      val rowBytes = RelayFootprint.row(rows.first())
      // Room in the proxy's total for one row and one entry of the feed; in the copy's own limits, for one row.
      val allowance = allowanceOf(relayBaseBytes() + rowBytes + entryBytes + entryBytes / 2)
      val differ = RelayDiffer("a1")
      val copy = RelayCopy(relayCut(1_000), maxPaths = 1)
      differ.full(relaySnapshot(rows)).forAll { copy.apply(it, allowance).shouldBeTrue() }
      copy.partial shouldBe RelayCopy.Partial.TOO_LARGE

      differ.changes(relaySnapshot(rows, activity = relayActivity(3))).forAll {
        copy.apply(it, allowance).shouldBeTrue()
      }
      copy.snapshot.shouldNotBeNull().apply {
        paths.map { it.path } shouldContainExactly ["a"]
        activity.map { it.detail } shouldContainExactly ["e3"]
      }
      copy.partial shouldBe RelayCopy.Partial.TOO_LARGE
    }

    "a feed cut by the proxy's total alone should name the total" {
      val allowance = allowanceOf(relayBaseBytes() + entryBytes + entryBytes / 2)
      val copy = RelayCopy(relayCut(1_000), maxPaths = 100)
      RelayDiffer("a1").full(relaySnapshot(activity = relayActivity(3))).forAll {
        copy.apply(it, allowance).shouldBeTrue()
      }
      copy.snapshot.shouldNotBeNull().activity.map { it.detail } shouldContainExactly ["e3"]
      copy.partial shouldBe RelayCopy.Partial.TOTAL_FULL
    }

    "the feed and the settings should count against the budget beside the rows" {
      val rows = views("p1", "p2", "p3", "p4", "p5", "p6")
      val budget = relayBaseBytes() + rows.sumOf { RelayFootprint.row(it) }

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
      copy.feed(RelayDiffer("a1").full(relaySnapshot([row])))
      copy.snapshot.shouldNotBeNull().paths.single().apply {
        history.size shouldBe 50
        filter.shouldNotBeNull().allow shouldBe many.take(RelayLimits.FILTER_PATTERNS)
        filter.shouldNotBeNull().deny.size shouldBe RelayLimits.FILTER_PATTERNS
      }

      // A history size past 100 is held as 100, as many as a row keeps.
      val big = RelayCopy(relayCut(1_000), 10)
      big.feed(RelayDiffer("a1").full(relaySnapshot([relayView("a", history = 150)]).copy(pathHistorySize = 500)))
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
      [url, labels].forAll { it.length shouldBe longest }
      val copy = RelayCopy(relayCut(0), maxPaths = 0)
      val rows = views("a", "b", "c") + relayView(path, url).copy(name = "n".repeat(longest), labels = labels)
      copy.feed(RelayDiffer("a1").full(relaySnapshot(rows, agentName = "agent-a")))
      copy.snapshot.shouldNotBeNull().apply {
        agentName shouldBe "agent-a"
        paths.map { it.path } shouldContainExactly ["a", "b", "c", path]
        paths.first().url shouldBe "http://localhost:9100/metrics"
        paths.last().url shouldBe url
        paths.last().name.length shouldBe longest
        paths.last().labels shouldBe labels
      }
    }

    "a hostile agent's strings should be cut to 4,096 characters with limits at 0, and a longer path's row dropped" {
      // As long as a message allows, which a hostile agent sends uncut.
      val long = "h".repeat(RelayCodec.MAX_MESSAGE_BYTES - 1_024)

      // Row "a" as [block] changes it.
      fun row(block: RelayPath.Builder.() -> Unit): RelayPath =
        RelayCodec.path(relayView("a")).toBuilder().apply(block).build()

      val header = RelayCodec.header(relaySnapshot()).toBuilder().setAgentName(long).build()
      val updates =
        fullStateUpdates(
          header,
          [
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
          ],
        )
      updates.forAll { it.serializedSize shouldBeLessThan RelayCodec.MAX_MESSAGE_BYTES }
      val copy = RelayCopy(relayCut(0), maxPaths = 0)
      copy.feed(updates)
      copy.snapshot.shouldNotBeNull().apply {
        agentName.length shouldBe RelayLimits.TEXT
        paths.map { it.path } shouldContainExactly ["a", "b", "c"]
        paths[0].url.length shouldBe RelayLimits.TEXT
        paths[1].labels.length shouldBe RelayLimits.TEXT
        paths[2].name.length shouldBe RelayLimits.TEXT
      }
      copy.partial shouldBe RelayCopy.Partial.TOO_LARGE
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

    "an honest agent at the defaults, 20,000 paths of 20 scrapes and a full feed, should be held whole, with room" {
      val copy = RelayCopy(relayCut(0), maxPaths = 20_000)
      copy.feed(RelayDiffer("a1").full(honestSnapshot()))
      copy.truncated.shouldBeFalse()
      copy.snapshot.shouldNotBeNull().apply {
        paths.size shouldBe 20_000
        paths.forAll { it.history.size shouldBe 20 }
        activity.size shouldBe RelayLimits.FEED
      }
      // About 50 MiB of the 64.
      copy.bytes shouldBeLessThan RelayLimits.MAX_COPY_BYTES * 4 / 5
    }

    "a hostile agent's rows of bare paths should end truncated, within the budget, with limits at 0" {
      // Far fewer than the 11 million the wire's count of 64 MiB let through, which held about 2.7 GiB.
      val rows = (0 until 600_000).map { relayPath { path = it.toString(36) } }
      rows.sumOf { it.serializedSize.toLong() } shouldBeLessThan RelayLimits.MAX_COPY_BYTES / 10
      hostileCopy(rows).shouldHoldPartOf(rows)
    }

    "a hostile agent's rows of 100 tiny scrapes, each its own run of the strip, should end truncated, within budget" {
      val rows =
        (0 until 12_000).map {
          relayPath {
            path = "p$it"
            history.addAll(List(RelayLimits.HISTORY) { i -> relayScrape { if (i % 2 == 0) statusCode = 200 } })
          }
        }
      val copy = hostileCopy(rows)
      copy.shouldHoldPartOf(rows)
      copy.snapshot.shouldNotBeNull().paths.forAll { it.history.size shouldBe RelayLimits.HISTORY }
    }

    "a hostile agent's rows of 200 tiny filter patterns should end truncated, within the budget" {
      val rows =
        (0 until 12_000).map {
          relayPath {
            path = "p$it"
            filter =
              relayFilter {
                allow.addAll(List(RelayLimits.FILTER_PATTERNS) { "a" })
                deny.addAll(List(RelayLimits.FILTER_PATTERNS) { "d" })
              }
          }
        }
      val copy = hostileCopy(rows)
      copy.shouldHoldPartOf(rows)
      copy.snapshot.shouldNotBeNull().paths.forAll { it.filter.shouldNotBeNull().deny.size shouldBe 100 }
    }

    "a full state's feed past what the budget leaves should hold its newest entries, and say it shows part" {
      val snapshot = relaySnapshot(activity = relayActivity(5))
      val copy = RelayCopy(relayCut(1_000), 100, maxBytes = relayBaseBytes() + entryBytes * 2 + entryBytes / 2)
      copy.feed(RelayDiffer("a1").full(snapshot))
      copy.snapshot.shouldNotBeNull().activity.map { it.detail } shouldContainExactly ["e5", "e4"]
      copy.partial shouldBe RelayCopy.Partial.TOO_LARGE
      copy.bytes shouldBe relayBaseBytes() + entryBytes * 2
    }

    "a feed that grows after the rows are held should keep its newest entries within the budget, and take each change" {
      val rows = views("p1", "p2", "p3")
      val maxBytes = relayBaseBytes() + rows.sumOf { RelayFootprint.row(it) } + entryBytes * 3 + entryBytes / 2
      val differ = RelayDiffer("a1")
      val copy = RelayCopy(relayCut(1_000), 100, maxBytes = maxBytes)
      copy.feed(differ.full(relaySnapshot(rows, activity = relayActivity(2))))
      copy.truncated.shouldBeFalse()

      // The feed grows past the room the rows leave: its oldest entries go, never a row, and the copy says so.
      copy.feed(differ.changes(relaySnapshot(rows, activity = relayActivity(5))))
      copy.bytes shouldBeLessThanOrEqual maxBytes
      copy.truncated.shouldBeTrue()
      copy.snapshot.shouldNotBeNull().apply {
        paths.size shouldBe 3
        activity.map { it.detail } shouldContainExactly ["e5", "e4", "e3"]
      }
      copy.feed(differ.changes(relaySnapshot(rows, activity = relayActivity(6))))
      copy.bytes shouldBeLessThanOrEqual maxBytes
      copy.snapshot.shouldNotBeNull().activity.map { it.detail } shouldContainExactly ["e6", "e5", "e4"]

      // The agent's feed has six entries, of which the copy holds three: a change keeping its fifth on is taken, and
      // its held part shown, and then one keeping more than the three the agent's feed has left refused.
      copy.apply(feedChange(4, 7)).shouldBeTrue()
      copy.snapshot.shouldNotBeNull().activity.map { it.detail } shouldContainExactly ["e7"]
      // Held whole, but still short of the agent's feed, for the reason it was cut.
      copy.partial shouldBe RelayCopy.Partial.TOO_LARGE
      copy.apply(feedChange(4, 8)).shouldBeFalse()

      // With the rows gone, a feed that fits is held whole, and the copy shows all of the state again.
      val removing =
        dashboardUpdate {
          change =
            relayChange {
              removedPaths.addAll(["p1", "p2", "p3"])
              activity = relayActivityChange { tailFrom = -1 }
            }
        }
      copy.apply(removing).shouldBeTrue()
      copy.apply(feedChange(-1, 3, 2, 1)).shouldBeTrue()
      copy.snapshot.shouldNotBeNull().activity.map { it.detail } shouldContainExactly ["e3", "e2", "e1"]
      copy.truncated.shouldBeFalse()
    }

    "a header that grows past what's left should let go of the feed's oldest entries, then of the last rows" {
      val rows = views("p1", "p2", "p3", "p4")
      val maxBytes = relayBaseBytes() + rows.sumOf { RelayFootprint.row(it) } + entryBytes * 3
      val copy = RelayCopy(relayCut(1_000), 100, maxBytes = maxBytes)
      copy.feed(RelayDiffer("a1").full(relaySnapshot(rows, activity = relayActivity(3))))
      copy.truncated.shouldBeFalse()

      // A header of [endpoints] more endpoints than the one it had.
      fun grown(endpoints: Int) =
        dashboardUpdate {
          change =
            relayChange {
              header =
                RelayCodec.header(relaySnapshot()).toBuilder().apply {
                  connectionBuilder.addAllEndpoints(List(endpoints) { relayEndpoint { spec = "e$it" } })
                }.build()
            }
        }

      // An endpoint more takes less than the feed holds, so only its oldest entries go.
      RelayFootprint.HEADER_ELEMENT shouldBeLessThan entryBytes * 3
      copy.apply(grown(1)).shouldBeTrue()
      copy.bytes shouldBeLessThanOrEqual maxBytes
      copy.partial shouldBe RelayCopy.Partial.TOO_LARGE
      copy.snapshot.shouldNotBeNull().apply {
        paths.size shouldBe 4
        activity.size shouldBeLessThan 3
        activity.map { it.detail } shouldContainExactly ["e3", "e2", "e1"].take(activity.size)
      }

      // Enough more to take more than the whole feed take the rest of it, and then the last rows.
      val endpointBytes = RelayFootprint.HEADER_ELEMENT + RelayFootprint.text("e0")
      val more = (entryBytes * 3 / endpointBytes + 2).toInt()
      copy.apply(grown(more)).shouldBeTrue()
      copy.bytes shouldBeLessThanOrEqual maxBytes
      copy.snapshot.shouldNotBeNull().apply {
        connection.endpoints.size shouldBe more + 1
        activity.shouldBeEmpty()
        paths.size shouldBeLessThan 4
        paths.map { it.path } shouldContainExactly ["p1", "p2", "p3"].take(paths.size)
      }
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
              activity.addAll([entry(known, "one"), entry("WAT", "two"), entry(known, "three")])
            }
        },
      ).shouldBeTrue()
      copy.apply(dashboardUpdate { end = Empty.getDefaultInstance() }).shouldBeTrue()
      copy.snapshot.shouldNotBeNull().activity.map { it.detail } shouldContainExactly ["one", "three"]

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
        ["new", "one", "three"]
      // The feed now holds four raw entries.
      copy.apply(change(5)).shouldBeFalse()
      copy.apply(change(4)).shouldBeTrue()
      copy.snapshot.shouldNotBeNull().activity.map { it.detail } shouldContainExactly ["new"]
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
      val row = RelayCodec.path(relayView("a").copy(history = [relayScrape()]))
      copy.feed(fullStateUpdates(header, [row]))
      copy.snapshot.shouldNotBeNull().paths.single().history.single().at shouldBeGreaterThan Clock.System.now()
    }

    // An agent sending changes in a loop had the copy build a snapshot of all its paths at each one, and every page of
    // it pushed (December 4 audit, #2): a change that changes nothing shows nothing new, and a snapshot is built once
    // for each change shown, when it's read.
    "a change that changes nothing should show nothing new, and a snapshot be built only when read" {
      val differ = RelayDiffer("a1")
      val copy = RelayCopy(relayCut(1_000), 10)
      copy.feed(differ.full(relaySnapshot(views("a", "b"))))
      val shown = copy.snapshot.shouldNotBeNull()
      val revision = copy.revision
      val same = relayPath { path = "a" }

      copy.apply(dashboardUpdate { change = relayChange { } }).shouldBeTrue()
      copy.apply(dashboardUpdate { change = relayChange { removedPaths += "nowhere" } }).shouldBeTrue()
      copy.apply(dashboardUpdate { change = relayChange { paths += same } }).shouldBeTrue()
      copy.apply(dashboardUpdate { change = relayChange { paths += same } }).shouldBeTrue()
      copy.revision shouldBe revision + 1
      val changed = copy.snapshot.shouldNotBeNull()
      changed shouldNotBeSameInstanceAs shown
      changed.paths.first().url shouldBe ""
      copy.snapshot shouldBeSameInstanceAs changed

      copy.apply(dashboardUpdate { change = relayChange { removedPaths += "b" } }).shouldBeTrue()
      copy.revision shouldBe revision + 2
      copy.snapshot.shouldNotBeNull().paths.map { it.path } shouldContainExactly ["a"]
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
      held.paths.map { it.path } shouldContainExactly ["a", "b"]
    }

    "an over-long endpoint list should be capped" {
      val copy = RelayCopy(relayCut(100), 10)
      val header =
        RelayCodec.header(relaySnapshot()).toBuilder().apply {
          connectionBuilder.clearEndpoints().addAllEndpoints(List(5_000) { relayEndpoint { spec = "e$it" } })
        }.build()
      copy.feed(fullStateUpdates(header, []))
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
      val sent = relaySnapshot(views("a").map { it.copy(history = [relayScrape()]) })
      copy.feed(RelayDiffer("a1").full(sent), clock)
      val held = copy.snapshot.shouldNotBeNull()
      held.paths.single().history.single().at shouldBe relayAt + 10.seconds
      held.connection.since shouldBe relayAt + 10.seconds
    }
  }
}

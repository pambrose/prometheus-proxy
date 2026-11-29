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

package io.prometheus.agent.relay

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.prometheus.agent.AgentActivityEntry
import io.prometheus.agent.AgentActivityKind
import io.prometheus.agent.AgentScrapeRecord
import io.prometheus.agent.PathSource
import io.prometheus.agent.dashboard.AgentPathView
import io.prometheus.agent.dashboard.AgentSnapshot
import io.prometheus.agent.dashboard.ConnectionState
import io.prometheus.agent.dashboard.ConnectionView
import io.prometheus.agent.dashboard.DiscoveryView
import io.prometheus.agent.dashboard.FilterView
import io.prometheus.agent.dashboard.PathState
import io.prometheus.common.dashboard.Setting
import io.prometheus.common.dashboard.SettingsGroup
import io.prometheus.agent.AgentPathManager.RegistrationFailure
import io.prometheus.agent.ShownFailure
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

class RelayDifferTest : StringSpec() {
  private val at = Instant.fromEpochMilliseconds(1_700_000_000_000L)
  private val e1 = AgentActivityEntry(at, AgentActivityKind.entries.first(), detail = "one")
  private val e2 = AgentActivityEntry(at, AgentActivityKind.entries.first(), detail = "two")
  private val e3 = AgentActivityEntry(at, AgentActivityKind.entries.first(), detail = "three")

  private fun view(
    name: String,
    url: String = "http://localhost:9100/metrics",
    historyPerPath: Int = 0,
  ) = AgentPathView(
    path = name,
    source = PathSource.STATIC,
    url = url,
    state = PathState.REGISTERED,
    history = List(historyPerPath) { AgentScrapeRecord(200, "success", 12L, 100L, 90L, true, false, "", false, at) },
  )

  private fun snapshot(
    paths: Int = 0,
    historyPerPath: Int = 0,
    changedPath: String? = null,
    removed: String? = null,
    activity: List<AgentActivityEntry> = emptyList(),
    changeCount: Long = 0L,
  ) = AgentSnapshot(
    agentName = "agent-1",
    agentId = "A1",
    launchId = "L1",
    uptime = 90.seconds,
    backlog = 0,
    connection = ConnectionView(ConnectionState.CONNECTED, emptyList()),
    paths =
      (1..paths)
        .map { "p$it" }
        .filter { it != removed }
        .map {
          view(
            it,
            if (it ==
          changedPath
            )
          "http://other/metrics"
          else
          "http://localhost:9100/metrics",
            historyPerPath,
          )
        },
    discovery = null,
    activity = activity,
    activityChangeCount = changeCount,
  )

  init {
    "full should start, send every path in batches under the size limit, and end" {
      val updates = RelayDiffer("a1", maxMessageBytes = 4_096).full(snapshot(paths = 200))
      updates.first().hasStart().shouldBeTrue()
      updates.last().hasEnd().shouldBeTrue()
      updates.filter { it.hasPaths() }.sumOf { it.paths.pathsCount } shouldBe 200
      updates.forAll { it.serializedSize shouldBeLessThanOrEqual 4_096 }
      updates.forAll { it.agentId shouldBe "a1" }
    }

    "an agent of 20,000 paths should go in messages of at most a MiB each" {
      val updates = RelayDiffer("a1").full(snapshot(paths = 20_000, historyPerPath = 20))
      updates.forAll { it.serializedSize shouldBeLessThanOrEqual RelayCodec.MAX_MESSAGE_BYTES }
      updates.filter { it.hasPaths() }.sumOf { it.paths.pathsCount } shouldBe 20_000
    }

    "changes should send the header, and only the paths that changed or went" {
      val differ = RelayDiffer("a1").apply { full(snapshot(paths = 3)) }
      val change = differ.changes(snapshot(paths = 3, changedPath = "p1", removed = "p2")).single().change
      change.hasHeader().shouldBeTrue()
      change.pathsList.map { it.path } shouldContainExactly listOf("p1")
      change.removedPathsList shouldContainExactly listOf("p2")
      change.hasActivity().shouldBeFalse()
    }

    // A row is encoded again only when its path's view changed: an equal view, the usual case on a tick, would give
    // the row sent last, but for a retry's countdown, which isn't compared.
    "a path whose view is the one last sent should not be encoded again, unlike one whose view changed" {
      mockkObject(RelayCodec)
      try {
        val differ = RelayDiffer("a1").apply { full(snapshot(paths = 3)) }
        verify(exactly = 3) { RelayCodec.path(any()) }

        val unchanged = differ.changes(snapshot(paths = 3)).single().change
        unchanged.pathsList.shouldBeEmpty()
        unchanged.removedPathsList.shouldBeEmpty()
        verify(exactly = 3) { RelayCodec.path(any()) }

        val changed = differ.changes(snapshot(paths = 3, changedPath = "p2")).single().change
        changed.pathsList.map { it.path } shouldContainExactly listOf("p2")
        verify(exactly = 4) { RelayCodec.path(any()) }
      } finally {
        unmockkObject(RelayCodec)
      }
    }

    // Its row carries the path cut, as every string, so what was sent is known by the path as cut, not whole.
    "a path longer than a row carries should be sent once, and again only when it changes" {
      val long = view("p".repeat(RelayCodec.MAX_FIELD_CHARS + 100))
      val differ = RelayDiffer("a1").apply { full(snapshot().copy(paths = listOf(long))) }
      val unchanged = differ.changes(snapshot().copy(paths = listOf(long))).single().change
      unchanged.pathsList.shouldBeEmpty()
      unchanged.removedPathsList.shouldBeEmpty()
      val moved = long.copy(url = "http://other/metrics")
      differ.changes(snapshot().copy(paths = listOf(moved))).single().change.pathsCount shouldBe 1
    }

    "changes should send what does not fit in the change as paths updates, the header in the change alone" {
      val differ = RelayDiffer("a1", maxMessageBytes = 2_048).apply { full(snapshot(paths = 2)) }
      val updates = differ.changes(snapshot(paths = 100, historyPerPath = 3))
      updates.forAll { it.serializedSize shouldBeLessThanOrEqual 2_048 }
      updates.first().hasChange().shouldBeTrue()
      updates.drop(1).forAll { it.hasPaths().shouldBeTrue() }
      val sent =
        updates.first().change.pathsCount + updates.filter { it.hasPaths() }.sumOf { it.paths.pathsCount }
      sent shouldBe 100
    }

    "a feed that grew at its head should send only the new lines" {
      val differ = RelayDiffer("a1").apply { full(snapshot(activity = listOf(e2, e1), changeCount = 2)) }
      differ.changes(snapshot(activity = listOf(e3, e2, e1), changeCount = 3)).single().change.activity.run {
        headList.map { it.detail } shouldContainExactly listOf(e3.detail)
        tailFrom shouldBe 0
        changeCount shouldBe 3L
      }
    }

    "a refolded head line should be resent and the rest kept" {
      val differ = RelayDiffer("a1").apply { full(snapshot(activity = listOf(e2, e1), changeCount = 2)) }
      val refolded = e2.copy(count = 2)
      differ.changes(snapshot(activity = listOf(refolded, e1), changeCount = 3)).single().change.activity.run {
        headList.map { it.count } shouldContainExactly listOf(2)
        tailFrom shouldBe 1
      }
    }

    "a feed that shares nothing with the last should be sent whole" {
      val differ = RelayDiffer("a1").apply { full(snapshot(activity = listOf(e2, e1), changeCount = 2)) }
      differ.changes(snapshot(activity = listOf(e3), changeCount = 3)).single().change.activity.run {
        headList.map { it.detail } shouldContainExactly listOf(e3.detail)
        tailFrom shouldBe -1
      }
    }

    "a feed whose rest is not the last one's tail should be sent whole" {
      val differ = RelayDiffer("a1").apply { full(snapshot(activity = listOf(e2, e1), changeCount = 2)) }
      differ.changes(snapshot(activity = listOf(e1, e3), changeCount = 3)).single().change.activity.run {
        headList.size shouldBe 2
        tailFrom shouldBe -1
      }
    }

    "a path whose only change is its remaining retry time should not be resent, unlike one whose retry began or ended" {
      fun retrying(retryIn: Duration?) =
        snapshot(paths = 1).let {
          val failure = RegistrationFailure(
            ShownFailure("no", at),
            false,
            true,
            retryIn?.let { d ->
            TimeSource.Monotonic.markNow() +
            d
          },
          )
          it.copy(paths = it.paths.map { p -> p.copy(failure = failure) })
        }
      val differ = RelayDiffer("a1").apply { full(retrying(3.seconds)) }
      differ.changes(retrying(1.seconds)).single().change.pathsCount shouldBe 0
      differ.changes(retrying(null)).single().change.pathsCount shouldBe 1
      differ.changes(retrying(null)).single().change.pathsCount shouldBe 0
      differ.changes(retrying(2.seconds)).single().change.pathsCount shouldBe 1
    }

    "an oversized feed should be cut to fit in full and in changes, and later diffs go against what was sent" {
      fun entry(n: Int) = AgentActivityEntry(at, AgentActivityKind.entries.first(), detail = "$n".padEnd(1_000, 'x'))
      val limit = 8_192
      val feed = (20 downTo 1).map(::entry)
      val differ = RelayDiffer("a1", maxMessageBytes = limit)
      val full = differ.full(snapshot(activity = feed, changeCount = 20))
      full.forAll { it.serializedSize shouldBeLessThanOrEqual limit }
      val kept = full.first().start.activityCount
      (kept in 1..19).shouldBeTrue()
      full.first().start.getActivity(0).detail shouldBe feed[0].detail
      val grown = listOf(entry(21)) + feed
      differ.changes(snapshot(activity = grown, changeCount = 21)).single().change.activity.run {
        headList.map { it.detail } shouldContainExactly listOf(entry(21).detail)
        tailFrom shouldBe 0
      }
      val flood = (1..30).map { entry(100 + it) }
      val changes = differ.changes(snapshot(activity = flood, changeCount = 22))
      changes.forAll { it.serializedSize shouldBeLessThanOrEqual limit }
      changes.single().change.activity.run {
        (headCount in 1..29).shouldBeTrue()
        tailFrom shouldBe -1
      }
    }

    "removing more paths than a change can name should send a full state" {
      val limit = 4_096
      val names = (1..400).map { "path-number-$it" }

      fun many(n: Int) = snapshot().copy(paths = names.take(n).map { view(it) })
      val differ = RelayDiffer("a1", maxMessageBytes = limit).apply { full(many(400)) }
      val updates = differ.changes(many(5))
      updates.forAll { it.serializedSize shouldBeLessThanOrEqual limit }
      updates.first().hasStart().shouldBeTrue()
      updates.last().hasEnd().shouldBeTrue()
      updates.filter { it.hasPaths() }.sumOf { it.paths.pathsCount } shouldBe 5
      differ.changes(many(5)).single().change.removedPathsCount shouldBe 0
    }

    "a large activity change with a changed path should keep every message within the limit, the path arriving" {
      fun entry(n: Int) = AgentActivityEntry(at, AgentActivityKind.entries.first(), detail = "$n".padEnd(1_000, 'x'))
      val limit = 8_192
      val differ = RelayDiffer("a1", maxMessageBytes = limit).apply { full(snapshot(paths = 2)) }
      val flood = (1..30).map { entry(it) }
      val updates = differ.changes(snapshot(paths = 2, changedPath = "p1", activity = flood, changeCount = 5))
      updates.forAll { it.serializedSize shouldBeLessThanOrEqual limit }
      val arrived = updates.filter { it.hasChange() }.flatMap { it.change.pathsList } +
        updates.filter { it.hasPaths() }.flatMap { it.paths.pathsList }
      arrived.map { it.path } shouldContainExactly listOf("p1")
    }

    "a path row of 1,000 huge filter patterns and a header of 1,000 huge skipped entries should fit the default limit" {
      val huge = "y".repeat(10_000)
      val view =
        view("p1").copy(filter = FilterView(List(1_000) { huge }, List(1_000) { huge }, 0L, 0L))
      val discovery =
        DiscoveryView(
          "d.conf",
          30,
          null,
          1_000,
          List(1_000) {
          huge to huge
        },
          List(1_000) { huge },
          List(1_000) { huge },
        )
      val big = snapshot().copy(paths = listOf(view), discovery = discovery)
      val differ = RelayDiffer("a1")
      val full = differ.full(big)
      full.forAll { it.serializedSize shouldBeLessThanOrEqual RelayCodec.MAX_MESSAGE_BYTES }
      full.first().start.header.hasDiscovery().shouldBeTrue()
      full.filter { it.hasPaths() }.sumOf { it.paths.pathsCount } shouldBe 1
      val changes = differ.changes(big.copy(paths = listOf(view.copy(url = "http://other/metrics"))))
      changes.forAll { it.serializedSize shouldBeLessThanOrEqual RelayCodec.MAX_MESSAGE_BYTES }
    }

    "a start whose settings are too many should drop rows from the end" {
      val settings = listOf(SettingsGroup("G", List(2_000) { Setting("name-$it", "v".repeat(100)) }))
      val differ = RelayDiffer("a1", maxMessageBytes = 8_192)
      val full = differ.full(snapshot(activity = listOf(e1), changeCount = 1).copy(settings = settings))
      full.forAll { it.serializedSize shouldBeLessThanOrEqual 8_192 }
      val kept = full.first().start.getSettings(0).rowsCount
      (kept in 1..1_999).shouldBeTrue()
    }

    "reset should make the next call a full state's" {
      val differ = RelayDiffer("a1").apply { full(snapshot(paths = 1)) }
      differ.reset()
      shouldThrow<IllegalStateException> { differ.changes(snapshot(paths = 1)) }
      differ.full(snapshot(paths = 1)).first().hasStart().shouldBeTrue()
    }

    "changes before any full state should be refused" {
      shouldThrow<IllegalStateException> { RelayDiffer("a1").changes(snapshot()) }
    }
  }
}

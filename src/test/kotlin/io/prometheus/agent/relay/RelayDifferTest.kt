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
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.prometheus.agent.AgentActivityEntry
import io.prometheus.agent.AgentActivityKind
import io.prometheus.agent.dashboard.AgentSnapshot
import io.prometheus.agent.dashboard.ConnectionState
import io.prometheus.agent.dashboard.ConnectionView
import io.prometheus.agent.dashboard.DiscoveryView
import io.prometheus.agent.dashboard.EndpointView
import io.prometheus.agent.dashboard.SkippedEntry
import io.prometheus.agent.dashboard.FilterView
import io.prometheus.common.dashboard.Setting
import io.prometheus.common.dashboard.SettingsGroup
import io.prometheus.agent.AgentPathManager.RegistrationFailure
import io.prometheus.agent.ShownFailure
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import io.prometheus.proxy.relay.RelayCopy
import io.prometheus.proxy.relay.feed
import io.prometheus.proxy.relay.relayActivity
import io.prometheus.proxy.relay.relayAt
import io.prometheus.proxy.relay.relayCut
import io.prometheus.proxy.relay.relayView

class RelayDifferTest : StringSpec() {
  private val e1 = AgentActivityEntry(relayAt, AgentActivityKind.entries.first(), detail = "one")
  private val e2 = AgentActivityEntry(relayAt, AgentActivityKind.entries.first(), detail = "two")
  private val e3 = AgentActivityEntry(relayAt, AgentActivityKind.entries.first(), detail = "three")

  // A feed entry of about a KB.
  private fun bigEntry(n: Int) =
    AgentActivityEntry(relayAt, AgentActivityKind.entries.first(), detail = "$n".padEnd(1_000, 'x'))

  // The activity change for a feed of [next] after a full state whose feed was [e2, e1].
  private fun feedChange(next: List<AgentActivityEntry>) =
    RelayDiffer("a1")
      .apply { full(snapshot(activity = [e2, e1], changeCount = 2)) }
      .changes(snapshot(activity = next, changeCount = 3))
      .single()
      .change
      .activity

  private fun snapshot(
    paths: Int = 0,
    historyPerPath: Int = 0,
    changedPath: String? = null,
    removed: String? = null,
    activity: List<AgentActivityEntry> = [],
    changeCount: Long = 0L,
  ) = AgentSnapshot(
    agentName = "agent-1",
    agentId = "A1",
    launchId = "L1",
    uptime = 90.seconds,
    backlog = 0,
    connection = ConnectionView(ConnectionState.CONNECTED, []),
    paths =
      (1..paths)
        .map { "p$it" }
        .filter { it != removed }
        .map { name ->
          val url = if (name == changedPath) "http://other/metrics" else "http://localhost:9100/metrics"
          relayView(name, url, historyPerPath)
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
      change.pathsList.map { it.path } shouldContainExactly ["p1"]
      change.removedPathsList shouldContainExactly ["p2"]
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
        changed.pathsList.map { it.path } shouldContainExactly ["p2"]
        verify(exactly = 4) { RelayCodec.path(any()) }
      } finally {
        unmockkObject(RelayCodec)
      }
    }

    // Its row carries the path cut, as every string, so what was sent is known by the path as cut, not whole.
    "a path longer than a row carries should be sent once, and again only when it changes" {
      val long = relayView("p".repeat(RelayCodec.MAX_FIELD_CHARS + 100))
      val differ = RelayDiffer("a1").apply { full(snapshot().copy(paths = [long])) }
      val unchanged = differ.changes(snapshot().copy(paths = [long])).single().change
      unchanged.pathsList.shouldBeEmpty()
      unchanged.removedPathsList.shouldBeEmpty()
      val moved = long.copy(url = "http://other/metrics")
      differ.changes(snapshot().copy(paths = [moved])).single().change.pathsCount shouldBe 1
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
      feedChange([e3, e2, e1]).run {
        headList.map { it.detail } shouldContainExactly [e3.detail]
        tailFrom shouldBe 0
        tailCount shouldBe 2
        changeCount shouldBe 3L
      }
    }

    // A full feed drops its oldest entry for each new one: the change keeps a run short of the last feed's end, which a
    // tail_count of 0, the rest of it, would have the proxy keep too.
    "a full feed that dropped its oldest entry should keep only the run of the last feed it holds" {
      feedChange([e3, e2]).run {
        headList.map { it.detail } shouldContainExactly [e3.detail]
        tailFrom shouldBe 0
        tailCount shouldBe 1
      }
    }

    "a refolded head line should be resent and the rest kept" {
      feedChange([e2.copy(count = 2), e1]).run {
        headList.map { it.count } shouldContainExactly [2]
        tailFrom shouldBe 1
        tailCount shouldBe 1
      }
    }

    "a feed that shares nothing with the last should be sent whole" {
      feedChange([e3]).run {
        headList.map { it.detail } shouldContainExactly [e3.detail]
        tailFrom shouldBe -1
        tailCount shouldBe 0
      }
    }

    "a feed whose rest is not the last one's tail should be sent whole" {
      feedChange([e1, e3]).run {
        headList.size shouldBe 2
        tailFrom shouldBe -1
      }
    }

    "a path whose only change is its remaining retry time should not be resent, unlike one whose retry began or ended" {
      fun retrying(retryIn: Duration?): AgentSnapshot {
        val retryAt = retryIn?.let { TimeSource.Monotonic.markNow() + it }
        val failure =
          RegistrationFailure(reason = ShownFailure("no", relayAt), refused = false, retrying = true, retryAt = retryAt)
        return snapshot(paths = 1).let { it.copy(paths = it.paths.map { p -> p.copy(failure = failure) }) }
      }
      val differ = RelayDiffer("a1").apply { full(retrying(3.seconds)) }
      differ.changes(retrying(1.seconds)).single().change.pathsCount shouldBe 0
      differ.changes(retrying(null)).single().change.pathsCount shouldBe 1
      differ.changes(retrying(null)).single().change.pathsCount shouldBe 0
      differ.changes(retrying(2.seconds)).single().change.pathsCount shouldBe 1
    }

    "an oversized feed should be cut to fit in full and in changes, and later diffs go against what was sent" {
      val limit = 8_192
      val feed = (20 downTo 1).map(::bigEntry)
      val differ = RelayDiffer("a1", maxMessageBytes = limit)
      val full = differ.full(snapshot(activity = feed, changeCount = 20))
      full.forAll { it.serializedSize shouldBeLessThanOrEqual limit }
      val kept = full.first().start.activityCount
      (kept in 1..19).shouldBeTrue()
      full.first().start.getActivity(0).detail shouldBe feed[0].detail
      val grown = [bigEntry(21)] + feed
      differ.changes(snapshot(activity = grown, changeCount = 21)).single().change.activity.run {
        headList.map { it.detail } shouldContainExactly [bigEntry(21).detail]
        tailFrom shouldBe 0
      }
      val flood = (1..30).map { bigEntry(100 + it) }
      val changes = differ.changes(snapshot(activity = flood, changeCount = 22))
      changes.forAll { it.serializedSize shouldBeLessThanOrEqual limit }
      changes.single().change.activity.run {
        (headCount in 1..29).shouldBeTrue()
        tailFrom shouldBe -1
      }
    }

    // An agent whose activityLogSize was past what the proxy keeps sent its whole feed, of which the proxy kept the
    // newest entries, so a change whose run of the last feed began past those was refused, ending the stream.
    "a feed longer than the proxy keeps should be sent as its newest entries, and every change of it taken" {
      val longest = RelayCodec.MAX_FEED + 500
      // The feed, and the line that comes after it.
      val lines = relayActivity(longest + 1)
      val feed = lines.drop(1)
      val differ = RelayDiffer("a1")
      val copy = RelayCopy(relayCut(1_000), 100)
      val full = differ.full(snapshot(activity = feed, changeCount = 1))
      full.first().start.activityCount shouldBe RelayCodec.MAX_FEED
      copy.feed(full)

      // A new line, and each of the 1,100 lines before it counted again, so the run of the last feed the change keeps
      // starts at its 1,100th entry.
      val refolded = RelayCodec.MAX_FEED + 100
      val next =
        ([lines.first()] + feed.take(refolded).map { it.copy(count = 2) } + feed.drop(refolded)).take(longest)
      val change = differ.changes(snapshot(activity = next, changeCount = 2))
      change.single().change.activity.run {
        headCount shouldBe RelayCodec.MAX_FEED
        tailFrom shouldBe -1
      }
      copy.feed(change)
      copy.snapshot.shouldNotBeNull().activity.map { it.detail to it.count } shouldContainExactly
        next.take(RelayCodec.MAX_FEED).map { it.detail to it.count }
    }

    "removing more paths than a change can name should send a full state" {
      val limit = 4_096
      val names = (1..400).map { "path-number-$it" }

      fun many(n: Int) = snapshot().copy(paths = names.take(n).map { relayView(it) })
      val differ = RelayDiffer("a1", maxMessageBytes = limit).apply { full(many(400)) }
      val updates = differ.changes(many(5))
      updates.forAll { it.serializedSize shouldBeLessThanOrEqual limit }
      updates.first().hasStart().shouldBeTrue()
      updates.last().hasEnd().shouldBeTrue()
      updates.filter { it.hasPaths() }.sumOf { it.paths.pathsCount } shouldBe 5
      differ.changes(many(5)).single().change.removedPathsCount shouldBe 0
    }

    // A change whose removed paths left the feed no room cut the feed to nothing for every later change, and the
    // proxy's copy showed it empty until the next full state.
    "a change crowded by removed paths should leave the feed to the next change, never cut it for good" {
      val limit = 8_192
      // 100 bytes each as a removed path.
      val names = (1..80).map { "path-$it".padEnd(98, 'x') }

      fun state(
        paths: Int,
        activity: List<AgentActivityEntry>,
        changeCount: Long,
      ) = snapshot(activity = activity, changeCount = changeCount).copy(paths = names.take(paths).map { relayView(it) })
      val before = [bigEntry(2), bigEntry(1)]
      val grown = [bigEntry(3)] + before
      val differ = RelayDiffer("a1", maxMessageBytes = limit)
      val copy = RelayCopy(relayCut(1_000), 100)
      copy.feed(differ.full(state(80, before, 2)))

      // The 75 removed paths leave the change about 500 bytes, less than the new line's KB, which the header alone
      // leaves room for.
      val crowded = differ.changes(state(5, grown, 3))
      crowded.forAll { it.serializedSize shouldBeLessThanOrEqual limit }
      crowded.single().change.run {
        removedPathsCount shouldBe 75
        hasActivity().shouldBeFalse()
      }
      copy.feed(crowded)

      val next = differ.changes(state(5, grown, 3))
      next.single().change.activity.run {
        headList.map { it.detail } shouldContainExactly [bigEntry(3).detail]
        tailFrom shouldBe 0
        tailCount shouldBe 2
      }
      copy.feed(next)
      copy.snapshot.shouldNotBeNull().activity.map { it.detail } shouldContainExactly grown.map { it.detail }
      copy.truncated.shouldBeFalse()

      // And later lines go as they come.
      val later = [bigEntry(4)] + grown
      differ.changes(state(5, later, 4)).single().change.activity.headList.map { it.detail } shouldContainExactly
        [bigEntry(4).detail]
    }

    "a large activity change with a changed path should keep every message within the limit, the path arriving" {
      val limit = 8_192
      val differ = RelayDiffer("a1", maxMessageBytes = limit).apply { full(snapshot(paths = 2)) }
      val flood = (1..30).map { bigEntry(it) }
      val updates = differ.changes(snapshot(paths = 2, changedPath = "p1", activity = flood, changeCount = 5))
      updates.forAll { it.serializedSize shouldBeLessThanOrEqual limit }
      val arrived = updates.filter { it.hasChange() }.flatMap { it.change.pathsList } +
        updates.filter { it.hasPaths() }.flatMap { it.paths.pathsList }
      arrived.map { it.path } shouldContainExactly ["p1"]
    }

    "a path row of 1,000 huge filter patterns and a header of 1,000 huge skipped entries should fit the default limit" {
      val huge = "y".repeat(10_000)
      val view =
        relayView("p1").copy(filter = FilterView(List(1_000) { huge }, List(1_000) { huge }, 0L, 0L))
      val discovery =
        DiscoveryView(
          "d.conf",
          30,
          null,
          1_000,
          List(1_000) { SkippedEntry(huge, huge) },
          List(1_000) { huge },
          List(1_000) { huge },
        )
      val big = snapshot().copy(paths = [view], discovery = discovery)
      val differ = RelayDiffer("a1")
      val full = differ.full(big)
      full.forAll { it.serializedSize shouldBeLessThanOrEqual RelayCodec.MAX_MESSAGE_BYTES }
      full.first().start.header.hasDiscovery().shouldBeTrue()
      full.filter { it.hasPaths() }.sumOf { it.paths.pathsCount } shouldBe 1
      val changes = differ.changes(big.copy(paths = [view.copy(url = "http://other/metrics")]))
      changes.forAll { it.serializedSize shouldBeLessThanOrEqual RelayCodec.MAX_MESSAGE_BYTES }
    }

    // A header of 20 endpoints of 4,000 characters each, the current one last, and a discovery of long lists: its
    // discovery's lists go first, then the endpoints from the end, never the current one, until a start or a change
    // holds it under a limit of 16 KiB.
    "a header past the limit should lose its discovery's lists, then its endpoints but the current one" {
      val limit = 16_384
      val long = "e".repeat(2_000)
      val endpoints =
        List(20) { EndpointView("proxy-$it:$long", current = it == 19, ShownFailure("down $long", relayAt)) }
      val discovery =
        DiscoveryView(
          "d.conf",
          30,
          null,
          30,
          List(5) { SkippedEntry("s$it-$long", long) },
          List(10) { "c$it-$long" },
          List(10) { "d$it-$long" },
        )
      val big =
        snapshot().copy(connection = ConnectionView(ConnectionState.CONNECTED, endpoints), discovery = discovery)
      val differ = RelayDiffer("a1", maxMessageBytes = limit)
      val start = differ.full(big).onEach { it.serializedSize shouldBeLessThanOrEqual limit }.first().start.header
      val change = differ.changes(big.copy(uptime = 91.seconds)).single().change.header

      for (header in [start, change]) {
        header.discovery.file shouldBe "d.conf"
        header.discovery.skippedCount shouldBe 0
        header.discovery.collisionsCount shouldBe 0
        header.discovery.duplicatesCount shouldBe 0
        val kept = header.connection.endpointsList
        // The first endpoints, and the current one.
        kept.map { it.spec } shouldContainExactly
          endpoints.take(kept.size - 1).map { it.spec } + endpoints.last().spec
        kept.last().current.shouldBeTrue()
        (kept.size in 2..10).shouldBeTrue()
      }
    }

    // A discovery whose skipped entries alone hold the excess keeps its other lists whole, and every endpoint.
    "a header whose skipped entries hold the excess should keep its other lists and its endpoints" {
      val long = "s".repeat(2_000)
      val discovery = DiscoveryView("d.conf", 30, null, 30, List(20) { SkippedEntry("s$it", long) }, ["c"], ["d"])
      val endpoints = List(3) { EndpointView("proxy-$it:50051", current = it == 0) }
      val big =
        snapshot().copy(connection = ConnectionView(ConnectionState.CONNECTED, endpoints), discovery = discovery)
      val header = RelayDiffer("a1", maxMessageBytes = 16_384).full(big).first().start.header
      header.discovery.skippedList.map { it.path } shouldBe List(header.discovery.skippedCount) { "s$it" }
      (header.discovery.skippedCount in 1..19).shouldBeTrue()
      header.discovery.collisionsList shouldContainExactly ["c"]
      header.discovery.duplicatesList shouldContainExactly ["d"]
      header.connection.endpointsCount shouldBe 3
    }

    // A row whose history and filter, all dropped, still leave it past the limit: its URL, labels, and name, each
    // longer than a message, are cut to 256 characters, so the row goes, rather than a message the proxy refuses.
    "a row past the limit with no history or patterns left should have its URL, labels, and name cut" {
      val limit = 4_096
      val view =
        relayView("p1", url = "http://h/" + "u".repeat(5_000), history = 3).copy(
          name = "n".repeat(5_000),
          labels = "l".repeat(5_000),
          filter = FilterView(["a"], ["b"], 0L, 0L),
        )
      val differ = RelayDiffer("a1", maxMessageBytes = limit)
      val full = differ.full(snapshot().copy(paths = [view]))
      val changes = differ.changes(snapshot().copy(paths = [view.copy(name = "m".repeat(5_000))]))

      for (updates in [full, changes]) {
        updates.forAll { it.serializedSize shouldBeLessThanOrEqual limit }
        val row = updates.flatMap { if (it.hasPaths()) it.paths.pathsList else it.change.pathsList }.single()
        row.path shouldBe "p1"
        row.url shouldBe view.url.take(256)
        row.labels shouldBe view.labels.take(256)
        row.name.length shouldBe 256
        row.historyCount shouldBe 0
        row.filter.allowCount shouldBe 0
        row.filter.denyCount shouldBe 0
      }
    }

    "a start whose settings are too many should drop rows from the end" {
      val settings = [SettingsGroup("G", List(2_000) { Setting("name-$it", "v".repeat(100)) })]
      val differ = RelayDiffer("a1", maxMessageBytes = 8_192)
      val full = differ.full(snapshot(activity = [e1], changeCount = 1).copy(settings = settings))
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

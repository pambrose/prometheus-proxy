@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.prometheus.grpc.registerAgentRequest
import io.prometheus.proxy.ActivityKind.AGENT_CONNECTED
import io.prometheus.proxy.ActivityKind.BAD_TOKEN
import io.prometheus.proxy.ActivityKind.PATH_REGISTERED
import io.prometheus.proxy.ActivityKind.PATH_REJECTED
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

class ActivityLogTest : StringSpec() {
  private val start: Instant = Instant.parse("2026-11-15T12:00:00Z")

  // The wall clock, which the lines' times read, and the monotonic clock, which the windows are measured by. A test
  // moves both with advance, and one alone to set the wall clock back or forward.
  private var now = start
  private val ticks = TestTimeSource()

  private fun advance(by: Duration) {
    now += by
    ticks += by
  }

  private fun log(capacity: Int = 100) =
    ActivityLog(capacity, clock = mockk<Clock> { every { now() } answers { now } }, timeSource = ticks)

  private fun agent(
    name: String,
    identity: String = "",
    launch: String = "LaunchA",
  ): AgentContext {
    val registration =
      registerAgentRequest {
        agentName = name
        launchId = launch
      }
    return AgentContext("10.0.1.14:5555").apply { assignProperties(registration, identity) }
  }

  init {
    beforeTest { now = start }

    "a log should list its lines newest first, with each event's agent, its launch, and its time" {
      val log = log()
      val east = agent("agent-east", identity = "east")

      log.record(AGENT_CONNECTED, east, detail = "from 10.0.1.14:5555")
      advance(10.seconds)
      log.record(PATH_REGISTERED, east, "orders_metrics")

      log.entries().map { it.kind } shouldBe [PATH_REGISTERED, AGENT_CONNECTED]
      log.entries().last().apply {
        at shouldBe start
        agentId shouldBe east.agentId
        launchId shouldBe "LaunchA"
        agentName shouldBe "agent-east"
        identity shouldBe "east"
        detail shouldBe "from 10.0.1.14:5555"
      }
      log.entries().first().paths shouldBe ["orders_metrics"]
    }

    "a full log should drop its oldest line" {
      val log = log(capacity = 3)

      (1..5).forEach {
        log.record(PATH_REGISTERED, agent("agent-$it"), "p$it")
        advance(10.seconds)
      }

      log.entries().map { it.paths.single() } shouldBe ["p5", "p4", "p3"]
    }

    // An agent registering its paths as it starts is one line, not the whole log.
    "a burst of like events from one agent should be one line that counts them and names the first few paths" {
      val log = log()
      val east = agent("agent-east")

      (1..10).forEach {
        log.record(PATH_REGISTERED, east, "p$it")
        advance(0.2.seconds)
      }

      log.entries().single().apply {
        count shouldBe 10
        paths shouldBe ["p1", "p2", "p3"]
        at shouldBe start
      }
    }

    // Scrape now clicked again and again on one path, or a path flapping, within one burst: the line named the path
    // once per event, "/orders, /orders, /orders", and counted every repeat in its "and N more". It names and counts
    // each path once, those past the sample too, as the agent's feed does.
    "a burst should name and count each of its paths once, those past the sample too" {
      val log = log()
      val east = agent("agent-east")

      ["p1", "p1", "p2", "p3", "p4", "p5", "p4", "p1"].forEach {
        log.record(ActivityKind.SCRAPED_NOW, east, it)
        advance(0.5.seconds)
      }

      log.entries().single().apply {
        count shouldBe 8
        paths shouldBe ["p1", "p2", "p3"]
        pathCount shouldBe 5
      }
    }

    // A path is counted once only within its burst: a line no burst can join any more lets go of what it counted.
    "a path should be counted again on a line of its own once its burst's window has passed" {
      val log = log()
      val east = agent("agent-east")

      log.record(ActivityKind.SCRAPED_NOW, east, "orders")
      log.record(ActivityKind.SCRAPED_NOW, east, "orders")
      advance(ActivityLog.COALESCE_WINDOW)
      log.record(ActivityKind.SCRAPED_NOW, east, "orders")

      log.entries().map { Triple(it.count, it.paths, it.pathCount) } shouldBe
        [Triple(1, ["orders"], 1), Triple(2, ["orders"], 1)]
    }

    // A fleet reconnecting at once interleaves every agent's registrations; each agent's burst is still one line.
    "bursts from agents registering at once should each be one line" {
      val log = log()
      val east = agent("agent-east")
      val west = agent("agent-west")

      (1..5).forEach {
        log.record(PATH_REGISTERED, east, "east-$it")
        log.record(PATH_REGISTERED, west, "west-$it")
      }

      log.entries().map { it.agentName to it.count } shouldBe ["agent-west" to 5, "agent-east" to 5]
    }

    "a burst should end at its window, at another agent, at another kind, or at another group" {
      val east = agent("agent-east")
      val west = agent("agent-west")

      log().apply {
        record(PATH_REGISTERED, east, "a")
        advance(ActivityLog.COALESCE_WINDOW)
        record(PATH_REGISTERED, east, "b")
      }.entries() shouldHaveSize 2

      log().apply {
        record(PATH_REGISTERED, east, "a")
        record(PATH_REGISTERED, west, "b")
      }.entries() shouldHaveSize 2

      log().apply {
        record(PATH_REGISTERED, east, "a")
        record(PATH_REJECTED, east, "b", group = "NOT_AUTHORIZED")
      }.entries() shouldHaveSize 2

      // Two causes of rejection stay two lines, so each line's detail is true of every path it names.
      log().apply {
        record(PATH_REJECTED, east, "a", "not authorized", group = "NOT_AUTHORIZED")
        record(PATH_REJECTED, east, "b", "held by west", group = "HELD_BY_ANOTHER_IDENTITY")
      }.entries() shouldHaveSize 2
    }

    // Anyone who can reach the agent port can send a bad token, as often as they like.
    "a source's events within its window should be counted on one line" {
      val log = log()

      fun badToken(host: String) = log.recordFromSource(host, BAD_TOKEN, "An unknown agent token, from $host")

      repeat(5) { badToken("10.9.9.9") }
      badToken("10.8.8.8")
      advance(ActivityLog.SOURCE_WINDOW - 1.seconds)
      badToken("10.9.9.9")

      log.entries().map { it.group to it.count } shouldBe ["10.8.8.8" to 1, "10.9.9.9" to 6]

      // Past its window, a source starts a line again.
      advance(1.seconds)
      badToken("10.9.9.9")
      log.entries() shouldHaveSize 3
    }

    // Anyone with many source addresses could otherwise push everything else out of the log, one line per address.
    "past its most sources a window, the rest of the window's should be counted on one line" {
      val log = log()

      fun badToken(host: String) = log.recordFromSource(host, BAD_TOKEN, "An unknown agent token, from $host")

      (1..25).forEach { badToken("host-$it") }
      advance(30.seconds)
      badToken("host-26")
      // A source with a line of its own still counts there.
      badToken("host-1")

      log.entries() shouldHaveSize ActivityLog.MAX_SOURCES_PER_WINDOW + 1
      log.entries().first().apply {
        count shouldBe 26 - ActivityLog.MAX_SOURCES_PER_WINDOW
        detail shouldBe ActivityLog.MORE_SOURCES_DETAIL
      }
      log.entries().last().count shouldBe 2

      // A new window lists its sources again.
      advance(30.seconds)
      badToken("host-27")
      log.entries().first().detail shouldBe "An unknown agent token, from host-27"
    }

    // ==================== The wall clock set back or forward ====================

    // The windows are measured on the monotonic clock. Measured on the wall clock, which the lines' times show, one set
    // back folded a burst into an older like line, a negative difference being within any window, and one set forward
    // split a burst (December 16 review, #67).
    "a burst's window should be measured on the monotonic clock, whichever way the wall clock is set" {
      val east = agent("agent-east")

      // Past the window, with the wall clock set back a minute: a line of its own.
      log().apply {
        record(PATH_REGISTERED, east, "a")
        ticks += ActivityLog.COALESCE_WINDOW
        now -= 1.minutes
        record(PATH_REGISTERED, east, "b")
      }.entries().map { it.paths } shouldBe [["b"], ["a"]]

      // Within the window, with the wall clock set forward an hour: one more of the burst.
      log().apply {
        record(PATH_REGISTERED, east, "a")
        ticks += 1.seconds
        now += 1.hours
        record(PATH_REGISTERED, east, "b")
      }.entries().single().count shouldBe 2
    }

    // Measured on the wall clock, a source window set back didn't end until the wall clock passed its start again, so
    // every new source in that time was counted on the line for the rest, however long it went on.
    "a source window should end when its time is up though the wall clock was set back" {
      val log = log()

      fun badToken(host: String) = log.recordFromSource(host, BAD_TOKEN, "An unknown agent token, from $host")

      (1..ActivityLog.MAX_SOURCES_PER_WINDOW + 1).forEach { badToken("host-$it") }
      log.entries().first().detail shouldBe ActivityLog.MORE_SOURCES_DETAIL

      ticks += ActivityLog.SOURCE_WINDOW
      now -= 10.minutes
      badToken("host-new")
      log.entries().first().detail shouldBe "An unknown agent token, from host-new"
    }

    "an event with no agent should name its own identity" {
      val log = log()

      log.record(ActivityKind.AGENT_REFUSED, identity = "east", detail = "2 agents already connected")

      log.entries().single().apply {
        agentId shouldBe ""
        agentName shouldBe ""
        identity shouldBe "east"
      }
    }

    "every value a line keeps should be cut" {
      val log = log()

      val agent = agent("n".repeat(1000), launch = "l".repeat(1000))
      log.record(PATH_REJECTED, agent, "p".repeat(1000), "d".repeat(5000), "g".repeat(1000))

      log.entries().single().apply {
        agentName.length shouldBe ActivityLog.MAX_FIELD_CHARS
        launchId.length shouldBe ActivityLog.MAX_FIELD_CHARS
        paths.single().length shouldBe ActivityLog.MAX_FIELD_CHARS
        detail.length shouldBe ActivityLog.MAX_DETAIL_CHARS
        group.length shouldBe ActivityLog.MAX_FIELD_CHARS
      }
    }

    "a log with no room should be refused" {
      shouldThrow<IllegalArgumentException> { log(capacity = 0) }
    }

    // ==================== The change count ====================

    // The dashboard sends an Activity page its table only when the count has moved, so every write has to move it: a
    // join changes only a line's count, and a page that missed it would show the burst short until the next new line.
    "every write should add one to the change count, a burst's join and a source's repeat too" {
      val log = log(capacity = 2)
      val east = agent("agent-east")

      log.snapshot().changeCount shouldBe 0L
      log.record(AGENT_CONNECTED, east)
      log.snapshot().changeCount shouldBe 1L
      log.record(PATH_REGISTERED, east, "p1")
      log.record(PATH_REGISTERED, east, "p2")
      log.snapshot().apply {
        changeCount shouldBe 3L
        entries.first().count shouldBe 2
      }
      log.recordFromSource("host-1", BAD_TOKEN, "An unknown agent token, from host-1")
      log.recordFromSource("host-1", BAD_TOKEN, "An unknown agent token, from host-1")
      // The third line pushed the first out, which is one write, not two.
      log.snapshot().apply {
        changeCount shouldBe 5L
        entries.map { it.kind } shouldBe [BAD_TOKEN, PATH_REGISTERED]
      }
    }

    // Past MAX_SOURCES_PER_WINDOW sources a window, the rest are counted on one line, and each one counted is a write.
    "a source counted on the line for the rest should add one to the change count" {
      val log = log()

      (1..ActivityLog.MAX_SOURCES_PER_WINDOW + 2).forEach {
        log.recordFromSource("host-$it", BAD_TOKEN, "From host-$it")
      }

      log.snapshot().changeCount shouldBe (ActivityLog.MAX_SOURCES_PER_WINDOW + 2).toLong()
      log.entries() shouldHaveSize ActivityLog.MAX_SOURCES_PER_WINDOW + 1
    }

    "a read should leave the change count as it was, and a snapshot should hold the lines entries() lists" {
      val log = log()
      log.record(AGENT_CONNECTED, agent("agent-east"))
      advance(10.seconds)
      log.record(PATH_REGISTERED, agent("agent-west"), "p1")

      val first = log.snapshot()
      log.entries()
      val second = log.snapshot()

      second shouldBe first
      second.entries shouldBe log.entries()
    }

    "only refusals, rejections, bad tokens, and evictions should be problems" {
      ActivityKind.entries.filter { it.isProblem } shouldBe
        [ActivityKind.AGENT_EVICTED, ActivityKind.AGENT_REFUSED, BAD_TOKEN, PATH_REJECTED]
    }
  }
}

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.relay

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.http.HttpStatusCode
import io.prometheus.agent.AgentActivityEntry
import io.prometheus.agent.AgentActivityKind
import io.prometheus.agent.dashboard.AgentSnapshot
import io.prometheus.agent.relay.RelayCodec
import io.prometheus.agent.relay.RelayDiffer
import io.prometheus.common.dashboard.ScrapeSummary
import io.prometheus.common.dashboard.Setting
import io.prometheus.common.dashboard.SettingsGroup
import io.prometheus.common.proxyOptions
import io.prometheus.common.dashboard.ScrapeNowResult
import io.prometheus.grpc.DashboardRequest
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.dashboardUpdate
import io.prometheus.grpc.relayActivityEntry
import io.prometheus.grpc.relayScrapeSummary
import io.prometheus.grpc.scrapeNowReply
import io.prometheus.proxy.relay.AgentRelayRegistry.Refusal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class AgentRelayRegistryTest : StringSpec() {
  private val clock = TestClock()

  private fun registry() = AgentRelayRegistry(relayLimits(1_000), 100, clock, timeSource = clock.ticks)

  private fun fullState(name: String = "a") = RelayDiffer("1").full(relaySnapshot([relayView("p")], agentName = name))

  private fun ReceiveChannel<DashboardRequest>.next(): DashboardRequest = tryReceive().getOrThrow()

  // A registry as the proxy builds one, of its proxy.internal settings: the defaults, but for any [overrides] sets.
  private fun settingsRegistry(vararg overrides: String): AgentRelayRegistry =
    AgentRelayRegistry.of(proxyOptions(overrides.map { "-Dproxy.internal.$it" }).configVals.proxy, clock, clock.ticks)

  // What the registry shows of [snapshot], sent whole by agent 1 for launch L1 while a page of it is open, as [updates].
  private fun AgentRelayRegistry.watched(
    snapshot: AgentSnapshot,
    updates: List<DashboardUpdate> = RelayDiffer("1").full(snapshot),
  ): AgentSnapshot {
    OpenPages(this).connect("1", "L1", snapshot, updates)
    return page("L1").shouldNotBeNull().snapshot.shouldNotBeNull()
  }

  // What agent 1 of launch L1 on [r] answers a Scrape now with, as the agent would: [excerpt], said whole or not.
  private suspend fun CoroutineScope.scrapedExcerpt(
    r: AgentRelayRegistry,
    excerpt: String,
    whole: Boolean,
  ): ScrapeSummary {
    val requests = r.openRequests("1").shouldNotBeNull()
    val generation = r.openUpdates("1")
    val result = async { r.scrapeNow("L1", "/p", "c") }
    yield()
    val reply =
      dashboardUpdate {
        scrapeNow =
          scrapeNowReply {
            requestId = requests.receive().scrapeNow.requestId
            summary =
              relayScrapeSummary {
                path = "/p"
                statusCode = 200
                this.excerpt = excerpt
                isWhole = whole
              }
          }
      }
    r.apply("1", generation, reply).shouldBeNull()
    return result.await().shouldBeInstanceOf<ScrapeNowResult.Done>().summary
  }

  init {
    "a registered agent should get a tab, and a removed one lose it" {
      val r = registry()
      r.register("1", "L1", "a", "").shouldBeNull()
      r.tabs() shouldBe [AgentRelayRegistry.Tab("L1", "a", relayUp = false, name = "a")]
      r.removed("1")
      r.tabs().shouldBeEmpty()
    }

    "a launch ID outside the pattern should be refused, and one at its longest taken" {
      registry().register("1", "bad id!", "a", "") shouldBe Refusal.INVALID_LAUNCH
      registry().register("1", "", "a", "") shouldBe Refusal.INVALID_LAUNCH
      registry().register("1", "x".repeat(65), "a", "") shouldBe Refusal.INVALID_LAUNCH
      val longest = "Az09_-".repeat(11).take(64)
      registry().apply { register("1", longest, "a", "").shouldBeNull() }.tabs().single().launch shouldBe longest
    }

    "a launch held by an agent of another identity should be refused" {
      val r = registry().apply { register("1", "L1", "a", "team-a") }
      r.register("2", "L1", "a", "team-b") shouldBe Refusal.OTHER_IDENTITY
      r.register("3", "L1", "a", "") shouldBe Refusal.OTHER_IDENTITY
    }

    // With agent auth off, anyone who reaches the agent port could otherwise take a connected agent's tab.
    "with agent auth off, a launch should be refused to another agent while its agent is connected" {
      val r = registry().apply { register("1", "L1", "a", "") }
      r.register("2", "L1", "a", "") shouldBe Refusal.CONNECTED
      r.openRequests("2").shouldBeNull()
      r.openRequests("1").shouldNotBeNull()
      // Its own agent registering again keeps it.
      r.register("1", "L1", "a", "").shouldBeNull()
      r.removed("1")
      r.register("2", "L1", "a", "").shouldBeNull()
      r.openRequests("2").shouldNotBeNull()
    }

    "a tab should carry the identity its agent registered as" {
      val r = registry().apply { register("1", "L1", "a", "team-a") }
      r.register("2", "L2", "b", "")
      r.tabs().associate { it.launch to it.identity } shouldBe mapOf("L1" to "team-a", "L2" to "")
    }

    "a launch held by an agent of the same identity should move to the new agent" {
      val r = registry().apply { register("1", "L1", "a", "team-a") }
      val old = r.openRequests("1")!!
      r.register("2", "L1", "a2", "team-a").shouldBeNull()
      old.tryReceive().isClosed.shouldBeTrue()
      r.tabs().map { it.title } shouldBe ["a2"]
      r.openRequests("1").shouldBeNull()
      r.openRequests("2").shouldNotBeNull()
    }

    "the first shown viewer should send watch, and the last to go unwatch" {
      val r = registry().apply { register("1", "L1", "a", "") }
      val requests = r.openRequests("1")!!
      r.viewers(mapOf("L1" to 1))
      requests.next().hasWatch().shouldBeTrue()
      r.viewers(mapOf("L1" to 2))
      requests.tryReceive().isFailure.shouldBeTrue()
      r.viewers(mapOf("L1" to 0))
      requests.next().hasUnwatch().shouldBeTrue()
    }

    "a page open before its agent registers should have the agent told to watch, and unwatch as it closes" {
      val r = registry()
      // As after a proxy restart, a page's socket reconnects before its agent does.
      r.viewers(mapOf("L1" to 1))
      r.register("1", "L1", "a", "").shouldBeNull()
      val requests = r.openRequests("1")!!
      requests.next().hasWatch().shouldBeTrue()
      r.feed("1", r.openUpdates("1"), fullState())
      r.page("L1")!!.snapshot.shouldNotBeNull()
      r.viewers(emptyMap())
      requests.next().hasUnwatch().shouldBeTrue()

      // A page closed before its agent registers leaves nothing to watch.
      val other = registry()
      other.viewers(mapOf("L2" to 1))
      other.viewers(emptyMap())
      other.register("2", "L2", "b", "").shouldBeNull()
      other.openRequests("2")!!.tryReceive().isFailure.shouldBeTrue()
    }

    "a reopened request stream should be told to watch again while a socket is open" {
      val r = registry().apply { register("1", "L1", "a", "") }
      r.openUpdates("1")
      val first = r.openRequests("1")!!
      r.viewers(mapOf("L1" to 1))
      first.next().hasWatch().shouldBeTrue()
      val second = r.openRequests("1")!!
      first.tryReceive().isClosed.shouldBeTrue()
      second.next().hasWatch().shouldBeTrue()
      r.requestsEnded("1", second)
      r.isRelayed("L1").shouldBeFalse()
      r.page("L1")!!.relayUp.shouldBeFalse()
      r.openRequests("1")
      r.isRelayed("L1").shouldBeTrue()
    }

    // Of two pages open on an agent, the one that closes leaves the other watching: an unwatch on any fewer would drop
    // the copy the open page shows. The last one's close drops it.
    "a connected agent's copy should be held while a page of it is open, and dropped on unwatch" {
      val r = registry().apply { register("1", "L1", "a", "") }
      val requests = r.openRequests("1")!!
      val g = r.openUpdates("1")
      r.viewers(mapOf("L1" to 2))
      requests.next().hasWatch().shouldBeTrue()
      r.feed("1", g, fullState())
      r.page("L1")!!.stateAt.shouldNotBeNull()
      r.viewers(mapOf("L1" to 1))
      requests.tryReceive().isFailure.shouldBeTrue()
      r.page("L1")!!.snapshot.shouldNotBeNull()
      r.viewers(mapOf("L1" to 0))
      r.page("L1")!!.snapshot.shouldBeNull()
      // A state still in flight isn't taken up again.
      r.feed("1", g, fullState())
      r.page("L1")!!.snapshot.shouldBeNull()
    }

    "a disconnected launch should be kept 10 minutes after its last socket, and at most 100 of them" {
      clock.at = relayAt
      val r = registry()
      repeat(102) { r.register("a$it", "L$it", "n$it", "") }
      repeat(102) {
        r.removed("a$it")
        clock.advance(1.seconds)
      }
      (0..1).forEach { r.page("L$it").shouldBeNull() }
      (2..101).forEach { r.page("L$it").shouldNotBeNull() }
      clock.advance(11.minutes)
      r.page("L50").shouldBeNull()
    }

    "an update from a superseded stream should be refused" {
      val r = registry().apply { register("1", "L1", "a", "") }
      val u = fullState().first()
      val g1 = r.openUpdates("1")
      val g2 = r.openUpdates("1")
      g2 shouldBeGreaterThan g1
      r.apply("1", g1, u) shouldBe Refusal.SUPERSEDED
      r.apply("1", g2, u).shouldBeNull()
      r.apply("nobody", r.openUpdates("nobody"), u) shouldBe Refusal.NOT_REGISTERED
    }

    "an update the copy refuses should end the stream" {
      val r = registry().apply { register("1", "L1", "a", "") }
      r.viewers(mapOf("L1" to 1))
      val g = r.openUpdates("1")
      // Without a copy anything but a start is ignored; a change in the middle of a full state is refused.
      r.apply("1", g, dashboardUpdate { end = com.google.protobuf.Empty.getDefaultInstance() }).shouldBeNull()
      r.apply("1", g, fullState().first()).shouldBeNull()
      r.apply("1", g, dashboardUpdate { change = io.prometheus.grpc.relayChange { } }) shouldBe Refusal.INVALID_UPDATE
    }

    "a launch whose disconnected entry is still kept should be refused to another identity" {
      val r = registry().apply { register("1", "L1", "a", "team-a") }
      r.removed("1")
      r.register("2", "L1", "a", "team-b") shouldBe Refusal.OTHER_IDENTITY
      r.register("2", "L1", "a", "team-a").shouldBeNull()
    }

    "a restarted agent's new launch should get its own tab, the old one kept, disconnected, while a page shows it" {
      clock.at = relayAt
      val r = registry().apply { register("1", "L1", "a", "") }
      r.viewers(mapOf("L1" to 1))
      r.removed("1")
      r.register("2", "L2", "a", "")
      r.page("L1")!!.connected.shouldBeFalse()
      r.tabs().map { it.launch } shouldBe ["L2"]
      r.viewers(mapOf("L1" to 0))
      clock.advance(10.minutes)
      r.page("L1").shouldBeNull()
    }

    "an agent registering under a new launch should let go of its old one" {
      val r = registry().apply { register("1", "L1", "a", "") }
      r.register("1", "L2", "a", "").shouldBeNull()
      r.page("L1")!!.connected.shouldBeFalse()
      r.tabs().map { it.launch } shouldBe ["L2"]
    }

    "two agents of the same name should get different titles" {
      val r = registry()
      r.register("1", "abc123-1", "a", "")
      r.register("2", "def456-2", "a", "")
      r.register("3", "L3", "b", "")
      val titles = r.tabs().map { it.title }
      titles shouldHaveSize 3
      titles.toSet() shouldHaveSize 3
      // Each tab keeps its agent's name, without the start of its ID, which a link into the screens page names it by.
      r.tabs().map { it.name } shouldBe ["a", "a", "b"]
      r.page("abc123-1")!!.title.startsWith("a (").shouldBeTrue()
      r.page("L3")!!.title shouldBe "b"
    }

    "scrapeNow should return the agent's reply" {
      val r = registry().apply { register("1", "L1", "a", "") }
      val requests = r.openRequests("1")!!
      val g = r.openUpdates("1")
      val result = async { r.scrapeNow("L1", "/p", "10.0.0.1") }
      yield()
      val request = requests.receive()
      request.scrapeNow.path shouldBe "/p"
      request.scrapeNow.client shouldBe "10.0.0.1"
      val reply =
        dashboardUpdate {
          scrapeNow =
            scrapeNowReply {
              requestId = request.scrapeNow.requestId
              summary = relayScrapeSummary {
                path = "/p"
                statusCode = 200
                outcome = "success"
              }
            }
        }
      r.apply("1", g, reply).shouldBeNull()
      val done = result.await().shouldBeInstanceOf<ScrapeNowResult.Done>()
      done.summary.path shouldBe "/p"
    }

    // Passed through, an agent's 401 had the viewer's page reload, as for a login that ended.
    "an agent's refusal should come back as a 502 with its reason, whatever status it sent" {
      val r = registry().apply { register("1", "L1", "a", "") }
      val requests = r.openRequests("1")!!
      val g = r.openUpdates("1")
      val result = async { r.scrapeNow("L1", "/p", "c") }
      yield()
      val id = requests.receive().scrapeNow.requestId
      r.apply(
        "1",
        g,
        dashboardUpdate {
          scrapeNow =
            scrapeNowReply {
              requestId = id
              refusedStatus = 401
              refusedReason = "no path"
            }
        },
      )
      result.await() shouldBe ScrapeNowResult.Refused(HttpStatusCode.BadGateway, "no path")
    }

    "a Scrape now reply from another agent should be ignored" {
      val r = registry()
      r.register("1", "L1", "a", "")
      r.register("2", "L2", "b", "")
      val requests = r.openRequests("1")!!
      r.openUpdates("1")
      val g2 = r.openUpdates("2")
      val result = async { r.scrapeNow("L1", "/p", "c", 100.milliseconds) }
      yield()
      val id = requests.receive().scrapeNow.requestId
      val stray =
        dashboardUpdate {
          scrapeNow =
            scrapeNowReply {
              requestId = id
              refusedStatus = 404
            }
        }
      r.apply("2", g2, stray).shouldBeNull()
      result.await().shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe HttpStatusCode.GatewayTimeout
    }

    "scrapeNow should time out, and fail at once for an agent that goes" {
      val r = registry().apply { register("1", "L1", "a", "") }
      r.openRequests("1")
      r.openUpdates("1")
      r.scrapeNow("L1", "/p", "c", 50.milliseconds)
        .shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe HttpStatusCode.GatewayTimeout
      val result = async { r.scrapeNow("L1", "/p", "c") }
      yield()
      r.removed("1")
      result.await() shouldBe ScrapeNowResult.Refused(HttpStatusCode.ServiceUnavailable, "The agent disconnected")
    }

    "scrapeNow should refuse a launch that isn't connected or relayed, and past 32 waiting" {
      val r = registry()
      r.scrapeNow("none", "/p", "c").shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe
        HttpStatusCode.ServiceUnavailable
      r.register("1", "L1", "a", "")
      r.scrapeNow("L1", "/p", "c").shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe
        HttpStatusCode.ServiceUnavailable
      val requests = r.openRequests("1")!!
      r.openUpdates("1")
      val waiting = (1..32).map { async { r.scrapeNow("L1", "/p", "c", 10.seconds) } }
      yield()
      r.scrapeNow("L1", "/p", "c").shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe
        HttpStatusCode.TooManyRequests
      // Room is left for the control messages.
      r.viewers(mapOf("L1" to 1))
      generateSequence { requests.tryReceive().getOrNull() }.last().hasWatch().shouldBeTrue()
      r.removed("1")
      waiting.forEach {
        it.await().shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe HttpStatusCode.ServiceUnavailable
      }
    }

    "applying a state should emit the launch on changes, and name the launch" {
      val r = registry().apply { register("1", "L1", "a", "") }
      r.viewers(mapOf("L1" to 1))
      val g = r.openUpdates("1")
      val seen = CompletableDeferred<String>()
      val job = launch { seen.complete(r.changes.first()) }
      yield()
      r.feed("1", g, fullState())
      seen.await() shouldBe "L1"
      job.cancel()
      r.page("L1")!!.version shouldBeGreaterThan 0L
    }

    "the end of a superseded request stream should leave its successor up" {
      val r = registry().apply { register("1", "L1", "a", "") }
      val old = r.openRequests("1")!!
      r.openUpdates("1")
      val current = r.openRequests("1")!!
      r.requestsEnded("1", old)
      r.isRelayed("L1").shouldBeTrue()
      current.tryReceive().isClosed.shouldBeFalse()
    }

    "the end of a superseded update stream should have no effect" {
      val r = registry().apply { register("1", "L1", "a", "") }
      r.openRequests("1")
      val old = r.openUpdates("1")
      val current = r.openUpdates("1")
      r.updatesEnded("1", old)
      r.isRelayed("L1").shouldBeTrue()
      r.updatesEnded("1", current)
      r.isRelayed("L1").shouldBeFalse()
    }

    "the end of the current request stream should fail a waiting Scrape now at once" {
      val r = registry().apply { register("1", "L1", "a", "") }
      val requests = r.openRequests("1")!!
      r.openUpdates("1")
      val result = async { r.scrapeNow("L1", "/p", "c", 10.seconds) }
      yield()
      r.requestsEnded("1", requests)
      result.await() shouldBe
        ScrapeNowResult.Refused(HttpStatusCode.ServiceUnavailable, "The agent's dashboard relay ended")
    }

    "a stale change after a re-watch should be ignored, and a following state shown" {
      val r = registry().apply { register("1", "L1", "a", "") }
      r.openRequests("1")
      val g = r.openUpdates("1")
      r.viewers(mapOf("L1" to 1))
      val full = fullState()
      r.feed("1", g, full)
      r.viewers(mapOf("L1" to 0))
      r.viewers(mapOf("L1" to 1))
      val change = RelayDiffer("1").also {
        it.full(relaySnapshot([relayView("p")]))
      }.changes(relaySnapshot([relayView("p"), relayView("q")]))
      r.feed("1", g, change)
      r.page("L1")!!.snapshot.shouldBeNull()
      r.feed("1", g, full)
      r.page("L1")!!.snapshot.shouldNotBeNull().paths shouldHaveSize 1
    }

    "a pinned launch pushed out by others should stay refused to another identity" {
      clock.at = relayAt
      val r = registry()
      r.register("p", "PINNED", "a", "team-a")
      r.removed("p")
      clock.advance(1.seconds)
      repeat(101) {
        r.register("a$it", "L$it", "n", "")
        r.removed("a$it")
        clock.advance(1.seconds)
      }
      r.page("PINNED").shouldBeNull()
      r.register("x", "PINNED", "a", "team-b") shouldBe Refusal.OTHER_IDENTITY
      r.register("y", "PINNED", "a", "team-a").shouldBeNull()
      r.removed("y")
      clock.advance(11.minutes)
      r.page("PINNED").shouldBeNull()
      r.register("x", "PINNED", "a", "team-b") shouldBe Refusal.OTHER_IDENTITY
      clock.advance(11.minutes)
      r.register("x", "PINNED", "a", "team-b").shouldBeNull()
    }

    "a launch watched while disconnected should outlive 10 minutes, and go 10 minutes after its last socket" {
      clock.at = relayAt
      val r = registry().apply { register("1", "L1", "a", "") }
      r.viewers(mapOf("L1" to 1))
      r.removed("1")
      clock.advance(30.minutes)
      r.page("L1").shouldNotBeNull()
      r.viewers(mapOf("L1" to 0))
      clock.advance(10.minutes - 1.seconds)
      r.page("L1").shouldNotBeNull()
      clock.advance(2.seconds)
      r.page("L1").shouldBeNull()
    }

    "launches with open sockets should be exempt from the cap of 100" {
      clock.at = relayAt
      val r = registry()
      val open = mutableMapOf<String, Int>()
      repeat(105) {
        r.register("a$it", "L$it", "n", "")
        open["L$it"] = 1
        r.viewers(open)
        r.removed("a$it")
        clock.advance(1.seconds)
      }
      (0..104).forEach { r.page("L$it").shouldNotBeNull() }
    }

    "a reconnect with no viewers should not show the old connection's state" {
      val r = registry().apply { register("1", "L1", "a", "") }
      r.openRequests("1")
      val g = r.openUpdates("1")
      r.viewers(mapOf("L1" to 1))
      r.feed("1", g, fullState())
      r.removed("1")
      r.viewers(mapOf("L1" to 0))
      r.register("2", "L1", "a", "")
      r.page("L1")!!.snapshot.shouldBeNull()
    }

    "a cancelled Scrape now should leave nothing waiting" {
      val r = registry().apply { register("1", "L1", "a", "") }
      val requests = r.openRequests("1")!!
      r.openUpdates("1")
      repeat(40) {
        val job = async { r.scrapeNow("L1", "/p", "c", 10.seconds) }
        yield()
        job.cancel()
        requests.tryReceive()
      }
      r.scrapeNow("L1", "/p", "c", 10.milliseconds).shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe
        HttpStatusCode.GatewayTimeout
    }

    // Either stream alone, opened first, is no relay; the other one brings it up.
    "the relay should be up only with both streams, and a Scrape now refused without it" {
      val updates: (AgentRelayRegistry) -> Unit = { it.openUpdates("1") }
      val requests: (AgentRelayRegistry) -> Unit = { it.openRequests("1") }
      [updates to requests, requests to updates].forEach { (first, second) ->
        val r = registry().apply { register("1", "L1", "a", "") }
        first(r)
        r.isRelayed("L1").shouldBeFalse()
        r.scrapeNow("L1", "/p", "c").shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe
          HttpStatusCode.ServiceUnavailable
        second(r)
        r.isRelayed("L1").shouldBeTrue()
      }
    }

    "an update stream opened for an agent that isn't registered should apply nothing, and be kept nowhere" {
      val r = registry().apply { register("1", "L1", "a", "") }
      r.removed("1")
      val g = r.openUpdates("1")
      g shouldBe 0L
      r.apply("1", g, fullState().first()).shouldNotBeNull()
    }

    "a reopened request stream should fail the Scrape nows waiting on the old one" {
      val r = registry().apply { register("1", "L1", "a", "") }
      r.openRequests("1")
      r.openUpdates("1")
      val result = async { r.scrapeNow("L1", "/p", "c", 10.seconds) }
      yield()
      r.openRequests("1")
      result.await().shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe HttpStatusCode.ServiceUnavailable
    }

    "a full request channel should refuse a Scrape now as too many" {
      val r = registry().apply { register("1", "L1", "a", "") }
      val requests = r.openRequests("1")!!
      r.openUpdates("1")
      // 64 control messages fill the channel, which the pending limit doesn't count.
      repeat(64) { r.viewers(mapOf("L1" to (it + 1) % 2)) }
      r.scrapeNow("L1", "/p", "c", 10.milliseconds).shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe
        HttpStatusCode.TooManyRequests
      requests.tryReceive().isSuccess.shouldBeTrue()
    }

    "one identity's churn should not remove another identity's tombstone, and its own oldest should go" {
      clock.at = relayAt
      val r = registry()
      r.register("a", "A-LAUNCH", "n", "team-a")
      r.removed("a")
      clock.advance(6.minutes)
      (0..AgentRelayRegistry.MAX_TOMBSTONES_PER_IDENTITY + AgentRelayRegistry.MAX_DISCONNECTED).forEach {
        r.register("b$it", "B$it", "n", "team-b")
        r.removed("b$it")
      }
      clock.advance(5.minutes)
      r.page("A-LAUNCH").shouldBeNull()
      // The cap of 100 pushed the entry out, and its tombstone still holds the launch.
      r.register("x", "A-LAUNCH", "n", "team-b") shouldBe Refusal.OTHER_IDENTITY
      // B's quota dropped its oldest tombstones, so its first launch is free to anyone.
      r.register("y", "B0", "n", "team-c").shouldBeNull()
    }

    "a registry of the proxy's settings at 0 should keep names, paths, URLs, and every row" {
      val r =
        settingsRegistry(
          "maxAgentFieldLength=0",
          "maxPathsPerAgent=0",
          "maxPathLength=0",
          "maxTargetUrlLength=0",
          "maxLabelsSizeBytes=0",
        )
      val url = "http://localhost:9100/metrics"
      val labels = """{"team":"orders"}"""
      val sent = relaySnapshot([relayView("p", url).copy(labels = labels), relayView("q")], agentName = "agent-a")
      r.watched(sent).apply {
        agentName shouldBe "agent-a"
        paths.map { it.path } shouldContainExactly ["p", "q"]
        paths.first().url shouldBe url
        paths.first().labels shouldBe labels
      }
      r.tabs().single().title shouldBe "agent-a"
    }

    "a registry of the proxy's settings at 0 should cut a hostile agent's feed entry to 4,096 characters a string" {
      val r = settingsRegistry("maxAgentFieldLength=0", "maxPathLength=0")
      val sent = relaySnapshot()
      // A path and group as long as a message allows, which a hostile agent sends uncut.
      val long = "h".repeat(RelayCodec.MAX_MESSAGE_BYTES / 2 - 1_024)
      val entry =
        relayActivityEntry {
          kind = AgentActivityKind.CONNECTED.name
          paths.add(long)
          group = long
        }
      val full = RelayDiffer("1").full(sent)
      val start = full.first().toBuilder().apply { startBuilder.addActivity(entry) }.build()
      start.serializedSize shouldBeLessThan RelayCodec.MAX_MESSAGE_BYTES
      r.watched(sent, [start] + full.drop(1)).activity.single().apply {
        paths.single().length shouldBe RelayLimits.TEXT
        group.length shouldBe RelayLimits.TEXT
      }
    }

    "a registry of the proxy's settings past 4,096 should keep an agent's longest strings whole, and no more" {
      val r =
        settingsRegistry(
          "maxAgentFieldLength=10000",
          "maxPathLength=10000",
          "maxTargetUrlLength=10000",
          "maxLabelsSizeBytes=10000",
        )
      val longest = RelayLimits.TEXT
      val path = "p".repeat(longest)
      val url = "http://host/" + "u".repeat(longest - 12)
      val labels = """{"k":"${"v".repeat(longest - 8)}"}"""
      [url, labels].forEach { it.length shouldBe longest }
      // A name past what the agent sends of it, but within what it registers.
      val sent = relaySnapshot([relayView(path, url).copy(labels = labels)], agentName = "n".repeat(5_000))
      r.watched(sent).apply {
        agentName.length shouldBe longest
        paths.single().path shouldBe path
        paths.single().url shouldBe url
        paths.single().labels shouldBe labels
      }
      r.tabs().single().name.length shouldBe longest
    }

    "at the proxy's default settings, each relayed field should be kept to its own limit" {
      val path = "p".repeat(400)
      val url = "http://host/" + "u".repeat(988)
      val labels = """{"k":"${"v".repeat(992)}"}"""
      val value = "s".repeat(1_000)
      val detail = "d".repeat(1_000)
      url.length shouldBe 1_000
      labels.length shouldBe 1_000
      val sent =
        relaySnapshot(
          [relayView(path, url).copy(labels = labels)],
          settings = [SettingsGroup("Agent", [Setting("name", value)])],
          activity = [AgentActivityEntry(relayAt, AgentActivityKind.CONNECTED, detail = detail)],
          agentName = "n".repeat(300),
        )
      settingsRegistry().watched(sent).apply {
        paths.single().path shouldBe path
        paths.single().url shouldBe url
        paths.single().labels shouldBe labels
        settings.single().rows.single().value shouldBe value
        activity.single().detail shouldBe detail
        // A name, at proxy.internal.maxAgentFieldLength.
        agentName.length shouldBe 256
      }
    }

    "a Scrape now's excerpt should arrive whole within the panel's limit, and a cut one not be called whole" {
      val short = "a 1\n".repeat(375)
      short.length shouldBe 1_500
      settingsRegistry().apply { register("1", "L1", "a", "") }.also { r ->
        scrapedExcerpt(r, short, whole = true).apply {
          excerpt shouldBe short
          isWhole.shouldBeTrue()
        }
        scrapedExcerpt(r, short, whole = false).isWhole.shouldBeFalse()
        scrapedExcerpt(r, "x".repeat(3_000), whole = true).apply {
          excerpt.length shouldBe ScrapeSummary.MAX_EXCERPT_CHARS
          isWhole.shouldBeFalse()
        }
      }
    }

    "an old update stream ending while current should leave the relay up once a new one opens" {
      val r = registry().apply { register("1", "L1", "a", "") }
      r.openRequests("1")
      val g1 = r.openUpdates("1")
      r.openRequests("1")
      r.updatesEnded("1", g1)
      r.openUpdates("1")
      r.isRelayed("L1").shouldBeTrue()
    }
  }
}

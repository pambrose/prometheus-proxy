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

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.http.HttpStatusCode
import io.prometheus.agent.relay.RelayDiffer
import io.prometheus.common.dashboard.ScrapeNowResult
import io.prometheus.grpc.DashboardRequest
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.dashboardUpdate
import io.prometheus.grpc.relayScrapeSummary
import io.prometheus.grpc.scrapeNowReply
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class AgentRelayRegistryTest : StringSpec() {
  private class TestClock(
    var at: Instant = relayAt,
  ) : Clock {
    override fun now(): Instant = at
  }

  private val clock = TestClock()

  private fun registry() = AgentRelayRegistry(1_000, 100, clock)

  private fun fullState(name: String = "a") =
    RelayDiffer("1").full(relaySnapshot(listOf(relayView("p")), agentName = name))

  private fun AgentRelayRegistry.feed(
    agentId: String,
    generation: Long,
    updates: List<DashboardUpdate>,
  ) = updates.forEach { apply(agentId, generation, it).shouldBeTrue() }

  private fun ReceiveChannel<DashboardRequest>.next(): DashboardRequest = tryReceive().getOrThrow()

  init {
    "a registered agent should get a tab, and a removed one lose it" {
      val r = registry()
      r.register("1", "L1", "a", "").shouldBeTrue()
      r.tabs() shouldBe listOf(AgentRelayRegistry.Tab("L1", "a", connected = true, relayUp = false))
      r.removed("1")
      r.tabs().shouldBeEmpty()
    }

    "a launch ID outside the pattern should be refused" {
      registry().register("1", "bad id!", "a", "").shouldBeFalse()
      registry().register("1", "", "a", "").shouldBeFalse()
      registry().register("1", "x".repeat(65), "a", "").shouldBeFalse()
    }

    "a launch held by an agent of another identity should be refused" {
      val r = registry().apply { register("1", "L1", "a", "team-a") }
      r.register("2", "L1", "a", "team-b").shouldBeFalse()
      r.register("3", "L1", "a", "").shouldBeFalse()
    }

    "a launch held by an agent of the same identity should move to the new agent" {
      val r = registry().apply { register("1", "L1", "a", "team-a") }
      val old = r.openRequests("1")!!
      r.register("2", "L1", "a2", "team-a").shouldBeTrue()
      old.tryReceive().isClosed.shouldBeTrue()
      r.tabs().map { it.title } shouldBe listOf("a2")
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

    "a reopened request stream should be told to watch again while a socket is open" {
      val r = registry().apply { register("1", "L1", "a", "") }
      val first = r.openRequests("1")!!
      r.viewers(mapOf("L1" to 1))
      first.next().hasWatch().shouldBeTrue()
      val second = r.openRequests("1")!!
      first.tryReceive().isClosed.shouldBeTrue()
      second.next().hasWatch().shouldBeTrue()
      r.relayEnded("1")
      r.isRelayed("L1").shouldBeFalse()
      r.page("L1")!!.relayUp.shouldBeFalse()
      r.openRequests("1")
      r.isRelayed("L1").shouldBeTrue()
    }

    "a connected agent's copy should be dropped on unwatch" {
      val r = registry().apply { register("1", "L1", "a", "") }
      r.openRequests("1")
      val g = r.openUpdates("1")
      r.viewers(mapOf("L1" to 1))
      r.feed("1", g, fullState())
      r.page("L1")!!.snapshot.shouldNotBeNull()
      r.page("L1")!!.stateAt.shouldNotBeNull()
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
        clock.at += 1.seconds
      }
      (0..1).forEach { r.page("L$it").shouldBeNull() }
      (2..101).forEach { r.page("L$it").shouldNotBeNull() }
      clock.at += 11.minutes
      r.page("L50").shouldBeNull()
    }

    "an update from a superseded stream should be refused" {
      val r = registry().apply { register("1", "L1", "a", "") }
      val u = fullState().first()
      val g1 = r.openUpdates("1")
      val g2 = r.openUpdates("1")
      g2 shouldBeGreaterThan g1
      r.apply("1", g1, u).shouldBeFalse()
      r.apply("1", g2, u).shouldBeTrue()
      r.apply("nobody", r.openUpdates("nobody"), u).shouldBeFalse()
    }

    "an update the copy refuses should end the stream" {
      val r = registry().apply { register("1", "L1", "a", "") }
      r.viewers(mapOf("L1" to 1))
      val g = r.openUpdates("1")
      r.apply("1", g, dashboardUpdate { end = com.google.protobuf.Empty.getDefaultInstance() }).shouldBeFalse()
    }

    "a launch whose disconnected entry is still kept should be refused to another identity" {
      val r = registry().apply { register("1", "L1", "a", "team-a") }
      r.removed("1")
      r.register("2", "L1", "a", "team-b").shouldBeFalse()
      r.register("2", "L1", "a", "team-a").shouldBeTrue()
    }

    "a restarted agent's new launch should get its own tab, the old one kept, disconnected, while a page shows it" {
      clock.at = relayAt
      val r = registry().apply { register("1", "L1", "a", "") }
      r.viewers(mapOf("L1" to 1))
      r.removed("1")
      r.register("2", "L2", "a", "")
      r.page("L1")!!.connected.shouldBeFalse()
      r.tabs().map { it.launch } shouldBe listOf("L2")
      r.viewers(mapOf("L1" to 0))
      clock.at += 10.minutes
      r.page("L1").shouldBeNull()
    }

    "an agent registering under a new launch should let go of its old one" {
      val r = registry().apply { register("1", "L1", "a", "") }
      r.register("1", "L2", "a", "").shouldBeTrue()
      r.page("L1")!!.connected.shouldBeFalse()
      r.tabs().map { it.launch } shouldBe listOf("L2")
    }

    "two agents of the same name should get different titles" {
      val r = registry()
      r.register("1", "abc123-1", "a", "")
      r.register("2", "def456-2", "a", "")
      r.register("3", "L3", "b", "")
      val titles = r.tabs().map { it.title }
      titles shouldHaveSize 3
      titles.toSet() shouldHaveSize 3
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
      r.apply("1", g, reply).shouldBeTrue()
      val done = result.await().shouldBeInstanceOf<ScrapeNowResult.Done>()
      done.summary.path shouldBe "/p"
    }

    "a refusal from the agent should come back as the refusal" {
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
              refusedStatus = 404
              refusedReason = "no path"
            }
        },
      )
      result.await() shouldBe ScrapeNowResult.Refused(HttpStatusCode.NotFound, "no path")
    }

    "a Scrape now reply from another agent should be ignored" {
      val r = registry()
      r.register("1", "L1", "a", "")
      r.register("2", "L2", "b", "")
      val requests = r.openRequests("1")!!
      val g2 = r.openUpdates("2")
      val result = async { r.scrapeNow("L1", "/p", "c", 1.seconds) }
      yield()
      val id = requests.receive().scrapeNow.requestId
      val stray = dashboardUpdate {
        scrapeNow = scrapeNowReply {
        requestId = id
        refusedStatus = 404
      }
      }
      r.apply("2", g2, stray).shouldBeTrue()
      result.await().shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe HttpStatusCode.GatewayTimeout
    }

    "scrapeNow should time out, and fail at once for an agent that goes" {
      val r = registry().apply { register("1", "L1", "a", "") }
      r.openRequests("1")
      r.scrapeNow("L1", "/p", "c", 50.milliseconds)
        .shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe HttpStatusCode.GatewayTimeout
      val result = async { r.scrapeNow("L1", "/p", "c") }
      yield()
      r.removed("1")
      result.await().shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe HttpStatusCode.ServiceUnavailable
    }

    "scrapeNow should refuse a launch that isn't connected or relayed, and a full queue" {
      val r = registry()
      r.scrapeNow("none", "/p", "c").shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe
        HttpStatusCode.ServiceUnavailable
      r.register("1", "L1", "a", "")
      r.scrapeNow("L1", "/p", "c").shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe
        HttpStatusCode.ServiceUnavailable
      r.openRequests("1")
      val waiting = (1..64).map { async { r.scrapeNow("L1", "/p", "c", 1.seconds) } }
      yield()
      r.scrapeNow("L1", "/p", "c").shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe
        HttpStatusCode.TooManyRequests
      r.removed("1")
      waiting.forEach { it.await() }
    }

    "applying a state should emit the launch on changes, and an invalid update return false" {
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
      val bad = dashboardUpdate { end = com.google.protobuf.Empty.getDefaultInstance() }
      // An end with no full state building is refused by the copy.
      r.apply("1", g, bad).shouldBeFalse()
    }
  }
}

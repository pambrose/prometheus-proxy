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
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.prometheus.agent.AgentActivityKind
import io.prometheus.agent.PathSource
import io.prometheus.agent.dashboard.ConnectionState
import io.prometheus.agent.dashboard.PathState
import io.prometheus.agent.relay.RelayCodec
import io.prometheus.agent.relay.RelayDiffer
import io.prometheus.common.dashboard.ScrapeSummary
import io.prometheus.grpc.relayActivityEntry
import io.prometheus.grpc.relayPath
import io.prometheus.grpc.relayScrape
import io.prometheus.grpc.relayScrapeSummary
import io.prometheus.grpc.relaySetting
import io.prometheus.grpc.relaySettingsGroup
import io.ktor.http.HttpStatusCode

class RelayDecoderTest : StringSpec() {
  private val cut = RelayCut(1_000)

  init {
    "a snapshot should come back as it was sent, but for the retry's mark" {
      val sent =
        relaySnapshot(
          paths = listOf(retryingView("a"), relayView("b", history = 3), retryingView("c", retryAt = null)),
          discovery = relayDiscovery(),
          settings = relaySettings(),
          activity = relayActivity(3),
        )
      val clock = UpdateClock()
      val copy = RelayCopy(cut, maxPaths = 20_000, clock = clock)
      RelayDiffer("a1").full(sent).forAll {
        clock.see(it)
        copy.apply(it).shouldBeTrue()
      }
      val held = copy.snapshot.shouldNotBeNull()
      held.copy(uptime = sent.uptime).withoutRetryMarks() shouldBe sent.withoutRetryMarks()
      held.paths.map { it.failure?.retryAt != null } shouldBe sent.paths.map { it.failure?.retryAt != null }
      held.paths.map { it.path } shouldContainExactly listOf("a", "b", "c")
    }

    "a path with a character the proxy refuses should be dropped" {
      RelayDecoder.pathOf(relayPath { path = "bad path" }, cut).shouldBeNull()
      RelayDecoder.pathOf(relayPath { path = "a?b" }, cut).shouldBeNull()
      RelayDecoder.pathOf(relayPath { path = "" }, cut).shouldBeNull()
      RelayDecoder.pathOf(relayPath { path = "x".repeat(11) }, RelayCut(10)).shouldBeNull()
      RelayDecoder.pathOf(relayPath { path = "ok" }, cut).shouldNotBeNull()
    }

    "an unknown path state should show as pending, and an unknown activity kind be dropped" {
      val path = RelayDecoder.pathOf(
        relayPath {
        path = "p"
        state = "WAT"
        source = "WAT"
      },
        cut,
      ).shouldNotBeNull()
      path.state shouldBe PathState.PENDING
      path.source shouldBe PathSource.STATIC
      val entries =
        RelayDecoder.activityOf(
          listOf(
            relayActivityEntry { kind = "WAT" },
            relayActivityEntry { kind = AgentActivityKind.CONNECTED.name },
          ),
          cut,
        )
      entries.map { it.kind } shouldContainExactly listOf(AgentActivityKind.CONNECTED)
    }

    "an unknown connection state should show as connecting" {
      val header = RelayCodec.header(relaySnapshot()).toBuilder().apply { connectionBuilder.state = "WAT" }.build()
      val snapshot =
        RelayDecoder.snapshotOf(RelayDecoder.headerOf(header, cut), emptyList(), emptyList(), emptyList(), 0L)
      snapshot.connection.state shouldBe ConnectionState.CONNECTING
    }

    "a URL's credentials should be redacted again on the proxy" {
      val path = RelayDecoder.pathOf(
        relayPath {
        path = "p"
        url = "http://bob:pw@host/metrics"
      },
        cut,
      )!!
      path.url shouldNotContain "pw"
    }

    "history, feed, settings, and lists should be capped" {
      val path = RelayDecoder.pathOf(
        relayPath {
        path = "p"
        history.addAll(List(150) { relayScrape { } })
      },
        cut,
      )!!
      path.history.size shouldBe RelayLimits.HISTORY
      RelayDecoder.activityOf(
        List(1_500) { relayActivityEntry { kind = AgentActivityKind.CONNECTED.name } },
        cut,
      ).size shouldBe RelayLimits.FEED
      val groups =
        RelayDecoder.settingsOf(
          List(60) { relaySettingsGroup { rows.addAll(List(250) { relaySetting { } }) } },
          cut,
        )
      groups.size shouldBe RelayLimits.SETTINGS_GROUPS
      groups.forAll { it.rows.size shouldBe RelayLimits.SETTINGS_ROWS }
    }

    "a scrape summary should decode, with its optional filtered size" {
      val summary: ScrapeSummary =
        RelayDecoder.summaryOf(
          relayScrapeSummary {
            path = "p"
            statusCode = 200
            filteredBytes = 7
            durationMillis = 5
          },
          cut,
        )
      summary.statusCode shouldBe HttpStatusCode.OK
      summary.filteredBytes shouldBe 7L
      RelayDecoder.summaryOf(relayScrapeSummary { statusCode = 200 }, cut).filteredBytes.shouldBeNull()
    }

    "a time shifted past the range should clamp, not wrap" {
      RelayCut(10, Long.MAX_VALUE).instant(Long.MAX_VALUE - 1).shouldNotBeNull()
      RelayCut(10, 5_000L).instant(1_000L).toEpochMilliseconds() shouldBe 6_000L
    }
  }
}

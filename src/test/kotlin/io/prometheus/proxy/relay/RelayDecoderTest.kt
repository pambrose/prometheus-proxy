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
import io.prometheus.grpc.RelayPathKt
import com.google.protobuf.UnknownFieldSet
import io.kotest.matchers.booleans.shouldBeTrue
import io.prometheus.agent.AgentActivityLog
import io.prometheus.common.proxyOptions

class RelayDecoderTest : StringSpec() {
  private val cut = relayCut(1_000)

  // A field no proxy knows, as a newer agent's message could hold.
  private val unknown =
    UnknownFieldSet.newBuilder().addField(999, UnknownFieldSet.Field.newBuilder().addVarint(7).build()).build()

  // The row [block] builds, as the proxy decodes it, or null for one it refuses.
  private fun decoded(block: RelayPathKt.Dsl.() -> Unit) = RelayDecoder.pathOf(relayPath(block), cut)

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
      copy.feed(RelayDiffer("a1").full(sent), clock)
      val held = copy.snapshot.shouldNotBeNull()
      held.copy(uptime = sent.uptime).withoutRetryMarks() shouldBe sent.withoutRetryMarks()
      held.paths.map { it.failure?.retryAt != null } shouldBe sent.paths.map { it.failure?.retryAt != null }
      held.paths.map { it.path } shouldContainExactly listOf("a", "b", "c")
    }

    "a path with a character the proxy refuses should be dropped" {
      decoded { path = "bad path" }.shouldBeNull()
      decoded { path = "a?b" }.shouldBeNull()
      decoded { path = "" }.shouldBeNull()
      RelayDecoder.pathOf(relayPath { path = "x".repeat(11) }, relayCut(10)).shouldBeNull()
      decoded { path = "ok" }.shouldNotBeNull()
    }

    "an unknown path state should show as pending, and an unknown activity kind be dropped" {
      val path =
        decoded {
          path = "p"
          state = "WAT"
          source = "WAT"
        }.shouldNotBeNull()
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

    "a held activity entry should keep no field the proxy doesn't know, and an agent's few paths, but its count" {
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

    "a hostile feed entry's 1 MiB path should be cut to 4,096 characters with the proxy's limits at 0" {
      val settings = listOf("maxAgentFieldLength", "maxPathLength", "maxTargetUrlLength", "maxLabelsSizeBytes")
      val internal = proxyOptions(settings.map { "-Dproxy.internal.$it=0" }).configVals.proxy.internal
      val atZero = RelayCut(RelayFieldLimits.of(internal))
      // As long as a relay message can be, which a hostile agent sends uncut.
      val mebibyte = "p".repeat(RelayCodec.MAX_MESSAGE_BYTES)
      val entry =
        relayActivityEntry {
          kind = AgentActivityKind.CONNECTED.name
          paths.addAll(List(AgentActivityLog.MAX_SAMPLE_PATHS) { mebibyte })
          group = mebibyte
          detail = mebibyte
          pathCount = AgentActivityLog.MAX_SAMPLE_PATHS
        }
      val held = RelayDecoder.heldActivityOf(listOf(entry), atZero).single()
      held.pathsList.size shouldBe AgentActivityLog.MAX_SAMPLE_PATHS
      held.pathsList.forAll { it shouldBe mebibyte.take(RelayLimits.TEXT) }
      held.group.length shouldBe RelayLimits.TEXT
      held.detail.length shouldBe RelayLimits.TEXT
      // As its page shows it, too.
      RelayDecoder.activityOf(listOf(held), atZero).single().paths.forAll { it.length shouldBe RelayLimits.TEXT }
    }

    "a header should be held without any field the proxy doesn't know" {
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

    "an unknown connection state should show as connecting" {
      val header = RelayCodec.header(relaySnapshot()).toBuilder().apply { connectionBuilder.state = "WAT" }.build()
      val snapshot =
        RelayDecoder.snapshotOf(RelayDecoder.headerOf(header, cut), emptyList(), emptyList(), emptyList(), 0L)
      snapshot.connection.state shouldBe ConnectionState.CONNECTING
    }

    "a URL's credentials should be redacted again on the proxy" {
      val path =
        decoded {
          path = "p"
          url = "http://bob:pw@host/metrics"
        }.shouldNotBeNull()
      path.url shouldNotContain "pw"
    }

    "history, feed, settings, and lists should be capped" {
      val path =
        decoded {
          path = "p"
          history.addAll(List(150) { relayScrape { } })
        }.shouldNotBeNull()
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
      relayCut(10, Long.MAX_VALUE).instant(Long.MAX_VALUE - 1).shouldNotBeNull()
      relayCut(10, 5_000L).instant(1_000L).toEpochMilliseconds() shouldBe 6_000L
    }
  }
}

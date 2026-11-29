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

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeInRange
import io.kotest.matchers.shouldBe
import io.ktor.http.HttpStatusCode
import io.prometheus.agent.AgentActivityEntry
import io.prometheus.agent.AgentActivityKind
import io.prometheus.agent.AgentPathManager.RegistrationFailure
import io.prometheus.agent.AgentScrapeRecord
import io.prometheus.agent.PathSource
import io.prometheus.agent.ShownFailure
import io.prometheus.agent.dashboard.AgentPathView
import io.prometheus.agent.dashboard.AgentSnapshot
import io.prometheus.agent.dashboard.ConnectionState
import io.prometheus.agent.dashboard.ConnectionView
import io.prometheus.agent.dashboard.DiscoveryView
import io.prometheus.agent.dashboard.EndpointView
import io.prometheus.agent.dashboard.FilterView
import io.prometheus.agent.dashboard.PathState
import io.prometheus.common.dashboard.ScrapeSummary
import io.prometheus.common.dashboard.Setting
import io.prometheus.common.dashboard.SettingsGroup
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

class RelayCodecTest : StringSpec() {
  private val at = Instant.fromEpochMilliseconds(1_700_000_000_000L)

  private fun snapshot(discovery: DiscoveryView?) =
    AgentSnapshot(
      agentName = "agent-1",
      agentId = "A1",
      launchId = "L1",
      uptime = 90.seconds,
      backlog = 2,
      connection =
        ConnectionView(
          state = ConnectionState.CONNECTED,
          endpoints = listOf(EndpointView("proxy:50051", true, ShownFailure("boom", at))),
          since = at,
          connects = 3,
          transport = "TLS",
          tokenSet = true,
        ),
      paths = emptyList(),
      discovery = discovery,
      pathHistorySize = 5,
      scrapeNowEnabled = true,
    )

  private fun failure(retryIn: Duration?) =
    RegistrationFailure(
      reason = ShownFailure("no", at),
      refused = false,
      retrying = true,
      retryAt = retryIn?.let { TimeSource.Monotonic.markNow() + it },
      takenOver = true,
    )

  private fun pathView(
    failure: RegistrationFailure? = null,
    source: PathSource = PathSource.STATIC,
    state: PathState = PathState.REGISTERED,
  ) = AgentPathView(
    path = "app",
    source = source,
    url = "http://localhost:9100/metrics",
    state = state,
    name = "App",
    labels = "{}",
    failure = failure,
    filter = FilterView(listOf("a"), listOf("b"), 4L, 5L, "why"),
    history = listOf(AgentScrapeRecord(200, "success", 12L, 100L, 90L, true, false, "", true, at)),
  )

  init {
    "header should carry the agent-level parts, the discovery absent when the agent has none" {
      RelayCodec.header(snapshot(discovery = null)).run {
        agentName shouldBe "agent-1"
        launchId shouldBe "L1"
        uptimeMillis shouldBe 90_000L
        connection.state shouldBe "CONNECTED"
        connection.sinceMillis shouldBe at.toEpochMilliseconds()
        connection.endpointsList.single().failure.message shouldBe "boom"
        hasDiscovery().shouldBeFalse()
      }
    }

    "header should carry the time it was built, from the clock" {
      val clock =
        object : Clock {
          override fun now(): Instant = at
        }
      RelayCodec.header(snapshot(null), clock).sentAtMillis shouldBe at.toEpochMilliseconds()
    }

    "header should carry the discovery when the agent has one" {
      val discovery =
        DiscoveryView("d.conf", 30, ShownFailure("bad", at), 2, listOf("x" to "http://u"), listOf("c"), listOf("d"))
      RelayCodec.header(snapshot(discovery)).discovery.run {
        file shouldBe "d.conf"
        intervalSecs shouldBe 30
        failure.message shouldBe "bad"
        skippedList.single().url shouldBe "http://u"
        collisionsList shouldBe listOf("c")
        duplicatesList shouldBe listOf("d")
      }
    }

    "path should carry a registration failure's remaining retry, -1 when none is scheduled" {
      RelayCodec.path(pathView(failure = failure(retryIn = 3.seconds))).failure.retryInMillis shouldBeInRange
        2_000L..3_000L
      RelayCodec.path(pathView(failure = failure(retryIn = null))).failure.retryInMillis shouldBe -1L
      RelayCodec.path(pathView(failure = failure(retryIn = (-3).seconds))).failure.retryInMillis shouldBe 0L
    }

    "path should carry its filter and history, and no failure when it has none" {
      RelayCodec.path(pathView()).run {
        hasFailure().shouldBeFalse()
        filter.allowList shouldBe listOf("a")
        filter.failedOpen shouldBe "why"
        historyList shouldHaveSize 1
        historyList.single().fromProxyDashboard.shouldBeTrue()
        historyList.single().atMillis shouldBe at.toEpochMilliseconds()
      }
    }

    "enums should travel as their names" {
      RelayCodec.path(pathView(source = PathSource.DISCOVERED, state = PathState.RETRYING)).run {
        source shouldBe "DISCOVERED"
        state shouldBe "RETRYING"
      }
    }

    "settings and activity should keep their fields, an unset time as 0" {
      RelayCodec.settings(listOf(SettingsGroup("G", listOf(Setting("n", "v"), Setting("m", "w", at))))).single().run {
        title shouldBe "G"
        rowsList[0].atMillis shouldBe 0L
        rowsList[1].atMillis shouldBe at.toEpochMilliseconds()
      }
      RelayCodec.activity(
        listOf(AgentActivityEntry(at, AgentActivityKind.PATH_REFUSED, listOf("p"), 2, "d", "g", 7)),
      ).single().run {
        kind shouldBe "PATH_REFUSED"
        pathsList shouldBe listOf("p")
        count shouldBe 2
        pathCount shouldBe 7
        group shouldBe "g"
      }
    }

    "strings should be cut to 4,096 characters, and a path's history to its newest 100 records" {
      val long = "x".repeat(10_000)
      val record = AgentScrapeRecord(200, "success", 12L, 100L, 90L, true, false, "", true, at)
      val view =
        pathView().copy(
          url = long,
          labels = long,
          history = List(150) { record.copy(durationMillis = it.toLong()) },
        )
      RelayCodec.path(view).run {
        url.length shouldBe 4_096
        labels.length shouldBe 4_096
        historyList shouldHaveSize 100
        historyList.first().durationMillis shouldBe 0L
        historyList.last().durationMillis shouldBe 99L
      }
      RelayCodec.activity(listOf(AgentActivityEntry(at, AgentActivityKind.PATH_REFUSED, listOf(long), 1, long)))
        .single()
        .run {
          detail.length shouldBe 4_096
          pathsList.single().length shouldBe 4_096
        }
      RelayCodec.settings(listOf(SettingsGroup("G", listOf(Setting("n", long))))).single().rowsList.single()
        .value.length shouldBe 4_096
    }

    "a header's and a filter's lists should keep their first 1,000 entries" {
      val many = List(1_500) { "n$it" }
      val discovery = DiscoveryView("d.conf", 30, null, 2, many.map { it to "http://u" }, many, many)
      RelayCodec.header(snapshot(discovery)).discovery.run {
        skippedCount shouldBe 1_000
        collisionsCount shouldBe 1_000
        duplicatesList.last() shouldBe "n999"
      }
      val endpoints = List(1_500) { EndpointView("e$it", false) }
      RelayCodec.header(snapshot(null).copy(connection = snapshot(null).connection.copy(endpoints = endpoints)))
        .connection.endpointsCount shouldBe 1_000
      RelayCodec.path(pathView().copy(filter = FilterView(many, many, 0L, 0L))).filter.run {
        allowCount shouldBe 1_000
        denyCount shouldBe 1_000
      }
    }

    "a cut should not end in half a surrogate pair" {
      val text = "x".repeat(4_095) + "\uD83D\uDE00"
      RelayCodec.path(pathView().copy(url = text)).url shouldBe "x".repeat(4_095)
    }

    "summary should carry every field, the filtered size absent when unset" {
      val summary =
        ScrapeSummary("p", HttpStatusCode.OK, "success", 250.milliseconds, 10L, "text/plain", 1, 2, true, "", "x", true)
      RelayCodec.summary(summary).run {
        statusCode shouldBe 200
        durationMillis shouldBe 250L
        families shouldBe 1
        samples shouldBe 2
        hasEof.shouldBeTrue()
        isWhole.shouldBeTrue()
        hasFilteredBytes().shouldBeFalse()
      }
      RelayCodec.summary(summary.copy(filteredBytes = 4L)).filteredBytes shouldBe 4L
    }
  }
}

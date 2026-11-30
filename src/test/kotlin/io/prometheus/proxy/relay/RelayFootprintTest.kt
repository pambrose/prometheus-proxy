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
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.prometheus.agent.AgentPathManager.RegistrationFailure
import io.prometheus.agent.ShownFailure
import io.prometheus.agent.dashboard.FilterView
import io.prometheus.agent.dashboard.PathState
import io.prometheus.agent.relay.RelayCodec
import io.prometheus.common.dashboard.Setting
import io.prometheus.common.dashboard.SettingsGroup
import io.prometheus.grpc.RelayHeader
import io.prometheus.grpc.relayActivityEntry
import io.prometheus.grpc.relayPath
import io.prometheus.proxy.relay.RelayFootprint.ELEMENT
import io.prometheus.proxy.relay.RelayFootprint.ENTRY
import io.prometheus.proxy.relay.RelayFootprint.FAILURE
import io.prometheus.proxy.relay.RelayFootprint.FILTER
import io.prometheus.proxy.relay.RelayFootprint.GROUP
import io.prometheus.proxy.relay.RelayFootprint.HEADER
import io.prometheus.proxy.relay.RelayFootprint.HEADER_ELEMENT
import io.prometheus.proxy.relay.RelayFootprint.ROW
import io.prometheus.proxy.relay.RelayFootprint.SCRAPE
import io.prometheus.proxy.relay.RelayFootprint.SETTING
import io.prometheus.proxy.relay.RelayFootprint.STRING

class RelayFootprintTest : StringSpec() {
  // What [labels] add to a row's footprint.
  private fun labelled(labels: String) =
    RelayFootprint.row(relayView("p").copy(labels = labels)) - RelayFootprint.row(relayView("p"))

  init {
    "a row should count each string's characters, and an allowance for each object it holds" {
      val view =
        relayView("abc", url = "http://h/m").copy(
          state = PathState.RETRYING,
          failure = RegistrationFailure(
            ShownFailure("busy", relayAt),
            refused = false,
            retrying = true,
            retryAt = null,
          ),
          filter = FilterView(listOf("a", ""), listOf("bb"), 0, 0, failedOpen = "oops"),
          history = listOf(relayScrape(), relayScrape().copy(failure = "refused")),
        )
      RelayFootprint.row(view) shouldBe
        // The path and URL; the name and labels are empty.
        ROW + (STRING + 3) + (STRING + 10) +
        FAILURE + (STRING + 4) +
        // Each pattern's slot, the empty one's alone, and why it failed open.
        FILTER + (ELEMENT + STRING + 1) + ELEMENT + (ELEMENT + STRING + 2) + (STRING + 4) +
        // Each scrape's outcome, "success", and the second's failure.
        2 * (SCRAPE + STRING + 7) + (STRING + 7)
    }

    "an empty string should count nothing, and a string with a character past Latin-1 two bytes a character" {
      labelled("") shouldBe 0L
      labelled("\u00e9".repeat(10)) shouldBe STRING + 10
      labelled("\u0101".repeat(10)) shouldBe STRING + 20
      labelled("a".repeat(9) + "\u0101") shouldBe STRING + 20
      // A surrogate pair is two characters.
      labelled("\uD83D\uDE00") shouldBe STRING + 4
    }

    "a row should count what the proxy holds of it, not what the agent sent" {
      val sent = RelayCodec.path(relayView("p", history = 100))
      val held = RelayDecoder.pathOf(sent, relayCut(0), maxHistory = 20).shouldNotBeNull()
      RelayFootprint.row(held) shouldBe RelayFootprint.row(relayView("p", history = 20))

      // A URL whose query a redaction lengthens counts at its held length.
      val url = "http://h/m?" + "a=b&".repeat(100)
      val redacted =
        RelayDecoder.pathOf(
          relayPath {
            path = "p"
            this.url = url
          },
          relayCut(0),
        ).shouldNotBeNull()
      redacted.url.length shouldBeGreaterThan url.length
      RelayFootprint.row(redacted) shouldBe ROW + (STRING + 1) + (STRING + redacted.url.length)
    }

    "a feed entry should count its strings, and a slot for each of its paths" {
      val entry =
        relayActivityEntry {
          atMillis = 5
          kind = "CONNECTED"
          paths.addAll(listOf("p1", "", "p22"))
          count = 3
          detail = "d"
        }
      RelayFootprint.entry(entry) shouldBe
        ENTRY + (STRING + 9) + (STRING + 1) + (ELEMENT + STRING + 2) + ELEMENT + (ELEMENT + STRING + 3)
    }

    "settings should count each group and row, and their strings" {
      val groups =
        listOf(
          SettingsGroup("Agent", listOf(Setting("name", "a1"), Setting("since", "", relayAt))),
          SettingsGroup("", emptyList()),
        )
      RelayFootprint.settings(groups) shouldBe
        GROUP + (STRING + 5) + SETTING + (STRING + 4) + (STRING + 2) + SETTING + (STRING + 5) + GROUP
    }

    "a header should count its encoded size, and each element of its lists" {
      // One endpoint, and a skipped entry, a collision, and a duplicate.
      val header = RelayCodec.header(relaySnapshot(discovery = relayDiscovery()))
      RelayFootprint.header(header) shouldBe HEADER + header.serializedSize + 4 * HEADER_ELEMENT
      RelayFootprint.header(RelayHeader.getDefaultInstance()) shouldBe HEADER
    }

    "an honest agent at the defaults should take less than four fifths of a copy's budget" {
      val snapshot = honestSnapshot()
      val held =
        snapshot.paths.sumOf { RelayFootprint.row(it) } +
          RelayCodec.activity(snapshot.activity).sumOf { RelayFootprint.entry(it) } +
          RelayFootprint.settings(snapshot.settings) +
          RelayFootprint.header(RelayCodec.header(snapshot))
      held shouldBeLessThan RelayLimits.MAX_COPY_BYTES * 4 / 5
    }
  }
}

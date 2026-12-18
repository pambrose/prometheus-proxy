@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.relay

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.prometheus.agent.AgentActivityEntry
import io.prometheus.agent.AgentPathManager.RegistrationFailure
import io.prometheus.agent.AgentScrapeRecord
import io.prometheus.agent.ShownFailure
import io.prometheus.agent.dashboard.AgentPathView
import io.prometheus.agent.dashboard.ConnectionView
import io.prometheus.agent.dashboard.DiscoveryView
import io.prometheus.agent.dashboard.EndpointView
import io.prometheus.agent.dashboard.FilterView
import io.prometheus.agent.dashboard.PathState
import io.prometheus.agent.dashboard.SkippedEntry
import io.prometheus.agent.relay.RelayCodec
import io.prometheus.common.dashboard.DashboardPage.HistoryRun
import io.prometheus.common.dashboard.Setting
import io.prometheus.common.dashboard.SettingsGroup
import io.prometheus.grpc.RelayHeader
import io.prometheus.grpc.relayActivityEntry
import io.prometheus.grpc.relayConnection
import io.prometheus.grpc.relayEndpoint
import io.prometheus.grpc.relayFailure
import io.prometheus.grpc.relayHeader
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
import java.lang.reflect.Modifier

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
          filter = FilterView(["a", ""], ["bb"], 0, 0, failedOpen = "oops"),
          history = [relayScrape(), relayScrape().copy(failure = "refused")],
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
          paths.addAll(["p1", "", "p22"])
          count = 3
          detail = "d"
        }
      RelayFootprint.entry(entry) shouldBe
        ENTRY + (STRING + 9) + (STRING + 1) + (ELEMENT + STRING + 2) + ELEMENT + (ELEMENT + STRING + 3)
    }

    "settings should count each group and row, and their strings" {
      val groups =
        [
          SettingsGroup("Agent", [Setting("name", "a1"), Setting("since", "", relayAt)]),
          SettingsGroup("", []),
        ]
      RelayFootprint.settings(groups) shouldBe
        GROUP + (STRING + 5) + SETTING + (STRING + 4) + (STRING + 2) + SETTING + (STRING + 5) + GROUP
    }

    "a header should count each string's characters, and an allowance for each element of its lists" {
      // One endpoint, and a skipped entry, a collision, and a duplicate.
      val header = RelayCodec.header(relaySnapshot(discovery = relayDiscovery()))
      RelayFootprint.header(header) shouldBe
        // The agent's name, ID, and launch ID, and the connection's state and transport.
        HEADER + (STRING + 7) + (STRING + 2) + (STRING + 2) + (STRING + 9) + (STRING + 3) +
        // The endpoint's spec and failure.
        HEADER_ELEMENT + (STRING + 11) + (STRING + 4) +
        // The discovery's file and failure, its skipped entry's path and URL, its collision, and its duplicate.
        (STRING + 17) + (STRING + 10) + HEADER_ELEMENT + (STRING + 3) + (STRING + 10) +
        (ELEMENT + STRING + 2) + (ELEMENT + STRING + 2)
      RelayFootprint.header(RelayHeader.getDefaultInstance()) shouldBe HEADER
    }

    // Each allowance is the heap measured for its objects as they were, so a held class that gains a field, or a
    // cache, holds more than the estimate says, and the heap a copy holds could pass 1.6 times its budget unnoticed.
    // Its count changes here first, with the allowances to measure again.
    "each class a copy holds should have the fields its allowance was measured with" {
      val measured =
        mapOf(
          AgentPathView::class.java to 10,
          HistoryRun::class.java to 2,
          AgentScrapeRecord::class.java to 10,
          RegistrationFailure::class.java to 5,
          ShownFailure::class.java to 2,
          FilterView::class.java to 5,
          AgentActivityEntry::class.java to 7,
          SettingsGroup::class.java to 2,
          Setting::class.java to 3,
          ConnectionView::class.java to 7,
          EndpointView::class.java to 3,
          DiscoveryView::class.java to 7,
          SkippedEntry::class.java to 2,
        )
      measured.forEach { (held, fields) ->
        val names = held.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }.map { it.name }
        withClue(
          "${held.simpleName} holds $names, not the $fields fields RelayFootprint's allowances were measured " +
            "with: measure its objects' heap again, as RelayFootprint's KDoc says, and set its allowance from it",
        ) {
          names.size shouldBe fields
        }
      }
    }

    // Counted at its encoded size, a string with one character past Latin-1 counted about half what the JVM holds.
    "a header should count a string with a character past Latin-1 at two bytes a character" {
      val message = "x".repeat(RelayLimits.TEXT - 1) + "\u0100"
      val header =
        relayHeader {
          agentName = "\u0100"
          connection =
            relayConnection {
              endpoints += relayEndpoint { failure = relayFailure { this.message = message } }
            }
        }
      RelayFootprint.header(header) shouldBe
        HEADER + (STRING + 2) + HEADER_ELEMENT + (STRING + 2L * RelayLimits.TEXT)
      RelayFootprint.header(header) shouldBeGreaterThan 2L * header.serializedSize
    }
  }
}

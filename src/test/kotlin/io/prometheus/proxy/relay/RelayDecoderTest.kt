@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.relay

import io.kotest.assertions.assertSoftly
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
import io.prometheus.grpc.relayConnection
import io.prometheus.grpc.relayEndpoint
import io.prometheus.grpc.relayFailure
import io.prometheus.grpc.relayFilter
import io.prometheus.grpc.relayHeader
import io.prometheus.grpc.relayRegistrationFailure
import io.prometheus.grpc.relaySkipped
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

class RelayDecoderTest : StringSpec() {
  private val cut = relayCut(1_000)

  // A field no proxy knows, as a newer agent's message could hold.
  private val unknown =
    UnknownFieldSet.newBuilder().addField(999, UnknownFieldSet.Field.newBuilder().addVarint(7).build()).build()

  // The row [block] builds, as the proxy decodes it, or null for one it refuses.
  private fun decoded(block: RelayPathKt.Dsl.() -> Unit) = RelayDecoder.pathOf(relayPath(block), cut)

  init {
    "a login in a proxy's address should be masked wherever the agent names the proxy" {
      val endpoint = "[bob:hunter2@proxy-b:1]:50051"
      val header =
        relayHeader {
          connection =
            relayConnection {
              endpoints +=
                relayEndpoint {
                  spec = endpoint
                  failure = relayFailure { message = "Connection refused: $endpoint" }
                }
            }
        }
      val endpoints = RelayDecoder.headerOf(header, cut).connection.endpointsList
      val settings =
        RelayDecoder.settingsOf(
          [
            relaySettingsGroup {
              rows +=
                ["Proxy endpoints", "Agent name"].map { row ->
                  relaySetting {
                    name = row
                    value = "a:1, $endpoint"
                  }
                }
            },
          ],
          cut,
        )
      val entries =
        RelayDecoder.heldActivityOf(
          AgentActivityKind.entries.map { entry ->
            relayActivityEntry {
              kind = entry.name
              detail = "from a:1 to $endpoint"
            }
          },
          cut,
        )

      assertSoftly {
        endpoints.single().spec shouldBe "***@proxy-b:1]:50051"
        endpoints.single().failure.message shouldBe "Connection refused: [***@proxy-b:1]:50051"
        settings.single().rows.map { it.value } shouldBe
          ["a:1, [***@proxy-b:1]:50051", "a:1, $endpoint"]
        entries.filter { "hunter2" !in it.detail }.map { it.kind } shouldContainExactly
          ["CONNECTED", "DISCONNECTED", "CONNECT_FAILED", "FAILED_OVER", "FAILED_BACK"]
      }
    }

    "a snapshot should come back as it was sent, but for the retry's mark" {
      val sent =
        relaySnapshot(
          paths = [retryingView("a"), relayView("b", history = 3), retryingView("c", retryAt = null)],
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
      held.paths.map { it.path } shouldContainExactly ["a", "b", "c"]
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
          [
            relayActivityEntry { kind = "WAT" },
            relayActivityEntry { kind = AgentActivityKind.CONNECTED.name },
          ],
          cut,
        )
      entries.map { it.kind } shouldContainExactly [AgentActivityKind.CONNECTED]
    }

    "a held activity entry should keep no field the proxy doesn't know, and an agent's few paths, but its count" {
      val entry =
        relayActivityEntry {
          kind = AgentActivityKind.CONNECTED.name
          paths.addAll(List(300) { "p$it" })
          pathCount = 300
        }.toBuilder().setUnknownFields(unknown).build()
      entry.unknownFields.hasField(999).shouldBeTrue()
      val held = RelayDecoder.heldActivityOf([entry], relayCut(100)).single()
      held.unknownFields.asMap().isEmpty().shouldBeTrue()
      // As many as the agent's own feed names of an entry's paths.
      held.pathsList shouldContainExactly List(AgentActivityLog.MAX_SAMPLE_PATHS) { "p$it" }
      held.pathCount shouldBe 300
    }

    "a hostile feed entry's 1 MiB path should be cut to 4,096 characters with the proxy's limits at 0" {
      val atZero = relayCut(0)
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
      val held = RelayDecoder.heldActivityOf([entry], atZero).single()
      held.pathsList.size shouldBe AgentActivityLog.MAX_SAMPLE_PATHS
      held.pathsList.forAll { it shouldBe mebibyte.take(RelayLimits.TEXT) }
      held.group.length shouldBe RelayLimits.TEXT
      held.detail.length shouldBe RelayLimits.TEXT
      // As its page shows it, too.
      RelayDecoder.activityOf([held], atZero).single().paths.forAll { it.length shouldBe RelayLimits.TEXT }
    }

    "a header should be held without any field the proxy doesn't know" {
      val header = RelayCodec.header(relaySnapshot(discovery = relayDiscovery()))
      val dirty =
        header.toBuilder().setUnknownFields(unknown).apply {
          connectionBuilder.unknownFields = unknown
          discoveryBuilder.unknownFields = unknown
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
        RelayDecoder.snapshotOf(RelayDecoder.headerOf(header, cut), [], [], [], 0L)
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

    "the credentials in a scrape's failure should be redacted again on the proxy" {
      val sent = "Connect timeout has expired [url=http://bob:Sek/ret2@host/metrics, connect_timeout=5 ms]"
      val shown = "Connect timeout has expired [url=http://***@host/metrics, connect_timeout=5 ms]"

      val path =
        decoded {
          path = "p"
          history.add(relayScrape { failure = sent })
        }.shouldNotBeNull()
      path.history.single().failure shouldBe shown
      RelayDecoder.summaryOf(relayScrapeSummary { failure = sent }, cut).failure shouldBe shown
    }

    // Each kind of string to its own setting's limit, below the 4,096 characters of free text: a 5,000-character value
    // in every field, each kind's limit apart, so a field cut as another kind fails.
    "each relayed string should be cut to its kind's limit, and free text to 4,096 characters" {
      val cut = RelayCut(RelayFieldLimits.of(field = 10, path = 20, url = 30, labels = 40))
      val long = "x".repeat(5_000)
      val text = RelayLimits.TEXT

      val row =
        RelayDecoder.pathOf(
          relayPath {
            path = "p".repeat(20)
            url = "http://h/$long"
            name = long
            labels = long
            failure = relayRegistrationFailure { reason = relayFailure { message = long } }
            filter =
              relayFilter {
                allow += long
                deny += long
                failedOpen = long
              }
            history += relayScrape {
              outcome = long
              failure = long
            }
          },
          cut,
        ).shouldNotBeNull()
      [row.url, row.name, row.labels].map { it.length } shouldBe [30, 10, 40]
      row.failure.shouldNotBeNull().reason.message.length shouldBe text
      row.filter.shouldNotBeNull().apply {
        [allow.single(), deny.single(), failedOpen.shouldNotBeNull()].map { it.length } shouldBe [text, text, text]
      }
      row.history.single().apply { [outcome, failure].map { it.length } shouldBe [10, text] }
      // A path past its limit is refused, never cut.
      RelayDecoder.pathOf(relayPath { path = "p".repeat(21) }, cut).shouldBeNull()

      val header =
        RelayDecoder.headerOf(
          relayHeader {
            agentName = long
            agentId = long
            launchId = long
            connection =
              relayConnection {
                state = long
                transport = long
                endpoints += relayEndpoint {
                  spec = long
                  failure = relayFailure { message = long }
                }
              }
            discovery =
              io.prometheus.grpc.relayDiscovery {
                file = long
                failure = relayFailure { message = long }
                skipped += relaySkipped {
                  path = long
                  url = "http://h/$long"
                }
                collisions += long
                duplicates += long
              }
          },
          cut,
        )
      val connection = header.connection
      val endpoint = connection.endpointsList.single()
      [header.agentName, header.agentId, header.launchId, connection.state, connection.transport, endpoint.spec]
        .map { it.length } shouldBe List(6) { 10 }
      endpoint.failure.message.length shouldBe text
      header.discovery.apply {
        val skip = skippedList.single()
        [file, failure.message, skip.path, skip.url, collisionsList.single(), duplicatesList.single()]
          .map { it.length } shouldBe [text, text, text, 30, text, text]
      }

      val entry =
        RelayDecoder.heldActivityOf(
          [
            relayActivityEntry {
              kind = long
              paths += long
              detail = long
              group = long
            },
          ],
          cut,
        ).single()
      [entry.kind, entry.pathsList.single(), entry.detail, entry.group].map { it.length } shouldBe [10, 20, text, 10]
      val shown =
        RelayDecoder.activityOf(
          [
            relayActivityEntry {
              kind = AgentActivityKind.CONNECTED.name
              paths += long
              detail = long
              group = long
            },
          ],
          cut,
        ).single()
      [shown.paths.single(), shown.detail, shown.group].map { it.length } shouldBe [20, text, 10]

      val group =
        RelayDecoder.settingsOf(
          [
            relaySettingsGroup {
              title = long
              rows += relaySetting {
                name = long
                value = long
              }
            },
          ],
          cut,
        ).single()
      [group.title, group.rows.single().name, group.rows.single().value].map { it.length } shouldBe [10, 10, text]

      val summary =
        RelayDecoder.summaryOf(
          relayScrapeSummary {
            path = long
            statusCode = 200
            outcome = long
            contentType = long
            failure = long
            excerpt = long
          },
          cut,
        )
      [summary.path, summary.outcome, summary.contentType, summary.failure, summary.excerpt].map { it.length } shouldBe
        [20, 10, 10, text, ScrapeSummary.MAX_EXCERPT_CHARS]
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

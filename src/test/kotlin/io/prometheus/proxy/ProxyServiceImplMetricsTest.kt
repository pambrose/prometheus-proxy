@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import ch.qos.logback.classic.Level
import io.grpc.Status
import io.grpc.StatusException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.prometheus.Proxy
import io.prometheus.common.CountingProxyMetrics
import io.prometheus.common.DefaultObjects.EMPTY_INSTANCE
import io.prometheus.common.captureLogs
import io.prometheus.common.levelsOf
import io.prometheus.common.testConfigVals
import io.prometheus.grpc.agentInfo
import io.prometheus.grpc.dashboardUpdate
import io.prometheus.grpc.heartBeatRequest
import io.prometheus.grpc.registerPathRequest
import io.prometheus.grpc.registerAgentRequest
import io.prometheus.proxy.relay.AgentRelayRegistry
import io.prometheus.proxy.relay.RelayUpdateLimit
import io.prometheus.proxy.relay.relayLimits
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList

// What each RPC counts in the proxy's metrics: a connect only once it's accepted, a refusal by why, a heartbeat only
// once it's accepted, every path rejection by cause, a call naming another agent by its RPC, a result that came too
// late, a chunked transfer whose scrape ended first, and how long a scrape waited for its agent's stream. Each test
// reads real collectors (CountingProxyMetrics), so it checks the count and its label, not only that a counter was read.
class ProxyServiceImplMetricsTest : StringSpec() {
  // A mocked proxy with real context, path, and scrape managers, the counts its metrics { } blocks make, and the
  // service a test calls.
  private class Fixture(
    transportFilterDisabled: Boolean = false,
    val contextManager: AgentContextManager = AgentContextManager(isTestMode = true),
  ) {
    val counts = CountingProxyMetrics()
    val scrapeRequestManager = ScrapeRequestManager()
    val options =
      mockk<ProxyOptions>(relaxed = true).also { every { it.transportFilterDisabled } returns transportFilterDisabled }
    val proxy: Proxy =
      counts.installOn(mockk(relaxed = true)).also { proxy ->
        every { proxy.options } returns options
        every { proxy.proxyConfigVals } returns CONFIG_VALS.proxy
        every { proxy.agentContextManager } returns contextManager
        every { proxy.scrapeRequestManager } returns scrapeRequestManager
        every { proxy.pathManager } returns ProxyPathManager(proxy, isTestMode = true)
        every { proxy.isRunning } returns true
        every { proxy.isStartingOrRunning } returns true
      }
    val service = ProxyServiceImpl(proxy)

    // An agent the proxy has, connected.
    fun connectedAgent() = AgentContext("agent-host").also { contextManager.addAgentContext(it) }

    // This fixture, its proxy's agent screens on, with a relay registry of its own.
    fun withRelay(): Fixture =
      apply {
        every { options.dashboardAgentScreens } returns true
        every { proxy.relayRegistry } returns AgentRelayRegistry(relayLimits(0), 0)
      }

    // A scrape of a newly connected agent, which the proxy tracks.
    fun trackScrape(dashboardScrape: Boolean = false): ScrapeRequestWrapper =
      ScrapeRequestWrapper(connectedAgent(), "metrics", "", "", null, false, dashboardScrapeVal = dashboardScrape)
        .also { scrapeRequestManager.tryAddToScrapeRequestMap(it, Int.MAX_VALUE) }
  }

  init {
    // ==================== connects ====================

    "an accepted connect should count as a connect, and no refusal" {
      val fixture = Fixture()

      fixture.service.connectAgent(EMPTY_INSTANCE) shouldBe EMPTY_INSTANCE

      fixture.counts.connects.get() shouldBe 1.0
      fixture.counts.connectRefusals.collect().dataPoints.size shouldBe 0
    }

    "a connect with a mismatched transportFilterDisabled should count a refusal, and no connect" {
      val filterOff = Fixture(transportFilterDisabled = true)
      val filterOn = Fixture()

      shouldThrow<StatusException> { filterOff.service.connectAgent(EMPTY_INSTANCE) }
      shouldThrow<StatusException> { filterOn.service.connectAgentWithTransportFilterDisabled(EMPTY_INSTANCE) }

      [filterOff, filterOn].forEach { fixture ->
        fixture.counts.connects.get() shouldBe 0.0
        fixture.counts.connectRefusals.labelValues(ProxyMetrics.REFUSAL_TRANSPORT_FILTER_MISMATCH).get() shouldBe 1.0
      }
    }

    // proxy_connect_count_total went up before the maxAgentsPerIdentity check, so a refused connect counted as one.
    "a connect over maxAgentsPerIdentity should count an identity_limit refusal, and no connect" {
      val contextManager = mockk<AgentContextManager>(relaxed = true)
      every { contextManager.addAgentContextWithinLimit(any(), any()) } returns false
      val fixture = Fixture(transportFilterDisabled = true, contextManager = contextManager)

      shouldThrow<StatusException> { fixture.service.connectAgentWithTransportFilterDisabled(EMPTY_INSTANCE) }

      fixture.counts.connects.get() shouldBe 0.0
      fixture.counts.connectRefusals.labelValues(ProxyMetrics.REFUSAL_IDENTITY_LIMIT).get() shouldBe 1.0
    }

    // Not a binding mismatch, whose alert takes any for an attack: the agent did as the proxy's answer said.
    "an agent refused another's connection should count a shared_connection refusal, and be warned of once" {
      val fixture = Fixture()
      val connection = fixture.connectedAgent().agentId
      val events =
        captureLogs<ProxyServiceImpl>(Level.DEBUG) {
          onConnection(connection) {
            ["first", "second", "second"].forEach { name ->
              fixture.service.registerAgent(
                registerAgentRequest {
                  agentId = connection
                  agentName = name
                  launchId = "launch of $name"
                },
              )
            }
          }
        }

      fixture.counts.connectRefusals.labelValues(ProxyMetrics.REFUSAL_SHARED_CONNECTION).get() shouldBe 2.0
      fixture.counts.bindingMismatches.collect().dataPoints.size shouldBe 0
      events.levelsOf("Refused agent second: the connection it came on is agent first's") shouldBe
        [Level.WARN, Level.DEBUG]
    }

    "an accepted connect with the transport filter disabled should count as a connect" {
      val fixture = Fixture(transportFilterDisabled = true)

      fixture.service.connectAgentWithTransportFilterDisabled(EMPTY_INSTANCE)

      fixture.counts.connects.get() shouldBe 1.0
    }

    // ==================== heartbeats ====================

    // proxy_heartbeat_count_total counted every heartbeat, an evicted agent's refused ones included.
    "a heartbeat should count only when the proxy accepts it" {
      val fixture = Fixture()
      val agent = fixture.connectedAgent()

      fixture.service.sendHeartBeat(heartBeatRequest { agentId = agent.agentId }).valid shouldBe true
      fixture.service.sendHeartBeat(heartBeatRequest { agentId = "evicted-agent" }).valid shouldBe false

      fixture.counts.heartbeats.get() shouldBe 1.0
    }

    // ==================== path rejections and binding mismatches ====================

    // The counter counts every rejection, even one like this unknown agent's, which never reaches the activity feed.
    // The feed notes a connected agent's rejection once for each cause.
    "registerPath should count every rejection by its cause" {
      val fixture = Fixture()
      val request =
        registerPathRequest {
          agentId = "unknown-agent"
          path = "metrics"
        }

      repeat(2) { fixture.service.registerPath(request).valid shouldBe false }

      fixture.counts.pathRejections.labelValues("invalid_agent").get() shouldBe 2.0
    }

    "registerPath should not count an accepted path" {
      val fixture = Fixture()
      val request =
        registerPathRequest {
          agentId = fixture.connectedAgent().agentId
          path = "metrics"
        }

      fixture.service.registerPath(request).valid shouldBe true

      fixture.counts.pathRejections.collect().dataPoints.size shouldBe 0
    }

    "a call naming another connection's agentId should count a binding mismatch for its RPC" {
      val fixture = Fixture()
      val request =
        registerPathRequest {
          agentId = "other-agent"
          path = "metrics"
        }

      onConnection("connection-agent") {
        fixture.service.registerPath(request)
        fixture.service.sendHeartBeat(heartBeatRequest { agentId = "other-agent" })
      }

      fixture.counts.bindingMismatches.labelValues("registerPath").get() shouldBe 1.0
      fixture.counts.bindingMismatches.labelValues("sendHeartBeat").get() shouldBe 1.0
      fixture.counts.pathRejections.labelValues("binding_mismatch").get() shouldBe 1.0
    }

    "a result for a scrape sent to another agent should count a binding mismatch" {
      val fixture = Fixture()
      val scrape = fixture.trackScrape()

      onConnection("intruder-agent") {
        fixture.service.writeResponsesToProxy(flowOf(resultFrom("intruder-agent", scrape.scrapeId)))
      }

      fixture.counts.bindingMismatches.labelValues("writeResponsesToProxy").get() shouldBe 1.0
      fixture.counts.lateResults.get() shouldBe 0.0
    }

    // Refused at once, it was logged nowhere and counted nowhere (December 4 audit, #23).
    "a dashboard update stream naming a second agent should count a binding mismatch" {
      val fixture = Fixture(transportFilterDisabled = true).withRelay()
      val agent = fixture.connectedAgent()
      fixture.proxy.relayRegistry.register(agent.agentId, "launch-1", "relay-agent", "")
      val updates =
        flowOf(
          dashboardUpdate {
            agentId = agent.agentId
            keepalive = true
          },
          dashboardUpdate {
            agentId = "other-agent"
            keepalive = true
          },
        )

      val refused = shouldThrow<StatusException> { fixture.service.writeDashboardUpdatesToProxy(updates) }

      refused.status.code shouldBe Status.Code.PERMISSION_DENIED
      fixture.counts.bindingMismatches.labelValues("writeDashboardUpdatesToProxy").get() shouldBe 1.0
    }

    // ==================== relay refusals ====================

    // The relay's refusals were logged, but counted nowhere (December 4 audit, #23).
    "a relayed launch the registry refuses should count a relay refusal by its reason" {
      val fixture = Fixture().withRelay()
      val agent = fixture.connectedAgent()

      val response =
        fixture.service.registerAgent(
          registerAgentRequest {
            agentId = agent.agentId
            agentName = "relay-agent"
            launchId = "not a launch id!"
            dashboardRelay = true
          },
        )

      response.dashboardRelay shouldBe false
      fixture.counts.agentScreensRefusals.labelValues("invalid_launch").get() shouldBe 1.0
    }

    "a dashboard update past the relay's limit should count a relay refusal as too_large" {
      val fixture = Fixture().withRelay()

      val refused =
        shouldThrow<StatusException> {
          fixture.service.writeDashboardUpdatesToProxy(flowOf(RelayUpdateLimit.OVERSIZED))
        }

      refused.status.code shouldBe Status.Code.RESOURCE_EXHAUSTED
      fixture.counts.agentScreensRefusals.labelValues("too_large").get() shouldBe 1.0
    }

    // Refused before any update was read, these were counted nowhere, or logged.
    "a dashboard update stream the proxy granted no relay should count a relay refusal as not_granted" {
      val screensOff = Fixture()
      val notRegistered = Fixture(transportFilterDisabled = true).withRelay()
      val agent = notRegistered.connectedAgent()

      val refusals =
        [
          shouldThrow<StatusException> { screensOff.service.writeDashboardUpdatesToProxy(flowOf()) },
          shouldThrow<StatusException> {
            notRegistered.service.writeDashboardUpdatesToProxy(
              flowOf(
                dashboardUpdate {
                  agentId = agent.agentId
                  keepalive = true
                },
              ),
            )
          },
        ]

      refusals.map { it.status.code } shouldBe [Status.Code.FAILED_PRECONDITION, Status.Code.FAILED_PRECONDITION]
      [screensOff, notRegistered].forEach {
        it.counts.agentScreensRefusals.labelValues("not_granted").get() shouldBe 1.0
      }
    }

    // With agent auth off, an agent reconnecting while the proxy still holds its old connection waits for its launch:
    // the wait counts once, as connected, and each of its relay's update streams until then as the routine
    // not_registered, never not_granted, which ProxyAgentScreensRefusals alerts on (December 16 review, #16). Each
    // stream ends normally at its first update, unread past it, so the agent's relay counts and logs no failure.
    "an agent waiting for its launch should count connected once, and its update streams as not_registered" {
      val fixture = Fixture(transportFilterDisabled = true).withRelay()
      val old = fixture.connectedAgent()
      val reconnected = fixture.connectedAgent()
      val registrations =
        [old, reconnected].map { agent ->
          fixture.service.registerAgent(
            registerAgentRequest {
              agentId = agent.agentId
              agentName = "relay-agent"
              launchId = "launch-1"
              dashboardRelay = true
            },
          )
        }

      val ends =
        List(3) {
          fixture.service.writeDashboardUpdatesToProxy(
            flowOf(
              dashboardUpdate {
                agentId = reconnected.agentId
                keepalive = true
              },
              dashboardUpdate { agentId = reconnected.agentId },
            ),
          )
        }

      registrations.map { it.dashboardRelay } shouldBe [true, true]
      ends shouldBe List(3) { EMPTY_INSTANCE }
      fixture.counts.agentScreensRefusals.apply {
        labelValues("connected").get() shouldBe 1.0
        labelValues("not_registered").get() shouldBe 3.0
        labelValues("not_granted").get() shouldBe 0.0
      }
    }

    "a dashboard update stream whose first update names no agent should count a relay refusal as no_agent" {
      val fixture = Fixture(transportFilterDisabled = true).withRelay()

      val refused =
        shouldThrow<StatusException> {
          fixture.service.writeDashboardUpdatesToProxy(flowOf(dashboardUpdate { keepalive = true }))
        }

      refused.status.code shouldBe Status.Code.INVALID_ARGUMENT
      fixture.counts.agentScreensRefusals.labelValues("no_agent").get() shouldBe 1.0
    }

    "a dashboard update the registry refuses should count a relay refusal by its reason" {
      val fixture = Fixture(transportFilterDisabled = true).withRelay()
      val agent = fixture.connectedAgent()
      fixture.proxy.relayRegistry.register(agent.agentId, "launch-1", "relay-agent", "")
      val updates =
        flow {
          emit(
            dashboardUpdate {
              agentId = agent.agentId
              keepalive = true
            },
          )
          // The agent goes, as its connection closing takes it, while its stream still sends.
          fixture.proxy.relayRegistry.removed(agent.agentId)
          emit(dashboardUpdate { agentId = agent.agentId })
        }

      val refused = shouldThrow<StatusException> { fixture.service.writeDashboardUpdatesToProxy(updates) }

      refused.status.code shouldBe Status.Code.INVALID_ARGUMENT
      fixture.counts.agentScreensRefusals.labelValues("not_registered").get() shouldBe 1.0
    }

    // ==================== late results and abandoned transfers ====================

    "a result for a scrape no longer tracked should count as late, and a tracked one should not" {
      val fixture = Fixture()
      val scrape = fixture.trackScrape()
      val agentId = scrape.agentContext.agentId

      fixture.service.writeResponsesToProxy(
        flowOf(resultFrom(agentId, scrape.scrapeId + 1), resultFrom(agentId, scrape.scrapeId)),
      )

      fixture.counts.lateResults.get() shouldBe 1.0
      scrape.scrapeResults?.srScrapeId shouldBe scrape.scrapeId
    }

    "a chunked transfer for a scrape no longer tracked should count as one late result, and no abandoned transfer" {
      val fixture = Fixture()

      fixture.service.writeChunkedResponsesToProxy(transferFrom("agent", 42L).asFlow())

      fixture.counts.lateResults.get() shouldBe 1.0
      fixture.counts.abandonedTransfers.get() shouldBe 0.0
    }

    // The chunk or summary that found its scrape ended dropped the transfer at DEBUG, uncounted, though the handler's
    // removal and the stream's sweep each counted the same event as abandoned.
    "a chunked transfer whose scrape ends before its chunk or its summary should count as abandoned, once" {
      // The message the scrape's handler returns just before, at a timeout: the chunk (1) or the summary (2).
      [1, 2].forEach { endsBefore ->
        val fixture = Fixture()
        val scrape = fixture.trackScrape()
        val messages = transferFrom(scrape.agentContext.agentId, scrape.scrapeId)

        fixture.service.writeChunkedResponsesToProxy(
          flow {
            messages.forEachIndexed { i, message ->
              if (i == endsBefore)
                fixture.scrapeRequestManager.removeFromScrapeRequestMap(scrape.scrapeId)
              emit(message)
            }
          },
        )

        withClue("scrape ended before message $endsBefore") {
          fixture.counts.abandonedTransfers.get() shouldBe 1.0
          fixture.counts.lateResults.get() shouldBe 0.0
        }
      }
    }

    "a whole chunked transfer for a tracked scrape should count as neither late nor abandoned" {
      val fixture = Fixture()
      val scrape = fixture.trackScrape()

      fixture.service.writeChunkedResponsesToProxy(transferFrom(scrape.agentContext.agentId, scrape.scrapeId).asFlow())

      fixture.counts.abandonedTransfers.get() shouldBe 0.0
      fixture.counts.lateResults.get() shouldBe 0.0
      scrape.scrapeResults?.srScrapeId shouldBe scrape.scrapeId
    }

    // ==================== queue wait ====================

    "readRequestsFromProxy should record how long Prometheus's scrapes waited, and not a dashboard's" {
      val streamingAgent = mockk<AgentContext>(relaxed = true)
      val contextManager = mockk<AgentContextManager>(relaxed = true)
      every { contextManager.getAgentContext("streaming-agent") } returns streamingAgent
      val fixture = Fixture(contextManager = contextManager)
      val prometheusScrape = fixture.trackScrape()
      val dashboardScrape = fixture.trackScrape(dashboardScrape = true)
      every { streamingAgent.agentId } returns "streaming-agent"
      every { streamingAgent.isValid() } returnsMany [true, true, false]
      coEvery { streamingAgent.readScrapeRequest() } returns prometheusScrape andThen dashboardScrape

      val emitted = fixture.service.readRequestsFromProxy(agentInfo { agentId = "streaming-agent" }).toList()

      emitted.size shouldBe 2
      fixture.counts.queueWaitCount shouldBe 1L
    }
  }

  private companion object {
    val CONFIG_VALS =
      testConfigVals(
        """
        proxy { auth = [] }
        agent {
          pathConfigs = []
          filters = []
        }
        """,
      )
  }
}

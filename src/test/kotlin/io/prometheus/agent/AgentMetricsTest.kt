@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.doubles.shouldBeGreaterThanOrEqual
import io.kotest.matchers.ranges.shouldBeIn
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import com.pambrose.common.util.runCatchingCancellable
import io.prometheus.Agent
import io.prometheus.BuildConfig
import io.prometheus.agent.dashboard.AgentDashboardService
import io.prometheus.agent.discovery.DiscoveryTestSupport.discoveryPathsHocon
import io.prometheus.agent.discovery.FileDiscoverySource
import io.prometheus.agent.discovery.PathDiscoveryService
import io.prometheus.agent.relay.AgentRelay
import io.prometheus.common.MetricBuilders
import io.prometheus.common.TestCerts.CA_CERT
import io.prometheus.common.TestCerts.CLIENT_CERT
import io.prometheus.common.TestCerts.CLIENT_KEY
import io.prometheus.common.TestCerts.TEST_CERTS_NOT_AFTER
import io.prometheus.common.agentOptions
import io.prometheus.common.mockAgentForMetrics
import io.prometheus.common.registeredCounts
import io.prometheus.common.registeredMetricNames
import io.prometheus.common.registeredSnapshot
import io.prometheus.metrics.core.metrics.MetricWithFixedMetadata
import io.prometheus.metrics.core.metrics.StatefulMetric
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.metrics.model.snapshots.GaugeSnapshot
import io.prometheus.metrics.model.snapshots.HistogramSnapshot
import io.prometheus.metrics.model.snapshots.Labels
import kotlin.concurrent.atomics.AtomicInt
import kotlin.io.path.createTempFile
import kotlin.time.Clock

// Tests for AgentMetrics which manages Prometheus metrics for the agent component.
// Metrics include counters for scrape requests and results, connect counts,
// and gauges for backlog and cache sizes.
class AgentMetricsTest : StringSpec() {
  private val openMetrics = mutableListOf<AgentMetrics>()

  private fun opened(metrics: AgentMetrics): AgentMetrics = metrics.also { openMetrics += it }

  // Every agent metric the default registry gets, read from AgentMetrics' private COLLECTORS, a companion property, so
  // a static field of the class.
  @Suppress("UNCHECKED_CAST")
  private fun agentCollectors(): List<MetricWithFixedMetadata> =
    AgentMetrics::class.java.getDeclaredField("COLLECTORS").apply { isAccessible = true }.get(null)
      as List<MetricWithFixedMetadata>

  // [metric]'s family name, as the registry reads it, from its descriptor, as AgentMetrics' FAMILY_NAMES does.
  private fun familyName(metric: MetricWithFixedMetadata): String? = metric.metricFamilyDescriptor?.prometheusName

  // [metric]'s label names, in the order its builder declared them, which is the order a series' values take; the
  // library keeps them in a protected field, and its getLabelNames() gives an unordered set.
  private fun declaredLabelNames(metric: MetricWithFixedMetadata): List<String> =
    (
      MetricWithFixedMetadata::class.java.getDeclaredField("labelNames").apply { isAccessible = true }.get(metric)
        as Array<*>
      ).map { it.toString() }

  // A mock agent with [launchId], with discovery, a dashboard, TLS, a relay its proxy granted, and an in-process
  // source, so it has every agent metric's series.
  private fun fullyEquippedAgent(launchId: String) =
    mockAgentForMetrics().also { agent ->
      every { agent.launchId } returns launchId
      every { agent.pathDiscoveryService } returns mockk(relaxed = true)
      every { agent.dashboardService } returns mockk<AgentDashboardService>(relaxed = true)
      every { agent.grpcService.tlsExpiries } returns mapOf("cert" to 100.0, "trust" to 200.0)
      every { agent.showsOnProxy } returns true
      every { agent.isConnectedToProxy } returns true
      every { agent.grpcService.proxyWantsRelay } returns true
      every { agent.relay } returns mockk<AgentRelay>(relaxed = true)
      agent.options.let { every { it.metricsSources } returns [SOURCE_CONFIG] }
    }

  // A sampled gauge's values, by launch_id.
  private fun gaugeByLaunch(name: String): Map<String?, Double> =
    registeredSnapshot<GaugeSnapshot>(name).dataPoints.associate { it.labels.get(AgentMetrics.LAUNCH_ID) to it.value }

  private val createdAgents = mutableListOf<Agent>()

  // A real agent of [args], never started, so it connects to nothing, but reads its TLS material as it's built.
  private fun realAgent(vararg args: String): Agent =
    Agent(
      agentOptions(["--name", "tls-agent", "--proxy", "localhost"] + args.toList(), exitOnMissingConfig = false),
      inProcessServerName = "agent-metrics-${System.nanoTime()}",
      testMode = true,
    ).also { createdAgents += it }

  // The TLS certificate expiry gauge's values, by launch_id and material.
  private fun tlsExpiries(): Map<Pair<String?, String?>, Double> =
    registeredSnapshot<GaugeSnapshot>(TLS_EXPIRY).dataPoints.associate {
      (it.labels.get(AgentMetrics.LAUNCH_ID) to it.labels.get("material")) to it.value
    }

  init {
    // Every agent's metrics are shared in the JVM; closing each test's AgentMetrics removes the series it recorded.
    afterEach {
      openMetrics.forEach { it.close() }
      openMetrics.clear()
      createdAgents.forEach { agent ->
        runCatching { agent.grpcService.shutDown() }
        runCatchingCancellable { agent.agentHttpService.close() }
      }
      createdAgents.clear()
    }

    // ==================== Counter Operations Tests ====================

    "scrapeRequestCount should increment with labels" {
      val agent = mockAgentForMetrics()
      val metrics = opened(AgentMetrics(agent))

      val launchId = "test-launch-id"
      val type = "scrape"

      val initialValue = metrics.scrapeRequestCount.labelValues(launchId, type).get()
      metrics.scrapeRequestCount.labelValues(launchId, type).inc()

      metrics.scrapeRequestCount.labelValues(launchId, type).get() shouldBe initialValue + 1
    }

    "scrapeResultCount should increment with labels" {
      val agent = mockAgentForMetrics()
      val metrics = opened(AgentMetrics(agent))

      val launchId = "test-launch-id"
      val type = "success"

      val initialValue = metrics.scrapeResultCount.labelValues(launchId, type).get()
      metrics.scrapeResultCount.labelValues(launchId, type).inc()

      metrics.scrapeResultCount.labelValues(launchId, type).get() shouldBe initialValue + 1
    }

    "connectCount should increment with labels" {
      val agent = mockAgentForMetrics()
      val metrics = opened(AgentMetrics(agent))

      val launchId = "test-launch-id"
      val type = "grpc"

      val initialValue = metrics.connectCount.labelValues(launchId, type).get()
      metrics.connectCount.labelValues(launchId, type).inc()

      metrics.connectCount.labelValues(launchId, type).get() shouldBe initialValue + 1
    }

    // ==================== Histogram Operations Tests ====================

    "scrapeRequestLatency should record observations with labels" {
      val launch = "latency-launch-id"
      val metrics = opened(AgentMetrics(mockAgentForMetrics().also { every { it.launchId } returns launch }))

      [0.05, 0.10, 0.15].forEach { metrics.scrapeRequestLatency.labelValues(launch, "test-agent").observe(it) }

      // This launch's series alone, as the registry serves it: every agent in the JVM shares the histogram.
      registeredSnapshot<HistogramSnapshot>("agent_scrape_request_latency_seconds").dataPoints
        .single { it.labels.get(AgentMetrics.LAUNCH_ID) == launch }
        .apply {
          count shouldBe 3L
          sum shouldBe (0.30 plusOrMinus 1e-9)
        }
    }

    // The agent's default scrape timeout is 15s, so with buckets ending at 10s every agent-side timeout and slow scrape
    // landed in +Inf. The agent's histogram now has the proxy's buckets, which reach the proxy's 90s timeout.
    "scrapeRequestLatency buckets should reach past the agent's scrape timeout" {
      val metrics = opened(AgentMetrics(mockAgentForMetrics()))
      metrics.scrapeRequestLatency.labelValues("test-launch-id", "test-agent").observe(15.0)

      val buckets = metrics.scrapeRequestLatency.collect().dataPoints.single().classicBuckets
      buckets.map { it.upperBound } shouldBe
        [.005, .01, .025, .05, .1, .25, .5, 1.0, 2.5, 5.0, 10.0, 15.0, 30.0, 60.0, 90.0, Double.POSITIVE_INFINITY]
    }

    // ==================== Label Differentiation Tests ====================

    "counters should track different label combinations separately" {
      val agent = mockAgentForMetrics()
      val metrics = opened(AgentMetrics(agent))

      val launchId = "test-launch-id"

      // Increment different type labels
      metrics.scrapeRequestCount.labelValues(launchId, "type-a").inc()
      metrics.scrapeRequestCount.labelValues(launchId, "type-a").inc()
      metrics.scrapeRequestCount.labelValues(launchId, "type-b").inc()

      // Different labels should be tracked separately
      metrics.scrapeRequestCount.labelValues(launchId, "type-a").get() shouldBeGreaterThanOrEqual 2.0
      metrics.scrapeRequestCount.labelValues(launchId, "type-b").get() shouldBeGreaterThanOrEqual 1.0
    }

    "multiple counters can be incremented independently" {
      val agent = mockAgentForMetrics()
      val metrics = opened(AgentMetrics(agent))

      val launchId = "test-launch-id"
      val type = "test"

      // Increment different counters
      metrics.scrapeRequestCount.labelValues(launchId, type).inc()
      metrics.scrapeResultCount.labelValues(launchId, type).inc()
      metrics.scrapeResultCount.labelValues(launchId, type).inc()
      metrics.connectCount.labelValues(launchId, type).inc()

      // Each counter should track independently
      metrics.scrapeRequestCount.labelValues(launchId, type).get() shouldBeGreaterThanOrEqual 1.0
      metrics.scrapeResultCount.labelValues(launchId, type).get() shouldBeGreaterThanOrEqual 2.0
      metrics.connectCount.labelValues(launchId, type).get() shouldBeGreaterThanOrEqual 1.0
    }

    // ==================== Gauge Tests ====================

    "start time gauge should hold the start time in Unix seconds" {
      val before = Clock.System.now().toEpochMilliseconds() / 1_000.0
      opened(AgentMetrics(mockAgentForMetrics()))
      val after = Clock.System.now().toEpochMilliseconds() / 1_000.0

      val gauge =
        PrometheusRegistry.defaultRegistry.scrape()
          .filterIsInstance<GaugeSnapshot>()
          .single { it.metadata.name == "agent_start_time_seconds" }
      val value = gauge.dataPoints.single().value
      value shouldBeIn before..after
    }

    "SamplerGaugeCollector should be constructable with agent metrics" {
      // Creating AgentMetrics should register SamplerGaugeCollectors without exception
      opened(AgentMetrics(mockAgentForMetrics()))

      // Verify the backlog and cache size gauges are registered
      val names = PrometheusRegistry.defaultRegistry.scrape().map { it.metadata.name }
      names shouldContainAll ["agent_scrape_backlog_size", "agent_client_cache_size"]
    }

    // Built through MetricBuilders, which keeps histograms classic-only (see its KDoc for why).
    // The bucket layout is checked by the "should reach past the agent's scrape timeout" test above.
    "scrapeRequestLatency should keep classic buckets only" {
      val metrics = opened(AgentMetrics(mockAgentForMetrics()))
      metrics.scrapeRequestLatency.labelValues("test-launch-id", "test-agent").observe(0.1)

      metrics.scrapeRequestLatency.collect().dataPoints.single().hasNativeHistogramData().shouldBeFalse()
    }

    // Built through MetricBuilders, which keeps no exemplars (see its KDoc for why).
    "scrapeRequestLatency should keep no exemplars" {
      val metrics = opened(AgentMetrics(mockAgentForMetrics()))
      metrics.scrapeRequestLatency
        .labelValues("test-launch-id", "test-agent")
        .observeWithExemplar(0.1, Labels.of("trace_id", "t"))

      metrics.scrapeRequestLatency.collect().dataPoints.single().exemplars.size() shouldBe 0
    }

    // A scrape the proxy's dashboard asked for is counted here rather than in the agent_scrape_* metrics, under the
    // agent's launch_id alone. Its series goes when that agent's metrics close, while another agent's stays.
    "dashboardScrapeCount should count under launch_id alone and go when its agent's metrics close" {
      val first = opened(AgentMetrics(mockAgentForMetrics()))
      val second = opened(AgentMetrics(mockAgentForMetrics().also { every { it.launchId } returns "other-launch-id" }))
      first.dashboardScrapeCount.labelValues("test-launch-id").inc()
      second.dashboardScrapeCount.labelValues("other-launch-id").inc(2.0)

      fun series() = first.dashboardScrapeCount.collect().dataPoints.associate { it.labels to it.value }

      PrometheusRegistry.defaultRegistry.scrape().map { it.metadata.name } shouldContain "agent_dashboard_scrapes"
      series() shouldBe
        mapOf(Labels.of("launch_id", "test-launch-id") to 1.0, Labels.of("launch_id", "other-launch-id") to 2.0)
      first.close()
      series() shouldBe mapOf(Labels.of("launch_id", "other-launch-id") to 2.0)
    }

    "filter counters should be registered with launch_id and path labels" {
      val metrics = opened(AgentMetrics(mockAgentForMetrics()))

      metrics.filterLinesDropped.labelValues("test-launch-id", "metrics").inc(3.0)
      metrics.filterBytesSaved.labelValues("test-launch-id", "metrics").inc(128.0)

      metrics.filterLinesDropped.labelValues("test-launch-id", "metrics").get() shouldBe 3.0
      metrics.filterBytesSaved.labelValues("test-launch-id", "metrics").get() shouldBe 128.0
    }
    // ==================== Added series ====================

    "the counters, histogram, and gauges added for connections, paths, discovery, and the dashboard should register" {
      opened(AgentMetrics(mockAgentForMetrics()))

      registeredMetricNames() shouldContainAll
        [
          "agent_disconnects",
          "agent_endpoint_advances",
          "agent_heartbeats",
          "agent_path_rejections",
          "agent_discovery_reconciles",
          "agent_discovery_last_success_timestamp_seconds",
          "agent_scrape_retries",
          "agent_filter_fail_open",
          "agent_scrape_queue_wait_seconds",
          "agent_dashboard_logins",
          "agent_dashboard_refusals",
          "agent_build_info",
          "agent_connected",
          "agent_proxy_endpoint_index",
          "agent_paths",
          "agent_dashboard_sessions",
          TLS_EXPIRY,
          PATHS_WAITING,
          "agent_path_takeovers",
          SKIPPED_ENTRIES,
          RELAY_UP,
          "agent_dashboard_relay_failures",
          STUCK_SOURCES,
        ]
    }

    "agent_build_info should carry the agent's launch ID, name, and version, and go when its metrics close" {
      val leaving = opened(AgentMetrics(mockAgentForMetrics()))
      val staying = mockAgentForMetrics().also { every { it.launchId } returns "staying-launch-id" }
      opened(AgentMetrics(staying))

      fun info() = registeredSnapshot<GaugeSnapshot>("agent_build_info").dataPoints.map { it.labels }

      info().map { it.get("launch_id") }.toSet() shouldBe ["test-launch-id", "staying-launch-id"]
      info().forAll {
        it.get("agent_name") shouldBe "test-agent"
        it.get("version") shouldBe BuildConfig.APP_VERSION
      }
      leaving.close()
      info().map { it.get("launch_id") } shouldBe ["staying-launch-id"]
    }

    // A series created by its first increment starts at 1, so increase() and rate() saw nothing of a single
    // disconnect, refused path, timed-out scrape, or scrape-now. Each agent's series of the labels with a known set of
    // values start at zero.
    "an agent's counters with a known set of labels should start at zero, and go when its metrics close" {
      val metrics = opened(AgentMetrics(mockAgentForMetrics()))
      // Another agent keeps the collectors registered once this one's close.
      opened(AgentMetrics(mockAgentForMetrics().also { every { it.launchId } returns "other-launch-id" }))

      fun values(
        name: String,
        label: String? = null,
      ) = registeredCounts(name, label, launchId = "test-launch-id")

      values("agent_scrape_request_count", "type") shouldBe
        mapOf(
          "success" to 0.0,
          "unsuccessful" to 0.0,
          "timed_out" to 0.0,
          "failure" to 0.0,
          "invalid_path" to 0.0,
        )
      values("agent_connect_count", "type") shouldBe mapOf("success" to 0.0, "failure" to 0.0, "rejected" to 0.0)
      values("agent_scrape_result_count", "type") shouldBe
        mapOf("non-gzipped" to 0.0, "gzipped" to 0.0, "chunked" to 0.0, "dropped" to 0.0)
      values("agent_heartbeats", "outcome") shouldBe
        mapOf("success" to 0.0, "evicted" to 0.0, "transient_failure" to 0.0)
      values("agent_path_rejections", "cause").keys shouldBe MetricBuilders.REJECTION_CAUSES.toSet()
      ["agent_disconnects", "agent_endpoint_advances", "agent_scrape_retries", "agent_dashboard_scrapes"].forAll {
        values(it) shouldBe mapOf("" to 0.0)
      }
      // Discovery's and the dashboard's only for an agent that has them.
      values("agent_discovery_reconciles", "outcome") shouldBe emptyMap()
      values("agent_dashboard_logins", "outcome") shouldBe emptyMap()
      values("agent_dashboard_refusals", "reason") shouldBe emptyMap()

      metrics.close()
      values("agent_heartbeats", "outcome") shouldBe emptyMap()
      values("agent_scrape_request_count", "type") shouldBe emptyMap()
      values("agent_dashboard_scrapes") shouldBe emptyMap()
    }

    "an agent with discovery and a dashboard should start their counters at zero too" {
      val agent = mockAgentForMetrics()
      every { agent.pathDiscoveryService } returns mockk(relaxed = true)
      every { agent.dashboardService } returns mockk(relaxed = true)
      opened(AgentMetrics(agent))

      registeredCounts("agent_discovery_reconciles", "outcome").keys shouldBe ["success", "failure"]
      registeredCounts("agent_dashboard_logins", "outcome").keys shouldBe ["success", "failure", "blocked"]
      registeredCounts("agent_dashboard_refusals", "reason").keys shouldBe ["origin", "host"]
    }

    // AGENTS.md's rule for an agent metric: launch_id is its first label, and one that keeps series (any but a gauge
    // sampled on each scrape, which reports only the agents still in the JVM) is in PER_LAUNCH, whose series of the
    // closing agent close() removes by their first label's value. A metric that broke it, put among the sampled gauges
    // or with another label first, would still be registered and exposed, and keep a stopped agent's series for as long
    // as another agent in the JVM holds the shared collectors, as when an embedded host starts its agent again. So
    // every collector gets a series for each of two agents, its launch_id where its builder put it, and closing one
    // agent's metrics must take its series from every family and leave the other's.
    "every agent metric should take launch_id first, and lose a closing agent's series while keeping another's" {
      val leaving = opened(AgentMetrics(fullyEquippedAgent(LEAVING)))
      opened(AgentMetrics(fullyEquippedAgent(STAYING)))
      val collectors = agentCollectors()

      // Read at all, so the checks below can't pass on an empty list
      collectors.map { familyName(it) } shouldContain "agent_scrape_queue_wait_seconds"
      // By family name, so a failure names the family
      collectors.associate { familyName(it) to declaredLabelNames(it) }.entries.forAll { (_, labelNames) ->
        labelNames.first() shouldBe AgentMetrics.LAUNCH_ID
      }
      collectors.filterIsInstance<StatefulMetric<*, *>>().forEach { metric ->
        val labelNames = declaredLabelNames(metric)
        [LEAVING, STAYING].forEach { launchId ->
          metric.labelValues(
            *labelNames.map { if (it == AgentMetrics.LAUNCH_ID) launchId else "a-$it" }.toTypedArray(),
          )
        }
      }

      // Each family's launch IDs, by its name, so a failure names the family
      fun launchIds() =
        collectors
          .associate { collector ->
            familyName(collector) to collector.collect().dataPoints.map { it.labels.get(AgentMetrics.LAUNCH_ID) }
          }.entries

      launchIds().forAll { (_, launchIds) -> launchIds shouldContainAll [LEAVING, STAYING] }
      leaving.close()
      launchIds().forAll { (_, launchIds) ->
        launchIds shouldContain STAYING
        launchIds shouldNotContain LEAVING
      }
    }

    // What agent_connect_count_total counts an attempt as, from how registering the agent ended.
    "a connect attempt should count as a success once registered, rejected when refused, and a failure otherwise" {
      connectOutcome(null) shouldBe "success"
      connectOutcome(RequestFailureException.fromProxy("registerAgent", "refused")) shouldBe "rejected"
      connectOutcome(IllegalStateException("UNAVAILABLE")) shouldBe "failure"
    }

    "the sampled gauges should report the agent's connection, endpoint, paths by source, and dashboard pages" {
      val agent = mockAgentForMetrics()
      every { agent.isConnectedToProxy } returns true
      every { agent.grpcService.currentEndpointIndex } returns 2
      every { agent.pathManager.registeredPaths } returns
        [
          AgentPathManager.PathContext(1, "a", "http://a", "{}", PathSource.STATIC),
          AgentPathManager.PathContext(2, "b", "http://b", "{}", PathSource.DISCOVERED),
          AgentPathManager.PathContext(3, "c", "http://c", "{}", PathSource.DISCOVERED),
        ]
      val dashboard = mockk<AgentDashboardService>(relaxed = true)
      every { dashboard.sessionsOpen } returns 4
      every { agent.dashboardService } returns dashboard
      opened(AgentMetrics(agent))

      fun gauge(name: String) = registeredSnapshot<GaugeSnapshot>(name).dataPoints

      gauge("agent_connected").single().value shouldBe 1.0
      gauge("agent_proxy_endpoint_index").single().value shouldBe 2.0
      gauge("agent_paths").associate { it.labels.get("source") to it.value } shouldBe
        mapOf("static" to 1.0, "discovered" to 2.0)
      gauge("agent_dashboard_sessions").single().value shouldBe 4.0
    }

    // ==================== TLS certificate expiry ====================

    "an agent without TLS should report no certificate expiry" {
      opened(AgentMetrics(mockAgentForMetrics()))

      tlsExpiries() shouldBe emptyMap()
    }

    // With one-way TLS the agent is given only the collection it trusts the proxy by; with mutual TLS its own
    // certificate chain too.
    "an agent should report the earliest expiry of each TLS collection it was given, by launch_id and material" {
      val oneWay = realAgent("--trust", CA_CERT)
      val mutual = realAgent("--cert", CLIENT_CERT, "--key", CLIENT_KEY, "--trust", CA_CERT)
      opened(AgentMetrics(oneWay))
      opened(AgentMetrics(mutual))

      val notAfter = TEST_CERTS_NOT_AFTER.epochSeconds.toDouble()
      tlsExpiries() shouldBe
        mapOf(
          (oneWay.launchId to "trust") to notAfter,
          (mutual.launchId to "cert") to notAfter,
          (mutual.launchId to "trust") to notAfter,
        )
    }

    "a closing agent's certificate expiry series should go, and another agent's stay" {
      val leaving = opened(AgentMetrics(fullyEquippedAgent(LEAVING)))
      opened(AgentMetrics(fullyEquippedAgent(STAYING)))

      tlsExpiries().keys.map { it.first }.toSet() shouldBe [LEAVING, STAYING]
      leaving.close()
      tlsExpiries() shouldBe mapOf((STAYING to "cert") to 100.0, (STAYING to "trust") to 200.0)
    }

    "an agent without a dashboard should report no dashboard pages" {
      opened(AgentMetrics(mockAgentForMetrics()))

      registeredSnapshot<GaugeSnapshot>("agent_dashboard_sessions").dataPoints shouldBe []
    }

    // ==================== Unserved paths, discovery, the relay, and in-process sources ====================

    // AgentPathManagerTest counts each reason's paths from a real manager; this reads them as the gauge reports them,
    // from what the manager shows: a taken-over path's failure isn't retrying too, nor a refusal that can't clear.
    "agent_paths_waiting should report both reasons for every agent, 0 when none waits" {
      fun failure(retrying: Boolean) =
        AgentPathManager.RegistrationFailure(
          reason = ShownFailure.of("refused"),
          refused = true,
          retrying = retrying,
          retryAt = null,
        )
      val waiting =
        mockAgentForMetrics().also { agent ->
          every { agent.launchId } returns "waiting-launch-id"
          every { agent.pathManager.takenOverContexts } returns
            [
              AgentPathManager.PathContext(1, "a", "http://a", "{}", PathSource.STATIC),
              AgentPathManager.PathContext(2, "b", "http://b", "{}", PathSource.DISCOVERED),
            ]
          every { agent.pathManager.pathFailures } returns
            mapOf(
              "a" to failure(retrying = true),
              "c" to failure(retrying = true),
              "d" to failure(retrying = true),
              "e" to failure(retrying = true),
              "f" to failure(retrying = false),
            )
        }
      opened(AgentMetrics(waiting))
      opened(AgentMetrics(mockAgentForMetrics()))

      registeredSnapshot<GaugeSnapshot>(PATHS_WAITING).dataPoints.associate {
        (it.labels.get(AgentMetrics.LAUNCH_ID) to it.labels.get("reason")) to it.value
      } shouldBe
        mapOf(
          ("waiting-launch-id" to "taken_over") to 2.0,
          ("waiting-launch-id" to "retrying") to 3.0,
          ("test-launch-id" to "taken_over") to 0.0,
          ("test-launch-id" to "retrying") to 0.0,
        )
    }

    // Every agent can lose a path to another, so every agent's takeover counter starts at zero; only one that offers
    // its dashboard to the proxy runs a relay, so only its relay failures do.
    "the takeover counter should start at zero for every agent, the relay's failures for one shown on the proxy" {
      val shown =
        mockAgentForMetrics().also { agent ->
          every { agent.launchId } returns "shown-launch-id"
          every { agent.showsOnProxy } returns true
        }
      val shownMetrics = opened(AgentMetrics(shown))
      opened(AgentMetrics(mockAgentForMetrics()))

      registeredCounts(TAKEOVERS, launchId = "shown-launch-id") shouldBe mapOf("" to 0.0)
      registeredCounts(TAKEOVERS, launchId = "test-launch-id") shouldBe mapOf("" to 0.0)
      registeredCounts(RELAY_FAILURES, launchId = "shown-launch-id") shouldBe mapOf("" to 0.0)
      registeredCounts(RELAY_FAILURES, launchId = "test-launch-id") shouldBe emptyMap()

      shownMetrics.pathTakeoverCount.labelValues("shown-launch-id").inc()
      shownMetrics.dashboardRelayFailureCount.labelValues("shown-launch-id").inc(2.0)
      registeredCounts(TAKEOVERS, launchId = "shown-launch-id") shouldBe mapOf("" to 1.0)
      registeredCounts(RELAY_FAILURES, launchId = "shown-launch-id") shouldBe mapOf("" to 2.0)

      shownMetrics.close()
      registeredCounts(TAKEOVERS, launchId = "shown-launch-id") shouldBe emptyMap()
      registeredCounts(RELAY_FAILURES, launchId = "shown-launch-id") shouldBe emptyMap()
      registeredCounts(TAKEOVERS, launchId = "test-launch-id") shouldBe mapOf("" to 0.0)
    }

    "agent_discovery_skipped_entries should count what a discovery file's last read skipped, only with discovery on" {
      val file =
        createTempFile("skipped-entries", ".conf").toFile().apply {
          writeText(discoveryPathsHocon("usable_metrics" to "http://usable/metrics", "no_url_metrics" to ""))
          deleteOnExit()
        }
      val discovery = PathDiscoveryService(mockk(relaxed = true), FileDiscoverySource(file.absolutePath), 5)
      discovery.reconcileOnce()
      val discovering =
        mockAgentForMetrics().also { agent ->
          every { agent.launchId } returns "discovering-launch-id"
          every { agent.pathDiscoveryService } returns discovery
        }
      opened(AgentMetrics(discovering))
      opened(AgentMetrics(mockAgentForMetrics()))

      gaugeByLaunch(SKIPPED_ENTRIES) shouldBe mapOf("discovering-launch-id" to 1.0)
    }

    // An agent whose proxy shows no agent screens reports nothing, rather than a 0 an alert would read as down, and
    // a disconnected one has no relay to report.
    "agent_dashboard_relay_up should report the relay only while connected to a proxy that granted it" {
      fun relayAgent(
        launchId: String,
        connected: Boolean,
        granted: Boolean,
        up: Boolean,
      ) = mockAgentForMetrics().also { agent ->
        every { agent.launchId } returns launchId
        every { agent.isConnectedToProxy } returns connected
        every { agent.grpcService.proxyWantsRelay } returns granted
        every { agent.relay } returns mockk<AgentRelay> { every { isUp } returns up }
      }
      opened(AgentMetrics(relayAgent("up-launch-id", connected = true, granted = true, up = true)))
      opened(AgentMetrics(relayAgent("down-launch-id", connected = true, granted = true, up = false)))
      opened(AgentMetrics(relayAgent("not-granted-launch-id", connected = true, granted = false, up = true)))
      opened(AgentMetrics(relayAgent("disconnected-launch-id", connected = false, granted = true, up = true)))

      gaugeByLaunch(RELAY_UP) shouldBe mapOf("up-launch-id" to 1.0, "down-launch-id" to 0.0)
    }

    // Sampled from each agent as the registry is scraped: its requests waiting for the proxy's stream, and the HTTP
    // clients its cache holds.
    "agent_scrape_backlog_size and agent_client_cache_size should report each agent's own backlog and cache" {
      fun sizedAgent(
        launchId: String,
        backlog: Int,
        clients: Int,
      ) = mockAgentForMetrics().also { agent ->
        every { agent.launchId } returns launchId
        every { agent.scrapeRequestBacklogSize } returns AtomicInt(backlog)
        // Through a local: a chained stub would replace the agent's HTTP service with a new mock.
        val cache = agent.agentHttpService.httpClientCache
        every { cache.currentCacheSize() } returns clients
      }
      val (busy, quiet) = "busy-launch-id" to "quiet-launch-id"
      opened(AgentMetrics(sizedAgent(busy, backlog = 3, clients = 2)))
      opened(AgentMetrics(sizedAgent(quiet, backlog = 0, clients = 0)))

      gaugeByLaunch(BACKLOG).filterKeys { it in [busy, quiet] } shouldBe mapOf(busy to 3.0, quiet to 0.0)
      gaugeByLaunch(CLIENT_CACHE).filterKeys { it in [busy, quiet] } shouldBe mapOf(busy to 2.0, quiet to 0.0)
    }

    "agent_stuck_sources should count an agent's stuck in-process sources, and report nothing without a source" {
      val withSources =
        mockAgentForMetrics().also { agent ->
          every { agent.launchId } returns "sources-launch-id"
          agent.options.let { every { it.metricsSources } returns [SOURCE_CONFIG] }
          // Through a local, as above
          val service = agent.agentHttpService
          every { service.stuckSourceCount } returns 2
        }
      val idle =
        mockAgentForMetrics().also { agent ->
          every { agent.launchId } returns "idle-launch-id"
          agent.options.let { every { it.metricsSources } returns [SOURCE_CONFIG] }
        }
      opened(AgentMetrics(withSources))
      opened(AgentMetrics(idle))
      opened(AgentMetrics(mockAgentForMetrics()))

      gaugeByLaunch(STUCK_SOURCES) shouldBe mapOf("sources-launch-id" to 2.0, "idle-launch-id" to 0.0)
    }
  }

  private companion object {
    const val LEAVING = "leaving-launch-id"
    const val STAYING = "staying-launch-id"
    const val TLS_EXPIRY = "agent_tls_cert_expiry_timestamp_seconds"
    const val PATHS_WAITING = "agent_paths_waiting"
    const val TAKEOVERS = "agent_path_takeovers"
    const val SKIPPED_ENTRIES = "agent_discovery_skipped_entries"
    const val RELAY_UP = "agent_dashboard_relay_up"
    const val RELAY_FAILURES = "agent_dashboard_relay_failures"
    const val STUCK_SOURCES = "agent_stuck_sources"
    const val BACKLOG = "agent_scrape_backlog_size"
    const val CLIENT_CACHE = "agent_client_cache_size"

    // A path an embedded host serves in-process, which gives an agent the stuck sources' series.
    val SOURCE_CONFIG =
      AgentPathManager.PathConfig(
        name = "source",
        path = "source_metrics",
        url = IN_PROCESS_TARGET,
        labels = "{}",
        metricsSource = { _, _, _ -> "" },
      )
  }
}

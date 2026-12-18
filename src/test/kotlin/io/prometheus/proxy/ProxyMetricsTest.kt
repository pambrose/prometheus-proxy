@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import io.github.oshai.kotlinlogging.KotlinLogging
import io.prometheus.common.registeredCounts
import io.kotest.core.spec.style.StringSpec
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.doubles.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.ranges.shouldBeIn
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.spyk
import io.mockk.verify
import io.prometheus.BuildConfig
import io.prometheus.Proxy
import io.prometheus.common.TestCerts.CA_CERT
import io.prometheus.common.TestCerts.SERVER_CERT
import io.prometheus.common.TestCerts.SERVER_KEY
import io.prometheus.common.TestCerts.TEST_CERTS_NOT_AFTER
import io.prometheus.common.mockProxyForMetrics
import io.prometheus.common.proxyOptions
import io.prometheus.common.registeredMetricNames
import io.prometheus.common.registeredSnapshot
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.metrics.model.snapshots.GaugeSnapshot
import io.prometheus.metrics.model.snapshots.Labels
import io.prometheus.agent.relay.RelayDiffer
import io.prometheus.grpc.registerAgentRequest
import io.prometheus.proxy.ProxyPathManager.PathMetadata
import io.prometheus.proxy.relay.AgentRelayRegistry
import io.prometheus.proxy.relay.OpenPages
import io.prometheus.proxy.relay.RelayCopy
import io.prometheus.proxy.relay.RelayFootprint
import io.prometheus.proxy.relay.feed
import io.prometheus.proxy.relay.relayBaseBytes
import io.prometheus.proxy.relay.relayCopyBytes
import io.prometheus.proxy.relay.relayLimits
import io.prometheus.proxy.relay.relaySnapshot
import io.prometheus.proxy.relay.relayView
import kotlin.time.Clock

// Tests for ProxyMetrics which manages Prometheus metrics for the proxy component.
// Metrics include counters for scrape requests, connects, evictions, heartbeats,
// and gauges for various map sizes.
@Suppress("LargeClass")
class ProxyMetricsTest : StringSpec() {
  // Every path label value across the per-path histograms' series.
  private fun seriesPaths(metrics: ProxyMetrics): Set<String> =
    [metrics.scrapeRequestLatency, metrics.scrapeResponseBytes]
      .flatMap { it.collect().dataPoints }
      .mapNotNull { it.labels.get("path") }
      .toSet()

  private val openMetrics = mutableListOf<ProxyMetrics>()

  // What one series of each per-path histogram counts against its path's budget: 15 latency buckets and +Inf, and 7
  // response-size buckets and +Inf.
  private val latencySeries = PathFootprint.series(16)
  private val bytesSeries = PathFootprint.series(8)

  // A path budget nothing in these specs reaches.
  private val roomy = PathBytes(Long.MAX_VALUE / 4, Long.MAX_VALUE / 4, KotlinLogging.logger {})

  private fun opened(metrics: ProxyMetrics): ProxyMetrics = metrics.also { openMetrics += it }

  // A proxy built from [args] but never started, so it binds no port.
  private fun realProxy(vararg args: String) =
    Proxy(proxyOptions(args.toList()), inProcessServerName = "proxy-metrics-${System.nanoTime()}", testMode = true)

  // The one value of the agent screens gauge [name].
  private fun agentScreensGauge(name: String) = registeredSnapshot<GaugeSnapshot>(name).dataPoints.single().value

  // The TLS certificate expiry gauge's values, by material.
  private fun tlsExpiries(): Map<String?, Double> =
    registeredSnapshot<GaugeSnapshot>(TLS_EXPIRY).dataPoints.associate { it.labels.get("material") to it.value }

  // The gauge [name]'s values, by the value of its one [label].
  private fun gaugeBy(
    name: String,
    label: String,
  ): Map<String?, Double> =
    registeredSnapshot<GaugeSnapshot>(name).dataPoints.associate { point -> point.labels.get(label) to point.value }

  // The one value of the unlabeled gauge [name].
  private fun gaugeValue(name: String) = registeredSnapshot<GaugeSnapshot>(name).dataPoints.single().value

  // A context of an agent of a launch of its own, [consolidated] or not, registered as [identity], announced as a
  // connected agent of [proxy] unless [announce] is false, and serving [paths].
  private fun connectAgent(
    proxy: Proxy,
    identity: String,
    vararg paths: String,
    consolidated: Boolean = false,
    announce: Boolean = true,
  ): AgentContext =
    AgentContext("remote-$identity").apply {
      assignProperties(
        registerAgentRequest {
          launchId = "launch-${System.nanoTime()}"
          this.consolidated = consolidated
        },
        identityName = identity,
      )
      proxy.agentContextManager.addAgentContext(this, announce)
      paths.forEach { proxy.pathManager.addPath(it, "", this, PathMetadata(identityName = identity)).shouldBeNull() }
    }

  // A proxy that is a mock but for its path manager's counts, which [snapshot] gives, and its connected agents'
  // identities, [identities], each one agent.
  private fun proxyCounting(
    launch: String,
    snapshot: PathCounts.Snapshot,
    vararg identities: String,
  ): Proxy =
    mockProxyForMetrics().also { proxy ->
      every { proxy.launchId } returns launch
      every { proxy.pathManager.pathCountSnapshot() } returns snapshot
      identities.forEach { identity ->
        proxy.agentContextManager.addAgentContext(
          AgentContext("remote").apply { assignProperties(registerAgentRequest { }, identityName = identity) },
        )
      }
    }

  init {
    // Every proxy's metrics are shared in the JVM: each test's ProxyMetrics is closed, and the per-path histograms some
    // tests write to directly are emptied, so the next test starts without their series.
    afterEach {
      openMetrics.forEach { metrics ->
        metrics.close()
        metrics.scrapeRequestLatency.clear()
        metrics.scrapeResponseBytes.clear()
      }
      openMetrics.clear()
    }

    // ==================== Counter Initialization Tests ====================

    "scrapeRequestCount counter should be initialized" {
      val proxy = mockProxyForMetrics()
      val metrics = opened(ProxyMetrics(proxy))

      metrics.scrapeRequestCount.shouldNotBeNull()
    }

    "connectCount counter should be initialized" {
      val proxy = mockProxyForMetrics()
      val metrics = opened(ProxyMetrics(proxy))

      metrics.connectCount.shouldNotBeNull()
    }

    "agentEvictionCount counter should be initialized" {
      val proxy = mockProxyForMetrics()
      val metrics = opened(ProxyMetrics(proxy))

      metrics.agentEvictionCount.shouldNotBeNull()
    }

    "heartbeatCount counter should be initialized" {
      val proxy = mockProxyForMetrics()
      val metrics = opened(ProxyMetrics(proxy))

      metrics.heartbeatCount.shouldNotBeNull()
    }

    // ==================== Histogram Initialization Tests ====================

    "scrapeRequestLatency histogram should be initialized" {
      val proxy = mockProxyForMetrics()
      val metrics = opened(ProxyMetrics(proxy))

      metrics.scrapeRequestLatency.shouldNotBeNull()
    }

    "scrapeResponseBytes histogram should be initialized" {
      val proxy = mockProxyForMetrics()
      val metrics = opened(ProxyMetrics(proxy))

      metrics.scrapeResponseBytes.shouldNotBeNull()
    }

    // ==================== Per-path Series Removal Tests ====================

    // A retired path's series used to stay in memory and on /metrics forever. Removal must take every series for the
    // path, whatever its outcome or encoding, and leave other paths alone.
    "removePathSeries should drop every series for the path and keep other paths" {
      val metrics = opened(ProxyMetrics(mockProxyForMetrics()))
      metrics.pathRegistered("retired", "", roomy)
      metrics.pathRegistered("kept", "", roomy)
      metrics.observeLatency("retired", "success", 0.1)
      metrics.observeLatency("retired", "timed_out", 0.2)
      metrics.observeLatency("kept", "success", 0.1)
      metrics.observeResponseBytes("retired", "gzipped", 1_000.0)
      metrics.observeResponseBytes("kept", "plain", 1_000.0)

      metrics.removePathSeries("retired")

      seriesPaths(metrics) shouldBe ["kept"]
    }

    // Removing a path's series ran collect() on both histograms, materializing every sample of every path, once per
    // removed path and inside the path map's lock that every scrape takes. Removal now works from the series the path
    // recorded, so a series created some other way -- which a scan of the histogram would have found -- is untouched.
    "removePathSeries should remove only the series the path recorded, without scanning the histograms" {
      val metrics = opened(ProxyMetrics(mockProxyForMetrics()))
      metrics.pathRegistered("retired", "", roomy)
      metrics.observeLatency("retired", "success", 0.1)
      metrics.scrapeRequestLatency.labelValues("retired", "unrecorded").observe(0.1)

      metrics.removePathSeries("retired")

      metrics.scrapeRequestLatency.collect().dataPoints
        .map { [it.labels.get("path"), it.labels.get("outcome")] }
        .toSet() shouldBe [["retired", "unrecorded"]]
    }

    // A disconnect removes a path's series before it wakes the scrapes waiting on the agent, and an unregister can
    // land while a scrape is in flight. Either scrape then finished by observing the path again, re-creating the
    // series of a path that was gone, and nothing removed them again.
    "a scrape finishing after its path is removed should not bring the path's series back" {
      val metrics = opened(ProxyMetrics(mockProxyForMetrics()))
      metrics.pathRegistered("retired", "", roomy)
      metrics.observeLatency("retired", "success", 0.1)

      metrics.removePathSeries("retired")
      metrics.observeLatency("retired", "agent_disconnected", 0.2)
      metrics.observeResponseBytes("retired", "plain", 1_000.0)

      seriesPaths(metrics) shouldBe []
    }

    "a path registered again after removal should record its series again" {
      val metrics = opened(ProxyMetrics(mockProxyForMetrics()))
      metrics.pathRegistered("returning", "", roomy)
      metrics.removePathSeries("returning")

      metrics.pathRegistered("returning", "", roomy)
      metrics.observeLatency("returning", "success", 0.1)

      seriesPaths(metrics) shouldBe ["returning"]
    }

    // ==================== Per-path Series Budget Tests ====================

    // A path can record a series for each outcome and encoding, 17 of about 2 KiB each, which an agent and a client can
    // make every path hold, so each series counts against its path's identity's budget as it is first recorded.
    "a path's series should count against its identity's budget once each, and its removal give them back" {
      val metrics = opened(ProxyMetrics(mockProxyForMetrics()))
      val budget = PathBytes(Long.MAX_VALUE / 4, Long.MAX_VALUE / 4, KotlinLogging.logger {})
      metrics.pathRegistered("p", "team_a", budget)

      metrics.observeLatency("p", "success", 0.1)
      metrics.observeLatency("p", "success", 0.2)
      metrics.observeResponseBytes("p", ProxyMetrics.ENCODING_PLAIN, 1_000.0)

      budget.heldBy("team_a") shouldBe latencySeries + bytesSeries
      metrics.removePathSeries("p")
      budget.held shouldBe 0
    }

    // Past the budget, a path's new series aren't recorded, rather than the proxy holding more than it allows.
    "a series past the budget should not be recorded, and a recorded one should still be observed" {
      val metrics = opened(ProxyMetrics(mockProxyForMetrics()))
      val budget = PathBytes(latencySeries, latencySeries, KotlinLogging.logger {})
      metrics.pathRegistered("p", "", budget)

      metrics.observeLatency("p", "success", 0.1)
      metrics.observeLatency("p", "timed_out", 0.1)
      metrics.observeLatency("p", "success", 0.1)

      val points = metrics.scrapeRequestLatency.collect().dataPoints.filter { it.labels.get("path") == "p" }
      points.map { it.labels.get("outcome") } shouldBe ["success"]
      points.single().count shouldBe 2
      budget.held shouldBe latencySeries
    }

    // A path a takeover gives to an agent of another identity keeps its series, which then count against that one's.
    "a path registered again as another identity should move its series' bytes to that identity" {
      val metrics = opened(ProxyMetrics(mockProxyForMetrics()))
      val budget = spyk(PathBytes(Long.MAX_VALUE / 4, Long.MAX_VALUE / 4, KotlinLogging.logger {}))
      metrics.pathRegistered("p", "team_a", budget)
      metrics.observeLatency("p", "success", 0.1)

      metrics.pathRegistered("p", "team_b", budget)
      metrics.pathRegistered("p", "team_b", budget)

      budget.heldBy("team_a") shouldBe 0
      budget.heldBy("team_b") shouldBe latencySeries
      verify(exactly = 1) { budget.release("team_a", latencySeries) }
      verify(exactly = 1) { budget.add("team_b", latencySeries) }
    }

    // The agent's default scrape timeout is 15s and the proxy's 90s, so with buckets ending at 10s every timeout
    // landed in +Inf and the slow tail had no resolution.
    "latency buckets should reach the proxy's default scrape request timeout" {
      val metrics = opened(ProxyMetrics(mockProxyForMetrics()))
      metrics.pathRegistered("slow", "", roomy)
      metrics.observeLatency("slow", "timed_out", 90.0)

      val buckets = metrics.scrapeRequestLatency.collect().dataPoints.single().classicBuckets
      buckets.map { it.upperBound } shouldBe
        [.005, .01, .025, .05, .1, .25, .5, 1.0, 2.5, 5.0, 10.0, 15.0, 30.0, 60.0, 90.0, Double.POSITIVE_INFINITY]
    }

    "scrapeResponseBytes should keep its bucket layout" {
      val metrics = opened(ProxyMetrics(mockProxyForMetrics()))
      metrics.pathRegistered("p", "", roomy)
      metrics.observeResponseBytes("p", ProxyMetrics.ENCODING_PLAIN, 1_024.0)

      val buckets = metrics.scrapeResponseBytes.collect().dataPoints.single().classicBuckets
      buckets.map { it.upperBound } shouldBe
        [
          1_024.0,
          10_240.0,
          102_400.0,
          512_000.0,
          1_048_576.0,
          5_242_880.0,
          10_485_760.0,
          Double.POSITIVE_INFINITY,
        ]
    }

    // Built through MetricBuilders, which keeps histograms classic-only (see its KDoc for why).
    "per-path histograms should keep classic buckets only" {
      val metrics = opened(ProxyMetrics(mockProxyForMetrics()))
      metrics.pathRegistered("p", "", roomy)
      metrics.observeLatency("p", "success", 0.1)
      metrics.observeResponseBytes("p", ProxyMetrics.ENCODING_PLAIN, 1_024.0)

      [metrics.scrapeRequestLatency, metrics.scrapeResponseBytes]
        .flatMap { it.collect().dataPoints }
        .forAll { it.hasNativeHistogramData().shouldBeFalse() }
    }

    // Built through MetricBuilders, which keeps no exemplars (see its KDoc for why).
    "per-path histograms should keep no exemplars" {
      val metrics = opened(ProxyMetrics(mockProxyForMetrics()))
      metrics.scrapeRequestLatency.labelValues("p", "success").observeWithExemplar(0.1, Labels.of("trace_id", "t"))
      metrics.scrapeResponseBytes
        .labelValues("p", ProxyMetrics.ENCODING_PLAIN)
        .observeWithExemplar(1_024.0, Labels.of("trace_id", "t"))

      [metrics.scrapeRequestLatency, metrics.scrapeResponseBytes]
        .flatMap { it.collect().dataPoints }
        .forAll { it.exemplars.size() shouldBe 0 }
    }

    // ==================== Gauge Tests ====================

    "proxy start time gauge should hold the start time in Unix seconds" {
      val before = Clock.System.now().toEpochMilliseconds() / 1_000.0
      opened(ProxyMetrics(mockProxyForMetrics()))
      val after = Clock.System.now().toEpochMilliseconds() / 1_000.0

      val gauge =
        PrometheusRegistry.defaultRegistry.scrape()
          .filterIsInstance<GaugeSnapshot>()
          .single { it.metadata.name == "proxy_start_time_seconds" }
      val value = gauge.dataPoints.single().value
      value shouldBeIn before..after
    }

    // ==================== New Counter Initialization Tests ====================

    "chunkValidationFailures counter should be initialized" {
      val proxy = mockProxyForMetrics()
      val metrics = opened(ProxyMetrics(proxy))

      metrics.chunkValidationFailures.shouldNotBeNull()
    }

    "chunkedTransfersAbandoned counter should be initialized" {
      val proxy = mockProxyForMetrics()
      val metrics = opened(ProxyMetrics(proxy))

      metrics.chunkedTransfersAbandoned.shouldNotBeNull()
    }

    "agentDisplacementCount counter should be initialized" {
      val proxy = mockProxyForMetrics()
      val metrics = opened(ProxyMetrics(proxy))

      metrics.agentDisplacementCount.shouldNotBeNull()
    }

    // ==================== Counter Operations Tests ====================

    "scrapeRequestCount should increment with labels" {
      val proxy = mockProxyForMetrics()
      val metrics = opened(ProxyMetrics(proxy))

      val initialValue = metrics.scrapeRequestCount.labelValues("test-type").get()
      metrics.scrapeRequestCount.labelValues("test-type").inc()

      metrics.scrapeRequestCount.labelValues("test-type").get() shouldBe initialValue + 1
    }

    "connectCount should increment" {
      val proxy = mockProxyForMetrics()
      val metrics = opened(ProxyMetrics(proxy))

      val initialValue = metrics.connectCount.get()
      metrics.connectCount.inc()

      metrics.connectCount.get() shouldBe initialValue + 1
    }

    "agentEvictionCount should increment" {
      val proxy = mockProxyForMetrics()
      val metrics = opened(ProxyMetrics(proxy))

      val initialValue = metrics.agentEvictionCount.get()
      metrics.agentEvictionCount.inc()

      metrics.agentEvictionCount.get() shouldBe initialValue + 1
    }

    "heartbeatCount should increment" {
      val proxy = mockProxyForMetrics()
      val metrics = opened(ProxyMetrics(proxy))

      val initialValue = metrics.heartbeatCount.get()
      metrics.heartbeatCount.inc()

      metrics.heartbeatCount.get() shouldBe initialValue + 1
    }

    // ==================== Histogram Operations Tests ====================

    "scrapeRequestLatency should record observations with path and outcome labels" {
      val proxy = mockProxyForMetrics()
      val metrics = opened(ProxyMetrics(proxy))

      // The histogram is labeled by (path, outcome) so latency can be broken down by result.
      metrics.scrapeRequestLatency.labelValues("test-path", "success").observe(0.1)
      metrics.scrapeRequestLatency.labelValues("test-path", "success").observe(0.2)
      metrics.scrapeRequestLatency.labelValues("test-path", "timed_out").observe(0.3)

      val latencyMetric =
        PrometheusRegistry.defaultRegistry.scrape().find { it.metadata.name == "proxy_scrape_request_latency_seconds" }
      latencyMetric.shouldNotBeNull()
      val outcomes = latencyMetric.dataPoints.mapNotNull { it.labels.get("outcome") }.toSet()
      outcomes shouldContain "success"
      outcomes shouldContain "timed_out"
    }

    "scrapeResponseBytes should record observations with labels" {
      val proxy = mockProxyForMetrics()
      val metrics = opened(ProxyMetrics(proxy))

      metrics.scrapeResponseBytes.labelValues("test-path", "plain").observe(1024.0)
      metrics.scrapeResponseBytes.labelValues("test-path", "gzipped").observe(512.0)

      val bytesMetric =
        PrometheusRegistry.defaultRegistry.scrape().find { it.metadata.name == "proxy_scrape_response_bytes" }
      bytesMetric.shouldNotBeNull()
    }

    "chunkValidationFailures should increment with stage labels" {
      val proxy = mockProxyForMetrics()
      val metrics = opened(ProxyMetrics(proxy))

      metrics.chunkValidationFailures.labelValues(ProxyMetrics.STAGE_CHUNK).inc()
      metrics.chunkValidationFailures.labelValues(ProxyMetrics.STAGE_SUMMARY).inc()
      metrics.chunkValidationFailures.labelValues(ProxyMetrics.STAGE_SUMMARY).inc()

      metrics.chunkValidationFailures.labelValues(ProxyMetrics.STAGE_CHUNK).get() shouldBe 1.0
      metrics.chunkValidationFailures.labelValues(ProxyMetrics.STAGE_SUMMARY).get() shouldBe 2.0
    }

    "chunkedTransfersAbandoned should increment" {
      val proxy = mockProxyForMetrics()
      val metrics = opened(ProxyMetrics(proxy))

      val initialValue = metrics.chunkedTransfersAbandoned.get()
      metrics.chunkedTransfersAbandoned.inc()

      metrics.chunkedTransfersAbandoned.get() shouldBe initialValue + 1
    }

    "agentDisplacementCount should increment" {
      val proxy = mockProxyForMetrics()
      val metrics = opened(ProxyMetrics(proxy))

      val initialValue = metrics.agentDisplacementCount.get()
      metrics.agentDisplacementCount.inc()

      metrics.agentDisplacementCount.get() shouldBe initialValue + 1
    }

    // ==================== Added series ====================

    // Each is in SHARED, so it's registered with the rest: one left out would be missing from /metrics.
    "the counters, histogram, and gauges added for agents, rejections, and the dashboard should be registered" {
      opened(ProxyMetrics(mockProxyForMetrics()))

      registeredMetricNames() shouldContainAll
        [
          "proxy_agent_disconnects",
          "proxy_agent_auth_failures",
          "proxy_agent_connect_refusals",
          "proxy_path_rejections",
          "proxy_binding_mismatches",
          "proxy_late_scrape_results",
          "proxy_scrape_queue_wait_seconds",
          "proxy_dashboard_logins",
          "proxy_dashboard_refusals",
          "proxy_tls_handshake_failures",
          "proxy_agent_screens_refusals",
          "proxy_dashboard_sessions",
          "proxy_agent_screens_bytes",
          "proxy_agent_screens_max_bytes",
          "proxy_build_info",
          TLS_EXPIRY,
          IDENTITY_PATHS,
          IDENTITY_AGENTS,
          AGENT_PATHS_MAX,
          LIMIT,
          CONNECTION_DURATION,
          CONSOLIDATED,
          SCREENS_PARTIAL,
        ]
    }

    // Another proxy in the JVM keeps the gauge registered, so only the closed proxy's series may go.
    "proxy_build_info should carry each proxy's version and launch ID, and lose a proxy's series when it closes" {
      val leaving = mockProxyForMetrics().also { every { it.launchId } returns "leaving-launch" }
      val staying = mockProxyForMetrics().also { every { it.launchId } returns "staying-launch" }
      val leavingMetrics = ProxyMetrics(leaving)
      opened(ProxyMetrics(staying))

      fun launchIds() =
        registeredSnapshot<GaugeSnapshot>("proxy_build_info").dataPoints.map {
        it.labels.get("launch_id")
      }.toSet()

      launchIds() shouldBe ["leaving-launch", "staying-launch"]
      registeredSnapshot<GaugeSnapshot>("proxy_build_info").dataPoints.forAll {
        it.labels.get("version") shouldBe
        BuildConfig.APP_VERSION
      }

      leavingMetrics.close()
      launchIds() shouldBe ["staying-launch"]
    }

    "the proxy metrics, build info included, should be unregistered when the last proxy closes" {
      ProxyMetrics(mockProxyForMetrics()).close()

      registeredMetricNames() shouldNotContain "proxy_build_info"
    }

    "proxy_dashboard_sessions should report the open dashboard pages" {
      val proxy = mockProxyForMetrics()
      every { proxy.dashboardSessionsOpen } returns 3
      opened(ProxyMetrics(proxy))

      registeredSnapshot<GaugeSnapshot>("proxy_dashboard_sessions").dataPoints.single().value shouldBe 3.0
    }

    // The gauge reads the registry's own count, so a panel shows what the proxy holds, never a count kept beside it.
    "proxy_agent_screens_bytes should report what the relayed agent dashboards' states hold" {
      val registry = AgentRelayRegistry(relayLimits(1_000), 0)
      OpenPages(registry).connect("agent-1", "launch-1", relaySnapshot((1..20).map { relayView("p%05d".format(it)) }))
      val proxy = mockProxyForMetrics()
      every { proxy.relayRegistry } returns registry
      opened(ProxyMetrics(proxy))

      registry.heldBytes shouldBeGreaterThan 0L
      agentScreensGauge("proxy_agent_screens_bytes") shouldBe registry.heldBytes.toDouble()
    }

    "proxy_agent_screens_max_bytes should report agentScreensMaxMBytes in bytes, with agent screens on" {
      val proxy =
        realProxy("--dashboard", "-Dproxy.dashboard.agentScreens=true", "-Dproxy.dashboard.agentScreensMaxMBytes=12")
      opened(ProxyMetrics(proxy))

      proxy.agentScreensMaxBytes shouldBe 12L * 1024 * 1024
      agentScreensGauge("proxy_agent_screens_max_bytes") shouldBe 12.0 * 1024 * 1024
      agentScreensGauge("proxy_agent_screens_bytes") shouldBe 0.0
    }

    // Off, or on with the dashboard off, the proxy keeps no agent's state, so both gauges stay at 0 rather than going
    // missing, as proxy_dashboard_sessions does with the dashboard off.
    "both agent screens gauges should be 0 with agent screens off" {
      ["-Dproxy.dashboard.agentScreensMaxMBytes=12", "-Dproxy.dashboard.agentScreens=true"].forEach { arg ->
        val proxy = realProxy(arg)
        ProxyMetrics(proxy).use {
          proxy.agentScreensMaxBytes shouldBe 0L
          agentScreensGauge("proxy_agent_screens_max_bytes") shouldBe 0.0
          agentScreensGauge("proxy_agent_screens_bytes") shouldBe 0.0
        }
      }
    }

    // ==================== TLS certificate expiry ====================

    "proxy_tls_cert_expiry_timestamp_seconds should have no series for a proxy without TLS" {
      opened(ProxyMetrics(mockProxyForMetrics()))

      tlsExpiries() shouldBe emptyMap()
    }

    // A trust collection without a certificate and key leaves TLS off, so the proxy reads it for nothing.
    "proxy_tls_cert_expiry_timestamp_seconds should have no series for a trust collection with TLS off" {
      val proxy = realProxy("--trust", CA_CERT)
      opened(ProxyMetrics(proxy))

      proxy.options.isTlsEnabled.shouldBeFalse()
      tlsExpiries() shouldBe emptyMap()
    }

    "proxy_tls_cert_expiry_timestamp_seconds should report the certificate chain of a proxy with TLS" {
      opened(ProxyMetrics(realProxy("--cert", SERVER_CERT, "--key", SERVER_KEY)))

      tlsExpiries() shouldBe mapOf("cert" to TEST_CERTS_NOT_AFTER.epochSeconds.toDouble())
    }

    "proxy_tls_cert_expiry_timestamp_seconds should report the trust collection too, with mutual TLS" {
      opened(ProxyMetrics(realProxy("--cert", SERVER_CERT, "--key", SERVER_KEY, "--trust", CA_CERT)))

      val notAfter = TEST_CERTS_NOT_AFTER.epochSeconds.toDouble()
      tlsExpiries() shouldBe mapOf("cert" to notAfter, "trust" to notAfter)
      registeredSnapshot<GaugeSnapshot>(TLS_EXPIRY).dataPoints.forAll { it.labels.size() shouldBe 1 }
    }

    // The series carry no launch_id, so each material's is the soonest of the JVM's proxies', the one to renew first.
    "proxy_tls_cert_expiry_timestamp_seconds should report the soonest expiry of each material across the proxies" {
      val first = mockProxyForMetrics()
      every { first.launchId } returns "first-launch"
      every { first.tlsExpiries } returns mapOf("cert" to 300.0, "trust" to 100.0)
      val second = mockProxyForMetrics()
      every { second.launchId } returns "second-launch"
      every { second.tlsExpiries } returns mapOf("cert" to 200.0)
      opened(ProxyMetrics(first))
      opened(ProxyMetrics(second))

      tlsExpiries() shouldBe mapOf("cert" to 200.0, "trust" to 100.0)
    }

    // ==================== Limits, identities, and consolidated paths ====================

    // Agents of two auth identities, and of none, as agent auth off gives every agent, which the label calls none. A
    // connection not yet announced isn't an agent, so it isn't counted.
    "the identity gauges should count each identity's paths and connected agents, and the busiest agent's paths" {
      val proxy = realProxy()
      opened(ProxyMetrics(proxy))
      connectAgent(proxy, "team-a", "a1", "a2", "a3")
      connectAgent(proxy, "team-a", "a4")
      connectAgent(proxy, "team-b", "b1")
      connectAgent(proxy, "", "n1", "n2")
      connectAgent(proxy, "team-b", announce = false)

      gaugeBy(IDENTITY_PATHS, "identity") shouldBe mapOf("team-a" to 4.0, "team-b" to 1.0, "none" to 2.0)
      gaugeBy(IDENTITY_AGENTS, "identity") shouldBe mapOf("team-a" to 2.0, "team-b" to 1.0, "none" to 1.0)
      gaugeValue(AGENT_PATHS_MAX) shouldBe 3.0
    }

    // With the transport filter disabled, maxAgentsPerIdentity counts a context against the identity it connected as,
    // from the connect on, so the gauge counts it there too: a client that connects in a loop without registering
    // shows under the identity whose limit it uses, not under none.
    "proxy_identity_agents should count a connection that hasn't registered under the identity it connected as" {
      val proxy = realProxy()
      opened(ProxyMetrics(proxy))
      val manager = proxy.agentContextManager
      manager.addAgentContextWithinLimit(AgentContext("remote-1", authIdentityName = "team-a"), 0).shouldBeTrue()
      AgentContext("remote-2", authIdentityName = "team-a").apply {
        manager.addAgentContextWithinLimit(this, 0).shouldBeTrue()
        assignProperties(registerAgentRequest { launchId = "launch-registered" }, identityName = "team-a")
      }
      connectAgent(proxy, "team-b")

      gaugeBy(IDENTITY_AGENTS, "identity") shouldBe mapOf("team-a" to 2.0, "team-b" to 1.0)
    }

    "the identity gauges should have no series, and the busiest agent's paths be 0, with no agents" {
      opened(ProxyMetrics(realProxy()))

      gaugeBy(IDENTITY_PATHS, "identity") shouldBe emptyMap()
      gaugeBy(IDENTITY_AGENTS, "identity") shouldBe emptyMap()
      gaugeValue(AGENT_PATHS_MAX) shouldBe 0.0
    }

    // The series carry no launch_id, so each identity's counts add up across the JVM's proxies, and the busiest agent
    // is the busiest of any of them.
    "the identity gauges should add up across the proxies, and the busiest agent's paths be the most of any" {
      opened(ProxyMetrics(proxyCounting("first", PathCounts.Snapshot(mapOf("team-a" to 3, "" to 1), 3), "team-a", "")))
      opened(ProxyMetrics(proxyCounting("second", PathCounts.Snapshot(mapOf("team-a" to 2), 5), "team-a", "team-a")))

      gaugeBy(IDENTITY_PATHS, "identity") shouldBe mapOf("team-a" to 5.0, "none" to 1.0)
      gaugeBy(IDENTITY_AGENTS, "identity") shouldBe mapOf("team-a" to 3.0, "none" to 1.0)
      gaugeValue(AGENT_PATHS_MAX) shouldBe 5.0
    }

    // What each identity's paths hold, against the path budgets, as set, or, at 0, worked out from the heap.
    "the path budget gauges should report what each identity's paths hold and both budgets" {
      val proxy =
        realProxy("-Dproxy.internal.maxPathMBytes=64", "-Dproxy.internal.maxPathMBytesPerIdentity=16")
      opened(ProxyMetrics(proxy))
      connectAgent(proxy, "team-a", "a1", "a2")
      connectAgent(proxy, "", "n1")
      val bytes = proxy.pathManager.pathBytes

      gaugeBy(IDENTITY_PATH_BYTES, "identity") shouldBe
        mapOf("team-a" to bytes.heldBy("team-a").toDouble(), "none" to bytes.heldBy("").toDouble())
      bytes.heldBy("team-a") shouldBeGreaterThan bytes.heldBy("")
      gaugeValue(PATH_MAX_BYTES) shouldBe 64.0 * MIB
      gaugeValue(IDENTITY_PATH_MAX_BYTES) shouldBe 16.0 * MIB
    }

    "the path budget gauges should report budgets from the heap at 0, and no identity's bytes with no paths" {
      opened(ProxyMetrics(realProxy()))

      gaugeBy(IDENTITY_PATH_BYTES, "identity") shouldBe emptyMap()
      gaugeValue(PATH_MAX_BYTES) shouldBe (Runtime.getRuntime().maxMemory() / 2).toDouble()
      gaugeValue(IDENTITY_PATH_MAX_BYTES) shouldBe (Runtime.getRuntime().maxMemory() / 2).toDouble()
    }

    // maxAgentsPerIdentity applies only with the transport filter disabled, so with the filter on, the default, it is
    // 0, none, whatever is set: the alert on it stays quiet, and the panel has nothing to set the agents against.
    "proxy_limit should report each limit on what agents hold at its default, maxAgentsPerIdentity 0 with the filter" {
      opened(ProxyMetrics(realProxy()))

      gaugeBy(LIMIT, "setting") shouldBe
        mapOf("maxPathsPerAgent" to 20_000.0, "maxPathsPerIdentity" to 100_000.0, "maxAgentsPerIdentity" to 0.0)
    }

    "proxy_limit should report each limit as set, but maxAgentsPerIdentity 0 with the transport filter on" {
      val proxy =
        realProxy(
          "-Dproxy.internal.maxPathsPerAgent=50",
          "-Dproxy.internal.maxPathsPerIdentity=0",
          "-Dproxy.internal.maxAgentsPerIdentity=7",
        )
      opened(ProxyMetrics(proxy))

      proxy.options.transportFilterDisabled.shouldBeFalse()
      gaugeBy(LIMIT, "setting") shouldBe
        mapOf("maxPathsPerAgent" to 50.0, "maxPathsPerIdentity" to 0.0, "maxAgentsPerIdentity" to 0.0)
    }

    "proxy_limit should report maxAgentsPerIdentity, at its default or as set, with the transport filter disabled" {
      ProxyMetrics(realProxy("--tf_disabled")).use {
        gaugeBy(LIMIT, "setting")["maxAgentsPerIdentity"] shouldBe 10_000.0
      }

      val proxy = realProxy("--tf_disabled", "-Dproxy.internal.maxAgentsPerIdentity=7")
      opened(ProxyMetrics(proxy))

      proxy.options.transportFilterDisabled.shouldBeTrue()
      gaugeBy(LIMIT, "setting") shouldBe
        mapOf("maxPathsPerAgent" to 20_000.0, "maxPathsPerIdentity" to 100_000.0, "maxAgentsPerIdentity" to 7.0)
    }

    "proxy_limit should report each limit's largest across the proxies" {
      val first = mockProxyForMetrics()
      every { first.launchId } returns "first-launch"
      every { first.maxPathsPerAgent } returns 100
      every { first.options.transportFilterDisabled } returns true
      every { first.maxAgentsPerIdentity } returns 3
      val second = mockProxyForMetrics()
      every { second.launchId } returns "second-launch"
      every { second.maxPathsPerAgent } returns 0
      every { second.options.transportFilterDisabled } returns true
      every { second.maxAgentsPerIdentity } returns 9
      opened(ProxyMetrics(first))
      opened(ProxyMetrics(second))

      gaugeBy(LIMIT, "setting") shouldBe
        mapOf("maxPathsPerAgent" to 100.0, "maxPathsPerIdentity" to 0.0, "maxAgentsPerIdentity" to 9.0)
    }

    // A consolidated path with one agent left serves its scrapes from that agent alone; an exclusive path never has
    // more than one, so it has no series.
    "proxy_consolidated_path_agents should count each consolidated path's agents as they leave, and no exclusive path" {
      val proxy = realProxy()
      opened(ProxyMetrics(proxy))
      val first = connectAgent(proxy, "", "shared_metrics", consolidated = true)
      val second = connectAgent(proxy, "", "shared_metrics", "pair_metrics", consolidated = true)
      connectAgent(proxy, "", "own_metrics")

      gaugeBy(CONSOLIDATED, "path") shouldBe mapOf("shared_metrics" to 2.0, "pair_metrics" to 1.0)
      proxy.removeAgentContext(first.agentId, RemovalReason.TERMINATION)
      gaugeBy(CONSOLIDATED, "path") shouldBe mapOf("shared_metrics" to 1.0, "pair_metrics" to 1.0)
      proxy.removeAgentContext(second.agentId, RemovalReason.EVICTION)
      gaugeBy(CONSOLIDATED, "path") shouldBe emptyMap()
    }

    "the connection duration histogram should keep its buckets, from 5 seconds to a week" {
      val metrics = opened(ProxyMetrics(mockProxyForMetrics()))
      metrics.agentConnectionDuration.labelValues("termination").observe(42.0)

      val buckets = metrics.agentConnectionDuration.collect().dataPoints.single().classicBuckets
      metrics.agentConnectionDuration.clear()
      buckets.map { it.upperBound } shouldBe
        [
          5.0,
          15.0,
          30.0,
          60.0,
          90.0,
          120.0,
          300.0,
          600.0,
          1_800.0,
          3_600.0,
          14_400.0,
          86_400.0,
          604_800.0,
          Double.POSITIVE_INFINITY,
        ]
    }

    // One registry for each reason a copy is held in part, each a proxy's: a copy past the total every copy shares, one
    // past what the proxy keeps of one agent's state, and one shown in part while its agent sends its state again.
    "proxy_agent_screens_partial should count the copies held in part, by reason, across the proxies" {
      val state = relaySnapshot((1..20).map { relayView("p%05d".format(it)) })
      val copyBytes = relayCopyBytes(state)
      val full = AgentRelayRegistry(relayLimits(1_000), 0, maxTotalBytes = copyBytes + copyBytes / 2)
      OpenPages(full).apply {
        connect("a1", "L1", state)
        connect("a2", "L2", state)
      }
      val large = AgentRelayRegistry(relayLimits(1_000), 5)
      OpenPages(large).connect("b1", "L3", state)
      // Room for one state and two of its rows beside it, never two states.
      val rows = (1..8).map { relayView("p%03d".format(it)) }
      val resent = relaySnapshot(rows)
      val rowBytes = RelayFootprint.row(rows.first())
      val resending =
        AgentRelayRegistry(relayLimits(1_000), 0, maxCopyBytes = relayBaseBytes(resent) + rowBytes * 10)
      val streams = OpenPages(resending).connect("c1", "L4", resent)
      resending.feed("c1", streams.generation, RelayDiffer("c1").full(resent).dropLast(1))

      [full.page("L2"), large.page("L3"), resending.page("L4")].map { it?.partial } shouldBe
        [RelayCopy.Partial.TOTAL_FULL, RelayCopy.Partial.TOO_LARGE, RelayCopy.Partial.RESENDING]
      [full, large, resending].forEachIndexed { i, registry ->
        val proxy = mockProxyForMetrics()
        every { proxy.launchId } returns "launch-$i"
        every { proxy.relayRegistry } returns registry
        opened(ProxyMetrics(proxy))
      }

      gaugeBy(SCREENS_PARTIAL, "reason") shouldBe mapOf("total_full" to 1.0, "too_large" to 1.0, "resending" to 1.0)
    }

    // As proxy_agent_screens_bytes is, rather than going missing.
    "proxy_agent_screens_partial should report 0 for every reason with agent screens off" {
      opened(ProxyMetrics(realProxy("--dashboard")))

      gaugeBy(SCREENS_PARTIAL, "reason") shouldBe mapOf("total_full" to 0.0, "too_large" to 0.0, "resending" to 0.0)
    }

    // A series created by its first increment starts at 1, so increase() and rate() saw nothing of a single rejection
    // or eviction, and the demo's panels and the alerts built on them stayed empty until a second one.
    "each labeled counter whose label has a known set of values should expose a series for each of them" {
      opened(ProxyMetrics(mockProxyForMetrics()))

      fun labels(
        name: String,
        label: String,
      ) = registeredCounts(name, label).keys

      labels("proxy_chunk_validation_failures", "stage") shouldBe ["chunk", "summary"]
      labels("proxy_agent_disconnects", "reason") shouldBe
        ["eviction", "termination", "stream_terminated", "replaced"]
      labels("proxy_agent_auth_failures", "reason") shouldBe ["missing_token", "unknown_token"]
      labels("proxy_agent_connect_refusals", "reason") shouldBe ["identity_limit", "transport_filter_mismatch"]
      labels("proxy_path_rejections", "cause") shouldBe
        [
          "held_by_another_identity",
          "consolidation_mismatch",
          "not_authorized",
          "invalid_path",
          "invalid_agent",
          "binding_mismatch",
          "path_limit_reached",
          "held_by_another_agent",
          "path_full",
          "path_budget_full",
        ]
      labels("proxy_binding_mismatches", "rpc") shouldContainAll
        [
          "registerAgent",
          "registerPath",
          "sendHeartBeat",
          "readRequestsFromProxy",
          "readPathNoticesFromProxy",
          "readDashboardRequestsFromProxy",
          "writeDashboardUpdatesToProxy",
          "writeResponsesToProxy",
        ]
      labels("proxy_dashboard_logins", "outcome") shouldBe ["success", "failure", "blocked"]
      labels("proxy_dashboard_refusals", "reason") shouldBe ["origin", "host"]
      labels("proxy_tls_handshake_failures", "reason") shouldBe ["not_tls", "refused", "timeout", "closed"]
      labels("proxy_agent_screens_refusals", "reason") shouldBe
        [
          "invalid_launch",
          "other_identity",
          "connected",
          "not_registered",
          "superseded",
          "invalid_update",
          "too_large",
          "not_granted",
          "no_agent",
        ]
    }

    // Each type's first scrape created its series at 1, so increase() and rate(), and the proxy dashboard's panels and
    // the alerts built on them, saw nothing of a single timeout or failure until a second one.
    "proxy_scrape_requests_total should expose every type a scrape can end as at zero before any scrape" {
      opened(ProxyMetrics(mockProxyForMetrics()))

      registeredCounts("proxy_scrape_requests", "type") shouldBe
        [
          "success",
          "timed_out",
          "proxy_in_flight_limit",
          "proxy_identity_in_flight_limit",
          "agent_backlog_full",
          "missing_results",
          "payload_too_large",
          "invalid_gzip",
          "path_not_found",
          "upstream_timed_out",
          "content_too_large",
          "upstream_error",
          "invalid_agent_context",
          "invalid_path",
          "missing_path",
          "client_cancelled",
          "internal_error",
          "agent_disconnected",
          "proxy_stopped",
          "invalid_response",
          "proxy_result_bytes_limit",
        ].associateWith { 0.0 }
    }

    "the queue wait histogram should keep the scrape latency buckets" {
      val metrics = opened(ProxyMetrics(mockProxyForMetrics()))
      metrics.scrapeQueueWait.observe(0.2)

      val buckets = metrics.scrapeQueueWait.collect().dataPoints.single().classicBuckets
      metrics.scrapeQueueWait.clear()
      buckets.map { it.upperBound } shouldBe
        [.005, .01, .025, .05, .1, .25, .5, 1.0, 2.5, 5.0, 10.0, 15.0, 30.0, 60.0, 90.0, Double.POSITIVE_INFINITY]
    }

    // ==================== Label Tests ====================

    "scrapeRequestCount should support different label values" {
      val proxy = mockProxyForMetrics()
      val metrics = opened(ProxyMetrics(proxy))

      metrics.scrapeRequestCount.labelValues("type-a").inc()
      metrics.scrapeRequestCount.labelValues("type-a").inc()
      metrics.scrapeRequestCount.labelValues("type-b").inc()

      // Different labels should be tracked separately
      metrics.scrapeRequestCount.labelValues("type-a").get() shouldBeGreaterThanOrEqual 2.0
      metrics.scrapeRequestCount.labelValues("type-b").get() shouldBeGreaterThanOrEqual 1.0
    }
  }

  private companion object {
    const val TLS_EXPIRY = "proxy_tls_cert_expiry_timestamp_seconds"
    const val IDENTITY_PATHS = "proxy_identity_paths"
    const val IDENTITY_AGENTS = "proxy_identity_agents"
    const val AGENT_PATHS_MAX = "proxy_agent_paths_max"
    const val LIMIT = "proxy_limit"
    const val IDENTITY_PATH_BYTES = "proxy_identity_path_bytes"
    const val PATH_MAX_BYTES = "proxy_path_max_bytes"
    const val IDENTITY_PATH_MAX_BYTES = "proxy_identity_path_max_bytes"
    const val MIB = 1024.0 * 1024.0
    const val CONNECTION_DURATION = "proxy_agent_connection_duration_seconds"
    const val CONSOLIDATED = "proxy_consolidated_path_agents"
    const val SCREENS_PARTIAL = "proxy_agent_screens_partial"
  }
}

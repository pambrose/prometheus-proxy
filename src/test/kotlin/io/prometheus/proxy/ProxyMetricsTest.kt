@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import io.prometheus.common.registeredCounts
import io.kotest.core.spec.style.StringSpec
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.doubles.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.ranges.shouldBeIn
import io.kotest.matchers.shouldBe
import io.mockk.every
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
import io.prometheus.proxy.relay.AgentRelayRegistry
import io.prometheus.proxy.relay.OpenPages
import io.prometheus.proxy.relay.relayLimits
import io.prometheus.proxy.relay.relaySnapshot
import io.prometheus.proxy.relay.relayView
import kotlin.time.Clock

// Tests for ProxyMetrics which manages Prometheus metrics for the proxy component.
// Metrics include counters for scrape requests, connects, evictions, heartbeats,
// and gauges for various map sizes.
class ProxyMetricsTest : StringSpec() {
  // Every path label value across the per-path histograms' series.
  private fun seriesPaths(metrics: ProxyMetrics): Set<String> =
    [metrics.scrapeRequestLatency, metrics.scrapeResponseBytes]
      .flatMap { it.collect().dataPoints }
      .mapNotNull { it.labels.get("path") }
      .toSet()

  private val openMetrics = mutableListOf<ProxyMetrics>()

  private fun opened(metrics: ProxyMetrics): ProxyMetrics = metrics.also { openMetrics += it }

  // A proxy built from [args] but never started, so it binds no port.
  private fun realProxy(vararg args: String) =
    Proxy(proxyOptions(args.toList()), inProcessServerName = "proxy-metrics-${System.nanoTime()}", testMode = true)

  // The one value of the agent screens gauge [name].
  private fun agentScreensGauge(name: String) = registeredSnapshot<GaugeSnapshot>(name).dataPoints.single().value

  // The TLS certificate expiry gauge's values, by material.
  private fun tlsExpiries(): Map<String?, Double> =
    registeredSnapshot<GaugeSnapshot>(TLS_EXPIRY).dataPoints.associate { it.labels.get("material") to it.value }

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
      metrics.pathRegistered("retired")
      metrics.pathRegistered("kept")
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
      metrics.pathRegistered("retired")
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
      metrics.pathRegistered("retired")
      metrics.observeLatency("retired", "success", 0.1)

      metrics.removePathSeries("retired")
      metrics.observeLatency("retired", "agent_disconnected", 0.2)
      metrics.observeResponseBytes("retired", "plain", 1_000.0)

      seriesPaths(metrics) shouldBe []
    }

    "a path registered again after removal should record its series again" {
      val metrics = opened(ProxyMetrics(mockProxyForMetrics()))
      metrics.pathRegistered("returning")
      metrics.removePathSeries("returning")

      metrics.pathRegistered("returning")
      metrics.observeLatency("returning", "success", 0.1)

      seriesPaths(metrics) shouldBe ["returning"]
    }

    // The agent's default scrape timeout is 15s and the proxy's 90s, so with buckets ending at 10s every timeout
    // landed in +Inf and the slow tail had no resolution.
    "latency buckets should reach the proxy's default scrape request timeout" {
      val metrics = opened(ProxyMetrics(mockProxyForMetrics()))
      metrics.pathRegistered("slow")
      metrics.observeLatency("slow", "timed_out", 90.0)

      val buckets = metrics.scrapeRequestLatency.collect().dataPoints.single().classicBuckets
      buckets.map { it.upperBound } shouldBe
        [.005, .01, .025, .05, .1, .25, .5, 1.0, 2.5, 5.0, 10.0, 15.0, 30.0, 60.0, 90.0, Double.POSITIVE_INFINITY]
    }

    "scrapeResponseBytes should keep its bucket layout" {
      val metrics = opened(ProxyMetrics(mockProxyForMetrics()))
      metrics.pathRegistered("p")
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
      metrics.pathRegistered("p")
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
          "proxy_dashboard_sessions",
          "proxy_agent_screens_bytes",
          "proxy_agent_screens_max_bytes",
          "proxy_build_info",
          TLS_EXPIRY,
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
        val metrics = ProxyMetrics(proxy)
        try {
          proxy.agentScreensMaxBytes shouldBe 0L
          agentScreensGauge("proxy_agent_screens_max_bytes") shouldBe 0.0
          agentScreensGauge("proxy_agent_screens_bytes") shouldBe 0.0
        } finally {
          metrics.close()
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
  }
}

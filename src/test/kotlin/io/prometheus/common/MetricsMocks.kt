@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import com.google.protobuf.UnknownFieldSet
import io.mockk.every
import io.mockk.mockk
import io.prometheus.Agent
import io.prometheus.Proxy
import io.prometheus.agent.AgentMetrics
import io.prometheus.agent.AgentPathManager
import io.prometheus.metrics.core.metrics.Counter
import io.prometheus.metrics.core.metrics.Gauge
import io.prometheus.metrics.core.metrics.Histogram
import io.prometheus.metrics.expositionformats.ExpositionFormatWriter
import io.prometheus.metrics.expositionformats.PrometheusProtobufWriter
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.metrics.model.snapshots.CounterSnapshot
import io.prometheus.metrics.model.snapshots.MetricSnapshot
import io.prometheus.metrics.model.snapshots.MetricSnapshots
import io.prometheus.proxy.AgentContextManager
import io.prometheus.proxy.PathCounts
import io.prometheus.proxy.ProxyMetrics
import io.prometheus.proxy.ScrapeRequestManager
import io.prometheus.proxy.relay.AgentRelayRegistry
import io.prometheus.proxy.relay.relayLimits
import java.io.ByteArrayOutputStream
import kotlin.concurrent.atomics.AtomicInt

// The Accept header Prometheus 3 sends with scrape_native_histograms on
internal const val NATIVE_HISTOGRAMS_ACCEPT =
  "application/vnd.google.protobuf;proto=io.prometheus.client.MetricFamily;encoding=delimited;escaping=allow-utf-8;" +
    "q=0.6,application/openmetrics-text;version=1.0.0;escaping=allow-utf-8;q=0.5," +
    "application/openmetrics-text;version=0.0.1;q=0.4,text/plain;version=1.0.0;escaping=allow-utf-8;q=0.3," +
    "text/plain;version=0.0.4;q=0.2,*/*;q=0.1"

// Mocks that stub just what ProxyMetrics and AgentMetrics read when they are built and scraped: the members behind
// their sampled gauges, and the agent's launch ID. A mocked member is the child mock MockK makes for its property,
// stubbed through a chain, so a spec's own chained every { agent.pathManager.x } adds to these stubs; had a builder
// returned a mock of its own, every { agent.pathManager } returns mock, the spec's chain would swap in a fresh relaxed
// child without them (docs/TESTING.md).

internal fun mockProxyForMetrics(): Proxy {
  val mockProxy = mockk<Proxy>(relaxed = true)
  every { mockProxy.agentContextManager } returns AgentContextManager(isTestMode = true)
  every { mockProxy.scrapeRequestManager } returns ScrapeRequestManager()
  every { mockProxy.pathManager.pathMapSize } returns 0
  every { mockProxy.pathManager.pathCountSnapshot() } returns PathCounts.Snapshot(emptyMap(), 0)
  every { mockProxy.pathManager.consolidatedPathAgents() } returns emptyMap()
  // A proxy without TLS, unless a spec stubs it.
  every { mockProxy.tlsExpiries } returns emptyMap()
  // A proxy relaying no agent's dashboard, unless a spec stubs it.
  every { mockProxy.relayRegistry } returns AgentRelayRegistry(relayLimits(0), 0)

  return mockProxy
}

internal fun mockAgentForMetrics(metricsSources: List<AgentPathManager.PathConfig> = []): Agent {
  val mockAgent = mockk<Agent>(relaxed = true)
  every { mockAgent.launchId } returns "test-launch-id"
  every { mockAgent.agentName } returns "test-agent"
  every { mockAgent.scrapeRequestBacklogSize } returns AtomicInt(0)
  every { mockAgent.agentHttpService.httpClientCache.currentCacheSize() } returns 0
  every { mockAgent.pathManager.registeredPaths } returns []
  every { mockAgent.pathManager.takenOverContexts } returns []
  every { mockAgent.pathManager.pathFailures } returns emptyMap()
  every { mockAgent.isConnectedToProxy } returns false
  // An agent without discovery or a dashboard, unless a spec stubs them.
  every { mockAgent.pathDiscoveryService } returns null
  every { mockAgent.dashboardService } returns null
  // An agent without TLS, unless a spec stubs it.
  every { mockAgent.grpcService.tlsExpiries } returns emptyMap()
  // An agent that offers its dashboard to no proxy, and serves no path in-process, unless a spec stubs it.
  every { mockAgent.showsOnProxy } returns false
  every { mockAgent.grpcService.proxyWantsRelay } returns false
  every { mockAgent.options.metricsSources } returns metricsSources

  return mockAgent
}

/**
 * A relaxed mock of [metrics], the proxy's or the agent's, whose collectors are real and never registered, so a spec
 * reads what a call counted: `connects.get()`, or `pathRejections.labelValues("invalid_path").get()`. Every labeled
 * counter is stubbed, read or not: a relaxed mock's labeled counter can't be incremented, its `labelValues` answering a
 * plain `DataPoint`. A subclass's `installOn` routes a mocked or spied proxy's or agent's `metrics { }` blocks to them.
 */
internal abstract class CountingMetrics<M : Any>(
  val metrics: M,
) {
  /** How many observations the queue-wait histogram holds, across its series. */
  val queueWaitCount: Long get() = queueWait.collect().dataPoints.sumOf { it.count }

  protected abstract val queueWait: Histogram

  // [collector], which [metrics] answers for the member [member] reads.
  protected fun <T : Any> stub(
    member: M.() -> T,
    collector: T,
  ): T = collector.also { every { metrics.member() } returns it }

  protected fun counter(
    name: String,
    vararg labelNames: String,
  ): Counter = Counter.builder().name(name).labelNames(*labelNames).build()
}

/** The proxy's [CountingMetrics]. */
internal class CountingProxyMetrics : CountingMetrics<ProxyMetrics>(mockk(relaxed = true)) {
  val scrapeRequests = stub({ scrapeRequestCount }, counter("scrape_requests", "type"))
  val connects = stub({ connectCount }, counter("connects"))
  val heartbeats = stub({ heartbeatCount }, counter("heartbeats"))
  val evictions = stub({ agentEvictionCount }, counter("evictions"))
  val abandonedTransfers = stub({ chunkedTransfersAbandoned }, counter("abandoned_transfers"))
  val chunkValidationFailures = stub({ chunkValidationFailures }, counter("chunk_validation_failures", "stage"))
  val agentDisconnects = stub({ agentDisconnectCount }, counter("agent_disconnects", "reason"))
  val authFailures = stub({ agentAuthFailureCount }, counter("auth_failures", "reason"))
  val connectRefusals = stub({ agentConnectRefusalCount }, counter("connect_refusals", "reason"))
  val pathRejections = stub({ pathRejectionCount }, counter("path_rejections", "cause"))
  val bindingMismatches = stub({ bindingMismatchCount }, counter("binding_mismatches", "rpc"))
  val lateResults = stub({ lateScrapeResultCount }, counter("late_results"))
  val dashboardLogins = stub({ dashboardLoginCount }, counter("dashboard_logins", "outcome"))
  val dashboardRefusals = stub({ dashboardRefusalCount }, counter("dashboard_refusals", "reason"))
  val tlsHandshakeFailures = stub({ tlsHandshakeFailureCount }, counter("tls_handshake_failures", "reason"))
  val agentScreensRefusals = stub({ agentScreensRefusalCount }, counter("agent_screens_refusals", "reason"))
  val connectionDurations: Histogram =
    stub({ agentConnectionDuration }, Histogram.builder().name("connection_durations").labelNames("reason").build())
  override val queueWait: Histogram = stub({ scrapeQueueWait }, Histogram.builder().name("queue_wait").build())

  /** Routes [proxy]'s `metrics { }` blocks, a mock's or a spy's, to these collectors; returns [proxy]. */
  fun installOn(proxy: Proxy): Proxy =
    proxy.also {
      every { it.metrics(any<ProxyMetrics.() -> Unit>()) } answers { firstArg<ProxyMetrics.() -> Unit>()(metrics) }
    }
}

/** The agent's [CountingMetrics], labeled as the agent's are, `launch_id` first. */
internal class CountingAgentMetrics : CountingMetrics<AgentMetrics>(mockk(relaxed = true)) {
  val scrapeRequests = stub({ scrapeRequestCount }, counter("scrape_requests", "launch_id", "type"))
  val scrapeResults = stub({ scrapeResultCount }, counter("scrape_results", "launch_id", "type"))
  val connects = stub({ connectCount }, counter("connects", "launch_id", "type"))
  val disconnects = stub({ disconnectCount }, counter("disconnects", "launch_id"))
  val endpointAdvances = stub({ endpointAdvanceCount }, counter("endpoint_advances", "launch_id"))
  val heartbeats = stub({ heartbeatCount }, counter("heartbeats", "launch_id", "outcome"))
  val pathRejections = stub({ pathRejectionCount }, counter("path_rejections", "launch_id", "cause"))
  val discoveryReconciles = stub({ discoveryReconcileCount }, counter("discovery_reconciles", "launch_id", "outcome"))
  val discoveryLastSuccess: Gauge =
    stub({ discoveryLastSuccess }, Gauge.builder().name("discovery_last_success").labelNames("launch_id").build())
  val scrapeRetries = stub({ scrapeRetryCount }, counter("scrape_retries", "launch_id"))
  val filterFailOpen = stub({ filterFailOpenCount }, counter("filter_fail_open", "launch_id", "path", "reason"))
  val filterLinesDropped = stub({ filterLinesDropped }, counter("filter_lines_dropped", "launch_id", "path"))
  val filterBytesSaved = stub({ filterBytesSaved }, counter("filter_bytes_saved", "launch_id", "path"))
  val dashboardLogins = stub({ dashboardLoginCount }, counter("dashboard_logins", "launch_id", "outcome"))
  val dashboardRefusals = stub({ dashboardRefusalCount }, counter("dashboard_refusals", "launch_id", "reason"))
  val dashboardScrapes = stub({ dashboardScrapeCount }, counter("dashboard_scrapes", "launch_id"))
  val pathTakeovers = stub({ pathTakeoverCount }, counter("path_takeovers", "launch_id"))
  val dashboardRelayFailures = stub({ dashboardRelayFailureCount }, counter("dashboard_relay_failures", "launch_id"))
  override val queueWait: Histogram =
    stub({ scrapeQueueWait }, Histogram.builder().name("queue_wait").labelNames("launch_id").build())

  /** Routes [agent]'s `metrics { }` blocks, a mock's or a spy's, to these collectors; returns [agent]. */
  fun installOn(agent: Agent): Agent =
    agent.also {
      every { it.metrics(any<AgentMetrics.() -> Unit>()) } answers { firstArg<AgentMetrics.() -> Unit>()(metrics) }
    }
}

/** The names of the metric families registered in the default registry. */
internal fun registeredMetricNames(): List<String> =
  PrometheusRegistry.defaultRegistry.scrape().map {
    it.metadata.name
  }

/** What [writer], the protobuf format's unless another is given, writes of these metrics. */
internal fun MetricSnapshots.written(writer: ExpositionFormatWriter = PrometheusProtobufWriter()): ByteArray =
  ByteArrayOutputStream().also { writer.write(it, this) }.toByteArray()

/** The names of the metric families in [body], in protobuf, sorted; read with protobuf's own [UnknownFieldSet]. */
internal fun protobufNames(body: ByteArray): List<String> {
  val input = body.inputStream()
  return generateSequence { UnknownFieldSet.newBuilder().takeIf { it.mergeDelimitedFrom(input) }?.build() }
    .map { it.getField(METRIC_FAMILY_NAME).lengthDelimitedList.single().toStringUtf8() }
    .toList()
    .sorted()
}

// The number of a protobuf MetricFamily's name field
private const val METRIC_FAMILY_NAME = 1

/** The default registry's snapshot of the [T] family named [name], which must be registered. */
internal inline fun <reified T : MetricSnapshot> registeredSnapshot(name: String): T =
  PrometheusRegistry.defaultRegistry.scrape().filterIsInstance<T>().single { it.metadata.name == name }

/**
 * The registered counter [name]'s values, by the value of its [label], or under "" without one; only the series of
 * [launchId], an agent's, when given.
 */
internal fun registeredCounts(
  name: String,
  label: String? = null,
  launchId: String? = null,
): Map<String, Double> =
  registeredSnapshot<CounterSnapshot>(name).dataPoints
    .filter { launchId == null || it.labels.get("launch_id") == launchId }
    .associate { (label?.let { l -> it.labels.get(l) } ?: "") to it.value }

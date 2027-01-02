@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import io.prometheus.Proxy
import io.prometheus.BuildConfig
import io.prometheus.common.MetricBuilders.SCRAPE_LATENCY_BUCKETS
import io.prometheus.common.MetricBuilders.SampledGauge
import io.prometheus.common.MetricBuilders.counter
import io.prometheus.common.MetricBuilders.gauge
import io.prometheus.common.MetricBuilders.histogram
import io.prometheus.common.MetricBuilders.sampledGauge
import io.prometheus.common.MetricBuilders.setToCurrentTime
import io.prometheus.common.MetricBuilders.DASHBOARD_REFUSALS
import io.prometheus.common.MetricBuilders.LOGIN_OUTCOMES
import io.prometheus.common.MetricBuilders.REJECTION_CAUSES
import io.prometheus.common.MetricBuilders.SUCCESS_LABEL
import io.prometheus.common.MetricBuilders.metricLabel
import io.prometheus.common.SharedCollectors
import io.prometheus.grpc.ProxyServiceGrpc
import io.prometheus.metrics.core.metrics.GaugeWithCallback
import io.prometheus.metrics.core.metrics.Histogram
import io.prometheus.proxy.relay.RelayCopy
import io.prometheus.proxy.relay.AgentRelayRegistry.Refusal
import java.util.concurrent.ConcurrentHashMap

/**
 * A proxy's handle on the proxy metrics, which every proxy in the JVM shares (see [SharedCollectors]). Creating one
 * adds the proxy to them, registering them if it is the first, and [close] removes the proxy, its start time and build
 * info, and the per-path series it recorded. The counters carry no launch_id, so they add up across the proxies, and go
 * when the last proxy closes.
 */
internal class ProxyMetrics(
  proxy: Proxy,
) : AutoCloseable {
  private val launchId = proxy.launchId

  val scrapeRequestCount = SCRAPE_REQUEST_COUNT
  val connectCount = CONNECT_COUNT
  val agentEvictionCount = AGENT_EVICTION_COUNT
  val heartbeatCount = HEARTBEAT_COUNT
  val scrapeRequestLatency: Histogram = SCRAPE_REQUEST_LATENCY
  val scrapeResponseBytes: Histogram = SCRAPE_RESPONSE_BYTES
  val chunkValidationFailures = CHUNK_VALIDATION_FAILURES
  val chunkedTransfersAbandoned = CHUNKED_TRANSFERS_ABANDONED
  val agentDisplacementCount = AGENT_DISPLACEMENT_COUNT
  val agentDisconnectCount = AGENT_DISCONNECT_COUNT
  val agentAuthFailureCount = AGENT_AUTH_FAILURE_COUNT
  val agentConnectRefusalCount = AGENT_CONNECT_REFUSAL_COUNT
  val pathRejectionCount = PATH_REJECTION_COUNT
  val bindingMismatchCount = BINDING_MISMATCH_COUNT
  val lateScrapeResultCount = LATE_SCRAPE_RESULT_COUNT
  val scrapeQueueWait: Histogram = SCRAPE_QUEUE_WAIT
  val agentConnectionDuration: Histogram = AGENT_CONNECTION_DURATION
  val dashboardLoginCount = DASHBOARD_LOGIN_COUNT
  val dashboardRefusalCount = DASHBOARD_REFUSAL_COUNT
  val tlsHandshakeFailureCount = TLS_HANDSHAKE_FAILURE_COUNT
  val agentScreensRefusalCount = AGENT_SCREENS_REFUSAL_COUNT

  init {
    SHARED.acquire(launchId, proxy)
    START_TIME.labelValues(launchId).setToCurrentTime()
    BUILD_INFO.labelValues(launchId, BuildConfig.APP_VERSION).set(1.0)
  }

  override fun close() {
    pathSeries.keys.forEach { removePathSeries(it) }
    START_TIME.remove(launchId)
    BUILD_INFO.remove(launchId, BuildConfig.APP_VERSION)
    SHARED.release(launchId)
  }

  // The per-path histogram series each registered path has recorded. A path is a key exactly while it is registered.
  // Observing and removing both run inside the map's per-key compute, so a scrape that finishes after its path's
  // removal finds no key and records nothing, instead of re-creating series that nothing would remove again.
  private val pathSeries = ConcurrentHashMap<String, PathSeries>()

  // A path's recorded series, as (histogram, second label value) pairs, and the identity whose path budget they count
  // against in [budget]: one series for each outcome and encoding, up to 17 of about 2 KiB each, which an agent and a
  // client can have every path record. Guarded by the path's compute in pathSeries.
  private class PathSeries(
    var identity: String,
    val budget: PathBytes,
  ) {
    val series = HashSet<Pair<Histogram, String>>()

    fun bytes(): Long = series.sumOf { (histogram, _) -> seriesBytes(histogram) }

    // Counts the series against [newIdentity]'s budget, when they count against another's.
    fun moveTo(newIdentity: String) {
      if (newIdentity == identity) return
      val moved = bytes()
      budget.release(identity, moved)
      budget.add(newIdentity, moved)
      identity = newIdentity
    }
  }

  /**
   * Starts recording [path]'s per-path series, which count against the budget of [identity] in [budget]; called when
   * the path registers. A path already recording is kept, its series moved to [identity] when it is another's.
   */
  fun pathRegistered(
    path: String,
    identity: String,
    budget: PathBytes,
  ) {
    pathSeries.compute(path) { _, held ->
      held?.also { it.moveTo(identity) } ?: PathSeries(identity, budget)
    }
  }

  /** Records a scrape of [path] with [outcome] taking [seconds], if [path] is still registered. */
  fun observeLatency(
    path: String,
    outcome: String,
    seconds: Double,
  ) = observe(scrapeRequestLatency, path, outcome, seconds)

  /** Records a [bytes]-byte response for [path] in [encoding], if [path] is still registered. */
  fun observeResponseBytes(
    path: String,
    encoding: String,
    bytes: Double,
  ) = observe(scrapeResponseBytes, path, encoding, bytes)

  private fun observe(
    histogram: Histogram,
    path: String,
    label: String,
    value: Double,
  ) {
    pathSeries.computeIfPresent(path) { registered, held ->
      // A new series is recorded only while the path's identity, and every path, are within their budgets, and is
      // charged to them once, as it is first recorded.
      val series = histogram to label
      if (series !in held.series) {
        val charged =
          held.budget.tryAdd(held.identity, seriesBytes(histogram)) {
            "A metric series of path /${ProxyPathManager.shownPath(path)}, for $label, isn't recorded"
          }
        if (!charged)
          return@computeIfPresent held
        held.series += series
      }
      // Labelled with the path as it registered, which the map keeps, so a new series keeps that string rather than
      // the scrape's copy of it.
      histogram.labelValues(registered, label).observe(value)
      held
    }
  }

  /**
   * Removes every series labelled with [path] from the per-path histograms, and stops recording new ones.
   *
   * Called when a path's last registration goes away, so a retired path stops holding series in memory and on
   * `/metrics`. It removes only the series [path] recorded, which it tracks as they are created: reading them back
   * with collect() materialized every sample of every path, and this runs inside the path map's lock, which every
   * scrape takes.
   */
  fun removePathSeries(path: String) {
    pathSeries.compute(path) { _, held ->
      held?.apply {
        series.forEach { (histogram, label) -> histogram.remove(path, label) }
        budget.release(identity, bytes())
      }
      null
    }
  }

  companion object {
    private const val LAUNCH_ID = "launch_id"
    private const val START_TIME_NAME = "proxy_start_time_seconds"
    const val STAGE_CHUNK = "chunk"
    const val STAGE_SUMMARY = "summary"
    const val ENCODING_GZIPPED = "gzipped"
    const val ENCODING_PLAIN = "plain"
    const val AUTH_MISSING_TOKEN = "missing_token"
    const val AUTH_UNKNOWN_TOKEN = "unknown_token"
    const val REFUSAL_IDENTITY_LIMIT = "identity_limit"
    const val REFUSAL_TRANSPORT_FILTER_MISMATCH = "transport_filter_mismatch"
    const val REFUSAL_SHARED_CONNECTION = "shared_connection"

    /** The `identity` label of the agents with no auth identity, which every agent has with agent auth off. */
    const val NO_IDENTITY = "none"

    // The proxy.internal limits on what agents hold, by the setting's name, proxy_limit's setting label, each as the
    // proxy enforces it. maxAgentsPerIdentity applies only with the transport filter disabled, so with the filter on
    // it reports 0, none, which is what the proxy enforces, and a panel or an alert has nothing to set agents against.
    private val LIMITS: Map<String, (Proxy) -> Int> =
      mapOf(
        "maxPathsPerAgent" to { it.maxPathsPerAgent },
        "maxPathsPerIdentity" to { it.maxPathsPerIdentity },
        "maxAgentsPerIdentity" to { if (it.options.transportFilterDisabled) it.maxAgentsPerIdentity else 0 },
      )

    // Every way a Prometheus scrape ends, as proxy_scrape_requests_total's type names it: the outcomes the scrape route
    // records (ProxyHttpRoutes), the responses it answers without an agent (ProxyUtils), each agent's result or the
    // proxy's failure of it (ScrapeDispatch), and the failures the proxy names itself (ProxyFailure).
    private val SCRAPE_TYPES: List<String> =
      [
        SUCCESS_LABEL,
        ScrapeDispatch.PROXY_TIMEOUT_LABEL,
        ScrapeDispatch.IN_FLIGHT_LIMIT_LABEL,
        ScrapeDispatch.IDENTITY_IN_FLIGHT_LIMIT_LABEL,
        ScrapeDispatch.BACKLOG_FULL_LABEL,
        ScrapeDispatch.MISSING_RESULTS_LABEL,
        ScrapeDispatch.PAYLOAD_TOO_LARGE_LABEL,
        ScrapeDispatch.INVALID_GZIP_LABEL,
        ScrapeDispatch.PATH_NOT_FOUND_LABEL,
        ScrapeDispatch.UPSTREAM_TIMED_OUT_LABEL,
        ScrapeDispatch.CONTENT_TOO_LARGE_LABEL,
        ScrapeDispatch.UPSTREAM_ERROR_LABEL,
        ProxyUtils.INVALID_AGENT_CONTEXT_LABEL,
        ProxyUtils.INVALID_PATH_LABEL,
        ProxyUtils.MISSING_PATH_LABEL,
        ProxyHttpRoutes.CLIENT_CANCELLED_LABEL,
        ProxyHttpRoutes.INTERNAL_ERROR_LABEL,
      ] + ProxyFailure.entries.map { it.label }

    private val SCRAPE_REQUEST_COUNT =
      counter(startingAtZero = SCRAPE_TYPES) {
        name("proxy_scrape_requests_total")
        help("Proxy scrape requests")
        labelNames("type")
      }

    private val CONNECT_COUNT =
      counter {
        name("proxy_connect_count_total")
        help("Proxy connect count")
      }

    private val AGENT_EVICTION_COUNT =
      counter {
        name("proxy_eviction_count_total")
        help("Proxy eviction count")
      }

    private val HEARTBEAT_COUNT =
      counter {
        name("proxy_heartbeat_count_total")
        help("Proxy heartbeat count")
      }

    private val SCRAPE_REQUEST_LATENCY: Histogram =
      histogram {
        name("proxy_scrape_request_latency_seconds")
        help("Proxy scrape request latency in seconds")
        labelNames("path", "outcome")
        classicUpperBounds(*SCRAPE_LATENCY_BUCKETS)
      }

    private val RESPONSE_SIZE_BUCKETS =
      doubleArrayOf(1_024.0, 10_240.0, 102_400.0, 512_000.0, 1_048_576.0, 5_242_880.0, 10_485_760.0)

    private val SCRAPE_RESPONSE_BYTES: Histogram =
      histogram {
        name("proxy_scrape_response_bytes")
        help("Proxy scrape response size in bytes")
        labelNames("path", "encoding")
        classicUpperBounds(*RESPONSE_SIZE_BUCKETS)
      }

    // What one series of each per-path histogram holds, its +Inf bucket included, as its path's budget counts it.
    private val SERIES_BYTES: Map<Histogram, Long> =
      mapOf(
        SCRAPE_REQUEST_LATENCY to PathFootprint.series(SCRAPE_LATENCY_BUCKETS.size + 1),
        SCRAPE_RESPONSE_BYTES to PathFootprint.series(RESPONSE_SIZE_BUCKETS.size + 1),
      )

    private fun seriesBytes(histogram: Histogram): Long = SERIES_BYTES.getValue(histogram)

    private val CHUNK_VALIDATION_FAILURES =
      counter(startingAtZero = [STAGE_CHUNK, STAGE_SUMMARY]) {
        name("proxy_chunk_validation_failures_total")
        help("Proxy chunk validation failures")
        labelNames("stage")
      }

    private val CHUNKED_TRANSFERS_ABANDONED =
      counter {
        name("proxy_chunked_transfers_abandoned_total")
        help("Proxy chunked transfers abandoned mid-transfer")
      }

    private val AGENT_DISPLACEMENT_COUNT =
      counter {
        name("proxy_agent_displacement_total")
        help("Proxy agent path displacement events")
      }

    // By RemovalReason; see Proxy.releaseRemovedAgent for which removals count.
    private val AGENT_DISCONNECT_COUNT =
      counter(startingAtZero = RemovalReason.entries.map { it.metricLabel }) {
        name("proxy_agent_disconnects_total")
        help("Proxy agent disconnects, by why the proxy removed the agent")
        labelNames("reason")
      }

    private val AGENT_AUTH_FAILURE_COUNT =
      counter(startingAtZero = [AUTH_MISSING_TOKEN, AUTH_UNKNOWN_TOKEN]) {
        name("proxy_agent_auth_failures_total")
        help("Proxy agent calls refused for a missing or unknown agent token")
        labelNames("reason")
      }

    private val AGENT_CONNECT_REFUSAL_COUNT =
      counter(startingAtZero = [REFUSAL_IDENTITY_LIMIT, REFUSAL_TRANSPORT_FILTER_MISMATCH, REFUSAL_SHARED_CONNECTION]) {
        name("proxy_agent_connect_refusals_total")
        help("Proxy agent connects refused")
        labelNames("reason")
      }

    // Every rejection, by its PathRejectionCause, not only the first for a path, which the activity feed notes.
    private val PATH_REJECTION_COUNT =
      counter(startingAtZero = REJECTION_CAUSES) {
        name("proxy_path_rejections_total")
        help("Proxy path registrations rejected, by cause")
        labelNames("cause")
      }

    // An agent naming an agentId, or answering a scrape, that isn't its connection's, or calling as another identity
    // than the one its agent connected as. A stock agent never does; the rpc label is one of the service's methods.
    private val BINDING_MISMATCH_COUNT =
      counter(startingAtZero = ProxyServiceGrpc.getServiceDescriptor().methods.mapNotNull { it.bareMethodName }) {
        name("proxy_binding_mismatches_total")
        help("Proxy agent calls refused for naming another agent or identity than their connection's")
        labelNames("rpc")
      }

    // A result, or the header of a chunked one, for a scrape whose handler had already returned, usually at
    // Prometheus's or the proxy's timeout, which the handler counted.
    private val LATE_SCRAPE_RESULT_COUNT =
      counter {
        name("proxy_late_scrape_results_total")
        help("Proxy scrape results that arrived after their scrape had ended")
      }

    // From the scrape's submission to the proxy handing it to the agent's stream, which takes requests as fast as they
    // come, however busy the agent is: a request waits for its turn in the agent, whose agent_scrape_queue_wait_seconds
    // has that wait. So this is next to nothing, but while an agent registers its paths before it opens the stream, or
    // once gRPC's flow control holds one that stopped reading. Prometheus's scrapes only, as in the latency histogram.
    private val SCRAPE_QUEUE_WAIT: Histogram =
      histogram {
        name("proxy_scrape_queue_wait_seconds")
        help("Proxy scrape request wait before the agent's stream took it, in seconds")
        classicUpperBounds(*SCRAPE_LATENCY_BUCKETS)
      }

    // How long each agent the proxy removed was connected, by the same reason as proxy_agent_disconnects_total, so a
    // panel tells connections that end young, as through a flaky link, from those that last. Up to a week.
    private val AGENT_CONNECTION_DURATION: Histogram =
      histogram(startingAtZero = RemovalReason.entries.map { it.metricLabel }) {
        name("proxy_agent_connection_duration_seconds")
        help("Proxy agent connection lifetime, by why the proxy removed the agent, in seconds")
        labelNames("reason")
        classicUpperBounds(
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
        )
      }

    // By DashboardLoginOutcome, which says what counts as each.
    private val DASHBOARD_LOGIN_COUNT =
      counter(startingAtZero = LOGIN_OUTCOMES) {
        name("proxy_dashboard_logins_total")
        help("Proxy dashboard logins, by outcome")
        labelNames("outcome")
      }

    // By DashboardRefusal: a request from an Origin, or for a Host, the dashboard doesn't allow.
    private val DASHBOARD_REFUSAL_COUNT =
      counter(startingAtZero = DASHBOARD_REFUSALS) {
        name("proxy_dashboard_refusals_total")
        help("Proxy dashboard requests refused for their Origin or Host, by which")
        labelNames("reason")
      }

    // Each failed TLS handshake on the agent port, by HandshakeFailure: closed and timeout come from TCP health checks
    // and port scanners too, which an alert leaves out.
    private val TLS_HANDSHAKE_FAILURE_COUNT =
      counter(startingAtZero = HandshakeFailure.entries.map { it.metricLabel }) {
        name("proxy_tls_handshake_failures_total")
        help("Proxy agent port TLS handshakes that failed, by reason")
        labelNames("reason")
      }

    // Each relayed agent's launch or dashboard update stream the relay refused, by AgentRelayRegistry.Refusal. A
    // superseded stream and a gone agent's are routine, as reconnects end them; the rest come from an agent that isn't
    // a stock one or an identity's clash.
    private val AGENT_SCREENS_REFUSAL_COUNT =
      counter(startingAtZero = Refusal.entries.map { it.metricLabel }) {
        name("proxy_agent_screens_refusals_total")
        help("Proxy relayed agent dashboard launches and update streams refused, by reason")
        labelNames("reason")
      }

    private val START_TIME =
      gauge {
        name(START_TIME_NAME)
        labelNames(LAUNCH_ID)
        help("Proxy start time in seconds")
      }

    private val BUILD_INFO =
      gauge {
        name("proxy_build_info")
        labelNames(LAUNCH_ID, "version")
        help("Proxy build information, always 1")
      }

    private val AGENT_MAP_SIZE =
      summedGauge("proxy_agent_map_size", "Proxy connected agents") { it.agentContextManager.agentContextSize }

    private val CHUNK_CONTEXT_MAP_SIZE =
      summedGauge("proxy_chunk_context_map_size", "Proxy chunk context map size") {
        it.agentContextManager.chunkedContextSize
      }

    private val PATH_MAP_SIZE =
      summedGauge("proxy_path_map_size", "Proxy path map size") { it.pathManager.pathMapSize }

    private val SCRAPE_MAP_SIZE =
      summedGauge("proxy_scrape_map_size", "Proxy scrape map size") { it.scrapeRequestManager.scrapeMapSize }

    private val CUMULATIVE_AGENT_BACKLOG_SIZE =
      summedGauge("proxy_cumulative_agent_backlog_size", "Proxy scrape requests not yet taken by their agents") {
        it.agentContextManager.totalAgentScrapeRequestBacklogSize
      }

    private val DASHBOARD_SESSIONS =
      summedGauge("proxy_dashboard_sessions", "Proxy dashboard pages open") { it.dashboardSessionsOpen }

    // What the relayed agent dashboards' states hold, as the proxy estimates their memory, and the most they may hold
    // together, so a panel can show one against the other; both are 0 with agent screens off.
    private val AGENT_SCREENS_BYTES =
      summedGauge("proxy_agent_screens_bytes", "Proxy relayed agent dashboards' states, in estimated bytes of memory") {
        it.relayRegistry.heldBytes
      }

    private val AGENT_SCREENS_MAX_BYTES =
      summedGauge("proxy_agent_screens_max_bytes", "Proxy limit on relayed agent dashboards' states, in bytes") {
        it.agentScreensMaxBytes
      }

    // The soonest expiry of each TLS collection across the proxies in the JVM, the first one to renew. A collection no
    // proxy was given has no series, so with TLS off there are none.
    private val TLS_CERT_EXPIRY: GaugeWithCallback =
      sampledGauge(
        "proxy_tls_cert_expiry_timestamp_seconds",
        "Proxy TLS certificate expiry: the earliest NotAfter in each collection, in Unix seconds",
        "material",
      ) {
        SHARED.instances()
          .flatMap { it.tlsExpiries.entries }
          .groupBy({ it.key }, { it.value })
          .forEach { (material, expiries) -> report(material) { expiries.min() } }
      }

    // The paths each auth identity's agents serve together, which maxPathsPerIdentity limits, and its connected agents,
    // which maxAgentsPerIdentity limits with the transport filter disabled, each added up across the proxies in the
    // JVM. An identity with none has no series.
    private val IDENTITY_PATHS: GaugeWithCallback =
      sampledGauge("proxy_identity_paths", "Proxy paths the agents of each auth identity serve together", "identity") {
        reportSummed(SHARED.instances().map { it.pathManager.pathCountSnapshot().byIdentity }, ::identityLabel)
      }

    private val IDENTITY_AGENTS: GaugeWithCallback =
      sampledGauge("proxy_identity_agents", "Proxy connected agents of each auth identity", "identity") {
        reportSummed(SHARED.instances().map { it.agentContextManager.agentCountsByIdentity() }, ::identityLabel)
      }

    // What the paths of each auth identity hold, as their budget counts it, added up across the proxies in the JVM, and
    // each budget: the whole, added up, and one identity's, the largest of the proxies'.
    private val IDENTITY_PATH_BYTES: GaugeWithCallback =
      sampledGauge(
        "proxy_identity_path_bytes",
        "Proxy paths of each auth identity's agents, in estimated bytes of memory",
        "identity",
      ) {
        reportSummed(SHARED.instances().map { it.pathManager.pathBytes.snapshot() }, ::identityLabel)
      }

    private val PATH_MAX_BYTES =
      summedGauge("proxy_path_max_bytes", "Proxy limit on what every path holds, in bytes") {
        it.pathManager.pathBytes.maxTotal
      }

    private val IDENTITY_PATH_MAX_BYTES: GaugeWithCallback =
      sampledGauge("proxy_identity_path_max_bytes", "Proxy limit on what one auth identity's paths hold, in bytes") {
        report { SHARED.instances().maxOfOrNull { it.pathManager.pathBytes.maxPerIdentity.toDouble() } ?: 0.0 }
      }

    // The paths of the agent that serves the most, which maxPathsPerAgent limits: the most of any of the JVM's proxies.
    private val AGENT_PATHS_MAX: GaugeWithCallback =
      sampledGauge("proxy_agent_paths_max", "Proxy paths served by the agent that serves the most") {
        report { SHARED.instances().maxOfOrNull { it.pathManager.pathCountSnapshot().mostByAgent.toDouble() } ?: 0.0 }
      }

    // Each limit as the proxy enforces it (see LIMITS), every one always reported, so a panel or an alert can set a
    // count against it; the largest of the JVM's proxies'.
    private val LIMIT: GaugeWithCallback =
      sampledGauge(
        "proxy_limit",
        "Proxy limit on what agents hold, by its proxy.internal setting: 0 is none",
        "setting",
      ) {
        val proxies = SHARED.instances()
        LIMITS.forEach { (setting, limit) -> report(setting) { proxies.maxOfOrNull { limit(it).toDouble() } ?: 0.0 } }
      }

    // A consolidated path with one agent has lost its redundancy, or never had it, as a consolidated agent's own
    // metrics path, since consolidated covers every path an agent registers. An exclusive path has no series.
    private val CONSOLIDATED_PATH_AGENTS: GaugeWithCallback =
      sampledGauge("proxy_consolidated_path_agents", "Proxy agents serving each consolidated path", "path") {
        reportSummed(SHARED.instances().map { it.pathManager.consolidatedPathAgents() }) { it }
      }

    // The relayed agent dashboards whose copy shows only part of the agent's state, by RelayCopy.Partial, every value
    // always reported, so each is 0 with agent screens off, as proxy_agent_screens_bytes is.
    private val AGENT_SCREENS_PARTIAL: GaugeWithCallback =
      sampledGauge("proxy_agent_screens_partial", "Proxy relayed agent dashboards held in part, by why", "reason") {
        val counts = SHARED.instances().map { it.relayRegistry.partialCopies }
        RelayCopy.Partial.entries.forEach { reason ->
          report(reason.metricLabel) { counts.sumOf { it[reason] ?: 0 }.toDouble() }
        }
      }

    // [identity] as the identity label gives it.
    private fun identityLabel(identity: String) = identity.ifEmpty { NO_IDENTITY }

    // Reports [counts], one map from each proxy, with the counts that share a [label] added up: an identity an operator
    // named none shares one with no identity, and a gauge with two samples of one label fails the whole scrape.
    private fun SampledGauge.reportSummed(
      counts: List<Map<String, Number>>,
      label: (String) -> String,
    ) = counts
      .flatMap { it.entries }
      .groupBy({ label(it.key) }, { it.value })
      .forEach { (shown, values) -> report(shown) { values.sumOf { it.toDouble() } } }

    // A size every proxy keeps, added up across the proxies in the JVM.
    private fun summedGauge(
      name: String,
      help: String,
      size: (Proxy) -> Number,
    ): GaugeWithCallback = sampledGauge(name, help) { report { SHARED.instances().sumOf { size(it).toDouble() } } }

    // The proxies in one JVM, normally just one, share these: the counters add up across them, and so do the
    // sampled gauges, but for the TLS certificate expiry, the soonest of theirs, and the busiest agent's paths and the
    // limits, the most of theirs.
    private val SHARED: SharedCollectors<Proxy> =
      SharedCollectors(
        sentinelName = START_TIME_NAME,
        collectors =
          [
            SCRAPE_REQUEST_COUNT,
            CONNECT_COUNT,
            AGENT_EVICTION_COUNT,
            HEARTBEAT_COUNT,
            SCRAPE_REQUEST_LATENCY,
            SCRAPE_RESPONSE_BYTES,
            CHUNK_VALIDATION_FAILURES,
            CHUNKED_TRANSFERS_ABANDONED,
            AGENT_DISPLACEMENT_COUNT,
            AGENT_DISCONNECT_COUNT,
            AGENT_AUTH_FAILURE_COUNT,
            AGENT_CONNECT_REFUSAL_COUNT,
            PATH_REJECTION_COUNT,
            BINDING_MISMATCH_COUNT,
            LATE_SCRAPE_RESULT_COUNT,
            SCRAPE_QUEUE_WAIT,
            AGENT_CONNECTION_DURATION,
            DASHBOARD_LOGIN_COUNT,
            DASHBOARD_REFUSAL_COUNT,
            TLS_HANDSHAKE_FAILURE_COUNT,
            AGENT_SCREENS_REFUSAL_COUNT,
            START_TIME,
            BUILD_INFO,
            AGENT_MAP_SIZE,
            CHUNK_CONTEXT_MAP_SIZE,
            PATH_MAP_SIZE,
            SCRAPE_MAP_SIZE,
            CUMULATIVE_AGENT_BACKLOG_SIZE,
            DASHBOARD_SESSIONS,
            AGENT_SCREENS_BYTES,
            AGENT_SCREENS_MAX_BYTES,
            TLS_CERT_EXPIRY,
            IDENTITY_PATHS,
            IDENTITY_PATH_BYTES,
            PATH_MAX_BYTES,
            IDENTITY_PATH_MAX_BYTES,
            IDENTITY_AGENTS,
            AGENT_PATHS_MAX,
            LIMIT,
            CONSOLIDATED_PATH_AGENTS,
            AGENT_SCREENS_PARTIAL,
          ],
      )
  }
}

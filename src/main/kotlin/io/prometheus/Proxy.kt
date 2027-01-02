package io.prometheus

import io.prometheus.common.MetricBuilders.metricLabel
import com.codahale.metrics.health.HealthCheck
import com.google.common.collect.EvictingQueue
import com.google.common.util.concurrent.Service
import com.pambrose.common.dsl.GuavaDsl.toStringElements
import com.pambrose.common.dsl.MetricsDsl.healthCheck
import com.pambrose.common.service.GenericService
import com.pambrose.common.servlet.LambdaServlet
import com.pambrose.common.time.format
import com.pambrose.common.util.MetricsUtils.newMapHealthCheck
import com.pambrose.common.util.Version
import com.pambrose.common.util.getBanner
import com.pambrose.common.util.randomId
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.common.BaseOptions.Companion.DEBUG
import io.prometheus.common.BaseOptions.Companion.failOnInvalidConfig
import io.prometheus.common.ConfigVals
import io.prometheus.common.ConfigWrappers.newZipkinConfig
import io.prometheus.common.KeyedThrottles
import io.prometheus.common.Messages.BLANK_AGENT_ID_MSG
import io.prometheus.common.Utils.getVersionDesc
import io.prometheus.common.Utils.toJsonElement
import io.prometheus.common.AgentValues.isValidLabelName
import io.prometheus.common.AgentValues.labelsProblem
import io.prometheus.common.runEachOrThrow
import io.prometheus.common.scrapeTracingHolder
import io.prometheus.common.startOrRelease
import io.prometheus.common.stopUnlessFailed
import io.prometheus.proxy.ActivityLog
import io.prometheus.proxy.AgentAuthManager
import io.prometheus.proxy.AgentContext
import io.prometheus.proxy.AgentContextCleanupService
import io.prometheus.proxy.AgentContextManager
import io.prometheus.proxy.PathHistory
import io.prometheus.proxy.ProxyEvent
import io.prometheus.proxy.ProxyEventBus
import io.prometheus.proxy.ProxyFailure
import io.prometheus.proxy.ProxyGrpcService
import io.prometheus.proxy.ProxyHttpService
import io.prometheus.proxy.ProxyMetrics
import io.prometheus.proxy.SdTarget
import io.prometheus.proxy.ProxyOptions
import io.prometheus.proxy.ProxyPathManager
import io.prometheus.proxy.relay.AgentRelayRegistry
import io.prometheus.proxy.RemovalReason
import io.prometheus.proxy.ResultBytes
import io.prometheus.proxy.ScrapeRecord
import io.prometheus.proxy.ScrapeRequestManager
import io.prometheus.proxy.dashboard.ProxyDashboardService
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit.SECONDS

/**
 * Prometheus Proxy that enables metrics scraping across firewalls.
 *
 * The Proxy is the component that runs outside the firewall alongside Prometheus server.
 * It accepts scrape requests from Prometheus, routes them to appropriate Agents behind firewalls,
 * and returns the collected metrics back to Prometheus. This enables the standard Prometheus
 * pull model to work across network boundaries that would normally block direct access.
 *
 * ## Architecture
 *
 * The Proxy serves as a bridge between Prometheus and Agents, handling:
 * - **HTTP Service**: Serves metrics endpoints that Prometheus can scrape
 * - **gRPC Service**: Manages connections from multiple agents
 * - **Request Routing**: Routes scrape requests to appropriate agents based on path mappings
 * - **Service Discovery**: Provides Prometheus service discovery endpoints
 * - **Agent Management**: Tracks agent connections and handles disconnections
 * - **Health Monitoring**: Provides comprehensive health checks and metrics
 *
 * ## Configuration
 *
 * Proxies are configured via HOCON configuration files that specify:
 * - HTTP port for Prometheus scrape requests
 * - gRPC port for agent connections
 * - Admin endpoints for monitoring and debugging
 * - TLS settings for secure communication
 * - Service discovery configuration
 * - Agent cleanup and timeout settings
 *
 * ## Usage Examples
 *
 * ### Basic Usage
 * ```kotlin
 * val proxy = Proxy(ProxyOptions(args))
 * proxy.startSync()
 * ```
 *
 * ### With Custom Initialization
 * ```kotlin
 * val proxy = Proxy(options) {
 *     // Custom initialization logic
 *     logger.info { "Proxy initialized with custom settings" }
 * }
 * proxy.startSync()
 * ```
 *
 * ### In-Process for Testing
 * ```kotlin
 * val proxy = Proxy(options, inProcessServerName = "test-server")
 * // Agents can connect using the same in-process server name
 * ```
 *
 * ## Request Flow
 *
 * 1. **Prometheus Request**: Prometheus sends scrape request to proxy HTTP endpoint
 * 2. **Path Resolution**: Proxy determines which agent(s) can handle the requested path
 * 3. **Agent Communication**: Proxy forwards request to appropriate agent(s) via gRPC
 * 4. **Metric Collection**: Agent scrapes actual endpoint and returns metrics
 * 5. **Response Aggregation**: Proxy aggregates responses from multiple agents if needed
 * 6. **Prometheus Response**: Proxy returns collected metrics to Prometheus
 *
 * ## Service Discovery
 *
 * The Proxy can provide Prometheus-compatible service discovery by exposing an endpoint
 * that returns JSON describing all available scrape targets. This allows Prometheus to
 * automatically discover new metrics endpoints as agents register them.
 *
 * ## High Availability
 *
 * Multiple Proxy instances can run simultaneously for high availability. Each proxy is fully
 * independent — there is no shared state, clustering, or peer awareness between them:
 * - Each proxy can handle the full set of agents
 * - An agent configured with an ordered endpoint list (`agent.proxy.endpoints`, or a comma-separated
 *   `--proxy` / `PROXY_HOSTNAME`) connects to the first endpoint that answers and moves to the next on
 *   a failed connect or a rejected registration, returning to the head of the list once a working
 *   connection drops
 * - An agent holds **one** connection at a time and registers its paths only on that proxy, so a
 *   standby proxy serves nothing until an agent fails over to it
 * - Prometheus should scrape every proxy with identical `static_config` target lists. Do not use
 *   `http_sd_config` for an HA pair: a standby returns an empty target list, which Prometheus treats
 *   as target deletion rather than as a failed scrape
 *
 * @param options Configuration options for the proxy, typically loaded from command line or config files
 * @param proxyPort Port for the HTTP service that Prometheus scrapes. Defaults to value in options.
 * @param inProcessServerName Optional in-process server name for testing scenarios. When specified,
 *                           the proxy will create an in-process gRPC server instead of a network server.
 * @param testMode Whether to run in test mode. Test mode may disable certain features or use
 *                 different defaults suitable for testing environments.
 * @param initBlock Optional initialization block executed after construction but before startup.
 *                  Useful for custom configuration or testing setup.
 *
 * @since 1.0.0
 * @see ProxyOptions for configuration details
 * @see Agent for the corresponding agent component
 */
@Version(
  version = BuildConfig.APP_VERSION,
  releaseDate = BuildConfig.APP_RELEASE_DATE,
  buildTime = BuildConfig.BUILD_TIME,
)
class Proxy(
  val options: ProxyOptions,
  proxyPort: Int = options.proxyPort,
  inProcessServerName: String = "",
  testMode: Boolean = false,
  initBlock: (Proxy.() -> Unit)? = null,
) : GenericService<ConfigVals>(
  configVals = options.configVals,
  adminConfig = options.adminConfig,
  metricsConfig = options.metricsConfig,
  zipkinConfig = newZipkinConfig(options.configVals.proxy.internal.zipkin),
  versionBlock = { getVersionDesc(true) },
  isTestMode = testMode,
) {
  private val httpService = ProxyHttpService(this, proxyPort, isTestMode)

  // The port Prometheus scrapes, for the dashboard's proxy URLs.
  internal val scrapePort: Int get() = httpService.httpPort

  /**
   * Fan-out bus for topology changes. Declared before the managers, which publish to it, and the dashboard, which
   * reads it.
   * Always present, even with the dashboard disabled: emitting into a bus with no subscribers is a no-op.
   */
  internal val eventBus = ProxyEventBus()

  /** The agents' dashboards the proxy relays to its screens page; see [AgentRelayRegistry]. */
  internal val relayRegistry = AgentRelayRegistry.of(proxyConfigVals)

  // Null unless proxy.dashboard.enabled. Off by default, matching the admin and metrics posture: the dashboard shows
  // agent names, hostnames, target URLs and recent activity in one place, on a port with no auth unless
  // proxy.dashboard.password is set.
  private val dashboardService =
    if (options.dashboardEnabled)
      ProxyDashboardService(
        proxy = this,
        dashboardHost = options.dashboardHost,
        dashboardPort = options.dashboardPort,
        dashboardPath = options.dashboardPath,
        login = options.dashboardLogin,
      )
    else
      null

  /** How many browsers have the dashboard open; 0 with the dashboard off. Sampled by `proxy_dashboard_sessions`. */
  internal val dashboardSessionsOpen: Int get() = dashboardService?.sessionsOpen ?: 0

  /**
   * The most the relayed agent dashboards' states may hold together, in bytes, as
   * `proxy.dashboard.agentScreensMaxMBytes` sets it; 0 with agent screens off. Sampled by
   * `proxy_agent_screens_max_bytes`, beside `proxy_agent_screens_bytes`, which samples what they hold
   * ([AgentRelayRegistry.heldBytes]).
   */
  internal val agentScreensMaxBytes: Long
    get() = if (options.dashboardAgentScreens) relayRegistry.maxTotalBytes else 0L

  private val recentReqs: EvictingQueue<String> = EvictingQueue.create(proxyConfigVals.admin.recentRequestsQueueSize)

  // The dashboard's activity feed: agents and paths coming, going, and refused. Null unless the dashboard is on, since
  // nothing else reads it, so with the dashboard off nothing records. Declared before grpcService, whose auth
  // interceptor records bad tokens, and agentContextManager, which records refused connects.
  internal val activityLog: ActivityLog? =
    if (options.dashboardEnabled) ActivityLog(proxyConfigVals.dashboard.activityLogSize) else null

  // Structured counterpart to recentReqs, for the operational dashboard: each completed scrape, kept per path, so the
  // path table can show each path's recent history and keep a path whose agent has gone for a set time, and each
  // agent's panel its latest scrapes across the paths, with the paths that left the path map, which pathManager records
  // into it. Kept per path rather than in one queue every path shared, which on a busy proxy held only seconds of
  // history. Null unless the dashboard is on, as activityLog is, so with the dashboard off nothing is kept that nothing
  // would read.
  internal val pathHistory: PathHistory? =
    if (options.dashboardEnabled)
      PathHistory(
        historySize = proxyConfigVals.dashboard.pathHistorySize,
        departedRetention = proxyConfigVals.dashboard.departedPathRetentionSecs.seconds,
        livePathCount = { pathManager.pathMapSize },
      )
    else
      null

  // Which of the scrape port's WARNs may be logged now, a throttle for each kind (ScrapeWarning): any client of the
  // port names the path, and can scrape it in a loop, so the rest go to DEBUG (December 4 audit, #12; December 16
  // review, #9). The scrape counter counts every scrape.
  internal val scrapeWarnings = KeyedThrottles(ScrapeWarning::class)

  // Declared before grpcService: createGrpcServer() reads isEnabled to decide whether to install the auth
  // interceptor. Eager construction fail-fasts on invalid proxy.auth config at startup.
  internal val agentAuthManager = AgentAuthManager(this)

  private val grpcService =
    if (inProcessServerName.isEmpty())
      ProxyGrpcService(proxy = this, port = options.proxyAgentPort)
    else
      ProxyGrpcService(proxy = this, inProcessName = inProcessServerName)

  // How agents reach the proxy, plaintext or TLS, for the dashboard's Settings view.
  internal val tlsDescription: String get() = grpcService.tlsDescription

  // When each TLS collection the proxy uses first expires, by material, for proxy_tls_cert_expiry_timestamp_seconds.
  internal val tlsExpiries: Map<String, Double> get() = grpcService.tlsExpiries

  // How long an idle scrape connection stays open, its -1 resolved to the default, for the dashboard's Settings view.
  internal val scrapeIdleTimeout: Duration get() = httpService.idleTimeout

  // Whether the stale-agent cleanup runs: as configured, or forced on by a disabled transport filter (see
  // agentCleanupService), for the dashboard's Settings view.
  internal val isStaleAgentCheckRunning: Boolean get() = agentCleanupService != null

  // Null unless the stale-agent cleanup runs: when explicitly enabled, or forced on when the transport filter is
  // disabled (there's then no per-connection disconnect detection, so it's the only cleanup mechanism). Built here,
  // not on first use in startUp(), so init can register it before initServletService builds the ServiceManager.
  private val agentCleanupService =
    if (proxyConfigVals.internal.staleAgentCheckEnabled || options.transportFilterDisabled)
      AgentContextCleanupService(this, proxyConfigVals.internal)
    else
      null

  private val metricsHolder = lazy { ProxyMetrics(this) }
  internal val metrics by metricsHolder

  // Null with Zipkin off; built on the first gRPC call, or the first scrape (see scrapeTracingHolder).
  private val tracingHolder = scrapeTracingHolder(proxyConfigVals.internal.zipkin.sampleRate)
  internal val tracing by tracingHolder

  internal val pathManager by lazy { ProxyPathManager(this, isTestMode) }
  internal val agentContextManager = AgentContextManager(isTestMode, eventBus, activityLog = activityLog)
  internal val scrapeRequestManager =
    ScrapeRequestManager(
      maxInFlightPerIdentity =
        ScrapeRequestManager.perIdentityLimit(
          setting = proxyConfigVals.internal.maxInFlightScrapeRequestsPerIdentity,
          maxInFlight = proxyConfigVals.internal.maxInFlightScrapeRequests,
          identityCount = agentAuthManager.identityCount,
        ),
      resultBytes =
        ResultBytes.of(
          totalMBytes = proxyConfigVals.internal.maxInFlightResultMBytes,
          identityMBytes = proxyConfigVals.internal.maxInFlightResultMBytesPerIdentity,
          identityCount = agentAuthManager.identityCount,
          maxHeap = Runtime.getRuntime().maxMemory(),
        ),
    )

  // Per-Proxy-instance id (mirrors Agent.launchId). Intentionally used to label only proxy_start_time_seconds and
  // proxy_build_info, which is enough to detect a restart on a Prometheus target; the counters/histograms are left
  // unlabeled since PromQL rate()/increase() already tolerate counter resets across restarts.
  internal val launchId = randomId(15)

  // internal: the generated ConfigVals type is not part of the documented public API (finding 26).
  internal val proxyConfigVals: ConfigVals.Proxy2 get() = configVals.proxy

  /**
   * Whether the proxy is starting or running: it hasn't begun to stop, and its startup hasn't failed. An agent's
   * scrape-request stream lasts while this holds.
   *
   * Not [isRunning], which is false for the whole of [startUp]. That starts the gRPC server first, then the HTTP
   * service, the dashboard, and the cleanup service, so an agent that connected before they were up had its stream
   * end at once, as if the proxy were stopping, and reconnected a pause later, as a second agent context. No scrape
   * request reaches a stream before the proxy is running, since the scrape route refuses them until then.
   */
  internal val isStartingOrRunning: Boolean
    get() = state().let { it == Service.State.STARTING || it == Service.State.RUNNING }

  // Limits on what one agent connection, and the agents of one auth identity, may register; 0 means unlimited. See
  // ProxyPathManager.addPath.
  internal val maxPathsPerAgent: Int get() = proxyConfigVals.internal.maxPathsPerAgent
  internal val maxPathsPerIdentity: Int get() = proxyConfigVals.internal.maxPathsPerIdentity
  internal val maxPathLength: Int get() = proxyConfigVals.internal.maxPathLength
  internal val maxLabelsSizeBytes: Int get() = proxyConfigVals.internal.maxLabelsSizeBytes
  internal val maxLabelsPerPath: Int get() = proxyConfigVals.internal.maxLabelsPerPath

  // How many agents may serve one consolidated path, each of which a scrape of it goes to; 0 means unlimited. See
  // ProxyPathManager.addPath.
  internal val maxAgentsPerPath: Int get() = proxyConfigVals.internal.maxAgentsPerPath

  // How many seconds a path stays free before an agent waiting on it, of another identity or mode than the one that
  // left it, is told so; 0 for at once. See FreedPaths.
  internal val freedPathNoticeDelaySecs: Int get() = proxyConfigVals.internal.freedPathNoticeDelaySecs

  // The path budgets, in MiB of estimated memory, 0 to derive each from the heap. See PathBytes.budgets.
  internal val maxPathMBytes: Int get() = proxyConfigVals.internal.maxPathMBytes
  internal val maxPathMBytesPerIdentity: Int get() = proxyConfigVals.internal.maxPathMBytesPerIdentity

  // How much of what an agent reports about itself the proxy keeps; 0 means all. See ProxyServiceImpl.registerAgent.
  internal val maxAgentFieldLength: Int get() = proxyConfigVals.internal.maxAgentFieldLength
  internal val maxAgentProxyEndpoints: Int get() = proxyConfigVals.internal.maxAgentProxyEndpoints

  // How much of a path's target URL the proxy keeps; 0 means all. See ProxyPathManager.addPath.
  internal val maxTargetUrlLength: Int get() = proxyConfigVals.internal.maxTargetUrlLength

  // How many agents may be connected as one auth identity with the transport filter disabled; 0 means no limit. See
  // ProxyServiceImpl.connectAgentWithTransportFilterDisabled.
  internal val maxAgentsPerIdentity: Int get() = proxyConfigVals.internal.maxAgentsPerIdentity

  // How long the proxy keeps an agent it hears nothing from. See AgentContextCleanupService, which evicts it, and
  // AgentConnection.
  internal val maxAgentInactivity: Duration get() = proxyConfigVals.internal.maxAgentInactivitySecs.seconds

  // How long a stream between the proxy and an agent goes without a message before a keepalive, both ways, as the proxy
  // tells the agent at registration; zero for none. An agent's streams carry nothing between scrapes, its connection
  // ends when any of them closes, and a reverse proxy in front of the proxy closes a quiet stream: nginx after its
  // grpc_read_timeout or client_body_timeout (60s by default), Envoy after its stream_idle_timeout (5m).
  internal val streamKeepalive: Duration get() = proxyConfigVals.internal.streamKeepAliveSecs.seconds

  // Whether agent-supplied job and instance labels are kept out of service discovery; see isReservedSdLabelKey.
  internal val reserveJobAndInstanceLabels: Boolean
    get() = proxyConfigVals.service.discovery.reserveJobAndInstanceLabels

  // Service discovery's response as last built; see serviceDiscoveryText. Both are declared above the init block, as
  // whatever a request reads must be: an initBlock that starts the proxy, as the harness's do, serves requests before
  // a property declared below the block is set, and service discovery's lock was null to them.
  @Volatile
  private var sdResponse: SdResponse? = null

  // Held while building a response, so concurrent requests after a change build it once, the others suspended, not
  // holding a thread, until it's built.
  private val sdBuilding = Mutex()

  init {
    fun toPlainText() =
      """
        Prometheus Proxy Info [${getVersionDesc(false)}]

        Uptime:     ${upTime.format(true)}
        Proxy port: ${httpService.httpPort}

        Admin Service:
        ${if (isAdminEnabled) servletService.toString() else "Disabled"}

        Metrics Service:
        ${if (isMetricsEnabled) metricsService.toString() else "Disabled"}

      """.trimIndent()

    // Must precede initServletService: the ServiceManager snapshots this list there, so a service
    // registered afterwards is invisible to it and to the all_services_healthy check.
    addServices(grpcService, httpService)
    dashboardService?.also { addServices(it) }
    agentCleanupService?.also { addServices(it) }

    initServletService {
      if (options.debugEnabled) {
        logger.info { "Adding /$DEBUG endpoint" }
        addServlet(
          DEBUG,
          LambdaServlet {
            val recentReqsText =
              synchronized(recentReqs) {
                if (recentReqs.isNotEmpty())
                  "\n${recentReqs.size} most recent requests:\n" + recentReqs.reversed().joinToString("\n")
                else
                  ""
              }
            [
              toPlainText(),
              pathManager.toPlainText(),
              recentReqsText,
            ].joinToString("\n")
          },
        )
      } else {
        logger.info { "Debug servlet disabled" }
      }
    }

    initBlock?.invoke(this)
  }

  // Guava calls shutDown() only after startUp() succeeds: when startUp() throws -- a port already in use -- the proxy
  // goes straight to FAILED, so each part of the startup that fails releases what came before it, with shutDown()'s own
  // steps, in its order, so the two can't drift apart. super.startUp() stops the admin, metrics, and Zipkin services it
  // had started when it fails itself (common-utils 5.0.0); once it has returned, super.shutDown() stops them and
  // removes its JVM shutdown hook. Left running, the admin server's threads kept a standalone proxy's JVM alive after
  // main() threw. A sub-service that never started terminates at once, and one that failed to start isn't stopped.
  override fun startUp() {
    startOrRelease(teardownSteps) {
      // Built here, so a registry that rejects them fails startup visibly rather than the first request that counts.
      if (isMetricsEnabled) {
        val _ = metrics
      }
      super.startUp()
    }

    startOrRelease(teardownSteps + { super.shutDown() }) {
      grpcService.startSync()
      httpService.startSync()
      dashboardService?.startSync()

      // When transportFilterDisabled is true, there is no ProxyServerTransportFilter to detect
      // agent disconnects. The stale agent cleanup service is the only mechanism to clean up
      // leaked AgentContexts (e.g., agents that called connectAgentWithTransportFilterDisabled
      // but crashed before opening a readRequestsFromProxy stream). Force-enable it.
      if (agentCleanupService != null) {
        if (!proxyConfigVals.internal.staleAgentCheckEnabled)
          logger.warn { "Forcing agent eviction thread on: transportFilterDisabled requires stale agent cleanup" }
        agentCleanupService.startSync()
      } else {
        logger.info { "Agent eviction thread not started" }
      }
    }
  }

  // What the proxy releases, in this order, as it stops and when its startup fails. A startup that failed once an agent
  // had connected stopped the gRPC server without invalidating the agent's context, so the agent's stream held up the
  // server's stop for its whole grace period, and left open the tracing a gRPC call had built (November 26 review, #5).
  // A sub-service that FAILED, at startup or since, isn't stopped: it has stopped as far as it can, the ServiceManager
  // has logged why, and its stopSync() would throw. A getter, as Agent.releaseSteps is, for the same reasons: an
  // initBlock that starts the proxy runs before a property declared down here is set, and Dokka 2.3.0 can't translate a
  // public class's property initialized with a collection literal.
  private val teardownSteps: List<() -> Unit>
    get() =
      [
        // Fail in-flight scrape requests BEFORE invalidating agent contexts so that
        // HTTP handlers waiting on awaitCompleted() receive the informative "Proxy is shutting down"
        // (proxy_stopped) rather than the "Agent disconnected" (agent_disconnected) the agent context drain gives.
        { scrapeRequestManager.failAllInFlightScrapeRequests("Proxy is shutting down", ProxyFailure.PROXY_STOPPED) },
        // Before the gRPC server's stop, which waits its grace period for the agents' streams, which end once their
        // contexts are invalid.
        { agentContextManager.invalidateAllAgentContexts() },
        { grpcService.stopUnlessFailed() },
        { dashboardService?.stopUnlessFailed() },
        { httpService.stopUnlessFailed() },
        { agentCleanupService?.stopUnlessFailed() },
        // After the services that trace, and before super.shutDown() stops the reporter, which sends what's still
        // queued.
        { if (tracingHolder.isInitialized()) tracing?.close() },
        { closeMetrics() },
      ]

  // Every step runs even when an earlier one fails, so a sub-service that fails to stop, or doesn't in time, can't
  // leave the others running, the proxy in the metrics every proxy in the JVM shares, or the admin and metrics servers
  // and the JVM shutdown hook that super.shutDown() stops and removes. The first failure is rethrown with the rest
  // attached as suppressed exceptions.
  override fun shutDown() = (teardownSteps + { super.shutDown() }).runEachOrThrow()

  // Removes this proxy from the proxy metrics every proxy in the JVM shares, if it built them.
  private fun closeMetrics() {
    if (metricsHolder.isInitialized())
      metrics.close()
  }

  override fun run() {
    runBlocking {
      while (isRunning) {
        delay(RUN_LOOP_PAUSE)
        pathManager.tellOfFreedPaths()
      }
    }
  }

  override fun registerHealthChecks() {
    super.registerHealthChecks()
    healthCheckRegistry
      .apply {
        register("grpc_service", grpcService.healthCheck)
        dashboardService?.also { register("dashboard_service", it.healthCheck) }
        register(
          "chunking_map_check",
          newMapHealthCheck(
            agentContextManager.chunkedContextMapView,
            options.chunkContextMapUnhealthySize,
          ),
        )
        register(
          "scrape_response_map_check",
          newMapHealthCheck(
            scrapeRequestManager.scrapeRequestMapView,
            options.scrapeRequestMapUnhealthySize,
          ),
        )
        register(
          "agent_scrape_request_backlog",
          healthCheck {
            agentContextManager.agentContextEntries
              .filter {
                it.value.scrapeRequestBacklogSize >= proxyConfigVals.internal.scrapeRequestBacklogUnhealthySize
              }
              .map {
                "${it.value} ${it.value.scrapeRequestBacklogSize}"
              }
              .let { vals ->
                if (vals.isEmpty()) {
                  HealthCheck.Result.healthy()
                } else {
                  val s = vals.joinToString(", ")
                  HealthCheck.Result.unhealthy("Large agent scrape request backlog: $s")
                }
              }
          },
        )
      }
  }

  /**
   * Removes an agent context when an agent disconnects or is evicted.
   *
   * This method is called when an agent disconnects from the proxy, either gracefully
   * or due to network issues, and when the cleanup service evicts an inactive agent. It performs
   * cleanup by removing the agent from both the path manager (so requests are no longer routed to it)
   * and the context manager (to free up resources).
   *
   * @param agentId Unique identifier of the agent that disconnected. Must not be blank.
   * @param reason Why the agent was removed, which the logs, its failed scrapes, and the activity feed report
   * @return The removed AgentContext, or null if the agent was not found
   * @throws IllegalArgumentException if agentId is blank
   */
  internal fun removeAgentContext(
    agentId: String,
    reason: RemovalReason,
  ): AgentContext? {
    require(agentId.isNotBlank()) { BLANK_AGENT_ID_MSG }

    // Drop the context first: removeFromContextManager invalidates it, and registerPath re-checks
    // validity inside the pathMap lock. Invalidating before the sweep below means a registration
    // racing this teardown is either rejected by that check (it arrives after invalidation) or
    // undone by the sweep (it arrived before). Sweeping first leaves a window where a registration
    // blocked on the pathMap monitor is released after the sweep but before invalidation, stranding
    // a path pointing at a dead context that nothing later removes (finding 7).
    val agentContext = agentContextManager.removeFromContextManager(agentId, reason)
    releaseRemovedAgent(agentId, agentContext, reason)
    return agentContext
  }

  /**
   * Removes [agentContext] as [removeAgentContext] does, but only while it is still the context registered under its
   * agentId, and returns whether it was.
   *
   * With the transport filter disabled, the agent's scrape-request stream removes the context it streamed as it ends.
   * It removed by the agentId the caller named, so a stream that found no context under it could remove one added
   * there afterward, which another identity had connected with (November #14). When another caller, such as the
   * cleanup service, removed this context first, that caller swept its paths, transfers, and scrapes.
   */
  internal fun removeAgentContextIfCurrent(
    agentContext: AgentContext,
    reason: RemovalReason,
  ): Boolean =
    agentContextManager.removeFromContextManagerIfCurrent(agentContext, reason).also { removed ->
      if (removed)
        releaseRemovedAgent(agentContext.agentId, agentContext, reason)
    }

  // The rest of a removal, once the context is out of the context manager and invalidated: sweep the agent's paths,
  // report it gone, and reclaim its chunked transfers and fail its scrapes. [agentContext] is null when no context was
  // registered under [agentId]; the sweeps still run, as they always have.
  private fun releaseRemovedAgent(
    agentId: String,
    agentContext: AgentContext?,
    reason: RemovalReason,
  ) {
    val servedPaths = pathManager.removeFromPathManager(agentId, reason)
    relayRegistry.removed(agentId)
    // Emitted here rather than inside removeFromContextManager so the event's happens-before edge
    // covers BOTH managers. Emitting at removal time let a consumer wake between the two calls and
    // snapshot a path map that still listed the departed agent.
    // A context that was never announced was never shown as connected, so it isn't shown leaving either.
    if (agentContext?.announced == true) {
      eventBus.emit(ProxyEvent.AgentDisconnected(agentId, reason))
      recordDeparture(agentContext, reason, servedPaths)
      metrics {
        agentDisconnectCount.labelValues(reason.metricLabel).inc()
        agentConnectionDuration.labelValues(reason.metricLabel).observe(agentContext.connectedFor.toDouble(SECONDS))
      }
    }
    // Proactively reclaim any in-flight chunked-transfer buffers for this agent rather than waiting for each stream's
    // orphan sweep, and count them as abandoned (November #2). Each transfer has one remover -- this, the stream's
    // sweep, a header, chunk, or summary that finds its scrape gone, or the scrape's HTTP handler -- and each counts
    // the transfer it removes, so every abandoned transfer is counted once. Reclaimed before the requests are failed
    // below, so this reclaim, rather than each failed request's handler, counts them and logs the reclaim.
    agentContextManager.removeChunkedContextsForAgent(agentId)
      .also { reclaimed ->
        if (reclaimed.isNotEmpty()) {
          logger.info {
            "Reclaimed ${reclaimed.size} in-flight chunked context(s) for agentId: $agentId (${reason.logText})"
          }
          metrics { chunkedTransfersAbandoned.inc(reclaimed.size.toDouble()) }
        }
      }
    scrapeRequestManager.failAllScrapeRequests(
      agentId,
      "Agent disconnected: ${reason.logText}",
      ProxyFailure.AGENT_DISCONNECTED,
    )
  }

  // The activity feed's line for an agent that has gone, with the paths it served. The reason says how the feed names
  // the departure, an eviction as a problem, and what caused it.
  private fun recordDeparture(
    agentContext: AgentContext,
    reason: RemovalReason,
    servedPaths: Int,
  ) {
    val log = activityLog ?: return
    val cause = reason.activityCause(proxyConfigVals.internal.maxAgentInactivitySecs)
    val paths = if (servedPaths == 1) "1 path" else "$servedPaths paths"
    log.record(reason.activityKind, agentContext, detail = "$cause; released $paths")
  }

  /**
   * Executes metrics operations if metrics collection is enabled.
   *
   * This method provides a safe way to perform metrics operations that will only
   * execute if metrics collection is enabled in the proxy configuration.
   *
   * @param args Lambda function containing metrics operations to execute
   */
  internal fun metrics(args: ProxyMetrics.() -> Unit) {
    if (isMetricsEnabled)
      args.invoke(metrics)
  }

  /**
   * Logs an activity description for debugging and monitoring.
   *
   * Activities are stored in a rolling queue with timestamps for debugging purposes.
   * The queue automatically evicts old entries when it reaches capacity. This information
   * is available through the debug servlet when enabled.
   *
   * @param desc Description of the activity to log
   */
  internal fun logActivity(desc: String) {
    synchronized(recentReqs) {
      recentReqs.add("${LocalDateTime.now().format(ACTIVITY_TIME_FORMAT)}: $desc")
    }
  }

  /**
   * Records one completed scrape for the dashboard, in its path's history, which the path table and each agent's
   * Recent scrapes read. Cheap and non-blocking; safe from any thread. With the dashboard off, nothing is kept.
   */
  internal fun recordScrape(record: ScrapeRecord) {
    pathHistory?.record(record)
  }

  /**
   * Checks if a request path corresponds to a Blitz verification request.
   *
   * Blitz is a service that verifies website ownership. This method checks if
   * the requested path matches the configured Blitz verification path, which [ProxyOptions.blitzPath] holds without
   * its leading slashes, however it was configured.
   *
   * @param path The request path to check, as a registered path's key: without its leading slashes
   * @return true if this is a Blitz verification request, false otherwise
   */
  internal fun isBlitzRequest(path: String) = proxyConfigVals.internal.blitz.enabled && path == options.blitzPath

  /**
   * Builds a Prometheus-compatible service discovery JSON response.
   *
   * This method generates a JSON array in the format expected by Prometheus HTTP service
   * discovery. Each registered path is represented as a target with associated labels
   * that Prometheus can use for scraping configuration.
   *
   * The generated JSON includes:
   * - **targets**: Array containing the proxy endpoint for each path
   * - **labels**: Metadata about each target including:
   *   - `__metrics_path__`: The path to scrape, after the path prefix of an `sdTargetPrefix` URL
   *   - `__scheme__`: The scheme of an `sdTargetPrefix` URL, when it is one
   *   - `agentName`: Names of agents serving this path
   *   - `hostName`: Hostnames of agents serving this path
   *   - Custom labels from agent path configuration
   *
   * ## Example Output
   * ```json
   * [
   *   {
   *     "targets": ["proxy.example.com:8080"],
   *     "labels": {
   *       "__metrics_path__": "/app1_metrics",
   *       "agentName": "agent-01",
   *       "hostName": "internal.host.com",
   *       "environment": "production",
   *       "service": "web"
   *     }
   *   }
   * ]
   * ```
   *
   * @return JsonArray containing service discovery information for all registered paths
   * @see <a href="https://prometheus.io/docs/prometheus/latest/http_sd/">Prometheus HTTP Service Discovery</a>
   */
  internal fun buildServiceDiscoveryJson(): JsonArray {
    // Null only when service discovery is off and the value doesn't parse; parse() then names the problem.
    val target = options.sdTarget ?: SdTarget.parse(options.sdTargetPrefix)
    return buildJsonArray {
      pathManager.allPathContextInfos().forEach { (path, agentContextInfo) ->
        addJsonObject {
          putJsonArray("targets") {
            add(JsonPrimitive(target.address))
          }
          putJsonObject("labels") {
            val pathWithSlash = if (path.startsWith("/")) path else "/$path"
            put("__metrics_path__", JsonPrimitive(target.pathPrefix + pathWithSlash))
            target.scheme?.also { put("__scheme__", JsonPrimitive(it)) }

            // By name, and then by host, not in the order they registered, which an agent changes by reconnecting:
            // Prometheus starts new series for a path whose labels change, though the same agents serve it.
            val agentContexts = agentContextInfo.agentContexts.sortedWith(compareBy({ it.agentName }, { it.hostName }))
            put("agentName", JsonPrimitive(agentContexts.joinToString { it.agentName }))
            put("hostName", JsonPrimitive(agentContexts.joinToString { it.hostName }))

            // The agent's labels, parsed and filtered when the path registered (see pathLabels), which
            // also warned about the ones left out; each request only copies them (November #15). The reserved keys
            // are among those left out, so none of them replaces a label set above.
            agentContextInfo.sdLabels.forEach { (key, value) -> put(key, value) }
          }
        }
      }
    }
  }

  // Service discovery's response as last built, with the path map's version it was built at; see serviceDiscoveryText.
  private class SdResponse(
    val version: Long,
    val text: String,
  )

  /**
   * Service discovery's response, [buildServiceDiscoveryJson] pretty-printed, built again only once the path map, or an
   * agent on it, has changed since the last build, and by one request at a time. Built on every request, as it was,
   * each of the scrape port's unauthenticated requests took about 9 KB a path, close to 1 GB at 100,000 paths
   * (December 4 audit, #4). The version is read before the paths, so a change made during a build has the next request
   * build again.
   */
  internal suspend fun serviceDiscoveryText(): String {
    sdResponse?.takeIf { it.version == pathManager.pathMapVersion }?.also { return it.text }
    return sdBuilding.withLock {
      val version = pathManager.pathMapVersion
      sdResponse?.takeIf { it.version == version }?.text
        ?: SD_FORMAT.encodeToString(buildServiceDiscoveryJson()).also { sdResponse = SdResponse(version, it) }
    }
  }

  override fun toString() =
    toStringElements {
      add("proxyPort", httpService.httpPort)
      add("adminService", if (isAdminEnabled) servletService else "Disabled")
      add("metricsService", if (isMetricsEnabled) metricsService else "Disabled")
    }

  /** A path's labels as the proxy keeps and serves them, worked out once, when the path registers. */
  internal class PathLabels(
    /**
     * The labels that have a value, a string, number, or boolean, which the dashboard shows and its links read, those
     * service discovery leaves out included. The path's entry keeps them in place of the labels as sent.
     */
    val kept: JsonObject,
    /** The labels service discovery serves for the path: [kept] itself when it serves them all. */
    val served: JsonObject,
    /** The keys [isReservedSdLabelKey] kept out, for the registration's warning. */
    val reserved: List<String>,
    /** Why some labels can't be served (see [labelsProblem]), or null when all can. */
    val problem: String?,
    /** How many labels the path registered with, all of them, which `proxy.internal.maxLabelsPerPath` limits. */
    val count: Int,
  )

  /** The kinds of [scrapeWarnings], each with what its key is. */
  internal enum class ScrapeWarning {
    /** A path the port can't serve, which the activity feed records every time, by the line, whose path is cut. */
    PATH,

    /** A request for /, which names no path, in the activity feed as in the log: its key is always the one line. */
    NO_PATH,

    /**
     * An answer left out of a consolidated path's merge: a page, or an OpenMetrics body without its last line, by path
     * and agent, or those in another format than the one served, by the line, whose path is cut.
     */
    LEFT_OUT,

    /** An agent's result with a status the proxy can't serve, by path. */
    STATUS,

    /** An agent's result with a content type that doesn't parse, by path. */
    CONTENT_TYPE,

    /** An agent's result with a body past maxUnzippedContentSizeMBytes, by path. */
    BODY_SIZE,
  }

  companion object {
    private val logger = logger {}

    // Service discovery's response is pretty-printed.
    private val SD_FORMAT = Json { prettyPrint = true }

    // The time of each line logActivity adds to /debug's recent requests. Here, not in the instance, where it was set
    // only after an initBlock that starts the proxy had run, so a scrape the proxy answered meanwhile threw on it.
    private val ACTIVITY_TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    // Idle pause of the proxy's run loop, which just parks the service thread until shutdown (finding 28).
    private val RUN_LOOP_PAUSE = 500.milliseconds

    // Service-discovery label keys computed by the proxy; agent-supplied labels must not overwrite them.
    private val RESERVED_SD_LABEL_KEYS: Set<String> = ["__metrics_path__", "agentName", "hostName"]

    // The labels Prometheus fills from the scrape config unless a target sets them, which an operator can reserve.
    private val JOB_AND_INSTANCE: Set<String> = ["job", "instance"]

    /**
     * Whether an agent-supplied service-discovery label [key] is kept out of the service-discovery response.
     *
     * The proxy's own keys, so an agent can't redirect its scrape or spoof its identity. Every `__`-prefixed key: in
     * HTTP service discovery a target's labels override the scrape config's `__scheme__`, `__scrape_interval__`,
     * `__scrape_timeout__`, and `__param_*`, which would let an agent change how Prometheus scrapes it. And, when
     * [reserveJobAndInstance] is set, `job` and `instance`, which let one identity's targets pass as another's.
     */
    internal fun isReservedSdLabelKey(
      key: String,
      reserveJobAndInstance: Boolean,
    ): Boolean =
      key in RESERVED_SD_LABEL_KEYS || key.startsWith("__") || (reserveJobAndInstance && key in JOB_AND_INSTANCE)

    /**
     * [labels], a path's labels, parsed once, as the path registers: the labels its entry keeps, those with a string,
     * number, or boolean value, and those service discovery serves, the kept labels less the keys
     * [isReservedSdLabelKey] reserves, the names Prometheus can't decode, and the values that aren't strings. One label
     * Prometheus can't decode failed the whole response, so every target behind the proxy stopped updating (October
     * #24). None when [labels] is blank or isn't a JSON object.
     *
     * Service discovery, which re-parsed every path's labels on each request from the unauthenticated scrape port
     * (November #15), the dashboard and its links, and `/debug` all read the result, and the entry keeps nothing else:
     * a parsed label takes about 16 times the bytes it took in the request, and the entry kept the labels as sent
     * beside them, which each dashboard collect parsed again. The served labels are the kept ones, the same object,
     * unless service discovery leaves some out.
     */
    internal fun pathLabels(
      labels: String,
      reserveJobAndInstance: Boolean,
    ): PathLabels {
      if (labels.isBlank())
        return PathLabels(NO_LABELS, NO_LABELS, [], null, 0)
      val parsed = runCatching { labels.toJsonElement() }.getOrNull()
      val all = parsed as? JsonObject ?: return PathLabels(NO_LABELS, NO_LABELS, [], labelsProblem(parsed), 0)
      val kept = if (all.values.all { it.isLabelValue() }) all else JsonObject(all.filterValues { it.isLabelValue() })
      val served =
        kept.filter { (key, value) ->
          !isReservedSdLabelKey(key, reserveJobAndInstance) &&
            isValidLabelName(key) &&
            (value as JsonPrimitive).isString
        }
      return PathLabels(
        kept = kept,
        served = if (served.size == kept.size) kept else JsonObject(served),
        reserved = all.keys.filter { isReservedSdLabelKey(it, reserveJobAndInstance) },
        problem = labelsProblem(all),
        count = all.size,
      )
    }

    // A label's value as the dashboard reads one: a string, number, or boolean.
    private fun JsonElement.isLabelValue() = this is JsonPrimitive && this !is JsonNull

    /** No labels: a path registered with none, or with labels that aren't a JSON object. */
    internal val NO_LABELS = JsonObject(emptyMap())

    /**
     * JVM entry point for the standalone Proxy process.
     *
     * Logs the Proxy ASCII banner and version, parses [args] into a [ProxyOptions], constructs a [Proxy],
     * and immediately calls `startSync()`, which returns once the Proxy runs. The Proxy's service thread isn't a daemon
     * thread, so the JVM keeps running until the Proxy stops (e.g. process signal, fatal error, or explicit shutdown).
     *
     * A config that can't be loaded, or a setting the options or the Proxy reject (a value of the wrong type or
     * out of range, an unresolved `${…}` substitution, a malformed `proxy.auth` entry), logs the reason and exits
     * the process with code 1, with any credentials in a config URL redacted.
     *
     * `prometheus-proxy.jar` starts a proxy as this does, through a launcher that also ends the process with status 1
     * if the proxy fails while it runs. Unlike [Agent.main], the Proxy always loads its built-in reference config when
     * no `--config`/`PROXY_CONFIG` is supplied, so there is no `exitOnMissingConfig` flag to plumb through here.
     *
     * For embedded use inside another JVM (mirroring [Agent.startAsyncAgent]), construct a [Proxy] directly
     * and call `startAsync()` rather than using this method.
     *
     * @param args Raw command-line arguments forwarded to [ProxyOptions] for parsing.
     */
    @JvmStatic
    fun main(args: Array<String>) {
      startStandalone(args) {}
    }

    // What main does, with [beforeStart] run on the proxy once it's built: ProxyLauncher has the proxy end the process
    // if it fails (exitOnFailure), which one an app started mustn't.
    internal fun startStandalone(
      args: Array<String>,
      beforeStart: Proxy.() -> Unit,
    ) {
      // Check for version and usage flags and exit before the banner is logged
      ProxyOptions(args, parseOnly = true)
      logger.apply {
        info { getBanner("banners/proxy.txt", logger) }
        info { getVersionDesc(false) }
      }
      // A setting the options or the Proxy reject ends startup as a config that can't be loaded does: a redacted log
      // line and exit code 1, where it escaped main() as an uncaught exception whose stack trace began with the config
      // URL, credentials and all (November #8).
      failOnInvalidConfig(embedded = false) { Proxy(options = ProxyOptions(args)) }.apply(beforeStart).startSync()
    }
  }
}

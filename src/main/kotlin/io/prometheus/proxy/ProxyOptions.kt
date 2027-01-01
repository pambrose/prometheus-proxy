@file:Suppress("UndocumentedPublicFunction")

package io.prometheus.proxy

import com.beust.jcommander.Parameter
import com.pambrose.common.service.AdminConfig
import com.pambrose.common.service.MetricsConfig
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.Proxy
import io.prometheus.common.AgentToken
import io.prometheus.common.BaseOptions
import io.prometheus.common.ConfigVals
import io.prometheus.common.ConfigWrappers.newAdminConfig
import io.prometheus.common.ConfigWrappers.newMetricsConfig
import io.prometheus.common.EnvVars.AGENT_PORT
import io.prometheus.common.EnvVars.AGENT_TOKEN
import io.prometheus.common.EnvVars.HANDSHAKE_TIMEOUT_SECS
import io.prometheus.common.EnvVars.MAX_CONNECTION_AGE_GRACE_SECS
import io.prometheus.common.EnvVars.MAX_CONNECTION_AGE_SECS
import io.prometheus.common.EnvVars.MAX_CONNECTION_IDLE_SECS
import io.prometheus.common.EnvVars.PERMIT_KEEPALIVE_TIME_SECS
import io.prometheus.common.EnvVars.PERMIT_KEEPALIVE_WITHOUT_CALLS
import io.prometheus.common.EnvVars.PROXY_CONFIG
import io.prometheus.common.EnvVars.PROXY_LOG_LEVEL
import io.prometheus.common.EnvVars.PROXY_PORT
import io.prometheus.common.EnvVars.REFLECTION_DISABLED
import io.prometheus.common.EnvVars.SD_ENABLED
import io.prometheus.common.EnvVars.SD_PATH
import io.prometheus.common.EnvVars.SD_TARGET_PREFIX
import io.prometheus.common.dashboard.Framing
import io.prometheus.common.requireDefaultOrPositive
import io.prometheus.common.requirePositive
import io.prometheus.common.requireSampleRate
import io.prometheus.common.requireServiceName
import io.prometheus.proxy.dashboard.PathLink
import io.prometheus.proxy.dashboard.ProxyDashboardService.Companion.SCREENS_PATH
import io.prometheus.proxy.dashboard.Screen

// The primary constructor is internal so parseOnly stays out of the public API, and the public constructor below keeps
// the (args) signature that code compiled against earlier releases calls.

/**
 * The proxy's settings, each resolved from its command-line option, then its environment variable, where it has them,
 * then the proxy's HOCON config (`proxy.*`), then the built-in default: its scrape, agent, admin, metrics, and
 * dashboard ports, agent authentication, service discovery, TLS, gRPC, and its internal limits. [io.prometheus.Proxy]'s
 * `main` builds them from its command line.
 *
 * @see io.prometheus.common.BaseOptions for the settings the agent's options share
 */
class ProxyOptions internal constructor(
  args: Array<String>,
  // Parse the command line and handle -u/-v only, without loading the config (Proxy.main).
  parseOnly: Boolean,
) : BaseOptions(
  progName = Proxy::class.java.simpleName,
  args = args,
  envConfig = PROXY_CONFIG.name,
  configSection = "proxy",
) {
  constructor(args: Array<String>) : this(args, parseOnly = false)

  constructor(args: List<String>) : this(args.toTypedArray())

  /**
   * TCP port the Proxy serves proxied scrape requests on (the port Prometheus connects to).
   * `-1` means "fall back to [PROXY_PORT] env var, then `proxy.http.port` from config (default `8080`)".
   */
  @Parameter(names = ["-p", "--port"], description = "Proxy listen port")
  var proxyPort = -1
    private set

  /**
   * TCP port the Proxy listens on for incoming gRPC connections from agents.
   * `-1` means "fall back to [AGENT_PORT] env var, then `proxy.agent.port` from config (default `50051`)".
   */
  @Parameter(names = ["-a", "--agent_port"], description = "gRPC listen port for Agents")
  var proxyAgentPort = -1
    private set

  /**
   * Pre-shared token agents must present on every gRPC call to authenticate to the Proxy. When set, a server
   * interceptor rejects any agent RPC with a missing or mismatched token (`UNAUTHENTICATED`).
   * Empty (default) adds no shared token. With no `proxy.auth` identities either, that leaves the agent port open,
   * subject only to TLS/network controls. A line break at its end, as a token read from a file has, is dropped; a token
   * of nothing else, or with any other character a gRPC header can't carry, fails startup. Resolved from CLI →
   * [AGENT_TOKEN] env var → `proxy.agentToken` config. Never logged.
   */
  @Parameter(names = ["--agent_token"], description = "Pre-shared agent authentication token")
  var agentToken = ""
    private set

  /**
   * Enables the Prometheus HTTP service-discovery endpoint on the Proxy.
   * When `true`, the Proxy serves a discovery document listing currently registered agent paths
   * at [sdPath]. Resolved from CLI → [SD_ENABLED] env var → `proxy.service.discovery.enabled` config.
   */
  @Parameter(names = ["--sd_enabled"], description = "Service discovery endpoint enabled")
  var sdEnabled = false
    private set

  /**
   * HTTP path (relative to the Proxy HTTP port) at which the service-discovery document is served.
   * When [sdEnabled] is `true`, it must name a path, with at most one leading slash.
   */
  @Parameter(names = ["--sd_path"], description = "Service discovery endpoint path")
  var sdPath = ""
    private set

  /**
   * Service-discovery target: where Prometheus scrapes the advertised paths. `host:port`, default `localhost:8080`, or
   * an `http` or `https` URL, whose host and port are the target, and whose scheme and path the proxy gives each target
   * as its `__scheme__` label and a prefix of its `__metrics_path__`. It can't have user info, a query, or a fragment.
   * When [sdEnabled] is `true`, a value that doesn't parse fails startup.
   */
  @Parameter(
    names = ["--sd_target_prefix"],
    description = "Service discovery target: host:port, or an http(s) URL split into target, scheme, and path",
  )
  var sdTargetPrefix = ""
    private set

  // sdTargetPrefix parsed, or null when service discovery is off and the value doesn't parse.
  internal var sdTarget: SdTarget? = null
    private set

  // The scrape and chunk map health checks' thresholds, with 0 resolved to 80% of maxInFlightScrapeRequests.
  internal var scrapeRequestMapUnhealthySize = 0
    private set
  internal var chunkContextMapUnhealthySize = 0
    private set

  // proxy.internal.blitz.path in the form the scrape route compares, a registered path's key: without its leading
  // slashes. Config-only. The route drops every leading slash from a request's path (#416), so a path configured as
  // "/mu-....txt" was never answered, and registration reserved a spelling no agent's key has. Declared above the init
  // block that assigns it, as dashboardLinks is.
  internal var blitzPath = ""
    private set

  // The Paths table's links into other tools, proxy.dashboard.links, parsed here so a template the dashboard can't use
  // fails startup. A list, so it can only be set in a config file. Declared above the init block that assigns it, or
  // its initializer would run after and empty it again.
  internal var dashboardLinks: List<PathLink> = []
    private set

  // The screens /screens shows beside the dashboard, proxy.dashboard.screens, parsed here so a list the page can't use
  // fails startup, naming the entry. A list, so config-file only, and declared above the init block, as dashboardLinks
  // is.
  internal var dashboardScreens: List<Screen> = []
    private set

  // Whether agents' dashboards get a /screens tab each, through their connections: proxy.dashboard.agentScreens, which
  // takes effect only with the dashboard on. A list of settings beside it, config-file only.
  internal val dashboardAgentScreens: Boolean
    get() = dashboardEnabled && configVals.proxy.dashboard.agentScreens

  // What an open agent dashboard on the proxy needs said at startup: with agent screens on and no password, anyone who
  // reaches the dashboard port reads every agent's dashboard, which the agents' own passwords no longer guard. Null
  // when there is nothing to say. The password is the resolved one, DASHBOARD_PASSWORD's over the config's.
  internal fun agentScreensWarning(): String? =
    if (dashboardAgentScreens && dashboardPassword.isEmpty())
      "proxy.dashboard.agentScreens is on with no proxy.dashboard.password: anyone who reaches the dashboard port " +
        "can read the agents' dashboards through it"
    else
      null

  // Whether the dashboard serves /screens: while proxy.dashboard.screens lists any, or agent screens are on, whose tabs
  // are the page's. Its route, the root's redirect to it, its session cookie's path, and the framing all follow it.
  internal val hasScreensPage: Boolean
    get() = dashboardScreens.isNotEmpty() || dashboardAgentScreens

  // Which pages may frame the dashboard: proxy.dashboard.framingEnabled, and with it false, whether /screens, which
  // frames the proxy's own dashboard, is served. The dashboard's headers and its Settings row both read it.
  internal val dashboardFraming: Framing
    get() = Framing.of(configVals.proxy.dashboard.framingEnabled, hasScreens = hasScreensPage)

  // The admin and metrics servers' settings, from the resolved options and proxy.admin and proxy.metrics: what the
  // proxy binds, and what its dashboard's Settings view shows.
  internal val adminConfig: AdminConfig
    get() = newAdminConfig(adminEnabled, adminPort, adminHost, configVals.proxy.admin)

  internal val metricsConfig: MetricsConfig
    get() = newMetricsConfig(metricsEnabled, metricsPort, metricsHost, configVals.proxy.metrics)

  /**
   * Disables the gRPC server reflection service on the Proxy.
   *
   * Reflection is disabled by default (`proxy.reflectionDisabled = true`), and when enabled it
   * requires the same agent authentication as `ProxyService`. Enable it with
   * `proxy.reflectionDisabled = false` or `REFLECTION_DISABLED=false`; this flag can only disable it.
   *
   * Both `--ref-disabled` (current) and `--ref_disabled` (legacy typo) are accepted to preserve
   * backwards compatibility for existing deployments.
   */
  @Parameter(names = ["--ref-disabled", "--ref_disabled"], description = "gRPC Reflection disabled")
  var reflectionDisabled = false
    private set

  /**
   * gRPC handshake timeout for the Proxy server, in seconds.
   * `-1L` means "use the gRPC default (120s)".
   */
  @Parameter(names = ["--handshake_timeout_secs"], description = "gRPC Handshake timeout (secs)")
  var handshakeTimeoutSecs = -1L
    private set

  /**
   * If `true`, the Proxy permits gRPC keepalive pings from agents even when no RPCs are in-flight.
   * Pair with [permitKeepAliveTimeSecs] to control the minimum allowed ping interval.
   */
  @Parameter(names = ["--permit_keepalive_without_calls"], description = "Permit gRPC KeepAlive without calls")
  var permitKeepAliveWithoutCalls = false
    private set

  /**
   * Minimum interval, in seconds, that the Proxy will accept gRPC keepalive pings from agents.
   * Pings arriving more frequently than this are treated as a protocol violation by gRPC.
   * `-1L` means "use the gRPC default (300s)".
   */
  @Parameter(names = ["--permit_keepalive_time_secs"], description = "Permit gRPC KeepAlive time (secs)")
  var permitKeepAliveTimeSecs = -1L
    private set

  /**
   * gRPC server `MAX_CONNECTION_IDLE` in seconds — connections idle longer than this are closed.
   * `-1L` means "use the gRPC default (`INT_MAX`, effectively no idle timeout)".
   */
  @Parameter(names = ["--max_connection_idle_secs"], description = "Max gRPC connection idle (secs)")
  var maxConnectionIdleSecs = -1L
    private set

  /**
   * gRPC server `MAX_CONNECTION_AGE` in seconds — connections older than this are gracefully closed,
   * forcing reconnect (useful for load-balancer rebalancing).
   * `-1L` means "use the gRPC default (`INT_MAX`, effectively no age limit)".
   */
  @Parameter(names = ["--max_connection_age_secs"], description = "Max gRPC connection age (secs)")
  var maxConnectionAgeSecs = -1L
    private set

  /**
   * Grace period, in seconds, after [maxConnectionAgeSecs] is reached before the Proxy forcibly
   * closes the connection. Allows in-flight RPCs to complete cleanly.
   * `-1L` means "use the gRPC default (`INT_MAX`)".
   */
  @Parameter(names = ["--max_connection_age_grace_secs"], description = "Max gRPC connection age grace (secs)")
  var maxConnectionAgeGraceSecs = -1L
    private set

  init {
    parseOptions(parseOnly)
  }

  // Resolves each option from the CLI, then its env var, then the config file, and validates and logs it.
  override fun assignConfigVals() {
    val proxyConfigVals = configVals.proxy

    proxyPort = resolveIntOption(proxyPort, PROXY_PORT, proxyConfigVals.http.port)
    require(proxyPort in 1..65535) { "proxyPort must be in 1..65535: $proxyPort" }
    logger.info { "proxyPort: $proxyPort" }
    validateHttpAndInFlightLimit(proxyConfigVals)

    proxyAgentPort = resolveIntOption(proxyAgentPort, AGENT_PORT, proxyConfigVals.agent.port)
    require(proxyAgentPort in 1..65535) { "proxyAgentPort must be in 1..65535: $proxyAgentPort" }
    logger.info { "proxyAgentPort: $proxyAgentPort" }

    assignServiceDiscoveryOptions(proxyConfigVals.service.discovery)
    assignDashboardOptions(proxyConfigVals.dashboard)
    assignGrpcConfigVals(proxyConfigVals)

    with(proxyConfigVals) {
      assignCommonOptions(
        keepAliveTimeSecs = grpc.keepAliveTimeSecs,
        keepAliveTimeoutSecs = grpc.keepAliveTimeoutSecs,
        adminEnabled = admin.enabled,
        adminPort = admin.port,
        adminHost = admin.host,
        metricsEnabled = metrics.enabled,
        metricsPort = metrics.port,
        metricsHost = metrics.host,
        transportFilterDisabled = transportFilterDisabled,
        debugEnabled = admin.debugEnabled,
        certChainFilePath = tls.certChainFilePath,
        privateKeyFilePath = tls.privateKeyFilePath,
        trustCertCollectionFilePath = tls.trustCertCollectionFilePath,
        certChainPem = tls.certChainPem,
        privateKeyPem = tls.privateKeyPem,
        trustCertCollectionPem = tls.trustCertCollectionPem,
      )
    }

    validateInternalConfigVals(proxyConfigVals.internal)
    assignBlitzPath(proxyConfigVals.internal.blitz)

    // Resolved after assignCommonOptions so the trust collection, as a file or PEM, reflects the CLI/env/config value.
    agentToken = sharedToken(resolveStringOption(agentToken, AGENT_TOKEN, proxyConfigVals.agentToken))
    // Never log the token value -- only whether one is configured.
    logger.info { "agentToken: ${if (agentToken.isEmpty()) "(none)" else "***"}" }
    // Warn only when the agent port is genuinely open to any reachable peer.
    if (isAgentPortUnauthenticated(agentToken, proxyConfigVals.auth.size, isTlsEnabled, hasTrustCertCollection)) {
      logger.warn {
        "Agent gRPC port is unauthenticated -- no agent token, per-agent identity (proxy.auth), or mutual TLS " +
          "is configured. Any reachable peer can register as an agent. Do not expose this port in production."
      }
    }
    if (areAgentTokensSentInCleartext(agentToken, proxyConfigVals.auth.size, isTlsEnabled)) {
      logger.warn {
        "Agent tokens are configured but TLS is not enabled on the agent gRPC port -- tokens are sent in " +
          "cleartext and can be captured by anyone who can observe the traffic. Set certChainFilePath and " +
          "privateKeyFilePath, or certChainPem and privateKeyPem, to enable TLS."
      }
    }
    if (areAgentsUnisolated(transportFilterDisabled, proxyConfigVals.auth.size)) {
      logger.warn {
        "transportFilterDisabled is on with fewer than two agent identities (proxy.auth), so agents share one " +
          "identity, and the proxy can't tell them apart: any agent can read another's scrape requests, the " +
          "Authorization headers forwarded with them included. Give each agent its own proxy.auth token."
      }
    }

    assignLogLevel("proxy", PROXY_LOG_LEVEL, proxyConfigVals.logLevel)
  }

  // The shared token [given], as AgentToken reads it. One of line breaks alone, as a token file with nothing else in it
  // has, fails startup: with them dropped it's empty, which asks agents for no token, and the proxy was set to ask.
  private fun sharedToken(given: String): String {
    val token = AgentToken.of(SHARED_TOKEN_SETTING, given)
    require(token.isNotEmpty() || given.isEmpty()) {
      "$SHARED_TOKEN_SETTING holds nothing but a line break, so there is no token to ask agents for. Give the token, " +
        "or leave the setting empty to let agents connect without one"
    }
    return token
  }

  private fun assignServiceDiscoveryOptions(discovery: ConfigVals.Proxy2.Service.Discovery2) {
    sdEnabled = resolveBooleanOption(sdEnabled, SD_ENABLED, discovery.enabled, "--sd_enabled")
    logger.info { "sdEnabled: $sdEnabled" }

    sdPath = resolveStringOption(sdPath, SD_PATH, discovery.path)
    // Registration reserves the path by its key, without one leading slash, as an agent's path is keyed. With service
    // discovery on, a path of whitespace or "/" alone names nothing to reserve, and one with two leading slashes keeps
    // one in its key, which no agent's path has: an agent could register /discovery while the route, which Ktor serves
    // there too, answered its scrapes with the service discovery document. Each fails startup, as a blitz path that
    // names no path does. A path of several segments is a route of its own, which no agent's path can be.
    if (sdEnabled) {
      val sdKey = sdPath.removePrefix("/")
      require(sdKey.isNotBlank()) { "sdPath names no path: '$sdPath'" }
      require(!sdKey.startsWith('/')) { "sdPath has more than one leading slash: '$sdPath'" }
    }
    logger.info { "sdPath: $sdPath" }

    sdTargetPrefix = resolveStringOption(sdTargetPrefix, SD_TARGET_PREFIX, discovery.targetPrefix)
    // Parsed here, so a value Prometheus can't use fails startup, not every refresh of every target (October #1).
    sdTarget =
      if (sdEnabled)
        SdTarget.parse(sdTargetPrefix)
      else
        runCatching { SdTarget.parse(sdTargetPrefix) }.getOrNull()
    logger.info { "sdTargetPrefix: $sdTargetPrefix" }
  }

  private fun assignDashboardOptions(dashboard: ConfigVals.Proxy2.Dashboard2) {
    with(dashboard) {
      assignDashboardOptions(
        "proxy",
        DashboardConfig(
          enabled = enabled,
          port = port,
          path = path,
          host = host,
          username = username,
          password = password,
          maxSessions = maxSessions,
          refreshIntervalSecs = refreshIntervalSecs,
          allowedHosts = allowedHosts,
          framingEnabled = framingEnabled,
          trustedProxies = trustedProxies,
        ),
        logger,
      )
    }
    if (!dashboardEnabled)
      return
    // At 0 no path would keep a scrape, so the path table would lose its history, its last scrapes, and every path
    // whose agent has gone; a retention of 0 would drop a gone path at the next refresh.
    logger.requirePositive("dashboard.pathHistorySize", dashboard.pathHistorySize)
    logger.requirePositive("dashboard.departedPathRetentionSecs", dashboard.departedPathRetentionSecs)
    // At 0 the activity feed would keep nothing, so a refused path or a bad token would again reach only the log.
    logger.requirePositive("dashboard.activityLogSize", dashboard.activityLogSize)
    // What the proxy keeps of every agent's state together for agent screens (AgentRelayRegistry); at 0 it could keep
    // none, and a page of an agent would never show its state.
    logger.requirePositive("dashboard.agentScreensMaxMBytes", dashboard.agentScreensMaxMBytes)
    // The screens first, since a link into a listed screen's tool opens in that screen on the screens page.
    dashboardScreens = Screen.parseAll(dashboard.screens.map { Screen.Entry(it.name, it.url, it.start, it.probe) })
    logger.info { "dashboard.screens: ${dashboardScreens.joinToString { it.logged }.ifEmpty { "(none)" }}" }
    dashboardLinks =
      PathLink.parseAll(dashboard.links.map { PathLink.Entry(it.name, it.url, it.icon) }, dashboardScreens)
    logger.info { "dashboard.links: ${dashboardLinks.joinToString { it.logged }.ifEmpty { "(none)" }}" }
    // The screens page is at /screens, outside the dashboard's path, so a dashboard based there too would answer for
    // both on one route, and the page's proxy tab would frame the page itself.
    require(!hasScreensPage || "/" + dashboardPath.trim('/') != SCREENS_PATH) {
      "proxy.dashboard.path $SCREENS_PATH is where the screens page is served; give the dashboard another path, or " +
        "list no screens and leave agentScreens off"
    }
    agentScreensWarning()?.also { logger.warn { it } }
    // Off, the dashboard still lets its own /screens frame it (Framing.SAME_ORIGIN), so false means less than it says.
    if (dashboardFraming == Framing.SAME_ORIGIN)
      logger.info {
        "dashboard framing: refused, but for /screens, which shows the dashboard from its own origin " +
          "(proxy.dashboard.framingEnabled = false)"
      }
  }

  private fun assignGrpcConfigVals(proxyConfigVals: ConfigVals.Proxy2) {
    val grpc = proxyConfigVals.grpc
    reflectionDisabled =
      resolveBooleanOption(
        reflectionDisabled,
        REFLECTION_DISABLED,
        proxyConfigVals.reflectionDisabled,
        "--ref-disabled",
        "--ref_disabled",
      )
    logger.info { "reflectionDisabled: $reflectionDisabled" }

    handshakeTimeoutSecs = resolveLongOption(handshakeTimeoutSecs, HANDSHAKE_TIMEOUT_SECS, grpc.handshakeTimeoutSecs)
    logger.requireDefaultOrPositive("grpc.handshakeTimeoutSecs", handshakeTimeoutSecs, "$GRPC_HANDSHAKE_TIMEOUT_SECS")

    permitKeepAliveWithoutCalls =
      resolveBooleanOption(
        permitKeepAliveWithoutCalls,
        PERMIT_KEEPALIVE_WITHOUT_CALLS,
        grpc.permitKeepAliveWithoutCalls,
        "--permit_keepalive_without_calls",
      )
    logger.info { "grpc.permitKeepAliveWithoutCalls: $permitKeepAliveWithoutCalls" }

    permitKeepAliveTimeSecs =
      resolveLongOption(permitKeepAliveTimeSecs, PERMIT_KEEPALIVE_TIME_SECS, grpc.permitKeepAliveTimeSecs)
    logger.requireDefaultOrPositive(
      "grpc.permitKeepAliveTimeSecs",
      permitKeepAliveTimeSecs,
      "$GRPC_PERMIT_KEEPALIVE_TIME_SECS",
    )

    maxConnectionIdleSecs =
      resolveLongOption(maxConnectionIdleSecs, MAX_CONNECTION_IDLE_SECS, grpc.maxConnectionIdleSecs)
    logger.requireDefaultOrPositive("grpc.maxConnectionIdleSecs", maxConnectionIdleSecs, "INT_MAX")

    maxConnectionAgeSecs = resolveLongOption(maxConnectionAgeSecs, MAX_CONNECTION_AGE_SECS, grpc.maxConnectionAgeSecs)
    logger.requireDefaultOrPositive("grpc.maxConnectionAgeSecs", maxConnectionAgeSecs, "INT_MAX")

    maxConnectionAgeGraceSecs =
      resolveLongOption(maxConnectionAgeGraceSecs, MAX_CONNECTION_AGE_GRACE_SECS, grpc.maxConnectionAgeGraceSecs)
    logger.requireDefaultOrPositive("grpc.maxConnectionAgeGraceSecs", maxConnectionAgeGraceSecs, "INT_MAX")
  }

  // Config-only values (no CLI flag or env var), checked to fail fast at startup.
  private fun validateInternalConfigVals(internal: ConfigVals.Proxy2.Internal2) {
    logger.requirePositive("internal.scrapeRequestTimeoutSecs", internal.scrapeRequestTimeoutSecs)
    logger.requirePositive("internal.staleAgentCheckPauseSecs", internal.staleAgentCheckPauseSecs)
    logger.requirePositive("internal.maxAgentInactivitySecs", internal.maxAgentInactivitySecs)
    logger.requireSampleRate("internal.zipkin.sampleRate", internal.zipkin.sampleRate)
    requireServiceName("proxy.internal.zipkin.serviceName", internal.zipkin.serviceName, internal.zipkin.enabled)
    // Each agent's queue is capped at twice this, so 0 would answer every scrape with 503 agent_backlog_full.
    logger.requirePositive(
      "internal.scrapeRequestBacklogUnhealthySize",
      internal.scrapeRequestBacklogUnhealthySize,
    )

    // 0 is a valid (degenerate) "reject all content" limit, so only negatives are invalid here.
    require(internal.maxUnzippedContentSizeMBytes >= 0) {
      "internal.maxUnzippedContentSizeMBytes must be >= 0: ${internal.maxUnzippedContentSizeMBytes}"
    }
    logger.info { "internal.maxUnzippedContentSizeMBytes: ${internal.maxUnzippedContentSizeMBytes}" }

    // maxZippedContentSizeMBytes is used in chunked-transfer size math; mirror its sibling above
    // (0 is a valid reject-all limit, negatives are invalid) so a bad value fails fast at startup
    // instead of surfacing as a confusing ChunkValidationException per transfer (finding 11).
    require(internal.maxZippedContentSizeMBytes >= 0) {
      "internal.maxZippedContentSizeMBytes must be >= 0: ${internal.maxZippedContentSizeMBytes}"
    }
    logger.info { "internal.maxZippedContentSizeMBytes: ${internal.maxZippedContentSizeMBytes}" }
  }

  // Normalized once here, so the scrape route's answer and registration's reservation compare the same key. With blitz
  // on, a path of slashes alone, or a blank one, names nothing the route can reach, and one with a slash inside it,
  // such as "a/b", can't be reached either, since the route serves one path segment; so each fails startup, as an
  // empty sdPath does with service discovery on, rather than leave blitz silently unanswered.
  private fun assignBlitzPath(blitz: ConfigVals.Proxy2.Internal2.Blitz) {
    blitzPath = blitz.path.trimStart('/')
    if (blitz.enabled) {
      require(blitzPath.isNotBlank()) { "internal.blitz.path names no path: '${blitz.path}'" }
      require('/' !in blitzPath) { "internal.blitz.path must be one path segment: '${blitz.path}'" }
      logger.info { "internal.blitz.path: $blitzPath" }
    }
  }

  // Checks for the scrape port's bind address and idle timeout, the in-flight limit and the map health checks'
  // thresholds under it, and the path-, agent-registration, and agents-per-identity limits.
  private fun validateHttpAndInFlightLimit(proxyConfigVals: ConfigVals.Proxy2) {
    val http = proxyConfigVals.http
    // A blank bind address would otherwise fail only when the scrape server starts, with an opaque Ktor error.
    require(http.host.isNotBlank()) { "proxy.http.host must not be blank" }
    logger.info { "http.host: ${http.host}" }

    // Config-only. CIO waits this long for each response, the first as soon as a connection opens, so 0 or a negative
    // value other than the -1 sentinel closed every scrape connection unanswered, while the proxy looked healthy
    // (November #1).
    logger.requireDefaultOrPositive(
      "http.idleTimeoutSecs",
      http.idleTimeoutSecs.toLong(),
      ProxyHttpService.DEFAULT_IDLE_TIMEOUT_SECS.toString(),
    )

    val internal = proxyConfigVals.internal
    // A non-positive limit would refuse every scrape.
    logger.requirePositive("internal.maxInFlightScrapeRequests", internal.maxInFlightScrapeRequests)

    // A fixed 25 turned /healthcheck unhealthy at a fraction of the load the proxy admits, so a readiness probe on it
    // flapped (October #2). The scrape map never holds more than maxInFlightScrapeRequests, so a threshold above that
    // could never trip.
    scrapeRequestMapUnhealthySize =
      resolveMapThreshold("scrapeRequestMapUnhealthySize", internal.scrapeRequestMapUnhealthySize, internal)
    chunkContextMapUnhealthySize =
      resolveMapThreshold("chunkContextMapUnhealthySize", internal.chunkContextMapUnhealthySize, internal)

    // Path- and agent-registration limits, and the per-identity agent limit (November #17): 0 turns one off, and only a
    // negative value is meaningless.
    with(internal) {
      [
        "maxPathsPerAgent" to maxPathsPerAgent,
        "maxPathsPerIdentity" to maxPathsPerIdentity,
        "maxAgentsPerPath" to maxAgentsPerPath,
        "maxPathLength" to maxPathLength,
        "maxLabelsSizeBytes" to maxLabelsSizeBytes,
        "maxLabelsPerPath" to maxLabelsPerPath,
        "maxAgentFieldLength" to maxAgentFieldLength,
        "maxAgentProxyEndpoints" to maxAgentProxyEndpoints,
        "maxTargetUrlLength" to maxTargetUrlLength,
        "maxAgentsPerIdentity" to maxAgentsPerIdentity,
      ].forEach { (name, value) ->
        require(value >= 0) { "internal.$name must be >= 0 (0 = unlimited): $value" }
        logger.info { "internal.$name: ${if (value == 0) "unlimited" else value}" }
      }
      // The path and in-flight result budgets: 0 derives each from the heap, and the in-flight share of one identity
      // from maxInFlightScrapeRequests, which the path and scrape request managers log as they build them.
      [
        "maxPathMBytes" to maxPathMBytes,
        "maxPathMBytesPerIdentity" to maxPathMBytesPerIdentity,
        "maxInFlightResultMBytes" to maxInFlightResultMBytes,
        "maxInFlightResultMBytesPerIdentity" to maxInFlightResultMBytesPerIdentity,
        "maxInFlightScrapeRequestsPerIdentity" to maxInFlightScrapeRequestsPerIdentity,
      ].forEach { (name, value) -> require(value >= 0) { "internal.$name must be >= 0 (0 = derived): $value" } }
      require(streamKeepAliveSecs >= 0) { "internal.streamKeepAliveSecs must be >= 0 (0 = off): $streamKeepAliveSecs" }
      logger.info {
        "internal.streamKeepAliveSecs: ${if (streamKeepAliveSecs == 0) "off" else "${streamKeepAliveSecs}s"}"
      }
      require(freedPathNoticeDelaySecs >= 0) {
        "internal.freedPathNoticeDelaySecs must be >= 0 (0 = none): $freedPathNoticeDelaySecs"
      }
      logger.info { "internal.freedPathNoticeDelaySecs: ${freedPathNoticeDelaySecs}s" }
    }
  }

  // A map health check's threshold: as configured, or 80% of maxInFlightScrapeRequests when 0.
  private fun resolveMapThreshold(
    name: String,
    value: Int,
    internal: ConfigVals.Proxy2.Internal2,
  ): Int {
    val maxInFlight = internal.maxInFlightScrapeRequests
    require(value in 0..maxInFlight) {
      "internal.$name must be in 0..maxInFlightScrapeRequests ($maxInFlight), 0 for 80% of it: $value"
    }
    return (if (value == 0) maxInFlight - maxInFlight / 5 else value)
      .also { logger.info { "internal.$name: $it" } }
  }

  internal companion object {
    private val logger = logger {}

    // gRPC's own defaults for the two settings it gives one, which -1 leaves in place, as the startup log and the
    // dashboard's Settings view name them.
    internal const val GRPC_HANDSHAKE_TIMEOUT_SECS = 120
    internal const val GRPC_PERMIT_KEEPALIVE_TIME_SECS = 300

    // How a message about the shared token names it.
    private const val SHARED_TOKEN_SETTING = "proxy.agentToken (--agent_token, AGENT_TOKEN)"

    /**
     * True when the agent gRPC port accepts any reachable peer: no per-agent identities, no legacy
     * shared token, and no mutual TLS.
     *
     * Mutual TLS counts only when TLS is actually enabled (both a certificate and a key) *and* a trust
     * store is set. The gRPC server ignores a trust store when TLS is off, so a trust store alone leaves the
     * port in plaintext with no client-certificate check and must not silence the warning.
     *
     * Extracted from the startup warning so the condition is directly testable — asserting on a log
     * line would otherwise need an appender harness. Takes the identity *count* rather than the
     * config object so the caller does not need a ConfigVals instance to evaluate it.
     */
    internal fun isAgentPortUnauthenticated(
      agentToken: String,
      authIdentityCount: Int,
      isTlsEnabled: Boolean,
      hasTrustCertCollection: Boolean,
    ): Boolean {
      val isMutualTls = isTlsEnabled && hasTrustCertCollection
      return agentToken.isEmpty() && authIdentityCount == 0 && !isMutualTls
    }

    /**
     * True when agents authenticate with tokens (the legacy shared token or per-agent identities) but TLS is
     * not enabled on the agent port, so every token crosses the network in plaintext.
     */
    internal fun areAgentTokensSentInCleartext(
      agentToken: String,
      authIdentityCount: Int,
      isTlsEnabled: Boolean,
    ): Boolean = (agentToken.isNotEmpty() || authIdentityCount > 0) && !isTlsEnabled

    /**
     * True when the transport filter is off and there are fewer than two per-agent identities. Without the filter, the
     * proxy binds an agent's calls to its identity, not its connection, so agents that share one, as every agent does
     * on the legacy token, mutual TLS alone, or no auth, can name one another's agent IDs.
     */
    internal fun areAgentsUnisolated(
      transportFilterDisabled: Boolean,
      authIdentityCount: Int,
    ): Boolean = transportFilterDisabled && authIdentityCount < 2
  }
}

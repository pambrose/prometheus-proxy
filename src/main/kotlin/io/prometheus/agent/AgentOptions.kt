@file:Suppress("UndocumentedPublicFunction")

package io.prometheus.agent

import com.beust.jcommander.Parameter
import com.pambrose.common.service.AdminConfig
import com.pambrose.common.service.MetricsConfig
import com.typesafe.config.Config
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.Agent
import io.prometheus.common.AgentToken
import io.prometheus.common.AgentValues.segmentProblem
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.BaseOptions
import io.prometheus.common.ConfigVals
import io.prometheus.common.ConfigWrappers.newAdminConfig
import io.prometheus.common.ConfigWrappers.newMetricsConfig
import io.prometheus.common.EnvVars.AGENT_CONFIG
import io.prometheus.common.EnvVars.AGENT_LOG_LEVEL
import io.prometheus.common.EnvVars.AGENT_NAME
import io.prometheus.common.EnvVars.AGENT_TOKEN
import io.prometheus.common.EnvVars.CHUNK_CONTENT_SIZE_KBS
import io.prometheus.common.EnvVars.CLIENT_CACHE_CLEANUP_INTERVAL_MINS
import io.prometheus.common.EnvVars.CLIENT_TIMEOUT_SECS
import io.prometheus.common.EnvVars.CONSOLIDATED
import io.prometheus.common.EnvVars.HTTPS_TRUST_STORE_PASSWORD
import io.prometheus.common.EnvVars.HTTPS_TRUST_STORE_PATH
import io.prometheus.common.EnvVars.KEEPALIVE_WITHOUT_CALLS
import io.prometheus.common.EnvVars.MAX_CLIENT_CACHE_AGE_MINS
import io.prometheus.common.EnvVars.MAX_CLIENT_CACHE_IDLE_MINS
import io.prometheus.common.EnvVars.MAX_CLIENT_CACHE_SIZE
import io.prometheus.common.EnvVars.MAX_CONCURRENT_CLIENTS
import io.prometheus.common.EnvVars.METRICS_PROXY_PATH
import io.prometheus.common.EnvVars.MIN_GZIP_SIZE_BYTES
import io.prometheus.common.EnvVars.OVERRIDE_AUTHORITY
import io.prometheus.common.EnvVars.PROXY_HOSTNAME
import io.prometheus.common.EnvVars.SCRAPE_MAX_RETRIES
import io.prometheus.common.EnvVars.SCRAPE_TIMEOUT_SECS
import io.prometheus.common.EnvVars.TLS_ENABLED
import io.prometheus.common.EnvVars.TRUST_ALL_X509_CERTIFICATES
import io.prometheus.common.EnvVars.UNARY_DEADLINE_SECS
import io.prometheus.common.GrpcConstants.MAX_INBOUND_MESSAGE_BYTES
import io.prometheus.common.Utils.HostPort
import io.prometheus.common.Utils.parseEndpointList
import io.prometheus.common.isUrlHost
import io.prometheus.common.parseEndpoint
import io.prometheus.common.requirePositive
import io.prometheus.common.requireSampleRate
import io.prometheus.common.requireServiceName
import kotlin.time.Duration.Companion.seconds

// The primary constructor is internal so parseOnly and suppliedConfig stay out of the public API, and the public
// constructor below keeps the (args, exitOnMissingConfig) signature that code compiled against earlier releases calls.

/**
 * The agent's settings, each resolved from its command-line option, then its environment variable, where it has them,
 * then the agent's HOCON config (`agent.*`), then the built-in default: the proxy it connects to, its paths, and its
 * scrape, HTTP-client, TLS, gRPC, admin, metrics, and dashboard settings. The standalone agent builds them from its
 * command line; an embedded agent's come from the config
 * [Agent.startAsyncAgent][io.prometheus.Agent.Companion.startAsyncAgent] is given, or from an [EmbeddedAgentConfig].
 *
 * @see io.prometheus.common.BaseOptions for the settings the proxy's options share
 */
class AgentOptions internal constructor(
  args: Array<String>,
  exitOnMissingConfig: Boolean,
  // Parse the command line and handle -u/-v only, without loading the config (Agent.startSyncAgent).
  parseOnly: Boolean,
  // The config a host built in memory (Agent.startAsyncAgent(Config)), read in place of a config file or URL.
  suppliedConfig: Config? = null,
) : BaseOptions(
  progName = Agent::class.java.name,
  args = args,
  envConfig = AGENT_CONFIG.name,
  configSection = "agent",
  exitOnMissingConfig = exitOnMissingConfig,
  // For the Agent, exitOnMissingConfig doubles as the standalone/embedded switch: main() passes true, while
  // embedded hosts pass false so startup failures stay catchable.
  embedded = !exitOnMissingConfig,
  suppliedConfig = suppliedConfig,
) {
  constructor(args: Array<String>, exitOnMissingConfig: Boolean) :
    this(args, exitOnMissingConfig, parseOnly = false)

  // An embedded agent's options, from a config the host built in memory rather than a file or URL.
  internal constructor(config: Config) :
    this(emptyArray(), exitOnMissingConfig = false, parseOnly = false, suppliedConfig = config)

  // An embedded agent's options, with the paths its host serves in-process (EmbeddedAgentConfig.Builder.source), which
  // are code, so no config holds them.
  internal constructor(
    config: Config,
    metricsSources: List<AgentPathManager.PathConfig>,
  ) : this(config) {
    this.metricsSources = metricsSources
  }

  // The paths the agent's host serves in-process, which AgentPathManager registers after the config's pathConfigs.
  internal var metricsSources: List<AgentPathManager.PathConfig> = []
    private set

  // The labels of metricsProxyPath, as JSON (agent.metrics.proxyPathLabels), which no CLI option or env var sets.
  internal var metricsProxyPathLabels: String = "{}"
    private set

  // The admin and metrics servers' settings, from the resolved options and agent.admin and agent.metrics: what the
  // agent binds, and what its dashboard's Settings view shows.
  internal val adminConfig: AdminConfig
    get() = newAdminConfig(adminEnabled, adminPort, adminHost, configVals.agent.admin)

  internal val metricsConfig: MetricsConfig
    get() = newMetricsConfig(metricsEnabled, metricsPort, metricsHost, configVals.agent.metrics)

  constructor(args: List<String>, exitOnMissingConfig: Boolean) :
    this(args.toTypedArray(), exitOnMissingConfig)

  constructor(configFilename: String, exitOnMissingConfig: Boolean) :
    this(listOf("--config", configFilename), exitOnMissingConfig)

  /**
   * Proxy address the Agent connects to. Accepts either `hostname` (port defaults to `agent.proxy.port` from
   * config, normally `50051`) or `hostname:port`.
   *
   * Accepts a **comma-separated list** for high availability — `proxy1:50051,proxy2:50051`. The agent tries
   * them in order, first successful connection wins, and rotates on a failed connect or a rejected registration. A
   * single value behaves exactly as it always has.
   *
   * Empty means "fall back to [PROXY_HOSTNAME] env var, then `agent.proxy.endpoints` from config, then
   * `agent.proxy.hostname[:port]`".
   */
  @Parameter(names = ["-p", "--proxy"], description = "Proxy hostname, or a comma-separated failover list")
  var proxyHostname = ""
    private set

  /**
   * Friendly name for this Agent. Surfaces in metrics labels and log lines on both Proxy and Agent.
   * Empty means "fall back to [AGENT_NAME] env var, then `agent.name` from config".
   */
  @Parameter(names = ["-n", "--name"], description = "Agent name")
  var agentName = ""
    private set

  /**
   * Run the Agent in *consolidated* mode, allowing multiple agents to register the same path on the Proxy
   * for redundancy/load-spreading. Resolved from CLI → [CONSOLIDATED] env var → `agent.consolidated` config.
   */
  @Parameter(names = ["-o", "--consolidated"], description = "Consolidated Agent")
  var consolidated = false
    private set

  /**
   * Pre-shared token presented to the Proxy on every gRPC call. Must match the Proxy's `proxy.agentToken`, or the
   * token of one of its `proxy.auth` identities; the Proxy rejects calls with a missing or mismatched token
   * (`UNAUTHENTICATED`). Empty (default) sends no token. A line break at its end, as a token read from a file has, is
   * dropped; any other character a gRPC header can't carry fails startup.
   * Resolved from CLI → [AGENT_TOKEN] env var → `agent.agentToken` config. Never logged.
   */
  @Parameter(names = ["--agent_token"], description = "Pre-shared token presented to the Proxy")
  var agentToken = ""
    private set

  /**
   * Connects to the Proxy over TLS with no certificate set, trusting the Proxy's certificate by the JVM's trust store,
   * as for a Proxy whose certificate a public CA issued. A trust collection or a client certificate turns TLS on
   * without it. Resolved from CLI → [TLS_ENABLED] env var → `agent.tls.enabled` config (default `false`).
   */
  @Parameter(names = ["--tls"], description = "Connect to the proxy over TLS, trusting the JVM's trust store")
  internal var tlsEnabled = false
    private set

  /**
   * Whether the gRPC channel to the Proxy uses TLS: with [tlsEnabled], a certificate and key ([isTlsEnabled]), or a
   * trust collection alone (server-authenticated TLS). With no trust collection, it trusts the Proxy's certificate by
   * the JVM's trust store.
   */
  internal val usesTls: Boolean get() = tlsEnabled || isTlsEnabled || hasTrustCertCollection

  /**
   * TLS authority override for the Agent's outbound gRPC channel — useful when the Proxy hostname does not
   * match its certificate SAN (e.g. connecting through a reverse proxy or load balancer using a private DNS name).
   * Empty disables the override and gRPC validates against the Proxy hostname.
   */
  @Parameter(names = ["--over", "--override"], description = "Override Authority")
  var overrideAuthority = ""
    private set

  /**
   * Per-scrape timeout when the Agent fetches the underlying metrics endpoint, in seconds.
   * `-1` means "fall back to [SCRAPE_TIMEOUT_SECS] env var, then `agent.scrapeTimeoutSecs` config (default `15`)".
   */
  @Parameter(names = ["--timeout"], description = "Scrape timeout time (seconds)")
  var scrapeTimeoutSecs = -1
    private set

  /**
   * Maximum number of retries on a failed scrape before reporting failure to the Proxy.
   * `0` disables retries entirely. `-1` means "fall back to [SCRAPE_MAX_RETRIES] env var, then config (default `0`)".
   */
  @Parameter(names = ["--max_retries"], description = "Scrape max retries")
  var scrapeMaxRetries = -1
    private set

  /**
   * Threshold (in **kilobytes**) above which a scrape response is split into chunked gRPC messages; also the
   * chunk buffer size. This is the raw `--chunk` input value and keeps the unit of the config key/env var.
   *
   * `-1` means "fall back to [CHUNK_CONTENT_SIZE_KBS] env var, then `agent.chunkContentSizeKbs` (default `32` KB)".
   * Validated `> 0`. The byte value used at runtime is the derived [chunkContentSizeBytes].
   */
  @Parameter(names = ["--chunk"], description = "Threshold for chunking content to Proxy and buffer size (KBs)")
  var chunkContentSizeKbs = -1
    private set

  /**
   * Chunking threshold and buffer size in **bytes**, derived once from [chunkContentSizeKbs] during option
   * resolution (`chunkContentSizeKbs * 1024`). This is the value read at runtime by the gRPC client; it is
   * `-1` until [chunkContentSizeKbs] has been resolved. Validated to fit in [Int].
   */
  var chunkContentSizeBytes = -1
    private set

  /**
   * Scrape responses larger than this size are gzipped before being streamed to the Proxy, in bytes.
   * `-1` means "fall back to [MIN_GZIP_SIZE_BYTES] env var, then `agent.minGzipSizeBytes` (default `512`)".
   */
  @Parameter(names = ["--gzip"], description = "Minimum size for content to be gzipped (bytes)")
  var minGzipSizeBytes = -1
    private set

  /**
   * **Insecure.** When `true`, the Agent's HTTP client trusts every certificate chain presented by HTTPS
   * scrape targets, validating none, and takes a certificate that names no host. Intended only for self-signed
   * internal endpoints during development; logs a warning at startup. Resolved from CLI →
   * [TRUST_ALL_X509_CERTIFICATES] env var → `agent.http.enableTrustAllX509Certificates` config.
   *
   * Scope is **process-global and all-or-nothing**: enabling it to reach one self-signed endpoint disables
   * chain validation for *every* HTTPS target this agent scrapes. There is no per-target trust override.
   */
  @Parameter(
    names = ["--trust_all_x509"],
    description = "Trust any certificate chain on https agent endpoints (development only)",
  )
  var trustAllX509Certificates = false
    private set

  /**
   * Path to a JKS/PKCS12 trust store used to verify HTTPS scrape targets signed by a custom or private CA
   * (e.g. an internal corporate CA), without disabling validation entirely. Empty (default) uses the JDK
   * default trust store. Ignored when [trustAllX509Certificates] is enabled. Resolved from CLI →
   * [HTTPS_TRUST_STORE_PATH] env var → `agent.http.trustStorePath` config.
   */
  @Parameter(names = ["--https_truststore"], description = "Trust store (JKS/PKCS12) for HTTPS scrape targets")
  var httpsTrustStorePath = ""
    private set

  /**
   * Password for the trust store at [httpsTrustStorePath]. Empty if the store has no password. Resolved from
   * CLI → [HTTPS_TRUST_STORE_PASSWORD] env var → `agent.http.trustStorePassword` config. Never logged.
   */
  @Parameter(names = ["--https_truststore_password"], description = "Password for --https_truststore")
  var httpsTrustStorePassword = ""
    private set

  /**
   * Maximum number of concurrent HTTP scrape requests the Agent will issue across all targets.
   * `-1` means "fall back to [MAX_CONCURRENT_CLIENTS] env var, then `agent.http.maxConcurrentClients` (default `1`)".
   * Validated `> 0`.
   */
  @Parameter(names = ["--max_concurrent_clients"], description = "Maximum number of concurrent HTTP clients")
  var maxConcurrentHttpClients = -1
    private set

  /**
   * Still read from `--client_timeout_secs`, [CLIENT_TIMEOUT_SECS], or `agent.http.clientTimeoutSecs` (default `90`),
   * and the agent warns as it starts when one of them sets it.
   */
  @Deprecated("Has no effect: each scrape's timeout is scrapeTimeoutSecs, or Prometheus's scrape timeout when shorter")
  @Parameter(names = ["--client_timeout_secs"], description = "Deprecated, has no effect: see --timeout")
  var httpClientTimeoutSecs = -1
    private set

  /**
   * Maximum allowed size of a scrape response, in megabytes. Larger payloads are rejected by the Agent.
   * `-1` falls back to `agent.http.maxContentLengthMBytes` from config (default `10`). Validated `> 0`.
   */
  @Parameter(
    names = ["--max_content_length_mbytes"],
    description = "Maximum allowed size of scrape response (megabytes)",
  )
  var maxContentLengthMBytes = -1
    private set

  /**
   * Maximum number of pooled HTTP clients the Agent caches (keyed by their auth credentials).
   * `-1` means "fall back to [MAX_CLIENT_CACHE_SIZE] env var, then `agent.http.clientCache.maxSize`
   * (default `100`)". Validated `> 0`.
   */
  @Parameter(names = ["--max_cache_size"], description = "Maximum number of HTTP clients to cache")
  var maxCacheSize = -1
    private set

  /**
   * Maximum age before a cached HTTP client is evicted, in minutes (regardless of activity).
   * `-1` means "fall back to [MAX_CLIENT_CACHE_AGE_MINS] env var, then `agent.http.clientCache.maxAgeMins`
   * (default `30`)". Validated `> 0`.
   */
  @Parameter(names = ["--max_cache_age_mins"], description = "Maximum age of cached HTTP clients (minutes)")
  var maxCacheAgeMins = -1
    private set

  /**
   * Maximum idle time before a cached HTTP client is evicted, in minutes.
   * `-1` means "fall back to [MAX_CLIENT_CACHE_IDLE_MINS] env var, then `agent.http.clientCache.maxIdleMins`
   * (default `10`)". Validated `> 0`.
   */
  @Parameter(
    names = ["--max_cache_idle_mins"],
    description = "Maximum idle time before HTTP client is evicted (minutes)",
  )
  var maxCacheIdleMins = -1
    private set

  /**
   * Interval between HTTP-client-cache cleanup sweeps, in minutes.
   * `-1` means "fall back to [CLIENT_CACHE_CLEANUP_INTERVAL_MINS] env var, then
   * `agent.http.clientCache.cleanupIntervalMins` (default `5`)". Validated `> 0`.
   */
  @Parameter(
    names = ["--cache_cleanup_interval_mins"],
    description = "Interval between HTTP client cache cleanup runs (minutes)",
  )
  var cacheCleanupIntervalMins = -1
    private set

  /**
   * If `true`, the Agent sends gRPC keepalive pings to the Proxy even when no RPCs are in-flight — useful when
   * the connection traverses a load balancer or NAT that idles out silent TCP sessions. The Proxy must permit
   * this via `--permit_keepalive_without_calls` or it will reject the pings as a protocol violation.
   */
  @Parameter(names = ["--keepalive_without_calls"], description = "gRPC KeepAlive without calls")
  var keepAliveWithoutCalls = false
    private set

  /**
   * Per-call deadline applied to unary gRPC calls (e.g. `registerAgent`, `registerPath`) from Agent to Proxy,
   * in seconds. Streaming RPCs are not affected.
   * `-1` means "fall back to [UNARY_DEADLINE_SECS] env var, then `agent.grpc.unaryDeadlineSecs` (default `30`)".
   */
  @Parameter(names = ["--unary_deadline_secs"], description = "gRPC Unary deadline (seconds)")
  var unaryDeadlineSecs = -1
    private set

  /**
   * The Proxy path the Agent serves its own metrics at, read in-process, with no metrics port: Prometheus scrapes them
   * through the Proxy, as it does the Agent's targets. They're the `agent_*` metrics, and, for a standalone Agent, the
   * JVM metrics its `agent.metrics` export settings turn on; an embedded Agent's JVM metrics are its host's. With a
   * path, the Agent keeps its metrics whether or not their port is on. Given without a leading slash, as the Proxy
   * serves it. Empty (default) serves none. Resolved from CLI → [METRICS_PROXY_PATH] env var →
   * `agent.metrics.proxyPath` config, which an embedded Agent's `agentMetricsAt(path)` sets.
   */
  @Parameter(names = ["--metrics_proxy_path"], description = "Proxy path the agent's own metrics are served at")
  var metricsProxyPath = ""
    private set

  /**
   * The HTTP proxy each of the Agent's proxy endpoints is reached through, by endpoint, without those dialed directly,
   * as [HttpConnectProxy.byEndpoint] chooses it.
   */
  internal var httpProxies: Map<HostPort, HttpConnectProxy> = emptyMap()
    private set

  /**
   * The HTTP proxy and what named it, never its login, and the endpoints reached through it when it's not all of them;
   * null when every endpoint is dialed directly. The JVM's own proxy settings aren't the Agent's, so it leaves them
   * out.
   */
  internal val httpProxyDesc: String?
    get() =
      httpProxies.values.firstOrNull()?.let { httpProxy ->
        val proxied = httpProxies.keys.joinToString(",") { it.spec }
        if (proxied == proxyHostname) "$httpProxy" else "$httpProxy for $proxied"
      }

  init {
    parseOptions(parseOnly)
  }

  // Resolves each option from the CLI, then its env var, then the config file, and validates and logs it.
  override fun assignConfigVals() {
    val agentConfigVals = configVals.agent

    val givenProxies =
      proxyHostnameSpec(proxyHostname, PROXY_HOSTNAME.valueIn(System::getenv), agentConfigVals.proxy)
    assignProxyHostname(givenProxies, agentConfigVals.proxy)

    agentName = resolveStringOption(agentName, AGENT_NAME, agentConfigVals.name)
    logger.info { "agentName: $agentName" }

    consolidated =
      resolveBooleanOption(consolidated, CONSOLIDATED, agentConfigVals.consolidated, "-o", "--consolidated")
    logger.info { "consolidated: $consolidated" }

    agentToken =
      AgentToken.of(
        "agent.agentToken (--agent_token, AGENT_TOKEN)",
        resolveStringOption(agentToken, AGENT_TOKEN, agentConfigVals.agentToken),
      )
    // Never log the token value -- only whether one is configured.
    logger.info { "agentToken: ${if (agentToken.isEmpty()) "(none)" else "***"}" }

    assignScrapeConfigVals(agentConfigVals)

    tlsEnabled = resolveBooleanOption(tlsEnabled, TLS_ENABLED, agentConfigVals.tls.enabled, "--tls")
    logger.info { "tlsEnabled: $tlsEnabled" }

    overrideAuthority =
      resolveStringOption(overrideAuthority, OVERRIDE_AUTHORITY, agentConfigVals.tls.overrideAuthority)
    logger.info { "overrideAuthority: $overrideAuthority" }

    assignHttpClientConfigVals(agentConfigVals.http)
    assignGrpcConfigVals(agentConfigVals.grpc)
    assignMetricsProxyPath(agentConfigVals.metrics)

    with(agentConfigVals) {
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

    // Checked here, after assignCommonOptions resolves the TLS material.
    if (usesTls)
      warnOfUncheckedNames()
    else
      warnOfPlaintext(givenProxies, agentConfigVals.proxy.port)

    assignDashboardConfigVals(agentConfigVals.dashboard)

    validateInternalConfigVals(agentConfigVals.internal)
    validateDiscoveryConfigVals(agentConfigVals.discovery)

    assignLogLevel("agent", AGENT_LOG_LEVEL, agentConfigVals.logLevel)
  }

  // Warns of each name no certificate can be checked for, so the agent can't connect: without an override, a proxy's
  // that a URL can't have, which gRPC looks for in a certificate with its port on, and an override with an underscore,
  // which Java refuses wherever it comes from.
  private fun warnOfUncheckedNames() {
    val unchecked =
      if (overrideAuthority.isBlank())
        parseEndpointList(proxyHostname, DEFAULT_GRPC_PORT).filterNot { isUrlHost(it.host) }.map { it.spec }
      else
        [overrideAuthority].filter { '_' in it }
    if (unchecked.isNotEmpty())
      logger.warn {
        "The agent can't connect with TLS to a proxy called ${unchecked.joinToString()}: no certificate can be " +
          "checked for such a name. Set agent.tls.overrideAuthority to a name without an underscore that the proxy's " +
          "certificate has."
      }
  }

  // Warns of an agent without TLS that sends a token, or whose settings read as if it had TLS: any of [givenProxies]
  // given with https://, a scheme that is dropped.
  private fun warnOfPlaintext(
    givenProxies: String,
    defaultPort: Int,
  ) {
    val howToUseTls =
      "Set trustCertCollectionFilePath or trustCertCollectionPem to use TLS, or tls.enabled for a proxy certificate " +
        "the JVM trusts."
    if (agentToken.isNotEmpty())
      logger.warn {
        "agentToken is configured but TLS is not -- the token is sent to the proxy in cleartext and can be " +
          "captured by anyone who can observe the traffic. $howToUseTls"
      }
    val proxies = givenProxies.split(',').map { it.trim() }
    val httpsProxies = proxies.filter { it.startsWith(HTTPS_PREFIX, ignoreCase = true) }
    if (httpsProxies.isNotEmpty())
      logger.warn {
        "The agent connects in plaintext to ${httpsProxies.joinToString { parseEndpoint(it, defaultPort).spec }}: " +
          "https:// doesn't turn TLS on. $howToUseTls"
      }
  }

  private fun assignDashboardConfigVals(dashboard: ConfigVals.Agent.Dashboard) {
    with(dashboard) {
      assignDashboardOptions(
        "agent",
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
      // At 0 no path would keep a scrape, so every path's history strip and Recent scrapes would stay empty, and the
      // activity feed would keep no line; a negative size can't even build a path's ring, which would fail its scrapes
      // once recording. The agent keeps both for a proxy's view of its dashboard too, which it sends at the refresh
      // interval, a wait of 0 returning at once, spinning a thread, as the push loop's would.
      if (dashboardEnabled || showOnProxy) {
        logger.requirePositive("dashboard.refreshIntervalSecs", refreshIntervalSecs)
        logger.requirePositive("dashboard.pathHistorySize", pathHistorySize)
        logger.requirePositive("dashboard.activityLogSize", activityLogSize)
      }
    }
  }

  // Takes the endpoints [given], as proxyHostnameSpec has them.
  private fun assignProxyHostname(
    given: String,
    proxy: ConfigVals.Agent.Proxy,
  ) {
    // Parse the value used eagerly, so a malformed endpoint fails at startup with a clear message rather than surfacing
    // later as a connect failure that rotation would paper over by moving to the next endpoint. Written back with
    // agent.proxy.port as the default, so a host-only entry from --proxy or PROXY_HOSTNAME gets the configured port
    // rather than the 50051 AgentGrpcService would otherwise apply.
    val endpoints = parseEndpointList(given, proxy.port)
    proxyHostname = endpoints.joinToString(",") { it.spec }
    val failoverSuffix =
      if (endpoints.size == 1) "" else " (${endpoints.size} failover endpoints, tried in order)"
    logger.info { "proxyHostname: $proxyHostname$failoverSuffix" }
    if ('@' in given)
      logger.warn {
        "The login in a proxy's address isn't used. Set agent.agentToken to the token the proxy asks for, if it does."
      }
    httpProxies = HttpConnectProxy.byEndpoint(endpoints, proxy.httpProxy, System::getenv)
    logger.info { "httpProxy: ${httpProxyDesc ?: "(none)"}" }
  }

  // The proxy path the agent serves its own metrics at, in-process, without a leading slash, as the proxy serves it,
  // and its labels. AgentPathManager adds it to the agent's paths and checks it with them. A slash alone is refused
  // here, as it would leave no path, which reads as none, and so is a path of more than one segment, which the proxy
  // refuses: "//" left "/" here, which the path's check dropped as no path, so the agent collected its metrics for a
  // path it never registered (November 26 #11).
  private fun assignMetricsProxyPath(metrics: ConfigVals.Agent.Metrics) {
    val given = resolveStringOption(metricsProxyPath, METRICS_PROXY_PATH, metrics.proxyPath).trim()
    metricsProxyPath = given.removePrefix("/")
    require(given.isEmpty() || metricsProxyPath.isNotEmpty()) {
      "metricsProxyPath must name a path, not only a slash; leave it empty for none"
    }
    val problem = segmentProblem(metricsProxyPath)
    require(problem == null) { "metricsProxyPath '${shownValue(given)}' is one the proxy refuses: $problem" }
    metricsProxyPathLabels = metrics.proxyPathLabels
    logger.info { "metricsProxyPath: ${shownValue(metricsProxyPath.ifEmpty { "(none)" })}" }
    if (metricsProxyPath.isEmpty() && metricsProxyPathLabels.filterNot { it.isWhitespace() } != "{}")
      logger.warn { "agent.metrics.proxyPathLabels is set without agent.metrics.proxyPath, so it does nothing" }
  }

  private fun assignScrapeConfigVals(agentConfigVals: ConfigVals.Agent) {
    scrapeTimeoutSecs = resolveIntOption(scrapeTimeoutSecs, SCRAPE_TIMEOUT_SECS, agentConfigVals.scrapeTimeoutSecs)
    require(scrapeTimeoutSecs > 0) { "scrapeTimeoutSecs must be > 0: $scrapeTimeoutSecs" }
    logger.info { "scrapeTimeoutSecs: ${scrapeTimeoutSecs.seconds}" }

    scrapeMaxRetries = resolveIntOption(scrapeMaxRetries, SCRAPE_MAX_RETRIES, agentConfigVals.scrapeMaxRetries)
    logger.info { "scrapeMaxRetries: $scrapeMaxRetries" }

    chunkContentSizeKbs =
      resolveIntOption(chunkContentSizeKbs, CHUNK_CONTENT_SIZE_KBS, agentConfigVals.chunkContentSizeKbs)
    logger.requirePositive("chunkContentSizeKbs", chunkContentSizeKbs)
    // Derive the byte value once into the runtime field. A chunk travels as one gRPC message, so it must fit the
    // proxy's inbound limit; computed as a Long so a huge KB value cannot overflow past the check.
    val chunkSizeAsBytes = chunkContentSizeKbs.toLong() * 1024
    require(chunkSizeAsBytes <= MAX_GRPC_PAYLOAD_BYTES) {
      "chunkContentSizeKbs value $chunkContentSizeKbs is too large (max: ${MAX_GRPC_PAYLOAD_BYTES / 1024})"
    }
    chunkContentSizeBytes = chunkSizeAsBytes.toInt()
    logger.info { "chunkContentSizeBytes: $chunkContentSizeBytes" }

    minGzipSizeBytes = resolveIntOption(minGzipSizeBytes, MIN_GZIP_SIZE_BYTES, agentConfigVals.minGzipSizeBytes)
    // 0 is valid (gzip every non-empty payload); a negative threshold would gzip everything (finding 11).
    require(minGzipSizeBytes >= 0) { "minGzipSizeBytes must be >= 0: $minGzipSizeBytes" }
    // A scrape at or below this size is sent unzipped as one message, so it has the same bound as a chunk.
    require(minGzipSizeBytes <= MAX_GRPC_PAYLOAD_BYTES) {
      "minGzipSizeBytes value $minGzipSizeBytes is too large (max: $MAX_GRPC_PAYLOAD_BYTES)"
    }
    logger.info { "minGzipSizeBytes: $minGzipSizeBytes" }
  }

  private fun assignHttpClientConfigVals(http: ConfigVals.Agent.Http) {
    assignHttpsTrustConfigVals(http)

    maxConcurrentHttpClients =
      resolveIntOption(maxConcurrentHttpClients, MAX_CONCURRENT_CLIENTS, http.maxConcurrentClients)
    logger.requirePositive("http.maxConcurrentClients", maxConcurrentHttpClients)

    assignDeprecatedClientTimeout(http)

    // No env var for this one: --max_content_length_mbytes, else the config value.
    if (maxContentLengthMBytes == -1)
      maxContentLengthMBytes = http.maxContentLengthMBytes
    logger.requirePositive("http.maxContentLengthMBytes", maxContentLengthMBytes)

    maxCacheSize = resolveIntOption(maxCacheSize, MAX_CLIENT_CACHE_SIZE, http.clientCache.maxSize)
    logger.requirePositive("http.clientCache.maxSize", maxCacheSize)

    maxCacheAgeMins = resolveIntOption(maxCacheAgeMins, MAX_CLIENT_CACHE_AGE_MINS, http.clientCache.maxAgeMins)
    logger.requirePositive("http.clientCache.maxAgeMins", maxCacheAgeMins)

    maxCacheIdleMins = resolveIntOption(maxCacheIdleMins, MAX_CLIENT_CACHE_IDLE_MINS, http.clientCache.maxIdleMins)
    logger.requirePositive("http.clientCache.maxIdleMins", maxCacheIdleMins)

    cacheCleanupIntervalMins =
      resolveIntOption(
        cacheCleanupIntervalMins,
        CLIENT_CACHE_CLEANUP_INTERVAL_MINS,
        http.clientCache.cleanupIntervalMins,
      )
    logger.requirePositive("http.clientCache.cleanupIntervalMins", cacheCleanupIntervalMins)
  }

  private fun assignHttpsTrustConfigVals(http: ConfigVals.Agent.Http) {
    trustAllX509Certificates =
      resolveBooleanOption(
        trustAllX509Certificates,
        TRUST_ALL_X509_CERTIFICATES,
        http.enableTrustAllX509Certificates,
        "--trust_all_x509",
      )
    logger.info { "http.trustAllX509Certificates: $trustAllX509Certificates" }
    if (trustAllX509Certificates) {
      logger.warn {
        "X.509 certificate verification is disabled -- ALL certificates will be trusted. " +
          "Do not use this in production."
      }
    }

    httpsTrustStorePath = resolveStringOption(httpsTrustStorePath, HTTPS_TRUST_STORE_PATH, http.trustStorePath)
    httpsTrustStorePassword =
      resolveStringOption(httpsTrustStorePassword, HTTPS_TRUST_STORE_PASSWORD, http.trustStorePassword)
    // The path is safe to log; the password must never be logged.
    logger.info { "http.trustStorePath: ${httpsTrustStorePath.ifEmpty { "(JDK default)" }}" }
    // The trust-all-shadows-trust-store precedence is enforced in
    // AgentHttpService.resolveHttpsTrustManager; this only warns that the store won't take effect.
    if (trustAllX509Certificates && httpsTrustStorePath.isNotEmpty())
      logger.warn { "http.trustStorePath is ignored because trustAllX509Certificates is enabled" }
  }

  private fun assignGrpcConfigVals(grpc: ConfigVals.Agent.Grpc) {
    keepAliveWithoutCalls =
      resolveBooleanOption(
        keepAliveWithoutCalls,
        KEEPALIVE_WITHOUT_CALLS,
        grpc.keepAliveWithoutCalls,
        "--keepalive_without_calls",
      )
    logger.info { "grpc.keepAliveWithoutCalls: $keepAliveWithoutCalls" }

    unaryDeadlineSecs = resolveIntOption(unaryDeadlineSecs, UNARY_DEADLINE_SECS, grpc.unaryDeadlineSecs)
    logger.info { "grpc.unaryDeadlineSecs: $unaryDeadlineSecs" }
  }

  // Still resolved, for callers that read it, though it sets nothing. The flag's -1 and the variable's absence mean
  // it's unset.
  @Suppress("DEPRECATION") // httpClientTimeoutSecs and CLIENT_TIMEOUT_SECS
  private fun assignDeprecatedClientTimeout(http: ConfigVals.Agent.Http) {
    warnIfTimeoutSet(
      path = "agent.http.clientTimeoutSecs",
      setOutsideConfig = httpClientTimeoutSecs != -1 || System.getenv(CLIENT_TIMEOUT_SECS.name) != null,
    )
    httpClientTimeoutSecs = resolveIntOption(httpClientTimeoutSecs, CLIENT_TIMEOUT_SECS, http.clientTimeoutSecs)
  }

  // Each scrape sets its own timeout (AgentHttpService.scrapeTimeout), so a client timeout set anywhere is only
  // warned of.
  private fun warnIfTimeoutSet(
    path: String,
    setOutsideConfig: Boolean = false,
  ) {
    if (setOutsideConfig || configSets(path))
      logger.warn {
        "$path is deprecated and has no effect: each scrape's timeout is agent.scrapeTimeoutSecs, or " +
          "Prometheus's scrape timeout when that's shorter"
      }
  }

  // Config-only values (no CLI flag or env var), checked to fail fast at startup.
  private fun validateInternalConfigVals(internal: ConfigVals.Agent.Internal) {
    warnIfTimeoutSet(path = "agent.internal.cioTimeoutSecs")

    // heartbeatCheckPauseMillis is the poll interval of the keepalive loops in Agent.sendHeartBeats and
    // Agent.awaitDisconnectWithoutHeartBeat (heartbeat enabled and disabled). delay() returns immediately for
    // a non-positive duration, and neither loop condition suspends, so 0 spins without ever reaching
    // a cancellation check and pins an IO thread for the connection's lifetime.
    logger.requirePositive("agent.internal.heartbeatCheckPauseMillis", internal.heartbeatCheckPauseMillis)
    logger.requireSampleRate("agent.internal.zipkin.sampleRate", internal.zipkin.sampleRate)
    requireServiceName("agent.internal.zipkin.serviceName", internal.zipkin.serviceName, internal.zipkin.enabled)

    val inactivityVal = internal.heartbeatMaxInactivitySecs
    logger.info { "agent.internal.heartbeatMaxInactivitySecs: $inactivityVal" }

    // reconnectPauseSecs feeds RateLimiter.create(1.0 / reconnectPauseSecs) in Agent: 0 yields an
    // infinite rate (hot reconnect loop) and a negative value an opaque Guava IAE at startup (finding 11).
    logger.requirePositive("agent.internal.reconnectPauseSecs", internal.reconnectPauseSecs)

    // rejectedPathRetrySecs paces Agent.retryRejectedStaticPathsForConnection's retry loop, and is the
    // base of AgentPathManager's retry backoff; a non-positive value would spin that loop for the connection's
    // lifetime.
    logger.requirePositive("agent.internal.rejectedPathRetrySecs", internal.rejectedPathRetrySecs)

    // rejectedPathRetryMaxSecs caps that backoff (see AgentPathManager); a cap of zero or less has no meaning.
    logger.requirePositive("agent.internal.rejectedPathRetryMaxSecs", internal.rejectedPathRetryMaxSecs)

    // scrapeRequestBacklogUnhealthySize is the backlog at which the health check turns unhealthy, so at zero or
    // less it would report an agent with nothing waiting as unhealthy from startup (finding 11).
    logger.requirePositive(
      "agent.internal.scrapeRequestBacklogUnhealthySize",
      internal.scrapeRequestBacklogUnhealthySize,
    )
  }

  // Discovery misconfig fails fast like the other config-only values: an empty file path would
  // silently discover nothing, and a non-positive interval would turn the reconcile loop into a hot spin.
  private fun validateDiscoveryConfigVals(discovery: ConfigVals.Agent.Discovery) {
    if (!discovery.enabled)
      return
    require(discovery.file.path.isNotEmpty()) {
      "agent.discovery.file.path must be set when agent.discovery.enabled is true"
    }
    logger.info { "agent.discovery.file.path: ${discovery.file.path}" }
    logger.requirePositive("agent.discovery.reconcileIntervalSecs", discovery.reconcileIntervalSecs)
  }

  internal companion object {
    private val logger = logger {}

    // Default port for a proxy endpoint that does not carry one. Lives here rather than in
    // AgentGrpcService because defaults are an options concern, and AgentGrpcService already depends on
    // AgentOptions -- the reverse import would have the public options type reaching into the internals
    // of the gRPC client it configures.
    internal const val DEFAULT_GRPC_PORT = 50051

    // The proxy's inbound message limit, gRPC's default of 4 MiB, less 64 KiB for the fields around the payload. A
    // chunk, or an unzipped scrape at or below minGzipSizeBytes, travels as a single message; one past the limit ends
    // the agent's write stream and drops every in-flight result on that connection.
    internal const val MAX_GRPC_PAYLOAD_BYTES = MAX_INBOUND_MESSAGE_BYTES - 64 * 1024

    /**
     * The proxy endpoints the agent dials, before they're parsed: [cliValue] (`--proxy`) when given, else [envValue]
     * (`PROXY_HOSTNAME`, as `EnvVars.valueIn` reads it) when it's set, else the config's `agent.proxy.endpoints`, or,
     * when that's empty, its `agent.proxy.hostname`. The two aren't merged: with the hostname put in front of the
     * endpoints, an agent whose config sets both would dial a proxy its operator meant the endpoints to replace.
     *
     * The config's entries are checked only when they're the value used, so a malformed or blank one doesn't fail an
     * agent that `--proxy` or `PROXY_HOSTNAME` points elsewhere (November #10). A blank `PROXY_HOSTNAME`, as Compose's
     * `${PROXY_HOSTNAME}` gives with nothing exported, comes as null, naming no proxy, as it does for
     * [EmbeddedAgentConfig.namesProxy]: as an empty list of endpoints, it failed an agent whose config named one
     * (December 16 review, #46). Takes the env var's value as an argument, since a test can't set one in-process.
     */
    internal fun proxyHostnameSpec(
      cliValue: String,
      envValue: String?,
      proxy: ConfigVals.Agent.Proxy,
    ): String =
      cliValue.ifEmpty {
        envValue ?: proxy.endpoints
          .onEach { require(it.isNotBlank()) { "agent.proxy.endpoints has a blank entry" } }
          .ifEmpty { [proxy.hostname] }
          .joinToString(",")
      }
  }
}

@file:Suppress("UndocumentedPublicFunction")

package io.prometheus.common

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import java.lang.System.getenv

/**
 * Environment variables recognized by the Proxy and Agent processes.
 *
 * Values are resolved with the precedence: CLI argument → environment variable → config file → built-in default.
 * Use [getEnv] to read a variable with a typed default; missing values fall through to the supplied default,
 * and malformed numeric or boolean values raise [IllegalArgumentException].
 *
 * A variable set to the empty string is set, not missing, as a `${?VAR}` substitution in the config reads it. A string
 * variable's empty value replaces the config's: an empty [DASHBOARD_PASSWORD] turns the dashboard's login off, and an
 * empty [AGENT_TOKEN] sets no token, even where the config sets one. An empty number or boolean is malformed. Unset a
 * variable to have the config's value apply. The two exceptions are read as unset when they're blank:
 * [PROXY_HOSTNAME], as `EmbeddedAgentConfig.namesProxy` reads it, since an empty list names no proxy to connect to, and
 * [DASHBOARD_USERNAME], since an empty username is one the login refuses.
 *
 * The five ports, [PROXY_PORT], [AGENT_PORT], [DASHBOARD_PORT], [METRICS_PORT], and [ADMIN_PORT], are read as unset,
 * with a line in the log, when they hold an address such as `tcp://10.96.31.119:80`, which Kubernetes gives them in
 * every pod of a namespace that has a Service named `proxy`, `agent`, `dashboard`, `metrics`, or `admin`.
 */
enum class EnvVars(
  // Whether a blank value counts as unset, as the class's KDoc says of the two that do
  private val blankIsUnset: Boolean = false,
  // Whether a Service's address counts as unset, as the class's KDoc says of the ports
  private val serviceLinkIsUnset: Boolean = false,
) {
  // ---- Proxy ----

  /** Path or URL to the Proxy HOCON config file. Equivalent to the `--config`/`-c` CLI flag. */
  PROXY_CONFIG,

  /** TCP port the Proxy serves proxied scrape requests on (the port Prometheus connects to). Default `8080`. */
  PROXY_PORT(serviceLinkIsUnset = true),

  /** TCP port the Proxy listens on for incoming gRPC connections from agents. Default `50051`. */
  AGENT_PORT(serviceLinkIsUnset = true),

  /**
   * Enable Prometheus HTTP service-discovery on the Proxy. When `true` the Proxy serves a discovery document
   * listing currently registered agent paths. Default `false`.
   */
  SD_ENABLED,

  /** HTTP path the Proxy exposes the service-discovery document on (relative to the Proxy HTTP port). */
  SD_PATH,

  /**
   * Service-discovery target: where Prometheus scrapes the advertised paths. `host:port`, default `localhost:8080`, or
   * an `http` or `https` URL, split into the target, a `__scheme__` label, and a `__metrics_path__` prefix. It can't
   * have user info, a query, or a fragment, and with service discovery on, a value that doesn't parse fails startup.
   */
  SD_TARGET_PREFIX,

  /** Enables the proxy's or the agent's dashboard, on its own port. Default `false`. */
  DASHBOARD_ENABLED,

  /** Listen port for the proxy's or the agent's dashboard. Default `8094` for the proxy, `8095` for the agent. */
  DASHBOARD_PORT(serviceLinkIsUnset = true),

  /** Base HTTP path the operational dashboard is served from. Default `dashboard`. */
  DASHBOARD_PATH,

  /** Listen address for the proxy's or the agent's dashboard. Default `0.0.0.0`. */
  DASHBOARD_HOST,

  /**
   * The username of the dashboard's login, which [DASHBOARD_PASSWORD] turns on. Default `admin`. Unlike most
   * variables, a blank value counts as unset, leaving the config's `dashboard.username` in place.
   */
  DASHBOARD_USERNAME(blankIsUnset = true),

  /**
   * Requires a login to the proxy's or the agent's dashboard, [DASHBOARD_USERNAME] and this password, from its login
   * page or, from a script, as HTTP Basic Auth. Empty, the default, leaves the dashboard open. Never logged.
   */
  DASHBOARD_PASSWORD,

  /** Disable the Proxy's gRPC server reflection service. Default `true` (disabled); `false` enables it. */
  REFLECTION_DISABLED,

  /** gRPC handshake timeout for the Proxy server, in seconds. `-1` uses the gRPC default. */
  HANDSHAKE_TIMEOUT_SECS,

  /** If `true`, allow gRPC keepalive pings from agents even when no RPCs are in-flight. Default `false`. */
  PERMIT_KEEPALIVE_WITHOUT_CALLS,

  /** Minimum interval the Proxy will accept gRPC keepalive pings from agents, in seconds. */
  PERMIT_KEEPALIVE_TIME_SECS,

  /** gRPC server `MAX_CONNECTION_IDLE` in seconds — idle connections are closed after this period. `-1` disables. */
  MAX_CONNECTION_IDLE_SECS,

  /** gRPC server `MAX_CONNECTION_AGE` in seconds — connections older than this are gracefully closed. `-1` disables. */
  MAX_CONNECTION_AGE_SECS,

  /** Grace period after [MAX_CONNECTION_AGE_SECS] before forced close, in seconds. `-1` disables. */
  MAX_CONNECTION_AGE_GRACE_SECS,

  /**
   * Proxy log level: one of `trace`, `debug`, `info`, `warn`, `error`, `off`.
   * Empty leaves the configured level unchanged.
   */
  PROXY_LOG_LEVEL,

  // ---- Agent ----

  /** Path or URL to the Agent HOCON config file. Equivalent to the `--config`/`-c` CLI flag. */
  AGENT_CONFIG,

  /**
   * Hostname (or `host:port`) of the Proxy the Agent should connect to, or a comma-separated list of them, which the
   * Agent fails over through in order. Unlike most variables, a blank value counts as unset, leaving the config's
   * `agent.proxy.endpoints` or `agent.proxy.hostname` in place.
   */
  PROXY_HOSTNAME(blankIsUnset = true),

  /** Friendly name for this Agent reported in metrics and logs. */
  AGENT_NAME,

  /**
   * Run the Agent in *consolidated* mode, allowing multiple agents to register the same path for redundancy.
   * Default `false`.
   */
  CONSOLIDATED,

  /** Per-scrape timeout when the Agent fetches the underlying metrics endpoint, in seconds. */
  SCRAPE_TIMEOUT_SECS,

  /** Maximum number of retries the Agent attempts on a failed scrape before giving up. `0` disables retries. */
  SCRAPE_MAX_RETRIES,

  /**
   * Size at or above which a gzipped scrape response is split into chunked gRPC messages, in kilobytes.
   * Also doubles as the chunk buffer size. Default `32`.
   */
  CHUNK_CONTENT_SIZE_KBS,

  /** Scrape responses larger than this size are gzipped before being streamed to the Proxy, in bytes. */
  MIN_GZIP_SIZE_BYTES,

  /**
   * Disable X.509 certificate verification for HTTPS scrape targets. Insecure — only enable for self-signed
   * internal endpoints. Default `false`.
   */
  TRUST_ALL_X509_CERTIFICATES,

  /**
   * Path to a JKS/PKCS12 trust store used to verify HTTPS scrape targets signed by a custom/private CA.
   * Empty (default) uses the JDK default trust store. Ignored when [TRUST_ALL_X509_CERTIFICATES] is enabled.
   */
  HTTPS_TRUST_STORE_PATH,

  /** Password for the trust store named by [HTTPS_TRUST_STORE_PATH]. Empty if the store has no password. */
  HTTPS_TRUST_STORE_PASSWORD,

  /** Maximum number of concurrent HTTP scrape requests the Agent will issue. */
  MAX_CONCURRENT_CLIENTS,

  /** Still read, and the agent warns when it's set. */
  @Deprecated("Has no effect: each scrape's timeout is SCRAPE_TIMEOUT_SECS's, or Prometheus's when shorter")
  CLIENT_TIMEOUT_SECS,

  /** Maximum number of pooled HTTP clients the Agent caches (keyed by auth credentials). */
  MAX_CLIENT_CACHE_SIZE,

  /** Maximum age before a cached HTTP client is evicted, in minutes. */
  MAX_CLIENT_CACHE_AGE_MINS,

  /** Maximum idle time before a cached HTTP client is evicted, in minutes. */
  MAX_CLIENT_CACHE_IDLE_MINS,

  /** Interval between HTTP-client-cache cleanup sweeps, in minutes. */
  CLIENT_CACHE_CLEANUP_INTERVAL_MINS,

  /** If `true`, the Agent sends gRPC keepalive pings even when no RPCs are in-flight. Default `false`. */
  KEEPALIVE_WITHOUT_CALLS,

  /** Per-call deadline applied to unary gRPC calls from the Agent to the Proxy, in seconds. */
  UNARY_DEADLINE_SECS,

  /**
   * The Proxy path the Agent serves its own metrics at, read in-process, with no metrics port: the `agent_*` metrics,
   * and, for a standalone Agent, the JVM metrics its `agent.metrics` export settings turn on. Empty (default) serves
   * none.
   */
  METRICS_PROXY_PATH,

  /**
   * Agent log level: one of `trace`, `debug`, `info`, `warn`, `error`, `off`.
   * Empty leaves the configured level unchanged.
   */
  AGENT_LOG_LEVEL,

  // ---- Common (apply to both Proxy and Agent) ----

  /**
   * Pre-shared authentication token for Agent-to-Proxy gRPC connections. The Proxy rejects any agent RPC whose
   * token does not match; the Agent presents this value as a metadata header on every call. Both sides must share
   * the same value. Empty (default) disables token authentication and preserves the open behavior.
   */
  AGENT_TOKEN,

  /** Enable the `/debug` admin servlet on whichever process this variable is read by. Default `false`. */
  DEBUG_ENABLED,

  /** Enable the Prometheus metrics endpoint on this process. Default `false`. */
  METRICS_ENABLED,

  /** Listen port for this process's Prometheus metrics endpoint. */
  METRICS_PORT(serviceLinkIsUnset = true),

  /** Listen address for this process's Prometheus metrics endpoint. Default `0.0.0.0`. */
  METRICS_HOST,

  /** Enable the admin servlets (ping, version, healthcheck, threaddump) on this process. Default `false`. */
  ADMIN_ENABLED,

  /** Listen port for this process's admin servlets. */
  ADMIN_PORT(serviceLinkIsUnset = true),

  /** Listen address for this process's admin servlets. Default `0.0.0.0`. */
  ADMIN_HOST,

  /**
   * Disable the gRPC transport filter, with which the Proxy tracks each Agent by its connection. Set `true` when
   * running behind an L7 reverse proxy (e.g. nginx), which relays the Agents' calls over connections of its own; the
   * Proxy then learns an Agent has gone when its request stream ends. Default `false`.
   */
  TRANSPORT_FILTER_DISABLED,

  /**
   * Filesystem path to the TLS certificate chain file (PEM). Empty leaves the Proxy's gRPC port in plaintext; the Agent
   * still uses TLS when given a trust collection.
   */
  CERT_CHAIN_FILE_PATH,

  /**
   * Filesystem path to the TLS private key file (PEM). Empty leaves the Proxy's gRPC port in plaintext; the Agent still
   * uses TLS when given a trust collection.
   */
  PRIVATE_KEY_FILE_PATH,

  /** Filesystem path to the trust-store certificate collection (PEM) used to validate the peer. */
  TRUST_CERT_COLLECTION_FILE_PATH,

  /**
   * The TLS certificate chain itself, as PEM or the base64 of the PEM, in place of [CERT_CHAIN_FILE_PATH], for a
   * platform that passes secrets as environment variables rather than files. Set one of the two, not both.
   */
  CERT_CHAIN_PEM,

  /**
   * The TLS private key itself, as PEM or the base64 of the PEM, in place of [PRIVATE_KEY_FILE_PATH]. Set one of the
   * two, not both.
   */
  PRIVATE_KEY_PEM,

  /**
   * The trust-store certificate collection itself, as PEM or the base64 of the PEM, in place of
   * [TRUST_CERT_COLLECTION_FILE_PATH]. Set one of the two, not both.
   */
  TRUST_CERT_COLLECTION_PEM,

  /**
   * `true` connects the Agent to the Proxy over TLS with no certificate set, trusting the Proxy's certificate by the
   * JVM's trust store. A trust collection or a client certificate turns TLS on without it. Agent only; default `false`.
   */
  TLS_ENABLED,

  /**
   * TLS authority override for the Agent's gRPC channel.
   * Useful when the Proxy hostname does not match its certificate SAN.
   */
  OVERRIDE_AUTHORITY,

  /** gRPC keepalive ping interval, in seconds. `-1` uses the gRPC default. */
  KEEPALIVE_TIME_SECS,

  /** gRPC keepalive ping timeout, in seconds. `-1` uses the gRPC default. */
  KEEPALIVE_TIMEOUT_SECS,
  ;

  fun getEnv(defaultVal: String) = getEnv(defaultVal, ::getenv)

  fun getEnv(defaultVal: Boolean): Boolean = getEnv(defaultVal, ::getenv)

  fun getEnv(defaultVal: Int): Int = getEnv(defaultVal, ::getenv)

  fun getEnv(defaultVal: Long): Long = getEnv(defaultVal, ::getenv)

  // The typed reads of this variable as [env] gives it, for the options' resolution and the tests that give it an
  // environment, which a process can't set in-process.
  internal fun getEnv(
    defaultVal: String,
    env: (String) -> String?,
  ): String = valueIn(env) ?: defaultVal

  internal fun getEnv(
    defaultVal: Boolean,
    env: (String) -> String?,
  ): Boolean = valueIn(env)?.let { parseBooleanStrict(name, it) } ?: defaultVal

  internal fun getEnv(
    defaultVal: Int,
    env: (String) -> String?,
  ): Int = valueIn(env)?.let { parseIntStrict(name, it) } ?: defaultVal

  internal fun getEnv(
    defaultVal: Long,
    env: (String) -> String?,
  ): Long = valueIn(env)?.let { parseLongStrict(name, it) } ?: defaultVal

  // This variable's value as [env] gives it, `System::getenv` or a test's lookup, since a test can't set a variable
  // in-process: null when it's unset, or blank for one that reads a blank value as unset, [PROXY_HOSTNAME] and
  // [DASHBOARD_USERNAME], or a Service's address for a port. getEnv reads through it, so every reader agrees on the
  // rules.
  internal fun valueIn(env: (String) -> String?): String? =
    env(name)
      ?.takeUnless { blankIsUnset && it.isBlank() }
      ?.takeUnless { ignoresServiceLink(it) }

  // Whether this is a port variable whose [value] is a Service's address, which Kubernetes put there, not a port
  // someone chose. Logged, since the value is left out.
  private fun ignoresServiceLink(value: String): Boolean {
    val ignored = serviceLinkIsUnset && SERVICE_LINK_SCHEMES.any { value.startsWith(it) }
    if (ignored) {
      logger.info {
        "Ignoring $name=$value, which isn't a port number: Kubernetes sets it in each pod of a namespace that has a " +
          "Service named ${name.removeSuffix("_PORT").lowercase()}, unless the pod's spec has enableServiceLinks: false"
      }
    }
    return ignored
  }

  internal companion object {
    private val logger = logger {}

    // What the address Kubernetes puts in <SERVICE>_PORT begins with, by the protocol of the Service's first port
    private val SERVICE_LINK_SCHEMES: List<String> = ["tcp://", "udp://", "sctp://"]

    internal fun parseBooleanStrict(
      envName: String,
      value: String,
    ): Boolean =
      value.lowercase().toBooleanStrictOrNull()
        ?: throw IllegalArgumentException(
          "Environment variable $envName has invalid boolean value: '$value' (expected 'true' or 'false')",
        )

    internal fun parseIntStrict(
      envName: String,
      value: String,
    ): Int =
      value.toIntOrNull()
        ?: throw IllegalArgumentException("Environment variable $envName has invalid integer value: '$value'")

    internal fun parseLongStrict(
      envName: String,
      value: String,
    ): Long =
      value.toLongOrNull()
        ?: throw IllegalArgumentException("Environment variable $envName has invalid long value: '$value'")
  }
}

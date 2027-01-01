@file:Suppress("UndocumentedPublicFunction")

package io.prometheus.common

import com.beust.jcommander.DynamicParameter
import com.beust.jcommander.JCommander
import com.beust.jcommander.Parameter
import com.beust.jcommander.ParameterException
import com.google.common.net.InetAddresses
import com.pambrose.common.util.hostInfo
import com.pambrose.common.util.runCatchingCancellable
import com.pambrose.common.util.simpleClassName
import com.typesafe.config.Config
import com.typesafe.config.ConfigException
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigParseOptions
import com.typesafe.config.ConfigResolveOptions
import com.typesafe.config.ConfigSyntax
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.common.EnvVars.ADMIN_ENABLED
import io.prometheus.common.EnvVars.ADMIN_HOST
import io.prometheus.common.EnvVars.ADMIN_PORT
import io.prometheus.common.EnvVars.CERT_CHAIN_FILE_PATH
import io.prometheus.common.EnvVars.CERT_CHAIN_PEM
import io.prometheus.common.EnvVars.DASHBOARD_ENABLED
import io.prometheus.common.EnvVars.DASHBOARD_HOST
import io.prometheus.common.EnvVars.DASHBOARD_PASSWORD
import io.prometheus.common.EnvVars.DASHBOARD_PATH
import io.prometheus.common.EnvVars.DASHBOARD_PORT
import io.prometheus.common.EnvVars.DASHBOARD_USERNAME
import io.prometheus.common.EnvVars.DEBUG_ENABLED
import io.prometheus.common.EnvVars.KEEPALIVE_TIMEOUT_SECS
import io.prometheus.common.EnvVars.KEEPALIVE_TIME_SECS
import io.prometheus.common.EnvVars.METRICS_ENABLED
import io.prometheus.common.EnvVars.METRICS_HOST
import io.prometheus.common.EnvVars.METRICS_PORT
import io.prometheus.common.EnvVars.PRIVATE_KEY_FILE_PATH
import io.prometheus.common.EnvVars.PRIVATE_KEY_PEM
import io.prometheus.common.EnvVars.TRANSPORT_FILTER_DISABLED
import io.prometheus.common.EnvVars.TRUST_CERT_COLLECTION_FILE_PATH
import io.prometheus.common.EnvVars.TRUST_CERT_COLLECTION_PEM
import io.prometheus.common.Utils.sanitizeUrlsInText
import io.prometheus.common.dashboard.DashboardLogin
import io.prometheus.common.dashboard.DashboardServer
import io.prometheus.common.dashboard.TrustedProxies
import org.slf4j.Logger.ROOT_LOGGER_NAME
import java.io.File
import java.io.FileNotFoundException
import kotlin.system.exitProcess

/**
 * Requires [value] to be positive, then logs it as `name: value` on this logger, so each options class keeps its own
 * log category.
 */
internal fun KLogger.requirePositive(
  name: String,
  value: Int,
) {
  require(value > 0) { "$name must be > 0: $value" }
  info { "$name: $value" }
}

/**
 * Requires [value], a Zipkin sample rate, to be 0 or from 0.01 to 1, then logs it as `name: value`. Checked here, at
 * startup, since tracing is built only on the first traced call.
 */
internal fun KLogger.requireSampleRate(
  name: String,
  value: Double,
) {
  require(value == 0.0 || value in MIN_SAMPLE_RATE..1.0) { "$name must be 0, or from 0.01 to 1: $value" }
  info { "$name: $value" }
}

private const val MIN_SAMPLE_RATE = 0.01

/**
 * Requires [value], the service name spans are reported under, when [tracing] is on. Brave refuses an empty one, but
 * only as tracing is built, on the first traced call, which failed every call between the agent and the proxy, whatever
 * the sample rate. It takes a blank one, so only an empty one is refused here.
 */
internal fun requireServiceName(
  name: String,
  value: String,
  tracing: Boolean,
) = require(!tracing || value.isNotEmpty()) { "$name must not be empty while tracing is on" }

/**
 * Requires [value], a gRPC timeout or keepalive setting or the scrape port's idle timeout, to be -1 or positive, then
 * logs it as `name: value`. -1 is the sentinel that keeps the built-in default, gRPC's (the `> -1L` guards in
 * ProxyGrpcService and AgentGrpcService rely on it) or ProxyHttpService's, and is logged as
 * `name: default ([default])`. Any other non-positive value would surface as an opaque gRPC builder exception at
 * startup or, as the idle timeout, make the scrape port close every connection unanswered (November #1).
 */
internal fun KLogger.requireDefaultOrPositive(
  name: String,
  value: Long,
  default: String,
) {
  require(value == -1L || value > 0L) { "$name must be -1 (default) or > 0: $value" }
  info { "$name: ${if (value == -1L) "default ($default)" else value}" }
}

/**
 * Whether [path] can be a dashboard's base path: slashes alone, or none, the root, or segments, between slashes, of
 * letters, digits, `-`, `.`, `_`, and `~`, none of them `.` or `..`. The path goes unescaped into each page's links,
 * scripts, and style block, and the session cookie's `Path`, so it holds only what a URL path needs no escaping for
 * (December 4 audit, #36).
 */
internal fun isDashboardPath(path: String): Boolean {
  val trimmed = path.trim('/')
  return trimmed.isEmpty() || trimmed.split('/').all { DASHBOARD_PATH_SEGMENT.matches(it) && it != "." && it != ".." }
}

private val DASHBOARD_PATH_SEGMENT = Regex("[A-Za-z0-9._~-]+")

/**
 * What [io.prometheus.proxy.ProxyOptions] and [io.prometheus.agent.AgentOptions] share: parsing the command line with
 * JCommander, loading the HOCON config from a file or URL, or one a host built in memory, with `-D` options set over
 * it, and the settings both have, for TLS, gRPC keepalive, the admin endpoints, the metrics endpoint, and the log
 * level. Each setting is resolved from its command-line option, then its environment variable, then the config, then
 * the built-in default.
 */
abstract class BaseOptions protected constructor(
  private val progName: String,
  private val args: Array<String>,
  private val envConfig: String,
  // The config section this process reads, agent or proxy, whose keys it warns about when the schema doesn't declare
  // them (SettingsSchema).
  private val configSection: String,
  private val exitOnMissingConfig: Boolean = false,
  private val embedded: Boolean = false,
  // A config the host built in memory (Agent.startAsyncAgent(Config)), read in place of a config file or URL.
  private val suppliedConfig: Config? = null,
) {
  /**
   * Path or URL to the config file, HOCON unless its extension is `.json` (or `.jsn`) or `.properties` (or `.props`).
   * Accepts a local filesystem path, of any name, or an `http://`/`https://` URL. A path that names no file is a
   * basename, with `.conf`, `.json`, and `.properties` tried after it, so `agent` reads `agent.conf`.
   * Empty falls back to the env var named by the subclass-specific `envConfig` parameter
   * (`PROXY_CONFIG` for the Proxy, `AGENT_CONFIG` for the Agent).
   */
  @Parameter(names = ["-c", "--conf", "--config"], description = "Configuration file or url")
  private var configSource = ""

  /**
   * Enables the admin servlets (`/ping`, `/version`, `/healthcheck`, `/threaddump`) on this process.
   * Resolved from CLI → [ADMIN_ENABLED] env var → `<role>.admin.enabled` config (default `false`).
   */
  @Parameter(names = ["-r", "--admin"], description = "Admin servlets enabled")
  var adminEnabled = false
    private set

  /**
   * Listen port for this process's admin servlets.
   * `-1` means "fall back to [ADMIN_PORT] env var, then `<role>.admin.port` config (Proxy default `8092`,
   * Agent default `8093`)".
   */
  @Parameter(names = ["-i", "--admin_port"], description = "Admin servlets port")
  var adminPort: Int = -1
    private set

  /**
   * Address this process's admin servlets listen on. Empty means "fall back to [ADMIN_HOST] env var, then
   * `<role>.admin.host` config (default `0.0.0.0`)". The admin servlets have no authentication, and `/threaddump` shows
   * every thread's stack, so `127.0.0.1` keeps them reachable only from this host.
   */
  @Parameter(names = ["--admin_host"], description = "Admin servlets listen address")
  var adminHost = ""
    private set

  /**
   * Enables this process's Prometheus metrics endpoint.
   * Resolved from CLI → [METRICS_ENABLED] env var → `<role>.metrics.enabled` config (default `false`).
   */
  @Parameter(names = ["-e", "--metrics"], description = "Metrics enabled")
  var metricsEnabled = false
    private set

  /**
   * Listen port for this process's Prometheus metrics endpoint.
   * `-1` means "fall back to [METRICS_PORT] env var, then `<role>.metrics.port` config (Proxy default `8082`,
   * Agent default `8083`)".
   */
  @Parameter(names = ["-m", "--metrics_port"], description = "Metrics listen port")
  var metricsPort = -1
    private set

  /**
   * Address this process's Prometheus metrics endpoint listens on. Empty means "fall back to [METRICS_HOST] env var,
   * then `<role>.metrics.host` config (default `0.0.0.0`)". `127.0.0.1` keeps it reachable only from this host.
   */
  @Parameter(names = ["--metrics_host"], description = "Metrics listen address")
  var metricsHost = ""
    private set

  /**
   * Enables the `/debug` admin servlet on this process — exposes recent activity / scrape-request introspection.
   * Distinct from [DEBUG] (the servlet path constant). Resolved from CLI → [DEBUG_ENABLED] env var →
   * `<role>.admin.debugEnabled` config (default `false`).
   */
  @Parameter(names = ["-b", "--debug"], description = "Debug option enabled")
  var debugEnabled = false
    private set

  /**
   * Enables the operational dashboard, served from its **own** port ([dashboardPort]) rather than the admin port. Off
   * by default, matching the admin and metrics posture. Resolved from CLI → [DASHBOARD_ENABLED] env var →
   * `<role>.dashboard.enabled` config, where the role is `proxy` or `agent`.
   */
  @Parameter(names = ["--dashboard"], description = "Operational dashboard enabled")
  var dashboardEnabled = false
    protected set

  /**
   * TCP port the operational dashboard listens on. Deliberately separate from the admin port so the dashboard can
   * be firewalled independently of the k8s probe endpoints (`/ping`, `/healthcheck`).
   * `-1` means "fall back to [DASHBOARD_PORT] env var, then `<role>.dashboard.port` config (default `8094` for the
   * proxy, `8095` for the agent)".
   */
  @Parameter(names = ["--dashboard_port"], description = "Operational dashboard port")
  var dashboardPort: Int = -1
    protected set

  /**
   * Base HTTP path the operational dashboard is served from. Validated non-empty when [dashboardEnabled] is `true`.
   */
  @Parameter(names = ["--dashboard_path"], description = "Operational dashboard base path")
  var dashboardPath = ""
    protected set

  /**
   * Address the operational dashboard listens on. Empty means "fall back to [DASHBOARD_HOST] env var, then
   * `<role>.dashboard.host` config (default `0.0.0.0`)". Without a login the dashboard has no authentication, so
   * enabling it on a wildcard address logs a startup warning; `127.0.0.1` keeps it reachable only from this host.
   */
  @Parameter(names = ["--dashboard_host"], description = "Operational dashboard listen address")
  var dashboardHost = ""
    protected set

  // The login the dashboard requires, from its login page or as HTTP Basic Auth: <role>.dashboard.username (default
  // "admin") and password. A password turns it on; empty, the default, leaves the dashboard open. Each resolves from
  // its env var, then its setting, a blank DASHBOARD_USERNAME counting as unset (EnvVars.valueIn); there are no
  // command-line flags, since a command line shows in `ps`. The password is never logged.
  internal var dashboardUsername = ""
    private set

  internal var dashboardPassword = ""
    private set

  /** The login the dashboard requires, once a password turns it on; null leaves the dashboard open. */
  internal val dashboardLogin: DashboardLogin?
    get() = dashboardPassword.ifEmpty { null }?.let { DashboardLogin(dashboardUsername, it) }

  // The host names the dashboard answers to, from <role>.dashboard.allowedHosts, resolved at startup while the
  // dashboard is on (allowedHostsOf): with none listed and no login, this machine's own, so a page whose DNS name
  // rebinds to the dashboard's address can't read the open dashboard. Empty, which answers to any name, only a login
  // leaves. A list, so config-file only.
  internal var dashboardAllowedHosts: List<String> = []
    private set

  // The reverse proxies whose X-Forwarded-For names a dashboard client, <role>.dashboard.trustedProxies, parsed at
  // startup while the dashboard is on, so an entry that isn't an address or a range fails it. A list, so config-file
  // only. None, the default, makes every client its TCP peer.
  internal var dashboardTrustedProxies = TrustedProxies.NONE
    private set

  /**
   * Disables the gRPC transport filter, with which the proxy tracks each agent by its connection, creating its context
   * when the connection opens and removing it when the connection closes. Set when running behind an L7 reverse proxy
   * (e.g. nginx), which relays the agents' calls over connections of its own. With it off, the agent connects with
   * `connectAgentWithTransportFilterDisabled`, and the proxy learns an agent has gone when its request stream ends.
   *
   * Both `--tf-disabled` (current) and `--tf_disabled` (legacy typo) are accepted to preserve backwards
   * compatibility for existing deployments.
   */
  @Parameter(names = ["--tf-disabled", "--tf_disabled"], description = "Transport filter disabled")
  var transportFilterDisabled = false
    private set

  /**
   * Filesystem path to the TLS certificate chain (PEM). Must be paired with [privateKeyFilePath], or the key given as
   * PEM (`tls.privateKeyPem`); supplying one without the other is rejected by [validateTlsConfig]. Empty, with no
   * `tls.certChainPem` either, leaves the proxy's gRPC port in plaintext; the agent still uses TLS when it is given a
   * trust collection ([trustCertCollectionFilePath]). See also [isTlsEnabled].
   */
  @Parameter(names = ["-t", "--cert"], description = "Certificate chain file path")
  var certChainFilePath = ""
    private set

  /**
   * Filesystem path to the TLS private key (PEM) matching [certChainFilePath]. Must be paired with the certificate
   * chain, as a file or as PEM; supplying one without the other is rejected by [validateTlsConfig]. Empty, with no
   * `tls.privateKeyPem` either, leaves the proxy's gRPC port in plaintext; the agent still uses TLS when it is given a
   * trust collection.
   */
  @Parameter(names = ["-k", "--key"], description = "Private key file path")
  var privateKeyFilePath = ""
    private set

  /**
   * Filesystem path to the trust-store certificate collection (PEM) used to validate the peer's certificate.
   * Required for mTLS, as a file or as PEM (`tls.trustCertCollectionPem`); for one-way TLS the JDK default trust store
   * is used when neither is given.
   */
  @Parameter(names = ["-s", "--trust"], description = "Trust certificate collection file path")
  var trustCertCollectionFilePath = ""
    private set

  /**
   * gRPC keepalive ping interval, in seconds — how often this side sends a keepalive ping on an idle channel.
   * `-1L` means "fall back to [KEEPALIVE_TIME_SECS] env var, then `<role>.grpc.keepAliveTimeSecs` config;
   * `-1L` after resolution leaves the gRPC default in place".
   */
  @Parameter(names = ["--keepalive_time_secs"], description = "gRPC KeepAlive time (secs)")
  var keepAliveTimeSecs = -1L
    private set

  /**
   * gRPC keepalive ping timeout, in seconds — how long this side waits for a keepalive ack before considering
   * the connection dead.
   * `-1L` means "fall back to [KEEPALIVE_TIMEOUT_SECS] env var, then `<role>.grpc.keepAliveTimeoutSecs` config;
   * `-1L` after resolution leaves the gRPC default in place".
   */
  @Parameter(names = ["--keepalive_timeout_secs"], description = "gRPC KeepAlive timeout (secs)")
  var keepAliveTimeoutSecs = -1L
    private set

  /**
   * Log level for this process: one of `trace`, `debug`, `info`, `warn`, `error`, `off`.
   * Empty falls back to the role-specific env var ([io.prometheus.common.EnvVars.PROXY_LOG_LEVEL] or
   * [io.prometheus.common.EnvVars.AGENT_LOG_LEVEL]) and then `<role>.logLevel` config; if still empty, the logging
   * configuration's level stays: the standalone proxy and agent's `logback.xml` gives `info`, and an embedded agent's
   * loggers follow its application's logging configuration. It sets the level of the `io.prometheus` loggers, the
   * proxy's and the agent's own; a standalone process's `info` or quieter sets the root logger's too, so its libraries
   * are quieted with it, while an embedded agent never sets the root's, which is its application's. A library's DEBUG
   * or TRACE comes only from a Logback configuration: gRPC's and Ktor's log an agent's token and a target's
   * credentials there.
   *
   * Settable by subclasses (e.g. [io.prometheus.proxy.ProxyOptions], [io.prometheus.agent.AgentOptions])
   * during [assignConfigVals].
   */
  @Parameter(names = ["--log_level"], description = "Log level")
  var logLevel = ""
    protected set

  /**
   * When set, prints `name version (build-date)` to stdout and exits with code `0`. Not retained as state.
   * Embedded callers get a [ConfigLoadException] instead of the exit, so the host JVM survives.
   */
  @Parameter(names = ["-v", "--version"], description = "Print version info and exit")
  private var version = false

  /**
   * When set, JCommander prints the auto-generated usage banner to stdout and the process exits with code `0`.
   * Marked `help = true` so JCommander does not enforce required-parameter checks when this flag is present.
   * Embedded callers get a [ConfigLoadException] instead of the exit, so the host JVM survives.
   */
  @Parameter(names = ["-u", "--usage"], help = true)
  private var usage = false

  // The -D options, which JCommander puts in this map as it parses them. A var, since JCommander refuses a final field.
  @DynamicParameter(names = ["-D"], description = "Dynamic property assignment")
  private var dynamicParamsMap = LinkedHashMap<String, String>()

  /**
   * Dynamic HOCON property overrides accepted as `-Dkey=value` (multiple `-D` flags allowed), by key. Each pair is
   * merged into the resolved config with highest precedence over the loaded config file, its key read as a path and its
   * value as a string, as written, but for any surrounding double-quotes, which are stripped. Useful for one-off
   * overrides that don't have a dedicated flag. Read once, as the config loads.
   */
  val dynamicParams: Map<String, String>
    get() = dynamicParamsMap

  // The names of the options JCommander assigned, lowercased: from the command line, an @file it lists, or an argument
  // in quotes, which JCommander reads as the option.
  private var givenOptionNames: Set<String> = emptySet()

  private lateinit var config: Config

  // internal: the generated ConfigVals type is not part of the documented public API (finding 26).
  internal lateinit var configVals: ConfigVals
    private set

  // The TLS material given as PEM text, or the base64 of it (TlsMaterial.pemText), in place of the matching file path,
  // for a platform that passes secrets as environment variables. Each resolves from its env var, then the role's
  // `tls.*Pem` setting; there are no command-line flags, since a command line shows in `ps`. Never logged.
  internal var certChainPem = ""
    private set

  internal var privateKeyPem = ""
    private set

  internal var trustCertCollectionPem = ""
    private set

  /**
   * Whether a certificate chain and a private key are both given, as files or as PEM, which turns TLS on for the proxy.
   * The agent also uses TLS with only a trust collection or `agent.tls.enabled` (`AgentOptions.usesTls`).
   */
  val isTlsEnabled: Boolean
    get() = certChainSource.isGiven && privateKeySource.isGiven

  // Whether a trust collection is given, as a file or as PEM: required for mutual TLS, and on the agent it pins the
  // proxies it trusts.
  internal val hasTrustCertCollection: Boolean
    get() = trustCertCollectionSource.isGiven

  internal val certChainSource: TlsSource
    get() = TlsSource("certChain", certChainFilePath, certChainPem)

  internal val privateKeySource: TlsSource
    get() = TlsSource("privateKey", privateKeyFilePath, privateKeyPem)

  internal val trustCertCollectionSource: TlsSource
    get() = TlsSource("trustCertCollection", trustCertCollectionFilePath, trustCertCollectionPem)

  /**
   * Where the config was read from, for a dashboard's Settings view: in memory, for a config the host supplied; the
   * file or URL from `--config` or the role's env var, a URL's credentials and query values redacted, as every
   * message naming it is; or the built-in defaults, when neither names one.
   */
  internal val configShown: String
    get() {
      if (suppliedConfig != null)
        return "in memory"
      return when {
        configName.isBlank() -> "built-in defaults"
        configName.isUrlPrefix() -> ConfigUrlHandler.shownUrl(configName)
        else -> configName
      }
    }

  // The config file or URL to read: --config, or else the role's env var.
  private val configName: String
    get() = configSource.ifEmpty { System.getenv(envConfig).orEmpty() }

  // Whether the option [names] name was given, as JCommander parsed the arguments. The raw arguments, read in its
  // place, held neither an @file's options nor a quoted option as JCommander reads it, so a flag given either way lost
  // to its environment variable or the config (December 16 review, #50).
  private fun isOptionGiven(vararg names: String): Boolean = names.any { it.lowercase() in givenOptionNames }

  protected fun resolveBooleanOption(
    cliValue: Boolean,
    envVar: EnvVars,
    configDefault: Boolean,
    vararg cliNames: String,
  ): Boolean {
    val cliExplicitlySet = isOptionGiven(*cliNames)
    return resolveBoolean(cliValue, cliExplicitlySet, envVar.name, System.getenv(envVar.name), configDefault)
  }

  // An Int option's value: [cliValue] when given on the command line (-1 marks it unset), else [envVar], read through
  // [env], which a test gives, else [configDefault].
  internal fun resolveIntOption(
    cliValue: Int,
    envVar: EnvVars,
    configDefault: Int,
    env: (String) -> String? = System::getenv,
  ): Int = if (cliValue == -1) envVar.getEnv(configDefault, env) else cliValue

  // A Long option's value: [cliValue] when given on the command line (-1 marks it unset), else [envVar], read through
  // [env], else [configDefault].
  internal fun resolveLongOption(
    cliValue: Long,
    envVar: EnvVars,
    configDefault: Long,
    env: (String) -> String? = System::getenv,
  ): Long = if (cliValue == -1L) envVar.getEnv(configDefault, env) else cliValue

  // A String option's value: [cliValue] when given on the command line (empty marks it unset), else [envVar], read
  // through [env], else [configDefault].
  internal fun resolveStringOption(
    cliValue: String,
    envVar: EnvVars,
    configDefault: String,
    env: (String) -> String? = System::getenv,
  ): String = cliValue.ifEmpty { envVar.getEnv(configDefault, env) }

  // Whether the loaded config, a file or a -D property, sets [path], such as "agent.http.clientTimeoutSecs". A default
  // never counts: ConfigVals supplies those, so they aren't in the loaded config.
  protected fun configSets(path: String): Boolean = config.hasPath(path)

  protected fun validateTlsConfig() {
    [certChainSource, privateKeySource, trustCertCollectionSource].forEach { it.requireOneSource() }
    val hasCert = certChainSource.isGiven
    val hasKey = privateKeySource.isGiven
    require(hasCert == hasKey) {
      if (hasCert)
        "Incomplete TLS configuration: the certificate chain is set but the private key file is missing " +
          "(use --key, or give the key as PEM in privateKeyPem)"
      else
        "Incomplete TLS configuration: the private key is set but the certificate chain file is missing " +
          "(use --cert, or give the chain as PEM in certChainPem)"
    }
  }

  protected abstract fun assignConfigVals()

  protected fun parseOptions(parseOnly: Boolean) {
    // exitProcess() would kill an embedding host's JVM, so embedded callers get a catchable
    // ConfigLoadException instead; a standalone CLI keeps the exit-code behavior.
    //
    // This gates on `embedded`, NOT on exitOnMissingConfig -- the two answer different questions.
    // exitOnMissingConfig means "is a config file required?", and the Proxy leaves it false because it
    // runs fine off the built-in reference config, yet it is always a standalone CLI. Conflating them
    // made `prometheus-proxy.jar --version` print the version and then die with an uncaught
    // ConfigLoadException and exit code 1, instead of exiting 0 as documented on the version and usage flags.
    fun exitOrThrow(
      exitCode: Int,
      message: String,
    ): Nothing =
      if (embedded)
        throw ConfigLoadException(message)
      else
        exitProcess(exitCode)

    fun parseArgs() {
      val jcom =
        JCommander(this)
          .apply {
            programName = progName
            setCaseSensitiveOptions(false)
          }
      try {
        jcom.parse(*args)
        givenOptionNames =
          jcom.parameters
            .filter { it.isAssigned }
            .flatMap { it.parameter.names().asList() }
            .map { it.lowercase() }
            .toSet()

        if (usage) {
          // Not jcom.usage(): it writes with print, which the console's writer doesn't flush, so on JDK 17 with a
          // terminal the text was lost when exitOrThrow() ended the process. println flushes it.
          // The usage gives each option's default, and -D's is its map, which may hold a token by now.
          dynamicParamsMap.clear()
          val sb = StringBuilder()
          jcom.usageFormatter.usage(sb)
          jcom.console.println(sb.toString().trimEnd())
          exitOrThrow(0, "Usage requested via -u/--usage")
        }

        if (version) {
          jcom.console.println(Utils.getVersionDesc(false))
          exitOrThrow(0, "Version requested via -v/--version")
        }
      } catch (e: ParameterException) {
        // Without the exception, whose message quotes an argument whole, a token after an equals sign among them
        val message = CommandLineError(jcom, args.asList()).shown(e)
        logger.error { message }
        exitOrThrow(1, message)
      }
    }

    parseArgs()

    if (!parseOnly)
      loadValidatedConfig()
  }

  // A config that can't be fetched or parsed ends startup inside readConfig. One that loads but holds a setting this
  // process rejects -- an unresolved substitution, a wrong type, a value out of range -- ends it here when embedded,
  // with a redacted ConfigLoadException as readConfig's (November #8). A standalone process ends instead in its entry
  // point (Proxy.main, Agent.startSyncAgent), which logs the message and exits 1, and which also covers the checks the
  // Proxy and Agent constructors make. Exiting here would also end any JVM that builds standalone options itself,
  // which has always had their IllegalArgumentException to catch.
  //
  // Its messages are shown with configShow, as readConfig's are: a ConfigException names a setting by its origin. The
  // entry point doesn't know the config's name, so a standalone process's failure is rethrown with them shown first.
  private fun loadValidatedConfig() {
    val show = configShow(configName)
    if (embedded)
      failOnInvalidConfig(embedded = true, show = show) { loadConfig() }
    else
      rethrowShown(show) { loadConfig() }
  }

  private fun loadConfig() {
    readConfig(envConfig, exitOnMissingConfig)
    // Before ConfigVals reads the config, so a key that's unknown is named even when another setting fails it
    SettingsSchema.warnAboutUnknownKeys(config, configSection)
    configVals = ConfigVals(config)
    assignConfigVals()
  }

  protected fun assignKeepAliveTimeSecs(defaultVal: Long) {
    keepAliveTimeSecs = resolveLongOption(keepAliveTimeSecs, KEEPALIVE_TIME_SECS, defaultVal)
    logger.requireDefaultOrPositive("grpc.keepAliveTimeSecs", keepAliveTimeSecs, "gRPC default")
  }

  protected fun assignKeepAliveTimeoutSecs(defaultVal: Long) {
    keepAliveTimeoutSecs = resolveLongOption(keepAliveTimeoutSecs, KEEPALIVE_TIMEOUT_SECS, defaultVal)
    logger.requireDefaultOrPositive("grpc.keepAliveTimeoutSecs", keepAliveTimeoutSecs, "gRPC default")
  }

  protected fun assignAdminEnabled(defaultVal: Boolean) {
    adminEnabled = resolveBooleanOption(adminEnabled, ADMIN_ENABLED, defaultVal, "-r", "--admin")
    logger.info { "adminEnabled: $adminEnabled" }
  }

  protected fun assignAdminPort(defaultVal: Int) {
    adminPort = resolveIntOption(adminPort, ADMIN_PORT, defaultVal)
    require(adminPort in 1..65535) { "adminPort must be in 1..65535: $adminPort" }
    logger.info { "adminPort: $adminPort" }
  }

  protected fun assignAdminHost(defaultVal: String) {
    adminHost = resolveStringOption(adminHost, ADMIN_HOST, defaultVal)
    require(adminHost.isNotBlank()) { "adminHost is blank" }
    logger.info { "adminHost: $adminHost" }
  }

  protected fun assignMetricsEnabled(defaultVal: Boolean) {
    metricsEnabled = resolveBooleanOption(metricsEnabled, METRICS_ENABLED, defaultVal, "-e", "--metrics")
    logger.info { "metricsEnabled: $metricsEnabled" }
  }

  protected fun assignDebugEnabled(defaultVal: Boolean) {
    debugEnabled = resolveBooleanOption(debugEnabled, DEBUG_ENABLED, defaultVal, "-b", "--debug")
    logger.info { "debugEnabled: $debugEnabled" }
  }

  protected fun assignMetricsPort(defaultVal: Int) {
    metricsPort = resolveIntOption(metricsPort, METRICS_PORT, defaultVal)
    require(metricsPort in 1..65535) { "metricsPort must be in 1..65535: $metricsPort" }
    logger.info { "metricsPort: $metricsPort" }
  }

  protected fun assignMetricsHost(defaultVal: String) {
    metricsHost = resolveStringOption(metricsHost, METRICS_HOST, defaultVal)
    require(metricsHost.isNotBlank()) { "metricsHost is blank" }
    logger.info { "metricsHost: $metricsHost" }
  }

  protected fun assignTransportFilterDisabled(defaultVal: Boolean) {
    transportFilterDisabled =
      resolveBooleanOption(
        transportFilterDisabled,
        TRANSPORT_FILTER_DISABLED,
        defaultVal,
        "--tf-disabled",
        "--tf_disabled",
      )
    logger.info { "transportFilterDisabled: $transportFilterDisabled" }
  }

  protected fun assignCertChainFilePath(defaultVal: String) {
    certChainFilePath = resolveStringOption(certChainFilePath, CERT_CHAIN_FILE_PATH, defaultVal)
    logger.info { "certChainFilePath: $certChainFilePath" }
  }

  protected fun assignPrivateKeyFilePath(defaultVal: String) {
    privateKeyFilePath = resolveStringOption(privateKeyFilePath, PRIVATE_KEY_FILE_PATH, defaultVal)
    logger.info { "privateKeyFilePath: $privateKeyFilePath" }
  }

  protected fun assignTrustCertCollectionFilePath(defaultVal: String) {
    trustCertCollectionFilePath =
      resolveStringOption(trustCertCollectionFilePath, TRUST_CERT_COLLECTION_FILE_PATH, defaultVal)
    logger.info { "trustCertCollectionFilePath: $trustCertCollectionFilePath" }
  }

  // A TLS PEM setting's value, from [envVar], then [configDefault], as PEM text. Only whether it is set is logged: it
  // may be a private key.
  private fun resolvePem(
    setting: String,
    envVar: EnvVars,
    configDefault: String,
  ): String =
    TlsMaterial.pemText(setting, resolveStringOption("", envVar, configDefault)).also { pem ->
      logger.info { "$setting: ${if (pem.isEmpty()) "(none)" else "(set)"}" }
    }

  /**
   * What `<role>.dashboard` holds that both roles resolve alike: its listener, its sessions, and its login.
   */
  internal class DashboardConfig(
    val enabled: Boolean,
    val port: Int,
    val path: String,
    val host: String,
    val username: String,
    val password: String,
    val maxSessions: Int,
    val refreshIntervalSecs: Int,
    val allowedHosts: List<String>,
    val framingEnabled: Boolean,
    val trustedProxies: List<String>,
  )

  /**
   * Resolves the dashboard's options for [role], `proxy` or `agent`, from [dashboard], the role's config, and, while
   * the dashboard is on, checks and logs them to [log], the role's logger, warning when it listens on every interface
   * without a login.
   */
  internal fun assignDashboardOptions(
    role: String,
    dashboard: DashboardConfig,
    log: KLogger,
  ) {
    dashboardEnabled = resolveBooleanOption(dashboardEnabled, DASHBOARD_ENABLED, dashboard.enabled, "--dashboard")
    log.info { "dashboardEnabled: $dashboardEnabled" }

    dashboardPort = resolveIntOption(dashboardPort, DASHBOARD_PORT, dashboard.port)
    require(dashboardPort in 1..65535) { "dashboardPort must be in 1..65535: $dashboardPort" }

    dashboardPath = resolveStringOption(dashboardPath, DASHBOARD_PATH, dashboard.path)
    dashboardHost = resolveStringOption(dashboardHost, DASHBOARD_HOST, dashboard.host)
    // A blank DASHBOARD_USERNAME, as Compose's ${DASHBOARD_USER:-} gives with the variable unset, or a Kubernetes env
    // entry with an empty value, counts as unset, as a blank PROXY_HOSTNAME does: as a value, it replaced admin, so a
    // password then stopped the process at startup on an empty username (December 16 review, #46).
    dashboardUsername = DASHBOARD_USERNAME.getEnv(dashboard.username)
    dashboardPassword = DASHBOARD_PASSWORD.getEnv(dashboard.password)

    if (!dashboardEnabled)
      return
    require(dashboardPath.isNotEmpty()) { "dashboardPath is empty" }
    require(isDashboardPath(dashboardPath)) {
      "dashboardPath must be letters, digits, '-', '.', '_', and '~' between slashes, with no '.' or '..' segment: " +
        AgentValues.shownValue(dashboardPath)
    }
    require(dashboardHost.isNotBlank()) { "dashboardHost is blank" }
    log.requirePositive("dashboard.maxSessions", dashboard.maxSessions)
    // The push loop waits this long between pushes; a wait of 0 returns at once, spinning a thread.
    log.requirePositive("dashboard.refreshIntervalSecs", dashboard.refreshIntervalSecs)
    log.info { "dashboardHost: $dashboardHost, dashboardPort: $dashboardPort, dashboardPath: $dashboardPath" }
    validateDashboardLogin(role)
    logDashboardExposure(role, log)
    dashboardAllowedHosts =
      allowedHostsOf(
        configured = dashboard.allowedHosts,
        hasLogin = dashboardPassword.isNotEmpty(),
        listenHost = dashboardHost,
        machineName = ::machineName,
      )
    log.info { allowedHostsShown(role, dashboard.allowedHosts.isEmpty()) }
    dashboardTrustedProxies = TrustedProxies.parse("$role.dashboard.trustedProxies", dashboard.trustedProxies)
    log.info { "dashboard.trustedProxies: ${dashboardTrustedProxies.entries.joinToString().ifEmpty { "(none)" }}" }
    if (dashboard.framingEnabled)
      log.info {
        "dashboard framing: on; any web page can show the dashboard in a frame; " +
          "set $role.dashboard.framingEnabled = false to refuse it"
      }
  }

  // The host names the dashboard answers to, as its startup line says them, and where they came from.
  private fun allowedHostsShown(
    role: String,
    noneListed: Boolean,
  ): String {
    val names = dashboardAllowedHosts.joinToString()
    return "dashboard.allowedHosts: " +
      when {
        dashboardAllowedHosts.isEmpty() -> {
          "any host name, since the login guards the dashboard"
        }

        noneListed -> {
          "$names, and IP addresses, by default without a login; set $role.dashboard.allowedHosts to the " +
          "names viewers open the dashboard by"
        }

        else -> {
          names
        }
      }
  }

  // The login, masked, or, without one on a wildcard address, the warning that the dashboard is open to the network.
  private fun logDashboardExposure(
    role: String,
    log: KLogger,
  ) {
    if (dashboardPassword.isNotEmpty()) {
      // Never the password.
      log.info {
        "dashboard login: on, dashboardUsername: ${AgentValues.shownValue(dashboardUsername)}, dashboardPassword: ***"
      }
      log.info {
        "The dashboard requires a login, over plain HTTP, so its password crosses the network readable; put TLS in " +
          "front of it, such as a reverse proxy, unless the network is trusted"
      }
    } else if (isWildcardAddress(dashboardHost)) {
      log.warn {
        "The dashboard has no authentication and listens on all interfaces ($dashboardHost:$dashboardPort). " +
          "Set $role.dashboard.host (--dashboard_host) to 127.0.0.1, firewall the port, or set " +
          "$role.dashboard.password (DASHBOARD_PASSWORD) to require a login."
      }
    }
  }

  /**
   * Fails startup on a dashboard login the dashboard can't check, once a password turns it on: an empty username,
   * a colon in it, where HTTP Basic Auth splits the username from the password, or a control character in either,
   * such as the trailing newline of a secret read from a file, which no browser would send. No message includes a
   * value. Without a password the username isn't used, so it isn't checked.
   */
  private fun validateDashboardLogin(role: String) {
    if (dashboardPassword.isEmpty())
      return
    require(dashboardUsername.isNotEmpty()) {
      "$role.dashboard.username (DASHBOARD_USERNAME) is empty, with $role.dashboard.password set"
    }
    require(':' !in dashboardUsername) {
      "$role.dashboard.username can't contain a colon, where HTTP Basic Auth splits it from the password"
    }
    require(dashboardUsername.none { it.isISOControl() }) { "$role.dashboard.username contains a control character" }
    require(dashboardPassword.none { it.isISOControl() }) {
      "$role.dashboard.password contains a control character, such as a trailing newline"
    }
  }

  /**
   * Resolves the options common to both Proxy and Agent in a single, shared order, ending with
   * [validateTlsConfig]. Each argument is the role-specific config default; the underlying `assign*`
   * helpers apply CLI > env > config precedence. Centralizing this avoids the two subclasses drifting
   * out of sync when a common option is added or reordered.
   */
  @Suppress("LongParameterList")
  protected fun assignCommonOptions(
    keepAliveTimeSecs: Long,
    keepAliveTimeoutSecs: Long,
    adminEnabled: Boolean,
    adminPort: Int,
    adminHost: String,
    metricsEnabled: Boolean,
    metricsPort: Int,
    metricsHost: String,
    transportFilterDisabled: Boolean,
    debugEnabled: Boolean,
    certChainFilePath: String,
    privateKeyFilePath: String,
    trustCertCollectionFilePath: String,
    certChainPem: String,
    privateKeyPem: String,
    trustCertCollectionPem: String,
  ) {
    assignKeepAliveTimeSecs(keepAliveTimeSecs)
    assignKeepAliveTimeoutSecs(keepAliveTimeoutSecs)
    assignAdminEnabled(adminEnabled)
    assignAdminPort(adminPort)
    assignAdminHost(adminHost)
    assignMetricsEnabled(metricsEnabled)
    assignMetricsPort(metricsPort)
    assignMetricsHost(metricsHost)
    assignTransportFilterDisabled(transportFilterDisabled)
    assignDebugEnabled(debugEnabled)
    assignCertChainFilePath(certChainFilePath)
    assignPrivateKeyFilePath(privateKeyFilePath)
    assignTrustCertCollectionFilePath(trustCertCollectionFilePath)
    this.certChainPem = resolvePem("certChainPem", CERT_CHAIN_PEM, certChainPem)
    this.privateKeyPem = resolvePem("privateKeyPem", PRIVATE_KEY_PEM, privateKeyPem)
    this.trustCertCollectionPem =
      resolvePem("trustCertCollectionPem", TRUST_CERT_COLLECTION_PEM, trustCertCollectionPem)
    validateTlsConfig()
  }

  /**
   * Resolves [logLevel] from CLI > [envVar] > [configDefault] and applies it. When the resolved value is empty the
   * level the logging configuration gives is left in place: the standalone proxy and agent's `logback.xml` gives info,
   * and an embedded agent's loggers follow its application's configuration. [role] is used only for log/exception
   * text.
   *
   * It sets the level of the `io.prometheus` loggers. A standalone process's level of `info` or quieter sets the root
   * logger's too, so the libraries are quieted with it; a noisier one doesn't, since at DEBUG grpc-netty logs each
   * call's headers, an agent's token among them, and at TRACE Ktor's client logs a target's URL with its credentials
   * (December 4 audit, #15). An embedded agent shares its host application's logging, so it never sets the root
   * logger's, which would change the host's own logging too.
   */
  protected fun assignLogLevel(
    role: String,
    envVar: EnvVars,
    configDefault: String,
  ) {
    logLevel = resolveStringOption(logLevel, envVar, configDefault)
    if (logLevel.isEmpty()) {
      logger.info { "$role.logLevel: $unsetLogLevel" }
    } else {
      logger.info { "$role.logLevel: $logLevel" }
      Utils.setLogLevel(role, logLevel, loggerName = Utils.PROJECT_LOGGER_NAME)
      if (!embedded && logLevel.lowercase() in QUIETING_LOG_LEVELS)
        Utils.setLogLevel(role, logLevel, loggerName = ROOT_LOGGER_NAME)
    }
  }

  // The level an empty logLevel leaves: the standalone proxy and agent's logback.xml gives info, and an embedded
  // agent's loggers follow its application's logging configuration
  private val unsetLogLevel: String
    get() = if (embedded) "unset, the application's logging configuration sets it" else "info"

  private fun readConfig(
    envConfig: String,
    exitOnMissingConfig: Boolean,
  ) {
    // A supplied config takes the place of the file or URL, and of envConfig, with the same fallback a file gets.
    val fallback = defaultConfig()
    val loaded =
      suppliedConfig?.withFallback(fallback) ?: readConfig(
        configName,
        envConfig,
        ConfigParseOptions.defaults()
          .setAllowMissing(false)
          .prependIncluder(LoggingIncluder(configShow(configName))),
        fallback,
        exitOnMissingConfig,
      )
    config = loaded.resolve(ConfigResolveOptions.defaults())

    // Each value as written, from a map, whose keys Typesafe reads as paths and whose values stay strings. Parsed as a
    // line of a .properties file, as it was, a backslash in it was an escape: C:\certs became C:certs, and a \u not
    // followed by four hex digits stopped startup (December 16 review, #48).
    dynamicParamsMap
      .forEach { (k, v) ->
        // Strip quotes
        val qval = v.removeSurrounding("\"")
        config = ConfigFactory.parseMap(mapOf(k to qval), "-D$k").withFallback(config).resolve()
      }
  }

  private fun String.isUrlPrefix() = isPlainHttpUrl(this) || startsWith(HTTPS_PREFIX, ignoreCase = true)

  // How a message about the config at [configName] is shown: a config URL masked from its "://" to its last '@'
  // wherever the message names it (ConfigUrlHandler.shownText), since with a '/', '?', '#', '\', or space a password
  // should have percent-encoded, its start can read as a host, which sanitizeUrl shows, and a URL in text ends at a
  // space; and every URL's credentials and query values redacted, which is all a file's message needs.
  private fun configShow(configName: String): (String) -> String =
    if (configName.isUrlPrefix())
      { text -> ConfigUrlHandler.shownText(text, configName) }
    else
      ::sanitizeUrlsInText

  private fun String.isJsonSuffix() = lowercase().endsWith(".json") || lowercase().endsWith(".jsn")

  private fun String.isPropertiesSuffix() = lowercase().endsWith(".properties") || lowercase().endsWith(".props")

  private fun getConfigSyntax(configName: String) =
    when {
      configName.isJsonSuffix() -> ConfigSyntax.JSON
      configName.isPropertiesSuffix() -> ConfigSyntax.PROPERTIES
      else -> ConfigSyntax.CONF
    }

  // The config file [configName] names, its syntax from its extension, HOCON unless it says JSON or properties; or,
  // when there's no such file, the ones a basename names, as --config agent reads agent.conf, agent.json, and
  // agent.properties, whichever are there. Typesafe's parseFileAnySyntax alone takes every name without one of those
  // three extensions for a basename, so a file named agent.hocon, or a mounted secret with no extension, couldn't be
  // read (December 16 review, #49).
  //
  // By its absolute path, since Typesafe looks for a plain include in the parent directory of the File it's given, and
  // one of a bare name, as in --config agent.conf, has none, so the config's includes were skipped.
  private fun parseConfigFile(
    configName: String,
    configParseOptions: ConfigParseOptions,
  ): Config {
    val file = File(configName).absoluteFile
    return if (file.isFile)
      ConfigFactory.parseFile(file, configParseOptions.setSyntax(getConfigSyntax(configName)))
    else
      ConfigFactory.parseFileAnySyntax(file, configParseOptions)
  }

  private fun readConfig(
    configName: String,
    envConfig: String,
    configParseOptions: ConfigParseOptions,
    fallback: Config,
    exitOnMissingConfig: Boolean,
  ): Config {
    val show = configShow(configName)

    // A parse failure ends startup: embedded hosts get a catchable exception, a standalone CLI exits
    // non-zero (the caller has already logged the reason). Local helper so each branch fails inline (no
    // nullable Throwable threaded past the when, no non-local returns -- finding 37).
    //
    // Gated on `embedded` rather than exitOnMissingConfig for the same reason as exitOrThrow() above:
    // the Proxy leaves exitOnMissingConfig false because a config file is optional for it, not because
    // it is embedded, and an unparseable --config should exit it cleanly instead of terminating on an
    // uncaught ConfigLoadException. Whether a *blank* config is fatal is a different question, so the
    // isBlank() branch below stays gated on exitOnMissingConfig.
    // A config URL can carry credentials, and both the name and the cause's message (a FileNotFoundException's is the
    // URL itself) reach an embedded host's logs, so each branch passes both redacted: [shownName], and [cause], which
    // it logged too, each message shown with [show].
    fun fail(
      shownName: String,
      cause: Throwable,
    ): Nothing =
      if (embedded)
        throw ConfigLoadException("Unable to load configuration from '$shownName'", cause)
      else
        exitProcess(1)

    return when {
      configName.isBlank() -> {
        if (exitOnMissingConfig) {
          logger.error { $$"A configuration file or url must be specified with --config or $$$envConfig" }
          exitProcess(1)
        }
        fallback
      }

      configName.isUrlPrefix() -> {
        // Every message names the URL masked from its "://" to its last '@', and shows the failure's messages so.
        val shownUrl = ConfigUrlHandler.shownUrl(configName)
        // Whoever sits on the network path of a plain HTTP fetch can change any setting: the proxy an agent connects
        // to, and with it where an AGENT_TOKEN from the environment goes, or its trust in every target's certificate
        // (December 4 audit, #18).
        if (isPlainHttpUrl(configName))
          logger.warn { plainHttpWarning(configName, shownUrl) }
        // Opened through ConfigUrlHandler, which sends the URL's user info and bounds the fetch (December 16 review,
        // #44, #45), never through the JDK's handler, which sends neither and can wait without end.
        runCatchingCancellable {
          val configSyntax = getConfigSyntax(configName)
          ConfigFactory
            .parseURL(ConfigUrlHandler().urlOf(configName), configParseOptions.setSyntax(configSyntax))
            .withFallback(fallback)
        }.getOrElse { e ->
          // Typesafe leaves a 404 or 410 as a FileNotFoundException, and wraps every other failure, a refused
          // connection, an unknown host, a TLS failure, a 401, a timeout, as "Cannot load config from URL", with the
          // reason in the cause, so the line names the last cause, and the exception, redacted as a config file's is,
          // carries the chain (December 16 review, #47).
          val cause = redacted(e, show)
          if (e.cause is FileNotFoundException)
            logger.error { "Invalid config url: $shownUrl" }
          else
            logger.error(cause) { "Unable to load configuration from $shownUrl: ${e.shownRootCause(show)}" }
          fail(shownUrl, cause)
        }
      }

      else -> {
        runCatchingCancellable {
          parseConfigFile(configName, configParseOptions).withFallback(fallback)
        }.getOrElse { e ->
          // A parse error quotes the text it stopped at, which can hold a URL with credentials, as can an include's
          // error (November 26 #42), so both the message and the exception are logged redacted. The redacted
          // exception keeps the stack trace and the causes, such as why an include couldn't be read.
          val cause = redacted(e, show)
          if (e.cause is FileNotFoundException)
            logger.error { "Invalid config filename: $configName: ${e.shownRootCause(show)}" }
          else
            logger.error(cause) { "Exception: ${e.simpleClassName} - ${show(e.message.orEmpty())}" }
          fail(show(configName), cause)
        }
      }
    }
  }

  internal companion object {
    // The levels that set a standalone process's root logger as well as its io.prometheus loggers: those no noisier
    // than the INFO its logback.xml gives the libraries.
    private val QUIETING_LOG_LEVELS: Set<String> = ["info", "warn", "error", "off"]

    /**
     * True when [host] is a literal wildcard address (`0.0.0.0`, `::`), which listens on every interface.
     *
     * Only a literal counts: a hostname is never resolved at startup just to decide whether to log a warning.
     */
    internal fun isWildcardAddress(host: String): Boolean {
      val literal = host.removeSurrounding("[", "]")
      return InetAddresses.isInetAddress(literal) && InetAddresses.forString(literal).isAnyLocalAddress
    }

    /**
     * The host names a dashboard answers to (December 4 audit, #33): [configured], or, with none listed and no login,
     * [DashboardServer.defaultAllowedHosts], so a page whose DNS name rebinds to the dashboard's address gets a 403;
     * [machineName] is looked up only then. Empty, which answers to any name, only with a login, which a rebound page
     * can't give.
     */
    internal fun allowedHostsOf(
      configured: List<String>,
      hasLogin: Boolean,
      listenHost: String,
      machineName: () -> String?,
    ): List<String> =
      if (configured.isNotEmpty() || hasLogin)
        configured
      else
        DashboardServer.defaultAllowedHosts(machineName(), listenHost)

    // This machine's host name, or null when common-utils' lookup failed, which it reports as "Unknown".
    private fun machineName(): String? = hostInfo.hostName.takeUnless { it == "Unknown" }

    // The config a config file, a config URL, or a host's in-memory config falls back to: ConfigFactory.load through
    // the calling thread's context class loader, or this class's loader when it has none, for the app's
    // application.conf and the reference.conf files that loader sees, then this jar's own reference.conf, through this
    // class's loader. The context loader alone can miss this jar's defaults, the lists ConfigVals requires among them,
    // as a ForkJoinPool thread's does in a Spring Boot fat JAR, where the agent is in BOOT-INF/lib, and a thread with
    // none failed to load any config (December 16 review, #53).
    private fun defaultConfig(): Config {
      val ownLoader = BaseOptions::class.java.classLoader
      return ConfigFactory
        .load(Thread.currentThread().contextClassLoader ?: ownLoader)
        .withFallback(ConfigFactory.defaultReference(ownLoader))
        .resolve()
    }

    /** True when [configName] is a config URL fetched over plain HTTP, without TLS. */
    internal fun isPlainHttpUrl(configName: String): Boolean = configName.startsWith(HTTP_PREFIX, ignoreCase = true)

    // The startup warning for [configName], a config URL read over plain HTTP, named as [shownUrl], which says too that
    // its credentials, when it has user info, go in the clear, as the Basic auth ConfigUrlHandler sends
    private fun plainHttpWarning(
      configName: String,
      shownUrl: String,
    ): String {
      val credentials =
        if (ConfigUrlHandler.sendsCredentials(configName)) ", and read its credentials, sent in the clear" else ""
      return "Reading the config from $shownUrl over plain HTTP, so anyone on the network path can change any " +
        "setting$credentials; serve it over https"
    }

    private val logger = logger {}
    const val DEBUG = "debug"
    const val HTTP_PREFIX = "http://"
    const val HTTPS_PREFIX = "https://"

    /**
     * Runs [block], which loads options or builds a Proxy or Agent from them, and ends startup on a setting it rejects:
     * a Typesafe [ConfigException] (a wrong type, an unresolved substitution) or an [IllegalArgumentException] (a value
     * out of range, a duplicate entry, a file such as a trust store that can't be loaded).
     *
     * [embedded] gets a [ConfigLoadException] for the host to catch; otherwise the process exits 1, as it does on a
     * config it can't load. Either way the reason is logged, and a config URL's credentials are redacted from the log,
     * the message, and the cause chain, each message put through [show]: a Typesafe message begins with the URL the
     * value came from (November #8). The entry points, which don't know the config's name, pass the default, which
     * can't mask a config URL whose password the URL class read as a port and a path (`http://ops:80/pw@host/`); a
     * standalone process's options have shown their config's failures by then ([rethrowShown]).
     */
    internal fun <T> failOnInvalidConfig(
      embedded: Boolean,
      show: (String) -> String = ::sanitizeUrlsInText,
      block: () -> T,
    ): T =
      try {
        block()
      } catch (e: ConfigException) {
        invalidConfig(e, embedded, show)
      } catch (e: IllegalArgumentException) {
        invalidConfig(e, embedded, show)
      }

    private fun invalidConfig(
      e: Throwable,
      embedded: Boolean,
      show: (String) -> String,
    ): Nothing {
      // No stack trace: its first line is the exception's raw message, which can hold the URL.
      val message = "Invalid configuration: ${show(e.message ?: e.simpleClassName)}"
      logger.error { message }
      if (embedded)
        throw ConfigLoadException(message, redacted(e, show))
      else
        exitProcess(1)
    }

    /**
     * Runs [block], which loads a standalone process's options, and rethrows a setting it rejects with its messages put
     * through [show], for the entry point, which logs it and exits: that point doesn't know the config's name, so it
     * could only redact, and showed the rest of a config URL's password past a '/' that ended its user info early. A
     * failure [show] leaves as it is, as a config file's, is rethrown as it is, so it keeps Typesafe's own type.
     */
    private fun <T> rethrowShown(
      show: (String) -> String,
      block: () -> T,
    ): T =
      try {
        block()
      } catch (e: ConfigException) {
        throw shownAs(e, show) { message, cause -> ConfigException.Generic(message, cause) }
      } catch (e: IllegalArgumentException) {
        throw shownAs(e, show) { message, cause -> IllegalArgumentException(message, cause) }
      }

    // [e] itself when [show] leaves its messages as they are, otherwise what [make] builds of its message as [show]
    // shows it, with its redacted stand-in as the cause
    private fun shownAs(
      e: Throwable,
      show: (String) -> String,
      make: (String, Throwable) -> Throwable,
    ): Throwable {
      val cause = redacted(e, show)
      return if (cause === e) e else make(show(e.message ?: e.simpleClassName), cause)
    }

    // [e] itself when neither its message nor its causes' have anything to redact, otherwise a stand-in with the
    // message [show] redacts, [e]'s stack trace, and the redacted cause, so a ConfigLoadException's cause chain can be
    // logged without printing credentials from a config URL.
    private fun redacted(
      e: Throwable,
      show: (String) -> String,
    ): Throwable =
      e.withMessagesShown(show) { original, safe, cause ->
        ConfigLoadException(listOfNotNull(original.simpleClassName, safe).joinToString(": "), cause)
      }

    // Priority: CLI (if explicitly set) > env > config
    internal fun resolveBoolean(
      cliValue: Boolean,
      cliExplicitlySet: Boolean,
      envVarName: String,
      envVarValue: String?,
      configDefault: Boolean,
    ): Boolean =
      when {
        cliExplicitlySet -> cliValue
        envVarValue != null -> EnvVars.parseBooleanStrict(envVarName, envVarValue)
        else -> configDefault
      }
  }
}

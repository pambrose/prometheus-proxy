@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import com.pambrose.common.util.Version.Companion.versionDesc
import com.pambrose.common.util.simpleClassName
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import io.grpc.Status
import io.prometheus.Proxy
import kotlinx.serialization.json.Json
import org.slf4j.Logger.ROOT_LOGGER_NAME
import org.slf4j.LoggerFactory
import java.security.MessageDigest

internal object Utils {
  // What a secret is shown as.
  const val REDACTED = "***"

  // The characters an encoded query may hold: printable ASCII, from '!' to '~'.
  private val PRINTABLE_ASCII = '!'..'~'

  // A URL's user info anywhere in it, such as in a URL another's path holds: from "://" to the last "@" before the
  // authority ends, at "/", "?", "#", or a backslash, as Ktor's URL parser reads it. A user name that's an email
  // address, or a password with an "@" in it, is masked whole; stopping at the first "@" showed the rest of it
  // (November 26 #37).
  private val USERINFO_REGEX = Regex("""(://)[^/?#\\]+@""")

  // A URL inside free text: a scheme, "://", then everything up to the next whitespace. Nothing shorter, such as
  // punctuation after what looks like a host and port, can end it: user info may hold any of those characters
  // (`http://bob:2024'pw@host`), and a password left whole is worse than a path-less URL masked to an "@" in the text
  // after it (November 26 #37). It's looked for only where a run of a scheme's characters begins, as what comes before
  // the run's first letter says, so a long run without "://", which an agent can send, is read once, not from each of
  // its characters.
  private val URL_IN_TEXT_REGEX = Regex("""(?<![A-Za-z0-9+.-])([0-9+.-]*+)([A-Za-z][A-Za-z0-9+.-]*+://\S+)""")

  // What Ktor says before a URL it can't parse, which ends its message. An agent through 4.11.0 gives that as why a
  // scrape failed.
  private const val BAD_URL = "Fail to parse url: "
  private const val TRAILING_PUNCTUATION = ",.;:)]}>'\""
  private const val KOTLIN_LOGGING_STARTUP_PROPERTY = "kotlin-logging.logStartupMessage"
  private const val KOTLIN_LOGGING_STARTUP_ENV_VAR = "KOTLIN_LOGGING_STARTUP_MESSAGE"

  internal fun getVersionDesc(asJson: Boolean = false): String = Proxy::class.versionDesc(asJson)

  /**
   * The SHA-256 of [value]'s UTF-8 bytes. Secrets are compared by their digests with [MessageDigest.isEqual], whose
   * time then depends on neither secret's length nor content, nor on which one is passed first.
   */
  internal fun sha256(value: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())

  val EMPTY_BYTE_ARRAY = ByteArray(0)

  /**
   * Masks secrets in a URL before it is logged or echoed back to Prometheus.
   *
   * Redacts both the userinfo component, up to the last `@` before the host (`user:p@ss@host` becomes `***@host`), and
   * every query-parameter value (`?token=secret&job=x` becomes `?token=***&job=***`). Query values are
   * redacted unconditionally rather than via a key allowlist, since custom secret parameter names
   * (api_key, access_token, sig, …) cannot be enumerated in advance. The fragment is preserved.
   *
   * The login is masked as [UrlLogin] finds it, in a URL that leaves one of its characters unencoded too. A `?` in one
   * may have begun the query, so what follows such a login is masked as a query is.
   */
  fun sanitizeUrl(url: String): String {
    // A login ends with an "@", and what else is masked is in a query. Most URLs have neither, and the proxy masks
    // thousands at a time.
    if ('@' !in url && '?' !in url) return url
    val login = UrlLogin.find(url)
    val start = if (login == null) "" else url.substring(0, login.first) + REDACTED
    // Any other user info is in a URL this one holds
    val rest = url.substring(login?.run { last + 1 } ?: 0).replace(USERINFO_REGEX, "$1$REDACTED@")
    val query =
      when {
        login != null && '?' in url.substring(login) -> 0
        '?' in rest -> rest.indexOf('?') + 1
        else -> rest.length
      }
    val queryEnd = rest.indexOf('#', query).let { if (it < 0) rest.length else it }
    return start + rest.substring(0, query) + redactQueryValues(rest.substring(query, queryEnd)) +
      rest.substring(queryEnd)
  }

  /**
   * Masks the values of a bare URL-encoded query string (without a leading `?`), preserving the
   * keys. Used when logging Prometheus-supplied query params that may carry credentials.
   */
  fun sanitizeQueryParams(encodedQueryParams: String): String =
    if (encodedQueryParams.isBlank()) encodedQueryParams else redactQueryValues(encodedQueryParams)

  /**
   * Applies [sanitizeUrl] to every URL embedded in free text, such as an exception message.
   *
   * HTTP client exceptions embed the request URL verbatim (Ktor's timeout messages read
   * `[url=http://user:pass@host/path?token=..., ...]`). A URL runs to the next whitespace rather than
   * to the next comma, since a comma is legal inside a query value and stopping there would leave the
   * rest of the query unredacted. Punctuation trailing the URL (a comma, `]`, `.` …) is kept outside it. Behind
   * [BAD_URL], all the rest is a URL, which can have a space in it, or no scheme.
   */
  fun sanitizeUrlsInText(text: String): String {
    if ("://" !in text && BAD_URL !in text) return text
    val badUrl = text.indexOf(BAD_URL).let { if (it < 0) text.length else it + BAD_URL.length }
    val shown =
      URL_IN_TEXT_REGEX.replace(text.substring(0, badUrl)) { match ->
        val (before, token) = match.destructured
        val url = token.trimEnd { it in TRAILING_PUNCTUATION }
        before + sanitizeUrl(url) + token.substring(url.length)
      }
    return shown + sanitizeUrl(text.substring(badUrl))
  }

  private fun redactQueryValues(query: String): String =
    query.split("&").joinToString("&") { param ->
      if ('=' !in param) param else "${param.substringBefore('=')}=$REDACTED"
    }

  /**
   * Appends an already-URL-encoded query string (as produced by Ktor's `formUrlEncode()`, i.e. raw
   * `=`/`&` delimiters with percent-encoded keys/values) to [baseUrl].
   *
   * The encoded string is appended verbatim rather than URL-decoded first: decoding the whole blob
   * would turn an encoded delimiter inside a value (e.g. `%26`, `%23`) into a real `&`/`#`, splitting
   * one parameter into several or starting a fragment.
   *
   * Throws [IllegalArgumentException] for a query with a character outside printable ASCII, which no encoded query
   * has: the HTTP client writes the URL into the request line as it is, so a hostile proxy's CR and LF would end the
   * line and start another request to the target (December 4 audit, #5). The message leaves the query out, since it
   * may carry credentials.
   */
  fun appendQueryParams(
    baseUrl: String,
    encodedQueryParams: String,
  ): String {
    if (encodedQueryParams.isBlank()) return baseUrl
    require(encodedQueryParams.all { it in PRINTABLE_ASCII }) {
      "The proxy sent query parameters with a character outside printable ASCII, which no encoded query has"
    }
    val separator =
      when {
        '?' !in baseUrl -> "?"
        baseUrl.endsWith("?") || baseUrl.endsWith("&") -> ""
        else -> "&"
      }
    return "$baseUrl$separator$encodedQueryParams"
  }

  internal fun String.defaultEmptyJsonObject() = ifEmpty { "{}" }

  fun String.toJsonElement() = Json.parseToJsonElement(this)

  // The parent of every proxy and agent logger.
  internal const val PROJECT_LOGGER_NAME = "io.prometheus"

  // The bytes in a MiB, which the settings named in MBytes count in.
  internal const val BYTES_PER_MIB = 1024L * 1024L

  // The levels setLogLevel takes. "all" is intentionally unsupported: Logback's Level.ALL is deprecated. Use "trace".
  private val LOG_LEVELS: Set<String> = ["trace", "debug", "info", "warn", "error", "off"]

  // Whether Logback is on the classpath: the standalone proxy and agent run with it, and an app that embeds the agent
  // has it only when it logs with Logback itself, since the library doesn't bring it
  internal val isLogbackPresent: Boolean =
    runCatching { Class.forName("ch.qos.logback.classic.Logger", false, Utils::class.java.classLoader) }.isSuccess

  /**
   * Sets the level of [loggerName], the root logger unless given, when SLF4J's provider is Logback ([logbackPresent]
   * says whether Logback is on the classpath at all), and warns that it can't otherwise. Throws
   * [IllegalArgumentException] for a level that isn't one of trace, debug, info, warn, error, or off, in any case.
   */
  fun setLogLevel(
    context: String,
    logLevel: String,
    loggerName: String = ROOT_LOGGER_NAME,
    logbackPresent: Boolean = isLogbackPresent,
  ) {
    val level = logLevel.lowercase()
    require(level in LOG_LEVELS) { "Invalid $context log level: $logLevel" }
    if (!logbackPresent || !LogbackLevels.set(loggerName, level))
      LoggerFactory.getLogger(loggerName).warn("Cannot set log level: SLF4J binding is not Logback")
  }

  /**
   * Turns off the `kotlin-logging: initializing...` line that kotlin-logging prints to stdout when the first
   * logger is created, ahead of the process's own output. It has to run before that first logger, so the fat JARs'
   * launchers (`AgentLauncher`, `ProxyLauncher`) call it before loading Agent or Proxy. An explicit
   * `-Dkotlin-logging.logStartupMessage` or `KOTLIN_LOGGING_STARTUP_MESSAGE` is left in charge; both are
   * parameters so tests can supply them.
   */
  fun suppressKotlinLoggingStartupMessage(
    property: String? = System.getProperty(KOTLIN_LOGGING_STARTUP_PROPERTY),
    envVar: String? = System.getenv(KOTLIN_LOGGING_STARTUP_ENV_VAR),
  ) {
    if (property == null && envVar == null)
      KotlinLoggingConfiguration.logStartupMessage = false
  }

  // The status and the exception as a log line shows them: the description and message come from the other side, so
  // each is shown redacted, cut, and escaped (December 4 audit, #14).
  fun Status.exceptionDetails(e: Throwable) = "$code ${AgentValues.shownMessage(description)} ${e.summary(" - ")}"

  // What makes two failures the same one, for a dedupe that logs a failure at WARN when it first appears and at DEBUG
  // while it repeats: a gRPC failure's status code, not its description. DEADLINE_EXCEEDED's description carries the
  // attempt's elapsed time and connection delays, so a call that kept failing the same way read as a new failure every
  // time, and each logged a WARN with its stack trace (November #9, #39). A failure without a gRPC status reads as
  // UNKNOWN, so its class tells it from another, and with [withMessage] its message too: for a caller whose other
  // failures carry a stable message that says what went wrong, such as a discovery file's parse error or the proxy's
  // reason for rejecting a path.
  fun failureKey(
    e: Throwable,
    withMessage: Boolean = false,
  ): String {
    val code = Status.fromThrowable(e).code
    return when {
      code != Status.Code.UNKNOWN -> code.name
      withMessage -> "${e.simpleClassName}: ${e.message}"
      else -> e.simpleClassName
    }
  }

  // The throwable's cause chain (itself first), for detecting a wrapped cause without a hand-rolled
  // while/cause loop. Shared so the different cause-walks no longer drift (finding 34).
  fun Throwable.causeChain(): Sequence<Throwable> = generateSequence(this) { it.cause }

  // Logs a connection/stream-task failure with the gRPC status details: at WARN without a stack trace when the
  // status is UNAVAILABLE, the proxy going away, which every disconnect logged one to three of at ERROR (October
  // #17), and at ERROR with one otherwise. Shared by the agent's connection-task and stream-task failure handlers,
  // which were byte-for-byte identical (finding 23) and used apply {} only to smuggle the Status receiver for
  // exceptionDetails() (finding 36).
  fun KLogger.logStreamFailure(
    name: String,
    e: Throwable,
  ) {
    val status = Status.fromThrowable(e)
    if (status.code == Status.Code.UNAVAILABLE)
      warn { "$name(): ${status.exceptionDetails(e)}" }
    else
      error(ShownThrowable.of(e)) { "$name(): ${status.exceptionDetails(e)}" }
  }

  data class HostPort(
    val host: String,
    val port: Int,
  ) {
    /**
     * Rendering that round-trips back through [parseHostPort].
     *
     * [parseHostPort] strips the brackets off an IPv6 literal, so a naive `"$host:$port"` produces a
     * string that re-parses as a *bare* IPv6 address with no port — silently dialing the wrong
     * authority on the default port. Re-bracketing any host containing a colon makes the render the
     * exact inverse of the parse. Identical to `"$host:$port"` for every IPv4/DNS host.
     */
    val spec: String get() = if (':' in host) "[$host]:$port" else "$host:$port"
  }

  private fun parsePort(
    portStr: String,
    hostPort: String,
  ): Int {
    val port =
      portStr.toIntOrNull()
        ?: throw IllegalArgumentException("Invalid port in '$hostPort': '$portStr' is not a valid integer")
    require(port in 0..65535) { "Port out of range in '$hostPort': $port (must be 0-65535)" }
    return port
  }

  // Case-insensitive counterpart to String.removePrefix, matching BaseOptions.isUrlPrefix's
  // case-insensitivity. No-ops when the prefix is absent, so chaining both schemes is safe.
  private fun String.removePrefixIgnoreCase(prefix: String): String =
    if (startsWith(prefix, ignoreCase = true)) drop(prefix.length) else this

  internal fun stripScheme(hostPort: String): String =
    hostPort
      .removePrefixIgnoreCase(BaseOptions.HTTPS_PREFIX)
      .removePrefixIgnoreCase(BaseOptions.HTTP_PREFIX)

  /**
   * Parses a comma-separated `host[:port]` spec into an ordered list of endpoints.
   *
   * The ordering is meaningful -- it is the failover priority -- so entries are neither sorted nor
   * de-duplicated; the list stays a faithful record of what was configured. Blank entries (a trailing
   * or doubled comma) are dropped, but a malformed entry throws rather than being skipped: silently
   * discarding it would leave rotation quietly cycling a shorter list than the operator configured.
   *
   * A single entry yields a one-element list, which is what keeps every pre-failover configuration
   * behaving exactly as it did before.
   *
   * @param spec one or more `host[:port]` entries separated by commas, each as [parseEndpoint] takes it
   * @param defaultPort port applied to any entry that does not carry one
   * @throws IllegalArgumentException if [spec] yields no entries, or if any entry is malformed
   */
  fun parseEndpointList(
    spec: String,
    defaultPort: Int,
  ): List<HostPort> {
    val entries = spec.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    require(entries.isNotEmpty()) { "No proxy endpoints found in '$spec'" }
    return entries.mapIndexed { i, entry ->
      try {
        parseEndpoint(entry, defaultPort)
      } catch (e: IllegalArgumentException) {
        // A comma in a login splits it, so what's ahead of an "@" may be part of one, which the message would quote
        val mayBeLogin = entries.drop(i + 1).any { '@' in it }
        throw if (mayBeLogin) IllegalArgumentException("Proxy endpoint ${i + 1} $NOT_AN_ENDPOINT") else e
      }
    }
  }

  // An endpoint with no host, such as ":50051" or "[]", passed here and failed later: as the first endpoint, at
  // startup, with a message about a Netty channel, and as a failover entry, on each connect attempt that reached it.
  // Text after a bracketed IPv6 address that isn't ":port", such as the port of "[::1]50051" written without its
  // colon, was dropped, and the default port dialed (November 26 #19).
  fun parseHostPort(
    hostPort: String,
    defaultPort: Int,
  ): HostPort {
    require(hostPort.isNotBlank()) { "Host/port string must not be blank" }
    return when {
      // Bracketed IPv6: [::1]:50051 or [::1], and nothing else after the brackets
      hostPort.startsWith("[") -> {
        val closeBracket = hostPort.indexOf(']')
        require(closeBracket != -1) { "Malformed IPv6 address in '$hostPort': missing closing bracket" }
        val rest = hostPort.substring(closeBracket + 1)
        require(rest.isEmpty() || rest.startsWith(':')) {
          "Malformed endpoint '$hostPort': '$rest' after the closing bracket isn't ':port'"
        }
        val port = if (rest.isEmpty()) defaultPort else parsePort(rest.substring(1), hostPort)
        HostPort(hostPort.substring(1, closeBracket), port)
      }

      // No colon: plain hostname
      ':' !in hostPort -> {
        HostPort(hostPort, defaultPort)
      }

      // Multiple colons without brackets: unbracketed IPv6 (no port)
      hostPort.count { it == ':' } > 1 -> {
        HostPort(hostPort, defaultPort)
      }

      // Single colon: host:port
      else -> {
        val host = hostPort.substringBefore(':')
        val portStr = hostPort.substringAfter(':')
        HostPort(host, parsePort(portStr, hostPort))
      }
    }.also { require(it.host.isNotBlank()) { "No host in '$hostPort'" } }
  }
}

// The Logback calls setLogLevel makes, in an object of their own, so that no other class of the agent's links against
// Logback, which an app that embeds the agent may not have. Called only when Logback is on the classpath.
private object LogbackLevels {
  // Sets [loggerName]'s level to [level], one of setLogLevel's, or returns false when SLF4J's provider isn't Logback
  fun set(
    loggerName: String,
    level: String,
  ): Boolean {
    val logger = LoggerFactory.getLogger(loggerName) as? Logger ?: return false
    logger.level = Level.toLevel(level)
    return true
  }
}

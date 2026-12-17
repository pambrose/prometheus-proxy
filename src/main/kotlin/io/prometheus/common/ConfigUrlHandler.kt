package io.prometheus.common

import io.prometheus.common.Utils.sanitizeUrl
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.URLConnection
import java.net.URLDecoder
import java.net.URLStreamHandler
import java.util.Base64
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource.Monotonic

/**
 * Opens the config URL `--config` names for Typesafe Config to read, in place of the JDK's handler, which
 * `ConfigFactory.parseURL` opens with a bare `openConnection()` (December 16 review, #44, #45):
 *
 * - The URL's user info, which `HttpURLConnection` never sends, goes as HTTP Basic auth, its user name and password
 *   each percent-decoded, on a connection to the URL without it. The JDK sends a header set this way again only on a
 *   redirect to the same host and port, and follows none to another scheme, so the credentials reach only the URL's
 *   own origin.
 * - The connection gets [connectTimeout] to open and each read [readTimeout] to return, and the fetch ends
 *   [fetchTimeout] after it begins. A watchdog disconnects it then, which fails a read in progress in a TLS handshake,
 *   the response's headers, a redirect, or a body sent without a length, and each read of the body checks the time
 *   too. A read of a body sent with a length or in chunks, as most servers send one, holds a lock the disconnect waits
 *   on, so one that waits at the deadline ends at its own [readTimeout], up to that long past [fetchTimeout]. So a
 *   server that stalls, or sends without end, fails the load with a [SocketTimeoutException] in place of holding
 *   startup, the host's too for an embedded agent.
 * - A body past [maxBytes] fails the load with an [IOException].
 *
 * Typesafe opens an `include` in the config with the JDK's handler, so an include gets neither the credentials nor the
 * limits. No message here holds the URL, which Typesafe puts in front of each one it wraps, credentials and all, for
 * [BaseOptions] to redact. [connectionTo] opens the URL without its user info, which a spec points at a local server.
 */
internal class ConfigUrlHandler(
  private val connectTimeout: Duration = CONNECT_TIMEOUT,
  private val readTimeout: Duration = READ_TIMEOUT,
  private val fetchTimeout: Duration = FETCH_TIMEOUT,
  private val maxBytes: Long = MAX_BYTES,
  private val connectionTo: (URL) -> URLConnection = URL::openConnection,
) : URLStreamHandler() {
  /**
   * [configName], an `http` or `https` URL, as a [URL] this handler opens. Throws a [java.net.URISyntaxException] for
   * one the [URI] class refuses, and an [IllegalArgumentException] for one with no host, as a raw `@` in its user info
   * leaves it, or with a `:` in its user name, which Basic auth can't send. The [URL] class parses it, not [URI], which
   * finds no host in one with an underscore, such as a Compose service's `config_server`.
   */
  fun urlOf(configName: String): URL {
    val url = URL(null, URI(configName).toString(), this)
    require(!url.host.isNullOrEmpty()) {
      val twoAts = url.authority.orEmpty().count { it == '@' } > 1
      "The config URL ${sanitizeUrl(configName)} has no host" +
        if (twoAts) "; an @ in its user name or password is written %40" else ""
    }
    require(credentialsOf(url)?.first?.contains(':') != true) {
      "The config URL ${sanitizeUrl(configName)} has a : (%3A) in its user name, which HTTP Basic auth can't send"
    }
    return url
  }

  override fun openConnection(url: URL): URLConnection {
    // The URL as given, its path and query untouched, less its user info: "user:pass@host:port" keeps "host:port"
    val withoutUserInfo = URI("${url.protocol}://${url.authority.substringAfterLast('@')}${url.file}").toURL()
    val connection =
      connectionTo(withoutUserInfo).apply {
        connectTimeout = this@ConfigUrlHandler.connectTimeout.inWholeMilliseconds.toInt()
        readTimeout = this@ConfigUrlHandler.readTimeout.inWholeMilliseconds.toInt()
        basicAuthorization(url)?.let { setRequestProperty(AUTHORIZATION, it) }
      }
    return BoundedConnection(url, connection)
  }

  // The connection Typesafe reads: its requests and headers are the JDK connection's, and its fetch is bounded
  private inner class BoundedConnection(
    url: URL,
    private val connection: URLConnection,
  ) : URLConnection(url) {
    // The fetch's deadline, and the watchdog that disconnects the connection there, both set by its first step
    private lateinit var deadline: TimeMark
    private var watchdog: Future<*>? = null

    // Whether a disconnect the watchdog began is still waiting to close the connection
    private val disconnecting = AtomicBoolean()

    override fun connect() {
      fetching { connection.connect() }
      connected = true
    }

    override fun setRequestProperty(
      key: String,
      value: String?,
    ) = connection.setRequestProperty(key, value)

    override fun getHeaderField(name: String): String? {
      started()
      return connection.getHeaderField(name)
    }

    override fun getConnectTimeout(): Int = connection.connectTimeout

    override fun getReadTimeout(): Int = connection.readTimeout

    override fun getInputStream(): InputStream = fetching { BoundedBody(connection.getInputStream(), this) }

    // Sets the deadline and starts the watchdog, once. Disconnecting closes the socket, which fails the read in
    // progress, and it's repeated until the fetch ends, since a redirect's connection still opening at the deadline
    // isn't the JDK's to close until it's open.
    private fun started() {
      if (watchdog == null) {
        deadline = Monotonic.markNow() + fetchTimeout
        watchdog =
          deadlines.scheduleWithFixedDelay(
            ::disconnectAside,
            fetchTimeout.inWholeMilliseconds,
            WATCHDOG_REPEAT_MILLIS,
            TimeUnit.MILLISECONDS,
          )
      }
    }

    // Disconnects on a thread of [disconnects], one disconnect at a time. Closing a body sent with a length or in
    // chunks waits for a read of it in progress to return, at its read timeout, and that wait mustn't hold the
    // watchdog's one thread, which every fetch's deadline shares. A disconnect that fails is let go: the JDK's isn't
    // thread-safe, and the next, a second later, tries again.
    private fun disconnectAside() {
      if (disconnecting.compareAndSet(false, true))
        disconnects.execute {
          try {
            runCatchingNonFatal { (connection as? HttpURLConnection)?.disconnect() }
          } finally {
            disconnecting.set(false)
          }
        }
    }

    /** Ends the watchdog: the fetch failed, or its body was closed. */
    fun finished() {
      watchdog?.cancel(false)
    }

    /**
     * Runs [step] of the fetch: one begun past the deadline fails as the timeout, one that fails, however it fails,
     * ends the watchdog, and one whose exception comes past the deadline, as the watchdog's disconnecting fails it,
     * fails as the timeout too.
     */
    fun <T> fetching(step: () -> T): T {
      started()
      checkDeadline()
      return runCatching(step).getOrElse { e ->
        finished()
        throw if (e is Exception && deadline.hasPassedNow()) timeout(e) else e
      }
    }

    private fun checkDeadline() {
      if (deadline.hasPassedNow()) {
        finished()
        throw timeout(null)
      }
    }

    // The deadline's failure. What the deadline cut off, such as a read the disconnect's closed socket failed, is
    // suppressed, not its cause, so the timeout is the chain's last cause, which the log names (#47); and it's shown
    // as a log shows it, its URLs redacted, since the redaction of what's logged leaves suppressed exceptions out.
    private fun timeout(cutOff: Exception?) =
      SocketTimeoutException("The config was still arriving after $fetchTimeout").apply {
        cutOff?.let { addSuppressed(ShownThrowable.of(it)) }
      }
  }

  // A response body whose every read is a step of [fetch], and that fails a read past maxBytes
  private inner class BoundedBody(
    private val body: InputStream,
    private val fetch: BoundedConnection,
  ) : InputStream() {
    private var count = 0L

    override fun read(): Int = fetch.fetching { body.read().also { if (it >= 0) counted(1) } }

    override fun read(
      b: ByteArray,
      off: Int,
      len: Int,
    ): Int = fetch.fetching { body.read(b, off, len).also { if (it > 0) counted(it) } }

    override fun available(): Int = body.available()

    override fun close() {
      fetch.finished()
      body.close()
    }

    private fun counted(bytes: Int) {
      count += bytes
      if (count > maxBytes)
        throw IOException("The config is larger than ${maxBytes / BYTES_PER_MIB} MiB")
    }
  }

  companion object {
    /** How long a config URL's connection may take to open. */
    val CONNECT_TIMEOUT: Duration = 10.seconds

    /** How long each read of a config URL's response, its headers' included, may wait for data. */
    val READ_TIMEOUT: Duration = 30.seconds

    /**
     * How long after it begins a config URL's fetch ends, whether or not its response has all come, or, for a read of a
     * body sent with a length or in chunks that's waiting then, at that read's [READ_TIMEOUT].
     */
    val FETCH_TIMEOUT: Duration = 60.seconds

    /** The most of a config URL's body that's read: 16 MiB. */
    const val MAX_BYTES: Long = 16L * 1024 * 1024

    private const val BYTES_PER_MIB = 1024 * 1024
    private const val AUTHORIZATION = "Authorization"
    private const val WATCHDOG_REPEAT_MILLIS = 1000L
    private const val WATCHDOG_IDLE_SECS = 5L

    // Disconnects each fetch at its deadline: one daemon thread, started by the first fetch and ended when it has had
    // none to watch for a few seconds, so it never holds the JVM or an embedded agent's host
    private val deadlines =
      ScheduledThreadPoolExecutor(1) { task -> Thread(task, "config-url-deadline").apply { isDaemon = true } }.apply {
        removeOnCancelPolicy = true
        setKeepAliveTime(WATCHDOG_IDLE_SECS, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
      }

    // Runs the watchdog's disconnects, which can wait, each fetch's one at a time: daemon threads, each ended after a
    // few idle seconds
    private val disconnects =
      ThreadPoolExecutor(0, Int.MAX_VALUE, WATCHDOG_IDLE_SECS, TimeUnit.SECONDS, SynchronousQueue()) { task ->
        Thread(task, "config-url-disconnect").apply { isDaemon = true }
      }

    /** How many fetches the watchdog watches now: none once each has ended, failed, or had its body closed. */
    internal val watchedFetches: Int
      get() = deadlines.queue.size

    // The URL's user name and password, each percent-decoded, split at the first ':', the password empty for user info
    // with none. Null for a URL with no user info. A '+' stays one, as a URL's user info doesn't encode a space as one.
    private fun credentialsOf(url: URL): Pair<String, String>? =
      url.userInfo
        ?.takeIf { it.isNotEmpty() }
        ?.let { decoded(it.substringBefore(':')) to decoded(it.substringAfter(':', "")) }

    private fun decoded(part: String): String = URLDecoder.decode(part.replace("+", "%2B"), Charsets.UTF_8)

    // The URL's user info as a Basic auth header: "user:password", or "user:" for one with no password. Null for a URL
    // without user info.
    private fun basicAuthorization(url: URL): String? =
      credentialsOf(url)?.let { (user, password) ->
        "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray(Charsets.UTF_8))
      }
  }
}

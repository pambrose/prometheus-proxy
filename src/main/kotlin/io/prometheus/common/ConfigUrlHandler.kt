package io.prometheus.common

import io.prometheus.common.Utils.sanitizeUrl
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.net.URLConnection
import java.net.URLDecoder
import java.net.URLStreamHandler
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Opens the config URL `--config` names for Typesafe Config to read, in place of the JDK's handler, which
 * `ConfigFactory.parseURL` opens with a bare `openConnection()` (December 16 review, #44, #45):
 *
 * - The URL's user info, which `HttpURLConnection` never sends, goes as HTTP Basic auth, its user name and password
 *   each percent-decoded, on a connection to the URL without it. The JDK sends a header set this way again only on a
 *   redirect to the same host and port, and follows none to another scheme, so the credentials reach only the URL's
 *   own origin.
 * - The fetch runs on a daemon thread of its own, which connects, with [connectTimeout] to open the connection, and
 *   reads the whole body into memory, each read with [readTimeout] to return, for Typesafe to parse. The caller waits
 *   for it [fetchTimeout] at most, then disconnects it, on another thread, and fails the load with a
 *   [SocketTimeoutException], leaving it behind to end when its connection closes or a read times out. So nothing a
 *   server does, nor a DNS lookup that stalls, holds startup, the host's too for an embedded agent, past
 *   [fetchTimeout]: not a server that stalls, nor one that sends without end, even a chunked body's framing a byte at a
 *   time, which keeps one JDK read going, holding the lock the disconnect waits on, for as long as the bytes come.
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
  private val maxBytes: Int = MAX_BYTES,
  private val connectionTo: (URL) -> URLConnection = URL::openConnection,
) : URLStreamHandler() {
  /**
   * [configName], an `http` or `https` URL, as a [URL] this handler opens. Throws an [IllegalArgumentException] for one
   * the [URI] class refuses, naming why and where but not quoting the URL, credentials and all, as its
   * [URISyntaxException] does; for one with no host, as a raw `@` in its user info leaves it; or for one with a `:` in
   * its user name, which Basic auth can't send. The [URL] class parses it, not [URI], which finds no host in one with
   * an underscore, such as a Compose service's `config_server`.
   */
  fun urlOf(configName: String): URL {
    val url = URL(null, validUri(configName).toString(), this)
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

  // The URISyntaxException's message ends with the URL whole, where a space in its user info, which the URI class
  // refuses, keeps the redaction from finding the credentials, so it's left out, and with it the exception.
  @Suppress("SwallowedException")
  private fun validUri(configName: String): URI =
    try {
      URI(configName)
    } catch (e: URISyntaxException) {
      val where = if (e.index >= 0) " at index ${e.index}" else ""
      throw IllegalArgumentException("The config URL ${sanitizeUrl(configName)} isn't a valid URL: ${e.reason}$where")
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

  // The connection Typesafe reads: its request properties and headers are the JDK connection's, and its body is what
  // the fetch, which its first step runs, read
  private inner class BoundedConnection(
    url: URL,
    private val connection: URLConnection,
  ) : URLConnection(url) {
    // The fetch's body, or why it failed, once a step has run it
    private var fetched: Result<ByteArray>? = null

    override fun connect() {
      body()
      connected = true
    }

    override fun setRequestProperty(
      key: String,
      value: String?,
    ) = connection.setRequestProperty(key, value)

    // None for a fetch that failed, whose connection a fetch left behind may still be using
    override fun getHeaderField(name: String): String? =
      if (fetch().isSuccess) connection.getHeaderField(name) else null

    override fun getConnectTimeout(): Int = connection.connectTimeout

    override fun getReadTimeout(): Int = connection.readTimeout

    override fun getInputStream(): InputStream = ByteArrayInputStream(body())

    private fun body(): ByteArray = fetch().getOrThrow()

    private fun fetch(): Result<ByteArray> = fetched ?: runCatching { fetchedWithin(connection) }.also { fetched = it }
  }

  // The body [connection] gives, fetched on a thread of [fetches], which the caller waits fetchTimeout for at most
  private fun fetchedWithin(connection: URLConnection): ByteArray {
    val fetch = fetches.submit(Callable { bodyOf(connection) })
    return runCatching { fetch.get(fetchTimeout.inWholeNanoseconds, TimeUnit.NANOSECONDS) }
      .getOrElse { throw failureOf(it, connection) }
  }

  // The whole body, read on a fetch's thread, which getInputStream connects for, and the stream closed after
  private fun bodyOf(connection: URLConnection): ByteArray =
    connection.getInputStream().use { body ->
      body.readNBytes(maxBytes + 1).also {
        if (it.size > maxBytes)
          throw IOException("The config is larger than ${maxBytes / BYTES_PER_MIB} MiB")
      }
    }

  // What a wait for the fetch that ended in [e] fails with: the fetch's own failure, or, for a wait that timed out or
  // was interrupted, the timeout, the chain's last cause, which the log names (#47), or the interrupt, kept for the
  // caller. Either leaves the fetch behind, disconnected.
  private fun failureOf(
    e: Throwable,
    connection: URLConnection,
  ): Throwable =
    when (e) {
      is ExecutionException -> {
        e.cause ?: e
      }

      is TimeoutException -> {
        disconnectAside(connection)
        SocketTimeoutException("The config was still arriving after $fetchTimeout")
      }

      is InterruptedException -> {
        disconnectAside(connection)
        Thread.currentThread().interrupt()
        InterruptedIOException("Interrupted while waiting for the config")
      }

      else -> {
        e
      }
    }

  companion object {
    /** How long a config URL's connection may take to open. */
    val CONNECT_TIMEOUT: Duration = 10.seconds

    /** How long each read of a config URL's response, its headers' included, may wait for data. */
    val READ_TIMEOUT: Duration = 30.seconds

    /** How long after it begins a config URL's fetch ends, whether or not its response has all come. */
    val FETCH_TIMEOUT: Duration = 60.seconds

    /** The most of a config URL's body that's read: 16 MiB. */
    const val MAX_BYTES: Int = 16 * 1024 * 1024

    private const val BYTES_PER_MIB = 1024 * 1024
    private const val AUTHORIZATION = "Authorization"
    private const val IDLE_SECS = 5L

    // Runs each fetch, and the disconnect of one the caller stopped waiting for: daemon threads, so a fetch left
    // behind never holds the JVM or an embedded agent's host, each ended after a few idle seconds
    private val fetches =
      ThreadPoolExecutor(0, Int.MAX_VALUE, IDLE_SECS, TimeUnit.SECONDS, SynchronousQueue()) { task ->
        Thread(task, "config-url-fetch").apply { isDaemon = true }
      }

    // Disconnects [connection] on a thread of [fetches], since closing a body sent with a length or in chunks waits
    // for a read of it in progress, which a server can keep going. One that fails is let go: the JDK's disconnect
    // isn't thread-safe, and the fetch ends anyway when its connection closes or a read times out.
    private fun disconnectAside(connection: URLConnection) {
      fetches.execute { runCatchingNonFatal { (connection as? HttpURLConnection)?.disconnect() } }
    }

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

package io.prometheus.common

import io.prometheus.common.Utils.sanitizeUrl
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.util.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource.Monotonic

/**
 * Opens the config URL `--config` names for Typesafe Config to read, in place of the JDK's handler, which
 * `ConfigFactory.parseURL` opens with a bare `openConnection()` (December 16 review, #44, #45):
 *
 * - The URL's user info, which `HttpURLConnection` never sends, goes as HTTP Basic auth, percent-decoded, on a
 *   connection to the URL without it. The JDK sends a header set this way again only on a redirect to the same host and
 *   port, and follows none to another scheme, so the credentials reach only the URL's own origin.
 * - The connection gets [connectTimeout] to open and each read [readTimeout] to return, the response's headers'
 *   included, and a read past [fetchTimeout] from the connection's opening fails, so a server that stalls, or sends
 *   without end, fails the load with a [SocketTimeoutException] in place of holding startup, the host's too for an
 *   embedded agent.
 * - A body past [maxBytes] fails the load with an [IOException].
 *
 * Typesafe opens an `include` in the config with the JDK's handler, so an include gets neither the credentials nor the
 * limits. No message here holds the URL, which Typesafe puts in front of each one it wraps, credentials and all, for
 * [BaseOptions] to redact.
 */
internal class ConfigUrlHandler(
  private val connectTimeout: Duration = CONNECT_TIMEOUT,
  private val readTimeout: Duration = READ_TIMEOUT,
  private val fetchTimeout: Duration = FETCH_TIMEOUT,
  private val maxBytes: Long = MAX_BYTES,
) : URLStreamHandler() {
  /**
   * [configName], an `http` or `https` URL, as a [URL] this handler opens. Throws [IllegalArgumentException] for one
   * with no host, as a raw `@` in its user info leaves it, and a [java.net.URISyntaxException] for one the [URI] class
   * refuses.
   */
  fun urlOf(configName: String): URL {
    val uri = URI(configName)
    require(uri.host != null) {
      "The config URL ${sanitizeUrl(configName)} has no host; an @ in its user name or password is written %40"
    }
    return URL(null, uri.toString(), this)
  }

  override fun openConnection(url: URL): URLConnection {
    // The URL as given, its path and query untouched, less its user info: "user:pass@host:port" keeps "host:port"
    val withoutUserInfo = URI("${url.protocol}://${url.authority.substringAfterLast('@')}${url.file}").toURL()
    val connection =
      withoutUserInfo.openConnection().apply {
        connectTimeout = this@ConfigUrlHandler.connectTimeout.inWholeMilliseconds.toInt()
        readTimeout = this@ConfigUrlHandler.readTimeout.inWholeMilliseconds.toInt()
        basicAuthorization(url)?.let { setRequestProperty(AUTHORIZATION, it) }
      }
    return BoundedConnection(url, connection, Monotonic.markNow() + fetchTimeout)
  }

  // The connection Typesafe reads: its requests and headers are the JDK connection's, and its body is bounded
  private inner class BoundedConnection(
    url: URL,
    private val connection: URLConnection,
    private val deadline: TimeMark,
  ) : URLConnection(url) {
    override fun connect() {
      connection.connect()
      connected = true
    }

    override fun setRequestProperty(
      key: String,
      value: String?,
    ) = connection.setRequestProperty(key, value)

    override fun getHeaderField(name: String): String? = connection.getHeaderField(name)

    override fun getConnectTimeout(): Int = connection.connectTimeout

    override fun getReadTimeout(): Int = connection.readTimeout

    override fun getInputStream(): InputStream = BoundedBody(connection.getInputStream(), deadline)
  }

  // A response body that fails a read once the fetch's time is up or past maxBytes
  private inner class BoundedBody(
    body: InputStream,
    private val deadline: TimeMark,
  ) : FilterInputStream(body) {
    private var count = 0L

    override fun read(): Int {
      checkDeadline()
      return super.read().also { if (it >= 0) counted(1) }
    }

    override fun read(
      b: ByteArray,
      off: Int,
      len: Int,
    ): Int {
      checkDeadline()
      return super.read(b, off, len).also { if (it > 0) counted(it) }
    }

    private fun checkDeadline() {
      if (deadline.hasPassedNow())
        throw SocketTimeoutException("The config was still arriving after $fetchTimeout")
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

    /** How long after its connection opens a config URL's response may still be read. */
    val FETCH_TIMEOUT: Duration = 60.seconds

    /** The most of a config URL's body that's read: 16 MiB. */
    const val MAX_BYTES: Long = 16L * 1024 * 1024

    private const val BYTES_PER_MIB = 1024 * 1024
    private const val AUTHORIZATION = "Authorization"

    // The URL's user info, percent-decoded, as a Basic auth header: "user:password", or "user:" for one with no
    // password. Null for a URL without user info.
    private fun basicAuthorization(url: URL): String? {
      val uri = url.toURI()
      val userInfo = uri.userInfo?.takeIf { it.isNotEmpty() } ?: return null
      val credentials = if (':' in uri.rawUserInfo) userInfo else "$userInfo:"
      return "Basic " + Base64.getEncoder().encodeToString(credentials.toByteArray(Charsets.UTF_8))
    }
  }
}

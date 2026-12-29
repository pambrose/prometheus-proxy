package io.prometheus.agent

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.grpc.HttpConnectProxiedSocketAddress
import io.grpc.ManagedChannelBuilder
import io.grpc.netty.NettyChannelBuilder
import io.netty.channel.ChannelOption
import io.prometheus.agent.HttpProxyVariable.HTTPS_PROXY
import io.prometheus.agent.HttpProxyVariable.NO_PROXY
import io.prometheus.common.BaseOptions.Companion.HTTP_PREFIX
import io.prometheus.common.Utils.HostPort
import io.prometheus.common.Utils.parseHostPort
import io.prometheus.common.credentialsIn
import io.prometheus.common.ipAddressOf
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import kotlin.time.Duration.Companion.seconds

/**
 * An HTTP proxy the agent reaches a proxy endpoint through, for a network whose only way out is one: the agent asks it,
 * with HTTP CONNECT, for a tunnel to the endpoint, which carries the gRPC connection, and its TLS, as they are. It logs
 * in with the user name and password in the proxy's URL, when it has them.
 *
 * The HTTP proxy's own name is looked up, with [lookUp], as the agent connects ([HttpProxyNameResolver]), and the
 * endpoint's never is: the HTTP proxy resolves it. `toString()` gives its address and [source], what named it, and
 * never its login.
 */
internal class HttpConnectProxy private constructor(
  private val address: HostPort,
  private val credentials: Pair<String, String>?,
  private val source: String,
  private val lookUp: (String) -> Array<InetAddress>,
) {
  /**
   * Has [builder]'s channel, to [endpoint], go through this HTTP proxy, by each address of its name in turn until one
   * gets there. An in-process channel, which dials nothing, is left as it is.
   */
  @Suppress("DEPRECATION") // nameResolverFactory
  fun routeTo(
    endpoint: HostPort,
    builder: ManagedChannelBuilder<*>,
  ) {
    // The factory is deprecated in favor of one registered for the whole JVM, which an embedded agent's host would get
    if (builder is NettyChannelBuilder)
      builder
        .withOption(ChannelOption.CONNECT_TIMEOUT_MILLIS, CONNECT_TIMEOUT.inWholeMilliseconds.toInt())
        .nameResolverFactory(HttpProxyNameResolver.Factory { addressesFor(endpoint) })
  }

  /** What to dial for a tunnel to [endpoint]: each address of the HTTP proxy's name, looked up now, with its login. */
  internal fun addressesFor(endpoint: HostPort): List<HttpConnectProxiedSocketAddress> =
    lookUp(address.host).map { ip ->
      HttpConnectProxiedSocketAddress
        .newBuilder()
        .setTargetAddress(InetSocketAddress.createUnresolved(endpoint.host, endpoint.port))
        .setProxyAddress(InetSocketAddress(ip, address.port))
        .setUsername(credentials?.first)
        .setPassword(credentials?.second)
        .build()
    }

  override fun toString() = "${address.spec} ($source)"

  companion object {
    private val logger = logger {}

    private const val SETTING = "agent.proxy.httpProxy"

    // The port of an http:// URL that gives none
    private const val DEFAULT_PORT = 80

    // How long each address has to take a connection, as long as Netty then gives the HTTP proxy to answer. Netty's own
    // 30 seconds are the connect call's whole deadline, so an address that never answers would leave none for the next.
    private val CONNECT_TIMEOUT = 10.seconds

    private val SCHEME = Regex("^[a-z][a-z0-9+.-]*://", RegexOption.IGNORE_CASE)

    /**
     * The HTTP proxy each of [endpoints] is reached through, without those dialed directly, or as the JVM says.
     *
     * [setting], `agent.proxy.httpProxy`, names it for every endpoint, whatever else is set. Without it, `HTTPS_PROXY`
     * does, read with [env], but for the endpoints [NoProxy] covers and those [jvmRoutes] says the JVM's own settings
     * do, which gRPC follows by itself. It's set for a whole machine, perhaps for other programs, so one the agent
     * can't use is ignored, with a warning, where a [setting] it can't use throws an [IllegalArgumentException].
     */
    fun byEndpoint(
      endpoints: List<HostPort>,
      setting: String,
      env: (String) -> String?,
      lookUp: (String) -> Array<InetAddress> = InetAddress::getAllByName,
      jvmRoutes: (HostPort) -> Boolean = ::jvmRoutes,
    ): Map<HostPort, HttpConnectProxy> =
      if (setting.isNotBlank()) {
        val httpProxy = parse(setting, SETTING, lookUp)
        endpoints.associateWith { httpProxy }
      } else {
        HTTPS_PROXY.valueIn(env)?.let { (variable, value) ->
          val noProxy = NoProxy(NO_PROXY.valueIn(env)?.second.orEmpty())
          val proxied = endpoints.filterNot { noProxy.covers(it) || jvmRoutes(it) }
          val httpProxy = if (proxied.isEmpty()) null else parseOrIgnore(value, variable, lookUp)
          httpProxy?.let { proxied.associateWith { httpProxy } }
        }.orEmpty()
      }

    // As [parse], but null, with a warning, for a proxy the agent can't use.
    private fun parseOrIgnore(
      value: String,
      variable: String,
      lookUp: (String) -> Array<InetAddress>,
    ): HttpConnectProxy? =
      try {
        parse(value, variable, lookUp)
      } catch (e: IllegalArgumentException) {
        logger.warn { "Ignoring $variable, so the agent connects to its proxy directly: ${e.message}" }
        null
      }

    /**
     * Whether the JVM's own settings say how to reach [endpoint]: `-Dhttps.proxyHost`, whose `http.nonProxyHosts` then
     * decide too, or a [ProxySelector] of the host app's that names a proxy for it. Read as gRPC's default detector
     * reads them.
     */
    internal fun jvmRoutes(endpoint: HostPort): Boolean =
      !System.getProperty("https.proxyHost").isNullOrBlank() ||
        runCatching {
          val uri = URI("https", null, endpoint.host, endpoint.port, null, null, null)
          ProxySelector.getDefault()?.select(uri).orEmpty().any { it.type() != Proxy.Type.DIRECT }
        }.getOrDefault(false)

    /**
     * [url], a proxy's, as a setting's value is shown: with whatever stands before its last `@` masked. One with no
     * host in it, which the agent refuses, is shown only as set, since a password may stand where the host should.
     */
    fun shownUrl(url: String): String =
      when {
        url.isBlank() -> url
        addressIn(url) == null -> "(set)"
        '@' in url -> "***@${url.substringAfterLast('@')}"
        else -> url
      }

    // The proxy [value], [source]'s, names, as http://[user:password@]host[:port], the scheme optional, as curl and
    // Go's programs take it. An @ or a / left as it is in the password is the password's, as the last @ ends it. No
    // message quotes the value, nor has the parser's as its cause: in one with no @, the password is where the port is.
    private fun parse(
      value: String,
      source: String,
      lookUp: (String) -> Array<InetAddress>,
    ): HttpConnectProxy {
      val url = value.trim()
      val scheme = SCHEME.find(url)?.value.orEmpty()
      require(scheme.isEmpty() || scheme.equals(HTTP_PREFIX, ignoreCase = true)) {
        "$source names a proxy to reach over $scheme, and the agent reaches an HTTP proxy only over $HTTP_PREFIX"
      }
      val authority = url.drop(scheme.length)
      val address = addressIn(url)
      require(address != null) {
        "$source isn't a URL such as ${HTTP_PREFIX}host:port or ${HTTP_PREFIX}user:password@host:port"
      }
      return HttpConnectProxy(address, credentialsOf(authority.substringBeforeLast('@', ""), source), source, lookUp)
    }

    // The host and port in [url], a proxy's, or null when it has none the agent can use. A host holds a colon only as
    // an IPv6 address: any other is a login with no host after it, its password's colon and all.
    private fun addressIn(url: String): HostPort? =
      runCatching {
        val authority = url.trim().replaceFirst(SCHEME, "")
        parseHostPort(authority.substringAfterLast('@').removeSuffix("/"), DEFAULT_PORT)
      }.getOrNull()
        ?.takeIf { it.port > 0 && it.host.none { c -> c.isWhitespace() || c in "/?#\\" } }
        ?.takeIf { ':' !in it.host || ipAddressOf(it.host) != null }

    // The user name and password of [userInfo], [source]'s, or null for none. HTTP Basic auth ends the name at its
    // first ':', so a name can't hold one.
    private fun credentialsOf(
      userInfo: String,
      source: String,
    ): Pair<String, String>? {
      val credentials = runCatching { credentialsIn(userInfo) }
      require(credentials.isSuccess) { "$source has a % in its user name or password that isn't written as %25" }
      return credentials.getOrNull()?.also { (username, _) ->
        require(':' !in username) { "$source has a ':' in its user name, which HTTP Basic auth can't send" }
      }
    }
  }
}

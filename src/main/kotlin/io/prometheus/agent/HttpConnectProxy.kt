package io.prometheus.agent

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.grpc.HttpConnectProxiedSocketAddress
import io.grpc.ProxiedSocketAddress
import io.grpc.ProxyDetector
import io.prometheus.agent.HttpProxyVariable.HTTPS_PROXY
import io.prometheus.agent.HttpProxyVariable.NO_PROXY
import io.prometheus.common.Utils.HostPort
import io.prometheus.common.Utils.parseHostPort
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.URLDecoder

/**
 * An HTTP proxy the agent reaches a proxy endpoint through, for a network whose only way out is one: the agent asks it,
 * with HTTP CONNECT, for a tunnel to the endpoint, which carries the gRPC connection, and its TLS, as they are. It logs
 * in with the user name and password in the proxy's URL, when it has them.
 *
 * gRPC asks it what to dial each time it resolves the endpoint, so the HTTP proxy's own name is looked up again then,
 * and the endpoint's never is: the HTTP proxy resolves it. `toString()` gives its address and [source], what named it,
 * and never its login.
 */
internal class HttpConnectProxy private constructor(
  private val address: HostPort,
  private val credentials: Pair<String, String>?,
  private val source: String,
) : ProxyDetector {
  override fun proxyFor(targetServerAddress: SocketAddress): ProxiedSocketAddress? =
    if (targetServerAddress is InetSocketAddress)
      HttpConnectProxiedSocketAddress
        .newBuilder()
        .setTargetAddress(targetServerAddress)
        // gRPC takes only an address that's resolved
        .setProxyAddress(InetSocketAddress(InetAddress.getByName(address.host), address.port))
        .setUsername(credentials?.first)
        .setPassword(credentials?.second)
        .build()
    else
      null

  override fun toString() = "${address.spec} ($source)"

  companion object {
    private val logger = logger {}

    private const val SETTING = "agent.proxy.httpProxy"

    // The port of an http:// URL that gives none
    private const val DEFAULT_PORT = 80

    private val SCHEME = Regex("^([a-z][a-z0-9+.-]*)://", RegexOption.IGNORE_CASE)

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
      jvmRoutes: (HostPort) -> Boolean = ::jvmRoutes,
    ): Map<HostPort, HttpConnectProxy> =
      if (setting.isNotBlank()) {
        val httpProxy = parse(setting, SETTING)
        endpoints.associateWith { httpProxy }
      } else {
        val noProxy = NoProxy(NO_PROXY.valueIn(env)?.second.orEmpty())
        val proxied = endpoints.filterNot { noProxy.covers(it) || jvmRoutes(it) }
        val httpProxy = if (proxied.isEmpty()) null else fromEnvironment(env)
        if (httpProxy == null) emptyMap() else proxied.associateWith { httpProxy }
      }

    // The HTTP proxy HTTPS_PROXY names, or null when it's unset, or names one the agent can't use, which is warned of.
    private fun fromEnvironment(env: (String) -> String?): HttpConnectProxy? =
      HTTPS_PROXY.valueIn(env)?.let { (variable, value) ->
        try {
          parse(value, variable)
        } catch (e: IllegalArgumentException) {
          logger.warn { "Ignoring $variable, so the agent connects to its proxy directly: ${e.message}" }
          null
        }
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

    /** [url], a proxy's, as a setting's value is shown: with whatever stands before its last `@` masked. */
    fun shownUrl(url: String): String = if ('@' in url) "***@${url.substringAfterLast('@')}" else url

    // The proxy [value], [source]'s, names, as http://[user:password@]host[:port], the scheme optional, as curl and
    // Go's programs take it. An @ or a / left as it is in the password is the password's, as the last @ ends it. No
    // message quotes the value, nor has the parser's as its cause: in one with no @, the password is where the port is.
    private fun parse(
      value: String,
      source: String,
    ): HttpConnectProxy {
      val url = value.trim()
      val scheme = SCHEME.find(url)
      val schemeName = scheme?.groupValues?.get(1)?.lowercase() ?: "http"
      require(schemeName == "http") {
        "$source names a proxy to reach over $schemeName://, and the agent reaches an HTTP proxy only over http://"
      }
      val authority = url.drop(scheme?.value.orEmpty().length)
      val hostPort = authority.substringAfterLast('@').removeSuffix("/")
      val address =
        runCatching { parseHostPort(hostPort, DEFAULT_PORT) }
          .getOrNull()
          ?.takeIf { it.port > 0 && it.host.none { c -> c.isWhitespace() || c in "/?#\\" } }
      require(address != null) { "$source isn't a URL such as http://host:port or http://user:password@host:port" }
      return HttpConnectProxy(address, credentialsOf(authority.substringBeforeLast('@', ""), source), source)
    }

    // The user name and password of [userInfo], [source]'s, each percent-decoded, split at the first ':'; null for
    // none. HTTP Basic auth ends the name at its first ':', so a name can't hold one.
    private fun credentialsOf(
      userInfo: String,
      source: String,
    ): Pair<String, String>? {
      if (userInfo.isEmpty())
        return null
      val credentials =
        runCatching { decoded(userInfo.substringBefore(':')) to decoded(userInfo.substringAfter(':', "")) }.getOrNull()
      require(credentials != null) { "$source has a % in its user name or password that isn't written as %25" }
      require(':' !in credentials.first) { "$source has a ':' in its user name, which HTTP Basic auth can't send" }
      return credentials
    }

    private fun decoded(part: String): String = URLDecoder.decode(part.replace("+", "%2B"), Charsets.UTF_8)
  }
}

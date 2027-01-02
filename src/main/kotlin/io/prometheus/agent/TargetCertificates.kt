package io.prometheus.agent

import io.ktor.http.Url
import io.ktor.http.hostIsIp
import io.ktor.http.isSecure
import io.ktor.http.toURI
import io.prometheus.agent.CertificateName.Kind
import io.prometheus.common.ipAddressOf
import io.prometheus.common.ipAddressWithoutZone
import java.net.Proxy
import java.net.ProxySelector
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * What the certificate of an HTTPS target has to name: the host in the target's URL, by its [kind]. [host] is that
 * host, without an IPv6 address's brackets, for a target with a client of its own, which checks for it alone, and null
 * for those that share the client of their kind.
 */
internal data class CertificateName(
  val kind: Kind,
  val host: String? = null,
) {
  enum class Kind { HOST_NAME, IPV4, IPV6 }

  override fun toString() = listOfNotNull(kind, host).joinToString(" ")

  companion object {
    /** A host name, whichever the URL has. */
    val HOST_NAME = CertificateName(Kind.HOST_NAME)

    /**
     * What [url]'s target has to name. One over plain HTTP, which has no certificate, counts as a [HOST_NAME], and so
     * does an IPv4 address in short, such as 127.1, as it does for Prometheus. An IPv4 address, in short or not, has a
     * client of its own only where it may be reached through an HTTP proxy, where the client has to be told what to
     * check for, so that an agent with many such targets doesn't need a client for each.
     */
    fun of(url: Url): CertificateName {
      val host = url.host
      return when {
        !url.protocol.isSecure() -> {
          HOST_NAME
        }

        host.startsWith('[') -> {
          CertificateName(Kind.IPV6, host.removeSurrounding("[", "]"))
        }

        else -> {
          CertificateName(
            if (hostIsIp(host)) Kind.IPV4 else Kind.HOST_NAME,
            host.takeIf { it.all { char -> char.isDigit() || char == '.' } && mayUseHttpProxy(url) },
          )
        }
      }
    }

    // Whether the HTTP client may reach [url] through an HTTP proxy, as the JVM's settings, such as -Dhttps.proxyHost,
    // or the app's ProxySelector say. The client asks with the same URI, less its login. When the selector can't say,
    // it may.
    private fun mayUseHttpProxy(url: Url): Boolean =
      runCatching { ProxySelector.getDefault().select(url.toURI()).any { it.type() != Proxy.Type.DIRECT } }
        .getOrDefault(true)
  }
}

/**
 * Trusts the certificates that [trustStore]'s manager does, or the JVM's when it's null, whose `subjectAltName` names
 * the host in the target's URL as [name] says: with a host name, or with an IP address, [name]'s own where it has one.
 * That it names the URL's own host name, or the IPv4 address of a client that serves many, is checked as each
 * connection is made.
 */
internal class TargetTrustManager(
  private val trustStore: X509TrustManager?,
  private val name: CertificateName,
) : X509TrustManager {
  // The JVM's is made for each check, as the HTTP client makes its own, so a trust store that changes is read again.
  private fun trusted(): X509TrustManager = trustStore ?: jvmTrustManager()

  override fun getAcceptedIssuers(): Array<X509Certificate> = trusted().acceptedIssuers

  override fun checkClientTrusted(
    chain: Array<X509Certificate>,
    authType: String,
  ) = trusted().checkClientTrusted(chain, authType)

  override fun checkServerTrusted(
    chain: Array<X509Certificate>,
    authType: String,
  ) {
    trusted().checkServerTrusted(chain, authType)
    val alternativeNames = chain.first().subjectAlternativeNames.orEmpty()
    val hosts = alternativeNames.filter { it[0] == DNS_NAME }.map { it[1] as String }
    val addresses = alternativeNames.filter { it[0] == IP_ADDRESS }.map { it[1] as String }
    val named =
      if (name.kind == Kind.HOST_NAME)
        hosts.isNotEmpty()
      else
        addresses.any { name.host == null || isSameAddress(it, name.host) }
    if (!named)
      throw CertificateException(refusal(hosts.map { "DNS:$it" } + addresses.map { "IP:$it" }))
  }

  // Why a certificate that names [names] is refused, in the words of a subjectAltName extension: what it has to name,
  // what to do, and what it does name, last, since the target chose that and it may be long. At an IPv6 address, one
  // that names the address can still be refused for its host names, so the way out is a host name in the URL.
  private fun refusal(names: List<String>): String {
    val needed =
      if (name.kind == Kind.HOST_NAME)
        "host name in its subjectAltName, as DNS:<host name>"
      else
        "address in its subjectAltName, as IP:${name.host ?: "<address>"}"
    val advice =
      if (name.kind == Kind.IPV6)
        "put a host name in the URL instead, one the certificate has"
      else
        "give the target one that does, or put a name the certificate has in the URL"
    val named =
      when {
        names.isEmpty() -> "no host name or address there, and a common name doesn't count"
        names.size <= MAX_SHOWN_NAMES -> "only ${names.joinToString()}"
        else -> "${names.take(MAX_SHOWN_NAMES).joinToString()}, and ${names.size - MAX_SHOWN_NAMES} more"
      }
    return "The target's certificate must name the URL's $needed: $advice. It names $named"
  }

  private companion object {
    // The kinds of names X509Certificate.getSubjectAlternativeNames gives
    const val DNS_NAME = 2
    const val IP_ADDRESS = 7

    const val MAX_SHOWN_NAMES = 5

    // Whether [address], a certificate's, is [other], the URL's, however each is written: an IPv6 address can be
    // shortened in more ways than one. A link-local one may have a zone in a URL, which no certificate names.
    fun isSameAddress(
      address: String,
      other: String,
    ): Boolean = ipAddressOf(address).let { it != null && it == ipAddressWithoutZone(other) }

    fun jvmTrustManager(): X509TrustManager =
      TrustManagerFactory
        .getInstance(TrustManagerFactory.getDefaultAlgorithm())
        .apply { init(null as KeyStore?) }
        .trustManagers
        .firstNotNullOf { it as? X509TrustManager }
  }
}

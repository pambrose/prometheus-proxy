package io.prometheus.agent

import java.net.Socket
import java.security.cert.X509Certificate
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedTrustManager

// Trusts every certificate, for agent.http.enableTrustAllX509Certificates, which skips verification entirely. Extended,
// so the JDK's TLS calls its own checks, which skip the host name too: it checks the host name itself around a plain
// X509TrustManager, as the JDK's HTTP client asks it to.
internal object TrustAllX509TrustManager : X509ExtendedTrustManager() {
  private val EMPTY_CERTIFICATES: Array<X509Certificate?> = arrayOfNulls(0)

  override fun getAcceptedIssuers(): Array<X509Certificate?> = EMPTY_CERTIFICATES

  override fun checkClientTrusted(
    certs: Array<X509Certificate?>?,
    authType: String?,
  ) {
  }

  override fun checkServerTrusted(
    certs: Array<X509Certificate?>?,
    authType: String?,
  ) {
  }

  override fun checkClientTrusted(
    certs: Array<X509Certificate?>?,
    authType: String?,
    socket: Socket?,
  ) {
  }

  override fun checkServerTrusted(
    certs: Array<X509Certificate?>?,
    authType: String?,
    socket: Socket?,
  ) {
  }

  override fun checkClientTrusted(
    certs: Array<X509Certificate?>?,
    authType: String?,
    engine: SSLEngine?,
  ) {
  }

  override fun checkServerTrusted(
    certs: Array<X509Certificate?>?,
    authType: String?,
    engine: SSLEngine?,
  ) {
  }
}

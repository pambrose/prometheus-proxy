package io.prometheus.agent

import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

// https://stackoverflow.com/questions/66490928/how-can-i-disable-ktor-client-ssl-verification

internal object TrustAllX509TrustManager : X509TrustManager {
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
}

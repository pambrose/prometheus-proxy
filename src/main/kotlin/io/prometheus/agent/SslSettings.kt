package io.prometheus.agent

import java.io.FileInputStream
import java.security.KeyStore
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

// https://github.com/Hakky54/mutual-tls-ssl/blob/master/client/src/main/java/nl/altindag/client/service/KtorCIOHttpClientService.kt

internal object SslSettings {
  // The password arrives as a String, which stays resident on the heap for the JVM's lifetime. The
  // CharArray overload below zeroes the array it derives, but that scrubbing is best-effort only: it
  // cannot clear the originating String (nor the JCommander/config value it came from). Callers that
  // need true in-memory secrecy must thread the password as a CharArray and avoid holding it as a String.
  fun getKeyStore(
    fileName: String,
    password: String,
  ): KeyStore = getKeyStore(fileName, password.toCharArray())

  internal fun getKeyStore(
    fileName: String,
    password: CharArray,
  ): KeyStore =
    KeyStore.getInstance(KeyStore.getDefaultType())
      .apply {
        try {
          FileInputStream(fileName).use { keyStoreFile ->
            load(keyStoreFile, password)
          }
        } finally {
          password.fill('\u0000')
        }
      }

  fun getTrustManagerFactory(
    fileName: String,
    password: String,
  ): TrustManagerFactory =
    TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
      .apply {
        init(getKeyStore(fileName, password))
      }

  fun getTrustManager(
    fileName: String,
    password: String,
  ): X509TrustManager =
    getTrustManagerFactory(fileName, password).trustManagers
      .firstOrNull { it is X509TrustManager } as? X509TrustManager
      ?: error("No X509TrustManager found in trust store: $fileName")
}

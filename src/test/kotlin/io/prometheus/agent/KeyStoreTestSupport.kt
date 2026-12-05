@file:Suppress("UndocumentedPublicFunction")

package io.prometheus.agent

import java.io.File
import java.io.FileOutputStream
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Creates an empty keystore (default JKS/PKCS12 type) in an auto-deleted temp file and returns its
 * path and password. Shared by the SslSettings and AgentHttpService trust-store tests, and by AgentSettingsTest.
 */
internal fun createTempKeyStore(prefix: String = "keystore-test"): Pair<String, String> {
  val password = "test-password"
  val tmpFile = File.createTempFile(prefix, ".jks")
  tmpFile.deleteOnExit()
  KeyStore.getInstance(KeyStore.getDefaultType()).apply {
    load(null, null)
    FileOutputStream(tmpFile).use { store(it, password.toCharArray()) }
  }
  return tmpFile.absolutePath to password
}

/**
 * Creates a trust store in an auto-deleted temp file holding the certificate at [certPath], and returns its path and
 * password.
 */
internal fun createTempTrustStore(
  certPath: String,
  prefix: String = "truststore-test",
): Pair<String, String> {
  val password = "test-password"
  val tmpFile = File.createTempFile(prefix, ".jks")
  tmpFile.deleteOnExit()
  KeyStore.getInstance(KeyStore.getDefaultType()).apply {
    load(null, null)
    File(certPath).inputStream().use {
      setCertificateEntry("ca", CertificateFactory.getInstance("X.509").generateCertificate(it))
    }
    FileOutputStream(tmpFile).use { store(it, password.toCharArray()) }
  }
  return tmpFile.absolutePath to password
}

/** A TLS context for a server presenting the certificate chain at [certPath] with the PKCS #8 RSA key at [keyPath]. */
internal fun serverSslContext(
  certPath: String,
  keyPath: String,
): SSLContext {
  val chain = File(certPath).inputStream().use { CertificateFactory.getInstance("X.509").generateCertificates(it) }
  val encoded = File(keyPath).readLines().filterNot { it.startsWith("-----") }.joinToString("")
  val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(encoded)))
  val password = "test-password".toCharArray()
  val keyStore =
    KeyStore.getInstance("PKCS12").apply {
      load(null, null)
      setKeyEntry("server", key, password, chain.toTypedArray())
    }
  val keyManagers =
    KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
      init(keyStore, password)
    }.keyManagers
  return SSLContext.getInstance("TLS").apply { init(keyManagers, null, null) }
}

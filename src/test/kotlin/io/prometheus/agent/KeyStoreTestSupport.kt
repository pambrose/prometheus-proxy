@file:Suppress("UndocumentedPublicFunction")

package io.prometheus.agent

import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.cert.CertificateFactory

/**
 * Creates a keystore (default JKS/PKCS12 type) in an auto-deleted temp file, empty or holding the certificate at
 * [certPath], and returns its path and password. Shared by the SslSettings and AgentHttpService trust-store tests, and
 * by AgentSettingsTest.
 */
internal fun createTempKeyStore(
  prefix: String = "keystore-test",
  certPath: String? = null,
): Pair<String, String> {
  val password = "test-password"
  val tmpFile = File.createTempFile(prefix, ".jks")
  tmpFile.deleteOnExit()
  KeyStore.getInstance(KeyStore.getDefaultType()).apply {
    load(null, null)
    certPath?.also { path ->
      File(path).inputStream().use {
        setCertificateEntry("ca", CertificateFactory.getInstance("X.509").generateCertificate(it))
      }
    }
    FileOutputStream(tmpFile).use { store(it, password.toCharArray()) }
  }
  return tmpFile.absolutePath to password
}

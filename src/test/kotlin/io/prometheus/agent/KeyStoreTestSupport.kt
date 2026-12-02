@file:Suppress("UndocumentedPublicFunction")

package io.prometheus.agent

import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore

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

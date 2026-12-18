@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.FileNotFoundException
import javax.net.ssl.X509TrustManager

class SslSettingsTest : StringSpec() {
  init {
    // getTrustManagerFactory and getTrustManager read the store through getKeyStore, so a missing file fails each the
    // same way.
    "getKeyStore should throw FileNotFoundException for a file that doesn't exist" {
      shouldThrow<FileNotFoundException> {
        SslSettings.getKeyStore("/path/that/does/not/exist/keystore.jks", "password")
      }
    }

    // Bug #4: getKeyStore did not zero the password char array after use, leaving
    // the plaintext password in memory until GC. The fix zeros the array in a finally
    // block so it is cleared on both success and failure paths.

    "getKeyStore should zero password char array after successful load" {
      val (path, storePassword) = createTempKeyStore()
      val password = storePassword.toCharArray()

      SslSettings.getKeyStore(path, password)

      password.all { it == '\u0000' }.shouldBeTrue()
    }

    "getKeyStore should zero password char array even when file does not exist" {
      val password = "secret-password".toCharArray()

      shouldThrow<FileNotFoundException> {
        SslSettings.getKeyStore("non-existent.jks", password)
      }

      // The finally block should have zeroed the array despite the exception
      password.all { it == '\u0000' }.shouldBeTrue()
    }

    // ==================== Success Path Tests ====================

    "getTrustManagerFactory should return initialized factory for valid keystore" {
      val (path, password) = createTempKeyStore()
      SslSettings.getTrustManagerFactory(path, password).trustManagers.shouldNotBeEmpty()
    }

    "getTrustManager should return an X509TrustManager for valid keystore" {
      val (path, password) = createTempKeyStore()
      val trustManager = SslSettings.getTrustManager(path, password)
      trustManager.shouldBeInstanceOf<X509TrustManager>()
    }
  }
}

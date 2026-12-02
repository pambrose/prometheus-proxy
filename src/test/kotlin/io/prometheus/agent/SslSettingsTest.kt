@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.FileNotFoundException
import javax.net.ssl.X509TrustManager

class SslSettingsTest : StringSpec() {
  init {
    // ==================== getKeyStore Tests ====================

    "getKeyStore should throw FileNotFoundException for non-existent file" {
      shouldThrow<FileNotFoundException> {
        SslSettings.getKeyStore("non-existent-keystore.jks", "password")
      }
    }

    "getKeyStore should throw for invalid file path" {
      shouldThrow<FileNotFoundException> {
        SslSettings.getKeyStore("/path/that/does/not/exist/keystore.jks", "test")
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

    // ==================== getTrustManagerFactory Tests ====================

    "getTrustManagerFactory should throw for non-existent keystore" {
      shouldThrow<FileNotFoundException> {
        SslSettings.getTrustManagerFactory("non-existent-keystore.jks", "password")
      }
    }

    // ==================== getTrustManager Tests ====================

    "getTrustManager should throw for non-existent keystore" {
      shouldThrow<FileNotFoundException> {
        SslSettings.getTrustManager("non-existent-keystore.jks", "password")
      }
    }

    // ==================== Success Path Tests ====================
    // These exercise the success branches of getTrustManagerFactory and getTrustManager
    // against a real (empty) keystore. The prior tests only covered the
    // FileNotFoundException paths, leaving the success bodies uncovered.

    "getTrustManagerFactory should return initialized factory for valid keystore" {
      val (path, password) = createTempKeyStore()
      val factory = SslSettings.getTrustManagerFactory(path, password)
      factory.shouldNotBeNull()
      factory.trustManagers.isNotEmpty() shouldBe true
    }

    "getTrustManager should return an X509TrustManager for valid keystore" {
      val (path, password) = createTempKeyStore()
      val trustManager = SslSettings.getTrustManager(path, password)
      trustManager.shouldBeInstanceOf<X509TrustManager>()
    }
  }
}

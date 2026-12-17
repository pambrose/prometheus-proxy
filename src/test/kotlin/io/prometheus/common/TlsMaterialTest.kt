@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import ch.qos.logback.classic.Level
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.prometheus.common.TestCerts.CA_CERT
import io.prometheus.common.TestCerts.CLIENT_CERT
import io.prometheus.common.TestCerts.CLIENT_KEY
import io.prometheus.common.TestCerts.SERVER_CERT
import io.prometheus.common.TestCerts.SERVER_KEY
import io.prometheus.common.TestCerts.STAGGERED_CHAIN
import io.prometheus.common.TestCerts.STAGGERED_CHAIN_EARLIEST
import io.prometheus.common.TestCerts.TEST_CERTS_NOT_AFTER
import io.prometheus.common.TestCerts.base64
import io.prometheus.common.TestCerts.read
import io.prometheus.common.Utils.causeChain
import com.typesafe.config.ConfigFactory
import io.grpc.netty.GrpcSslContexts
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.netty.handler.ssl.SslContextBuilder
import io.prometheus.Agent
import java.io.FileNotFoundException
import java.io.InputStream
import java.util.Base64
import javax.net.ssl.SSLException
import kotlin.io.path.createTempFile

// TLS material given as PEM text, the form a platform that passes secrets as environment variables needs, in place of
// the files the Proxy and Agent otherwise read: how a value is read, how a file and a PEM for the same material
// conflict, and the gRPC TLS contexts built from either.
class TlsMaterialTest : StringSpec() {
  init {
    // ==================== pemText ====================

    "a blank value is no PEM" {
      TlsMaterial.pemText("certChainPem", "  \n ") shouldBe ""
    }

    "PEM text is taken as it is, trimmed" {
      TlsMaterial.pemText("certChainPem", "\n$CA_PEM\n  ") shouldBe CA_PEM
    }

    "the base64 of PEM text is decoded" {
      TlsMaterial.pemText("certChainPem", encoded(CA_PEM)) shouldBe CA_PEM
    }

    // `base64` without -w0 (GNU) or a MIME encoder wraps its output in lines.
    "base64 wrapped in lines is decoded" {
      val wrapped = Base64.getMimeEncoder().encodeToString(CA_PEM.toByteArray())
      ('\n' in wrapped).shouldBeTrue()
      TlsMaterial.pemText("certChainPem", wrapped) shouldBe CA_PEM
    }

    // Some platforms' variable fields keep a PEM pasted on one line, with literal \n escapes.
    "PEM text on one line with literal \\n escapes gets its line breaks back" {
      TlsMaterial.pemText("certChainPem", CA_PEM.replace("\n", "\\n")) shouldBe CA_PEM
    }

    // OpenSSL's `pkcs12 -nokeys` output begins with Bag Attributes lines, and `x509 -text`'s with the certificate as
    // text, before the PEM block. Netty finds the blocks past them in a file, but as PEM text, or its base64, such a
    // value was refused (December 16 review, #52).
    "PEM text after other text is taken from its first block" {
      val bagged = "Bag Attributes\n    friendlyName: ca\n    localKeyID: 01 02\nsubject=CN = ca\n$CA_PEM"
      TlsMaterial.pemText("certChainPem", bagged) shouldBe CA_PEM
      TlsMaterial.pemText("certChainPem", encoded(bagged)) shouldBe CA_PEM
      TlsMaterial.pemText("certChainPem", bagged.replace("\n", "\\n")) shouldBe CA_PEM
      TlsMaterial.checkTrustCollection("trustCertCollectionPem", bagged)
    }

    // The value may be a private key, so the message names the setting and never the value.
    "a value that is neither PEM nor base64 of PEM is refused without the value in the message" {
      ["not a certificate at all", encoded("not PEM either"), "%%%"].forEach { value ->
        val e = shouldThrow<IllegalArgumentException> { TlsMaterial.pemText("privateKeyPem", value) }
        e.message shouldBe "privateKeyPem is neither PEM text nor the base64 of PEM text"
        e.message.orEmpty() shouldNotContain value
      }
    }

    // ==================== TlsSource ====================

    "a source names both of its settings" {
      val source = TlsSource("certChain", "", "")
      source.pathSetting shouldBe "certChainFilePath"
      source.pemSetting shouldBe "certChainPem"
      source.settings shouldBe "certChainFilePath or certChainPem"
      source.isGiven.shouldBeFalse()
    }

    "a source is given by a path or by a PEM" {
      TlsSource("certChain", CA_CERT, "").isGiven.shouldBeTrue()
      TlsSource("certChain", "", CA_PEM).isGiven.shouldBeTrue()
    }

    "a file and a PEM for the same material are refused" {
      val e = shouldThrow<IllegalArgumentException> { TlsSource("certChain", CA_CERT, CA_PEM).requireOneSource() }
      e.message shouldBe "Set certChainFilePath or certChainPem, not both"
    }

    "a source's stream reads the PEM, or the file, or is absent" {
      TlsSource("x", "", CA_PEM).withStream { it.readBytes().decodeToString() } shouldBe CA_PEM
      TlsSource("x", CA_CERT, "").withStream { it.readBytes().decodeToString() } shouldBe read(CA_CERT)
      TlsSource("x", "", "").withStream { it.readBytes() }.shouldBeNull()
    }

    // A path is trimmed before it is opened, so a stray space or newline in a setting is harmless.
    "a source's path is trimmed" {
      val source = TlsSource("x", "  $CA_CERT \n", "")
      source.withStream { it.readBytes().decodeToString() } shouldBe read(CA_CERT)
    }

    "a source whose file doesn't exist is refused" {
      val e = shouldThrow<IllegalArgumentException> { TlsSource("x", MISSING_FILE, "").withStream { it.read() } }
      e.message shouldBe "File \"$MISSING_FILE\" does not exist"
    }

    // A file that exists but can't be opened, as one a container's user may not read, threw FileNotFoundException,
    // which isn't a setting the agent or proxy rejects: an embedded host got it in place of a ConfigLoadException, and
    // a standalone one a stack trace in place of "Invalid configuration".
    "a source whose file can't be read is refused, naming its setting" {
      val file = createTempFile("unreadable", ".pem").toFile()
      try {
        file.writeText(read(CA_CERT))
        file.setReadable(false, false)
        // Root reads any file, so the case can't arise for it.
        if (!file.canRead()) {
          val e =
            shouldThrow<IllegalArgumentException> {
              TlsSource("trustCertCollection", file.path, "").withStream { it.read() }
            }
          e.message.orEmpty() shouldStartWith "Unable to read trustCertCollectionFilePath \"${file.path}\": "
          e.cause.shouldBeInstanceOf<FileNotFoundException>()
        }
      } finally {
        file.setReadable(true, false)
        file.delete()
      }
    }

    // ==================== TLS contexts ====================

    "a server context from PEM is server-side, with mutual auth only when a trust collection is given" {
      val certChain = pemSource("certChain", SERVER_CERT)
      val privateKey = pemSource("privateKey", SERVER_KEY)
      val oneWay = TlsMaterial.serverContext(certChain, privateKey, none("trustCertCollection"))
      oneWay.sslContext.shouldNotBeNull().isServer.shouldBeTrue()
      oneWay.mutualAuth.shouldBeFalse()

      val mutual = TlsMaterial.serverContext(certChain, privateKey, pemSource("trustCertCollection", CA_CERT))
      mutual.sslContext.shouldNotBeNull().isServer.shouldBeTrue()
      mutual.mutualAuth.shouldBeTrue()
    }

    "a client context from PEM is client-side, with mutual auth only when a certificate and key are given" {
      val trust = pemSource("trustCertCollection", CA_CERT)
      val oneWay = TlsMaterial.clientContext(none("certChain"), none("privateKey"), trust)
      oneWay.sslContext.shouldNotBeNull().isClient.shouldBeTrue()
      oneWay.mutualAuth.shouldBeFalse()

      val mutual =
        TlsMaterial.clientContext(pemSource("certChain", CLIENT_CERT), pemSource("privateKey", CLIENT_KEY), trust)
      mutual.sslContext.shouldNotBeNull().isClient.shouldBeTrue()
      mutual.mutualAuth.shouldBeTrue()
    }

    // A PEM for one piece and a file for another is allowed: each piece is read the way it is given.
    "a context mixes PEM and file material" {
      val context =
        TlsMaterial.serverContext(
          pemSource("certChain", SERVER_CERT),
          TlsSource("privateKey", SERVER_KEY, ""),
          TlsSource("trustCertCollection", CA_CERT, ""),
        )
      context.sslContext.shouldNotBeNull().isServer.shouldBeTrue()
      context.mutualAuth.shouldBeTrue()
    }

    // Material given only as files is read the same way, so the files the TLS specs and existing configs name still
    // work.
    "a context from files alone is built from the files" {
      val server =
        TlsMaterial.serverContext(
          TlsSource("certChain", SERVER_CERT, ""),
          TlsSource("privateKey", SERVER_KEY, ""),
          TlsSource("trustCertCollection", CA_CERT, ""),
        )
      server.sslContext.shouldNotBeNull().isServer.shouldBeTrue()
      server.mutualAuth.shouldBeTrue()

      val client =
        TlsMaterial.clientContext(none("certChain"), none("privateKey"), TlsSource("trustCertCollection", CA_CERT, ""))
      client.sslContext.shouldNotBeNull().isClient.shouldBeTrue()
      client.mutualAuth.shouldBeFalse()
    }

    "a server context needs both a certificate chain and a private key" {
      val noKey =
        shouldThrow<IllegalArgumentException> {
          TlsMaterial.serverContext(
            pemSource("certChain", SERVER_CERT),
            none("privateKey"),
            none("trustCertCollection"),
          )
        }
      noKey.message shouldBe "Server privateKeyFilePath or privateKeyPem is required for TLS"
    }

    // PEM armor around content that isn't a certificate fails as a malformed file does, without the content.
    "PEM armor around something that isn't a certificate is refused without the content in the message" {
      val bogus = "-----BEGIN CERTIFICATE-----\nbm90IGEgY2VydGlmaWNhdGU=\n-----END CERTIFICATE-----"
      val e =
        shouldThrow<IllegalArgumentException> {
          TlsMaterial.clientContext(none("certChain"), none("privateKey"), TlsSource("trustCertCollection", "", bogus))
        }
      e.message.orEmpty() shouldNotContain "bm90IGEgY2VydGlmaWNhdGU="
    }

    // A context's build throws an SSLException for material it parsed but can't use, which isn't a setting the agent or
    // proxy rejects, as an unreadable file isn't (above). Neither Netty provider checks at the build that a certificate
    // and key match, so a stand-in builder throws it here.
    "a context the TLS builder can't build is refused, naming the settings its material came from" {
      mockkStatic(GrpcSslContexts::class)
      try {
        val builder = mockk<SslContextBuilder>(relaxed = true)
        every { builder.build() } throws SSLException("failed to set certificate and key")
        every { GrpcSslContexts.forServer(any<InputStream>(), any<InputStream>()) } returns builder
        every { GrpcSslContexts.forClient() } returns builder

        val server =
          shouldThrow<IllegalArgumentException> {
            TlsMaterial.serverContext(
              pemSource("certChain", SERVER_CERT),
              TlsSource("privateKey", SERVER_KEY, ""),
              none("trustCertCollection"),
            )
          }
        server.message shouldBe
          "Unable to build the TLS context from certChainPem, privateKeyFilePath: failed to set certificate and key"
        server.cause.shouldBeInstanceOf<SSLException>()

        val client =
          shouldThrow<IllegalArgumentException> {
            TlsMaterial.clientContext(none("certChain"), none("privateKey"), none("trustCertCollection"))
          }
        client.message shouldBe
          "Unable to build the TLS context from the JVM default trust store: failed to set certificate and key"
      } finally {
        unmockkStatic(GrpcSslContexts::class)
      }
    }

    // ==================== Certificate expiry ====================

    "a file source's earliest expiry is its certificate's NotAfter" {
      TlsMaterial.earliestExpiry(TlsSource("certChain", SERVER_CERT, "")) shouldBe TEST_CERTS_NOT_AFTER
    }

    "a PEM source's earliest expiry is its certificate's NotAfter" {
      TlsMaterial.earliestExpiry(pemSource("trustCertCollection", CA_CERT)) shouldBe TEST_CERTS_NOT_AFTER
    }

    // The chain lists the leaf, then the intermediate, then the root, so the first or the last certificate's NotAfter
    // isn't the intermediate's.
    "a chain whose intermediate expires first gives the intermediate's NotAfter, as a file or as PEM" {
      TlsMaterial.earliestExpiry(TlsSource("certChain", STAGGERED_CHAIN, "")) shouldBe STAGGERED_CHAIN_EARLIEST
      TlsMaterial.earliestExpiry(pemSource("certChain", STAGGERED_CHAIN)) shouldBe STAGGERED_CHAIN_EARLIEST
    }

    // Netty reads a certificate chain that holds its private key too, in either order, as some tools write one, while
    // the JDK's certificate parser fails on the key, so only the certificates are read for their expiry.
    "a source that holds its private key beside its certificates gives their earliest expiry, as a file or as PEM" {
      val cert = read(SERVER_CERT).trim()
      val key = read(SERVER_KEY).trim()
      ["$key\n$cert\n", "$cert\n$key\n"].forEach { pem ->
        val file = createTempFile("cert-and-key", ".pem").toFile()
        try {
          file.writeText(pem)
          val events =
            captureLogs("io.prometheus", Level.WARN) {
              TlsMaterial.earliestExpiry(TlsSource("certChain", "", pem)) shouldBe TEST_CERTS_NOT_AFTER
              TlsMaterial.earliestExpiry(TlsSource("certChain", file.path, "")) shouldBe TEST_CERTS_NOT_AFTER
            }
          events.map { it.formattedMessage } shouldBe []
        } finally {
          file.delete()
        }
      }
    }

    "a source not given has no expiry, and nothing is logged" {
      val events =
        captureLogs("io.prometheus", Level.INFO) { TlsMaterial.earliestExpiry(none("certChain")).shouldBeNull() }
      events shouldBe []
    }

    // The TLS context has read the file by then, and logged it; a second line for the same file would read as two.
    "reading a source for its expiry doesn't log reading it" {
      val events =
        captureLogs("io.prometheus", Level.INFO) {
          TlsMaterial.earliestExpiry(TlsSource("certChain", SERVER_CERT, "")).shouldNotBeNull()
        }
      events.map { it.formattedMessage } shouldBe []
    }

    // A value that may be secret is never logged, only the setting it came from.
    "a source whose certificates can't be read has no expiry, logged by its setting without its value" {
      val bogus = "-----BEGIN CERTIFICATE-----\nbm90IGEgY2VydGlmaWNhdGU=\n-----END CERTIFICATE-----"
      val keyBody = read(SERVER_KEY).lines()[1]
      [bogus, read(SERVER_KEY)].forEach { pem ->
        val events =
          captureLogs("io.prometheus", Level.WARN) {
            TlsMaterial.earliestExpiry(TlsSource("certChain", "", pem)).shouldBeNull()
          }
        val warning = events.single { it.level == Level.WARN }.formattedMessage
        warning shouldContain "certChainPem"
        warning shouldNotContain "bm90IGEgY2VydGlmaWNhdGU="
        warning shouldNotContain keyBody
      }
    }

    // The TLS context reads the file first, and fails without it, so this is a file gone since.
    "a source whose file is gone has no expiry, logged by its setting" {
      val events =
        captureLogs("io.prometheus", Level.WARN) {
          TlsMaterial.earliestExpiry(TlsSource("trustCertCollection", MISSING_FILE, "")).shouldBeNull()
        }
      events.single { it.level == Level.WARN }.formattedMessage shouldContain "trustCertCollectionFilePath"
    }

    "the expiries name each collection given by its material, in Unix seconds" {
      val notAfter = TEST_CERTS_NOT_AFTER.epochSeconds.toDouble()
      val server = TlsSource("certChain", SERVER_CERT, "")
      val trust = TlsSource("trustCertCollection", CA_CERT, "")

      TlsMaterial.expiries(certChain = server, trust = trust) shouldBe mapOf("cert" to notAfter, "trust" to notAfter)
      TlsMaterial.expiries(certChain = server, trust = none("trustCertCollection")) shouldBe mapOf("cert" to notAfter)
      TlsMaterial.expiries(certChain = none("certChain"), trust = trust) shouldBe mapOf("trust" to notAfter)
      TlsMaterial.expiries(certChain = none("certChain"), trust = none("trustCertCollection")) shouldBe emptyMap()
    }

    "a collection whose certificates can't be read has no expiry" {
      val unreadable = TlsSource("trustCertCollection", "", read(SERVER_KEY))
      TlsMaterial.expiries(certChain = TlsSource("certChain", STAGGERED_CHAIN, ""), trust = unreadable) shouldBe
        mapOf("cert" to STAGGERED_CHAIN_EARLIEST.epochSeconds.toDouble())
    }

    // ==================== Options ====================

    // -D, the config, and the env vars all reach the same resolution; -D is the one a test can set.
    "the proxy takes its certificate and key as base64 PEM, and turns TLS on" {
      val options =
        proxyOptions(
          [
            "-Dproxy.tls.certChainPem=${base64(SERVER_CERT)}",
            "-Dproxy.tls.privateKeyPem=${base64(SERVER_KEY)}",
          ],
        )
      options.isTlsEnabled.shouldBeTrue()
      options.hasTrustCertCollection.shouldBeFalse()
      options.certChainPem shouldBe read(SERVER_CERT).trim()
      options.certChainFilePath shouldBe ""
    }

    "the agent takes its trust collection as PEM, which turns TLS on without a certificate of its own" {
      val trustArg = "-Dagent.tls.trustCertCollectionPem=${base64(CA_CERT)}"
      val options = agentOptions(["--name", "a", "--proxy", "host", trustArg], false)
      options.isTlsEnabled.shouldBeFalse()
      options.hasTrustCertCollection.shouldBeTrue()
      options.trustCertCollectionSource.withStream { it.readBytes().decodeToString() } shouldBe read(CA_CERT).trim()
    }

    // A private key in the log would be a leak; only whether each PEM is set is logged.
    "a PEM setting is logged as set, never by its value" {
      val keyBase64 = base64(SERVER_KEY)
      val keyBody = read(SERVER_KEY).lines()[1]
      val events =
        captureLogs("io.prometheus", Level.INFO) {
          val certArg = "-Dproxy.tls.certChainPem=${base64(SERVER_CERT)}"
          proxyOptions([certArg, "-Dproxy.tls.privateKeyPem=$keyBase64"])
        }
      val lines = events.map { it.formattedMessage }
      lines.any { it == "privateKeyPem: (set)" }.shouldBeTrue()
      lines.any { it == "trustCertCollectionPem: (none)" }.shouldBeTrue()
      lines.forEach {
        it shouldNotContain keyBase64
        it shouldNotContain keyBody
      }
    }

    "a file and a PEM for the same material are refused by the proxy's options" {
      val e =
        shouldThrow<IllegalArgumentException> {
          proxyOptions(
            [
              "--cert",
              SERVER_CERT,
              "--key",
              SERVER_KEY,
              "-Dproxy.tls.certChainPem=${base64(SERVER_CERT)}",
            ],
          )
        }
      e.message shouldBe "Set certChainFilePath or certChainPem, not both"
    }

    "a PEM certificate without a key is incomplete TLS" {
      val certArg = "-Dproxy.tls.certChainPem=${base64(SERVER_CERT)}"
      val e = shouldThrow<IllegalArgumentException> { proxyOptions([certArg]) }
      e.message shouldContain "private key file is missing"
      e.message shouldContain "privateKeyPem"
    }

    // Embedded, a PEM the agent can't read is a ConfigLoadException for the host to catch, without the value.
    "an embedded agent with an unreadable PEM throws ConfigLoadException without the value" {
      val e =
        shouldThrow<ConfigLoadException> {
          agentOptions(["--name", "a", "--proxy", "host", "-Dagent.tls.trustCertCollectionPem=$GARBAGE"], false)
        }
      e.message shouldContain "trustCertCollectionPem is neither PEM text nor the base64 of PEM text"
      e.causeChain().forEach { it.message.orEmpty() shouldNotContain GARBAGE }
    }

    // The agent builds its TLS context as it's built, so an embedded host catches a file it can't read as it catches
    // any setting the agent rejects, where it got the FileNotFoundException.
    "an embedded agent with a trust collection file it can't read throws ConfigLoadException" {
      val file = createTempFile("unreadable", ".pem").toFile()
      try {
        file.writeText(read(CA_CERT))
        file.setReadable(false, false)
        // Root reads any file, so the case can't arise for it.
        if (!file.canRead()) {
          val config =
            ConfigFactory.parseString(
              """
              agent {
                proxy.hostname = "localhost"
                tls.trustCertCollectionFilePath = "${file.path}"
              }
              """,
            )
          val e = shouldThrow<ConfigLoadException> { Agent.startAsyncAgent(config, logBanner = false) }
          e.message.orEmpty() shouldContain "Unable to read trustCertCollectionFilePath \"${file.path}\""
          e.cause.shouldBeInstanceOf<IllegalArgumentException>()
        }
      } finally {
        file.setReadable(true, false)
        file.delete()
      }
    }

    "an embedded agent with a file and a PEM for the same material throws ConfigLoadException" {
      val e =
        shouldThrow<ConfigLoadException> {
          val trustArg = "-Dagent.tls.trustCertCollectionPem=${base64(CA_CERT)}"
          agentOptions(["--name", "a", "--proxy", "host", "--trust", CA_CERT, trustArg], false)
        }
      e.message shouldContain "Set trustCertCollectionFilePath or trustCertCollectionPem, not both"
      e.cause.shouldBeInstanceOf<IllegalArgumentException>()
    }
  }

  companion object {
    private const val MISSING_FILE = "/no/such/dir/missing.pem"
    private const val GARBAGE = "definitely-not-a-certificate"

    private val CA_PEM = read(CA_CERT).trim()

    private fun encoded(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())

    // The material in [file], given as PEM text.
    private fun pemSource(
      name: String,
      file: String,
    ) = TlsSource(name, "", TlsMaterial.pemText("${name}Pem", read(file)))

    private fun none(name: String) = TlsSource(name, "", "")
  }
}

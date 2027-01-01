@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.mockk.every
import io.mockk.mockk
import io.prometheus.Agent
import io.prometheus.agent.CertificateName.Kind
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.ScrapeResults
import io.prometheus.common.agentOptions
import io.prometheus.common.captureLogs
import io.prometheus.common.withConnectProxy
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.ServerSocket
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlin.io.path.Path
import kotlin.io.path.createTempDirectory
import kotlin.time.Duration.Companion.seconds

/**
 * Which certificates the agent takes an HTTPS target's for: those its trust store trusts that name the host in the
 * target's URL. Scraped through the HTTP service, from targets whose certificates the JDK's `keytool` makes, and read
 * from mock certificates for the forms a name comes in.
 */
class TargetCertificatesTest : StringSpec() {
  private val hasIpv6 = runCatching { ServerSocket(0, 1, InetAddress.getByName("::1")).close() }.isSuccess

  private val directory by lazy { createTempDirectory("target-certificates").toFile().apply { deleteOnExit() } }
  private val keyStores = mutableMapOf<String?, File>()

  // A keystore holding a key and a self-signed certificate for it, whose common name is NAME, and whose subjectAltName
  // is [names] in keytool's words, or left out. As a trust store, it trusts that certificate.
  private fun keyStoreFor(names: String?): File =
    keyStores.getOrPut(names) {
      val file = File(directory, "${keyStores.size}.p12").apply { deleteOnExit() }
      val keytool = Path(System.getProperty("java.home"), "bin", "keytool").toString()
      val command: List<String> =
        [
          keytool, "-genkeypair", "-alias", "target", "-keyalg", "RSA", "-dname", "CN=$NAME", "-validity", "30",
          "-keystore", file.path, "-storetype", "PKCS12", "-storepass", PASSWORD,
        ]
      val process =
        ProcessBuilder(command + names?.let { listOf("-ext", "SAN=$it") }.orEmpty())
          .redirectErrorStream(true)
          .start()
      val output = process.inputStream.bufferedReader().readText()
      check(process.waitFor(1, TimeUnit.MINUTES) && process.exitValue() == 0) { "keytool failed: $output" }
      file
    }

  // Scrapes an HTTPS target at [address], whose certificate names [names], for the length of [block], which is given
  // the target's port and the agent's scrape of a URL, in which every name has the target's address. The agent trusts
  // the certificate by its trust store, or with [trustAll].
  private suspend fun <T> scraping(
    names: String?,
    trustAll: Boolean = false,
    address: String = LOOPBACK_HOST,
    block: suspend (port: Int, scrape: suspend (url: String) -> ScrapeResults) -> T,
  ): T {
    val keyStoreFile = keyStoreFor(names)
    val keyStore = KeyStore.getInstance(keyStoreFile, PASSWORD.toCharArray())
    val keys =
      KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
        init(keyStore, PASSWORD.toCharArray())
      }
    val server = HttpsServer.create(InetSocketAddress(address, 0), 0)
    server.httpsConfigurator =
      HttpsConfigurator(SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) })
    server.createContext("/metrics") { exchange ->
      val body = "up 1\n".encodeToByteArray()
      exchange.sendResponseHeaders(HttpStatusCode.OK.value, body.size.toLong())
      exchange.responseBody.use { it.write(body) }
    }
    server.start()
    val args: List<String> =
      if (trustAll)
        ["--trust_all_x509"]
      else
        ["--https_truststore", keyStoreFile.path, "--https_truststore_password", PASSWORD]
    val agent = mockk<Agent>(relaxed = true) { every { options } returns agentOptions(args, false) }
    val service = AgentHttpService(agent) { { listOf(address) } }
    return try {
      block(server.address.port) { url -> service.fetchForDashboard(url, filter = null, timeout = 10.seconds) }
    } finally {
      service.close()
      server.stop(0)
    }
  }

  private fun ScrapeResults.shouldBeRefused(vararg reasons: String) {
    srStatusCode shouldBe HttpStatusCode.ServiceUnavailable.value
    reasons.forEach { srFailureReason shouldContain it }
  }

  // A certificate whose subjectAltName has [names], each its kind, by X.509's number for it, and its value
  private fun certificate(vararg names: Pair<Int, String>): X509Certificate =
    mockk {
      every { subjectAlternativeNames } returns names.map { (kind, name) -> [kind, name] }.ifEmpty { null }
    }

  // What the agent says of [certificate], which its trust store trusts, at [url]
  private fun refusalOf(
    certificate: X509Certificate,
    url: String,
  ): String = shouldThrow<CertificateException> { checked(certificate, url) }.message.orEmpty()

  private fun checked(
    certificate: X509Certificate,
    url: String,
  ) = TargetTrustManager(mockk(relaxed = true), CertificateName.of(Url(url))).checkServerTrusted([certificate], "RSA")

  init {
    "a target's certificate that names the URL's host name should be taken at that name, not at an address" {
      scraping("DNS:$NAME") { port, scrape ->
        scrape("https://$NAME:$port/metrics").srStatusCode shouldBe HttpStatusCode.OK.value
        scrape("https://other.example.test:$port/metrics").shouldBeRefused("other.example.test", NAME)
        scrape("https://$LOOPBACK_HOST:$port/metrics")
          .shouldBeRefused("must name the URL's address in its subjectAltName", "It names only DNS:$NAME")
      }
    }

    // 127.0.0.1's reverse DNS name, localhost, isn't one this certificate has
    "a target's certificate that names the URL's address should be taken at it, whatever its reverse DNS name" {
      scraping("DNS:$NAME,IP:$LOOPBACK_HOST") { port, scrape ->
        scrape("https://$LOOPBACK_HOST:$port/metrics").srStatusCode shouldBe HttpStatusCode.OK.value
      }
    }

    "a target's certificate that names only addresses should be refused at a host name" {
      scraping("IP:$LOOPBACK_HOST") { port, scrape ->
        // The client that took it at its address isn't the one that checks it at a name
        scrape("https://$LOOPBACK_HOST:$port/metrics").srStatusCode shouldBe HttpStatusCode.OK.value
        scrape("https://$NAME:$port/metrics")
          .shouldBeRefused("must name the URL's host name in its subjectAltName", "It names only IP:$LOOPBACK_HOST")
        scrape("https://$LOOPBACK_HOST:$port/metrics").srStatusCode shouldBe HttpStatusCode.OK.value
      }
    }

    "a target's certificate with only a common name should be refused, but for an agent that trusts all" {
      val urls: List<String> = [NAME, LOOPBACK_HOST]
      scraping(names = null) { port, scrape ->
        urls.forEach { scrape("https://$it:$port/metrics").shouldBeRefused("It names no host name or address") }
      }
      scraping(names = null, trustAll = true) { port, scrape ->
        urls.forEach { scrape("https://$it:$port/metrics").srStatusCode shouldBe HttpStatusCode.OK.value }
      }
    }

    "a target's certificate should be refused at an IPv6 address it doesn't name".config(enabled = hasIpv6) {
      scraping("IP:fd00::9", address = "::1") { port, scrape ->
        scrape("https://[::1]:$port/metrics").shouldBeRefused("as IP:::1", "It names only IP:fd00:0:0:0:0:0:0:9")
      }
      scraping("IP:::1", address = "::1") { port, scrape ->
        scrape("https://[::1]:$port/metrics").srStatusCode shouldBe HttpStatusCode.OK.value
      }
    }

    "a refused certificate's failure reason and log line should have no login from the URL" {
      scraping(names = null) { port, scrape ->
        val logged =
          captureLogs<ScrapeResults> {
            scrape("https://ops:s3cret@$NAME:$port/metrics").srFailureReason.shouldHaveNoLogin()
          }.map { it.formattedMessage }

        logged.single { "its subjectAltName" in it }.shouldHaveNoLogin()
      }
    }

    "a certificate should name a host name or an address as the URL has one" {
      val name = "https://$NAME/metrics"
      val ipv4 = "https://192.0.2.7/metrics"
      val ipv6 = "https://[2001:db8::7]/metrics"
      val dns = DNS_NAME to "any.example.test"
      val otherIpv6 = IP_ADDRESS to "2001:db8:0:0:0:0:0:8"
      val sameIpv6 = IP_ADDRESS to "2001:db8:0:0:0:0:0:7"

      // The first spec checks that a name has to be the URL's
      [
        name to [dns],
        name to [IP_ADDRESS to "192.0.2.7", dns],
        ipv4 to [IP_ADDRESS to "192.0.2.7"],
        ipv4 to [dns, IP_ADDRESS to "192.0.2.7"],
        ipv6 to [sameIpv6],
        ipv6 to [dns, otherIpv6, sameIpv6],
        "https://[2001:0DB8:0::7]/metrics" to [sameIpv6],
        "https://[fe80::1%25eth0]/metrics" to [IP_ADDRESS to "fe80:0:0:0:0:0:0:1"],
      ].forEach { (url, names) ->
        withClue("$names at $url") { shouldNotThrowAny { checked(certificate(*names.toTypedArray()), url) } }
      }
      [
        name to [],
        name to [IP_ADDRESS to "192.0.2.7"],
        name to [EMAIL to "ops@example.test"],
        ipv4 to [],
        ipv4 to [dns],
        ipv4 to [DNS_NAME to "192.0.2.7"],
        ipv6 to [],
        ipv6 to [dns],
        ipv6 to [otherIpv6],
        ipv6 to [IP_ADDRESS to "192.0.2.7"],
        ipv6 to [DNS_NAME to "2001:db8:0:0:0:0:0:7"],
      ].forEach { (url, names) ->
        withClue("$names at $url") { refusalOf(certificate(*names.toTypedArray()), url) shouldContain "subjectAltName" }
      }
    }

    "the message for a refused certificate should give what the URL needs, what to do, and what the certificate names" {
      refusalOf(certificate(IP_ADDRESS to "192.0.2.7"), "https://$NAME/metrics") shouldBe
        "The target's certificate must name the URL's host name in its subjectAltName, as DNS:<host name>: give the " +
        "target one that does, or put a name the certificate has in the URL. It names only IP:192.0.2.7"
      refusalOf(certificate(), "https://192.0.2.7/metrics") shouldBe
        "The target's certificate must name the URL's address in its subjectAltName, as IP:<address>: give the " +
        "target one that does, or put a name the certificate has in the URL. It names no host name or address there, " +
        "and a common name doesn't count"
      // One that names the address can still be refused there, for its host names
      refusalOf(certificate(DNS_NAME to NAME), "https://[2001:db8::7]/metrics") shouldBe
        "The target's certificate must name the URL's address in its subjectAltName, as IP:2001:db8::7: put a host " +
        "name in the URL instead, one the certificate has. It names only DNS:$NAME"

      val many = Array(7) { DNS_NAME to "node$it.example.test" }
      refusalOf(certificate(*many), "https://192.0.2.7/metrics") shouldEndWith
        "DNS:node4.example.test, and 2 more"
    }

    "a certificate the trust store refuses should be refused for that, whatever it names" {
      val untrusting = mockk<X509TrustManager> {
        every { checkServerTrusted(any(), any()) } throws CertificateException("untrusted")
      }
      shouldThrow<CertificateException> {
        TargetTrustManager(untrusting, CertificateName.HOST_NAME)
          .checkServerTrusted([certificate(DNS_NAME to NAME)], "RSA")
      }.message shouldBe "untrusted"
    }

    "with no trust store given, a certificate should be checked by the JVM's" {
      val manager = TargetTrustManager(trustStore = null, CertificateName.HOST_NAME)
      manager.acceptedIssuers.toList().shouldNotBeEmpty()

      val keyStore = KeyStore.getInstance(keyStoreFor("DNS:$NAME"), PASSWORD.toCharArray())
      val selfSigned = keyStore.getCertificate("target") as X509Certificate
      shouldThrow<CertificateException> { manager.checkServerTrusted([selfSigned], "RSA") }
        .message shouldContain "unable to find valid certification path"
    }

    // The JVM's settings say nothing of an HTTP proxy in the first set, and name one for every host in the second,
    // where an address, or a short form of one, is checked for itself alone
    "what a target's certificate has to name should come from its URL, and from the JVM's HTTP proxy settings" {
      val cases: List<Triple<String, CertificateName, CertificateName>> =
        [
          Triple("https://$NAME/metrics", HOST_NAME, HOST_NAME),
          Triple("https://ops:s3cret@$NAME:9100/metrics", HOST_NAME, HOST_NAME),
          Triple("https://192.0.2.7:9100/metrics", ANY_IPV4, CertificateName(Kind.IPV4, "192.0.2.7")),
          Triple("https://192.0.519/metrics", HOST_NAME, CertificateName(Kind.HOST_NAME, "192.0.519")),
          IPV6.let { Triple("https://[2001:db8::7]:9100/metrics", it, it) },
          // No certificate, so all of them can share the client of the host names
          Triple("http://192.0.2.7:9100/metrics", HOST_NAME, HOST_NAME),
          Triple("http://[2001:db8::7]:9100/metrics", HOST_NAME, HOST_NAME),
        ]
      withProxySelector(ProxySelector.of(null)) {
        cases.forEach { (url, direct) -> withClue(url) { CertificateName.of(Url(url)) shouldBe direct } }
      }
      withProxySelector(ProxySelector.of(InetSocketAddress.createUnresolved("corp", 3128))) {
        cases.forEach { (url, _, proxied) -> withClue(url) { CertificateName.of(Url(url)) shouldBe proxied } }
      }
      // One that can't say counts as naming one
      withProxySelector(mockk { every { select(any()) } throws IllegalStateException("no PAC file") }) {
        CertificateName.of(Url("https://192.0.2.7/metrics")) shouldBe CertificateName(Kind.IPV4, "192.0.2.7")
      }
    }

    // The HTTP proxy tunnels to the target, and 127.0.0.1's reverse DNS name, localhost, isn't one any of these has
    "a target's certificate should have to name the URL's address behind an HTTP proxy of the JVM's too" {
      withConnectProxy { httpProxy, address ->
        val (host, proxyPort) = address.split(':')
        withProxySelector(ProxySelector.of(InetSocketAddress(host, proxyPort.toInt()))) {
          scraping("IP:10.9.9.9") { port, scrape ->
            scrape("https://ops:s3cret@$LOOPBACK_HOST:$port/metrics")
              .shouldBeRefused("as IP:$LOOPBACK_HOST", "It names only IP:10.9.9.9")
            httpProxy.tunnels.last() shouldBe "$LOOPBACK_HOST:$port"
          }
          scraping("DNS:$NAME,IP:$LOOPBACK_HOST") { port, scrape ->
            scrape("https://$LOOPBACK_HOST:$port/metrics").srStatusCode shouldBe HttpStatusCode.OK.value
            // A short form of the address, which a certificate has to have as a host name
            scrape("https://127.1:$port/metrics").shouldBeRefused("127.1", NAME)
            httpProxy.tunnels.last() shouldBe "127.1:$port"
          }
        }
      }
    }
  }

  // The JVM's ProxySelector is the HTTP client's too, and the specs run one at a time
  private inline fun withProxySelector(
    selector: ProxySelector,
    block: () -> Unit,
  ) {
    val before = ProxySelector.getDefault()
    ProxySelector.setDefault(selector)
    try {
      block()
    } finally {
      ProxySelector.setDefault(before)
    }
  }

  private fun String.shouldHaveNoLogin() {
    this shouldNotContain "s3cret"
    this shouldNotContain "ops"
  }

  companion object {
    private const val NAME = "node.example.test"
    private const val PASSWORD = "test-password"

    private val HOST_NAME = CertificateName.HOST_NAME
    private val ANY_IPV4 = CertificateName(Kind.IPV4)
    private val IPV6 = CertificateName(Kind.IPV6, "2001:db8::7")

    private const val EMAIL = 1
    private const val DNS_NAME = 2
    private const val IP_ADDRESS = 7
  }
}

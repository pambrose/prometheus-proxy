package io.prometheus.common

import com.pambrose.common.util.simpleClassName
import com.pambrose.common.utils.TlsContext
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.grpc.netty.GrpcSslContexts
import io.netty.handler.ssl.ClientAuth
import io.netty.handler.ssl.SslContext
import io.netty.handler.ssl.SslContextBuilder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.security.PublicKey
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLException
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

/**
 * One piece of TLS material, a certificate chain, a private key, or a trust collection, given either as a file
 * ([path]) or as the PEM text itself ([pem]), never both. [name] is the settings' stem: `certChain` names the
 * `certChainFilePath` and `certChainPem` settings.
 */
internal class TlsSource(
  val name: String,
  path: String,
  val pem: String,
) {
  // Trimmed before the file is opened
  val path: String = path.trim()

  val pathSetting: String get() = "${name}FilePath"
  val pemSetting: String get() = "${name}Pem"

  /** Both settings, for a message about the material however it is given. */
  val settings: String get() = "$pathSetting or $pemSetting"

  /** The setting the material is given by: its PEM's when that's set, else its file's. */
  val givenSetting: String get() = if (pem.isNotEmpty()) pemSetting else pathSetting

  /** [givenSetting], with the path when it's a file's, for a message about what the material holds. */
  val givenFrom: String get() = if (pem.isNotEmpty()) pemSetting else "$pathSetting \"$path\""

  val isGiven: Boolean get() = path.isNotEmpty() || pem.isNotEmpty()

  /** Requires the material to come one way: a file and a PEM together would leave unclear which one is used. */
  fun requireOneSource() {
    require(path.isEmpty() || pem.isEmpty()) { "Set $pathSetting or $pemSetting, not both" }
  }

  // The material's bytes, from the PEM when given, else from the file, which has to exist and be readable; null when
  // neither is. A file that can't be opened, as one the process's user may not read, threw FileNotFoundException,
  // which isn't a setting the agent or proxy rejects, as an IllegalArgumentException is (see TlsMaterial.built).
  // With [logged] false it reads without the INFO line, for a second read of material the TLS context's read logged.
  fun <T> withStream(
    logged: Boolean = true,
    block: (InputStream) -> T,
  ): T? =
    when {
      pem.isNotEmpty() -> {
        if (logged)
          logger.info { "Reading $pemSetting" }
        ByteArrayInputStream(pem.toByteArray()).use(block)
      }

      path.isNotEmpty() -> {
        val file = File(path)
        require(file.exists() && file.isFile) { "File \"$path\" does not exist" }
        if (logged)
          logger.info { "Reading $pathSetting: \"$path\"" }
        val stream =
          try {
            file.inputStream()
          } catch (e: FileNotFoundException) {
            val why = e.message ?: e.simpleClassName
            throw IllegalArgumentException("Unable to read $pathSetting \"$path\": $why", e)
          }
        stream.use(block)
      }

      else -> {
        null
      }
    }

  private companion object {
    private val logger = logger {}
  }
}

// The content of a PEM block of [kind], a regex, and its END line, as Netty's PemReader finds them after its BEGIN line
internal fun pemContent(kind: String) = """[^\w+/=]*([\w+/=][\w+/=\r\n]*).*?-END\s[^-\r\n]*$kind[^-\r\n]*-"""

/**
 * Turns the TLS settings of a Proxy or Agent into the gRPC [TlsContext] it uses, reading each piece from its file or
 * its PEM text alike (a platform that passes secrets as environment variables needs the PEM in place of files), with
 * [GrpcSslContexts].
 */
internal object TlsMaterial {
  private const val PEM_BEGIN = "-----BEGIN "

  // A PEM certificate block, which earliestExpiry reads apart from any other block beside it, such as a private key.
  private val CERTIFICATE_BLOCK =
    Regex("-----BEGIN CERTIFICATE-----.*?-----END CERTIFICATE-----", RegexOption.DOT_MATCHES_ALL)

  // The content of each certificate Netty's PemReader finds, whatever else is around its kind and its content, and of
  // those it skips for their kind, such as a TRUSTED CERTIFICATE
  private val CERTIFICATE_CONTENT =
    Regex(
      """-BEGIN\s[^-\r\n]*CERTIFICATE[^-\r\n]*-+\s+""" + pemContent("CERTIFICATE"),
      RegexOption.DOT_MATCHES_ALL,
    )

  /**
   * [value], the setting named [setting], as PEM text: the value itself when it holds a PEM block, or the base64 of it
   * decoded, either from its first `-----BEGIN` line on. A blank value is empty. A PEM written on one line with literal
   * `\n` escapes, as some platforms' variable fields keep it, gets its line breaks back. Anything else is refused,
   * without the value in the message, since it may be a private key.
   *
   * Text before the first block is dropped, as Netty's reader skips it in a file: OpenSSL's `pkcs12` output begins
   * with `Bag Attributes` lines, and `x509 -text`'s with the certificate as text. A value had to begin with its block,
   * so material that worked as a file was refused as PEM text (December 16 review, #52).
   */
  fun pemText(
    setting: String,
    value: String,
  ): String {
    val trimmed = value.trim()
    return when {
      trimmed.isEmpty() -> {
        ""
      }

      PEM_BEGIN in trimmed -> {
        val pem = trimmed.substring(trimmed.indexOf(PEM_BEGIN))
        if ('\n' in pem) pem else pem.replace("\\n", "\n")
      }

      else -> {
        val decoded = runCatching { Base64.getMimeDecoder().decode(trimmed).decodeToString() }.getOrDefault("")
        require(PEM_BEGIN in decoded) { "$setting is neither PEM text nor the base64 of PEM text" }
        decoded.substring(decoded.indexOf(PEM_BEGIN)).trim()
      }
    }
  }

  /**
   * Reads [value], the setting named [setting], as the certificates a trust collection holds, as [clientContext] reads
   * them, and throws [IllegalArgumentException], without the value in its message, when it can't.
   */
  fun checkTrustCollection(
    setting: String,
    value: String,
  ) {
    ByteArrayInputStream(pemText(setting, value).toByteArray()).use {
      val _ = GrpcSslContexts.forClient().trustManager(it)
    }
  }

  /**
   * The client side's context: [trust] pins the servers to trust, or the JVM's trust store is used without one, and
   * [certChain] with [privateKey] enables mutual auth.
   */
  fun clientContext(
    certChain: TlsSource,
    privateKey: TlsSource,
    trust: TlsSource,
  ): TlsContext {
    val builder = GrpcSslContexts.forClient()
    trust.withStream { builder.trustManager(it) }
      ?: logger.info { "No ${trust.settings} given; using the JVM default trust store" }
    val mutualAuth = certChain.isGiven
    if (mutualAuth)
      certChain.withStream { certIn ->
        privateKey.withStream { keyIn -> withKey(privateKey, keyPem(keyIn)) { builder.keyManager(certIn, it) } }
      }
    return TlsContext(built(builder, certChain, privateKey, trust), mutualAuth)
  }

  /**
   * The server side's context, from [certChain] and [privateKey], which are required; [trust] enables mutual auth,
   * requiring a client certificate it trusts.
   *
   * Throws [IllegalArgumentException] when the key is none of the chain's, which neither Netty provider checks: the
   * proxy started, reported itself healthy, and failed every agent's handshake. The client side doesn't check its own,
   * since a client whose key is the wrong one still connects to a server that asks for no certificate.
   */
  fun serverContext(
    certChain: TlsSource,
    privateKey: TlsSource,
    trust: TlsSource,
  ): TlsContext {
    require(certChain.isGiven) { "Server ${certChain.settings} is required for TLS" }
    require(privateKey.isGiven) { "Server ${privateKey.settings} is required for TLS" }
    val certs = checkNotNull(certChain.withStream { it.readBytes() })
    val key = checkNotNull(privateKey.withStream(block = ::keyPem))
    val builder = withKey(privateKey, key) { GrpcSslContexts.forServer(certs.inputStream(), it) }
    val publicKeys = publicKeysOf(certs)
    require(publicKeys.isEmpty() || !publicKeys.all(key::isNotThatOf)) {
      "The private key in ${privateKey.givenFrom} isn't the one of the certificate in ${certChain.givenFrom}"
    }
    val mutualAuth = trust.isGiven
    if (mutualAuth) {
      trust.withStream { builder.trustManager(it) }
      builder.clientAuth(ClientAuth.REQUIRE)
    }
    return TlsContext(built(builder, certChain, privateKey, trust), mutualAuth)
  }

  /** The `material` label of a process's own certificate chain, on the TLS certificate expiry gauges. */
  const val CERT_MATERIAL = "cert"

  /** The `material` label of a process's trust collection, on the TLS certificate expiry gauges. */
  const val TRUST_MATERIAL = "trust"

  /**
   * When each TLS collection given first expires, by its `material` label on the TLS certificate expiry gauges:
   * [certChain] as [CERT_MATERIAL] and [trust] as [TRUST_MATERIAL], each the [earliestExpiry] of its certificates, in
   * Unix seconds. A collection not given, or whose certificates can't be read, has none.
   */
  fun expiries(
    certChain: TlsSource,
    trust: TlsSource,
  ): Map<String, Double> =
    buildMap {
      earliestExpiry(certChain)?.also { put(CERT_MATERIAL, it.epochSeconds.toDouble()) }
      earliestExpiry(trust)?.also { put(TRUST_MATERIAL, it.epochSeconds.toDouble()) }
    }

  /**
   * The earliest NotAfter among the X.509 certificates [source] holds, so a chain whose intermediate expires before its
   * leaf gives the intermediate's. Null when [source] isn't given, or holds no certificate this can read, which is
   * logged naming its setting, never its value.
   *
   * Only its PEM certificate blocks are read: Netty takes a chain that holds its private key too, in either order, but
   * the JDK's parser fails on the key, so such a chain had no expiry.
   */
  fun earliestExpiry(source: TlsSource): Instant? =
    try {
      source.withStream(logged = false) { stream ->
        val pem = stream.readBytes().decodeToString()
        val certificates = CERTIFICATE_BLOCK.findAll(pem).joinToString("\n") { it.value }
        CertificateFactory.getInstance("X.509")
          .generateCertificates(ByteArrayInputStream(certificates.toByteArray()))
          .filterIsInstance<X509Certificate>()
          .minOfOrNull { it.notAfter.toInstant().toKotlinInstant() }
          ?: throw CertificateException("no certificate found")
      }
    } catch (e: CertificateException) {
      unreadExpiry(source, e)
    } catch (e: IllegalArgumentException) {
      unreadExpiry(source, e)
    }

  // Logs that [source]'s expiry couldn't be read, and why: [e]'s message, which, as built()'s, names what failed, never
  // the material.
  private fun unreadExpiry(
    source: TlsSource,
    e: Exception,
  ): Instant? {
    val why = e.message ?: e.simpleClassName
    logger.warn { "Unable to read the certificates in ${source.givenSetting} for their expiry: $why" }
    return null
  }

  private fun keyPem(stream: InputStream) = PrivateKeyPem(stream.readBytes().decodeToString())

  // What [use] makes of [key], from [source], given as Netty takes one. Netty's refusal says only that its stream holds
  // no valid private key, so the message names the setting, the file, and the reason, never the key. A certificate
  // Netty refuses, which it reads first, fails with Netty's own.
  private fun <T> withKey(
    source: TlsSource,
    key: PrivateKeyPem,
    use: (InputStream) -> T,
  ): T =
    try {
      use(key.pkcs8.byteInputStream())
    } catch (e: IllegalArgumentException) {
      val problem = key.problem.takeUnless { e.cause is CertificateException } ?: throw e
      throw IllegalArgumentException("Unable to use the private key in ${source.givenFrom}: $problem", e)
    }

  // The public key of each certificate in [certs], or none when one can't be read, since the proxy might present that
  // one. A key is refused only when it's none of theirs, not when it isn't the first's, as which one Netty takes as the
  // first is up to Netty.
  private fun publicKeysOf(certs: ByteArray): List<PublicKey> =
    runCatching {
      CERTIFICATE_CONTENT.findAll(certs.decodeToString()).map {
        val der = Base64.getMimeDecoder().decode(it.groupValues[1])
        CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()).publicKey
      }.toList()
    }.getOrDefault([])

  // [builder]'s context, from [sources]. Material the build can't use throws an SSLException, which isn't a setting the
  // agent or proxy rejects, as an IllegalArgumentException is: an embedded host got it in place of a
  // ConfigLoadException, and a standalone agent or proxy a stack trace in place of "Invalid configuration" (November 26
  // #17). The message names the settings the material came from, never their values.
  private fun built(
    builder: SslContextBuilder,
    vararg sources: TlsSource,
  ): SslContext =
    try {
      builder.build()
    } catch (e: SSLException) {
      val given = sources.filter { it.isGiven }.map { it.givenSetting }
      val from = if (given.isEmpty()) "the JVM default trust store" else given.joinToString(", ")
      throw IllegalArgumentException("Unable to build the TLS context from $from: ${e.message ?: e.simpleClassName}", e)
    }

  private val logger = logger {}
}

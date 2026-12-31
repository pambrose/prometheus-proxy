package io.prometheus.common

import java.security.KeyFactory
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/**
 * The private key a TLS setting gives as the PEM text [given]. Netty takes the first private key of a text, and only as
 * PKCS#8 (`BEGIN PRIVATE KEY`), so [pkcs8] is what to give it: an RSA or EC key in its older form, `BEGIN RSA PRIVATE
 * KEY` (PKCS#1) or `BEGIN EC PRIVATE KEY` (SEC 1), as cert-manager writes one by default, wrapped as PKCS#8, and any
 * other text as it was given, for Netty to take or refuse.
 *
 * Nothing here puts any of the key in a message.
 */
internal class PrivateKeyPem(
  private val given: String,
) {
  private val first = FIRST_KEY.find(given)
  private val kind = first?.groupValues?.get(1).orEmpty()
  private val isOlderForm = kind == RSA_KIND || kind == EC_KIND

  // The first key as PKCS#8, or null when it's malformed
  private val der: ByteArray? =
    runCatching {
      val content = Base64.getMimeDecoder().decode(checkNotNull(first).groupValues[2])
      when (kind) {
        RSA_KIND -> asPkcs8(RSA_ALGORITHM, content)
        EC_KIND -> asPkcs8(EC_ALGORITHM + curveOf(content), content)
        else -> content
      }
    }.getOrNull()

  // The key Netty takes, or null when it isn't an RSA or EC one this can read
  private val key: PrivateKey? =
    der?.let(::PKCS8EncodedKeySpec)?.let { spec ->
      ["RSA", "EC"].firstNotNullOfOrNull {
        runCatching { KeyFactory.getInstance(it).generatePrivate(spec) }.getOrNull()
      }
    }

  /** The PEM text to give Netty. */
  val pkcs8: String =
    if (isOlderForm && key != null)
      "-----BEGIN PRIVATE KEY-----\n${Base64.getMimeEncoder().encodeToString(der)}\n-----END PRIVATE KEY-----\n"
    else
      given

  /** Why the text gives no key to use, or null when it does, as far as this can tell. */
  val problem: String?
    get() =
      when {
        key != null -> null
        first == null -> "it holds no complete private key in PEM"
        "ENCRYPTED" in first.value -> "the key is encrypted, and it has to be given without a passphrase"
        else -> "it isn't an RSA or EC key that can be read"
      }

  /**
   * Whether the key is known not to be the one of a certificate whose public key is [public]. False when either is of a
   * kind this can't compare.
   */
  fun isNotThatOf(public: PublicKey): Boolean =
    when (key) {
      is RSAPrivateKey -> if (public is RSAPublicKey) key.modulus != public.modulus else public is ECPublicKey
      is ECPrivateKey -> if (public is ECPublicKey) !isPair(key, public) else public is RSAPublicKey
      else -> false
    }

  // An EC key doesn't give its public key, so whether the certificate verifies what it signs tells. A signature that
  // can't be made, or checked, tells nothing.
  private fun isPair(
    private: ECPrivateKey,
    public: ECPublicKey,
  ): Boolean =
    private.params.order == public.params.order &&
      runCatching {
        val signed =
          Signature.getInstance(ECDSA).run {
            initSign(private)
            update(PROBE)
            sign()
          }
        Signature.getInstance(ECDSA).run {
          initVerify(public)
          update(PROBE)
          verify(signed)
        }
      }.getOrDefault(true)

  private companion object {
    private const val RSA_KIND = "RSA PRIVATE KEY"
    private const val EC_KIND = "EC PRIVATE KEY"

    // The key Netty's PemReader finds, its kind and content: the first, however many dashes and spaces are around its
    // kind, and whatever kind its END line names. Finding another one would judge a pair by a key that isn't used.
    private val FIRST_KEY =
      Regex(
        """-BEGIN\s+([^-\r\n]*?PRIVATE\s+KEY)[^-\r\n]*-+\s+""" +
          """[^\w+/=]*([\w+/=][\w+/=\r\n]*).*?-END\s[^-\r\n]*PRIVATE\s+KEY[^-\r\n]*-""",
        RegexOption.DOT_MATCHES_ALL,
      )

    private const val ECDSA = "SHA256withECDSA"
    private val PROBE = byteArrayOf(1)

    // DER: the tags of a key's elements, the version a PKCS#8 key begins with, and what its algorithm holds, which is
    // rsaEncryption's OID and a NULL, or ecPublicKey's OID and then the curve
    private const val SEQUENCE = 0x30
    private const val OCTET_STRING = 0x04
    private const val CURVE = 0xa0
    private val VERSION = "020100".hexToByteArray()
    private val RSA_ALGORITHM = "06092a864886f70d0101010500".hexToByteArray()
    private val EC_ALGORITHM = "06072a8648ce3d0201".hexToByteArray()

    private fun asPkcs8(
      algorithm: ByteArray,
      key: ByteArray,
    ): ByteArray = element(SEQUENCE, VERSION + element(SEQUENCE, algorithm) + element(OCTET_STRING, key))

    // The DER element with [tag] that holds [content]: its length takes a byte, or follows one that says in how many
    private fun element(
      tag: Int,
      content: ByteArray,
    ): ByteArray {
      val size = content.size
      val length =
        when {
          size < 0x80 -> [size]
          size < 0x100 -> [0x81, size]
          else -> [0x82, size shr 8, size]
        }
      return ([tag] + length).map { it.toByte() }.toByteArray() + content
    }

    // The curve an EC key in its older form names, in the element after its version and its number
    private fun curveOf(key: ByteArray): ByteArray {
      val version = contentAt(key, contentAt(key, 0).first)
      val number = contentAt(key, version.last + 1)
      val at = number.last + 1
      require(key[at] == CURVE.toByte()) { "The key names no curve" }
      return key.sliceArray(contentAt(key, at))
    }

    // Where the content is of the DER element that begins at [at]
    private fun contentAt(
      der: ByteArray,
      at: Int,
    ): IntRange {
      val length = der[at + 1].toUByte().toInt()
      val lengthBytes = if (length < 0x80) 0 else length - 0x80
      val start = at + 2 + lengthBytes
      val size =
        if (lengthBytes == 0)
          length
        else
          (at + 2 until start).fold(0) { size, i -> (size shl 8) + der[i].toUByte().toInt() }
      return start until start + size
    }
  }
}

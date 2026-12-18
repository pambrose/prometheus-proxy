package io.prometheus.common

import java.io.File
import java.util.Base64
import kotlin.time.Instant

/**
 * The repository's test certificates (testing/certs): a CA, a server certificate it signed for `*.test.google.fr`, and
 * a client certificate for mutual TLS, with their text and base64, for the specs that give TLS material as PEM; and a
 * client certificate another CA signed.
 */
object TestCerts {
  const val CA_CERT = "testing/certs/ca.pem"
  const val SERVER_CERT = "testing/certs/server1.pem"
  const val SERVER_KEY = "testing/certs/server1.key"
  const val CLIENT_CERT = "testing/certs/client.pem"
  const val CLIENT_KEY = "testing/certs/client.key"

  /**
   * A client certificate and its key for mutual TLS, named as [CLIENT_CERT] is, but signed by another CA,
   * `othertestca`, which no spec trusts. Made as `make regen-certs` makes the client's, with that CA in place of
   * `testca`; the CA's certificate and key were then deleted.
   */
  const val OTHER_CA_CLIENT_CERT = "testing/certs/other-ca-client.pem"
  const val OTHER_CA_CLIENT_KEY = "testing/certs/other-ca-client.key"

  /**
   * A chain of three certificates whose NotAfter dates differ: a leaf, which expires on 2125-06-01, the intermediate
   * that signed it, which expires first, at [STAGGERED_CHAIN_EARLIEST], and their root, on 2126-06-01, in that order.
   * Made with OpenSSL's `-not_after`, and kept without its keys, since only the certificates' dates are read.
   */
  const val STAGGERED_CHAIN = "testing/certs/staggered-chain.pem"

  /** When the CA, server, and client certificates expire: all three share one NotAfter. */
  val TEST_CERTS_NOT_AFTER: Instant = Instant.parse("2126-05-20T14:42:02Z")

  /** When the intermediate of [STAGGERED_CHAIN] expires, the first of its certificates to. */
  val STAGGERED_CHAIN_EARLIEST: Instant = Instant.parse("2124-06-01T00:00:00Z")

  /** A name the server certificate was issued for, which an agent dialing localhost checks it against. */
  const val SERVER_AUTHORITY = "foo.test.google.fr"

  /** The text of the file at [path]. */
  fun read(path: String): String = File(path).readText()

  /** The file at [path] as base64 on one line, the form a one-line variable field holds a PEM in. */
  fun base64(path: String): String = Base64.getEncoder().encodeToString(File(path).readBytes())
}

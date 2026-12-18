@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import ch.qos.logback.classic.Level
import io.grpc.Status
import io.grpc.netty.GrpcHttp2ConnectionHandler
import io.grpc.netty.InternalNettyServerCredentials
import io.grpc.netty.InternalProtocolNegotiationEvent
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.mockk
import io.mockk.verify
import io.netty.buffer.ByteBuf
import io.netty.buffer.ByteBufAllocator
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.handler.codec.DecoderException
import io.netty.handler.ssl.NotSslRecordException
import io.netty.handler.ssl.SslContext
import io.netty.handler.ssl.SslHandler
import io.netty.handler.ssl.SslHandshakeTimeoutException
import io.prometheus.common.KeyedThrottles
import io.prometheus.common.TestCerts.CA_CERT
import io.prometheus.common.TestCerts.CLIENT_CERT
import io.prometheus.common.TestCerts.CLIENT_KEY
import io.prometheus.common.TestCerts.OTHER_CA_CLIENT_CERT
import io.prometheus.common.TestCerts.OTHER_CA_CLIENT_KEY
import io.prometheus.common.TestCerts.SERVER_AUTHORITY
import io.prometheus.common.TestCerts.SERVER_CERT
import io.prometheus.common.TestCerts.SERVER_KEY
import io.prometheus.common.TestPorts
import io.prometheus.common.TlsMaterial
import io.prometheus.common.TlsSource
import io.prometheus.common.captureLogs
import java.net.InetSocketAddress
import java.nio.channels.ClosedChannelException
import javax.net.ssl.SSLHandshakeException
import kotlin.text.Charsets.US_ASCII
import kotlin.time.TestTimeSource

class TlsHandshakesTest : StringSpec() {
  init {
    "a failure's reason is the first cause in its chain that names one" {
      HandshakeFailure.of(NotSslRecordException("not an SSL/TLS record: 505249")) shouldBe HandshakeFailure.NOT_TLS
      HandshakeFailure.of(DecoderException(NotSslRecordException("x"))) shouldBe HandshakeFailure.NOT_TLS
      HandshakeFailure.of(SslHandshakeTimeoutException("handshake timed out")) shouldBe HandshakeFailure.TIMEOUT
      HandshakeFailure.of(ClosedChannelException()) shouldBe HandshakeFailure.CLOSED
      HandshakeFailure.of(Status.UNAVAILABLE.withCause(ClosedChannelException()).asRuntimeException()) shouldBe
        HandshakeFailure.CLOSED
      HandshakeFailure.of(SSLHandshakeException("Received fatal alert: bad_certificate")) shouldBe
        HandshakeFailure.REFUSED
    }

    "a plaintext client fails as not_tls, at WARN, naming its host and not its bytes" {
      val failures = mutableListOf<HandshakeFailure>()
      val handshakes = TlsHandshakes { failures += it }
      val server = serverChannel(handshakes, serverContext())

      val events =
        captureLogs<TlsHandshakes> {
          runCatching { server.writeInbound(Unpooled.copiedBuffer("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n", US_ASCII)) }
        }

      failures shouldContainExactly [HandshakeFailure.NOT_TLS]
      val warning = events.single { it.level == Level.WARN }.formattedMessage
      warning shouldStartWith "A TLS handshake on the agent port from embedded failed: the client didn't speak TLS"
      warning.contains("505249") shouldBe false
      server.finishAndReleaseAll()
    }

    "a connection that closes mid-handshake counts as closed, logged only at DEBUG" {
      val failures = mutableListOf<HandshakeFailure>()
      val server = serverChannel(TlsHandshakes { failures += it }, serverContext())

      val events = captureLogs<TlsHandshakes>(Level.DEBUG) { runCatching { server.close() } }

      failures shouldContainExactly [HandshakeFailure.CLOSED]
      events.map { it.level } shouldContainExactly [Level.DEBUG]
      events.single().formattedMessage shouldContain "the connection closed first"
    }

    "a client with no certificate for a mutual-TLS port is refused, and the WARN names why" {
      val onFailure = mockk<(HandshakeFailure) -> Unit>(relaxed = true)
      val server = serverChannel(TlsHandshakes(onFailure = onFailure), serverContext(mutualAuth = true))
      val client = clientChannel()

      val events = captureLogs<TlsHandshakes> { exchange(client, server) }

      verify(exactly = 1) { onFailure(HandshakeFailure.REFUSED) }
      // OpenSSL's names the missing certificate; the JDK's provider words it otherwise.
      events.single { it.level == Level.WARN }.formattedMessage shouldContain "HandshakeException: "
      client.finishAndReleaseAll()
      server.finishAndReleaseAll()
    }

    // A mutual-TLS port checks a client's certificate against its trust collection: one another CA signed is refused,
    // though it names the same client as the trusted CA's, which is let in. Without the collection, the JVM's trust
    // store, which holds neither CA, would refuse both.
    "a mutual-TLS client whose certificate another CA signed is refused, and one the trusted CA signed is let in" {
      val sslContext = serverContext(mutualAuth = true)
      val outcomes =
        [OTHER_CA_CLIENT_CERT to OTHER_CA_CLIENT_KEY, CLIENT_CERT to CLIENT_KEY].map { (cert, key) ->
          val failures = mutableListOf<HandshakeFailure>()
          val server = serverChannel(TlsHandshakes { failures += it }, sslContext)
          val handshake = server.pipeline().get(SslHandler::class.java).handshakeFuture()
          val client = clientChannel(cert, key)

          exchange(client, server)

          client.finishAndReleaseAll()
          server.finishAndReleaseAll()
          failures to handshake.isSuccess
        }

      outcomes shouldBe [[HandshakeFailure.REFUSED] to false, emptyList<HandshakeFailure>() to true]
    }

    "a handshake that succeeds counts nothing, and the watch leaves the pipeline" {
      val onFailure = mockk<(HandshakeFailure) -> Unit>(relaxed = true)
      val server = serverChannel(TlsHandshakes(onFailure = onFailure), serverContext())
      val client = clientChannel()

      exchange(client, server)

      verify(exactly = 0) { onFailure(any()) }
      server.pipeline().names().filter { "HandshakeWatch" in it }.shouldBeEmpty()
      client.finishAndReleaseAll()
      server.finishAndReleaseAll()
    }

    "a host's WARN for a reason comes once a minute, and another reason's is its own" {
      val time = TestTimeSource()
      val handshakes = TlsHandshakes(KeyedThrottles(HandshakeFailure::class, time)) {}
      val agent = InetSocketAddress("10.0.0.7", 51234)
      val refused = SSLHandshakeException("Received fatal alert: certificate_unknown")

      val events =
        captureLogs<TlsHandshakes>(Level.DEBUG) {
          handshakes.failed(agent, refused)
          handshakes.failed(InetSocketAddress("10.0.0.7", 51235), refused)
          handshakes.failed(agent, NotSslRecordException("x"))
          handshakes.failed(null, refused)
        }

      events.map { it.level } shouldContainExactly [Level.WARN, Level.DEBUG, Level.WARN, Level.WARN]
      events[0].formattedMessage shouldBe
        "A TLS handshake on the agent port from 10.0.0.7 failed: " +
        "SSLHandshakeException: Received fatal alert: certificate_unknown"
      events[3].formattedMessage shouldStartWith "A TLS handshake on the agent port from Unknown failed"
    }

    // Each reason has a cap of its own, so a scanner's flood of clients that don't speak TLS, past the twenty WARNs a
    // minute, can't send an agent's refused handshake to DEBUG unsaid, as one cap for both reasons did.
    "a flood of one reason's WARNs should leave another reason its own cap" {
      val time = TestTimeSource()
      val handshakes = TlsHandshakes(KeyedThrottles(HandshakeFailure::class, time)) {}
      val refused = SSLHandshakeException("Received fatal alert: certificate_unknown")

      val events =
        captureLogs<TlsHandshakes>(Level.DEBUG) {
          (1..25).forEach { handshakes.failed(InetSocketAddress("10.0.1.$it", 51234), NotSslRecordException("x")) }
          handshakes.failed(InetSocketAddress("10.0.0.7", 51234), refused)
        }

      // Twenty pass, the first the cap refuses says so, and the other four go to DEBUG.
      events.take(25).map { it.level } shouldBe List(21) { Level.WARN } + List(4) { Level.DEBUG }
      events.last().level shouldBe Level.WARN
      events.last().formattedMessage shouldContain "certificate_unknown"
    }
  }

  companion object {
    private const val MAX_FLIGHTS = 20

    // TLS material from a file at [path], or none.
    private fun file(
      name: String,
      path: String = "",
    ) = TlsSource(name, path, "")

    // The agent port's context as the proxy builds it, requiring a client certificate when [mutualAuth].
    private fun serverContext(mutualAuth: Boolean = false): SslContext =
      checkNotNull(
        TlsMaterial
          .serverContext(
            certChain = file("certChain", SERVER_CERT),
            privateKey = file("privateKey", SERVER_KEY),
            trust = file("trustCertCollection", if (mutualAuth) CA_CERT else ""),
          ).sslContext,
      )

    // The agent port's pipeline as gRPC builds it from the proxy's credentials, after the event that starts
    // negotiation, which puts the TLS handler in. With no executor for the handshake's delegated tasks, so they run on
    // the embedded channel's loop, which a spec drives, not on another thread.
    private fun serverChannel(
      handshakes: TlsHandshakes,
      sslContext: SslContext,
    ): EmbeddedChannel {
      val credentials = handshakes.credentials(sslContext, executorPool = null)
      val negotiator = InternalNettyServerCredentials.toNegotiator(credentials).newNegotiator(null)
      val handler = negotiator.newHandler(mockk<GrpcHttp2ConnectionHandler>(relaxed = true))
      return EmbeddedChannel(handler).apply {
        pipeline().fireUserEventTriggered(InternalProtocolNegotiationEvent.getDefault())
      }
    }

    // A client that trusts the server's certificate, checking it against a name it covers, and offers [cert], with
    // its [key], as its own, or none.
    private fun clientChannel(
      cert: String = "",
      key: String = "",
    ): EmbeddedChannel {
      val context =
        checkNotNull(
          TlsMaterial
            .clientContext(
              certChain = file("certChain", cert),
              privateKey = file("privateKey", key),
              trust = file("trustCertCollection", CA_CERT),
            ).sslContext,
        )
      return EmbeddedChannel(context.newHandler(ByteBufAllocator.DEFAULT, SERVER_AUTHORITY, TestPorts.PROXY_AGENT_PORT))
    }

    // Carries each side's records to the other until neither has any left. A side that fails records an exception,
    // which EmbeddedChannel throws on its next write: ignored, as the watch has seen it by then.
    private fun exchange(
      client: EmbeddedChannel,
      server: EmbeddedChannel,
    ) {
      repeat(MAX_FLIGHTS) {
        val fromClient = generateSequence { client.readOutbound<ByteBuf>() }.toList()
        val fromServer = generateSequence { server.readOutbound<ByteBuf>() }.toList()
        if (fromClient.isEmpty() && fromServer.isEmpty()) return
        fromClient.forEach { runCatching { server.writeInbound(it) } }
        fromServer.forEach { runCatching { client.writeInbound(it) } }
      }
    }
  }
}

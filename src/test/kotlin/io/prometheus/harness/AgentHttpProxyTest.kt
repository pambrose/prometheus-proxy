@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.prometheus.agent.AgentGrpcService
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.TestCerts
import io.prometheus.common.TestPorts
import io.prometheus.common.watchLogs
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.TestUtils.withServices
import io.prometheus.harness.support.withEmbeddedAgentScraped
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/**
 * An agent that reaches its proxy through an HTTP proxy, `agent.proxy.httpProxy`, over the Netty transport: an
 * in-process channel dials nothing, so nothing there would be proxied. HttpConnectProxyTest covers which HTTP proxy an
 * endpoint gets, HTTPS_PROXY's included, which can't be set in-process.
 */
class AgentHttpProxyTest : StringSpec() {
  init {
    "an agent should reach its proxy, and be scraped, through an HTTP proxy it logs in to" {
      ConnectProxy(login = "$USER:$PASSWORD").use { httpProxy ->
        withEmbeddedAgentScraped(
          httpPort = HTTP_PORT,
          agentPort = GRPC_PORT,
          configure = { setting("proxy.httpProxy", httpProxy.url("$USER:p%40ss")) },
        )
        // The one tunnel is the agent's to the proxy: its scrapes of its target don't go through it
        httpProxy.tunnels shouldBe ["localhost:$GRPC_PORT"]
        httpProxy.refused.shouldBeEmpty()
      }
    }

    // The HTTP proxy passes the bytes on, so the handshake is with the proxy, by its own name
    "an agent should reach its proxy over TLS through an HTTP proxy" {
      ConnectProxy(login = null).use { httpProxy ->
        withEmbeddedAgentScraped(
          httpPort = HTTP_PORT,
          agentPort = GRPC_PORT,
          proxyArgs = ["--cert", TestCerts.SERVER_CERT, "--key", TestCerts.SERVER_KEY],
          configure = {
            setting("proxy.httpProxy", httpProxy.url())
            setting("tls.trustCertCollectionFilePath", TestCerts.CA_CERT)
            setting("tls.overrideAuthority", TestCerts.SERVER_AUTHORITY)
          },
        )
        httpProxy.tunnels shouldBe ["localhost:$GRPC_PORT"]
      }
    }

    // A refusal is the HTTP proxy's answer, not the endpoint's, so the agent has to say which one gave it, and why:
    // gRPC calls it an "io exception", which was all the log line and the dashboard said.
    "an agent whose login the HTTP proxy refuses should say so, without the login, and stay disconnected" {
      ConnectProxy(login = "$USER:$PASSWORD").use { httpProxy ->
        withServices { stopAfter ->
          startProxy(args = ["--agent_port", "$GRPC_PORT"], proxyPort = HTTP_PORT).also(stopAfter)
          watchLogs(AgentGrpcService::class.java.name) { events ->
            val agent =
              startAgent(
                args = [
                  "--proxy",
                  "localhost:$GRPC_PORT",
                  "-Dagent.proxy.httpProxy=${httpProxy.url("$USER:$WRONG_PASSWORD")}",
                ],
              ).also(stopAfter)
            val failure =
              eventually(20.seconds) {
                events().firstOrNull { "Cannot connect to proxy" in it.formattedMessage }.shouldNotBeNull()
              }.formattedMessage

            failure shouldContain "through the HTTP proxy at ${httpProxy.address} (agent.proxy.httpProxy)"
            failure shouldContain "407 Proxy Authentication Required"
            agent.grpcService.connectFailuresByEndpoint.values.single().message shouldContain "407"
            httpProxy.refused.shouldNotBeEmpty()
            httpProxy.tunnels.shouldBeEmpty()
            agent.connectedProxyEndpoint.shouldBeNull()
            events().forEach { it.formattedMessage shouldNotContain WRONG_PASSWORD }
          }
        }
      }
    }
  }

  /**
   * An HTTP proxy that only tunnels, as RFC 9110's CONNECT has it, to whoever sends [login] as Basic auth, or to
   * anyone when it's null. It listens until closed, on a port the OS picks and it holds.
   */
  private class ConnectProxy(
    login: String?,
  ) : AutoCloseable {
    private val expected =
      login?.let { "Proxy-Authorization: Basic ${Base64.getEncoder().encodeToString(it.toByteArray())}" }

    private val server = ServerSocket(0, BACKLOG, InetAddress.getByName(LOOPBACK_HOST))
    private val sockets = CopyOnWriteArrayList<Socket>()

    /** The host and port of each tunnel opened, and of each refused. */
    val tunnels = CopyOnWriteArrayList<String>()
    val refused = CopyOnWriteArrayList<String>()

    val address = "$LOOPBACK_HOST:${server.localPort}"

    init {
      inBackground {
        while (true) {
          val client = server.accept().also { sockets += it }
          inBackground { serve(client) }
        }
      }
    }

    fun url(login: String? = null) = "http://${login?.let { "$it@" }.orEmpty()}$address"

    private fun serve(client: Socket) {
      val head = generateSequence { client.getInputStream().readLine() }.takeWhile { it.isNotEmpty() }.toList()
      val target = head.first().split(' ').let { (method, target) -> target.also { check(method == "CONNECT") } }
      if (expected != null && head.none { it.equals(expected, ignoreCase = true) }) {
        refused += target
        client.answer("407 Proxy Authentication Required", "Proxy-Authenticate: Basic realm=\"corp\"\r\n")
        client.close()
        return
      }
      tunnels += target
      val upstream = Socket(target.substringBeforeLast(':'), target.substringAfterLast(':').toInt())
      sockets += upstream
      client.answer("200 Connection established")
      inBackground { client.getInputStream().transferTo(upstream.getOutputStream()) }
      upstream.getInputStream().transferTo(client.getOutputStream())
      client.close()
    }

    private fun Socket.answer(
      status: String,
      headers: String = "",
    ) = getOutputStream().write("HTTP/1.1 $status\r\n$headers\r\n".toByteArray())

    // One byte at a time, so nothing past the head, the agent's first bytes for the tunnel, is read here
    private fun InputStream.readLine(): String =
      generateSequence { read().takeIf { it >= 0 && it != '\n'.code } }.map { it.toChar() }.joinToString("").trimEnd()

    // Runs [block] until it ends or a socket it's on closes, as they all do when the proxy is closed.
    private fun inBackground(block: () -> Unit) {
      val _ = thread(isDaemon = true) { runCatching(block) }
    }

    override fun close() {
      server.close()
      sockets.forEach { it.close() }
    }
  }

  companion object {
    private const val HTTP_PORT = TestPorts.AGENT_HTTP_PROXY_HTTP_PORT
    private const val GRPC_PORT = TestPorts.AGENT_HTTP_PROXY_GRPC_PORT
    private const val USER = "agent"
    private const val PASSWORD = "p@ss"
    private const val WRONG_PASSWORD = "not-the-password"
    private const val BACKLOG = 50
  }
}

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import ch.qos.logback.classic.Level
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.http.HttpStatusCode
import io.mockk.every
import io.mockk.mockk
import io.prometheus.Agent
import io.prometheus.agent.EachAddressEngine.Companion.connectTimeout
import io.prometheus.agent.EachAddressEngine.Companion.isFailedConnect
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.ScrapeResults
import io.prometheus.common.TestPorts.AGENT_HTTP_REFUSED_PORT
import io.prometheus.common.agentOptions
import io.prometheus.common.captureLogs
import io.prometheus.common.rawServer
import io.prometheus.common.readHead
import io.prometheus.common.withSilentPort
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.IOException
import java.net.BindException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

/**
 * How a scrape reaches a target whose name has several addresses, through the HTTP service, with a lookup of the test's
 * own. Nothing listens on a port at `::1` but where a test says so, and where the machine has no `::1`, a connect to it
 * fails too.
 */
class EachAddressEngineTest : StringSpec() {
  private val hasIpv6 = runCatching { ServerSocket(0, 1, InetAddress.getByName(IPV6_LOOPBACK)).close() }.isSuccess

  // Scrapes through an agent for which every name has the addresses [lookup] gives
  private suspend fun <T> scraping(
    lookup: () -> List<String>,
    block: suspend (scrape: suspend (url: String) -> ScrapeResults) -> T,
  ): T {
    val agent =
      mockk<Agent>(relaxed = true) {
        every { options } returns agentOptions([], exitOnMissingConfig = false)
      }
    val service = AgentHttpService(agent) { { lookup() } }
    return try {
      block { url -> service.fetchForDashboard(url, filter = null, timeout = SCRAPE_TIMEOUT) }
    } finally {
      service.close()
    }
  }

  // Serves "up 1" at [address], on [port] or a free one, with [status], for the length of [block], which is given the
  // port and how many scrapes came
  private suspend fun <T> servingAt(
    address: String,
    port: Int = 0,
    status: () -> HttpStatusCode = { HttpStatusCode.OK },
    block: suspend (port: Int, scrapes: AtomicInteger) -> T,
  ): T {
    val scrapes = AtomicInteger()
    val server = HttpServer.create(InetSocketAddress(address, port), 0)
    server.createContext("/metrics") { exchange ->
      scrapes.incrementAndGet()
      val body = "up 1\n".encodeToByteArray()
      exchange.sendResponseHeaders(status().value, body.size.toLong())
      exchange.responseBody.use { it.write(body) }
    }
    server.start()
    return try {
      block(server.address.port, scrapes)
    } finally {
      server.stop(0)
    }
  }

  init {
    "a scrape should go on to the next address of a name when one refuses the connection".config(enabled = hasIpv6) {
      servingAt(LOOPBACK_HOST) { port, scrapes ->
        var lookups = 0
        val addresses = { lookups++.let { BOTH } }
        scraping(addresses) { scrape ->
          val failedConnects =
            captureLogs<EachAddressEngine>(Level.DEBUG) {
              repeat(3) { scrape("http://$NAME:$port/metrics").srStatusCode shouldBe HttpStatusCode.OK.value }
            }

          // Each scrape starts with the first, whose target may be back
          failedConnects.shouldHaveSize(3)
            .forEach { it.formattedMessage shouldContain "No connection to $NAME:$port at $IPV6_LOOPBACK" }
          lookups shouldBe 3
          scrapes.get() shouldBe 3
        }
      }
    }

    // As an exporter that restarts at the one, where the other answers for something else
    "a scrape should be back at a name's first address once it takes connections again".config(enabled = hasIpv6) {
      servingAt(IPV6_LOOPBACK) { port, other ->
        scraping({ [LOOPBACK_HOST, IPV6_LOOPBACK] }) { scrape ->
          scrape("http://$NAME:$port/metrics").srStatusCode shouldBe HttpStatusCode.OK.value
          other.get() shouldBe 1

          servingAt(LOOPBACK_HOST, port) { _, first ->
            scrape("http://$NAME:$port/metrics").srStatusCode shouldBe HttpStatusCode.OK.value
            first.get() shouldBe 1
            other.get() shouldBe 1
          }
        }
      }
    }

    "a scrape of a name whose addresses all refuse it should fail as one address's refusal does" {
      scraping({ BOTH }) { scrape ->
        val results = scrape("http://$NAME:$AGENT_HTTP_REFUSED_PORT/metrics")

        results.srStatusCode shouldBe HttpStatusCode.ServiceUnavailable.value
        results.scrapeCounterMsg shouldBe AgentMetrics.FAILURE
      }
    }

    "an address that never answers should leave the next one time to, which the next scrapes should then start with"
      .config(enabled = hasIpv6) {
        withSilentPort { port ->
          scraping({ [LOOPBACK_HOST, IPV6_LOOPBACK] }) { scrape ->
            // The addresses a scrape that ends with [status] found no connection at, in turn
            suspend fun failedConnects(status: HttpStatusCode) =
              captureLogs<EachAddressEngine>(Level.DEBUG) {
                scrape("http://ops:s3cret@$NAME:$port/metrics").srStatusCode shouldBe status.value
              }.map { it.formattedMessage }
                .onEach { it shouldNotContain "s3cret" }
                .map { it.substringAfter("$port at ").substringBefore(": ") }

            var status = HttpStatusCode.OK
            servingAt(IPV6_LOOPBACK, port, { status }) { _, _ ->
              failedConnects(HttpStatusCode.OK) shouldBe [LOOPBACK_HOST]
              failedConnects(HttpStatusCode.OK).shouldBeEmpty()

              // Until it answers with an error
              status = HttpStatusCode.InternalServerError
              failedConnects(HttpStatusCode.InternalServerError).shouldBeEmpty()
              status = HttpStatusCode.OK
              failedConnects(HttpStatusCode.OK) shouldBe [LOOPBACK_HOST]
            }
            // Or takes no connection
            failedConnects(HttpStatusCode.ServiceUnavailable) shouldBe [IPV6_LOOPBACK, LOOPBACK_HOST]
            failedConnects(HttpStatusCode.RequestTimeout) shouldBe [LOOPBACK_HOST, IPV6_LOOPBACK]
          }
        }
      }

    // Both spellings are the one address. An agent runs one scrape at a time by default, so a target that's gone must
    // not hold it for longer than the 5 seconds a name's only address has, and its failure is the connect's.
    "a name whose addresses never answer should fail as one address does, before the scrape runs out of time" {
      withSilentPort { port ->
        scraping({ [LOOPBACK_HOST, "127.1"] }) { scrape ->
          val (results, elapsed) = measureTimedValue { scrape("http://$NAME:$port/metrics") }

          results.srStatusCode shouldBe HttpStatusCode.RequestTimeout.value
          results.srFailureReason shouldContain "Connect timeout has expired"
          // With 5 seconds for each, it would take 10
          elapsed shouldBeLessThan 9.5.seconds
        }
      }
    }

    // A target that took the connection may have the request, so it's never sent to the next address too
    "a scrape should end at an address that takes the connection, then closes it".config(enabled = hasIpv6) {
      val connections = AtomicInteger()
      rawServer(
        respond = { socket ->
          connections.incrementAndGet()
          val _ = socket.readHead()
          socket.setSoLinger(true, 0) // Closing it then resets the connection
          socket.close()
        },
      ) { port ->
        servingAt(IPV6_LOOPBACK, port) { _, scrapes ->
          scraping({ [LOOPBACK_HOST, IPV6_LOOPBACK] }) { scrape ->
            val results = scrape("http://$NAME:$port/metrics")

            results.srStatusCode shouldBe HttpStatusCode.ServiceUnavailable.value
            connections.get() shouldBe 1
            scrapes.get() shouldBe 0
          }
        }
      }
    }

    "a scrape should end at an address whose TLS fails".config(enabled = hasIpv6) {
      val connections = AtomicInteger()
      rawServer(
        respond = { socket ->
          connections.incrementAndGet()
          socket.getOutputStream().write("not TLS\r\n\r\n".encodeToByteArray())
          socket.close()
        },
      ) { port ->
        servingAt(IPV6_LOOPBACK, port) { _, _ ->
          scraping({ [LOOPBACK_HOST, IPV6_LOOPBACK] }) { scrape ->
            val failedConnects =
              captureLogs<EachAddressEngine>(Level.DEBUG) {
                scrape("https://$NAME:$port/metrics").srStatusCode shouldBe HttpStatusCode.ServiceUnavailable.value
              }

            failedConnects.shouldBeEmpty()
            connections.get() shouldBe 1
          }
        }
      }
    }

    // As an app on ::1 and a node exporter on 127.0.0.1 both are, at localhost
    "targets on two ports of one name, at different addresses, should be scraped at once".config(enabled = hasIpv6) {
      servingAt(LOOPBACK_HOST) { onIpv4, _ ->
        servingAt(IPV6_LOOPBACK) { onIpv6, _ ->
          scraping({ BOTH }) { scrape ->
            val statuses =
              coroutineScope {
                List(40) { i -> async { scrape("http://$NAME:${if (i % 2 == 0) onIpv4 else onIpv6}/metrics") } }
                  .awaitAll()
                  .map { it.srStatusCode }
              }

            statuses.toSet() shouldBe setOf(HttpStatusCode.OK.value)
          }
        }
      }
    }

    "an address's connect timeout should be its share of the time left, and no less than one address needs" {
      data class Share(
        val left: Duration,
        val addresses: Int,
        val timeout: Duration,
      )
      [
        Share(left = 5.seconds, addresses = 1, timeout = 5.seconds),
        Share(left = 5.seconds, addresses = 2, timeout = 2.5.seconds),
        // At least two seconds of a longer time, however many addresses follow
        Share(left = 5.seconds, addresses = 20, timeout = 2.seconds),
        // At most half of a short one, since the next address needs some too
        Share(left = 1.seconds, addresses = 20, timeout = 500.milliseconds),
        // None left, for which the scrape's own timeout ends it
        Share(left = ZERO, addresses = 2, timeout = 1.milliseconds),
        Share(left = (-1).seconds, addresses = 1, timeout = 1.milliseconds),
      ].forEach { (left, addresses, timeout) -> connectTimeout(left, addresses) shouldBe timeout }
    }

    // The first set is what a connect throws for each error the OS gives it, and the second what a connection does
    "a scrape should go on after a failed connect, whatever failed it, and not after a failed connection" {
      val failedConnects: List<Exception> =
        [
          ConnectException("Connection refused"),
          ConnectTimeoutException("Connect timeout has expired [url=http://app.internal/reset]"),
          NoRouteToHostException("No route to host"),
          BindException("Can't assign requested address"),
          SocketException("Network is unreachable"),
          SocketException("Network is down"),
          SocketException("Host is down"),
        ]
      val failedConnections: List<Exception> =
        [
          SocketException("Connection reset"),
          IOException("Connection reset by peer"),
          IOException("Broken pipe"),
          SocketTimeoutException("Read timed out"),
          CertificateException("No name"),
        ]
      failedConnects.forEach { withClue(it) { it.isFailedConnect() shouldBe true } }
      failedConnections.forEach { withClue(it) { it.isFailedConnect() shouldBe false } }
    }
  }

  companion object {
    private const val NAME = "target.example.test"
    private const val IPV6_LOOPBACK = "::1"
    private val BOTH: List<String> = [IPV6_LOOPBACK, LOOPBACK_HOST]
    private val SCRAPE_TIMEOUT = 15.seconds
  }
}

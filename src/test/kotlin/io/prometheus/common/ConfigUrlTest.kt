@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import ch.qos.logback.classic.Level
import com.typesafe.config.ConfigFactory
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.prometheus.common.Utils.causeChain
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import io.ktor.server.cio.CIO as ServerCIO

// December 16 review, #44, #45, #47: a config URL's user info went nowhere, so the documented
// https://user:pass@host/agent.conf got a 401; its fetch had no time limit, so a server that stalled held startup
// forever; and a load that failed for any reason but a 404 logged only "Cannot load config from URL".
class ConfigUrlTest : StringSpec() {
  init {
    "a config URL's user info should be sent as Basic auth, percent-decoded, and a user name alone with no password" {
      val seen = AtomicReference<String>()
      serving({
        get("/agent.conf") {
          seen.set(call.request.headers[HttpHeaders.Authorization] ?: NONE)
          call.respondText("agent { name = fetched }")
        }
      }) { port ->
        val withPassword = loadAgentName("http://ops:p%40ss%20word@$LOOPBACK_HOST:$port/agent.conf")
        val withPasswordAuth = seen.get()
        val userAlone = loadAgentName("http://ops@$LOOPBACK_HOST:$port/agent.conf")
        val userAloneAuth = seen.get()
        val noUserInfo = loadAgentName("http://$LOOPBACK_HOST:$port/agent.conf")
        val noUserInfoAuth = seen.get()
        // A '+' is a '+', not a space, and a ':' after the first is the password's
        loadAgentName("http://ops:a+b%3Ac:d@$LOOPBACK_HOST:$port/agent.conf")
        val plusAndColonsAuth = seen.get()

        assertSoftly {
          withPassword shouldBe "fetched"
          withPasswordAuth shouldBe basic("ops:p@ss word")
          userAlone shouldBe "fetched"
          userAloneAuth shouldBe basic("ops:")
          noUserInfo shouldBe "fetched"
          noUserInfoAuth shouldBe NONE
          plusAndColonsAuth shouldBe basic("ops:a+b:c:d")
          // Each load closed its body, which ended its watchdog
          ConfigUrlHandler.watchedFetches shouldBe 0
        }
      }
    }

    // The JDK sends a header set on the connection again only on a redirect to the same host and port, so the
    // credentials reach only the URL's own origin.
    "a config URL's credentials should follow a redirect within its origin, and not one to another" {
      val elsewhere = AtomicReference<String>()
      serving({
        get("/agent.conf") {
          elsewhere.set(call.request.headers[HttpHeaders.Authorization] ?: NONE)
          call.respondText("agent { name = elsewhere }")
        }
      }) { otherPort ->
        serving({
          get("/agent.conf") { withAuth { call.respondRedirect("/moved.conf") } }
          get("/moved.conf") { withAuth { call.respondRedirect("http://$LOOPBACK_HOST:$otherPort/agent.conf") } }
        }) { port ->
          val name = loadAgentName("http://ops:$SECRET@$LOOPBACK_HOST:$port/agent.conf")

          assertSoftly {
            name shouldBe "elsewhere"
            elsewhere.get() shouldBe NONE
          }
        }
      }
    }

    // A Compose service's name, which the URI class finds no host in. The spec can't resolve config_server, so the
    // handler's connection goes to the local server, at the URL's path, and the spec checks the URL it was given.
    "a config URL whose host has an underscore should load, its credentials sent" {
      val seen = AtomicReference<String>()
      serving({
        get("/agent.conf") {
          seen.set(call.request.headers[HttpHeaders.Authorization] ?: NONE)
          call.respondText("agent { name = fetched }")
        }
      }) { port ->
        val opened = AtomicReference<URL>()
        val handler =
          ConfigUrlHandler(
            connectionTo = { url ->
              opened.set(url)
              URI("http://$LOOPBACK_HOST:$port${url.file}").toURL().openConnection()
            },
          )
        val url = handler.urlOf("http://ops:p%40ss@config_server:$port/agent.conf")
        val name = ConfigFactory.parseURL(url).getString("agent.name")

        assertSoftly {
          url.host shouldBe "config_server"
          handler.urlOf("http://config_server/agent.conf").host shouldBe "config_server"
          name shouldBe "fetched"
          opened.get().toString() shouldBe "http://config_server:$port/agent.conf"
          seen.get() shouldBe basic("ops:p@ss")
        }
      }
    }

    // Basic auth ends the user name at its first ':', so us%3Aer:pw would go as user "us" and password "er:pw"
    "a config URL with a : in its user name should be refused, naming why, without the password" {
      val failure =
        runCatching { ConfigUrlHandler().urlOf("https://us%3Aer:$SECRET@config.example/agent.conf") }.exceptionOrNull()

      failure.shouldBeInstanceOf<IllegalArgumentException>()
      assertSoftly {
        failure.message.orEmpty() shouldContain "https://***@config.example/agent.conf"
        failure.message.orEmpty() shouldContain "in its user name, which HTTP Basic auth can't send"
        failure.message.orEmpty() shouldNotContain SECRET
      }
    }

    "a config URL whose body is larger than 16 MiB should fail to load" {
      // 17 MiB of comment lines after a valid config
      val body = "agent { name = big }\n" + "#${"x".repeat(1023)}\n".repeat(17 * 1024)
      servingFile("agent.conf", body) { port ->
        val failure =
          runCatching {
            agentOptions(["-c", "http://$LOOPBACK_HOST:$port/agent.conf"], exitOnMissingConfig = false)
          }.exceptionOrNull()

        failure.shouldBeInstanceOf<ConfigLoadException>()
        failure.causeChain().any { "larger than 16 MiB" in it.message.orEmpty() }.shouldBeTrue()
      }
    }

    "a config URL that fails to load should log why, without its credentials" {
      serving({ get("/agent.conf") { call.respond(HttpStatusCode.Unauthorized) } }) { port ->
        val events =
          captureLogs<BaseOptions> {
            runCatching {
              agentOptions(
                ["-c", "http://ops:$SECRET@$LOOPBACK_HOST:$port/agent.conf?token=$TOKEN"],
                exitOnMissingConfig = false,
              )
            }
          }

        val error = events.single { it.level == Level.ERROR }
        val logged =
          listOf(error.formattedMessage) +
            generateSequence(error.throwableProxy) { it.cause }.map { it.message.orEmpty() }
        assertSoftly {
          error.formattedMessage shouldContain "Unable to load configuration from http://***@$LOOPBACK_HOST:$port"
          error.formattedMessage shouldContain "HTTP response code: 401"
          ConfigUrlHandler.watchedFetches shouldBe 0
          logged.forEach { line ->
            line shouldNotContain SECRET
            line shouldNotContain TOKEN
          }
        }
      }
    }

    "a config URL whose server never answers should fail at the read timeout" {
      rawServer(respond = {}) { port ->
        val failure =
          parseWithin(ConfigUrlHandler(readTimeout = 300.milliseconds), "http://$LOOPBACK_HOST:$port/x.conf")

        failure.shouldNotBeNull().causeChain().any { it is SocketTimeoutException }.shouldBeTrue()
      }
    }

    "a config URL whose body is still arriving at the fetch timeout should fail" {
      rawServer(respond = dripping(BODY_DRIP)) { port ->
        val failure =
          parseWithin(
            ConfigUrlHandler(readTimeout = 5.seconds, fetchTimeout = 300.milliseconds),
            "http://$LOOPBACK_HOST:$port/x.conf",
          )

        failure.shouldNotBeNull().causeChain().any {
          it is SocketTimeoutException && "still arriving after 300ms" in it.message.orEmpty()
        }.shouldBeTrue()
        ConfigUrlHandler.watchedFetches shouldBe 0
      }
    }

    // A server that sends a header byte every 50 ms never lets the read timeout pass, so only the fetch's deadline,
    // which the watchdog enforces by disconnecting, ends it
    "a config URL whose response headers are still arriving at the fetch timeout should fail" {
      rawServer(respond = dripping(HEADER_DRIP)) { port ->
        val started = System.nanoTime()
        val failure =
          parseWithin(
            ConfigUrlHandler(readTimeout = 5.seconds, fetchTimeout = 300.milliseconds),
            "http://$LOOPBACK_HOST:$port/x.conf",
          )
        val elapsedMillis = (System.nanoTime() - started) / NANOS_PER_MILLI
        val watchdogThreads = Thread.getAllStackTraces().keys.filter { it.name == "config-url-deadline" }

        assertSoftly {
          failure.shouldNotBeNull().causeChain().any {
            it is SocketTimeoutException && "still arriving after 300ms" in it.message.orEmpty()
          }.shouldBeTrue()
          elapsedMillis shouldBeLessThan 5_000L
          ConfigUrlHandler.watchedFetches shouldBe 0
          // Kept alive a few seconds after its last fetch, and never one that holds the JVM
          watchdogThreads.shouldNotBeEmpty()
          watchdogThreads.all { it.isDaemon }.shouldBeTrue()
        }
      }
    }

    // The limits the configuration page gives
    "a config URL's connection should have the default limits" {
      val connection = ConfigUrlHandler().urlOf("https://config.example/agent.conf").openConnection()

      assertSoftly {
        connection.connectTimeout shouldBe 10_000
        connection.readTimeout shouldBe 30_000
        ConfigUrlHandler.CONNECT_TIMEOUT shouldBe 10.seconds
        ConfigUrlHandler.READ_TIMEOUT shouldBe 30.seconds
        ConfigUrlHandler.FETCH_TIMEOUT shouldBe 60.seconds
        ConfigUrlHandler.MAX_BYTES shouldBe 16L * 1024 * 1024
      }
    }

    "a config URL's body read a byte at a time should stop at the cap too" {
      servingFile("x.conf", "x".repeat(MIB + 1)) { port ->
        val body =
          ConfigUrlHandler(maxBytes = MIB.toLong())
            .urlOf("http://$LOOPBACK_HOST:$port/x.conf")
            .openConnection()
            .getInputStream()
        var read = 0
        val failure =
          body.use {
            runCatching { while (it.read() >= 0) read++ }.exceptionOrNull()
          }

        assertSoftly {
          read shouldBe MIB
          failure?.message shouldBe "The config is larger than 1 MiB"
        }
      }
    }

    // A raw @ in the password leaves two in the authority, where the URI class then finds no host
    "a config URL with a raw @ in its password should be refused, naming the fix, without the password" {
      val failure =
        runCatching { ConfigUrlHandler().urlOf("https://ops:p@$SECRET@config.example/agent.conf") }.exceptionOrNull()

      failure.shouldBeInstanceOf<IllegalArgumentException>()
      assertSoftly {
        failure.message.orEmpty() shouldContain "https://***@config.example/agent.conf"
        failure.message.orEmpty() shouldContain "%40"
        failure.message.orEmpty() shouldNotContain SECRET
      }
    }
  }

  // The agent name an embedded agent's options read from the config at [url]
  private fun loadAgentName(url: String): String =
    agentOptions(["-c", url], exitOnMissingConfig = false).configVals.agent.name

  // Serves [routes] on a loopback port for the length of [block], which is given the port
  private suspend fun <T> serving(
    routes: Routing.() -> Unit,
    block: suspend (port: Int) -> T,
  ): T {
    val server = embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) { routing(routes) }
    try {
      return block(server.startAndAwaitReady())
    } finally {
      server.stop(0, 0)
    }
  }

  // Runs [respond] with each connection a plain socket server on a loopback port accepts, for the length of [block],
  // which is given the port, then closes every connection it accepted, which ends a fetch still reading one
  private fun <T> rawServer(
    respond: (Socket) -> Unit,
    block: (port: Int) -> T,
  ): T =
    ServerSocket(0, BACKLOG, InetAddress.getByName(LOOPBACK_HOST)).use { server ->
      val accepted = ConcurrentLinkedQueue<Socket>()
      thread(isDaemon = true) {
        runCatching {
          while (true) {
            val socket = server.accept().also { accepted += it }
            thread(isDaemon = true) { runCatching { respond(socket) } }
          }
        }
      }
      try {
        block(server.localPort)
      } finally {
        accepted.forEach { it.close() }
      }
    }

  // What parsing [url] through [handler] throws, or null, failing the spec if it takes longer than PARSE_LIMIT, as a
  // fetch with no limit of its own would; the server's closing its connections then ends the fetch
  private fun parseWithin(
    handler: ConfigUrlHandler,
    url: String,
  ): Throwable? {
    val executor = Executors.newSingleThreadExecutor()
    try {
      val parse =
        executor.submit<Throwable?> { runCatching { ConfigFactory.parseURL(handler.urlOf(url)) }.exceptionOrNull() }
      return parse.get(PARSE_LIMIT_SECS, TimeUnit.SECONDS)
    } finally {
      executor.shutdown()
    }
  }

  companion object {
    private const val SECRET = "s3cret-config-pw"
    private const val TOKEN = "s3cret-config-token"
    private const val NONE = "none"
    private const val BACKLOG = 50
    private const val PARSE_LIMIT_SECS = 10L
    private const val MIB = 1024 * 1024

    private fun basic(credentials: String) = "Basic " + Base64.getEncoder().encodeToString(credentials.toByteArray())

    // Answers only a request with ops's credentials, as a server that requires Basic auth does
    private suspend fun RoutingContext.withAuth(answer: suspend () -> Unit) {
      if (call.request.headers[HttpHeaders.Authorization] == basic("ops:$SECRET"))
        answer()
      else
        call.respond(HttpStatusCode.Unauthorized)
    }

    // Sends [head], then an x a byte at a time, until the socket is closed
    private fun dripping(head: String): (Socket) -> Unit =
      { socket ->
        val out = socket.getOutputStream()
        out.write(head.toByteArray())
        out.flush()
        while (!socket.isClosed) {
          out.write('x'.code)
          out.flush()
          Thread.sleep(DRIP_MILLIS)
        }
      }

    // A response's headers, then a comment the drip goes on with
    private const val BODY_DRIP = "HTTP/1.1 200 OK\r\nContent-Type: application/hocon\r\nConnection: close\r\n\r\n#"

    // A response's status line, then a header the drip goes on with
    private const val HEADER_DRIP = "HTTP/1.1 200 OK\r\nX-Pad: "

    private const val DRIP_MILLIS = 50L
    private const val NANOS_PER_MILLI = 1_000_000L
  }
}

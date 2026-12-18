@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import com.typesafe.config.ConfigException
import com.typesafe.config.ConfigFactory
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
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
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.prometheus.common.Utils.causeChain
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// December 16 review, #44, #45, #47: a config URL's user info went nowhere, so the documented
// https://user:pass@host/agent.conf got a 401; its fetch had no time limit, so a server that stalled, or kept sending,
// held startup forever; and a load that failed for any reason but a 404 logged only "Cannot load config from URL".
class ConfigUrlTest : StringSpec() {
  init {
    "a config URL's user info should be sent as Basic auth, percent-decoded, and a user name alone with no password" {
      val seen = AtomicReference<String>()
      serving({ agentConf(seen) }) { port ->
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
        }
      }
    }

    // The JDK sends a header set on the connection again only on a redirect to the same host and port, so the
    // credentials reach only the URL's own origin.
    "a config URL's credentials should follow a redirect within its origin, and not one to another" {
      val elsewhere = AtomicReference<String>()
      serving({ agentConf(elsewhere, "elsewhere") }) { otherPort ->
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

    // The JDK follows no redirect to another scheme, and gave the 301's empty body, which Typesafe read as an empty
    // config, so the agent or proxy started on built-in defaults
    "a config URL redirected to another scheme should fail, naming where without credentials" {
      serving({
        get("/agent.conf") {
          withAuth {
            call.respondRedirect("https://ops:$SECRET@$LOOPBACK_HOST/agent.conf?token=$TOKEN", permanent = true)
          }
        }
      }) { port ->
        val load = loadFailure("http://ops:$SECRET@$LOOPBACK_HOST:$port/agent.conf")

        assertSoftly {
          load.error.formattedMessage shouldContain
            "IOException: The config URL redirected to https://***@$LOOPBACK_HOST/agent.conf?token=*** (HTTP 301), " +
            "a redirect that isn't followed"
          load.lines.forEach { line ->
            line shouldNotContain SECRET
            line shouldNotContain TOKEN
          }
        }
      }
    }

    // A Compose service's name, which the URI class finds no host in. The spec can't resolve config_server, so the
    // handler's connection goes to the local server, at the URL's path, and the spec checks the URL it was given.
    "a config URL whose host has an underscore should load, its credentials sent" {
      val seen = AtomicReference<String>()
      serving({ agentConf(seen) }) { port ->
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
        val load = loadFailure("http://ops:$SECRET@$LOOPBACK_HOST:$port/agent.conf?token=$TOKEN")

        assertSoftly {
          load.error.formattedMessage shouldContain "Unable to load configuration from http://***@$LOOPBACK_HOST:$port"
          load.error.formattedMessage shouldContain "HTTP response code: 401"
          load.lines.forEach { line ->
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

        // The last cause, which the log names, is the timeout
        failure.shouldNotBeNull().shownRootCause() shouldBe STILL_ARRIVING_300
      }
    }

    // A server that sends a byte every 50 ms never lets the read timeout pass, and a read of a body sent with a length
    // or in chunks that stops partway holds a lock the disconnect waits on until the read times out, so only a deadline
    // the caller keeps itself ends them then. A chunk extension dripped a byte at a time kept one such read going, the
    // lock held, for as long as the bytes came, so the fetch never ended while it ran on the caller's thread.
    "a config URL whose response is still arriving, or stalled in its body, at the fetch timeout should fail then" {
      rawServer(respond = dripping(HEADER_DRIP)) { headerPort ->
        rawServer(respond = stalling(LENGTH_STALL)) { lengthPort ->
          rawServer(respond = stalling(CHUNKED_STALL)) { chunkedPort ->
            rawServer(respond = dripping(CHUNK_EXTENSION_DRIP)) { extensionPort ->
              val handler = ConfigUrlHandler(readTimeout = 5.seconds, fetchTimeout = 300.milliseconds)
              val fetches =
                parsedTogether(
                  handler to "http://$LOOPBACK_HOST:$headerPort/x.conf",
                  handler to "http://$LOOPBACK_HOST:$lengthPort/x.conf",
                  handler to "http://$LOOPBACK_HOST:$chunkedPort/x.conf",
                  handler to "http://$LOOPBACK_HOST:$extensionPort/x.conf",
                )
              val fetchThreads = Thread.getAllStackTraces().keys.filter { it.name == "config-url-fetch" }

              assertSoftly {
                fetches.forEach { fetch ->
                  fetch.failure?.shownRootCause() shouldBe STILL_ARRIVING_300
                  fetch.elapsedMillis shouldBeLessThan (300.milliseconds + SLACK).inWholeMilliseconds
                }
                // The fetches left behind run on, until the server closes their connections, on threads that never
                // hold the JVM
                fetchThreads.shouldNotBeEmpty()
                fetchThreads.all { it.isDaemon }.shouldBeTrue()
              }
            }
          }
        }
      }
    }

    // The caller stops waiting at the deadline, so the timeout is the chain's only cause, which the log names, and the
    // fetch, left behind, is disconnected
    "a config URL's fetch still running at its deadline should fail then, as the timeout, and be disconnected" {
      val release = CountDownLatch(1)
      val disconnected = CountDownLatch(1)
      val handler =
        ConfigUrlHandler(
          fetchTimeout = 100.milliseconds,
          connectionTo = { url ->
            // Bounded, so a fetch the caller waits on past its deadline fails the case, with "released", not hangs it
            FakeConnection(url, onDisconnect = disconnected::countDown) {
              release.await(PARSE_LIMIT_SECS, TimeUnit.SECONDS)
              throw IOException("released")
            }
          },
        )
      try {
        val started = System.nanoTime()
        val failure = runCatching { handler.urlOf(UNREACHED_URL).openConnection().getInputStream() }.exceptionOrNull()
        val elapsedMillis = (System.nanoTime() - started) / NANOS_PER_MILLI

        failure.shouldBeInstanceOf<SocketTimeoutException>()
        assertSoftly {
          failure.message shouldBe "The config was still arriving after 100ms"
          failure.cause.shouldBeNull()
          failure.suppressed.toList().shouldBeEmpty()
          elapsedMillis shouldBeLessThan (100.milliseconds + SLACK).inWholeMilliseconds
          disconnected.await(PARSE_LIMIT_SECS, TimeUnit.SECONDS).shouldBeTrue()
        }
      } finally {
        release.countDown()
      }
    }

    "a config URL's fetch failing on its own should fail with its own exception" {
      val handler =
        ConfigUrlHandler(connectionTo = { url -> FakeConnection(url) { throw IllegalStateException("broken") } })
      val failure = runCatching { handler.urlOf(UNREACHED_URL).openConnection().connect() }.exceptionOrNull()

      failure.shouldBeInstanceOf<IllegalStateException>()
      failure.message shouldBe "broken"
    }

    // An embedded agent's host may interrupt the thread loading the config as it stops
    "a config URL's fetch should end when its caller is interrupted, keeping the interrupt" {
      rawServer(respond = {}) { port ->
        val outcome = CompletableFuture<Pair<Throwable?, Boolean>>()
        val caller =
          thread(isDaemon = true) {
            val failure =
              runCatching {
                ConfigFactory.parseURL(ConfigUrlHandler().urlOf("http://$LOOPBACK_HOST:$port/x.conf"))
              }.exceptionOrNull()
            outcome.complete(failure to Thread.currentThread().isInterrupted)
          }
        Thread.sleep(INTERRUPT_AFTER_MILLIS)
        caller.interrupt()
        val (failure, interrupted) = outcome.get(PARSE_LIMIT_SECS, TimeUnit.SECONDS)

        assertSoftly {
          failure.shouldNotBeNull().causeChain().any { it is InterruptedIOException }.shouldBeTrue()
          interrupted.shouldBeTrue()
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
        ConfigUrlHandler.MAX_BYTES shouldBe 16 * 1024 * 1024
      }
    }

    "a config URL's body should load at its cap, and fail a byte past it" {
      val head = "agent { name = capped }\n#"
      val atCap = head + "x".repeat(MIB - head.length)
      serving({
        get("/at.conf") { call.respondText(atCap) }
        get("/over.conf") { call.respondText(atCap + "x") }
      }) { port ->
        val handler = ConfigUrlHandler(maxBytes = MIB)
        val name = ConfigFactory.parseURL(handler.urlOf("http://$LOOPBACK_HOST:$port/at.conf")).getString("agent.name")
        val failure =
          runCatching { ConfigFactory.parseURL(handler.urlOf("http://$LOOPBACK_HOST:$port/over.conf")) }
            .exceptionOrNull()

        assertSoftly {
          name shouldBe "capped"
          failure.shouldNotBeNull().shownRootCause() shouldBe "IOException: The config is larger than 1 MiB"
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

    // The URI class refuses a space or a backslash, and its message quoted the URL whole. It takes a '/', '?', or '#'
    // as the authority's end, and the URL class then failed on what came before it as a port, quoting it. The
    // redaction, which ends user info at whitespace or any of those, found none before them, so the password was
    // logged and thrown.
    "a config URL that a character in its password makes invalid should be refused, naming why, without the password" {
      val refusals =
        listOf(
          "https://ops:$SECRET $SECRET@config.example/agent.conf" to "Illegal character in authority",
          "https://ops:$SECRET\\$SECRET@config.example/agent.conf" to "Illegal character in authority",
          "https://ops:$SECRET/$SECRET+x@config.example/agent.conf" to UNREADABLE_AUTHORITY,
          "https://ops:$SECRET?$SECRET@config.example/agent.conf" to UNREADABLE_AUTHORITY,
          "https://ops:$SECRET#$SECRET@config.example/agent.conf" to UNREADABLE_AUTHORITY,
        ).map { (url, reason) -> loadFailure(url) to reason }

      assertSoftly {
        refusals.forEach { (load, reason) ->
          load.error.formattedMessage shouldContain "https://***@config.example/agent.conf isn't a valid URL: $reason"
          load.lines.forEach { it shouldNotContain SECRET }
        }
      }
    }

    // The URL class reads a password that begins with digits and a '/' as a port and a path, so the fetch goes to the
    // user name as a host, and the JDK's message and Typesafe's name the URL with the rest of the password in it.
    "a config URL whose password the URL class reads as a port and a path should fail without the password" {
      serving({ get("{...}") { call.respond(HttpStatusCode.Unauthorized) } }) { port ->
        val load = loadFailure("http://$LOOPBACK_HOST:$port/$SECRET@config.example/agent.conf?token=$TOKEN")

        assertSoftly {
          load.error.formattedMessage shouldContain
            "Unable to load configuration from http://***@config.example/agent.conf?token=***: IOException"
          load.error.formattedMessage shouldContain "HTTP response code: 401"
          load.lines.forEach { line ->
            line shouldNotContain SECRET
            line shouldNotContain TOKEN
          }
        }
      }
    }

    // The same URL, whose config loads but holds a setting the agent rejects: Typesafe names the setting by its origin,
    // the URL as the URL class wrote it, and the redaction alone, which ends the user info at the '/', left the rest of
    // the password in the ConfigLoadException an embedded agent threw and the line it logged.
    "a config URL whose config fails validation should fail without the password" {
      serving({ get("{...}") { call.respondText("agent { scrapeTimeoutSecs = soon }") } }) { port ->
        val load = loadFailure("http://$LOOPBACK_HOST:$port/$SECRET@config.example/agent.conf?token=$TOKEN")

        assertSoftly {
          load.error.formattedMessage shouldContain
            "Invalid configuration: http://***@config.example/agent.conf?token=***: 1: scrapeTimeoutSecs"
          load.lines.forEach { line ->
            line shouldNotContain SECRET
            line shouldNotContain TOKEN
          }
        }
      }
    }

    // A standalone process fails in its entry point, which doesn't know the config's name and can only redact, so its
    // options show a failure's messages first, as an embedded agent's do: its last line before it exited named the
    // URL with the password past a '/' unmasked
    "a standalone process's config URL whose config fails validation should fail without the password" {
      serving({ get("{...}") { call.respondText("agent { scrapeTimeoutSecs = soon }") } }) { port ->
        val url = "http://$LOOPBACK_HOST:$port/$SECRET@config.example/agent.conf?token=$TOKEN"
        val failure = shouldThrow<ConfigException> { agentOptions(["-c", url], exitOnMissingConfig = true) }
        val messages = failure.causeChain().map { it.message.orEmpty() }

        assertSoftly {
          failure.message.orEmpty() shouldContain
            "http://***@config.example/agent.conf?token=***: 1: scrapeTimeoutSecs"
          messages.forEach { message ->
            message shouldNotContain SECRET
            message shouldNotContain TOKEN
          }
        }
      }
    }

    // One with nothing to show otherwise, as a config file's, is thrown as Typesafe threw it
    "a standalone process's config file that fails validation should fail with Typesafe's own exception" {
      val file = File.createTempFile("agent", ".conf").apply { deleteOnExit() }
      file.writeText("agent { scrapeTimeoutSecs = soon }")

      shouldThrow<ConfigException.WrongType> { agentOptions(["-c", file.path], exitOnMissingConfig = true) }
    }

    // Masked from "://" to the last '@', wherever a parse would end the user info, so a URL with an '@' in its path or
    // query is masked to there too
    "a config URL should be shown masked from its :// to its last @, with its query's values" {
      assertSoftly {
        ConfigUrlHandler.shownUrl("https://ops:a/b?c#d e\\f@config.example/agent.conf?token=x#top") shouldBe
          "https://***@config.example/agent.conf?token=***#top"
        ConfigUrlHandler.shownUrl("https://ops@config.example/agent.conf") shouldBe
          "https://***@config.example/agent.conf"
        ConfigUrlHandler.shownUrl("https://config.example/agent.conf?token=x") shouldBe
          "https://config.example/agent.conf?token=***"
        ConfigUrlHandler.shownUrl("https://config.example/@team/agent.conf") shouldBe "https://***@team/agent.conf"
      }
    }

    // What the plain HTTP warning reads, to say the credentials go in the clear: the user info the handler sends, not
    // the '@' the masking stops at
    "a config URL should send credentials only for user info the handler reads" {
      assertSoftly {
        ConfigUrlHandler.sendsCredentials("http://ops:$SECRET@config.example/agent.conf").shouldBeTrue()
        ConfigUrlHandler.sendsCredentials("http://ops@config.example/agent.conf").shouldBeTrue()
        ConfigUrlHandler.sendsCredentials("http://config.example/agent.conf").shouldBeFalse()
        ConfigUrlHandler.sendsCredentials("http://config.example/agent.conf?owner=ops@example.com").shouldBeFalse()
        // Refused, so never fetched
        ConfigUrlHandler.sendsCredentials("http://ops:$SECRET $SECRET@config.example/agent.conf").shouldBeFalse()
      }
    }
  }

  // How loading the config at [url] failed: the one ERROR it logged, and every line it logged, each exception's message
  // in what it logged included, with each message of the ConfigLoadException it threw
  private fun loadFailure(url: String): LoadFailure {
    var failure: Throwable? = null
    val events =
      captureLogs<BaseOptions> {
        failure = runCatching { agentOptions(["-c", url], exitOnMissingConfig = false) }.exceptionOrNull()
      }
    val thrown = failure.shouldBeInstanceOf<ConfigLoadException>().causeChain().map { it.message.orEmpty() }
    return LoadFailure(events.single { it.level == Level.ERROR }, events.flatMap(::loggedLines) + thrown)
  }

  private class LoadFailure(
    val error: ILoggingEvent,
    val lines: List<String>,
  )

  // The agent name an embedded agent's options read from the config at [url]
  private fun loadAgentName(url: String): String =
    agentOptions(["-c", url], exitOnMissingConfig = false).configVals.agent.name

  // An event's line and each message of the exception it logged
  private fun loggedLines(event: ILoggingEvent): List<String> =
    listOf(event.formattedMessage) + generateSequence(event.throwableProxy) { it.cause }.map { it.message.orEmpty() }

  // What parsing [url] through [handler] throws, or null, failing the spec if it takes longer than PARSE_LIMIT, as a
  // fetch with no limit of its own would; the server's closing its connections then ends the fetch
  private fun parseWithin(
    handler: ConfigUrlHandler,
    url: String,
  ): Throwable? = parsedTogether(handler to url).single().failure

  // Each of [fetches], a URL parsed through a handler, run at once, failing the spec if one takes longer than
  // PARSE_LIMIT_SECS
  private fun parsedTogether(vararg fetches: Pair<ConfigUrlHandler, String>): List<Parsed> {
    val executor = Executors.newFixedThreadPool(fetches.size)
    try {
      return fetches
        .map { (handler, url) ->
          executor.submit<Parsed> {
            val started = System.nanoTime()
            val failure = runCatching { ConfigFactory.parseURL(handler.urlOf(url)) }.exceptionOrNull()
            Parsed(failure, (System.nanoTime() - started) / NANOS_PER_MILLI)
          }
        }.map { it.get(PARSE_LIMIT_SECS, TimeUnit.SECONDS) }
    } finally {
      executor.shutdown()
    }
  }

  // What a parse threw, or null, and how long it took
  private class Parsed(
    val failure: Throwable?,
    val elapsedMillis: Long,
  )

  // A connection whose body is what [body] gives, in place of a JDK one, which can't be made to fail as a case needs;
  // disconnecting it runs [onDisconnect]
  private class FakeConnection(
    url: URL,
    private val onDisconnect: () -> Unit = {},
    private val body: () -> InputStream,
  ) : HttpURLConnection(url) {
    override fun connect() = Unit

    override fun disconnect() = onDisconnect()

    override fun usingProxy() = false

    override fun getInputStream(): InputStream = body()
  }

  companion object {
    private const val SECRET = "s3cret-config-pw"
    private const val TOKEN = "s3cret-config-token"
    private const val NONE = "none"
    private const val PARSE_LIMIT_SECS = 10L
    private const val MIB = 1024 * 1024

    private fun basic(credentials: String) = "Basic " + Base64.getEncoder().encodeToString(credentials.toByteArray())

    // Serves an agent named [name] at /agent.conf, keeping each request's Authorization header, or NONE, in [seen]
    private fun Routing.agentConf(
      seen: AtomicReference<String>,
      name: String = "fetched",
    ) {
      get("/agent.conf") {
        seen.set(call.request.headers[HttpHeaders.Authorization] ?: NONE)
        call.respondText("agent { name = $name }")
      }
    }

    // Answers only a request with ops's credentials, as a server that requires Basic auth does
    private suspend fun RoutingContext.withAuth(answer: suspend () -> Unit) {
      if (call.request.headers[HttpHeaders.Authorization] == basic("ops:$SECRET"))
        answer()
      else
        call.respond(HttpStatusCode.Unauthorized)
    }

    // Sends [head] and then nothing, leaving the socket open
    private fun stalling(head: String): (Socket) -> Unit =
      { socket ->
        socket.getOutputStream().apply {
          write(head.toByteArray())
          flush()
        }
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

    // A response's headers, giving a length, and the start of the body it gives
    private const val LENGTH_STALL = "HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\n# abc"

    // A response's headers, sending the body in chunks, and its first chunk
    private const val CHUNKED_STALL = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\n# abc\r\n"

    // A response's headers, sending the body in chunks, and the start of its first chunk's size line, whose extension
    // the drip goes on with
    private const val CHUNK_EXTENSION_DRIP = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5;"

    private const val STILL_ARRIVING_300 = "SocketTimeoutException: The config was still arriving after 300ms"
    private const val UNREACHED_URL = "http://config.example/agent.conf"
    private const val UNREADABLE_AUTHORITY = "its host or port can't be read"

    // Room for a loaded runner, still under the 5 s read timeout the stalled fetches would otherwise end at
    private val SLACK = 3.seconds
    private const val INTERRUPT_AFTER_MILLIS = 200L
    private const val DRIP_MILLIS = 50L
    private const val NANOS_PER_MILLI = 1_000_000L
  }
}

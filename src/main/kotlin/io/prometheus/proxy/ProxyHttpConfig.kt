package io.prometheus.proxy

import com.pambrose.common.util.simpleClassName
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.ktor.http.ContentType.Text
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpStatusCode.Companion.NotFound
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.http.toHttpDate
import io.ktor.http.withCharset
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.calllogging.CallLoggingConfig
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.compression.CompressionConfig
import io.ktor.server.plugins.compression.deflate
import io.ktor.server.plugins.compression.gzip
import io.ktor.server.plugins.compression.minimumSize
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.plugins.statuspages.StatusPagesConfig
import io.ktor.server.request.ApplicationRequest
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.util.cio.ChannelIOException
import io.ktor.util.date.GMTDate
import io.prometheus.Proxy
import io.prometheus.common.AgentValues.shownMessage
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.ShownThrowable
import io.prometheus.common.summary
import kotlinx.coroutines.CancellationException
import org.slf4j.event.Level

internal object ProxyHttpConfig {
  private val logger = logger {}

  fun Application.configureKtorServer(
    proxy: Proxy,
    isTestMode: Boolean,
  ) = configureKtorServer(!isTestMode && proxy.options.configVals.proxy.http.requestLoggingEnabled)

  fun Application.configureKtorServer(isLoggingEnabled: Boolean = true) {
    install(DateHeader)

    if (isLoggingEnabled)
      install(CallLogging) {
        configureCallLogging()
      }

    install(Compression) {
      configureCompression()
    }

    install(StatusPages) {
      configureStatusPages()
    }

    install(HttpRequestLifecycle) {
      cancelCallOnClose = true
    }
  }

  // The Date every response should carry (RFC 9110), and nothing else: Ktor's DefaultHeaders always adds a Server
  // header naming Ktor and its version too, which a client has no use for and a scanner reads as the server's version.
  private val DateHeader =
    createApplicationPlugin("DateHeader") {
      onCallRespond { call ->
        if (!call.response.headers.contains(HttpHeaders.Date))
          call.response.header(HttpHeaders.Date, GMTDate().toHttpDate())
      }
    }

  fun CallLoggingConfig.configureCallLogging() {
    // Log per-request call lines at DEBUG, not INFO. A proxy fronting many targets is scraped every
    // few seconds per path, so INFO here produces a continuous stream that buries real WARN/ERROR
    // events at the default INFO root level. Operators can opt back in by lowering the root level.
    level = Level.DEBUG
    filter { call -> call.request.path().startsWith("/") }
    format { call -> getFormattedLog(call) }
  }

  // The client is named by its address as the socket gives it, never remoteHost, whose name a reverse DNS lookup finds
  // on the call's own thread, as long as the resolver takes, for every connection a client opens (December 16 review,
  // #13).
  fun getFormattedLog(call: ApplicationCall) =
    call.run {
      val client = shownValue(request.origin.remoteAddress)
      when (val status = response.status()) {
        HttpStatusCode.Found -> {
          val logMsg = request.shown()
          "$status: $logMsg -> ${response.headers[HttpHeaders.Location]} - $client"
        }

        else -> {
          "$status: ${request.shown()} - $client"
        }
      }
    }

  // The request as a log line shows it: its method and path, as Ktor's toLogString() gives them, each cut and escaped,
  // as the scrape route logs a path. CIO passes control characters other than whitespace in both, so a client could
  // otherwise forge lines in the log (November 26 #42).
  private fun ApplicationRequest.shown() = "${shownValue(httpMethod.value)} - ${ProxyPathManager.shownPath(path())}"

  fun CompressionConfig.configureCompression() {
    gzip {
      priority = 10.0
      minimumSize(1024)
    }
    deflate {
      priority = 1.0
      minimumSize(1024)
    }
  }

  fun StatusPagesConfig.configureStatusPages() {
    // A client that disconnects -- as Prometheus does when a scrape outlives its timeout -- ends its call in one of two
    // routine ways: HttpRequestLifecycle cancels it (CancellationException), or a write to the closed connection fails
    // (ChannelIOException). The scrape is already recorded as client_cancelled, and there is no one to answer.
    exception<CancellationException> { call, cause -> logClientGone(call, cause) }
    exception<ChannelIOException> { call, cause -> logClientGone(call, cause) }

    // A request Ktor can't read, such as one with a malformed percent-escape: the client's fault, so a 400, logged at
    // DEBUG with its message shown, since that carries the raw request target (December 4 audit, #13).
    exception<BadRequestException> { call, cause ->
      logger.debug { "Refused a bad request: ${shownMessage(cause.message)}" }
      call.respond(HttpStatusCode.BadRequest)
    }

    // Catch all
    exception<Throwable> { call, cause -> respondToUncaught(call, cause) }

    // The status line as plain text, for a 404 with nothing to say: an unknown route, or a scrape of a path no agent
    // registered, whose results carry no body. A 404 a route gave a body of its own keeps it: the dashboards' Scrape
    // now says there why it refused, which the status line used to replace, since the handler runs for every 404.
    status(NotFound) { code ->
      if (!content.hasBody)
        call.respond(TextContent("${code.value} ${code.description}", Text.Plain.withCharset(Charsets.UTF_8), code))
    }
  }

  // A call's failure no other handler took: a 500, logged at WARN with the message shown, as it can carry a client's
  // text (December 4 audit, #13). A JVM Error, such as an OutOfMemoryError, is rethrown, as the agent rethrows one,
  // rather than answered by a process that may no longer work (#38).
  internal suspend fun respondToUncaught(
    call: ApplicationCall,
    cause: Throwable,
  ) {
    if (cause is VirtualMachineError)
      throw cause
    logger.warn(ShownThrowable.of(cause)) { "Throwable caught: ${cause.simpleClassName}" }
    call.respond(HttpStatusCode.InternalServerError)
  }

  // Whether a response carries a body: none for a bare status or an empty one, and one, to be safe, whenever its length
  // isn't known, as a streamed body's isn't.
  private val OutgoingContent.hasBody: Boolean
    get() = this !is OutgoingContent.NoContent && contentLength != 0L

  private fun logClientGone(
    call: ApplicationCall,
    cause: Throwable,
  ) {
    // The dashboards' servers install this too; the path is shown cut and escaped, as in the call log
    logger.debug {
      "Call to ${ProxyPathManager.shownPath(call.request.path())} ended by the client: ${cause.summary(" - ")}"
    }
  }
}

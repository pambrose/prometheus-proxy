package io.prometheus.proxy

import com.pambrose.common.util.simpleClassName
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.ktor.http.ContentType.Text
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpStatusCode.Companion.NotFound
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.http.toHttpDate
import io.ktor.http.withCharset
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.PipelineCall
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
import io.ktor.util.AttributeKey
import io.ktor.util.cio.ChannelIOException
import io.ktor.util.date.GMTDate
import io.ktor.util.pipeline.PipelineInterceptor
import io.ktor.util.pipeline.PipelinePhase
import io.ktor.utils.io.ClosedByteChannelException
import io.ktor.utils.io.ConnectionClosedException
import io.prometheus.Proxy
import io.prometheus.common.AgentValues.shownMessage
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.ShownThrowable
import io.prometheus.common.Utils.causeChain
import io.prometheus.common.summary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import java.io.IOException

internal object ProxyHttpConfig {
  private val logger = logger {}

  // The logger of the scrape port's request lines, which the Production page names
  internal const val REQUEST_LOGGER = "io.prometheus.proxy.RequestLog"

  fun Application.configureKtorServer(
    proxy: Proxy,
    isTestMode: Boolean,
  ) = configureKtorServer(!isTestMode && proxy.options.configVals.proxy.http.requestLoggingEnabled)

  fun Application.configureKtorServer(isLoggingEnabled: Boolean = true) {
    endCallsOfGoneClients()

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
    logFailuresOfGoneClients()

    install(HttpRequestLifecycle) {
      cancelCallOnClose = true
    }
  }

  // Ends a call whose client has left, for which HttpRequestLifecycle cancelled it, as there is no one to answer. Left
  // to go on, the cancellation had Ktor answer the call, which failed as well, since the call was cancelled, and logged
  // an ERROR with a stack trace, one for every scrape Prometheus gave up on.
  //
  // Called before the call log and StatusPages are installed, so it goes around them: both run the route in a
  // coroutineScope, which throws the cancellation whatever the route's own end was. Anything but the client's
  // cancellation goes on.
  private fun Application.endCallsOfGoneClients() {
    interceptBeforeSetup("EndCallsOfGoneClients") {
      try {
        proceed()
      } catch (e: CancellationException) {
        if (!context.isClientGone)
          throw e
        // Or Ktor goes on to the phases after the route's, and answers a call nothing has answered with a 404
        finish()
      }
    }
  }

  // Logs what a route threw as its client left. Called once StatusPages is installed, so it's inside it, and sees the
  // route's failure itself: with the call log on, StatusPages and Ktor handle a failure in a withContext, which in a
  // cancelled call throws the cancellation in the failure's place, and a real one would be logged nowhere. A JVM Error
  // goes on after that, as respondToUncaught has it do.
  @Suppress("TooGenericExceptionCaught")
  private fun Application.logFailuresOfGoneClients() {
    interceptBeforeSetup("LogFailuresOfGoneClients") {
      try {
        proceed()
      } catch (e: Throwable) {
        if (!context.isClientGone)
          throw e
        if (e is VirtualMachineError) {
          logger.error(ShownThrowable.of(e)) { "Throwable caught: ${e.simpleClassName}" }
          throw e
        }
        when {
          e.isClientLeaving -> logClientGone(context, e)
          e is BadRequestException -> logBadRequest(e)
          else -> logUncaught(e)
        }
        finish()
      }
    }
  }

  // Runs [block] around each call, inside what already goes around it before Ktor's first phase, Setup, as each plugin
  // that handles failures does.
  private fun Application.interceptBeforeSetup(
    name: String,
    block: PipelineInterceptor<Unit, PipelineCall>,
  ) {
    val phase = PipelinePhase(name)
    insertPhaseBefore(ApplicationCallPipeline.Setup, phase)
    intercept(phase, block)
  }

  // Whether the call was cancelled because its client closed the connection, which HttpRequestLifecycle gives as the
  // cancellation's cause.
  private val PipelineCall.isClientGone: Boolean
    get() {
      val cancelledBy = runCatching { coroutineContext.ensureActive() }.exceptionOrNull()
      return cancelledBy?.causeChain().orEmpty().any { it is ConnectionClosedException }
    }

  // Whether a call's failure is only its client leaving: the call's cancellation, or a write to the closed connection,
  // which fails with a ChannelIOException, or, for a compressed response, a ClosedByteChannelException. A failure of
  // the response's own closes its channel too, and is a cause then.
  private val Throwable.isClientLeaving: Boolean
    get() =
      (this is CancellationException || this is ChannelIOException || this is ClosedByteChannelException) &&
        causeChain().all { it is CancellationException || it is IOException }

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
    // events at the default INFO level. proxy.logLevel, which sets the io.prometheus loggers, shows
    // them at debug or trace, so they don't go to Ktor's logger, the default, which it doesn't set.
    logger = LoggerFactory.getLogger(REQUEST_LOGGER)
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
    // (ChannelIOException, or ClosedByteChannelException for a compressed response). The scrape is already recorded,
    // and there is no one to answer. logFailuresOfGoneClients takes a call the client's leaving has cancelled first, so
    // the second is mostly from a client HttpRequestLifecycle doesn't watch, whose request said Connection: close.
    exception<CancellationException> { call, cause -> logClientGone(call, cause) }
    exception<ChannelIOException> { call, cause -> logClientGone(call, cause) }
    exception<ClosedByteChannelException> { call, cause ->
      if (cause.isClientLeaving) logClientGone(call, cause) else respondToUncaught(call, cause)
    }

    exception<BadRequestException> { call, cause ->
      logBadRequest(cause)
      call.respond(HttpStatusCode.BadRequest)
    }

    // Catch all
    exception<Throwable> { call, cause -> respondToUncaught(call, cause) }

    // The status line as plain text, for a 404 with nothing to say: an unknown route, or a scrape of a path no agent
    // registered, whose results carry no body. A 404 a route gave a body of its own keeps it: the dashboards' Scrape
    // now says there why it refused, which the status line used to replace, since the handler runs for every 404. A
    // HEAD's 404 gets no text, as HTTP allows its answer no body: a client takes one for the start of the next answer.
    status(NotFound) { code ->
      if (!content.hasBody && call.request.httpMethod != HttpMethod.Head)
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
    logUncaught(cause)
    call.respond(HttpStatusCode.InternalServerError)
  }

  // A request Ktor can't read, such as one with a malformed percent-escape: the client's fault, so a 400, logged at
  // DEBUG with its message shown, since that carries the raw request target (December 4 audit, #13).
  private fun logBadRequest(cause: BadRequestException) {
    logger.debug { "Refused a bad request: ${shownMessage(cause.message)}" }
  }

  private fun logUncaught(cause: Throwable) {
    logger.warn(ShownThrowable.of(cause)) { "Throwable caught: ${cause.simpleClassName}" }
  }

  // Whether a response carries a body: none for a bare status or an empty one, and one, to be safe, whenever its length
  // isn't known, as a streamed body's isn't.
  private val OutgoingContent.hasBody: Boolean
    get() = this !is OutgoingContent.NoContent && contentLength != 0L

  // Set on a call once its client's leaving is logged. With the call log off, StatusPages handles the cancellation of a
  // call logFailuresOfGoneClients has already logged.
  private val ClientGoneLogged = AttributeKey<Unit>("ClientGoneLogged")

  private fun logClientGone(
    call: ApplicationCall,
    cause: Throwable,
  ) {
    if (ClientGoneLogged in call.attributes)
      return
    call.attributes.put(ClientGoneLogged, Unit)
    // The dashboards' servers install this too; the path is shown cut and escaped, as in the call log
    logger.debug {
      "Call to ${ProxyPathManager.shownPath(call.request.path())} ended by the client: ${cause.summary(" - ")}"
    }
  }
}

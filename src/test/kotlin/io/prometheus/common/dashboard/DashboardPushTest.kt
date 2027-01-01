@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common.dashboard

import ch.qos.logback.classic.Level
import com.pambrose.common.util.runCatchingCancellable
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.basicAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.routing.Route
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.mockk.coEvery
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.TestPorts
import io.prometheus.common.captureLogs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.slf4j.Logger
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * [DashboardServer]'s push loop, against a site the spec stands in for, with no proxy or agent: a change pushes to
 * every page at once, a collect that throws doesn't end the loop or close a page, a Log out closes only its own pages
 * and one naming no session wakes nothing, a script's Basic login keeps its socket open, a page that has stopped
 * reading holds up no other page's pushes, and is closed, its slot given up, once its buffer is full, and so is one
 * whose browser answers no ping, with nothing logged as a failure.
 *
 * Every server but the last case's ticks once an hour, so a frame a case waits for can come only from the wake it
 * tests, and a case waits [PATIENCE] for it, failing within seconds when nothing wakes the loop. The pages served by a
 * real proxy and agent are `ProxyWebDashboardTest`'s, `ProxyWebDashboardLoginTest`'s, and `AgentWebDashboardTest`'s.
 */
class DashboardPushTest : StringSpec() {
  // A site the spec stands in for. Its snapshot is its collect's number, each collect is announced on [attempts], and
  // the next [failures] collects throw. Each render is announced on [renders] and kept in [rendered], by the view it
  // was for, and the next [renderFailures] renders throw. A frame names its snapshot, and the view it was for when the
  // page has said. A page showing BIG is sent one frame larger than every buffer between the server and the page, and
  // small ones after it, so a page that never reads stalls its socket's writer for good. A page on STALLED_ROUTE shows
  // the view its route names from the start, as a relayed agent's page shows its agent.
  private class CountingSite : DashboardSite<String, Int, String> {
    val changeFlow = MutableSharedFlow<Unit>()
    override val changes: Flow<Any?> = changeFlow

    override val outsidePages: Set<String> = []

    override val home: String? = null

    private val collects = AtomicInt(0)
    private val attempts = Channel<Int>(Channel.UNLIMITED)

    @Volatile
    var failures = 0

    private val renders = Channel<String?>(Channel.UNLIMITED)
    val rendered: MutableList<String?> = Collections.synchronizedList(mutableListOf())

    @Volatile
    var renderFailures = 0

    // Rendered for a page showing BIG, and queued for it: a push after it knows the send went through.
    val bigRendered = CompletableDeferred<Unit>()
    val bigQueued = CompletableDeferred<Unit>()

    val collectCount: Int get() = collects.load()

    suspend fun nextAttempt(): Int = withTimeout(PATIENCE) { attempts.receive() }

    // The view of the next render, within PATIENCE.
    suspend fun nextRender(): String? = withTimeout(PATIENCE) { renders.receive() }

    override suspend fun collect(): Int {
      val attempt = collects.incrementAndFetch()
      attempts.send(attempt)
      if (failures > 0) {
        failures -= 1
        error("Collect $attempt failed")
      }
      return attempt
    }

    override fun Route.pages(server: DashboardServer<String, Int, String>) = Unit

    override val eventPaths: List<String> = [STALLED_ROUTE]

    override val quietPaths: Set<String> = []

    override val targetedChanges: Flow<(String) -> Boolean> = emptyFlow()

    override fun initialView(parameters: Parameters): String? = parameters["view"]

    override fun parseView(
      message: String,
      parameters: Parameters,
    ) = message

    // A view's message count follows its #, as in a#2, the view a.
    override fun unstamped(view: String): Any = view.substringBefore('#')

    override fun viewsChanged(views: List<String?>) = Unit

    override fun frame(
      snapshot: Int,
      view: String?,
      sent: String?,
      routeBase: String,
    ): DashboardFrame<String> {
      rendered += view
      renders.trySend(view)
      if (renderFailures > 0) {
        renderFailures -= 1
        error("Render of snapshot $snapshot failed")
      }
      if (view == BIG && sent == null)
        return DashboardFrame(BIG_FRAME, BIG).also { bigRendered.complete(Unit) }
      if (view == BIG)
        bigQueued.complete(Unit)
      return DashboardFrame(if (view == null) "snapshot $snapshot" else "snapshot $snapshot for $view", sent)
    }
  }

  // One case's server, its site and sessions, and a client that follows no redirect.
  private class Fixture(
    val port: Int,
    val server: DashboardServer<String, Int, String>,
    val site: CountingSite,
    val logins: DashboardSessions,
    val client: HttpClient,
  ) {
    val base = "http://$LOOPBACK_HOST:$port"
    val pages = mutableListOf<DefaultClientWebSocketSession>()
    private val cookie = DashboardServer.cookieName(ROLE, port)

    private fun HttpRequestBuilder.session(token: String?) {
      token?.also { header(HttpHeaders.Cookie, "$cookie=$it") }
    }

    // Waits until the server answers through its routes: an engine still installing them answers everything with 404.
    suspend fun awaitServing() =
      withTimeout(STARTUP_PATIENCE) {
        while (runCatchingCancellable { client.get("$base/dashboard/session").status }.getOrNull() !in SERVING) {
          delay(20.milliseconds)
        }
      }

    // A page's socket, with [token]'s login when there is one, and a script's Basic login as well when [basicLogin].
    suspend fun page(
      token: String? = null,
      basicLogin: Boolean = false,
    ): DefaultClientWebSocketSession =
      client
        .webSocketSession("ws://$LOOPBACK_HOST:$port/dashboard/events") {
          session(token)
          if (basicLogin) basicAuth(USERNAME, PASSWORD)
        }.also { pages += it }

    suspend fun logOut(token: String?): HttpStatusCode = client.post("$base/dashboard/logout") { session(token) }.status

    // One of the site's changes, once the server watches them: the flow keeps none for a later subscriber.
    suspend fun change() {
      site.changeFlow.subscriptionCount.first { it > 0 }
      site.changeFlow.emit(Unit)
    }

    // A page's socket, with [token]'s login when there is one, that shows BIG from the start and never reads. Its
    // receive buffer is a kilobyte, and BIG's frame is larger than every buffer between, so the server's writer for it
    // stalls for good. Returns once that frame is queued for it. BIG is named by the page's route, not a message, so
    // its frame is the session's first, which the outbox takes whatever its size: said in a message, it could find a
    // tick's frame, or the socket's first, still waiting there, and the outbox refuses a frame past its MAX_CHARS while
    // another waits, which ended the session before the frame went.
    suspend fun stalledPage(token: String?): Socket {
      // Set before connecting, so the window it offers is that small from the start.
      val socket =
        Socket().apply {
          receiveBufferSize = STALLED_RECEIVE_BUFFER_BYTES
          soTimeout = HANDSHAKE_TIMEOUT_MILLIS
        }
      socket.connect(InetSocketAddress(LOOPBACK_HOST, port), HANDSHAKE_TIMEOUT_MILLIS)
      try {
        socket.handshake(STALLED_PAGE, token?.let { "$cookie=$it" })
        withTimeout(PATIENCE) { site.bigRendered.await() }
        // The next push to the page renders after the big frame's send, which is then behind it.
        change()
        withTimeout(PATIENCE) { site.bigQueued.await() }
      } catch (e: Throwable) {
        socket.close()
        throw e
      }
      return socket
    }

    // A page's socket whose browser has gone without closing it, as a laptop that sleeps does: it takes what it's sent,
    // and answers nothing, a ping included.
    fun silentPage(): Socket =
      Socket(LOOPBACK_HOST, port).apply {
        soTimeout = HANDSHAKE_TIMEOUT_MILLIS
        handshake(PAGE, cookieValue = null)
      }

    // Opens the WebSocket at [path], reading the server's answer up to its blank line and no further.
    private fun Socket.handshake(
      path: String,
      cookieValue: String?,
    ) {
      val request =
        buildString {
          append("GET $path HTTP/1.1\r\n")
          append("Host: $LOOPBACK_HOST:$port\r\n")
          append("Upgrade: websocket\r\nConnection: Upgrade\r\n")
          append("Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n")
          cookieValue?.also { append("Cookie: $it\r\n") }
          append("\r\n")
        }
      getOutputStream().apply {
        write(request.toByteArray())
        flush()
      }
      val answer = StringBuilder()
      while (!answer.endsWith("\r\n\r\n")) {
        val byte = getInputStream().read()
        check(byte >= 0) { "The server closed the socket during the handshake: $answer" }
        answer.append(byte.toChar())
      }
      answer.toString() shouldStartWith "HTTP/1.1 101"
    }
  }

  // A server with a login when [login], a site, and a client, for [block]; all stopped after it.
  private suspend fun withServer(
    port: Int,
    refresh: Duration = 1.hours,
    login: Boolean = false,
    logins: DashboardSessions = DashboardSessions(),
    maxSessions: Int = 10,
    pingInterval: Duration = 15.seconds,
    block: suspend Fixture.() -> Unit,
  ) {
    val site = CountingSite()
    val settings =
      DashboardSettings(
        role = ROLE,
        host = LOOPBACK_HOST,
        port = port,
        path = "dashboard",
        refreshInterval = refresh,
        maxSessions = maxSessions,
        allowedOrigins = [],
        allowedHosts = [],
        framing = Framing.NONE,
        login = if (login) DashboardLogin(USERNAME, PASSWORD) else null,
        loginHeading = "Push test",
      )
    val server = DashboardServer(settings, site, logins, pingInterval = pingInterval)
    val client =
      HttpClient(CIO) {
        install(WebSockets)
        followRedirects = false
      }
    server.start()
    val fixture = Fixture(port, server, site, logins, client)
    try {
      fixture.awaitServing()
      fixture.block()
    } finally {
      fixture.pages.forEach { runCatching { it.cancel() } }
      client.close()
      server.stop()
    }
  }

  init {
    // A change, such as an agent connecting, reaches every open page at once, collected afresh. The hour's tick can't
    // bring it.
    "a change should push a fresh snapshot to every open page at once, not at the next tick" {
      withServer(TestPorts.DASHBOARD_PUSH_CHANGE_PORT) {
        val open = [page(), page()]
        open.forEach { it.nextText() shouldBe "snapshot 1" }

        change()

        open.forEach { it.nextText() shouldBe "snapshot 2" }
      }
    }

    // A collect that threw ended the loop for good, printed to stderr: no page got another push until a restart, and
    // each kept showing live.
    "a collect that throws should be logged once at ERROR, and the loop should push at its next wake" {
      withServer(TestPorts.DASHBOARD_PUSH_COLLECT_FAILURE_PORT) {
        val page = page()
        page.nextText() shouldBe "snapshot 1"
        site.nextAttempt() shouldBe 1

        val logged =
          captureLogs("io.prometheus.common.dashboard") {
            site.failures = 2
            change()
            site.nextAttempt() shouldBe 2
            change()
            site.nextAttempt() shouldBe 3
            change()
            page.nextText() shouldBe "snapshot 4"
          }

        val errors = logged.filter { it.level == Level.ERROR }
        errors.size shouldBe 1
        errors.single().formattedMessage shouldContain "Failed to collect the proxy dashboard's snapshot"
      }
    }

    // The push loop's collect, and a targeted change's push, skip a collect that throws, but a socket's first push and
    // its messages' pushes didn't: Ktor closed the socket and logged it at ERROR, at every reconnect, for as long as
    // collects failed (December 16 review, #60).
    "a collect that throws should cost a page's own push alone, its socket kept for the loop's next good collect" {
      withServer(TestPorts.DASHBOARD_PUSH_COLLECT_PAGE_PORT) {
        val reading = page()
        reading.nextText() shouldBe "snapshot 1"
        site.nextAttempt() shouldBe 1

        val logged =
          captureLogs(Logger.ROOT_LOGGER_NAME) {
            site.failures = 3
            // The loop's collect, whose failure it logs.
            change()
            site.nextAttempt() shouldBe 2
            // A page opening meanwhile, whose first push collects.
            val opening = page()
            site.nextAttempt() shouldBe 3
            // A page's message, whose push collects.
            reading.send(Frame.Text("a"))
            site.nextAttempt() shouldBe 4

            change()
            reading.nextText() shouldBe "snapshot 5 for a"
            opening.nextText() shouldBe "snapshot 5"
          }

        val errors = logged.filter { it.level == Level.ERROR }
        errors.size shouldBe 1
        errors.single().formattedMessage shouldContain "Failed to collect the proxy dashboard's snapshot"
        server.sessionsOpen shouldBe 2
      }
    }

    // A render that threw was logged at ERROR once for the page, and never again, however long it rendered fine in
    // between: a later fault, of any kind, went unlogged at every level.
    "a render that throws should be logged at ERROR once a run of failures, and the rest of the run at DEBUG" {
      withServer(TestPorts.DASHBOARD_PUSH_RENDER_FAILURE_PORT) {
        val page = page()
        page.nextText() shouldBe "snapshot 1"
        site.nextRender()

        val logged =
          captureLogs<DashboardServer<*, *, *>>(Level.DEBUG) {
            site.renderFailures = 1
            change()
            site.nextRender()
            change()
            site.nextRender()
            page.nextText() shouldBe "snapshot 3"

            site.renderFailures = 2
            repeat(2) {
              change()
              site.nextRender()
            }
            change()
            site.nextRender()
            page.nextText() shouldBe "snapshot 6"
          }

        logged.filter { it.level == Level.ERROR }.map { it.formattedMessage } shouldBe
          List(2) { "Failed to render a dashboard push" }
        logged.filter { it.formattedMessage.startsWith("Dashboard push failed to render again") }.size shouldBe 1
      }
    }

    // Each message on a page's socket rendered the page's whole frame and sent it at once, so a client sending tiny
    // messages in a loop had the process render as fast as it could send them. A message that changes nothing renders
    // nothing, and a burst renders its first at once and then at most once an interval, its latest last.
    "a page's message should render nothing when it changes nothing, and a burst at most once an interval" {
      withServer(TestPorts.DASHBOARD_PUSH_VIEW_BURST_PORT) {
        val page = page()
        page.nextText() shouldBe "snapshot 1"
        page.send(Frame.Text("a"))
        page.nextText() shouldBe "snapshot 1 for a"

        repeat(MESSAGE_BURST) { page.send(Frame.Text("a")) }
        page.send(Frame.Text("b"))
        var next = page.nextText()
        // Each a sent again is answered with no frame, but a blank message (below).
        while (next.isBlank()) next = page.nextText()
        next shouldBe "snapshot 1 for b"
        site.rendered.count { it == "a" } shouldBe 1

        (1..MESSAGE_BURST).forEach { page.send(Frame.Text("c$it")) }
        while (page.nextText() != "snapshot 1 for c$MESSAGE_BURST") {
          // A frame for a view the burst passed through; the latest's comes last.
        }
        site.rendered.count { it.orEmpty().startsWith("c") } shouldBeLessThan MESSAGE_BURST / 5
        site.collectCount shouldBe 1
      }
    }

    // Every message carries the page's count of messages, which the server stamps each frame with, so a message that
    // stepped the count changed the view and pushed: a page sending a#1, a#2, ... in a loop had the process render its
    // whole frame once an interval, unthrottled by "changes nothing". Such a message pushes nothing now, and the next
    // frame, whatever brings it, carries its count.
    "a message that changes only its count should render nothing, and the next frame should carry the count" {
      withServer(TestPorts.DASHBOARD_PUSH_VIEW_COUNT_PORT) {
        val page = page()
        page.nextText() shouldBe "snapshot 1"
        page.send(Frame.Text("a#1"))
        page.nextText() shouldBe "snapshot 1 for a#1"

        (2..MESSAGE_BURST).forEach { page.send(Frame.Text("a#$it")) }
        page.send(Frame.Text("b#${MESSAGE_BURST + 1}"))
        page.nextText() shouldBe "snapshot 1 for b#${MESSAGE_BURST + 1}"
        site.rendered.count { it.orEmpty().startsWith("a#") } shouldBe 1

        // A change the server may take before the message it follows: each brings a frame, until one for the count.
        val counted = "b#${MESSAGE_BURST + 2}"
        page.send(Frame.Text(counted))
        withTimeout(PATIENCE) {
          do {
            change()
          } while (!page.nextText().endsWith(" for $counted"))
        }
      }
    }

    // A page that has heard nothing for a while sends its last message again (checkQuiet in dashboard.js), to learn
    // whether its socket still works: a firewall that has forgotten the connection drops both ways' packets, closing
    // nothing. The answer is no frame, so a page that asks in a loop has nothing rendered.
    "a page's last message, sent again, should be answered with a blank one, and render nothing" {
      withServer(TestPorts.DASHBOARD_PUSH_SAME_MESSAGE_PORT) {
        val page = page()
        page.nextText() shouldBe "snapshot 1"
        page.send(Frame.Text("a#1"))
        page.nextText() shouldBe "snapshot 1 for a#1"

        repeat(2) {
          page.send(Frame.Text("a#1"))
          page.nextText() shouldBe " "
        }
        // One that changes the count alone is another message, which a frame follows when there's one to send.
        page.send(Frame.Text("a#2"))
        page.send(Frame.Text("a#2"))
        page.nextText() shouldBe " "
        site.rendered.filterNotNull() shouldBe ["a#1"]
      }
    }

    // Log out needs no login. It woke the push loop whatever it named, so anyone who could reach the port could make
    // the dashboard collect a snapshot and push to every page once per request.
    "a Log out naming no session should cost nothing, and one naming a session should close its pages and only its" {
      withServer(TestPorts.DASHBOARD_PUSH_LOGOUT_PORT, login = true) {
        val staying = page(logins.create())
        val leavingLogin = logins.create()
        val leaving = page(leavingLogin)
        [staying, leaving].forEach { it.nextText() shouldBe "snapshot 1" }

        repeat(LOGOUT_FLOOD) { logOut(if (it % 2 == 0) null else "never-issued") shouldBe HttpStatusCode.SeeOther }
        logOut(leavingLogin) shouldBe HttpStatusCode.SeeOther

        leaving.closedWith() shouldBe CloseReason.Codes.VIOLATED_POLICY
        server.sessionsOpen shouldBe 1
        // Neither the flood nor the Log out collected, or pushed to the page that stays, which still gets a change.
        site.collectCount shouldBe 1
        staying.incoming.tryReceive().getOrNull().shouldBeNull()
        change()
        staying.nextText() shouldBe "snapshot 2"
      }
    }

    // Closing a page waited, in Ktor's flush, for every frame queued ahead of the close to be written, which for a page
    // that has stopped reading is for as long as its TCP connection lives: every other page froze, still showing live.
    "a Log out of a page that has stopped reading should hold up no other page's pushes" {
      withServer(TestPorts.DASHBOARD_PUSH_STALLED_LOGOUT_PORT, login = true) {
        val stalledLogin = logins.create()
        stalledPage(stalledLogin).use {
          val reader = page(logins.create())
          reader.nextText() shouldStartWith "snapshot"

          logOut(stalledLogin) shouldBe HttpStatusCode.SeeOther

          repeat(3) {
            change()
            reader.nextText() shouldStartWith "snapshot"
          }
          server.sessionsOpen shouldBe 1
        }
      }
    }

    // The push loop closes a page whose login has ended by itself, by expiring or a restart's losing it, and must not
    // wait on that close either.
    "a page that has stopped reading should hold up no other page's pushes when the push loop finds its login ended" {
      val clock = TestTimeSource()
      val logins = DashboardSessions(maxAge = 1.hours, timeSource = clock)
      withServer(TestPorts.DASHBOARD_PUSH_STALLED_EXPIRY_PORT, login = true, logins = logins) {
        val stalledLogin = logins.create()
        clock += 30.minutes
        val readerLogin = logins.create()
        stalledPage(stalledLogin).use {
          val reader = page(readerLogin)
          reader.nextText() shouldStartWith "snapshot"

          // The stalled page's login is now 70 minutes old, past its hour, and the reader's 40 minutes.
          clock += 40.minutes
          repeat(3) {
            change()
            reader.nextText() shouldStartWith "snapshot"
          }

          server.sessionsOpen shouldBe 1
        }
      }
    }

    // A socket took whatever cookie its handshake sent as its login session, so a script let in by its Basic login that
    // sent a stale cookie too, as one kept from a login the proxy's restart lost, was ended at the push loop's next
    // tick, and again each time it reconnected (December 16 review, #62).
    "a script's socket let in by its Basic login should stay open, whatever stale cookie it sent too" {
      withServer(TestPorts.DASHBOARD_PUSH_BASIC_LOGIN_PORT, login = true) {
        val script = page(token = "never-issued", basicLogin = true)
        script.nextText() shouldBe "snapshot 1"

        repeat(2) {
          change()
          script.nextText() shouldStartWith "snapshot"
        }
        server.sessionsOpen shouldBe 1
      }
    }

    // Once a page's outgoing buffer overflowed, Ktor's pinger stopped without closing it, and nothing else did: it held
    // a slot of maxSessions, and was rendered for on every push, for as long as its TCP connection lived. Its pinger's
    // first ping is 15 seconds away, so this case can't pass by it.
    "a page that stops reading should be closed once its buffer is full, giving up its slot" {
      withServer(TestPorts.DASHBOARD_PUSH_OVERFLOW_PORT, refresh = 50.milliseconds, maxSessions = 1) {
        stalledPage(token = null).use {
          eventually(10.seconds) { server.sessionsOpen shouldBe 0 }
          // Its slot is free, so the one page maxSessions allows is let in, and pushed to.
          eventually(10.seconds) { page().nextText() shouldStartWith "snapshot" }
        }
      }
    }

    // A laptop that sleeps, or loses its network, with a dashboard open doesn't close the page's socket, so the
    // server's ping finds it gone. Ktor logged each such page at ERROR, "Websocket handler failed", with a stack trace,
    // though nothing had failed.
    "a page whose browser stops answering should be closed, giving up its slot, with nothing logged above DEBUG" {
      withServer(TestPorts.DASHBOARD_PUSH_PING_TIMEOUT_PORT, pingInterval = 200.milliseconds) {
        val logged =
          captureLogs(Logger.ROOT_LOGGER_NAME) {
            captureLogs<DashboardServer<*, *, *>>(Level.DEBUG) {
              silentPage().use { socket ->
                // To its end: the server has closed its side.
                withContext(Dispatchers.IO) { socket.getInputStream().readAllBytes() }
                // Before the page's side closes, which a browser that's gone never does, and which would end the
                // session as a closed page's ends.
                eventually(PATIENCE) { server.sessionsOpen shouldBe 0 }
              }
            }.map { it.formattedMessage }.filter { "stopped answering" in it }.size shouldBe 1
          }

        logged.filter { it.level.isGreaterOrEqual(Level.INFO) }.map { it.formattedMessage } shouldBe []
      }
    }

    // A write to a gone browser's socket fails, its channel closed, or cancelled, which fails a send with a
    // CancellationException that isn't the writer's own; either way the session ends then, rather than holding a slot
    // of maxSessions until its socket times out. Ktor closes a socket's incoming frames before its outgoing ones, so a
    // client can't make the server's write fail while it still reads: the session's outbox stands in for the socket,
    // its writer sending to a channel closed or cancelled as Ktor's would be, once the session is open, while the page
    // keeps its socket open, so nothing but the failed write can end it.
    "a page whose socket write fails should be ended, giving up its slot" {
      [
        TestPorts.DASHBOARD_PUSH_WRITE_CLOSED_PORT to Channel<Frame>().apply { close() },
        TestPorts.DASHBOARD_PUSH_WRITE_CANCELLED_PORT to Channel<Frame>().apply { cancel() },
      ].forEach { (port, gone) ->
        withServer(port, maxSessions = 1) {
          val writing = CompletableDeferred<Unit>()
          mockkConstructor(SessionOutbox::class)
          try {
            coEvery { anyConstructed<SessionOutbox>().drain(any()) } coAnswers {
              writing.await()
              gone.send(Frame.Text("a frame"))
            }
            val page = page()
            eventually(PATIENCE) { server.sessionsOpen shouldBe 1 }

            writing.complete(Unit)

            eventually(PATIENCE) { server.sessionsOpen shouldBe 0 }
            // Its connection dropped, not left open.
            page.closedWith()
          } finally {
            unmockkConstructor(SessionOutbox::class)
          }
          // Its slot is free, so the one page maxSessions allows is let in, and pushed to.
          eventually(PATIENCE) { page().nextText() shouldStartWith "snapshot" }
        }
      }
    }
  }

  companion object {
    private const val ROLE = "proxy"

    // The login of a server with one, which a script gives as Basic Auth; a browser's page uses a session the spec
    // makes itself.
    private const val USERNAME = "admin"
    private const val PASSWORD = "push-test-password"
    private const val BIG = "big"

    private const val PAGE = "/dashboard/events"

    // The socket of a page that shows the view its route names from the start, and the stalled page's, which shows BIG.
    private const val STALLED_ROUTE = "/dashboard/stalled/{view}/events"
    private const val STALLED_PAGE = "/dashboard/stalled/$BIG/events"

    private const val LOGOUT_FLOOD = 100
    private const val MESSAGE_BURST = 50
    private const val STALLED_RECEIVE_BUFFER_BYTES = 1024
    private const val HANDSHAKE_TIMEOUT_MILLIS = 10_000

    // How long a case waits for a frame or a close it expects, well under the hour's tick.
    private val PATIENCE = 5.seconds
    private val STARTUP_PATIENCE = 30.seconds

    // What /dashboard/session answers once the routes are in, without a login and with one.
    private val SERVING: Set<HttpStatusCode> = [HttpStatusCode.NoContent, HttpStatusCode.Unauthorized]

    // Larger than a socket's send and receive buffers and Ktor's own together, which come to a few MB at most.
    private val BIG_FRAME by lazy { "x".repeat(16 * 1024 * 1024) }

    // The next frame's text, within PATIENCE.
    private suspend fun DefaultClientWebSocketSession.nextText(): String =
      withTimeout(PATIENCE) { (incoming.receive() as Frame.Text).readText() }

    // Waits, within PATIENCE, for the server to close this socket, and returns why it did.
    private suspend fun DefaultClientWebSocketSession.closedWith(): CloseReason.Codes? {
      withTimeout(PATIENCE) {
        while (!incoming.receiveCatching().isClosed) {
          // A frame pushed before the close; the close follows.
        }
      }
      return closeReason.await()?.knownReason
    }
  }
}

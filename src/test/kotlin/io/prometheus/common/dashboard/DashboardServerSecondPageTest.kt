@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common.dashboard

import ch.qos.logback.classic.Level
import com.pambrose.common.util.runCatchingCancellable
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSocketException
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.request
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.TestPorts
import io.prometheus.common.captureLogs
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * [DashboardServer] serving a second kind of page beside the base's, against a site the spec stands in for, with no
 * proxy or agent: a socket on one of the site's extra event paths, shown the site's initial view of its route until its
 * first message, which the site reads with the route's parameters; a targeted change pushing at once to the pages whose
 * view it matches and to no other; an empty frame sent to no page; the site told every open page's view as sockets
 * open, change, and close; a quiet path's login check, and a check of whether the dashboard is up, not counting as a
 * request; an extra path's sockets sharing the base's login sweep and session cap; and a page over the cap refused
 * before its socket opens.
 *
 * Every server ticks once an hour, so a frame a case waits for can come only from what it tests, and a case waits
 * [PATIENCE] for it.
 */
class DashboardServerSecondPageTest : StringSpec() {
  // A site with an extra event path, `/dashboard/things/{name}/events`, and a quiet path. Its snapshot is its collect's
  // number, and the next [failures] collects throw. A page on a thing's path shows "initial <name>" until it says, and
  // "<message>@<name>" after; a page on the base shows nothing, then its message. A frame names its snapshot and the
  // view it was for, and keeps "kept <view>", but for a page showing QUIET, whose frame is empty and offers "dropped".
  // The last render's view and the sent it was given are kept in [lastRender], and each render is announced on
  // [rendered]; each list of views the server tells it of, on [viewLists].
  private class TwoPageSite : DashboardSite<String, Int, String> {
    val changeFlow = MutableSharedFlow<Unit>()
    override val changes: Flow<Any?> = changeFlow

    val targetFlow = MutableSharedFlow<(String) -> Boolean>()
    override val targetedChanges: Flow<(String) -> Boolean> = targetFlow

    override val outsidePages: Set<String> = []

    override val home: String? = null

    override val eventPaths = ["/dashboard/things/{name}/events"]

    override val quietPaths: Set<String> = [QUIET_PATH]

    private val collects = AtomicInt(0)

    @Volatile
    var failures = 0

    // The next calls of viewsChanged that throw, each announced on [viewsThrew] first.
    @Volatile
    var viewsFailures = 0
    private val viewsThrew = Channel<Unit>(Channel.UNLIMITED)

    @Volatile
    var lastRender: Pair<String?, String?>? = null
    private val rendered = Channel<String?>(Channel.UNLIMITED)
    private val viewLists = Channel<List<String?>>(Channel.UNLIMITED)

    val collectCount: Int get() = collects.load()

    override suspend fun collect(): Int {
      val attempt = collects.incrementAndFetch()
      if (failures > 0) {
        failures -= 1
        error("Collect $attempt failed")
      }
      return attempt
    }

    override fun Route.pages(server: DashboardServer<String, Int, String>) {
      get(QUIET_PATH) { call.respond(HttpStatusCode.NoContent) }
    }

    override fun initialView(parameters: Parameters) = parameters["name"]?.let { "initial $it" }

    override fun parseView(
      message: String,
      parameters: Parameters,
    ) = parameters["name"]?.let { "$message@$it" } ?: message

    // Its views carry no count.
    override fun unstamped(view: String): Any = view

    override fun viewsChanged(views: List<String?>) {
      if (viewsFailures > 0) {
        viewsFailures -= 1
        viewsThrew.trySend(Unit)
        error("Telling views $views failed")
      }
      viewLists.trySend(views)
    }

    override fun frame(
      snapshot: Int,
      view: String?,
      sent: String?,
      routeBase: String,
    ): DashboardFrame<String> {
      lastRender = view to sent
      rendered.trySend(view)
      if (view == QUIET)
        return DashboardFrame("", "dropped")
      return DashboardFrame(if (view == null) "snapshot $snapshot" else "snapshot $snapshot for $view", "kept $view")
    }

    // Waits, within PATIENCE, for a render for [view].
    suspend fun awaitRender(view: String?) =
      withTimeout(PATIENCE) {
        while (rendered.receive() != view) {
          // A render for another view or page.
        }
      }

    // Waits, within PATIENCE, for a call of viewsChanged that throws.
    suspend fun awaitViewsThrew() = withTimeout(PATIENCE) { viewsThrew.receive() }

    // Waits, [within] PATIENCE unless told, for the server to tell the site the open pages' views are [expected], in
    // any order.
    suspend fun awaitViews(
      vararg expected: String?,
      within: Duration = PATIENCE,
    ) {
      val wanted = expected.map { it.toString() }.sorted()
      withTimeout(within) {
        while (viewLists.receive().map { it.toString() }.sorted() != wanted) {
          // A list from before the change the case waits for.
        }
      }
    }
  }

  // One case's server, its site and sessions, and a client that follows no redirect.
  private class Fixture(
    val port: Int,
    val server: DashboardServer<String, Int, String>,
    val site: TwoPageSite,
    val logins: DashboardSessions,
    val client: HttpClient,
  ) {
    private val base = "http://$LOOPBACK_HOST:$port"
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

    // A page's socket, on the base's route, or on [thing]'s when given, with [token]'s login when there is one.
    suspend fun page(
      thing: String? = null,
      token: String? = null,
      query: String = "",
      origin: String? = null,
    ): DefaultClientWebSocketSession {
      val path = (if (thing == null) "/dashboard/events" else "/dashboard/things/$thing/events") + query
      val opened =
        client.webSocketSession("ws://$LOOPBACK_HOST:$port$path") {
          session(token)
          origin?.also { header(HttpHeaders.Origin, it) }
        }
      return opened.also { pages += it }
    }

    // The status a page's socket is refused with, on the base's route, or on [thing]'s when given, by what the client
    // says of a handshake that failed.
    suspend fun refusal(
      thing: String? = null,
      token: String? = null,
      origin: String? = null,
    ): String? =
      shouldThrow<WebSocketException> { page(thing, token, origin = origin) }
        .message?.substringAfterLast(' ')?.trim('.')

    suspend fun status(
      path: String,
      token: String?,
      method: HttpMethod = HttpMethod.Get,
    ): HttpStatusCode =
      client.request("$base$path") {
        this.method = method
        session(token)
      }.status

    suspend fun logOut(token: String): HttpStatusCode = client.post("$base/dashboard/logout") { session(token) }.status

    // A page's socket on the base's route, with [token]'s login, over a TCP connection that, once the handshake is
    // done, never speaks WebSocket again: it never answers the server's close, so the server holds its connection, and
    // its slot, until it gives up waiting, CLOSE_TIMEOUT later.
    fun mutePage(token: String): Socket {
      val socket = Socket().apply { soTimeout = HANDSHAKE_TIMEOUT_MILLIS }
      try {
        socket.connect(InetSocketAddress(LOOPBACK_HOST, port), HANDSHAKE_TIMEOUT_MILLIS)
        val request =
          "GET /dashboard/events HTTP/1.1\r\nHost: $LOOPBACK_HOST:$port\r\n" +
            "Upgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n" +
            "Cookie: $cookie=$token\r\n\r\n"
        socket.getOutputStream().apply {
          write(request.toByteArray())
          flush()
        }
        val answer = StringBuilder()
        while (!answer.endsWith("\r\n\r\n")) {
          val byte = socket.getInputStream().read()
          check(byte >= 0) { "The server closed the socket during the handshake: $answer" }
          answer.append(byte.toChar())
        }
        answer.toString() shouldStartWith "HTTP/1.1 101"
      } catch (e: Throwable) {
        socket.close()
        throw e
      }
      return socket
    }

    // One of the site's changes, once the server watches them: the flow keeps none for a later subscriber.
    suspend fun change() {
      site.changeFlow.subscriptionCount.first { it > 0 }
      site.changeFlow.emit(Unit)
    }

    // One of the site's targeted changes, for the pages whose view [matches].
    suspend fun target(matches: (String) -> Boolean) {
      withTimeout(PATIENCE) { site.targetFlow.subscriptionCount.first { it > 0 } }
      site.targetFlow.emit(matches)
    }
  }

  // A server with a login when [login], a site, and a client, for [block]; all stopped after it.
  private suspend fun withServer(
    port: Int,
    login: Boolean = false,
    logins: DashboardSessions = DashboardSessions(),
    maxSessions: Int = 10,
    block: suspend Fixture.() -> Unit,
  ) {
    val site = TwoPageSite()
    val settings =
      DashboardSettings(
        role = ROLE,
        host = LOOPBACK_HOST,
        port = port,
        path = "dashboard",
        refreshInterval = 1.hours,
        maxSessions = maxSessions,
        allowedOrigins = [],
        allowedHosts = [],
        framing = Framing.NONE,
        login = if (login) DashboardLogin("admin", "not used: the spec makes its sessions itself") else null,
        loginHeading = "Second page test",
      )
    val server = DashboardServer(settings, site, logins)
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
    // The proxy serves each relayed agent's page at a route of its own, whose launch the page's socket names in its
    // path, not its messages.
    "a socket on an extra event path should get the site's initial view, and parameters with its messages" {
      withServer(TestPorts.DASHBOARD_SECOND_PAGE_EXTRA_PORT) {
        val thing = page(THING_A)
        thing.nextText() shouldBe "snapshot 1 for initial a"
        thing.send(Frame.Text("rows"))
        thing.nextText() shouldBe "snapshot 1 for rows@a"

        // The base's page shows nothing until it says, as before.
        val plain = page()
        plain.nextText() shouldBe "snapshot 1"
        plain.send(Frame.Text("rows"))
        plain.nextText() shouldBe "snapshot 1 for rows"

        // The route's own parameters, never the query's, which Ktor's call.parameters puts first: a socket's URL can't
        // name another thing with one, nor make the base's socket a thing's page.
        val queried = page(THING_A, query = "?name=b")
        queried.nextText() shouldBe "snapshot 1 for initial a"
        queried.send(Frame.Text("rows"))
        queried.nextText() shouldBe "snapshot 1 for rows@a"
        page(query = "?name=b").nextText() shouldBe "snapshot 1"
      }
    }

    // An agent's update pushes only to the pages showing that agent, without collecting the proxy's snapshot: twenty
    // watched agents each updating every 2 seconds must not redraw every open proxy page ten times a second.
    "a targeted change should push only to the sessions whose view matches" {
      withServer(TestPorts.DASHBOARD_SECOND_PAGE_TARGETED_PORT) {
        val thingA = page(THING_A)
        val thingB = page(THING_B)
        val plain = page()
        thingA.nextText() shouldBe "snapshot 1 for initial a"
        thingB.nextText() shouldBe "snapshot 1 for initial b"
        plain.nextText() shouldBe "snapshot 1"

        target { it == "initial a" }
        thingA.nextText() shouldBe "snapshot 1 for initial a"
        target { it == "initial b" }
        // B's next frame is its own change's: A's pushed it nothing.
        thingB.nextText() shouldBe "snapshot 1 for initial b"

        // Neither collected, and the base's page, which neither matched, got nothing until a change.
        site.collectCount shouldBe 1
        change()
        plain.nextText() shouldBe "snapshot 2"
        thingA.nextText() shouldBe "snapshot 2 for initial a"
        thingB.nextText() shouldBe "snapshot 2 for initial b"
      }
    }

    // A targeted push renders from the recent snapshot, which collects when there is none usable. One that throws costs
    // that change's push alone: the next one still pushes.
    "a targeted change should push at the next one after a collect that throws" {
      withServer(TestPorts.DASHBOARD_SECOND_PAGE_TARGET_FAILURE_PORT) {
        val thing = page(THING_A)
        thing.nextText() shouldBe "snapshot 1 for initial a"

        // A change retires the cached snapshot, and the push loop's collect after it throws, as does the targeted
        // push's.
        site.failures = 2
        change()
        eventually(PATIENCE) { site.collectCount shouldBe 2 }
        target { it == "initial a" }
        eventually(PATIENCE) { site.collectCount shouldBe 3 }

        target { it == "initial a" }
        thing.nextText() shouldBe "snapshot 4 for initial a"
      }
    }

    // A site's predicate is its own code. One that threw ended the targeted watch for good, and no agent's update
    // reached its pages again until a restart. It costs its own change, logged at ERROR once a run of failures and at
    // DEBUG for the rest of it.
    "a targeted change whose predicate throws should cost only that change" {
      withServer(TestPorts.DASHBOARD_SECOND_PAGE_PREDICATE_FAILURE_PORT) {
        val thing = page(THING_A)
        thing.nextText() shouldBe "snapshot 1 for initial a"

        val logged =
          captureLogs<DashboardServer<*, *, *>>(Level.DEBUG) {
            // Each captures n, so they're two predicates: without it, both are one object, which a batch that takes
            // both holds once.
            repeat(2) { n -> target { error("Predicate $n throws") } }
            target { it == "initial a" }
            thing.nextText() shouldBe "snapshot 1 for initial a"
          }

        logged.single { it.level == Level.ERROR }.formattedMessage shouldContain "targeted proxy dashboard change"
        logged.count { it.formattedMessage.startsWith("Targeted dashboard change not matched again") } shouldBe 1
      }
    }

    // The site's viewsChanged is its own code too. One that threw ended the telling for good, and the site never heard
    // of a page again: the proxy would never ask another agent for its updates.
    "a viewsChanged that throws should cost only that call" {
      withServer(TestPorts.DASHBOARD_SECOND_PAGE_VIEWS_FAILURE_PORT) {
        site.viewsFailures = 1
        val logged =
          captureLogs<DashboardServer<*, *, *>>(Level.DEBUG) {
            page().nextText() shouldBe "snapshot 1"
            site.awaitViewsThrew()

            page(THING_A).nextText() shouldBe "snapshot 1 for initial a"
            site.awaitViews(null, "initial a")
          }

        logged.single { it.level == Level.ERROR }.formattedMessage shouldContain "proxy dashboard's pages' views"
      }
    }

    // A session the server ends, by a Log out or its login's end, leaves the pushes at once, and its socket closes on a
    // coroutine of its own, which can wait CLOSE_TIMEOUT for a browser that doesn't answer. The site heard of it only
    // once that socket closed, so an agent no page shows kept sending for that long.
    "a session the server ends should be reported gone at once, not once its socket closes" {
      withServer(TestPorts.DASHBOARD_SECOND_PAGE_END_PORT, login = true, maxSessions = 1) {
        val login = logins.create()
        mutePage(login).use {
          site.awaitViews(null)

          logOut(login) shouldBe HttpStatusCode.SeeOther

          site.awaitViews(within = TOLD_PATIENCE)
          // Told while the socket, which never answers its close, still holds the one slot.
          refusal(token = logins.create()) shouldBe NO_ROOM
        }
      }
    }

    // A frame with nothing new for a page, as an agent's page whose state and view haven't changed: the page is sent
    // nothing, and the next frame is compared with what the last one sent kept.
    "an empty frame should send nothing" {
      withServer(TestPorts.DASHBOARD_SECOND_PAGE_EMPTY_FRAME_PORT) {
        val page = page()
        page.nextText() shouldBe "snapshot 1"

        page.send(Frame.Text(QUIET))
        site.awaitRender(QUIET)
        page.send(Frame.Text("loud"))

        page.nextText() shouldBe "snapshot 1 for loud"
        site.lastRender shouldBe ("loud" to "kept null")
      }
    }

    // The proxy counts the pages showing each agent, and asks the agent for its updates only while one does.
    "viewsChanged should see each session's view as sockets open, change, and close" {
      withServer(TestPorts.DASHBOARD_SECOND_PAGE_VIEWS_PORT) {
        val plain = page()
        plain.nextText() shouldBe "snapshot 1"
        site.awaitViews(null)

        val thing = page(THING_A)
        thing.nextText() shouldBe "snapshot 1 for initial a"
        site.awaitViews(null, "initial a")

        plain.send(Frame.Text("rows"))
        site.awaitViews("rows", "initial a")
        thing.send(Frame.Text("rows"))
        site.awaitViews("rows", "rows@a")

        thing.close()
        site.awaitViews("rows")
        plain.close()
        site.awaitViews()
      }
    }

    // The screens page polls the proxy's agent list every few seconds, and a dashboard's page that hears nothing asks
    // whether the dashboard is up, each with the login's cookie; a page left open must not keep its login from going
    // idle.
    "a quiet path should check the login without counting it as activity" {
      val clock = TestTimeSource()
      val logins = DashboardSessions(idleTimeout = 1.minutes, timeSource = clock)
      withServer(TestPorts.DASHBOARD_SECOND_PAGE_QUIET_PORT, login = true, logins = logins) {
        val quiet = logins.create()
        val busy = logins.create()
        repeat(59) {
          clock += 1.seconds
          status(QUIET_PATH, quiet) shouldBe HttpStatusCode.NoContent
          // How a page that has heard nothing asks whether its dashboard is up (dashboard.js).
          status("/dashboard/session", quiet, HttpMethod.Head) shouldBe HttpStatusCode.NoContent
          status("/dashboard/session", busy) shouldBe HttpStatusCode.NoContent
        }

        clock += 1.seconds
        // Idle for its minute but for the quiet checks, the one login has ended; the other, which a request checked
        // every second, hasn't.
        status(QUIET_PATH, quiet) shouldBe HttpStatusCode.Unauthorized
        status(QUIET_PATH, busy) shouldBe HttpStatusCode.NoContent
      }
    }

    "sockets on an extra event path should close when the login expires" {
      val clock = TestTimeSource()
      val logins = DashboardSessions(maxAge = 1.hours, timeSource = clock)
      withServer(TestPorts.DASHBOARD_SECOND_PAGE_EXPIRY_PORT, login = true, logins = logins) {
        val thing = page(THING_A, logins.create())
        thing.nextText() shouldBe "snapshot 1 for initial a"

        clock += 2.hours
        change()

        thing.closedWith() shouldBe CloseReason.Codes.VIOLATED_POLICY
        eventually(PATIENCE) { server.sessionsOpen shouldBe 0 }
      }
    }

    // Each agent page a reader shows holds a session of the proxy's dashboard, so the cap that keeps the proxy's own
    // pages served counts them too.
    "sockets on an extra event path should count against maxSessions" {
      withServer(TestPorts.DASHBOARD_SECOND_PAGE_CAP_PORT, maxSessions = 1) {
        val plain = page()
        plain.nextText() shouldBe "snapshot 1"
        refusal(THING_A) shouldBe NO_ROOM

        plain.close()
        // Once its slot is free, the one socket the cap allows is on the extra path, and a second, on the base, is
        // refused.
        eventually(PATIENCE) { server.sessionsOpen shouldBe 0 }
        page(THING_A).nextText() shouldStartWith "snapshot"
        refusal() shouldBe NO_ROOM
      }
    }

    // A socket opened and then closed counts as a connection in the page: one over the cap went between live and
    // reconnecting twice a second, for as long as it was open, with nothing in the log to say why.
    "a page over maxSessions should be refused before its socket opens, and the log name the setting" {
      withServer(TestPorts.DASHBOARD_SECOND_PAGE_ROOM_PORT, login = true, maxSessions = 1) {
        val token = logins.create()
        page(token = token).nextText() shouldBe "snapshot 1"
        val logged =
          captureLogs<DashboardServer<*, *, *>>(Level.DEBUG) {
            // A reader without a login, or a page of another site, learns nothing of it.
            refusal() shouldBe "${HttpStatusCode.Unauthorized.value}"
            refusal(token = token, origin = "http://evil.example") shouldBe "${HttpStatusCode.Forbidden.value}"
            repeat(3) { refusal(token = token) shouldBe NO_ROOM }
          }

        // A page tries again every couple of seconds, so the warning isn't each one's.
        val refused =
          "Refused a dashboard page from $LOOPBACK_HOST: 1 are open, the most $ROLE.dashboard.maxSessions allows"
        logged.filter { it.formattedMessage == refused }.map { it.level } shouldBe
          [Level.WARN, Level.DEBUG, Level.DEBUG]
        server.sessionsOpen shouldBe 1
      }
    }
  }

  companion object {
    private const val ROLE = "proxy"
    private const val THING_A = "a"
    private const val THING_B = "b"
    private const val QUIET = "quiet"
    private const val QUIET_PATH = "/dashboard/quiet"

    // The status a page over the cap is refused with.
    private val NO_ROOM = "${HttpStatusCode.ServiceUnavailable.value}"

    private const val HANDSHAKE_TIMEOUT_MILLIS = 10_000

    // How long a case waits for a frame or a close it expects, well under the hour's tick.
    private val PATIENCE = 5.seconds

    // How long a case waits for the site to be told of a session the server ended, well under the 5 seconds the server
    // waits for a socket's close, after which the socket's own end would tell it.
    private val TOLD_PATIENCE = 2.seconds
    private val STARTUP_PATIENCE = 30.seconds

    // What /dashboard/session answers once the routes are in, without a login and with one.
    private val SERVING: Set<HttpStatusCode> = [HttpStatusCode.NoContent, HttpStatusCode.Unauthorized]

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

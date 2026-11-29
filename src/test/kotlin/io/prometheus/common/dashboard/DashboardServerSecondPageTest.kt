/*
 * Copyright © 2026 Paul Ambrose
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common.dashboard

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.util.Collections
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.incrementAndFetch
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
 * open, change, and close; a quiet path's login check not counting as a request; and an extra path's sockets sharing
 * the base's login sweep and session cap.
 *
 * Every server ticks once an hour, so a frame a case waits for can come only from what it tests, and a case waits
 * [PATIENCE] for it.
 */
class DashboardServerSecondPageTest : StringSpec() {
  // A site with an extra event path, `/dashboard/things/{name}/events`, and a quiet path. Its snapshot is its collect's
  // number, and the next [failures] collects throw. A page on a thing's path shows "initial <name>" until it says, and
  // "<message>@<name>" after; a page on the base shows nothing, then its message. A frame names its snapshot and the
  // view it was for, and keeps "kept <view>", but for a page showing QUIET, whose frame is empty and offers "dropped".
  // Each render's view and the sent it was given are kept in [renders], and announced on [rendered]; each list of views
  // the server tells it of, on [viewLists].
  private class TwoPageSite : DashboardSite<String, Int> {
    val changeFlow = MutableSharedFlow<Unit>()
    override val changes: Flow<Any?> = changeFlow

    val targetFlow = MutableSharedFlow<(String) -> Boolean>()
    override val targetedChanges: Flow<(String) -> Boolean> = targetFlow

    override val outsidePages = emptySet<String>()

    override val home: String? = null

    override val eventPaths = listOf("/dashboard/things/{name}/events")

    override val quietPaths = setOf(QUIET_PATH)

    private val collects = AtomicInt(0)

    @Volatile
    var failures = 0

    val renders: MutableList<Pair<String?, Any?>> = Collections.synchronizedList(mutableListOf())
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

    override fun Route.pages(server: DashboardServer<String, Int>) {
      get(QUIET_PATH) { call.respond(HttpStatusCode.NoContent) }
    }

    override fun initialView(parameters: Parameters) = parameters["name"]?.let { "initial $it" }

    override fun parseView(
      message: String,
      parameters: Parameters,
    ) = parameters["name"]?.let { "$message@$it" } ?: message

    override fun viewsChanged(views: List<String?>) {
      viewLists.trySend(views)
    }

    override fun frame(
      snapshot: Int,
      view: String?,
      sent: Any?,
      routeBase: String,
    ): DashboardFrame {
      renders += view to sent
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

    // Waits, within PATIENCE, for the server to tell the site the open pages' views are [expected], in any order.
    suspend fun awaitViews(vararg expected: String?) {
      val wanted = expected.map { it.toString() }.sorted()
      withTimeout(PATIENCE) {
        while (viewLists.receive().map { it.toString() }.sorted() != wanted) {
          // A list from before the change the case waits for.
        }
      }
    }
  }

  // One case's server, its site and sessions, and a client that follows no redirect.
  private class Fixture(
    val port: Int,
    val server: DashboardServer<String, Int>,
    val site: TwoPageSite,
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
        while (runCatching { client.get("$base/dashboard/session").status }.getOrNull() !in SERVING) {
          delay(20.milliseconds)
        }
      }

    // A page's socket, on the base's route, or on [thing]'s when given, with [token]'s login when there is one.
    suspend fun page(
      thing: String? = null,
      token: String? = null,
    ): DefaultClientWebSocketSession {
      val path = if (thing == null) "/dashboard/events" else "/dashboard/things/$thing/events"
      return client.webSocketSession("ws://$LOOPBACK_HOST:$port$path") { session(token) }.also { pages += it }
    }

    suspend fun status(
      path: String,
      token: String?,
    ): HttpStatusCode = client.get("$base$path") { session(token) }.status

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
        allowedOrigins = emptyList(),
        allowedHosts = emptyList(),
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
    val fixture = Fixture(port, server, site, client)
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
        site.renders.last() shouldBe ("loud" to "kept null")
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

    // The screens page polls the proxy's agent list every few seconds, with the login's cookie; a page left open must
    // not keep its login from going idle.
    "a quiet path should check the login without counting it as activity" {
      val clock = TestTimeSource()
      val logins = DashboardSessions(idleTimeout = 1.minutes, timeSource = clock)
      withServer(TestPorts.DASHBOARD_SECOND_PAGE_QUIET_PORT, login = true, logins = logins) {
        val quiet = logins.create()
        val busy = logins.create()
        repeat(59) {
          clock += 1.seconds
          status(QUIET_PATH, quiet) shouldBe HttpStatusCode.NoContent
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
        page(THING_A).closedWith() shouldBe CloseReason.Codes.TRY_AGAIN_LATER

        plain.close()
        // Once its slot is free, the one socket the cap allows is on the extra path, and a second, on the base, is
        // refused.
        eventually(PATIENCE) { page(THING_A).nextText() shouldStartWith "snapshot" }
        page().closedWith() shouldBe CloseReason.Codes.TRY_AGAIN_LATER
      }
    }
  }

  companion object {
    private const val ROLE = "proxy"
    private const val THING_A = "a"
    private const val THING_B = "b"
    private const val QUIET = "quiet"
    private const val QUIET_PATH = "/dashboard/quiet"

    // How long a case waits for a frame or a close it expects, well under the hour's tick.
    private val PATIENCE = 5.seconds
    private val STARTUP_PATIENCE = 30.seconds

    // What /dashboard/session answers once the routes are in, without a login and with one.
    private val SERVING = setOf(HttpStatusCode.NoContent, HttpStatusCode.Unauthorized)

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

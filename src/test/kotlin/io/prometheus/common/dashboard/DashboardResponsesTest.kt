@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common.dashboard

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import com.pambrose.common.util.runCatchingCancellable
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeEmpty
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.parameters
import io.ktor.server.html.respondHtml
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.mockk.mockk
import io.mockk.verify
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.TestPorts
import io.prometheus.common.captureLogs
import io.prometheus.common.dashboard.DashboardServer.Companion.ASSETS
import io.prometheus.common.dashboard.DashboardServer.Companion.ASSET_DIR
import io.prometheus.common.dashboard.DashboardServer.Companion.HX_REQUEST_HEADER
import io.prometheus.common.dashboard.DashboardServer.Companion.ICON_DIR
import io.prometheus.common.dashboard.DashboardServer.Companion.UPGRADE_INSECURE_REQUESTS
import io.prometheus.proxy.dashboard.LinkIcon
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withTimeout
import kotlinx.html.body
import java.net.Socket
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What [DashboardServer] answers, against a site the spec stands in for, with no proxy or agent: the headers every
 * response carries, the refusals and error pages included, so no other site's page can frame the dashboard unless
 * framing is enabled, and, with a login set, none but the versioned assets kept by a browser's cache; the versioned
 * assets kept for good, and gzipped, once, for a client that allows it; and the line a refused Origin or Host is logged
 * with, which needs no login, so it shows the client's header cut and escaped, at INFO once a minute for each address.
 *
 * The pages served by a real proxy and agent are `ProxyWebDashboardTest`'s, `ProxyWebDashboardLoginTest`'s, and
 * `AgentWebDashboardTest`'s.
 */
class DashboardResponsesTest : StringSpec() {
  // A site of a page, a fragment, an action behind pageGuard, a page that throws, and a page outside the base path a
  // login may return to, with nothing to push.
  private class PlainSite : DashboardSite<String, Int, String> {
    override val changes: Flow<Any?> = emptyFlow()

    override val outsidePages: Set<String> = [OUTSIDE]

    override val home = OUTSIDE

    override suspend fun collect() = 0

    override fun Route.pages(server: DashboardServer<String, Int, String>) {
      get(server.basePath) { call.respondHtml { body { +"The page" } } }
      get(OUTSIDE) { call.respondHtml { body { +"The outside page" } } }
      get("${server.routeBase}/$FRAGMENT") { call.respondText("<div id=\"detail\"></div>", ContentType.Text.Html) }
      get("${server.routeBase}/$BROKEN") { error("A page that throws") }
      route("${server.routeBase}/$ACTION") {
        install(server.pageGuard)
        post { call.respondText("<p>Done</p>", ContentType.Text.Html) }
      }
    }

    override val eventPaths: List<String> = []

    override val quietPaths: Set<String> = []

    override val targetedChanges: Flow<(String) -> Boolean> = emptyFlow()

    override fun initialView(parameters: Parameters): String? = null

    override fun parseView(
      message: String,
      parameters: Parameters,
    ) = message

    // Its views carry no count.
    override fun unstamped(view: String): Any = view

    override fun viewsChanged(views: List<String?>) = Unit

    override fun frame(
      snapshot: Int,
      view: String?,
      sent: String?,
      routeBase: String,
    ) = DashboardFrame<String>("snapshot $snapshot")
  }

  // One case's server, at [routeBase], and a client that follows no redirect.
  private class Fixture(
    val port: Int,
    val client: HttpClient,
    val routeBase: String,
  ) {
    val base = "http://$LOOPBACK_HOST:$port"

    suspend fun get(
      path: String,
      block: HttpRequestBuilder.() -> Unit = {},
    ): HttpResponse = client.get("$base$path", block)

    suspend fun post(
      path: String,
      block: HttpRequestBuilder.() -> Unit = {},
    ): HttpResponse = client.post("$base$path", block)

    suspend fun head(path: String): HttpResponse = client.head("$base$path")

    // Waits until the server answers through its routes: an engine still installing them answers everything with 404.
    suspend fun awaitServing() =
      withTimeout(STARTUP_PATIENCE) {
        while (runCatchingCancellable { get("$routeBase/session").status }.getOrNull() !in SERVING) {
          delay(20.milliseconds)
        }
      }

    // A sign-in on the login page with the right login, or with [password], returning to [next].
    suspend fun signIn(
      next: String,
      password: String = PASSWORD,
      block: HttpRequestBuilder.() -> Unit = {},
    ): HttpResponse =
      post("$routeBase/login") {
        block()
        setBody(
          FormDataContent(
            parameters {
              append(LoginHtml.USERNAME_FIELD, USERNAME)
              append(LoginHtml.PASSWORD_FIELD, password)
              append(LoginHtml.NEXT_FIELD, next)
            },
          ),
        )
      }

    // The status line the server answers [request] with, sent as it is, on a socket of its own: the HTTP client refuses
    // a header holding a control character, which the server takes.
    fun rawStatusLine(request: String): String =
      Socket(LOOPBACK_HOST, port).use { socket ->
        socket.soTimeout = SOCKET_TIMEOUT_MILLIS
        socket.getOutputStream().apply {
          write(request.toByteArray())
          flush()
        }
        socket.getInputStream().bufferedReader().readLine().orEmpty()
      }
  }

  // A server at [path], with a login when [login], refusing a Host not in [allowedHosts] when it has any, framed as
  // [framing] allows, taking a client's address from the X-Forwarded-For of a peer in [trustedProxies], and telling
  // [onRefusal] of each request it refuses for its Origin or Host, for [block]; stopped after it.
  private suspend fun withServer(
    port: Int,
    login: Boolean = false,
    allowedHosts: List<String> = [],
    framing: Framing = Framing.NONE,
    path: String = "dashboard",
    trustedProxies: List<String> = [],
    onRefusal: (DashboardRefusal) -> Unit = {},
    block: suspend Fixture.() -> Unit,
  ) {
    val settings =
      DashboardSettings(
        role = ROLE,
        host = LOOPBACK_HOST,
        port = port,
        path = path,
        refreshInterval = 1.hours,
        maxSessions = 10,
        allowedOrigins = [],
        allowedHosts = allowedHosts,
        framing = framing,
        login = if (login) DashboardLogin(USERNAME, PASSWORD) else null,
        loginHeading = "Responses test",
        icons = mapOf(ICON.fileName to ICON.resource),
        trustedProxies = TrustedProxies.parse("trustedProxies", trustedProxies),
      )
    val server = DashboardServer(settings, PlainSite(), onRefusal = onRefusal)
    val client = HttpClient(CIO) { followRedirects = false }
    server.start()
    try {
      Fixture(port, client, server.routeBase).apply {
        awaitServing()
        block()
      }
    } finally {
      client.close()
      server.stop()
    }
  }

  init {
    // Only the login page refused framing, so a page on another site could frame the rest, the dashboard's own
    // WebSocket and actions passing the Origin check, and steer a viewer's clicks to Scrape now or Log out. And only
    // the framing rule was sent: no policy refused a script a page was handed, nor nosniff or a referrer policy but on
    // an icon.
    "every response should refuse framing, and carry the script policy, the refusals and error pages included" {
      withServer(TestPorts.DASHBOARD_RESPONSES_FRAMING_PORT, allowedHosts = ["dash.internal"]) {
        val responses =
          mapOf(
            "page" to get("/dashboard"),
            "fragment" to get("/dashboard/$FRAGMENT") { header(HX_REQUEST_HEADER, "true") },
            "action" to post("/dashboard/$ACTION") { header(HX_REQUEST_HEADER, "true") },
            "foreign origin" to
              post("/dashboard/$ACTION") {
                header(HX_REQUEST_HEADER, "true")
                header(HttpHeaders.Origin, "https://evil.example.com")
              },
            "foreign host" to get("/dashboard") { header(HttpHeaders.Host, "evil.example.com:$port") },
            "asset" to get("/dashboard/$ASSET_DIR/htmx.min.js"),
            "script" to get("/dashboard/${DashboardAssets.DIR}/bar.js"),
            "icon" to get("/dashboard/$ICON_DIR/${ICON.fileName}"),
            "session" to get("/dashboard/session"),
            "root" to get("/"),
            "unknown" to get("/dashboard/nothing-here"),
            "broken" to get("/dashboard/$BROKEN"),
          )

        responses.mapValues { it.value.status.value } shouldBe
          mapOf(
            "page" to 200,
            "fragment" to 200,
            "action" to 200,
            "foreign origin" to 403,
            "foreign host" to 403,
            "asset" to 200,
            "script" to 200,
            "icon" to 200,
            "session" to 204,
            "root" to 302,
            "unknown" to 404,
            "broken" to 500,
          )
        responses.filterValues { !it.protects(Framing.NONE) }.keys.shouldBeEmpty()

        // A brand mark keeps its own policy, which runs it sandboxed when opened directly, beside the dashboard's.
        responses.getValue("icon").headers.getAll(CSP).orEmpty() shouldContain "sandbox"

        // Without a login the pages say nothing of caching, and the versioned assets keep their year, immutable.
        responses.getValue("page").headers[HttpHeaders.CacheControl] shouldBe null
        ["asset", "script", "icon"].forEach {
          responses.getValue(it).headers.getAll(HttpHeaders.CacheControl) shouldBe [YEAR_CACHED]
        }
      }
    }

    // The dashboards' own scripts are served at their version as every versioned asset is (below), and only those at
    // the current version (their framing headers are the tables' below); with a login set, behind the page's session as
    // htmx is.
    "a script at an old version, or a file that isn't a script, should not be served under the scripts' version" {
      withServer(TestPorts.DASHBOARD_RESPONSES_CACHING_PORT) {
        get("/dashboard/assets/app/000000000000/bar.js").status shouldBe HttpStatusCode.NotFound
        get("/dashboard/${DashboardAssets.DIR}/nope.js").status shouldBe HttpStatusCode.NotFound
      }
    }

    // An app that embeds the agent and serves htmx's WebJar itself has one version of it on its class path, its own or
    // the agent's, and the dashboard's or the app's scripts were then missing. The library holds copies, no dependency.
    "the dashboards' htmx should be the library's own copy, not a WebJar's file" {
      ASSETS.values.filterNot { it.startsWith("io/prometheus/dashboard/") }.shouldBeEmpty()

      String(resourceBytes(ASSETS.getValue("htmx.min.js")), Charsets.UTF_8) shouldBe htmxText("htmx.min.js")
      String(resourceBytes(ASSETS.getValue("hx-ws.min.js")), Charsets.UTF_8) shouldBe htmxText("ext/hx-ws.min.js")
    }

    // call.parameters gives a query's value before the route's of the same name, so a query could name another file
    // than the URL's path did. Each route reads its file from its path alone, as every route with a segment does.
    "an asset route should serve the file its path names, whatever its query names" {
      withServer(TestPorts.DASHBOARD_RESPONSES_CACHING_PORT) {
        val htmx = get("/dashboard/$ASSET_DIR/htmx.min.js?file=hx-ws.min.js")
        val script = get("/dashboard/${DashboardAssets.DIR}/bar.js?file=dashboard.js")
        val outcomes =
          [
            htmx.status,
            htmx.readRawBytes().contentEquals(resourceBytes(ASSETS.getValue("htmx.min.js"))),
            script.status,
            script.readRawBytes().contentEquals(scriptBytes("bar.js")),
            get("/dashboard/${DashboardAssets.DIR}/nope.js?file=bar.js").status,
            get("/dashboard/$ASSET_DIR/nope.js?file=htmx.min.js").status,
            get("/dashboard/$ICON_DIR/nope.svg?file=${ICON.fileName}").status,
          ]

        outcomes shouldBe
          [
            HttpStatusCode.OK,
            true,
            HttpStatusCode.OK,
            true,
            HttpStatusCode.NotFound,
            HttpStatusCode.NotFound,
            HttpStatusCode.NotFound,
          ]
      }
    }

    "with a login set, the dashboards' scripts should need the page's session" {
      withServer(TestPorts.DASHBOARD_RESPONSES_CACHING_PORT, login = true) {
        val path = "/dashboard/${DashboardAssets.DIR}/bar.js"
        get(path).status shouldBe HttpStatusCode.Unauthorized
        client.shouldServeAsset("$base$path", scriptBytes("bar.js"), SCRIPT_TYPE) { basicAuth(USERNAME, PASSWORD) }
      }
    }

    // A versioned URL's content never changes, so it's immutable: without it, Firefox revalidated each on a reload,
    // which, with no ETag to answer with a 304, fetched it whole. And each is gzipped once, at load, for a client that
    // allows it: the server's Compression plugin, which compressed htmx on every request, is kept off them all.
    "every versioned asset should be kept for good, and gzipped to a client that allows gzip alone" {
      withServer(TestPorts.DASHBOARD_RESPONSES_CACHING_PORT) {
        val assets =
          [
            Triple("$ASSET_DIR/htmx.min.js", resourceBytes(ASSETS.getValue("htmx.min.js")), JS_TYPE),
            Triple("$ASSET_DIR/hx-ws.min.js", resourceBytes(ASSETS.getValue("hx-ws.min.js")), JS_TYPE),
            Triple("$ICON_DIR/${ICON.fileName}", resourceBytes(ICON.resource), SVG_TYPE),
          ] + DashboardAssets.FILES.map { Triple("${DashboardAssets.DIR}/$it", scriptBytes(it), SCRIPT_TYPE) }

        assets.forEach { (path, bytes, type) -> client.shouldServeAsset("$base/dashboard/$path", bytes, type) }

        // A client that takes deflate alone, or refuses gzip, gets the bytes as they are, compressed by no one.
        val htmx = resourceBytes(ASSETS.getValue("htmx.min.js"))
        ["deflate", "gzip;q=0, deflate", "identity"].forEach { encoding ->
          get("/dashboard/$ASSET_DIR/htmx.min.js") { header(HttpHeaders.AcceptEncoding, encoding) }.apply {
            headers[HttpHeaders.ContentEncoding] shouldBe null
            headers[HttpHeaders.Vary] shouldBe HttpHeaders.AcceptEncoding
            readRawBytes().toList() shouldBe htmx.toList()
          }
        }
      }
    }

    // The pages behind the login could be kept in the browser's cache, and shown again after Log out.
    "with a login set, no response but the versioned assets should be cached, the login page's included" {
      withServer(TestPorts.DASHBOARD_RESPONSES_CACHING_PORT, login = true) {
        val signedIn: HttpRequestBuilder.() -> Unit = { basicAuth(USERNAME, PASSWORD) }
        val responses =
          mapOf(
            "login page" to get("/dashboard/login"),
            "page" to get("/dashboard", signedIn),
            "fragment" to
              get("/dashboard/$FRAGMENT") {
                signedIn()
                header(HX_REQUEST_HEADER, "true")
              },
            "page without a login" to get("/dashboard") { header(HttpHeaders.Accept, "text/html") },
            "session without a login" to get("/dashboard/session"),
            "unknown" to get("/dashboard/nothing-here", signedIn),
            "broken" to get("/dashboard/$BROKEN", signedIn),
          )
        val assets =
          [
            get("/dashboard/$ASSET_DIR/htmx.min.js", signedIn),
            get("/dashboard/${DashboardAssets.DIR}/bar.js", signedIn),
            get("/dashboard/$ICON_DIR/${ICON.fileName}", signedIn),
          ]

        responses.mapValues { it.value.status.value } shouldBe
          mapOf(
            "login page" to 200,
            "page" to 200,
            "fragment" to 200,
            "page without a login" to 303,
            "session without a login" to 401,
            "unknown" to 404,
            "broken" to 500,
          )
        responses.filterValues { it.headers.getAll(HttpHeaders.CacheControl) != NO_STORE }.keys.shouldBeEmpty()
        responses.filterValues { !it.protects(Framing.NONE) }.keys.shouldBeEmpty()

        assets.forEach { asset ->
          asset.status shouldBe HttpStatusCode.OK
          asset.headers.getAll(HttpHeaders.CacheControl) shouldBe [YEAR_CACHED]
          asset.protects(Framing.NONE) shouldBe true
        }
      }
    }

    // Framing enabled, the default, lifts both framing headers, so a page can embed the dashboard; it leaves the
    // login's caching rule and a brand mark's own policy as they are.
    "with framing enabled, no response should refuse framing, and a login should still keep them out of the cache" {
      withServer(TestPorts.DASHBOARD_RESPONSES_FRAMING_ENABLED_PORT, login = true, framing = Framing.ANY) {
        val signedIn: HttpRequestBuilder.() -> Unit = { basicAuth(USERNAME, PASSWORD) }
        val responses =
          mapOf(
            "login page" to get("/dashboard/login"),
            "page" to get("/dashboard", signedIn),
            "fragment" to
              get("/dashboard/$FRAGMENT") {
                signedIn()
                header(HX_REQUEST_HEADER, "true")
              },
            "action" to
              post("/dashboard/$ACTION") {
                signedIn()
                header(HX_REQUEST_HEADER, "true")
              },
            "page without a login" to get("/dashboard") { header(HttpHeaders.Accept, "text/html") },
            "unknown" to get("/dashboard/nothing-here", signedIn),
            "broken" to get("/dashboard/$BROKEN", signedIn),
          )
        val asset = get("/dashboard/$ASSET_DIR/htmx.min.js", signedIn)
        val script = get("/dashboard/${DashboardAssets.DIR}/bar.js", signedIn)
        val icon = get("/dashboard/$ICON_DIR/${ICON.fileName}", signedIn)

        responses.mapValues { it.value.status.value } shouldBe
          mapOf(
            "login page" to 200,
            "page" to 200,
            "fragment" to 200,
            "action" to 200,
            "page without a login" to 303,
            "unknown" to 404,
            "broken" to 500,
          )
        (responses + mapOf("asset" to asset, "script" to script, "icon" to icon))
          .filterValues { !it.protects(Framing.ANY) }
          .keys
          .shouldBeEmpty()
        responses.filterValues { it.headers.getAll(HttpHeaders.CacheControl) != NO_STORE }.keys.shouldBeEmpty()
        icon.headers.getAll(CSP).orEmpty() shouldContain "sandbox"
      }
    }

    // framingEnabled false with screens listed: the proxy's own /screens page may frame its dashboard, and no other
    // site may, so clickjacking stays refused while the page works.
    "framed only by its own origin, every response should say so once, the refusals and error pages included" {
      withServer(TestPorts.DASHBOARD_RESPONSES_FRAMING_SELF_PORT, framing = Framing.SAME_ORIGIN) {
        val responses =
          mapOf(
            "page" to get("/dashboard"),
            "outside page" to get(OUTSIDE),
            "fragment" to get("/dashboard/$FRAGMENT") { header(HX_REQUEST_HEADER, "true") },
            "action" to post("/dashboard/$ACTION") { header(HX_REQUEST_HEADER, "true") },
            "foreign origin" to
              post("/dashboard/$ACTION") {
                header(HX_REQUEST_HEADER, "true")
                header(HttpHeaders.Origin, "https://evil.example.com")
              },
            "asset" to get("/dashboard/$ASSET_DIR/htmx.min.js"),
            "script" to get("/dashboard/${DashboardAssets.DIR}/bar.js"),
            "icon" to get("/dashboard/$ICON_DIR/${ICON.fileName}"),
            "session" to get("/dashboard/session"),
            "root" to get("/"),
            "unknown" to get("/dashboard/nothing-here"),
            "broken" to get("/dashboard/$BROKEN"),
          )

        responses.mapValues { it.value.status.value } shouldBe
          mapOf(
            "page" to 200,
            "outside page" to 200,
            "fragment" to 200,
            "action" to 200,
            "foreign origin" to 403,
            "asset" to 200,
            "script" to 200,
            "icon" to 200,
            "session" to 204,
            "root" to 302,
            "unknown" to 404,
            "broken" to 500,
          )
        responses.filterValues { !it.protects(Framing.SAME_ORIGIN) }.keys.shouldBeEmpty()
        responses.getValue("icon").headers.getAll(CSP).orEmpty() shouldContain "sandbox"
      }
    }

    // ==================== The session cookie ====================

    // At the base path alone a browser wouldn't send the cookie to /screens, outside it, so it goes at each of the
    // site's pages outside the base too, with the same token. Not at the root: there a browser would send the token
    // to every other app on the host, and a proxy rolled back to 4.7.0, which reads the last of two cookies of one
    // name, would read the root one, dead after the restart, and send every sign-in back to the login page.
    "signing in and out should set the session cookie at the base path and at each page outside it" {
      withServer(TestPorts.DASHBOARD_RESPONSES_COOKIE_PORT, login = true) {
        val signIn = signIn(next = "/dashboard")
        signIn.status shouldBe HttpStatusCode.SeeOther
        signIn.sessionCookies().map { it.attributes() } shouldBe
          [
            ["Max-Age=${DashboardSessions.MAX_AGE_SECS}", "Path=/dashboard", "HttpOnly", "SameSite=Lax"],
            ["Max-Age=${DashboardSessions.MAX_AGE_SECS}", "Path=$OUTSIDE", "HttpOnly", "SameSite=Lax"],
          ]
        signIn.sessionCookies().map { it.value() }.distinct().single().shouldNotBeEmpty()

        val signOut = post("/dashboard/logout")
        signOut.status shouldBe HttpStatusCode.SeeOther
        signOut.sessionCookies().map { it.value() to it.attributes() } shouldBe
          [
            "" to ["Max-Age=0", "Path=/dashboard", "HttpOnly", "SameSite=Lax"],
            "" to ["Max-Age=0", "Path=$OUTSIDE", "HttpOnly", "SameSite=Lax"],
          ]
      }
    }

    // The root covers every page outside the base, so one cookie is enough.
    "at a root mount, signing in and out should set the session cookie once, at the root" {
      withServer(TestPorts.DASHBOARD_RESPONSES_COOKIE_ROOT_PORT, login = true, path = "/") {
        signIn(next = "/").sessionCookies().map { it.attributes()[1] } shouldBe ["Path=/"]
        post("/logout").sessionCookies().map { it.attributes()[1] } shouldBe ["Path=/"]
      }
    }

    // ==================== The root ====================

    // The root sends a browser to the site's home, as the proxy's /screens while screens are listed. A redirect shows
    // nothing, so it needs no login; the page it sends the browser to asks for one. Through the login, the root came
    // back to the dashboard, never to the screens page.
    "the root should send a browser to the site's home, before any login" {
      withServer(TestPorts.DASHBOARD_RESPONSES_ROOT_PORT, login = true) {
        get("/") { header(HttpHeaders.Accept, "text/html") }.apply {
          status shouldBe HttpStatusCode.Found
          headers[HttpHeaders.Location] shouldBe OUTSIDE
        }
      }
    }

    // At a root mount the root is the dashboard's page, not a redirect, so it still needs the login.
    "at a root mount, the root should be the dashboard's page, behind the login" {
      withServer(TestPorts.DASHBOARD_RESPONSES_ROOT_MOUNT_PORT, login = true, path = "/") {
        get("/") { header(HttpHeaders.Accept, "text/html") }.apply {
          status shouldBe HttpStatusCode.SeeOther
          headers[HttpHeaders.Location] shouldBe "/login?next=%2F"
        }
      }
    }

    // ==================== A HEAD that asks whether the dashboard is up ====================

    // The proxy's screens page checks each dashboard every few seconds with a HEAD of its base path or /session, which
    // answered 405, or 401 with a login set, putting an error in every log that counts them. A HEAD says only that the
    // dashboard is up, as the login page does, so it needs no login; any other HEAD, and a GET of /session, still do.
    "a HEAD of the base path or /session should answer 204, before any login" {
      withServer(TestPorts.DASHBOARD_RESPONSES_HEAD_PORT) {
        [head("/dashboard"), head("/dashboard/session")].map { it.status } shouldBe
          [HttpStatusCode.NoContent, HttpStatusCode.NoContent]
      }
      withServer(TestPorts.DASHBOARD_RESPONSES_HEAD_LOGIN_PORT, login = true) {
        [head("/dashboard"), head("/dashboard/session")].map { it.status } shouldBe
          [HttpStatusCode.NoContent, HttpStatusCode.NoContent]
        head("/dashboard/$FRAGMENT").status shouldBe HttpStatusCode.Unauthorized
        get("/dashboard/session").status shouldBe HttpStatusCode.Unauthorized
      }
    }

    // ==================== A page outside the base path ====================

    // The hash a link into /screens carries never reaches the server, so the login page adds it back (LoginHtmlTest);
    // the server's part is to send the browser back to the page outside the base, and nowhere else outside it. A login
    // it may not return to goes where the root leads, the site's home, which here is that page.
    "a page outside the base path should send a browser to the login page, and a login return to it" {
      withServer(TestPorts.DASHBOARD_RESPONSES_OUTSIDE_LOGIN_PORT, login = true) {
        val page = get(OUTSIDE) { header(HttpHeaders.Accept, "text/html") }
        page.status shouldBe HttpStatusCode.SeeOther
        page.headers[HttpHeaders.Location] shouldBe "/dashboard/login?next=%2Foutside"

        val signIn = signIn(next = OUTSIDE)
        signIn.status shouldBe HttpStatusCode.SeeOther
        signIn.headers[HttpHeaders.Location] shouldBe OUTSIDE

        signIn(next = "/elsewhere").headers[HttpHeaders.Location] shouldBe OUTSIDE
      }
    }

    // Signed in from one tab, a viewer who reloads another still on the login page lost the page that tab was for: the
    // login page sent a browser with a session to the base path, whatever its next said. A next it may not return to,
    // or none, goes where the root leads, the site's home.
    "the login page should send a browser with a session on to its next, if a login may return there" {
      withServer(TestPorts.DASHBOARD_RESPONSES_LOGIN_NEXT_PORT, login = true) {
        val token = signIn(next = "/dashboard").sessionCookies().first().value()
        val withSession: HttpRequestBuilder.() -> Unit = {
          header(HttpHeaders.Cookie, "${DashboardServer.cookieName(ROLE, port)}=$token")
        }
        val nexts =
          [
            "%2Foutside" to OUTSIDE,
            "%2Fdashboard%2F$FRAGMENT%3Fq%3Da" to "/dashboard/$FRAGMENT?q=a",
            "%2F%2Fevil.example" to OUTSIDE,
            "https%3A%2F%2Fevil.example%2F" to OUTSIDE,
            "%2Felsewhere" to OUTSIDE,
            "%2Fdashboard%2Flogin" to OUTSIDE,
          ]

        val answers = nexts.map { (next, _) -> get("/dashboard/login?${LoginHtml.NEXT_FIELD}=$next", withSession) }

        answers.map { it.seenOther() } shouldBe nexts.map { (_, location) -> HttpStatusCode.SeeOther to location }
        get("/dashboard/login", withSession).seenOther() shouldBe (HttpStatusCode.SeeOther to OUTSIDE)
      }
    }

    // A browser that once saved a Basic login sends it with every request, so the dashboard ignores a browser's, or the
    // login page and Log out would be skipped. It knew a browser by Fetch Metadata's Sec-Fetch-Mode alone, which a
    // browser sends only to an https or localhost origin: over plain http on any other address, a browser's saved login
    // let it in. None of these requests carries Sec-Fetch-Mode.
    "a browser's saved Basic login should be ignored over plain http too, and a script's still read" {
      withServer(TestPorts.DASHBOARD_RESPONSES_BROWSER_BASIC_PORT, login = true) {
        val basic: HttpRequestBuilder.() -> Unit = { basicAuth(USERNAME, PASSWORD) }
        val responses =
          mapOf(
            "navigation" to
              get("/dashboard") {
                basic()
                header(HttpHeaders.Accept, BROWSER_ACCEPT)
                header(UPGRADE_INSECURE_REQUESTS, "1")
              },
            "navigation by its Accept alone" to
              get("/dashboard") {
                basic()
                header(HttpHeaders.Accept, BROWSER_ACCEPT)
              },
            "the page's fetch" to
              get("/dashboard/session") {
                basic()
                header(HX_REQUEST_HEADER, "true")
                header(HttpHeaders.Referrer, "$base/dashboard")
              },
            "the page's action" to
              post("/dashboard/$ACTION") {
                basic()
                header(HX_REQUEST_HEADER, "true")
                header(HttpHeaders.Origin, base)
              },
            // A browser sends an Origin with every WebSocket handshake; the login check comes before the upgrade.
            "the page's WebSocket" to
              get("/dashboard/events") {
                basic()
                header(HttpHeaders.Origin, base)
              },
            "script" to get("/dashboard", basic),
            "script's fragment" to
              get("/dashboard/$FRAGMENT") {
                basic()
                header(HX_REQUEST_HEADER, "true")
              },
            "script's action" to
              post("/dashboard/$ACTION") {
                basic()
                header(HX_REQUEST_HEADER, "true")
              },
          )

        responses.mapValues { it.value.status.value } shouldBe
          mapOf(
            "navigation" to 303,
            "navigation by its Accept alone" to 303,
            "the page's fetch" to 401,
            "the page's action" to 401,
            "the page's WebSocket" to 401,
            "script" to 200,
            "script's fragment" to 200,
            "script's action" to 200,
          )
      }
    }

    // The line went out whole, at INFO, for every refused request, before any login: a client could write terminal
    // escape sequences into the log, a request line's worth at a time, at its own request rate.
    "a refused Origin should be counted each time, and logged cut and escaped, at INFO once a minute for each address" {
      val onRefusal = mockk<(DashboardRefusal) -> Unit>(relaxed = true)
      withServer(TestPorts.DASHBOARD_RESPONSES_ORIGIN_LOG_PORT, login = true, onRefusal = onRefusal) {
        val request =
          "POST /dashboard/login HTTP/1.1\r\nHost: $LOOPBACK_HOST:$port\r\nOrigin: $HOSTILE_VALUE\r\n" +
            "Content-Length: 0\r\nConnection: close\r\n\r\n"

        val logged =
          captureLogs<DashboardServer<*, *, *>>(Level.DEBUG) {
            repeat(2) { rawStatusLine(request) shouldStartWith "HTTP/1.1 403" }
          }

        logged.refusals("Refused a dashboard request from origin").shouldBeShownOnce()
      }
      verify(exactly = 2) { onRefusal(DashboardRefusal.ORIGIN) }
      verify(exactly = 0) { onRefusal(DashboardRefusal.HOST) }
    }

    // A login, and a Log out, were only counted in a metric, so the log said nothing of who used the dashboard, or
    // when. A Log out needs no login, so one naming no session, which anyone can post in a loop, logs nothing.
    "a login and a Log out should each be logged at INFO with their address, a Log out naming no session not at all" {
      withServer(TestPorts.DASHBOARD_RESPONSES_LOGIN_LOG_PORT, login = true) {
        val logged =
          captureLogs<DashboardServer<*, *, *>>(Level.INFO) {
            val signedIn = signIn(routeBase)
            signedIn.status shouldBe HttpStatusCode.SeeOther
            val cookie = signedIn.sessionCookies().first().substringBefore(';')
            post("$routeBase/logout").status shouldBe HttpStatusCode.SeeOther
            post("$routeBase/logout") { header(HttpHeaders.Cookie, cookie) }.status shouldBe HttpStatusCode.SeeOther
          }

        logged.map { it.formattedMessage }.filter { it.startsWith("Logged ") } shouldBe
          [
            "Logged in to the $ROLE dashboard from $LOOPBACK_HOST",
            "Logged out of the $ROLE dashboard from $LOOPBACK_HOST",
          ]
      }
    }

    // Ten addresses' wrong logins, ten each within a minute, as one IPv6 /64 or the clients behind an untrusted reverse
    // proxy give, refused every login, the right ones included. An address that logged in rightly within the week isn't
    // a guesser's, so the overall limit lets it log in again, and refuses every other.
    "past the overall limit on wrong logins, only an address that logged in rightly of late should log in" {
      withServer(TestPorts.DASHBOARD_RESPONSES_KNOWN_ADDRESS_PORT, login = true, trustedProxies = [LOOPBACK_HOST]) {
        fun from(client: String): HttpRequestBuilder.() -> Unit = { header(HttpHeaders.XForwardedFor, client) }

        signIn(routeBase, block = from(KNOWN_CLIENT)).status shouldBe HttpStatusCode.SeeOther
        (1..GUESSING_CLIENTS).forEach { n ->
          repeat(DashboardServer.MAX_BAD_LOGINS_PER_ADDRESS) {
            signIn(routeBase, "wrong", from("10.0.1.$n")).status shouldBe HttpStatusCode.Unauthorized
          }
        }

        signIn(routeBase, block = from("10.0.2.1")).status shouldBe HttpStatusCode.TooManyRequests
        signIn(routeBase, block = from(KNOWN_CLIENT)).status shouldBe HttpStatusCode.SeeOther
      }
    }

    // A client's address comes from X-Forwarded-For, and only from a listed proxy's, never from Forwarded (RFC 7239),
    // which a reverse proxy that appends to the one passes on from the client untouched. Ktor's ForwardedHeaders
    // plugin, installed, would have the peer's address read from it, so a guesser naming a fresh client in each wrong
    // login would walk past the limit, and the WARN would name an address it made up. With no proxy listed, and with
    // this peer listed, which sends no X-Forwarded-For, the peer is the client.
    "a Forwarded header should not choose the address a wrong login is counted and logged by" {
      fun from(client: Int): HttpRequestBuilder.() -> Unit =
        { header(HttpHeaders.Forwarded, "for=$FORWARDED_NETWORK.$client") }

      [
        TestPorts.DASHBOARD_RESPONSES_FORWARDED_PORT to [],
        TestPorts.DASHBOARD_RESPONSES_FORWARDED_TRUSTED_PORT to [LOOPBACK_HOST],
      ].forEach { (port, trustedProxies) ->
        withServer(port, login = true, trustedProxies = trustedProxies) {
          val logged =
            captureLogs<DashboardServer<*, *, *>>(Level.WARN) {
              (1..DashboardServer.MAX_BAD_LOGINS_PER_ADDRESS).forEach { n ->
                signIn(routeBase, "wrong", from(n)).status shouldBe HttpStatusCode.Unauthorized
              }
              signIn(routeBase, block = from(DashboardServer.MAX_BAD_LOGINS_PER_ADDRESS + 1)).status shouldBe
                HttpStatusCode.TooManyRequests
            }.map { it.formattedMessage }

          logged shouldContain "Refused a dashboard request from $LOOPBACK_HOST with a wrong login"
          logged.single { it.startsWith("Too many wrong dashboard logins") } shouldContain
            "from $LOOPBACK_HOST or in all"
          logged.filter { FORWARDED_NETWORK in it }.shouldBeEmpty()
        }
      }
    }

    "a refused Host should be counted each time, and logged cut and escaped, at INFO once a minute for each address" {
      val refusals = mutableListOf<DashboardRefusal>()
      withServer(
        TestPorts.DASHBOARD_RESPONSES_HOST_LOG_PORT,
        allowedHosts = ["dash.internal"],
        onRefusal = refusals::add,
      ) {
        val request = "GET /dashboard HTTP/1.1\r\nHost: $HOSTILE_VALUE\r\nConnection: close\r\n\r\n"

        val logged =
          captureLogs<DashboardServer<*, *, *>>(Level.DEBUG) {
            repeat(2) { rawStatusLine(request) shouldStartWith "HTTP/1.1 403" }
          }

        logged.refusals("Refused a dashboard request for host").shouldBeShownOnce()
      }
      refusals shouldBe [DashboardRefusal.HOST, DashboardRefusal.HOST]
    }
  }

  companion object {
    private const val ROLE = "proxy"
    private const val USERNAME = "admin"
    private const val PASSWORD = "a-long-test-password"
    private const val FRAGMENT = "fragment"
    private const val BROKEN = "broken"
    private const val ACTION = "action"
    private const val OUTSIDE = "/outside"
    private const val SOCKET_TIMEOUT_MILLIS = 10_000
    private const val CSP = "Content-Security-Policy"
    private const val X_FRAME_OPTIONS = "X-Frame-Options"
    private val NO_STORE = ["no-store"]

    // A client that logged in rightly, and the count of clients that guess, as many as fill the overall limit.
    private const val KNOWN_CLIENT = "10.0.0.7"
    private const val GUESSING_CLIENTS =
      DashboardServer.MAX_BAD_LOGINS_OVERALL / DashboardServer.MAX_BAD_LOGINS_PER_ADDRESS

    // The network a guesser names its clients in, in a Forwarded header: TEST-NET-2, which no real client has.
    private const val FORWARDED_NETWORK = "198.51.100"
    private const val JS_TYPE = "application/javascript"
    private const val SVG_TYPE = "image/svg+xml"

    // What a browser's navigation accepts.
    private const val BROWSER_ACCEPT = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
    private val ICON = LinkIcon.PROMETHEUS

    // The longest line a refusal may log, well under the client's header and with room for any real origin or host.
    private const val MAX_LOGGED_CHARS = 400

    private val STARTUP_PATIENCE = 30.seconds

    // What /dashboard/session answers once the routes are in, without a login and with one.
    private val SERVING: Set<HttpStatusCode> = [HttpStatusCode.NoContent, HttpStatusCode.Unauthorized]

    private val ESC = Char(27)
    private const val BACKSLASH = '\\'

    // A header a terminal would clear its screen at, and 5,000 characters more, which the server's parser takes.
    private val HOSTILE_VALUE = "$ESC[2J" + "x".repeat(5_000)

    // Whether the response carries every header SecurityHeaders adds for [framing], each once: a header added twice, as
    // for a response answered twice, would be a sign of the rule applied twice. A brand mark's own policy, which runs
    // it sandboxed when opened directly, is beside the dashboard's.
    private fun HttpResponse.protects(framing: Framing) =
      headers.getAll(CSP).orEmpty().filter { it != "sandbox" } == [SecurityHeaders.policy(framing)] &&
        headers.getAll(X_FRAME_OPTIONS).orEmpty() == listOfNotNull(framing.xFrameOptions) &&
        headers.getAll("X-Content-Type-Options") == ["nosniff"] &&
        headers.getAll("Referrer-Policy") == ["same-origin"]

    // The session cookies a response sets, each whole, in the order it sets them.
    private fun HttpResponse.sessionCookies() =
      headers.getAll(HttpHeaders.SetCookie).orEmpty().filter { it.startsWith("prometheus_${ROLE}_dashboard_") }

    // A redirect's status and where it sends the browser.
    private fun HttpResponse.seenOther() = status to headers[HttpHeaders.Location]

    private fun String.value() = substringAfter('=').substringBefore(';')

    private fun String.attributes() = split("; ").drop(1)

    private fun List<ILoggingEvent>.refusals(prefix: String) = filter { it.formattedMessage.startsWith(prefix) }

    // Two refusals from one address: the first at INFO and the second at DEBUG, each with the escape written out and
    // the rest of the header cut.
    private fun List<ILoggingEvent>.shouldBeShownOnce() {
      map { it.level } shouldBe [Level.INFO, Level.DEBUG]
      forEach {
        it.formattedMessage shouldNotContain ESC.toString()
        it.formattedMessage shouldContain "${BACKSLASH}u001b[2J"
        it.formattedMessage.length shouldBeLessThan MAX_LOGGED_CHARS
      }
    }
  }
}

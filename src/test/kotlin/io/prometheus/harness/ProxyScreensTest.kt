@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.parameters
import io.prometheus.Agent
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.TestPorts
import io.prometheus.common.dashboard.DashboardServer
import io.prometheus.common.dashboard.DashboardServer.Companion.HX_REQUEST_HEADER
import io.prometheus.common.dashboard.DashboardSessions
import io.prometheus.common.dashboard.LoginHtml
import io.prometheus.common.dashboard.shouldServePageScripts
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.TestUtils.stopAll
import io.prometheus.harness.support.TestUtils.withTeardown
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.proxy.dashboard.ProxyDashboardService.Companion.SCREENS_PATH
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.Duration.Companion.seconds

/**
 * The proxy's screens page on a real proxy, over the Netty transport: `/screens` with screens listed and without, the
 * port's root, which leads to it while screens are listed, before any login, and to the dashboard without them,
 * behind the dashboard's login, which sets its cookie at `/screens` as well as the dashboard's path and returns to the
 * page, whose scripts it then serves to the session, and the framing the dashboard sends with
 * `framingEnabled = false` once the page has to frame it. With `agentScreens` on, the page is served with no screens
 * listed, and lists the connected agents, as does the agent list its script polls, behind the login without keeping it
 * alive, which names a gone agent's launch the proxy still keeps too. The page's markup is `ScreensHtmlTest`'s.
 */
class ProxyScreensTest : StringSpec() {
  private val base = "http://$LOOPBACK_HOST:$DASHBOARD_PORT"
  private val cookie = DashboardServer.cookieName("proxy", DASHBOARD_PORT)

  // A proxy whose dashboard lists the screens in web-ui-screens.conf when [screens], with a login when [password] is
  // set, and with [extraArgs], and a client that follows no redirect, so a spec sees each one.
  private suspend fun withProxy(
    screens: Boolean = true,
    password: String? = null,
    extraArgs: List<String> = [],
    block: suspend HttpClient.() -> Unit,
  ) {
    PrometheusRegistry.defaultRegistry.clear()
    val proxy =
      startProxy(
        args = buildList {
          addAll(["--agent_port", "$GRPC_PORT", "--dashboard", "--dashboard_port", "$DASHBOARD_PORT"])
          password?.also { add("-Dproxy.dashboard.password=$it") }
          addAll(extraArgs)
        },
        proxyPort = HTTP_PORT,
        configArgs = ["--config", if (screens) SCREENS_CONFIG else PLAIN_CONFIG],
      )
    val client = HttpClient(CIO) { followRedirects = false }
    try {
      client.block()
    } finally {
      client.close()
      runCatching { proxy.stopSync(10.seconds) }
    }
  }

  private suspend fun HttpClient.page(path: String): HttpResponse =
    get("$base$path") { header(HttpHeaders.Accept, "text/html,application/xhtml+xml,*/*;q=0.8") }

  private fun HttpRequestBuilder.session(token: String?) {
    token?.also { header(HttpHeaders.Cookie, "$cookie=$it") }
  }

  // The agent list, as the page's script asks for it, with the session's cookie when [token] is given.
  private suspend fun HttpClient.agentList(token: String? = null): HttpResponse =
    get("$base$AGENT_LIST_PATH") {
      header(HX_REQUEST_HEADER, "true")
      session(token)
    }

  // The ids of the agents the agent list names, in its order, those it names connected when [connected] is true, and
  // those it names as gone, their launches kept, when false.
  private suspend fun HttpClient.agentIds(
    token: String? = null,
    connected: Boolean = true,
  ): List<String> =
    Json
      .parseToJsonElement(agentList(token).bodyAsText())
      .jsonArray
      .map { it.jsonObject }
      .filter { it["connected"]!!.jsonPrimitive.content.toBooleanStrict() == connected }
      .map { it["id"]!!.jsonPrimitive.content }

  // Whether the dashboard takes [token]'s session, a request of the reader's, which counts as one.
  private suspend fun HttpClient.sessionStatus(token: String) = get("$base/dashboard/session") { session(token) }.status

  // Signs in on the dashboard's login page, and returns the session's token.
  private suspend fun HttpClient.logIn(): String {
    val response =
      post("$base/dashboard/login") {
        header(HttpHeaders.Origin, base)
        setBody(
          FormDataContent(
            parameters {
              append(LoginHtml.USERNAME_FIELD, "admin")
              append(LoginHtml.PASSWORD_FIELD, PASSWORD)
              append(LoginHtml.NEXT_FIELD, SCREENS_PATH)
            },
          ),
        )
      }
    response.status shouldBe HttpStatusCode.SeeOther
    val header = response.headers.getAll(HttpHeaders.SetCookie).orEmpty().first { it.startsWith("$cookie=") }
    return header.substringAfter("=").substringBefore(";")
  }

  // An agent connected to the proxy over Netty, named for web-ui.conf's agent.
  private fun connectAgent(): Agent =
    startAgent(configArgs = ["--config", PLAIN_CONFIG], args = ["--proxy", "$LOOPBACK_HOST:$GRPC_PORT"]).also {
      it.awaitInitialConnection(30.seconds).shouldBeTrue()
    }

  // The tabs' screen ids, in the page's order.
  private fun String.tabIds() =
    Regex("""<a href="#([^"]+)" class="screen""").findAll(this).map { it.groupValues[1] }.toList()

  // The frame-ancestors directives of the response's Content-Security-Policy, which holds the script policy too.
  private fun HttpResponse.frameAncestors() =
    headers.getAll("Content-Security-Policy").orEmpty().flatMap { it.split("; ") }.filter {
      it.startsWith("frame-ancestors")
    }

  init {
    "with no screens listed, /screens should answer 404, the root lead to the dashboard, and the bar have no link" {
      withProxy(screens = false) {
        page(SCREENS_PATH).status shouldBe HttpStatusCode.NotFound
        page("/").headers[HttpHeaders.Location] shouldBe "/dashboard"
        page("/dashboard").bodyAsText() shouldNotContain "screens-link"
      }
    }

    "with screens listed, /screens should be a page of its own with the proxy's tab first, and the bar link to it" {
      withProxy {
        val screens = page(SCREENS_PATH)
        screens.status shouldBe HttpStatusCode.OK
        screens.bodyAsText().apply {
          tabIds() shouldBe ["proxy", "agent-east", "grafana"]
          this shouldContain
            """data-url="http://grafana.example.com:3000" data-start="http://grafana.example.com:3000/d/overview?kiosk""""
          // A whole page, with no socket: nothing pushes to it, nor swaps a fragment into it.
          this shouldNotContain "hx-ws:connect"
          this shouldNotContain "hx-swap-oob"
          // With agent screens off, there's no list to poll.
          this shouldNotContain "data-agent-list="
        }
        agentList().status shouldBe HttpStatusCode.NotFound
        page("/dashboard").bodyAsText() shouldContain """<a href="$SCREENS_PATH" class="screens-link""""
      }
    }

    // Someone who types the host and port lands on the page that holds every screen, the dashboard among them. The
    // redirect needs no login, or signing in would return to the dashboard, never to the page.
    "with screens listed, the root should send a browser to /screens, behind the login too" {
      withProxy(password = PASSWORD) {
        page("/").apply {
          status shouldBe HttpStatusCode.Found
          headers[HttpHeaders.Location] shouldBe SCREENS_PATH
        }
      }
    }

    // The link's hash never reaches the server; the login page carries it (LoginHtmlTest). The cookie goes at /screens
    // as well as the dashboard's path, or a browser wouldn't send it to the page, outside the base. The page's scripts
    // are files under the dashboard's base (DashboardAssets), behind the login too, which the session gets.
    "behind the login, /screens should send a browser to the login page, and signing in return to it" {
      withProxy(password = PASSWORD) {
        page(SCREENS_PATH).apply {
          status shouldBe HttpStatusCode.SeeOther
          headers[HttpHeaders.Location] shouldBe "/dashboard/login?next=%2Fscreens"
        }
        val signIn =
          post("$base/dashboard/login") {
            header(HttpHeaders.Origin, base)
            setBody(
              FormDataContent(
                parameters {
                  append(LoginHtml.USERNAME_FIELD, "admin")
                  append(LoginHtml.PASSWORD_FIELD, PASSWORD)
                  append(LoginHtml.NEXT_FIELD, SCREENS_PATH)
                },
              ),
            )
          }
        signIn.status shouldBe HttpStatusCode.SeeOther
        signIn.headers[HttpHeaders.Location] shouldBe SCREENS_PATH
        val cookies = signIn.headers.getAll(HttpHeaders.SetCookie).orEmpty().filter { it.startsWith("$cookie=") }
        cookies.map { it.substringAfter("; Path=").substringBefore(";") } shouldBe ["/dashboard", SCREENS_PATH]
        val session = cookies.last()
        val token = session.substringAfter("=").substringBefore(";")
        val screens = get("$base$SCREENS_PATH") { header(HttpHeaders.Cookie, "$cookie=$token") }
        screens.status shouldBe HttpStatusCode.OK
        shouldServePageScripts(base, screens.bodyAsText(), ["bar.js", "screens.js"], session = { session(token) })
      }
    }

    // Log out leaves a browser on the bare login page, as does a bookmark of it, with no page to return to; signing in
    // there goes where the root leads, the page that holds every screen, not the dashboard alone.
    "with screens listed, a login after Log out, with no page to return to, should go to /screens" {
      withProxy(password = PASSWORD) {
        val token = logIn()
        val logOut = post("$base/dashboard/logout") {
          header(HttpHeaders.Origin, base)
          session(token)
        }
        logOut.status shouldBe HttpStatusCode.SeeOther
        logOut.headers[HttpHeaders.Location] shouldBe "/dashboard/login"
        page("/dashboard/login").bodyAsText() shouldContain """name="${LoginHtml.NEXT_FIELD}" value="$SCREENS_PATH""""
        val signIn =
          post("$base/dashboard/login") {
            header(HttpHeaders.Origin, base)
            setBody(
              FormDataContent(
                parameters {
                  append(LoginHtml.USERNAME_FIELD, "admin")
                  append(LoginHtml.PASSWORD_FIELD, PASSWORD)
                },
              ),
            )
          }
        signIn.status shouldBe HttpStatusCode.SeeOther
        signIn.headers[HttpHeaders.Location] shouldBe SCREENS_PATH
      }
    }

    // Off, the dashboard would refuse its own page's frame; with screens listed, only its own origin may frame it.
    "with framing off and screens listed, the dashboard and the page should be framed only by their own origin" {
      withProxy(extraArgs = ["-Dproxy.dashboard.framingEnabled=false"]) {
        ["/dashboard", SCREENS_PATH].forEach { path ->
          page(path).apply {
            frameAncestors() shouldBe ["frame-ancestors 'self'"]
            headers.getAll("X-Frame-Options") shouldBe ["SAMEORIGIN"]
          }
        }
      }
      withProxy(screens = false, extraArgs = ["-Dproxy.dashboard.framingEnabled=false"]) {
        page("/dashboard").frameAncestors() shouldBe ["frame-ancestors 'none'"]
      }
    }

    // agentScreens alone serves the page, which holds the proxy's dashboard and the agents' tabs: the root leads there,
    // the dashboard's bar links to it, and with framing off, only its own origin may frame the dashboard.
    "agent screens alone should serve /screens, frame it same-origin, and redirect the root there" {
      withProxy(screens = false, extraArgs = [AGENT_SCREENS, "-Dproxy.dashboard.framingEnabled=false"]) {
        page(SCREENS_PATH).apply {
          status shouldBe HttpStatusCode.OK
          bodyAsText().apply {
            tabIds() shouldBe ["proxy"]
            this shouldContain """data-agent-list="$AGENT_LIST_PATH">"""
          }
        }
        page("/").apply {
          status shouldBe HttpStatusCode.Found
          headers[HttpHeaders.Location] shouldBe SCREENS_PATH
        }
        page("/dashboard").bodyAsText() shouldContain """<a href="$SCREENS_PATH" class="screens-link""""
        ["/dashboard", SCREENS_PATH].forEach { path ->
          page(path).apply {
            frameAncestors() shouldBe ["frame-ancestors 'self'"]
            headers.getAll("X-Frame-Options") shouldBe ["SAMEORIGIN"]
          }
        }
        agentList().apply {
          status shouldBe HttpStatusCode.OK
          bodyAsText() shouldBe "[]"
          headers.getAll(HttpHeaders.CacheControl) shouldBe ["no-store"]
        }
      }
    }

    "the agent list should name each connected agent, and not keep a login alive" {
      withProxy(screens = false, password = PASSWORD, extraArgs = [AGENT_SCREENS]) {
        // The eldest sessions, for the end: one that will ask for a page, a request of the reader's, and one that will
        // only poll the list.
        val busy = logIn()
        val quiet = logIn()
        val token = logIn()
        val agent = connectAgent()
        withTeardown({ stopAll(agent) }) {
          val launch = agent.launchId
          val url = "/dashboard/agent-dashboard/$launch"
          eventually(15.seconds) {
            agentList(token).bodyAsText() shouldBe
              """[{"id":"agent.$launch","name":"$AGENT_NAME","alias":"$AGENT_NAME","url":"$url","up":true,""" +
              """"connected":true,"identity":"","namesake":"[\"$AGENT_NAME\",\"\"]"}]"""
          }
          agentList(token).apply {
            status shouldBe HttpStatusCode.OK
            contentType()?.withoutParameters() shouldBe ContentType.Application.Json
            // One no-store, the login's and the route's merged.
            headers.getAll(HttpHeaders.CacheControl) shouldBe ["no-store"]
          }
          // The page lists the agent too, after the proxy's tab, its pane at its relay base.
          get("$base$SCREENS_PATH") { session(token) }.bodyAsText().apply {
            tabIds() shouldBe ["proxy", "agent.$launch"]
            this shouldContain """data-url="$url""""
          }
          // Behind the login: without it, a 401, on which the page's script reloads, leading to the login page.
          agentList().status shouldBe HttpStatusCode.Unauthorized

          // The sessions are full, and the least recently used goes first. The eldest asks for a page, which makes it
          // the most recently used; the next polls the list, which doesn't, so it's the one that goes: a page left open
          // polling the list doesn't keep its login.
          repeat(DashboardSessions.MAX_SESSIONS - 3) { logIn() }
          sessionStatus(busy) shouldBe HttpStatusCode.NoContent
          agentList(quiet).status shouldBe HttpStatusCode.OK
          logIn()
          agentList(quiet).status shouldBe HttpStatusCode.Unauthorized
          sessionStatus(busy) shouldBe HttpStatusCode.NoContent
        }
      }
    }

    // A restarted agent has a new launch, so a new entry, which takes its old tab over on a page that has one, and the
    // page adds as a tab otherwise; the old one is listed as gone, its launch kept, not connected, which a page adds no
    // tab for, until the proxy drops it.
    "a restarted agent should appear as a new entry, its old one listed as gone" {
      withProxy(screens = false, extraArgs = [AGENT_SCREENS]) {
        val first = connectAgent()
        var second: Agent? = null
        withTeardown({ stopAll(*listOfNotNull(first, second).toTypedArray()) }) {
          val firstLaunch = first.launchId
          eventually(15.seconds) { agentIds() shouldBe ["agent.$firstLaunch"] }
          first.stopSync()
          second = connectAgent()
          val secondLaunch = second.launchId
          secondLaunch shouldNotBe firstLaunch
          eventually(15.seconds) { agentIds() shouldBe ["agent.$secondLaunch"] }
          agentIds(connected = false) shouldBe ["agent.$firstLaunch"]
        }
      }
    }
  }

  private companion object {
    const val HTTP_PORT = TestPorts.SCREENS_HTTP_PORT
    const val GRPC_PORT = TestPorts.SCREENS_GRPC_PORT
    const val DASHBOARD_PORT = TestPorts.SCREENS_DASHBOARD_PORT
    const val PASSWORD = "a-long-screens-password"
    const val AGENT_SCREENS = "-Dproxy.dashboard.agentScreens=true"
    const val AGENT_LIST_PATH = "/dashboard/agent-screens"
    const val AGENT_NAME = "web-ui-agent"
    const val SCREENS_CONFIG = "config/test-configs/web-ui-screens.conf"
    const val PLAIN_CONFIG = "config/test-configs/web-ui.conf"
  }
}

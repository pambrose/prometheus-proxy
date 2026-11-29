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

package io.prometheus.harness

import com.pambrose.common.util.runCatchingCancellable
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.prometheus.Agent
import io.prometheus.Proxy
import io.prometheus.agent.dashboard.AgentDashboardHtml
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.TestPorts.RELAY_PAGES_DASHBOARD_PORT
import io.prometheus.common.TestPorts.RELAY_PAGES_HTTP_PORT
import io.prometheus.common.dashboard.DashboardAssets
import io.prometheus.common.dashboard.DashboardPage
import io.prometheus.common.dashboard.DashboardServer
import io.prometheus.common.dashboard.DashboardServer.Companion.HX_REQUEST_HEADER
import io.prometheus.common.dashboard.LoginHtml
import io.prometheus.common.startAndAwaitReady
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.TestUtils.stopAll
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.proxy.dashboard.RelayPages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.seconds
import io.ktor.server.cio.CIO as ServerCIO

// A relayed agent's dashboard on a real proxy, with a real agent connected: its pages at its launch under the proxy's
// dashboard, its scripts at the proxy's, its page's socket, which is what makes the agent send its state, and Scrape
// now through the relay, all behind the proxy's guards and login.
class ProxyRelayPagesTest : StringSpec() {
  private val base = "http://$LOOPBACK_HOST:$RELAY_PAGES_DASHBOARD_PORT"
  private val cookie = DashboardServer.cookieName("proxy", RELAY_PAGES_DASHBOARD_PORT)

  private fun pagePath(launch: String) = "/dashboard/${RelayPages.RELAY_SEGMENT}/$launch"

  private fun socketUrl(launch: String) = "ws://$LOOPBACK_HOST:$RELAY_PAGES_DASHBOARD_PORT${pagePath(launch)}/events"

  private fun HttpRequestBuilder.session(token: String?) {
    token?.also { header(HttpHeaders.Cookie, "$cookie=$it") }
  }

  // What a browser asks for when it navigates to a page.
  private suspend fun HttpClient.page(
    path: String,
    token: String? = null,
  ) = get("$base$path") {
    header(HttpHeaders.Accept, "text/html,application/xhtml+xml,*/*;q=0.8")
    session(token)
  }

  // The scripts a page's [html] loads after its head, by their URLs.
  private fun scriptsOf(html: String): List<String> =
    Regex("""<script src="([^"]+)"""").findAll(html.substringAfter("<body")).map { it.groupValues[1] }.toList()

  // A Scrape now of [path] on [launch]'s page, as its script posts it, or without the header it sends.
  private suspend fun HttpClient.scrape(
    launch: String,
    path: String = PATH,
    fromPage: Boolean = true,
    token: String? = null,
  ) = post("$base${pagePath(launch)}/scrape?path=$path") {
    if (fromPage) header(HX_REQUEST_HEADER, "true")
    session(token)
  }

  // A click on [launch]'s row of the path, as htmx asks for the detail pane.
  private suspend fun HttpClient.rowClick(launch: String) =
    get("$base${pagePath(launch)}/paths/$PATH") { header(HX_REQUEST_HEADER, "true") }

  private suspend fun DefaultClientWebSocketSession.nextText() =
    withTimeout(FRAME_PATIENCE) { (incoming.receive() as Frame.Text).readText() }

  // Reads frames until one [matches], and returns it.
  private suspend fun DefaultClientWebSocketSession.firstFrame(matches: (String) -> Boolean): String =
    withTimeout(FRAME_PATIENCE) {
      (1..MAX_FRAMES).firstNotNullOfOrNull { nextText().takeIf(matches) }
    }.shouldNotBeNull()

  init {
    "the agent's Paths page should be served at its launch, and 404 for an unknown one" {
      withRelay { _, agent, client ->
        val launch = agent.launchId
        client.page(pagePath(launch)).apply {
          status shouldBe HttpStatusCode.OK
          bodyAsText().apply {
            this shouldContain "<title>$AGENT_NAME</title>"
            this shouldContain """hx-ws:connect="${pagePath(launch)}/events""""
            // No page of it was open, so the proxy holds none of its state until this page's socket asks.
            this shouldContain "Waiting for the agent's state…"
            // Its scripts at the proxy's dashboard, which serves them, not under the agent's pages, which don't.
            scriptsOf(this) shouldBe listOf("bar.js", "dashboard.js").map { DashboardAssets.url("/dashboard", it) }
            scriptsOf(this).forEach { src ->
              client.get("$base$src").apply {
                status shouldBe HttpStatusCode.OK
                headers[HttpHeaders.ContentType] shouldBe "application/javascript; charset=UTF-8"
              }
            }
          }
        }
        client.page("${pagePath(launch)}/connection").status shouldBe HttpStatusCode.OK
        client.page("${pagePath(launch)}/paths/$PATH").status shouldBe HttpStatusCode.OK
        // A row click, before any state: nothing to swap in.
        client.rowClick(launch).status shouldBe HttpStatusCode.NoContent
        client.rowClick("NoSuchLaunch").status shouldBe HttpStatusCode.NotFound
        client.page(pagePath("NoSuchLaunch")).status shouldBe HttpStatusCode.NotFound
        client.page("${pagePath("NoSuchLaunch")}/settings").status shouldBe HttpStatusCode.NotFound
        // Outside the launch ID's pattern.
        client.page(pagePath("bad!launch")).status shouldBe HttpStatusCode.NotFound
      }
    }

    "the page's socket should get the agent's frames, and opening it should start the agent's updates" {
      withRelay { proxy, agent, client ->
        val registry = proxy.relayRegistry
        val launch = agent.launchId
        registry.page(launch).shouldNotBeNull().snapshot.shouldBeNull()

        client.webSocket(socketUrl(launch)) {
          // At once, before the agent's state comes: the status bar first (RelayPagesTest pins its markup).
          nextText().apply {
            this shouldStartWith "<span"
            this shouldContain """id="${DashboardPage.STATUS_ID}""""
          }
          send(Frame.Text("""{"select":null,"layout":"PATHS","seq":1,"search":""}"""))
          firstFrame { """id="${AgentDashboardHtml.PATH_LIST_ID}"""" in it }.apply {
            this shouldContain """${DashboardPage.VIEW_ATTR}="1""""
            this shouldContain "/$PATH"
            this shouldContain """<div id="${AgentDashboardHtml.RELAY_NOTICE_ID}" hx-swap-oob="true"></div>"""
          }
          registry.page(launch).shouldNotBeNull().snapshot.shouldNotBeNull()
          // A row click swaps in the path's detail pane alone.
          client.rowClick(launch).apply {
            status shouldBe HttpStatusCode.OK
            bodyAsText().apply {
              this shouldStartWith "<div"
              this shouldContain """id="${AgentDashboardHtml.DETAIL_ID}""""
              this shouldNotContain "<html"
            }
          }
        }
        // With the page's socket closed, nothing watches the agent, and its copy goes.
        eventually(10.seconds) { registry.page(launch).shouldNotBeNull().snapshot.shouldBeNull() }

        // A socket for a launch the proxy doesn't hold is told so.
        client.webSocket(socketUrl("NoSuchLaunch")) {
          nextText() shouldContain "This agent is no longer connected to this proxy."
        }
      }
    }

    // A page's socket reconnects on its own, as after the proxy restarts, and can open before its agent connects again.
    "a page's socket open before its agent registers should get the agent's state without a reload" {
      PrometheusRegistry.defaultRegistry.clear()
      val serverName = "relay-pages-early-${System.nanoTime()}"
      val proxy =
        startProxy(
          serverName,
          proxyPort = RELAY_PAGES_HTTP_PORT,
          args =
            listOf(
              "--dashboard",
              "--dashboard_port",
              "$RELAY_PAGES_DASHBOARD_PORT",
              "-Dproxy.dashboard.agentScreens=true",
            ),
          configArgs = CONFIG_ARG,
        )
      // Built, so its launch ID is known, but started only once its page's socket is open.
      val agent =
        startAgent(
          serverName,
          args = listOf("-Dagent.name=$AGENT_NAME", "-Dagent.dashboard.refreshIntervalSecs=1"),
          configArgs = CONFIG_ARG,
          start = false,
        )
      val client = HttpClient(CIO) { install(WebSockets) }
      try {
        client.webSocket(socketUrl(agent.launchId)) {
          // The proxy doesn't hold the launch yet: its agent hasn't registered.
          nextText() shouldContain "This agent is no longer connected to this proxy."
          send(Frame.Text("""{"select":null,"layout":"PATHS","seq":1,"search":""}"""))
          withContext(Dispatchers.IO) { agent.startSync() }
          agent.awaitInitialConnection(FRAME_PATIENCE).shouldBeTrue()
          // The agent's state, on the socket that was open before it came.
          firstFrame { """id="${AgentDashboardHtml.PATH_LIST_ID}"""" in it } shouldContain
            """${DashboardPage.VIEW_ATTR}="1""""
        }
      } finally {
        client.close()
        stopAll(agent, proxy)
      }
    }

    "Scrape now should scrape through the relay, and need the HX-Request header" {
      withRelay { _, agent, client ->
        val launch = agent.launchId
        client.scrape(launch).apply {
          status shouldBe HttpStatusCode.OK
          bodyAsText().apply {
            this shouldContain "sr-head"
            this shouldContain "up 1"
          }
        }
        // A link or form on another site can't send the header, so it can't make the agent scrape.
        client.scrape(launch, fromPage = false).status shouldBe HttpStatusCode.Forbidden
        // The agent knows no such path.
        client.scrape(launch, path = "nope").status shouldBe HttpStatusCode.NotFound
      }
    }

    "with a login set, the agent's pages should need it" {
      withRelay(login = true) { _, agent, client ->
        val launch = agent.launchId
        client.page(pagePath(launch)).apply {
          status shouldBe HttpStatusCode.SeeOther
          headers[HttpHeaders.Location].shouldNotBeNull() shouldStartWith "/dashboard/login"
        }
        client.scrape(launch).status shouldBe HttpStatusCode.Unauthorized
        client.get("$base${pagePath(launch)}/session").status shouldBe HttpStatusCode.Unauthorized
        refusedHandshake(client, launch) shouldContain "401"

        val token = logIn(client)
        val scripts =
          client.page(pagePath(launch), token).run {
            status shouldBe HttpStatusCode.OK
            // Log out, at the proxy's dashboard, which the session belongs to.
            bodyAsText() shouldContain """action="/dashboard/logout""""
            scriptsOf(bodyAsText())
          }
        // Its scripts, behind the login as the page is, which the session gets.
        scripts shouldBe listOf("bar.js", "dashboard.js").map { DashboardAssets.url("/dashboard", it) }
        scripts.forEach { src ->
          client.get("$base$src") { session(token) }.status shouldBe HttpStatusCode.OK
          client.get("$base$src").status shouldBe HttpStatusCode.Unauthorized
        }
        client.get("$base${pagePath(launch)}/session") { session(token) }.status shouldBe HttpStatusCode.NoContent
        client.scrape(launch, token = token).status shouldBe HttpStatusCode.OK
      }
    }

    "with agent screens off, the agent's pages and socket shouldn't be served" {
      withRelay(agentScreens = false) { _, agent, client ->
        val launch = agent.launchId
        client.page(pagePath(launch)).status shouldBe HttpStatusCode.NotFound
        client.scrape(launch).status shouldBe HttpStatusCode.NotFound
        refusedHandshake(client, launch) shouldContain "404"
      }
    }
  }

  // Why the handshake of [launch]'s page's socket failed, or nothing when it didn't.
  private suspend fun refusedHandshake(
    client: HttpClient,
    launch: String,
  ): String =
    // Bounded, so a handshake that's let through, and waits for a frame, fails the case rather than hanging it.
    withTimeout(FRAME_PATIENCE) {
      runCatchingCancellable { client.webSocket(socketUrl(launch)) { incoming.receive() } }
        .exceptionOrNull()?.message.orEmpty()
    }

  // Logs in on the proxy's login page and returns the session's token.
  private suspend fun logIn(client: HttpClient): String {
    val response =
      client.post("$base/dashboard/login") {
        header(HttpHeaders.Origin, base)
        setBody(
          FormDataContent(
            parameters {
              append(LoginHtml.USERNAME_FIELD, "admin")
              append(LoginHtml.PASSWORD_FIELD, PASSWORD)
              append(LoginHtml.NEXT_FIELD, "/dashboard")
            },
          ),
        )
      }
    response.status shouldBe HttpStatusCode.SeeOther
    val header = response.headers.getAll(HttpHeaders.SetCookie).orEmpty().first { it.startsWith("$cookie=") }
    return header.substringAfter("=").substringBefore(";")
  }

  // A proxy with its dashboard on, agent screens as asked, and a login when asked; a target that answers; and an agent
  // that registers the target's path, connected in-process, with its relay up when agent screens are on; all stopped
  // after.
  private suspend fun withRelay(
    agentScreens: Boolean = true,
    login: Boolean = false,
    block: suspend (Proxy, Agent, HttpClient) -> Unit,
  ) {
    PrometheusRegistry.defaultRegistry.clear()
    val serverName = "relay-pages-${System.nanoTime()}"
    val target =
      embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing { get("/metrics") { call.respondText("up 1\n") } }
      }
    val targetPort = target.startAndAwaitReady()
    val proxy =
      startProxy(
        serverName,
        proxyPort = RELAY_PAGES_HTTP_PORT,
        args =
          buildList {
            addAll(listOf("--dashboard", "--dashboard_port", "$RELAY_PAGES_DASHBOARD_PORT"))
            add("-Dproxy.dashboard.agentScreens=$agentScreens")
            if (login) add("-Dproxy.dashboard.password=$PASSWORD")
          },
        configArgs = CONFIG_ARG,
      )
    val agent =
      startAgent(
        serverName,
        args = listOf("-Dagent.name=$AGENT_NAME", "-Dagent.dashboard.refreshIntervalSecs=1"),
        configArgs = CONFIG_ARG,
      )
    val client =
      HttpClient(CIO) {
        install(WebSockets)
        followRedirects = false
      }
    try {
      agent.awaitInitialConnection(10.seconds).shouldBeTrue()
      agent.pathManager.registerPath(PATH, "http://$LOOPBACK_HOST:$targetPort/metrics")
      eventually(10.seconds) {
        client.get("http://$LOOPBACK_HOST:$RELAY_PAGES_HTTP_PORT/$PATH").status shouldBe HttpStatusCode.OK
      }
      if (agentScreens) eventually(10.seconds) { proxy.relayRegistry.isRelayed(agent.launchId).shouldBeTrue() }
      block(proxy, agent, client)
    } finally {
      client.close()
      stopAll(agent, proxy)
      target.stop(0, 0)
    }
  }

  companion object {
    private const val PATH = "relay_metrics"
    private const val AGENT_NAME = "relay-pages-agent"
    private const val PASSWORD = "relay-secret"
    private const val MAX_FRAMES = 50
    private val FRAME_PATIENCE = 15.seconds
    private val CONFIG_ARG = listOf("--config", "config/test-configs/path-takeover.conf")
  }
}

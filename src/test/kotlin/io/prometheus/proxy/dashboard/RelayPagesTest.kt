@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.dashboard

import ch.qos.logback.classic.Level
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.http.HttpStatusCode
import io.ktor.http.parametersOf
import io.mockk.every
import io.mockk.spyk
import io.prometheus.agent.dashboard.AgentDashboardHtml
import io.prometheus.agent.dashboard.AgentLayout
import io.prometheus.agent.dashboard.AgentSnapshot
import io.prometheus.agent.dashboard.RelayChrome
import io.prometheus.agent.relay.RelayDiffer
import io.prometheus.common.dashboard.DashboardAssets
import io.prometheus.common.dashboard.DashboardPage
import io.prometheus.common.dashboard.DashboardServer
import io.prometheus.common.dashboard.RowFilter
import io.prometheus.common.dashboard.ScrapeNowLimits
import io.prometheus.common.dashboard.ScrapeNowResult
import io.prometheus.common.captureLogs
import io.prometheus.common.dashboard.bodyScripts
import io.prometheus.common.dashboard.scriptTags
import io.prometheus.common.dashboard.scriptText
import io.prometheus.grpc.DashboardRequest
import io.prometheus.grpc.ScrapeNowRequest
import io.prometheus.grpc.dashboardUpdate
import io.prometheus.grpc.relayScrapeSummary
import io.prometheus.grpc.scrapeNowReply
import io.prometheus.proxy.relay.AgentRelayRegistry
import io.prometheus.proxy.relay.OpenPages
import io.prometheus.proxy.relay.RelayCopy
import io.prometheus.proxy.relay.RelayFootprint
import io.prometheus.proxy.relay.RelayLimits
import io.prometheus.proxy.relay.feed
import io.prometheus.proxy.relay.relayBaseBytes
import io.prometheus.proxy.relay.relayCopyBytes
import io.prometheus.proxy.relay.relayLimits
import io.prometheus.proxy.relay.relaySnapshot
import io.prometheus.proxy.relay.relayView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.html.html
import kotlinx.html.stream.createHTML
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.Duration.Companion.seconds
import io.prometheus.agent.dashboard.AgentView as AgentPageView

// The agents' dashboards the proxy serves through the relay, drawn from a registry fed the full state an agent's differ
// sends, as the agent's stream would.
class RelayPagesTest : StringSpec() {
  // A registry whose launch L1 is served by agent 1, its relay up and a page open on it, holding the full state of
  // [snapshot] when given, as the agent's differ sends it, and its requests to the agent. With no [snapshot], the agent
  // registers as [name].
  private class Relayed(
    snapshot: AgentSnapshot? = relaySnapshot([relayView("orders")]),
    maxCopyBytes: Long = RelayLimits.MAX_COPY_BYTES,
    maxTotalBytes: Long = Long.MAX_VALUE,
    name: String = relaySnapshot().agentName,
  ) {
    val registry =
      AgentRelayRegistry(relayLimits(MAX_FIELD), MAX_PATHS, maxCopyBytes = maxCopyBytes, maxTotalBytes = maxTotalBytes)

    // The launches a page is open on, L1's first.
    val openPages = OpenPages(registry)

    // Agent 1's streams: with no [snapshot], it registers as [name] and sends nothing.
    private val streams =
      openPages.connect(
        AGENT_ID,
        LAUNCH,
        snapshot ?: relaySnapshot(agentName = name),
        snapshot?.let { RelayDiffer(AGENT_ID).full(it) }.orEmpty(),
      )
    val requests: ReceiveChannel<DashboardRequest> = streams.requests
    val generation: Long = streams.generation

    init {
      // The watch the open page sent.
      requests.tryReceive().getOrThrow().hasWatch().shouldBeTrue()
    }

    // The relayed pages, with Scrape now on.
    val pages = RelayPages(registry, scrapeNowEnabled = true)

    // Sends the agent's full state of [snapshot], as a new watch would.
    fun feed(snapshot: AgentSnapshot) = registry.feed(AGENT_ID, generation, RelayDiffer(AGENT_ID).full(snapshot))

    // L1's page showing [view], as [relayPages] renders it.
    fun page(
      view: AgentPageView = AgentPageView(),
      loginEnabled: Boolean = false,
      relayPages: RelayPages = pages,
    ) = createHTML().html {
      with(relayPages) { renderRelayPage(registry.page(LAUNCH).shouldNotBeNull(), LAUNCH, view, BASE, loginEnabled) }
    }
  }

  // The start of a frame: the status bar, stamped with the page's message count, [seq].
  private fun statusBar(seq: Int) =
    """<span class="bar-right" id="${DashboardPage.STATUS_ID}" hx-swap-oob="true" ${DashboardPage.VIEW_ATTR}="$seq""""

  // The ids of the regions a frame replaces out of band.
  private fun pushedIds(frame: String): List<String> =
    Regex("""id="([^"]+)" hx-swap-oob="true"""").findAll(frame).map { it.groupValues[1] }.toList()

  // The subject a relayed page hands dashboard.js, which its announcements name as its socket's end.
  private fun subjectOf(page: String): String =
    scriptTags(page).last().second.shouldNotBeNull().getValue("subject").jsonPrimitive.content

  // Agent [agentId] answering the next Scrape now [requests] brings, on its update stream [generation]: a scrape of the
  // path that went as [outcome] says, or, with a [refusal], refused for it. The request it answered.
  private fun CoroutineScope.answerScrapeNow(
    registry: AgentRelayRegistry,
    agentId: String,
    generation: Long,
    requests: ReceiveChannel<DashboardRequest>,
    outcome: String = "success",
    refusal: String? = null,
  ): Deferred<ScrapeNowRequest> =
    async {
      val request = requests.receive().scrapeNow
      val reply =
        scrapeNowReply {
          requestId = request.requestId
          if (refusal == null) {
            summary =
              relayScrapeSummary {
                path = request.path
                statusCode = 200
                this.outcome = outcome
              }
          } else {
            refusedStatus = 404
            refusedReason = refusal
          }
        }
      registry.apply(agentId, generation, dashboardUpdate { scrapeNow = reply }).shouldBeNull()
      request
    }

  init {
    "a relayed agent's page should draw its paths with the proxy's assets" {
      val relayed = Relayed()
      relayed.page(loginEnabled = true).apply {
        this shouldContain "<title>agent-1</title>"
        this shouldContain """<span class="brand-name">agent-1</span>"""
        // The links and the socket at the agent's relay base, the assets and Log out at the proxy's.
        this shouldContain """hx-ws:connect="$RELAY_BASE/events""""
        this shouldContain """href="$RELAY_BASE/connection""""
        this shouldContain """hx-get="$RELAY_BASE/paths/orders""""
        this shouldContain """src="$BASE/${DashboardServer.ASSET_DIR}/htmx.min.js""""
        this shouldContain """action="$BASE/logout""""
        this shouldNotContain """src="$RELAY_BASE/assets"""
        // The page's scripts at the proxy's base, under which they're served, and the agent's under the proxy, its
        // socket's end.
        scriptTags(this).map { it.first } shouldBe
          ["bar.js", "dashboard.js"].map { "$BASE/assets/app/${DashboardAssets.VERSION}/$it" }
        subjectOf(this) shouldBe "proxy"
        this shouldContain """data-scrape-url="$RELAY_BASE/scrape""""
        this shouldContain "/orders"
        // Nothing to say while the agent is connected and its state current.
        this shouldContain """<div id="${AgentDashboardHtml.RELAY_NOTICE_ID}"></div>"""
      }
    }

    "a disconnected agent's page should say so, with the time of its state" {
      val relayed = Relayed()
      val pages = relayed.pages
      relayed.registry.requestsEnded(AGENT_ID, relayed.requests)
      relayed.page().apply {
        this shouldContain "The agent's dashboard is unavailable. Showing its state from <time datetime="
        this shouldContain "/orders"
      }

      relayed.registry.removed(AGENT_ID)
      relayed.page().apply {
        this shouldContain "The agent is disconnected. Showing its state from <time datetime="
        // Still the last state it got.
        this shouldContain "/orders"
      }
      pages.frame(RelayView(LAUNCH, AgentPageView(seq = 1)), null, BASE).text shouldContain
        "The agent is disconnected. Showing its state from <time datetime="
    }

    "a page of an agent whose state is larger than the proxy keeps should say it shows part of it while connected" {
      val views = (1..5).map { relayView("p$it") }
      val rowBytes = RelayFootprint.row(views.first())
      val relayed = Relayed(relaySnapshot(views), maxCopyBytes = relayBaseBytes() + rowBytes * 2 + rowBytes / 2)
      val pages = relayed.pages
      relayed.registry.page(LAUNCH).shouldNotBeNull().partial shouldBe RelayCopy.Partial.TOO_LARGE
      relayed.page().apply {
        this shouldContain """<div id="${AgentDashboardHtml.RELAY_NOTICE_ID}">${RelayPageHtml.TRUNCATED}</div>"""
        this shouldContain "/p2"
        this shouldNotContain "/p3"
      }
      pages.frame(RelayView(LAUNCH, AgentPageView(seq = 1)), null, BASE).text shouldContain RelayPageHtml.TRUNCATED

      // The relay down, or the agent gone, is said instead.
      relayed.registry.requestsEnded(AGENT_ID, relayed.requests)
      relayed.page().apply {
        this shouldContain RelayPageHtml.UNAVAILABLE
        this shouldNotContain RelayPageHtml.TRUNCATED
      }
      relayed.registry.removed(AGENT_ID)
      relayed.page().apply {
        this shouldContain RelayPageHtml.DISCONNECTED
        this shouldNotContain RelayPageHtml.TRUNCATED
      }
    }

    // A path past maxPathLength is one path too long, not a state too large, so the notice names a refused path too.
    "a page of an agent with a path the proxy refuses should say it shows part of the state, naming a refused path" {
      val relayed = Relayed(relaySnapshot([relayView("orders"), relayView("p".repeat(MAX_FIELD + 1))]))
      relayed.registry.page(LAUNCH).shouldNotBeNull().partial shouldBe RelayCopy.Partial.TOO_LARGE
      relayed.page().apply {
        this shouldContain """<div id="${AgentDashboardHtml.RELAY_NOTICE_ID}">${RelayPageHtml.TRUNCATED}</div>"""
        this shouldContain "names a path the proxy refuses."
        this shouldContain "/orders"
      }
    }

    "a page of an agent whose state the proxy's total leaves no room for should say the total is why" {
      val views = (1..5).map { relayView("p$it") }
      val rowBytes = RelayFootprint.row(views.first())
      // The copy's own budget holds the whole state; the total, with no other copy to let go of, holds two rows.
      val relayed = Relayed(relaySnapshot(views), maxTotalBytes = relayBaseBytes() + rowBytes * 2 + rowBytes / 2)
      relayed.registry.page(LAUNCH).shouldNotBeNull().partial shouldBe RelayCopy.Partial.TOTAL_FULL
      relayed.page().apply {
        this shouldContain """<div id="${AgentDashboardHtml.RELAY_NOTICE_ID}">${RelayPageHtml.ROOM_FULL}</div>"""
        this shouldContain "/p2"
        this shouldNotContain "/p3"
        this shouldNotContain RelayPageHtml.TRUNCATED
      }
    }

    "a page of an agent sending its state again should say so while it shows the new state in part, and not after" {
      val views = (1..5).map { relayView("p$it") }
      val rowBytes = RelayFootprint.row(views.first())
      // Room for the state shown and the new one's header and two rows beside it, so the third takes the shown one's.
      val relayed = Relayed(relaySnapshot(views), maxCopyBytes = relayBaseBytes() * 2 + rowBytes * 7)
      val again = RelayDiffer(AGENT_ID).full(relaySnapshot(views))
      relayed.registry.feed(AGENT_ID, relayed.generation, again.dropLast(1))
      relayed.registry.page(LAUNCH).shouldNotBeNull().partial shouldBe RelayCopy.Partial.RESENDING
      relayed.page().apply {
        this shouldContain """<div id="${AgentDashboardHtml.RELAY_NOTICE_ID}">${RelayPageHtml.RESENDING}</div>"""
        this shouldNotContain RelayPageHtml.TRUNCATED
      }
      relayed.pages.frame(RelayView(LAUNCH, AgentPageView(seq = 1)), null, BASE).text shouldContain
        RelayPageHtml.RESENDING

      // Once the agent ends it, the whole of the new state shows, with nothing to say.
      relayed.registry.feed(AGENT_ID, relayed.generation, again.takeLast(1))
      relayed.registry.page(LAUNCH).shouldNotBeNull().truncated.shouldBeFalse()
      relayed.page().apply {
        this shouldContain """<div id="${AgentDashboardHtml.RELAY_NOTICE_ID}"></div>"""
        this shouldContain "/p5"
      }
    }

    "a page of a gone agent whose state the proxy let go of for another's room should say so" {
      val sent = relaySnapshot([relayView("orders")])
      val relayed = Relayed(sent, maxTotalBytes = relayCopyBytes(sent) + relayCopyBytes(sent) / 2)
      val registry = relayed.registry
      registry.removed(AGENT_ID)
      relayed.page() shouldContain "/orders"

      // Another agent shown takes the room of the gone one's state, whose page is still open.
      relayed.openPages.connect("2", "L2", sent.copy(agentName = "agent-2"))
      registry.page(LAUNCH).shouldNotBeNull().released.shouldBeTrue()
      relayed.page().apply {
        this shouldContain """<div id="${AgentDashboardHtml.RELAY_NOTICE_ID}">${RelayPageHtml.RELEASED}</div>"""
        this shouldNotContain RelayPageHtml.DISCONNECTED
        this shouldNotContain "/orders"
      }
      relayed.pages.frame(RelayView(LAUNCH, AgentPageView(seq = 1)), null, BASE).text shouldContain
        RelayPageHtml.RELEASED
    }

    "an unchanged state and view should push nothing" {
      val relayed = Relayed()
      val pages = relayed.pages
      val view = RelayView(LAUNCH, AgentPageView(seq = 1))
      val first = pages.frame(view, null, BASE)
      first.text shouldStartWith
        statusBar(1)
      first.text shouldContain """id="${AgentDashboardHtml.PATH_LIST_ID}" hx-swap-oob="true""""

      pages.frame(view, first.sent, BASE).text shouldBe ""

      // A new message from the page, or a new state from the agent, pushes again.
      val next = RelayView(LAUNCH, AgentPageView(seq = 2))
      pages.frame(next, first.sent, BASE).text shouldContain """${DashboardPage.VIEW_ATTR}="2""""
      relayed.feed(relaySnapshot([relayView("orders"), relayView("payments")]))
      pages.frame(view, first.sent, BASE).text shouldContain "/payments"
    }

    // The registry adds the launch's start to the title of two connected agents of one name, which changes the first's
    // title without a new version of its page: its open page is pushed the title at the next tick all the same.
    "a page whose title changes, as a second agent of its name connects, should be pushed the new title" {
      val relayed = Relayed()
      val pages = relayed.pages
      val view = RelayView(LAUNCH, AgentPageView(seq = 1))
      val first = pages.frame(view, null, BASE)
      first.text shouldContain """${DashboardPage.TITLE_ATTR}="agent-1""""
      val version = relayed.registry.page(LAUNCH).shouldNotBeNull().version

      relayed.registry.register("2", "L2", "agent-1", "").shouldBeNull()
      relayed.registry.page(LAUNCH).shouldNotBeNull().version shouldBe version
      val renamed = pages.frame(view, first.sent, BASE)
      renamed.text shouldContain """${DashboardPage.TITLE_ATTR}="agent-1 (L1)""""
      pages.frame(view, renamed.sent, BASE).text shouldBe ""
    }

    "before the first state, the page should wait, holding every region a push fills, its live region outside them" {
      val relayed = Relayed(snapshot = null)
      val pages = relayed.pages
      val chrome = RelayChrome("agent-1", null)
      AgentLayout.entries.forEach { layout ->
        val view = AgentPageView(layout)
        val waiting = relayed.page(view)
        waiting shouldContain "Waiting for the agent's state…"
        waiting shouldContain """hx-ws:connect="$RELAY_BASE/events""""
        waiting shouldContain "<title>agent-1</title>"
        // The page's script, which says what the page shows, and names the proxy as its socket's end, in the head, as
        // on a page with the agent's state.
        scriptTags(waiting).map { it.first } shouldBe
          ["bar.js", "dashboard.js"].map { DashboardAssets.url(BASE, it) }
        bodyScripts(waiting).shouldBeEmpty()
        subjectOf(waiting) shouldBe "proxy"
        // Every region a frame for the view replaces is there for it to replace.
        val ids = pushedIds(AgentDashboardHtml.agentFrame(relaySnapshot(), view, null, RELAY_BASE, chrome).text)
        ids.shouldNotBeEmpty()
        ids.forEach { waiting shouldContain """id="$it"""" }
        // dashboard-constraints.md: the live region stays outside every pushed region.
        val live = Regex("""<div [^>]*id="${DashboardPage.ANNOUNCER_ID}"[^>]*>(.*?)</div>""").find(waiting)
        live.shouldNotBeNull().groupValues[1] shouldBe ""
      }
      // The search, outside the regions a push replaces, so it works once the state comes.
      relayed.page(AgentPageView(AgentLayout.PATHS)) shouldContain
        """id="${DashboardPage.FILTER_QUERY_ID}""""
      relayed.page(AgentPageView(AgentLayout.ACTIVITY)) shouldContain
        """id="${DashboardPage.FILTER_QUERY_ID}""""

      val frame = pages.frame(RelayView(LAUNCH, AgentPageView(seq = 3)), null, BASE).text
      frame shouldStartWith
        statusBar(3)
      frame shouldContain "Waiting for the agent's state…"
      frame shouldNotContain DashboardPage.ANNOUNCER_ID

      // The first state fills the page.
      relayed.feed(relaySnapshot([relayView("orders")]))
      pages.frame(RelayView(LAUNCH, AgentPageView(seq = 3)), null, BASE).text.apply {
        this shouldContain """id="${AgentDashboardHtml.PATH_LIST_ID}" hx-swap-oob="true""""
        this shouldContain "/orders"
        this shouldContain """<div id="${AgentDashboardHtml.RELAY_NOTICE_ID}" hx-swap-oob="true"></div>"""
      }
    }

    "a socket for a launch the registry doesn't hold should be told the agent has gone, once" {
      val pages = RelayPages(AgentRelayRegistry(relayLimits(MAX_FIELD), MAX_PATHS), scrapeNowEnabled = true)
      val view = RelayView("L9", AgentPageView(seq = 2))
      val gone = pages.frame(view, null, BASE)
      gone.text shouldStartWith
        statusBar(2)
      // The page keeps its title: nothing names the agent any more.
      gone.text shouldNotContain DashboardPage.TITLE_ATTR
      gone.text shouldContain "This agent is no longer connected to this proxy."
      pages.frame(view, gone.sent, BASE).text shouldBe ""
    }

    "the Scrape now button should show only while both the agent and the proxy allow it" {
      val selected = AgentPageView(selectedPath = "orders")
      // The script and the stylesheet name the button's class too, so its id and the panel's route are what say.
      val button = """id="${DashboardPage.SCRAPE_ID_PREFIX}orders""""
      val panel = """${DashboardPage.SCRAPE_URL_ATTR}=""""
      val on = Relayed()
      on.page(selected).apply {
        this shouldContain button
        this shouldContain panel
      }
      on.page(selected, relayPages = RelayPages(on.registry, scrapeNowEnabled = false)).apply {
        this shouldNotContain button
        this shouldNotContain panel
      }
      RelayPages(on.registry, scrapeNowEnabled = false)
        .frame(RelayView(LAUNCH, selected), null, BASE)
        .text shouldNotContain button

      val agentOff = Relayed(relaySnapshot([relayView("orders")]).copy(scrapeNowEnabled = false))
      agentOff.page(selected) shouldNotContain button
    }

    "Scrape now should go through the registry, within limits of its own keyed by launch and path" {
      val relayed = Relayed()
      val pages = relayed.pages
      pages.scrape("bad id!", "orders", "10.0.0.1").shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe
        HttpStatusCode.NotFound
      // An agent the registry can't ask now is refused by it, saying why, without spending the path's cooldown.
      pages.scrape("L9", "orders", "10.0.0.1").shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe
        HttpStatusCode.ServiceUnavailable

      val answering = answerScrapeNow(relayed.registry, AGENT_ID, relayed.generation, relayed.requests)
      pages.scrape(LAUNCH, "/orders", "10.0.0.1").shouldBeInstanceOf<ScrapeNowResult.Done>().summary.path shouldBe
        "orders"
      answering.await().apply {
        path shouldBe "orders"
        client shouldBe "10.0.0.1"
      }

      // The path's cooldown, under its launch, the leading slash or none.
      pages.scrape(LAUNCH, "orders", "10.0.0.1").shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe
        HttpStatusCode.TooManyRequests
    }

    // The agent drops a leading slash, and its path manager another, so "//orders" was scraped as orders, under a
    // cooldown apart from orders', and the proxy's log named //orders (December 16 review, #58).
    "a relayed Scrape now of a path with a slash left after its leading one should be refused, never sent" {
      val relayed = Relayed()
      val answer = withTimeoutOrNull(2.seconds) { relayed.pages.scrape(LAUNCH, "//orders", "10.0.0.1") }

      answer shouldBe
        ScrapeNowResult.Refused(HttpStatusCode.NotFound, "//orders isn't configured, discovered, or registered")
      relayed.requests.tryReceive().getOrNull().shouldBeNull()
    }

    "each agent's Scrape nows should be counted on their own, so one agent's never refuse another's" {
      val relayed = Relayed(relaySnapshot((1..5).map { relayView("p$it") }))
      val pages = relayed.pages
      val other = relayed.openPages.connect("2", "L2", relaySnapshot([relayView("orders")], agentName = "agent-2"))
      other.requests.tryReceive().getOrThrow().hasWatch().shouldBeTrue()

      // Agent 1 answers none of its own: the most at once wait for it, and one more is refused.
      val waiting =
        (1..ScrapeNowLimits.MAX_CONCURRENT).map {
          async(start = CoroutineStart.UNDISPATCHED) { pages.scrape(LAUNCH, "p$it", "10.0.0.1") }
        }
      pages.scrape(LAUNCH, "p5", "10.0.0.1").shouldBeInstanceOf<ScrapeNowResult.Refused>().apply {
        status shouldBe HttpStatusCode.TooManyRequests
        reason shouldBe "${ScrapeNowLimits.MAX_CONCURRENT} dashboard scrapes are running"
      }

      // Agent 2's still goes through, and is answered.
      answerScrapeNow(relayed.registry, "2", other.generation, other.requests)
      pages.scrape("L2", "orders", "10.0.0.1").shouldBeInstanceOf<ScrapeNowResult.Done>().summary.path shouldBe "orders"
      waiting.forEach { it.cancelAndJoin() }
    }

    // The page asked whether the relay was up, and for a relay down had the registry refuse the scrape, to say why: a
    // relay that came up in between had the registry send it, outside the limits and unlogged (December 16 review,
    // #21). Asked of the registry without sending, a relay that comes up in between leaves one refusal to retry.
    "a Scrape now racing the relay coming up should be refused, never sent outside the limits" {
      val registry = spyk(AgentRelayRegistry(relayLimits(MAX_FIELD), MAX_PATHS))
      registry.register(AGENT_ID, LAUNCH, "a", "").shouldBeNull()
      val requests = registry.openRequests(AGENT_ID).shouldNotBeNull()
      // The relay comes up, as the agent's update stream opens, just after the page asks whether it's up.
      every { registry.isRelayed(LAUNCH) } answers { callOriginal().also { registry.openUpdates(AGENT_ID) } }
      every { registry.scrapeNowRefusal(LAUNCH) } answers { callOriginal().also { registry.openUpdates(AGENT_ID) } }
      val pages = RelayPages(registry, scrapeNowEnabled = true)

      val result = async { pages.scrape(LAUNCH, "orders", "10.0.0.1") }
      val answer = withTimeoutOrNull(2.seconds) { result.await() }
      result.cancelAndJoin()

      requests.tryReceive().getOrNull().shouldBeNull()
      answer.shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe HttpStatusCode.ServiceUnavailable
    }

    // The relay that went down just after the page asked had the registry refuse the scrape after the limits took the
    // path's cooldown, so a retry once the relay came back was refused as too soon (December 16 review, #21).
    "a Scrape now the registry never sent, its relay gone down meanwhile, should spend no cooldown" {
      val registry = spyk(AgentRelayRegistry(relayLimits(MAX_FIELD), MAX_PATHS))
      registry.register(AGENT_ID, LAUNCH, "a", "").shouldBeNull()
      val requests = registry.openRequests(AGENT_ID).shouldNotBeNull()
      val first = registry.openUpdates(AGENT_ID)
      // The relay goes down, as the agent's update stream ends, just after the page first asks whether it's up.
      var down = false
      val goDown = { if (!down) registry.updatesEnded(AGENT_ID, first).also { down = true } }
      every { registry.isRelayed(LAUNCH) } answers { callOriginal().also { goDown() } }
      every { registry.scrapeNowRefusal(LAUNCH) } answers { callOriginal().also { goDown() } }
      val pages = RelayPages(registry, scrapeNowEnabled = true)

      pages.scrape(LAUNCH, "orders", "10.0.0.1").shouldBeInstanceOf<ScrapeNowResult.Refused>().status shouldBe
        HttpStatusCode.ServiceUnavailable

      // The relay comes back, and the retry reaches the agent, which answers it.
      val again = registry.openUpdates(AGENT_ID)
      val answering = answerScrapeNow(registry, AGENT_ID, again, requests)
      val retried = withTimeoutOrNull(2.seconds) { pages.scrape(LAUNCH, "orders", "10.0.0.1") }
      answering.cancelAndJoin()

      retried.shouldBeInstanceOf<ScrapeNowResult.Done>().summary.path shouldBe "orders"
    }

    // The cooldown is keyed by launch and path, so one agent's click never holds another's path of the same name; and a
    // scrape refused as its relay is down spends none of it, so the first once the relay is back goes through.
    "a relayed Scrape now's cooldown should be its launch's own, and spent by no scrape a relay down refused" {
      val relayed = Relayed(relaySnapshot([relayView("orders"), relayView("payments")]))
      val (pages, registry) = relayed.pages to relayed.registry
      val other = relayed.openPages.connect("2", "L2", relaySnapshot([relayView("orders")], agentName = "agent-2"))
      other.requests.tryReceive().getOrThrow().hasWatch().shouldBeTrue()

      answerScrapeNow(registry, AGENT_ID, relayed.generation, relayed.requests)
      pages.scrape(LAUNCH, "orders", "10.0.0.1").shouldBeInstanceOf<ScrapeNowResult.Done>()
      answerScrapeNow(registry, "2", other.generation, other.requests)
      pages.scrape("L2", "orders", "10.0.0.1").shouldBeInstanceOf<ScrapeNowResult.Done>()

      registry.requestsEnded(AGENT_ID, relayed.requests)
      pages.scrape(LAUNCH, "payments", "10.0.0.1") shouldBe
        ScrapeNowResult.Refused(HttpStatusCode.ServiceUnavailable, "The agent's dashboard relay is down")

      val requests = registry.openRequests(AGENT_ID).shouldNotBeNull()
      requests.receive().hasWatch().shouldBeTrue()
      answerScrapeNow(registry, AGENT_ID, relayed.generation, requests)
      pages.scrape(LAUNCH, "payments", "10.0.0.1").shouldBeInstanceOf<ScrapeNowResult.Done>().summary.path shouldBe
        "payments"
    }

    // The proxy's own record of a relayed scrape, beside the agent's, which a hostile agent could leave out or forge
    // (December 4 audit, #23): the agent's outcome and reason escaped, so neither can forge a line of the proxy's log.
    "each relayed Scrape now should be logged by the proxy, with the agent's words escaped" {
      val relayed = Relayed(relaySnapshot([relayView("orders"), relayView("payments")]))
      val pages = relayed.pages
      val logged =
        captureLogs<RelayPages> {
          answerScrapeNow(relayed.registry, AGENT_ID, relayed.generation, relayed.requests, outcome = "ok\nforged")
          pages.scrape(LAUNCH, "orders", "10.0.0.1").shouldBeInstanceOf<ScrapeNowResult.Done>()
          pages.scrape(LAUNCH, "orders", "10.0.0.1").shouldBeInstanceOf<ScrapeNowResult.Refused>()
          answerScrapeNow(relayed.registry, AGENT_ID, relayed.generation, relayed.requests, refusal = "no\rforged")
          pages.scrape(LAUNCH, "payments", "10.0.0.2").shouldBeInstanceOf<ScrapeNowResult.Refused>()
        }
      val scrape = "Relayed dashboard scrape of"
      logged.map { it.formattedMessage } shouldBe
        [
          "$scrape /orders on launch L1 from 10.0.0.1: 200 ok\\nforged in 0 ms",
          "$scrape /orders on launch L1 from 10.0.0.1: refused, 429 /orders was scraped from the dashboard less than " +
            "${ScrapeNowLimits.COOLDOWN} ago",
          "$scrape /payments on launch L1 from 10.0.0.2: refused, 502 no\\rforged",
        ]
      logged.map { it.level } shouldBe List(3) { Level.INFO }
    }

    // An agent names itself, and the name is a relayed page's title, its brand, and each frame's status bar title,
    // after the frame's number: escaped, so no markup of the agent's runs on the proxy's origin, and dashboard.js,
    // whose greedy match takes a tag's last data-view, reads each frame's own number, never a "0" the name forges,
    // which would have every viewer's page drop each frame as stale.
    "a hostile agent name should be escaped in the page and its frames, and forge no frame's number" {
      val name = """x" data-view="0" <b>"""
      val frameNumber = Regex(FRAME_NUMBER.find(scriptText("dashboard.js")).shouldNotBeNull().groupValues[1])

      fun String.shouldHoldNameEscaped() {
        this shouldNotContain "<b>"
        this shouldNotContain "x\" data-view"
        this shouldContain "x&quot; data-view=&quot;0&quot; &lt;b&gt;"
      }

      fun Relayed.shouldEscapeName(seq: Long) {
        page().shouldHoldNameEscaped()
        pages.frame(RelayView(LAUNCH, AgentPageView(seq = seq)), null, BASE).text.apply {
          shouldHoldNameEscaped()
          frameNumber.find(this).shouldNotBeNull().groupValues[1] shouldBe "$seq"
        }
      }

      // Before the agent's state comes, the waiting page, and after, the agent's.
      Relayed(snapshot = null, name = name).shouldEscapeName(7)
      Relayed(relaySnapshot([relayView("orders")], agentName = name)).shouldEscapeName(8)
    }

    "an agent's change should push to its own pages alone" {
      val relayed = Relayed()
      val pages = relayed.pages
      // Subscribed before the change, which a shared flow keeps for no one who comes later.
      val change = async(start = CoroutineStart.UNDISPATCHED) { pages.targetedChanges.first() }
      relayed.feed(relaySnapshot([relayView("payments")]))
      val matches = change.await()
      matches(RelayView(LAUNCH, null)).shouldBeTrue()
      matches(RelayView("L2", null)).shouldBeFalse()
      matches(ProxyView(DashboardLayout.AGENT, null, 0L, RowFilter.NONE)).shouldBeFalse()
    }

    "the open pages of an agent should be its viewers, and none of the proxy's own" {
      val relayed = Relayed()
      val pages = relayed.pages
      pages.viewsChanged([RelayView(LAUNCH, null), RelayView(LAUNCH, AgentPageView()), null])
      relayed.registry.page(LAUNCH).shouldNotBeNull().snapshot.shouldNotBeNull()
      // A connected agent's copy goes once no page of it is open; the proxy's pages don't count.
      pages.viewsChanged([ProxyView(DashboardLayout.AGENT, null, 0L, RowFilter.NONE), null])
      relayed.requests.tryReceive().getOrThrow().hasUnwatch().shouldBeTrue()
      relayed.registry.page(LAUNCH).shouldNotBeNull().snapshot.shouldBeNull()
    }

    "a page's socket should name its agent by the route, and a page of the proxy's own by none" {
      val pages = RelayPages(AgentRelayRegistry(relayLimits(MAX_FIELD), MAX_PATHS), scrapeNowEnabled = true)
      pages.initialView(parametersOf(RelayPages.LAUNCH_PARAM, LAUNCH)) shouldBe RelayView(LAUNCH, null)
      pages.initialView(parametersOf()).shouldBeNull()
      // A launch ID that can't be one names no agent the registry could hold.
      pages.initialView(parametersOf(RelayPages.LAUNCH_PARAM, "bad id!")) shouldBe RelayView("", null)

      val message = """{"select":"orders%2Fv1","layout":"CONNECTION","seq":4,"search":"?q=ord"}"""
      pages.parseView(message, parametersOf(RelayPages.LAUNCH_PARAM, LAUNCH)) shouldBe
        RelayView(LAUNCH, AgentPageView(AgentLayout.CONNECTION, "orders/v1", 4, RowFilter.of("ord", false)))
      pages.parseView(message, parametersOf()).shouldBeNull()
      // A message it can't read shows the page's first view, never another launch's.
      pages.parseView("not json", parametersOf(RelayPages.LAUNCH_PARAM, LAUNCH)) shouldBe
        RelayView(LAUNCH, AgentPageView())
    }
  }

  private companion object {
    const val AGENT_ID = "1"
    const val LAUNCH = "L1"
    const val BASE = "/dashboard"
    const val RELAY_BASE = "$BASE/${RelayPages.RELAY_SEGMENT}/$LAUNCH"
    const val MAX_FIELD = 1_000
    const val MAX_PATHS = 100

    // dashboard.js's match of a frame's number, the regex literal it execs on each frame.
    val FRAME_NUMBER = Regex("""/(\^<span[^\n]*?)/\.exec""")
  }
}

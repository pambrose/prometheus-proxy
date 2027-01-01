@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.dashboard

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.prometheus.common.dashboard.DashboardAssets
import io.prometheus.common.dashboard.DashboardCss
import io.prometheus.common.dashboard.DashboardPage
import io.prometheus.common.dashboard.LoginHtml
import io.prometheus.common.dashboard.bodyScripts
import io.prometheus.common.dashboard.inlineScripts
import io.prometheus.common.dashboard.scriptTags
import io.prometheus.common.dashboard.shouldPrecede
import io.prometheus.proxy.AgentAuthManager.Companion.LEGACY_IDENTITY_NAME
import io.prometheus.proxy.dashboard.DashboardFixtures.PROXY_NAME
import io.prometheus.proxy.dashboard.ScreensHtml.renderScreens
import io.prometheus.proxy.relay.AgentRelayRegistry
import kotlinx.html.html
import kotlinx.html.stream.createHTML
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * The proxy's screens page, [ScreensHtml]: a tab and a pane per screen, the proxy's first, the markup its script
 * (`screens.js`, [ScreensScript]) reads, every name escaped, the dashboards' head, tabs, and bar, and its scripts'
 * tags. Its route and login are `ProxyScreensTest`'s, and its script's behavior `ScreensScriptTest`'s.
 */
class ScreensHtmlTest : StringSpec() {
  private val screens =
    Screen.parseAll(
      [
        Screen.Entry(name = "agent-east", url = "http://a:8095/dashboard"),
        Screen.Entry(name = "Grafana", url = "http://g:3000", start = "/d/x?kiosk"),
      ],
    )

  // Two connected agents, by title, as the relay registry lists them: the first's relay up, the second's down.
  private val agents =
    [
      AgentRelayRegistry.Tab(launch = "LaunchA", title = "alpha", relayUp = true, name = "alpha"),
      AgentRelayRegistry.Tab(launch = "LaunchB", title = "beta", relayUp = false, name = "beta"),
    ]

  private fun page(
    screens: List<Screen> = this.screens,
    routeBase: String = "/dashboard",
    loginEnabled: Boolean = false,
    agents: List<AgentRelayRegistry.Tab> = [],
    agentScreens: Boolean = false,
  ) = createHTML().html {
    renderScreens(ScreensHtml.Page(PROXY_NAME, routeBase, screens, loginEnabled, agents, agentScreens))
  }

  // What the agent list gives each of [tabs] as its namesake, in its order.
  private fun namesakesOf(tabs: List<AgentRelayRegistry.Tab>): List<String> =
    Json.parseToJsonElement(ScreensHtml.agentList(tabs, "")).jsonArray
      .map { it.jsonObject.getValue("namesake").jsonPrimitive.content }

  // The values of [attribute] on the elements of [tag] with [cssClass], in the page's order.
  private fun String.attributeValues(
    tag: String,
    cssClass: String,
    attribute: String,
  ): List<String> =
    Regex("""<$tag\b[^>]*class="$cssClass\b[^"]*"[^>]*>""")
      .findAll(this)
      .map { Regex("""\s$attribute="([^"]*)"""").find(it.value)?.groupValues?.get(1).orEmpty() }
      .toList()

  init {
    // ==================== Tabs and panes ====================

    "the tabs and panes should come in the config's order, after the proxy's" {
      page().apply {
        attributeValues("a", "screen", "data-screen") shouldBe ["proxy", "agent-east", "grafana"]
        attributeValues("section", "pane", "data-screen") shouldBe ["proxy", "agent-east", "grafana"]
        attributeValues("a", "screen", "href") shouldBe ["#proxy", "#agent-east", "#grafana"]
      }
    }

    "the proxy's tab should be named for the proxy, and be the current one" {
      page().apply {
        this shouldContain """<nav class="nav" id="${ScreensHtml.NAV_ID}" aria-label="Screens">"""
        this shouldContain
          """<a href="#proxy" class="screen on" data-screen="proxy" aria-current="page" title="$PROXY_NAME">"""
        this shouldContain """><span class="name">$PROXY_NAME</span> <span class="sr-only state">checking</span></a>"""
        Regex("""aria-current="page"""").findAll(this).count() shouldBe 1
      }
    }

    // A long name is cut with an ellipsis, so a tab can't take the row; its tooltip gives it whole.
    "each tab should carry its full name in a tooltip, and its name in a span the bar can cut" {
      page().apply {
        attributeValues("a", "screen", "title") shouldBe [PROXY_NAME, "agent-east", "Grafana"]
        this shouldContain """<span class="name">agent-east</span> <span class="sr-only state">checking</span></a>"""
      }
      ScreensCss.CSS shouldContain
        ".nav a.screen .name { min-width:0; max-width:24ch; overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }"
    }

    // The dot is the state's colour, which a screen reader can't see, so each tab, and each entry of the More menu,
    // says it in words too.
    "each tab's dot should have a text equivalent" {
      page().apply {
        Regex("""<span class="sr-only state">checking</span>""").findAll(this).count() shouldBe 6
        this shouldContain """<a href="#agent-east" class="screen" data-screen="agent-east" title="agent-east">"""
      }
    }

    "the layout buttons should say which layout is on" {
      page().apply {
        this shouldContain """<div class="layouts" role="group" aria-label="Layout">"""
        this shouldContain """<button type="button" data-layout="one" aria-pressed="true">One</button>"""
        this shouldContain """<button type="button" data-layout="split" aria-pressed="false">Split</button>"""
        this shouldContain """<button type="button" data-layout="all" aria-pressed="false">All</button>"""
        this shouldContain """<main class="stage one" id="${ScreensHtml.STAGE_ID}">"""
      }
    }

    // A frame loads the first time its pane shows, so a page holding many screens loads only the one it opens on. Its
    // start is its url and start joined, which the script loads and Open in a tab opens.
    "each pane should hold a frame with no src, its url and start in data attributes, and its down notice" {
      page().apply {
        attributeValues("iframe", "frame", "data-url") shouldBe
          ["/dashboard", "http://a:8095/dashboard", "http://g:3000"]
        attributeValues("iframe", "frame", "data-start") shouldBe
          ["/dashboard", "http://a:8095/dashboard", "http://g:3000/d/x?kiosk"]
        attributeValues("iframe", "frame", "title") shouldBe [PROXY_NAME, "agent-east", "Grafana"]
        Regex("""<iframe\b[^>]*\ssrc=""").containsMatchIn(this) shouldBe false
        this shouldContain """<div class="down"><strong>Grafana isn't answering.</strong>"""
      }
    }

    // The proxy's own screen is checked at its session route, which answers at once, a 401 with a login and a 204
    // without, rather than at the dashboard's page, which renders every agent; the others at their url.
    "each pane should be checked where it answers cheaply: the proxy's at its session route" {
      page().attributeValues("iframe", "frame", "data-probe") shouldBe
        ["/dashboard/session", "http://a:8095/dashboard", "http://g:3000"]
      page(routeBase = "").attributeValues("iframe", "frame", "data-probe").first() shouldBe "/session"
    }

    // A listed tool that refuses a HEAD of its url, as Prometheus does of its pages, is checked at its probe, joined to
    // its url, while its frame still opens at its start.
    "a pane should be checked at its screen's probe when it has one" {
      val prometheus = Screen.Entry(name = "Prometheus", url = "http://p:9090", start = "/alerts", probe = "/-/healthy")
      page(screens = Screen.parseAll([prometheus])).apply {
        attributeValues("iframe", "frame", "data-probe") shouldBe ["/dashboard/session", "http://p:9090/-/healthy"]
        attributeValues("iframe", "frame", "data-start") shouldBe ["/dashboard", "http://p:9090/alerts"]
      }
    }

    // Each pane's picker holds its own screen alone, selected, which the script fills with every screen as it's about
    // to open (screens.js's fillPicker), so the page holds an option per pane, not one per pane for every screen.
    "each pane's bar should name it, hold its own screen in its picker, and open it in a tab" {
      page().apply {
        attributeValues("a", "open", "href") shouldBe
          ["/dashboard", "http://a:8095/dashboard", "http://g:3000/d/x?kiosk"]
        this shouldContain """<a class="open" href="http://g:3000/d/x?kiosk" target="_blank" rel="noopener">"""
        this shouldContain "Open in a tab ↗</a>"
        val pickers = Regex("""<select aria-label="Screen in this pane">(.*?)</select>""").findAll(this).toList()
        pickers.map { it.groupValues[1] } shouldBe
          [
            """<option value="proxy" selected="selected">$PROXY_NAME</option>""",
            """<option value="agent-east" selected="selected">agent-east</option>""",
            """<option value="grafana" selected="selected">Grafana</option>""",
          ]
      }
    }

    // ==================== Agents' screens ====================

    // An agent's tab follows the written screens, in the registry's order, by title, with an id no written screen's can
    // have (Screen.idOf gives no dot). Its dot comes from the agent list, not a probe, and its pane has no down cover,
    // since its page keeps showing the agent's last state with a notice of its own.
    "agent screens should follow the written ones, with agent. ids and no probe" {
      val ids = ["proxy", "agent-east", "grafana", "agent.LaunchA", "agent.LaunchB"]
      page(agents = agents, agentScreens = true).apply {
        attributeValues("a", "screen", "data-screen") shouldBe ids
        attributeValues("a", "entry", "data-screen") shouldBe ids
        attributeValues("section", "pane", "data-screen") shouldBe ids
        attributeValues("a", "screen", "title").drop(3) shouldBe ["alpha, through the proxy", "beta, through the proxy"]
        attributeValues("iframe", "frame", "data-url").drop(3) shouldBe
          ["/dashboard/agent-dashboard/LaunchA", "/dashboard/agent-dashboard/LaunchB"]
        attributeValues("iframe", "frame", "data-start").drop(3) shouldBe
          ["/dashboard/agent-dashboard/LaunchA", "/dashboard/agent-dashboard/LaunchB"]
        attributeValues("iframe", "frame", "data-probe") shouldBe
          ["/dashboard/session", "http://a:8095/dashboard", "http://g:3000", "", ""]
        this shouldContain
          """<section class="pane" data-screen="agent.LaunchA" data-agent="" data-alias="alpha" """ +
          """data-namesake="[&quot;alpha&quot;,&quot;&quot;]">"""
        Regex("""<section\b[^>]*\sdata-agent=""").findAll(this).count() shouldBe 2
        this shouldNotContain "alpha isn't answering."
        // Each is selected in its own pane's picker, the only one that holds it until the script fills the others.
        Regex("""<option value="agent.LaunchB"[^>]*>beta</option>""").findAll(this).count() shouldBe 1
        Regex("""<option value="agent.LaunchB" selected="selected">beta</option>""").findAll(this).count() shouldBe 1
        this shouldContain
          """<main class="stage one" id="${ScreensHtml.STAGE_ID}" data-agent-list="/dashboard/agent-screens">"""
      }
      page(routeBase = "", agents = agents, agentScreens = true).apply {
        attributeValues("iframe", "frame", "data-url").last() shouldBe "/agent-dashboard/LaunchB"
        this shouldContain """data-agent-list="/agent-screens">"""
      }
    }

    // An agent shown through the proxy says so: the relay glyph before its name on its tab, its More menu entry, and
    // its pane's bar, the words after its name for a screen reader, outside the name the search matches, its tooltip
    // and frame title, and, in its pane's picker, its option in the group of agents, as the script puts every agent's
    // after the listed screens' when it fills a picker. A listed screen, a hand-listed agent dashboard included,
    // carries none of it.
    "an agent's screen should carry the relay glyph and words, and the pickers group the agents" {
      page(agents = agents, agentScreens = true).apply {
        attributeValues("iframe", "frame", "title").drop(3) shouldBe
          ["alpha, through the proxy", "beta, through the proxy"]
        attributeValues("iframe", "frame", "title").take(3).filter { "through the proxy" in it } shouldBe []
        Regex("""<span class="via" aria-hidden="true"></span>""").findAll(this).count() shouldBe 6
        Regex("""<span class="sr-only">through the proxy</span>""").findAll(this).count() shouldBe 4
        this shouldContain """<span class="name">alpha</span> <span class="sr-only">through the proxy</span>"""
        val pickers = Regex("""<select aria-label="Screen in this pane">(.*?)</select>""").findAll(this).toList()
        pickers.size shouldBe 5
        pickers.take(3).filter { "<optgroup" in it.groupValues[1] } shouldBe []
        pickers.drop(3).map { it.groupValues[1] } shouldBe
          ["agent.LaunchA" to "alpha", "agent.LaunchB" to "beta"].map { (id, name) ->
            """<optgroup label="Through the proxy"><option value="$id" selected="selected">$name</option></optgroup>"""
          }
      }
      page().apply {
        this shouldNotContain "class=\"via\""
        this shouldNotContain "<optgroup"
      }
      // An agent's title is the agent's own, so it's escaped there too, words and all.
      val name = "<b>Ops \"A\"</b>"
      val hostile = AgentRelayRegistry.Tab(launch = "LaunchH", title = name, relayUp = true, name = name)
      page(agents = [hostile], agentScreens = true).apply {
        this shouldNotContain "<b>Ops"
        Regex("""title="&lt;b&gt;Ops &quot;A&quot;&lt;/b&gt;, through the proxy"""").findAll(this).count() shouldBe 2
        this shouldContain
          """<option value="agent.LaunchH" selected="selected">&lt;b&gt;Ops &quot;A&quot;&lt;/b&gt;</option>"""
      }
    }

    // The glyph is a signal, a stroked mask in the tab icons' quiet ink, a step up on a hovered tab or entry and on an
    // entry a keyboard focused, which keeps its width when the name beside it is cut. Forced colours replace the
    // mask's paint, so it takes a system colour as the dashboards' tab icons do: its link's at rest, the text's on the
    // current tab or entry, and the text's in the pane's bar, which isn't a link. Its selectors are built from the
    // class ScreensHtml renders, so the two can't drift apart.
    "the relay glyph should be the signal, painted as a mask, quiet, and kept in forced colours" {
      val css = ScreensCss.CSS
      val via = ".${ScreensHtml.RELAY_GLYPH_CLASS}"
      val rule = css.substringAfter("$via {", missingDelimiterValue = "").substringBefore("}")
      rule shouldContain "flex:none;"
      rule shouldContain "background:var(--ink-3);"
      rule shouldContain "-webkit-mask:var(--icon)"
      rule shouldContain "data:image/svg+xml"
      rule shouldContain "M5.2 5.7a4 4 0 0 0 0 5.6"
      css shouldContain
        ".nav a.screen:hover $via, .menu a.entry:hover $via, .menu a.entry:focus-visible $via { background:var(--ink-2); }"
      // The block's rules, a selector list wrapped or not.
      val forced = css.substringAfter("@media (forced-colors: active) {").substringBefore("\n    }")
      forced.replace(Regex("\\s+"), " ").apply {
        this shouldContain "$via { forced-color-adjust:none; background:CanvasText; }"
        this shouldContain
          ".nav a.screen $via, .menu a.entry $via, .nav a.screen:hover $via, .menu a.entry:hover $via, " +
          ".menu a.entry:focus-visible $via { background:LinkText; }"
        this shouldContain ".nav a.screen.on $via, .menu a.entry.on $via { background:CanvasText; }"
        shouldPrecede("background:LinkText; }", ".nav a.screen.on $via")
      }
    }

    // A link names an agent's screen by its agent's name, as it names a listed screen by its own, since the screen's
    // id holds the launch ID, which changes each time the agent starts: each agent's pane carries the id its agent's
    // name gives (Screen.idOf), its alias, without the start of the launch ID a title gets beside a namesake. A listed
    // screen carries none, its id being its name's.
    "an agent's screen should carry the id its agent's name gives, and a listed screen none" {
      val namesake =
        AgentRelayRegistry.Tab(launch = "LaunchC", title = "Ops East (Launch)", relayUp = true, name = "Ops East")
      page(agents = agents + namesake, agentScreens = true).apply {
        attributeValues("section", "pane", "data-alias") shouldBe ["", "", "", "alpha", "beta", "ops-east"]
        this shouldContain
          """<section class="pane" data-screen="agent.LaunchC" data-agent="" data-alias="ops-east" """ +
          """data-namesake="[&quot;Ops East&quot;,&quot;&quot;]">"""
      }
      ScreensHtml.agentList([namesake], "") shouldContain """"name":"Ops East (Launch)","alias":"ops-east","""
      // A name with no letter or digit gives no alias, so no link can name its agent.
      val unnamed = AgentRelayRegistry.Tab(launch = "LaunchD", title = "…", relayUp = true, name = "…")
      page(agents = [unnamed], agentScreens = true) shouldNotContain "data-alias="
      ScreensHtml.agentList([unnamed], "") shouldContain """"alias":"","""
    }

    // Two agents of one name, of different identities, as an agent of another identity taking a gone agent's name
    // would be, are told apart by their tooltips and frame titles; each pane carries its identity, which a new launch
    // must have to take its tab over (screens.js's goneNamesake). With agent auth off, there's none to show.
    "an agent's screen should carry its identity, as the proxy's dashboard names it, and show it in its titles" {
      val east =
        AgentRelayRegistry.Tab(launch = "LaunchE", title = "ops", relayUp = true, name = "ops", identity = "east")
      val shared = east.copy(launch = "LaunchS", identity = LEGACY_IDENTITY_NAME)
      page(agents = [east, shared] + agents, agentScreens = true).apply {
        attributeValues("section", "pane", "data-identity").drop(3) shouldBe ["east", "shared token", "", ""]
        attributeValues("section", "pane", "data-namesake").drop(3) shouldBe
          [["ops", "east"], ["ops", LEGACY_IDENTITY_NAME], ["alpha", ""], ["beta", ""]]
            .map { (name, identity) -> "[&quot;$name&quot;,&quot;$identity&quot;]" }
        attributeValues("a", "screen", "title").drop(3) shouldBe
          [
            "ops, through the proxy, identity east",
            "ops, through the proxy, identity shared token",
            "alpha, through the proxy",
            "beta, through the proxy",
          ]
        attributeValues("iframe", "frame", "title").drop(3) shouldBe attributeValues("a", "screen", "title").drop(3)
      }
    }

    // With agent screens off, the page has no agent list to ask for agents that connect.
    "with agent screens off, the page should name no agent list" {
      page().apply {
        this shouldContain """<main class="stage one" id="${ScreensHtml.STAGE_ID}">"""
        this shouldNotContain "data-agent-list="
        Regex("""<section\b[^>]*\sdata-agent=""").containsMatchIn(this) shouldBe false
      }
    }

    // A new launch takes over the tab of the agent whose name and identity it has, so the key is both as they are, each
    // apart from the other. The alias a link uses drops all but letters and digits of ASCII: 東京-1 and 名古屋-1 are both
    // 1 there, and web.1 and web_1 both web-1, and one that connected took over the other's tab. An agent with no name
    // is nobody's namesake.
    "only agents of the same name and identity should be namesakes, in any script" {
      fun agent(
        name: String,
        identity: String = "",
      ) = AgentRelayRegistry.Tab(launch = "L1", title = name, relayUp = true, name = name, identity = identity)

      ["東京-1", "名古屋-1"].map(Screen::aliasOf).distinct() shouldBe ["1"]
      ["web.1", "web_1"].map(Screen::aliasOf).distinct() shouldBe ["web-1"]
      val apart =
        [
          agent("東京-1"),
          agent("名古屋-1"),
          agent("web.1"),
          agent("web_1"),
          agent("京都"),
          // The same characters, parted elsewhere.
          agent("a b", "c"),
          agent("a", "b c"),
          agent("""a","b""", "c"),
          agent("a", """b","c"""),
        ]
      namesakesOf(apart).distinct().size shouldBe apart.size
      namesakesOf([agent("京都", "team-a"), agent("京都", "team-a")]).distinct().size shouldBe 1
      namesakesOf([agent(""), agent(" ")]) shouldBe ["", ""]
      page(agents = [agent("")], agentScreens = true) shouldNotContain "data-namesake="
    }

    // What the page's script reads to add a tab for an agent that connects, to set each agent's dot, and to keep a gone
    // agent's tab only while the proxy keeps its launch: the same id, name, and url the page renders an agent's screen
    // with, whether its relay is up, and whether its agent is connected.
    "the agent list should give each agent's id, name, alias, url, whether it's up and connected, and its identity" {
      ScreensHtml.agentList(agents, "/dashboard") shouldBe
        """[{"id":"agent.LaunchA","name":"alpha","alias":"alpha","url":"/dashboard/agent-dashboard/LaunchA",""" +
        """"up":true,"connected":true,"identity":"","namesake":"[\"alpha\",\"\"]"},""" +
        """{"id":"agent.LaunchB","name":"beta",""" +
        """"alias":"beta","url":"/dashboard/agent-dashboard/LaunchB","up":false,"connected":true,"identity":"",""" +
        """"namesake":"[\"beta\",\"\"]"}]"""
      ScreensHtml.agentList([], "/dashboard") shouldBe "[]"
      val quoted = AgentRelayRegistry.Tab(launch = "L1", title = "a \"b\" <c>", relayUp = true, name = "a \"b\" <c>")
      ScreensHtml.agentList([quoted], "") shouldBe
        """[{"id":"agent.L1","name":"a \"b\" <c>","alias":"a-b-c","url":"/agent-dashboard/L1","up":true,""" +
        """"connected":true,"identity":"","namesake":"[\"a \\\"b\\\" <c>\",\"\"]"}]"""
      // A gone agent's launch the proxy still keeps.
      val gone =
        AgentRelayRegistry.Tab(launch = "L0", title = "alpha (L0)", relayUp = false, name = "alpha", connected = false)
      ScreensHtml.agentList([gone], "") shouldBe
        """[{"id":"agent.L0","name":"alpha (L0)","alias":"alpha","url":"/agent-dashboard/L0","up":false,""" +
        """"connected":false,"identity":"","namesake":"[\"alpha\",\"\"]"}]"""
      // An agent's identity as the proxy's dashboard names it: the legacy token's as what it is.
      val identified =
        AgentRelayRegistry.Tab(launch = "L2", title = "a", relayUp = true, name = "a", identity = "team-a")
      val legacy = identified.copy(launch = "L3", identity = LEGACY_IDENTITY_NAME)
      Regex(""""identity":"([^"]*)"""").findAll(ScreensHtml.agentList([identified, legacy], ""))
        .map { it.groupValues[1] }.toList() shouldBe ["team-a", "shared token"]
      // What a new launch must share to take a tab over: its name and its identity's own name, so an identity named
      // as the shared token's label is never the shared token's namesake.
      val namedAsLabel = identified.copy(launch = "L4", identity = "shared token")
      namesakesOf([identified, legacy, namedAsLabel]) shouldBe
        ["""["a","team-a"]""", """["a","$LEGACY_IDENTITY_NAME"]""", """["a","shared token"]"""]
      ScreensHtml.agentListPath("/dashboard") shouldBe "/dashboard/agent-screens"
      ScreensHtml.agentListPath("") shouldBe "/agent-screens"
    }

    // The demos' screenshot scripts keep an agent's page, as the proxy shows it, open while they shoot its tab
    // (hold_relay in bin/screenshots-lib.sh): they find its address in the agent list by its alias, which comes just
    // before its url, then whether its relay is up and its agent connected, before its identity, taking only a
    // connected launch's, and wait until the proxy draws it from the agent's state rather than as its waiting page.
    "the screenshot scripts should read the agent list and the waiting page as the proxy writes them" {
      val lib = File("bin/screenshots-lib.sh").readText()
      lib shouldContain
        $$"""grep -oE "\"alias\":\"$1\",\"url\":\"[^\"]+\",\"up\":(true|false),\"connected\":true""""
      ScreensHtml.agentList(agents, "") shouldContain
        """"alias":"alpha","url":"/agent-dashboard/LaunchA","up":true,"connected":true,"""
      val waiting = Regex("""\*"([^"]+)"\*""").find(lib.substringAfter("relay_has_state() {"))?.groupValues?.get(1)
      waiting.shouldNotBeNull()
      RelayPageHtml.WAITING shouldStartWith waiting
    }

    // ==================== The More menu ====================

    // The button travels with the tabs, inside the nav; the menu, a popover, draws in the top layer wherever it sits,
    // so it's outside the nav, whose `.nav a` rules would style its entries as tabs.
    // Its text names it until the script gives it a name of the words it shows (updateMore, ScreensScriptTest): a name
    // of other words, as "More screens" was, is one a speech user reading the button can't say (WCAG 2.5.3).
    "the tabs should end in a More button, hidden until a tab doesn't fit, that opens the menu" {
      page().apply {
        this shouldContain
          """<button type="button" class="more" id="${ScreensHtml.MORE_ID}" """ +
          """popovertarget="${ScreensHtml.MENU_ID}" hidden="hidden">""" +
          """More <span class="count"></span><span class="crit"></span></button>"""
        Regex("""<button[^>]*id="${ScreensHtml.MORE_ID}"[^>]*>""").find(this)!!.value shouldNotContain "aria-label"
        shouldPrecede("id=\"${ScreensHtml.MORE_ID}\"", "</nav>", "id=\"${ScreensHtml.MENU_ID}\"")
      }
    }

    // A dialog, which takes a name, rather than a menu, whose items would have to be menu items: it holds a search and
    // links. The line for a search that leaves no screen follows the entries, hidden until the script shows it in
    // their place, and is no live region itself: the script says it through the page's one, outside the menu.
    "the menu should be a named popover with a labelled search, an entry per screen in order, and a no-match line" {
      page().apply {
        this shouldContain
          """<div class="menu" id="${ScreensHtml.MENU_ID}" popover="auto" role="dialog" """ +
          """aria-label="${ScreensHtml.MENU_LABEL}">"""
        this shouldContain
          """<input type="search" id="${ScreensHtml.SEARCH_ID}" aria-label="Find a screen" """ +
          """placeholder="Find a screen…" autocomplete="off" autofocus="autofocus">"""
        attributeValues("a", "entry", "data-screen") shouldBe ["proxy", "agent-east", "grafana"]
        attributeValues("a", "entry", "href") shouldBe ["#proxy", "#agent-east", "#grafana"]
        this shouldContain
          """<a href="#proxy" class="entry on" data-screen="proxy" aria-current="true">""" +
          """<span class="name">$PROXY_NAME</span> <span class="sr-only state">checking</span></a>"""
        Regex("""aria-current="page"""").findAll(this).count() shouldBe 1
        this shouldContain
          """<p class="no-match" id="${ScreensHtml.NO_MATCH_ID}" hidden="hidden">${ScreensHtml.NO_MATCH}</p>"""
        // The menu holds no div of its own, so its first closing tag is its own.
        val menu = substringAfter("""<div class="menu" id="${ScreensHtml.MENU_ID}"""").substringBefore("</div>")
        menu.shouldPrecede("</ul>", """<p class="no-match"""")
        menu shouldNotContain "aria-live"
        menu shouldNotContain "role=\"status\""
        shouldPrecede("""id="${ScreensHtml.NO_MATCH_ID}"""", """id="${DashboardPage.ANNOUNCER_ID}"""")
      }
    }

    // Open, the menu is a column: the search, then the list, which alone scrolls, so a long list never takes the
    // search out of view, as it did while the whole menu scrolled. Its display is set only while it's open, since a
    // display of its own would show the closed popover. Clipped, not hidden, so even a focused entry brought into view
    // can't scroll the menu itself.
    "the menu's list should scroll alone, so its search stays in view" {
      ScreensCss.CSS.apply {
        val menu = substringAfter("\n.menu {").substringBefore("}")
        menu shouldContain "overflow:clip;"
        menu shouldContain "max-height:min(60vh, 480px);"
        menu shouldNotContain "display:"
        this shouldContain ".menu:popover-open { display:flex; flex-direction:column; }"
        this shouldContain ".menu input { flex:none; width:100%;"
        this shouldContain ".menu .entries { list-style:none; margin-top:6px; min-height:0; overflow:auto; }"
      }
    }

    // As the dashboards' empty states read: a plain sentence in ink-3, here at an entry's inset where the entries were.
    "the no-match line should be a quiet sentence where the entries were" {
      ScreensCss.CSS shouldContain ".menu .no-match { flex:none; margin-top:6px; padding:4px 8px; color:var(--ink-3); }"
    }

    "the More button and the menu should use the dashboards' tokens, dots, and touch sizes" {
      ScreensCss.CSS.apply {
        this shouldContain ".more[hidden] { display:none; }"
        this shouldContain ".more .crit { color:var(--crit); }"
        this shouldContain "max-height:min(60vh, 480px);"
        this shouldContain ".nav a.screen.up::before, .menu a.entry.up::before { background:var(--ok); }"
        this shouldContain ".nav a.screen.down::before, .menu a.entry.down::before { background:var(--crit); }"
        this shouldContain ".nav a.screen.up::before, .menu a.entry.up::before { background:LinkText; }"
        this shouldContain ".more, .menu input, .menu a.entry { min-height:46px; }"
      }
    }

    // Without popovers (Safari before 17, Firefox before 125), the menu would draw open over the screens and More
    // couldn't open it, so those browsers get the wrapping row, every tab shown.
    "a browser without popovers should get the wrapping row, with no More button or menu" {
      ScreensCss.CSS.substringAfter("@supports not selector(:popover-open) {").substringBefore("\n}").apply {
        this shouldContain ".menu, .more { display:none; }"
        this shouldContain "body.screens .nav { flex-wrap:wrap; }"
      }
      ScreensCss.CSS.substringAfter("@supports selector(:popover-open) {").substringBefore("\n}").apply {
        this shouldContain ".nav a.screen.out { display:none; }"
        this shouldContain ".nav.tight a.screen { min-width:0; }"
      }
    }

    // The count's crit colour holds 4.5:1 on --surface-2, the bar's end's hover ground, and not on --surface-3.
    "the More button's hover should keep its count readable" {
      ScreensCss.CSS shouldContain
        ".layouts button:hover, .more:hover { color:var(--ink); background-color:var(--surface-2); }"
    }

    // Checked in headless Chrome with forced-colors emulated, dark and light, and with the page set to light under a
    // dark theme. The entries and tabs keep their own paint (forced-color-adjust:none), so whatever a rule leaves to a
    // token stays the token: a dot still being checked kept ink-3, a hovered or focused entry kept the hover's ink,
    // which a page set to light drew near-black on a black Canvas, and the entry's ring kept the accent, the forced
    // block's Highlight being overridden by the ring's outline shorthand after it. More, its counts, the menu, its
    // search, and the no-match line take the system's colours by themselves.
    "the More menu's entries and the tabs' dots should take system colours under forced colours" {
      val css = ScreensCss.CSS
      val forcedBlock = css.substringAfter("@media (forced-colors: active) {").substringBefore("\n}")
      forcedBlock.replace(Regex("\\s+"), " ").apply {
        // A dot still being checked, apart from up's LinkText and down's ring, which outrank it.
        this shouldContain ".nav a.screen::before, .menu a.entry::before { background:GrayText; }"
        this shouldContain ".nav a.screen.up::before, .menu a.entry.up::before { background:LinkText; }"
        this shouldContain
          ".nav a.screen.down::before, .menu a.entry.down::before { " +
          "background:Canvas; box-shadow:inset 0 0 0 1.5px LinkText; }"
        // Hovered or focused, an entry stays its link's colour; the current one's CanvasText comes after, so it wins.
        this shouldContain
          ".menu a.entry:hover, .menu a.entry:focus-visible { color:LinkText; background-color:Canvas; }"
        shouldPrecede(".menu a.entry:hover, .menu a.entry:focus-visible {", ".menu a.entry.on { color:CanvasText; }")
        this shouldNotContain "outline-color"
      }
      // The ring's colour after the ring's own rule, in the forced block that follows it.
      val ring =
        ".layouts button:focus-visible, .menu a.entry:focus-visible { " +
          "outline:2px solid var(--accent); outline-offset:-2px; }"
      css shouldContain ring
      css.substringAfter(ring).substringAfter("@media (forced-colors: active) {").substringBefore("\n}") shouldContain
        ".menu a.entry:focus-visible { outline-color:Highlight; }"
    }

    // Shown by the script only when a link went to the copy already open and the browser won't let it close this one.
    "the page should carry the handoff's notice, hidden, with a way to stay" {
      page() shouldContain
        """<div class="handoff" id="${ScreensHtml.HANDOFF_ID}" role="status" hidden="hidden">""" +
        """<span>This link opened in your other Screens tab.</span>""" +
        """<button type="button">Stay here instead</button></div>"""
    }

    // ==================== Escaping and the root mount ====================

    "a name with HTML or quote characters should be escaped everywhere it appears" {
      val text = page(Screen.parseAll([Screen.Entry(name = "<b>Ops \"A\"</b>", url = "http://ops:9000")]))
      text shouldNotContain "<b>Ops"
      // The tab, its entry in the More menu, and its pane's bar.
      Regex("""<span class="name">&lt;b&gt;Ops &quot;A&quot;&lt;/b&gt;</span>""").findAll(text).count() shouldBe 3
      // The tab's tooltip and the frame's title.
      Regex("""title="&lt;b&gt;Ops &quot;A&quot;&lt;/b&gt;"""").findAll(text).count() shouldBe 2
      text shouldContain """data-screen="b-ops-a-b""""
    }

    "at a root mount, the proxy's pane should open at /, not //" {
      page(routeBase = "").apply {
        attributeValues("iframe", "frame", "data-url").first() shouldBe "/"
        attributeValues("a", "open", "href").first() shouldBe "/"
        this shouldNotContain "\"//"
      }
    }

    // ==================== The bar and the head ====================

    "the bar should name the product beside the logo" {
      page() shouldContain """<span class="brand-name">${LoginHtml.PRODUCT}</span>"""
    }

    "the bar should have the theme button, and Log out only with a login" {
      page().apply {
        this shouldContain """<button type="button" class="theme" id="${DashboardPage.THEME_BUTTON_ID}""""
        this shouldNotContain """id="${DashboardPage.LOGOUT_ID}""""
      }
      page(loginEnabled = true) shouldContain """<form action="/dashboard/logout" method="post" class="logout""""
    }

    "the head should be the dashboards', with the page's own styles after them" {
      page().apply {
        this shouldContain "<title>Screens · $PROXY_NAME</title>"
        this shouldContain "<script>${DashboardPage.THEME_SCRIPT}</script>"
        this shouldContain DashboardCss.CSS
        this shouldContain ScreensCss.CSS
        shouldPrecede(DashboardCss.CSS, ScreensCss.CSS)
        // A page of its own: no socket, which the dashboard's pages open, and no htmx, which nothing on it uses.
        this shouldNotContain "hx-ws:connect"
        this shouldNotContain "htmx.min.js"
        this shouldNotContain "hx-ws.min.js"
        this shouldNotContain "htmx-config"
      }
    }

    // The scripts are files (DashboardAssets), at the dashboard's base, which the page sits outside, at the version
    // their bytes name: bar.js first, which owns the theme button, then the page's own, with the one value it reads in
    // its tag, both in the head, deferred, as the dashboards' are. Only the head's theme script stays inline, which
    // runs before the page draws.
    "the page should load bar.js, then screens.js with its config, at a base path and at the root" {
      ["/dashboard", ""].forEach { routeBase ->
        val html = page(routeBase = routeBase)
        scriptTags(html) shouldBe
          [
            "$routeBase/assets/app/${DashboardAssets.VERSION}/bar.js" to null,
            "$routeBase/assets/app/${DashboardAssets.VERSION}/screens.js" to ScreensScript.config(),
          ]
        bodyScripts(html).shouldBeEmpty()
        Regex("""<script\b""").findAll(html).count() shouldBe 3
        inlineScripts(html) shouldBe [DashboardPage.THEME_SCRIPT]
      }
    }

    // A bare prefers-color-scheme block would ignore the theme button (DashboardCss.darkRule).
    "every dark rule of the page's styles should go through darkRule" {
      ScreensCss.CSS.lines().filter { "prefers-color-scheme" in it }.shouldBeEmpty()
    }

    // A tab's state class is down while its screen isn't answering, so a bare .down rule for the pane's notice would
    // give the tab the notice's ground.
    "the pane's down notice should be styled only inside its view, apart from a tab's state class" {
      val css = ScreensCss.CSS
      Regex("""\.down\b""")
        .findAll(css)
        .map { css.substring(0, it.range.first) }
        .filterNot { it.endsWith(".view ") || it.endsWith("a.screen") || it.endsWith("a.entry") }
        .count() shouldBe 0
      css shouldContain ".view .down {"
    }

    // As tall as the theme button beside them on a touch screen.
    "the layout buttons should be as tall as the bar's other buttons under a coarse pointer" {
      ScreensCss.CSS shouldContain ".layouts button, .handoff button { height:46px; }"
    }

    // The dot takes the icon's place in the dashboards' own tabs, which are reused, not restyled.
    "a tab's dot should be 7px and coloured by its state" {
      ScreensCss.CSS shouldContain ".nav a.screen::before"
      ScreensCss.CSS shouldContain "width:7px; height:7px;"
      ScreensCss.CSS shouldContain ".nav a.screen.up::before, .menu a.entry.up::before { background:var(--ok); }"
      ScreensCss.CSS shouldContain ".nav a.screen.down::before, .menu a.entry.down::before { background:var(--crit); }"
    }
  }
}

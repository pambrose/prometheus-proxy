package io.prometheus.proxy.dashboard

import io.prometheus.common.dashboard.DashboardLogo.brand
import io.prometheus.common.dashboard.DashboardPage.announcer
import io.prometheus.common.dashboard.DashboardPage.barEnd
import io.prometheus.common.dashboard.DashboardPage.dashboardHead
import io.prometheus.common.dashboard.DashboardServer.Companion.SESSION_SEGMENT
import io.prometheus.common.dashboard.LoginHtml
import io.prometheus.proxy.relay.AgentRelayRegistry
import kotlinx.html.A
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.OPTION
import kotlinx.html.a
import kotlinx.html.body
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.head
import kotlinx.html.iframe
import kotlinx.html.input
import kotlinx.html.li
import kotlinx.html.main
import kotlinx.html.nav
import kotlinx.html.optGroup
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.style
import kotlinx.html.ul
import kotlinx.html.unsafe
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put

/**
 * The proxy's screens page, `/screens`: the proxy's own dashboard, every screen `proxy.dashboard.screens` lists, and,
 * with `proxy.dashboard.agentScreens` on, each connected agent's dashboard through its connection, a tab and a pane
 * each, in One, Split, or All. A page of its own, not a view under the dashboard's bar, which nothing pushes to: its
 * script (`screens.js`, [ScreensScript]), loaded after the bar's, runs it in the browser from the markup here, adding a
 * screen for each agent that connects later from the agent list ([agentList]), and its styles ([ScreensCss]) follow
 * the dashboards' stylesheet, whose head, tabs, and bar's end it reuses.
 */
internal object ScreensHtml {
  /** The tabs' `<nav>`, which the script steps through with Left and Right. */
  const val NAV_ID = "screen-nav"

  /** The panes' stage, whose class is the layout in force. */
  const val STAGE_ID = "stage"

  /** The notice a copy shows when its link went to the copy already open and it couldn't close itself. */
  const val HANDOFF_ID = "handoff"

  /** The More button at the tabs' end, shown while a tab doesn't fit the row, which opens [MENU_ID]. */
  const val MORE_ID = "screens-more"

  /** The More menu, a popover listing every screen, with a search. */
  const val MENU_ID = "screens-menu"

  /** The More menu's search field. */
  const val SEARCH_ID = "screens-search"

  /** The More menu's line that says the search left no screen, hidden while it leaves one. */
  const val NO_MATCH_ID = "screens-no-match"

  /** The More menu's name, for a screen reader. */
  const val MENU_LABEL = "All screens"

  /** What the More menu says in place of its entries when the search leaves none, and the script says aloud. */
  const val NO_MATCH = "No screen matches the search"

  /** The route segment of the agent list, under the dashboard's base, which the page's script polls. */
  const val AGENT_LIST_SEGMENT = "agent-screens"

  /**
   * The class of the glyph that marks an agent's screen shown through the proxy, on its tab, its More menu entry, and
   * its pane's bar, which the stylesheet draws ([ScreensCss]). `screens.js` spells it too, held to this by
   * `DashboardScriptContractTest`.
   */
  const val RELAY_GLYPH_CLASS = "via"

  /**
   * What an agent's screen is shown through, in words: after its name for a screen reader, and in its tooltip and its
   * frame's title. `screens.js` spells it too.
   */
  const val THROUGH_PROXY = "through the proxy"

  /** What comes between an agent's screen's words and its identity, which the script spells too. */
  const val IDENTITY_WORDS = ", identity "

  /** The label of the group of agents' screens in each pane's picker. `screens.js` spells it too. */
  const val THROUGH_PROXY_GROUP = "Through the proxy"

  /** The page's title, before the proxy's name; its bar names the product, as the login pages do. */
  private const val TITLE = "Screens"

  /**
   * What the page shows.
   *
   * @param proxyName the proxy's name, as its dashboard's bar names it, the proxy's tab's title
   * @param routeBase the dashboard's base, normalized, which the proxy's tab opens at (`/` at a root mount)
   * @param screens the screens after the proxy's, in the config's order
   * @param loginEnabled whether the bar ends in Log out
   * @param agents the agents connected as the page is asked for, by title, whose screens follow [screens]
   * @param agentScreens whether `proxy.dashboard.agentScreens` is on, so the page's script polls the agent list for
   *   agents that connect later
   */
  data class Page(
    val proxyName: String,
    val routeBase: String,
    val screens: List<Screen>,
    val loginEnabled: Boolean,
    val agents: List<AgentRelayRegistry.Tab> = [],
    val agentScreens: Boolean = false,
  )

  /** The agent list's route under [routeBase], the dashboard's base, normalized. */
  fun agentListPath(routeBase: String) = "$routeBase/$AGENT_LIST_SEGMENT"

  /**
   * The agent list the page's script polls, as JSON: for each of [tabs], in order, its screen's id, name, alias, and
   * url, as the page renders them, under [routeBase], whether its agent is connected with its relay up, which its tab's
   * dot shows, whether its agent is connected at all, or gone and its launch still kept, whose tab a page may keep, and
   * its agent's identity and its namesake, last, after what the demos' screenshot scripts read in order
   * (`bin/screenshots-lib.sh`).
   */
  fun agentList(
    tabs: List<AgentRelayRegistry.Tab>,
    routeBase: String,
  ): String =
    buildJsonArray {
      tabs.forEach { tab ->
        val screen = agentScreen(tab, routeBase)
        addJsonObject {
          put("id", screen.id)
          put("name", screen.name)
          put("alias", screen.alias)
          put("url", screen.url)
          put("up", tab.relayUp)
          put("connected", tab.connected)
          put("identity", screen.identity)
          put("namesake", screen.namesake)
        }
      }
    }.toString()

  // An agent's screen: its tab's id, the launch ID after a prefix no listed screen's id can have, its title, its
  // pages on the proxy, at its relay base, where it opens, the id its agent's name gives, which a link names it by, its
  // agent's identity, as the dashboard names it, and what a new launch must share to take it over.
  private fun agentScreen(
    tab: AgentRelayRegistry.Tab,
    routeBase: String,
  ) = Screen(
    id = Screen.agentId(tab.launch),
    name = tab.title,
    url = RelayPages.relayBase(routeBase, tab.launch),
    start = "",
    alias = Screen.aliasOf(tab.name),
    identity = identityLabel(tab.identity).orEmpty(),
    namesake = namesakeOf(tab),
  )

  // What a new launch of [tab]'s agent must share to take its screen over (Screen.namesake).
  private fun namesakeOf(tab: AgentRelayRegistry.Tab): String =
    if (tab.name.isBlank())
      ""
    else
      buildJsonArray {
        add(tab.name)
        add(tab.identity)
      }.toString()

  /** The page [page] describes. */
  fun HTML.renderScreens(page: Page) {
    // The proxy's own dashboard first, always, at its base, with no start; the agents' last.
    val proxy = Screen(id = Screen.PROXY_ID, name = page.proxyName, url = page.routeBase.ifEmpty { "/" }, start = "")
    val agents = page.agents.map { agentScreen(it, page.routeBase) }
    val all = [proxy] + page.screens + agents
    attributes["lang"] = "en"
    head {
      // The bar's script, then the page's own, with the one value it reads.
      dashboardHead("$TITLE · ${page.proxyName}", page.routeBase, "screens.js", ScreensScript.config(), htmx = false) {
        style { unsafe { raw(ScreensCss.CSS) } }
      }
    }
    body("screens") {
      div("bar") {
        brand(LoginHtml.PRODUCT)
        tabs(all)
        layoutButtons()
        barEnd(page.loginEnabled, page.routeBase)
      }
      moreMenu(all)
      announcer()
      handoffNotice()
      main("stage one") {
        attributes["id"] = STAGE_ID
        if (page.agentScreens) attributes["data-agent-list"] = agentListPath(page.routeBase)
        all.forEach { screen -> pane(screen, probeOf(screen, page.routeBase)) }
      }
    }
  }

  // A tab per screen, the dashboards' own (DashboardPage.tabs), each a link to its screen's id in the page, with its
  // status dot where a view's icon would be, which a visually hidden word says too. The proxy's is current until the
  // script reads the link the page was opened with. A long name is cut, and the tooltip gives it whole, with how an
  // agent's is shown.
  private fun FlowContent.tabs(screens: List<Screen>) {
    nav("nav") {
      attributes["id"] = NAV_ID
      attributes["aria-label"] = "Screens"
      screens.forEach { screen ->
        screenLink(screen, "screen", "page") { attributes["title"] = screen.fullName }
      }
      moreButton()
    }
  }

  // A tab or a menu entry: a link to its screen's id in the page, the proxy's current, with [current] its
  // aria-current, then the screen's name and its state in a visually hidden word, which the script keeps in step with
  // the dot. An agent's shown through the proxy has the relay glyph before its name, and the words after it, outside
  // the name, which the More menu's search matches.
  private fun FlowContent.screenLink(
    screen: Screen,
    cssClass: String,
    current: String,
    extra: A.() -> Unit = {},
  ) {
    val on = screen.id == Screen.PROXY_ID
    a(href = "#${screen.id}", classes = if (on) "$cssClass on" else cssClass) {
      attributes["data-screen"] = screen.id
      if (on) attributes["aria-current"] = current
      extra()
      if (screen.relayed) relayGlyph()
      span("name") { +screen.name }
      +" "
      if (screen.relayed) {
        span("sr-only") { +THROUGH_PROXY }
        +" "
      }
      span("sr-only state") { +"checking" }
    }
  }

  // The tabs' last item, hidden until the script finds a tab that doesn't fit the row: how many screens the row
  // leaves out, and how many of those aren't answering, which the script fills in, with a name that holds the words
  // it shows, in order (updateMore). Until then its text names it, so its name never leaves out a word it shows.
  private fun FlowContent.moreButton() {
    button(type = ButtonType.button, classes = "more") {
      attributes["id"] = MORE_ID
      attributes["popovertarget"] = MENU_ID
      attributes["hidden"] = "hidden"
      +"More "
      span("count") {}
      span("crit") {}
    }
  }

  // The More menu: a search, then an entry per screen, in the tabs' order, the proxy's current until the script reads
  // the link the page was opened with, and the line the script shows in their place when the search leaves none. A
  // popover, which draws in the top layer, so it sits outside the nav, whose tab rules would otherwise style its
  // entries; and a dialog, which takes a name, rather than a menu, since it holds a search and links.
  private fun FlowContent.moreMenu(screens: List<Screen>) {
    div("menu") {
      attributes["id"] = MENU_ID
      attributes["popover"] = "auto"
      attributes["role"] = "dialog"
      attributes["aria-label"] = MENU_LABEL
      input(type = InputType.search) {
        attributes["id"] = SEARCH_ID
        attributes["aria-label"] = "Find a screen"
        attributes["placeholder"] = "Find a screen…"
        attributes["autocomplete"] = "off"
        // Focused as the menu shows, so a key pressed at once goes to the search, not the More button.
        attributes["autofocus"] = "autofocus"
      }
      ul("entries") {
        screens.forEach { screen -> li { screenLink(screen, "entry", "true") } }
      }
      // The script says it through the page's live region too, as the search comes to leave no screen.
      p("no-match") {
        attributes["id"] = NO_MATCH_ID
        attributes["hidden"] = "hidden"
        +NO_MATCH
      }
    }
  }

  // One, Split, and All, the layout in force pressed.
  private fun FlowContent.layoutButtons() {
    div("layouts") {
      attributes["role"] = "group"
      attributes["aria-label"] = "Layout"
      ["one" to "One", "split" to "Split", "all" to "All"].forEach { (layout, label) ->
        button(type = ButtonType.button) {
          attributes["data-layout"] = layout
          attributes["aria-pressed"] = "${layout == "one"}"
          +label
        }
      }
    }
  }

  // Shown by the script when a link this copy was opened with went to the copy already open, and the browser wouldn't
  // let the script close this one.
  private fun FlowContent.handoffNotice() {
    div("handoff") {
      attributes["id"] = HANDOFF_ID
      attributes["role"] = "status"
      attributes["hidden"] = "hidden"
      span { +"This link opened in your other Screens tab." }
      button(type = ButtonType.button) { +"Stay here instead" }
    }
  }

  // Where the script checks whether a screen answers: the proxy's own at its session route, which answers at once,
  // with a 401 behind a login and a 204 without, where its dashboard's page renders every agent; an agent's nowhere,
  // since the agent list says whether it's up; any other at its url, or its probe on it, for a tool that refuses a HEAD
  // of its url, which the browser logs as an error each round.
  private fun probeOf(
    screen: Screen,
    routeBase: String,
  ): String? =
    when {
      screen.id == Screen.PROXY_ID -> "$routeBase/$SESSION_SEGMENT"
      screen.relayed -> null
      else -> screen.probeUrl
    }

  // A screen's pane: its bar, with its name, a picker of the screens for Split, and Open in a tab, and its view,
  // holding its frame, which the script gives a src the first time the pane shows, and what it says while the screen
  // isn't answering, where the script checks it, at [probe]. An agent's, with no probe, takes its state from the agent
  // list, and has no such notice: its page keeps showing the agent's last state, with a notice of its own. An agent's
  // shown through the proxy has the relay glyph before its name, and the words in its frame's title, and carries the
  // id its agent's name gives, which a link names it by, its agent's identity, and what a new launch must share to
  // take it over.
  private fun FlowContent.pane(
    screen: Screen,
    probe: String?,
  ) {
    val start = screen.startUrl
    section("pane") {
      attributes["data-screen"] = screen.id
      if (probe == null) attributes["data-agent"] = ""
      if (screen.alias.isNotEmpty()) attributes["data-alias"] = screen.alias
      if (screen.identity.isNotEmpty()) attributes["data-identity"] = screen.identity
      if (screen.namesake.isNotEmpty()) attributes["data-namesake"] = screen.namesake
      div("pane-bar") {
        if (screen.relayed) relayGlyph()
        span("name") { +screen.name }
        picker(screen)
        a(classes = "open") {
          href = start
          target = "_blank"
          rel = "noopener"
          +"Open in a tab ↗"
        }
      }
      div("view") {
        iframe(classes = "frame") {
          attributes["title"] = screen.fullName
          attributes["data-url"] = screen.url
          attributes["data-start"] = start
          probe?.also { attributes["data-probe"] = it }
        }
        if (probe != null)
          div("down") {
            strong { +"${screen.name} isn't answering." }
            span { +"Its pane comes back once it answers." }
          }
      }
    }
  }

  // A pane's picker, for Split, holding its own screen alone, selected: an agent's in the group of agents shown through
  // the proxy, since an option can't carry the glyph. The script fills it with every screen, the listed ones', then the
  // agents' in that group, as it's about to open (screens.js's fillPicker), so a page of many agents holds an option
  // per pane, not one per pane for every screen, and an agent that connects later changes no picker.
  private fun FlowContent.picker(own: Screen) {
    select {
      attributes["aria-label"] = "Screen in this pane"
      if (own.relayed)
        optGroup(THROUGH_PROXY_GROUP) { option { ownOption(own) } }
      else
        option { ownOption(own) }
    }
  }

  // A picker's option for its own pane's [screen], selected.
  private fun OPTION.ownOption(screen: Screen) {
    value = screen.id
    selected = true
    +screen.name
  }

  // The glyph that marks an agent's screen shown through the proxy, which the stylesheet draws; its words are said
  // apart, so a screen reader skips it.
  private fun FlowContent.relayGlyph() {
    span(RELAY_GLYPH_CLASS) { attributes["aria-hidden"] = "true" }
  }

  // Whether this is an agent's screen, shown through the proxy, by its id's prefix, which no listed screen's id has.
  private val Screen.relayed: Boolean
    get() = id.startsWith(Screen.AGENT_ID_PREFIX)

  // The screen's name, and for an agent's, how it's shown and its agent's identity, if any, so a viewer can tell two
  // agents of one name apart: its tab's tooltip and its frame's title.
  private val Screen.fullName: String
    get() = if (relayed) "$name, $THROUGH_PROXY${identityWords(identity)}" else name

  // The words after an agent's name and THROUGH_PROXY that name its [identity]: none for none.
  private fun identityWords(identity: String) = if (identity.isEmpty()) "" else "$IDENTITY_WORDS$identity"
}

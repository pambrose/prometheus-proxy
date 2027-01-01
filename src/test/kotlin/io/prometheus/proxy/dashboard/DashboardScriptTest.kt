@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.dashboard

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.http.HttpStatusCode
import io.prometheus.agent.PathSource
import io.prometheus.agent.dashboard.AgentDashboardFixtures
import io.prometheus.agent.dashboard.AgentDashboardHtml
import io.prometheus.agent.dashboard.AgentLayout
import io.prometheus.agent.dashboard.AgentPathView
import io.prometheus.agent.dashboard.PathState
import io.prometheus.common.dashboard.DashboardAssets
import io.prometheus.common.dashboard.DashboardCss
import io.prometheus.common.dashboard.DashboardPage
import io.prometheus.common.dashboard.DashboardScript
import io.prometheus.common.dashboard.DashboardServer
import io.prometheus.common.dashboard.ScrapeNowHtml
import io.prometheus.common.dashboard.ScrapeNowResult
import io.prometheus.common.dashboard.bodyScripts
import io.prometheus.common.dashboard.functionBody
import io.prometheus.common.dashboard.htmxText
import io.prometheus.common.dashboard.scriptTags
import io.prometheus.common.dashboard.scriptText
import io.prometheus.common.dashboard.shouldPrecede
import io.prometheus.proxy.dashboard.DashboardFixtures.renderFullPage
import io.prometheus.proxy.dashboard.DashboardFixtures.snapshot
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * The dashboards' script, `dashboard.js` ([DashboardAssets]), read from its file, and the htmx it runs on: the frames
 * it drops, the arrow keys between views, the column guide's button, close button, and Escape, the scrape-now request,
 * the connection indicator (both its labels, the WebSocket lifecycle, its reconnect backoff, the reconnect of a page
 * shown again from the back/forward cache and the extension's behavior it answers, and the stylesheet that switches
 * them), the copy buttons, scrape times in the viewer's zone, the five values the page hands it, its tags in
 * the head, deferred, which htmx's swaps leave out, and htmx's config and assets. The page's tags for it are also
 * `ProxyDashboardHtmlTest`'s and `AgentDashboardHtmlTest`'s, and the frames it drops and a socket gone quiet
 * `src/test/js/dashboard.test.js`'s too, which runs the script (`make js-tests`).
 */
class DashboardScriptTest : StringSpec() {
  private val js = scriptText("dashboard.js")

  private fun body(name: String) = js.functionBody(name)

  // The script's code, without its comments, which name htmx's functions in words.
  private val code = js.lines().filterNot { it.trimStart().startsWith("//") }.joinToString("\n")

  // The values [page] hands dashboard.js, as JSON in its tag's data-config.
  private fun configOf(page: String): JsonObject =
    scriptTags(page).single { it.first.endsWith("/dashboard.js") }.second.shouldNotBeNull()

  init {
    // ==================== Frames, views, and scrape-now ====================

    // The page counts its messages and drops a frame stamped below the count (src/test/js/dashboard.test.js, which
    // runs the script), reading the stamp at the start of the frame, on the attribute the server writes.
    "the page script should read a frame's stamp from the attribute the server writes" {
      js shouldContain """/^<span[^>]*\s${DashboardPage.VIEW_ATTR}="""
    }

    // Left and Right open the neighbouring view from anywhere on the page, not only from a focused tab: a click on a
    // tab loads a page whose focus is on <body>, and Safari never focuses a link on a click or a Tab. Typing is left
    // alone, so the arrows still move the caret in the search, as is a modified key: Alt+Left is the browser's Back.
    // A tab that had focus gets it back on the page that opens, so a keyboard user's next arrow keeps going from it.
    "the page script should switch views with the arrow keys from anywhere but a text field" {
      renderFullPage(snapshot(), DashboardLayout.PATH) shouldContain
        """<nav class="nav" id="${DashboardPage.NAV_ID}">"""

      js shouldContain "evt.key !== 'ArrowLeft' && evt.key !== 'ArrowRight'"
      js shouldContain "evt.altKey || evt.ctrlKey || evt.metaKey || evt.shiftKey || evt.repeat"
      // bar.js's, which the screens page's script shares (DashboardAssetsTest).
      js shouldContain "if (window.dashboardBar.typingIn(evt.target)) return;"
      js shouldContain "var from = focusedTab || document.querySelector(TABS + '[aria-current=\"page\"]');"
      js shouldContain "(tabs.indexOf(from) + step + tabs.length) % tabs.length"
      // The gate that left the arrows working only from a focused tab.
      js shouldNotContain "var tab = evt.target.closest(TABS);\n    if (!tab) return;"
      js shouldContain "window.location.assign(next.href);"
      js shouldContain "arrowedTo === window.location.pathname"
      // Kept per dashboard, so an arrow on the proxy's page never focuses a tab on an agent's.
      js shouldContain "var TAB_FOCUS_KEY = cfg.subject + '-dashboard-tab-focus';"
    }

    // Firefox, and Chrome since 130, put a region that scrolls, with nothing in it that takes focus, in the Tab order,
    // so a keyboard user can scroll it with the arrows: the agent's Activity table's scroller, or a Scrape now result's
    // excerpt, whose long lines run past the panel. There Left and Right opened another view, losing the result, so
    // the region couldn't be scrolled sideways. Left to a region that scrolls sideways, before the default is
    // prevented; one that fits, or clips or shows its overflow, as a cut name does, still switches views.
    "the arrow keys should scroll a focused region that scrolls sideways, not switch views" {
      val keydown = js.substringAfter("document.body.addEventListener('keydown',").substringBefore("\n  });")
      val leftToIt = "if (scrollsSideways(evt.target)) return;"
      keydown shouldContain leftToIt
      keydown.shouldPrecede(leftToIt, "evt.preventDefault();")
      body("scrollsSideways").apply {
        this shouldContain "if (el === document.body || el.scrollWidth <= el.clientWidth) return false;"
        this shouldContain "var overflow = window.getComputedStyle(el).overflowX;"
        this shouldContain "return overflow === 'auto' || overflow === 'scroll';"
      }
      // The regions it's for scroll sideways.
      DashboardCss.CSS shouldContain ".scroller { overflow-x:auto;"
      Regex("""\.scrape-result pre \{[^}]*\boverflow:auto;""").containsMatchIn(DashboardCss.CSS) shouldBe true
    }

    // From the listeners on <body>, as the other buttons are. Closing it hands focus back to its button. Escape closes
    // it from anywhere but a field being typed in, so it works after a mouse click in Safari, which leaves focus on
    // <body>, and Escape in the search still clears the search.
    "the page script should open and close the column guide from its button, its close button, and Escape" {
      js shouldContain "else if (evt.target.closest('#' + GUIDE_TOGGLE_ID)) showGuide(!guideOpen());"
      js shouldContain "toggle.setAttribute('aria-expanded', open ? 'true' : 'false');"
      js shouldContain "else if (guide && evt.target.closest('button.close')) closeGuide();"
      js shouldContain "if (guideOpen() && !window.dashboardBar.typingIn(evt.target)) closeGuide();"
      js.substringAfter("function closeGuide() {").substringBefore("}") shouldContain "toggle.focus();"
    }

    // A request of the script's own, through bar.js's request, which adds the header the route requires
    // (DashboardAssetsTest), so another site's page can't send it.
    "the page script should post a scrape-now with htmx's header and put the result in the panel" {
      js shouldContain "closest('button.scrape-now')"
      body("scrapeNow") shouldContain "window.dashboardBar.request(url, { method: 'POST' })"
      js shouldContain "panel.replaceChildren(result);"
      // Closing the panel hands focus back to the button that filled it.
      js shouldContain "function closeScrapeResult(panel)"
    }

    // A slow scrape's answer that came after a later click's, or after the panel was closed, wrote over the later
    // result, or into the closed panel, and was said. Each request is numbered, and a close counts as one, so only the
    // latest request's answer shows.
    "a scrape-now's answer should show only while its request is the latest, and never once the panel is closed" {
      js shouldContain "var scrapeSeq = 0;"
      body("scrapeNow").apply {
        this shouldContain "scrapeSeq += 1;\n    var mine = scrapeSeq;"
        // On the response, before a 401's reload, and again once its body is in, or it fails.
        shouldPrecede("if (mine !== scrapeSeq) return null;", "window.dashboardBar.sessionEnded(")
        this shouldContain
          "if (answer && mine === scrapeSeq) showScrapeAnswer(panel, path, answer.response, answer.body);"
        this shouldContain "if (mine === scrapeSeq) refuseScrape(panel, path, 'no answer from the ' + cfg.subject);"
      }
      body("closeScrapeResult") shouldContain "scrapeSeq += 1;"
    }
    // A scrape in flight, a refusal the guard answers in plain text, a reverse proxy's error page, or no answer at all
    // left the panel open with no close button, and Escape closes only the column guide, so it stayed until a reload.
    "the scrape-now panel should have its close button in every state" {
      body("scrapeNow").apply {
        this shouldContain "showScrapeNotice(panel, path, false, 'scraping…');"
        this shouldNotContain "panel.textContent ="
      }
      body("refuseScrape") shouldContain "showScrapeNotice(panel, path, true, reason);"
      body("showScrapeNotice").apply {
        this shouldContain "close.className = 'close';"
        this shouldContain "close.setAttribute('aria-label', '${ScrapeNowHtml.CLOSE_LABEL}');"
        this shouldContain "close.title = '${ScrapeNowHtml.CLOSE_TITLE}';"
        this shouldContain "panel.replaceChildren(head);"
      }
      // The same close button as the result's own, which the same click handler closes.
      ScrapeNowHtml.render(ScrapeNowResult.Refused(HttpStatusCode.NotFound, "gone")) shouldContain
        """<button type="button" class="close" aria-label="${ScrapeNowHtml.CLOSE_LABEL}" """ +
        """title="${ScrapeNowHtml.CLOSE_TITLE}">"""
    }

    // Behind a reverse proxy, a 502's HTML error page went into the panel as markup, its styles and all. Only the
    // route's own result, an HTML fragment whose one element starts with a heading the page can say, is put in as
    // markup, parsed inert first; anything else is said in words, as text.
    "only the scrape-now route's own result should reach the panel as markup" {
      body("scrapeResultOf").apply {
        this shouldContain "if (!/^text\\/html/i.test(response.headers.get('Content-Type') || '')) return null;"
        this shouldContain "var root = onlyElementOf(body);"
        this shouldContain "return root && isScrapeResult(root) ? root : null;"
      }
      body("onlyElementOf").apply {
        this shouldContain "var parsed = document.createElement('template');"
        this shouldContain "return parsed.content.children.length === 1 ? parsed.content.firstElementChild : null;"
      }
      body("isScrapeResult").apply {
        this shouldContain "var head = root.firstElementChild;"
        this shouldContain "root.tagName === 'DIV' && !!head && head.matches('div.sr-head[${DashboardPage.SAY_ATTR}]')"
      }
      body("showScrapeAnswer").apply {
        this shouldContain "var result = scrapeResultOf(response, body);"
        this shouldContain "/^text\\/plain/i.test("
        this shouldContain "refuseScrape(panel, path, "
      }
      body("textSpan") shouldContain "span.textContent = text;"
      // The template's alone: nothing else in the script parses markup.
      Regex("""\.innerHTML\s*=""").findAll(js).map { it.value }.toList() shouldBe [".innerHTML ="]
      body("onlyElementOf") shouldContain "parsed.innerHTML = body;"
    }

    // ==================== The search ====================

    // Typing schedules the search, and a "Problems only" change within its debounce applied the filter at once and
    // again when the timer ran out: two announces, and the count said twice.
    "a Problems only change should apply the filter once, in place of a search still waiting" {
      js.substringAfter("addEventListener('change', function (evt) {").substringBefore("});").apply {
        shouldPrecede("clearTimeout(filterTimer);", "applyFilter();")
      }
    }

    // The screens page takes a + before a screen's id in a link for a second pane, so #proxy/activity?q=refused+agent,
    // a search for "refused agent", opened Split with the query cut. URLSearchParams escapes a + typed in the search as
    // %2B, so every + it writes is a space.
    "the search should write a space in the page's URL as %20, never +" {
      body("applyFilter") shouldContain "var search = params.toString().replace(/\\+/g, '%20');"
    }

    // A row's link carries the filter its list was drawn with, so a row clicked after a search edit and before the
    // frame drawn from it pushed the old filter, which the page sent back: the list came back unfiltered under the
    // search box, until the next edit. The script gives the row's request the page's filter, which applyFilter wrote,
    // in place of the row's own. The agent's Paths rows are the only ones in a list the search filters; the proxy's
    // agent rows, in a view with no search, keep their link as it is.
    "a row of a filtered list should select with the page's filter, not the one it was drawn with" {
      val opens = "document.body.addEventListener('htmx:config:request', function (evt) {"
      val listener = js.substringAfter(opens).substringBefore("});")
      listener shouldContain "if (!row || !row.matches || !row.matches(FILTERED_ROW)) return;"
      listener shouldContain "ctx.request.action = ctx.request.action.split('?')[0] + window.location.search;"
      js shouldContain "var FILTERED_ROW = '[${DashboardPage.MATCH_COUNT_ATTR}] .md-row';"

      val agentList =
        AgentDashboardFixtures
          .page(AgentDashboardFixtures.snapshot([AgentPathView("orders", PathSource.STATIC, "", PathState.PENDING)]))
          .substringAfter("""id="${AgentDashboardHtml.PATH_LIST_ID}"""")
      agentList.substringBefore(">") shouldContain DashboardPage.MATCH_COUNT_ATTR
      agentList shouldContain """<button class="md-row""""
      renderFullPage(snapshot(), DashboardLayout.AGENT)
        .substringAfter("""id="${ProxyDashboardHtml.AGENT_LIST_ID}"""")
        .substringBefore(">") shouldNotContain DashboardPage.MATCH_COUNT_ATTR

      // What it relies on, in the htmx the dashboards serve: the event comes before the GET's URL is built from the
      // action, and the URL pushed is the one fetched.
      val htmx = htmxText("htmx.js")
      val trigger = htmx.substringAfter("async #handleTriggerEvent(ctx) {").substringBefore("await this.#issueRequest")
      val configured = "if (!this.#trigger(elt, \"htmx:config:request\", {ctx: ctx})) return"
      trigger shouldContain configured
      trigger.shouldPrecede(configured, "let url = new URL(ctx.request.action, document.baseURI);")
      htmx.substringAfter("#resolveHistoryAction(ctx) {").substringBefore("#handleHistoryUpdate(") shouldContain
        "let finalUrl = response?.raw?.url || ctx.request.action;"
    }

    // Light, dark, or auto, from the bar's button, kept in this browser; the head applies it before the page draws. The
    // button is bar.js's, which the page loads before dashboard.js, and which names the button a back or forward swaps
    // in.
    "the page should apply a stored theme in its head, and each press of its theme button should set the next" {
      val page = renderFullPage(snapshot())
      page.substringBefore("</head>") shouldContain DashboardPage.THEME_SCRIPT
      page shouldContain """<button type="button" class="theme" id="${DashboardPage.THEME_BUTTON_ID}""""
      page.shouldPrecede("/bar.js\"", "/dashboard.js\"")
      // The page's own script names neither the button nor the live region, and announces through the bar.
      js shouldNotContain "cycleTheme"
      js shouldNotContain DashboardPage.THEME_BUTTON_ID
      js shouldNotContain DashboardPage.ANNOUNCER_ID
      js shouldNotContain "showTheme"
      js shouldContain "window.dashboardBar.say('Connection to the ' + cfg.subject + ' lost. Reconnecting.')"
      scriptText("bar.js").apply {
        // Light, dark, auto, and around again, from the theme in force.
        this shouldContain "var THEMES = ['light', 'dark', 'auto'];"
        this shouldContain "return THEMES[(THEMES.indexOf(t) + 1) % THEMES.length];"
        this shouldContain "var t = nextTheme(currentTheme());"
        this shouldContain "localStorage.setItem(THEME_KEY, t)"
        // The theme in force is the page's own, as the head applied it, so a store that refuses writes can't stick it.
        this shouldContain "return document.documentElement.getAttribute('data-theme') || 'auto';"
        substringAfter("function currentTheme") shouldNotContain "localStorage.getItem"
        // The button's name and tooltip name the theme in force, auto's with the system's theme, which they follow as
        // it changes, and the next.
        this shouldContain "label += '. Press for ' + nextTheme(current) + '.';"
        this shouldContain "btn.setAttribute('aria-label', label);"
        this shouldNotContain "aria-pressed"
        this shouldContain "matchMedia('(prefers-color-scheme: dark)')"
        this shouldContain "systemDark.addEventListener('change', showTheme)"
      }
      // Outside every pushed region, so no frame resets it.
      ProxyDashboardHtml.pushFragment(snapshot(), null, "/dashboard") shouldNotContain DashboardPage.THEME_BUTTON_ID
    }

    // The script tells the server which layout the page shows, from its URL, on every announce. The map comes from
    // DashboardLayout, handed to the script in its tag, so a new layout can't be left out of it.
    "the page script should name each layout by its route" {
      configOf(renderFullPage(snapshot()))["layouts"] shouldBe
        buildJsonObject {
          put("paths", "PATH")
          put("activity", "ACTIVITY")
          put("settings", "SETTINGS")
        }
      body("layout") shouldContain
        "return Object.prototype.hasOwnProperty.call(cfg.layouts, r) ? cfg.layouts[r] : cfg.defaultLayout;"
    }

    // ==================== The page's values ====================

    // The values that differ by dashboard come in the script's tag, as JSON, and nothing else does: the ids and names
    // it spells are DashboardScriptContractTest's.
    "the script should read the page's five values from its tag's config" {
      js shouldContain "var cfg = JSON.parse(document.currentScript.dataset.config);"
      Regex("""cfg\.(\w+)""").findAll(js).map { it.groupValues[1] }.toSet() shouldBe
        ["subject", "home", "layouts", "defaultLayout", "selectionSegment"]
    }

    // Each dashboard's values, from its views: the one at the base is the default, and each other one is named by its
    // route's segment. The agent's views are the agent's page's and a relayed page's, the subject naming the socket's
    // end, the agent or the proxy, and the home the base of that end's dashboard (RelayPagesTest has a relayed page's).
    "the config should carry the subject, home, each layout by its route, the default, and the selection's segment" {
      DashboardScript.config("proxy", "/dashboard", DashboardLayout.entries, "agents") shouldBe
        buildJsonObject {
          put("subject", "proxy")
          put("home", "/dashboard")
          putJsonObject("layouts") {
            put("paths", "PATH")
            put("activity", "ACTIVITY")
            put("settings", "SETTINGS")
          }
          put("defaultLayout", "AGENT")
          put("selectionSegment", "agents")
        }
      DashboardScript.config("agent", "", AgentLayout.entries, AgentDashboardHtml.SELECTION_SEGMENT) shouldBe
        buildJsonObject {
          put("subject", "agent")
          put("home", "")
          putJsonObject("layouts") {
            put("connection", "CONNECTION")
            put("activity", "ACTIVITY")
            put("settings", "SETTINGS")
          }
          put("defaultLayout", "PATHS")
          put("selectionSegment", "paths")
        }
    }

    // A selected row's route is the segment, a slash, and an id with no slash, as `<base>/agents/<id>`: matched as a
    // prefix, never by a RegExp built from the page's values.
    "a selected row's id should be the route after the selection's segment, matched by prefix" {
      body("selectedId").apply {
        this shouldContain "var prefix = cfg.selectionSegment + '/';"
        this shouldContain "r.indexOf(prefix) === 0"
        this shouldContain "id.indexOf('/') < 0"
      }
      js shouldNotContain "RegExp("
    }

    // htmx and the bar's script (each of its functions too) are globals of other scripts on the page, named through
    // window, so a linter needs no globals list.
    "the script should name htmx and the bar's script through window" {
      // A global's member or call, unqualified; an event's name, such as 'htmx:ws:close', is neither.
      Regex(
        """(?<![\w.$])((htmx|dashboardBar)\s*[.(\[]|""" +
          """(say|showTheme|typingIn|request|sessionEnded|giveUpAfter|isUp)\s*\()""",
      )
        .findAll(code)
        .map { it.value }
        .toList()
        .shouldBeEmpty()
      code shouldContain "window.htmx.process(document.body, true);"
      code shouldContain "window.dashboardBar.say("
    }

    // ==================== Connection indicator ====================

    // The status region always ships both labels; CSS driven by the body's ws-down class decides which
    // shows. Rendering only "live" and swapping text in JS would leave the disconnected label absent
    // exactly when the server (which does the rendering) is unreachable.
    "the status region should carry both the live and reconnecting labels" {
      val status = ProxyDashboardHtml.pushFragment(snapshot(), null, "/dashboard")
      status shouldContain "live"
      status shouldContain "reconnecting"
    }

    // The whole point: the WebSocket extension reconnects on its own, and these handlers are what makes
    // that effort visible. A close must mark the page down; an open must clear it.
    "the page script should flip the connection state on the WebSocket lifecycle events" {
      js shouldContain "addEventListener('htmx:ws:close'"
      js shouldContain "addEventListener('htmx:ws:after:connection'"
      js shouldContain "ws-down"
      // before:connection also fires for the first connect on load; reacting to it would flash red before the initial
      // open, so its one listener only cancels a connect while the screens page has the page's pane hidden (see below),
      // or begins to count the page's silence, and marks nothing down. ws:error also reports a message that failed to
      // send or swap on an open socket, so no listener may be wired for it. Asserted as the precise listener form
      // rather than the bare event name, which the explaining comment legitimately mentions.
      val beforeConnection =
        js.substringAfter("addEventListener('htmx:ws:before:connection', function (evt) {").substringBefore("});")
      beforeConnection.trim() shouldBe "if (paused) evt.preventDefault(); else listenAfresh();"
      js shouldNotContain "addEventListener('htmx:ws:error'"
    }

    // What the check on a page that hears nothing relies on (checkQuiet, which src/test/js/dashboard.test.js runs), in
    // the extension the dashboards serve: it fires before:connection before the first connect and each retry, so a page
    // whose socket closes is never quiet while the extension tries again; it connects as a tab is shown without firing
    // it, for which the page listens itself; and dropping the page's connection fires a close, which shows the page
    // down until its next socket opens.
    "the WebSocket extension should say as it's about to connect, and as it drops the page's connection" {
      val ext = htmxText("ext/hx-ws.js")
      Regex("triggerHtmxEvent\\(element, 'htmx:ws:before:connection'").findAll(ext).count() shouldBe 2
      ext.substringAfter("connection.visibilityHandler = () => {").substringBefore("};") shouldNotContain
        "before:connection"
      js shouldContain "document.addEventListener('visibilitychange', listenAfresh);"
      ext.substringAfter("function cleanupElement(element) {").substringBefore("\n    }\n").shouldPrecede(
        "api.triggerHtmxEvent(element, 'htmx:ws:close', {",
        "cleanupConnection(element, connection);",
      )
    }

    // The proxy's screens page never unloads a frame, so a hidden pane's page would keep its socket, holding one of
    // maxSessions' slots and, for an agent's page on the proxy, keeping the agent sending. The screens page tells each
    // same-origin frame whether its pane is shown, and a hidden one closes its socket and keeps the WebSocket extension
    // from reconnecting, through the extension's own teardown, without showing the page down; shown again, it connects
    // at once.
    // A Paths row's link into a tool the screens page lists (PathTableHtml) opens in that tool's screen, beside this
    // dashboard, when the dashboard is in the page: a plain click asks the page, at this page's own origin, to follow
    // the link the row names. The first screensShown message says the page holds this one; a modified click, another
    // button, or a page no screens page holds follows the href to a new tab.
    "a plain click on a screens link should ask the screens page holding the dashboard to follow it" {
      js shouldContain "var inScreens = false;"
      js shouldContain "inScreens = true;"
      js shouldContain "var MODIFIER_KEYS = ['altKey', 'ctrlKey', 'metaKey', 'shiftKey'];"
      body("asksForNewTab") shouldContain
        "return evt.button !== 0 || MODIFIER_KEYS.some(function (key) { return evt[key]; });"
      body("screensLinkOf").apply {
        this shouldContain "if (!inScreens || asksForNewTab(evt)) return null;"
        this shouldContain "closest('a[${ProxyDashboardHtml.SCREENS_LINK_ATTR}]')"
        this shouldContain "getAttribute('${ProxyDashboardHtml.SCREENS_LINK_ATTR}')"
      }
      js shouldContain "var screensLink = screensLinkOf(evt);"
      js shouldContain "evt.preventDefault();\n    window.parent.postMessage({ ${DashboardScript.SCREENS_LINK}: " +
        "screensLink }, location.origin);"
    }

    "a hidden screen should close its socket, which only a same-origin message does" {
      js shouldContain "screensShown"
      js shouldContain "e.origin !== location.origin"
      js shouldContain "if (e.data.screensShown) resume(); else pause();"
      // htmx's own teardown of the page's htmx, the connection's included (its socket, a reconnect it has scheduled,
      // and its visibility handler), with hx-ignore keeping htmx from wiring it again; shown again, all of it rewired
      // from the attributes, which connects at once.
      body("pause").apply {
        this shouldContain "paused = true;"
        this shouldContain "document.body.setAttribute('hx-ignore', '');"
        this shouldContain "window.htmx.process(document.body, true);"
        this shouldContain "document.body.removeAttribute('hx-ignore');"
        this shouldNotContain "connected("
      }
      body("resume").apply {
        this shouldContain "paused = false;"
        this shouldContain "window.htmx.process(document.body, true);"
      }
      // A close while paused is the pause's own, as is the close of the socket hidden with a page the browser keeps in
      // its back/forward cache (below), which says nothing and asks about no session.
      js.substringAfter("addEventListener('htmx:ws:close', function (evt) {").substringBefore("});") shouldContain
        "if (paused || (hiddenSocket && evt.detail.connection.socket === hiddenSocket)) return;\n" +
        "    if (!document.hidden) { connected(false); checkSession(); }"
    }

    // The browser can keep a page in its back/forward cache and show it again on a Back or Forward without loading it.
    // The extension closes the socket as the page is hidden, and opens it again as the page is shown only if it has
    // closed by then; a close the browser delivers once the page is shown it takes for a close the page meant, and
    // drops the connection, which left the page down for good. Shown again from the cache, a page whose socket is
    // closing or closed connects at once, through htmx's teardown and wiring of the page, as resume does; not one the
    // screens page has paused. The close of the socket the extension closed as the page was hidden, and the teardown's
    // of it, are a pause's: they say nothing and ask about no session (the close listener, above).
    "a page shown again from the back/forward cache should connect again if its socket is closing or closed" {
      val pageShow =
        js.substringAfter("window.addEventListener('pageshow', function (evt) {").substringBefore("\n  });")
      pageShow shouldContain "var s = conn && conn.socket;"
      pageShow shouldContain "evt.persisted && !paused && s && "
      pageShow shouldContain "(s.readyState === WebSocket.CLOSING || s.readyState === WebSocket.CLOSED)"
      pageShow shouldContain "window.htmx.process(document.body, true);"
      pageShow shouldNotContain "connected("
      pageShow shouldNotContain "say("
      // The socket the extension's own pagehide listener, which runs first, has just closed.
      js.substringAfter("window.addEventListener('pagehide', function () {").trim() shouldStartWith
        "hiddenSocket = conn && conn.socket;"
    }

    // What the back/forward cache handler answers, in the extension the dashboards serve (hx-ws.min.js, built from
    // this file): it closes each socket as the page is hidden with 1000, which isn't one of its reconnect codes, its
    // visibility handler opens again only a socket that has closed, and its teardown drops a socket's listeners, so a
    // close that comes after it is never heard. An htmx that changes any of these fails here, so the handler is looked
    // at again rather than left to run beside it.
    "the WebSocket extension should leave a page shown again from the cache down if its socket was still closing" {
      val ext = htmxText("ext/hx-ws.js")
      ext.substringAfter("window.addEventListener('pagehide', () => {").substringBefore("});") shouldContain
        "connection.socket.close(1000, "
      Regex("""\b\d{4}\b""")
        .findAll(ext.substringAfter("reconnectCodes: [").substringBefore("]"))
        .map { it.value.toInt() }
        .toList() shouldBe [1001, 1005, 1006, 1011, 1012, 1013, 1014]
      ext shouldContain "if (config.reconnect && config.reconnectCodes.includes(event.code) && element.isConnected) {"
      ext shouldContain "} else if (!connection.socket || connection.socket.readyState === WebSocket.CLOSED) {"
      ext.substringAfter("function cleanupConnection(element, connection) {").substringBefore("\n    }\n") shouldContain
        "connection.abortController.abort();"
    }

    // A session that ends while the page is open, by expiring, a Log out elsewhere, or a proxy restart: the socket
    // closes, the page asks whether it may still use the dashboard, and on a 401 reloads, which the server answers with
    // the login page. A scrape refused with a 401 does the same, rather than showing the refusal in the panel. The
    // request and the 401's reload are bar.js's, which the screens page's script shares (DashboardAssetsTest).
    "the page script should send an expired session to the login page" {
      body("checkSession").apply {
        this shouldContain "window.dashboardBar.request(base + '/session')"
        this shouldContain ".then(window.dashboardBar.sessionEnded, function () {"
        // Freed whatever the answer, or none.
        this shouldContain ".then(function () { checkingSession = false; });"
      }
      // Only on a page with a login, which has Log out, and one check at a time: every failed reconnect closes the
      // socket again.
      js shouldContain "if (checkingSession || !document.getElementById('${DashboardPage.LOGOUT_ID}')) return;"
      Regex("""addEventListener\('htmx:ws:close', function \(evt\) \{[^}]*checkSession\(\)""")
        .containsMatchIn(js) shouldBe true
      body("scrapeNow") shouldContain "if (window.dashboardBar.sessionEnded(response)) return null;"
    }

    // htmx 4 renamed every WebSocket event and attribute. A listener left on an htmx 2 name never fires,
    // so the page would keep claiming "live" through an outage; ws-connect still works but logs a
    // deprecation warning on every load; and hx-ext no longer exists.
    "the page should use no htmx 2 WebSocket names" {
      val page = renderFullPage(snapshot())
      js shouldNotContain "htmx:wsOpen"
      js shouldNotContain "htmx:wsClose"
      js shouldNotContain "htmx:wsError"
      js shouldNotContain "htmx:pushedIntoHistory"
      page shouldNotContain " ws-connect="
      page shouldNotContain "hx-ext="
      page shouldNotContain "wsReconnectDelay"
    }

    // htmx 4 dispatches its history events on document, not <body>. A listener on the body would never
    // hear a row click push its URL, so the server would keep pushing the previous agent's detail pane.
    "the page should listen for history pushes on the document" {
      js shouldContain "document.addEventListener('htmx:after:history:push', announce)"
      js shouldContain "window.addEventListener('popstate', announce)"
    }

    // The extension closes the socket of a hidden tab and reopens it when the tab is shown. That pause must
    // not read as an outage, or every tab switch would turn the beacon red and announce a lost connection.
    "the page should ignore a close made while the tab is hidden" {
      // Nor ask about its session: a hidden tab gives up its socket on purpose.
      js shouldContain "if (!document.hidden) { connected(false); checkSession(); }"
    }

    // Each failed reconnect attempt closes the socket again. Writing the live region on every close would
    // re-announce the outage every couple of seconds, so only the transition into it is announced.
    "the page should announce a lost connection once per outage" {
      js shouldContain
        "if (!up && !wasDown) window.dashboardBar.say('Connection to the ' + cfg.subject + ' lost. Reconnecting.');"
      js shouldContain
        "else if (up && wasDown) window.dashboardBar.say('Connection to the ' + cfg.subject + ' restored.');"
    }

    // Rows come and go with the pushes, so a listener attached to a copy button could go with its row.
    "the page should handle copy clicks from one listener on the body" {
      js shouldContain "document.body.addEventListener('click'"
      js shouldContain "evt.target.closest('button.copy')"
      js shouldContain "btn.getAttribute('${DashboardPage.COPY_ATTR}')"
    }

    // navigator.clipboard is undefined outside a secure context, and the dashboard is usually plain http on
    // a LAN address. Without the fallback the button would do nothing on exactly the pages that use it most.
    "the page should copy without the clipboard API outside a secure context" {
      js shouldContain "if (navigator.clipboard && window.isSecureContext) return"
      js shouldContain "document.execCommand('copy')"
    }

    // The proxy URL's host is the one the viewer opened the dashboard at, which the proxy can't know: a name or address
    // it is reached by from outside, or through a port forward. The scrape port is plain HTTP.
    "the page should build a proxy URL from its own host and the proxy's scrape port" {
      js shouldContain "'http://' + window.location.hostname + ':'"
      js shouldContain "document.body.getAttribute('${DashboardPage.SCRAPE_PORT_ATTR}')"
      js shouldContain "btn.getAttribute('${DashboardPage.PROXY_PATH_ATTR}')"
    }

    // A push that lands while the mark is showing gives the marked button the server's class again, without the mark.
    // After each push: the copy result back on its button, the title's problem count, and a new filter's row count.
    "the page should put a copy result back on the button, and update the title, after each push" {
      val handler =
        js
          .substringAfter("addEventListener('htmx:ws:after:message:incoming', function () {")
          .substringBefore("});")

      handler shouldContain "applyMark();"
      handler shouldContain "updateTitle();"
      handler shouldContain "sayCount();"
      // A new filter's count, said once, and only once the frame shown is one rendered from the filter's message.
      body("sayCount").apply {
        this shouldContain "if (!countDue || shownBefore(countDue)) return;"
        this shouldContain "countDue = 0;"
      }
      body("shownBefore") shouldContain
        "return !bar || Number(bar.getAttribute('${DashboardPage.VIEW_ATTR}')) < n;"
    }

    // Converted in the fragment before the swap rather than in the page after it, so no frame shows the proxy's zone
    // between the two, and once for the times the page was served with.
    "the page should show scrape times in the viewer's zone before each swap" {
      js shouldContain "localTimes(document);"
      js shouldContain "document.addEventListener('htmx:before:swap'"
      js shouldContain "if (task.fragment) localTimes(task.fragment);"
    }

    // The mark is an icon and a colour, neither of which reaches a screen reader.
    "the page should announce the result of a copy" {
      js shouldContain "window.dashboardBar.say(what + ' copied.')"
      js shouldContain "window.dashboardBar.say('Could not copy the ' + what.toLowerCase() + '.')"
    }

    // htmx 4 refetches the page on every back or forward and runs the scripts of what it swaps into <body>, a script
    // tag with a src included, so a script there ran again on each one and needed a guard, or it stacked another set
    // of listeners. The page loads its scripts from its head instead, deferred, which the swap leaves out, so each
    // runs once per page load, with no guard; bar.js names the theme button the swap brings (DashboardAssetsTest).
    "the page's scripts should load from its head, deferred, with none in its body" {
      DashboardLayout.entries.forEach { layout ->
        val page = renderFullPage(snapshot(), layout)
        scriptTags(page).map { it.first.substringAfterLast('/') } shouldBe ["bar.js", "dashboard.js"]
        bodyScripts(page).shouldBeEmpty()
      }
      js shouldNotContain "UiInit"
    }

    // What the placement relies on: htmx cuts a page's <head> from the response it swaps in before it runs the
    // response's scripts. Read from the htmx the dashboards serve, so an htmx that ran a restored page's head scripts
    // fails here, not in a browser.
    "htmx should cut a swapped page's head before it runs the scripts of what it swaps in" {
      val htmx = htmxText("htmx.js")
      val makeFragment = htmx.substringAfter("#makeFragment(text) {").substringBefore("\n        }\n")
      val cutHead = """response = response.replace(/<head(\s[^>]*)?>[\s\S]*?<\/head>/i"""
      makeFragment shouldContain cutHead
      makeFragment.shouldPrecede(cutHead, "this.#processScripts(fragment);")
      // A history restore swaps the refetched page with this, into <body>.
      htmx.substringAfter("async #restoreHistory(").substringBefore("#resolveHistoryAction(") shouldContain
        "swap: 'outerSync',"
    }

    // What the pushed regions rely on (DashboardPage.MORPH): htmx has a swap of that name, which changes the elements
    // there in place and never takes one with an id for another's. An htmx that renamed it would throw on each push, as
    // on any swap it doesn't know, and the page would stand still.
    "htmx should have the swap that changes a region in place, by its elements' ids" {
      val htmx = htmxText("htmx.js")
      htmx shouldContain "} else if (swapStyle === '${DashboardPage.MORPH}') {"
      htmx shouldContain "return !oldNode.id || oldNode.id === newNode.id;"
    }

    // The extension's default backoff doubles up to a minute and only resets on a successful open, so a
    // brief outage can leave the page idle for tens of seconds after the proxy is already back. The page
    // caps it in htmx's config; this guards that cap against regressing to the default, which would
    // silently reintroduce the long lag.
    "the page should cap the WebSocket reconnect backoff" {
      val page = renderFullPage(snapshot())
      // kotlinx.html escapes the attribute's quotes, so match the names and values, not the JSON.
      page shouldContain "reconnectMaxDelay&quot;:2000"
      page shouldContain "reconnectDelay&quot;:500"
    }

    // htmx 4 swaps a 4xx or 5xx response in. A row click that failed would replace #detail with the error
    // body, and the pushes, which address #detail, would have nothing left to update.
    "the page should keep error responses from being swapped in" {
      val page = renderFullPage(snapshot())
      page shouldContain "noSwap&quot;:[204,304,&quot;4xx&quot;,&quot;5xx&quot;]"
    }

    // htmx reads its config once, when htmx.min.js loads, so a meta tag after the script is ignored.
    "the htmx config should precede the htmx script" {
      val page = renderFullPage(snapshot())
      page.shouldPrecede("""name="htmx-config"""", "htmx.min.js")
    }

    // The assets are cached for a year, so their URLs must change when htmx does; a fixed URL would leave a
    // browser running its cached htmx against the next version's markup.
    "the page should load its scripts from the versioned asset directory" {
      val page = renderFullPage(snapshot())
      DashboardServer.ASSET_DIR shouldContain DashboardServer.HTMX_VERSION
      page shouldContain """src="/dashboard/${DashboardServer.ASSET_DIR}/htmx.min.js""""
      page shouldContain """src="/dashboard/${DashboardServer.ASSET_DIR}/hx-ws.min.js""""
      // The dashboards' own scripts, under a version of their own bytes.
      page shouldContain """src="/dashboard/${DashboardAssets.DIR}/bar.js""""
      page shouldContain """src="/dashboard/${DashboardAssets.DIR}/dashboard.js""""
    }

    "the stylesheet should define the disconnected treatment and hide it by default" {
      val page = renderFullPage(snapshot())
      // Hidden until the body carries ws-down.
      page shouldContain ".conn .conn-down { display:none; }"
      page shouldContain "body.ws-down .conn .conn-down { display:inline; }"
      page shouldContain "body.ws-down .beacon"
    }
  }
}

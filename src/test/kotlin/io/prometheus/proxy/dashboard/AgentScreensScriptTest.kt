@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.dashboard

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.prometheus.common.dashboard.DashboardAssets
import io.prometheus.common.dashboard.functionBody
import io.prometheus.common.dashboard.scriptText
import io.prometheus.common.dashboard.shouldPrecede
import io.prometheus.proxy.dashboard.ScreensHtml.renderScreens
import io.prometheus.proxy.relay.AgentRelayRegistry
import kotlinx.html.html
import kotlinx.html.stream.createHTML

/**
 * The agents' part of the screens page's script, `screens.js` ([DashboardAssets]), checked as `ScreensScriptTest`
 * checks the rest: that it runs inside the page's script, after the probes, that it asks for the agent list the page
 * names, with the session and the page's header, and reloads on a 401, that it builds a new agent's screen as the page
 * renders one, after every other screen, that it takes a departed agent's screen out of every place the page keeps it,
 * and that it fills a pane's picker as it's about to open. Which entries it applies, the screens it adds, takes over,
 * and marks down, and which departs, never a shown one, are `src/test/js/screens.test.js`'s, which runs the script
 * (`make js-tests`). The list's route is `ProxyScreensTest`'s, and its JSON `ScreensHtmlTest`'s.
 */
class AgentScreensScriptTest : StringSpec() {
  private val js = scriptText("screens.js")

  private fun body(name: String) = js.functionBody(name)

  private val tab = AgentRelayRegistry.Tab(launch = "LaunchA", title = "alpha", relayUp = true, name = "alpha")

  // A screens page with agent screens on, and [tab]'s agent connected.
  private val page =
    createHTML().html {
      renderScreens(ScreensHtml.Page("proxy", "/dashboard", [], false, [tab], agentScreens = true))
    }

  init {
    // Inside the page's script, whose state it reads, after the probes that ask for the list.
    "the agents' part should run inside the page's script, after the probes" {
      js.shouldPrecede("function probeAll(", "function refreshAgents(")
      // Before the script's IIFE ends, its last line.
      js.substringAfterLast("function addScreen(") shouldContain "\n})();"
      js shouldContain "\n  function refreshAgents() {"
    }

    // The page names the list's route on its stage only with agent screens on, so without them the script asks for
    // nothing.
    "the agent list should be asked for where the page's stage says, and only there" {
      js shouldContain "var agentList = stage.getAttribute('data-agent-list');"
      page shouldContain """data-agent-list="${ScreensHtml.agentListPath("/dashboard")}""""
      body("refreshAgents").apply {
        this shouldContain "if (!agentList || refreshing) return;"
        this shouldContain "window.dashboardBar.request(agentList, {"
      }
    }

    // With the session cookie, behind the login, and the header the page's script sends with each request, which
    // bar.js's request adds (DashboardAssetsTest); never from the browser's cache; and given up before the next round,
    // as a probe is.
    "the agent list should be asked for with the session and the page's header, uncached and bounded" {
      body("refreshAgents").apply {
        this shouldContain
          "cache: 'no-store', credentials: 'same-origin', " +
          "signal: window.dashboardBar.giveUpAfter(PROBE_TIMEOUT_MILLIS)"
        this shouldNotContain "credentials: 'omit'"
      }
    }

    // A 401 means the login ended: the reload leads to the login page (bar.js's sessionEnded). Any other refusal marks
    // the agents down, as no answer does (screens.test.js, which runs the script), and so does a body that isn't JSON,
    // as a reverse proxy's maintenance page; an answer that's JSON but no list changes nothing.
    "a 401 from the agent list should reload the page, and any other refusal mark the agents down" {
      body("refreshAgents").apply {
        this shouldContain "if (window.dashboardBar.sessionEnded(response)) return null;"
        this shouldContain "if (!response.ok) throw "
        shouldPrecede("sessionEnded(response)", "if (!response.ok) throw ", "return response.json();")
        this shouldContain "if (Array.isArray(list)) applyAgents(list);"
        // Freed before the list is applied, or before a failure is, so neither, throwing, can stop the polling.
        shouldPrecede("refreshing = false;", "applyAgents(list);")
        substringAfter("applyAgents(list);").shouldPrecede("refreshing = false;", "agentListLost();")
      }
    }

    // The script applies only an entry whose id is a string with the agents' prefix (screens.test.js, which runs it),
    // which the list gives every agent and no written screen's id can have, so no entry can stand for the proxy's tab,
    // the grid, or a written screen.
    "an agent's screen's id, and no other, should have the agents' prefix" {
      ScreensHtml.agentList([tab], "/dashboard") shouldContain """"id":"${Screen.AGENT_ID_PREFIX}LaunchA""""
      [Screen.PROXY_ID, Screen.ALL_ID, Screen.idOf("Grafana")].filter {
        it.startsWith(Screen.AGENT_ID_PREFIX)
      } shouldBe []
    }

    // Which agents the list adds, keeps, and marks down is screens.test.js's, which runs the script. The tabs are
    // measured again only when a screen was added, taken over, renamed, or removed, with the pickers marked out of date
    // then too.
    "the tabs should be measured again only when the agent list changed the screens" {
      body("applyAgents") shouldContain "if (changed || removed.length) screensChanged();"
      body("screensChanged").apply {
        this shouldContain "screensVersion++;"
        this shouldContain "filterMenu();"
        shouldPrecede("measureTabs();", "render();")
      }
      [
        "refreshAgents", "applyAgents", "applyEntry", "addScreen", "relaunch", "rekey", "removeScreen", "nameScreen",
      ].forEach { name ->
        body(name) shouldNotContain "measureTabs"
      }
    }

    // The proxy cuts an agent's title with the start of its launch ID while two connected agents share its name, and
    // stops once one is gone, so a screen already on the page takes its new name from the list, wherever the page
    // shows it, as text, and its pane's picker is made again with it. A name the list doesn't change touches nothing.
    "a screen on the page should take its name from the list when it changes" {
      body("applyEntry").apply {
        this shouldContain "} else if (nameOf(entry.id) !== String(entry.name)) {"
        this shouldContain "nameScreen(entry.id, String(entry.name));"
      }
      body("nameScreen").apply {
        this shouldContain "el.querySelector('.name').textContent = name;"
        this shouldContain "var title = relayedTitle(name, paneIdentity(id));"
        this shouldContain "tabs[id].setAttribute('title', title);"
        this shouldContain "frameOf(id).setAttribute('title', title);"
        this shouldContain "resetPicker(id);"
        this shouldNotContain "innerHTML"
      }
      body("resetPicker").apply {
        this shouldContain "picker.textContent = '';"
        this shouldContain "addOption(picker, id, nameOf(id));"
        this shouldContain "picker.value = id;"
        this shouldContain "picker.removeAttribute('data-filled');"
      }
    }

    // Which gone agent's screen departs, and that a shown one never does, is screens.test.js's, which runs the script.

    // Out of every place the page keeps a screen, each that rekey moves included, so nothing is left to name it; its
    // own pane, tab, and menu entry leave the page, and nothing else moves, so no other frame reloads. Focus on any of
    // it goes where the reader is: the menu's search while the menu is open, else the current tab.
    "a departed agent's screen should leave every place the page keeps it, and nothing else" {
      body("removeScreen").apply {
        this shouldContain "if (sizer) sizer.unobserve(pane.querySelector('.view'));"
        this shouldContain "loader.unobserve(pane);"
        this shouldContain "tabs[id].remove();"
        this shouldContain "menuItems[id].parentNode.remove();"
        this shouldContain "ids.splice(ids.indexOf(id), 1);"
        this shouldContain "delete map[id];"
        this shouldContain "if (first === id) first = PROXY_ID;"
        this shouldContain "if (second === id) second = null;"
        this shouldContain "if (held) (menuOpen() ? search : tabs[first]).focus();"
        Regex("""\.remove\(\)""").findAll(this).count() shouldBe 3
        // Its elements are read before they leave the page, and the focus with them.
        shouldPrecede("var held =", "pane.remove();")
      }
      // The maps it clears are the maps rekey moves.
      val maps = Regex("""\[(panes, [^\]]+)\]\.forEach\(function \(map\)""")
      maps.find(body("removeScreen"))?.groupValues?.get(1) shouldBe maps.find(body("rekey"))?.groupValues?.get(1)
      // A picker may list a screen removed while it was open: picking it changes nothing.
      js shouldContain "if (!panes[picked]) return;"
    }

    // unobserve doesn't take back an entry the observer queued, so the loader's next callback can still bring one for a
    // pane removeScreen took out, as can a frame's load queued before it. Its screen has no pane, so show and tellShown
    // threw, and the rest of the callback's entries went unhandled, a tile coming near left blank. The loader passes
    // over an entry whose pane isn't its screen's, before near names the screen again, and tellShown a screen with no
    // pane.
    "an entry or a load queued for a removed screen's pane should be passed over" {
      js.substringAfter("var loader = new IntersectionObserver(").substringBefore("}, {").apply {
        shouldPrecede(
          "var id = entry.target.getAttribute('data-screen');",
          "if (panes[id] !== entry.target) return;",
          "near[id] = entry.isIntersecting;",
        )
      }
      body("tellShown").apply {
        shouldPrecede("if (!panes[id]) return;", "var frame = frameOf(id);")
      }
    }

    // Each pane's picker holds its own screen alone until it's about to open, when it's filled with every screen, the
    // listed ones' options first, then the agents' in their group, its own selected: on a press, before the browser
    // opens it, as it takes focus, before a key can, and on a key. An add, takeover, or removal walks no picker, so a
    // page of many agents does an add's work once, not once a pane; a filled picker fills again only after the agent
    // list changed the screens.
    "a pane's picker should be filled with every screen as it's about to open, and an add walk no picker" {
      js shouldContain "['pointerdown', 'focusin', 'keydown'].forEach(function (type) {"
      js shouldContain "var picker = evt.target.closest && evt.target.closest('.pane-bar select');"
      js shouldContain "if (picker) fillPicker(picker);"
      body("fillPicker").apply {
        this shouldContain "var version = String(screensVersion);"
        this shouldContain "if (picker.getAttribute('data-filled') === version) return;"
        this shouldContain "ids.forEach(function (id) { addOption(picker, id, nameOf(id)); });"
        this shouldContain "picker.value = own;"
        this shouldContain "picker.setAttribute('data-filled', version);"
        shouldPrecede("=== version) return;", "picker.textContent = '';")
      }
      // Only fillPicker walks the screens into a picker, and nothing walks the pickers.
      js shouldNotContain "querySelectorAll('.pane-bar select')"
      js shouldNotContain "querySelectorAll('.pane-bar option')"
      ["addScreen", "newPane", "relaunch", "rekey", "removeScreen", "nameScreen", "resetPicker"].forEach { name ->
        body(name) shouldNotContain "ids.forEach"
      }
    }

    // A restarted agent is a new launch, with a screen id of its own, so it would get a second tab beside its old one,
    // marked down. Instead a new launch takes over the screen of its name whose agent the list doesn't name connected,
    // the last such, where it is, so no frame moves: the screen is moved to the launch's id everywhere the page keeps
    // it, takes the launch's name, as text, and its frame the launch's pages, reloaded if it had loaded, with the path
    // a link last gave it. The list names the old launch as kept, not connected, for a while after its agent left, and
    // a kept launch's screen is taken over as a gone one's is. A namesake the list names connected, beside it, keeps
    // its screen, and the launch gets its own.
    // An agent of another identity taking a gone agent's name would otherwise take over its tab, and a viewer watching
    // it would see the other agent's dashboard where the first one's was.
    "a new launch of an agent should take over its gone namesake's screen of its identity, never a connected one's" {
      body("goneNamesake").apply {
        this shouldContain "return isGone(id, connected) && namesakeKey(id) === namesake;"
        this shouldContain "return namesake && gone.length ? gone[gone.length - 1] : null;"
        // Not whether the list names it, which it does while the proxy keeps the launch.
        this shouldNotContain "kept["
      }
      body("applyEntry") shouldContain "var gone = goneNamesake(namesakeOf(entry), connected);"
      body("namesakeOf") shouldContain "return typeof entry.namesake === 'string' ? entry.namesake : '';"
      body("identityOf") shouldContain "return typeof entry.identity === 'string' ? entry.identity : '';"
      // The launches the list names connected are known before any entry is applied, so a launch that left in this
      // same round can be taken over, and one still connected can't.
      body("applyAgents").apply {
        shouldPrecede("connected[entry.id] = true;", "applyEntry(entry, connected)")
      }
      body("rekey").apply {
        this shouldContain "ids[ids.indexOf(from)] = to;"
        this shouldContain "[panes, tabs, menuItems, tabWidth, loaded, near].forEach(function (map) {"
        this shouldContain "el.setAttribute('data-screen', to);"
        this shouldContain "link.setAttribute('href', '#' + to);"
        this shouldContain "if (first === from) first = to;"
        this shouldContain "if (second === from) second = to;"
      }
      body("relaunch").apply {
        this shouldContain "nameScreen(id, String(entry.name));"
        this shouldContain "frame.setAttribute('data-url', url);"
        this shouldContain "frame.setAttribute('data-start', url);"
        this shouldContain "if (frame.getAttribute('src')) load(id, loaded[id] === undefined ? null : loaded[id]);"
        this shouldNotContain "innerHTML"
        this shouldNotContain "insertBefore"
        shouldPrecede("rekey(from, id);", "nameScreen(")
      }
      // A frame's load tells its pane's page by the pane's id as it loads, which a takeover changes.
      body("watch").shouldPrecede(
        "frame.addEventListener('load', function () {",
        "var loadedId = frame.closest('.pane').getAttribute('data-screen');",
        "tellShown(loadedId);",
      )
    }

    // Its name is the agent's, so it goes in as text, never as markup: every element is created and given its text with
    // textContent, its attributes with setAttribute.
    "a new agent's screen should be built from text, never markup" {
      body("element").apply {
        this shouldContain "var el = document.createElement(tag);"
        this shouldContain "el.textContent = text;"
      }
      ["innerHTML", "outerHTML", "insertAdjacentHTML", "document.write", "DOMParser", "createContextualFragment"]
        .filter { it in js } shouldBe []
      body("newLink").apply {
        this shouldContain "link.appendChild(relayGlyph());"
        this shouldContain "link.appendChild(element('span', 'name', name));"
        this shouldContain "link.appendChild(element('span', 'sr-only', RELAYED_WORDS));"
        // The glyph, the name, the words after it, outside the name the search matches, then the state.
        shouldPrecede("relayGlyph()", "'name'", "RELAYED_WORDS", "'sr-only state'")
      }
      body("relayGlyph").apply {
        this shouldContain "element('span', 'via')"
        this shouldContain "setAttribute('aria-hidden', 'true')"
      }
      body("newPane").apply {
        this shouldContain "bar.appendChild(relayGlyph());"
        this shouldContain "bar.appendChild(element('span', 'name', name));"
        this shouldContain "frame.setAttribute('title', relayedTitle(name, screen.identity));"
        // Its picker holds its own screen alone, until it's about to open (fillPicker).
        this shouldContain "addOption(picker, id, name);"
        this shouldNotContain "ids.forEach"
        this shouldNotContain "picker.appendChild(newOption("
      }
      body("addScreen") shouldContain "tab.setAttribute('title', relayedTitle(name, identity));"
      body("relayedTitle") shouldContain
        "return name + ', ' + RELAYED_WORDS + (identity ? IDENTITY_WORDS + identity : '');"
    }

    // A new agent's pane carries the id its agent's name gives, which a link names it by, as the page renders an
    // agent's (ScreensHtml), and only in the form Screen.idOf gives one, since the hash is built from it.
    "a new agent's pane should carry its alias, only in an id's characters, its identity, and its namesake" {
      body("addScreen").apply {
        this shouldContain "alias: aliasOf(entry),"
        this shouldContain "identity: identity,"
        this shouldContain "namesake: namesakeOf(entry),"
      }
      body("newPane") shouldContain "if (screen.identity) pane.setAttribute('data-identity', screen.identity);"
      body("newPane") shouldContain "if (screen.namesake) pane.setAttribute('data-namesake', screen.namesake);"
      body("aliasOf") shouldContain
        "return typeof entry.alias === 'string' && ALIAS.test(entry.alias) ? entry.alias : '';"
      body("newPane") shouldContain "if (screen.alias) pane.setAttribute('data-alias', screen.alias);"
      // The script's form takes every alias Screen.aliasOf gives, and nothing a hash could read otherwise: no character
      // a link gives a meaning, nor an agent's screen's id.
      val form = Regex(Regex("""var ALIAS = /(.+)/;""").find(js)?.groupValues?.get(1).orEmpty())
      ["agent-east", "Coffee Shop 1.0", "oven-7f3a", "x"].map { Screen.aliasOf(it) }.filterNot {
        form.matches(it)
      } shouldBe []
      ["", "agent.L1", "a/b", "a+b", "a#b", "A", "a b"].filter { form.matches(it) } shouldBe []
    }

    // An agent's option goes in its picker's group of agents, after the listed screens' options, the group made only
    // where the picker has none, as one the page rendered for an agent's pane, so no picker gets a second.
    "an agent's option should go in its picker's group, made once" {
      body("addOption").apply {
        this shouldContain "id.indexOf(AGENT_ID_PREFIX) !== 0"
        this shouldContain "picker.querySelector('optgroup')"
        this shouldContain "setAttribute('label', RELAYED_GROUP)"
        this shouldContain "newOption(id, name)"
        shouldPrecede("querySelector('optgroup')", "element('optgroup')")
      }
    }

    // As the page renders an agent's screen (ScreensHtml): a pane with data-agent, no probe, and no down notice; a
    // picker and Open in a tab; a frame with no src; and a tab and an entry checking until they're marked.
    "a new agent's screen should match the page's own" {
      body("newPane").apply {
        this shouldContain "element('section', 'pane')"
        this shouldContain "pane.setAttribute('data-agent', '');"
        this shouldContain "frame.setAttribute('data-url', url);"
        this shouldContain "frame.setAttribute('data-start', url);"
        this shouldNotContain "data-probe"
        this shouldNotContain "'down'"
        this shouldNotContain ".src"
      }
      page shouldContain
        """<section class="pane" data-screen="agent.LaunchA" data-agent="" data-alias="alpha" """ +
        """data-namesake="[&quot;alpha&quot;,&quot;&quot;]">"""
      [
        "Screen in this pane",
        "Open in a tab ↗",
        "sr-only state",
        "checking",
        "pane-bar",
        "_blank",
        "noopener",
        "Through the proxy",
        "aria-hidden",
      ]
        .filterNot { it in js && it in page } shouldBe []
      body("addScreen") shouldContain "var tab = newLink(id, name, 'screen');"
      body("addScreen") shouldContain "var item = newLink(id, name, 'entry');"
    }

    // After every screen the page has, so no frame moves: its pane last in the stage, its tab before More, and its
    // entry last in the menu, the other pickers listing it once they're next filled; then it's watched as every pane
    // is.
    "a new agent's screen should go after every other, never moving a frame" {
      body("addScreen").apply {
        this shouldContain "var pane = newPane({"
        this shouldContain "stage.appendChild(pane);"
        this shouldContain "nav.insertBefore(tab, more);"
        this shouldContain "menu.querySelector('.entries').appendChild(element('li')).appendChild(item);"
        this shouldNotContain "addOption("
        this shouldContain "pane.querySelector('select').value = id;"
        this shouldContain "ids.push(id);"
        this shouldContain "panes[id] = pane;"
        this shouldContain "tabs[id] = tab;"
        this shouldContain "menuItems[id] = item;"
        this shouldContain "watch(id);"
      }
      js shouldNotContain "insertBefore(pane"
    }
  }
}

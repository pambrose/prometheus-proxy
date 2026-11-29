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

package io.prometheus.proxy.dashboard

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.prometheus.common.dashboard.DashboardAssets
import io.prometheus.common.dashboard.DashboardServer
import io.prometheus.common.dashboard.functionBody
import io.prometheus.common.dashboard.scriptText
import io.prometheus.proxy.dashboard.ScreensHtml.renderScreens
import io.prometheus.proxy.relay.AgentRelayRegistry
import kotlinx.html.html
import kotlinx.html.stream.createHTML

/**
 * The agents' part of the screens page's script, `screens.js` ([DashboardAssets]), checked as `ScreensScriptTest`
 * checks the rest: that it runs inside the page's script, after the probes, that it asks for the agent list the page
 * names, with the session and the page's header, and reloads on a 401, that it applies only an agent's entry, adding
 * each new one once, and that it builds a new agent's screen from text, as the page renders one, after every other
 * screen. The list's route is `ProxyScreensTest`'s, and its JSON `ScreensHtmlTest`'s.
 */
class AgentScreensScriptTest : StringSpec() {
  private val js = scriptText("screens.js")

  private fun body(name: String) = js.functionBody(name)

  private val tab = AgentRelayRegistry.Tab(launch = "LaunchA", title = "alpha", relayUp = true, name = "alpha")

  // A screens page with agent screens on, and [tab]'s agent connected.
  private val page =
    createHTML().html {
      renderScreens(ScreensHtml.Page("proxy", "/dashboard", emptyList(), false, [tab], agentScreens = true))
    }

  init {
    // Inside the page's script, whose state it reads, after the probes that ask for the list.
    "the agents' part should run inside the page's script, after the probes" {
      js.indexOf("function refreshAgents(") shouldBeGreaterThan js.indexOf("function probeAll(")
      js.indexOf("function addScreen(") shouldBeLessThan js.lastIndexOf("})();")
      js shouldContain "\n  function refreshAgents() {"
    }

    // The page names the list's route on its stage only with agent screens on, so without them the script asks for
    // nothing.
    "the agent list should be asked for where the page's stage says, and only there" {
      js shouldContain "var agentList = stage.getAttribute('data-agent-list');"
      page shouldContain """data-agent-list="${ScreensHtml.agentListPath("/dashboard")}""""
      body("refreshAgents").apply {
        this shouldContain "if (!agentList || refreshing) return;"
        this shouldContain "fetch(agentList, {"
      }
    }

    // With the session cookie, behind the login, and the header the page's script sends with each request; never from
    // the browser's cache; and given up before the next round, as a probe is.
    "the agent list should be asked for with the session and the page's header, uncached and bounded" {
      body("refreshAgents").apply {
        this shouldContain "credentials: 'same-origin'"
        this shouldContain "cache: 'no-store'"
        this shouldContain "headers: { '${DashboardServer.HX_REQUEST_HEADER}': 'true' }"
        this shouldContain "signal: probeSignal()"
        this shouldNotContain "credentials: 'omit'"
      }
    }

    // A 401 means the login ended: the reload leads to the login page. Any other refusal, or an answer that isn't a
    // list, changes nothing.
    "a 401 from the agent list should reload the page, and any other refusal change nothing" {
      body("refreshAgents").apply {
        this shouldContain "if (response.status === 401) location.reload();"
        this shouldContain "return response.ok ? response.json() : null;"
        this shouldContain "if (Array.isArray(list)) applyAgents(list);"
        // Freed before the list is applied, or on a failure, so an entry that throws can't stop the polling.
        indexOf("refreshing = false;") shouldBeLessThan indexOf("applyAgents(list);")
        this shouldContain "}, function () { refreshing = false; });"
      }
    }

    // Only an entry whose id is a string with the agents' prefix, which the list gives every agent and no written
    // screen's id can have, so no entry can stand for the proxy's tab, the grid, or a written screen.
    "only an entry with an agent's id should be applied" {
      body("applyAgents") shouldContain "var entries = list.filter(isAgentEntry);"
      body("isAgentEntry") shouldContain
        "return !!entry && typeof entry.id === 'string' && entry.id.indexOf(AGENT_ID_PREFIX) === 0;"
      ScreensHtml.agentList([tab], "/dashboard") shouldContain """"id":"${Screen.AGENT_ID_PREFIX}LaunchA""""
      listOf(Screen.PROXY_ID, Screen.ALL_ID, Screen.idOf("Grafana")).filter {
        it.startsWith(Screen.AGENT_ID_PREFIX)
      } shouldBe emptyList()
    }

    // The list's agents are added once each, a listed one's dot set by whether its relay is up, and an agent no longer
    // listed marked down, its screen kept, never removed. The tabs are measured again only when the set changed.
    "the agent list should add each new agent once, set each agent's dot, and measure the tabs only when one is added" {
      body("applyAgents").apply {
        this shouldContain "if (panes[entry.id]) named[entry.id] = true;"
        this shouldContain "var count = ids.length;"
        this shouldContain "if (gone) relaunch(gone, entry); else addScreen(entry);"
        this shouldContain "named[entry.id] = true;"
        this shouldContain "mark(entry.id, entry.up === true);"
        this shouldContain "if (isAgent(id) && !named[id]) mark(id, false);"
        // addScreen adds each new agent's id to ids, so a longer list means a screen was added.
        this shouldContain "if (ids.length > count || relaunched) screensAdded();"
      }
      body("addScreen") shouldContain "ids.push(id);"
      body("screensAdded").apply {
        this shouldContain "filterMenu();"
        indexOf("measureTabs();") shouldBeLessThan indexOf("render();")
      }
      listOf("refreshAgents", "applyAgents", "addScreen", "relaunch", "rekey").forEach { name ->
        body(name) shouldNotContain "measureTabs"
      }
      listOf("remove()", "removeChild", "replaceChild").filter { it in js } shouldBe emptyList()
    }

    // A restarted agent is a new launch, with a screen id of its own, so it would get a second tab beside its old one,
    // marked down. Instead a new launch takes over the screen of its alias whose launch the list no longer names, the
    // last such, where it is, so no frame moves: the screen is moved to the launch's id everywhere the page keeps it,
    // takes the launch's name, as text, and its frame the launch's pages, reloaded if it had loaded, with the path a
    // link last gave it. A namesake the list names, connected beside it, keeps its screen, and the launch gets its own.
    "a new launch of an agent should take over its gone namesake's screen, and never a connected namesake's" {
      body("goneNamesake").apply {
        this shouldContain "return !named[id] && isAgent(id) && panes[id].getAttribute('data-alias') === alias;"
        this shouldContain "return alias && gone.length ? gone[gone.length - 1] : null;"
      }
      body("applyAgents").apply {
        this shouldContain "var gone = goneNamesake(aliasOf(entry), named);"
        // The screens the list names are known before any entry is applied, so a launch that left in this same round
        // can be taken over, and one still listed can't.
        indexOf("named[entry.id] = true;") shouldBeLessThan indexOf("var count = ids.length;")
      }
      body("rekey").apply {
        this shouldContain "ids[ids.indexOf(from)] = to;"
        this shouldContain "[panes, tabs, menuItems, tabWidth, loaded, near].forEach(function (map) {"
        this shouldContain "el.setAttribute('data-screen', to);"
        this shouldContain "link.setAttribute('href', '#' + to);"
        this shouldContain "if (option.value === from) option.value = to;"
        this shouldContain "if (first === from) first = to;"
        this shouldContain "if (second === from) second = to;"
      }
      body("relaunch").apply {
        this shouldContain "rekey(from, id);"
        this shouldContain "el.querySelector('.name').textContent = name;"
        this shouldContain "option.textContent = name;"
        this shouldContain "frame.setAttribute('data-url', url);"
        this shouldContain "frame.setAttribute('data-start', url);"
        this shouldContain "if (frame.getAttribute('src')) load(id, loaded[id] === undefined ? null : loaded[id]);"
        this shouldNotContain "innerHTML"
        this shouldNotContain "insertBefore"
      }
      // A frame's load tells its pane's page by the pane's id as it loads, which a takeover changes.
      body("watch") shouldContain
        "frame.addEventListener('load', function () { tellShown(frame.closest('.pane').getAttribute('data-screen')); });"
    }

    // Its name is the agent's, so it goes in as text, never as markup: every element is created and given its text with
    // textContent, its attributes with setAttribute.
    "a new agent's screen should be built from text, never markup" {
      body("element").apply {
        this shouldContain "var el = document.createElement(tag);"
        this shouldContain "el.textContent = text;"
      }
      listOf("innerHTML", "outerHTML", "insertAdjacentHTML", "document.write", "DOMParser", "createContextualFragment")
        .filter { it in js } shouldBe emptyList()
      body("newLink").apply {
        this shouldContain "link.appendChild(relayGlyph());"
        this shouldContain "link.appendChild(element('span', 'name', name));"
        this shouldContain "link.appendChild(element('span', 'sr-only', RELAYED_WORDS));"
        // The glyph, the name, the words after it, outside the name the search matches, then the state.
        indexOf("relayGlyph()") shouldBeLessThan indexOf("'name'")
        indexOf("'name'") shouldBeLessThan indexOf("RELAYED_WORDS")
        indexOf("RELAYED_WORDS") shouldBeLessThan indexOf("'sr-only state'")
      }
      body("relayGlyph").apply {
        this shouldContain "element('span', 'via')"
        this shouldContain "setAttribute('aria-hidden', 'true')"
      }
      body("newPane").apply {
        this shouldContain "bar.appendChild(relayGlyph());"
        this shouldContain "bar.appendChild(element('span', 'name', name));"
        this shouldContain "frame.setAttribute('title', name + ', ' + RELAYED_WORDS);"
        this shouldContain "addOption(picker, other, nameOf(other))"
        this shouldNotContain "picker.appendChild(newOption("
      }
      body("addScreen") shouldContain "tab.setAttribute('title', name + ', ' + RELAYED_WORDS);"
    }

    // A new agent's pane carries the id its agent's name gives, which a link names it by, as the page renders an
    // agent's (ScreensHtml), and only in the form Screen.idOf gives one, since the hash is built from it.
    "a new agent's pane should carry its alias, only in an id's characters" {
      body("addScreen") shouldContain "var pane = newPane(id, name, String(entry.url), aliasOf(entry));"
      body("aliasOf") shouldContain
        "return typeof entry.alias === 'string' && ALIAS.test(entry.alias) ? entry.alias : '';"
      body("newPane") shouldContain "if (alias) pane.setAttribute('data-alias', alias);"
      // The script's form takes every alias Screen.aliasOf gives, and nothing a hash could read otherwise: no character
      // a link gives a meaning, nor an agent's screen's id.
      val form = Regex(Regex("""var ALIAS = /(.+)/;""").find(js)?.groupValues?.get(1).orEmpty())
      listOf("agent-east", "Coffee Shop 1.0", "oven-7f3a", "x").map { Screen.aliasOf(it) }.filterNot {
        form.matches(it)
      } shouldBe emptyList()
      listOf("", "agent.L1", "a/b", "a+b", "a#b", "A", "a b").filter { form.matches(it) } shouldBe emptyList()
    }

    // An agent's option goes in its picker's group of agents, after the listed screens' options, the group made only
    // where the picker has none, as one the page rendered with its agents, so no picker gets a second.
    "an agent's option should go in its picker's group, made once" {
      body("addOption").apply {
        this shouldContain "id.indexOf(AGENT_ID_PREFIX) !== 0"
        this shouldContain "picker.querySelector('optgroup')"
        this shouldContain "element('optgroup')"
        this shouldContain "setAttribute('label', RELAYED_GROUP)"
        this shouldContain "newOption(id, name)"
        indexOf("querySelector('optgroup')") shouldBeLessThan indexOf("element('optgroup')")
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
      page shouldContain """<section class="pane" data-screen="agent.LaunchA" data-agent="" data-alias="alpha">"""
      listOf(
        "Screen in this pane",
        "Open in a tab ↗",
        "sr-only state",
        "checking",
        "pane-bar",
        "_blank",
        "noopener",
        "Through the proxy",
        "aria-hidden",
      )
        .filterNot { it in js && it in page } shouldBe emptyList()
      body("addScreen") shouldContain "var tab = newLink(id, name, 'screen');"
      body("addScreen") shouldContain "var item = newLink(id, name, 'entry');"
    }

    // After every screen the page has, so no frame moves: its pane last in the stage, its tab before More, its entry
    // last in the menu, an option last in every picker; then it's watched as every pane is.
    "a new agent's screen should go after every other, never moving a frame" {
      body("addScreen").apply {
        this shouldContain "var pane = newPane(id, name, String(entry.url), aliasOf(entry));"
        this shouldContain "stage.appendChild(pane);"
        this shouldContain "nav.insertBefore(tab, more);"
        this shouldContain "menu.querySelector('.entries').appendChild(element('li')).appendChild(item);"
        this shouldContain "addOption(picker, id, name);"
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

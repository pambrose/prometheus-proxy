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
  private val js = DashboardAssets.text("screens.js")

  // The body of the script's function [name], up to the next function at its top level, inside the file's IIFE, two
  // spaces in.
  private fun body(name: String) = js.substringAfter("function $name(").substringBefore("\n  function ")

  private val tab = AgentRelayRegistry.Tab(launch = "LaunchA", title = "alpha", relayUp = true)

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
      body("applyAgent").apply {
        this shouldContain "var id = entry && typeof entry.id === 'string' ? entry.id : '';"
        this shouldContain "if (!id || id.indexOf('${Screen.AGENT_ID_PREFIX}') !== 0) return '';"
      }
      ScreensHtml.agentList([tab], "/dashboard") shouldContain """"id":"${Screen.AGENT_ID_PREFIX}LaunchA""""
      listOf(Screen.PROXY_ID, Screen.ALL_ID, Screen.idOf("Grafana")).filter {
        it.startsWith(Screen.AGENT_ID_PREFIX)
      } shouldBe emptyList()
    }

    // The list's agents are added once each, a listed one's dot set by whether its relay is up, and an agent no longer
    // listed marked down, its screen kept, never removed. The tabs are measured again only when the set changed.
    "the agent list should add each new agent once, set each agent's dot, and measure the tabs only when one is added" {
      body("applyAgent").apply {
        this shouldContain "if (!panes[id]) addScreen(entry);"
        this shouldContain "mark(id, entry.up === true);"
        this shouldContain "return id;"
      }
      body("applyAgents").apply {
        this shouldContain "var count = ids.length;"
        this shouldContain "if (id) listed[id] = true;"
        this shouldContain "if (isAgent(id) && !listed[id]) mark(id, false);"
        // addScreen adds each new agent's id to ids, so a longer list means a screen was added.
        this shouldContain "if (ids.length > count) screensAdded();"
      }
      body("addScreen") shouldContain "ids.push(id);"
      body("screensAdded").apply {
        this shouldContain "filterMenu();"
        indexOf("measureTabs();") shouldBeLessThan indexOf("render();")
      }
      listOf("refreshAgents", "applyAgents", "applyAgent", "addScreen").forEach { name ->
        body(name) shouldNotContain "measureTabs"
      }
      listOf("remove()", "removeChild", "replaceChild").filter { it in js } shouldBe emptyList()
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
      body("newLink") shouldContain "link.appendChild(element('span', 'name', name));"
      body("newPane").apply {
        this shouldContain "bar.appendChild(element('span', 'name', name));"
        this shouldContain "frame.setAttribute('title', name);"
      }
      body("addScreen") shouldContain "tab.setAttribute('title', name);"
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
      page shouldContain """<section class="pane" data-screen="agent.LaunchA" data-agent="">"""
      listOf("Screen in this pane", "Open in a tab ↗", "sr-only state", "checking", "pane-bar", "_blank", "noopener")
        .filterNot { it in js && it in page } shouldBe emptyList()
      body("addScreen") shouldContain "var tab = newLink(id, name, 'screen');"
      body("addScreen") shouldContain "var item = newLink(id, name, 'entry');"
    }

    // After every screen the page has, so no frame moves: its pane last in the stage, its tab before More, its entry
    // last in the menu, an option last in every picker; then it's watched as every pane is.
    "a new agent's screen should go after every other, never moving a frame" {
      body("addScreen").apply {
        this shouldContain "var pane = newPane(id, name, String(entry.url));"
        this shouldContain "stage.appendChild(pane);"
        this shouldContain "nav.insertBefore(tab, more);"
        this shouldContain "menu.querySelector('.entries').appendChild(element('li')).appendChild(item);"
        this shouldContain "picker.appendChild(newOption(id, name));"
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

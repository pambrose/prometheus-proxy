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

package io.prometheus.proxy.dashboard

import io.prometheus.common.dashboard.DashboardServer.Companion.HX_REQUEST_HEADER
import io.prometheus.proxy.dashboard.Screen.Companion.AGENT_ID_PREFIX

/**
 * The agents' part of the screens page's script ([ScreensScript]), with `proxy.dashboard.agentScreens` on, inlined
 * into it, whose state and functions it reads: the agent list ([ScreensHtml.agentList]), asked for with the probes, a
 * screen added at the end for each agent that connects (`addScreen`), which moves no frame, and each agent's dot set
 * from the list. An agent's screen is never removed: one the list no longer names is marked down.
 */
internal object AgentScreensScript {
  /** The script's functions, which run inside [ScreensScript]'s. */
  val JS =
    """
    // The agents connected to the proxy, with agent screens on, the page's agent list route, asked for with the probes.
    // With the session cookie, behind the login, which doesn't count the request as the reader's (the site's quiet
    // paths), and with the header the page's script sends with each request. A 401 means the login ended: the reload
    // leads to the login page. One at a time, given up before the next round, and freed before the list is applied,
    // as a probe is.
    var agentList = stage.getAttribute('data-agent-list');
    var refreshing = false;
    function refreshAgents() {
      if (!agentList || refreshing) return;
      refreshing = true;
      var signal = window.AbortSignal && AbortSignal.timeout ? AbortSignal.timeout(PROBE_TIMEOUT_MILLIS) : undefined;
      fetch(agentList, {
        cache: 'no-store', credentials: 'same-origin', headers: { '$HX_REQUEST_HEADER': 'true' }, signal: signal
      })
        .then(function (response) {
          if (response.status === 401) location.reload();
          return response.ok ? response.json() : null;
        })
        .then(function (list) {
          refreshing = false;
          if (Array.isArray(list)) applyAgents(list);
        }, function () { refreshing = false; });
    }
    // The agent list: a screen for each agent not on the page yet, at the end (addScreen), the tabs measured again only
    // then; each listed agent's dot by whether it's connected with its relay up; and each agent's screen the list no
    // longer names marked down, never removed, so its page keeps its last state until the page reloads. An entry
    // whose id isn't an agent's is passed over, so none can stand for another screen.
    function applyAgents(list) {
      var listed = Object.create(null);
      var added = false;
      list.forEach(function (entry) {
        var id = entry && typeof entry.id === 'string' ? entry.id : '';
        if (!id || id.indexOf('$AGENT_ID_PREFIX') !== 0) return;
        listed[id] = true;
        if (!panes[id]) {
          addScreen(entry);
          added = true;
        }
        mark(id, entry.up === true);
      });
      ids.forEach(function (id) {
        if (isAgent(id) && !listed[id]) mark(id, false);
      });
      if (!added) return;
      filterMenu();
      measureTabs();
      // A link that named an agent added just now: followed as if the hash had named it from the start.
      var want = wanted && panes[wanted.id] ? wanted : null;
      if (want) {
        wanted = null;
        follow({ layout: 'one', panes: [want] });
      } else {
        render();
      }
    }
    // A new element, of tag, with cls its class and text its text, each if given.
    function element(tag, cls, text) {
      var el = document.createElement(tag);
      if (cls) el.className = cls;
      if (text) el.textContent = text;
      return el;
    }
    function newOption(id, name) {
      var option = element('option', '', name);
      option.value = id;
      return option;
    }
    // A screen's name, as its tab gives it.
    function nameOf(id) {
      return tabs[id].querySelector('.name').textContent;
    }
    // A new screen's tab or menu entry, as the page renders them (ScreensHtml): a link to its id, its name, and its
    // state in words, checking until it's marked.
    function newLink(id, name, cls) {
      var link = element('a', cls);
      link.setAttribute('href', '#' + id);
      link.setAttribute('data-screen', id);
      link.appendChild(element('span', 'name', name));
      link.appendChild(document.createTextNode(' '));
      link.appendChild(element('span', 'sr-only state', 'checking'));
      return link;
    }
    // A new agent's pane, as the page renders one (ScreensHtml): its bar, with its name, a picker of every screen, and
    // Open in a tab, and its view, holding its frame with no src, which the load rule gives it the first time it shows.
    function newPane(id, name, url) {
      var pane = element('section', 'pane');
      pane.setAttribute('data-screen', id);
      pane.setAttribute('data-agent', '');
      var bar = pane.appendChild(element('div', 'pane-bar'));
      bar.appendChild(element('span', 'name', name));
      var picker = bar.appendChild(element('select'));
      picker.setAttribute('aria-label', 'Screen in this pane');
      ids.forEach(function (other) { picker.appendChild(newOption(other, nameOf(other))); });
      var open = bar.appendChild(element('a', 'open', 'Open in a tab ↗'));
      open.setAttribute('href', url);
      open.setAttribute('target', '_blank');
      open.setAttribute('rel', 'noopener');
      var frame = pane.appendChild(element('div', 'view')).appendChild(element('iframe', 'frame'));
      frame.setAttribute('title', name);
      frame.setAttribute('data-url', url);
      frame.setAttribute('data-start', url);
      return pane;
    }
    // Adds an agent's screen from the agent list after every screen the page has, so no frame moves: its pane last in
    // the stage, its tab last before the More button, its entry last in the menu, and an option for it last in every
    // pane's picker. Built from text, never markup, since its name is the agent's. The caller measures the tabs and
    // renders once for all it adds (applyAgents).
    function addScreen(entry) {
      var id = entry.id;
      var name = String(entry.name);
      var pane = newPane(id, name, String(entry.url));
      var tab = newLink(id, name, 'screen');
      var item = newLink(id, name, 'entry');
      tab.setAttribute('title', name);
      stage.appendChild(pane);
      nav.insertBefore(tab, more);
      menu.querySelector('.entries').appendChild(element('li')).appendChild(item);
      Array.prototype.forEach.call(stage.querySelectorAll('.pane-bar select'), function (picker) {
        picker.appendChild(newOption(id, name));
      });
      pane.querySelector('select').value = id;
      ids.push(id);
      panes[id] = pane;
      tabs[id] = tab;
      menuItems[id] = item;
      watch(id);
    }
    """.trimIndent()

  /** [JS] with every line but the first indented by [indent], to sit at that depth in [ScreensScript]'s. */
  fun indented(indent: String): String = JS.prependIndent(indent).trimStart()
}

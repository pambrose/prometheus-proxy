@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.dashboard

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.prometheus.common.dashboard.DashboardAssets
import io.prometheus.common.dashboard.DashboardPage
import io.prometheus.common.dashboard.DashboardScript
import io.prometheus.common.dashboard.functionBody
import io.prometheus.common.dashboard.scriptText
import io.prometheus.common.dashboard.shouldPrecede

/**
 * The screens page's script, `screens.js` ([DashboardAssets], [ScreensScript]), checked as `DashboardScriptTest` checks
 * the dashboards': the links into the page, the rule that a link with a path loads it and a bare id never reloads, the
 * handoff of a link to a page already open, the dots, the one value the page hands it, and the theme button, which it
 * leaves to `bar.js`. Where a link's path loads a frame is `src/test/js/screens.test.js`'s, which runs the script
 * (`make js-tests`).
 */
class ScreensScriptTest : StringSpec() {
  private val js = scriptText("screens.js")

  private fun body(name: String) = js.functionBody(name)

  // The number the script gives its variable [name], as the file writes it.
  private fun literal(name: String) = Regex("""var $name = (\d+);""").find(js).shouldNotBeNull().groupValues[1].toInt()

  init {
    // ==================== Links ====================

    // #all, #<id>, #<id>/<path>, and #<a>[/<path>]+<b>[/<path>]: the spec's Links section.
    "a link should parse as the grid, a screen, a screen's path, or two screens side by side" {
      body("parseLink").apply {
        this shouldContain "if (text === '${Screen.ALL_ID}') return { layout: 'all', panes: [] };"
        this shouldContain "var parts = splitPanes(text).map(function (part) {"
        this shouldContain "var slash = part.indexOf('/');"
        this shouldContain "path: slash < 0 ? null : part.slice(slash + 1)"
        this shouldContain "layout: parts.length > 1 ? 'split' : 'one'"
      }
    }

    // A query can write a space as +, as a plain form does, so #proxy/activity?q=agent+rogue is one pane: a + splits
    // the link only where a screen's id follows it, alone or before its path. The dashboards' own search writes a
    // space as %20 (DashboardScriptTest), so a search for "refused agent" can't be taken for a second pane.
    "a + in a pane's query should stay in its path, and only a + before a screen's id split the link" {
      body("splitPanes").apply {
        this shouldContain "var at = text.indexOf('+');"
        this shouldContain "if (screenOf(rest.split('/')[0])) return [text.slice(0, at), rest];"
        this shouldContain "at = text.indexOf('+', at + 1);"
        this shouldContain "return [text];"
      }
    }

    // #nope or #nope+grafana: the page still opens, on the proxy's tab, with no script error (Review Focus 5).
    "a link to a screen the page doesn't have should fall back to the proxy's tab" {
      body("paneOf") shouldContain "var id = screenOf(pane.id);"
      body("paneOf") shouldContain "if (!id) return { id: PROXY_ID, path: null, missing: true };"
      body("paneOf") shouldContain "return { id: id, path: pane.path };"
    }

    // An agent's screen's id holds its launch ID, new each time the agent starts, so a link names it by its agent's
    // name, the id the name gives (its data-alias, ScreensHtmlTest), as a listed screen's link names it: an id no
    // screen has opens the agent's screen of that alias that isn't marked down, else the last, and never one for an
    // empty alias. An agent names itself, so two connected namesakes open neither, and the link the proxy's tab,
    // rather than letting one stand in for the other.
    "a link should name an agent's screen by its agent's name, the one connected now, and no namesake" {
      body("screenOf") shouldContain "return panes[id] ? id : agentNamed(id);"
      body("agentNamed").apply {
        this shouldContain "return panes[id].getAttribute('data-alias') === alias;"
        // While the agent list isn't answered, every agent is down, and the name goes by what the list last said.
        this shouldContain "return !isDown(id) || panes[id].getAttribute('data-missed') === 'up';"
        this shouldContain "if (live.length > 1) return null;"
        this shouldContain "return live.length ? live[0] : named[named.length - 1] || null;"
      }
    }

    // The hash names an agent's screen as a link would, by its agent's name, while that name opens it, so a link taken
    // from the address bar opens the agent after it restarts; a namesake no longer connected keeps its own id.
    "the hash should name an agent's screen by its agent's name while the name opens it" {
      body("linkOf") shouldContain "var name = linkName(id);"
      body("linkName").apply {
        this shouldContain "var alias = panes[id].getAttribute('data-alias');"
        this shouldContain "return alias && screenOf(alias) === id ? alias : id;"
      }
    }

    // The hash never reaches the server, so the script reads it, and keeps it in step with what the page shows, as a
    // replacement, so a tab or layout change adds no history entry.
    "the page should read its link from the hash, and keep the hash in step without adding history" {
      js shouldContain "location.hash.slice(1)"
      js shouldContain "history.replaceState(null, '', '#' + hash);"
      js shouldContain "window.addEventListener('hashchange'"
    }

    // ==================== The load rule ====================

    // A link with a path loads it, reloading a screen already loaded; a bare id brings a screen up and keeps the
    // reader's place in it, loading its start only the first time (the spec's Anti-Goals).
    "a link with a path should load it, and a bare id never reload a loaded screen" {
      body("follow").apply {
        this shouldContain "if (pane.path !== null) load(pane.id, pane.path);"
      }
      body("show").apply {
        this shouldContain "if (!frame.getAttribute('src')) load(id, null);"
      }
      body("load") shouldContain "setSrc(frame, path === null ? startUrl(frame) : pathUrl(frame, path));"
    }

    // Moving an iframe in the page reloads it, so layouts only set classes and sizes, and every src is set in one
    // place. Only an agent's new screen is put in the page, by addScreen, from the elements it has just built, never
    // one already there; only a departed agent's screen is taken out, by removeScreen, its own elements alone, which
    // moves no other; and nothing is reordered or replaced.
    "no frame should be moved in the page, and every src set by the load rule" {
      Regex("""\.src\s*=""").findAll(js).count() shouldBe 1
      body("setSrc") shouldContain "frame.src = url;"
      js shouldContain "\n  function removeScreen(id) {"
      val outsideRemoving = js.replace(body("removeScreen"), "")
      [".append(", ".prepend(", "replaceChild", ".before(", ".after(", "removeChild", ".remove()"]
        .filter { it in outsideRemoving } shouldBe []
      val outsideAdding = ["addScreen", "newPane", "newLink", "addOption"].fold(js) { rest, name ->
        rest.replace(body(name), "")
      }
      ["appendChild", "insertBefore"].filter { it in outsideAdding } shouldBe []
    }

    // At 720px and under, Split stacks its panes, where auto-placement put them in the page's order, the proxy's first,
    // whatever the link or a swap said: #grafana+proxy showed the proxy on top, and swapping the panes moved only the
    // tabs' marks. Each shown pane carries its slot, which places it in its column side by side and in its row
    // stacked, so the panes follow first and second while the page's order, and each frame's place in it, stay.
    "Split should place each pane in its slot, side by side or stacked, whatever the page's order" {
      body("renderPane").apply {
        this shouldContain "if (layout === 'all' || at < 0) panes[id].style.removeProperty('--slot');"
        this shouldContain "else panes[id].style.setProperty('--slot', String(at + 1));"
      }
      js shouldNotContain "gridColumn"
      ScreensCss.CSS.apply {
        this shouldContain ".stage.one .pane.shown, .stage.split .pane.shown { grid-row:1; grid-column:var(--slot); }"
        substringAfter("@media (max-width:720px) {").substringBefore("\n}") shouldContain
          ".stage.split .pane.shown { grid-column:1; grid-row:var(--slot); }"
        this shouldNotContain "grid-column:auto"
      }
    }

    // Where a link's path loads a screen's frame (pathUrl), its start, and a path at a root mount, which can't name
    // another site, are screens.test.js's, which runs the script (make js-tests).

    // ==================== The handoff ====================

    // A link opened while the page is open hands itself to that page and closes the new tab, or says it couldn't.
    "a page opened with a link should hand it to a copy already open, and close itself" {
      js shouldContain "new BroadcastChannel('prometheus-proxy-screens')"
      literal("HANDOFF_WAIT_MILLIS") shouldBeGreaterThan 0
      js shouldContain "setTimeout(function () { if (!handedOver) becomeThePage(); }, HANDOFF_WAIT_MILLIS);"
      js shouldContain "channel.postMessage({ type: 'link', link: link, id: ticket });"
      // Each message by its type: a link the page follows and answers, and the answer to this copy's own link.
      js shouldContain "onChannel.link = takeLink;"
      js shouldContain "onChannel.taken = linkTaken;"
      js shouldContain "var onChannel = Object.create(null);"
      body("takeLink").apply {
        this shouldContain "if (!isThePage) return;"
        this shouldContain "follow(parseLink(String(data.link)));"
        this shouldContain "channel.postMessage({ type: 'taken', id: data.id });"
      }
      // Only the answer to its own ticket, only while it waits to hand its link, and only once.
      body("linkTaken").apply {
        this shouldContain "if (data.id !== ticket) return;"
        this shouldContain "if (isThePage || handedOver) return;"
        this shouldContain "handedOver = true;"
        this shouldContain "window.close();"
      }
      // The notice the page renders hidden, for a browser that won't let the script close its tab.
      js shouldContain "var handoff = document.getElementById('${ScreensHtml.HANDOFF_ID}');"
      js shouldContain "setTimeout(function () { handoff.hidden = false; }, 100);"
      js shouldContain "if (evt.target.closest('#${ScreensHtml.HANDOFF_ID} button')) becomeThePage();"
    }

    "a page opened without a link should be the page at once, with no handoff" {
      js shouldContain "if (link && channel) {"
      js.substringAfter("if (link && channel) {").substringAfter("} else {").trimStart() shouldStartWith
        "becomeThePage();"
      body("becomeThePage") shouldContain "follow(parseLink(link || PROXY_ID));"
    }

    // ==================== The dots ====================

    // A request that succeeds whenever the screen answers, whose status the page can read only from its own origin,
    // where a reverse proxy can answer for a screen that's down (screens.test.js, which runs the script); and none
    // while the page is hidden.
    "each screen should be probed in a way any origin allows, and not while the page is hidden" {
      // Without a tool's cookies, so a page left open doesn't keep a login there from going idle, but with the proxy's,
      // whose dashboard counts no HEAD, for a reverse proxy that has a login.
      // A HEAD, so no screen renders a page for it, one at a time for each screen.
      js shouldContain "fetch(frame.getAttribute('data-probe'), {"
      body("probe") shouldContain "method: 'HEAD', mode: 'no-cors', cache: 'no-store',"
      body("probe") shouldContain "credentials: id === PROXY_ID ? 'same-origin' : 'omit',"
      body("probe") shouldContain "signal: window.dashboardBar.giveUpAfter(PROBE_TIMEOUT_MILLIS)"
      body("probe") shouldContain "if (probing[id] || isAgent(id)) return;"
      // A screen whose host drops the request counts as not answering once the interval is up, not when the browser
      // gives up on the connection.
      // Given up before the next round, so that round finds the screen free to check again; and free before it's
      // marked, so a mark that throws can't leave it checked forever.
      literal("PROBE_TIMEOUT_MILLIS") shouldBeLessThan literal("PROBE_INTERVAL_MILLIS")
      body("probe") shouldContain
        "function (response) { probing[id] = false; probed(id, window.dashboardBar.isUp(response)); }"
      body("probe") shouldContain "function () { probing[id] = false; probed(id, false); }"
      js shouldContain "document.addEventListener('visibilitychange'"
      js shouldContain "if (document.hidden) return;"
      // A tool that comes back reloads its frame, now if it's shown, else when it next is. The proxy's dashboard
      // reconnects itself (screens.test.js, which runs the script).
      body("mark") shouldContain "var cameBack = up && isDown(id);"
      body("mark") shouldContain "coverPane(id, up, cameBack && !isDashboard(id));"
      body("coverPane").apply {
        this shouldContain "if (reloads && frameOf(id).getAttribute('src')) {"
        this shouldContain "pane.setAttribute('data-reload', '');"
        this shouldContain "if (pane.classList.contains('shown')) show(id);"
      }
      // Only on a change, so a probe that finds the screen as it was touches nothing.
      body("mark") shouldContain "if (tab.classList.contains(up ? 'up' : 'down')) return;"
    }

    // A copy that hands its link over isn't the page, and shows no screens, so it checks none.
    "only the page should check its screens, starting once it becomes the page" {
      body("becomeThePage") shouldContain "startProbing();"
      body("startProbing").apply {
        this shouldContain "if (probingStarted) return;"
        this shouldContain "setInterval(probeAll, PROBE_INTERVAL_MILLIS);"
        this shouldContain "document.addEventListener('visibilitychange', probeAll);"
      }
      Regex("""setInterval\(""").findAll(js).count() shouldBe 1
    }

    // A copy whose close the browser refused shows its notice; a tab or layout clicked there changes nothing until
    // Stay here makes it the page, so it loads no screens while it isn't.
    "a copy that isn't the page should show no screens until it becomes the page" {
      body("render") shouldContain "if (!isThePage) return;"
      // Nor change what it would show, or move focus, so Stay here finds it as the link left it.
      ["select", "fillRight", "setLayout"].filterNot { "if (!isThePage) return;" in body(it) } shouldBe
        []
      // Every one of the page's own: the tabs' Left and Right, the More menu's keys, and the panes' pickers. The
      // theme's listeners are bar.js's, and change nothing a copy shows.
      ["addEventListener('keydown', function", "addEventListener('change', function"].forEach { listener ->
        val handlers = js.split(listener).drop(1).map { it.substringBefore("});") }
        handlers.size shouldBeGreaterThan 0
        handlers.filterNot { "if (!isThePage) return;" in it } shouldBe []
      }
    }

    "each dot should say its state in words, for a screen reader" {
      body("markLinks") shouldContain "var text = up ? 'up' : 'not answering';"
    }

    // ==================== Tabs, layouts, and the theme ====================

    "the tabs should step with Left and Right, and shift-click fill the right pane" {
      js shouldContain "evt.key !== 'ArrowLeft' && evt.key !== 'ArrowRight'"
      js shouldContain "if (evt.shiftKey) fillRight(id); else select(id);"
      // A modified click, or another button's, opens the link elsewhere, as a link does.
      body("onScreenClick") shouldContain "if (!link || opensElsewhere(evt)) return;"
      body("opensElsewhere") shouldContain "return evt.metaKey || evt.ctrlKey || evt.altKey || evt.button !== 0;"
      // Not a held key, which would load every screen on the way.
      js shouldContain "evt.altKey || evt.ctrlKey || evt.metaKey || evt.shiftKey || evt.repeat"
    }

    // ==================== The row and the More button ====================

    // A tab that doesn't fit is hidden, never moved: the tabs keep the list's order for a screen reader and Left/Right.
    "the tabs should fit one row, the ones that don't fit hidden, never moved" {
      ScreensCss.CSS shouldContain "body.screens .nav { flex:1 1 0; min-width:0; }"
      ScreensCss.CSS shouldContain ".nav a.screen.out { display:none; }"
      body("fitTabs").apply {
        this shouldContain "var room = nav.clientWidth;"
        this shouldContain "tabs[id].classList.toggle('out', row.indexOf(id) < 0);"
        this shouldContain "updateMore();"
      }
      js shouldNotContain "style.order"
    }

    // A link into the page, a tab's click, or Left/Right can select a screen the menu holds (Review Focus 1).
    "a screen a link or a tab selects, and Split's right one, should be kept in the row" {
      body("fitTabs") shouldContain "var kept = layout === 'split' ? [first, second] : layout === 'one' ? [first] : [];"
      body("render") shouldContain "fitTabs();"
    }

    "each tab should be measured once, in bold, and the More button at its widest label" {
      body("measureTabs").apply {
        this shouldContain "tabs[id].classList.remove('out');"
        this shouldContain "tabs[id].classList.add('on');"
        this shouldContain "labelMore(ids.length, ids.length);"
        // The nav's own gap, added to each tab's width once.
        this shouldContain "var gap = parseFloat(getComputedStyle(nav).columnGap) || 0;"
      }
    }

    // Review Focus 5: the row is fitted with the More button's widest label, so its count can change alone.
    "a screen going down or up should change the More button's count, never the row" {
      body("updateMore").apply {
        this shouldContain "labelMore(out.length, down);"
        this shouldContain "more.hidden = out.length === 0;"
        this shouldNotContain "fitTabs"
      }
      body("mark") shouldContain "updateMore();"
      ["mark", "markLinks", "coverPane"].forEach { name ->
        body(name) shouldNotContain "fitTabs"
        body(name) shouldNotContain "measureTabs"
      }
    }

    // WCAG 2.5.3, Label in Name: the button shows "More 28 · 3 down", so its name holds those words in that order, a
    // comma for the dot, and a reader who speaks what they see names it. It once read "More screens: 28 hidden, 3 not
    // answering", which a speech user saying "More 28" couldn't match; what the numbers count is its tooltip now, which
    // a screen reader reads after the name.
    "the More button's name should hold the words it shows, in order" {
      body("labelMore").apply {
        this shouldContain "moreCount.textContent = String(out);"
        this shouldContain "moreDown.textContent = down ? ' · ' + down + ' down' : '';"
      }
      body("updateMore").apply {
        this shouldContain
          "more.setAttribute('aria-label', 'More ' + out.length + (down ? ', ' + down + ' down' : ''));"
        this shouldContain "var title = out.length === 1 ? '1 more screen' : out.length + ' more screens';"
        this shouldContain "more.title = down ? title + ', ' + down + ' not answering' : title;"
      }
    }

    "the row should refit when the tabs' width changes, not their height" {
      js shouldContain "tabSizer.observe(nav);"
      js shouldContain "if (width === navWidth) return;"
    }

    // ==================== The More menu ====================

    // The menu sits outside the nav (ScreensHtml), so the one handler listens on both.
    "a menu entry should work as a tab does, and close the menu" {
      js shouldContain "evt.target.closest('a.screen, a.entry')"
      js shouldContain "nav.addEventListener('click', onScreenClick);"
      js shouldContain "menu.addEventListener('click', onScreenClick);"
      body("onScreenClick") shouldContain "closeMenu();"
      body("closeMenu") shouldContain "if (menuOpen()) menu.hidePopover();"
      // Where the browser has no popovers, the selector would throw.
      body("menuOpen") shouldContain "return !!menu.hidePopover && menu.matches(':popover-open');"
    }

    "each entry should mark the current screen, the right pane's, and its screen's state" {
      body("renderPane").apply {
        this shouldContain "var isSecond = layout === 'split' && id === second;"
        this shouldContain "markLink(tabs[id], current, isSecond, 'page');"
        this shouldContain "markLink(menuItems[id], current, isSecond, 'true');"
      }
      body("markLink").apply {
        this shouldContain "link.classList.toggle('on', current);"
        this shouldContain "link.classList.toggle('second', isSecond);"
        this shouldContain
          "if (current) link.setAttribute('aria-current', currentValue); else link.removeAttribute('aria-current');"
      }
      body("markLinks").apply {
        this shouldContain "[tabs[id], menuItems[id]].forEach(function (link) {"
        this shouldContain "link.classList.toggle('down', !up);"
        this shouldContain "link.querySelector('.state').textContent = text;"
      }
    }

    "the search should filter the entries by name, case-insensitively, as a substring" {
      body("filterMenu").apply {
        this shouldContain "var query = search.value.trim().toLowerCase();"
        this shouldContain "var miss = entry.querySelector('.name').textContent.toLowerCase().indexOf(query) < 0;"
        this shouldContain "entry.parentNode.hidden = miss;"
      }
      js shouldContain "search.addEventListener('input', onSearch);"
      body("onSearch") shouldContain "filterMenu()"
    }

    // The line takes the list's place, which goes, so a screen reader meets no empty list. It's said through the
    // page's one live region (bar.js's say), outside the menu, as the dashboards' search says its count: once, as the
    // search comes to leave none, and not again for each key typed while none is left, nor when the menu opens or the
    // agent list adds a screen, which filter the menu too but say nothing.
    "a search that leaves no screen should say so in the menu, and once aloud" {
      js shouldContain "var entryList = menu.querySelector('.entries');"
      body("filterMenu").apply {
        this shouldContain "none = none && miss;"
        this shouldContain "var noneBefore = !noMatch.hidden;"
        this shouldContain "noMatch.hidden = !none;"
        this shouldContain "entryList.hidden = none;"
        this shouldContain "return none && !noneBefore;"
        this shouldNotContain "say("
      }
      body("onSearch") shouldContain "if (filterMenu()) window.dashboardBar.say(noMatch.textContent + '.');"
      // The words are the page's (ScreensHtml.NO_MATCH), read from the line, not spelled here too.
      js shouldNotContain ScreensHtml.NO_MATCH
      js shouldNotContain "aria-live"
      body("screensChanged") shouldContain "filterMenu();"
      js.substringAfter("menu.addEventListener('beforetoggle', function (evt) {").substringBefore("});") shouldContain
        "filterMenu();"
    }

    // A search that matches nothing leaves no entry: Enter and Down then do nothing (Review Focus 3).
    "the menu's keys should move through the entries left, and Enter in the search open the first" {
      body("visibleEntries") shouldContain "!entry.parentNode.hidden"
      // Prevented, or Enter's keypress reaches the More button, which the closing menu hands focus to, and reopens it.
      Regex(
        """if \(evt\.key === 'Enter' && evt\.target === search\) \{\s+evt\.preventDefault\(\);\s+""" +
          """if \(list\.length\) list\[0]\.click\(\);""",
      ).containsMatchIn(js) shouldBe true
      js shouldContain "var next = evt.key === 'ArrowDown' ? list[at + 1] : at <= 0 ? search : list[at - 1];"
      js shouldContain "if (next) next.focus();"
    }

    // Placed and cleared before it shows (beforetoggle, which runs as the menu opens, where toggle runs a task later),
    // so it never draws a frame out of place; its search takes focus as it shows (autofocus, ScreensHtml), so no key
    // pressed at once reaches the More button and steps the tabs behind the menu.
    "opening the menu should place it under More and focus a cleared search; closing it should focus More" {
      body("placeMenu").apply {
        this shouldContain "var rect = more.getBoundingClientRect();"
        this shouldContain "menu.style.top ="
        this shouldContain "menu.style.right ="
      }
      js.substringAfter("menu.addEventListener('beforetoggle', function (evt) {").substringBefore("});").apply {
        this shouldContain "if (evt.newState !== 'open') return;"
        this shouldContain "placeMenu();"
        this shouldContain "search.value = '';"
        this shouldContain "filterMenu();"
      }
      js.substringAfter("menu.addEventListener('toggle', function (evt) {").substringBefore("});").apply {
        this shouldContain "if (evt.newState === 'open') search.focus();"
        this shouldContain "more.focus();"
      }
    }

    // At a phone's width More sits nearer the left edge than the menu is wide, so aligning their right edges alone put
    // the menu's left, its search and every name's start, off the screen.
    "the menu should stay inside the window on both sides" {
      body("placeMenu").apply {
        this shouldContain "var menuWidth = Math.min(320, width - 32);"
        this shouldContain "menu.style.width = menuWidth + 'px';"
        this shouldContain "Math.max(8, Math.min(width - rect.right, width - menuWidth - 8))"
      }
    }

    // While the menu is open, a screen going down or up changes More's label, "More 9" to "More 10" or "· 2 down"
    // appearing, which moves its right edge, and the menu, placed only as it opened, was left where the edge had been.
    "an open menu should follow More's right edge as its label changes" {
      body("updateMore").apply {
        this shouldContain "if (menuOpen()) placeMenuSoon();"
        shouldPrecede("labelMore(", "placeMenuSoon();")
        shouldPrecede("more.hidden =", "placeMenuSoon();")
      }
      // Once a frame, so a burst of changes lays the page out once, and only if the menu is still open by then.
      body("placeMenuSoon").apply {
        this shouldContain "if (placing) return;"
        this shouldContain "requestAnimationFrame("
        this shouldContain "if (menuOpen()) placeMenu();"
      }
    }

    // The kept tabs and More can be wider than the row, as two long names in Split at half a laptop's width are; the
    // tabs then shrink, their names cut, rather than spill over the layout buttons or scroll the page sideways.
    "kept tabs wider than the row should shrink rather than spill out of it" {
      ScreensCss.CSS shouldContain ".nav.tight a.screen { min-width:0; }"
      body("fitTabs").apply {
        this shouldContain "tight = used > room;"
        this shouldContain "nav.classList.toggle('tight', tight);"
      }
      body("measureTabs") shouldContain "nav.classList.remove('tight');"
    }

    // Light dismiss sees only the page's own clicks, and a click into a screen goes to its frame's document, which
    // moves focus out of the page's window.
    "a click into a screen should close the menu" {
      js shouldContain "window.addEventListener('blur', closeMenu);"
    }

    "Left and Right should not step the tabs from inside the menu" {
      js shouldContain "if (evt.target.closest('#${ScreensHtml.MENU_ID}')) return;"
    }

    // Review Focus 4: an open menu would otherwise float where the button was.
    "a change in the tabs' width should close an open menu" {
      Regex("""navWidth = width;\s+closeMenu\(\);""").containsMatchIn(js) shouldBe true
    }

    // The width a screen lays out at is the stylesheet's too (ScreensCss), so the page hands it over in the script's
    // tag (ScreensHtml), the one value the script reads from Kotlin.
    "the All layout should scale each frame to its tile, laid out at 1280 by 800" {
      js shouldContain "var cfg = JSON.parse(document.currentScript.dataset.config);"
      Regex("""cfg\.(\w+)""").findAll(js).map { it.groupValues[1] }.toSet() shouldBe ["frameWidth"]
      js shouldContain "new ResizeObserver("
      js shouldContain "var s = String(Math.min(1, entry.contentRect.width / cfg.frameWidth));"
      js shouldContain "if (view.style.getPropertyValue('--s') !== s) view.style.setProperty('--s', s);"
      ScreensCss.CSS shouldContain "width:${ScreensScript.FRAME_WIDTH}px; height:${ScreensScript.FRAME_HEIGHT}px;"
    }

    // The observer sets each tile's scale as it measures the tile, so the tile's height must not come from the scale:
    // a height drawn from it resized what the observer measured, which the browser logs as a ResizeObserver loop. It
    // follows the tile's width instead, but where the browser has no aspect-ratio.
    "an All tile's height should follow its width, not the scale the observer sets" {
      ScreensCss.CSS shouldContain
        "@supports (aspect-ratio: 1) { .stage.all .view { height:auto; " +
        "aspect-ratio:${ScreensScript.FRAME_WIDTH} / ${ScreensScript.FRAME_HEIGHT}; } }"
    }

    // A pane is a scroll container (overflow:hidden), whose automatic minimum height is 0, so the grid's auto rows
    // shrank to share the stage's height, and a tile drew its title bar alone.
    "the All grid should size its rows to their tiles, and scroll" {
      ScreensCss.CSS shouldContain "grid-auto-rows:max-content;"
    }

    // Every screen is a live page, a dashboard with its socket, so All loads the tiles near the view, not 33 at once.
    "the All layout should load a tile's frame only once it comes near the stage's view" {
      body("renderPane") shouldContain "if (at >= 0 && layout !== 'all') show(id);"
      js shouldContain "root: stage, rootMargin: '50% 0px'"
      js shouldContain "if (entry.isIntersecting && isThePage && layout === 'all') show(id);"
      body("watch") shouldContain "loader.observe(panes[id]);"
      js shouldContain "ids.forEach(watch);"
    }

    // ==================== Agents' screens ====================

    // An agent that connects while the page is open gets a screen after every other, so no frame moves. Where each
    // part goes is AgentScreensScriptTest's; nothing in the page puts a pane before another.
    "the script should never put a pane before another" {
      js shouldNotContain "insertBefore(pane"
    }

    // A hash, or a handoff link, that names an agent the page doesn't have yet (one that connected within the last
    // poll) is remembered, and followed once the list adds it, unless the reader went elsewhere meanwhile. The whole
    // link is remembered, and read again as the list adds screens: #proxy+orders didn't split while orders wasn't a
    // screen, so remembering its pane's id, proxy+orders, named no screen ever, and #orders+proxy came back as orders
    // alone. Read again, it splits and opens both, in its Split, once every pane names a screen. The reader moves on
    // with a tab, a layout, or a pane's picker, the right one's too, which calls no select: without it, #nope+grafana,
    // its right pane then set to prometheus, became #nope+grafana again once nope connected.
    "a link to an agent the page lacks should be followed whole once listed, unless the reader moved on" {
      body("parseLink").apply {
        this shouldContain "if (agentList && parts.some(function (pane) { return pane.missing; })) wanted = text;"
        shouldPrecede("wanted = null;", "wanted = text;")
      }
      body("paneOf") shouldNotContain "wanted"
      for (name in ["select", "fillRight", "setLayout"]) body(name) shouldContain "wanted = null;"
      js.substringAfter("stage.addEventListener('change', function (evt) {").substringBefore("\n  });").apply {
        shouldPrecede("if (!panes[picked]) return;", "wanted = null;", "if (own === first) {")
      }
      body("screensChanged").apply {
        this shouldContain "var link = wanted === null ? null : parseLink(wanted);"
        this shouldContain "if (link && wanted === null) follow(link);"
        this shouldContain "else render();"
        shouldPrecede("measureTabs();", "parseLink(wanted)")
      }
      js shouldNotContain "wanted.id"
    }

    // Split with one screen on the page, as a proxy with agent screens on and no screens listed has until an agent
    // connects: #orders+proxy, both of whose panes come to the proxy's screen while orders isn't there, #proxy+proxy,
    // and the Split button left the right pane no screen (otherThan), and render threw on it, leaving the page half
    // drawn, and, from a link, its probes never started, so the agent the link waited for never came. The page shows
    // the one screen alone, and the link's Split once orders connects.
    "Split on a page with one screen should show that screen alone, never a right pane of no screen" {
      val guard = "if (layout === 'split' && !second) layout = 'one';"
      body("follow").apply {
        this shouldContain guard
        shouldPrecede("if (layout === 'split') second = ", guard, "render();")
      }
      body("setLayout").apply {
        this shouldContain guard
        this shouldContain "if (layout === 'split' && lacksSecond()) second = otherThan(first);"
        shouldPrecede("second = otherThan(first);", guard, "render();")
      }
      // A link whose render fails still leaves the page checking its screens and asking for the agent list.
      body("becomeThePage").apply {
        shouldPrecede("startProbing();", "follow(parseLink(link || PROXY_ID));")
      }
    }

    "probes should skip agent panes, which take their state from the agent list" {
      body("isAgent") shouldContain "return panes[id].hasAttribute('data-agent');"
      // The agent list is asked for with the probes, every interval, while the page is visible.
      body("probeAll") shouldContain "refreshAgents();"
    }

    // A frame of this origin, the proxy's dashboard or an agent's on it, closes its socket while its pane is hidden
    // (dashboard.js), and a frame of another origin never receives the message, which the browser logs as an error
    // each time, so it isn't sent one. Which is which comes from the screen's url, never from reading the frame's
    // document, which Safari logs as an error for a frame of another origin. Every frame of this origin is told, its
    // src set or not: a Back the back/forward cache doesn't serve has the browser put back each frame's last page from
    // its history, a hidden pane's too, with no src, and that page kept its socket open when only a frame the page had
    // loaded was told.
    "tellShown should post only to the page's own origin, to every frame of it, whether or not the page set its src" {
      js shouldContain "postMessage({ screensShown:"
      js shouldContain "location.origin"
      body("tellShown").apply {
        this shouldContain "if (!frame.contentWindow || !ofThisOrigin(frame)) return;"
        this shouldNotContain "getAttribute('src')"
        this shouldContain
          "var shown = panes[id].classList.contains('shown') && (layout !== 'all' || near[id] === true);"
        this shouldContain "frame.contentWindow.postMessage({ screensShown: shown }, location.origin);"
      }
      body("ofThisOrigin").apply {
        this shouldContain "var url = frame.getAttribute('data-url');"
        this shouldContain "return new URL(url, location.href).origin === location.origin;"
      }
      js shouldNotContain "contentDocument"
      js shouldNotContain "'*')"
    }

    // The proxy's dashboard in a frame asks the page to follow a Paths row's link into a tool it lists (dashboard.js),
    // which opens the tool's screen beside the dashboard, and each dashboard's page says it leaves for another. Only a
    // frame of this page, of its own origin, can send either, and only the copy of the page that took over a handoff
    // takes them.
    "a link a frame of the page asks for should be followed, from the page's own origin and its own frames only" {
      js.substringAfter("window.addEventListener('message', function (e) {").substringBefore("\n  });").shouldPrecede(
        "if (e.origin !== location.origin || !e.data || !isThePage) return;",
        "var id = senderOf(e.source);",
        "if (!id) return;",
        "if (typeof e.data.${DashboardScript.SCREENS_LINK} === 'string') " +
          "follow(parseLink(e.data.${DashboardScript.SCREENS_LINK}));",
        "else if (e.data.${DashboardScript.SCREENS_LEAVING} === true) frameLoads(id);",
      )
      body("senderOf") shouldContain "return frameOf(id).contentWindow === source;"
    }

    // Whenever a pane's visibility changes: as the layout and the screens shown change, as a tile comes near All's view
    // or leaves it, which never unloads its frame, and as a frame loads, whose page would miss an earlier message.
    "a frame should be told its pane's state as it changes, and as it loads" {
      body("renderPane") shouldContain "tellShown(id);"
      js.substringAfter("var loader = new IntersectionObserver(").substringBefore("}, {").apply {
        this shouldContain "near[id] = entry.isIntersecting;"
        this shouldContain "tellShown(id);"
      }
      // By the pane's id as its frame loads, which a takeover changes
      body("watch").shouldPrecede(
        "frame.addEventListener('load', function () {",
        "var loadedId = frame.closest('.pane').getAttribute('data-screen');",
        "tellShown(loadedId);",
      )
      js shouldNotContain "removeAttribute('src')"
    }

    // Its page keeps showing the agent's last state, with a notice of its own, which the cover would hide; and its page
    // reconnects itself, so it isn't reloaded, but for a frame loaded while the agent list didn't name its agent, when
    // it can hold an error page (screens.test.js, which runs the script).
    "an agent pane should never get the down cover, and reload only when its frame may hold an error page" {
      body("mark").apply {
        shouldPrecede("updateMore();", "if (isAgent(id)) return;", "coverPane(id, up, cameBack ")
      }
      // The cover is coverPane's alone, which mark calls only past an agent's return, and the reload its and proven's,
      // which reads no frame to see what it holds, since Safari logs each refusal as an error.
      body("coverPane") shouldContain "pane.classList.toggle('is-down', !up);"
      Regex("""coverPane\(""").findAll(js).count() shouldBe 2
      Regex("""'is-down'""").findAll(js).count() shouldBe 1
      Regex("""'data-reload', ''""").findAll(js).count() shouldBe 2
      body("proven").apply {
        this shouldContain "pane.hasAttribute('data-missed') && pane.hasAttribute('data-unproven')"
        shouldPrecede("if (!broken) return;", "pane.setAttribute('data-reload', '');", "if (isShown(id)) show(id);")
      }
    }

    // The page loads bar.js first (ScreensHtmlTest), which owns the theme button: its name, its listeners, and the
    // click that cycles the theme.
    "the theme button should be left to bar.js" {
      js shouldNotContain "cycleTheme"
      js shouldNotContain DashboardPage.THEME_BUTTON_ID
      js shouldNotContain "localStorage"
    }
  }
}

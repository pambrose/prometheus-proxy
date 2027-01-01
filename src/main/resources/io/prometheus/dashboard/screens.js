// The screens page's script (ScreensHtml), which the page loads from its head, deferred, after bar.js, the bar's
// script. It reads the page's markup, a tab and a pane per screen, and runs what the page does in the browser:
//
// - Layouts. One, Split, and All show, hide, and size panes, and never move one in the page, which would reload its
//   frame. A frame loads the first time its pane shows, in All once its tile nears the grid's view, and keeps its
//   place from then on.
// - Links. The hash says what to show: all, <id>, <id>/<path>, or two of those joined by +. A link with a path loads
//   it, reloading a screen already loaded; a bare id only brings a screen up, keeping the reader's place in it. An
//   agent's screen also answers to the id its agent's name gives, as a listed screen's name gives its id, so a link
//   outlives the agent's restart. The hash is kept in step with what the page shows, with no history entry.
// - The handoff. A page opened with a link asks over a BroadcastChannel whether a copy is open; if one answers, it
//   follows the link, and this copy closes itself, or says it couldn't.
// - The row. The tabs fit one row: those that don't fit are hidden, never moved, keeping the selected screen's, and
//   the More button says how many the row leaves out and how many of those aren't answering. Its menu lists every
//   screen, with a search, and its entries work as tabs do.
// - Dots. Each screen is probed every few seconds, while the page is visible, with a request that succeeds whenever
//   the screen answers, and whose answer it can read only from the page's own origin, where a reverse proxy can answer
//   for a screen that's down. A tool that comes back reloads its frame. The proxy's dashboard reconnects itself, so its
//   frame, as an agent's, is loaded again only if it was loaded while the proxy didn't answer.
// - Agents. With proxy.dashboard.agentScreens on, the agent list is asked for with the probes: an agent that connects
//   gets a screen at the end, which moves no frame, and each agent's dot follows whether it's connected with its
//   relay up; while the list isn't answered, every agent's is down. A gone agent's screen stays, down, never covered,
//   until the proxy no longer keeps its launch or a connected agent of its name has a screen of its own, and goes once
//   it isn't shown, which moves no other frame. Its frame is loaded again only if it was loaded while the list didn't
//   name the agent, when it can hold an error page.
// - Shown or hidden. Each frame of the page's own origin is told whether its pane is shown, and in All, near the
//   grid's view, so a hidden dashboard closes its socket (dashboard.js), one the browser put back from its history
//   on a Back included.
// - Left and Right through the tabs. The theme button is bar.js's.
//
// The page hands it one value, frameWidth, as JSON in its tag's data-config (ScreensScript.config). The ids and names
// it spells that Kotlin spells too are held to Kotlin's by DashboardScriptContractTest.
(function () {
  // The page's values, as JSON in this script's tag (ScreensScript.config): frameWidth, the width a screen lays out at
  // in the All grid, which the stylesheet lays the tiles out at too (ScreensCss).
  var cfg = JSON.parse(document.currentScript.dataset.config);
  // How long a page opened with a link waits for a copy already open to take it.
  var HANDOFF_WAIT_MILLIS = 300;
  // How often each screen's dot is checked, while the page is visible.
  var PROBE_INTERVAL_MILLIS = 5000;
  // How long a check waits for a screen to answer: less than the interval, so the next check finds it free.
  var PROBE_TIMEOUT_MILLIS = 4000;
  // The proxy's own screen's id, and the start of each agent's screen's id.
  var PROXY_ID = 'proxy';
  var AGENT_ID_PREFIX = 'agent.';
  // What an agent's screen is shown through, in words, and its group's label in the pickers, as ScreensHtml has them.
  var RELAYED_WORDS = 'through the proxy';
  var RELAYED_GROUP = 'Through the proxy';
  // What comes between those words and an agent's identity, in its tooltip and frame title, as ScreensHtml has it.
  var IDENTITY_WORDS = ', identity ';
  // The characters an id an agent's name gives has (Screen.aliasOf), which the hash is built from: none of a link's own,
  // the / before a path, the + between panes, and the . an agent's screen's id has after its prefix.
  var ALIAS = /^[a-z0-9-]+$/;
  var stage = document.getElementById('stage');
  var nav = document.getElementById('screen-nav');
  var handoff = document.getElementById('handoff');
  var more = document.getElementById('screens-more');
  var menu = document.getElementById('screens-menu');
  var search = document.getElementById('screens-search');
  // The menu's list of entries, and the line shown in its place while the search leaves none.
  var entryList = menu.querySelector('.entries');
  var noMatch = document.getElementById('screens-no-match');
  // Each screen's pane, tab, and More menu entry by its id, and the ids in the page's order, the proxy's first.
  // Objects without a prototype, so an id such as "constructor" names only a screen.
  var ids = [];
  var panes = Object.create(null);
  Array.prototype.forEach.call(stage.querySelectorAll('section.pane'), function (pane) {
    var id = pane.getAttribute('data-screen');
    ids.push(id);
    panes[id] = pane;
  });
  var tabs = byScreen(nav, 'a.screen');
  var menuItems = byScreen(menu, 'a.entry');
  // What the page shows: the layout, the screen alone or on the left, and the one on the right in Split; the path
  // each screen last loaded from a link, or null once it loaded its start, which the hash shows; and whether each
  // tile is near All's view, from the loader.
  var layout = 'one';
  var first = PROXY_ID;
  var second = null;
  var loaded = Object.create(null);
  var near = Object.create(null);
  // Whether this copy is the page, which follows links other copies hand it; false while it waits to hand its own.
  var isThePage = false;
  // A link one of whose panes named a screen the page didn't have, as an agent's, by its screen's id or its agent's
  // name, before the agent list added it, kept whole (parseLink) to be read again as the list adds screens
  // (screensChanged); null once the reader chooses another screen or layout.
  var wanted = null;
  var handedOver = false;
  // The row's fit (fitTabs): each tab's width with the gap after it, measured once, and the More button's at its
  // widest label.
  var tabWidth = Object.create(null);
  var moreWidth = 0;
  // How many times the agent list changed the screens, adding, taking over, renaming, or removing one, which a picker
  // filled since is up to date with (fillPicker).
  var screensVersion = 0;
  var moreCount = more.querySelector('.count');
  var moreDown = more.querySelector('.crit');

  // The elements under root that selector matches, by their screen's id.
  function byScreen(root, selector) {
    var found = Object.create(null);
    Array.prototype.forEach.call(root.querySelectorAll(selector), function (el) {
      found[el.getAttribute('data-screen')] = el;
    });
    return found;
  }
  function frameOf(id) {
    return panes[id].querySelector('iframe');
  }
  // Whether a screen is an agent's, whose dot comes from the agent list (refreshAgents) rather than a probe.
  function isAgent(id) {
    return panes[id].hasAttribute('data-agent');
  }
  // Whether a screen is a dashboard the proxy serves, its own or an agent's, whose page reconnects itself once the
  // proxy is back and keeps the reader's place, so its frame is reloaded only if it may hold no such page (proven).
  function isDashboard(id) {
    return id === PROXY_ID || isAgent(id);
  }
  // The screen a link's id names: the screen of that id, or, for an id no screen has, an agent's whose name gives it
  // (agentNamed); or null.
  function screenOf(id) {
    return panes[id] ? id : agentNamed(id);
  }
  // The agent's screen whose agent's name gives alias (its data-alias, Screen.aliasOf, as a listed screen's name gives
  // its id), since an agent's screen's own id holds its launch ID, new each time the agent starts: the one not marked
  // down, which the page rendered or the agent list added as connected, else the last; or null. A namesake that went is
  // marked down once the agent list no longer names it connected, so the name opens the agent connected now. An agent
  // names itself, so while two connected agents give the same alias, the name opens neither, and a link to it the
  // proxy's tab: either could be standing in for the other. While the list isn't answered, which marks every agent
  // down, the name goes by what the list last said (agentListLost).
  function agentNamed(alias) {
    var named = ids.filter(function (id) { return panes[id].getAttribute('data-alias') === alias; });
    var live = named.filter(function (id) { return !isDown(id) || panes[id].getAttribute('data-missed') === 'up'; });
    if (live.length > 1) return null;
    return live.length ? live[0] : named[named.length - 1] || null;
  }
  // Whether a screen is marked down.
  function isDown(id) {
    return tabs[id].classList.contains('down');
  }
  // Where a screen starts, its url and its start, which the page renders joined (ScreensHtml).
  function startUrl(frame) {
    return frame.getAttribute('data-start');
  }
  // A link's path, after the screen's url with one slash between; empty is the url itself, and a query or a fragment
  // alone follows it with none, since the dashboards don't take /dashboard/ for /dashboard, nor a tool that routes by
  // its fragment /app/#/ for /app#/. Its leading slashes and backslashes go, so at a root mount, where the proxy's url
  // is /, a path can't join to //host, which a browser reads as another site. PathLink.screensLinkFor joins a Paths
  // row's link as this does, to tell whether the screen would load the link's own URL.
  function pathUrl(frame, path) {
    var url = frame.getAttribute('data-url');
    var rest = path.replace(/^[\/\\]+/, '');
    if (rest === '') return url;
    if (rest.charAt(0) === '?' || rest.charAt(0) === '#') return url + rest;
    return url.replace(/\/+$/, '') + '/' + rest;
  }
  // The one place a frame's src is set: by the load rule (load), and for a screen that answers again (coverPane, or a
  // dashboard's, proven). The pane's Open in a tab follows it.
  function setSrc(frame, url) {
    frame.src = url;
    var pane = frame.closest('.pane');
    pane.removeAttribute('data-reload');
    pane.querySelector('a.open').setAttribute('href', url);
    frameLoads(pane.getAttribute('data-screen'));
  }
  // A dashboard's frame that loads a page: noted until the proxy is known to serve the page (proven), and asked about
  // at once, so an outage between two of the page's rounds isn't missed. As its src is set, as its page says it leaves
  // for another (screensLeaving), and as a page has loaded (watch), since of a link followed in the frame to the
  // browser's error page, Firefox gives no load, and Chrome never delivers the page's last word.
  function frameLoads(id) {
    if (!isThePage || !isDashboard(id)) return;
    panes[id].setAttribute('data-unproven', '');
    if (isAgent(id)) refreshAgents(); else probe(id);
  }
  // Loads a link's path into a screen's frame, or its start when the path is null, and remembers which.
  function load(id, path) {
    var frame = frameOf(id);
    setSrc(frame, path === null ? startUrl(frame) : pathUrl(frame, path));
    loaded[id] = path;
  }
  // Shows a screen's frame: its start the first time, and again if the screen came back while it was hidden;
  // otherwise as it was, so a screen keeps the reader's place. The first time is the first since this page loaded,
  // read from the src only it sets: a page the browser put back in a frame from its history (tellShown), which no
  // src names, gives way to the screen's start, as a blank frame does.
  function show(id) {
    var frame = frameOf(id);
    if (!frame.getAttribute('src')) load(id, null);
    else if (panes[id].hasAttribute('data-reload')) setSrc(frame, frame.getAttribute('src'));
  }
  function otherThan(id) {
    return second && second !== id ? second : ids.filter(function (o) { return o !== id; })[0];
  }
  // A screen's part of the hash: its name in links (linkName), then the path it last loaded from a link, if any.
  function linkOf(id) {
    var path = loaded[id];
    var name = linkName(id);
    return path === null || path === undefined ? name : name + '/' + path;
  }
  // A screen's name in links: its id, or, for an agent's screen that its agent's name opens (screenOf), the id that
  // name gives, so a link taken from the address bar opens the agent after it restarts. A namesake that name doesn't
  // open keeps its own id, as a listed screen, which has no alias, does.
  function linkName(id) {
    var alias = panes[id].getAttribute('data-alias');
    return alias && screenOf(alias) === id ? alias : id;
  }
  // Shows the layout and its screens, marks the tabs and the layout buttons, and puts it in the hash; nothing in a
  // copy that isn't the page, which shows its handoff notice until Stay here makes it the page. A shown pane's
  // slot, 1 for the screen alone or on the left and 2 for the right, places it in its column side by side and in
  // its row where Split stacks (ScreensCss), so the panes follow first and second, not the page's order.
  function render() {
    if (!isThePage) return;
    stage.className = 'stage ' + layout;
    var shown = shownIds();
    ids.forEach(function (id) { renderPane(id, shown.indexOf(id)); });
    Array.prototype.forEach.call(document.querySelectorAll('.layouts button'), function (b) {
      b.setAttribute('aria-pressed', String(b.getAttribute('data-layout') === layout));
    });
    fitTabs();
    var hash = layout === 'all' ? 'all' : shown.map(linkOf).join('+');
    history.replaceState(null, '', '#' + hash);
  }
  // The screens the layout shows, in their slots' order: every one in All, the left and the right in Split, else one.
  function shownIds() {
    if (layout === 'all') return ids;
    return layout === 'split' ? [first, second] : [first];
  }
  // A screen's part of render: its pane shown in its slot, at, or hidden, at -1; its tab and menu entry marked; its
  // frame loaded by the load rule where it shows alone or in Split, as the loader does in All; and its page told.
  function renderPane(id, at) {
    var current = layout !== 'all' && id === first;
    var isSecond = layout === 'split' && id === second;
    panes[id].classList.toggle('shown', at >= 0);
    if (layout === 'all' || at < 0) panes[id].style.removeProperty('--slot');
    else panes[id].style.setProperty('--slot', String(at + 1));
    markLink(tabs[id], current, isSecond, 'page');
    markLink(menuItems[id], current, isSecond, 'true');
    if (at >= 0 && layout !== 'all') show(id);
    tellShown(id);
  }
  // Tells a screen's page whether its pane is shown, and in All, whether its tile is near the grid's view, where its
  // frame loads: a page of this origin, the proxy's dashboard or an agent's on it, closes its socket while hidden,
  // freeing its session and, for an agent's, stopping the agent's updates, and opens it again when shown
  // (dashboard.js). Posted to this page's own origin only, and only to a screen whose url is of it (ofThisOrigin): a
  // frame of another origin, such as Grafana's, would never receive it, and the browser logs each message it drops as
  // an error. Posted again as each frame loads (watch), since a page that loads after its pane changed would miss it.
  // Posted whether or not the page set the frame's src: a Back the back/forward cache doesn't serve loads this page
  // afresh, and the browser puts back in each frame the page it last showed, from its history, a hidden pane's too,
  // with no src, so that page must hear it's hidden as well; a frame still on its first blank page is of this origin,
  // and has no listener for the message. Nothing for a screen removeScreen took out, whose frame's load, queued before,
  // can still come.
  function tellShown(id) {
    if (!panes[id]) return;
    var frame = frameOf(id);
    if (!frame.contentWindow || !ofThisOrigin(frame)) return;
    var shown = panes[id].classList.contains('shown') && (layout !== 'all' || near[id] === true);
    frame.contentWindow.postMessage({ screensShown: shown }, location.origin);
  }
  // Whether a frame's screen is of this page's origin, by the url its frame shows (data-url), never by reading the
  // frame's document: a frame of another origin refuses that, and Safari logs each refusal as an error.
  function ofThisOrigin(frame) {
    var url = frame.getAttribute('data-url');
    if (!url) return false;
    try {
      return new URL(url, location.href).origin === location.origin;
    } catch (e) {
      return false;
    }
  }
  // Marks a tab or a menu entry current, and as the right pane's in Split; the tab is the page's current link
  // (aria-current page), its entry only marked current, so the page has one.
  function markLink(link, current, isSecond, currentValue) {
    link.classList.toggle('on', current);
    link.classList.toggle('second', isSecond);
    if (current) link.setAttribute('aria-current', currentValue); else link.removeAttribute('aria-current');
  }
  // The More button's label: how many screens the row leaves out, and how many of those aren't answering.
  function labelMore(out, down) {
    moreCount.textContent = String(out);
    moreDown.textContent = down ? ' · ' + down + ' down' : '';
  }
  // Measures each tab once, shown and in bold, as the current one is, so selecting a tab never pushes its neighbour
  // out; and the More button at its widest label, every screen out and every one down, so a dot changing colour
  // never moves a tab. Every change first, then every reading, so the page lays out once.
  function measureTabs() {
    var wasOn = ids.filter(function (id) { return tabs[id].classList.contains('on'); });
    nav.classList.remove('tight');
    ids.forEach(function (id) {
      tabs[id].classList.remove('out');
      tabs[id].classList.add('on');
    });
    more.hidden = false;
    labelMore(ids.length, ids.length);
    var gap = parseFloat(getComputedStyle(nav).columnGap) || 0;
    ids.forEach(function (id) { tabWidth[id] = tabs[id].getBoundingClientRect().width + gap; });
    moreWidth = more.getBoundingClientRect().width;
    ids.forEach(function (id) { tabs[id].classList.toggle('on', wasOn.indexOf(id) >= 0); });
    more.hidden = true;
  }
  // Fits the tabs to one row, in the list's order, hiding (out) those from the first that doesn't fit beside the
  // More button on. The selected screen's tab, and in Split the right pane's, stays, its room kept first; a hidden
  // tab takes none, so a kept one follows the others with nothing moved. In All no tab is current, and none is
  // kept. Where even the kept tabs and More are wider than the row, the row is tight: the tabs shrink, their names
  // cut, rather than spill over the layout buttons.
  function fitTabs() {
    var room = nav.clientWidth;
    var kept = layout === 'split' ? [first, second] : layout === 'one' ? [first] : [];
    var widthOf = function (sum, id) { return sum + tabWidth[id]; };
    var row = ids;
    var tight = false;
    if (ids.reduce(widthOf, 0) > room) {
      var used = kept.reduce(widthOf, moreWidth);
      tight = used > room;
      var full = false;
      row = ids.filter(function (id) {
        if (kept.indexOf(id) >= 0) return true;
        full = full || used + tabWidth[id] > room;
        if (!full) used += tabWidth[id];
        return !full;
      });
    }
    ids.forEach(function (id) { tabs[id].classList.toggle('out', row.indexOf(id) < 0); });
    nav.classList.toggle('tight', tight);
    updateMore();
  }
  // The More button: how many screens the row leaves out, and how many of those aren't answering; hidden while every
  // tab fits. Its name is its label's words, in order, with a comma for the dot, so a reader who speaks the words
  // they see names it (Label in Name), and its tooltip, which a screen reader reads after the name, says what the
  // numbers count. It never refits the row, which keeps room for its widest label, and an open menu follows its
  // right edge, which a longer label moves.
  function updateMore() {
    var out = ids.filter(function (id) { return tabs[id].classList.contains('out'); });
    var down = out.filter(function (id) { return tabs[id].classList.contains('down'); }).length;
    var title = out.length === 1 ? '1 more screen' : out.length + ' more screens';
    labelMore(out.length, down);
    more.setAttribute('aria-label', 'More ' + out.length + (down ? ', ' + down + ' down' : ''));
    more.title = down ? title + ', ' + down + ' not answering' : title;
    more.hidden = out.length === 0;
    if (menuOpen()) placeMenuSoon();
  }
  // Places the open menu once the frame's changes are in, so a burst of dots changing, as the agent list brings,
  // lays the page out once rather than once for each.
  var placing = false;
  function placeMenuSoon() {
    if (placing) return;
    placing = true;
    requestAnimationFrame(function () {
      placing = false;
      if (menuOpen()) placeMenu();
    });
  }
  // A link's pane, on the screen its id names (screenOf), or the proxy's tab, with no path, for an id that names none,
  // marked missing: an agent that connected within the last poll isn't on the page yet, named by its screen's id or
  // its agent's name, so parseLink keeps the link for when the agent list adds it.
  function paneOf(pane) {
    var id = screenOf(pane.id);
    if (!id) return { id: PROXY_ID, path: null, missing: true };
    return { id: id, path: pane.path };
  }
  // A link's panes, split at the first + that a screen's id follows, alone or before its path: a + elsewhere is
  // part of a pane's query, where a plain form writes a space as +. The dashboards' search writes one as %20, so
  // a search whose next word is a screen's id can't split.
  function splitPanes(text) {
    var at = text.indexOf('+');
    while (at >= 0) {
      var rest = text.slice(at + 1);
      if (screenOf(rest.split('/')[0])) return [text.slice(0, at), rest];
      at = text.indexOf('+', at + 1);
    }
    return [text];
  }
  // A link into the page: all, <id>, <id>/<path>, or two of those joined by +, the left pane's first. With agent
  // screens on, a link with a pane that names no screen (paneOf) is kept whole (wanted), not just that pane's id, and
  // read again once the agent list adds a screen (screensChanged): a + that no screen's id followed, so the link wasn't
  // split, as in proxy+orders before orders connects, may split then.
  function parseLink(text) {
    wanted = null;
    if (text === 'all') return { layout: 'all', panes: [] };
    var parts = splitPanes(text).map(function (part) {
      var slash = part.indexOf('/');
      return paneOf({ id: slash < 0 ? part : part.slice(0, slash), path: slash < 0 ? null : part.slice(slash + 1) });
    });
    if (agentList && parts.some(function (pane) { return pane.missing; })) wanted = text;
    return { layout: parts.length > 1 ? 'split' : 'one', panes: parts };
  }
  // Follows a link: its layout and its screens, loading each pane's path when it has one, and bringing up a bare
  // id's screen as it was. A Split whose panes name one screen takes another for the right, and, on a page with no
  // other, as a proxy with agent screens on and no screens listed has until an agent connects, shows that screen
  // alone: render can't draw a right pane of no screen, and threw, so #orders+proxy, before orders connected, left
  // the page half drawn.
  function follow(link) {
    layout = link.layout;
    if (link.panes.length) first = link.panes[0].id;
    if (layout === 'split') second = link.panes[1].id === first ? otherThan(first) : link.panes[1].id;
    if (layout === 'split' && !second) layout = 'one';
    link.panes.forEach(function (pane) {
      if (pane.path !== null) load(pane.id, pane.path);
    });
    render();
  }
  // A tab's click: its screen alone, or on the left in Split, trading places with the right pane's if it was there.
  function select(id) {
    if (!isThePage) return;
    wanted = null;
    if (layout === 'all') layout = 'one';
    if (layout === 'split' && id === second) second = first;
    first = id;
    render();
  }
  // A tab's shift-click: its screen in the right pane, in Split.
  function fillRight(id) {
    if (!isThePage) return;
    wanted = null;
    if (id === first) return;
    second = id;
    layout = 'split';
    render();
  }
  // A layout button's click: Split with its right screen, or another, and, on a page with one screen, that screen
  // alone, as a link's Split there (follow).
  function setLayout(next) {
    if (!isThePage) return;
    wanted = null;
    layout = next;
    if (layout === 'split' && lacksSecond()) second = otherThan(first);
    if (layout === 'split' && !second) layout = 'one';
    render();
  }
  // Whether Split lacks a right screen of its own: none chosen yet, or the left one's.
  function lacksSecond() {
    return !second || second === first;
  }
  // Closes the More menu if it's open; nothing where the browser has no popovers, whose selector would throw.
  function closeMenu() {
    if (menuOpen()) menu.hidePopover();
  }
  // Whether the More menu is open; never where the browser has no popovers (closeMenu).
  function menuOpen() {
    return !!menu.hidePopover && menu.matches(':popover-open');
  }
  // Sizes the menu, 320px or the window's width less 32px, and places it under the More button, their
  // right edges aligned, at least 8px in from the window's on both sides: at a phone's width More can sit nearer
  // the left edge than the menu is wide.
  function placeMenu() {
    var rect = more.getBoundingClientRect();
    var width = document.documentElement.clientWidth;
    var menuWidth = Math.min(320, width - 32);
    menu.style.width = menuWidth + 'px';
    menu.style.top = Math.round(rect.bottom + 4) + 'px';
    menu.style.right = Math.round(Math.max(8, Math.min(width - rect.right, width - menuWidth - 8))) + 'px';
  }
  // Narrows the menu to the screens whose name holds the search's text, in any case; empty, it shows them all. With
  // none left, the line that says so takes the list's place. True when it leaves none where it last left some, which
  // the search's input says aloud (onSearch).
  function filterMenu() {
    var query = search.value.trim().toLowerCase();
    var none = true;
    ids.forEach(function (id) {
      var entry = menuItems[id];
      var miss = entry.querySelector('.name').textContent.toLowerCase().indexOf(query) < 0;
      entry.parentNode.hidden = miss;
      none = none && miss;
    });
    var noneBefore = !noMatch.hidden;
    noMatch.hidden = !none;
    entryList.hidden = none;
    return none && !noneBefore;
  }
  // The search's input: the menu narrowed, and a search that comes to leave no screen said through the page's live
  // region (bar.js), as the dashboards' search says its count, once, not again for each key typed while none is left.
  function onSearch() {
    if (filterMenu()) window.dashboardBar.say(noMatch.textContent + '.');
  }
  // The entries the search leaves, in the menu's order.
  function visibleEntries() {
    return ids.map(function (id) { return menuItems[id]; }).filter(function (entry) {
      return !entry.parentNode.hidden;
    });
  }
  // A tab's or a menu entry's click: its screen alone, or on the right in Split with shift, closing the menu. A
  // modified click opens the link elsewhere, as a link does, where the page there hands it back here.
  function onScreenClick(evt) {
    var link = evt.target.closest && evt.target.closest('a.screen, a.entry');
    if (!link || opensElsewhere(evt)) return;
    evt.preventDefault();
    var id = link.getAttribute('data-screen');
    if (evt.shiftKey) fillRight(id); else select(id);
    closeMenu();
  }
  // Whether a click opens its link elsewhere, as a modified click, or another button's, does.
  function opensElsewhere(evt) {
    return evt.metaKey || evt.ctrlKey || evt.altKey || evt.button !== 0;
  }

  nav.addEventListener('click', onScreenClick);
  menu.addEventListener('click', onScreenClick);
  // A click into a screen goes to its frame's document, which the menu's light dismiss never sees, and takes focus
  // out of this window, so the menu closes then.
  window.addEventListener('blur', closeMenu);
  search.addEventListener('input', onSearch);
  // Opening the menu places it and starts a fresh search, before it shows, so it never draws a frame out of place.
  menu.addEventListener('beforetoggle', function (evt) {
    if (evt.newState !== 'open') return;
    placeMenu();
    search.value = '';
    filterMenu();
  });
  // Its search takes focus as the menu shows (autofocus), and again here, where a browser didn't; closing the menu
  // from inside it returns focus to the button.
  menu.addEventListener('toggle', function (evt) {
    if (evt.newState === 'open') search.focus();
    else if (menu.contains(document.activeElement) || document.activeElement === document.body) more.focus();
  });
  // In the menu, Down and Up move between the search and the entries it leaves, and Enter in the search opens the
  // first of them; with none left, neither does anything. Enter's default is prevented, or its keypress would reach
  // the More button, which the closing menu hands focus to, and open the menu again.
  menu.addEventListener('keydown', function (evt) {
    if (!isThePage) return;
    var list = visibleEntries();
    if (evt.key === 'Enter' && evt.target === search) {
      evt.preventDefault();
      if (list.length) list[0].click();
      return;
    }
    if (evt.key !== 'ArrowDown' && evt.key !== 'ArrowUp') return;
    evt.preventDefault();
    var at = list.indexOf(evt.target);
    var next = evt.key === 'ArrowDown' ? list[at + 1] : at <= 0 ? search : list[at - 1];
    if (next) next.focus();
  });
  document.body.addEventListener('click', function (evt) {
    if (!evt.target.closest) return;
    var layoutButton = evt.target.closest('.layouts button');
    var bar = evt.target.closest('.pane-bar');
    if (layoutButton) setLayout(layoutButton.getAttribute('data-layout'));
    else if (evt.target.closest('#handoff button')) becomeThePage();
    else if (bar && layout === 'all' && !evt.target.closest('a, select'))
      select(bar.closest('.pane').getAttribute('data-screen'));
  });
  // A pane's screen picker, in Split: the pane's slot takes the screen picked, which trades places with the other
  // pane's if it was there. The picker goes back to naming its own pane's screen, which is now hidden.
  stage.addEventListener('change', function (evt) {
    if (!isThePage) return;
    var picker = evt.target.closest && evt.target.closest('.pane-bar select');
    if (!picker) return;
    var own = picker.closest('.pane').getAttribute('data-screen');
    var picked = picker.value;
    picker.value = own;
    // A screen removed while the picker was open, which it listed still.
    if (!panes[picked]) return;
    // The reader chose, in either pane, so a link waiting for an agent (wanted) doesn't replace the choice once the
    // agent connects, as a tab's click doesn't (select).
    wanted = null;
    if (own === first) {
      select(picked);
    } else {
      if (picked === first) first = second;
      second = picked;
      render();
    }
  });
  // A pane's picker is filled as it's about to open (fillPicker): on a press, by mouse, pen, or touch, before the
  // browser opens it; as it takes focus, from the keyboard or a screen reader, before a key can open it or step
  // through it; and on a key, for one that kept focus while the screens changed.
  ['pointerdown', 'focusin', 'keydown'].forEach(function (type) {
    stage.addEventListener(type, function (evt) {
      var picker = evt.target.closest && evt.target.closest('.pane-bar select');
      if (picker) fillPicker(picker);
    });
  });
  // Left and Right step through the tabs, from a focused tab or the current one, wrapping, as the dashboards' do.
  // Not while typing (bar.js's typingIn, as the dashboards'), nor with a modifier, nor a held key, which would load
  // every screen on the way, not from inside a frame, whose keys are its own, nor from the More menu, which would
  // change the screen behind it.
  document.body.addEventListener('keydown', function (evt) {
    if (!isThePage) return;
    if (evt.key !== 'ArrowLeft' && evt.key !== 'ArrowRight') return;
    if (evt.altKey || evt.ctrlKey || evt.metaKey || evt.shiftKey || evt.repeat || !evt.target.closest) return;
    if (evt.target.closest('#screens-menu')) return;
    if (window.dashboardBar.typingIn(evt.target)) return;
    var focusedTab = evt.target.closest('#screen-nav a');
    var from = focusedTab ? focusedTab.getAttribute('data-screen') : first;
    var next = ids[(ids.indexOf(from) + (evt.key === 'ArrowRight' ? 1 : -1) + ids.length) % ids.length];
    evt.preventDefault();
    select(next);
    if (focusedTab) tabs[next].focus();
  });
  window.addEventListener('hashchange', function () {
    if (isThePage) follow(parseLink(location.hash.slice(1)));
  });
  // A link a screen's frame asks the page to follow ({screensLink}, dashboard.js): a row's link on the proxy's
  // dashboard into a tool the page lists, which opens the tool's screen beside the dashboard (PathLink). Or a
  // dashboard's word that its frame goes to another page ({screensLeaving}), by a link the reader follows in it. Only
  // a frame of this page, of its own origin, can send either, and only the copy that took over a handoff takes them.
  function senderOf(source) {
    return ids.filter(function (id) {
      return frameOf(id).contentWindow === source;
    })[0];
  }
  window.addEventListener('message', function (e) {
    if (e.origin !== location.origin || !e.data || !isThePage) return;
    var id = senderOf(e.source);
    if (!id) return;
    if (typeof e.data.screensLink === 'string') follow(parseLink(e.data.screensLink));
    else if (e.data.screensLeaving === true) frameLoads(id);
  });

  // All: each screen lays out at the config's frameWidth, as the stylesheet's tiles do, and is drawn at its tile's
  // width, from the size the observer measured, so no tile forces a layout, and only on a change. The view's height
  // follows its width in the stylesheet (aspect-ratio), never the scale, so setting the scale never resizes what the
  // observer measures, which the browser would log as a ResizeObserver loop. Null where the browser has no
  // ResizeObserver (watch).
  var sizer = null;
  if (window.ResizeObserver) {
    sizer = new ResizeObserver(function (entries) {
      entries.forEach(function (entry) {
        var view = entry.target;
        var s = String(Math.min(1, entry.contentRect.width / cfg.frameWidth));
        if (view.style.getPropertyValue('--s') !== s) view.style.setProperty('--s', s);
      });
    });
    // The row refits when the tabs' width changes, as the window's does, not on a change in their height.
    var navWidth = -1;
    var tabSizer = new ResizeObserver(function (entries) {
      var width = entries[0].contentRect.width;
      if (width === navWidth) return;
      navWidth = width;
      closeMenu();
      fitTabs();
    });
    tabSizer.observe(nav);
  }

  // All: a tile's frame loads once the tile comes near the grid's view, within half the grid's height above or below
  // it, by the load rule (show), so the grid starts the screens a reader can see, not every one at once. A tile that
  // comes near, or leaves, tells its page (tellShown), in every layout, since a hidden pane leaves it too. A frame
  // never unloads. An entry the browser queued for a pane before removeScreen took it out, which unobserve leaves
  // queued, as the spec has it, is passed over before near names its screen again: the screen has no pane, or, for a
  // launch the list adds again, another.
  var loader = new IntersectionObserver(function (entries) {
    entries.forEach(function (entry) {
      var id = entry.target.getAttribute('data-screen');
      if (panes[id] !== entry.target) return;
      near[id] = entry.isIntersecting;
      if (entry.isIntersecting && isThePage && layout === 'all') show(id);
      tellShown(id);
    });
  }, { root: stage, rootMargin: '50% 0px' });
  // Watches a screen's pane: its view's width for All's scale, its tile's place for All's loading, and its frame's
  // loads, each of which tells the page loaded whether its pane is shown.
  function watch(id) {
    var frame = frameOf(id);
    if (sizer) sizer.observe(panes[id].querySelector('.view'));
    loader.observe(panes[id]);
    // By its pane's id as the frame loads, which an agent's new launch changes (relaunch).
    frame.addEventListener('load', function () {
      var loadedId = frame.closest('.pane').getAttribute('data-screen');
      tellShown(loadedId);
      frameLoads(loadedId);
    });
  }
  ids.forEach(watch);

  // Marks a screen up or down from its probe, or an agent's from the agent list, on its tab and its menu entry, in
  // words for a screen reader, and on its pane, when that changes. A tool that answers again reloads its frame, at once
  // if it's shown, else when it next shows (show). An agent's pane isn't covered: its page keeps showing the agent's
  // last state, with a notice of its own, which the cover would hide.
  function mark(id, up) {
    var tab = tabs[id];
    if (tab.classList.contains(up ? 'up' : 'down')) return;
    var cameBack = up && isDown(id);
    markLinks(id, up);
    updateMore();
    if (isAgent(id)) return;
    coverPane(id, up, cameBack && !isDashboard(id));
  }
  // A screen's tab and menu entry marked up or down, in words too.
  function markLinks(id, up) {
    var text = up ? 'up' : 'not answering';
    [tabs[id], menuItems[id]].forEach(function (link) {
      link.classList.toggle('up', up);
      link.classList.toggle('down', !up);
      link.querySelector('.state').textContent = text;
    });
  }
  // A screen's pane, never an agent's (mark): covered while the screen is down, and once a tool comes back (reloads),
  // its frame, if it had loaded, reloaded, at once if it's shown, else when it next shows (show).
  function coverPane(id, up, reloads) {
    var pane = panes[id];
    pane.classList.toggle('is-down', !up);
    if (reloads && frameOf(id).getAttribute('src')) {
      pane.setAttribute('data-reload', '');
      if (pane.classList.contains('shown')) show(id);
    }
  }
  // A request that succeeds whenever the screen answers and fails when its port doesn't. The browser lets the page read
  // an answer's status only from the page's own origin, where a 502 or above is a reverse proxy's for a screen that
  // doesn't answer it, the proxy's own screen among them (bar.js's isUp); from any other, every answer counts. A HEAD,
  // so no screen renders a page for it, and with no cookie, so a page left open doesn't keep a tool's login from going
  // idle. The proxy's own goes with them: its dashboard counts no HEAD as a reader's, and a reverse proxy that has a
  // login answers a request without one itself, whether or not the proxy is up. One at a time for each screen, so a
  // slow one doesn't pile them up, and given up before the next round, so a host that drops the request is marked as
  // not answering then, not when the browser gives up on the connection, and the next round finds it free. Freed before
  // it's marked, so a mark that throws can't leave it checked forever. Not an agent's screen, whose state the agent
  // list gives.
  var probing = Object.create(null);
  function probe(id) {
    if (probing[id] || isAgent(id)) return;
    probing[id] = true;
    var frame = frameOf(id);
    fetch(frame.getAttribute('data-probe'), {
      method: 'HEAD', mode: 'no-cors', cache: 'no-store', credentials: id === PROXY_ID ? 'same-origin' : 'omit',
      signal: window.dashboardBar.giveUpAfter(PROBE_TIMEOUT_MILLIS)
    })
      .then(
        function (response) { probing[id] = false; probed(id, window.dashboardBar.isUp(response)); },
        function () { probing[id] = false; probed(id, false); }
      );
  }
  // What a probe found: the screen marked, and, of the proxy's dashboard, what its frame may hold, as the agent list
  // tells of an agent's (proven).
  function probed(id, up) {
    if (id === PROXY_ID && up) proven(id);
    else if (id === PROXY_ID) panes[id].setAttribute('data-missed', '');
    mark(id, up);
  }
  function probeAll() {
    if (document.hidden) return;
    ids.forEach(probe);
    refreshAgents();
  }

  // The agents' screens, with agent screens on (proxy.dashboard.agentScreens): the agent list (ScreensHtml.agentList),
  // the page's route for the agents connected to the proxy and the gone agents' launches it still keeps, asked for with
  // the probes, a screen added at the end for each agent that connects (addScreen), which moves no frame, each agent's
  // dot set from the list, and a gone agent's screen kept, down, until it departs (departed). The request is bar.js's,
  // with the header the page's script sends with each request, and carries the session cookie, behind the login, which
  // doesn't count it as the reader's (the site's quiet paths); never a cached answer. A 401 means the login ended: the
  // reload leads to the login page (bar.js's sessionEnded). No answer, or any other that isn't the list, as a reverse
  // proxy's for a proxy that's down, marks every agent's screen down (agentListLost). One at a time, given up before
  // the next round, and freed before the list is applied, as a probe is.
  var agentList = stage.getAttribute('data-agent-list');
  var refreshing = false;
  function refreshAgents() {
    if (!agentList || refreshing) return;
    refreshing = true;
    window.dashboardBar.request(agentList, {
      cache: 'no-store', credentials: 'same-origin', signal: window.dashboardBar.giveUpAfter(PROBE_TIMEOUT_MILLIS)
    })
      .then(function (response) {
        if (window.dashboardBar.sessionEnded(response)) return null;
        if (!response.ok) throw new Error('No agent list, but a ' + response.status);
        return response.json();
      })
      .then(function (list) {
        refreshing = false;
        if (Array.isArray(list)) applyAgents(list);
      }, function () {
        refreshing = false;
        agentListLost();
      });
  }
  // The agent list not answered: every agent's screen marked down, and its pane noted as one the list didn't name
  // (proven), with whether it was up until then, which a link by an agent's name goes by meanwhile (agentNamed).
  function agentListLost() {
    ids.filter(isAgent).forEach(function (id) {
      if (!panes[id].hasAttribute('data-missed')) panes[id].setAttribute('data-missed', isDown(id) ? '' : 'up');
      mark(id, false);
    });
  }
  // A dashboard whose page the proxy serves: an agent's that the list names, connected or kept, or the proxy's, which
  // answered its probe. A frame that loaded a page while the proxy may not have served it, the proxy not answering, or
  // its list not naming the agent, as after the proxy restarted and before the agent was back, can hold the browser's
  // error page, a reverse proxy's, or the proxy's 404, none of which loads itself again: it's loaded again, at once if
  // it's shown, else when it next shows (show). Not one loaded before, whose page reconnects itself and keeps the
  // reader's place. No frame is looked into to see which it holds, since Safari logs each refusal.
  function proven(id) {
    var pane = panes[id];
    if (!pane) return;
    var broken = pane.hasAttribute('data-missed') && pane.hasAttribute('data-unproven');
    pane.removeAttribute('data-missed');
    pane.removeAttribute('data-unproven');
    if (!broken) return;
    pane.setAttribute('data-reload', '');
    if (isShown(id)) show(id);
  }
  // The agent list: a screen for each connected agent not on the page yet, at the end (addScreen), but for a new
  // launch of an agent whose screen isn't connected, as after the agent restarted, which takes that screen over where
  // it is (relaunch); each listed screen's name, which the proxy cuts with the start of its launch ID while two
  // connected agents share it, and its dot, by whether it's connected with its relay up; each agent's screen the list
  // doesn't name connected marked down, its page keeping its last state; and the screens that departed removed
  // (departed). A launch the list names only as kept, gone before the page had it, gets no screen. The tabs are
  // measured again only when a screen was added, taken over, renamed, or removed (screensChanged). An entry whose id
  // isn't an agent's is passed over, so none can stand for another screen.
  function applyAgents(list) {
    var entries = list.filter(isAgentEntry);
    // The launches the list names connected, and every one it names, the gone ones the proxy keeps included, known
    // before any entry is applied, so a launch that left in this same round can be taken over, and one still connected
    // can't.
    var connected = Object.create(null);
    var kept = Object.create(null);
    entries.forEach(function (entry) {
      kept[entry.id] = true;
      if (entry.connected === true) connected[entry.id] = true;
    });
    var changed = false;
    entries.forEach(function (entry) {
      if (applyEntry(entry, connected)) changed = true;
    });
    ids.forEach(function (id) {
      if (!isGone(id, connected)) return;
      mark(id, false);
      if (!kept[id]) panes[id].setAttribute('data-missed', '');
    });
    var removed = departed(connected, kept);
    removed.forEach(removeScreen);
    if (changed || removed.length) screensChanged();
  }
  // One entry of the agent list: a connected launch the page hasn't a screen for takes over its gone namesake's
  // (relaunch) or gets one of its own (addScreen), a screen on the page takes the entry's name, and a fresh load of a
  // frame that may be broken (proven), and either its dot. Whether the screens changed.
  function applyEntry(entry, connected) {
    var changed = false;
    proven(entry.id);
    if (!panes[entry.id]) {
      if (!connected[entry.id]) return false;
      var gone = goneNamesake(namesakeOf(entry), connected);
      if (gone) relaunch(gone, entry); else addScreen(entry);
      changed = true;
    } else if (nameOf(entry.id) !== String(entry.name)) {
      nameScreen(entry.id, String(entry.name));
      changed = true;
    }
    mark(entry.id, entry.up === true);
    return changed;
  }
  // Whether a screen is an agent's whose agent the list doesn't name connected, its launch gone or only kept.
  function isGone(id, connected) {
    return isAgent(id) && !connected[id];
  }
  // Whether an entry of the agent list is an agent's, by its id, which only an agent's screen's has.
  function isAgentEntry(entry) {
    return !!entry && typeof entry.id === 'string' && entry.id.indexOf(AGENT_ID_PREFIX) === 0;
  }
  // An entry's alias, kept only in an id's characters (ALIAS), since the hash is built from it.
  function aliasOf(entry) {
    return typeof entry.alias === 'string' && ALIAS.test(entry.alias) ? entry.alias : '';
  }
  // An entry's identity, the auth identity its agent registered as, as the dashboard names it; empty for none.
  function identityOf(entry) {
    return typeof entry.identity === 'string' ? entry.identity : '';
  }
  // An entry's namesake, what a new launch of its agent shares with the screen it takes over; empty for none.
  function namesakeOf(entry) {
    return typeof entry.namesake === 'string' ? entry.namesake : '';
  }
  // A screen's identity, as its pane carries it.
  function paneIdentity(id) {
    return panes[id].getAttribute('data-identity') || '';
  }
  // The screen a new launch of an agent takes over (relaunch): the last agent's screen of its namesake, its name and
  // identity, whose agent the list doesn't name connected, its launch gone or only kept, or null. A namesake connected
  // beside it keeps its screen, and so does one of another identity, which an agent of another identity can't take over
  // by taking its name: the new launch gets one of its own.
  function goneNamesake(namesake, connected) {
    var gone = ids.filter(function (id) {
      return isGone(id, connected) && namesakeKey(id) === namesake;
    });
    return namesake && gone.length ? gone[gone.length - 1] : null;
  }
  // The agents' screens that departed: each whose agent the list doesn't name connected, once the proxy no longer
  // keeps its launch, which it drops 10 minutes after the agent left and no page of it was open, or once a connected
  // agent's screen has its name and its identity, as after a restart the page saw while the old launch was still
  // connected. Never a shown one (isShown), which departs at a later round, once it's hidden.
  function departed(connected, kept) {
    var live = Object.create(null);
    ids.forEach(function (id) {
      var key = namesakeKey(id);
      if (key && connected[id]) live[key] = true;
    });
    return ids.filter(function (id) {
      if (!isGone(id, connected) || isShown(id)) return false;
      return !kept[id] || hasLiveNamesake(id, live);
    });
  }
  // What a screen's namesakes share, its agent's name and the name of its agent's identity, as its pane carries it
  // (Screen's namesake); empty for an agent with no name, and for a listed screen.
  function namesakeKey(id) {
    return panes[id].getAttribute('data-namesake') || '';
  }
  // Whether a connected agent's screen has a screen's name and identity (live, by namesakeKey).
  function hasLiveNamesake(id, live) {
    var key = namesakeKey(id);
    return !!key && live[key] === true;
  }
  // How an agent's screen is shown, after its name: its tooltip and its frame's title, with its identity, if any.
  function relayedTitle(name, identity) {
    return name + ', ' + RELAYED_WORDS + (identity ? IDENTITY_WORDS + identity : '');
  }
  // Whether a screen is shown: alone, on the left, or on the right in Split, or in All, its tile in or near the grid's
  // view, where its frame loads (the loader).
  function isShown(id) {
    if (layout === 'all') return near[id] === true;
    return id === first || (layout === 'split' && id === second);
  }
  // Takes a departed agent's screen out of the page (departed): its pane, whose frame unloads, closing its page's
  // socket, its tab, its menu entry, and every place the page keeps it. Nothing else moves in the page, so no other
  // frame reloads, and a picker that listed it lists it no more once it's next filled (fillPicker). Focus on any of it
  // goes to the menu's search while the menu is open, else to the current tab.
  function removeScreen(id) {
    var pane = panes[id];
    var held = [pane, tabs[id], menuItems[id]].some(function (el) { return el.contains(document.activeElement); });
    if (sizer) sizer.unobserve(pane.querySelector('.view'));
    loader.unobserve(pane);
    pane.remove();
    tabs[id].remove();
    menuItems[id].parentNode.remove();
    ids.splice(ids.indexOf(id), 1);
    [panes, tabs, menuItems, tabWidth, loaded, near].forEach(function (map) { delete map[id]; });
    if (first === id) first = PROXY_ID;
    if (second === id) second = null;
    if (held) (menuOpen() ? search : tabs[first]).focus();
  }
  // Moves a screen to another id in every place the page keeps it, where it is, so no frame moves (relaunch). Its
  // pane's picker is built afresh as it's named (nameScreen), and the others take it once they're next filled
  // (fillPicker).
  function rekey(from, to) {
    ids[ids.indexOf(from)] = to;
    [panes, tabs, menuItems, tabWidth, loaded, near].forEach(function (map) {
      if (from in map) map[to] = map[from];
      delete map[from];
    });
    [panes[to], tabs[to], menuItems[to]].forEach(function (el) { el.setAttribute('data-screen', to); });
    [tabs[to], menuItems[to]].forEach(function (link) { link.setAttribute('href', '#' + to); });
    if (first === from) first = to;
    if (second === from) second = to;
  }
  // A new launch of an agent taking over the screen of its gone namesake (goneNamesake), as after the agent restarted:
  // the screen moved to the launch's id (rekey), with the launch's name (nameScreen), and its frame on the launch's
  // pages, loaded again if it had loaded, with the path a link last gave it, as a listed screen's is when it answers
  // again.
  function relaunch(from, entry) {
    var id = entry.id;
    var url = String(entry.url);
    rekey(from, id);
    // The list names the launch whose page its frame loads now.
    panes[id].removeAttribute('data-missed');
    nameScreen(id, String(entry.name));
    var frame = frameOf(id);
    frame.setAttribute('data-url', url);
    frame.setAttribute('data-start', url);
    if (frame.getAttribute('src')) load(id, loaded[id] === undefined ? null : loaded[id]);
    else panes[id].querySelector('a.open').setAttribute('href', url);
  }
  // Gives an agent's screen a name, from text, wherever the page shows it: its tab, its menu entry, its pane's bar and
  // picker, its tooltip, and its frame's title. The other pickers take it once they're next filled (fillPicker).
  function nameScreen(id, name) {
    [tabs[id], menuItems[id], panes[id].querySelector('.pane-bar')].forEach(function (el) {
      el.querySelector('.name').textContent = name;
    });
    var title = relayedTitle(name, paneIdentity(id));
    tabs[id].setAttribute('title', title);
    frameOf(id).setAttribute('title', title);
    resetPicker(id);
  }
  // A pane's picker holding its own screen alone, selected, as the page renders one (ScreensHtml), until it's about to
  // open (fillPicker): made afresh when its screen's id or name changes.
  function resetPicker(id) {
    var picker = panes[id].querySelector('select');
    picker.textContent = '';
    addOption(picker, id, nameOf(id));
    picker.value = id;
    picker.removeAttribute('data-filled');
  }
  // Fills a pane's picker with every screen, the listed ones' options, then the agents' in their group, its own
  // selected, as it's about to open (the pickers' listeners), and only when the agent list changed the screens since
  // it was last filled (screensVersion): a page of many agents holds an option per pane until a picker opens, and an
  // agent that connects, is taken over, or departs changes no picker.
  function fillPicker(picker) {
    var version = String(screensVersion);
    if (picker.getAttribute('data-filled') === version) return;
    var own = picker.closest('.pane').getAttribute('data-screen');
    picker.textContent = '';
    ids.forEach(function (id) { addOption(picker, id, nameOf(id)); });
    picker.value = own;
    picker.setAttribute('data-filled', version);
  }
  // Once the agent list added, took over, renamed, or removed a screen (applyAgents): the pickers out of date
  // (screensVersion), the menu filtered again for its search, and the tabs measured again, which they need only then;
  // then the page rendered, or a link followed.
  function screensChanged() {
    screensVersion++;
    filterMenu();
    measureTabs();
    // A link that named an agent the page didn't have, by its screen's id or its agent's name, read again against the
    // screens there now: once each of its panes names one, which leaves nothing wanted, followed, Split and all, as if
    // the hash had named them from the start; until then kept.
    var link = wanted === null ? null : parseLink(wanted);
    if (link && wanted === null) follow(link);
    else render();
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
  // The glyph that marks an agent's screen shown through the proxy, which the stylesheet draws, hidden from a screen
  // reader, which hears the words instead.
  function relayGlyph() {
    var glyph = element('span', 'via');
    glyph.setAttribute('aria-hidden', 'true');
    return glyph;
  }
  // A new agent's tab or menu entry, as the page renders an agent's (ScreensHtml): a link to its id, the relay glyph,
  // its name, the words after it, outside the name the search matches, and its state in words, checking until it's
  // marked.
  function newLink(id, name, cls) {
    var link = element('a', cls);
    link.setAttribute('href', '#' + id);
    link.setAttribute('data-screen', id);
    link.appendChild(relayGlyph());
    link.appendChild(element('span', 'name', name));
    link.appendChild(document.createTextNode(' '));
    link.appendChild(element('span', 'sr-only', RELAYED_WORDS));
    link.appendChild(document.createTextNode(' '));
    link.appendChild(element('span', 'sr-only state', 'checking'));
    return link;
  }
  // Adds [id]'s option to [picker]: a listed screen's on the picker, an agent's in its group of agents, after the
  // listed screens', made the first time the picker needs it, unless it holds one.
  function addOption(picker, id, name) {
    if (id.indexOf(AGENT_ID_PREFIX) !== 0) {
      picker.appendChild(newOption(id, name));
      return;
    }
    var group = picker.querySelector('optgroup');
    if (!group) {
      group = picker.appendChild(element('optgroup'));
      group.setAttribute('label', RELAYED_GROUP);
    }
    group.appendChild(newOption(id, name));
  }
  // A new agent's pane, as the page renders one (ScreensHtml): its bar, with the relay glyph, its name, a picker
  // holding its own screen until it's about to open (fillPicker), and Open in a tab, and its view, holding its frame
  // with no src, which the load rule gives it the first time it shows, titled with how it's shown; the id its agent's
  // name gives, if any, which a link names it by; its agent's identity, if any; and its namesake (namesakeKey). Of
  // screen, as addScreen reads it from the agent list's entry.
  function newPane(screen) {
    var id = screen.id;
    var name = screen.name;
    var url = screen.url;
    var pane = element('section', 'pane');
    pane.setAttribute('data-screen', id);
    pane.setAttribute('data-agent', '');
    if (screen.alias) pane.setAttribute('data-alias', screen.alias);
    if (screen.identity) pane.setAttribute('data-identity', screen.identity);
    if (screen.namesake) pane.setAttribute('data-namesake', screen.namesake);
    var bar = pane.appendChild(element('div', 'pane-bar'));
    bar.appendChild(relayGlyph());
    bar.appendChild(element('span', 'name', name));
    var picker = bar.appendChild(element('select'));
    picker.setAttribute('aria-label', 'Screen in this pane');
    addOption(picker, id, name);
    var open = bar.appendChild(element('a', 'open', 'Open in a tab ↗'));
    open.setAttribute('href', url);
    open.setAttribute('target', '_blank');
    open.setAttribute('rel', 'noopener');
    var frame = pane.appendChild(element('div', 'view')).appendChild(element('iframe', 'frame'));
    frame.setAttribute('title', relayedTitle(name, screen.identity));
    frame.setAttribute('data-url', url);
    frame.setAttribute('data-start', url);
    return pane;
  }
  // Adds an agent's screen from the agent list after every screen the page has, so no frame moves: its pane last in
  // the stage, its tab last before the More button, and its entry last in the menu; the other pickers list it once
  // they're next filled (fillPicker). Built from text, never markup, since its name is the agent's, and its alias kept
  // only in an id's characters (aliasOf). The caller measures the tabs, the glyph included, and renders once for all it
  // adds (applyAgents).
  function addScreen(entry) {
    var id = entry.id;
    var name = String(entry.name);
    var identity = identityOf(entry);
    var pane = newPane({
      id: id,
      name: name,
      url: String(entry.url),
      alias: aliasOf(entry),
      identity: identity,
      namesake: namesakeOf(entry),
    });
    var tab = newLink(id, name, 'screen');
    var item = newLink(id, name, 'entry');
    tab.setAttribute('title', relayedTitle(name, identity));
    stage.appendChild(pane);
    nav.insertBefore(tab, more);
    menu.querySelector('.entries').appendChild(element('li')).appendChild(item);
    pane.querySelector('select').value = id;
    ids.push(id);
    panes[id] = pane;
    tabs[id] = tab;
    menuItems[id] = item;
    watch(id);
  }
  // Only the page checks its screens, from when it becomes the page: a copy that hands its link over shows none.
  var probingStarted = false;
  function startProbing() {
    if (probingStarted) return;
    probingStarted = true;
    document.addEventListener('visibilitychange', probeAll);
    setInterval(probeAll, PROBE_INTERVAL_MILLIS);
    probeAll();
  }

  // The tabs' widths, before the first render fits them, and again once the fonts are in, which can change them.
  measureTabs();
  if (document.fonts) document.fonts.ready.then(function () { measureTabs(); fitTabs(); });

  // The handoff. A page opened with a link asks whether a copy is open on this origin; one that is follows the link
  // and answers, and this one closes, or, where the browser won't let it, says where the link went and offers to
  // stay. With no answer within the wait, or no link, this copy is the page.
  var link = location.hash.slice(1);
  var ticket = String(Math.random()).slice(2);
  var channel = null;
  try {
    channel = new BroadcastChannel('prometheus-proxy-screens');
  } catch (e) {
    // No channel, where the browser has none or won't open one here: no handoff, and this copy is the page.
  }
  // The probes start before the link is followed, so a link whose render fails can't keep the page from checking its
  // screens or asking for the agent list, which adds the screens a link waits for (screensChanged).
  function becomeThePage() {
    isThePage = true;
    handoff.hidden = true;
    startProbing();
    follow(parseLink(link || PROXY_ID));
  }
  // A link another copy hands this one, if it's the page: followed, and answered, so that copy closes.
  function takeLink(data) {
    if (!isThePage) return;
    follow(parseLink(String(data.link)));
    channel.postMessage({ type: 'taken', id: data.id });
  }
  // The answer to this copy's own link, while it waits to hand it, once: it closes, or, where the browser won't let
  // it, shows its notice.
  function linkTaken(data) {
    if (data.id !== ticket) return;
    if (isThePage || handedOver) return;
    handedOver = true;
    window.close();
    setTimeout(function () { handoff.hidden = false; }, 100);
  }
  // Each message by its type, in an object without a prototype, so a type such as "constructor" names no handler.
  var onChannel = Object.create(null);
  onChannel.link = takeLink;
  onChannel.taken = linkTaken;
  if (channel) {
    channel.onmessage = function (evt) {
      var data = evt.data || {};
      var handle = onChannel[data.type];
      if (handle) handle(data);
    };
  }
  if (link && channel) {
    channel.postMessage({ type: 'link', link: link, id: ticket });
    setTimeout(function () { if (!handedOver) becomeThePage(); }, HANDOFF_WAIT_MILLIS);
  } else {
    becomeThePage();
  }
})();

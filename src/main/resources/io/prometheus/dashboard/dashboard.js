// The dashboards' script, which the proxy's dashboard, the agent's, and a relayed agent's page on the proxy each load
// after bar.js, the bar's script. Apart from the pages' renderers, so each stays a size a reader can hold. A handler
// for an element a page doesn't have does nothing there, so every dashboard runs the same script. Loaded from the
// page's head, deferred, so it runs once per page load, never again on a back or forward (DashboardPage.dashboardHead
// says why), and keeps one set of listeners on the body, the document, and the window, all of which outlive a swap.
//
// It reads the selection back out of the URL that hx-push-url already set, and tells the server, so the push loop
// knows whether this session wants a detail pane. It also runs the connection indicator, the check on a socket that
// has gone quiet, and the session check, the socket's pause while the proxy's screens page hides the page's pane, its
// reconnect on a page the browser shows again from its back/forward cache, the table search, the copy and scrape-now
// buttons, the column guide, the tabs' arrow keys, the tab's title, and the scrape times' conversion to the viewer's
// zone, the only things on the page that htmx does not model; everything else is htmx. The theme button is bar.js's.
//
// The page hands it five values, as JSON in its tag's data-config (DashboardScript.config): subject, the process the
// page reports on, proxy or agent, as the connection's announcements name it; home, the base of the dashboard that
// serves the page, the page's own but for a relayed agent's, whose is the proxy's; layouts, each view with a route of
// its own, by that route's segment; defaultLayout, the view served at the dashboard's base, also shown with a row
// selected; and selectionSegment, the route segment a selected row's id follows, as in <base>/agents/<id>. The ids
// and names it spells that Kotlin spells too are held to Kotlin's by DashboardScriptContractTest.
(function () {
  // The page's values, as JSON in this script's tag (DashboardScript.config).
  var cfg = JSON.parse(document.currentScript.dataset.config);
  // How long the table search waits after a keystroke before applying the filter: long enough not to push a new table
  // per letter, short enough to read as typing into a live view.
  var FILTER_DEBOUNCE_MILLIS = 250;
  // How long a copy button shows its result: long enough to notice after the click, brief enough that it reads as the
  // click's answer rather than as a state of the row.
  var COPY_MARK_MILLIS = 1500;
  // How long the page may hear nothing before it asks whether the dashboard still answers (checkQuiet): longer than the
  // default refresh, every 2 seconds.
  var QUIET_MILLIS = 10000;
  // How long the dashboard may take to answer, and the page's socket, which it asks too.
  var ANSWER_MILLIS = 4000;
  // How often the page looks how long it has heard nothing.
  var QUIET_CHECK_MILLIS = 1000;
  // How much of a plain-text refusal of a scrape-now the panel shows: the guard's are a few words, and a reverse
  // proxy's can run on.
  var REFUSAL_CHARS = 200;
  // The dashboard's base, from the socket's URL. The page's route is what follows it: matched there, rather than by
  // the URL's last segment, a base or a selected row's id named like a view can't be taken for that view.
  var base = (document.body.getAttribute('hx-ws:connect') || '').replace(/\/events$/, '');
  function route() {
    var path = window.location.pathname;
    return (path.indexOf(base) === 0 ? path.slice(base.length) : path).replace(/^\/+|\/+$/g, '');
  }
  function selectedId() {
    var prefix = cfg.selectionSegment + '/';
    var r = route();
    var id = r.indexOf(prefix) === 0 ? r.slice(prefix.length) : '';
    return id && id.indexOf('/') < 0 ? id : null;
  }
  // Each layout's name by its route; the default layout is the base itself, and a selected row's.
  function layout() {
    var r = route();
    return Object.prototype.hasOwnProperty.call(cfg.layouts, r) ? cfg.layouts[r] : cfg.defaultLayout;
  }
  // The extension's connection, which outlives its socket: each reconnect replaces connection.socket,
  // so this keeps the connection and reads the socket when it sends.
  var conn = null;
  // The count of messages this page has sent. The server stamps every frame with the count of the
  // message it rendered the frame from, so a frame stamped lower describes a page this one no longer
  // shows. Without it a row click raced the push loop: a tick rendered from the previous selection could
  // land after the click's own swap and put the previous agent back until the next frame.
  var seq = 0;
  // The page's socket while it's open, or null.
  function openSocket() {
    var s = conn && conn.socket;
    return s && s.readyState === WebSocket.OPEN ? s : null;
  }
  function announce() {
    var s = openSocket();
    // Only on an open socket. Nothing is lost by skipping: every open announces again from the URL.
    if (!s) return false;
    seq += 1;
    tellView(s);
    return true;
  }
  // Tells the server what the page shows. The URL's query carries the view's filter, the Paths or Activity table's (see
  // applyFilter), which the server applies to the table each push renders, so a reload or a shared link shows the same
  // rows.
  function tellView(s) {
    s.send(JSON.stringify({ select: selectedId(), layout: layout(), seq: seq, search: window.location.search }));
  }
  // Drops a frame rendered from an older message. The stamp is on the frame's first tag, the status
  // region, which the server writes whole; the match is anchored there, so no agent-supplied value can
  // stand in for it.
  document.body.addEventListener('htmx:ws:before:message:incoming', function (evt) {
    heard();
    var data = evt.detail.message.data;
    var m = typeof data === 'string' && /^<span[^>]*\sdata-view="(\d+)"/.exec(data);
    if ((m ? Number(m[1]) : 0) < seq) evt.preventDefault();
  });
  // The connection indicator. The extension reconnects on its own (with the backoff capped in the
  // htmx-config meta tag); this only reflects that effort so the page does not keep claiming "live"
  // while frozen. Toggled on <body> so it persists while no push can arrive to re-render the status bar,
  // and is cleared the instant the socket reopens -- the very next push then re-renders the bar in its
  // healthy state. Deliberately not set on 'htmx:ws:before:connection': that also fires for the first
  // connect on load, and reacting to it would flash the indicator red before the initial open. Nor on
  // 'htmx:ws:error', which also reports a message that failed to send or to swap while the socket stays
  // open; a failed connect always ends in 'htmx:ws:close' too.
  //
  // A hidden tab is the other exception. The extension closes the socket while the tab is hidden and
  // reopens it when the tab is shown again, which frees the session for the server. That is a pause, not
  // an outage, so a close while the tab is hidden changes nothing. An outage that begins while the tab is
  // hidden still shows: the reconnect that runs when the tab is shown fails while it is visible, or hears
  // nothing (checkQuiet).
  //
  // The same transition is spoken into the live region. The beacon reports this visually with colour
  // and a change of rhythm, neither of which reaches a screen reader; without this the page goes
  // silently stale, which is the one failure this dashboard exists to make impossible to miss.
  // Scoped to the connection and the user's own acts (a copy, a scrape-now, a theme change, a filter change) --
  // announcing every pushed counter would make the region unusable.
  var wasDown = false;
  function announceConn(up) {
    // Only transitions are news. Every failed retry closes the socket again, and rewriting the region on
    // each one would re-announce the outage every couple of seconds for as long as it lasts. Nothing to
    // say about the first successful connect either; only a recovery from a real outage.
    if (!up && !wasDown) window.dashboardBar.say('Connection to the ' + cfg.subject + ' lost. Reconnecting.');
    else if (up && wasDown) window.dashboardBar.say('Connection to the ' + cfg.subject + ' restored.');
  }
  function connected(up) {
    document.body.classList.toggle('ws-down', !up);
    announceConn(up);
    wasDown = !up;
  }
  document.body.addEventListener('htmx:ws:after:connection', function (evt) {
    conn = evt.detail.connection;
    listenAfresh();
    connected(true);
    // At once: until this message arrives, the server pushes a new session only the status bar.
    announce();
  });
  // A page that hears nothing. A host or a link that goes without closing its connections leaves the page's socket
  // open, or still connecting, for minutes, and the page would say "live" over figures that no longer change. Silence
  // alone doesn't say so: a page with nothing new is sent nothing, and its refreshes can be half a minute apart. So a
  // page that has heard nothing for QUIET_MILLIS asks twice. It asks the dashboard that serves it whether it's up, and
  // counts the connection as lost when nothing answers, or a reverse proxy answers in its place. And it tells the
  // server over its open socket what it shows, again, which the server answers with a blank message
  // (DashboardServer.readViews), so a healthy page hears from its socket at once. It goes on asking while it hears
  // nothing. When the dashboard is up, but the socket hasn't answered in ANSWER_MILLIS, or hasn't opened, the page
  // connects again: that socket is one a firewall, a VPN, or a restarted host has forgotten.
  //
  // A HEAD of /session needs no login, and doesn't count as the reader's, so a page left open doesn't keep its login
  // from going idle. Asked at cfg.home, the proxy's dashboard for a relayed agent's page, whose own /session takes no
  // HEAD. Never by a hidden tab's page or a paused one, whose socket is closed on purpose.
  //
  // Since when the page has listened: its last message, or the last time it began to, as its socket opened, or was
  // about to connect, which every retry of the extension's is too, or as its tab was shown. And when it first asked,
  // since then, or null.
  var quietSince = Date.now();
  var askedAt = null;
  var asking = false;
  function listenAfresh() {
    quietSince = Date.now();
    askedAt = null;
  }
  function heard() {
    listenAfresh();
    if (wasDown && openSocket()) connected(true);
  }
  function isQuiet() {
    return !paused && !document.hidden && Date.now() - quietSince >= QUIET_MILLIS;
  }
  function checkQuiet() {
    if (asking || !isQuiet()) return;
    asking = true;
    askSocket();
    window.dashboardBar.request(cfg.home + '/session', {
      method: 'HEAD', cache: 'no-store', redirect: 'manual', signal: window.dashboardBar.giveUpAfter(ANSWER_MILLIS)
    })
      .then(window.dashboardBar.isUp, function () { return false; })
      .then(function (up) {
        asking = false;
        // Nothing to do once the page heard something after all, was hidden or paused, or began to connect again.
        if (isQuiet()) answered(up);
      });
  }
  // Asks over the socket, if it's open, the first time only, since a server that's gone may read none of it.
  function askSocket() {
    if (askedAt !== null) return;
    askedAt = Date.now();
    var s = openSocket();
    if (s) tellView(s);
  }
  function answered(up) {
    if (!up) connected(false);
    else if (Date.now() - askedAt >= ANSWER_MILLIS) connectAgain();
  }
  // Through htmx's teardown and wiring of the page, as resume does, which drops the old socket and its listeners.
  function connectAgain() {
    listenAfresh();
    window.htmx.process(document.body, true);
  }
  document.addEventListener('visibilitychange', listenAfresh);
  setInterval(checkQuiet, QUIET_CHECK_MILLIS);
  // Whether this page may still use the dashboard, asked when its socket closes: a session that has ended, by
  // expiring, a Log out elsewhere, or a restart, gets a 401, and a reload, which the server answers with the
  // login page (bar.js's sessionEnded). Only on a page with a login, which has Log out, and one check at a time, since
  // every failed reconnect closes the socket again; with the server down, nothing happens.
  var checkingSession = false;
  function checkSession() {
    if (checkingSession || !document.getElementById('logout')) return;
    checkingSession = true;
    window.dashboardBar.request(base + '/session')
      .then(window.dashboardBar.sessionEnded, function () {
        // No answer, the server being down: nothing to do.
      })
      .then(function () { checkingSession = false; });
  }
  document.body.addEventListener('htmx:ws:close', function (evt) {
    if (paused || (hiddenSocket && evt.detail.connection.socket === hiddenSocket)) return;
    if (!document.hidden) { connected(false); checkSession(); }
  });
  // The proxy's screens page holds this page in a frame it never unloads, and tells it whether its pane is shown,
  // with {screensShown: false} or true, from this page's own origin, the screens page's; a message from any other
  // origin is ignored, and a page no screens page holds is never told. A hidden pane's page closes its socket, which
  // frees its session and, for an agent's page on the proxy, stops the agent's updates, and opens it again when
  // shown, keeping its selection, filter, and scroll. A pause, not an outage, as a hidden tab's: the page is never
  // marked down, nothing is said, and no session is asked about.
  //
  // The pause is htmx's own teardown of the page's htmx (htmx.process with force), the extension's connection with
  // it: its socket closed, open or still connecting, with the socket's listeners dropped first, so its close
  // schedules nothing; a reconnect it had scheduled cancelled; and its watch on the tab's visibility removed. So no
  // path of the extension's can reconnect a paused page. hx-ignore, for that one call, keeps htmx from wiring the
  // page again at once. A history restore, which can come to a hidden frame from the browser's Back, wires it again,
  // and its connect is cancelled at the extension's before:connection, which it fires before every connect and
  // reconnect, and honours. Shown again, the page's htmx is torn down and wired again from its attributes, and its
  // socket connects at once, as on a page's load, rather than after the extension's backoff.
  var paused = false;
  function pause() {
    if (paused) return;
    paused = true;
    conn = null;
    document.body.setAttribute('hx-ignore', '');
    try { window.htmx.process(document.body, true); } finally { document.body.removeAttribute('hx-ignore'); }
  }
  function resume() {
    if (!paused) return;
    paused = false;
    window.htmx.process(document.body, true);
  }
  // Whether the proxy's screens page holds this page, which its first screensShown message says.
  var inScreens = false;
  window.addEventListener('message', function (e) {
    if (e.origin !== location.origin || !e.data || typeof e.data.screensShown !== 'boolean') return;
    inScreens = true;
    if (e.data.screensShown) resume(); else pause();
  });
  // A Paths row's link into a tool the screens page lists carries the link the page follows to open it in that
  // tool's screen, beside this dashboard (data-screens-link, PathTableHtml). In the page, a plain click asks the page,
  // at this page's own origin, to follow it (screens.js), rather than opening a new tab; a click with a modifier key
  // or another button, or on a page no screens page holds, follows the link's href to a new tab, as every other
  // link's does.
  var MODIFIER_KEYS = ['altKey', 'ctrlKey', 'metaKey', 'shiftKey'];
  // A click that asks for a new tab or window: a button other than the main one, or a modifier key held.
  function asksForNewTab(evt) {
    return evt.button !== 0 || MODIFIER_KEYS.some(function (key) { return evt[key]; });
  }
  function screensLinkOf(evt) {
    if (!inScreens || asksForNewTab(evt)) return null;
    var link = evt.target.closest('a[data-screens-link]');
    return link ? link.getAttribute('data-screens-link') : null;
  }
  document.body.addEventListener('click', function (evt) {
    var screensLink = screensLinkOf(evt);
    if (!screensLink) return;
    evt.preventDefault();
    window.parent.postMessage({ screensLink: screensLink }, location.origin);
  });
  document.body.addEventListener('htmx:ws:before:connection', function (evt) {
    if (paused) evt.preventDefault(); else listenAfresh();
  });
  // A page the browser shows again from its back/forward cache, on a Back or Forward, without loading it again. The
  // extension closes the socket as the page is hidden (its pagehide listener, with code 1000), so the browser can keep
  // the page, and as the page is shown again opens it again only if it has closed by then (its visibilitychange
  // listener). A socket still closing, whose close the browser delivers only once the page is shown, it takes for one
  // the page meant, as 1000 is no code it reconnects on, and drops the connection, which left the page down for good.
  // So a page shown again from the cache whose socket is closing or closed connects at once, through htmx's teardown
  // and wiring of the page, as resume does, which drops the old socket's listeners first, so its close is never heard;
  // a socket the extension has opened again is left to it. Not a page the screens page has paused, whose socket stays
  // closed until its pane is shown.
  //
  // A pause, as a hidden tab's: the close of the socket the extension closed as the page was hidden, whenever it
  // comes, and the teardown's of it, mark nothing down, say nothing, and ask about no session. A close of any other
  // socket is news: a page that was down when it was hidden still says it's restored once it connects, and one whose
  // session ended meanwhile goes to the login page when its new socket is refused.
  var hiddenSocket = null;
  window.addEventListener('pagehide', function () {
    hiddenSocket = conn && conn.socket;
    // The screens page is told its frame goes to another page, which may be the browser's error page (screens.js).
    if (inScreens) window.parent.postMessage({ screensLeaving: true }, location.origin);
  });
  window.addEventListener('pageshow', function (evt) {
    var s = conn && conn.socket;
    if (evt.persisted && !paused && s && (s.readyState === WebSocket.CLOSING || s.readyState === WebSocket.CLOSED)) {
      window.htmx.process(document.body, true);
    }
  });
  // htmx 4 dispatches its history events on document, which a listener on <body> never hears.
  document.addEventListener('htmx:after:history:push', announce);
  window.addEventListener('popstate', announce);
  // The copy buttons beside the path table's paths and target URLs. One listener on <body> rather than one per
  // button, since rows come and go with the frames. The result mark is kept here, by button id, and put back on that
  // id's button after each frame, which gives the button the server's class again, until it expires.
  var mark = null;
  var markTimer = 0;
  function applyMark() {
    var btn = mark && document.getElementById(mark.id);
    if (btn) btn.classList.add(mark.cls);
  }
  function showMark(id, cls) {
    var prev = mark && document.getElementById(mark.id);
    if (prev) prev.classList.remove(mark.cls);
    mark = { id: id, cls: cls };
    applyMark();
    clearTimeout(markTimer);
    markTimer = setTimeout(function () {
      var btn = document.getElementById(id);
      if (btn) btn.classList.remove(cls);
      mark = null;
    }, COPY_MARK_MILLIS);
  }
  // The tab's title, which counts the dashboard's problems, from the status bar, which every push renders.
  function updateTitle() {
    var bar = document.getElementById('status-bar');
    var title = bar && bar.getAttribute('data-title');
    if (title && document.title !== title) document.title = title;
  }
  // The search above the Paths or Activity table. A change applies as it is typed: it goes into the URL, and the
  // socket is told, so the next frame's table is filtered. Without this script the form still works, as a plain
  // GET.
  var countDue = 0;
  var filterTimer = 0;
  function applyFilter() {
    var q = document.getElementById('filter-q');
    var problems = document.getElementById('filter-problems');
    if (!q || !problems) return;
    var params = new URLSearchParams();
    if (q.value.trim()) params.set('q', q.value.trim());
    if (problems.checked) params.set('problems', '1');
    // A space as %20, not the + URLSearchParams writes, which a link into the screens page takes for a second pane
    // when a screen's id follows it. It writes a + typed in the search as %2B, so each + it leaves is a space.
    var search = params.toString().replace(/\+/g, '%20');
    history.replaceState(history.state, '', window.location.pathname + (search ? '?' + search : ''));
    // The first frame rendered from this filter says how many rows it left.
    if (announce()) countDue = seq;
  }
  document.body.addEventListener('input', function (evt) {
    if (evt.target.id !== 'filter-q') return;
    clearTimeout(filterTimer);
    filterTimer = setTimeout(applyFilter, FILTER_DEBOUNCE_MILLIS);
  });
  // At once, and in place of a search still waiting out its debounce, which this applies too: else that would
  // announce the same filter again, and its count be said twice.
  document.body.addEventListener('change', function (evt) {
    if (evt.target.id !== 'filter-problems') return;
    clearTimeout(filterTimer);
    applyFilter();
  });
  document.body.addEventListener('submit', function (evt) {
    if (!evt.target.matches || !evt.target.matches('form.filters')) return;
    evt.preventDefault();
    clearTimeout(filterTimer);
    applyFilter();
  });
  // A row of a list the search filters, the agent's Paths list, selects with the page's filter, the query applyFilter
  // last wrote, not the one the list was drawn with. The server gives each row's link the filter it drew the list for,
  // so a reload or a copied link keeps it, but a row clicked after a search edit and before the frame drawn from it
  // still has the old one, which htmx would push and the page send back, leaving the search box above a list it no
  // longer filters. htmx fires this before it builds the request's URL, and the one it pushes, from the action.
  var FILTERED_ROW = '[data-match-count] .md-row';
  document.body.addEventListener('htmx:config:request', function (evt) {
    var ctx = evt.detail.ctx;
    var row = ctx && ctx.sourceElement;
    if (!row || !row.matches || !row.matches(FILTERED_ROW)) return;
    ctx.request.action = ctx.request.action.split('?')[0] + window.location.search;
  });
  // Spoken once per change of filter, the user's own act, as a copy's result is; never per push. Once the frame
  // shown, whose stamp the status bar carries, is one rendered from the change.
  function sayCount() {
    if (!countDue || shownBefore(countDue)) return;
    // The Paths or the Activity table, whichever the page shows.
    var table = document.querySelector('[data-match-count]');
    if (!table) return;
    countDue = 0;
    window.dashboardBar.say(table.getAttribute('data-match-count') + '.');
  }
  // Whether the frame shown was rendered from a message before [n], by the stamp its status bar carries; a page with
  // no status bar counts as one.
  function shownBefore(n) {
    var bar = document.getElementById('status-bar');
    return !bar || Number(bar.getAttribute('data-view')) < n;
  }
  document.body.addEventListener('htmx:ws:after:message:incoming', function () {
    applyMark();
    updateTitle();
    sayCount();
  });
  // navigator.clipboard exists only in a secure context, and the dashboard is usually plain http on a
  // LAN address, where it is undefined. There the copy goes through a hidden textarea and execCommand,
  // deprecated but still the only way to write the clipboard outside a secure context.
  function writeClipboard(text) {
    if (navigator.clipboard && window.isSecureContext) return navigator.clipboard.writeText(text);
    var focused = document.activeElement;
    var area = document.createElement('textarea');
    area.value = text;
    area.setAttribute('readonly', '');
    area.style.position = 'fixed';
    area.style.top = '0';
    area.style.opacity = '0';
    document.body.appendChild(area);
    area.select();
    area.setSelectionRange(0, text.length);
    var ok = false;
    try {
      ok = document.execCommand('copy');
    } catch (e) {
      // A browser that refuses the command: the copy failed.
    }
    document.body.removeChild(area);
    // Selecting the textarea took focus; hand it back so a keyboard user stays on the button.
    if (focused && focused.focus) focused.focus({ preventScroll: true });
    return ok ? Promise.resolve() : Promise.reject();
  }
  // The result goes to the live region too: the mark is an icon and a colour, which a screen reader
  // does not report. A click is the user's own act, so this speaks once per click, never per push.
  function copyFrom(btn) {
    // The id, not the element: a push can take the button away before the clipboard write settles.
    var id = btn.id;
    var path = btn.getAttribute('data-proxy-path');
    var what = path ? 'Proxy URL' : 'Target URL';
    writeClipboard(path ? proxyUrl(path) : btn.getAttribute('data-copy')).then(function () {
      showMark(id, 'copied');
      window.dashboardBar.say(what + ' copied.');
    }, function () {
      showMark(id, 'copy-failed');
      window.dashboardBar.say('Could not copy the ' + what.toLowerCase() + '.');
    });
  }
  // Scrape now: a path's Scrape button has the server scrape it at once, and the result shows in the panel above the
  // Paths view's table or list. A request of the script's own, not hx-post: a frame can take the button's row out of
  // the page, which would drop a request its button made. The panel is outside every pushed region, so a push
  // never clears a result. The request is bar.js's, with the header htmx sends, which the route requires, so no
  // page on another site can make the server scrape. Closing the panel hands focus back to the button that filled it.
  //
  // Each request is numbered, and closing the panel counts as one, so only the latest request's answer shows: a
  // slow scrape's, after a later click's or a close, is dropped, never written over the later result, or into the
  // closed panel, and said. The panel has its close button in every state, the scrape in flight's, a refusal's, and
  // no answer's included.
  var scrapedFrom = null;
  var scrapeSeq = 0;
  function scrapeNow(btn) {
    var panel = document.getElementById('scrape-result');
    if (!panel) return;
    // The path is in the button's id, after the prefix.
    var path = btn.id.slice('scrape-path-'.length);
    scrapeSeq += 1;
    var mine = scrapeSeq;
    scrapedFrom = btn.id;
    panel.hidden = false;
    showScrapeNotice(panel, path, false, 'scraping…');
    var url = panel.getAttribute('data-scrape-url') + '?path=' + encodeURIComponent(path);
    window.dashboardBar.request(url, { method: 'POST' })
      .then(function (response) {
        if (mine !== scrapeSeq) return null;
        // A session that has ended: the reload brings the login page.
        if (window.dashboardBar.sessionEnded(response)) return null;
        return response.text().then(function (body) { return { response: response, body: body }; });
      })
      .then(function (answer) {
        if (answer && mine === scrapeSeq) showScrapeAnswer(panel, path, answer.response, answer.body);
      }, function () {
        if (mine === scrapeSeq) refuseScrape(panel, path, 'no answer from the ' + cfg.subject);
      });
  }
  // The route's answer: its result, which ScrapeNowHtml renders, as it is, and said from its heading; anything
  // else, a refusal the guard answers in plain text or a reverse proxy's error page, in words, its status and, from
  // plain text, its start.
  function showScrapeAnswer(panel, path, response, body) {
    var result = scrapeResultOf(response, body);
    if (result) {
      panel.replaceChildren(result);
      window.dashboardBar.say(result.querySelector('[data-say]').getAttribute('data-say'));
      return;
    }
    var plain = /^text\/plain/i.test(response.headers.get('Content-Type') || '');
    var reason = plain && body.trim() ? body.trim().slice(0, REFUSAL_CHARS) : response.statusText;
    refuseScrape(panel, path, (response.status + ' ' + reason).trim());
  }
  // The route's result, parsed inert in a template, which runs and loads nothing, or null for an answer that isn't
  // one. Only an HTML fragment whose one element starts with a heading the page can say reaches the panel as
  // markup, so an error page an answer brings, its styles included, never does.
  function scrapeResultOf(response, body) {
    if (!/^text\/html/i.test(response.headers.get('Content-Type') || '')) return null;
    var root = onlyElementOf(body);
    return root && isScrapeResult(root) ? root : null;
  }
  // The one element of the markup [body], parsed inert in a template, or null for markup of none or more than one.
  function onlyElementOf(body) {
    var parsed = document.createElement('template');
    parsed.innerHTML = body;
    return parsed.content.children.length === 1 ? parsed.content.firstElementChild : null;
  }
  // Whether [root] is a result as ScrapeNowHtml renders it: a div whose first child is a heading the page can say.
  function isScrapeResult(root) {
    var head = root.firstElementChild;
    return root.tagName === 'DIV' && !!head && head.matches('div.sr-head[data-say]');
  }
  function refuseScrape(panel, path, reason) {
    showScrapeNotice(panel, path, true, reason);
    window.dashboardBar.say('Not scraped: /' + path + ', ' + reason + '.');
  }
  // A heading of the script's own, laid out as a result's (ScrapeNowHtml), "not scraped" first for a refusal, with
  // the result's close button; built as text, so nothing an answer holds reaches the page as markup.
  function showScrapeNotice(panel, path, refused, text) {
    var head = document.createElement('div');
    head.className = 'sr-head';
    if (refused) head.appendChild(textSpan('tag crit', 'not scraped'));
    head.appendChild(textSpan('sr-path', '/' + path));
    head.appendChild(textSpan(refused ? '' : 'dim', text));
    var close = document.createElement('button');
    close.type = 'button';
    close.className = 'close';
    close.setAttribute('aria-label', 'Close the scrape result');
    close.title = 'Close';
    head.appendChild(close);
    panel.replaceChildren(head);
  }
  function textSpan(cls, text) {
    var span = document.createElement('span');
    if (cls) span.className = cls;
    span.textContent = text;
    return span;
  }
  function closeScrapeResult(panel) {
    scrapeSeq += 1;
    panel.hidden = true;
    panel.textContent = '';
    var btn = scrapedFrom && document.getElementById(scrapedFrom);
    if (btn) btn.focus();
  }
  // The column guide under the search, which its button opens and closes. Outside every pushed region, so it stays
  // open as the table updates; the page renders it closed, so it starts closed on each load. Closing it from inside,
  // with its close button or Escape, hands focus back to its button.
  var GUIDE_ID = 'column-guide';
  var GUIDE_TOGGLE_ID = 'column-guide-toggle';
  function guideOpen() {
    var guide = document.getElementById(GUIDE_ID);
    return !!guide && !guide.hidden;
  }
  function showGuide(open) {
    var guide = document.getElementById(GUIDE_ID);
    var toggle = document.getElementById(GUIDE_TOGGLE_ID);
    if (!guide || !toggle) return;
    guide.hidden = !open;
    toggle.setAttribute('aria-expanded', open ? 'true' : 'false');
  }
  function closeGuide() {
    showGuide(false);
    var toggle = document.getElementById(GUIDE_TOGGLE_ID);
    if (toggle) toggle.focus();
  }
  // One listener on <body> for every button in the table, the result panel, and the column guide, since the table's
  // rows come and go with the frames.
  document.body.addEventListener('click', function (evt) {
    if (!evt.target.closest) return;
    var copy = evt.target.closest('button.copy');
    var scrape = evt.target.closest('button.scrape-now');
    var panel = evt.target.closest('#scrape-result');
    var guide = evt.target.closest('#' + GUIDE_ID);
    if (copy) copyFrom(copy);
    else if (scrape) scrapeNow(scrape);
    else if (evt.target.closest('#' + GUIDE_TOGGLE_ID)) showGuide(!guideOpen());
    else if (panel && evt.target.closest('button.close')) closeScrapeResult(panel);
    else if (guide && evt.target.closest('button.close')) closeGuide();
  });
  // The tabs. Left and Right open the view before or after the current one, wrapping at the ends, from anywhere on
  // the page: not only from a focused tab, since a click on a tab loads a page whose focus is on <body>, and Safari
  // never focuses a link on a click or a Tab. Not while typing (bar.js's typingIn), so the arrows still move the caret
  // in the search, though from the Problems only checkbox they open a view, nor in a focused region that scrolls
  // sideways (scrollsSideways), which the arrows scroll. A bare key only: Alt+Left is the browser's Back, and a held
  // key would start a page load per repeat. On <body>, as the other listeners are: a back or forward swaps a new nav
  // in.
  var TAB_FOCUS_KEY = cfg.subject + '-dashboard-tab-focus';
  var TABS = '#layout-nav a';
  // Whether el is a region the arrow keys scroll sideways: one whose content is wider than it, as a table's scroller
  // or a Scrape now result's excerpt can be, and that scrolls it rather than clipping or showing it. Firefox, and
  // Chrome since 130, put such a region in the Tab order when nothing in it takes focus, so a keyboard user can scroll
  // it; opening another view from it would leave them no way to, and lose a Scrape now result besides. An element
  // that cuts its text, as a name too long for the bar, doesn't scroll, so the arrows still open a view from it.
  function scrollsSideways(el) {
    if (el === document.body || el.scrollWidth <= el.clientWidth) return false;
    var overflow = window.getComputedStyle(el).overflowX;
    return overflow === 'auto' || overflow === 'scroll';
  }
  document.body.addEventListener('keydown', function (evt) {
    // Escape closes an open column guide from anywhere but a field being typed in, where it still clears the search.
    // Not only from inside the guide or its button: Safari doesn't focus a button it clicks, so after opening the
    // guide with the mouse, focus is on <body>.
    if (evt.key === 'Escape') {
      if (guideOpen() && !window.dashboardBar.typingIn(evt.target)) closeGuide();
      return;
    }
    if (evt.key !== 'ArrowLeft' && evt.key !== 'ArrowRight') return;
    if (evt.altKey || evt.ctrlKey || evt.metaKey || evt.shiftKey || evt.repeat || !evt.target.closest) return;
    if (window.dashboardBar.typingIn(evt.target)) return;
    if (scrollsSideways(evt.target)) return;
    // From the focused tab when one is, else from the current view's.
    var focusedTab = evt.target.closest(TABS);
    var from = focusedTab || document.querySelector(TABS + '[aria-current="page"]');
    if (!from) return;
    var tabs = Array.prototype.slice.call(document.querySelectorAll(TABS));
    var step = evt.key === 'ArrowRight' ? 1 : -1;
    var next = tabs[(tabs.indexOf(from) + step + tabs.length) % tabs.length];
    evt.preventDefault();
    // A keyboard user on a tab keeps their place: the page that opens focuses its own tab (below). Storage can throw
    // (a sandboxed frame, storage turned off); the view still opens, without the focus.
    if (focusedTab) {
      try {
        sessionStorage.setItem(TAB_FOCUS_KEY, next.pathname);
      } catch (e) {
        // Storage refused: the view opens without the focus.
      }
    }
    window.location.assign(next.href);
  });
  // A page an arrow opened focuses its own tab. Only the page the arrow named: a load that failed leaves the key
  // behind, and the next page this browser tab opens may be another view, which no arrow asked to focus.
  (function () {
    var arrowedTo = null;
    try {
      arrowedTo = sessionStorage.getItem(TAB_FOCUS_KEY);
      sessionStorage.removeItem(TAB_FOCUS_KEY);
    } catch (e) {
      // Storage refused: no arrow can have named this page.
    }
    var current = arrowedTo === window.location.pathname &&
      document.querySelector(TABS + '[aria-current="page"]');
    if (current) current.focus({ focusVisible: true });
  })();
  // A path's proxy URL, the one to curl to check it through the proxy: the host this page was opened at, which the
  // proxy can't know, and the port Prometheus scrapes, which is plain HTTP. An IPv6 host keeps its brackets.
  function proxyUrl(path) {
    return 'http://' + window.location.hostname + ':' + document.body.getAttribute('data-scrape-port') + path;
  }
  // Scrape times arrive as <time datetime="...Z"> showing the server's zone, and are shown in the viewer's, the
  // zone Grafana uses, so a failure here and the spike it caused there read the same clock. Every frame and row
  // click is converted in its fragment before htmx swaps it in, so no frame shows the server's zone first. The
  // title gives the date and the zone's name, which the column has no room for.
  function pad(n) {
    return (n < 10 ? '0' : '') + n;
  }
  function localTimes(root) {
    root.querySelectorAll('time[datetime]').forEach(function (el) {
      var at = new Date(el.getAttribute('datetime'));
      if (isNaN(at.getTime())) return;
      el.textContent = pad(at.getHours()) + ':' + pad(at.getMinutes()) + ':' + pad(at.getSeconds());
      el.title = at.toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'long' });
    });
  }
  localTimes(document);
  document.addEventListener('htmx:before:swap', function (evt) {
    (evt.detail.tasks || []).forEach(function (task) {
      if (task.fragment) localTimes(task.fragment);
    });
  });
})();

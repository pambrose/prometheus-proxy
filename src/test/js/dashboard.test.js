// The dashboards' script, dashboard.js, run in jsdom: the count of the messages a page sends, and the frames it drops
// as stamped below it, by the stamp on a frame's first tag alone, so no agent-supplied value in a frame can stand in
// for it; and what it does once it hears nothing: it calls the connection lost only when its dashboard doesn't answer,
// and connects again when its socket alone doesn't. DashboardScriptTest checks the rest of it as source text.
'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const { CONFIGS, HANGS, ORIGIN, openPage, settle, withPage } = require('./page');

// A pushed frame, its status region first, stamped with view, as ProxyDashboardHtml renders one; rest after it.
function frame(view, rest = '') {
  return `<span class="bar-right" id="status-bar" hx-swap-oob="true" data-view="${view}"></span>${rest}`;
}

// Runs check on the proxy's dashboard at /dashboard/agents/a1?q=orders, its socket at /dashboard/events, connected,
// with what it sent, and its socket, which answers the page's last message, sent again, with a blank one, as the server
// does (DashboardServer.readViews), until a test has it dead. home is where the page's config says its dashboard is.
// Its htmx drops the page's connection as the page has it, and unless it's told to ignore the page, as for a pause,
// begins another, counted in reconnects, as the WebSocket extension does, which a test ends (connect).
async function withConnectedPage(check, home = CONFIGS.proxyDashboard.home) {
  const page = openPage({
    pathAndHash: '/dashboard/agents/a1?q=orders',
    body: '<body hx-ws:connect="/dashboard/events"><div id="conn-announce" role="status" aria-live="polite"></div></body>',
    script: 'dashboard.js',
    config: { ...CONFIGS.proxyDashboard, home },
  });
  page.reconnects = 0;
  const sent = [];
  const socket = {
    readyState: page.window.WebSocket.OPEN,
    dead: false,
    send(message) {
      const again = JSON.stringify(sent.at(-1)) === message;
      sent.push(JSON.parse(message));
      if (again && !socket.dead) queueMicrotask(() => assert.equal(drops(page, ' '), true));
    },
  };
  let connection = true;
  page.window.htmx = {
    process(body) {
      if (connection) fire(page, 'close', socket);
      connection = !body.hasAttribute('hx-ignore');
      if (!connection) return;
      page.reconnects += 1;
      connecting(page, socket);
    },
  };
  connect(page, socket);
  await settle();
  await withPage(page, () => check(page, sent, socket));
}

// Fires the extension's event name of the page's connection, over socket.
function fire(page, name, socket) {
  page.document.body.dispatchEvent(
    new page.window.CustomEvent(`htmx:ws:${name}`, { detail: { connection: { socket } }, cancelable: true }));
}

// Tells the page its connection is about to connect, as the extension does before its first try and each retry.
function connecting(page, socket) {
  socket.readyState = page.window.WebSocket.CONNECTING;
  fire(page, 'before:connection', socket);
}

// Tells the page its socket is open, as the extension does.
function connect(page, socket) {
  socket.readyState = page.window.WebSocket.OPEN;
  fire(page, 'after:connection', socket);
}

// Tells the page whether its pane is shown, as the proxy's screens page does, which pauses a hidden pane's page.
function tellShown(page, shown) {
  page.window.dispatchEvent(
    new page.window.MessageEvent('message', { data: { screensShown: shown }, origin: ORIGIN }));
}

// Has the page's tab be hidden, or shown, as hidden.
function setHidden(page, hidden) {
  Object.defineProperty(page.document, 'hidden', { configurable: true, get: () => hidden });
  page.document.dispatchEvent(new page.window.Event('visibilitychange'));
}

// What the page shows of its connection, and what it last said of it.
function connection(page) {
  return {
    down: page.document.body.classList.contains('ws-down'),
    said: page.document.getElementById('conn-announce').textContent,
  };
}

const LIVE = { down: false, said: '' };
const LOST = { down: true, said: 'Connection to the proxy lost. Reconnecting.' };
const RESTORED = { down: false, said: 'Connection to the proxy restored.' };

// Whether the page drops data, a message its socket brought.
function drops(page, data) {
  const evt = new page.window.CustomEvent('htmx:ws:before:message:incoming', {
    detail: { message: { data } },
    cancelable: true,
  });
  page.document.body.dispatchEvent(evt);
  return evt.defaultPrevented;
}

test('a page should number each message it sends, with its selection, view, and filter', async () => {
  await withConnectedPage((page, sent) => {
    assert.deepEqual(sent, [{ select: 'a1', layout: 'AGENT', seq: 1, search: '?q=orders' }]);
    page.window.history.pushState(null, '', '/dashboard/paths');
    page.window.dispatchEvent(new page.window.PopStateEvent('popstate'));
    assert.deepEqual(sent[1], { select: null, layout: 'PATH', seq: 2, search: '' });
  });
});

test('a frame stamped below the page\'s count should be dropped, by the stamp on its first tag alone', async () => {
  await withConnectedPage((page) => {
    // The page has sent message 1.
    assert.equal(drops(page, frame(0)), true);
    assert.equal(drops(page, frame(1)), false);
    assert.equal(drops(page, frame(2)), false);
    // An agent's value later in the frame, or in the status region's own attributes, escaped as the server writes
    // it, can't stand in for the stamp, which is the server's.
    assert.equal(drops(page, frame(0, '<td data-view="9">orders</td>')), true);
    const forged = '<span class="bar-right" id="status-bar" title="x&quot; data-view=&quot;9" data-view="0"></span>';
    assert.equal(drops(page, forged), true);
    // A frame whose first tag has no stamp counts as stamped 0, whatever a later tag holds.
    assert.equal(drops(page, '<div id="detail"><span data-view="9"></span></div>'), true);
    // Once the page sends another message, the frames rendered from the first are dropped.
    page.window.dispatchEvent(new page.window.PopStateEvent('popstate'));
    assert.equal(drops(page, frame(1)), true);
    assert.equal(drops(page, frame(2)), false);
  });
});

// ==================== A page that hears nothing ====================

test('a page that hears nothing should ask its dashboard and its socket, and stay live when both answer', async () => {
  await withConnectedPage(async (page, sent) => {
    await page.elapse(9);
    assert.deepEqual(page.requests, []);
    await page.elapse(1);
    assert.equal(page.requests.length, 1);
    const [request] = page.requests;
    assert.equal(request.url, '/dashboard/session');
    assert.equal(request.method, 'HEAD');
    assert.equal(request.cache, 'no-store');
    // A reverse proxy's redirect to a login isn't followed.
    assert.equal(request.redirect, 'manual');
    // What the page shows, told again over the quiet socket, under the same count, so no frame is dropped for it.
    assert.equal(sent.length, 2);
    assert.deepEqual(sent[1], sent[0]);
    // Asked again only once it has been quiet as long again.
    await page.elapse(9);
    assert.equal(page.requests.length, 1);
    await page.elapse(1);
    assert.equal(page.requests.length, 2);
    // A message, even one that's dropped, is a sign of life.
    await page.elapse(9);
    drops(page, frame(0));
    await page.elapse(9);
    assert.equal(page.requests.length, 2);
    // As quiet for as long as it may be.
    await page.elapse(60);
    assert.deepEqual(connection(page), LIVE);
    assert.equal(page.reconnects, 0);
  });
});

test('a quiet page should say the connection is lost when nothing answers, or a reverse proxy does', async () => {
  // What a stopped proxy's host gives, and a reverse proxy for a dashboard that doesn't answer it.
  for (const status of [null, 502, 503, 504]) {
    await withConnectedPage(async (page, sent, socket) => {
      socket.dead = true;
      page.setStatus(() => status);
      await page.elapse(10);
      assert.deepEqual(connection(page), LOST, status);
      // It goes on asking, and connects again, once, when it's answered.
      await page.elapse(3);
      assert.equal(page.requests.length, 4);
      // The view told again once, not each time, to a server that may read none of it.
      assert.equal(sent.length, 2);
      assert.equal(page.reconnects, 0);
      page.setStatus(() => 200);
      await page.elapse(1);
      assert.equal(page.reconnects, 1);
      assert.deepEqual(connection(page), LOST);
      socket.dead = false;
      connect(page, socket);
      assert.deepEqual(connection(page), RESTORED);
      await page.elapse(30);
      assert.equal(page.reconnects, 1);
      assert.deepEqual(connection(page), RESTORED);
    });
  }
  // The dashboard's own answers, a login that ended among them, which the socket's close is for.
  for (const status of [204, 401, 403, 404, 500]) {
    await withConnectedPage(async (page) => {
      page.setStatus(() => status);
      await page.elapse(25);
      assert.deepEqual(connection(page), LIVE, status);
      assert.equal(page.reconnects, 0);
    });
  }
});

test('a page whose dashboard takes its question and never answers should say so within 15 seconds', async () => {
  await withConnectedPage(async (page, sent, socket) => {
    socket.dead = true;
    page.setStatus(() => HANGS);
    await page.elapse(13);
    assert.deepEqual(connection(page), LIVE);
    // One question at a time.
    assert.equal(page.requests.length, 1);
    await page.elapse(1);
    assert.deepEqual(connection(page), LOST);
    // It goes on asking, and connects again at the first answer.
    await page.elapse(7);
    assert.equal(page.requests.length, 3);
    assert.equal(page.reconnects, 0);
    page.setStatus(() => 204);
    await page.elapse(1);
    assert.equal(page.reconnects, 1);
  });
});

test('a page whose socket alone is dead should connect again, and say so', async () => {
  // As one a firewall has forgotten is, which drops its packets and passes a new connection's.
  await withConnectedPage(async (page, sent, socket) => {
    socket.dead = true;
    await page.elapse(13);
    assert.deepEqual(connection(page), LIVE);
    assert.equal(page.reconnects, 0);
    await page.elapse(1);
    assert.equal(page.reconnects, 1);
    assert.deepEqual(connection(page), LOST);
    socket.dead = false;
    connect(page, socket);
    await page.elapse(30);
    assert.equal(page.reconnects, 1);
    assert.deepEqual(connection(page), RESTORED);
  });
});

test('a message should show the connection live again over the same socket', async () => {
  await withConnectedPage(async (page, sent, socket) => {
    socket.dead = true;
    page.setStatus(() => null);
    await page.elapse(10);
    assert.deepEqual(connection(page), LOST);
    assert.equal(drops(page, frame(1)), false);
    assert.deepEqual(connection(page), RESTORED);
    assert.equal(page.reconnects, 0);
    // But not one that came before the socket closed.
    socket.readyState = page.window.WebSocket.CLOSED;
    fire(page, 'close', socket);
    drops(page, frame(1));
    assert.deepEqual(connection(page), LOST);
  });
});

test('a page shown in an outage, its new socket never opening, should say so as one already open does', async () => {
  // Shown as its browser tab, whose socket the extension closed as it was hidden, or as its pane on the screens page.
  const tab = {
    hide(page, socket) { setHidden(page, true); socket.readyState = page.window.WebSocket.CLOSED; },
    // The extension connects as the tab is shown, with no event of its own.
    show(page, socket) { socket.readyState = page.window.WebSocket.CONNECTING; setHidden(page, false); },
  };
  const pane = { hide(page) { tellShown(page, false); }, show(page) { tellShown(page, true); } };
  for (const way of [tab, pane]) {
    await withConnectedPage(async (page, sent, socket) => {
      page.setStatus(() => HANGS);
      way.hide(page, socket);
      // Hidden for longer than it may hear nothing.
      await page.elapse(60);
      assert.deepEqual(page.requests, []);
      way.show(page, socket);
      const connects = page.reconnects;
      await page.elapse(9);
      assert.deepEqual(page.requests, []);
      await page.elapse(4);
      assert.deepEqual(connection(page), LIVE);
      await page.elapse(1);
      assert.deepEqual(connection(page), LOST);
      // Nothing sent over a socket that isn't open.
      assert.equal(sent.length, 1);
      // The host is back, which a socket that began to connect before then may not hear of for a minute.
      page.setStatus(() => 204);
      await page.elapse(5);
      assert.equal(page.reconnects, connects + 1);
      connect(page, socket);
      assert.deepEqual(connection(page), RESTORED);
    });
  }
});

test('a page whose socket closes should leave it to the extension\'s tries, and ask nothing meanwhile', async () => {
  await withConnectedPage(async (page, sent, socket) => {
    page.setStatus(() => 503);
    for (let tries = 0; tries < 15; tries += 1) {
      fire(page, 'close', socket);
      connecting(page, socket);
      await page.elapse(2);
    }
    assert.deepEqual(page.requests, []);
    assert.equal(page.reconnects, 0);
    assert.deepEqual(connection(page), LOST);
  });
});

test('a hidden page, or a paused one, should ask nothing and say nothing', async () => {
  await withConnectedPage(async (page, sent, socket) => {
    socket.dead = true;
    page.setStatus(() => null);
    setHidden(page, true);
    await page.elapse(30);
    assert.deepEqual(page.requests, []);
    // Hidden while it waits for the answer.
    setHidden(page, false);
    await page.elapse(9);
    page.setStatus(() => { setHidden(page, true); return null; });
    await page.elapse(1);
    assert.equal(page.requests.length, 1);
    assert.deepEqual(connection(page), LIVE);
    // Shown, but in a pane the screens page hides.
    setHidden(page, false);
    tellShown(page, false);
    await page.elapse(30);
    assert.equal(page.requests.length, 1);
    assert.deepEqual(connection(page), LIVE);
  });
});

test('a page in the screens page should tell it as it leaves for another, and one on its own nobody', async () => {
  for (const framed of [true, false]) {
    await withConnectedPage(async (page) => {
      if (framed) tellShown(page, true);
      // A window with no parent is its own.
      const told = [];
      page.window.addEventListener('message', ({ data }) => told.push(data));
      page.window.dispatchEvent(new page.window.Event('pagehide'));
      await settle();
      assert.deepEqual(told.map((data) => data.screensLeaving), framed ? [true] : []);
    });
  }
});

test('a page should ask at its config\'s home, the proxy\'s dashboard for a relayed agent\'s page', async () => {
  await withConnectedPage(async (page) => {
    await page.elapse(10);
    assert.deepEqual(page.requests.map(({ url }) => url), ['/ops/session']);
  }, '/ops');
});

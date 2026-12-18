// The dashboards' script, dashboard.js, run in jsdom: the count of the messages a page sends, and the frames it drops
// as stamped below it, by the stamp on a frame's first tag alone, so no agent-supplied value in a frame can stand in
// for it. DashboardScriptTest checks the rest of it as source text.
'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const { CONFIGS, openPage, settle, withPage } = require('./page');

// A pushed frame, its status region first, stamped with view, as ProxyDashboardHtml renders one; rest after it.
function frame(view, rest = '') {
  return `<span class="bar-right" id="status-bar" hx-swap-oob="true" data-view="${view}"></span>${rest}`;
}

// Runs check on the proxy's dashboard at /dashboard/agents/a1?q=orders, its socket at /dashboard/events, connected,
// with what it sent.
async function withConnectedPage(check) {
  const page = openPage({
    pathAndHash: '/dashboard/agents/a1?q=orders',
    body: '<body hx-ws:connect="/dashboard/events"><div id="conn-announce" role="status" aria-live="polite"></div></body>',
    script: 'dashboard.js',
    config: CONFIGS.proxyDashboard,
  });
  const sent = [];
  const socket = { readyState: page.window.WebSocket.OPEN, send: (message) => sent.push(JSON.parse(message)) };
  page.document.body.dispatchEvent(
    new page.window.CustomEvent('htmx:ws:after:connection', { detail: { connection: { socket } } }));
  await settle();
  await withPage(page, () => check(page, sent));
}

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

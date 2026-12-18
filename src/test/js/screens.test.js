// The screens page's script, screens.js, run in jsdom: where a link's path loads a screen's frame (pathUrl), the agent
// list's screens (applyAgents), and the rule that a gone agent's screen departs, but never while it's shown
// (departed, isShown). ScreensScriptTest and AgentScreensScriptTest check the rest of it as source text.
'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const { ORIGIN, agentEntry, openScreens } = require('./page');

const GRAFANA = { id: 'grafana', name: 'Grafana', url: 'http://grafana.example:3000/', start: '/d/abc' };
const KIBANA = { id: 'kibana', name: 'Kibana', url: 'http://kibana.example/app', start: '' };

// The orders agent's first launch and the one after its restart, of one name and identity.
const ORDERS = { launch: 'L1', title: 'orders', alias: 'orders', identity: 'team-a', identityName: 'team-a' };
const ORDERS_AGAIN = { ...ORDERS, launch: 'L2' };

// Opens the page, runs check on it, and closes it, its timers with it, failing on any error a script reported.
async function withScreens(hash, options, agents, check) {
  const page = await openScreens(hash, options, agents);
  try {
    await check(page);
    assert.deepEqual(page.errors, []);
  } finally {
    page.close();
  }
}

function paneOf(page, id) {
  return page.document.querySelector(`section.pane[data-screen="${id}"]`);
}

function tabOf(page, id) {
  return page.document.querySelector(`#screen-nav a.screen[data-screen="${id}"]`);
}

function entryOf(page, id) {
  return page.document.querySelector(`#screens-menu a.entry[data-screen="${id}"]`);
}

// The src the page gave a screen's frame, and the Open in a tab link it set beside it, which follows it.
function loadedUrl(page, id) {
  const pane = paneOf(page, id);
  const src = pane.querySelector('iframe').getAttribute('src');
  assert.equal(pane.querySelector('a.open').getAttribute('href'), src);
  return src;
}

// The ids of the screens in the order the page has them: the panes', the tabs', and the menu's, which agree.
function screenIds(page) {
  const ids = (selector) => Array.from(page.document.querySelectorAll(selector), (el) => el.getAttribute('data-screen'));
  const panes = ids('#stage > section.pane');
  assert.deepEqual(ids('#screen-nav > a.screen'), panes);
  assert.deepEqual(ids('#screens-menu .entries > li > a.entry'), panes);
  return panes;
}

function isDown(page, id) {
  const tab = tabOf(page, id);
  const down = tab.classList.contains('down');
  assert.equal(tab.querySelector('.state').textContent, down ? 'not answering' : 'up');
  return down;
}

// ==================== pathUrl ====================

test('a link\'s path at a root mount should load the proxy\'s own site, whatever slashes it starts with', async () => {
  // At a root mount the proxy's url is /, so a path kept whole would join to //evil.example, which a browser reads as
  // another site, as it does /\evil.example.
  for (const path of ['/evil.example', '\\evil.example', '\\/evil.example', '//\\evil.example']) {
    await withScreens(`#proxy/${path}`, {}, [], (page) => {
      const src = loadedUrl(page, 'proxy');
      assert.equal(src, '/evil.example', path);
      assert.equal(new URL(src, page.window.location.href).origin, ORIGIN, path);
    });
  }
  // A query alone follows the url, /, with no slash added.
  await withScreens('#proxy/?q=orders', {}, [], (page) => {
    assert.equal(loadedUrl(page, 'proxy'), '/?q=orders');
  });
});

test('a link\'s path should join its screen\'s url with one slash, and a query or fragment alone with none', async () => {
  // A query alone with no slash, since the dashboards don't take /dashboard/ for /dashboard; a fragment alone with none,
  // since a tool that routes by its fragment doesn't take /app/#/ for /app#/; and an empty path the url itself.
  const links = {
    'proxy/agents/a1': ['proxy', '/dashboard/agents/a1'],
    'proxy/?q=orders': ['proxy', '/dashboard?q=orders'],
    'grafana/d/xyz': ['grafana', 'http://grafana.example:3000/d/xyz'],
    'grafana/?orgId=1': ['grafana', 'http://grafana.example:3000/?orgId=1'],
    'kibana/#/discover': ['kibana', 'http://kibana.example/app#/discover'],
    'kibana/': ['kibana', 'http://kibana.example/app'],
  };
  for (const [link, [id, url]] of Object.entries(links)) {
    await withScreens(`#${link}`, { routeBase: '/dashboard', screens: [GRAFANA, KIBANA] }, [], (page) => {
      assert.equal(loadedUrl(page, id), url, link);
      assert.equal(page.window.location.hash, `#${link}`);
    });
  }
});

test('a bare id should load its screen\'s start, joined by the page', async () => {
  await withScreens('#grafana', { routeBase: '/dashboard', screens: [GRAFANA] }, [], (page) => {
    assert.equal(loadedUrl(page, 'grafana'), 'http://grafana.example:3000/d/abc');
    assert.equal(paneOf(page, 'proxy').querySelector('iframe').getAttribute('src'), null);
  });
});

// ==================== applyAgents ====================

test('a connected agent should get a screen after every other, built from its name as text', async () => {
  const name = '<img src="x" onerror="window.pwned = true">';
  const agents = [
    agentEntry({ ...ORDERS, title: name }),
    // Gone before the page had it, its launch only kept: no screen.
    agentEntry({ launch: 'K1', title: 'kept', alias: 'kept', connected: false, up: false }),
  ];
  await withScreens('#proxy', { screens: [GRAFANA], agentScreens: true }, agents, async (page) => {
    assert.deepEqual(screenIds(page), ['proxy', 'grafana', 'agent.L1']);
    // Before the More button, the tabs' last item.
    assert.equal(tabOf(page, 'agent.L1').nextElementSibling.id, 'screens-more');
    for (const el of [tabOf(page, 'agent.L1'), entryOf(page, 'agent.L1'), paneOf(page, 'agent.L1')]) {
      assert.equal(el.querySelector('.name').textContent, name);
    }
    assert.equal(page.document.querySelector('img'), null);
    assert.equal(page.window.pwned, undefined);
    assert.equal(tabOf(page, 'agent.L1').getAttribute('title'), `${name}, through the proxy, identity team-a`);

    const pane = paneOf(page, 'agent.L1');
    assert.equal(pane.getAttribute('data-alias'), 'orders');
    assert.equal(pane.getAttribute('data-identity'), 'team-a');
    assert.equal(pane.hasAttribute('data-agent'), true);
    assert.equal(pane.querySelector('iframe').getAttribute('data-url'), '/agent-dashboard/L1');
    // Its frame loads the first time it shows, by its agent's name.
    assert.equal(pane.querySelector('iframe').getAttribute('src'), null);
    assert.equal(isDown(page, 'agent.L1'), false);
    await page.go('#orders');
    assert.equal(loadedUrl(page, 'agent.L1'), '/agent-dashboard/L1');

    // Listed again, it's added no second time.
    await page.round();
    assert.deepEqual(screenIds(page), ['proxy', 'grafana', 'agent.L1']);
  });
});

test('an entry whose id isn\'t an agent\'s should change no screen', async () => {
  const agents = [
    { id: 'proxy', name: 'not the proxy', url: '/elsewhere', up: false, connected: true },
    { id: 'grafana', name: 'not Grafana', url: '/elsewhere', up: false, connected: true },
    { id: 'all', name: 'all', url: '/elsewhere', up: true, connected: true },
    null,
    { id: 7, name: 'seven', url: '/elsewhere', up: true, connected: true },
  ];
  await withScreens('#proxy', { screens: [GRAFANA], agentScreens: true }, agents, (page) => {
    assert.deepEqual(screenIds(page), ['proxy', 'grafana']);
    assert.equal(tabOf(page, 'proxy').querySelector('.name').textContent, 'proxy');
    assert.equal(tabOf(page, 'grafana').querySelector('.name').textContent, 'Grafana');
    // Both answered their probes, and no entry marked them down.
    assert.equal(isDown(page, 'proxy'), false);
    assert.equal(isDown(page, 'grafana'), false);
  });
});

test('each agent\'s dot should follow its relay, and one the list names gone be marked down', async () => {
  await withScreens('#proxy', { agentScreens: true }, [agentEntry(ORDERS)], async (page) => {
    assert.equal(isDown(page, 'agent.L1'), false);
    page.setAgents([agentEntry({ ...ORDERS, up: false })]);
    await page.round();
    assert.equal(isDown(page, 'agent.L1'), true);
    page.setAgents([agentEntry(ORDERS)]);
    await page.round();
    assert.equal(isDown(page, 'agent.L1'), false);
    // Gone, its launch kept: still on the page, down.
    page.setAgents([agentEntry({ ...ORDERS, connected: false, up: false })]);
    await page.round();
    assert.deepEqual(screenIds(page), ['proxy', 'agent.L1']);
    assert.equal(isDown(page, 'agent.L1'), true);
  });
});

test('a new launch of an agent should take over its gone namesake\'s screen where it is', async () => {
  // Its old launch only kept, or dropped by the proxy in the same round: the screen is taken over before it departs.
  for (const old of [[agentEntry({ ...ORDERS, connected: false, up: false })], []]) {
    await withScreens('#proxy', { screens: [GRAFANA], agentScreens: true }, [agentEntry(ORDERS)], async (page) => {
      const pane = paneOf(page, 'agent.L1');
      page.setAgents([...old, agentEntry(ORDERS_AGAIN)]);
      await page.round();
      assert.deepEqual(screenIds(page), ['proxy', 'grafana', 'agent.L2']);
      assert.equal(paneOf(page, 'agent.L2'), pane);
      assert.equal(tabOf(page, 'agent.L2').getAttribute('href'), '#agent.L2');
      assert.equal(pane.querySelector('iframe').getAttribute('data-url'), '/agent-dashboard/L2');
      assert.equal(isDown(page, 'agent.L2'), false);
    });
  }
});

test('a connected agent of another identity should take over no gone agent\'s screen of its name', async () => {
  const other = { ...ORDERS_AGAIN, identity: 'team-b', identityName: 'team-b' };
  await withScreens('#proxy', { agentScreens: true }, [agentEntry(ORDERS)], async (page) => {
    page.setAgents([agentEntry({ ...ORDERS, connected: false, up: false }), agentEntry(other)]);
    await page.round();
    assert.deepEqual(screenIds(page), ['proxy', 'agent.L1', 'agent.L2']);
    assert.equal(isDown(page, 'agent.L1'), true);
  });
});

// ==================== departed and isShown ====================

test('a gone agent\'s screen should stay while the proxy keeps its launch, and leave the page once it doesn\'t',
  async () => {
    await withScreens('#proxy', { agentScreens: true }, [agentEntry(ORDERS)], async (page) => {
      page.setAgents([agentEntry({ ...ORDERS, connected: false, up: false })]);
      await page.round();
      assert.deepEqual(screenIds(page), ['proxy', 'agent.L1']);
      page.setAgents([]);
      await page.round();
      assert.deepEqual(screenIds(page), ['proxy']);
      assert.equal(page.document.querySelectorAll('[data-screen="agent.L1"]').length, 0);
    });
  });

test('a shown agent\'s screen should never leave the page, and leave it once hidden', async () => {
  await withScreens('#orders', { agentScreens: true }, [agentEntry(ORDERS)], async (page) => {
    // Alone.
    assert.equal(loadedUrl(page, 'agent.L1'), '/agent-dashboard/L1');
    page.setAgents([]);
    await page.round();
    await page.round();
    assert.deepEqual(screenIds(page), ['proxy', 'agent.L1']);
    assert.equal(isDown(page, 'agent.L1'), true);
    // On the right in Split.
    await page.go('#proxy+agent.L1');
    await page.round();
    assert.deepEqual(screenIds(page), ['proxy', 'agent.L1']);
    // Hidden, it leaves at the next round, and the page shows the proxy's screen alone.
    await page.go('#proxy');
    await page.round();
    assert.deepEqual(screenIds(page), ['proxy']);
    assert.equal(page.window.location.hash, '#proxy');
  });
});

test('an agent\'s tile in All should stay while it\'s near the view, and leave once it isn\'t', async () => {
  await withScreens('#all', { agentScreens: true }, [agentEntry(ORDERS)], async (page) => {
    page.near('agent.L1', true);
    page.setAgents([]);
    await page.round();
    assert.deepEqual(screenIds(page), ['proxy', 'agent.L1']);
    page.near('agent.L1', false);
    await page.round();
    assert.deepEqual(screenIds(page), ['proxy']);
  });
});

test('a gone agent\'s screen should leave once a connected agent of its name and identity has one', async () => {
  const other = { ...ORDERS, launch: 'L3', identity: 'team-b', identityName: 'team-b' };
  const gone = (agent) => agentEntry({ ...agent, connected: false, up: false });
  await withScreens('#proxy', { agentScreens: true }, [agentEntry(ORDERS), agentEntry(ORDERS_AGAIN)], async (page) => {
    // Two connected launches of one agent, as after a restart the page saw while the first was still connected.
    assert.deepEqual(screenIds(page), ['proxy', 'agent.L1', 'agent.L2']);
    // Both gone, their launches kept, and an agent of the same name but another identity connected: each stays.
    page.setAgents([gone(ORDERS), gone(ORDERS_AGAIN), agentEntry(other)]);
    await page.round();
    assert.deepEqual(screenIds(page), ['proxy', 'agent.L1', 'agent.L2', 'agent.L3']);
    // The second connected again: the first, its launch still kept, leaves.
    page.setAgents([gone(ORDERS), agentEntry(ORDERS_AGAIN), agentEntry(other)]);
    await page.round();
    assert.deepEqual(screenIds(page), ['proxy', 'agent.L2', 'agent.L3']);
  });
});

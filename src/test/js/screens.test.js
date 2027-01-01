// The screens page's script, screens.js, run in jsdom: where a link's path loads a screen's frame (pathUrl), the agent
// list's screens (applyAgents), what an outage does to them and to the proxy's (agentListLost, proven), which screens
// count as answering (probe), and the rule that a gone agent's screen departs, but never while it's shown (departed,
// isShown). ScreensScriptTest and AgentScreensScriptTest check the rest of it as source text.
//
// Each page is a fixture ScriptFixturesTest renders: screens-root, the proxy's at a root mount, then Grafana, which opens
// on /d/abc, and Kibana, with agent screens on; screens-base, the same under /dashboard; and screens-orders,
// screens-root with the orders agent (ORDERS) connected as it was asked for.
'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const { ORIGIN, agentEntry, fixture, settle, withScreens } = require('./page');

// The screens each page lists, the proxy's first.
const SCREENS = ['proxy', 'grafana', 'kibana'];

// The orders agent's first launch and the one after its restart, of one name and identity.
const ORDERS = { launch: 'L1', title: 'orders', alias: 'orders', identity: 'team-a', identityName: 'team-a' };
const ORDERS_AGAIN = { ...ORDERS, launch: 'L2' };

// An agent's entry once it's gone, its launch still kept.
function gone(agent) {
  return agentEntry({ ...agent, connected: false, up: false });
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

// Gives the page data, a message from the page in frame, one of origin.
function tellFrom(page, frame, data, origin = ORIGIN) {
  page.window.dispatchEvent(new page.window.MessageEvent('message', { data, origin, source: frame.contentWindow }));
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

// The screens whose frames were loaded, in order, each time one was, from now on: a load of the url a frame has already
// sets its src again.
function watchLoads(page) {
  const loads = [];
  const observer = new page.window.MutationObserver((records) => {
    records.forEach(({ target }) => loads.push(target.closest('.pane').getAttribute('data-screen')));
  });
  observer.observe(page.document.body, { subtree: true, attributeFilter: ['src'] });
  return loads;
}

// Whether a request asked for the agent list.
function asksForAgents(url) {
  return url.endsWith('/agent-screens');
}

// Has the agent list get status, and every other request be answered.
function answerList(page, status) {
  page.setStatus((url) => asksForAgents(url) ? status : 200);
}

// Has every screen's probe get status, and the agent list be answered.
function answerProbes(page, status) {
  page.setStatus((url) => asksForAgents(url) ? 200 : status);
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
    await withScreens(`#proxy/${path}`, 'root', [], (page) => {
      const src = loadedUrl(page, 'proxy');
      assert.equal(src, '/evil.example', path);
      assert.equal(new URL(src, page.window.location.href).origin, ORIGIN, path);
    });
  }
  // A query alone follows the url, /, with no slash added.
  await withScreens('#proxy/?q=orders', 'root', [], (page) => {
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
    await withScreens(`#${link}`, 'base', [], (page) => {
      assert.equal(loadedUrl(page, id), url, link);
      assert.equal(page.window.location.hash, `#${link}`);
    });
  }
});

test('a bare id should load its screen\'s start, joined by the page', async () => {
  await withScreens('#grafana', 'base', [], (page) => {
    assert.equal(loadedUrl(page, 'grafana'), 'http://grafana.example:3000/d/abc');
    assert.equal(paneOf(page, 'proxy').querySelector('iframe').getAttribute('src'), null);
  });
});

// ==================== applyAgents ====================

test('an agent list entry should be the one the proxy lists for its agent', () => {
  assert.deepEqual([agentEntry(ORDERS)], JSON.parse(fixture('agent-list.json')));
});

test('a connected agent should get a screen after every other, built from its name as text', async () => {
  const name = '<img src="x" onerror="window.pwned = true">';
  const agents = [
    agentEntry({ ...ORDERS, title: name }),
    // Gone before the page had it, its launch only kept: no screen.
    agentEntry({ launch: 'K1', title: 'kept', alias: 'kept', connected: false, up: false }),
  ];
  await withScreens('#proxy', 'root', agents, async (page) => {
    assert.deepEqual(screenIds(page), [...SCREENS, 'agent.L1']);
    // Before the More button, the tabs' last item.
    assert.equal(tabOf(page, 'agent.L1').nextElementSibling.id, 'screens-more');
    for (const el of [tabOf(page, 'agent.L1'), entryOf(page, 'agent.L1'), paneOf(page, 'agent.L1')]) {
      assert.equal(el.querySelector('.name').textContent, name);
      assert.equal(el.querySelector('img'), null);
    }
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
    assert.deepEqual(screenIds(page), [...SCREENS, 'agent.L1']);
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
  await withScreens('#proxy', 'root', agents, (page) => {
    assert.deepEqual(screenIds(page), SCREENS);
    assert.notEqual(tabOf(page, 'proxy').querySelector('.name').textContent, 'not the proxy');
    assert.equal(tabOf(page, 'grafana').querySelector('.name').textContent, 'Grafana');
    // Both answered their probes, and no entry marked them down.
    assert.equal(isDown(page, 'proxy'), false);
    assert.equal(isDown(page, 'grafana'), false);
  });
});

test('each agent\'s dot should follow its relay, and one the list names gone be marked down', async () => {
  await withScreens('#proxy', 'orders', [agentEntry(ORDERS)], async (page) => {
    assert.equal(isDown(page, 'agent.L1'), false);
    page.setAgents([agentEntry({ ...ORDERS, up: false })]);
    await page.round();
    assert.equal(isDown(page, 'agent.L1'), true);
    page.setAgents([agentEntry(ORDERS)]);
    await page.round();
    assert.equal(isDown(page, 'agent.L1'), false);
    // Gone, its launch kept: still on the page, down.
    page.setAgents([gone(ORDERS)]);
    await page.round();
    assert.deepEqual(screenIds(page), [...SCREENS, 'agent.L1']);
    assert.equal(isDown(page, 'agent.L1'), true);
  });
});

test('a new launch of an agent should take over its gone namesake\'s screen where it is', async () => {
  // Its old launch only kept, or dropped by the proxy in the same round: the screen is taken over before it departs.
  for (const old of [[gone(ORDERS)], []]) {
    await withScreens('#proxy', 'orders', [agentEntry(ORDERS)], async (page) => {
      const pane = paneOf(page, 'agent.L1');
      page.setAgents([...old, agentEntry(ORDERS_AGAIN)]);
      await page.round();
      assert.deepEqual(screenIds(page), [...SCREENS, 'agent.L2']);
      assert.equal(paneOf(page, 'agent.L2'), pane);
      assert.equal(tabOf(page, 'agent.L2').getAttribute('href'), '#agent.L2');
      assert.equal(pane.querySelector('iframe').getAttribute('data-url'), '/agent-dashboard/L2');
      assert.equal(isDown(page, 'agent.L2'), false);
    });
  }
});

test('a connected agent of another identity should take over no gone agent\'s screen of its name', async () => {
  const other = { ...ORDERS_AGAIN, identity: 'team-b', identityName: 'team-b' };
  await withScreens('#proxy', 'orders', [agentEntry(ORDERS)], async (page) => {
    page.setAgents([gone(ORDERS), agentEntry(other)]);
    await page.round();
    assert.deepEqual(screenIds(page), [...SCREENS, 'agent.L1', 'agent.L2']);
    assert.equal(isDown(page, 'agent.L1'), true);
  });
});

test('agents whose names differ only in what a link\'s id drops should not take over each other\'s screens', async () => {
  // As Screen.aliasOf gives them: an id keeps only the letters and digits of ASCII.
  const pairs = [['東京-1', '名古屋-1', '1'], ['web.1', 'web_1', 'web-1'], ['京都', '奈良', '']];
  for (const [first, second, alias] of pairs) {
    const one = { launch: 'L1', title: first, alias };
    const two = { launch: 'L2', title: second, alias };
    await withScreens('#proxy', 'root', [agentEntry(one)], async (page) => {
      await page.go('#agent.L1');
      // The first stops, and the second connects.
      page.setAgents([gone(one), agentEntry(two)]);
      await page.round();
      assert.deepEqual(screenIds(page), [...SCREENS, 'agent.L1', 'agent.L2'], first);
      assert.equal(loadedUrl(page, 'agent.L1'), '/agent-dashboard/L1');
      assert.equal(isDown(page, 'agent.L1'), true);
      // The first starts again, and has its tab back.
      page.setAgents([gone(one), agentEntry(two), agentEntry({ ...one, launch: 'L3' })]);
      await page.round();
      assert.deepEqual(screenIds(page), [...SCREENS, 'agent.L3', 'agent.L2'], first);
      assert.equal(loadedUrl(page, 'agent.L3'), '/agent-dashboard/L3');
    });
  }
});

// ==================== probe ====================

test('a screen of the page\'s own origin should be down when a reverse proxy answers for it', async () => {
  await withScreens('#grafana', 'root', [], async (page) => {
    // What a server that's up can give a HEAD, the login, a tool that takes none, and one that fails at it among them.
    for (const status of [200, 204, 401, 404, 405, 500, 501]) {
      answerProbes(page, status);
      await page.round();
      assert.equal(isDown(page, 'proxy'), false, status);
    }
    for (const status of [502, 503, 504, null]) {
      answerProbes(page, status);
      await page.round();
      assert.equal(isDown(page, 'proxy'), true, status);
      // Another origin's answer is hidden from the page, so any will do there.
      assert.equal(isDown(page, 'grafana'), status === null, status);
      answerProbes(page, 200);
      await page.round();
      assert.equal(isDown(page, 'proxy'), false);
    }
  });
});

test('the proxy\'s probe should carry the page\'s cookies, and no other screen\'s', async () => {
  // A reverse proxy that has a login answers a request without one itself, whether or not the proxy is up.
  await withScreens('#proxy', 'root', [], (page) => {
    const probes = page.requests.filter(({ method }) => method === 'HEAD');
    assert.deepEqual(new Set(probes.map(({ url, credentials }) => `${url} ${credentials}`)), new Set([
      '/session same-origin',
      'http://grafana.example:3000/ omit',
      'http://kibana.example/app omit',
    ]));
  });
});

test('the proxy\'s pane should be covered while it\'s down, and keep the reader\'s place', async () => {
  await withScreens('#proxy+grafana', 'root', [], async (page) => {
    const loads = watchLoads(page);
    const covered = (id) => paneOf(page, id).classList.contains('is-down');
    // No answer, which takes the tool down too, and a reverse proxy's, which one check in the middle of a page can get.
    for (const status of [null, 502]) {
      answerProbes(page, status);
      await page.round();
      assert.equal(covered('proxy'), true, status);
      assert.equal(covered('grafana'), status === null, status);
      answerProbes(page, 200);
      await page.round();
      assert.equal(covered('proxy'), false);
      assert.equal(covered('grafana'), false);
    }
    // The dashboard reconnects itself. The tool's page may not.
    assert.deepEqual(loads, ['grafana']);
  });
});

test('the proxy\'s frame first loaded while it\'s down should be loaded again once it\'s back', async () => {
  await withScreens('#grafana', 'root', [], async (page) => {
    const loads = watchLoads(page);
    page.setStatus(() => null);
    await page.round();
    await page.go('#proxy/paths');
    assert.deepEqual(loads, ['proxy']);
    page.setStatus(() => 200);
    await page.round();
    await page.round();
    assert.deepEqual(loads.filter((id) => id === 'proxy'), ['proxy', 'proxy']);
    assert.equal(loadedUrl(page, 'proxy'), '/paths');
  });
});

// ==================== agentListLost and proven ====================

test('every agent should be down while the agent list isn\'t answered, and up again once it names it up', async () => {
  const beta = { launch: 'B1', title: 'beta', alias: 'beta' };
  // No answer, and what a reverse proxy gives for a proxy that's down, a page of its own in the list's place included.
  for (const status of [null, 404, 500, 502, 503, 504]) {
    await withScreens('#proxy', 'orders', [agentEntry(ORDERS), agentEntry(beta)], async (page) => {
      answerList(page, status);
      await page.round();
      assert.equal(isDown(page, 'agent.L1'), true, status);
      assert.equal(isDown(page, 'agent.B1'), true, status);
      // Each keeps its screen.
      assert.deepEqual(screenIds(page), [...SCREENS, 'agent.L1', 'agent.B1']);
      answerList(page, 200);
      page.setAgents([agentEntry(ORDERS), agentEntry({ ...beta, up: false })]);
      await page.round();
      assert.equal(isDown(page, 'agent.L1'), false);
      assert.equal(isDown(page, 'agent.B1'), true);
    });
  }
});

test('an agent\'s frame first loaded in an outage should be loaded again once the list names the agent', async () => {
  await withScreens('#proxy', 'orders', [agentEntry(ORDERS)], async (page) => {
    const loads = watchLoads(page);
    answerList(page, null);
    await page.round();
    await page.go('#orders/paths');
    assert.deepEqual(loads, ['agent.L1']);
    await page.round();
    assert.deepEqual(loads, ['agent.L1']);
    // Once, where the link had it, and not again at each round.
    answerList(page, 200);
    await page.round();
    await page.round();
    assert.deepEqual(loads, ['agent.L1', 'agent.L1']);
    assert.equal(loadedUrl(page, 'agent.L1'), '/agent-dashboard/L1/paths');
  });
});

test('an agent\'s frame loaded in an outage, and hidden when it ends, should be loaded again when it shows', async () => {
  await withScreens('#proxy', 'orders', [agentEntry(ORDERS)], async (page) => {
    const loads = watchLoads(page);
    answerList(page, 502);
    await page.round();
    await page.go('#orders');
    await page.go('#proxy');
    answerList(page, 200);
    await page.round();
    assert.deepEqual(loads, ['agent.L1']);
    await page.go('#orders');
    assert.deepEqual(loads, ['agent.L1', 'agent.L1']);
    await page.go('#proxy');
    await page.go('#orders');
    assert.deepEqual(loads, ['agent.L1', 'agent.L1']);
  });
});

test('a dashboard\'s frame that loads a page in an outage no round saw should be loaded again', async () => {
  const screens = { '#orders': 'agent.L1', '#proxy': 'proxy' };
  // First opened in it, or sent to the browser's error page by a link the reader followed in the frame, of which Chrome
  // gives the page the frame's load, and Firefox lets the page that left say so (dashboard.js).
  const ways = {
    opened: (page, hash) => page.go(hash),
    loaded: (page, hash, frame) => frame.dispatchEvent(new page.window.Event('load')),
    left: (page, hash, frame) => tellFrom(page, frame, { screensLeaving: true }),
  };
  for (const [hash, id] of Object.entries(screens)) {
    for (const [way, load] of Object.entries(ways)) {
      const first = way === 'opened';
      await withScreens(first ? '#grafana' : hash, 'orders', [agentEntry(ORDERS)], async (page) => {
        const loads = watchLoads(page);
        page.setStatus(() => null);
        await load(page, hash, paneOf(page, id).querySelector('iframe'));
        await settle();
        // Over before the page's next round.
        page.setStatus(() => 200);
        await page.round();
        await page.round();
        assert.deepEqual(loads.filter((loaded) => loaded === id), first ? [id, id] : [id], `${hash} ${way}`);
      });
    }
  }
});

test('a page that leaves a frame while the proxy answers should cost no load, nor a word from elsewhere', async () => {
  await withScreens('#proxy', 'orders', [agentEntry(ORDERS)], async (page) => {
    const loads = watchLoads(page);
    const frame = paneOf(page, 'proxy').querySelector('iframe');
    tellFrom(page, frame, { screensLeaving: true });
    await settle();
    await page.round();
    // Neither another origin's page nor a window that's no frame of the page's.
    page.setStatus(() => null);
    const asked = page.requests.length;
    tellFrom(page, frame, { screensLeaving: true }, 'https://elsewhere.example');
    tellFrom(page, { contentWindow: page.window }, { screensLeaving: true });
    await settle();
    assert.equal(page.requests.length, asked);
    assert.deepEqual(loads, []);
  });
});

test('an agent\'s frame loaded before an outage should keep the reader\'s place through it', async () => {
  await withScreens('#orders', 'orders', [agentEntry(ORDERS)], async (page) => {
    // Loaded with the page, and named by the list since.
    const loads = watchLoads(page);
    answerList(page, null);
    await page.round();
    await page.go('#proxy');
    await page.go('#orders');
    answerList(page, 200);
    await page.round();
    // Nor when the agent alone went, its launch kept, whose page the proxy still serves.
    page.setAgents([gone(ORDERS)]);
    await page.round();
    page.setAgents([agentEntry(ORDERS)]);
    await page.round();
    assert.deepEqual(loads.filter((id) => id !== 'proxy'), []);
  });
});

test('an agent\'s frame loaded before the restarted proxy knew its agent should be loaded again', async () => {
  // With the proxy away for a round, or back before the next.
  for (const rounds of [1, 0]) {
    await withScreens('#proxy+orders', 'orders', [agentEntry(ORDERS)], async (page) => {
      if (rounds) {
        answerList(page, null);
        await page.round();
        answerList(page, 200);
      }
      // Back with no agent yet, when it answers an agent's page with a 404.
      page.setAgents([]);
      await page.round();
      const loads = watchLoads(page);
      await page.go('#proxy+orders/paths');
      page.setAgents([agentEntry(ORDERS)]);
      await page.round();
      await page.round();
      assert.deepEqual(loads, ['agent.L1', 'agent.L1'], rounds);
    });
  }
});

test('a name two connected agents share should open neither in an outage either', async () => {
  const other = { ...ORDERS, launch: 'L2', identity: 'team-b', identityName: 'team-b' };
  await withScreens('#proxy', 'orders', [agentEntry(ORDERS), agentEntry(other)], async (page) => {
    await page.go('#orders');
    assert.equal(paneOf(page, 'proxy').classList.contains('shown'), true);
    await page.go('#grafana');
    answerList(page, null);
    // At every round of it, by what the list last said.
    await page.round();
    await page.round();
    await page.go('#orders');
    assert.equal(paneOf(page, 'proxy').classList.contains('shown'), true);
    // A name one connected agent has still opens it, not its gone namesake.
    await page.go('#grafana');
    answerList(page, 200);
    page.setAgents([gone(ORDERS), agentEntry(other)]);
    await page.round();
    answerList(page, null);
    await page.round();
    await page.round();
    await page.go('#orders');
    assert.equal(paneOf(page, 'agent.L2').classList.contains('shown'), true);
  });
});

// ==================== departed and isShown ====================

test('a gone agent\'s screen should stay while the proxy keeps its launch, and leave the page once it doesn\'t',
  async () => {
    await withScreens('#proxy', 'orders', [agentEntry(ORDERS)], async (page) => {
      page.setAgents([gone(ORDERS)]);
      await page.round();
      assert.deepEqual(screenIds(page), [...SCREENS, 'agent.L1']);
      page.setAgents([]);
      await page.round();
      assert.deepEqual(screenIds(page), SCREENS);
      assert.equal(page.document.querySelectorAll('[data-screen="agent.L1"]').length, 0);
    });
  });

test('a shown agent\'s screen should never leave the page, and leave it once hidden', async () => {
  await withScreens('#orders', 'orders', [agentEntry(ORDERS)], async (page) => {
    // Alone.
    assert.equal(loadedUrl(page, 'agent.L1'), '/agent-dashboard/L1');
    page.setAgents([]);
    await page.round();
    await page.round();
    assert.deepEqual(screenIds(page), [...SCREENS, 'agent.L1']);
    assert.equal(isDown(page, 'agent.L1'), true);
    // On the right in Split.
    await page.go('#proxy+agent.L1');
    await page.round();
    assert.deepEqual(screenIds(page), [...SCREENS, 'agent.L1']);
    // Hidden, it leaves at the next round, and the page shows the proxy's screen alone.
    await page.go('#proxy');
    await page.round();
    assert.deepEqual(screenIds(page), SCREENS);
    assert.equal(page.window.location.hash, '#proxy');
  });
});

test('an agent\'s tile in All should stay while it\'s near the view, and leave once it isn\'t', async () => {
  await withScreens('#all', 'orders', [agentEntry(ORDERS)], async (page) => {
    page.near('agent.L1', true);
    page.setAgents([]);
    await page.round();
    assert.deepEqual(screenIds(page), [...SCREENS, 'agent.L1']);
    page.near('agent.L1', false);
    await page.round();
    assert.deepEqual(screenIds(page), SCREENS);
  });
});

test('a gone agent\'s screen should leave once a connected agent of its name and identity has one', async () => {
  const other = { ...ORDERS, launch: 'L3', identity: 'team-b', identityName: 'team-b' };
  await withScreens('#proxy', 'orders', [agentEntry(ORDERS), agentEntry(ORDERS_AGAIN)], async (page) => {
    // Two connected launches of one agent, as after a restart the page saw while the first was still connected.
    assert.deepEqual(screenIds(page), [...SCREENS, 'agent.L1', 'agent.L2']);
    // Both gone, their launches kept, and an agent of the same name but another identity connected: each stays.
    page.setAgents([gone(ORDERS), gone(ORDERS_AGAIN), agentEntry(other)]);
    await page.round();
    assert.deepEqual(screenIds(page), [...SCREENS, 'agent.L1', 'agent.L2', 'agent.L3']);
    // The second connected again: the first, its launch still kept, leaves.
    page.setAgents([gone(ORDERS), agentEntry(ORDERS_AGAIN), agentEntry(other)]);
    await page.round();
    assert.deepEqual(screenIds(page), [...SCREENS, 'agent.L2', 'agent.L3']);
  });
});

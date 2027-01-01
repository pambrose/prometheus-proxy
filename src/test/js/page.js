// What the dashboards' script tests share: a page in jsdom that runs the real scripts, read from where the proxy
// serves them (src/main/resources/io/prometheus/dashboard), as a browser would, bar.js and then the page's own, each
// with the page's data-config; on the markup and configs in fixtures/, which ScriptFixturesTest holds to what the proxy
// renders.
//
// jsdom has no fetch, matchMedia, IntersectionObserver, ResizeObserver, BroadcastChannel, or popovers, which the
// scripts read. The page gives it a fetch that answers the agent list, at the stage's data-agent-list, with what a test
// sets, and every other request, a probe, as answered, each with the status a test sets, if any (setStatus); a
// matchMedia of a light system; and an IntersectionObserver a test fires itself (near). Its clock, its intervals, and
// its requests' time limits are the page's too, and move only as a test has them (elapse). It leaves the others out, as
// a browser without them would, which the scripts allow for: with no BroadcastChannel a page opened with a link is the
// page at once. Every error jsdom reports, an uncaught one in a script's handler among them, is kept in errors, which
// withPage expects empty.
'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { JSDOM, VirtualConsole } = require('jsdom');

const SCRIPTS_DIR = path.join(__dirname, '..', '..', 'main', 'resources', 'io', 'prometheus', 'dashboard');
const FIXTURES_DIR = path.join(__dirname, 'fixtures');

// The origin the pages are served at.
const ORIGIN = 'http://proxy.example:8080';

function fixture(name) {
  return fs.readFileSync(path.join(FIXTURES_DIR, name), 'utf8');
}

// The data-config the proxy gives each page's script (ScreensScript.config, DashboardScript.config).
const CONFIGS = JSON.parse(fixture('configs.json'));

// The status, for setStatus, of a request whose server takes it and never answers, as a frozen one does: it ends only
// as the page gives up on it.
const HANGS = 'hangs';

// An agent list entry, as ScreensHtml.agentList writes one for a registry tab (the entry for ORDERS in screens.test.js
// is held to fixtures/agent-list.json). name is the agent's own, which title, the tab's, can add to.
function agentEntry(
  { launch, title, name = title, alias = '', identity = '', identityName = '', connected = true, up = true },
  routeBase = '') {
  return {
    id: `agent.${launch}`,
    name: title,
    alias,
    url: `${routeBase}/agent-dashboard/${launch}`,
    up,
    connected,
    identity,
    namesake: name ? JSON.stringify([name, identityName]) : '',
  };
}

// Lets every task queued so far run, and the promises they settle: a fetch the page made is answered, and what it
// asked applied.
function settle() {
  return new Promise((resolve) => setImmediate(resolve)).then(() => new Promise((resolve) => setTimeout(resolve, 0)));
}

// A request nothing answers, which fails once signal, its time limit, if it has one, is up, and else never ends.
function hanging(signal) {
  return new Promise((resolve, reject) => {
    if (signal) signal.addEventListener('abort', () => reject(new Error('Timed out')));
  });
}

// A page at pathAndHash on ORIGIN with body, its <body> element's markup, running bar.js and then script with config,
// as the page's head loads them, deferred, so they run once its body is parsed; agents is the agent list the page gets
// until a test sets another.
function openPage({ pathAndHash, body, script, config, agents = [] }) {
  const errors = [];
  const virtualConsole = new VirtualConsole();
  virtualConsole.on('jsdomError', (e) => errors.push(e.message));
  const loaders = [];
  const requests = [];
  const intervals = [];
  const limits = [];
  let now = Date.now();
  const isDue = ({ due }) => due <= now;
  let agentList = agents;
  let statusOf = () => 200;
  const dom = new JSDOM(`<!doctype html><html lang="en"><head></head>${body}</html>`, {
    url: ORIGIN + pathAndHash,
    runScripts: 'dangerously',
    pretendToBeVisual: true,
    virtualConsole,
    beforeParse(window) {
      window.matchMedia = () => ({ matches: false, addEventListener() {}, removeEventListener() {} });
      window.Date.now = () => now;
      window.setInterval = (run, every) => intervals.push({ run, every, due: now + every });
      window.AbortSignal.timeout = (millis) => {
        const controller = new window.AbortController();
        limits.push({ due: now + millis, controller });
        return controller.signal;
      };
      window.fetch = (url, options = {}) => {
        requests.push({ url: String(url), ...options });
        const status = statusOf(String(url));
        if (status === null) return Promise.reject(new TypeError('Failed to fetch'));
        if (status === HANGS) return hanging(options.signal);
        // Another origin's status is hidden from the page, as the browser hides it.
        const shown = new URL(url, window.location.href).origin === ORIGIN ? status : 0;
        const stage = window.document.getElementById('stage');
        const list = stage !== null && String(url) === stage.getAttribute('data-agent-list');
        const text = list ? JSON.stringify(agentList) : 'null';
        const json = () => new Promise((resolve) => resolve(window.JSON.parse(status === 200 ? text : '<h1>')));
        return Promise.resolve({ ok: shown === 200, status: shown, json });
      };
      window.IntersectionObserver = class {
        constructor(callback) {
          this.callback = callback;
          this.targets = new Set();
          loaders.push(this);
        }

        observe(target) { this.targets.add(target); }

        unobserve(target) { this.targets.delete(target); }
      };
    },
  });
  const { window } = dom;
  const { document } = window;
  [['bar.js', null], [script, config]].forEach(([name, cfg]) => {
    const tag = document.createElement('script');
    if (cfg) tag.setAttribute('data-config', JSON.stringify(cfg));
    tag.textContent = fs.readFileSync(path.join(SCRIPTS_DIR, name), 'utf8');
    document.head.appendChild(tag);
  });
  return {
    window,
    document,
    errors,
    // The agent list the page's next request gets.
    setAgents(list) { agentList = list; },
    // Every request the page has made, each with its url and its options.
    requests,
    // The status of each answer from now on, by its request's url: null for a request that fails at once, as one a
    // stopped server refuses, and HANGS for one that is never answered.
    setStatus(status) { statusOf = status; },
    // Moves the page's clock on by seconds, a second at a time, ending each request whose time is up and running each
    // interval as it falls due, answered.
    async elapse(seconds) {
      for (let second = 0; second < seconds; second += 1) {
        now += 1000;
        limits.filter(isDue).forEach((limit) => {
          limits.splice(limits.indexOf(limit), 1);
          limit.controller.abort();
        });
        await settle();
        for (const interval of intervals.filter(isDue)) {
          interval.due += interval.every;
          interval.run();
        }
        await settle();
      }
    },
    // A round of the page's checks, as its interval or the page coming back into view starts, answered.
    async round() {
      document.dispatchEvent(new window.Event('visibilitychange'));
      await settle();
    },
    // Moves the page's link, as a reader editing the address bar does.
    async go(hash) {
      window.location.hash = hash;
      await settle();
    },
    // Tells the page whether a pane's tile is near All's view, as the browser's observer would.
    near(id, isIntersecting) {
      const target = document.querySelector(`section.pane[data-screen="${id}"]`);
      loaders.forEach((loader) => {
        if (loader.targets.has(target)) loader.callback([{ target, isIntersecting }], loader);
      });
    },
  };
}

// Runs check on page, then closes it, its timers with it, failing on any error a script reported.
async function withPage(page, check) {
  try {
    await check(page);
    assert.deepEqual(page.errors, []);
  } finally {
    page.window.close();
  }
}

// Runs check on the screens page at /screens with hash, its body fixtures/screens-<name>.html, the agent list
// answering agents, once its first round, which it starts as it loads, is answered.
async function withScreens(hash, name, agents, check) {
  const page = openPage({
    pathAndHash: `/screens${hash}`,
    body: fixture(`screens-${name}.html`),
    script: 'screens.js',
    config: CONFIGS.screens,
    agents,
  });
  await settle();
  await withPage(page, check);
}

module.exports = { CONFIGS, HANGS, ORIGIN, agentEntry, fixture, openPage, settle, withPage, withScreens };

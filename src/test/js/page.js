// What the dashboards' script tests share: a page in jsdom that runs the real scripts, read from where the proxy
// serves them (src/main/resources/io/prometheus/dashboard), as a browser would, bar.js and then the page's own, each
// with the page's data-config; and the screens page's markup, as ScreensHtml renders it, whose ids and names
// DashboardScriptContractTest holds to Kotlin's.
//
// jsdom has no fetch, matchMedia, IntersectionObserver, ResizeObserver, BroadcastChannel, or popovers, which the
// scripts read. The page gives it a fetch that answers the agent list with what a test sets and every probe as
// answered, a matchMedia of a light system, and an IntersectionObserver a test fires itself (near); it leaves the
// others out, as a browser without them would, which the scripts allow for: with no BroadcastChannel a page opened
// with a link is the page at once. Every error jsdom reports, an uncaught one in a script's handler among them, is
// kept in errors, which a test expects empty.
'use strict';

const fs = require('node:fs');
const path = require('node:path');
const { JSDOM, VirtualConsole } = require('jsdom');

const SCRIPTS_DIR = path.join(__dirname, '..', '..', 'main', 'resources', 'io', 'prometheus', 'dashboard');

// The origin the pages are served at.
const ORIGIN = 'http://proxy.example:8080';

// A screens page's width a screen lays out at in All (ScreensScript.config).
const SCREENS_CONFIG = { frameWidth: 1280 };

function scriptText(name) {
  return fs.readFileSync(path.join(SCRIPTS_DIR, name), 'utf8');
}

// Text and attribute values escaped, as kotlinx.html escapes them.
function escape(text) {
  return String(text)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

// Each attribute of attrs, by name, its value escaped; null or undefined leaves it out.
function attrs(map) {
  return Object.keys(map)
    .filter((name) => map[name] !== null && map[name] !== undefined)
    .map((name) => ` ${name}="${escape(map[name])}"`)
    .join('');
}

// An agent's screen, as ScreensHtml.agentScreen makes one from the registry's tab.
function agentScreen(agent, routeBase) {
  const url = `${routeBase}/agent-dashboard/${agent.launch}`;
  return {
    id: `agent.${agent.launch}`,
    name: agent.title,
    url,
    startUrl: url,
    alias: agent.alias || '',
    identity: agent.identity || '',
    namesake: agent.alias ? `${agent.alias} ${agent.identityName || ''}` : '',
    relayed: true,
  };
}

// A tab or menu entry (ScreensHtml.screenLink).
function screenLink(screen, cls, current) {
  const on = screen.id === 'proxy';
  const glyph = screen.relayed ? '<span class="via" aria-hidden="true"></span>' : '';
  const words = screen.relayed ? '<span class="sr-only">through the proxy</span> ' : '';
  const title = cls === 'screen' ? { title: fullName(screen) } : {};
  return `<a${attrs({ href: `#${screen.id}`, class: on ? `${cls} on` : cls })}` +
    `${attrs({ 'data-screen': screen.id, 'aria-current': on ? current : null, ...title })}>` +
    `${glyph}<span class="name">${escape(screen.name)}</span> ${words}<span class="sr-only state">checking</span></a>`;
}

function fullName(screen) {
  if (!screen.relayed) return screen.name;
  return `${screen.name}, through the proxy${screen.identity ? `, identity ${screen.identity}` : ''}`;
}

// A screen's pane (ScreensHtml.pane).
function pane(screen, probe) {
  const glyph = screen.relayed ? '<span class="via" aria-hidden="true"></span>' : '';
  const option = `<option${attrs({ value: screen.id })} selected="selected">${escape(screen.name)}</option>`;
  const picker = screen.relayed ? `<optgroup label="Through the proxy">${option}</optgroup>` : option;
  const down = probe === null ? '' :
    `<div class="down"><strong>${escape(screen.name)} isn't answering.</strong>` +
    '<span>Its pane reloads once it answers.</span></div>';
  return `<section${attrs({
    class: 'pane',
    'data-screen': screen.id,
    'data-agent': probe === null ? '' : null,
    'data-alias': screen.alias || null,
    'data-identity': screen.identity || null,
    'data-namesake': screen.namesake || null,
  })}>` +
    `<div class="pane-bar">${glyph}<span class="name">${escape(screen.name)}</span>` +
    `<select aria-label="Screen in this pane">${picker}</select>` +
    `<a class="open"${attrs({ href: screen.startUrl })} target="_blank" rel="noopener">Open in a tab ↗</a></div>` +
    `<div class="view"><iframe${attrs({
      class: 'frame',
      title: fullName(screen),
      'data-url': screen.url,
      'data-start': screen.startUrl,
      'data-probe': probe,
    })}></iframe>${down}</div></section>`;
}

// A listed screen's start or probe joined to its url, as Screen.joined does.
function joined(url, part) {
  return part.startsWith('/') ? url.replace(/\/+$/, '') + part : url + part;
}

// The screens page's body, as ScreensHtml.renderScreens renders it: the proxy's screen at routeBase (normalized, so
// empty at a root mount), then screens ({id, name, url, start, probe}), then agents ({launch, title, alias, identity,
// identityName}) connected as the page was asked for; and with agentScreens, the stage's agent list.
function screensBody({ routeBase = '', screens = [], agents = [], agentScreens = false } = {}) {
  const proxyUrl = routeBase || '/';
  const proxy = { id: 'proxy', name: 'proxy', url: proxyUrl, startUrl: proxyUrl, probe: `${routeBase}/session` };
  const listed = screens.map((s) => ({
    ...s,
    startUrl: joined(s.url, s.start || ''),
    probe: joined(s.url, s.probe || ''),
  }));
  const all = [proxy, ...listed, ...agents.map((a) => agentScreen(a, routeBase))];
  const layouts = [['one', 'One'], ['split', 'Split'], ['all', 'All']]
    .map(([layout, label]) => `<button type="button" data-layout="${layout}" aria-pressed="${layout === 'one'}">` +
      `${label}</button>`)
    .join('');
  return '<div class="bar"><a class="brand" href="#">Prometheus Proxy</a>' +
    '<nav class="nav" id="screen-nav" aria-label="Screens">' +
    all.map((s) => screenLink(s, 'screen', 'page')).join('') +
    '<button type="button" class="more" id="screens-more" popovertarget="screens-menu" hidden="hidden">More ' +
    '<span class="count"></span><span class="crit"></span></button></nav>' +
    `<div class="layouts" role="group" aria-label="Layout">${layouts}</div>` +
    '<div class="bar-end"><button type="button" id="theme-button" class="theme"></button></div></div>' +
    '<div class="menu" id="screens-menu" popover="auto" role="dialog" aria-label="All screens">' +
    '<input type="search" id="screens-search" aria-label="Find a screen" placeholder="Find a screen…" ' +
    'autocomplete="off" autofocus="autofocus">' +
    `<ul class="entries">${all.map((s) => `<li>${screenLink(s, 'entry', 'true')}</li>`).join('')}</ul>` +
    '<p class="no-match" id="screens-no-match" hidden="hidden">No screen matches the search</p></div>' +
    '<div class="sr-only" id="conn-announce" role="status" aria-live="polite"></div>' +
    '<div class="handoff" id="handoff" role="status" hidden="hidden">' +
    '<span>This link opened in your other Screens tab.</span><button type="button">Stay here instead</button></div>' +
    `<main${attrs({ class: 'stage one', id: 'stage', 'data-agent-list': agentScreens ? `${routeBase}/agent-screens` : null })}>` +
    all.map((s) => pane(s, s.relayed ? null : s.probe)).join('') +
    '</main>';
}

// An agent list entry, as ScreensHtml.agentList writes one for a registry tab.
function agentEntry({ launch, title, alias = '', identity = '', identityName = '', connected = true, up = true },
  routeBase = '') {
  return {
    id: `agent.${launch}`,
    name: title,
    alias,
    url: `${routeBase}/agent-dashboard/${launch}`,
    up,
    connected,
    identity,
    namesake: alias ? `${alias} ${identityName}` : '',
  };
}

// Lets every task queued so far run, and the promises they settle: a fetch the page made is answered, and what it
// asked applied.
function settle() {
  return new Promise((resolve) => setImmediate(resolve)).then(() => new Promise((resolve) => setTimeout(resolve, 0)));
}

// A page at pathAndHash on ORIGIN with body, running bar.js and then script with config, as the page's head loads
// them, deferred, so they run once its body is parsed. bodyAttrs are the body's attributes, and agents the agent list
// the page gets until a test sets another.
function openPage({ pathAndHash, body, bodyAttrs = '', script, config, agents = [] }) {
  const errors = [];
  const virtualConsole = new VirtualConsole();
  virtualConsole.on('jsdomError', (e) => errors.push(e.message));
  const requests = [];
  const loaders = [];
  let agentList = agents;
  const dom = new JSDOM(`<!doctype html><html lang="en"><head></head><body${bodyAttrs}>${body}</body></html>`, {
    url: ORIGIN + pathAndHash,
    runScripts: 'dangerously',
    pretendToBeVisual: true,
    virtualConsole,
    beforeParse(window) {
      window.matchMedia = () => ({ matches: false, addEventListener() {}, removeEventListener() {} });
      window.fetch = (url, init = {}) => {
        requests.push({ url: String(url), init });
        const list = String(url).endsWith('/agent-screens');
        const text = list ? JSON.stringify(agentList) : '';
        return Promise.resolve({
          ok: true,
          status: 200,
          json: () => Promise.resolve(window.JSON.parse(text)),
        });
      };
      window.IntersectionObserver = class {
        constructor(callback) {
          this.callback = callback;
          this.targets = new Set();
          loaders.push(this);
        }

        observe(target) { this.targets.add(target); }

        unobserve(target) { this.targets.delete(target); }

        disconnect() { this.targets.clear(); }
      };
    },
  });
  const { window } = dom;
  const { document } = window;
  [['bar.js', null], [script, config]].forEach(([name, cfg]) => {
    const tag = document.createElement('script');
    if (cfg) tag.setAttribute('data-config', JSON.stringify(cfg));
    tag.textContent = scriptText(name);
    document.head.appendChild(tag);
  });
  return {
    window,
    document,
    errors,
    requests,
    // The agent list the page's next request gets.
    setAgents(list) { agentList = list; },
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
    close() { window.close(); },
  };
}

// The screens page at /screens with hash, its body as screensBody renders it from options, the agent list answering
// agents, and its first round, which it starts as it loads, answered.
async function openScreens(hash, options = {}, agents = []) {
  const page = openPage({
    pathAndHash: `/screens${hash}`,
    body: screensBody(options),
    script: 'screens.js',
    config: SCREENS_CONFIG,
    agents,
  });
  await settle();
  return page;
}

module.exports = { ORIGIN, agentEntry, openPage, openScreens, scriptText, settle };

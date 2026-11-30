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

// The bar's part of a page's script, which the dashboards' and the proxy's screens page include, so the theme button
// works the same on every page that has it. It owns the theme button: its name, its listeners, and the click that
// cycles the theme. And it offers the page scripts, as window.dashboardBar, what they share: `say`, which speaks into
// the page's live region; `showTheme`, which names the theme button; `typingIn`, whether a key goes to a field being
// typed in; and `request` and `sessionEnded`, a request of a page's script to its dashboard and the 401 that sends the
// page to the login page.
//
// The page loads it from its head, deferred, before its own script (DashboardPage.dashboardHead), so it runs once per
// page load: htmx 4 runs the scripts of what it swaps in, but a back or forward swaps the refetched page into <body>
// with its head cut.
(function () {
  // The theme: light, dark, or auto, which follows the system's, from the bar's button, and kept in this browser. The
  // head applies a stored one before the page draws, so the theme in force is the page's own, whose icon the
  // stylesheet draws on the button. This keeps the button's name and tooltip in step with it, naming the theme in
  // force, auto's with the system's theme as that changes, and the next; and on a press moves to the next, in the
  // order light, dark, auto, wrapping, applies it, stores it, and says it. Auto is stored as nothing.
  // A theme another page on the origin stores, such as the screens page's or its proxy frame's, applies here at once.
  function say(text) {
    var region = document.getElementById('conn-announce');
    if (region) region.textContent = text;
  }
  var THEME_KEY = 'prometheus-dashboard-theme';
  var THEMES = ['light', 'dark', 'auto'];
  var systemDark = window.matchMedia('(prefers-color-scheme: dark)');
  function currentTheme() { return document.documentElement.getAttribute('data-theme') || 'auto'; }
  function nextTheme(t) { return THEMES[(THEMES.indexOf(t) + 1) % THEMES.length]; }
  function showTheme() {
    var btn = document.getElementById('theme-button');
    if (!btn) return;
    var current = currentTheme();
    var label = 'Theme: ' + current;
    if (current === 'auto') label += ', following your system, now ' + (systemDark.matches ? 'dark' : 'light');
    label += '. Press for ' + nextTheme(current) + '.';
    // Only a change: every swap names the button, each push's included.
    if (btn.getAttribute('aria-label') === label && btn.title === label) return;
    btn.setAttribute('aria-label', label);
    btn.title = label;
  }
  function cycleTheme() {
    var t = nextTheme(currentTheme());
    if (t === 'auto') document.documentElement.removeAttribute('data-theme');
    else document.documentElement.setAttribute('data-theme', t);
    try {
      if (t === 'auto') {
        localStorage.removeItem(THEME_KEY);
      } else {
        localStorage.setItem(THEME_KEY, t);
      }
    } catch (e) {
      // Storage is unavailable: the theme still applies, it just isn't remembered.
    }
    showTheme();
    say('Theme: ' + t + '.');
  }
  showTheme();
  systemDark.addEventListener('change', showTheme);
  // A theme set in another page on this origin, the screens page or the proxy's dashboard in its frame, or another
  // tab: the browser tells every page but the one that stored it, so this one follows, as the head applies a stored
  // theme, and says nothing, since the press was said where it was made.
  window.addEventListener('storage', function (evt) {
    if (evt.key !== THEME_KEY) return;
    var t = evt.newValue;
    if (t === 'light' || t === 'dark') document.documentElement.setAttribute('data-theme', t);
    else document.documentElement.removeAttribute('data-theme');
    showTheme();
  });
  // One listener on <body> for the button: the push loop replaces the bar's region, and a back or forward the button,
  // so a listener on the button itself would last one frame.
  document.body.addEventListener('click', function (evt) {
    if (evt.target.closest && evt.target.closest('#theme-button')) cycleTheme();
  });
  // A back or forward swaps the refetched page's <body> in, its theme button with the bare name the server renders,
  // which this names. Every other swap, a push or a row's detail, leaves the button named.
  document.addEventListener('htmx:after:swap', showTheme);

  // Whether a key pressed in el goes to a field being typed in, which the page scripts leave the arrow keys and Escape
  // to: editable text, a text area, a select, or an input other than a checkbox, which a key doesn't type into.
  function typingIn(el) {
    if (el.isContentEditable) return true;
    var tag = el.tagName;
    return tag === 'TEXTAREA' || tag === 'SELECT' || (tag === 'INPUT' && el.type !== 'checkbox');
  }
  // A request of a page's script to its dashboard, with options, the caller's own (a method, a cache mode, credentials,
  // a signal), and the header htmx sends, which pageGuard requires of every request but a GET, so no page on another
  // site can send one, and which has a dashboard with a login answer one without a session with a 401.
  function request(url, options) {
    var init = Object.assign({}, options);
    init.headers = Object.assign({}, init.headers, { 'HX-Request': 'true' });
    return fetch(url, init);
  }
  // Whether response says the page's session has ended, by expiring, a Log out elsewhere, or a restart: a 401, on which
  // the page reloads, which the server answers with its login page.
  function sessionEnded(response) {
    if (response.status !== 401) return false;
    location.reload();
    return true;
  }
  window.dashboardBar = {
    say: say,
    showTheme: showTheme,
    typingIn: typingIn,
    request: request,
    sessionEnded: sessionEnded
  };
})();

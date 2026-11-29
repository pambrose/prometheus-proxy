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
// works the same on every page that has it. It defines `say`, which speaks into the page's live region, and
// `showTheme`, which window.dashboardBar offers the page scripts, and owns the theme button: its name, its listeners,
// and the click that cycles the theme.
(function () {
  // htmx 4 runs the scripts of content it swaps in, and every back or forward navigation refetches the page and swaps
  // it into <body>, so this script runs again on each one. The listeners below are on the window and the body, which
  // survive the swap, so a second run only names the theme button the swap brought.
  if (window.dashboardBar) { window.dashboardBar.showTheme(); return; }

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
    btn.setAttribute('aria-label', label);
    btn.title = label;
  }
  function cycleTheme() {
    var t = nextTheme(currentTheme());
    if (t === 'auto') document.documentElement.removeAttribute('data-theme');
    else document.documentElement.setAttribute('data-theme', t);
    try {
      if (t === 'auto') {
        localStorage.removeItem('prometheus-dashboard-theme');
      } else {
        localStorage.setItem('prometheus-dashboard-theme', t);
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
    if (evt.key !== 'prometheus-dashboard-theme') return;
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
  window.dashboardBar = { say: say, showTheme: showTheme };
})();

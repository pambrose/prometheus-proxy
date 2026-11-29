# Relay Tab Glyph Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** On `/screens`, mark each agent shown through the proxy with the signal glyph and the words "through the
proxy", and group those agents in each pane's picker.

**Architecture:**
- `ScreensHtml` renders the glyph element, the hidden words, the tooltips, and the optgroup for the agents connected
  at load. `screens.js` builds the same from text for agents that connect later.
- `ScreensCss` paints the glyph as a CSS mask.
- Three `ScreensHtml` constants hold the class and the words, pinned to `screens.js` by `DashboardScriptContractTest`.

**Tech Stack:** Kotlin, kotlinx.html, plain ES5 in `src/main/resources/io/prometheus/dashboard/screens.js`, Kotest.

**Spec:** `docs/superpowers/specs/2026-11-29-relay-tab-glyph-design.md`

## Global Constraints

- **Which screens:** only those whose id starts with `Screen.AGENT_ID_PREFIX` (`agent.`). Every other screen renders
  exactly as today.
- **The glyph:** D, the signal. Inside `TAB_SVG`'s attributes:
  `<circle cx='8' cy='8.5' r='1.25'/><path d='M5.2 5.7a4 4 0 0 0 0 5.6M10.8 5.7a4 4 0 0 1 0 5.6M3 3.5a7 7 0 0 0 0 10M13 3.5a7 7 0 0 1 0 10'/>`
- **Words:** hidden text `through the proxy`; a tooltip and frame title of `<name>, through the proxy`; an optgroup
  label of `Through the proxy`.
- **Paint:** the glyph is 14px in the tab and the More menu entry, and 12px in the pane's bar. Its colour is
  `var(--ink-3)`, or `var(--ink-2)` on a hovered tab or entry. Under `forced-colors` it's `CanvasText` with
  `forced-color-adjust:none`.
- **Placement:** after the status dot and before `.name` in a tab or entry, and before `.name` in a pane's bar.
  `aria-hidden="true"`.
- **Order of a relayed link's content:** glyph, `<span class="name">`, a space, `<span class="sr-only">through the
  proxy</span>`, a space, then `<span class="sr-only state">`. The words stay outside `.name`, which `filterMenu` and
  `nameOf` read.
- **From text:** the script builds everything with `element()`, `textContent`, and `setAttribute`, never markup.
  `AgentScreensScriptTest` forbids `innerHTML` and the rest.
- **No moves:** the tabs are measured once with the glyph in place. Never refit or reorder a tab
  (`.claude/rules/dashboard-constraints.md`, "The screens page never moves a frame").
- **Gates:** `./gradlew detekt lintKotlinMain lintKotlinTest`, `make js-check`, and `make codescene`, which fails on a
  new or worse finding in `screens.js` too.

## Review Focus

- **A long agent name:** the glyph stays, and the name is cut. The glyph is `flex:none`, outside `.name`.
  Task 1 pins the CSS and the order.
- **The More menu's search:** typing "proxy" must not match every agent. The words sit outside `.name`. Task 1 pins
  `<span class="name">alpha</span>` exactly, and Task 2 that `newLink` appends the words outside it.
- **An agent's name with markup or quotes:** the tooltip and frame title escape it, words and all. Task 1 adds
  assertions to the hostile-name spec.
- **A first agent that connects after load, while agents rendered at load already have a group:** the script must
  reuse a picker's optgroup, never add a second. Task 2 pins `addOption`'s lookup.
- **Agent screens on, but no agent at load:** no optgroup until an agent comes, and then the script creates it.
  Task 1 pins no optgroup without agents, and Task 2 the creation.

---

### Task 1: The Page's Markup and Style

**Files:**
- Modify: `src/main/kotlin/io/prometheus/proxy/dashboard/ScreensHtml.kt` (`screenLink`, `tabs`, `pane`, the new
  constants)
- Modify: `src/main/kotlin/io/prometheus/proxy/dashboard/ScreensCss.kt` (the glyph's rules)
- Modify: `src/main/kotlin/io/prometheus/common/dashboard/DashboardPage.kt:69`: make `TAB_SVG` `internal`
- Test: `src/test/kotlin/io/prometheus/proxy/dashboard/ScreensHtmlTest.kt`

**Interfaces:**
- Produces, in `ScreensHtml`:
  - `const val RELAY_GLYPH_CLASS = "via"`
  - `const val THROUGH_PROXY = "through the proxy"`
  - `const val THROUGH_PROXY_GROUP = "Through the proxy"`
- Produces: `ScreensCss.CSS` styles `.via`. Task 2's script makes `<span class="via" aria-hidden="true">`.

- [ ] **Step 1: Write the failing specs** in `ScreensHtmlTest`, under "Agents' screens", using the existing `page`,
  `agents` (alpha and beta), and `attributeValues` helpers:
  - **`"an agent's screen should carry the relay glyph and words, and the pickers group the agents"`**, on
    `page(agents = agents, agentScreens = true)`:
    - `attributeValues("iframe", "frame", "title").drop(3)` is
      `["alpha, through the proxy", "beta, through the proxy"]`.
    - `<span class="via" aria-hidden="true"></span>` appears 6 times: 2 tabs, 2 entries, 2 pane bars.
    - `<span class="sr-only">through the proxy</span>` appears 4 times.
    - It contains `<span class="name">alpha</span> <span class="sr-only">through the proxy</span>`.
    - `<optgroup label="Through the proxy">` appears 5 times, once per picker.
    - In every picker, the optgroup's options are `agent.LaunchA` and `agent.LaunchB`, and no other option follows
      it. Assert with a regex over each `<select …>…</select>`: the text after `<optgroup` has exactly those two
      `value=`s.
  - **On `page()`, no agents:** the page contains neither `class="via"` nor `<optgroup`.
  - **The CSS:** `ScreensCss.CSS` contains `.via {` with `flex:none`, `-webkit-mask:var(--icon)`, and a
    `data:image/svg+xml` URL whose text contains `M5.2 5.7a4 4 0 0 0 0 5.6`. Inside the existing
    `@media (forced-colors: active)` block, it contains `.via { forced-color-adjust:none; background:CanvasText; }`.
  - **Change** the existing agent-screens spec's `attributeValues("a", "screen", "title").drop(3)` to
    `["alpha, through the proxy", "beta, through the proxy"]`.
  - **Extend** the hostile-name spec (`&lt;b&gt;Ops &quot;A&quot;&lt;/b&gt;`): a tab's title is
    `title="&lt;b&gt;Ops &quot;A&quot;&lt;/b&gt;, through the proxy"`.

- [ ] **Step 2: Run them and see them fail.**
  Run: `./gradlew test --rerun --tests 'io.prometheus.proxy.dashboard.ScreensHtmlTest'`
  Expected: the new and changed specs FAIL, on missing `via`, the old titles, and no `optgroup`.

- [ ] **Step 3: Implement.**
  - **`ScreensHtml`:**
    - Add the three constants, with KDoc saying `screens.js` spells them too (`DashboardScriptContractTest`).
    - Add a private `Screen.relayed` (id has `Screen.AGENT_ID_PREFIX`), and a private
      `FlowContent.relayGlyph()` that renders `span(RELAY_GLYPH_CLASS)` with `aria-hidden="true"`.
    - `screenLink` renders, for a relayed screen, the glyph, the name, `" "`, `span("sr-only") { +THROUGH_PROXY }`,
      `" "`, then the state span. Other screens render as before.
    - `tabs` sets the relayed tab's `title` to `"${screen.name}, $THROUGH_PROXY"`.
    - `pane` puts the glyph before the bar's name, and sets the relayed frame's `title` to the same.
    - Its `select` lists the non-relayed screens' options, then, only if `all` has relayed screens, an
      `optgroup(label = THROUGH_PROXY_GROUP)` with theirs, each `selected` as today.
    - Update the class's KDoc and the `pane`/`screenLink` comments.
  - **`ScreensCss`:**
    - Build the glyph's data URL from `TAB_SVG` and the spec's shapes, as `DashboardCss.TAB_ICONS` does.
    - Add `.via { flex:none; width:14px; height:14px; background:var(--ink-3); --icon:url(...);` plus the mask
      declarations of `.nav a::before`, and `}`.
    - Add `.pane-bar .via { width:12px; height:12px; }`, and
      `.nav a.screen:hover .via, .menu a.entry:hover .via { background:var(--ink-2); }`.
    - Add the forced-colours rule to the existing `@media (forced-colors: active)` block. Add a comment like the
      neighbouring ones.

- [ ] **Step 4: Run them and see them pass, with the page's other specs.**
  Run:
  `./gradlew test --rerun --tests 'io.prometheus.proxy.dashboard.ScreensHtmlTest' --tests 'io.prometheus.proxy.dashboard.ScreensScriptTest' --tests 'io.prometheus.proxy.dashboard.AgentScreensScriptTest'`
  Expected: PASS.

- [ ] **Step 5: Lint, then commit.**
  `./gradlew detekt lintKotlinMain lintKotlinTest`, then
  `git add` the four files and commit with "Mark the agents shown through the proxy on the screens page's markup".

### Task 2: The Script's New Agents

**Files:**
- Modify: `src/main/resources/io/prometheus/dashboard/screens.js` (`newLink`, `newPane`, `addScreen`, the new
  `addOption`, two constants)
- Test: `src/test/kotlin/io/prometheus/proxy/dashboard/AgentScreensScriptTest.kt`
- Test: `src/test/kotlin/io/prometheus/common/dashboard/DashboardScriptContractTest.kt`

**Interfaces:**
- Consumes: the three `ScreensHtml` constants from Task 1, and `RELAY_GLYPH_CLASS`'s markup from Task 1's
  `relayGlyph`.
- Produces, in `screens.js`:
  - `var RELAYED_WORDS = 'through the proxy';` and `var RELAYED_GROUP = 'Through the proxy';`, beside `PROXY_ID` and
    `AGENT_ID_PREFIX`;
  - `function addOption(picker, id, name)`.

- [ ] **Step 1: Write the failing specs.**
  - **`DashboardScriptContractTest`**, the `screens.js` list, add:
    - `"var RELAYED_WORDS = '${ScreensHtml.THROUGH_PROXY}';"`
    - `"var RELAYED_GROUP = '${ScreensHtml.THROUGH_PROXY_GROUP}';"`
    - `"element('span', '${ScreensHtml.RELAY_GLYPH_CLASS}')"`
  - **`AgentScreensScriptTest`**, in `"a new agent's screen should be built from text, never markup"`:
    - `body("newLink")` contains `element('span', 'via')`, `setAttribute('aria-hidden', 'true')`, and
      `element('span', 'sr-only', RELAYED_WORDS)`. The `'name'` append comes before the words, and the words before
      `'sr-only state'`.
    - `body("newPane")` contains `frame.setAttribute('title', name + ', ' + RELAYED_WORDS);` and
      `addOption(picker, other, nameOf(other))`. It no longer contains `picker.appendChild(newOption(`.
    - `body("addScreen")` contains `tab.setAttribute('title', name + ', ' + RELAYED_WORDS);`.
  - **`AgentScreensScriptTest`**, in `"a new agent's screen should go after every other, never moving a frame"`:
    replace the `picker.appendChild(newOption(id, name));` line with `addOption(picker, id, name);`.
  - **New spec, `"an agent's option should go in its picker's group, made once"`:**
    - `body("addOption")` contains `id.indexOf(AGENT_ID_PREFIX) !== 0`, `picker.querySelector('optgroup')`,
      `element('optgroup')`, `setAttribute('label', RELAYED_GROUP)`, and `newOption(id, name)`.
    - In `body("addOption")`, the `querySelector('optgroup')` lookup comes before `element('optgroup')`.
  - **The page's own markup:** add `"Through the proxy"` and `"aria-hidden"` to the list that must be in both `js`
    and `page` (in "a new agent's screen should match the page's own").

- [ ] **Step 2: Run them and see them fail.**
  Run:
  `./gradlew test --rerun --tests 'io.prometheus.proxy.dashboard.AgentScreensScriptTest' --tests 'io.prometheus.common.dashboard.DashboardScriptContractTest'`
  Expected: FAIL on the missing constants, `addOption`, and the glyph.

- [ ] **Step 3: Implement in `screens.js`.**
  - Add the two constants, with a comment saying they follow `ScreensHtml`'s.
  - `newLink(id, name, cls)`: the new agent's tab or entry is always relayed. Append the glyph,
    `element('span', 'via')` with `aria-hidden` set to `true`, then the name, a space, the words span, a space, and
    the state.
  - `newPane`: put the glyph before the bar's name, and give the frame the words in its title. Build the picker with
    `addOption`.
  - `addOption(picker, id, name)`:
    - a non-agent id's option goes on `picker`;
    - an agent's goes in `picker.querySelector('optgroup')`, which is made with `RELAYED_GROUP` and appended to
      `picker` if there's none.
  - `addScreen`: set the tab's title with the words, and add each picker's option with `addOption`.
  - Update the comments above `newLink`, `newPane`, and `addScreen`. Keep each function small for CodeScene.

- [ ] **Step 4: Run the script's specs and the syntax check.**
  Run:
  `make js-check && ./gradlew test --rerun --tests 'io.prometheus.proxy.dashboard.*' --tests 'io.prometheus.common.dashboard.*'`
  Expected: `js-check: checked 3 script(s)`, and PASS.

- [ ] **Step 5: Code health, then commit.**
  `make codescene` (no new or worse finding), then `git add` the three files and commit with "Mark an agent that
  connects later as shown through the proxy".

### Task 3: Docs and the Browser Check

**Files:**
- Modify: `CHANGELOG.md`, the `[4.7.1]` `proxy.dashboard.agentScreens` entry (line ~48): add that each agent's tab,
  More menu entry, and pane bar carry a signal glyph, with "through the proxy" in its tooltip and for screen readers,
  and the panes' pickers group the agents under "Through the proxy".
- Modify: `RELEASE_NOTES.md`, the 4.7.1 "Agents' dashboards on the screens page" item (line ~92): one user-facing
  sentence saying the same.
- Modify: `website/prometheus-proxy/docs/web-dashboard.md:560-565`: one sentence, after "gets a tab after the listed
  screens, named for the agent", on the glyph and the words.
- Modify: `.claude/rules/dashboard-constraints.md`, "The screens page never moves a frame" paragraph: one sentence.
  An agent's tab, entry, and pane bar carry the relay glyph (`ScreensHtml.RELAY_GLYPH_CLASS`), its words outside
  `.name`, and each picker groups the agents in one `optgroup`, which `addOption` reuses. `ScreensHtmlTest` and
  `AgentScreensScriptTest` pin it.
- Modify: `docs/TESTING.md`, the `ScreensHtmlTest` (line ~812) and `AgentScreensScriptTest` (line ~836) entries: a
  clause each for the glyph, the words, and the group.

- [ ] **Step 1: Write the docs.**
  The changelog stays concise and the release notes user-facing (memory: changelog-and-release-notes). Docs headings
  are untouched.

- [ ] **Step 2: Run the docs' specs.**
  Run:
  `rm -rf build/test-results && ./gradlew unitTest --rerun --tests 'io.prometheus.misc.*'`
  Expected: PASS (`TestingGuideTest`, `WebsiteConfigKeysTest`, and the rest).

- [ ] **Step 3: Check it in a browser.**
  - Build `./gradlew proxyJar agentJar`, and run the session's screens smoke driver
    (`smoke-driver/smoke.mjs` and `backforward.mjs` in the scratchpad, against a proxy with `agentScreens = true`)
    with these checks added:
    - the agent's tab has a visible `.via` 14px wide, its `title` ends with `, through the proxy`, and the last
      option of every pane's picker sits in an `optgroup` labelled `Through the proxy`;
    - the More menu's search for "proxy" doesn't match the agent's entry;
    - a dot change moves no tab: the `getBoundingClientRect().x` of every tab is the same before and after the agent
      goes down.
  - Expected: every check passes, and the earlier 49 and 10 still do.
  - Take one screenshot of the tab row with an agent connected, light and dark, for the PR.

- [ ] **Step 4: The full gates.**
  Run:
  `./gradlew --continue check unitTest --rerun harnessTest --rerun koverVerify koverVerifyPerClass`
  Expected: BUILD SUCCESSFUL, 0 failures, and both Kover floors met.

- [ ] **Step 5: Commit.**
  `git add` the five docs, commit with "Say how the screens page marks the agents shown through the proxy", and add
  the design and plan docs in the same commit.

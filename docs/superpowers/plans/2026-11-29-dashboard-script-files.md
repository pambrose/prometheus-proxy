# Dashboard Scripts as Files Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Move the dashboards' JavaScript out of Kotlin strings into `.js` files served as versioned, year-cached
assets, with no change a user can see.

**Architecture:** `DashboardAssets` reads an allowlist of scripts from `io/prometheus/dashboard/` on the classpath,
versions them by a hash of their bytes, and the dashboard server's asset route serves them. A page loads `bar.js`, then
its own script, through `DashboardPage.appScript`, which hands the script its per-page values as JSON in `data-config`.
Element ids and names are literals in the files, held to the Kotlin constants by a contract spec.

**Tech Stack:** Kotlin, Ktor, kotlinx.html, kotlinx.serialization, Kotest; plain ES5-style browser JS as today; `node
--check` for syntax only.

**Spec:** `docs/superpowers/specs/2026-11-29-dashboard-script-files-design.md`

## Global Constraints

- Start from `master` after PR #627 merges, on branch `dashboard-script-files`; two PRs: Tasks 1–4, then Tasks 5–6.
- Scripts live at `src/main/resources/io/prometheus/dashboard/{bar,screens,dashboard}.js`, each valid JS as written,
  with a license header and the comments they carry today.
- `DashboardAssets.VERSION` = the first 12 hex characters of the SHA-256 of the files' bytes in `FILES` order;
  `DIR = "assets/app/$VERSION"`.
- The route serves only `FILES` at the current version, as `application/javascript; charset=UTF-8`; anything else is a
  404. The existing `CACHED_TYPES` rule gives the year-long cache; a login set means a session is needed, as for htmx.
- `bar.js` sets `window.dashboardBar = { say, showTheme }`, guards a second run, and owns the theme button: its name,
  its listeners, and the delegated click that cycles the theme. The page scripts call `window.dashboardBar.say` and
  store `window.dashboardBar.showTheme` in their guard; they never name the theme button or the live region. The
  scripts name `window.dashboardBar` and `window.htmx`, never bare globals.
- `data-config` carries only the spec's keys: `dashboard.js` `subject`, `layouts`, `defaultLayout`,
  `selectionSegment`; `screens.js` `frameWidth`. Scripts read it with
  `JSON.parse(document.currentScript.dataset.config)`. JS-only sizes and times are literals in the files.
- `dashboard.js` matches a selected row's route by prefix (`cfg.selectionSegment + '/'`, then an id with no `/`),
  never with a `RegExp` built from config.
- Until Task 5, a page script that carries `bar.js`'s text puts it before its own IIFE, never inside it, as the two
  files' load order will have it.
- The head's `THEME_SCRIPT` and the login page's `KEEP_HASH_SCRIPT` stay inline.
- CodeScene clean with no rule turned off: split `render`, `mark`, `onScreenClick`, `channel.onmessage`, `setLayout`,
  `applyAgents`, `scrapeResultOf`, and `sayCount` as each file moves.
- No Node in the Gradle build; `make js-check` runs `node --check`, failing without Node when `CI` is set, and CI's
  `build` job and `make ci-build` run it.
- Gates per task: `./gradlew detekt lintKotlinMain lintKotlinTest`, the touched specs; per PR: `make tests`,
  `./gradlew koverVerify koverVerifyPerClass`, `make codescene`, `make js-check`, and the headless Chrome smoke check.
- Every new spec is named in `docs/TESTING.md` (`TestingGuideTest`).

## Review Focus

1. **Back and forward re-run the swapped-in scripts.** Expect one set of listeners (one announcement per theme change)
   and a theme button named after the swap. Task 1 pins `bar.js`'s guard; Tasks 3 and 5 smoke-check it in Chrome.
2. **A dashboard mounted at the root** (`routeBase` empty) and one at a base path both name working script URLs. Task 1
   tests `url` both ways; Task 3 checks the screens page's tags at both.
3. **With a login set**, a script needs the page's session, and a signed-in page gets its scripts. Task 1 tests the
   route without and with a session; Task 3's harness fetches the screens page's scripts signed in.
4. **A non-ASCII character in a script** reaches the browser intact. Task 1 checks the content type's charset and that
   the served bytes equal the file's.
5. **A `data-config` value with quotes, `<`, or `&`** round-trips through the attribute. Task 2 parses the rendered tag
   back.

---

## PR 1: The Screens Page

### Task 1: Serve versioned scripts, and move the bar's script to `bar.js`

**Files:**
- Create: `src/main/kotlin/io/prometheus/common/dashboard/DashboardAssets.kt`
- Create: `src/main/resources/io/prometheus/dashboard/bar.js` (from `ThemeScript.JS`)
- Modify: `src/main/kotlin/io/prometheus/common/dashboard/DashboardServer.kt` (`assetRoutes`)
- Modify: `src/main/kotlin/io/prometheus/common/dashboard/ThemeScript.kt` (its `JS` is `bar.js`'s text until Task 5)
- Modify: `DashboardScript.kt`, `ScreensScript.kt`: each carries `ThemeScript.JS` before its IIFE instead of inside it;
  their theme-button click branches go (`bar.js` owns the click); `DashboardScript`'s guard stores
  `window.dashboardBar.showTheme`, and its `announceConn` and `say(` calls go through `window.dashboardBar.say`
- Test: `src/test/kotlin/io/prometheus/common/dashboard/DashboardAssetsTest.kt` (named in `docs/TESTING.md`);
  `DashboardResponsesTest` (the route, beside htmx's cases); `DashboardScriptTest`, `ScreensScriptTest` updates

**Interfaces:**
- Produces: `internal object DashboardAssets { val FILES: List<String>; val VERSION: String; val DIR: String;
  fun bytes(file: String): ByteArray?; fun text(file: String): String; fun url(routeBase: String, file: String): String;
  internal fun versionOf(files: List<Pair<String, ByteArray>>): String; internal fun load(names: List<String>,
  read: (String) -> ByteArray?): Map<String, ByteArray> }`, its members declared in initialization order (`FILES`, the
  loaded bytes, `VERSION`, `DIR`)
- Produces: `window.dashboardBar` with `say(text)` and `showTheme()`

- [ ] **Step 1: Write the failing tests**

```kotlin
"every script should load from the classpath" {
  DashboardAssets.FILES shouldContain "bar.js"
  DashboardAssets.FILES.forAll { DashboardAssets.bytes(it).shouldNotBeNull().size shouldBeGreaterThan 0 }
}
"the version should be the hash's prefix, and change with any script's bytes" {
  DashboardAssets.VERSION shouldMatch Regex("[0-9a-f]{12}")
  fun version(vararg files: Pair<String, String>) =
    DashboardAssets.versionOf(files.map { (name, text) -> name to text.toByteArray() })
  version("a.js" to "x", "b.js" to "y") shouldNotBe version("a.js" to "x", "b.js" to "z")
  // Bytes moved across a file boundary change it too.
  version("a.js" to "xy", "b.js" to "") shouldNotBe version("a.js" to "x", "b.js" to "y")
  version("a.js" to "x") shouldBe version("a.js" to "x")
}
"an unknown script should have no bytes, and a url for one should fail" {
  DashboardAssets.bytes("nope.js").shouldBeNull()
  shouldThrow<IllegalArgumentException> { DashboardAssets.url("/dashboard", "nope.js") }
}
"a script missing from the classpath should fail the load, naming it" {
  val missing = shouldThrow<IllegalStateException> { DashboardAssets.load(listOf("gone.js")) { null } }
  missing.message shouldContain "gone.js"
}
"a script's url should be under the base, or at the root" {
  DashboardAssets.url("/dashboard", "bar.js") shouldBe "/dashboard/assets/app/${DashboardAssets.VERSION}/bar.js"
  DashboardAssets.url("", "bar.js") shouldBe "/assets/app/${DashboardAssets.VERSION}/bar.js"
}
```

Route cases, in `DashboardResponsesTest`: a GET of each file at `DIR` is 200, `Content-Type`
`application/javascript; charset=UTF-8`, `Cache-Control` `max-age=31536000, public`, and the body equals
`DashboardAssets.bytes(file)`; `assets/app/000000000000/bar.js` and `DIR/nope.js` are 404; with a login set, no
session is refused and the page's session is a 200. In `DashboardScriptTest` and `ScreensScriptTest`: each page's
script starts with `bar.js`'s text, its own IIFE after, which names neither `cycleTheme` nor the theme button's id;
`DashboardScript`'s guard stores `window.dashboardBar.showTheme` and its connection notice calls
`window.dashboardBar.say(`. `bar.js`'s IIFE starts with
`if (window.dashboardBar) { window.dashboardBar.showTheme(); return; }` and attaches the click on `#theme-button`.

- [ ] **Step 2: Run them and see them fail**

Run: `./gradlew unitTest --tests 'io.prometheus.common.dashboard.DashboardAssetsTest' --tests
'io.prometheus.common.dashboard.DashboardResponsesTest'`
Expected: FAIL, `DashboardAssets` unresolved.

- [ ] **Step 3: Implement**

`DashboardAssets.load` reads each file once (production: `javaClass.classLoader.getResourceAsStream(
"io/prometheus/dashboard/$it")`, as `DashboardServer.readResources` does) and fails naming a missing one; `versionOf`
hashes each file's name and length before its bytes; `url` requires a file in `FILES`. `assetRoutes` adds the route
beside htmx's, responding with `ContentType.Application.JavaScript.withCharset(Charsets.UTF_8)`. `bar.js` is
`ThemeScript.JS`'s text in an IIFE with the guard and the theme button's click, exporting `window.dashboardBar`;
`ThemeScript.JS` returns `DashboardAssets.text("bar.js")`, and both page scripts carry it ahead of their IIFEs.

- [ ] **Step 4: Run them and see them pass**, with `detekt` and `lintKotlinMain lintKotlinTest`.

- [ ] **Step 5: Commit** `Serve the dashboards' scripts as versioned files, the bar's first`

### Task 2: Render a script tag with its page's data

**Files:**
- Modify: `src/main/kotlin/io/prometheus/common/dashboard/DashboardPage.kt`
- Test: `DashboardAssetsTest` (no spec covers `DashboardPage` alone)

**Interfaces:**
- Consumes: `DashboardAssets.url`
- Produces: `fun FlowContent.appScript(routeBase: String, file: String, config: JsonObject? = null)`, rendering
  `<script src="<url>" data-config="<json>"></script>`, no attribute when `config` is null

- [ ] **Step 1: Write the failing test**

```kotlin
"a script tag should carry its config as JSON that parses back exactly" {
  val config = buildJsonObject { put("subject", "a \"quoted\" <name> & co"); put("frameWidth", 1280) }
  val html = createHTML().div { appScript("/dashboard", "bar.js", config) }
  html shouldContain """src="${DashboardAssets.url("/dashboard", "bar.js")}""""
  val attr = Regex("""data-config="([^"]*)"""").find(html).shouldNotBeNull().groupValues[1]
  Json.parseToJsonElement(attr.unescapeHtml()) shouldBe config
  createHTML().div { appScript("", "bar.js") } shouldNotContain "data-config"
}
```

(`unescapeHtml`: a local helper for `&quot;`, `&lt;`, and `&gt;`, then `&amp;` last, so `&amp;quot;` isn't
unescaped twice.)

- [ ] **Step 2: Run it and see it fail.** Expected: `appScript` unresolved.
- [ ] **Step 3: Implement** with kotlinx.html's `script(src = ...)` and `attributes["data-config"] = config.toString()`.
- [ ] **Step 4: Run it and see it pass.**
- [ ] **Step 5: Commit** `Render a dashboard script's tag with its page's data`

### Task 3: Move the screens page's script to `screens.js`

**Files:**
- Create: `src/main/resources/io/prometheus/dashboard/screens.js` (from `ScreensScript.JS` with
  `AgentScreensScript.JS` in place)
- Modify: `ScreensScript.kt` (keeps the ids and the sizes the stylesheet reads, `FRAME_WIDTH` and `FRAME_HEIGHT`, and
  gains `config(): JsonObject` of `frameWidth`; its `JS` and its JS-only constants go), `ScreensHtml.kt` (loads
  `bar.js`, then `screens.js` with `ScreensScript.config()`)
- Delete: `AgentScreensScript.kt`
- Create: `src/test/kotlin/io/prometheus/common/dashboard/DashboardScriptContractTest.kt`
- Modify: `ScreensScriptTest`, `AgentScreensScriptTest` (read `DashboardAssets.text("screens.js")`; their `body(name)`
  extractors follow the file's indentation), `ScreensHtmlTest`, `harness/ProxyScreensTest`; `docs/TESTING.md`

**Interfaces:**
- Consumes: `DashboardAssets`, `appScript`, `window.dashboardBar`
- Produces: `screens.js` reading `cfg.frameWidth`, its other sizes and times literals; `ScreensScript.config():
  JsonObject`

- [ ] **Step 1: Write the failing tests**
  - `DashboardScriptContractTest`: for each file, the Kotlin constants it relies on, each as the snippet the file
    spells it in, built from the constant: for `screens.js` `STAGE_ID`, `NAV_ID`, `HANDOFF_ID`, `MORE_ID`, `MENU_ID`,
    `SEARCH_ID`, `Screen.PROXY_ID`, `Screen.ALL_ID`, `Screen.AGENT_ID_PREFIX`, `HX_REQUEST_HEADER`, and
    `DashboardScript.SCREENS_SHOWN` (as `"$SCREENS_SHOWN:"`); for `bar.js` `THEME_BUTTON_ID` (as
    `"'#$THEME_BUTTON_ID'"`), `ANNOUNCER_ID`, and `THEME_KEY`. Each snippet is read off the file as it stands at
    the move, never assumed quoted.
  - `ScreensScriptTest`: `screens.js` reads `cfg.frameWidth`, and `ScreensScript.config()` holds `FRAME_WIDTH`; the
    probe's timeout, read off the file's literal, stays under its interval, also read off the file.
  - `ScreensHtmlTest`: the page has `<script src=".../bar.js">` before `<script src=".../screens.js" data-config=...>`,
    at the current version, at a base path and at the root, and no inline script but the head's theme one.
  - `ProxyScreensTest`: signed in, the screens page's two script URLs answer 200 with the JS type.
- [ ] **Step 2: Run them and see them fail.**
- [ ] **Step 3: Implement.** First run `cs review` on the merged file, before any split, to see its findings as they
  stand (measured at design time: the seven function-level findings, no file-level one). Move the text, replacing each
  interpolation with its literal or `cfg.frameWidth`; split `render`, `mark`, `onScreenClick`, `channel.onmessage`,
  `setLayout`, and `applyAgents` until `make codescene` is clean, behavior unchanged; settle Codacy's findings on the
  file as the spec says. Splitting moves lines between functions, so the specs' `body(name)` slices follow the new
  functions. `ScreensHtml` renders the two tags where the inline script was.
- [ ] **Step 4: Run them and see them pass**, then `make codescene`, and smoke-check the screens page in headless Chrome
  against `./gradlew proxyJar`: tabs and the More menu, One/Split/All, a link's hash, probes marking a screen down and
  up, an agent tab added at the end, the theme button, back and forward.
- [ ] **Step 5: Commit** `Load the screens page's script from screens.js`

### Task 4: Check the scripts' syntax in CI, and document the files

**Files:**
- Modify: `Makefile` (`js-check`, in `make help` and `.PHONY`, and run by `ci-build`, which mirrors CI's `build` job),
  `.github/workflows/ci.yml` (`build` job step running `make js-check`)
- Modify: `AGENTS.md` (the Dashboard bullet: where the scripts live, how they're served and versioned, the hand-off,
  the contract spec), `.claude/rules/dashboard-constraints.md` (file names, and `src/main/resources/io/prometheus/
  dashboard/**` in its `paths:` front matter, so it loads when a script is edited), `docs/TESTING.md`, `CHANGELOG.md`
  (an Internal line)

- [ ] **Step 1:** `make js-check` runs `node --check` on each file in `src/main/resources/io/prometheus/dashboard/`.
  Without `node`, it fails when `CI` is set and otherwise prints a skip message and exits 0; with no `.js` file there,
  it fails rather than checking an unmatched glob. Break `screens.js` on purpose, see it fail, restore it; run it with
  `CI=true` and `node` off the `PATH`, see it fail.
- [ ] **Step 2:** Add the CI step (no new action, so nothing for zizmor to pin); `CiHygieneTest` and `TestingGuideTest`
  pass (`./gradlew unitTest --rerun --tests 'io.prometheus.misc.*'`).
- [ ] **Step 3:** The docs; `make build-site` if a website page changed.
- [ ] **Step 4: Commit** `Check the dashboard scripts' syntax, and say where they live`

PR 1 gates: `make tests`, `./gradlew koverVerify koverVerifyPerClass`, `make codescene`, `make js-check`.

---

## PR 2: The Dashboards

### Task 5: Move the dashboards' script to `dashboard.js`

**Files:**
- Create: `src/main/resources/io/prometheus/dashboard/dashboard.js` (from `DashboardScript.js`)
- Modify: `DashboardScript.kt` (becomes an `internal object` holding `SCREENS_SHOWN` and
  `config(subject, views, selectionSegment): JsonObject`; its JS and JS-only constants go), `ProxyDashboardHtml.kt`,
  `AgentDashboardHtml.kt` (`pageShell`: `bar.js`, then `dashboard.js` with the page's config, the relayed page's with
  `subject = "proxy"`, both from `appScript(homeBase, ...)`: a relayed page's `routeBase` is the agent's pages, under
  which no asset is served)
- Delete: `ThemeScript.kt` (`bar.js` is loaded as a file everywhere now)
- Modify: `DashboardScriptTest` (about half of its cases check the script through `renderFullPage(snapshot())`; those
  read `DashboardAssets.text("dashboard.js")` now, and the `body(name)` slices follow the split functions),
  `DashboardScriptContractTest` (the dashboards' constants, each as `dashboard.js` spells it: `STATUS_ID`, `NAV_ID` (as
  `"'#$NAV_ID a'"`), `SAY_ATTR` (as `"[$SAY_ATTR]"`), `VIEW_ATTR`, `TITLE_ATTR`, `COLUMN_GUIDE_ID`,
  `COLUMN_GUIDE_TOGGLE_ID`, `SCRAPE_RESULT_ID`, `MATCH_COUNT_ATTR`, `FILTER_QUERY_ID`, `FILTER_PROBLEMS_ID`,
  `HX_REQUEST_HEADER`, `SCREENS_SHOWN`, `SCRAPE_URL_ATTR`, `SCRAPE_PORT_ATTR`, `SCRAPE_ID_PREFIX`, `QUERY_PARAM`,
  `PROXY_PATH_ATTR`, `PROBLEMS_PARAM`, `PROBLEMS_ON`, `LOGOUT_ID`, `COPY_ATTR`, `ScrapeNowHtml.CLOSE_TITLE`,
  `ScrapeNowHtml.CLOSE_LABEL`; not the theme button's or the live region's, which are `bar.js`'s),
  `DashboardThemeTest` (reads `DashboardAssets.text("bar.js")` where it read `ThemeScript.JS`),
  `ProxyDashboardHtmlTest`, `AgentDashboardHtmlTest`, `RelayPagesTest` (a relayed page's tags at the proxy's base),
  the harness specs that load a dashboard page, `containers/ContainersWebDashboardTest` (fetches `bar.js` and
  `dashboard.js` beside `htmx.min.js` and `hx-ws.min.js`, which `make container-tests` runs); `docs/TESTING.md`

**Interfaces:**
- Consumes: `DashboardAssets`, `appScript`, `window.dashboardBar`
- Produces: `dashboard.js` reading `cfg.subject`, `cfg.layouts`, `cfg.defaultLayout`, `cfg.selectionSegment`; its guard
  `window['__' + cfg.subject + 'UiInit']`, storing `window.dashboardBar.showTheme`

- [ ] **Step 1: Write the failing tests**: the contract entries; `dashboard.js` reads each config key; each page's
  tags (`bar.js`, then `dashboard.js` with `{"subject":"proxy","layouts":{...},"defaultLayout":"...",
  "selectionSegment":"agents"}` for the proxy's, `"agent"` and `AgentDashboardHtml.SELECTION_SEGMENT` for the agent's,
  `"proxy"` for a relayed page), and no inline page script; a harness fetch of a dashboard page's scripts.
- [ ] **Step 2: Run them and see them fail.**
- [ ] **Step 3: Implement.** Move the text; literals for ids and names, `cfg` for the four keys; the JS-only times as
  literals; the selection matched by prefix (`var prefix = cfg.selectionSegment + '/'`: a route starting with it whose
  rest has no `/`); split `scrapeResultOf` and `sayCount` until `make codescene` is clean; settle Codacy's findings.
- [ ] **Step 4: Run them and see them pass**, then the smoke check against `proxyJar` and `agentJar`: each view and
  its filter (typed, problems only, from the URL), a row's detail pane, Scrape now with its refusals, copy buttons, the
  column guide, the connection notice on a restart, the session check after Log out, a relayed agent's page on the
  proxy, the theme button, back and forward.
- [ ] **Step 5: Commit** `Load the dashboards' script from dashboard.js`

### Task 6: Document the dashboards' move

**Files:** `AGENTS.md`, `.claude/rules/dashboard-constraints.md`, `docs/TESTING.md`, `CHANGELOG.md`

- [ ] **Step 1:** Remove the docs' references to `DashboardScript.js`, `ThemeScript`, and inline page scripts; name
  `dashboard.js`, `bar.js`, and their config.
- [ ] **Step 2:** `./gradlew unitTest --rerun --tests 'io.prometheus.misc.*'` passes.
- [ ] **Step 3: Commit** `Say the dashboards load their scripts from files`

PR 2 gates: as PR 1's.

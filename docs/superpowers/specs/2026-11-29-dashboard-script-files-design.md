# Dashboard Scripts as Files

## Intent

The dashboards' JavaScript lives in Kotlin raw strings: about 1,440 lines across `DashboardScript` (562),
`ScreensScript` (629), `AgentScreensScript` (162), and `ThemeScript` (84). Each page sends its script inline, so a
browser downloads it again with every page load, editors and linters see a Kotlin string rather than JS, and the
values Kotlin puts into it (about 80 `$NAME` interpolations) make the text something no JS tool can read as written.

This change moves the scripts into real `.js` files on the classpath, served through the dashboard server's existing
versioned, year-cached asset route, with the few values that differ per page handed over as data on the script tag.
The user chose this ("option 1") over keeping the strings with file templating, a TypeScript build, or Kotlin/JS.

## Goals

- Each script is a `.js` file under `src/main/resources/io/prometheus/dashboard/`, served at a URL that carries a
  version of its content, so a browser caches it for a year and never runs a stale one after an upgrade.
- The files are valid JavaScript as written: no placeholders, no Kotlin interpolation.
- Every dashboard behaves as it does today: the proxy's, the agent's, a relayed agent's page on the proxy, the screens
  page, with and without a login, at a base path and at the root, embedded or standalone.
- CodeScene, which will see these scripts for the first time, stays clean by the repository's rule: a function it
  rates complex is split, not excused.
- A syntax error in a script fails the build, which no test catches today.

## Non-Goals

- A `script-src` Content-Security-Policy. The move makes one possible (see Follow-ups), but adding it is its own change.
- A JS test runtime (Node, a headless browser, GraalJS) in the Gradle build. The specs keep checking the scripts' text,
  now read from the files.
- A bundler, a minifier, TypeScript, or npm dependencies.
- Moving the two one-line inline scripts: the head's theme script, which must run before the page draws or a page set
  to light flashes dark, and the login page's keep-the-hash script, which runs before any login, while the asset route
  sits behind the login.
- Any change a user can see, other than pages loading their scripts as files.

## Anti-Goals

- Two sources for a value Kotlin also uses (an element id the HTML renders, a size the stylesheet uses) with nothing
  holding them together: either the value is handed to the script, or a test pins the script's literal to the
  Kotlin constant.
- A route that serves any classpath path: the asset route stays an allowlist.
- A JS toolchain that every build, CI job, or embedder needs.

## Constraints

- PR #627 (agent screens relay) changes `DashboardScript`, `ScreensScript`, and `AgentScreensScript`. This work starts
  from `master` after #627 merges.
- The asset route (`DashboardServer.assetRoutes`) serves an allowlist of classpath resources read once, with
  `application/javascript`, which `CachingHeaders` keeps for a year (`CACHED_TYPES`). With a login set, every asset
  needs a session, as htmx's do today; only pages behind the login load the scripts.
- htmx 4 runs the scripts in content it swaps in, and every back or forward navigation swaps the page into `<body>`, so
  each script runs again then. That includes a `<script src>`: htmx 4.0.1's `#processScripts` rebuilds each swapped-in
  script with its attributes, `data-config` included, and a script built that way runs async, so on a restore `bar.js`
  and the page's script can run in either order. `DashboardScript` guards against a second run
  (`window.__<subject>UiInit`); `ThemeScript` is safe today only because it runs inside that guard, and its
  `showTheme`, which the guard stores, is hoisted from the inlined text further down the same function.
- The screens page is outside the dashboard's base (`/screens`) but loads its assets from the base, as it does htmx.
- Kover's per-class floor: a non-const `val` in a companion emits a class of its own, so new state goes in an `object`.
- CodeScene would flag the scripts as written. Measured by `cs review` on the current text, extracted:
  - the screens page: `render` (complexity 11), `mark` (9), and complex conditionals in `onScreenClick`,
    `channel.onmessage`, `setLayout`, and `mark`;
  - the agents' part of the screens page: `applyAgents` (12);
  - the dashboards: `scrapeResultOf` (9), and a complex conditional in `sayCount`.

  The screens page and its agents' part merged into one 678-line file score the same function-level findings and no
  file-level one.
- `.codacy.yml` doesn't exclude the new directory, so Codacy's JS checks see the scripts for the first time too: an
  empty `catch (e) {}`, a bare global (`htmx`), and a non-literal `RegExp` are the likely findings.

## Approaches

1. **Files served as versioned assets, with per-page data on the script tag (chosen).** Real files, cached once,
   readable and analyzable as JS; the cost is a runtime hand-off for the values that differ per page, and the string
   specs reading files.
2. **Files with placeholders, still inline.** Kotlin reads each file and fills its values in at startup. The specs keep
   working unchanged, but the files aren't valid JS for any tool, and nothing is cached.
3. **TypeScript with esbuild.** Types and modules, but a Node toolchain in Gradle, CI, and every build of the JARs.
4. **Kotlin/JS.** Shared constants at compile time, but a multiplatform build and a runtime of its own beside htmx.

## Design

### The files

| File | From | Loaded by |
|------|------|-----------|
| `bar.js` | `ThemeScript`: the theme button and the live region's `say` | every page with the bar: the dashboards and the screens page |
| `screens.js` | `ScreensScript` and `AgentScreensScript`, one file, as they already run as one script | the screens page |
| `dashboard.js` | `DashboardScript` | the proxy's dashboard, the agent's dashboard, and a relayed agent's page on the proxy |

`bar.js` owns everything about the bar's theme button and the live region: naming the button, the system theme and
`storage` listeners, and the delegated click on `#theme-button` that cycles the theme, which `screens.js` and
`dashboard.js` each attach today. It is an IIFE that sets `window.dashboardBar = { say, showTheme }`, guarded as the
page scripts are: a second run, after a history swap, calls `window.dashboardBar.showTheme()` to name the button the
swap brought, and returns. The page scripts announce with `window.dashboardBar.say(...)` (the dashboards' connection
notice included, which writes the live region itself today), and their own guard's re-run calls
`window.dashboardBar.showTheme`. So the theme button's id and the live region's are `bar.js`'s alone. The scripts name
`window.dashboardBar` and `window.htmx`, never bare globals, so a linter needs no globals list.

Since htmx runs a restored page's scripts async, in either order, each re-run relies only on what the first load set
up: `window.dashboardBar` and the page's guard both exist by then.

Each file keeps its comments, which are the scripts' documentation today, and a license header.

### Serving

A new `object DashboardAssets` (`common/dashboard/`) owns the scripts:

- `FILES`: the file names, an allowlist, each read once from `io/prometheus/dashboard/<name>` on the classpath.
- `VERSION`: the first 12 hex characters of the SHA-256 of the files' bytes, in `FILES` order. A change to any script
  changes it; a rebuild of the same sources doesn't.
- `DIR = "assets/app/$VERSION"`, and `url(routeBase, file)`.

`DashboardServer.assetRoutes` serves `"$routeBase/${DashboardAssets.DIR}/{file}"` from those bytes, as
`application/javascript; charset=UTF-8`, so the existing year-long caching applies; an unknown file, or any other
version, is a 404. A page from before an upgrade, as the back button can bring, asks for the old version and gets the
404; a reload fixes it.

### The hand-off

A script tag carries what differs per page as JSON in `data-config`, which the script reads with
`JSON.parse(document.currentScript.dataset.config)`:

- `dashboard.js`: `subject` (`"proxy"` or `"agent"`, also the guard's and the tab-focus key's name), `layouts` (the
  route segment of each view, as `{"paths":"PATHS",...}`), `defaultLayout`, and `selectionSegment`, which a selected
  row's route is matched against as a prefix (`segment + '/'`, then an id with no `/`), never built into a `RegExp`.
- `screens.js`: `frameWidth`, the one size the stylesheet shares with it (`ScreensCss` lays each All tile out at it).
  `FRAME_HEIGHT` stays in Kotlin for the stylesheet alone; the script never reads it.

A helper renders the tag: `DashboardPage.appScript(routeBase, file, config)`, `config` a kotlinx.serialization
`JsonObject` (each script's Kotlin side builds its own with `buildJsonObject`), which kotlinx.html escapes into the
attribute. The data is the server's own constants, never a request's or an agent's.

Everything else the scripts read from Kotlin today, the element ids, attribute names, header names, message keys, and
the JS-only sizes and times (the dashboards' `FILTER_DEBOUNCE_MILLIS`, `COPY_MARK_MILLIS`, `REFUSAL_CHARS`; the screens
page's `MENU_WIDTH`, `HANDOFF_WAIT_MILLIS`, `PROBE_INTERVAL_MILLIS`, `PROBE_TIMEOUT_MILLIS`, `ALL_LOAD_MARGIN`),
becomes a literal in the file, and the JS-only constants move out of Kotlin. A spec, `DashboardScriptContractTest`,
lists for each file the Kotlin constants it relies on, each as the snippet the script spells it in, built from the
constant (`"'#$THEME_BUTTON_ID'"`, `"'#$NAV_ID a'"`, `"$SCREENS_SHOWN:"`, `"[$SAY_ATTR]"`), and fails when the file
doesn't contain it, so a renamed id breaks the build rather than the page.

### Code health

Each file's CodeScene findings are fixed in the change that moves it, by splitting the function (a lookup table or a
small named helper per branch), with behavior unchanged, as the repository does for Kotlin. No rule is turned off for
the scripts. `make codescene` sees the new files through its intent-to-add index. Codacy's findings on a moved file are
fixed in the same change (a comment in an empty `catch`, `window.htmx`, the prefix match above), or, where one is the
script's intended shape, settled in `.codacy.yml` with the reason.

### The syntax check

`make js-check` runs `node --check` on each file, and CI's `build` job runs it (GitHub's Ubuntu runners have Node; no
setup action or npm install), as does `make ci-build`, which mirrors that job. Without Node it fails in CI (`CI` set),
so a runner image change can't turn the check off silently, and skips with a message only locally; it fails too when
the directory holds no script, rather than checking an unmatched glob. This adds no JS dependency to the Gradle build
or the published artifacts.

### Tests

- `DashboardAssetsTest`: every file loads from the classpath and is non-empty; the version is the hash's prefix and
  changes when any file's bytes do (`versionOf` on two byte lists); `url` at a base path and at the root.
- `DashboardServer`'s route, in `DashboardResponsesTest` beside htmx's: each file at the current version is a 200 with
  the JS type and charset and the year-long cache; an unknown file, or another version, a 404; with a login set, a
  session is needed, as for htmx.
- `DashboardScriptContractTest`: the constants above, each found in its file.
- The script specs (`ScreensScriptTest`, `AgentScreensScriptTest`, `DashboardScriptTest`) read the files through
  `DashboardAssets`, and check the config keys each script reads.
- The page specs check each page's script tags: `bar.js`, then the page's script, at the current version, with a
  `data-config` that parses to the expected values, and no inline page script left.
- The harness specs that load a page also fetch its scripts from the URLs it names, and the container suite's web
  dashboard spec fetches `bar.js` and `dashboard.js` beside htmx, so the fat JAR's packaging of them is covered.
- Each move is smoke-checked in headless Chrome against a JAR built from the branch: the theme button names and cycles
  the theme, back and forward keep one set of listeners (one announcement per change) and a named button, the Paths
  filter, Scrape now, the column guide, the screens page's layouts, probes, and agent tabs.

## Suggested Order of Work

1. **The screens page (one PR):** `DashboardAssets` and the route, `appScript`, `bar.js` (which `DashboardScript`
   carries until step 2, its text placed before the dashboards' IIFE, not inside it, so `window.dashboardBar` exists
   when the guard stores `showTheme`, as the two files' order will have it), `screens.js`, the contract spec, the
   syntax check, and the docs. The screens page is one page on one site, so it carries the infrastructure with the
   smallest blast radius.
2. **The dashboards (one PR):** `dashboard.js`; the proxy's, agent's, and relayed pages load `bar.js` and
   `dashboard.js`; `ThemeScript` goes.

## Follow-ups (not in this change)

- A `script-src 'self'` policy, with the two inline scripts allowed by their SHA-256 hashes, once nothing else is
  inline.
- JS behavior tests in a runtime, once the scripts are files a runner can load.
- A `/simplify` of the scripts with real JS tooling.

## Left to the Builder

- The exact split of each flagged function, as long as behavior is unchanged and CodeScene is clean.
- Wording of the files' comments as they leave Kotlin.

## Calls I Made (for review)

- **Literals plus a contract spec for ids and names, data only for per-page values.** The files read naturally and
  stand alone; the cost is a second spelling of each id, held to Kotlin's by the spec. All-in-config was the
  alternative: one source at runtime, but every id read through `cfg`.
- **One version for all scripts**, from their combined hash (each file's name and length hashed before its bytes, so
  moving bytes across a file boundary can't keep the version): a change to one busts the cache of all three, which
  costs a re-download of about 60 KB once per upgrade.
- **`screens.js` takes only `frameWidth` from Kotlin**: the stylesheet shares it; the screens page's other sizes and
  times are the script's alone, so they become literals, as the dashboards' do, and the spec that keeps a probe's
  timeout under its interval reads both from the file.
- **`bar.js` owns the theme button's click and the live region**, so the cross-file API is `say` and `showTheme`.
- **`screens.js` holds the agents' part**, as one file, since it already runs inside the screens script's scope.
- **Screens page first**, though `AgentScreensScript` is the smallest file: it can't move without the script it runs
  inside.
- **`node --check` in CI's `build` job**, using the runner's Node: it catches a syntax error no Kotlin spec can, without
  adding Node to Gradle.
- **Resources under `io/prometheus/dashboard/`**, a package-like path, so they never collide with an embedding app's
  resources.

# Warn on Unknown Config Keys Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** The agent, the proxy, and the Ktor plugin log one WARN at startup for each setting they don't know, naming
the nearest real one.

**Architecture:** `config/config.conf`, the tscfg schema `ConfigVals` is generated from, is copied into the jar as a
resource. A new `SettingsSchema` object in `io.prometheus.common` holds the comparison `ConfigFileKeysTest` has today,
moved to main code, plus a suggestion and the warning. `BaseOptions.loadConfig()` calls it on its own section before it
builds `ConfigVals`. The Ktor plugin checks its own `prometheus-proxy.agent` section against the names it reads.

**Tech Stack:** Kotlin, Typesafe Config, kotlin-logging, Gradle (Kotlin DSL), Kotest `StringSpec`, Logback's
`ListAppender` for log assertions.

**Spec:** `docs/superpowers/specs/2026-12-01-unknown-config-keys-design.md`

## Global Constraints

- WARN, never fail; a config that loads today loads with the same effect.
- Check only the process's own section: `agent` for the agent, `proxy` for the proxy. A shared file's other roots
  (`proxyMetricsHost`, the other side's section) are left alone.
- One source of settings: `config/config.conf`. No second list of agent or proxy keys.
- A key the schema declares with another shape (`agent.http = 5`) isn't reported as unknown: `ConfigVals` already
  rejects it.
- Messages, exactly: `"<key> isn't a setting, so it has no effect; did you mean <suggestion>?"`, or without a
  suggestion `"<key> isn't a setting, so it has no effect"`. `<key>` is the full path, a list entry with its index:
  `agent.pathConfigs[0].urll`. The Ktor plugin's keys are written `prometheus-proxy.agent.<key>`.
- Kotest `StringSpec` with an `init {}` block; collection literals (`[...]`) where the type holds; Chicago-style KDoc and
  comment voice as the surrounding code; lines of at most 120 characters.
- Every new main class needs its own tests (Kover's per-class floor).
- Commit each task on the branch at its Commit step, as the user approved; push and open the PR only when they say to.

## Review Focus

1. **Shipped configs warn about nothing.** Every `examples/*.conf`, loaded by `AgentOptions` and `ProxyOptions`, logs
   no "isn't a setting" line, including `simple.conf`, which holds both sections and `proxyMetricsHost`. (Task 2)
2. **Other roots on the classpath stay quiet.** `ConfigFactory.load()` merges an app's `application.conf` and other
   libraries' `reference.conf`. Only the `agent` or `proxy` section is checked. (Task 1: a config with an unknown root
   and an unknown key in the other section reports nothing.)
3. **Wrong case.** HOCON keys are case-sensitive, so `agent.scrapetimeoutsecs` is unknown and warns, suggesting
   `agent.scrapeTimeoutSecs`. (Task 2)
4. **A whole unknown section** (`agent.htttp { maxConcurrentClients = 2 }`) is one line, naming `agent.htttp` and
   suggesting `agent.http`, not one line per key inside it. (Tasks 1 and 2)
5. **Once per start.** The check runs where the options load the config, once, never on a reconnect. (Task 2: a
   config with one unknown key yields exactly one WARN.)

---

### Task 1: Package the schema and share the comparison

**Files:**
- Modify: `build.gradle.kts`, adding `fun Project.configureSettingsSchema()` and calling it after
  `configureDashboardIcons()` (line 260)
- Create: `src/main/kotlin/io/prometheus/common/SettingsSchema.kt`
- Modify: `src/test/kotlin/io/prometheus/misc/ConfigFileKeysTest.kt` (lines 43, 65–96, and the `undeclared` callers
  at 185, 189, 193, 235)
- Test: `src/test/kotlin/io/prometheus/common/SettingsSchemaTest.kt`

**Interfaces:**
- Produces:
  - `internal object SettingsSchema`;
  - `const val RESOURCE = "io/prometheus/common/settings-schema.conf"`;
  - `val schema: ConfigObject`, the parsed resource;
  - `data class Finding(val path: String, val declared: Boolean)`, where `declared` means the schema has the path with
    another shape;
  - `fun findings(path: String, value: ConfigValue, schema: ConfigValue?): List<Finding>`, the recursion moved from
    `ConfigFileKeysTest.undeclared`, unchanged in what it visits;
  - `fun unknownKeys(config: Config, section: String): List<String>`: the `Finding`s under `section` with
    `declared == false`, as full paths, or `[]` when `config` has no such section.

- [ ] **Step 1: Write the failing tests** in `SettingsSchemaTest`:
  - `"the packaged schema should be config/config.conf"`: the resource's text, read with
    `SettingsSchema::class.java.classLoader`, equals `File("config/config.conf").readText()`.
  - `"a key the schema doesn't declare should be reported by its full path"`:
    `unknownKeys(parse("agent { http { maxConcurrentClient = 2 } }"), "agent") shouldBe ["agent.http.maxConcurrentClient"]`.
  - `"a list entry's unknown field should be reported with its index"`:
    `agent { pathConfigs = [{ name = a, path = a, url = "http://x", urll = y }] }` gives `["agent.pathConfigs[0].urll"]`.
  - `"an unknown section should be reported once, not each key in it"`:
    `agent { htttp { maxConcurrentClients = 2, clientTimeoutSecs = 5 } }` gives `["agent.htttp"]`.
  - `"declared keys, other sections, and other roots should report nothing"`: for
    `proxyMetricsHost = h, proxy { foo = 1 }, agent { scrapeTimeoutSecs = 5 }, akka { x = 1 }`,
    `unknownKeys(it, "agent") shouldBe []`, and `unknownKeys(it, "proxy") shouldBe ["proxy.foo"]`.
  - `"a declared key of another shape should be no unknown key"`: `agent { http = 5 }` gives `[]` from
    `unknownKeys`, and `findings` on it includes `Finding("agent.http", declared = true)`.

- [ ] **Step 2: Run them to see them fail.**
  Run: `./gradlew unitTest --tests 'io.prometheus.common.SettingsSchemaTest'`
  Expected: compilation fails on `SettingsSchema`.

- [ ] **Step 3: Copy the schema into the main resources.** `configureSettingsSchema()` registers a `Sync` task,
  `copySettingsSchema`, from `config/config.conf`, renamed to `io/prometheus/common/settings-schema.conf`, into
  `layout.buildDirectory.dir("generated/settings-schema")`. It adds the task's output with
  `sourceSets.main { resources.srcDir(...) }`, as `configureDashboardIcons()` does. The comment above it says why: the
  runtime warns on keys this schema doesn't declare, and it must be the schema `ConfigVals` is generated from.

- [ ] **Step 4: Implement `SettingsSchema`** with the members above. Parse the resource with
  `ConfigFactory.parseResources(SettingsSchema::class.java.classLoader, RESOURCE)`, so a Spring Boot or Ktor class
  loader finds it. Move the KDoc of `ConfigFileKeysTest.undeclared` with the code. `Finding.declared` is true where
  today's code returns `[path]` with a non-null schema.

- [ ] **Step 5: Point `ConfigFileKeysTest` at it.** Its `schema` becomes `SettingsSchema.schema`, and its `undeclared`
  becomes `SettingsSchema.findings(...).map { it.path }`, so it reports exactly what it does today. Delete the moved
  code.

- [ ] **Step 6: Run the tests.**
  Run: `./gradlew unitTest --rerun --tests 'io.prometheus.common.SettingsSchemaTest' --tests 'io.prometheus.misc.ConfigFileKeysTest'`
  Expected: PASS, with ConfigFileKeysTest's 8 tests as before.

- [ ] **Step 7: Commit:** `git add build.gradle.kts src/main/kotlin/io/prometheus/common/SettingsSchema.kt src/test/kotlin/io/prometheus/common/SettingsSchemaTest.kt src/test/kotlin/io/prometheus/misc/ConfigFileKeysTest.kt`
  then `git commit -m "Package the settings schema and share its comparison with ConfigFileKeysTest"`.

### Task 2: The suggestion, and the agent's and proxy's warning

**Files:**
- Modify: `src/main/kotlin/io/prometheus/common/SettingsSchema.kt`
- Modify: `src/main/kotlin/io/prometheus/common/BaseOptions.kt` (`loadConfig()`, line 513, and a new abstract
  property)
- Modify: `src/main/kotlin/io/prometheus/agent/AgentOptions.kt`, `src/main/kotlin/io/prometheus/proxy/ProxyOptions.kt`
- Test: `src/test/kotlin/io/prometheus/common/SettingsSchemaTest.kt`

**Interfaces:**
- Consumes: `SettingsSchema.unknownKeys(config, section)` (Task 1).
- Produces:
  - `fun suggestion(key: String, section: String): String?`;
  - `fun warning(key: String, section: String): String`, the exact message in Global Constraints;
  - `fun warnAboutUnknownKeys(config: Config, section: String)`, which logs each `warning` at WARN on
    `SettingsSchema`'s logger;
  - `BaseOptions`: `protected abstract val configSection: String`, which `AgentOptions` sets to `"agent"` and
    `ProxyOptions` to `"proxy"`.

- [ ] **Step 1: Write the failing tests** in `SettingsSchemaTest`:
  - `"the suggestion should be the nearest declared key"`, data-driven: `agent.http.maxConcurrentClient` →
    `agent.http.maxConcurrentClients`; `agent.maxConcurrentClients` → `agent.http.maxConcurrentClients`;
    `agent.scrapeTimeoutSec` → `agent.scrapeTimeoutSecs`; `agent.scrapetimeoutsecs` → `agent.scrapeTimeoutSecs`;
    `agent.pathConfigs[0].urll` → `agent.pathConfigs[0].url`; `agent.htttp` → `agent.http`;
    `proxy.dashboard.passwrd` → `proxy.dashboard.password`; `agent.zzzzzz` → `null`.
  - `"the warning should name the key and the suggestion"`:
    `warning("agent.http.maxConcurrentClient", "agent") shouldBe "agent.http.maxConcurrentClient isn't a setting, so it has no effect; did you mean agent.http.maxConcurrentClients?"`,
    and `warning("agent.zzzzzz", "agent") shouldBe "agent.zzzzzz isn't a setting, so it has no effect"`.
  - `"an agent loading a config with an unknown key should warn once"`: the events `captureLogs<SettingsSchema>(Level.WARN)`
    collects around `agentOptionsFromConfig("agent { scrapeTimeoutSec = 5 }")` are exactly one, whose
    `formattedMessage` is the warning for `agent.scrapeTimeoutSec`.
  - `"a proxy loading a config with an unknown key should warn"`, the same with
    `proxyOptionsFromConfig("proxy { dashboard { passwrd = x } }")` and `proxy.dashboard.passwrd`.
  - `"a -D setting the schema doesn't declare should warn"`:
    `agentOptionsFromConfig("agent {}", extraArgs = ["-Dagent.http.maxConcurrentClient=2"])` warns for
    `agent.http.maxConcurrentClient`.
  - `"an embedded agent's setting() the schema doesn't declare should warn"`:
    `AgentOptions(embeddedAgent { proxy = "localhost"; setting("http.maxConcurrentClient", 2) }.toConfig())`
    warns for `agent.http.maxConcurrentClient`.
  - `"the shipped example configs should warn about nothing"`: for each `examples/*.conf` except
    `discovery-targets.conf`, building `AgentOptions` and `ProxyOptions` from it, as `DocsExamplesTest` builds them,
    logs no event whose message contains `"isn't a setting"`.

- [ ] **Step 2: Run them to see them fail.**
  Run: `./gradlew unitTest --tests 'io.prometheus.common.SettingsSchemaTest'`
  Expected: compilation fails on `suggestion`, `warning`, and `configSection`.

- [ ] **Step 3: Implement `suggestion`, `warning`, and `warnAboutUnknownKeys`.** `suggestion` picks from every path the
  schema declares under `section`, objects and list entries' fields included, a list's entries written `list[]`. It
  compares the key with its indices written `[]`, ignoring case:

  ```text
  1. Candidates whose last segment equals the key's: the one at the smallest edit distance from the whole key.
  2. Otherwise: the candidate at the smallest edit distance from the whole key, if that's at most
     max(2, the key's last segment's length / 4); otherwise none.
  3. The answer with the key's indices put back in its [] in order.
  ```

  Edit distance is Levenshtein's, written here, with no new dependency.

- [ ] **Step 4: Warn as the options load the config.** In `BaseOptions.loadConfig()`, call
  `SettingsSchema.warnAboutUnknownKeys(config, configSection)` after `readConfig(...)` and before
  `configVals = ConfigVals(config)`, so a key that's both unknown and the reason the config fails is still named. Add
  `configSection` to `AgentOptions` and `ProxyOptions`.

- [ ] **Step 5: Run the tests.**
  Run: `./gradlew unitTest --rerun --tests 'io.prometheus.common.SettingsSchemaTest' --tests 'io.prometheus.agent.AgentOptionsTest' --tests 'io.prometheus.proxy.ProxyOptionsTest' --tests 'io.prometheus.misc.*'`
  Expected: PASS.

- [ ] **Step 6: Commit:** `git add src/main/kotlin/io/prometheus src/test/kotlin/io/prometheus/common/SettingsSchemaTest.kt`
  then `git commit -m "Warn at startup for each agent or proxy setting the schema doesn't declare"`.

### Task 3: The Ktor plugin's own section

**Files:**
- Modify: `ktor-plugin/src/main/kotlin/io/prometheus/agent/ktor/FileSettings.kt`
- Modify: `ktor-plugin/src/main/kotlin/io/prometheus/agent/ktor/PrometheusProxyAgentConfig.kt` (after
  `fileSettings` is built, line 51)
- Test: `ktor-plugin/src/test/kotlin/io/prometheus/agent/ktor/PrometheusProxyAgentConfigTest.kt`

**Interfaces:**
- Produces: `FileSettings.unknownKeys(): List<String>`, keys relative to the section, a `paths` entry's as
  `paths[<i>].<key>`. `PrometheusProxyAgentConfig` logs each at WARN once, on `FileSettings`' logger, as
  `"prometheus-proxy.agent.<key> isn't a setting, so it has no effect"`, plus `"; did you mean
  prometheus-proxy.agent.<suggestion>?"` when one is close.

- [ ] **Step 1: Write the failing tests** in `PrometheusProxyAgentConfigTest`, capturing `FileSettings`' logger with a
  `ListAppender`, as its test at line 142 does:
  - `"a key of the plugin's section it doesn't read should warn, naming the nearest"`: a HOCON
    `prometheus-proxy.agent { stop-timout = 5 }` (through `HoconApplicationConfig`) warns
    `"prometheus-proxy.agent.stop-timout isn't a setting, so it has no effect; did you mean prometheus-proxy.agent.stop-timeout?"`.
  - `"every key the plugin reads, and any under labels, metrics-proxy-path-labels, and settings, should warn about nothing"`:
    a HOCON section setting each of `enabled`, `required`, `path`, `name`, `proxy`, `token`, `trust-certificate`,
    `authority`, `client-certificate`, `client-key`, `stop-timeout`, `consolidated`, `metrics-port`,
    `metrics-proxy-path`, `dashboard.port`, `dashboard.host`, `dashboard.password`, `dashboard.username`, a key under
    each of `labels`, `metrics-proxy-path-labels`, and `settings`, and a `paths` entry with `path`, `url`,
    `username`, `password`, and a `labels` key, logs no WARN. The same holds for the same settings as a
    `MapApplicationConfig`, whose lists are numbered keys.
  - `"a paths entry's key the plugin doesn't read should warn with the entry's index"`: a `paths` entry with `urll`
    warns `"prometheus-proxy.agent.paths[0].urll isn't a setting, so it has no effect; did you mean prometheus-proxy.agent.paths[0].url?"`.

- [ ] **Step 2: Run them to see them fail.**
  Run: `./gradlew :ktor-plugin:test --tests 'io.prometheus.agent.ktor.PrometheusProxyAgentConfigTest'`
  Expected: FAIL; no WARN is logged.

- [ ] **Step 3: Implement `unknownKeys()`** against two constant sets in `FileSettings`' companion: the names it reads,
  the list above, and the free sections, `labels`, `metrics-proxy-path-labels`, and `settings`, whose keys aren't its
  own; `settings`' go to the agent's check. A `paths` entry is checked against `path`, `url`, `username`, `password`,
  and `labels`. The suggestion is the nearest known name by Levenshtein distance, within the same limit as Task 2's.
  It's a small private function here, since the plugin can't call the agent's `internal` code. Read the constants from
  the same names `connection()`, `features()`, and the config's properties pass to `string()`, `boolean()`, and
  `int()`, so a renamed key can't fall out of the list.

- [ ] **Step 4: Run the tests.**
  Run: `./gradlew :ktor-plugin:test --rerun`
  Expected: PASS.

- [ ] **Step 5: Commit:** `git add ktor-plugin/src`
  then `git commit -m "Warn for a key of the Ktor plugin's section it doesn't read"`.

### Task 4: Docs, the skill, and the changelogs

**Files:**
- Modify: `llms.txt` (line 62, the "Use only settings that exist" rule)
- Modify: `plugins/prometheus-proxy/skills/prometheus-proxy/SKILL.md` (lines 43–45),
  `references/embedding.md` (line 175), and `references/troubleshooting.md` (line 52)
- Modify: `src/main/kotlin/io/prometheus/agent/EmbeddedAgentConfig.kt` (the `setting()` KDoc, line 583)
- Modify: `website/prometheus-proxy/docs/configuration/index.md` (`## Which Setting Wins`, line 36),
  `website/prometheus-proxy/docs/embedded-agent.md` (line 346), and `website/prometheus-proxy/docs/troubleshooting.md`
  (`## First Steps`, item 2)
- Modify: `docs/TESTING.md` (`SettingsSchemaTest` in the common section; the `ConfigFileKeysTest` entry says it shares
  `SettingsSchema`), `AGENTS.md` (the Configuration section: the schema is packaged as
  `io/prometheus/common/settings-schema.conf` and checked at startup), `CHANGELOG.md` and `RELEASE_NOTES.md`
  (`[Unreleased]`, New Features)

- [ ] **Step 1: Update the wording.** Wherever the docs say an unknown key "has no effect, and nothing says so", say
  instead that it has no effect and the agent or proxy logs a WARN naming it, with the nearest setting. The skill keeps
  "prefer the builder's typed methods to `setting()`". The troubleshooting entries point to the WARN line
  `… isn't a setting, so it has no effect`.

- [ ] **Step 2: Run the docs specs.**
  Run: `./gradlew unitTest --rerun --tests 'io.prometheus.misc.*'`, then `make build-site`
  Expected: PASS, including `AgentSkillTest`, `TestingGuideTest`, `WebsiteConfigKeysTest`, and `LlmsTxtTest`; the
  site's export writes 46 pages.

- [ ] **Step 3: Run the full checks.**
  Run: `./gradlew detekt lintKotlinMain lintKotlinTest`, `./gradlew :ktor-plugin:lintKotlin`, then
  `./gradlew check unitTest --rerun harnessTest --rerun`, then `./gradlew koverVerify koverVerifyPerClass -x unitTest -x harnessTest`,
  and `make codescene`.
  Expected: every one passes. A local `BindException` in a harness spec while another worktree's suite runs is a
  port clash: rerun the failed spec alone.

- [ ] **Step 4: Commit:** `git add -A`
  then `git commit -m "Say the agent and proxy warn on an unknown setting, in the docs, the skill, and the changelogs"`.

# Agent Screens Relay Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** The proxy's `/screens` page shows a tab for each connected agent that allows it, holding the agent's full
dashboard, carried over the agent's own outbound gRPC connection.

**Architecture:** Two capability flags at registration and two new gRPC streams on the agent's existing connection
(proxy→agent requests: watch, unwatch, Scrape now; agent→proxy updates: a full state in batches, then changes). The
agent encodes what `AgentSnapshot` holds as protobuf; the proxy keeps a copy per agent in `AgentRelayRegistry` and
serves the agent's four views under `<base>/agent-dashboard/<launch>/` with the agent dashboard's own renderers,
through its existing `DashboardServer` (login, guards, sessions, push loop), extended to serve a second kind of page.

**Tech Stack:** Kotlin, gRPC-Kotlin coroutine stubs, protobuf 3, Ktor (CIO, WebSockets), kotlinx.html, htmx, Kotest
`StringSpec` + MockK.

**Spec:** `docs/superpowers/specs/2026-11-28-agent-screens-relay-design.md`

## Global Constraints

- Settings: `proxy.dashboard.agentScreens` (boolean, default `false`), `agent.dashboard.showOnProxy` (boolean, default
  `true`); config-file only, no CLI flag or env var (as `scrapeNowEnabled` and `framingEnabled`); regenerate
  `ConfigVals` with `make tsconfig`.
- `agentScreens` takes effect only with the proxy's dashboard on (`dashboardEnabled`).
- Agent views live at `<base>/agent-dashboard/<launch>/`; never under `<base>/agents/` (the proxy's agent detail route).
- Agent tab IDs on `/screens` are `agent.<launch>` (a `.` that `Screen.idOf` can never produce).
- A launch ID is accepted only if it matches `^[A-Za-z0-9_-]{1,64}$`.
- Every relay message's `serializedSize` is at most `RelayCodec.MAX_MESSAGE_BYTES = 1_048_576`.
- A relay failure never ends the agent's connection; relay tasks catch with `runCatchingNonFatal`.
- Every wait that ends in a keepalive uses `receiveCatchingWithin` (`common/Channels.kt`).
- Every agent-supplied string is cut before storing (`proxy.internal.maxAgentFieldLength`) and logged only through
  `AgentValues.shownValue`; URLs pass `Utils.sanitizeUrl` again on the proxy.
- `.claude/rules/dashboard-constraints.md` applies to every page and script touched.
- `Agent` is at detekt's 40-function cap: add no function to `Agent`; properties are fine. Files ≤ 20 functions,
  classes ≤ 40, `LongMethod` 140 lines.
- Per-class line coverage ≥ 80% (`koverVerifyPerClass`), total line ≥ 95%, branch ≥ 87%.
- Tests: Kotest `StringSpec()` with `init {}`, files start with
  `@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")`; harness specs go in
  `src/test/kotlin/io/prometheus/harness/` with their own ports in `TestPorts` (next free block above 9768, below
  32768, not a demo's port); every new spec is named in its package's section of `docs/TESTING.md` in the task that
  adds it (`TestingGuideTest`).
- Docs-only edits need `--rerun` for the `misc/` specs (docs aren't Gradle inputs).
- Commits: the user's rule is no commit, push, or PR until they say so. At each commit step, commit only if the user
  has said to; otherwise leave the work uncommitted and go on.
- Changelog entries go in both `CHANGELOG.md` and `RELEASE_NOTES.md`, in the newest undated section.
- Before calling a phase done: `./gradlew detekt && ./gradlew lintKotlinMain lintKotlinTest && ./gradlew build -x test`,
  then `./gradlew check unitTest --rerun harnessTest --rerun`, then
  `./gradlew koverVerify koverVerifyPerClass -x unitTest -x harnessTest`, then `make codescene`.

## Review Focus

1. **An agent restarts while its tab is open** (new launch ID): the old tab stays, marked disconnected, showing its
   last state; the new launch gets a new tab; no frame reloads. Tests: Task 5 (registry), Task 10 (script).
2. **Two agents with the same name:** their tabs and titles differ. Test: Task 5.
3. **The login expires with agent tabs open:** relay pages' sockets close as the proxy's do, and the agent list's
   polling never keeps the login alive. Test: Task 7.
4. **An agent with 20,000 paths is watched:** every message stays under 1 MiB and the proxy's copy holds every path
   (up to `maxPathsPerAgent`). Tests: Task 3, Task 4.
5. **Mixed versions:** an agent predating the relay against a new proxy gets no tab and no streams; a new agent
   against a proxy predating it opens no streams; a proxy with `agentScreens` off asks for nothing. Test: Task 6c.

---

## Phase 1 — Protocol, agent sender, proxy registry (PR 1)

### Task 1: Settings, the always-kept feed and history, one shared Scrape now

**Files:**
- Modify: `config/config.conf` (proxy `dashboard {}` ~line 47-79; agent `dashboard {}` ~line 209-225)
- Regenerate: `src/main/java/io/prometheus/common/ConfigVals.java` (`make tsconfig`)
- Modify: `src/main/kotlin/io/prometheus/proxy/ProxyOptions.kt` (property near :164-170; warning in
  `assignDashboardOptions` after `if (!dashboardEnabled) return` at :349)
- Modify: `src/main/kotlin/io/prometheus/Agent.kt` (:236-273)
- Modify: `src/main/kotlin/io/prometheus/agent/dashboard/AgentDashboardService.kt` (:78)
- Test: `src/test/kotlin/io/prometheus/common/ConfigValsTest.kt`, `src/test/kotlin/io/prometheus/proxy/ProxyOptionsTest.kt`,
  `src/test/kotlin/io/prometheus/agent/AgentDashboardWiringTest.kt` (create)

**Interfaces:**
- Produces: `ProxyOptions.dashboardAgentScreens: Boolean` (internal, `dashboardEnabled && configVals.proxy.dashboard.agentScreens`);
  `ProxyOptions.agentScreensWarning(): String?` (internal; non-null exactly when `dashboardAgentScreens` and no
  `proxy.dashboard.password`); `Agent.showsOnProxy: Boolean` (internal val, `agentConfigVals.dashboard.showOnProxy`);
  `Agent.scrapeNow: AgentScrapeNow?` (internal, `by lazy`, non-null iff `agent.dashboard.scrapeNowEnabled`).

- [ ] **Step 1: Add the settings to `config/config.conf`** and run `make tsconfig`.

```hocon
    agentScreens = false                          // A /screens tab for each connected agent that allows it, its dashboard shown through the proxy
```
```hocon
    showOnProxy = true                            // Lets a proxy with proxy.dashboard.agentScreens on show this dashboard, through the agent's connection
```

- [ ] **Step 2: Write the failing tests**

```kotlin
// ConfigValsTest
"proxy.dashboard.agentScreens should default to false and agent.dashboard.showOnProxy to true" {
  proxyConfigVals().dashboard.agentScreens.shouldBeFalse()
  agentConfigVals().dashboard.showOnProxy.shouldBeTrue()
}
// ProxyOptionsTest
"dashboardAgentScreens should be off while the dashboard is off, whatever the setting" {
  proxyOptions("-Dproxy.dashboard.agentScreens=true").dashboardAgentScreens.shouldBeFalse()
  proxyOptions("--dashboard", "-Dproxy.dashboard.agentScreens=true").dashboardAgentScreens.shouldBeTrue()
}
"agentScreensWarning should name the missing password only when agent screens are on without one" {
  proxyOptions("--dashboard", "-Dproxy.dashboard.agentScreens=true").agentScreensWarning()
    .shouldNotBeNull() shouldContain "proxy.dashboard.password"
  proxyOptions("--dashboard", "-Dproxy.dashboard.agentScreens=true", "-Dproxy.dashboard.password=pw")
    .agentScreensWarning().shouldBeNull()
  proxyOptions("--dashboard").agentScreensWarning().shouldBeNull()
}
// AgentDashboardWiringTest (new)
"an agent should keep its activity feed and scrape history with its dashboard off while it shows on the proxy" {
  agent().run { activityLog.shouldNotBeNull(); scrapeHistory.shouldNotBeNull(); dashboardService.shouldBeNull() }
}
"an agent with showOnProxy off and its dashboard off should keep neither" {
  agent("-Dagent.dashboard.showOnProxy=false").run { activityLog.shouldBeNull(); scrapeHistory.shouldBeNull() }
}
"the agent's dashboard and the relay should share one Scrape now" {
  agent("--dashboard").scrapeNow.shouldNotBeNull()
  agent("-Dagent.dashboard.scrapeNowEnabled=false").scrapeNow.shouldBeNull()
}
```
Use whatever helpers the neighbouring specs use to build options and an unstarted `Agent` (e.g.
`Agent(AgentOptions(args, false), testMode = true)`); `proxyOptions(...)`/`agent(...)` above are local helpers.

- [ ] **Step 3: Run them to verify they fail.** Run:
  `./gradlew test --tests 'io.prometheus.common.ConfigValsTest' --tests 'io.prometheus.proxy.ProxyOptionsTest' --tests 'io.prometheus.agent.AgentDashboardWiringTest'`.
  Expected: FAIL (unresolved `dashboardAgentScreens`, `showsOnProxy`, `scrapeNow`).

- [ ] **Step 4: Implement.** `activityLog` and `scrapeHistory` are created when
  `options.dashboardEnabled || showsOnProxy`; update the KDoc comment above them. `AgentDashboardService` takes its
  Scrape now from `agent.scrapeNow` instead of building one. `ProxyOptions.assignDashboardOptions` logs
  `agentScreensWarning()` at WARN when non-null. Existing specs that assert `activityLog` is null with the dashboard off
  now pass `-Dagent.dashboard.showOnProxy=false`.

- [ ] **Step 5: Run the tests to verify they pass** (same command). Expected: PASS. Then run
  `./gradlew test --tests 'io.prometheus.agent.*'` and fix any spec that assumed a null feed.

- [ ] **Step 6: Add `AgentDashboardWiringTest` to `docs/TESTING.md`** (Unit Tests — Agent), and a "Before you upgrade"
  line to both changelogs: every agent now keeps its activity feed and per-path scrape history while
  `agent.dashboard.showOnProxy` is on (the default), bounded by `activityLogSize` and `pathHistorySize`.

- [ ] **Step 7: Commit** (see Global Constraints): `git commit -m "Add the agent screens settings, and keep the feed and history for the relay"`

### Task 2: Protocol messages and the agent's encoder

**Files:**
- Modify: `src/main/proto/proxy_service.proto`
- Create: `src/main/kotlin/io/prometheus/agent/relay/RelayCodec.kt`
- Test: `src/test/kotlin/io/prometheus/agent/relay/RelayCodecTest.kt`

**Interfaces:**
- Produces (proto, generated classes in `io.prometheus.grpc`): the messages below.
- Produces: `internal object RelayCodec` with `const val MAX_MESSAGE_BYTES = 1_048_576`,
  `fun header(snapshot: AgentSnapshot): RelayHeader`, `fun path(view: AgentPathView): RelayPath`,
  `fun settings(groups: List<SettingsGroup>): List<RelaySettingsGroup>`,
  `fun activity(entries: List<AgentActivityEntry>): List<RelayActivityEntry>`,
  `fun summary(summary: ScrapeSummary): RelayScrapeSummary`.

- [ ] **Step 1: Add to `proxy_service.proto`.** Comment every field as the file's others are (what it is, and that it's
  additive both ways).

```proto
// In RegisterAgentRequest:
  bool dashboard_relay = 11;   // the agent offers its dashboard (agent.dashboard.showOnProxy)
// In RegisterAgentResponse:
  bool dashboard_relay = 7;    // the proxy wants it (proxy.dashboard.agentScreens, the agent offered, its launch accepted)

service ProxyService {
  ...
  rpc readDashboardRequestsFromProxy (AgentInfo) returns (stream DashboardRequest) {}
  rpc writeDashboardUpdatesToProxy (stream DashboardUpdate) returns (google.protobuf.Empty) {}
}

message DashboardRequest {
  oneof request_one_of {
    google.protobuf.Empty watch = 1;
    google.protobuf.Empty unwatch = 2;
    ScrapeNowRequest scrape_now = 3;
  }
  bool keepalive = 4;
}
message ScrapeNowRequest { int64 request_id = 1; string path = 2; string client = 3; }

message DashboardUpdate {
  string agent_id = 1;
  oneof update_one_of {
    RelayStart start = 2;               // begins a full state
    RelayPaths paths = 3;               // path rows to add or replace (in a full state, or after a change)
    google.protobuf.Empty end = 4;      // ends a full state
    RelayChange change = 5;
    ScrapeNowReply scrape_now = 6;
  }
  bool keepalive = 7;
}
message RelayStart {
  RelayHeader header = 1; repeated RelaySettingsGroup settings = 2;
  repeated RelayActivityEntry activity = 3; int64 activity_change_count = 4;
}
message RelayPaths { repeated RelayPath paths = 1; }
message RelayChange {
  RelayHeader header = 1; repeated string removed_paths = 2;
  RelayActivityChange activity = 3;     // absent when the feed didn't change
  repeated RelayPath paths = 4;
}
// The new feed is head followed by the old feed from index tail_from; a negative tail_from keeps none of it.
message RelayActivityChange { repeated RelayActivityEntry head = 1; int32 tail_from = 2; int64 change_count = 3; }
message RelayHeader {
  string agent_name = 1; string agent_id = 2; string launch_id = 3; int64 uptime_millis = 4; int32 backlog = 5;
  RelayConnection connection = 6; RelayDiscovery discovery = 7;   // discovery absent when the agent has none
  int32 path_history_size = 8; bool scrape_now_enabled = 9;
}
message RelayConnection {
  string state = 1; repeated RelayEndpoint endpoints = 2; int64 since_millis = 3;   // 0: unset
  int32 connects = 4; string transport = 5; bool token_set = 6;
}
message RelayEndpoint { string spec = 1; bool current = 2; RelayFailure failure = 3; }
message RelayFailure { string message = 1; int64 at_millis = 2; }
message RelayDiscovery {
  string file = 1; int32 interval_secs = 2; RelayFailure failure = 3; int32 entries = 4;
  repeated RelaySkipped skipped = 5; repeated string collisions = 6; repeated string duplicates = 7;
}
message RelaySkipped { string path = 1; string url = 2; }
message RelayPath {
  string path = 1; string source = 2; string url = 3; string state = 4; string name = 5; string labels = 6;
  RelayRegistrationFailure failure = 7; RelayFilter filter = 8; repeated RelayScrape history = 9;
}
message RelayRegistrationFailure {
  RelayFailure reason = 1; bool refused = 2; bool retrying = 3;
  int64 retry_in_millis = 4;   // -1: no retry scheduled
  bool taken_over = 5;
}
message RelayFilter {
  repeated string allow = 1; repeated string deny = 2; int64 lines_dropped = 3; int64 bytes_saved = 4;
  string failed_open = 5;      // empty: none
}
message RelayScrape {
  int32 status_code = 1; string outcome = 2; int64 duration_millis = 3; int64 bytes = 4; int64 filtered_bytes = 5;
  bool gzipped = 6; bool chunked = 7; string failure = 8; bool from_proxy_dashboard = 9; int64 at_millis = 10;
}
message RelaySettingsGroup { string title = 1; repeated RelaySetting rows = 2; }
message RelaySetting { string name = 1; string value = 2; int64 at_millis = 3; }   // 0: none
message RelayActivityEntry {
  int64 at_millis = 1; string kind = 2; repeated string paths = 3; int32 count = 4;
  string detail = 5; string group = 6; int32 path_count = 7;
}
message ScrapeNowReply {
  int64 request_id = 1;
  RelayScrapeSummary summary = 2;      // set for a scrape that ran
  int32 refused_status = 3; string refused_reason = 4;   // set for a refusal
}
```
`RelayScrapeSummary` has one field per `ScrapeSummary` property (`common/dashboard/ScrapeSummary.kt:47`), same names
in snake case, durations in millis. Enums travel as their `name` strings, as `path_source` does.

- [ ] **Step 2: Write the failing test** (`RelayCodecTest`):

```kotlin
"header should carry the agent-level parts, the discovery absent when the agent has none" {
  RelayCodec.header(snapshot(discovery = null)).run {
    agentName shouldBe "agent-1"; launchId shouldBe "L1"; uptimeMillis shouldBe 90_000L
    connection.state shouldBe "CONNECTED"; hasDiscovery().shouldBeFalse()
  }
}
"path should carry a registration failure's remaining retry, -1 when none is scheduled" {
  RelayCodec.path(pathView(failure = failure(retryIn = 3.seconds))).failure.retryInMillis shouldBeInRange 2_000L..3_000L
  RelayCodec.path(pathView(failure = failure(retryIn = null))).failure.retryInMillis shouldBe -1L
}
"enums should travel as their names" {
  RelayCodec.path(pathView(source = PathSource.DISCOVERED, state = PathState.RETRYING)).run {
    source shouldBe "DISCOVERED"; state shouldBe "RETRYING"
  }
}
```

- [ ] **Step 3: Run to verify it fails.** `./gradlew test --tests 'io.prometheus.agent.relay.RelayCodecTest'` → FAIL.

- [ ] **Step 4: Implement `RelayCodec`** (encode only; `Instant` → epoch millis; `TimeMark` → remaining millis, floored
  at 0; nulls as documented in the proto).

- [ ] **Step 5: Run to verify it passes.** Same command → PASS. `./gradlew build -x test` regenerates the stubs.

- [ ] **Step 6: Add `RelayCodecTest` to `docs/TESTING.md`.** Fix the specs that assert the exact set of RPCs
  (`ProxyMetricsTest.kt:460-467`'s binding-mismatch labels) and add the two RPCs to `ScrapeTracing`'s never-sampled
  list (`ScrapeTracing.kt:74`, beside `readPathNoticesFromProxy`), with a `ScrapeTracingTest` case for each.

- [ ] **Step 7: Commit:** `git commit -m "Add the dashboard relay's protocol and the agent's encoder"`

### Task 3: The agent's differ: a full state in batches, then changes

**Files:**
- Create: `src/main/kotlin/io/prometheus/agent/relay/RelayDiffer.kt`
- Test: `src/test/kotlin/io/prometheus/agent/relay/RelayDifferTest.kt`

**Interfaces:**
- Consumes: `RelayCodec` (Task 2).
- Produces: `internal class RelayDiffer(agentId: String, maxMessageBytes: Int = RelayCodec.MAX_MESSAGE_BYTES)` with
  `fun full(snapshot: AgentSnapshot): List<DashboardUpdate>`, `fun changes(snapshot: AgentSnapshot): List<DashboardUpdate>`
  (call only after `full`), `fun reset()`.

`full` emits `start` (header, settings, activity, change count), then `paths` batches, then `end`, and records what it
sent. `changes` emits one `change` (header always; `removed_paths`; `activity` only when the change count moved; as
many changed path rows as fit), then `paths` batches for the rest; a path is changed when its `RelayPath` differs from
the last one sent. Batches are filled until the next row would push `serializedSize` past `maxMessageBytes`.
Activity change: `head` = the entries of the new feed before the first entry that equals one in the last sent feed;
`tail_from` = that entry's index in the last sent feed; if the rest of the new feed isn't exactly the last sent feed
from `tail_from` (cut at its end), send the whole new feed as `head` with `tail_from = -1`.

- [ ] **Step 1: Write the failing tests**

```kotlin
"full should start, send every path in batches under the size limit, and end" {
  val updates = RelayDiffer("a1", maxMessageBytes = 4_096).full(snapshot(paths = 200))
  updates.first().hasStart().shouldBeTrue(); updates.last().hasEnd().shouldBeTrue()
  updates.filter { it.hasPaths() }.sumOf { it.paths.pathsCount } shouldBe 200
  updates.forAll { it.serializedSize shouldBeLessThanOrEqual 4_096 }
}
"an agent of 20,000 paths should go in messages of at most a MiB each" {
  val updates = RelayDiffer("a1").full(snapshot(paths = 20_000, historyPerPath = 20))
  updates.forAll { it.serializedSize shouldBeLessThanOrEqual RelayCodec.MAX_MESSAGE_BYTES }
  updates.filter { it.hasPaths() }.sumOf { it.paths.pathsCount } shouldBe 20_000
}
"changes should send the header, and only the paths that changed or went" {
  val differ = RelayDiffer("a1").apply { full(snapshot(paths = 3)) }
  val change = differ.changes(snapshot(paths = 3, changedPath = "p1", removed = "p2")).single().change
  change.pathsList.map { it.path } shouldContainExactly listOf("p1")
  change.removedPathsList shouldContainExactly listOf("p2")
  change.hasActivity().shouldBeFalse()
}
"a feed that grew at its head should send only the new lines" {
  val differ = RelayDiffer("a1").apply { full(snapshot(activity = listOf(e2, e1), changeCount = 2)) }
  differ.changes(snapshot(activity = listOf(e3, e2, e1), changeCount = 3)).single().change.activity.run {
    headList.map { it.detail } shouldContainExactly listOf(e3.detail); tailFrom shouldBe 0
  }
}
"a refolded head line should be resent and the rest kept" { /* e2 folded (count 2) over [e2, e1] → head [e2'], tailFrom 1 */ }
"reset should make the next call a full state's" { /* after reset, changes() is not allowed: full() again starts with start */ }
```

- [ ] **Step 2: Run to verify they fail.** `./gradlew test --tests 'io.prometheus.agent.relay.RelayDifferTest'` → FAIL.
- [ ] **Step 3: Implement `RelayDiffer`.**
- [ ] **Step 4: Run to verify they pass.** Same command → PASS.
- [ ] **Step 5: Add `RelayDifferTest` to `docs/TESTING.md`.**
- [ ] **Step 6: Commit:** `git commit -m "Add the relay's differ: a full state in batches, then changes"`

### Task 4: The proxy's copy of an agent's state

**Files:**
- Create: `src/main/kotlin/io/prometheus/proxy/relay/RelayDecoder.kt`
- Create: `src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt`
- Test: `src/test/kotlin/io/prometheus/proxy/relay/RelayDecoderTest.kt`, `.../RelayCopyTest.kt`

**Interfaces:**
- Consumes: the proto messages (Task 2); `RelayCodec` and `RelayDiffer` in tests only.
- Produces: `internal class RelayCut(val maxFieldLength: Int)` with `fun text(value: String): String` (cut to
  `maxFieldLength`); `internal object RelayDecoder` with `fun snapshotOf(header: RelayHeader, paths: Collection<AgentPathView>, settings: List<SettingsGroup>, activity: List<AgentActivityEntry>, activityChangeCount: Long): AgentSnapshot`,
  `fun pathOf(proto: RelayPath, cut: RelayCut): AgentPathView?`, `fun settingsOf(protos: List<RelaySettingsGroup>, cut: RelayCut): List<SettingsGroup>`,
  `fun activityOf(protos: List<RelayActivityEntry>, cut: RelayCut): List<AgentActivityEntry>`,
  `fun headerOf(proto: RelayHeader, cut: RelayCut): RelayHeader` (cut copy), `fun summaryOf(proto: RelayScrapeSummary, cut: RelayCut): ScrapeSummary`;
  `internal class RelayCopy(cut: RelayCut, maxPaths: Int)` with `fun apply(update: DashboardUpdate): Boolean` (false:
  the update is invalid and the stream should end), `val snapshot: AgentSnapshot?` (null until a full state ends),
  `val version: Long` (bumped on every visible change).

Decoding rules: unknown `state` → `PathState.PENDING`, unknown `source` → `PathSource.STATIC`, unknown connection
`state` → `ConnectionState.CONNECTING`, an activity entry of unknown `kind` is dropped; `retry_in_millis >= 0` →
`TimeSource.Monotonic.markNow() + retry_in_millis.milliseconds`; a path row whose path is empty, longer than
`maxFieldLength`, or fails `AgentValues.pathCharacterProblem` is dropped; URLs (path, skipped discovery entries) go
through `Utils.sanitizeUrl` then `cut.text`; every other string through `cut.text`. Caps: history per path 100, the
feed 1,000 entries, 50 settings groups of at most 200 rows, endpoints, filter lists, and discovery lists 1,000 each
(constants in a `RelayLimits` object in `RelayDecoder.kt`); paths beyond `maxPaths` are dropped. Clock skew (design
review): `RelayCopy` takes a `Clock` (default `Clock.System`) and, at each `start` and `change`, computes
`skew = receivedAt − header.sent_at_millis`; every agent wall-clock `Instant` it decodes (connection since, failures,
scrapes, activity, settings rows) is shifted by that skew (`sent_at_millis` 0: no shift).
`RelayCopy` invalid updates: `paths` or `change` before any `start`; `end` without a `start`; a message whose
`serializedSize` exceeds `RelayCodec.MAX_MESSAGE_BYTES`; a `RelayActivityChange` whose `tail_from` exceeds the held
feed's size.

- [ ] **Step 1: Write the failing tests**

```kotlin
// RelayDecoderTest
"a snapshot should come back as it was sent, but for the retry's mark" {
  val sent = snapshot(paths = 5, discovery = discovery(), settings = settings(), activity = activity(3))
  val differ = RelayDiffer("a1"); val copy = RelayCopy(RelayCut(1_000), maxPaths = 20_000)
  differ.full(sent).forAll { copy.apply(it).shouldBeTrue() }
  copy.snapshot.shouldNotBeNull().copy(uptime = sent.uptime) shouldBe sent.withoutRetryMarks()
}
"a path with a character the proxy refuses should be dropped" {
  RelayDecoder.pathOf(relayPath(path = "bad path"), RelayCut(1_000)).shouldBeNull()
}
"an unknown path state should show as pending, and an unknown activity kind be dropped" { ... }
"a URL's credentials should be redacted again on the proxy" {
  RelayDecoder.pathOf(relayPath(url = "http://bob:pw@host/metrics"), RelayCut(1_000))!!.url shouldNotContain "pw"
}
// RelayCopyTest
"the copy should show nothing until a full state ends, then the whole of it" { ... start + paths → snapshot null; end → 3 paths }
"changes should replace, add, and remove paths, and bump the version" { ... }
"a change before any start should be refused" { RelayCopy(RelayCut(100), 10).apply(changeUpdate()).shouldBeFalse() }
"paths past maxPaths should be dropped" { /* maxPaths = 2, full of 5 → snapshot.paths.size == 2 */ }
"an agent's 20,000 paths should all be held" { /* RelayDiffer full of 20,000 → copy.snapshot.paths.size == 20,000 */ }
"a feed change past the held feed should be refused" { ... tailFrom = held + 1 → false }
"strings should be cut to maxFieldLength" { /* agent name of 5,000 chars, RelayCut(64) → length 64 */ }
"agent times should be shifted by the clock skew" { /* sent_at 10s behind the copy's clock → a scrape at T shows at T+10s */ }
```

- [ ] **Step 2: Run to verify they fail.**
  `./gradlew test --tests 'io.prometheus.proxy.relay.RelayDecoderTest' --tests 'io.prometheus.proxy.relay.RelayCopyTest'` → FAIL.
- [ ] **Step 3: Implement `RelayDecoder` and `RelayCopy`.**
- [ ] **Step 4: Run to verify they pass.** Same command → PASS.
- [ ] **Step 5: Add both specs to `docs/TESTING.md`** (Unit Tests — Proxy).
- [ ] **Step 6: Commit:** `git commit -m "Add the proxy's bounded copy of an agent's relayed state"`

### Task 5: The proxy's relay registry

**Files:**
- Create: `src/main/kotlin/io/prometheus/proxy/relay/AgentRelayRegistry.kt`
- Test: `src/test/kotlin/io/prometheus/proxy/relay/AgentRelayRegistryTest.kt`

**Interfaces:**
- Consumes: `RelayCopy`, `RelayCut`, `RelayDecoder.summaryOf` (Task 4).
- Produces:

```kotlin
internal class AgentRelayRegistry(maxFieldLength: Int, maxPaths: Int, clock: Clock = Clock.System) {
  data class Tab(val launch: String, val title: String, val connected: Boolean, val relayUp: Boolean)
  data class Page(val title: String, val snapshot: AgentSnapshot?, val connected: Boolean, val relayUp: Boolean,
                  val stateAt: Instant?, val version: Long)
  val changes: Flow<String>                                  // a launch whose page changed
  fun register(agentId: String, launch: String, name: String, identity: String): Boolean
  fun removed(agentId: String)
  fun openRequests(agentId: String): ReceiveChannel<DashboardRequest>?
  fun openUpdates(agentId: String): Long                     // a new update stream's generation; supersedes older ones
  fun apply(agentId: String, generation: Long, update: DashboardUpdate): Boolean
  fun requestsEnded(agentId: String, requests: ReceiveChannel<DashboardRequest>)  // no-op unless current
  fun updatesEnded(agentId: String, generation: Long)                              // no-op unless current
  fun viewers(byLaunch: Map<String, Int>)                   // open sockets per launch
  suspend fun scrapeNow(launch: String, path: String, client: String, timeout: Duration = 12.seconds): ScrapeNowResult
  fun tabs(): List<Tab>                                       // connected agents' tabs, sorted by title
  fun page(launch: String): Page?
  fun isRelayed(launch: String): Boolean
}
```

Rules: one lock, a leaf (never held while calling out). `register` refuses a launch failing the launch-ID pattern, or
held by an entry (connected or not) of another non-empty identity — an entry's identity is pinned for its whole life;
a launch held by an agent of the same identity moves to the new agent ID (the newest context wins). `openRequests` returns a fresh channel (capacity 64; the previous one
closed), marks the relay up, and queues `watch` first when the launch has an open socket; `requestsEnded` (its channel still
current) marks it down and fails that agent's pending Scrape nows at once; `updatesEnded` (its generation still
current) marks it down. An update with no copy held is ignored (true) unless it's a `start`. `viewers` (open sockets per launch) sends `watch`
on the first socket and `unwatch` when none is left. Memory (design review): a connected launch's copy is dropped on
`unwatch`; a disconnected launch is kept until 10 minutes after its last socket closed, and at most 100 disconnected
launches are kept (oldest dropped first). `openUpdates` returns a new generation for the agent; `apply` with an older
generation returns false (the superseded stream ends). `removed` marks the launch
disconnected, closes its request channel, and fails its pending Scrape nows with `Refused(ServiceUnavailable, …)`.
`scrapeNow` sends `scrape_now` with a fresh request ID, bound to the agent ID it was sent to (a reply applied for any
other agent ID is ignored), and waits for the reply via `apply`; past `timeout` it returns
`Refused(GatewayTimeout, "The agent didn't answer in time")`; a launch not connected or not relayed returns
`Refused(ServiceUnavailable, …)`; a full request channel returns `Refused(TooManyRequests, …)`. Titles are
`ProxyDashboardHtml.agentLabel(name)`, with `" (" + launch.take(6) + ")"` added when two tabs would share one.

- [ ] **Step 1: Write the failing tests**

```kotlin
"a registered agent should get a tab, and a removed one lose it" { ... tabs() == [Tab("L1","a",true,false)] ; removed → [] }
"a launch ID outside the pattern should be refused" { registry().register("1", "bad id!", "a", "").shouldBeFalse() }
"a launch held by an agent of another identity should be refused" {
  registry().apply { register("1", "L1", "a", "team-a") }.register("2", "L1", "a", "team-b").shouldBeFalse()
}
"the first shown viewer should send watch, and the last to go unwatch" {
  val r = registry().apply { register("1", "L1", "a", "") }; val requests = r.openRequests("1")!!
  r.viewers(mapOf("L1" to 1)); requests.receive().hasWatch().shouldBeTrue()
  r.viewers(mapOf("L1" to 0)); requests.receive().hasUnwatch().shouldBeTrue()
}
"a reopened request stream should be told to watch again while a socket is open" { ... }
"a connected agent's copy should be dropped on unwatch" { ... page("L1")!!.snapshot.shouldBeNull() }
"a disconnected launch should be kept 10 minutes after its last socket, and at most 100 of them" { /* test clock */ }
"an update from a superseded stream should be refused" { val g1 = openUpdates("1"); openUpdates("1"); apply("1", g1, u).shouldBeFalse() }
"a Scrape now reply from another agent should be ignored" { ... }
"a launch whose disconnected entry is still kept should be refused to another identity" { ... }
"a restarted agent's new launch should get its own tab, the old one kept, disconnected, while a page shows it" {
  // L1 has a socket, then is removed; L2 registers → page("L1")!!.connected == false; tabs() == [L2's]
  // viewers(L1 to 0), 10 minutes later on the test clock → page("L1") == null
}
"two agents of the same name should get different titles" { tabs().map { it.title }.toSet() shouldHaveSize 2 }
"scrapeNow should return the agent's reply" { /* apply(scrape_now reply with the request's id) → Done(summary) */ }
"scrapeNow should time out, and fail at once for an agent that goes" { ... GatewayTimeout; removed → ServiceUnavailable }
"applying a state should emit the launch on changes, and an invalid update return false" { ... }
```

- [ ] **Step 2: Run to verify they fail.** `./gradlew test --tests 'io.prometheus.proxy.relay.AgentRelayRegistryTest'` → FAIL.
- [ ] **Step 3: Implement `AgentRelayRegistry`.**
- [ ] **Step 4: Run to verify they pass.** Same command → PASS.
- [ ] **Step 5: Add the spec to `docs/TESTING.md`.**
- [ ] **Step 6: Commit:** `git commit -m "Add the proxy's agent relay registry"`

### Task 6a: The proxy's side of the protocol

**Files:**
- Modify: `src/main/kotlin/io/prometheus/Proxy.kt` (property beside `eventBus` :207; `releaseRemovedAgent` :565-599)
- Modify: `src/main/kotlin/io/prometheus/proxy/AgentContext.kt` (`assignProperties` :186-199, properties :141-146)
- Modify: `src/main/kotlin/io/prometheus/proxy/ProxyServiceImpl.kt` (`registerAgent` :201-238; new overrides beside
  `readPathNoticesFromProxy` :465 and `writeResponsesToProxy` :623)
- Test: `src/test/kotlin/io/prometheus/proxy/ProxyServiceImplTest.kt`, `.../AgentContextTest.kt`

**Interfaces:**
- Consumes: `AgentRelayRegistry` (Task 5); `ProxyOptions.dashboardAgentScreens` (Task 1).
- Produces: `Proxy.relayRegistry: AgentRelayRegistry` (internal val; `maxFieldLength` and `maxPaths` from
  `proxy.internal.maxAgentFieldLength` / `maxPathsPerAgent`); `AgentContext.offersDashboardRelay: Boolean`; the two
  RPC overrides; `KEEPALIVE_DASHBOARD_REQUEST = dashboardRequest { keepalive = true }`.

`registerAgent` sets `dashboardRelay = isValid && proxy.options.dashboardAgentScreens && request.dashboardRelay &&
proxy.relayRegistry.register(agentId, launchId, agentName, identityName)`. `readDashboardRequestsFromProxy`: look the
context up with `readableAgentContext`, take `relayRegistry.openRequests(agentId)` (end at once when null), and emit
each request, a keepalive after `keepaliveIdle` with none (`receiveCatchingWithin`), until the channel closes or the
proxy stops; its end calls `requestsEnded(agentId, thatChannel)`. `writeDashboardUpdatesToProxy`: the agent is `CONNECTION_AGENT_ID_KEY.get()`;
it takes `relayRegistry.openUpdates(agentId)`'s generation once the agent is known and passes it to every `apply`;
with the transport filter disabled, the agent is the first non-keepalive message's `agent_id`, which must pass `isCallerBoundTo`
(else `PERMISSION_DENIED`); a later message naming another agent ends the stream with `PERMISSION_DENIED`; keepalives
are skipped; `relayRegistry.apply` returning false ends it with `INVALID_ARGUMENT`; its end (`finally`) calls
`updatesEnded(agentId, generation)`. `releaseRemovedAgent` calls `relayRegistry.removed(agentId)` after the path manager's removal.

- [ ] **Step 1: Write the failing tests** (in `ProxyServiceImplTest`, with its `createMockProxy` /
  `proxyWithRealAgentContext` helpers):

```kotlin
"registerAgent should grant the relay only to an agent that offers it, on a proxy with agent screens on" { ... }
"registerAgent should refuse the relay when the registry refuses the launch" { ... dashboardRelay.shouldBeFalse() }
"readDashboardRequestsFromProxy should send the registry's requests, and a keepalive when idle" { ... }
"readDashboardRequestsFromProxy should end when the agent is removed" { ... }
"writeDashboardUpdatesToProxy should apply updates for the connection's agent and skip keepalives" { ... }
"writeDashboardUpdatesToProxy should end with INVALID_ARGUMENT on an update the registry refuses" { ... }
"writeDashboardUpdatesToProxy without a transport filter should refuse a second agent's update" { ... PERMISSION_DENIED }
// AgentContextTest
"offersDashboardRelay should follow the agent's registration" { ... }
```
Every mocked `RegisterAgentRequest` in the proxy specs (`ProxyPathManagerTest`, `ProxyPathManagerLincheckTest`,
`AgentContextTest`) stubs `dashboardRelay` too.

- [ ] **Step 2: Run to verify they fail.**
  `./gradlew test --tests 'io.prometheus.proxy.ProxyServiceImplTest' --tests 'io.prometheus.proxy.AgentContextTest'` → FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run to verify they pass.** Same command → PASS.
- [ ] **Step 5: Commit:** `git commit -m "Serve the dashboard relay's streams on the proxy"`

### Task 6b: The agent's side of the protocol

**Files:**
- Create: `src/main/kotlin/io/prometheus/agent/relay/AgentRelay.kt`
- Modify: `src/main/kotlin/io/prometheus/agent/AgentGrpcService.kt` (`registerAgent` :582-618; stream helpers beside
  `readPathNoticesFromProxy` :733)
- Modify: `src/main/kotlin/io/prometheus/Agent.kt` (property; one `launchConnectionTask` in `launchConnectionTasks` :510-550)
- Test: `src/test/kotlin/io/prometheus/agent/relay/AgentRelayTest.kt`, `src/test/kotlin/io/prometheus/agent/AgentGrpcServiceTest.kt`

**Interfaces:**
- Consumes: `RelayDiffer` (Task 3), `RelayCodec.summary` (Task 2), `Agent.scrapeNow` / `Agent.showsOnProxy` (Task 1).
- Produces:

```kotlin
internal interface RelayTransport {
  fun requests(): Flow<DashboardRequest>
  suspend fun write(updates: Flow<DashboardUpdate>)
}
internal class AgentRelay(
  private val agentId: () -> String,
  private val snapshot: suspend () -> AgentSnapshot,
  private val changes: Flow<Any?>,          // the activity feed's writes
  private val tick: Duration,               // agent.dashboard.refreshIntervalSecs
  private val scrapeNow: AgentScrapeNow?,
  private val transport: RelayTransport,
  private val keepalive: () -> Duration,    // the write stream's keepalive interval from registration
  private val retryPause: Duration = 5.seconds,
) { suspend fun run(isLive: () -> Boolean): Nothing }
```
`AgentGrpcService`: `registerAgent` sets `dashboardRelay = agent.showsOnProxy`; `@Volatile internal var proxyWantsRelay`
from `response.dashboardRelay` (false before each registration); `internal val relayTransport: RelayTransport` over
`grpcStub.readDashboardRequestsFromProxy(agentInfo { agentId })` and `grpcStub.writeDashboardUpdatesToProxy(...)`;
`internal val writeKeepalive: Duration get() = responseKeepalive`. Scrape history recording (design review): `AgentScrapeHistory` gains `@Volatile var recording: Boolean` (`record` is a
no-op while false), set true at construction with `agent.dashboard.enabled`, and by `registerAgent` once a response
grants the relay; fix Task 1's "Before you upgrade" line in both changelogs to say the feed is kept from startup and
scrape history only once a proxy grants the relay (or with the dashboard on). `Agent`: `internal val relay: AgentRelay? by lazy`
(null unless `showsOnProxy`), and in `launchConnectionTasks`:
`if (grpcService.proxyWantsRelay) relay?.also { r -> launchConnectionTask(connectionContext, "dashboardRelay") { r.run { isConnectionLive(connectionContext) } } }`.

`run`: while `isLive()`, one attempt in a `coroutineScope`: a writer coroutine writes a flow over a `Channel(1)` of
updates (a keepalive after `keepalive()` with none, `receiveCatchingWithin`); the requests are collected: `watch` cancels
and joins any previous sender, then starts a sender coroutine (a fresh `RelayDiffer`: `full(snapshot())`, then `changes(snapshot())` on each `changes` emission,
spaced with `DashboardServer`'s `Flow.spaced(250.milliseconds)`, and every `tick`), `unwatch` cancels it, `scrape_now`
launches `scrapeNow.scrape(path, client)` and writes a `ScrapeNowReply` (a refusal `Refused(NotFound, …)` when
`scrapeNow` is null). An attempt that ends, by failure or because a stream completed, is followed by `retryPause`; a
failure is caught with `runCatchingNonFatal` and logged at WARN (cut, once per run of failures). When `isLive()` is
false, `awaitCancellation()`. `run` never returns.

- [ ] **Step 1: Write the failing tests**

```kotlin
// AgentRelayTest, with a fake RelayTransport whose requests() is a test-fed Channel and whose write() records
"watch should send a full state, then changes on each feed write" {
  // feed watch → recorded: start, paths..., end; emit on changes → a change follows
}
"unwatch should stop the updates" { ... no update recorded for 3 ticks after unwatch, keepalives aside }
"a scrape_now should be answered with the agent's result" { ... reply.requestId == 7, summary.path == "p1" }
"a scrape_now with Scrape now off should be refused" { ... refusedStatus == 404 }
"a transport failure should be retried after the pause, and never end the run" {
  // transport.requests() throws twice then works; run keeps going; the third attempt receives watch
}
"an idle write stream should send keepalives" { ... keepalive = 100.ms → keepalive updates recorded }
"a second watch should start a fresh full state only after the first sender stopped" { ... no change after the second start belongs to the first }
// AgentScrapeHistoryTest
"history should record nothing while recording is off" { ... }
// AgentGrpcServiceTest
"registerAgent should offer the relay while the agent shows on the proxy" { ... request.dashboardRelay.shouldBeTrue() }
"registerAgent should note whether the proxy wants the relay" { ... proxyWantsRelay follows response.dashboardRelay }
```

- [ ] **Step 2: Run to verify they fail.**
  `./gradlew test --tests 'io.prometheus.agent.relay.AgentRelayTest' --tests 'io.prometheus.agent.AgentGrpcServiceTest'` → FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run to verify they pass.** Same command → PASS.
- [ ] **Step 5: Add `AgentRelayTest` to `docs/TESTING.md`.**
- [ ] **Step 6: Commit:** `git commit -m "Send the agent's dashboard state to a proxy that asks for it"`

### Task 6c: End to end, and mixed versions

**Files:**
- Create: `src/test/kotlin/io/prometheus/harness/AgentRelayHarnessTest.kt`
- Modify: `src/test/kotlin/io/prometheus/common/TestPorts.kt` (`AGENT_RELAY_HTTP_PORT`, `..._GRPC_PORT`,
  `..._DASHBOARD_PORT`, next free block above 9768)

**Interfaces:**
- Consumes: everything in Tasks 1-6b; `TestUtils.startProxy` / `startAgent`, `stopAll`.

- [ ] **Step 1: Write the failing tests** (proxy with `--dashboard --dashboard_port <port>
  -Dproxy.dashboard.agentScreens=true`; agent with a target path):

```kotlin
"a watched agent's paths should reach the proxy's registry, and stop updating once unwatched" {
  // registry.viewers(L to Viewers(1,1)) → eventually page(L)!!.snapshot!!.paths has the agent's path
  // viewers(L to Viewers(0,1)) → page(L)!!.version stops changing (over 3 × refreshInterval)
}
"an agent with showOnProxy off should get no tab" { ... agent "-Dagent.dashboard.showOnProxy=false" → tabs() empty }
"a proxy with agent screens off should ask the agent for nothing" {
  ... proxy without agentScreens → agent.grpcService.proxyWantsRelay.shouldBeFalse(); registry.tabs() empty
}
"an agent predating the relay should get no tab, and still be scraped" {
  // an agent whose registration leaves dashboard_relay false (showOnProxy off stands in) → scrape through the proxy == 200
}
"the agent should keep scraping while its relay stream fails" {
  // break the relay: call proxy.relayRegistry.openRequests(agentId) from the test, which closes the proxy's read
  // stream's channel, so the stream ends → the proxy's scrape of the agent's path still answers 200, the agent's
  // context (agentId) is the same one, and once the agent retries, a shown viewer's page version moves again
}
```

- [ ] **Step 2: Run to verify they fail**, then pass once wired:
  `./gradlew test --tests 'io.prometheus.harness.AgentRelayHarnessTest'`.
- [ ] **Step 3: Add the spec to `docs/TESTING.md`** (Targeted harness specs), the gRPC section of `AGENTS.md` (the two
  streams, their ungated keepalives, and that a relay failure never ends the connection), and run the phase checks in
  Global Constraints. Run `make tla-checks` only if `AgentContextManager`, `AgentContext`'s invalidate, or
  `Proxy.removeAgentContext`'s order changed (they shouldn't).
- [ ] **Step 4: Commit:** `git commit -m "Test the dashboard relay end to end"`

---

## Phase 2 — Agent views on the proxy, and Scrape now (PR 2)

### Task 7: `DashboardServer` serves a second kind of page

**Files:**
- Modify: `src/main/kotlin/io/prometheus/common/dashboard/DashboardServer.kt` (`DashboardSite` :162-203; `events()`
  :718; `readViews` :752; `push` :869; `needsNoLogin` :417; `start()` :808)
- Modify: `src/main/kotlin/io/prometheus/common/dashboard/DashboardScript.kt` (`announce` :105-114)
- Modify: `src/main/kotlin/io/prometheus/agent/dashboard/AgentDashboardService.kt`,
  `src/main/kotlin/io/prometheus/proxy/dashboard/ProxyDashboardService.kt` (implement the new members trivially)
- Test: `src/test/kotlin/io/prometheus/common/dashboard/DashboardServerSecondPageTest.kt` (create),
  `.../DashboardScriptTest.kt`

**Interfaces:**
- Produces, on `DashboardSite<V, S>` (abstract members, no defaults, so no `$DefaultImpls` class):

```kotlin
val eventPaths: List<String>                         // extra WebSocket routes, full paths with {params}
val quietPaths: Set<String>                          // paths whose login check doesn't count as activity
fun initialView(parameters: Parameters): V?          // a socket's view before its first message
fun parseView(message: String, parameters: Parameters): V   // replaces parseView(message)
val targetedChanges: Flow<(V) -> Boolean>            // push now to the sessions whose view matches
fun viewsChanged(views: List<V?>)                    // every open session's view, after any opens, closes, or changes
```
- `DashboardServer`: a frame whose `text` is empty is not sent (and `sent` is kept); the push loop's login sweep
  covers every session, whichever route opened it.
- `DashboardScript` (design review): a `message` listener takes `{screensShown: <boolean>}` only from
  `location.origin`; on `false` it closes the page's socket and keeps the WebSocket extension from reconnecting, without
  marking the page down (no `ws-down`, no live-region message, as for a hidden document); on `true` it reconnects. A
  page with no such message (every page outside the screens page) behaves as today. The view message is unchanged.

- [ ] **Step 1: Write the failing tests** (`DashboardServerSecondPageTest` runs a `DashboardServer` with a test site
  over a real port, as the existing `DashboardServer` specs do):

```kotlin
"a socket on an extra event path should get the site's initial view, and parameters with its messages" { ... }
"a targeted change should push only to the sessions whose view matches" { ... }
"an empty frame should send nothing" { ... }
"viewsChanged should see each session's view as sockets open, change, and close" { ... }
"a quiet path should check the login without counting it as activity" {
  // a session token idle past the limit but for quiet-path requests every second → it expires
}
"sockets on an extra event path should close when the login expires" { ... SESSION_ENDED close reason }
"sockets on an extra event path should count against maxSessions" { /* maxSessions = 1: a second socket, either route, closes TRY_AGAIN_LATER */ }
// DashboardScriptTest
"a hidden screen should close its socket, which only a same-origin message does" {
  js shouldContain "screensShown"; js shouldContain "e.origin !== location.origin"
}
```

- [ ] **Step 2: Run to verify they fail.** `./gradlew test --tests 'io.prometheus.common.dashboard.*'` → FAIL.
- [ ] **Step 3: Implement.** The agent's site: `eventPaths = emptyList()`, `quietPaths = emptySet()`,
  `initialView = null`, `targetedChanges = emptyFlow()`, `viewsChanged` no-op; the proxy's site the same for now.
- [ ] **Step 4: Run to verify they pass**, then the dashboard specs:
  `./gradlew test --tests 'io.prometheus.common.dashboard.*' --tests '*Dashboard*'` → PASS.
- [ ] **Step 5: Add `DashboardServerSecondPageTest` to `docs/TESTING.md`.**
- [ ] **Step 6: Commit:** `git commit -m "Let the dashboard server serve a second kind of page"`

### Task 8: The agent renderers draw for the proxy

**Files:**
- Modify: `src/main/kotlin/io/prometheus/agent/dashboard/AgentDashboardHtml.kt` (`renderPage` :135-140, `pushFragment`
  :189-194)
- Modify: `src/main/kotlin/io/prometheus/agent/dashboard/AgentDashboardService.kt` (move `frame` logic out)
- Test: `src/test/kotlin/io/prometheus/agent/dashboard/AgentDashboardHtmlTest.kt`

**Interfaces:**
- Produces: `internal data class RelayChrome(val title: String, val notice: String?)`;
  `fun HTML.renderPage(snapshot: AgentSnapshot, view: AgentView, routeBase: String, loginEnabled: Boolean = false, homeBase: String = routeBase, relay: RelayChrome? = null)`
  (`homeBase` builds the assets and the logout form; with `relay`, the page's title and brand use `relay.title`, it
  renders `div#relay-notice` (holding `relay.notice`, empty when null) outside the live region, and its script's
  lost-socket message names the proxy — a second `DashboardScript` built with subject `"proxy"`); `fun pushFragment(snapshot: AgentSnapshot, view: AgentView?, routeBase: String, changed: Boolean = true, relayNotice: String? = null): String`
  (appends `div#relay-notice` with `hx-swap-oob` when non-null); `fun agentFrame(snapshot: AgentSnapshot, view: AgentView?, sent: Any?, routeBase: String, relayNotice: String? = null): DashboardFrame`
  (the `ActivityTable` / `SettingsShown` logic now in `AgentDashboardService.site.frame`, which calls it). The Paths
  view at scale (design review): `AgentLayout.PATHS` gets search fields `"path, target, or name"` and the filter form,
  matching with `RowFilter` (a path as its row shows it, with its slash); the list draws at most
  `MAX_PATH_ROWS = 500` matching rows, then `Showing 500 of N paths; search to narrow` (N the matching count); and
  `agentFrame` leaves `#path-list`'s region out of a push when its rendered text equals the one the page last got
  (kept in `sent`). The agent's own page gets all of this from the same renderers.

- [ ] **Step 1: Write the failing tests**

```kotlin
"a page drawn for the proxy should load its assets and log out at the proxy's base" {
  page(routeBase = "/dashboard/agent-dashboard/L1", homeBase = "/dashboard").run {
    this shouldContain """src="/dashboard/assets/"""; this shouldContain """action="/dashboard/logout""""
    this shouldContain """hx-ws:connect="/dashboard/agent-dashboard/L1/events""""
  }
}
"the relay notice should be outside the live region, on the page and in every push" { ... }
"agentFrame should send the Activity table only when it changed" { ... }
"the Paths view should draw at most 500 rows, say how many matched, and search by path" { /* 600 paths → 500 rows + "Showing 500 of 600 paths"; ?q=p59 → its rows */ }
"agentFrame should leave an unchanged path list out of a push" { ... }
"a relayed page should use the relay's title, and its script name the proxy" { ... }
```

- [ ] **Step 2: Run to verify they fail.** `./gradlew test --tests 'io.prometheus.agent.dashboard.AgentDashboardHtmlTest'` → FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run to verify they pass**, plus `--tests 'io.prometheus.harness.AgentWebDashboardTest'` (unchanged
  behavior on the agent's own port) → PASS.
- [ ] **Step 5: Commit:** `git commit -m "Let the agent dashboard's renderers draw under the proxy"`

### Task 9: The agent views and Scrape now on the proxy

**Files:**
- Create: `src/main/kotlin/io/prometheus/proxy/dashboard/RelayPages.kt`
- Modify: `src/main/kotlin/io/prometheus/proxy/dashboard/ProxyDashboardService.kt` (site type, routes, frame dispatch)
- Modify: `src/main/kotlin/io/prometheus/proxy/dashboard/ProxyDashboardHtml.kt` or a new `ProxyPageView.kt` (the view type)
- Test: `src/test/kotlin/io/prometheus/proxy/dashboard/RelayPagesTest.kt`,
  `src/test/kotlin/io/prometheus/harness/ProxyRelayPagesTest.kt`; `TestPorts` entries

**Interfaces:**
- Consumes: `AgentRelayRegistry` (Task 5), `DashboardSite` members (Task 7), `renderPage` / `agentFrame` (Task 8).
- Produces: `internal sealed interface ProxyPageView`; `ProxyView : ProxyPageView`;
  `internal data class RelayView(val launch: String, val agent: AgentPageView?) : ProxyPageView`
  (import `io.prometheus.agent.dashboard.AgentView as AgentPageView`; the proxy has its own `AgentView`);
  `internal class RelayPages(registry: AgentRelayRegistry, scrapeNowEnabled: Boolean)` with
  `fun Route.relayRoutes(server: DashboardServer<ProxyPageView, ProxySnapshot>)` and
  `fun frame(view: RelayView, sent: Any?, routeBase: String): DashboardFrame`; `RELAY_SEGMENT = "agent-dashboard"`.

Routes, under `"$routeBase/agent-dashboard/{launch}"`: each `AgentLayout`'s page; `paths/{path}` (detail fragment for
an htmx swap, whole page otherwise, as the agent's own); `session` (204); `scrape` (POST, behind `pageGuard`, a
`ScrapeNowLimits` of the relay's own (apart from the proxy's button's) keyed `"$launch/$path"`, then `registry.scrapeNow(launch, path, server.clientAddress(...))`,
answered with `ScrapeNowHtml.render`); the WebSocket via `eventPaths = listOf("$routeBase/agent-dashboard/{launch}/events")`.
A page request for an unknown launch, or one failing the launch-ID pattern, is a 404; a socket for a valid launch the
registry doesn't hold gets frames with the notice "This agent is no longer connected to this proxy." Every page renders with `homeBase = routeBase` and
`RelayChrome(title = the registry's tab title, notice = …)`, the notice set when the agent is disconnected ("The agent is disconnected. Showing its state from <time>.") or its relay
is down ("The agent's dashboard is unavailable. Showing its state from <time>."), and "Waiting for the agent's state…"
before the first one. The button shows only while both `snapshot.scrapeNowEnabled` and `proxy.dashboard.scrapeNowEnabled`.
`frame` returns an empty frame when the registry's `version` and the view are what `sent` recorded.
The proxy's site: `initialView` → `RelayView(launch, null)` on a relay route; `parseView` → `RelayView` there,
`ProxyView` elsewhere; `targetedChanges` maps `registry.changes` to
`{ it is RelayView && it.launch == launch }`; `viewsChanged` counts the open sessions with a `RelayView` per launch into
`registry.viewers` (a hidden page has closed its socket, so it isn't counted).

- [ ] **Step 1: Write the failing tests**

```kotlin
// RelayPagesTest (renders against a registry fed by RelayDiffer output)
"a relayed agent's page should draw its paths with the proxy's assets" { ... }
"a disconnected agent's page should say so, with the time of its state" { ... }
"an unchanged state and view should push nothing" { ... frame(...).text shouldBe "" }
// ProxyRelayPagesTest (harness: proxy with dashboard + agentScreens, agent connected)
"the agent's Paths page should be served at its launch, and 404 for an unknown one" { ... }
"the page's socket should get the agent's frames, and opening it should start the agent's updates" { ... }
"Scrape now should scrape through the relay, and need the HX-Request header" { ... 200 + sr-head; without header 403 }
"with a login set, the agent's pages should need it" { ... 401/redirect to login without the cookie }
```

- [ ] **Step 2: Run to verify they fail.**
  `./gradlew test --tests 'io.prometheus.proxy.dashboard.RelayPagesTest' --tests 'io.prometheus.harness.ProxyRelayPagesTest'` → FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run to verify they pass.** Same command → PASS; then `--tests 'io.prometheus.harness.ProxyWebDashboard*'`.
- [ ] **Step 5: Add both specs to `docs/TESTING.md`; update `.claude/rules/dashboard-constraints.md`** (the agent views
  on the proxy: drawn by the agent's renderers with `homeBase`, every action behind `pageGuard`, the relay notice outside
  the live region) and `AGENTS.md`'s Dashboard paragraph. Run the phase checks.
- [ ] **Step 6: Commit:** `git commit -m "Serve agents' dashboards on the proxy"`

---

## Phase 3 — Tabs on the screens page, the Agents view's link, docs (PR 3)

### Task 10: Agent tabs on `/screens`

**Files:**
- Modify: `src/main/kotlin/io/prometheus/proxy/ProxyOptions.kt` (`dashboardFraming` :169-170; the `/screens` base
  path `require` :363-366)
- Modify: `src/main/kotlin/io/prometheus/proxy/dashboard/ProxyDashboardService.kt` (`outsidePages` :132, `home` :135,
  the screens route :202-207, the agent list route, `quietPaths`)
- Modify: `src/main/kotlin/io/prometheus/proxy/dashboard/ProxySnapshot.kt` (`screensPage` :428)
- Modify: `src/main/kotlin/io/prometheus/proxy/dashboard/ScreensHtml.kt`, `ScreensScript.kt`, `ScreensCss.kt` if needed
- Test: `ScreensHtmlTest`, `ScreensScriptTest`, `src/test/kotlin/io/prometheus/harness/ProxyScreensTest.kt`

**Interfaces:**
- Consumes: `AgentRelayRegistry.tabs()` (Task 5), `RELAY_SEGMENT` (Task 9).
- Produces: `ProxyOptions.hasScreensPage: Boolean` (`dashboardScreens.isNotEmpty() || dashboardAgentScreens`), used by
  `Framing.of(hasScreens = …)`, the `require`, `outsidePages`, `home`, the route, and `screensPage`;
  `ScreensHtml.Page(..., agents: List<AgentRelayRegistry.Tab>)`; `GET "$routeBase/agent-screens"` → JSON array of
  `{"id": "agent.<launch>", "name": <title>, "url": "<routeBase>/agent-dashboard/<launch>", "up": <connected && relayUp>}`,
  `Cache-Control: no-store`, in `quietPaths`; `ScreensScript` functions `refreshAgents()`, `addScreen(entry)`,
  `tellShown(id)`.

Page: agent screens follow the hand-written ones, sorted by title, rendered per request (no longer lazy); their panes
carry `data-agent` and no `data-probe`. Script: `refreshAgents()` runs with the probes (every `PROBE_INTERVAL_MILLIS`,
while visible), fetching the list with `credentials: 'same-origin'` and the `HX-Request` header; a new entry gets
`addScreen` (append the pane to `#stage`, a tab before `#screens-more`, a menu entry, an `<option>` in every pane's
picker; push to `ids`, set `panes`/`tabs`/`menuItems`; measure its tab; observe it with the sizer and the loader; then
`render()`); a listed one is `mark`ed by `up`, an unlisted agent pane marked down (never removed). For agent panes (design
review), `mark` sets the tab's and menu entry's state only: never the pane's `is-down` cover (which would hide the last
state the page keeps showing) and never a reload on recovery. A 401 from the list reloads the page. Tabs are measured
(`measureTabs`/`fitTabs`) only when `addScreen` changed the set, not on every poll. `probe(id)` skips
`data-agent` panes. `tellShown(id)` posts `{screensShown: <pane is shown, and in view in All>}` to the frame's window
at `location.origin`; it runs from `render()`, the loader's callback, and each frame's `load`. Frames are still loaded
only through `setSrc`, and nothing moves.

- [ ] **Step 1: Write the failing tests**

```kotlin
// ScreensHtmlTest
"agent screens should follow the written ones, with agent. ids and no probe" { ... }
// ScreensScriptTest
"the script should add an agent's screen at the end, never moving a frame" {
  js shouldContain "function addScreen(entry)"; js shouldContain "stage.appendChild"; js shouldNotContain "insertBefore(pane"
}
"probes should skip agent panes, which take their state from the agent list" { ... }
"tellShown should post only to the page's own origin" { js shouldContain "postMessage({ screensShown:"; js shouldContain "location.origin" }
"an agent pane should never get the down cover, nor reload when it comes back" { ... }
"a 401 from the agent list should reload the page" { ... }
// ProxyScreensTest (harness)
"agent screens alone should serve /screens, frame it same-origin, and redirect the root there" { ... }
"the agent list should name each connected agent, and not keep a login alive" { ... }
"a restarted agent should appear as a new entry, its old one gone from the list" { ... }
```

- [ ] **Step 2: Run to verify they fail.**
  `./gradlew test --tests '*ScreensHtmlTest' --tests '*ScreensScriptTest' --tests 'io.prometheus.harness.ProxyScreensTest'` → FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run to verify they pass.** Same command → PASS.
- [ ] **Step 5: Update the screens rule in `.claude/rules/dashboard-constraints.md`** (agent screens appended at the
  end by `addScreen`, never moved or removed; their dots from the agent list).
- [ ] **Step 6: Commit:** `git commit -m "Show connected agents' dashboards as tabs on the screens page"`

### Task 11: The Agents view links to a tab; Settings rows

**Files:**
- Modify: `src/main/kotlin/io/prometheus/proxy/dashboard/ProxySnapshot.kt` (proxy `AgentView` :110-125: `relayed`)
- Modify: `src/main/kotlin/io/prometheus/proxy/dashboard/ProxyDashboardHtml.kt` (`agentHero` :359-390)
- Modify: `src/main/kotlin/io/prometheus/proxy/dashboard/ProxySettings.kt` (:240-253),
  `src/main/kotlin/io/prometheus/agent/dashboard/AgentSettings.kt` (:168)
- Test: `ProxyDashboardHtmlTest`, `ProxySettingsTest`, `AgentSettingsTest`

**Interfaces:**
- Produces: `AgentView.relayed: Boolean = false` (set from `relayRegistry.isRelayed(launchId)` while
  `dashboardAgentScreens`); in `agentHero`, when `relayed`, a link `a(href = "$SCREENS_PATH#agent.${agent.launchId}", target = "_top") { +"Dashboard" }`
  in `hero-meta`; Settings rows "Agent screens" (proxy) and "Show on proxy" (agent).

- [ ] **Step 1: Write the failing tests**

```kotlin
"a relayed agent's detail should link to its tab on the screens page" {
  detail(agent(relayed = true, launchId = "L1")) shouldContain """href="/screens#agent.L1""""
  detail(agent(relayed = false)) shouldNotContain "/screens#agent."
}
"the proxy's Settings should show Agent screens" { ... }
"the agent's Settings should show Show on proxy" { ... }
```

- [ ] **Step 2: Run to verify they fail**, implement, run to verify they pass:
  `./gradlew test --tests '*ProxyDashboardHtmlTest' --tests '*ProxySettingsTest' --tests '*AgentSettingsTest'`.
- [ ] **Step 3: Commit:** `git commit -m "Link each relayed agent to its tab, and show the settings"`

### Task 12: Docs and changelogs

**Files:**
- Modify: `website/prometheus-proxy/docs/configuration/proxy.md` (dashboard table ~:165-185),
  `.../configuration/agent.md` (~:563-579), `.../embedded-agent.md` ("Every Setting, Every Way" ~:314),
  `.../web-dashboard.md` (the screens section), `.../agent-dashboard.md`, `.../production.md` (~:80)
- Modify: `AGENTS.md` (Key Mechanisms: an "Agent screens" bullet), `CHANGELOG.md`, `RELEASE_NOTES.md`

- [ ] **Step 1: Write the docs.**
  - Settings rows, defaults exactly `false` / `true`:
    `` | `proxy.dashboard.agentScreens` | false | A tab on /screens for each connected agent that allows it, its dashboard shown through the proxy | ``
    and `` | `agent.dashboard.showOnProxy` | true | Lets a proxy with `proxy.dashboard.agentScreens` on show this agent's dashboard | ``.
  - `embedded-agent.md` row:
    `` | Show it on the proxy | `setting("dashboard.showOnProxy", false)` | `agent.dashboard.showOnProxy` | `settings.dashboard.showOnProxy` |   | ``.
  - `web-dashboard.md`: what agent screens show, that they need no port on the agent, the password warning (set
    `proxy.dashboard.password` or bind `proxy.dashboard.host` privately), that only shown agent tabs hold a session
    (`proxy.dashboard.maxSessions`), that only agents connected to this proxy appear, and that an active/standby pair
    shows an agent's tab only on the proxy it's connected to. `agent-dashboard.md`: `showOnProxy`, independent of
    `agent.dashboard.enabled`.
  - Changelog and release notes: the feature, under New Features; under "Before you upgrade", that embedded agents
    appear on any proxy that turns `agentScreens` on unless they opt out.
- [ ] **Step 2: Run the docs specs.**
  `./gradlew unitTest --rerun --tests 'io.prometheus.misc.*'` → PASS (`WebsiteConfigKeysTest`, `CliReferenceTest`,
  `ConfigFileKeysTest`, `TestingGuideTest`). Then `make build-site`.
- [ ] **Step 3: Run the phase checks** in Global Constraints.
- [ ] **Step 4: Commit:** `git commit -m "Document agent screens"`

Follow-up, not in this plan: switch the demos from hand-written agent screens to `agentScreens`, with their
screenshots.

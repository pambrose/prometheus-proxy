# Prometheus-Proxy Code Review — December 16, 2026

**Status:** 78 issues — 78 resolved, 0 open (13 medium, 65 low; none high). 59 are correctness defects and 19 are idiom points.

**Progress:** resolved #24, #25, #32, and #39 in #766; #5, #6, and #12 in #767; #16 and #21 in #768; #23, #26, #27, #29, #33, and #34 in #769; #54, #63, #64, and #65 in #770; #55, #56, and #57 in #771; #1, #7, and #8 in #772; #2, #3, #4, and #14 in #773; #40, #41, #42, #43, and #46 in #774; #44, #45, and #47 in #775; #17, #18, #19, #20, and #22 in #777; #30, #31, #37, and #38 in #778; #48, #49, #50, #51, #52, #53, and #71 in #779; #58, #59, #60, #61, #62, and #66 in #780; #28, #35, and #36 in #781; #9, #10, #11, #13, and #69 in #782; #15, #67, #68, #70, and #72 in #783; #73, #74, #75, #76, #77, and #78 in #784.

**Date:** 2026-12-16

**Scope:** `develop` at `624fc1a2`, 31 commits after the 4.10.0 release (tagged 2026-12-09) and 57 after the December 4 audit's base, `9dc9d3f3`. The review covers code correctness and idiomatic Kotlin; the December 4 audit (`docs/archive/CODE_REVIEW_DECEMBER_4_2026.md`) covered security. Every file of the main source was read in full: about 35,700 lines of Kotlin and proto in the root project, 1,500 in `:ktor-plugin` and `:spring-boot-starter`, and 1,750 of dashboard JavaScript. The test suite, about 89,000 lines, was swept by pattern. The build, CI, charts, demos, and docs site weren't reviewed, except where a fix touches them. Paths are relative to the repository root.

---

## 📋 Summary

✅ = fixed · 🔶 = partly fixed · ➖ = won't fix · ⬜ = open

| #  | Finding | Area | Kind | Severity | Status |
|----|---------|------|------|----------|--------|
| 1  | A consolidated registration keeps the agent's stale context of the same launch on the path, so scrapes wait until eviction | Proxy | correctness | medium | ✅ |
| 2  | An agent that never called `registerAgent` is charged to the empty identity, outside the per-identity share | Proxy | correctness | medium | ✅ |
| 3  | `ScrapeDispatch` gives back a scrape's slot and result budget before it decodes the body | Proxy | correctness | medium | ✅ |
| 4  | Consolidated merges mix OpenMetrics and text bodies under the first OK agent's content type | Proxy | correctness | medium | ✅ |
| 5  | `SdTarget.parse` refuses a host name with an underscore, so a Compose service name fails startup | Proxy | correctness | medium | ✅ |
| 6  | `formatter` and `sdBuilding` are set after the `init` block, so a proxy started from `initBlock` reads them as null | Proxy | correctness | low | ✅ |
| 7  | `PathBudget.charged` and `withoutGoneAgents` read a path's validity at different moments | Proxy | correctness | low | ✅ |
| 8  | `PathFootprint` charges nothing for a path's waiting list or its `PathEntries` index | Proxy | correctness | low | ✅ |
| 9  | Eight caller-repeatable WARN and ERROR lines are unthrottled: five on the agent port, three on the scrape port | Proxy | correctness | low | ✅ |
| 10 | `pathGlobs` accepts a blank pattern, or one with a character no path may hold | Proxy | correctness | low | ✅ |
| 11 | The proto's comments on `BINDING_MISMATCH` and `INVALID_AGENT` are stale | Proxy | correctness | low | ✅ |
| 12 | The scrape route looks paths up percent-encoded, and service discovery advertises raw paths | Proxy | correctness | low | ✅ |
| 13 | The scrape port's call log resolves each client's address by reverse DNS on the request's thread | Proxy | correctness | low | ✅ |
| 14 | `ScrapeRequestWrapper` hand-rolls a one-shot completion, with `scrapeResults` publicly settable | Proxy | idiom | low | ✅ |
| 15 | `ProxyMetrics`' lambdas shadow `PathSeries`' properties and hide a mutation in a condition | Proxy | idiom | low | ✅ |
| 16 | With auth off, the relay refuses an agent's own reconnect as `CONNECTED`, so it stays down | Relay | correctness | medium | ✅ |
| 17 | `RelayDiffer.activityChange` keeps a tail the agent cut, so the relayed feed grows to 1,000 lines | Relay | correctness | low | ✅ |
| 18 | A change crowded by removed paths sets `feedLimit` to 0 for good, emptying the relayed feed | Relay | correctness | low | ✅ |
| 19 | `RelayFootprint.header` counts UTF-8 bytes, half the heap of text past Latin-1 | Relay | correctness | low | ✅ |
| 20 | `RelayCopy.put` drops a row `RelayDecoder.pathOf` refuses without marking the copy partial | Relay | correctness | low | ✅ |
| 21 | A relayed Scrape now that races the relay's start skips the relayed limits and the proxy's log line | Relay | correctness | low | ✅ |
| 22 | Predicates with side effects apply relay state in `failPending`, `put`, and `takeChange` | Relay | idiom | low | ✅ |
| 23 | `registerPaths` fails a connect that discovery could serve, though `servesNothing` keeps it | Agent | correctness | medium | ✅ |
| 24 | `buildScrapeResults` serves a target's truncated body as a successful scrape | Agent | correctness | medium | ✅ |
| 25 | `MetricFilter` matches a counter family by a name that changes with the negotiated format | Agent | correctness | medium | ✅ |
| 26 | `triggerShutdown` swallows the `InterruptedException` from `awaitTermination` | Agent | correctness | low | ✅ |
| 27 | A connect or heartbeat cut short by the agent's own stop is logged and counted as a failure | Agent | correctness | low | ✅ |
| 28 | The assigned agent ID, a request's path, and discovery's unusable paths reach the agent's log unescaped | Agent | correctness | low | ✅ |
| 29 | A reclaim refused as `INVALID_AGENT` logs "not retrying", though the takeover is kept and retried | Agent | correctness | low | ✅ |
| 30 | Two agent counters don't start at zero, and `startAtZero` casts every metric to `Counter` | Agent | correctness | low | ✅ |
| 31 | `AgentOptions`' messages name `maxCacheAgeMins` and `maxCacheIdleMins`, keys that don't exist | Agent | correctness | low | ✅ |
| 32 | A Java `MetricsSource` that returns null fails every scrape with an NPE | Agent | correctness | low | ✅ |
| 33 | `processScrapeRequests` is both `suspend` and a `CoroutineScope` extension, under the wrong task name | Agent | idiom | low | ✅ |
| 34 | Three branches of `handleConnectionFailure` can't be reached | Agent | idiom | low | ✅ |
| 35 | The chunking loop copies each chunk twice | Agent | idiom | low | ✅ |
| 36 | File-wide `@file:Suppress("TooGenericExceptionCaught")` covers one catch in each file | Agent | idiom | low | ✅ |
| 37 | `startTimer()` skips the `collectsMetrics` guard and declares a `Timer?` it never returns | Agent | idiom | low | ✅ |
| 38 | A message-less exception shows as `null` in `ShownFailure.of` and in a debug scrape's failure reason | Agent | idiom | low | ✅ |
| 39 | `RegistryMetricsSource` ignores `escaping=`, renaming UTF-8 metric names a direct scrape keeps | Embedding | correctness | medium | ✅ |
| 40 | The starter's health indicator shows a `FAILED` agent as `proxy: reconnecting` | Embedding | correctness | low | ✅ |
| 41 | `FileSettings.boolean` rejects HOCON's `yes`, `on`, `no`, and `off` | Embedding | correctness | low | ✅ |
| 42 | No `@DslMarker` on the Ktor plugin's config, so the outer properties compile inside `agent { }` | Embedding | idiom | low | ✅ |
| 43 | `EnvironmentSetting.rejection` reports a JVM `Error` as an invalid variable | Embedding | idiom | low | ✅ |
| 44 | A config URL's user info is never sent, so the documented Basic auth fails with a 401 | Common | correctness | medium | ✅ |
| 45 | A config URL is fetched with no connect or read timeout, so a server that stalls hangs startup forever | Common | correctness | medium | ✅ |
| 46 | A blank `PROXY_HOSTNAME` names no proxy to `namesProxy` but overrides the proxy in `AgentOptions` | Common | correctness | low | ✅ |
| 47 | A config URL that fails for any reason but a 404 logs no cause | Common | correctness | low | ✅ |
| 48 | `-D` values are parsed as Java properties text, so a backslash is dropped or turned into an escape | Common | correctness | low | ✅ |
| 49 | A config file not named `.conf`, `.json`, or `.properties` can't be read | Common | correctness | low | ✅ |
| 50 | A boolean flag read from an `@file`, or given quoted, is ignored | Common | correctness | low | ✅ |
| 51 | `--log_level` never reaches `AgentHttpService`: the fat JARs' `logback.xml` pins that logger at INFO | Common | correctness | low | ✅ |
| 52 | PEM text is refused when anything comes before its first `-----BEGIN` | Common | correctness | low | ✅ |
| 53 | The config fallback finds the agent's `reference.conf` only through the context class loader | Common | correctness | low | ✅ |
| 54 | Selecting a path on the agent dashboard's Paths view drops the filter | Dashboards | correctness | medium | ✅ |
| 55 | A Paths row's screens link can load a different URL in its screen than its own `href` | Dashboards | correctness | low | ✅ |
| 56 | A Split link to an agent not yet on `/screens` is dropped for good | Dashboards | correctness | low | ✅ |
| 57 | The All loader's callback throws for a pane `removeScreen` just took out, aborting the rest of its batch | Dashboards | correctness | low | ✅ |
| 58 | `?path=//orders` loses two slashes in the proxy's Scrape now | Dashboards | correctness | low | ✅ |
| 59 | `ProxySnapshot` reads `launchId` twice, so a Dashboard link can name another launch | Dashboards | correctness | low | ✅ |
| 60 | A snapshot collect that throws escapes the socket's first push, logging ERROR on each reconnect | Dashboards | correctness | low | ✅ |
| 61 | `hostAllowlist` drops an underscore host that `webOrigin` accepts, so its Host gets a 403 | Dashboards | correctness | low | ✅ |
| 62 | `Session.login` records a stale handshake cookie, ending a Basic Auth script's socket at every tick | Dashboards | correctness | low | ✅ |
| 63 | `agentFrame` keeps the Paths list without the message count, so a dropped frame's list is never sent again | Dashboards | correctness | low | ✅ |
| 64 | The Left/Right view switch fires in a focused scroll region, blocking keyboard scrolling sideways | Dashboards | correctness | low | ✅ |
| 65 | Two routes read their segment with `call.parameters`, where a query's value overrides it | Dashboards | correctness | low | ✅ |
| 66 | `Triple` and `Pair` tuples carry named data in `goneAgentNames` and `linksCell` | Dashboards | idiom | low | ✅ |
| 67 | Elapsed times are taken as differences of wall-clock `Instant`s where a monotonic mark is at hand | Idioms | correctness | low | ✅ |
| 68 | `Pair`s of same-typed or meaning-laden values cross function and class boundaries | Idioms | idiom | low | ✅ |
| 69 | `Credentials` and `AuthEntry` are data classes whose generated `toString()` prints the secret | Idioms | idiom | low | ✅ |
| 70 | Bounded increments are hand-rolled `load`/`compareAndSet` loops where `fetchAndUpdate` does it | Idioms | idiom | low | ✅ |
| 71 | `BaseOptions.dynamicParams` exposes a `MutableMap` on a public API type | Idioms | idiom | low | ✅ |
| 72 | What a pushed frame keeps for the next push is typed `Any?` and recovered with `as?` at each layer | Idioms | idiom | low | ✅ |
| 73 | `AgentTest`'s `currentCacheSize` thread check asserts on another thread, so its failure is lost | Tests | correctness | low | ✅ |
| 74 | Several specs test local copies of a pattern or stdlib primitives instead of the production code they name | Tests | correctness | low | ✅ |
| 75 | `DataClassTest`'s metrics-config checks read back the helper's own fixed arguments | Tests | correctness | low | ✅ |
| 76 | `stopAll`'s child `CoroutineExceptionHandler` never runs, and a failing stop masks the original failure | Tests | correctness | low | ✅ |
| 77 | `AgentGrpcServiceTest` pins a crash as the expected result and leaks a channel | Tests | idiom | low | ✅ |
| 78 | `agent/AgentContextTest`'s hashCode check runs nothing, and the spec duplicates `proxy/AgentContextTest` | Tests | idiom | low | ✅ |

---

## 🧭 Headline

The review found **78 issues: none High, 13 Medium, and 65 Low**. 59 are correctness defects and 19 are idiom points. No finding breaks authentication, agent binding, or the dashboards' escaping. The Kotlin is idiomatic throughout. There is no `!!` in main code, and `kotlin.time` and `kotlin.concurrent.atomics` are used everywhere. Every stream is closed with `use {}`, and cancellation is handled on every suspend path the sweep checked. The idiom findings are small, mostly values passed as positional tuples or as `Any?`.

Six themes stand out.

- **The agent can serve a bad scrape as a good one (#24, #25, #39).**
  - A target that closes its connection early has its truncated body served as a successful scrape (#24). This is a regression from #342, reproduced against Ktor 3.6.2 CIO.
  - `MetricFilter` matches a counter family by a name that changes with the format Prometheus negotiates. A filter that keeps `foo_total` in text drops it in OpenMetrics, or the reverse (#25).
  - A registry served with `source()` ignores the scrape's `escaping=` parameter, so UTF-8 metric names come out underscored where a direct scrape keeps them (#39).
- **The proxy's budgets have gaps (#2, #3, #8).** These continue the December 4 audit's #4 and #11.
  - An agent that never called `registerAgent` is charged to the empty identity, outside the per-identity share of in-flight scrapes and result bytes (#2).
  - `ScrapeDispatch` gives back a scrape's slot and result charge before it decodes the body. Decoded and merged bodies, up to `maxUnzippedContentSizeMBytes` each, are therefore held outside every budget (#3). A gzip of 10 MiB of one byte is 10 KB, so the charge is about a thousandth of what the proxy holds.
  - A path's waiting list and its index entry aren't charged at all (#8).
- **Consolidated paths go wrong in two ways (#1, #4).**
  - A consolidated registration keeps the same launch's stale context on the path. After a half-open reconnect, every scrape of the path waits on that dead context until the stale-agent check evicts it, up to about 70 seconds at the defaults (#1). `ProxyRegistry.tla` has the same gap.
  - A merge joins OpenMetrics and text bodies under one content type, so the merged scrape fails to parse (#4).
- **Fetching a config from a URL doesn't work as documented (#44, #45, #47).** The documented `http://user:pass@host/agent.conf` fails with a 401, because the user info is never sent. A server that stalls hangs startup forever, because there is no timeout. And a failure logs no cause but for a 404. All three were reproduced with Typesafe Config 1.4.10, as were two Lows in option parsing (#48, #49).
- **Host names with underscores, which the project supports on purpose, are refused in two more places (#5, #61).** #596 fixed `webOrigin`, but `SdTarget.parse` still fails startup for a service discovery prefix that names a Compose service (#5). `hostAllowlist` still refuses such a dashboard host with a 403 (#61).
- **Three defects a user meets in normal use (#16, #23, #54).**
  - With agent auth off, the default, the relay refuses an agent's own reconnect as `CONNECTED`. Its screen stays down for the whole new connection, and the refusal fires the `ProxyAgentScreensRefusals` alert (#16).
  - `registerPaths` fails a connect whose static paths are all refused, even when discovery could serve, while `servesNothing` keeps such a connection (#23).
  - Selecting a path on the agent dashboard's Paths view drops the filter, bringing back every path (#54).

**Checks against earlier fixes.** The November 26 fixes hold. Three December 4 fixes are incomplete:

- #12's log throttles missed eight WARN and ERROR lines that a caller can repeat at will, five on the agent port and three on the scrape port (#9).
- #14's escaping missed three agent log lines (#28).
- #23's log line for a relayed Scrape now can be skipped by a race with the relay coming up (#21).

Finding #24 is a regression of the October 27 review's #8 fix.

**Tests.** Six specs can't fail on what they check (#73 to #78). One asserts on another thread. Others test local copies of the code they name, or read back a helper's own arguments. One `hashCode` check never runs.

---

## 🗺️ Plan: Order of Fixing

Eighteen steps, each sized for one pull request into `develop`. All 13 Mediums are in Wave A, in steps 1 to 7 and 9. Steps in the same wave touch different files, so they can be worked in parallel. The one exception is a test file, noted below the waves.

| Step | Findings | Theme | Touches | Wave | Status |
|------|----------|-------|---------|------|--------|
| 1 | #2, #3, #4, #14 | Scrape admission, result budgets, and consolidated merges | `ScrapeRequestWrapper.kt`, `ScrapeRequestManager.kt`, `ScrapeDispatch.kt`, `ProxyUtils.kt` | A | ✅ |
| 2 | #1, #7, #8 | Consolidated registration and path budgets | `ProxyPathManager.kt`, `PathBudget.kt`, `PathFootprint.kt`, `PathEntries.kt`, `specs/tla/ProxyRegistry.tla`; run `make tla-checks-full` | A | ✅ |
| 3 | #5, #6, #12 | Service discovery targets, the proxy's field order, and percent-encoded paths | `SdTarget.kt`, `ProxyHttpRoutes.kt`, `Proxy.kt` | A | ✅ |
| 4 | #16, #21 | The relay's grant on a reconnect, and the relayed Scrape now's race | `AgentRelayRegistry.kt`, `RelayStreams.kt`, `ProxyServiceImpl.kt`, `RelayPages.kt` | A | ✅ |
| 5 | #24, #25, #32, #39 | Agent scrape bodies and formats | `AgentHttpService.kt`, `MetricFilter.kt`, `MetricsSource.kt`, `RegistryMetricsSource.kt`, the agent configuration page's filters section | A | ✅ |
| 6 | #23, #26, #27, #29, #33, #34 | The agent's connection lifecycle | `Agent.kt`, `AgentPathManager.kt`, `AgentGrpcService.kt`, `AgentTest.kt`, a comment in `specs/tla/AgentFailover.tla` | A | ✅ |
| 7 | #44, #45, #47 | Fetching a config from a URL | `BaseOptions.kt`, the configuration page's section on config URLs | A | ✅ |
| 8 | #40, #41, #42, #43, #46 | Blank variables and the embedding surfaces | `AgentOptions.kt`, `EnvVars.kt` (its KDoc), the CLI Reference, `EmbeddedAgentInfo.kt`, `EnvironmentSetting.kt`, `FileSettings.kt` and `PrometheusProxyAgentConfig.kt` in `ktor-plugin/`, `PrometheusProxyAgentHealthIndicator.java` | A | ✅ |
| 9 | #54, #63, #64, #65 | The agent dashboard's Paths view and route parameters | `AgentPathListHtml.kt`, `AgentDashboardHtml.kt`, `AgentDashboardService.kt`, `RowFilter.kt`, `PathTableShown.kt` (moved to `common/dashboard`), `ProxyDashboardService.kt`, `DashboardServer.kt` (its asset route), `dashboard.js` | A | ✅ |
| 10 | #55, #56, #57 | `/screens` links and panes | `screens.js`, `PathLink.kt` | A | ✅ |
| 11 | #17, #18, #19, #20, #22 | The relayed feed and a copy's budget | `RelayDiffer.kt`, `RelayCopy.kt`, `RelayFootprint.kt`, `RelayDecoder.kt`, `proxy_service.proto` (`tail_count`), `AgentRelayRegistry.kt` (`failPending`) | B, after 4 | ✅ |
| 12 | #28, #35, #36 | Agent log text and the gRPC streams' idioms | `AgentGrpcService.kt`, `AgentClientInterceptor.kt`, `FileDiscoverySource.kt`, `proxy/AgentContext.kt` | B, after 6 | ✅ |
| 13 | #30, #31, #37, #38 | Agent metrics and messages | `AgentMetrics.kt`, `AgentHttpService.kt`, `AgentOptions.kt`, `Agent.kt`, `ShownFailure.kt`, the Monitoring page | B, after 5, 6, and 8 | ✅ |
| 14 | #48, #49, #50, #51, #52, #53, #71 | Options, config files, and the shipped log config | `BaseOptions.kt`, `SettingsSchema.kt`, `TlsMaterial.kt`, `src/shadow/resources/logback.xml`, `logback/docker-logback.xml` | B, after 7 | ✅ |
| 15 | #58, #59, #60, #61, #62, #66 | The proxy dashboard's server and Scrape now | `ScrapeNow.kt`, `RelayPages.kt`, `ProxySnapshot.kt`, `PathTableHtml.kt`, `DashboardServer.kt` | B, after 4 and 9 | ✅ |
| 16 | #9, #10, #11, #13, #69 | Proxy log throttles, auth patterns, and the proto's comments | `ProxyServiceImpl.kt`, `ScrapeDispatch.kt`, `ProxyUtils.kt`, `ProxyHttpConfig.kt`, `AgentAuthManager.kt`, `HttpClientCache.kt`, `proxy_service.proto` | C, after 1, 4, and 11 | ✅ |
| 17 | #15, #67, #68, #70, #72 | Typed values, monotonic time, and atomics | `ProxyMetrics.kt`, `proxy/AgentContext.kt`, `Proxy.kt`, `ActivityLog.kt`, `AgentActivityLog.kt`, `AgentRelayRegistry.kt`, `ProxyDashboardHtml.kt`, `ScrapeRequestManager.kt`, `DashboardServer.kt`, `IdentityBytes.kt`, `PathBytes.kt`, `ProxyPathManager.kt`, `ResultBytes.kt`, `DashboardPage.kt`, `ProxySnapshot.kt`, `AgentSnapshot.kt`, `ProxyDashboardService.kt`, `AgentDashboardHtml.kt`, `RelayPages.kt` | C, after 1, 2, 3, 4, 9, 11, 12, and 15 | ✅ |
| 18 | #73, #74, #75, #76, #77, #78 | Tests that can't fail on what they check | Test sources only, and `docs/TESTING.md` | C, after 6 and 12 | ✅ |

Steps 1 and 2 go first because they hold four Mediums in the proxy's scrape and registration paths. Step 2 also changes `ProxyRegistry.tla`, so it needs `make tla-checks-full`. Step 5 holds #24, a regression whose fix is a few lines. Steps 16 and 17 come last because they touch many files for small gains. Step 16 finishes the December 4 audit's log throttles once the dispatch and relay steps have settled, and step 17's changes are mechanical.

### Parallel Waves

- **Wave A (no dependencies):** Steps `1` to `10`
- **Wave B:** Steps `11` (after 4), `12` (after 6), `13` (after 5, 6, and 8), `14` (after 7), `15` (after 4 and 9)
- **Wave C:** Steps `16` (after 1, 4, and 11), `17` (after 1, 2, 3, 4, 9, 11, 12, and 15), `18` (after 6 and 12)

Steps 16 and 18 both touch `ScrapeDispatchTest.kt`: step 16 to add throttle cases, step 18 to delete a case that tests a copy. Whichever lands second rebases.

---

## 🔬 How This Review Was Done

Eleven read-only tracks read every file of the main source at `624fc1a2` in full, with the callers and tests each needed. Three sweeps then looked across the whole codebase for one kind of problem each. Each reviewer checked its findings against the earlier reviews in `docs/archive/`, the December 4 audit among them, so a fixed issue is raised again only where its fix is incomplete or has regressed.

| Track | Scope | Files |
| --- | --- | --- |
| 1. Proxy registry | `Proxy.kt`, `ProxyPathManager`, `AgentContextManager`, `AgentContext`, `PathEntries`, `PathCounts`, the path budgets and footprint, the cleanup service | 15 |
| 2. Proxy gRPC | `ProxyServiceImpl`, `ProxyGrpcService`, `ChunkedContext`, the interceptors and transport filter, `AgentAuthManager`, `TlsHandshakes`, `ScrapeRequestManager` and its wrapper, `ResultBytes`, `proxy_service.proto` | 14 |
| 3. Proxy HTTP, metrics, and options | `ScrapeDispatch`, `ProxyHttpRoutes`, `ProxyHttpConfig`, `SdTarget`, `ProxyMetrics`, `ProxyOptions`, `ActivityLog`, `PathHistory` | 12 |
| 4. Agent screens relay | `proxy/relay/` and `agent/relay/` | 11 |
| 5. Proxy dashboard and `/screens` | `proxy/dashboard/`, `screens.js` | 19 |
| 6. Agent connection | `Agent.kt`, `AgentGrpcService`, `AgentConnectionContext`, `EndpointFailover`, the client interceptors, `AgentPathManager` | 8 |
| 7. Agent scrapes | `AgentHttpService`, `HttpClientCache`, `MetricFilter`, `discovery/`, `AgentMetrics`, `AgentOptions`, `AgentActivityLog`, the TLS settings | 14 |
| 8. Embedding and subprojects | `EmbeddedAgentConfig`, `EmbeddedAgentInfo`, `EnvironmentSetting`, `MetricsSource`, `RegistryMetricsSource`, `RuntimeLibraries`, `ktor-plugin/`, `spring-boot-starter/` | 17 |
| 9. Common core | `common/` outside `dashboard/`: `BaseOptions`, `EnvVars`, `TlsMaterial`, `Utils`, `KeyedThrottle`, `ScrapeTracing`, `SettingsSchema`, and the rest | 22 |
| 10. Common dashboard | `common/dashboard/`, `bar.js` | 28 |
| 11. Agent dashboard | `agent/dashboard/`, `dashboard.js` | 9 |
| Kotlin idioms sweep | All main source, by pattern: nullability, scope functions, tuples, collections, atomics, time, data classes, and public API types | all |
| Concurrency sweep | All main source: cancellation and `Error` handling, receives inside timeouts, lock order, check-then-act races, and lifecycles | all |
| Test sweep | The 89,000 lines of tests, by pattern: assertions that can't fail, specs that test copies, leaked resources, and swallowed failures | all |

**Verification.** Eighteen more agents then tried to refute every finding, each taking up to seven findings from one track. They re-read the source and, where they could, reproduced the defect. Four findings were refuted and dropped. Where a verifier showed a finding's severity, wording, or fix to be wrong, it was corrected. Six findings that two reviewers raised were merged with their duplicates. That makes 32 agents in all: 88 findings raised, 84 confirmed or plausible, and 78 after the merges. Every Medium was then re-read by hand against the source.

**Severity.**

- *High:* none this time.
- *Medium:* a defect a user can meet in normal use, or one that defeats a documented limit or behavior.
- *Low:* needs an unusual input or timing, does limited harm, or is an idiom point.

**Kind.** *Correctness* means the code does the wrong thing, or a test can't catch what it claims to. *Idiom* means the code works, but Kotlin's own idioms would type it or say it better, in a way that could hide a bug.

**Confidence.** *Confirmed* means traced end to end in the source, or reproduced. *Plausible* means the defect is in the source, but its trigger depends on timing or input that wasn't shown, which the finding names.

**Reproductions.** These ran in a scratch directory against the cached dependency jars:

- **#24:** against Ktor 3.6.2 CIO with a raw socket target. A `Content-Length: 1000` response cut after 110 bytes was served as a 200 of 110 bytes in every run.
- **#44, #45, #47, #48, and #49:** with Typesafe Config 1.4.10.
- **#51:** with Logback 1.6.8.
- **#5 and #61:** `java.net.URI` on JDK 25 gives a null host for a name with an underscore.
- **#39:** against Prometheus client 1.10.0, with the fix's APIs checked with `javap` on 1.7.0, the oldest supported.
- **#42:** the leak, and the marker that stops it, compiled with kotlinc.
- **#55 and #56:** copies of the `screens.js` functions run in Node.
- **#3:** 10 MiB of one byte measured at 10,222 bytes gzipped.
- **#6, #30, #32, and #70:** bytecode read with `javap`.

**Refuted.** Four findings were dropped:

- a `runCatching` in the proxy's HTTP code, which is the codebase's established idiom there;
- `asDashboardScrape`, which a reflection test already guards;
- a `TlsHandshakesTest` case whose cleanup already fails a stalled handshake;
- the `AgentRelayTest` waits, which its `withRelay` timeout already bounds.

Nothing in the repository was edited, built, or run.

---

## 📡 Proxy

### 1. ✅ A consolidated registration keeps the agent's stale connection of the same launch on the path, so every scrape of the path waits on a dead context until eviction

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt:419-432, 503-512, 523-532, 558-572, 674-688, 754-776`
- `src/main/kotlin/io/prometheus/proxy/ScrapeDispatch.kt:147-156`
- `specs/tla/ProxyRegistry.tla:257-267`

**Problem:**
For an exclusive path, `takeOverPath` displaces every other agent, and `settleDisplaced` (`ProxyPathManager.kt:754-776`) treats a displaced context of the registering agent's own launch as a connection the agent has left: once it serves no paths it is invalidated and removed as `RemovalReason.REPLACED` (November 26 #3). A consolidated registration never reaches that code. `addValidatedPath` stores `agentInfo?.let { withoutGoneAgents(it) }?.joinedBy(agentContext, entry) ?: entry` (`:506`). `withoutGoneAgents` drops only contexts that are already invalid (`:524`). `joinedBy` replaces a context only when the same agentId serves the path, and otherwise appends: `agentContexts + agentContext` (`:678-682`). So a valid context of the same launch under another agentId stays on the path. Trigger: a consolidated agent's connection goes half-open, for example when a NAT or firewall silently drops it. The agent's heartbeat fails and it reconnects with the same launchId before the proxy has seen the old connection A1 close. The new connection A2 re-registers each consolidated path and joins it next to A1. `ScrapeDispatch.submitScrapeRequests` (`ScrapeDispatch.kt:147-156`) sends each scrape to every context on the path and waits on `awaitAll()`. A1 never answers, so each Prometheus scrape waits up to `scrapeRequestTimeoutSecs` (90s, because a Prometheus scrape's `ScrapeSpec.timeout` is null), and Prometheus gives up at its own scrape timeout first. A1 also still counts against the limits. `agentsPerPathRejection` counts it as a live agent (`:425`). `quotaRejection`'s `replacesOwn` exemption applies only when `!entry.isConsolidated` (`:568-570`), so for an identity near `maxPathsPerIdentity` the reconnect's joins are refused as `PATH_LIMIT_REACHED`, which the agent never retries (`AgentPathManager.RETRYABLE_CAUSES`). The model has the same gap: `orphans == IF consol[c] THEN {} ...` (`ProxyRegistry.tla:267`), and `gone` covers only invalid contexts (`:257`).

**Impact:** After a half-open reconnect, every scrape of each consolidated path the agent serves waits on A1, which never answers. Prometheus gives up at its own scrape timeout, so it gets no result, A2's included, until the stale-agent check evicts A1. That is up to about 70 seconds at the defaults. With `staleAgentCheckEnabled = false` and the transport filter on, it lasts until TCP gives up on the dead connection, which takes minutes. An exclusive path recovers as soon as the agent re-registers it. Service discovery's `agentName` and `hostName` labels for the path change to the name listed twice (`a, a`) and back when A1 goes, so Prometheus sees the target's labels change twice and starts new series each time. The dashboard lists the agent twice. A1 holds a `maxAgentsPerPath` slot and an in-flight slot per scrape. Its paths and bytes are counted against the identity a second time, so an identity near `maxPathsPerIdentity` has the joins refused as `PATH_LIMIT_REACHED`, which the agent doesn't retry until it reconnects again.

**Fix:** In `addValidatedPath`'s consolidated branch, take the path's valid contexts of the registering agent's launch (other agentIds) off the entry, as `withoutGoneAgents` does for gone ones. Settle each one with `settleDisplaced`, so a context left with no paths is invalidated under the lock and added to `orphans` for `addPath` to remove as `REPLACED`. Leave those contexts out of `agentsPerPathRejection`'s count. Give `quotaRejection` the exemption `replacesOwn` gives an exclusive takeover. Credit their bytes in `PathBudget.rejection`'s `freed`. In `ProxyRegistry.tla`, extend `RegisterLocked`'s `gone` and `orphans` to a consolidated registration's same-launch contexts, add a check that no path holds two valid contexts of one launch, and run `make tla-checks-full`.

**Resolution:** Fixed in #772. A consolidated registration takes its own launch's older live connections off the path, as takeOverPath does on an exclusive path, and orphans one left serving nothing, which addPath removes as REPLACED; they no longer count against maxAgentsPerPath, maxPathsPerIdentity, or the path budgets. A registration the agent sent on an older connection, handled after a newer one of its launch registered the path, is refused as INVALID_AGENT, so the path keeps the newer connection. ProxyRegistry.tla orders a launch's connections and checks a new OneConnectionPerLaunch invariant.

---

### 2. ✅ `ScrapeRequestWrapper.identity` charges an agent that never called `registerAgent` to the empty identity, so one identity can take every in-flight slot and the whole result budget

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/proxy/ScrapeRequestWrapper.kt:66-68, 95-106`
- `src/main/kotlin/io/prometheus/proxy/ScrapeRequestManager.kt:186-212`
- `src/main/kotlin/io/prometheus/proxy/ProxyServiceImpl.kt:240-243, 335-363`

**Problem:**
A scrape's in-flight slot and its result bytes are charged to `ScrapeRequestWrapper.identity`, which is `val identity: String = agentContext.identityName` (ScrapeRequestWrapper.kt:68). Only `registerAgent` sets that field, through `agentContext.assignProperties(registration, callerIdentityName())` (ProxyServiceImpl.kt:243). Nothing makes an agent call `registerAgent` before it serves paths. `withCallerContext` checks only the connection and the bound identity. `formRejection` and `addPath` check only the path. `registerPath` authorizes the path by the call's own token and records it under that token's identity (`identityName = identity?.name.orEmpty()`, ProxyServiceImpl.kt:357), and the path budgets count against that identity. Take a client that holds team_a's token, connects, skips `registerAgent`, registers paths that team_a's globs allow, and reads `readRequestsFromProxy` without answering. Every scrape of those paths is admitted under `""` (`inFlightByIdentity.compute(scrapeRequest.identity)`, ScrapeRequestManager.kt:198), and its chunks and whole results are charged to `""` in `ResultBytes` (`budget.tryAdd(identity, bytes)`, ScrapeRequestWrapper.kt:103). `""` is a bucket of its own, with the same `maxInFlightPerIdentity` and `maxPerIdentity` as a configured identity, and with agent auth on no honest agent ever uses it. Trigger: two identities at the defaults, where `maxInFlightScrapeRequests` is 1,000, so each identity may hold 500. team_a's registered agents withhold the answers to 500 scrapes under `team_a`. Its unregistered connections withhold 500 more under `""`, with the scrapes started from the open scrape port and held for `scrapeRequestTimeoutSecs` (90 seconds) when the request has no timeout header. The global count reaches 1,000. The same split lets team_a hold all of `maxInFlightResultMBytes`. It works with `transportFilterDisabled` too: there `authIdentityName` is set at connect, but `identityName` still waits for `registerAgent`.

**Impact:** The per-identity share of in-flight scrapes and of in-flight result memory, which December 4 #11 added so that one identity can't starve the others, can be bypassed by any holder of a valid token. Every scrape of team_b's paths gets `503 proxy_identity_in_flight_limit`/`proxy_in_flight_limit` while the attack lasts. The dashboard's per-identity in-flight counts and the scrape records (`ProxyHttpRoutes.kt:268`) also show these scrapes under no identity.

**Fix:** Charge a scrape to the identity its path was registered under, the same identity the path budgets count against. One way is to have `ScrapeDispatch` pass the path's `AgentContextInfo.identityName` (or `PathCounts.identityOf(agentId)`) into `ScrapeRequestWrapper` in place of `agentContext.identityName`. Another is to have `registerPath` refuse a context whose `registerAgent` hasn't run; the stock agent always registers first, so that changes nothing for it. Add a `ProxyServiceImplTest` case in which a connection registers a path without calling `registerAgent`, and check that its scrape is admitted and charged under its token's identity.

**Resolution:** Fixed in #773. A scrape's in-flight slot, its result, and its decoded body now count against `AgentContextInfo.identityName`, the identity the path was registered under, which submitScrapeRequests passes to each agent's part of the scrape, whether or not the agent called registerAgent. The route also records each scrape under that identity (recordScrapeOutcome takes it), matching the path's live row and its departure, so the dashboard no longer shows these scrapes under no identity.

---

### 3. ✅ `ScrapeDispatch` gives back a scrape's in-flight slot and result budget before it decodes the body, so decoded and merged bodies are held outside every budget

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed (the gzip ratio measured)

**Where:**
- `src/main/kotlin/io/prometheus/proxy/ScrapeDispatch.kt:122-139, 147-156, 198-210, 287-302, 392-398`
- `src/main/kotlin/io/prometheus/proxy/ScrapeRequestManager.kt:219-224`

**Problem:**
`dispatchScrapeRequest`'s `finally` (ScrapeDispatch.kt:289-302) calls `proxy.scrapeRequestManager.removeFromScrapeRequestMap(scrapeId)`, whose `released` gives back the scrape's in-flight slots and calls `wrapper.releaseResult(resultBytes)` (ScrapeRequestManager.kt:219-224). Only after that does `awaitScrapeResponse` call `responseTo` (line 210), and `buildSuccessResponse` decode the body: `scrapeResults.srContentAsZipped.unzip(maxSize)` (lines 395-396), up to `maxUnzippedContentSizeMBytes` (10 MiB) per agent, through a `ByteArrayOutputStream` that grows to 16 MiB and then a `String`. `ResultBytes` was charged `heldBytes`, the gzipped size; 10 MiB of one repeated character gzips to about 10 KiB. `submitScrapeRequests` (lines 147-156) then keeps every agent's decoded `contentText` until the last agent answers, `mergeContentTexts` (lines 122-139) joins them into another copy (its `StringBuilder` growing to up to twice that), and `respondText` encodes a third. Trigger: a consolidated path with `maxAgentsPerPath` (100) agents of one identity (any agents, with auth off), each answering with a ~10 KiB gzip that decodes to 10 MiB, and one GET of the path from any client of the unauthenticated scrape port. The result budget sees about 1 MiB; the proxy holds about 1 GiB of decoded strings, then a 1 GiB merged string and 1 GiB of response bytes. Without consolidation, one such agent and concurrent requests for its path decode in parallel on Ktor's IO dispatcher (64 threads), about 26 MiB each at peak, which neither the in-flight limit nor the result budget counts, since both were given back.

**Impact:** An agent identity, or anyone with agent auth off, can exhaust the proxy's heap with a single scrape of a consolidated path, or a burst of scrapes of one path. The December 4 audit's #11 fix (#715) set out to bound this with `maxInFlightResultMBytes`, but that budget covers only the compressed bytes while the agent is answering, never the decoded body, which is up to about a thousand times larger, nor the merge's copies. Large legitimate consolidated paths hold N decoded bodies plus the merge's copies uncounted too.

**Fix:** Decode while the scrape still holds its slot and its charge: call `responseTo` inside `dispatchScrapeRequest`'s `try`, before the `finally`, and charge the decoded bytes to the wrapper as `unzip` / `toDecodedContent` produce them (as `chargeResult` does, failing the scrape as `ProxyFailure.RESULT_BYTES_LIMIT` when they don't fit), keeping the charge until the route has merged and answered (released after `respondWith`). Also bound a consolidated scrape's merged body, for example by decoding each agent's body against what remains of one limit for the whole scrape, answering 413 `payload_too_large` past it. A `ScrapeDispatchTest` case with agents answering a gzip of 10 MiB of one character can check the charge.

**Resolution:** Fixed in #773. The body is decoded while the scrape is still tracked, into a ScrapeBodies that the scrape route and the dashboard's scrape-now keep open until they have answered. ScrapeBodies charges each body to the in-flight result budgets as it is unzipped, for what its text holds (RelayFootprint.text). It holds a scrape's bodies to maxUnzippedContentSizeMBytes together, counted in bytes. A plain body takes over its result's charge in one change (ScrapeRequestWrapper.handOverResult), without releasing the result, so chunks that arrive later are still charged.

---

### 4. ✅ `mergeResponseResults` joins consolidated agents' bodies whatever their formats, and serves the mix under the first OK agent's content type

**Severity:** medium · **Kind:** correctness · **Confidence:** plausible

**Where:**
- `src/main/kotlin/io/prometheus/proxy/ScrapeDispatch.kt:102-115, 122-139`

**Problem:**
`mergeResponseResults` (ScrapeDispatch.kt:102-115) sets `contentType = okContentType ?: contentTypes[0]`, the first OK result's type. It sets `contentText = mergeContentTexts(results)`, which joins every non-empty body without looking at its `contentType` and appends `# EOF` when any body had one. `parseContentType` tells the formats apart for each agent (`text/plain` against `application/openmetrics-text`), but the merge drops that.

Every agent forwards the same `Accept`, so the bodies differ only when the targets do. Two examples:

- A consolidated path whose agents scrape instances that answer Prometheus's `Accept` in different formats. This fits the docs' "several instances behind one path" (website/prometheus-proxy/docs/advanced.md:170) while the service rolls out a client library that writes OpenMetrics.
- An embedded agent serving a registry beside an agent scraping a Go exporter that writes only the text format. The registry goes through `RegistryMetricsSource`, which writes OpenMetrics when Prometheus prefers it.

The content type served depends on the agents' order on the path.

Prometheus picks its parser by the response's content type:

- Served as OpenMetrics, a text-format `# TYPE x untyped` line is an invalid type.
- Served as text, these don't parse: the `# TYPE jvm_runtime info` line from the Prometheus Java client's JVM metrics, an `unknown` or `stateset` type, and an exemplar.

Whether Prometheus fails the whole scrape for a given mix rests on its parsers, which aren't in this checkout. The mislabeled body is in ours.

**Impact:** The merged scrape fails to parse, so the target's `up` is 0 and every series of the path goes stale: the redundancy makes the path less available than one agent would. Nothing in the proxy says why, since every agent's leg is counted as `success`.

**Fix:** In `mergeResponseResults`, merge only the OK bodies whose type and subtype match the content type served (`it.contentType.match(contentType.withoutParameters())`). Leave the others out, with a throttled WARN naming the agents and their types, or answer 502 `invalid_response` when the OK agents share no format.

Another option keeps every agent's series: for a path with more than one agent, forward an `Accept` narrowed to the text format, so every target answers in the format the merge serves.

Add a `ScrapeDispatchTest` case with one OpenMetrics body and one text body.

**Resolution:** Fixed in #773. mergeResponseResults serves the type and subtype of the first OK response whose body holds anything but whitespace and `# EOF` (falling back to the first OK response, then the first response), and merges only the bodies in that format. submitScrapeRequests logs a throttled WARN naming each agent it left out and that agent's format, but only for a left-out body that holds anything. The troubleshooting page's table of log messages lists the WARN.

---

### 5. ✅ `SdTarget.parse` refuses a host name with an underscore, so service discovery naming a Compose service fails startup

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed (reproduced on JDK 25)

**Where:**
- `src/main/kotlin/io/prometheus/proxy/SdTarget.kt:33-56`
- `src/main/kotlin/io/prometheus/proxy/ProxyOptions.kt:337-344`

**Problem:**
`parseUrl` and `parseAddress` take the host from `java.net.URI.host` (SdTarget.kt:37-38 and 47-48), which is null for a host name with an underscore, since `URI` then parses the authority as registry-based: `URI("http://prom_proxy:8080")` gives `host=null port=-1` (reproduced on JDK 25). So `sdTargetPrefix = "prom_proxy:8080"` fails `require(!uri.host.isNullOrEmpty() && ...)` with "must be host:port, or an http or https URL", and `http://prom_proxy:8080/` with "has no host"; with `sdEnabled` on, `assignServiceDiscoveryOptions` (ProxyOptions.kt:339-341) throws and the proxy doesn't start. Prometheus takes such an `__address__`, and Docker's DNS resolves Compose service names with underscores. The rest of the code reads the raw authority for exactly this case: `Screen.hasHost` (proxy/dashboard/Screen.kt:177-178), `DashboardServer.webOrigin`, and the agent staying on CIO (AgentHttpService.kt:566-569). Since 4.4.0 (#350).

**Impact:** A proxy whose service discovery target is a Compose-style name with an underscore can't start with service discovery on, and the message tells the operator that a `host:port` isn't one; the only way out is a DNS alias without the underscore.

**Fix:** Check and take the address from `uri.rawAuthority` instead of `uri.host`, as `Screen.hasHost` does: require it non-empty, not starting with `:`, without `@` (a registry-based authority leaves `rawUserInfo` null, so the user-info check must look for the `@` itself), and with any port in 1..65535; in `parseUrl`, use the raw authority as `address`. Add `prom_proxy:8080` and `http://prom_proxy:8080/prom` to `SdTargetTest`.

**Resolution:** Fixed in #767. `SdTarget` now reads the target from the URI's raw authority, where it used `URI.host`, which is null for a name with an underscore. It accepts the URI class's bracketed IPv6 address, or a host name of labels between dots, each starting and ending with a letter, digit, or `_`, plus any port in 1-65535. It refuses user info by looking for `@` itself. So `prom_proxy:8080` and `http://prom_proxy:8080/prom` start service discovery, while `-`, `.`, and `a..b`, which 4.10.0 refused, stay refused.

---

### 6. ✅ `formatter` and `sdBuilding` are initialized after the `init` block, so a proxy started from `initBlock` serves requests that read them as null

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed (checked with `javap`)

**Where:**
- `src/main/kotlin/io/prometheus/Proxy.kt:373-421, 457-464, 666, 677-681, 772-793`

**Problem:**
Kotlin runs property initializers and `init` blocks in declaration order. `Proxy`'s `init` block ends with `initBlock?.invoke(this)` (`Proxy.kt:420`). `private val formatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")` (`:666`) and `private val sdBuilding = Mutex()` (`:777`) are declared below that block, so they are still null while `initBlock` runs. The compiled constructor stores both only after it invokes the block. `sdResponse` (`:772-773`) is null either way, which is its intended starting value. Starting the proxy from `initBlock` is a pattern the project relies on. The harness specs build `Proxy(options = proxyOptions, proxyPort = httpPort, testMode = true) { startSync() }` (`TestUtils.kt:58-63`, `AgentTokenAuthTest.kt:77`, `AgentDiscoveryTest.kt:86`, `TlsMutualAuthRejectionTest.kt:54`). `teardownSteps` was made a getter for exactly this case (`:457-464`). Once `startSync()` has started the HTTP service, the scrape port is serving. A scrape of an unregistered path, an empty path, or a path whose agent context is invalid calls `proxy.logActivity(message)` (`ProxyUtils.kt:77, 91, 100`), which runs `LocalDateTime.now().format(formatter)` with a null formatter. A service-discovery request finds `sdResponse` null and calls `sdBuilding.withLock { ... }` on a null `Mutex`. Both throw `NullPointerException`.

**Impact:** A scrape or service-discovery request answered while a proxy-starting `initBlock` is still running fails with a 500. For `{ startSync() }` the window is the moment between the services starting and the constructor finishing, and the harness starts its agent only afterwards. For an embedder that does more work in the block after starting the proxy, or waits on something there, the window lasts as long as the block runs. `Proxy.main` starts the proxy after construction and is unaffected.

**Fix:** Declare `sdBuilding`, and `sdResponse` with it, above the `init` block. Move `formatter` into the companion object, which is safe because `DateTimeFormatter` is immutable and thread-safe. Then nothing the running proxy reads is set after `initBlock` runs. A harness spec that starts the proxy in `initBlock` and requests an unregistered path and the service-discovery path from inside the block would fail before the fix.

**Resolution:** Fixed in #767. `sdResponse` and `sdBuilding` are now declared above `Proxy`'s init block, and the activity time formatter is the companion's `ACTIVITY_TIME_FORMAT`. Nothing a running proxy reads is now set after `initBlock` runs.

---

### 7. ✅ `PathBudget.charged` and `withoutGoneAgents` read the path's validity at different moments, so a joiner can be stored with its own labels but charged for the path's

**Severity:** low · **Kind:** correctness · **Confidence:** plausible

**Where:**
- `src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt:495-507, 523-532`
- `src/main/kotlin/io/prometheus/proxy/PathBudget.kt:48-65`

**Problem:**
`addValidatedPath` charges the registration at `:497` with `budget.charged(path, agentContext.agentId, agentInfo, registration)`. When `joins(registration, held)` holds, `charged` re-prices a consolidated joiner at the labels the path already keeps. `joins` is `registration.isConsolidated && !held.isNotValid()` (`PathBudget.kt:62-65`). At `:506` the entry is stored through `withoutGoneAgents`, which reads each context's `isNotValid()` again. If no context is left, it falls back to `?: entry`, the registration's own entry with its own labels and `sdLabels`. Validity changes without the path map's lock: `AgentContextManager.onRemoved` calls `agentContext.invalidate()` on the transport-terminated or cleanup thread. Trigger: the path's last live agent is invalidated between the two reads, for example by a disconnect that races the join. The registration is then charged `PathFootprint.registration` for the held labels but stored with its own. The same `PathTarget.bytes` is given back on removal, so the totals don't drift. The estimate does understate what the entry holds, by the difference in labels, until the registration is removed.

**Impact:** For a registration that raced the departure of the path's last agent, the path budgets understate memory by up to one path's labels, about 20 KiB at the default `maxLabelsSizeBytes` and `maxLabelsPerPath`. The trigger needs a precise interleaving, and each occurrence is bounded.

**Fix:** Take the partition once, before `budget.charged`: `val (gone, live) = agentInfo?.agentContexts.orEmpty().partition { it.isNotValid() }`. Have `charged` decide whether the registration joins from `live.isNotEmpty()`, not from its own `isNotValid()` read. After `lockedRejection` passes, give back the `gone` agents' counts and bytes and build the joined entry from `live`, in place of a second `withoutGoneAgents` read. Then the labels the registration is charged for and the labels stored always come from the same snapshot.

**Resolution:** Fixed in #772. ConsolidatedJoin reads each path agent's validity once. The identity check, the charge, the limit checks, and the stored entry all use that one read. A joiner is charged for the labels it is stored with, and an agent of another identity that the read found live can't be found gone by a second read and leave its labels under the joiner's identity.

---

### 8. ✅ `PathFootprint` charges nothing for a path's waiting list or its `PathEntries` index, so full waiting lists hold memory no budget counts

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/proxy/PathFootprint.kt:28-33, 61-71`
- `src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt:77-80, 650-653, 710-712`
- `src/main/kotlin/io/prometheus/proxy/PathEntries.kt:19-20, 74-81`

**Problem:**
An exclusive path keeps up to `MAX_WAITERS_PER_PATH` (16) displaced agents in `AgentContextInfo.waiting` (`ProxyPathManager.kt:77-80`). They are added by `reclaimRejection` (`:650-653`) and `takeOverPath` (`:710-712`). `PathEntries` indexes each waiter in `waited`, a `HashMap<String, MutableSet<String>>`, with one set node per agent and path (`PathEntries.kt:19-20`, `:74-81`). `PathFootprint.registration` (`PathFootprint.kt:61-71`) has no term for the list or the index nodes. `ENTRY`'s 384 bytes were measured for "the entry, its map node, its list of agents, its map of the agents' targets and the first one's, and its metric series' map entry" (`:29-33`), with no waiters. By object layout with compressed references, a full list is roughly 100 bytes of `ArrayList`, plus 16 index nodes of about 40 bytes each, so roughly 750 bytes per path. That is about twice what a path with no labels and a short target is charged. The waiters are of the path's own identity: `conflictRejection` runs first, and `tellHolder` tells only valid agents. They have distinct launch IDs, so an identity with 16 connections that each register or reclaim the identity's exclusive paths fills every list.

**Impact:** An identity that keeps every waiting list full holds about 750 bytes per exclusive path that no budget charges. For paths with no labels and the dashboard off, that is up to about 2.4 times what `maxPathMBytesPerIdentity` and `maxPathMBytes` charge. For paths with labels or a history ring the multiple is lower. At the default `maxPathsPerIdentity` of 100,000, that is about 75 MB uncounted. The budgets' KDoc and AGENTS.md promise that the estimate bounds what the paths hold, and here it doesn't.

**Fix:** Charge for the waiters. The accurate option is a measured `PathFootprint.WAITER` allowance, about 48 bytes for the list slot and the index node, charged to the path's identity through `pathBytes` when `store` adds a waiter and given back when it drops one. A waiter the budget has no room for is left off the list, as one past `MAX_WAITERS_PER_PATH` is today, and is told nothing. The simpler option is to add `MAX_WAITERS_PER_PATH * WAITER` plus the list's own allowance to every exclusive registration in `PathFootprint.registration`. That costs honest deployments about 770 bytes more per exclusive path, more than doubling a minimal path's charge, so fewer paths fit the default budgets. Either way, re-measure `ENTRY` with a full waiting list and add the result to the KDoc's measurements.

**Resolution:** Fixed in #772. PathEntries.store charges each waiting list to its path's identity, using the PathFootprint.waiting allowance measured on the heap, and leaves off any agent the budgets have no room for, keeping the latest. A registration's entry is stored only after its own bytes and the displaced agents' are counted, so the list is checked against the budgets as the registration leaves them.

---

### 9. ✅ Eight WARN and ERROR lines a caller can repeat at will are still unthrottled: five on the agent port and three on the scrape port

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/proxy/ProxyServiceImpl.kt:94-99, 108-113, 327-331, 761-763, 781-786, 820-823`
- `src/main/kotlin/io/prometheus/proxy/ScrapeDispatch.kt:247-263, 341-362, 392-417`

**Problem:**
**Agent port.** December 4 #12 moved the agent port's per-call WARN and ERROR lines behind `warnThrottled`, but five lines that a caller triggers once per message, as often as it likes, still log every time. (1) `connectAgent` and `connectAgentWithTransportFilterDisabled` call `logger.error { msg }` on every call whose mode doesn't match the proxy's ("Agent (false) and Proxy (true) do not have matching transportFilterDisabled config values"), so a client calling the wrong one in a loop logs one ERROR per call. With auth off, any peer that can reach the port can do this. (2) `boundedRegistration` logs `logger.warn { "Agent $agentId registered with ..." }` on every `registerAgent` that has a field over `maxAgentFieldLength`, and an agent can call `registerAgent` again and again on its own connection. (3) `ChunkedResponseReader.read` logs `logger.warn { "Received chunked response with no field set, skipping" }` for every `ChunkedScrapeResponse` with no oneof set and `keepalive` false, which needs nothing but an open stream. (4) `readHeader` logs "Received a second chunked header for scrapeId: ..." for every repeat of a header for a tracked scrape that the agent owns, so one scrape that is still in flight lets an agent repeat it for up to 90 seconds. (5) `owns` warns once per scrapeId through `lastForeignScrapeId`, but an agent that opened two transfers on one stream and alternates their chunks on a second stream changes that memo with every message, and so gets a WARN for every message.

**Scrape port.** `unservableStatus` (lines 253-256) logs a WARN on every scrape whose agent answered a status the proxy can't serve, and `parseContentType` (lines 347-350) one on every scrape whose content type doesn't parse. The decode in `buildSuccessResponse` reaches `ProxyUtils.unzip` / `toDecodedContent`, which log an ERROR (ProxyUtils.kt:43-44, 60-61) for every body past `maxUnzippedContentSizeMBytes`. None goes through `warnThrottled`, which the December 4 audit's #12 fix (#722) put on every other line a caller can cause per call, the scrape port's unknown-path WARN among them (ProxyUtils.kt:78, 92). Trigger: a target that answers 204 or a malformed `Content-Type` (or a hostile agent answering so), then a client of the unauthenticated scrape port requesting that path in a loop: one WARN or ERROR per request.

**Impact:**
**Agent port.** One authenticated agent, or any peer when auth is off, can fill the proxy's log at its message rate. This is the flood #12 closed for the other agent-port lines, and it can push real warnings out of rotated logs and drive up logging cost.

**Scrape port.** WARN and ERROR floods that bury real events and fill disks, the problem #12 closed for the other lines. At Prometheus's own rate, the same target adds a WARN every scrape interval forever.

**Fix:**
**Agent port.** Route each of these lines through `warnThrottled`, with a `KeyedThrottle.forWarnings` of its own per kind, as #12 did. Key the stream lines by the connection's agentId, or by `callerIdentityName()` when there is none. Log the connect mismatch at WARN, keyed by the caller's identity or connection, as #12 did for "missing AgentContext". Repeats go to DEBUG, and the existing refusal and binding-mismatch metrics already count each event. For `registerAgent`, also stop a re-registration loop from flooding at INFO: log "Connected to …" (ProxyServiceImpl.kt:248) at INFO only for a context's first `registerAgent`, or through a throttle keyed by agentId, and at DEBUG after that. Otherwise throttling the field-length WARN alone leaves the same flood one level down.

**Scrape port.** Log each line through `warnThrottled` with a throttle of its own, as #722 gives each kind of line one: for example, a `private val resultWarnings = KeyedThrottle.forWarnings<String>()` in `ScrapeDispatch`, keyed by kind and path (`"status/$path"`, `"content-type/$path"`, `"too-large/$path"`). Log the decode's size refusal from `buildSuccessResponse` through that throttle too, and drop the unthrottled `logger.error` lines in `ProxyUtils.unzip` and `toDecodedContent`. The request counter and `/debug` already record each scrape.

**Resolution:** Fixed in #782. Each line the review named, and four more of the same kind a chunked stream can repeat, goes through warnThrottled with a KeyedThrottle.forWarnings of its own: a WARN once a minute for the caller, the repeats at DEBUG. On the agent port that is the connect-mode mismatch (an ERROR before), keyed by identity; a registration's cut fields, keyed by agent; and a chunked stream's no-part, second-header, foreign-transfer, too-many-transfers, unfinished-transfer, and failed chunk or summary lines (the last two ERRORs with a stack trace before), keyed by connection. On the scrape port, per-proxy throttles keyed by path cover an unservable status, a content type that doesn't parse, and a body past maxUnzippedContentSizeMBytes, whose ERRORs in ProxyUtils are gone. registerAgent's "Connected to" stays at INFO, once a minute per agentId, with no cap across agents. The metrics still count every event.

---

### 10. ✅ `AgentAuthManager.pathGlobs` accepts a blank pattern, and one with a character no path may hold, though neither can match a path

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/proxy/AgentAuthManager.kt:92-98, 153-166`

**Problem:**
`create`'s KDoc says that it rejects "path patterns no path can match". `pathGlobs` checks only `segmentProblem(key)` on `glob.removePrefix("/")`. A pattern of `""` or `"/"` becomes the key `""`, which `segmentProblem` passes (no separator, not a dot segment). `globMatches("", text)` is false for every non-empty text, and `formRejection` refuses every blank path, so the pattern can match nothing. A pattern with whitespace, a control character, `#`, or an invisible formatting character, such as `team a_*`, also passes, although `formRejection`'s `pathCharacterProblem` refuses every path that could match it. Because the identity's `pathGlobs` list isn't empty, the identity authorizes only what its other patterns match. Trigger: `paths = ["/"]`, which an operator could easily read as "everything". Every `registerPath` from that identity is then refused as `NOT_AUTHORIZED`.

**Impact:** The startup check that #8 and the November 26 review added, which catches patterns that can never match, misses these. The identity's agents start, every path they register is refused at run time, and a WARN is logged for each path. Startup doesn't name the bad pattern.

**Fix:** In `pathGlobs`, also require a non-empty key. Also run `pathCharacterProblem` on the key with `?` exempted, since `?` is the glob's own wildcard (for example `pathCharacterProblem(key.replace('?', 'x'))`), so the error names the pattern, as it does for one with a slash left in it. Add `AgentAuthManagerTest` cases for `""`, `"/"`, and `"team a_*"`.

**Resolution:** Fixed in #782. pathGlobs refuses a blank pattern ("" or "/"), and runs AgentValues.pathProblem on the key with '?' exempted, so a pattern with whitespace, a control or invisible formatting character, or '#' fails startup, naming the identity and the pattern. The security, proxy configuration, onboarding, and troubleshooting pages and AGENTS.md say so.

---

### 11. ✅ The proto still says `BINDING_MISMATCH` covers a context bound to another identity, which the proxy now answers as `INVALID_AGENT`

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/proto/proxy_service.proto:103-107`
- `src/main/kotlin/io/prometheus/proxy/ProxyServiceImpl.kt:172-184, 377-394`

**Problem:**
`PathRejectionCause` documents `INVALID_AGENT` as "The agent's context is missing or invalidated: its connection is going away" and `BINDING_MISMATCH` as "The request's agentId isn't the connection's, or its context is bound to another identity." Since #726 (December 4 #30), `boundContext` returns null for another identity's context, and `withCallerContext` answers it exactly as it answers an unknown agent: `refused(PathRejection(unknownAgentReason(agentId, rpcName), INVALID_AGENT))`. `BINDING_MISMATCH` is now sent only for a request naming another connection's agentId. The proto is the protocol's contract for anyone writing an agent, and it describes a split that the proxy deliberately no longer makes.

**Impact:** A third-party agent written from the proto would expect `BINDING_MISMATCH` for an identity mismatch with `transportFilterDisabled`, and would read `INVALID_AGENT` as "my connection is going away". The stock agent is unaffected, because it never names another identity's agent.

**Fix:** Update the two comments. `BINDING_MISMATCH`: the request's agentId isn't the connection's. `INVALID_AGENT`: the proxy has no context for the agentId that this call may act on, whether the context is gone, is invalidated, or is another identity's, which the proxy deliberately doesn't distinguish.

**Resolution:** Fixed in #782. Only proxy_service.proto's comments changed: BINDING_MISMATCH is sent only for an agentId that isn't the connection's, and INVALID_AGENT covers a context that is gone, invalidated, or another identity's, and a consolidated registerPath from an older connection of an agent whose newer one serves the path.

---

### 12. ✅ The scrape route looks a path up by its raw, percent-encoded form, which Prometheus never sends for a path with a character it escapes, and service discovery advertises raw paths that Prometheus escapes again

**Severity:** low · **Kind:** correctness · **Confidence:** plausible

**Where:**
- `src/main/kotlin/io/prometheus/proxy/ProxyHttpRoutes.kt:90`
- `src/main/kotlin/io/prometheus/proxy/SdTarget.kt:43`
- `src/main/kotlin/io/prometheus/Proxy.kt:748-749`

**Problem:**
`val path = call.request.path().trimStart('/')` (ProxyHttpRoutes.kt:90) is the raw request target, since Ktor's `path()` is `origin.uri.substringBefore('?')`, and the route looks it up as is. Prometheus builds the scrape URL from `__metrics_path__` as a Go `url.URL.Path`, which `EscapedPath` percent-encodes: every non-ASCII character, `%`, and `!`, `'`, `(`, `)`, `*` among others. Registration accepts such paths: `ProxyPathManagerTest`'s "formRejection should accept the path characters a scrape can carry" lists `métriques`, `m%C3%A9triques`, and `a!b$c&d'e(f)g*h…`.

So Prometheus can't scrape an agent's `métriques` at all: a static `metrics_path: /métriques` and service discovery both send `/m%C3%A9triques`.

An agent registering the encoded `m%C3%A9triques` is reached only by a static config that writes the decoded `/métriques`. Two other routes fail:

- A static config that writes `/m%C3%A9triques` is sent as `/m%25C3%25A9triques`.
- Service discovery advertises `__metrics_path__: /m%C3%A9triques` (Proxy.kt:748-749), which Prometheus escapes to `/m%25C3%25A9triques`.

`SdTarget.parseUrl` keeps the URL's `rawPath` as `pathPrefix` (SdTarget.kt:43), so a prefix such as `https://gw.example.com/team%20a` is double-encoded the same way.

The November 11 review (#16) kept registration's alphabet wide because such a path "is scraped today by a client that sends it as registered". Prometheus is that client only for an encoded key named in decoded form in a static config. Go's escaping comes from its `net/url`, which isn't in this checkout.

**Impact:** Such a path shows on the dashboard, answers Scrape now, and is listed by service discovery, but every Prometheus scrape of it gets 404 `invalid_path`; an SD target URL with an escaped character in its path sends every scrape to the wrong path.

**Fix:** In the route, when the raw path isn't a key, look it up again decoded with `decodeURLPart()`, skipping a malformed escape. From then on, use the key that matched as the scrape's path, so the agent, the per-path metrics, and `/debug` all see the registered key. Registration already refuses an encoded `/`, an encoded `\`, and a dot segment, so decoding can't reach another path.

In service discovery, advertise `__metrics_path__` from the decoded key, and take `SdTarget.pathPrefix` from `uri.path` rather than `rawPath`. Prometheus's own escaping then produces what the route looks up.

Add route tests for `métriques` requested as `/m%C3%A9triques`.

**Resolution:** Fixed in #767. When the raw path isn't a key, the scrape route looks it up again with its escapes decoded once (`ProxyHttpRoutes.decodedKey`). It skips a malformed escape and any decoded path with a `/`. From then on it uses the matched key for the agent, the metrics, `/debug`, and the dashboard. A URL `sdTargetPrefix`'s path prefix is advertised decoded. A prefix with an encoded `/` (`%2F`) fails startup, since Prometheus would send it as a `/`. Unlike the review's Fix, `__metrics_path__` keeps each path as registered, because the route's one decode recovers every key from what Prometheus sends.

---

### 13. ✅ The scrape port's call log resolves each client's address by reverse DNS on the request's thread

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/proxy/ProxyHttpConfig.kt:91-103`

**Problem:**
`getFormattedLog` appends `request.origin.remoteHost` (lines 96 and 100). On CIO that is `remoteNetworkAddress?.hostname` (CIOApplicationRequest.kt:95-96), and on the JVM `NetworkAddress.hostname` is `java.net.InetSocketAddress.hostName`, which for an address accepted from a socket does a reverse DNS lookup and blocks until the resolver answers or times out. CallLogging formats the line lazily at DEBUG (`log.debug { formatCall(call) }`), so with `requestLoggingEnabled` on (the default) and the proxy's log level at DEBUG, as while troubleshooting, every scrape-port request does a lookup on Ktor's IO dispatcher, which serves every call. The name comes from the client's DNS and is logged without escaping, beside a method and path that `shown()` escapes.

**Impact:** With the proxy's log level at DEBUG, as while troubleshooting, the first request on each new scrape-port connection blocks a Dispatchers.IO thread in a reverse DNS lookup. With a slow or unreachable resolver, or client addresses without PTR records, it blocks for the resolver's timeout. Prometheus reuses its connections, so its scrapes rarely pay this. A client that opens a connection per request, such as a health check, a script, or a hostile client of the unauthenticated port, makes a lookup per request and can tie up the 64 IO threads that serve every call, stalling scrapes while an operator is debugging.

**Fix:** Log `request.origin.remoteAddress` (the IP as given, no lookup) through `shownValue`, as the scrape span already uses `client.remoteAddress` (ProxyHttpRoutes.kt:213).

**Resolution:** Fixed in #782. getFormattedLog names the client by request.origin.remoteAddress, through shownValue: the socket's address string, with no reverse DNS lookup on the request's thread.

---

### 14. ✅ `ScrapeRequestWrapper` hand-rolls a one-shot completion, and leaves `scrapeResults` publicly settable around the CAS that guards it

**Severity:** low · **Kind:** idiom · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/proxy/ScrapeRequestWrapper.kt:30-33, 54-61, 120-150`

**Problem:**
Completion is spread over four pieces of state: an `AtomicBoolean completed`, a `@Volatile var proxyFailure` with `private set`, a `@Volatile var scrapeResults: ScrapeResults? = null` with a public setter, and `completeChannel = Channel<Boolean>()`. Nothing is ever sent on that channel; it is used only as a close signal for `awaitCompleted`. The comment on `complete()` says that folding the result write into the CAS means "a losing racer ... can't clobber the winning result before the HTTP handler reads it" (finding 16). Because `scrapeResults` can still be assigned from outside the class, though, that guarantee holds only by convention, and `ScrapeRequestManagerTest.kt:30` already stubs the setter. kotlinx.coroutines has a primitive for this shape: `CompletableDeferred.complete()` returns false to the loser and publishes the value, and `withTimeoutOrNull { await() }` is the timed wait.

**Impact:** No bug today, since the only write is in `complete()`. But a later edit or a test can set the results without the CAS, bringing back the clobbering race that finding 16 fixed. A reader also has to check four fields to follow a one-shot handoff.

**Fix:** At least make the setter private (`var scrapeResults: ScrapeResults? = null; private set`), as `proxyFailure` already is, and drop the setter stub at ScrapeRequestManagerTest.kt:30. Better, replace `completed`, the two volatiles, and `completeChannel` with one `CompletableDeferred<Pair<ScrapeResults, ProxyFailure?>>`. `complete()` becomes `deferred.complete(results to failure)`, which returns false to the loser. `awaitCompleted` becomes `withTimeoutOrNull(timeout) { deferred.await() } != null || deferred.isCompleted`, which keeps today's answer for results that land right at the timeout. `scrapeResults` and `proxyFailure` become getters that read `deferred.getCompleted()` once `deferred.isCompleted`. Remove `closeChannel()` from ScrapeDispatch.kt:290's finally, since an incomplete Deferred needs no closing. Remove or rewrite the "closed without results" case at ScrapeRequestWrapperTest.kt:162-171.

**Resolution:** Fixed in #773. The wrapper's completion is one CompletableDeferred holding the results and the failure together. scrapeResults and proxyFailure are read-only getters, complete() calls the deferred's complete, and awaitCompleted waits on await() with a timeout, then checks isCompleted. closeChannel() and its call in ScrapeDispatch's finally are removed.

---

### 15. ✅ `ProxyMetrics`' compute lambdas shadow `PathSeries`' properties with parameters of the same names and hide a mutation in a condition

**Severity:** low · **Kind:** idiom · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/proxy/ProxyMetrics.kt:98-107, 133-137`

**Problem:**
`pathRegistered` (lines 98-107) runs `held?.apply { if (this.identity != identity) { val bytes = bytes(); this.budget.release(this.identity, bytes); this.budget.add(identity, bytes); this.identity = identity } }`. Its parameters `identity` and `budget` have the same names as `PathSeries`' own properties. Inside `apply`, a bare `identity` is the parameter and `this.identity` is the receiver's. Whether the bytes move correctly depends on which of the four reads carry `this.`. On this branch the `budget` parameter is silently ignored. Today that doesn't matter only because `ProxyPathManager.recordRegistration` always passes the same `pathBytes`. `observe` (lines 133-137) updates the series set inside the right operand of `||`: `series in held.series || held.budget.tryAdd(...) { ... }.also { if (it) held.series += series }`. The accounting is right only because `||` short-circuits and `.also` binds tighter than `||`.

**Impact:** Nothing goes wrong today. But an edit that drops a `this.` in `pathRegistered` would either never move a path's series bytes on a takeover (`identity != identity`) or release them from the new identity (`budget.release(identity, ...)`). Swapping the `||` operands in `observe` would charge an already-recorded series again on every scrape. Either change makes the path budget and `proxy_identity_path_bytes` drift from what the paths actually hold, and the code gives no hint of the danger.

**Fix:** Name the receiver instead of using `apply`: `held?.also { s -> if (s.identity != identity) { val moved = s.bytes(); s.budget.release(s.identity, moved); s.budget.add(identity, moved); s.identity = identity } } ?: PathSeries(identity, budget)`. Alternatively, rename the parameters (`newIdentity`). Write `observe`'s charge as statements: `if (series !in held.series) { if (!held.budget.tryAdd(held.identity, seriesBytes(histogram)) { ... }) return@computeIfPresent held; held.series += series }`, then `histogram.labelValues(registered, label).observe(value)` and `held`.

**Resolution:** Fixed in #783. pathRegistered moves a path's series to a new identity with a PathSeries.moveTo of named reads, and observe charges and records a new series as plain statements, with no mutation inside a condition.

---

## 🛰️ Agent Screens Relay

### 16. ✅ With agent auth off, `AgentRelayRegistry.refusalOf` refuses an agent's own reconnect as `CONNECTED`, and the relay never comes up for that connection

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/proxy/relay/AgentRelayRegistry.kt:219-237, 241-252`
- `src/main/kotlin/io/prometheus/proxy/relay/RelayStreams.kt:46-79`
- `src/main/kotlin/io/prometheus/proxy/ProxyServiceImpl.kt:246, 266`
- `src/main/kotlin/io/prometheus/Agent.kt:487-500, 578-585`
- `grafana/alerts.yml:113-115`

**Problem:**
The fix for December 4 audit #22 refuses a launch whose agent is still connected when identities are empty: `identity.isEmpty() && held.connected && held.agentId != agentId -> Refusal.CONNECTED`. It can't tell an impostor from the launch's own agent reconnecting. When the agent's connection goes half-open, the case the November 26 review (#3) names as the main reason an agent reconnects under the same launch, the agent's heartbeat detects it within seconds and reconnects with a new agent ID. The proxy still holds the old context until a path registration displaces it (`REPLACED`) or the inactivity sweep runs, up to `maxAgentInactivitySecs` plus `staleAgentCheckPauseSecs`, 70 s. The agent calls `registerAgent` before `registerPaths` (`Agent.kt:487-500`), so `RelayStreams.grantRelay` runs while the old context's registry entry is still connected, `register` returns `CONNECTED`, and the response carries `dashboardRelay = false`. The grant is decided only there: the agent starts `AgentRelay.run` only when `proxyWantsRelay` is set at registration (`Agent.kt:580-585`), and nothing grants it later. A moment later the path takeover removes the old context, `removed()` disconnects the entry, and the launch belongs to no connected agent.

**Impact:** With the default `proxy.auth` off, an agent that reconnects after a half-open drop loses its screen for the whole new connection, which can last days. Its tab on `/screens` goes down and its relayed page says it isn't connected while it's connected and scraping, and the proxy dashboard's relayed mark goes off. The proxy logs a WARN that the launch is held by another connected agent, and `proxy_agent_screens_refusals_total{reason="connected"}` fires the `ProxyAgentScreensRefusals` alert, which reads as an impersonation attempt.

**Fix:** Let a `CONNECTED` refusal wait instead of ending the relay for the connection. At registration, grant `dashboard_relay` when the registry accepts the launch or refuses it only as `CONNECTED`. Keep refusing `INVALID_LAUNCH` and `OTHER_IDENTITY` there, since neither clears. Have `register` keep a `CONNECTED`-refused agent as pending for its launch, cleared by `removed`. Have `openRequests` and `openUpdates` run `refusalOf` again for a pending agent and take the launch once it passes; until then they return null and 0. Refuse that update stream as the routine `NOT_REGISTERED`, never `NOT_GRANTED`, so it logs at DEBUG and stays outside the `ProxyAgentScreensRefusals` alert. `AgentRelay.run` already opens the streams again every `retryPause` while connected, so the relay comes up seconds after the stale context is removed (`REPLACED`, or the sweep). Count and WARN `CONNECTED` once per pending agent, not on each retry. Add an `AgentRelayRegistryTest` case: a register refused as `CONNECTED`, a `removed` of the holder, then an `openRequests` and `openUpdates` that succeed.

**Resolution:** Fixed in #768. With agent auth off, an agent that registers a launch whose agent is still connected now waits for it (Refusal.CONNECTED.waits). The proxy grants the relay, and the registry stores the agent as waiting until the old connection goes. Until then the agent's relay streams end at once, normally: the request stream returns, and the update stream ends at its binding without a status and reads no more (RelayStreams.endWaiting), so the agent counts and logs no relay failure. The proxy counts each such update stream as the routine not_registered. After the old connection goes, the first stream the agent opens takes the launch (AgentRelayRegistry.entryOf/claim). The wait is logged and counted once as connected.

---

### 17. ✅ `RelayDiffer.activityChange` keeps a tail the agent's full feed has cut short, so the relayed feed grows to 1,000 lines of entries the agent dropped

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/agent/relay/RelayDiffer.kt:185-211`
- `src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt:144-153, 426-435`
- `src/main/proto/proxy_service.proto:358-363`
- `src/main/kotlin/io/prometheus/agent/AgentActivityLog.kt:307-317`

**Problem:**
The protocol says a feed change's new feed is `head` followed by the old feed from `tail_from` to its end (`proxy_service.proto:358`), and `RelayCopy.holdFeedChange` applies it that way: `val entries = (head + activity.drop(from)).take(RelayLimits.FEED)`, with `takeFeed` counting `sentTail = state.sentFeed - feed.tailFrom`. The agent's side doesn't send that. `RelayDiffer.activityChange` accepts a tail when the new feed's rest is only a prefix of the old tail, `val keepsTail = tailFrom >= 0 && rest == sentActivity.drop(tailFrom).take(rest.size)`, and sends `tailFrom` with no length. Once the agent's `AgentActivityLog` is at its capacity (`agent.dashboard.activityLogSize`, 500 by default), every new line removes the oldest (`append`'s `into.removeFirst()`), so the new feed is `[new, e499 .. e1]` and its rest `[e499 .. e1]` is the old tail less `e0`. The differ sends `head = [new], tail_from = 0` and remembers 500 entries; the copy builds `[new, e499 .. e0]`, 501 entries, and counts 501. A simulation of both algorithms with the default 500 lines and 700 new events after a full state ends with the agent holding e700 to e1199 and the copy holding 1,000 entries down to e200; the copy's first 500 match the agent's, so later changes still index correctly, which is why nothing refuses it.

**Impact:** A relayed agent's Activity view shows more than the agent's own page. It holds the agent's newest lines, then older lines the agent has already dropped, up to `RelayLimits.FEED`: 1,000 lines at the default `activityLogSize` of 500, while the Settings tab says `Activity feed: 500 lines`. The extra lines are real events in the right order, and the copy's `sentFeed` overcounts the agent's feed. This is the steady state for any agent whose feed has filled while a page stays open, which is normal on a `/screens` wall display. It lasts until a new full state, or a change that resends the whole feed, such as a burst folding into a line below the newest. The extra entries take only a small part of the copy's budget.

**Fix:** Send the tail's length. Add `int32 tail_count = 4` to `RelayActivityChange`, the number of entries of the old feed from `tail_from` that the new feed keeps, where 0 means to its end, as an agent before it sent. `RelayDiffer.activityChange` sets it to `rest.size` when `keepsTail`. `RelayCopy.holdFeedChange` keeps `activity.drop(from).take(tailCount)`, and `takeFeed` counts `sentTail = minOf(tailCount, state.sentFeed - feed.tailFrom)` when it's positive. Since `rest` is never empty when `tail_from >= 0`, 0 is free for the old meaning. Add a `RelayCopyTest` round trip that drives a `RelayDiffer` from a full `AgentActivityLog(capacity = 2)` and checks that the copy's feed equals the agent's after each new line.

**Resolution:** Fixed in #777. RelayActivityChange gains tail_count: how many entries of the old feed, starting at tail_from, the new feed keeps. 0 keeps the rest, which is what an older agent sends, so the field is wire compatible both ways. RelayDiffer sends the length of the run it keeps, and RelayCopy keeps only that run and counts the agent's feed the same way (keptTail). A full feed that drops its oldest line for each new one no longer grows the relayed feed to 1,000 lines of entries the agent had already dropped.

---

### 18. ✅ A change crowded by removed paths sets `RelayDiffer.feedLimit` to 0 for good, and the relayed feed stays empty until the next full state

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/agent/relay/RelayDiffer.kt:46-47, 98-113, 189-201`

**Problem:**
`changes()` gives the feed what the header and the removed paths' names leave: `activityChange(snapshot, maxMessageBytes - envelopeBytes - fixed - ACTIVITY_SLACK_BYTES)`. When the new head lines don't fit, `activityChange` cuts the whole feed to that budget and lowers the limit for every later change: `if (!fits) feedLimit = sentHead`. Only `full()` raises it again. A change falls back to a full state only when the head message itself is too large (`head.serializedSize + envelopeBytes > maxMessageBytes`). So a change whose removed paths fill all but a few hundred bytes of the message, such as a discovery reconcile removing about 20,000 paths of 50 characters, sends an empty head with `tail_from = -1` and sets `feedLimit = 0`. After that, `snapshot.activity.take(0)` is empty, so every activity change sends `head = []` and `tail_from = -1`, and the copy's feed is cleared each time. The copy holds what was sent (`activity.size == sent`), so it doesn't report itself `truncated`.

**Impact:** The window is narrow, a removal list within a few hundred bytes of 1 MiB. When it's hit, the relayed Activity view stays empty, with no notice, for as long as the page stays open, while the agent's own page shows its whole feed. A smaller `feedLimit` set the same way stays too low, which is the intended behavior only when the feed itself is too large for a message.

**Fix:** Don't let a change's removed paths lower `feedLimit`. In `changes()`, check whether the new head lines would fit the budget a change with no removed paths leaves (`maxMessageBytes - envelopeBytes - headerSize - ACTIVITY_SLACK_BYTES`). If they fit that budget but not this change's, leave the feed out of this change, and keep `sentActivity` and `sentChangeCount` as they were. The next change, at the next tick or feed write, then sends the feed without the removals ahead of it. Lower `feedLimit` only when the head lines don't fit even without removed paths. Add a `RelayDifferTest` case with a removal list sized to leave less room than one new line. It should check that the next change carries the feed and that a `RelayCopy` fed both changes holds the agent's whole feed.

**Resolution:** Fixed in #777. RelayDiffer.changes now sizes the feed against the room a change with no removed paths would leave. It lowers feedLimit only when the feed doesn't fit even there. When the removed paths alone leave no room for the new lines, the change leaves the feed out and keeps sentActivity and sentChangeCount, so the next change (the next tick or feed write) sends it.

---

### 19. ✅ `RelayFootprint.header` counts the header's strings at their UTF-8 size, half what the JVM holds for text past Latin-1

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/proxy/relay/RelayFootprint.kt:15-17, 77-89, 107-113`

**Problem:**
Rows, settings, and feed entries count each string with `text()`, at two bytes a character for a string with any character past Latin-1, since the JVM then stores the whole string in UTF-16. The header counts `HEADER + header.serializedSize + elements * HEADER_ELEMENT`, on the grounds that its encoded size "is at least its characters". That counts characters, not bytes. A 4,096-character string of ASCII with one `Ā` (U+0100) encodes to about 4,097 bytes but is held as 8,192 bytes plus its objects. A header carries up to `RelayLimits.LIST` endpoints, whose failure messages `cut.text` keeps at 4,096 characters, plus the discovery lists. A hostile agent can send a header of about 230 endpoints with such messages within the 1 MiB message limit. It's estimated at about 1.04 MB and held at about 2.07 MB, roughly twice the estimate, against the KDoc's claim that a copy holds under 1.6 times its estimate whatever an agent sends.

**Impact:** Each copy can hold up to about 1 MiB more than its estimate, past both `RelayLimits.MAX_COPY_BYTES` and the `proxy.dashboard.agentScreensMaxMBytes` total. That adds up over the watched and kept copies (up to the sessions plus 100 disconnected launches). An honest agent's header gains a little from localized exception messages.

**Fix:** Count the header's strings as the rest of the copy's are. Sum `text()` over the agent name, ID, and launch ID, the connection's state and transport, each endpoint's spec and failure message, and the discovery's file, failure message, skipped paths and URLs, collisions, and duplicates. Add the per-object allowances in place of `serializedSize`, and measure `HEADER` and `HEADER_ELEMENT` again without the strings. Add a `RelayFootprintTest` case for a header whose strings hold one character past Latin-1.

**Resolution:** Fixed in #777. RelayFootprint.header counts each of the header's strings with text(), at two bytes a character when one is past Latin-1. Its endpoints and skipped entries count at HEADER_ELEMENT, and collisions and duplicates as list slots. HEADER (832) and HEADER_ELEMENT (112) were measured again without the strings (1,228 and 161 bytes of heap). A hostile header of 230 endpoints with 4,096-character messages past Latin-1 now holds 1.01 times its estimate, down from 1.97.

---

### 20. ✅ `RelayCopy.put` drops a row `RelayDecoder.pathOf` refuses without marking the copy partial

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt:437-446`
- `src/main/kotlin/io/prometheus/proxy/relay/RelayDecoder.kt:124-134`
- `src/main/kotlin/io/prometheus/proxy/relay/RelayCut.kt:75-77`

**Problem:**
`pathOf` returns null for a path longer than `limits.path` (`keepsPath`: `path.length <= limits.path`, which is `proxy.internal.maxPathLength`, 512 by default), and `put` skips it: `RelayDecoder.pathOf(row, rowCut, state.header.pathHistorySize)?.let(state::hold) == true`. No `dropRow` runs, so `partial` stays null. The agent doesn't check its paths against the proxy's length limit, which it can't know. A 600-character path registers, the proxy refuses it in `formRejection`, and the agent's own dashboard shows the row as refused. That row is exactly the one the copy leaves out, with no notice. By contrast, a row past `maxPathsPerAgent` or the budget is dropped with `TOO_LARGE` or `TOTAL_FULL`.

**Impact:** An operator using the relayed page to see why a path isn't scraped doesn't see the path at all, and the page doesn't say it shows only part of the agent's state.

**Fix:** In `put`, count a row `pathOf` refuses as dropped: call the state's `dropRow(Partial.TOO_LARGE)` and return true, so the copy publishes as `truncated` and the page names it. Alternatively, hold such a row under its cut path for display only, marked partial too. Add a `RelayCopyTest` case with a path one character past `maxPathLength`.

**Resolution:** Fixed in #777. RelayCopy.put now counts a row that RelayDecoder.pathOf refuses, such as one whose path is past proxy.internal.maxPathLength, as dropped with Partial.TOO_LARGE (State.refuseRow). The copy shows as truncated, and its page notice now says the state is larger than the proxy keeps or names a path the proxy refuses. A change that refuses the same row again publishes nothing new.

---

### 21. ✅ `RelayPages.scrape` checks `isRelayed` apart from the registry's enqueue, so a Scrape now that races the relay coming up skips the relayed limits and the proxy's log line

**Severity:** low · **Kind:** correctness · **Confidence:** plausible

**Where:**
- `src/main/kotlin/io/prometheus/proxy/dashboard/RelayPages.kt:164-176, 204-211`
- `src/main/kotlin/io/prometheus/proxy/relay/AgentRelayRegistry.kt:409-430, 484, 651-681`
- `src/main/kotlin/io/prometheus/common/dashboard/ScrapeNowLimits.kt:32-48`

**Problem:**
`RelayPages.scrape` decides which way a relayed Scrape now goes with a check whose answer can be stale by the time it's acted on:
```kotlin
!registry.isRelayed(launch) -> registry.scrapeNow(launch, key, client)
else -> scrapeWithinLimits(launch, key, client).also { logScrape(launch, key, client, it) }
```
`isRelayed` takes the registry's lock and lets go of it; `scrapeNow` takes it again in `enqueue`, which sends the request whenever the entry is `relayUp` at that moment. The first branch exists only to have the registry say why it refuses ("relay is down", "isn't connected") without spending the path's cooldown. When the agent's relay comes up between the two, as it does once its `readDashboardRequestsFromProxy` and `writeDashboardUpdatesToProxy` streams open after a registration or after a relay restart (`AgentRelay.run` retries every 5 seconds), `enqueue` finds `relayUp` true and sends the scrape to the agent from the first branch: outside `ScrapeNowLimits.within`, so neither the four-at-once limit for the launch nor the per-path cooldown applies, and without `logScrape`, the proxy's own record of a relayed scrape (December 4 audit, #23). The reverse race spends a cooldown for nothing: `isRelayed` is true, the relay goes down, `within` takes the path's cooldown (`cooldowns.tryAcquire(key)`) before `scrapeNow` refuses as unavailable, so a retry within 5 seconds of the relay's return is refused as "scraped from the dashboard less than 5s ago", contrary to the KDoc's "without spending the path's cooldown".

**Impact:** A viewer's Scrape now that lands in the microseconds while an agent's relay streams open reaches the agent with no limits on the proxy's side, and the proxy logs no line for it, so the audit trail added for December 4 audit #23 misses that scrape. The damage is bounded: `MAX_PENDING` caps a launch at 32 waiting requests, and an honest agent's `AgentScrapeNow` still applies its own `ScrapeNowLimits`. The reverse race spends a path's cooldown on a request the registry then refuses as unavailable, against the KDoc's "without spending the path's cooldown". Since an honest agent's relay stays down for its 5-second retry pause, that rarely refuses a real retry.

**Fix:** Make the not-relayed branch unable to enqueue: give the registry a method that returns the refusal `enqueue` would give for a launch that isn't relayed, without sending anything (or null when it is), and call `scrapeWithinLimits` only when it returns null, so a relay that comes up in between yields one 503 the viewer retries rather than an unlimited scrape. For the reverse race, have `scrapeWithinLimits` give the cooldown back when the registry refuses as unavailable, or take the cooldown inside the registry's lock with the enqueue.

**Resolution:** Fixed in #768. RelayPages.scrape now asks the registry which refusal scrapeNow would give (AgentRelayRegistry.scrapeNowRefusal) before applying its limits. A relay that comes up in between therefore no longer lets a scrape skip the limits and the INFO line. If the registry then refuses the request without sending it, because the relay went down meanwhile or the queue is full, the path's cooldown is given back (scrapeNow's unsent callback, ScrapeNowLimits.giveBack, KeyedThrottle.forget).

---

### 22. ✅ Predicates with side effects apply relay state in `failPending`, `put`, and `takeChange`

**Severity:** low · **Kind:** idiom · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/proxy/relay/AgentRelayRegistry.kt:546-558`
- `src/main/kotlin/io/prometheus/proxy/relay/RelayCopy.kt:400-410, 437-446`

**Problem:**
Three places hide a mutation inside a predicate. `failPending` adds to `fx.done` inside `removeAll`'s predicate: `(waiting.agentId == agentId).also { if (it) fx.done += ... }`. `put` holds each row inside `count`: `rows.count { ... ?.let(state::hold) == true } > 0`. `takeChange` removes paths the same way: `change.removedPathsList.count { state.remove(it) } > 0`. The last two depend on `count` visiting every element. The natural rewrite to `any { }` reads the same but short-circuits, so a change would stop holding rows after the first one that changed something, with no compiler warning.

**Impact:** Nothing is wrong today. But a likely cleanup would silently drop rows and path removals from relayed changes, and the Scrape now failures are harder to find inside a filter predicate.

**Fix:** Make the mutation explicit. Use `var changed = false; for (row in rows) if (pathOf(...)?.let(state::hold) == true) changed = true`, and the same for the removals. For `failPending`, iterate `pending.entries` with an explicit iterator, removing and recording each waiter of the agent, or `filterValues` first and then remove the keys.

**Resolution:** Fixed in #777. failPending first filters the agent's waiters, then removes their keys and records each refusal. put and takeChange now use explicit loops that set a changed flag, so no predicate hides a change to relay state, and a later cleanup to any { } can't skip rows or removals.

---

## 🤖 Agent

### 23. ✅ `registerPaths` fails a connect that discovery could serve, though `servesNothing` keeps the same connection

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/agent/AgentPathManager.kt:263-271, 289-290, 579-593`
- `src/main/kotlin/io/prometheus/Agent.kt:500-504, 556-562, 592-606`

**Problem:**
`registerPaths()` fails the connect attempt when every static path is refused for a cause that can't clear: `val allRejected = pathConfigs.isNotEmpty() && rejectedCount == pathConfigs.size` and then `if (allRejected && !hasRejectedStaticPaths) throw RequestFailureException("Proxy rejected all ${pathConfigs.size} static paths")`. That check ignores discovery. The connection's retry and reclaim tasks end a connection only on `servesNothing`, which is `servesNoStaticPath() && !hasRejectedStaticPaths && !agentConfigVals.discovery.enabled`. `AgentPathManagerTest` states the reason for the discovery term: "Discovery can register a path on this connection at any reconcile." So the agent keeps a connection in this state when it arises mid-connection, but refuses the same state at connect. Discovery runs only as a connection task, which `launchConnectionTasks` starts after `registerPaths` returns (`Agent.kt:556-562`). An attempt that throws there never reconciles. Trigger: `agent.discovery.enabled = true`, with static paths, such as the agent's own `agent.metrics.proxyPath` or a `source()` path, that the proxy refuses as `NOT_AUTHORIZED`, `INVALID_PATH`, or `PATH_LIMIT_REACHED`. For example, the identity's `proxy.auth` globs might cover only the discovered paths. On every attempt `registerAgent` succeeds, `registerPaths` throws, `registrationFailed` records a failed connect, and the run loop reconnects after `reconnectPauseSecs`. AGENTS.md says the tasks end such a connection "as `registerPaths` fails such a connect", which is true only with discovery off.

**Impact:** The agent registers none of its discovered paths, and it reconnects every 3 seconds for as long as the proxy refuses its static paths. Prometheus gets 404s for every discovered target behind it. If the same refusals arrive on a later retry instead, after the connect, discovery keeps running and serves those paths, so the outcome depends on timing.

**Fix:** Fail the attempt on the condition the tasks use. After the registration loop, use `if (servesNothing) throw RequestFailureException(...)`. That equals today's check plus `!agentConfigVals.discovery.enabled`: a taken-over path is neither counted as rejected nor treated as unserved, so `allRejected` and `servesNoStaticPath()` agree after the loop. Add an `AgentPathManagerTest` case for a refused static path with discovery on. Also make the `rejects` comment in `AgentFailover.tla` say it applies with discovery off.

**Resolution:** Fixed in #769. registerPaths now fails a connect only when the connection serves nothing (servesNothing), the same test the retry and reclaim tasks use. So an agent with discovery on stays connected and registers its discovered paths when the proxy refuses every static path for a cause that can't clear, where before it reconnected or failed over without end. The configuration and production pages, the troubleshooting page, AGENTS.md and registrationFailed's KDoc now say that such a refusal sends the agent on to the next endpoint only with discovery off.

---

### 24. ✅ `buildScrapeResults` serves a target's truncated body as a successful scrape

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed (reproduced against Ktor 3.6.2 CIO)

**Where:**
- `src/main/kotlin/io/prometheus/agent/AgentHttpService.kt:446-473`

**Problem:**
The body is read with `val contentBytes = response.bodyAsChannel().readBuffer(maxContentLength + 1).readByteArray()` (line 466) and passed to `scrapedResults(ScrapedBody(contentBytes, contentType, statusCode), ...)` with no check that the body ended cleanly. Two things let a cut-off body through. First, ktor-io's `ByteReadChannel.readBuffer(max: Long)` loops `while (remaining > 0 && !isClosedForRead)` and, unlike the no-argument `readBuffer()`, never calls `rethrowCloseCauseIfNeeded()`. A `ByteChannel` closed with a cause reports `isClosedForRead` at once, so when a chunked body's connection drops between two iterations of the loop, the read returns whatever was buffered, often nothing, with no exception. Second, CIO's `parseHttpBody` copies a Content-Length body with `input.copyTo(out, contentLength)`, which stops quietly at EOF. The client's `DefaultTransform` hands a streamed `ByteReadChannel` on with no length check: Ktor's `checkContentLength` runs only on the ByteArray branch and in `SavedCall`. So a body shorter than its `Content-Length` header is never noticed. This came in with #342 (October 27 review, #8), which made the fetch stream. Before it, the saved call ran `checkContentLength` and the no-argument `readBuffer()` rethrew the close cause, so both cases failed the scrape. Reproduced against Ktor 3.6.2 CIO with a raw socket target, reading the body exactly as line 466 does: a `Content-Length: 1000` response cut after 110 bytes returned status 200 with 110 bytes in every run, with no exception. Runs with a chunked body threw `ClosedByteChannelException` ("Chunked stream has ended unexpectedly") in most runs and returned 200 with 0 bytes, silently, in about 5% of them.

**Impact:** When a target restarts, crashes, or has its connection reset partway through writing its metrics, which is ordinary during deploys and OOM kills, the agent records a successful scrape and Prometheus gets a 200 with a partial or empty body. An empty body makes every series of the target go stale while `up` stays 1. A body cut at a line boundary drops the series after the cut with no error anywhere. A body cut mid-line fails Prometheus's parse while the agent counts the scrape as `success`, and with a filter configured the cut line can be dropped as an unmatched name, leaving a body that parses cleanly. The scrape history and `agent_scrape_request_count_total{type="success"}` both report it as successful.

**Fix:** After the read, rethrow the channel's close cause, and compare the size with a declared Content-Length, as Ktor's own `checkContentLength` does:
```kotlin
val channel = response.bodyAsChannel()
val contentBytes = channel.readBuffer(maxContentLength + 1).readByteArray()
channel.closedCause?.let { throw it }
val contentByteSize = contentBytes.size.toLong()
if (contentLength != null && contentByteSize <= maxContentLength && contentByteSize != contentLength)
  throw IOException("Content-Length mismatch: expected $contentLength bytes, received $contentByteSize")
```
The scrape then fails through `fetchGuarded` as a `failure`, a 503 to Prometheus, as an unreachable target does. The close cause in the chunked case is the body writer's `ClosedByteChannelException`, not a CancellationException, so `failedResults` handles it rather than letting it propagate. Add Kotest cases to `AgentHttpServiceTest` with a raw `ServerSocket` target: a body shorter than its Content-Length and an unterminated chunked body, asserting that both fail and neither is counted as `success`.

**Resolution:** Fixed in #766. `AgentHttpService.readBody` now fails the scrape when the target's body was cut short. That covers a channel closed with a cause and a body whose size differs from the Content-Length the engine read it by, so the scrape counts as a `failure` (503). The new `framingLength` skips the comparison where CIO doesn't read the body by its Content-Length: a chunked body (RFC 9112 §6.3), a 204, and a negative length, which Ktor's `checkContentLength` also skips. The review's `channel.closedCause?.let { throw it }` was not enough: Ktor often closes the channel with a CancellationException ("Receive failed"), which `failedResults` would have rethrown. `endedEarly` checks `ensureActive()` and wraps any other cause in an IOException named after the body's real failure.

---

### 25. ✅ `MetricFilter` matches a counter family by a name that changes with the exposition format Prometheus negotiates

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/agent/filter/MetricFilter.kt:256-269, 301-304, 383-405`
- `website/prometheus-proxy/docs/configuration/agent.md:414-430`

**Problem:**
A `# HELP`/`# TYPE` line opens a family and `currentVerdict = keepFamily(family)` decides it once against the name on that line; every sample whose name is the family plus a `FAMILY_SUFFIXES` entry (`_total`, `_created`, `_info`, ...) then inherits the verdict. But the name on the TYPE line for a counter differs by format. In the Prometheus text format the client libraries write `# TYPE http_requests_total counter` (client_java 1.10.0's `PrometheusTextFormatWriter.writeCounter`, and Go's expfmt), while in OpenMetrics they write `# TYPE http_requests counter` with samples `http_requests_total` and `http_requests_created` (`OpenMetricsTextFormatWriter`). Prometheus's default `scrape_protocols` prefer OpenMetrics and the agent forwards that `Accept` (minus protobuf, `textOnlyAccept`), so a target that speaks OpenMetrics answers Prometheus's scrapes in it, while `curl` and the proxy's own Scrape now usually get the text format. With `metricNameAllow: ["http_requests_total"]`, `keepFamily("http_requests")` is false under OpenMetrics and the whole counter is dropped; with `metricNameDeny: ["http_requests_total"]` the counter is kept. The same rule written as `http_requests` does the reverse under the text format. `MetricFilterTest`'s "an OpenMetrics counter family should keep its _total and _created series" uses `allow = ["requests"]`, a rule that would drop that counter in the text format. The docs say matching is against "the family's name" and liken the rules to `metric_relabel_configs`, which always see `http_requests_total`.

**Impact:** An operator who writes a filter from what `curl` shows, the `_total` name, gets the counter dropped from every Prometheus scrape (an allow rule) or not dropped at all (a deny rule), and the agent's Scrape now and the proxy's, which show the text format, don't reproduce it. The same filter also changes meaning when a target's client library is upgraded to one that serves OpenMetrics, or when Prometheus's `scrape_protocols` change. Info metrics (`foo` vs `foo_info`) have the same split.

**Fix:** Judge a counter or info family by both of its names: when the TYPE line names a `counter` (or `info`) whose name lacks the suffix, as OpenMetrics writes it, evaluate `keepFamily` against the family name and the name with `_total` (or `_info`) appended, keeping the family when either is allowed and dropping it when either is denied, so a rule written in either spelling works in both formats. This needs the TYPE line's type, which `Exposition.commentFamily` discards today, so return the type alongside the name (or parse it in `filterText`), and decide a family opened by HELP alone at its TYPE line. Document which names a rule matches, and add `MetricFilterTest` cases running the same allow and deny rules over a counter in both formats.

**Resolution:** Fixed in #766. `Exposition.familyComment` now returns a TYPE line's type along with the family name. `MetricFilter.keepFamily` judges a counter by both its names, with and without `_total`, and an `info` family by both, with and without `_info`. It keeps the family when either name is allowed and drops it when either is denied. Each name is held to MAX_MATCHED_NAME_LENGTH on its own. `FilterPass` holds a family's HELP and UNIT lines that come before its TYPE line, and leaves its verdict undecided until the TYPE line or another line decides it, so each rule is matched once per name per family. The filter section of the agent configuration page documents the matching.

---

### 26. ✅ `Agent.triggerShutdown` swallows the `InterruptedException` from `awaitTermination`, clearing the caller's interrupt flag

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/Agent.kt:931-934, 1013-1027`
- `src/main/kotlin/io/prometheus/agent/AgentGrpcService.kt:357-366, 388-392`
- `src/main/kotlin/io/prometheus/agent/EmbeddedAgentInfo.kt:96-111`

**Problem:**
Guava calls `triggerShutdown()` on the thread that calls `stopAsync()`. For `Agent.stop()`, and for `EmbeddedAgentInfo.shutdown()` or `close()` without a stop timeout, that is the embedder's own thread. `triggerShutdown()` runs `shutDownChannelPermanently()`. After `channel.shutdownNow()`, that waits in `channel.awaitTermination(CHANNEL_TERMINATION_TIMEOUT_SECS, SECONDS)`, which is a `CountDownLatch.await`. The latch's await throws `InterruptedException` and clears the flag if the thread is interrupted when the wait starts, even if the latch is already open, or during the wait of up to 5 seconds. `runCatchingCancellable { grpcService.shutDownChannelPermanently() }.onFailure { e -> logger.warn(e) { "triggerShutdown() failed to shut down the gRPC channel: ${e.message}" } }` catches the exception and logs it, and nothing restores the flag. `stopSync()` then waits uninterruptibly and returns with the flag clear. `EmbeddedAgentInfo.shutdown()`'s KDoc promises that "an interrupt doesn't end the wait; the calling thread keeps it." Trigger: a host thread catches an `InterruptedException`, restores the flag as Java convention says, and then calls `shutdown()` in its cleanup.

**Impact:** The host's thread returns from `shutdown()` without its interrupt status, so code after it never sees the cancellation, such as an executor's `shutdownNow()` or a test's timeout. The log also shows a WARN with a stack trace saying the gRPC channel failed to shut down. In fact `shutdownNow()` had already run, and only the wait for it was cut short.

**Fix:** In `shutDownChannelLocked`, keep the interrupt. Catch `InterruptedException` around `awaitTermination` and call `Thread.currentThread().interrupt()`, or wait uninterruptibly until the deadline and re-interrupt at the end, as Guava's `Uninterruptibles` does. Log a wait cut short this way at DEBUG, not as a failure to shut down.

**Resolution:** Fixed in #769. shutDownChannelLocked now waits for the channel through awaitChannelTermination. That waits up to CHANNEL_TERMINATION_TIMEOUT_SECS through any interrupt and sets the thread's interrupt flag again afterwards. So Agent.stop(), EmbeddedAgentInfo.shutdown() and close() keep an interrupted caller's flag, and the agent no longer logs a WARN that it failed to shut the channel down.

---

### 27. ✅ A connect or heartbeat cut short by the agent's own stop is logged and counted as a failure

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/agent/AgentGrpcService.kt:463-493, 515-522, 746-767`
- `src/main/kotlin/io/prometheus/Agent.kt:463-466, 487-490`

**Problem:**
`registrationFailed` does nothing while the agent stops, `if (agent.isRunning) connectFailed(agent.proxyHost, e, ...)`, and its KDoc gives the reason: "Nothing, as the agent stops: its attempt was cut short." `connectAgent` has no such guard: its `getOrElse { e -> connectFailed(proxyHost, e); false }` runs in any state. `connectToProxy` then counts `connectCount.labelValues(launchId, AgentMetrics.FAILURE).inc()`, and `registerAndServe` counts the registration's outcome without checking either. `sendHeartBeat` logs every failure as `logger.warn(ShownThrowable.of(e)) { "Heartbeat failure: ..." }` and counts it. Guava sets STOPPING before it calls `triggerShutdown()`, whose `shutdownNow()` fails every call in flight with `UNAVAILABLE: Channel shutdownNow invoked`, so `agent.isRunning` is already false when these paths run. Trigger: stop an agent whose proxy host drops packets. Each `connectAgent` then waits for the connect timeout, so the stop nearly always lands mid-connect. Any stop that catches a connect, registration, or heartbeat in flight does the same.

**Impact:** A stop that cuts a connect short logs "Cannot connect to proxy at ..." at WARN with a stack trace whenever the failure's key is new. It always is for an agent that never connected, and usually is for one whose earlier attempts timed out. The stop also adds a CONNECT_FAILED line to an activity feed that is itself shutting down. A heartbeat cut short logs "Heartbeat failure" at WARN with a stack trace. Each case also bumps a failure counter (`agent_connect_count_total{type="failure"}` or `agent_heartbeats_total`), but `AgentMetrics.close()` removes the agent's series as it stops, so the count shows only for a moment. The WARN tells an operator the proxy failed when only the agent's own stop ended the attempt.

**Fix:** Guard these paths as `registrationFailed` is guarded. In `connectAgent`'s `getOrElse`, call `connectFailed` only `if (agent.isRunning)`, and otherwise log at DEBUG. In `connectToProxy` and `registerAndServe`, count the connect outcome only while `isRunning`. In `sendHeartBeat`, once `!agent.isRunning`, log the failure at DEBUG and skip the count.

**Resolution:** Fixed in #769. A failure that comes after the agent's own stop began is now logged at DEBUG and not counted. This covers a connect, a registration, a heartbeat, a static path's retry, a discovered path's registration and a stale discovered path's unregister. It is not counted in agent_connect_count_total or agent_heartbeats_total, and is not recorded as the path's failure on the agent's dashboard. connectAgent, sendHeartBeat, connectToProxy and registerAndServe check agent.isRunning. AgentPathManager's three path call sites use a new companion helper, failedAsItStops.

---

### 28. ✅ Three agent log lines still write outside text unescaped: the agent ID the proxy assigns, a scrape request's path, and a discovery file's unusable paths

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/agent/AgentClientInterceptor.kt:43-47`
- `src/main/kotlin/io/prometheus/agent/AgentGrpcService.kt:477-478, 757-758, 805`
- `src/main/kotlin/io/prometheus/agent/discovery/FileDiscoverySource.kt:91-92`

**Problem:**
**From the proxy.** December 4 #14 put the proxy's text in the agent's log lines through `shownValue` and `shownMessage`, but the agent ID the proxy hands out was left out. With the transport filter disabled, `connectAgentWithTransportFilterDisabled(EMPTY_INSTANCE).also { agent.agentId = it.agentId }` stores any string the proxy returns, with no check of length or characters. `sendHeartBeat` then logs it raw: `logger.warn { "Heartbeat: agentId $anAgentId not found on proxy" }`. With the filter on, the interceptor stores the `agent-id` header and logs `"Assigned agentId: $agentId to $agent"` at INFO. Not verified: whether gRPC's header decoding passes control characters. Separately, `readRequestsFromProxy` logs `path=${grpcRequest.path}` raw at DEBUG for every scrape request. Trigger: a hostile proxy, or anyone in the middle of a plaintext connection, assigns an agent ID containing a newline and a forged log line, then answers a heartbeat with `valid = false`.

**From a discovery file.** `val described = dropped.map { "(path='${it.path}', url='${sanitizeUrl(it.url)}')" }` is logged as is: `logger.warn { "Skipping ${dropped.size} discovery entries ...: $described" }`. The entries in `dropped` are exactly those `PathDiscoverySource.usable` refuses, which includes every path `AgentValues.pathProblem` refuses for a control character or whitespace, such as a CR or LF. The activity log copy of the same text is escaped (`AgentActivityLog.record` passes `detail` through `shownValue`), but the log line isn't. The December 4 audit's model (#16, #720) treats the discovery file's writer as trusted only to write that file, and #14 (#722) made every outside string go through `shownValue`/`shownMessage` before it is logged; this line was missed.

**Impact:** A hostile proxy can forge lines in the agent's log at WARN, which is what #14 closed for the proxy's reasons and paths. The ID is also unbounded, so a single line can be made arbitrarily long. The same raw ID appears on the agent's `/debug` page. A discovery file writer, a generator or a person with write access to that one file, can put a path such as `x\n2026-12-16 ... INFO ... Registered ...` in an entry and have the agent write forged lines into its log, the thing the audit's escaping was meant to prevent. Paths are also uncut here, so one long entry makes a very long log line.

**Fix:**
**From the proxy.** Validate the assigned ID where it is stored, in `connectAgent` and in the interceptor. Refuse one that is blank, longer than a sane bound, or contains a control character, and fail the connect as the interceptor already does for a missing header. Log `shownValue(agentId)` in the two log lines, and `shownValue(grpcRequest.path)` in the DEBUG line.

**From a discovery file.** Escape and cut each value as the activity log does: `"(path='${shownValue(it.path)}', url='${shownMessage(sanitizeUrl(it.url))}')"` (or `shownValue(sanitizeUrl(it.url))`), so the log line and the activity entry show the same safe text. Add a `FileDiscoverySourceTest` case with a path holding `\n` that asserts the logged message has `\\n`.

**Resolution:** Fixed in #781. The agent now checks the agentId the proxy assigns before keeping it (the new AssignedAgentId). It checks both AgentClientInterceptor's header and, with the transport filter disabled, connectAgent's answer. A blank ID, one over 64 characters, or one with a character shownValue escapes fails the connect. The heartbeat WARN, the interceptor's INFO line and the scrape request's DEBUG path go through shownValue. A discovery file entry's url and labels, which the agent registers as written, are now redacted, escaped and cut in every agent log line that names them: the skipped-entry WARN, AgentPathManager's Registered and Unregistered INFO lines, PathContext.toString (each scrape's DEBUG line), the 413 WARNs, ScrapeResults.errorCode's WARN on each failed scrape, and the cross-origin redirect WARN in followSameOriginRedirects, which names the URL the redirect came from.

---

### 29. ✅ A reclaim refused as `INVALID_AGENT` logs "not retrying", though the takeover is kept and retried

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/agent/AgentPathManager.kt:376-396, 541-569, 1005-1008, 1119-1130`

**Problem:**
`dropsTakeover` is `!retryable && rejectionCause != INVALID_AGENT`, so a reclaim the proxy refuses as `INVALID_AGENT` keeps its takeover. The path is retried after its backoff, and `clear()` makes it due at once on the next connection. `refusedFor` shows it on the dashboard with `retrying = true`. `reclaimFailed` still sends it through the general branch, `else -> logRejection(source, path, rejection, repeat = tried.refusal == cause, retryIn = retryIn)`. Because `INVALID_AGENT` isn't retryable, `logRejection` skips its repeat check `if (e.retryable && repeat)`, records a PATH_REFUSED line in the feed, and logs `"Proxy rejected $kind path /$path, not retrying: ..."` at WARN. Every later retry on the same connection logs that line again, since the repeat check never applies. Trigger: the proxy drops this connection's context, for example by eviction, while a taken-over path's reclaim is in flight.

**Impact:** The log says the agent gave up on the path at the moment it keeps the path to take back, and the log contradicts the dashboard, which shows the path retrying. An operator reading the WARN would conclude the path is lost.

**Fix:** Give `INVALID_AGENT` a branch of its own in `reclaimFailed`. Log it at INFO, for example "Proxy dropped this connection's context; taking back /$path on the next connection", count it in `agent_path_rejections_total`, and leave the "not retrying" WARN to refusals that actually drop the path.

**Resolution:** Fixed in #769. reclaimFailed now sends an INVALID_AGENT refusal, which keeps the path for the next connection, to noteContextDropped. That counts it in agent_path_rejections_total and logs at INFO once, then at DEBUG. Before, logRejection logged a WARN on every try that the agent wasn't retrying the path and added PATH_REFUSED to the activity feed.

---

### 30. ✅ `agent_scrape_request_count_total` and `agent_dashboard_scrapes_total` don't start at zero, and `PerLaunch.startAtZero` casts every metric to `Counter`

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed (the cast's fix checked with `javap`)

**Where:**
- `src/main/kotlin/io/prometheus/agent/AgentMetrics.kt:72-73, 87-93, 405-436`
- `src/main/kotlin/io/prometheus/agent/AgentHttpService.kt:697-700`

**Problem:**
**The two counters.** The `init` block says "Each counter's known series, at zero, so increase() and rate() see the first event rather than only a second one" and calls `startAtZero` for each `PER_LAUNCH` entry, but `PerLaunch(SCRAPE_REQUEST_COUNT)` and `PerLaunch(DASHBOARD_SCRAPE_COUNT)` are listed with no label values, so neither starts. Both have known series: the scrape counter's `type` is one of `SUCCESS_LABEL` and the four private constants `INVALID_PATH_MSG`, `UNSUCCESSFUL_MSG`, `TIMED_OUT_MSG`, `FAILURE_MSG` in `AgentHttpService`, and the dashboard counter has only `launch_id`, the case `LAUNCH_ONLY` already covers for `DISCONNECT_COUNT` and others.

**The cast.** `private class PerLaunch(val metric: StatefulMetric<*, *>, private val atZero: List<List<String>> = [], ...)` has `fun startAtZero(launchId: String) = atZero.forEach { (metric as Counter).labelValues(launchId, *it.toTypedArray()) }`. Every entry that passes `atZero` today (CONNECT_COUNT, DISCONNECT_COUNT, ENDPOINT_ADVANCE_COUNT, HEARTBEAT_COUNT, PATH_REJECTION_COUNT, DISCOVERY_RECONCILE_COUNT, SCRAPE_RETRY_COUNT, the dashboard login, refusal, and relay failure counts, PATH_TAKEOVER_COUNT) is a counter, so nothing fails now. Trigger: a later entry that gives `atZero` to a gauge or histogram, which compiles.

**Impact:**
**The two counters.** The first `timed_out`, `failure`, `unsuccessful`, or `invalid_path` scrape of each type after an agent starts creates its series at 1, which `increase()` and `rate()` read as no change. The agents dashboard's Unsuccessful Scrapes by Agent panel (`grafana/prometheus-agents.json`, `type!="success"`) and any alert on that rate miss it. A one-off failure, such as a single timeout, never shows at all, while a target that keeps failing shows only from its second failure of each type. `agent_dashboard_scrapes_total` misses the first Scrape now the same way.

**The cast.** Latent. A later `PerLaunch` entry that gives `atZero` to a gauge or histogram compiles, then throws `ClassCastException` from `AgentMetrics`' `init` for every agent with metrics on, after `SHARED.acquire` has run. Any spec that starts such an agent would catch it, so the cost is an unchecked cast the type system doesn't need, not an escaped bug.

**Fix:**
**The two counters.** Move the four scrape-type constants out of `AgentHttpService` into `AgentMetrics` (internal), so the metric and its values live together, then list `PerLaunch(SCRAPE_REQUEST_COUNT, each([SUCCESS_LABEL, UNSUCCESSFUL, TIMED_OUT, FAILURE, INVALID_PATH]))` and `PerLaunch(DASHBOARD_SCRAPE_COUNT, LAUNCH_ONLY)`. Update the Monitoring page's list of counters that start at zero (`website/prometheus-proxy/docs/monitoring.md` around line 398) and extend the `AgentMetrics` test that checks the zeroed series.

**The cast.** Drop the cast: `fun startAtZero(launchId: String) = atZero.forEach { metric.initLabelValues(launchId, *it.toTypedArray()) }`. `StatefulMetric` declares `initLabelValues(String...)` in prometheus-metrics-core 1.10.0, and in 1.7.0, the oldest the agent supports, so this compiles on `StatefulMetric<*, *>` and is correct for any stateful metric, counter or not.

**Resolution:** Fixed in #778. `agent_scrape_request_count_total` now starts each of its types (`success`, `unsuccessful`, `timed_out`, `failure`, `invalid_path`) at zero, and `agent_dashboard_scrapes_total` starts its `launch_id`-only series at zero. The scrape types moved out of `AgentHttpService` into `AgentMetrics` as constants beside the metric. `PerLaunch.startAtZero` now calls `StatefulMetric.initLabelValues`, which prometheus-metrics-core 1.7.0 already has, with no cast to `Counter`. The Monitoring page's list of counters that start at zero now includes these counters.

---

### 31. ✅ `AgentOptions` validation messages name `http.clientCache.maxCacheAgeMins` and `maxCacheIdleMins`, keys that don't exist

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/agent/AgentOptions.kt:549-553`

**Problem:**
`logger.requirePositive("http.clientCache.maxCacheAgeMins", maxCacheAgeMins)` and `logger.requirePositive("http.clientCache.maxCacheIdleMins", maxCacheIdleMins)` use the property names as if they were config keys, but the values come from `http.clientCache.maxAgeMins` and `http.clientCache.maxIdleMins` (lines 549 and 552), which is what `config/config.conf` and the docs call `agent.http.clientCache.maxAgeMins` / `maxIdleMins`.

**Impact:** An operator who sets `agent.http.clientCache.maxAgeMins = 0` gets a startup failure saying `http.clientCache.maxCacheAgeMins must be > 0: 0`, a key they can't find in their config or the docs, and `SettingsSchema` would warn that the name it suggests is unknown if they used it.

**Fix:** Pass the real keys, as the neighboring checks do: `logger.requirePositive("http.clientCache.maxAgeMins", maxCacheAgeMins)` and `logger.requirePositive("http.clientCache.maxIdleMins", maxCacheIdleMins)`. In `AgentOptionsTest`'s "maxCacheAgeMins of 0 should be rejected" and "maxCacheIdleMins of 0 should be rejected", assert that `shouldBeRejected { ... }.cause?.message` contains the real key.

**Resolution:** Fixed in #778. `AgentOptions` now checks the client cache settings under their real config keys, `http.clientCache.maxAgeMins` and `http.clientCache.maxIdleMins`, as the `maxSize` and `cleanupIntervalMins` checks beside them do. A 0 now fails startup naming a key that `config/config.conf` and the docs have.

---

### 32. ✅ `fetchFromSource` fails every scrape with an NPE when a Java `MetricsSource` returns null for the text format

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed (checked with `javap`)

**Where:**
- `src/main/kotlin/io/prometheus/agent/AgentHttpService.kt:319`
- `src/main/kotlin/io/prometheus/agent/MetricsSource.kt:26-48`

**Problem:**
`MetricsSource.write` is a public `fun interface` method declared to return `String`, with `@return ... empty for the Prometheus text format`. A Java implementation can return `null` for that case, the natural Java way to say "no content type". Kotlin doesn't check the result of a call to a Kotlin-declared interface method, so the null passes through `callSource`, `runCatchingCancellable`, and `getOrThrow()`. Then `written.getOrThrow().ifBlank { TEXT_FORMAT }` (line 319) calls the stdlib's `isBlank()` on it, which throws `NullPointerException: Parameter specified as non-null is null: method kotlin.text.StringsKt__StringsKt.isBlank, parameter <this>` (in the Kotlin 2.5 stdlib). It is thrown outside `runCatchingCancellable`, so `fetchGuarded` turns it into a `failure` result.

**Impact:** An embedding Java app whose source returns null fails every scrape of that path with a 503 and a message about Kotlin's stdlib, with nothing pointing at the source's return value, though its metrics were written correctly. It's a contract violation, but this is the public API's Java face, and the failure is hard to diagnose.

**Fix:** Make `callSource` return `String?`, so the compiler treats a source's result as possibly null, and write `val contentType = written.getOrThrow().takeUnless { it.isNullOrBlank() } ?: TEXT_FORMAT`. Say in `write`'s KDoc that null, like empty, means the Prometheus text format. Add a case with a source returning null, in `MetricsSourceTest` or in a Java test source beside the website's Java examples, asserting a 200 in the text format.

**Resolution:** Fixed in #766. `callSource` now returns `String?` (`runInterruptible<String?>`), and `fetchFromSource` takes a null or blank content type as the text format. The KDoc of `MetricsSource.write` and the Embedding page both say that null from Java, like an empty string, means the Prometheus text format.

---

### 33. ✅ `processScrapeRequests` is both `suspend` and a `CoroutineScope` extension, and runs under the task name `scrapeResultsChannel.send`

**Severity:** low · **Kind:** idiom · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/Agent.kt:574-576, 608-629, 668-690`

**Problem:**
`internal suspend fun CoroutineScope.processScrapeRequests(...)` launches each scrape into whatever scope its receiver is, and returns before the scrapes finish. The coroutines guide warns against this shape: a function should either suspend or extend `CoroutineScope`, not both. It also bypasses `launchConnectionTask`'s failure policy. A failing scrape doesn't throw out of `block()`. Instead it cancels the task, whose body sees a `CancellationException` that `runCatchingNonFatal` rethrows, so the task's `onFailure` never logs it under the task's name or calls `noteFailure`. The failure goes on to fail the connection's `coroutineScope` and reaches the run loop's `handleConnectionFailure` as "Throwable caught". The task is also registered as `launchConnectionTask(connectionContext, "scrapeResultsChannel.send")`, a name that matches neither the function nor the channel it reads, and that name is what `logStreamFailure` prints.

**Impact:** The defect is latent: today's scrapes catch their own failures. But the shape lets a caller pass any scope, as the tests do with `with(agent)`, and a scrape failure would be logged outside the task's policy under a misleading name.

**Fix:** Write it as `internal suspend fun processScrapeRequests(connectionContext: AgentConnectionContext) = coroutineScope { ... }` with the same body, and name the task `processScrapeRequests`. A scrape's failure then throws out of `block()`, so `launchConnectionTask` logs it under the task's name and notes it, and still ends the connection, as now. A JVM `Error` is still rethrown. No method is added to `Agent`. The two tests that call it through `with(agent)` call `agent.processScrapeRequests(context)` instead. One test passes a `supervisorScope` receiver to keep the loop running past a failed scrape: "processScrapeRequests should release a failed scrape's permit and its place in the backlog" (AgentTest.kt:1114-1134). It must instead check that the failure is thrown out of `processScrapeRequests` and that the failed scrape gave back its permit and its place in the backlog.

**Resolution:** Fixed in #769. processScrapeRequests is now a plain suspend function that runs its scrapes in its own coroutineScope, not a suspend CoroutineScope extension. A scrape's failure is thrown to launchConnectionTask and handled under the task's name, which now says processScrapeRequests.

---

### 34. ✅ The `UNAUTHENTICATED`, `RequestFailureException`, and status branches of `handleConnectionFailure` can't be reached

**Severity:** low · **Kind:** idiom · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/Agent.kt:487-504, 668-682, 692-718`
- `src/main/kotlin/io/prometheus/agent/AgentGrpcService.kt:463-493, 746-767`

**Problem:**
Every call in the run loop that can fail with a gRPC status or a proxy refusal already catches that failure. `connectAgent` returns false. `registerAgent` and `registerPaths` go through `runCatchingNonFatal` to `registrationFailed`. Each connection task's failure goes through `runCatchingNonFatal` in `launchConnectionTask` to `logStreamFailure`, and `sendHeartBeat` maps failures to `TRANSIENT_FAILURE`. Only a JVM `Error` or an unexpected exception gets out of `runBlocking`. The branch added in #517 says "The proxy refused a call after the connect it took, as when its token changed meanwhile: the agent's token, at ERROR", and it tests `refused && Status.fromThrowable(e).code == Status.Code.UNAUTHENTICATED`. The same holds for the `is RequestFailureException`, `is StatusRuntimeException`, and `is StatusException` branches below it: none of them runs. A refusal in the middle of a connection actually ends up as `logStreamFailure`'s ERROR with a stack trace, or as the heartbeat's WARN.

**Impact:** The dead code describes handling the agent doesn't have. A maintainer reading it would believe a token refused mid-connection is logged with the setting named, when that happens only at the next connect.

**Fix:** Remove the `UNAUTHENTICATED` preamble and the `RequestFailureException`, `StatusRuntimeException`, and `StatusException` branches, keeping the `Error` rethrow and the catch-all. Drop the `AgentTest` cases that call `handleConnectionFailure` directly with those exceptions (AgentTest.kt:923-937 and 941-961, and the status and `RequestFailureException` calls in 965-985), keeping the catch-all's escaping check. The token refused after a connect, the case the comment names, is already logged with the setting by `logConnectFailure` through `registrationFailed`. If the token message is wanted for a refusal mid-connection, give it to `launchConnectionTask`'s `onFailure` (`logStreamFailure`) and to `sendHeartBeat`, where such a refusal lands.

**Resolution:** Fixed in #769. handleConnectionFailure now handles only what can reach it: a JVM Error, which it rethrows, and an unexpected failure, which it logs with its message escaped. Its StatusException, StatusRuntimeException, RequestFailureException and UNAUTHENTICATED branches could not be reached and are gone. AgentGrpcService.tokenRefusal(proxyHost, said) is now private.

---

### 35. ✅ The chunking loop copies each chunk twice, through a `ByteArrayInputStream` and an assignment inside `also`

**Severity:** low · **Kind:** idiom · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/agent/AgentGrpcService.kt:875-901`

**Problem:**
`forwardScrapeResult` splits an in-memory `ByteArray` into chunks with a Java stream idiom: `val bais = ByteArrayInputStream(zipped)`, `val buffer = ByteArray(chunkContentSize)`, a `var readByteCount: Int`, and `while (bais.read(buffer).also { readByteCount = it } > 0)`. Each chunk is copied into `buffer` and then again by `copyFrom(buffer, 0, readByteCount)`. The assignment inside `also` in the loop condition is the Java `while ((n = in.read(buf)) > 0)` pattern, translated.

**Impact:** The loop is harder to read than it needs to be, holds a mutable `var` outside the loop, and allocates and copies through a scratch buffer of up to `chunkContentSizeKbs` for every chunked result.

**Fix:** Iterate over offsets into the array: `for (offset in zipped.indices step chunkContentSize) { val length = minOf(chunkContentSize, zipped.size - offset); totalChunkCount++; totalByteCount += length; checksum.update(zipped, offset, length); chunkedScrapeResponse { chunk = chunkData { ...; chunkByteCount = length; chunkBytes = copyFrom(zipped, offset, length) } }.also { chunkedChannel.send(...) } }`. Then drop `bais`, `buffer`, `readByteCount`, the `java.io.ByteArrayInputStream` import, and the comment about `bais` never blocking.

**Resolution:** Fixed in #781. forwardScrapeResult now steps through offsets into the zipped array (for offset in zipped.indices step chunkContentSize) and copies each chunk once with copyFrom(zipped, offset, length). Removed: the ByteArrayInputStream, the scratch buffer, the readByteCount var, its import, and the comment about the stream never blocking. chunkContentSizeBytes is validated positive, so step can't throw.

---

### 36. ✅ File-wide `@file:Suppress("TooGenericExceptionCaught")` in `AgentGrpcService.kt` and `AgentContext.kt` covers one catch-and-rethrow each

**Severity:** low · **Kind:** idiom · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/agent/AgentGrpcService.kt:1, 806-821`
- `src/main/kotlin/io/prometheus/proxy/AgentContext.kt:1, 211-218`

**Problem:**
`AgentGrpcService.kt` opens with `@file:Suppress("TooGenericExceptionCaught")`, but the file has only one generic catch. It is in `readRequestsFromProxy`: `try { connectionContext.sendScrapeRequestAction { ... } } catch (e: Exception) { agent.decrementBacklog(1); throw e }`, which undoes the backlog increment and rethrows. The file's other catches are specific (`StatusException` at :781, `ClosedSendChannelException` at :839). The proxy's `AgentContext.kt` has the same setup: a file-level suppression whose only generic catch is `writeScrapeRequest`'s `catch (e: Exception) { if (scrapeRequestQueue.remove(scrapeRequest)) queuedCount -= 1; throw e }`. Elsewhere the project puts the suppression on the one function that needs it (`Agent.kt:480`, `ProxyServiceImpl.kt:650`, `EmbeddedAgentInfo.kt:119`, `EmbeddedAgentConfig.kt:139`).

**Impact:** detekt can't flag a new broad catch anywhere in these two files. Both run coroutine streams, the agent's response streams and connect path and the proxy's per-agent queue, where a `catch (e: Exception)` that doesn't rethrow would swallow `CancellationException` and leave a stream running after its scope was cancelled. Both existing catches are correct, so this is latent.

**Fix:** Move the suppression onto the one function in each file: `@Suppress("TooGenericExceptionCaught")` on `AgentGrpcService.readRequestsFromProxy` and on `AgentContext.writeScrapeRequest`. Then delete both `@file:Suppress` lines. Rewriting each catch as `try { ...; queued = true } finally { if (!queued) undo() }` would also remove the need for the suppression. It also releases the slot on an `Error`, which is harmless.

**Resolution:** Fixed in #781. Both file-wide @file:Suppress("TooGenericExceptionCaught") lines are gone. The suppression now sits only on AgentGrpcService.readRequestsFromProxy and the proxy's AgentContext.writeScrapeRequest, the one catch-and-rethrow in each file, so detekt checks every other catch in both files again. The catches themselves are unchanged; the try/finally rewrite was not taken.

---

### 37. ✅ `Agent.startTimer()` reads the lazy `metrics` without the `collectsMetrics` guard and declares `Timer?` it never returns

**Severity:** low · **Kind:** idiom · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/Agent.kt:315-316, 736`
- `src/main/kotlin/io/prometheus/agent/AgentHttpService.kt:254-257`

**Problem:**
`internal fun startTimer(): Timer? = metrics.scrapeRequestLatency.labelValues(launchId, agentName).startTimer()` reads `internal val metrics by metricsHolder`, which builds `AgentMetrics` on its first read and registers the agent's shared collectors in the default registry. Every other place `Agent` reads the property is guarded: `metrics { }` runs only `if (collectsMetrics)`, `startUp()` checks `collectsMetrics`, and `closeMetrics()` checks `metricsHolder.isInitialized()`. `startTimer()` is not guarded, and its nullable return type is never used. It works only because its one caller checks first: `if (agent.collectsMetrics && !request.dashboardScrape) agent.startTimer() else null` (`AgentHttpService.latencyTimer`).

**Impact:** The defect is latent. A new caller of `startTimer()` that skips the check would build `AgentMetrics` and record `agent_scrape_request_latency_seconds` with the agent's metrics turned off. For an embedded agent, the collectors would land in the host's default registry. The `Timer?` signature suggests the function already handles the off case.

**Fix:** Move the guard into the function: `internal fun startTimer(): Timer? = if (collectsMetrics) metrics.scrapeRequestLatency.labelValues(launchId, agentName).startTimer() else null`. `latencyTimer` then keeps only its dashboard check: `if (request.dashboardScrape) null else agent.startTimer()`. This adds no method to `Agent`. Keep the `metrics` property `internal`, because `AgentTest` reads it.

**Resolution:** Fixed in #778. `Agent.startTimer()` now returns null unless `collectsMetrics` is true, so no caller can build `AgentMetrics` for an agent with its metrics off. `AgentHttpService.latencyTimer` keeps only its dashboard-scrape check. No function was added to `Agent`, and `metrics` stays internal.

---

### 38. ✅ A message-less exception shows as `null` in `ShownFailure.of` and in a debug scrape's failure reason

**Severity:** low · **Kind:** idiom · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/agent/ShownFailure.kt:33`
- `src/main/kotlin/io/prometheus/agent/AgentHttpService.kt:673-679`

**Problem:**
`ShownFailure.of(e)` builds `"${e.simpleClassName}: ${e.message?.let(::firstLine)}"`, and string templates render a null as the text `null`, so an exception with no message reads `ClosedChannelException: null`. Its callers are the agent's connection, token-refusal, path-registration, discovery, and relay failures (`Agent.kt:529, 697`, `AgentGrpcService.kt:533, 571`, `AgentPathManager.kt:919`, `PathDiscoveryService.kt:124`, `AgentRelay.kt:112, 118, 222`). `AgentHttpService.scrapeFailureReason` does the same with debug on: `"${e.simpleClassName} - $safeMessage"`, where `safeMessage` is null for a message-less exception.

**Impact:** The agent dashboard's connection and discovery failures, the Activity feed's connect entries, and the relay's log lines read `ClosedChannelException: null` or `EOFException: null` for the JDK and Ktor exceptions that carry no message. With the proxy's `admin.debugEnabled` on, a scrape's failure reason, shown in the debug results and the agent's scrape history, reads `EOFException - null`. Both look as if a value was null, when there is simply no detail.

**Fix:** Leave the separator out when there's no message. In `ShownFailure.of`, write `val detail = e.message?.let(::firstLine).orEmpty()`, then `shownMessage(if (detail.isEmpty()) e.simpleClassName else "${e.simpleClassName}: $detail", SHOWN_EXCEPTION_CHARS)`. In `scrapeFailureReason`, write `safeMessage?.let { "${e.simpleClassName} - $it" } ?: e.simpleClassName` for the debug branch.

**Resolution:** Fixed in #778. An exception whose message is null or blank now shows as its class alone. This covers `ShownFailure.of` (the dashboard, the Activity view, and the relay's log lines), `scrapeFailureReason` with debug on or off, and the IOException that `sourceFailure` builds when an in-process source throws an Error, which becomes the scrape's failure reason. Before, they showed `X: null`, `X - null`, or `X: `.

---

## 🔌 Embedding, Ktor Plugin & Spring Boot Starter

### 39. ✅ `RegistryMetricsSource` ignores the scrape's `escaping=` parameter, so a registry served with `source()` renames UTF-8 metric names that a direct scrape keeps

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed (reproduced against Prometheus client 1.10.0)

**Where:**
- `src/main/kotlin/io/prometheus/agent/RegistryMetricsSource.kt:23-36, 86-94`
- `src/main/kotlin/io/prometheus/agent/AgentHttpService.kt:338, 726-729`

**Problem:**
The private helper every in-process source writes through picks a writer from the Accept header but calls the two-argument `write`:

```kotlin
val writer = findWriter(accept)
writer.write(out, snapshots)
return writer.contentType
```

In Prometheus client 1.7.0 through 1.10.0, `ExpositionFormatWriter.write(out, snapshots)` is `write(out, snapshots, EscapingScheme.DEFAULT)`, which is `UNDERSCORE_ESCAPING`. The scrape's Accept header does carry the scheme the scraper wants: `AgentHttpService.callSource` passes `textOnlyAccept(req.accept)` (line 338), which keeps every parameter but protobuf's offer, and Prometheus 3 offers `escaping=allow-utf-8` on its text formats by default. The client's own `PrometheusScrapeHandler`, which serves the same registry over HTTP, reads it: `EscapingScheme.fromAcceptHeader(acceptHeader, defaultEscapingScheme(writer, acceptHeader))` and then `writer.write(out, snapshots, escapingScheme)`.

**Impact:** An app whose `PrometheusRegistry` has a metric or label with a dot or other non-legacy character (the client accepts `http.server.duration`, and OpenTelemetry-style names use them) is served through `source(path, registry)`, the Ktor plugin, or the Spring Boot starter as `http_server_duration`, while a Prometheus 3 scrape of the same registry over HTTP, or the agent scraping it as a URL target, gets `http.server.duration`. Moving an app from a URL target to the in-process source therefore renames its series, breaking its dashboards, alerts, and recording rules with no error. Names in the legacy character set, which Micrometer always produces, are unaffected. `AgentMetricsSource` goes through the same helper, but the agent's families are snake_case.

**Fix:** Pick the scheme from the Accept header. The oldest supported client (1.7.0, `RuntimeLibraries.MIN_PROMETHEUS_CLIENT`) already has the APIs this needs:

```kotlin
val writer = findWriter(accept)
writer.write(out, snapshots, EscapingScheme.fromAcceptHeader(accept))
return writer.contentType
```

`io.prometheus.metrics.config.EscapingScheme` is in `prometheus-metrics-config`, which the client already brings. Add a `RegistryMetricsSourceTest` case with a counter named `my.requests`. With an Accept that carries `escaping=allow-utf-8`, the source should serve `# TYPE "my.requests" counter` and `{"my.requests_total"} 1.0`, as the client's own handler does. Without it, the source should serve `my_requests_total`. Neither `RegistryMetricsSourceTest` nor `MetricsSourceTest` covers escaping today.

**Resolution:** Fixed in #766. The shared `ExpositionFormats.write` helper in RegistryMetricsSource.kt now calls `writer.write(out, snapshots, EscapingScheme.fromAcceptHeader(accept))`. Both APIs exist in client 1.7.0. A name outside the legacy character set is kept as it is when the scrape allows UTF-8 names, and written with underscores otherwise. A changelog Behavior Changes item warns that such series take their UTF-8 names after the upgrade. It says to update queries, rules, alerts, and dashboards, or to set the scrape job's `metric_name_escaping_scheme` to `underscores` to keep the old names.

---

### 40. ✅ The starter's health indicator shows an agent that ended `FAILED` as `proxy: reconnecting` for as long as the app runs

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `spring-boot-starter/src/main/java/io/prometheus/agent/spring/PrometheusProxyAgentHealthIndicator.java:32-41`
- `spring-boot-starter/src/main/java/io/prometheus/agent/spring/PrometheusProxyAgent.java:127-130`
- `src/main/kotlin/io/prometheus/agent/EmbeddedAgentInfo.kt:82`

**Problem:**
The indicator has two outcomes for a held handle:

```java
if (info.isConnected()) { return Health.up()... }
return Health.unknown().withDetail("agent", info.getAgentName()).withDetail("proxy", "reconnecting").build();
```

`isConnected` is `agent.isConnectedToProxy`, `isRunning && ...`, so it is false both while the agent reconnects and after the service has terminated. An agent's `run()` ends for good when `Agent.handleConnectionFailure` rethrows a JVM `Error` (an `OutOfMemoryError`, a `LinkageError` from a library at the wrong version, which the November 23 review's #8 hit), leaving the Guava service `FAILED`. The starter still holds the handle, its `isRunning()` is `agent != null`, and `EmbeddedAgentInfo` exposes no state that tells the two apart. The November 23 review noted the symptom in #8's problem ("The starter's health shows UNKNOWN 'reconnecting' from then on"); #8's fix removed that trigger, not the misreport.

**Impact:** An app whose agent died keeps reporting `UNKNOWN` with `reconnecting` on `/actuator/health`, which an operator reads as a transient outage, while no scrape will ever be served until the app restarts. Nothing in the health output says the agent stopped or why.

**Fix:** Expose whether the agent is still running on the handle, not on `Agent`, which is at detekt's 40-function cap. For example, add an `isRunning` (or a `state`) to `EmbeddedAgentInfo`, read from the Guava service's `agent.isRunning` / `agent.state()`, and optionally the failure from `agent.failureCause()`. In `PrometheusProxyAgentHealthIndicator.health(EmbeddedAgentInfo)`, report `proxy: reconnecting` only while the agent is running. Once it isn't, report `Health.unknown().withDetail("agent", name).withDetail("proxy", "stopped")`, plus the failure's class when there is one. This keeps the indicator's documented "never DOWN" rule; switch to DOWN only if the maintainers decide a dead agent should fail the app's health. Add a starter test that stops or fails the agent behind a held handle and expects the indicator not to say `reconnecting`, and document the new handle member in its KDoc.

**Resolution:** Fixed in #774. `EmbeddedAgentInfo` gains `isRunning` (the Guava service's `isRunning`) and `failure` (its `failureCause()` once FAILED, else null). `PrometheusProxyAgentHealthIndicator` reports `proxy: reconnecting` only while the agent runs. Otherwise it reports UNKNOWN with `proxy: stopped` and the failure's class as `failure`, so it is still never DOWN. The Ktor Plugin page's health route example, and the skill's copy of it, now show such an agent as `stopped`, or `stopped: <failure class>`, instead of `connecting`.

---

### 41. ✅ `FileSettings.boolean` rejects HOCON's `yes`/`on`/`no`/`off`, so `enabled = yes` in `application.conf` fails the app at `install()`

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `ktor-plugin/src/main/kotlin/io/prometheus/agent/ktor/FileSettings.kt:16-19`

**Problem:**
The plugin reads each file value as text and parses booleans strictly:

```kotlin
fun boolean(key: String): Boolean? =
  string(key)?.let { it.toBooleanStrictOrNull() ?: invalid("$SECTION.$key must be true or false: $it") }
```

In HOCON, only `true` and `false` are boolean tokens; an unquoted `yes`, `on`, `no`, or `off` is a string. Typesafe Config's `getBoolean` (its `DefaultTransformer`) accepts those lowercase strings as booleans. The agent reads its own HOCON settings that way, including the ones this same section passes on through `settings`. So `settings { admin.enabled = yes }` works while `consolidated = yes` in the same section is refused. Spring's relaxed binding, whose property names the plugin uses, accepts the same words and ignores case.

**Impact:** `prometheus-proxy.agent { enabled = yes }` is valid HOCON that the agent itself would read. So is `enabled = ${?AGENT_ENABLED}` with `AGENT_ENABLED=on` from a deployment's environment. The plugin reads `enabled` and `required` when it installs, so the `ConfigLoadException` fails the app's start, not just the agent's. The other booleans (`consolidated`, `tls`) fail the agent's start instead, and fail the app only for a required agent. The message is clear, so the cost is a failed deploy for a value the rest of the stack accepts.

**Fix:** Accept HOCON's set, as Typesafe Config does: map `true`/`yes`/`on` to true and `false`/`no`/`off` to false. Ignore case, as `EnvVars.parseBooleanStrict` and Spring do. Keep the error for anything else, and name the accepted values in it. A small `when (it.lowercase())` in `boolean` is enough. Add `PrometheusProxyAgentConfigTest` cases for `enabled = yes` and `consolidated = off`.

**Resolution:** Fixed in #774. `FileSettings.boolean` maps true/yes/on to true and false/no/off to false, ignoring case, as Typesafe Config's getBoolean and Spring's relaxed binding do. Any other value still throws, and the message names the accepted words.

---

### 42. ✅ No `@DslMarker` on the Ktor plugin's config, so `path =`, `registry =`, or `labels =` inside `agent { }` compiles and silently sets the outer plugin's property after it was read

**Severity:** low · **Kind:** idiom · **Confidence:** confirmed (compiled with kotlinc)

**Where:**
- `ktor-plugin/src/main/kotlin/io/prometheus/agent/ktor/PrometheusProxyAgentConfig.kt:32-34, 79-81, 91-112`

**Problem:**
`install(PrometheusProxyAgent) { ... }` runs with `PrometheusProxyAgentConfig` as its receiver, and `fun agent(block: EmbeddedAgentConfig.Builder.() -> Unit)` nests a second receiver. Neither type carries a `@DslMarker` (none exists anywhere in the repository), so inside `agent { }` every member the builder lacks resolves implicitly to the outer config: `path = "app_metrics"`, `registry = myRegistry`, `labels = mapOf(...)`, `enabled = false`, `required = true`, even `agent { }`. The blocks run later, in `applyTo`, after `applyFile` has already read `registry`, `path`, and `labels`:

```kotlin
var failure = attempt { applyFile(builder) }
agentBlocks.forEach { block ->
  val thrown = attempt { builder.block() }
```

A kotlinc check of the same shape printed `path=null` before the block ran and `path=my_metrics` after, with no warning.

**Impact:** `install(PrometheusProxyAgent) { agent { proxy = "proxy:50051"; registry = appRegistry; path = "app_metrics" } }` reads naturally, compiles, and starts an agent that serves no registry, with no error, since the assignments land on the plugin config after `applyFile` read it. `enabled` and `required` were read at install, so setting them there does nothing or works only in part. A nested `agent { }` appends to `agentBlocks` while `forEach` iterates it, and the `ConcurrentModificationException` comes from the iterator, outside `attempt`, so it escapes `applyTo`.

**Fix:** Add a plugin-local marker and put it on both receivers:

```kotlin
@DslMarker
@Target(AnnotationTarget.CLASS, AnnotationTarget.TYPE)
annotation class PrometheusProxyAgentDsl

@PrometheusProxyAgentDsl
class PrometheusProxyAgentConfig internal constructor(...)

fun agent(block: @PrometheusProxyAgentDsl EmbeddedAgentConfig.Builder.() -> Unit)
```

The type-use annotation marks the lambda's receiver without touching `EmbeddedAgentConfig.Builder` in the main module, and the compiler then rejects `path = ...` inside `agent { }` ("cannot be called in this context with an implicit receiver"), as a kotlinc check of this shape did. Don't reuse Ktor's `@KtorDsl`: `Application` carries it, so it would hide the app's members inside the install block. Code that reads an outer property inside `agent { }` on purpose then needs `this@install.required`, which is the point; mention it in the changelog.

**Resolution:** Fixed in #774. Added a plugin-local `@DslMarker` annotation, `PrometheusProxyAgentDsl`. It goes on `PrometheusProxyAgentConfig` and, as a type annotation, on the `agent { }` lambda's receiver. Inside `agent { }`, `path =`, `registry =`, or a nested `agent { }` now fail to compile, while `this@install.required` and Ktor's `Application` members still compile. The demos, tests, and website examples compiled unchanged.

---

### 43. ✅ `EnvironmentSetting.rejection` uses `runCatching`, so a JVM `Error` while checking `PROMETHEUS_PROXY_CERT` is reported as an invalid variable

**Severity:** low · **Kind:** idiom · **Confidence:** plausible

**Where:**
- `src/main/kotlin/io/prometheus/agent/EnvironmentSetting.kt:26-39, 57-71`

**Problem:**
```kotlin
fun rejection(value: String): Throwable? =
  runCatching {
    when (this) {
      PROXY -> { val _ = parseEndpointList(value, DEFAULT_PORT) }
      CERT -> { TlsMaterial.checkTrustCollection(TRUST_SETTING, value) }
      TOKEN, AUTHORITY -> {}
    }
  }.exceptionOrNull()
```

`runCatching` catches every `Throwable`. The two checks throw `IllegalArgumentException` for a value they refuse (`require` in `parseEndpointList` and `pemText`, and netty's `SslContextBuilder.trustManager(InputStream)`). Anything else is also returned as the variable's rejection: a `NoClassDefFoundError` or `NoSuchMethodError` from `GrpcSslContexts` on a mismatched Netty, for example. `check` then wraps it in a `ConfigLoadException` that names `PROMETHEUS_PROXY_CERT`. The agent's own check of the same material is different. AgentGrpcService builds the TLS context during `Agent` construction, inside `BaseOptions.failOnInvalidConfig`, which treats only `ConfigException` and `IllegalArgumentException` as invalid settings and lets an `Error` through. So the same Error is reported two ways, depending on whether the certificate came from `fromEnvironment` or from `trustCertificatePem`. No such Error has been reproduced.

**Impact:** If such an Error ever happens, a broken runtime is reported as an invalid `PROMETHEUS_PROXY_CERT`, which sends the operator to a variable that is fine, although the Error's message and cause are kept. And because `startIfConfigured` catches `Exception`, the wrapped Error leaves the app running with its agent off. The same Error from a certificate set in code would propagate instead.

**Fix:** Catch only what the checks throw for a bad value, matching `failOnInvalidConfig`:

```kotlin
fun rejection(value: String): Throwable? =
  try {
    when (this) { ... }
    null
  } catch (e: IllegalArgumentException) {
    e
  }
```

Add an `EnvironmentSettingTest` case showing that an `Error` from a check propagates rather than being returned, for example through a seam around the trust check.

**Resolution:** Fixed in #774. `EnvironmentSetting.rejection` now catches only `IllegalArgumentException`, matching `BaseOptions.failOnInvalidConfig`, and returns `IllegalArgumentException?`. A JVM Error from a check now propagates instead of being reported as an invalid variable.

---

## ⚙️ Common & Configuration

### 44. ✅ A config URL's user info is never sent, so the documented `http://user:pass@host/agent.conf` fails with a 401

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed (reproduced with Typesafe Config 1.4.10)

**Where:**
- `src/main/kotlin/io/prometheus/common/BaseOptions.kt:931-953`
- `src/main/kotlin/io/prometheus/common/ConfigLoadException.kt:34-37`

**Problem:**
`readConfig` loads a URL with `ConfigFactory.parseURL(URI(configName).toURL(), ...)`. Typesafe's `ParseableURL` opens it with a plain `input.openConnection()` and `connect()`, and `HttpURLConnection` never turns a URL's user info into an `Authorization` header. Reproduced with Typesafe 1.4.10 against a local server that requires Basic auth. The request arrived with no `Authorization` header, and the load failed with `ConfigException.BugOrBroken: Cannot load config from URL: http://user:pass@127.0.0.1:.../agent.conf`, caused by `IOException: Server returned HTTP response code: 401`. Yet the code and the docs present this as the way to give a config URL credentials. `ConfigLoadException`'s KDoc says "A config URL can carry credentials (`http://user:pass@host/agent.conf`)", the security page gives `--config http://user:pass@host/agent.conf` as its example, and the user info is redacted from every message and cause chain (November #8, November 26 #37). Only a token in the query string reaches the server.

**Impact:** An operator who protects the config with Basic auth, as the docs' example suggests, gets an agent or proxy that never starts. A standalone process logs only "Cannot load config from URL" (see the finding on the missing reason) and exits 1. An embedded host gets a `ConfigLoadException`.

**Fix:** Open the config URL in the project's code instead of relying on Typesafe's bare `openConnection()`. One way is a `URLStreamHandler` of the project's own. Its `openConnection` opens the URL without its user info, through the JDK's handler (`URI(scheme, null, host, port, path, query, null).toURL().openConnection()`). When the URL has user info, it sets `Authorization: Basic <base64 of the percent-decoded user info>`. Pass `parseURL` a URL built with that handler: `URL(null, configName, handler)`, which isn't deprecated at the Java 17 target. The handler only covers the document that `--config` names. Typesafe resolves a relative `include` with `URI.resolve(...).toURL()` (`Parseable.relativeTo`) and an `include url(...)` with `new URL(String)` (`SimpleIncluder`). Both use the JDK's default handler, so an include from an authenticated config is still fetched without credentials. Either give the parse options an includer (`ConfigParseOptions.setIncluder`, implementing `ConfigIncluderURL`) that opens includes through the handler, or document that includes aren't authenticated. If Basic auth isn't meant to be supported, refuse user info in a config URL at startup with a message that says how to pass credentials (a query token), and change the example in `ConfigLoadException`'s KDoc and on the security page. Test against a local server that requires Basic auth.

**Resolution:** Fixed in #775. A config URL is opened through `ConfigUrlHandler`, which sends its user info, percent-decoded, as HTTP Basic auth. The JDK keeps a user-set `Authorization` header only on a redirect to the same host and port, and doesn't follow a redirect to another scheme, which now fails the load and names where it redirects. The URL is parsed with the `URL` class, so a Compose host with an underscore loads. A user name holding `:` (`%3A`), which Basic auth can't send, is refused. Every message about a config URL masks it up to its last `@` (`ConfigUrlHandler.shownUrl`), whatever characters its password holds. A plain `http://` URL with user info gets a startup warning that its credentials go in the clear. The fat JARs' Logback configs pin the JDK's `HttpURLConnection` logger at INFO, since it logs the `Authorization` header at FINE. The CHANGELOG lists sending the user info under Behavior Changes.

---

### 45. ✅ A config URL is fetched with no connect or read timeout, so a server that stalls hangs startup forever

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed (reproduced with Typesafe Config 1.4.10)

**Where:**
- `src/main/kotlin/io/prometheus/common/BaseOptions.kt:940-945`

**Problem:**
Typesafe's `ParseableURL.reader` sets no timeouts (`URLConnection connection = input.openConnection(); ... connection.connect(); ... connection.getInputStream()`). The JDK's defaults are 0, meaning no limit, unless `sun.net.client.defaultConnectTimeout` or `defaultReadTimeout` is set. `readConfig` makes this call on the thread that builds the options. For a standalone process, that's its main thread. For an embedded agent it's the host's own thread: `startEmbedded` builds `AgentOptions(configFilename, ...)` through `newAgent` before `startWithin(EMBEDDED_START_TIMEOUT)` starts its clock, so the 30-second start timeout doesn't cover the fetch. Two triggers: a config server that accepts the connection and never answers, such as a wedged pod behind a Service or a proxy that holds the connection, or one that sends its body slowly without end. Nothing bounds the body's size either.

**Impact:** A standalone agent or proxy hangs at startup with no log line after the banner and no admin port for a probe to reach. An embedded host's `startAsyncAgent(configFilename = "https://...")` blocks indefinitely, and with it the host's startup.

**Fix:** Bound the fetch. Open the document that `--config` names through a connection of the project's own, such as the `URLStreamHandler` from the Basic-auth finding, and call `setConnectTimeout` and `setReadTimeout` on it, for example 10 and 30 seconds or a setting. A stalled fetch then fails as `BugOrBroken`, caused by a `SocketTimeoutException`, which `readConfig` already turns into a `ConfigLoadException` or exit 1. Typesafe opens includes with the JDK's default handler, so the standalone launchers (`ProxyLauncher`, `AgentLauncher`) can also set `sun.net.client.defaultConnectTimeout` and `sun.net.client.defaultReadTimeout` before any config loads. That covers includes too, and leaves an embedded host's JVM alone. Consider capping the body's size while the connection is open. Test with a local server that accepts the connection and sleeps.

**Resolution:** Fixed in #775. The whole fetch runs on a daemon `config-url-fetch` thread: connect (10 seconds), the response headers and each read (30 seconds), and the body, read into memory up to 16 MiB. The caller waits for it with `Future.get` for at most a minute, and then disconnects the fetch on another thread, leaves it behind, and fails with a `SocketTimeoutException`. A server that keeps dripping bytes can't hold startup past the minute. An interrupted caller disconnects the fetch, keeps its interrupt flag, and fails with an `InterruptedIOException`. The configuration page says that startup stops waiting at the minute, and that the fetch left behind ends when the server stops sending or a read times out.

---

### 46. ✅ A blank `PROXY_HOSTNAME` is unset to `EmbeddedAgentConfig.namesProxy` but an empty endpoint list to `AgentOptions.proxyHostnameSpec`, so the agent fails to start

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/common/EnvVars.kt:267-282`
- `src/main/kotlin/io/prometheus/common/BaseOptions.kt:426-434, 454-458, 680-681`
- `src/main/kotlin/io/prometheus/agent/AgentOptions.kt:471, 701-710`
- `src/main/kotlin/io/prometheus/agent/EmbeddedAgentConfig.kt:169-178`

**Problem:**
`EnvVars` treats a variable set to the empty string as a value, not as unset: `fun getEnv(defaultVal: String) = getenv(name) ?: defaultVal` (`EnvVars.kt:267`) returns `""`, and the typed overloads (`:269-282`) pass `""` to the strict parsers, which throw. `resolveStringOption` (`BaseOptions.kt:454-458`) and `DASHBOARD_PASSWORD.getEnv(dashboard.password)` (`:681`) therefore take an empty variable over the config's value. That reading is defensible, since Typesafe's `${?VAR}` treats an empty variable as set too, and the basics demo relies on it (`DASHBOARD_PASSWORD: ${DEMO_DASHBOARD_PASSWORD:-}`, commented "Empty, as make up leaves it, turns it off"). Newer code reads a blank variable as unset, though: `namesProxy` checks `!env(EnvVars.PROXY_HOSTNAME.name).isNullOrBlank()` (`EmbeddedAgentConfig.kt:170-171`), and `fromEnvironment` checks `env(name)?.trim()?.ifEmpty { null }`. The two rules meet on `PROXY_HOSTNAME`. `assignProxyHostname` passes `System.getenv(PROXY_HOSTNAME.name)` (`AgentOptions.kt:471`) to `proxyHostnameSpec`, whose `envValue ?: proxy.endpoints...` (`:701-709`) keeps `""` because it isn't null. `parseEndpointList("", ...)` then throws "No proxy endpoints found in ''". Trigger: a Ktor or Spring Boot app, or `startIfConfigured()`, whose settings name a proxy (the builder's `proxy`, or `proxy.endpoints` in the file), running with `PROXY_HOSTNAME=` in its environment, for example from Compose's `PROXY_HOSTNAME: ${PROXY_HOSTNAME}` with nothing exported. `namesProxy()` reports that the settings name a proxy and skips the blank variable. The start then fails on that variable with `ConfigLoadException: Invalid configuration: No proxy endpoints found in ''`. A standalone agent with `PROXY_HOSTNAME=` and `agent.proxy.endpoints` in its config fails the same way.

**Impact:** An embedded agent that `namesProxy()` just approved fails to start, with an error that names neither the variable nor the config. A required agent in the Ktor plugin or the starter fails the app's startup, and `startIfConfigured()` leaves the agent off with an ERROR. More broadly, the project has no single rule for a blank variable: an empty string variable replaces the config's value (an agent token, a dashboard password, the TLS file paths), an empty typed one fails startup, and the embedded API's checks ignore one. Neither the `EnvVars` KDoc nor the CLI Reference says which rule applies.

**Fix:** Make `proxyHostnameSpec` treat a blank value as unset, as `namesProxy` does: `envValue?.takeUnless { it.isBlank() } ?: proxy.endpoints...`. Add an `AgentOptionsTest` case with `envValue = ""` and a configured endpoint. Then choose one rule for blank variables and write it in `EnvVars`' KDoc and on the CLI Reference page. Either keep "an empty variable is a value" and say so, or read a blank variable as unset everywhere through one helper, for example `getenv(name)?.takeUnless { it.isBlank() }`, used by the `getEnv` overloads and `resolveBooleanOption`. The basics demo keeps working either way, because its `proxy.conf` sets no password.

**Resolution:** Fixed in #774. `AgentOptions.proxyHostnameSpec` reads a blank `PROXY_HOSTNAME` as unset, as `namesProxy` does. `EnvironmentSetting.check` applies the same rule, so with a blank PROXY_HOSTNAME, `PROMETHEUS_PROXY` is still checked as the variable's value. For the wider question, the rule kept is that an empty variable is a value. `EnvVars`' KDoc and the CLI Reference now state it, with `PROXY_HOSTNAME` and `DASHBOARD_USERNAME` as its exceptions. The `fromEnvironment()` and `startAsyncAgent(Config)` KDocs now qualify the variable's precedence the same way. A blank `DASHBOARD_USERNAME`, which neither review listed, now reads as unset too (`BaseOptions.dashboardUsernameOf`), so with a password set the proxy and the agent keep the configured username, `admin` by default, where they refused to start.

---

### 47. ✅ A config URL that fails for any reason but a 404 logs no reason: `readConfig` logs only Typesafe's top message

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed (reproduced with Typesafe Config 1.4.10)

**Where:**
- `src/main/kotlin/io/prometheus/common/BaseOptions.kt:945-951`

**Problem:**
Typesafe wraps every `IOException` from fetching a URL, except the `FileNotFoundException` a 404 or 410 gives, as `ConfigException.BugOrBroken("Cannot load config from URL: " + url, e)`. The URL branch logs `"Exception: ${e.simpleClassName} - ${sanitizeUrlsInText(e.message.orEmpty())}"`, which is the top message alone. A refused connection, an unknown host, a TLS failure, and a 401, 403, or 500 therefore all log the same line, `Exception: BugOrBroken - Cannot load config from URL: https://***@host/agent.conf`. Reproduced: `ConnectException: Connection refused`, `UnknownHostException`, and `IOException: Server returned HTTP response code: 401` each stayed in the cause, which is never logged. A standalone process then exits 1, so that line is all its operator sees. The file branch logs `redacted(e)`, whose cause chain is redacted message by message, so the comment's reason for leaving the throwable out ("its first line is the exception's raw message") no longer applies.

**Impact:** An operator can't tell a typo in the host from a credentials or server problem. "BugOrBroken" reads as a bug in the agent.

**Fix:** Log the redacted throwable, as the file branch does: `logger.error(redacted(e)) { "Unable to load configuration from ${sanitizeUrl(configName)}" }`. Or append each message in the cause chain, passed through `sanitizeUrlsInText` (`e.causeChain().mapNotNull { it.message }`).

**Resolution:** Fixed in #775. The URL branch of `readConfig` logs `Unable to load configuration from <url>: <root cause>`, such as a refused connection, an unknown host, a TLS failure, an HTTP 401, or a timeout, with the redacted exception attached, where it logged only `Cannot load config from URL`. The URL and every message in the cause chain are masked first (`ConfigUrlHandler.shownText`, then `sanitizeUrlsInText`), and a timeout is the chain's last cause, so the line names it.

---

### 48. ✅ `-D` values are parsed as Java properties text, so a backslash is dropped or turned into an escape

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed (reproduced with Typesafe Config 1.4.10)

**Where:**
- `src/main/kotlin/io/prometheus/common/BaseOptions.kt:353-360, 875-882, 1011`

**Problem:**
Each `-Dkey=value` becomes `ConfigFactory.parseString("$k=$qval", PROPS)` with `ConfigSyntax.PROPERTIES`. Typesafe parses that with `java.util.Properties.load`, which treats a backslash as an escape and drops leading whitespace. Reproduced with Typesafe 1.4.10: `C:\certs\ca.pem` becomes `C:certsca.pem`, `pa\ss` becomes `pass`, `a\tb` gets a tab, and `x\u00zz` throws `IllegalArgumentException: Malformed \uxxxx encoding.`, which reaches the operator as "Invalid configuration: Malformed \uxxxx encoding." The CLI Reference says "Use `-D` to set any scalar configuration value."

**Impact:** A Windows path to a TLS file or trust store, or a password or token containing a backslash, set with `-D`, silently becomes a different value. The operator sees a file-not-found error naming a path they never wrote, a dashboard login that refuses the right password, or an agent token that doesn't match the proxy's.

**Fix:** Build each override from the map, with no text parse: `config = ConfigFactory.parseMap(mapOf(k to qval), "-D$k").withFallback(config).resolve()`. The keys are still read as paths, and the values stay strings, which Typesafe converts to numbers and booleans on read, as it does now. Test a value that holds a backslash and a `\u`.

**Resolution:** Fixed in #779. Each -D override is now built with ConfigFactory.parseMap(mapOf(k to qval), "-D$k"). Its key is still read as a path, and its value stays a string, taken as written apart from the surrounding quotes, which are still stripped. Reproduced first: on the base code a value of ops\u00zz stopped startup with "Malformed \uxxxx encoding". The configuration page and the CLI Reference now say a value is taken as written. Because the key goes through Typesafe's path parser, a key that isn't a path (a leading, trailing, or doubled dot, or an unquoted $ or {) now stops startup with a BadPath error naming the key, where before it was ignored. The CHANGELOG's Behavior Changes now says so.

---

### 49. ✅ A config file whose name doesn't end in `.conf`, `.json`, or `.properties` can't be read: `parseFileAnySyntax` looks for other files

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed (reproduced with Typesafe Config 1.4.10)

**Where:**
- `src/main/kotlin/io/prometheus/common/BaseOptions.kt:128-135, 885-896, 955-968`

**Problem:**
The file branch calls `ConfigFactory.parseFileAnySyntax(File(configName), configParseOptions)`. For a name without one of those three extensions, it takes the name as a basename and tries `<name>.conf`, `<name>.json`, and `<name>.properties`, never the file itself. Reproduced with Typesafe 1.4.10: `cfg/agent.hocon`, which exists, fails with `ConfigException.IO: cfg/agent.hocon: cfg/agent.hocon.conf: java.io.FileNotFoundException ...`. A file with no extension, such as a Kubernetes Secret key mounted as `/config/agent`, fails the same way, and so does `agent.props`, although `isPropertiesSuffix` and `isJsonSuffix` accept `.props` and `.jsn`; `getConfigSyntax` applies them only to URLs. Since the cause is a `ConfigException.IO`, not a `FileNotFoundException`, the error takes the generic branch: an ERROR with a stack trace saying that `agent.hocon.conf` is missing.

**Impact:** A config at a path such as `/etc/agent/config` or a mounted secret can't be used. The error names files the operator never referred to, and suggests the file the operator did name is missing.

**Fix:** Read the named file when it exists: `if (File(configName).isFile) ConfigFactory.parseFile(File(configName), configParseOptions.setSyntax(getConfigSyntax(configName)))`. Keep `parseFileAnySyntax` for a name that isn't a file as given, so `--config agent` still finds `agent.conf`. Test with a `.hocon` file and a file with no extension.

**Resolution:** Fixed in #779. A new BaseOptions.parseConfigFile reads a name that is an existing file with ConfigFactory.parseFile, taking the syntax from getConfigSyntax: .json or .jsn is JSON, .properties or .props is properties, anything else is HOCON. A name that isn't a file still goes through parseFileAnySyntax, so `--config agent` still reads agent.conf. The configuration page describes both cases.

---

### 50. ✅ A boolean flag read from an `@file`, or given quoted, is ignored: `isFlagInArgs` scans the raw arguments, not what JCommander parsed

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/common/BaseOptions.kt:423-434, 501-509`

**Problem:**
JCommander 3.0 expands `@file` arguments by default (`expandAtSign = true`), trims each argument and strips its surrounding quotes, and sets the boolean field from what results. `resolveBooleanOption` decides whether the flag was given with `isFlagInArgs`, which compares the raw `args` with `arg.equals(name, ignoreCase = true)`. Take `prometheus-agent.jar @agent.args` with `--tf-disabled` or `--admin` in the file: JCommander sets the field to true, but `cliExplicitlySet` is false, so `resolveBoolean` returns the environment variable's or the config's value instead. A quoted `"--admin"` in an exec-form argument list behaves the same way. Int and String options aren't affected, because their sentinels (-1 and `""`) read the value JCommander set.

**Impact:** A boolean option is silently ignored: an agent behind nginx connects with the transport filter on, or the admin or metrics endpoints stay off, with nothing in the log to say why.

**Fix:** Ask JCommander whether the option was given. Keep the `JCommander` instance and check `jcom.parameters.any { it.isAssigned && cliNames.any { name -> name in it.parameter.names() } }`. Or, if `@file` isn't meant to be supported, call `setExpandAtSign(false)`, so an `@file` argument fails parsing rather than being half applied.

**Resolution:** Fixed in #779. After parsing, BaseOptions records the names of every parameter JCommander assigned (lowercased). resolveBooleanOption now checks against those names instead of scanning the raw args, so a flag from an @file or a quoted flag counts as given. The CLI Reference now says what an @file argument does.

---

### 51. ✅ `--log_level` never reaches `AgentHttpService`: the fat JARs' `logback.xml` pins that logger at INFO

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed (reproduced with Logback 1.6.8)

**Where:**
- `src/main/kotlin/io/prometheus/common/BaseOptions.kt:320-336, 838-852`
- `src/main/kotlin/io/prometheus/common/Utils.kt:143-153`
- `src/shadow/resources/logback.xml:33-34`
- `logback/docker-logback.xml:24`

**Problem:**
`assignLogLevel` (`BaseOptions.kt:838-852`) sets the level of `io.prometheus`, and also of the root logger for `info` or quieter. Its KDoc and the Production page say this sets "the level of the `io.prometheus` loggers, the proxy's and the agent's own". In Logback, a logger takes its parent's level only when it has none of its own. The fat JARs' `logback.xml` gives two loggers their own level: `<logger name="io.prometheus.agent.AgentHttpService" level="INFO"/>` and `<logger name="io.prometheus.agent.Agent" level="INFO"/>`. The second names a class that has since moved to `io.prometheus.Agent`, so it does nothing. Reproduced with Logback 1.6.8 and the shipped file. With `io.prometheus` and root at DEBUG, `AgentHttpService.isDebugEnabled` was false and `AgentPathManager`'s was true. With both at OFF, `AgentHttpService.isWarnEnabled` was still true and `AgentPathManager`'s was false. So `--log_level debug`, `AGENT_LOG_LEVEL=debug`, or `agent.logLevel = debug` never shows `AgentHttpService`'s per-scrape "Fetching ..." and "Setting scrape timeout" lines. And `--log_level error` or `off` still lets its WARNs through: the unknown-path and cross-origin-redirect lines and the throttled invalid-path warning. The pin dates from 1.4.4 and was never revisited after `--log_level` was scoped to `io.prometheus` (#722). `logback/docker-logback.xml:24`, the on-disk sample the Production page points to, repeats it.

**Impact:** In the fat JARs and the Docker images, debugging a scrape with the documented switch shows nothing from the class that does the scraping. Quieting the agent with `error` or `off` still leaves that class's warnings in the log.

**Fix:** Remove both `io.prometheus.agent.*` `<logger>` lines from `src/shadow/resources/logback.xml` and `logback/docker-logback.xml`. The root logger's INFO already gives these loggers INFO. Add a test that loads the shipped `logback.xml`, calls `setLogLevel`, and checks that every `io.prometheus` logger follows it.

**Resolution:** Fixed in #779. Removed the io.prometheus.agent.AgentHttpService and io.prometheus.agent.Agent <logger> pins from src/shadow/resources/logback.xml, and the AgentHttpService pin from logback/docker-logback.xml. Every io.prometheus logger now follows the level --log_level sets. The HttpURLConnection logger stays pinned at INFO in both files.

---

### 52. ✅ A PEM given as text is refused when anything comes before its first `-----BEGIN`: `TlsMaterial.pemText` requires it at the start

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/common/TlsMaterial.kt:109-131`

**Problem:**
`pemText` takes a value as PEM text only when `trimmed.startsWith(PEM_BEGIN)`. Anything else is base64-decoded, and the decoded text must itself start with `-----BEGIN `. OpenSSL's `pkcs12 -nokeys` and `-nocerts` output begins with `Bag Attributes` lines, and `openssl x509 -text` output begins with the certificate's text, before the PEM block. Netty's `PemReader`, which reads the same material from a file, finds the blocks wherever they are, as does `earliestExpiry`'s `CERTIFICATE_BLOCK`. So content that works as `certChainFilePath` fails as `CERT_CHAIN_PEM` or `tls.certChainPem` with "certChainPem is neither PEM text nor the base64 of PEM text".

**Impact:** Moving a working certificate or key from a file to an environment variable fails startup, with a message saying that PEM text isn't PEM.

**Fix:** Find the block instead of requiring it first: `val begin = trimmed.indexOf(PEM_BEGIN)`, and take the value as PEM text from `begin` on when `begin >= 0`, then unescape `\n` as now. Check the decoded base64 the same way.

**Resolution:** Fixed in #779. TlsMaterial.pemText now accepts a value that contains '-----BEGIN ' anywhere, and also checks the decoded base64 the same way. In both cases it keeps the text from the first BEGIN line on, so a prefix such as OpenSSL's Bag Attributes is dropped. The \n unescaping still applies. The TLS page says this.

---

### 53. ✅ The config fallback, `ConfigFactory.load()`, finds the agent's `reference.conf` only through the calling thread's context class loader

**Severity:** low · **Kind:** correctness · **Confidence:** plausible

**Where:**
- `src/main/kotlin/io/prometheus/common/BaseOptions.kt:859-873`
- `src/main/kotlin/io/prometheus/common/SettingsSchema.kt:16-19`
- `src/main/resources/reference.conf:1-55`

**Problem:**
`readConfig` falls back to `ConfigFactory.load().resolve()` (`BaseOptions.kt:864`). In Typesafe Config 1.4.9 that reads `reference.conf` and `application.conf` through `Thread.currentThread().contextClassLoader`, and throws `ConfigException.BugOrBroken` when it is null. The agent's `reference.conf` gives defaults for `agent.proxy.endpoints`, `agent.pathConfigs`, `agent.filters`, and the dashboard's lists. Its own comment says they are there because tscfg generates an unguarded `c.getList(...)` for each. `EmbeddedAgentConfig.build()` sets none of `filters` or the dashboard lists. So when the calling thread's context class loader can't see the agent's jar, `ConfigVals` fails with `ConfigException.Missing` for a list the app never set. One such thread is a ForkJoinPool common-pool thread, whose context loader is the system class loader even when the main thread's is not (checked on Java 25). In a Spring Boot fat JAR, where the agent is in `BOOT-INF/lib`, `CompletableFuture.runAsync { embeddedAgent { ... }.start() }` would hit this. `SettingsSchema` already reads its own resource with `SettingsSchema::class.java.classLoader` for this reason. The Spring Boot starter and the Ktor plugin start the agent on the main or engine thread, whose context loader sees the agent, so only a plain embedder that starts it from such a thread is exposed. Not reproduced end to end.

**Impact:** An embedded agent started from a thread with a foreign or null context class loader fails to start with a missing-key or "context class loader is not set" error, about settings the app never touched.

**Fix:** Keep the context loader for the host's `application.conf`, fall back to the agent's loader when it is null, and always add the agent's own `reference.conf` as the last fallback. For example: `val agentLoader = BaseOptions::class.java.classLoader`, `val loader = Thread.currentThread().contextClassLoader ?: agentLoader`, then `ConfigFactory.load(loader).withFallback(ConfigFactory.defaultReference(agentLoader)).resolve()`. Add a test that runs `startAsyncAgent(Config)` with the thread's context loader set to one that can't see `reference.conf`.

**Resolution:** Fixed in #779. readConfig's fallback is now a private BaseOptions.defaultConfig(). It calls ConfigFactory.load with the thread's context class loader (or BaseOptions' own loader when the context loader is null), then adds ConfigFactory.defaultReference(BaseOptions' own loader) as the last fallback. Before this, on a thread whose context loader couldn't see the agent's reference.conf, the load failed with "No configuration setting found for key 'allowedHosts'", and with a null context loader it failed with BugOrBroken. After the round-1 review, defaultConfig takes no parameter and is private, since its only caller passed nothing. The startAsyncAgent(Config) KDoc is updated.

---

## 📊 Dashboards & `/screens`

### 54. ✅ A Paths row's `hx-get` carries no filter, so selecting a path on the agent's Paths view drops the search and brings back every path

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/agent/dashboard/AgentPathListHtml.kt:92-98`
- `src/main/kotlin/io/prometheus/agent/dashboard/AgentDashboardHtml.kt:144-148`
- `src/main/resources/io/prometheus/dashboard/dashboard.js:57-66, 215`
- `src/main/kotlin/io/prometheus/agent/dashboard/AgentDashboardService.kt:150-160, 178-184`

**Problem:**
`AgentPathListHtml.pathRow` gives each row `attributes["hx-get"] = selectionHref(routeBase, path.path)` and `attributes["hx-push-url"] = "true"` (AgentPathListHtml.kt:94-98), and `selectionHref` is `"$routeBase/$SELECTION_SEGMENT/${path.encodeURLPathPart()}"`, with no query (AgentDashboardHtml.kt:145-148). For `hx-push-url="true"`, htmx 4.0.2 pushes the request's own `url.pathname + url.search` (`#resolveHistoryAction`), so a row click replaces `<base>/?q=ord&problems=1`, which `applyFilter` wrote, with `<base>/paths/orders`. The script then announces on `htmx:after:history:push` with `search: window.location.search` (dashboard.js:64, 215), now empty, and `agentViewOf` reads it with `RowFilter.fromMessage`, which resolves an empty search to `RowFilter.NONE` (AgentDashboardService.kt:178-184). The view changed, so the push renders `#path-list` unfiltered. The search box and the Problems only checkbox sit outside every pushed region (`renderFilters`), so they keep showing the filter. The server already supports a filtered selection URL: a full navigation to `paths/{path}` reads `RowFilter.of(call.request.queryParameters)` (AgentDashboardService.kt:157). The row link just never writes the query. A relayed agent's page on the proxy uses the same renderer, script, and `agentViewOf`, so it has the same defect. The proxy's own dashboard doesn't, since its only selectable list, the Agents view, has no search. Trigger: on the agent's Paths view, type `ord` in the search or tick Problems only, then click one of the matching rows.

**Impact:** An operator who narrows thousands of paths to a few and clicks one gets the whole list back, without its "3 of 2000" count, while the search box still says `ord` and Problems only is still ticked. The list is filtered again only when they next edit the search. A reload or copied link of the selection URL loses the filter as well.

**Fix:** Have each row's `hx-get` carry the view's filter as a query. For example, add a `RowFilter.query()` that writes `?q=<encodeURLParameter>&problems=1` in the script's format (spaces as `%20`) and append it to `selectionHref` in `pathRow`; `pathListInner` already has the filter. `hx-push-url` then keeps the filter, `announce` sends it, and the htmx-swap branch of the route still ignores the query. Percent-encoding keeps the rule that agent or browser text reaches a URL attribute only encoded. Add an `AgentDashboardHtmlTest` case that a filtered list's rows link to `paths/<path>?q=…`.

**Resolution:** Fixed in #770. Each Paths row's hx-get carries the list's filter as its query (`RowFilter.urlQuery`, percent-encoded, a space as %20, as the page's search writes it), so htmx pushes a URL that keeps the filter and the page sends it back, on the agent's own dashboard and a relayed one; a reload or copied link of the selected path keeps it too. dashboard.js's `htmx:config:request` listener also gives a row of the list the search filters (`[data-match-count] .md-row`) the page's current query in place of the row's own, so a row clicked after a search edit and before the frame drawn from it keeps the search the page shows.

---

### 55. ✅ A Paths row's screens link can load a different URL in its screen than the link's own `href`: `pathUrl` puts a `/` before a fragment, and joins a query to the screen's untrimmed url

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed (run in Node)

**Where:**
- `src/main/resources/io/prometheus/dashboard/screens.js:134-144`
- `src/main/kotlin/io/prometheus/proxy/dashboard/PathLink.kt:47-51, 147-179`

**Problem:**
`PathLink.onScreen` matches a link against a screen's url with its trailing slashes trimmed (`it.url.trimEnd('/')`), and `covers` accepts a link whose fixed start continues past that url with any of `BOUNDARIES = "/?#"`. `screensLinkFor` then sends the page `proxy+<id>/<rest>`, where `rest` is the link's URL after the trimmed url with its leading slashes dropped (`substring(on.urlLength)?.trimStart('/')`). screens.js joins it back with `pathUrl`, which handles only a query specially: `if (rest.charAt(0) === '?') return url + rest; return url.replace(/\/+$/, '') + '/' + rest;`, where `url` is the frame's `data-url`, the screen's untrimmed url. Three cases go wrong (checked by running copies of the Kotlin join and `pathUrl` in node). (1) A fragment: screen `http://kibana:5601/app/discover`, link `http://kibana:5601/app/discover#/?_a=(query:'{label.job}')`. `rest` is `#/?_a=...`, and the frame loads `http://kibana:5601/app/discover/#/?_a=...`, with a slash the link doesn't have. (2) A screen url with a trailing slash: screen `http://grafana:3000/d/abc/`, link `http://grafana:3000/d/abc?var-job={label.job}`. `rest` is `?var-job=orders`, and the frame loads `http://grafana:3000/d/abc/?var-job=orders`. (3) The reverse: screen `http://x/app`, link `http://x/app/?q={label.job}`. `trimStart('/')` drops the slash before the query, and the frame loads `http://x/app?q=orders`. `pathUrl`'s own comment says the dashboards don't take `/dashboard/` for `/dashboard`. `PathLinkTest` covers none of these.

**Impact:** On the screens page, a plain click on such a Links entry opens the tool's screen on a URL other than the one the link opens in a new tab. A hash-routed tool, or one that treats `/x/` and `/x` differently, shows a 404 or the wrong page. Nothing tells the reader, because the same link opened in a new tab works.

**Fix:** Have `screensLinkFor` emit a link only when the page would load exactly the link's URL. Keep the screen's untrimmed url in `OnScreen`, mirror `pathUrl`'s join in Kotlin (drop the path's leading slashes; empty gives the url; a leading `?` appends to the url; otherwise the url without trailing slashes, a slash, and the rest), and return null when the result differs from `urlFor(path)`, so such a link opens in a new tab as before. Optionally also have `pathUrl` treat a leading `#` as it treats `?`. Add `PathLinkTest` cases for a fragment boundary, a screen url with a trailing slash followed by a query, and a link with `/?` after a screen url that has none.

**Resolution:** Fixed in #771. `PathLink.screensLinkFor` now keeps the screen's untrimmed url in `OnScreen` and joins the rest of the link to it the way screens.js's `pathUrl` does. It returns a link only when the result is the link's own URL. A url that is only a scheme and host reads as having the path `/`, as a browser reads it, so a root url with a trailing slash still works. `pathUrl` now joins a fragment the way it joins a query, so a hash-routed tool's `/app/discover#/...` link opens in its screen. A link that adds or drops a slash before a query, compared with the screen url, now opens in a new tab.

---

### 56. ✅ A Split link whose right pane names an agent not yet on `/screens` is dropped for good: `wanted` records the whole `proxy+<alias>` text, which never names a screen

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed (run in Node)

**Where:**
- `src/main/resources/io/prometheus/dashboard/screens.js:184-199, 327-359, 894-911`

**Problem:**
`splitPanes` splits only at a `+` that a known screen follows (`if (screenOf(rest.split('/')[0])) ...`). For `#proxy+orders`, where `orders` is the alias of an agent that hasn't connected yet, `screenOf('orders')` is null, so the text stays one part. `parseLink` then hands `paneOf` the id `proxy+orders`, and `paneOf` records `wanted = { id: 'proxy+orders', path: null }` and shows the proxy's tab alone. When the agent list later adds `orders`, `screensChanged` runs `screenOf(wanted.id)`, which is `screenOf('proxy+orders')` and null, so it calls `render()`, and the link is never followed. `render()` has meanwhile rewritten the hash to `#proxy` (`history.replaceState(null, '', '#' + hash)`), so a reload doesn't bring the link back either. Running copies of these functions in node confirms it: `wanted` is `{"id":"proxy+orders"}`, and `screenOf(wanted.id)` stays null after the agent's screen is added. The mirror case, `#orders+proxy`, does split, but then follows the agent in One, losing the Split. The KDoc of `paneOf` and `screensChanged` promises the link is "followed as if the hash had named it from the start".

**Impact:** A shared or bookmarked Split link to an agent's dashboard, opened before the agent has (re)connected, for example just after a proxy restart, shows only the proxy's dashboard. The link in the address bar is replaced with `#proxy`, so the reader loses it.

**Fix:** Keep the whole link while a pane of it names an agent not on the page yet: in `parseLink`, when `paneOf` meets an unknown id with `agentList` set, record `wanted = { link: text }`. In `screensChanged`, parse it again with `parseLink` (which re-runs `splitPanes` against the screens now present) and follow it once every pane names a screen, keeping its Split. Alternatively, let `splitPanes` also split at a `+` followed by text in an alias's characters (`ALIAS`) or the `agent.` prefix when no screen matches, so each pane is resolved and remembered on its own, and have `screensChanged` follow the remembered layout rather than always One.

**Resolution:** Fixed in #771. `paneOf` now marks a pane whose id names no screen as `missing`. When agent screens are on and any pane is missing, `parseLink` keeps the whole link text in `wanted`, and `screensChanged` parses it again as screens arrive. Once every pane names a screen it follows the link, Split included. That fixes `#proxy+orders` and `#orders+proxy`. Following the review, a Split with no screen for its right pane now falls back to One in `follow` and `setLayout`. That case is a page holding only the proxy's screen, where `#orders+proxy`, `#proxy+proxy`, or the Split button used to make render throw. Probes now start before the first link is followed, and a pick in either pane's picker now clears `wanted`, as a tab's click does.

---

### 57. ✅ The All loader's callback throws for a pane `removeScreen` just took out, aborting the rest of its batch

**Severity:** low · **Kind:** correctness · **Confidence:** plausible

**Where:**
- `src/main/resources/io/prometheus/dashboard/screens.js:106-108, 228-233, 594-605, 818-831`

**Problem:**
`removeScreen` calls `loader.unobserve(pane)`, removes the pane, and deletes `panes[id]`. The IntersectionObserver spec's `unobserve` removes the target from the observer's targets but leaves entries already queued for it, so the next callback can still deliver one (WebKit and Gecko keep one queue per observer; Chromium keeps records per observation and drops them on `unobserve`). The callback reads the id from the detached pane and calls `tellShown(id)` unconditionally (`near[id] = entry.isIntersecting; if (entry.isIntersecting && isThePage && layout === 'all') show(id); tellShown(id);`). Both `show` and `tellShown` start with `frameOf(id)`, which is `panes[id].querySelector('iframe')` and throws a TypeError once `panes[id]` is gone. The trigger is a pane whose intersection changed in the rendering step just before `applyAgents` removed it. Two examples: a gone agent's tile scrolling near All's view, which `departed` still sees as not near (`near[id]` not yet updated); or a switch from All to One, which hides every tile while `departed` now counts only `first` as shown. In either case the agent list's fetch must resolve before the observer's notify task runs; both are tasks from different sources, so the browser may run them in either order.

**Impact:** In Safari or Firefox, rarely: an uncaught TypeError, and every entry after the removed pane's in that batch goes unhandled. In All, a tile coming into view then neither loads its frame nor tells its page it's shown, and stays blank until its intersection changes again.

**Fix:** Skip an entry whose pane is gone at the top of the loader's callback, before `near[id]` is written, so a removed id isn't added back to `near`: `if (!panes[id]) return;`. Optionally guard `tellShown` the same way, since the frame `load` listener also reaches it by id.

**Resolution:** Fixed in #771. The loader callback now skips any entry whose target isn't its screen's current pane (`if (panes[id] !== entry.target) return;`) before writing `near[id]`. That covers a removed pane and a reused launch id with a new pane. `tellShown` now returns early for an id with no pane, which covers a removed frame's `load` queued before removal. Per the IntersectionObserver spec, `unobserve` leaves already-queued entries in place, so the defect is real in any browser that follows the spec.

---

### 58. ✅ `ScrapeNow.scrape` strips a slash and `getAgentContextInfo` strips another, so `?path=//orders` scrapes `orders` under the key `/orders`

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/proxy/dashboard/ScrapeNow.kt:48-61`
- `src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt:183`
- `src/main/kotlin/io/prometheus/proxy/dashboard/RelayPages.kt:164-176`

**Problem:**
`ScrapeNow.scrape` sets `val key = ProxyPathManager.pathKey(path)`, which drops one leading slash, and then calls `proxy.pathManager.getAgentContextInfo(key)`, which drops another (`pathMap[pathKey(path)]`). `scrapeNowRoute` passes the `path` query parameter as sent. For `POST <base>/scrape?path=//orders`, `key` is `/orders`, and the lookup finds `orders`. The scrape then goes ahead under `/orders`. It's throttled by `limits.within("/orders", ...)`, a cooldown apart from `orders`'s. It's sent as `ScrapeSpec("/orders")`, which the agent's `requestedPathKey` (`trimStart('/')`) resolves to `orders`. The activity line (`record(..., request.key, ...)`) and the result panel (`ScrapeSummary.of(request.key, ...)`) both name `//orders`. `RelayPages.scrape` has the same gap. Its comment says "One leading slash dropped, as the agent drops it, so \"/orders\" and \"orders\" share a cooldown", but for `//orders` the proxy's limit key is `$launch//orders`, apart from `$launch/orders`, and its log line names `//orders`. The agent's `AgentScrapeNow` then drops one more slash and scrapes `orders`, under its own cooldown for `orders`, which still refuses a second scrape within 5 seconds. `AgentScrapeNow` refuses a key with a slash left (`AgentValues.segmentProblem`, November 26 #31), but the proxy's `ScrapeNow` and `RelayPages.scrape` don't.

**Impact:** A hand-made request, which needs the page's `HX-Request` header (a script on the dashboard's origin, or `curl` with the login), gets a second Scrape now of a path through the proxy inside its 5-second cooldown, at most doubling the rate. It also leaves an Activity line and a result naming `//orders`, a path that doesn't exist. On a relayed page the agent's own cooldown still applies, so only the proxy's log line misnames the path. The page's own button always sends the key, so normal use is unaffected.

**Fix:** In `ScrapeNow.scrape`, after dropping one slash, refuse a key that still fails `AgentValues.segmentProblem` with the 404 an unregistered path gets, before the lookup, as `AgentScrapeNow.scrape` does. Do the same in `RelayPages.scrape`, before the limits and the log, so every side keys a Scrape now by the one path it scrapes.

**Resolution:** Fixed in #780. ScrapeNow.scrape drops one leading slash, then refuses a key that still fails AgentValues.segmentProblem. It gives the 404 an unregistered path gets, before the path manager's lookup. RelayPages.scrape refuses such a key the same way, in the agent's own wording, before its limits and its log.

---

### 59. ✅ `ProxySnapshot.agentViews` reads a live context's `launchId` twice, so an agent's Dashboard link can name a launch other than the one `isRelayed` checked

**Severity:** low · **Kind:** correctness · **Confidence:** plausible

**Where:**
- `src/main/kotlin/io/prometheus/proxy/dashboard/ProxySnapshot.kt:435-455`
- `src/main/kotlin/io/prometheus/proxy/dashboard/ProxyDashboardHtml.kt:374-379`

**Problem:**
The KDoc says each live context's fields are "read once, into its view", but the view takes `launchId = context.launchId` and then `relayed = agentScreens && proxy.relayRegistry.isRelayed(context.launchId)`, two reads of `AgentContext.launchId`, a `var` that `assignProperties` sets on every `registerAgent`. `ProxyServiceImpl.registerAgent` allows registering again on a connection ("may name itself otherwise"). An agent that re-registers between the two reads gets `relayed` from one launch and `launchId` from the other. `agentHero` then renders `a(href = "$SCREENS_PATH#${Screen.agentId(agent.launchId)}")`, naming a launch that may never have passed `LAUNCH_ID`. That breaks the dashboard-constraints rule that a launch ID is checked against `LAUNCH_ID` before any page names it. The server-set `/screens#agent.` prefix keeps the link on the page, and the CSP blocks `javascript:`, so the result is a wrong or broken link, not script.

**Impact:** For one refresh, the agent detail's Dashboard link can name a launch other than the one checked, opening the wrong tab or none. Only a custom or hostile agent re-registering with a different launch ID at the moment of a collect can cause it; the stock agent never does, so this is cosmetic and latent.

**Fix:** Read the field once and use it for both: `val launch = context.launchId` before building the view, then `launchId = launch` and `relayed = agentScreens && proxy.relayRegistry.isRelayed(launch)`, as the KDoc already promises.

**Resolution:** Fixed in #780. ProxySnapshot.agentViews reads each context's launchId once, into a local. It uses that value for both the view's launchId and relayed, as its KDoc promised.

---

### 60. ✅ A snapshot collect that throws escapes the socket handler's first push and `readViews`' pusher, logging ERROR on every reconnect

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/common/dashboard/DashboardServer.kt:852-860, 897-905, 1021-1033, 1035-1045`

**Problem:**
Every other caller of the snapshot cache guards a failing `site.collect()`: the push loop through `collectForPush` (`runCatching { snapshots.fresh() }`, logged once per run by `collectFailures`), and `pushToMatching` through `runCatchingNonFatal { snapshots.recent() }`, which logs at DEBUG and skips the push. The two remaining callers do not. The socket handler's first frame is `push(session, snapshots.recent())` (line 857) inside the handler's `coroutineScope`, and `readViews`' pusher is `changed.receiveAsFlow().spaced(VIEW_PUSH_INTERVAL).collect { push(session, snapshots.recent()) }` (line 904), a child of `readViews`' `coroutineScope`. When `recent()` has to collect and the collect throws, the exception fails the scope and leaves the `webSocket { }` block. Ktor's `handleServerSession` logs any handler exception that isn't a cancellation as `call.application.log.error("Websocket handler failed", cause)`, with its stack, and the socket closes.

**Impact:** The trigger is latent, since no collect is known to throw today. If collects do fail for a while, an open page keeps its socket, because the push loop skips the push. But as soon as its reader does something that sends a message (a tab, a row, a search), or its socket reconnects for any other reason, `recent()` collects and throws. Ktor then closes the socket and logs `Websocket handler failed` at ERROR with the full stack. htmx's WebSocket extension reconnects after its backoff, and the new socket's first push throws again. So for as long as collects fail, each such page writes one more ERROR, and runs one more `site.collect()`, at every reconnect, which defeats the log-once design `collectForPush` was built for. A page that changes its view loses its socket, where `pushToMatching` would skip the push and keep the socket for the loop's next good collect.

**Fix:** Guard both sites as `pushToMatching` does. For example, add a private `suspend fun recentOrNull(): S? = runCatchingNonFatal { snapshots.recent() }.onFailure { logger.debug { "Dashboard push not sent: ${it.simpleClassName}" } }.getOrNull()` and call `recentOrNull()?.let { push(session, it) }` at lines 857 and 904. The session stays open, its view is already recorded, and the push loop's next good collect reaches it. In `DashboardPushTest`, open a page once `site.failures` has outlasted the cache's age, then check that nothing is logged at ERROR from the handler and that the page gets the next good snapshot.

**Resolution:** Fixed in #780. A new DashboardServer.recentOrNull wraps snapshots.recent() in runCatchingNonFatal and logs a failure at DEBUG. The socket's first push, readViews' pusher, and pushToMatching all go through it. A failing collect now costs only that push, and the socket stays open for the push loop's next good collect.

---

### 61. ✅ `hostAllowlist` drops an `allowedOrigins` host with an underscore, which `webOrigin` accepts, so its Host is refused with 403

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed (reproduced with the JDK's `URI`)

**Where:**
- `src/main/kotlin/io/prometheus/common/dashboard/DashboardServer.kt:1362-1375, 1380-1394, 1422-1435, 1454-1459`

**Problem:**
Pull request #596 made the Origin check read an origin's raw authority, "so a host name a browser takes, with an underscore, isn't refused" (`webOrigin`, line 1382). The Host allowlist, built from the same `allowedOrigins` entries, still reads the host through `java.net.URI.getHost()`: `allowedOrigins.mapNotNullTo(this) { origin -> runCatching { URI(origin.trim()).host }.getOrNull()?.let(::hostName) }` (lines 1431-1433). `URI.getHost()` returns null for a server-based authority it can't parse as a host name, which includes any label with `_`. A scratch run confirmed `URI("https://my_host.example.com").host == null` while `rawAuthority == "my_host.example.com"`. The entry therefore adds nothing to the allowlist. Guava's `HostAndPort.fromString`, which `hostName` uses for the Host header, accepts the same name.

**Impact:** With `allowedHosts` set, or with no login and no `allowedHosts`, where `BaseOptions.allowedHostsOf` fills in this machine's names (`defaultAllowedHosts`) and the check is on, a dashboard behind a reverse proxy at `https://dash_proxy.example.com` that forwards the browser's Host gets `403 Host not allowed` on every request. The configured origin passes `isOriginAllowed`, and the docs say each `allowedOrigins` host is added to the allowlist, so the operator has to discover that the same name must also be listed in `allowedHosts`.

**Fix:** Derive the host the way `isOriginAllowed` parses the origin: `allowedOrigins.mapNotNullTo(this) { webOrigin(it.trim().trimEnd('/'))?.let { origin -> hostName(authorityOf(origin)) } }`. `authorityOf` already strips the scheme, and `hostName` removes the port and brackets. Add a `DashboardServerTest` case: `hostAllowlist(["dash.internal"], ["https://dash_proxy.example.com"])` should contain `dash_proxy.example.com`, and `isHostAllowed("dash_proxy.example.com:443", ...)` should be true.

**Resolution:** Fixed in #780. hostAllowlist now takes an allowedOrigins entry's host from its raw authority, less any user info and port, so a host name with an underscore, which isOriginAllowed already took, is allowed. Every host it took before stays allowed, an entry with a path among them, so no dashboard that works today gets a 403.

---

### 62. ✅ `Session.login` records whatever cookie a socket's handshake sent, so a Basic Auth script that also sends a stale cookie is ended at every tick

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/common/dashboard/DashboardServer.kt:339-343, 523-548, 842-849, 1006-1017`

**Problem:**
The `Session` comment says `login` is the session the socket was opened with, and is null "for a script's socket, which logs in with Basic Auth on every request rather than keeping a session". The handler sets `login = if (loginEnabled) call.request.cookies[sessionCookie] else null` (line 844), which is any cookie the handshake carried, whether or not it authenticated the request. The login check accepts a request whose cookie is invalid as long as its Basic Auth is valid. `pushToEvery` then runs `if (it.login != null && !logins.isValid(it.login, counts = false)) end(it, SESSION_ENDED)` (lines 1011-1012).

**Impact:** A non-browser client that logs in with Basic Auth and also replays a stale session cookie opens its socket and gets its first frame. Such a client might be a script whose cookie jar kept a cookie from an earlier form login, or one whose session was lost in a restart. At the push loop's next tick, about `refreshIntervalSecs` (2 s) later, the socket is closed with SESSION_ENDED (1008), although the client's credentials are valid. A client that reconnects is closed again at every tick. Browsers aren't affected, since `isBrowser` ignores a browser's Basic Auth.

**Fix:** Record the session only when it is what let the handshake in. In `checkLogin`/`needsNoLogin`, when `logins.isValid(cookie)` accepts the request, put the token in a call attribute (for example `call.attributes.put(ACCEPTED_LOGIN, token)`), and set `login = if (loginEnabled) call.attributes.getOrNull(ACCEPTED_LOGIN) else null` in the handler. A socket that authenticated with Basic Auth then has no session to end, as the `Session` comment says, and a browser's socket keeps the session it was checked with. Re-checking the cookie in the handler (`?.takeIf { logins.isValid(it, counts = false) }`) is simpler but leaves a gap: a browser session that expires between the two checks would leave a socket with a null `login`, which neither expiry nor Log out closes. Add a `DashboardPushTest` or login spec case: a handshake with valid Basic Auth, no browser headers, and an unknown cookie stays open across ticks.

**Resolution:** Fixed in #780. needsNoLogin puts the session token in a call attribute (ACCEPTED_LOGIN) only when logins.isValid accepted it. The socket handler sets Session.login from that attribute, so a socket that Basic Auth let in records no session, whatever cookie it also sent.

---

### 63. ✅ `agentFrame` keeps the Paths list's markup without the page's message count, so a list in a frame the page dropped is never sent again

**Severity:** low · **Kind:** correctness · **Confidence:** plausible

**Where:**
- `src/main/kotlin/io/prometheus/agent/dashboard/AgentDashboardHtml.kt:98-106, 291-316`
- `src/main/resources/io/prometheus/dashboard/dashboard.js:70-74`

**Problem:**
`AgentFrameSent(shown, pathList)` keeps the list's rendered markup. `agentFrame` sends the list only when `pathList != before?.pathList` (AgentDashboardHtml.kt:311-315). Its KDoc calls `sent` "the one the page last got", but the page drops every frame stamped below the count of messages it has sent: `if ((m ? Number(m[1]) : 0) < seq) evt.preventDefault()` (dashboard.js:70-74). The server records `sent` when it queues the frame (`DashboardServer.push`), not when the page shows it. The Activity table and the settings put the view's `seq` in what they keep for this reason (`ActivityTable`'s KDoc: "the frame that carried the last table may never have been shown"). So does the proxy's Paths table, which #711 changed to `PathTableShown(seq, digest)` so that "a page that has sent a message since is sent it again". The agent's list, which the agent's own dashboard and every relayed agent page render, still compares markup alone. Interleaving: (1) the page shows `/orders` registered and green. (2) The agent loses `/orders` to a takeover or a refusal, and a push renders frame N with `/orders` retrying and records that list as sent. (3) Before the page handles frame N, it sends message N+1 that leaves the list's markup unchanged. That can be a search edit or a Problems only toggle that matches the same rows, since the list's markup holds only the counts and not the query. It can also be a click on the row already selected, which htmx pushes again. (4) The page drops frame N. (5) The frame for N+1, or the next tick, renders a list equal to `sent` and leaves it out. So does every later frame, until the list's markup changes. A seq-only message wakes no push, so in that case the next tick sends the frame. `RelaySent` compares the agent view with its seq, so a relayed page reaches `agentFrame` with the same `before` and has the same defect. Separately, each session holds the whole list's markup between pushes, about half a megabyte at 500 rows, for up to `maxSessions` pages. The proxy keeps a 64-bit digest instead.

**Impact:** The Paths list can keep showing a path's old state while the detail pane, which every frame carries, shows the new one. A path that is newly scraped corrects itself, because its history strip changes at the next scrape. A path whose scrapes stop, such as one taken over or refused, can stay green for as long as the other shown rows' history strips are full and steady. The trigger needs a list change in flight, about one network trip, while the page sends a message that doesn't change the list's markup. That makes it rare.

**Fix:** Keep what the Paths view keeps the way the proxy does. Move `PathTableShown` to `common/dashboard`, store `PathTableShown.of(view.seq, markup)` in `AgentFrameSent` in place of the markup, and compare that. A page that has sent a message since then gets the list again, and the session holds a digest instead of the markup. Add an `agentFrame` test, beside "agentFrame should leave an unchanged path list out of a push", checking that a view with a new `seq` and an unchanged list is sent the list.

**Resolution:** Fixed in #770. `PathTableShown` moved to `common/dashboard`, and `AgentFrameSent.pathList` now holds `PathTableShown.of(seq, markup)` instead of the markup. A page that has sent a message since the last frame gets the list again, and a session keeps a 64-bit digest instead of the list's markup.

---

### 64. ✅ The page script's Left/Right view switch also fires in a focused scroll region, so a keyboard user can't scroll the Activity table or a scrape result sideways

**Severity:** low · **Kind:** correctness · **Confidence:** plausible

**Where:**
- `src/main/resources/io/prometheus/dashboard/dashboard.js:489-518`
- `src/main/resources/io/prometheus/dashboard/bar.js:77-81`
- `src/main/kotlin/io/prometheus/agent/dashboard/AgentActivityHtml.kt:51`
- `src/main/kotlin/io/prometheus/common/dashboard/DashboardCss.kt:206, 282-284`

**Problem:**
The body `keydown` handler takes every bare ArrowLeft or ArrowRight whose target isn't a field being typed in. Its only exemption is `if (window.dashboardBar.typingIn(evt.target)) return;`. After that it calls `evt.preventDefault()` and `window.location.assign(next.href)` (dashboard.js:497-517). `typingIn` (bar.js:77-81) is true only for a contenteditable element, a textarea, a select, or an input that isn't a checkbox. The agent's Activity table sits in `div("scroller")` (AgentActivityHtml.kt:51; `.scroller { overflow-x:auto }`, DashboardCss.kt:206) and has no link or button. The Scrape now excerpt, on both dashboards, is a `<pre>` with `overflow:auto; white-space:pre` (DashboardCss.kt:282-284), so long exposition lines run past the panel. Firefox, and Chrome since 130 (keyboard-focusable scrollers), put a scroller with no focusable descendant in the Tab order so it can be scrolled with the arrow keys. When it is focused, the keydown's target is the scroller, `typingIn` returns false, and the handler opens another view instead of scrolling. Trigger: Tab into a Scrape now result whose lines run past the panel and press Right. The page opens the next view and discards the result. Or, at a narrow width, Tab to the agent's Activity table and press Right to reach the Detail column, and the page opens Settings.

**Impact:** A keyboard user can't scroll a scrape result or a wide table sideways (WCAG 2.1.1), and trying to loses the page they were on, Scrape now's result included. This depends on the browser making the scroller focusable: Firefox and Chrome 130+ do, Safari doesn't.

**Fix:** Leave the arrows to a focused element that scrolls sideways. In the handler, return when `evt.target` isn't `document.body` and has `scrollWidth > clientWidth`, or more narrowly when `evt.target.matches('.scroller, .scrape-result pre')`. Pin it in `DashboardScriptTest` beside the existing arrow-key checks.

**Resolution:** Fixed in #770. In dashboard.js, the keydown handler now returns before switching views when the focused element scrolls sideways (`scrollsSideways`: not the body, scrollWidth > clientWidth, and computed overflow-x auto or scroll). The arrows then scroll a focused table scroller or Scrape now excerpt, while an element that clips or shows its overflow still switches views.

---

### 65. ✅ The agent's selection route and the proxy's agent route read their segment with `call.parameters`, where a query's value overrides the route's

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/agent/dashboard/AgentDashboardService.kt:150-160`
- `src/main/kotlin/io/prometheus/proxy/dashboard/ProxyDashboardService.kt:222-240`
- `src/main/kotlin/io/prometheus/common/dashboard/DashboardServer.kt:808-824`

**Problem:**
`get("$routeBase/${AgentDashboardHtml.SELECTION_SEGMENT}/{path}") { val path = call.parameters["path"] ... }` (AgentDashboardService.kt:150-151). In Ktor 3.6.2, `RoutingCall.parameters` is `RoutingPipelineCall.parameters`, built as `appendAll(engineCall.parameters)` (the query) followed by `appendMissing(pathParameters)`, so the query's value wins. A full navigation to `<base>/paths/orders?path=payments` therefore renders payments' row as current and payments' detail under a URL that names orders. The page's script then announces `orders` from the URL, and the first push swaps orders' detail in. The proxy's own agent route does the same: `get("$routeBase/agents/{agentId}") { val agentId = call.parameters["agentId"] ... }` (ProxyDashboardService.kt:222-223), so `<base>/agents/3?agentId=5` renders agent 5 first. `RelayPages` reads its selection route with `call.pathParameters["path"]` (RelayPages.kt:92), and `DashboardServer.routeParameters` explains why socket routes avoid `call.parameters`. The asset routes also read `call.parameters["file"]` (DashboardServer.kt:809, 814, 822), which is harmless there, since a query can only name another allowlisted asset.

**Impact:** Only a hand-made link triggers it, and the first push corrects the page. Until then, the agent's or the proxy's dashboard shows a different path or agent than its URL names.

**Fix:** Read `call.pathParameters["path"]` in the agent's selection route and `call.pathParameters["agentId"]` in the proxy's, as `RelayPages` does. For consistency, read the asset routes' `{file}` the same way.

**Resolution:** Fixed in #770. The agent's selection route reads `call.pathParameters["path"]`, the proxy's agent route reads `call.pathParameters["agentId"]`, and all three asset routes read `call.pathParameters["file"]`. Ktor 3.6.2's `call.parameters` gives a query's value first. The rule is added to the dashboard constraints.

---

### 66. ✅ Positional `Triple`/`Pair` tuples carry named data in `goneAgentNames` and `linksCell`, read back as `.first`/`.second`

**Severity:** low · **Kind:** idiom · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/proxy/dashboard/ProxySnapshot.kt:242-255`
- `src/main/kotlin/io/prometheus/proxy/dashboard/PathTableHtml.kt:307-321`

**Problem:**
`goneAgentNames` builds `Triple(it.agentId, it.agentName, it.at)` sightings and a `HashMap<String, Pair<Instant, String>>`, then works out the newest by hand through `seen.first` and `seen.second`. `linksCell` builds `Triple(place, link, url)` and finds the previous link with `urls.getOrNull(index - 1)?.second`. In both, which tuple slot holds which value is remembered only by position. A swapped field (for example `Pair<String, Instant>`) still compiles, and in `linksCell` `.second` silently means "the link".

**Impact:** The code is harder to read and review, and a field-order mistake would compile and produce wrong names or separators instead of failing.

**Fix:** In `goneAgentNames`, map both sources to a small private `data class Sighting(val agentId: String, val agentName: String, val at: Instant)` and use the stdlib's grouping: `sightings.filter { ... }.groupBy { it.agentId }.mapValues { (_, seen) -> seen.maxBy { it.at }.agentName }`, or `groupingBy { it.agentId }.reduce { _, a, b -> if (b.at > a.at) b else a }` to avoid building lists. Both keep the first of equal times, as now. In `linksCell`, use a local `data class ShownLink(val place: Int, val link: PathLink, val url: String)` and keep a `previous: PathLink?` variable in a `for` loop for the separator, in place of `urls.getOrNull(index - 1)?.second`.

**Resolution:** Fixed in #780. goneAgentNames maps both sources to a private Sighting class and picks the newest per agent with groupingBy/reduce, keeping the first of equal times. linksCell uses a private ShownLink class and a previous variable in a for loop, in place of the Triples and .second.

---

## 🧩 Kotlin Idioms Across the Codebase

### 67. ✅ Elapsed times are taken as differences of wall-clock `Instant`s where a monotonic mark is at hand

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/Proxy.kt:614-616`
- `src/main/kotlin/io/prometheus/proxy/dashboard/ProxyDashboardHtml.kt:367`
- `src/main/kotlin/io/prometheus/proxy/AgentContext.kt:87-96`
- `src/main/kotlin/io/prometheus/proxy/ActivityLog.kt:71, 191-197, 247, 262`
- `src/main/kotlin/io/prometheus/agent/AgentActivityLog.kt:289, 300`
- `src/main/kotlin/io/prometheus/proxy/relay/AgentRelayRegistry.kt:523, 573, 693-711`

**Problem:**
`AgentContext`'s KDoc (87-93) says `connectTime` is wall-clock for showing a time of day and that "monotonic marks ... remain the right basis" for elapsed time, and the class already takes `clock: TimeSource = Monotonic`. Yet the removal path records `proxy_agent_connection_duration_seconds` from the wall clock: `val connected = (Clock.System.now() - agentContext.connectTime).coerceAtLeast(Duration.ZERO)` (Proxy.kt:615), and the agent detail shows `"up ${humanize(Clock.System.now() - agent.connectTime)}"` (ProxyDashboardHtml.kt:367). The same pattern decides windows elsewhere: `ActivityLog` joins a burst while `entry.at - lines[i].entry.at < window` (247, and `isJoinedBy` at 71), resets the per-source window when `entry.at - start >= SOURCE_WINDOW` (193), and settles lines when `entry.at - lines[unsettled].entry.at >= COALESCE_WINDOW` (262), all on `clock.now()` Instants; `AgentActivityLog.burstLine`/`settle` (289, 300) do the same; `AgentRelayRegistry.sweep` expires disconnected entries and tombstones with `now - it.idleSince >= KEEP` and `now - ...droppedAt >= KEEP` (696, 711), `idleSince` being `clock.now()` (523, 573). Trigger: a wall-clock step (an NTP step after boot, a VM or laptop resume, a manual set). `PathHistory`'s KDoc gives a reason its clock is wall-clock (it compares with each record's wall time); none of these sites compares with a stored wall time from elsewhere.

**Impact:** After the wall clock steps back by N, the `proxy_agent_connection_duration_seconds` histogram records 0 for connections that ended within N. The agent detail's hero shows a negative or zero uptime, such as `up -30s` or `up 0s`. In both activity logs, a like event within about N of the step joins an older like line, since a negative difference is under the window, so separate bursts fold into one line. In the proxy's log the source window doesn't reset until the wall clock passes its start again, so once 10 hosts have a line, every later bad-token host lands on the "more addresses" line, and `settle` stops releasing counted path sets (bounded by capacity). After the clock steps forward by N, recorded durations grow by N. A forward step of 10 minutes or more has the next sweep drop every unwatched disconnected relay entry and every tombstone at once, so a dropped launch stops refusing another identity (`refusalOf`, OTHER_IDENTITY) before its 10 minutes are up.

**Fix:** Keep the Instants for display, and measure durations with marks. In `AgentContext`, add `private val connectMark = clock.markNow()` and `val connectedFor: Duration get() = connectMark.elapsedNow()`. Record `connectedFor` at Proxy.kt:615, without the coerce, and have `ProxySnapshot` carry it for the hero in place of `now - connectTime`. In `ActivityLog` and `AgentActivityLog`, keep a `TimeMark` on each `Line` from an injected `TimeSource`, with a `TestTimeSource` in tests, beside the `Clock` that stamps `at`, and compare marks for the coalesce, source, and settle windows. In `AgentRelayRegistry`, hold `idleSince` and `Tombstone.droppedAt` as `ComparableTimeMark`s from a `TimeSource.WithComparableMarks` (default `TimeSource.Monotonic`), since `spareCopies` and `sweep` sort by `idleSince`. Nothing here adds a function to `Agent`.

**Resolution:** Fixed in #783. Elapsed times are measured from monotonic marks: proxy_agent_connection_duration_seconds and the proxy's agent uptime (AgentContext.connectedFor), the coalesce, source, and settle windows of ActivityLog and AgentActivityLog (a mark per line, from an injectable TimeSource), AgentRelayRegistry's idle and tombstone times, and the agent's own dashboard's connected time (AgentConnectionContext.startMark). A relayed page, which has only the agent's start, never shows a negative time. Instants remain for what pages show as a time of day.

---

### 68. ✅ `Pair`s of same-typed or meaning-laden values cross function and class boundaries

**Severity:** low · **Kind:** idiom · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/proxy/IdentityBytes.kt:149-159`
- `src/main/kotlin/io/prometheus/proxy/PathBytes.kt:109-114`
- `src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt:44-50, 142`
- `src/main/kotlin/io/prometheus/proxy/ResultBytes.kt:59`
- `src/main/kotlin/io/prometheus/common/dashboard/DashboardPage.kt:487-495, 512-531`
- `src/main/kotlin/io/prometheus/proxy/dashboard/ProxySnapshot.kt:76`
- `src/main/kotlin/io/prometheus/agent/dashboard/AgentSnapshot.kt:127, 146, 325`

**Problem:**
`IdentityBytes.budgets(...)` returns `Pair<Long, Long>` (`total to perIdentity`). `PathBytes.budgets` passes it on, and `ProxyPathManager(budgets: Pair<Long, Long> = ...)` takes it and unpacks it by position, `PathBytes(budgets.first, budgets.second, logger)` (142), while `ResultBytes` destructures it as `(total, perIdentity)` (59). Tests build it as `10 * one to 2 * one + one / 2` and, on purpose, `2 * one + one / 2 to 10 * one` (ProxyPathManagerTest.kt:1654-1726). These are two `Long`s in a fixed order with nothing naming them, so a swap compiles and gives an identity the total's budget. The history strip passes `List<Pair<Boolean, Int>>` from `DashboardPage.historyRuns` through both snapshots to `historyStrip`, which reads `runs.sumOf { it.second }` and `runs.filter { it.first }.sumOf { it.second }`. `DiscoveryView.skipped: List<Pair<String, String>>` (path, URL) is built from `skippedEntries`, which already name `path` and `url`, and is read by `AgentDashboardHtml` and `RelayCodec`.

**Impact:** No defect today; the `Long` pair is the one where a reorder fails silently rather than to the compiler, and `.first`/`.second` reads hide what the strip and the gone-agent pass compute.

**Fix:** Name the values. Return `data class Budgets(val total: Long, val perIdentity: Long)` from `IdentityBytes.budgets` and `PathBytes.budgets`, take it in `ProxyPathManager` (`PathBytes(budgets.total, budgets.perIdentity, logger)`), and keep `ResultBytes`' destructuring, which still works. Use `data class HistoryRun(val succeeded: Boolean, val count: Int)` for `historyRuns` and `historyStrip`, with `copy(count = count + 1)` when a run grows. Use `data class SkippedEntry(val path: String, val url: String)` for `DiscoveryView.skipped`, whose order keeps the existing destructuring in `AgentDashboardHtml` and `RelayCodec` working.

**Resolution:** Fixed in #783. IdentityBytes.Budgets(total, perIdentity), DashboardPage.HistoryRun(succeeded, count), and SkippedEntry(path, url) replace the Pairs; destructuring still works where it was used.

---

### 69. ✅ `Credentials` and `AuthEntry` are data classes whose generated `toString()` prints the secret

**Severity:** low · **Kind:** idiom · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/agent/HttpClientCache.kt:145-148`
- `src/main/kotlin/io/prometheus/proxy/AgentAuthManager.kt:67-71`

**Problem:**
`data class Credentials(val username: String, val password: String)` and `internal data class AuthEntry(val name: String, val token: String, val paths: List<String>)` get a generated `toString()` of `Credentials(username=..., password=...)` and `AuthEntry(name=..., token=..., ...)`. Nothing logs them today: `ClientKey` next door overrides `toString() = maskedKey()` precisely so a key holding `Credentials` never prints them, and `AgentAuthManager` logs `entry.name` and `joinToString { it.name }`. Trigger: any later `logger.debug { "...$entry" }`, a string template, a `check()` message, or a test failure message that interpolates either object.

**Impact:** Latent: one interpolation would write a scrape target's password or an agent token to the log, which AGENTS.md's rule on TLS material and agent values exists to prevent.

**Fix:** Override `toString()` to mask the secret, as `ClientKey` does. In `Credentials`, use `override fun toString() = "Credentials(username=$username, password=***)"`. In `AuthEntry`, use `override fun toString() = "AuthEntry(name=$name, token=***, paths=$paths)"`. Keep both as data classes, since `ClientKey`'s equality relies on `Credentials`'.

**Resolution:** Fixed in #782. Credentials and AuthEntry stay data classes, as ClientKey's equality relies on Credentials', and override toString() to mask the password and the token.

---

### 70. ✅ Bounded increments are hand-rolled `load`/`compareAndSet` loops where `fetchAndUpdate` does it

**Severity:** low · **Kind:** idiom · **Confidence:** confirmed (checked with `javap`)

**Where:**
- `src/main/kotlin/io/prometheus/proxy/ScrapeRequestManager.kt:190-196`
- `src/main/kotlin/io/prometheus/common/dashboard/DashboardServer.kt:1089-1095`

**Problem:**
`ScrapeRequestManager.admit` claims a global in-flight slot with `while (true) { val current = inFlightCount.load(); if (current >= maxInFlight) return Admission.IN_FLIGHT_LIMIT; if (inFlightCount.compareAndSet(current, current + 1)) break }`, and `DashboardServer.reserveSession` repeats the loop on `sessionCount` against `settings.maxSessions`. July 2026 #38 replaced the same shape in `decrementBacklog` with `update` (now `Agent.kt:222`, `scrapeRequestBacklogSize.update { maxOf(it - delta, 0) }`); `kotlin.concurrent.atomics.AtomicInt.fetchAndUpdate` is in the resolved stdlib 2.5.0 (inline, checked with `javap -p`).

**Impact:** Readability only: both loops are correct, and they are the last two of their kind in main code.

**Fix:** In `admit`, use `val before = inFlightCount.fetchAndUpdate { if (it < maxInFlight) it + 1 else it }`, then `if (before >= maxInFlight) return Admission.IN_FLIGHT_LIMIT`. In `reserveSession`, use `return sessionCount.fetchAndUpdate { if (it < settings.maxSessions) it + 1 else it } < settings.maxSessions`. This matches the `update { }` form July #38 adopted for `decrementBacklog`.

**Resolution:** Fixed in #783. ScrapeRequestManager.admit and DashboardServer.reserveSession use AtomicInt.fetchAndUpdate in place of their compare-and-set loops.

---

### 71. ✅ `BaseOptions.dynamicParams` exposes a `MutableMap` on a public API type

**Severity:** low · **Kind:** idiom · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/common/BaseOptions.kt:353-360, 875-882`
- `src/main/kotlin/io/prometheus/common/dashboard/CommonSettings.kt:58`

**Problem:**
`@DynamicParameter(names = ["-D"]) var dynamicParams = mutableMapOf<String, String>() private set` is part of `BaseOptions`, one of the documented public types. The `private set` stops reassignment but not `options.dynamicParams["proxy.x"] = "y"` or `.clear()`, which an embedder can call after the config was built (875-882 reads it once, in `readConfig`), so the change silently does nothing except alter the dashboard's "Overrides (-D)" row (CommonSettings.kt:58). JCommander 3.0 doesn't need the mutable type: `WrappedParameter.callPut` reflectively calls `put` on the field's current object, found by `getMethod("put", Object, Object)` on the field's declared type, which `java.util.Map` satisfies.

**Impact:** API wart only; no misbehavior unless a caller mutates it, and then only a stale dashboard row.

**Fix:** `@DynamicParameter(names = ["-D"], description = "Dynamic property assignment") private val dynamicParamsMap = LinkedHashMap<String, String>()` and `val dynamicParams: Map<String, String> get() = dynamicParamsMap`, with `readConfig` reading `dynamicParamsMap`. The getter's JVM signature is unchanged, so the change is binary compatible; only Kotlin callers that mutate the map stop compiling.

**Resolution:** Fixed in #779. The -D map is now a private LinkedHashMap field (dynamicParamsMap) carrying @DynamicParameter, and the public `val dynamicParams: Map<String, String>` getter returns it. The field is a private var rather than the review's private val, because JCommander 3.0 refuses a final field. javap shows the same getDynamicParams()Ljava/util/Map; in the 4.10.0 jar and after the change.

---

### 72. ✅ What a pushed frame keeps for the next push is typed `Any?` and recovered with `as?` at each layer

**Severity:** low · **Kind:** idiom · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/common/dashboard/DashboardServer.kt:156-159, 262, 371`
- `src/main/kotlin/io/prometheus/proxy/dashboard/ProxyDashboardService.kt:151, 297-316, 332-336`
- `src/main/kotlin/io/prometheus/agent/dashboard/AgentDashboardService.kt:98`
- `src/main/kotlin/io/prometheus/agent/dashboard/AgentDashboardHtml.kt:103-106, 300-310`
- `src/main/kotlin/io/prometheus/proxy/dashboard/RelayPages.kt:121-125, 216-227`

**Problem:**
`DashboardFrame(val text: String, val sent: Any? = null)`, `DashboardSite.frame(..., sent: Any?, ...)`, and `Session.sent: Any?` carry each site's memo untyped. The proxy's site compares `shown != sent` across whatever `shownRegion(...): Any?` returned (`PathTableShown`, `ActivityTable`, `SettingsShown`, or null); the agent's wraps it as `data class AgentFrameSent(val shown: Any?, val pathList: String?)` and unwraps with `sent as? AgentFrameSent`; relayed pages use `sent as? RelaySent` holding `val agent: Any?`. Three nested levels of `Any?`, each read back by cast.

**Impact:** No defect today, and a wrong type fails safe (the `as?` gives null and the frame sends everything); but the compiler can't check that a site reads back what it stored, and a mismatch would show only as every push resending every region, the cost the memo exists to avoid.

**Fix:** Type the two inner layers, which needs no change to `DashboardServer`. Add `internal sealed interface RegionShown` in common.dashboard, implemented by `ActivityTable` and `SettingsShown`, which share that package. Type `AgentFrameSent.shown` and `ProxyDashboardService.shownRegion` as `RegionShown?`, and `RelaySent.agent` as `AgentFrameSent?`. For the outer layer, give `DashboardSite` and `DashboardServer` a memo type parameter (`DashboardSite<V, S, M : Any>`, `DashboardFrame<M>`, `Session.sent: M?`). The agent's `M` is `AgentFrameSent`, and the proxy's is a sealed interface in proxy.dashboard whose subtypes wrap a `PathTableShown`, a `RegionShown`, or a `RelaySent`, since a sealed interface can't list classes of other packages.

**Resolution:** Fixed in #783. DashboardSite, DashboardServer, Session, and DashboardFrame take a memo type parameter. The agent's memo is AgentFrameSent, holding a RegionShown, a new sealed interface ActivityTable and SettingsShown implement, and the proxy's a sealed ProxyFrameSent (PathTable, Region, or RelaySent), so no layer casts Any?.

---

## 🧪 Tests

### 73. ✅ `AgentTest`'s `currentCacheSize` thread check asserts on another thread, so its failure is lost

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/test/kotlin/io/prometheus/agent/AgentTest.kt:705-718`

**Problem:**
"httpClientCache.currentCacheSize should not require coroutine context" asserts inside a raw thread: `val thread = Thread { val size = agent.agentHttpService.httpClientCache.currentCacheSize(); size shouldBe 0 }; thread.start(); thread.join(5000); thread.isAlive.shouldBeFalse()`. An `AssertionError` or any other exception thrown in that lambda ends the thread and goes to its uncaught-exception handler. The test then checks only that the thread is no longer alive. Trigger: `currentCacheSize()` returns 1, or throws because it needs a coroutine context. The thread dies at once and the test passes.

**Impact:** The test can't fail on the value it checks, and its wrong-value or throw failures show only as a stack trace in the test log. The test before it covers the value on the test thread, so what's lost is small. The thread test adds only a hang check, and it can't catch Bug #12's regression either, since nothing holds the cache's mutex while it runs.

**Fix:** Return the value to the test thread and assert it there, for example `val size = CompletableFuture.supplyAsync({ cache.currentCacheSize() }, executor).get(5, SECONDS); size shouldBe 0`, or capture an `AtomicReference<Result<Int>>` and call `getOrThrow()` after `join`. Or delete the test: the one before it asserts the value, and the compiler rules out a suspend read.

**Resolution:** Fixed in #784. The thread check reads currentCacheSize() on another thread while the test holds the cache's mutex, and asserts the value on the test thread through CompletableFuture.get with a timeout, so it now guards Bug #12.

---

### 74. ✅ Several specs test local copies of a pattern or stdlib primitives instead of the production code they name

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/test/kotlin/io/prometheus/agent/AgentTest.kt:747-835`
- `src/test/kotlin/io/prometheus/agent/AgentGrpcServiceTest.kt:360-428, 2052-2114`
- `src/test/kotlin/io/prometheus/agent/AgentConnectionContextTest.kt:415-446`
- `src/test/kotlin/io/prometheus/proxy/RecentReqsSynchronizationTest.kt:1-62`
- `src/test/kotlin/io/prometheus/proxy/ProxyTest.kt:796-801`
- `src/test/kotlin/io/prometheus/harness/NettyTestWithAdminMetricsTest.kt:117-133`
- `src/test/kotlin/io/prometheus/proxy/ScrapeDispatchTest.kt:302-319`

**Problem:**
These tests exercise a local `AtomicInt`, `Channel`, `EvictingQueue`, or `AtomicBoolean` and assert on it, not on the production code their names cite.

- `AgentTest`'s backlog tests (747-835) re-enact `Agent`'s backlog bookkeeping on local atomics or with bare `+=`/`-=` on `agent.scrapeRequestBacklogSize`. "store(0) during in-flight decrements would produce negative counter" (786) asserts that a local counter reaches -3, and its comment calls `store(0)` "the previous bug". Yet `connectToProxy` still calls `scrapeRequestBacklogSize.store(0)` (Agent.kt:455), safely, because the connection's scope has ended every earlier scrape by then.
- `AgentGrpcServiceTest`'s two "backlog counter ..." tests (360, 395) say in their comment that they don't touch the agent.
- Its "Bug #6 (channel close): producer-side close ..." pair (2052, 2083) checks that `Channel.close()` ends `consumeAsFlow()`, which is kotlinx.coroutines' contract.
- `AgentConnectionContextTest`'s "Bug #7: a counter kept in a try/finally ..." (415) asserts on a local `AtomicInt`. The production behavior it touches, a send after `close()` that doesn't throw, is already covered at 388-412.
- `RecentReqsSynchronizationTest` checks a local `EvictingQueue` under `synchronized`, not the proxy's `recentReqs` writer (`logActivity`, Proxy.kt:677-681) or the `/debug` reader (Proxy.kt:401-407).
- `ProxyTest`'s "logActivity should add timestamped entry without error" asserts nothing. `NettyTestWithAdminMetricsTest` checks only that `/debug`'s body is over 100 characters.
- `ScrapeDispatchTest`'s "authHeaderWithoutTlsWarned should be a single-fire AtomicBoolean" (302) reflects out the private field and calls `AtomicBoolean.compareAndSet` on it twice.

Trigger: drop the `synchronized(recentReqs)` from `logActivity` or from the `/debug` servlet, or stop `logActivity` adding entries. Every test above still passes. The backlog and channel-close cases are guarded elsewhere: `AgentBacklogDriftTest`, `AgentConnectionContextLincheckTest`, the `processScrapeRequests` tests (AgentTest.kt:1020-1140), and AgentGrpcServiceTest.kt:2116. ScrapeDispatchTest.kt:1579-1599 tests the warning.

**Impact:** These tests, and their `docs/TESTING.md` entries, read as regression tests for Bugs #6 and #7, the backlog drift, and the recent-requests race, but none of them guards the production code. For the backlog, Bug #6's close, and the auth warning, other specs do the guarding, so these tests are dead weight with misleading names. The proxy's `recentReqs` writer and `/debug` reader have no real test, so a regression there passes CI.

**Fix:** Delete the tests that model the code: AgentTest.kt:747-835, AgentGrpcServiceTest.kt:360-428 and 2052-2114, AgentConnectionContextTest.kt:415-446, and ScrapeDispatchTest.kt:302-319. Fix the misleading `store(0)` comments as you go. Replace `RecentReqsSynchronizationTest` and the empty `logActivity` test with a `ProxyTest` that calls `logActivity` and reads the `/debug` servlet's text for the entry, newest first. Update `docs/TESTING.md`'s entries to match.

**Resolution:** Fixed in #784. The tests that modelled the code are deleted, each guarded by a real spec: the backlog models by AgentBacklogDriftTest and AgentTest's processScrapeRequests cases, the channel-close pair by AgentGrpcServiceTest's closed-context case (whose writers now read their flows to the end, so only the producer's close ends the call), the Bug #7 counter by AgentConnectionContextTest's closed-channel cases, and the single-fire AtomicBoolean by ScrapeDispatchTest's warn-once case. RecentReqsSynchronizationTest and the empty logActivity test are replaced by ProxyTest cases that read the real /debug servlet, and NettyTestWithAdminMetricsTest's /debug check requires each page's heading.

---

### 75. ✅ `DataClassTest`'s metrics-config checks read back the helper's own fixed arguments

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/test/kotlin/io/prometheus/misc/DataClassTest.kt:27, 31, 83-91, 212-217`

**Problem:**
The helpers pass the enabled flag, port, and host as literals: `private fun agentMetrics(setting: String) = newMetricsConfig(true, 555, "0.0.0.0", configVals(setting).agent.metrics)` and `proxyMetrics(...) = newMetricsConfig(true, 666, ...)`. "agent metrics config should parse all fields correctly" then asserts `agentMetrics("agent.metrics.enabled=true").also { it.enabled.shouldBeTrue() }` and `agentMetrics("agent.metrics.hostname=testval").also { it.port shouldBe 555 }`; the proxy test does the same with `proxyMetrics("proxy.metrics.enabled=true")...enabled.shouldBeTrue()`. Each asserted value is the helper's literal, not anything parsed from the setting. `agent.metrics.hostname` isn't even a key: config.conf names it `host` (lines 96 and 254), and `ConfigFileKeysTest` checks `-D` keys, not this raw setting string. Trigger: break `ConfigVals`' reading of `agent.metrics.enabled` or `port`, or `newMetricsConfig`'s use of them. Both checks still pass.

**Impact:** The "parse all fields" tests don't cover the enabled flag, port, or host they appear to, the settings that decide whether and where a metrics endpoint listens.

**Fix:** Build the config from the parsed values, as the admin cases in the same spec do: `configVals("agent.metrics.enabled=true").agent.metrics.let { newMetricsConfig(it.enabled, it.port, it.host, it) }`, and assert `enabled`, `port`, and `host`, using the real `host` key. Alternatively, assert `AgentOptions` / `ProxyOptions`' `metricsConfig` built from `-Dagent.metrics.port=...`.

**Resolution:** Fixed in #784. DataClassTest builds each admin and metrics config from the enabled flag, port, and host the setting parses to, and checks all three, using the real host key.

---

### 76. ✅ `TestUtils.stopAll`'s child `CoroutineExceptionHandler` never runs, and one failing stop cancels the others

**Severity:** low · **Kind:** correctness · **Confidence:** plausible

**Where:**
- `src/test/kotlin/io/prometheus/harness/support/TestUtils.kt:108-115`
- `src/test/kotlin/io/prometheus/harness/support/HarnessSetup.kt:52-54`
- `src/test/kotlin/io/prometheus/harness/support/HarnessTests.kt:269, 300, 323, 360`
- `src/test/kotlin/io/prometheus/harness/support/BasicHarnessTests.kt:101, 121`
- `src/test/kotlin/io/prometheus/harness/TlsMutualAuthRejectionTest.kt:87`

**Problem:**
`stopAll` runs `coroutineScope { for (service in services.filter { it.isRunning }) launch(Dispatchers.IO + exceptionHandler(logger)) { service.stopSync() } }`. A `CoroutineExceptionHandler` runs only on a root coroutine. On a child of `coroutineScope`, `withTimeout`, or `withContext`, kotlinx.coroutines sends the exception to the parent, so `exceptionHandler(logger)` is dead at all eight listed sites, and it reads as if failures were logged and swallowed. They aren't: a `stopSync()` that throws (Guava's `IllegalStateException` for a service that fails while stopping, or a `TimeoutException` at 30 seconds) cancels the scope, which rethrows it once the other stops finish. `HarnessSetup`'s `catch (e: Throwable) { runBlocking { TestUtils.stopAll(...) }; throw e }` then throws the stop's exception in place of the setup failure `e`. `TlsMutualAuthRejectionTest`'s `finally` likewise replaces the test's own failure. A sibling whose launch hasn't been dispatched yet when the scope is cancelled skips its `stopSync()`. A sibling already stopping finishes, so that skip needs a stop to throw within moments of launch.

**Impact:** In a harness run where a service also fails to stop, the report shows the stop's exception, not the setup or assertion failure that caused the run to fail. The dead handlers make the code look as if stop failures are logged, when they actually propagate.

**Fix:** Stop every service whatever another stop does. In `stopAll`, wrap each `stopSync()` in `runCatching` inside its `launch`, collect the failures, and after the scope throws the first with the rest added as suppressed. In `HarnessSetup`'s catch and `TlsMutualAuthRejectionTest`'s `finally`, run the stop inside `runCatching { ... }.onFailure(e::addSuppressed)` (or log it) so the original failure is the one thrown. Remove `exceptionHandler(logger)` from the child launches, where it never runs, and delete `exceptionHandler` if no root-scope use remains.

**Resolution:** Fixed in #784. TestUtils.stopAll stops every service whatever another stop does, even for a cancelled caller, and throws the first failure with the rest suppressed. A new withTeardown runs each harness spec's teardown so a failed stop is suppressed in the test's own failure; HarnessSetup's catch does the same, and the dead exceptionHandler is gone. StopAllTest covers both without binding ports.

---

### 77. ✅ `AgentGrpcServiceTest`'s "Bug #6 ... should crash" pins a crash as the expected result and leaks the service's channel

**Severity:** low · **Kind:** idiom · **Confidence:** confirmed

**Where:**
- `src/test/kotlin/io/prometheus/agent/AgentGrpcServiceTest.kt:2005-2024`
- `src/main/kotlin/io/prometheus/agent/AgentGrpcService.kt:357-366`

**Problem:**
"Bug #6: simulated stale grpcStarted=true with null channel should crash" sets the `lateinit` `channel` to null by reflection (`channelField.set(service, null)`). It then requires `shouldThrow<UninitializedPropertyAccessException> { service.shutDown() }`, asserting that `shutDownChannelLocked()` (`if (grpcStarted) { channel.shutdownNow() ...`) crashes on a state that construction can't produce. It doesn't test the Bug #6 fix, which sets `grpcStarted = true` (AgentGrpcService.kt:441) only after `channel = channel(...)`. Because the test makes the broken state itself, moving the flag back above the assignment leaves it passing. A defensive `if (grpcStarted && ::channel.isInitialized)` would fail it. The channel built in `init` is unreachable afterwards and never shut down, the only such leak in the spec. When it's garbage collected, gRPC's `ManagedChannelOrphanWrapper` logs a SEVERE "was garbage collected without being shut down" the next time any channel is built, in whichever later spec that happens.

**Impact:** The test guards nothing in production and would report a defensive fix to the shutdown path as a regression. The leaked channel can put a misleading SEVERE line in another spec's output.

**Fix:** Delete the test. "grpcStarted should be true, with the channel initialized, after construction" (2172-) already checks the invariant. If you keep it, save the real channel in a local before setting the field to null, and shut that channel down in a `finally`.

**Resolution:** Fixed in #784. The test is deleted with the channel it leaked. The remaining Bug #6 cases check the state after construction, and their comment says why the order can't be observed without forging an instance.

---

### 78. ✅ `agent/AgentContextTest`'s hashCode check runs nothing, and the spec duplicates `proxy/AgentContextTest`

**Severity:** low · **Kind:** idiom · **Confidence:** confirmed

**Where:**
- `src/test/kotlin/io/prometheus/agent/AgentContextTest.kt:257-266`
- `src/test/kotlin/io/prometheus/proxy/AgentContextTest.kt:586-603`

**Problem:**
"hashCode should be consistent with equals" builds `AgentContext("192.168.1.1")` and `AgentContext("192.168.1.2")` and asserts only `if (context1 == context2) { context1.hashCode() shouldBe context2.hashCode() }`. Every context gets a fresh id from `AGENT_ID_GENERATOR.incrementAndFetch()` (AgentContext.kt:64), and `equals` compares ids (364-371), so the branch never runs and the test asserts nothing. The spec sits in package `io.prometheus.agent` but tests the proxy's `io.prometheus.proxy.AgentContext`. `proxy/AgentContextTest` covers the same equality properly at 586-603, giving a second context the first's id by reflection. `docs/TESTING.md` lists both specs. Trigger: make `hashCode` return a constant or a random value, and this test still passes.

**Impact:** The test claims to cover the equals/hashCode contract and doesn't. The misplaced duplicate spec means a reader looking for the proxy's context tests finds two, one of them weaker.

**Fix:** Delete the vacuous test, since proxy/AgentContextTest.kt:586-597 asserts the contract. Move any case in `agent/AgentContextTest` that the proxy spec lacks into `proxy/AgentContextTest`, delete the agent-package spec, and remove its entry in `docs/TESTING.md`.

**Resolution:** Fixed in #784. agent/AgentContextTest is deleted, its vacuous hashCode check with it; proxy/AgentContextTest's equality case asserts the contract, and the two cases it lacked (rising numeric agentIds, requests read in order) moved there.

---

## ✅ Checked and Clean

These were traced and hold. Later reviews can treat them as a baseline, and recheck them only where the code changes.

### Proxy

- **Path accounting.** Every `countPaths` call is made under `pathMap`. Each charge is kept in `PathTarget.bytes` and given back from that field, so no charge drifts. `PathCounts` keeps the counted identity until its count reaches 0. The `PathEntries` index changes only through `store`.
- **Scrape ownership.** Results, headers, chunks, and summaries are each checked on the object they act on. Chunk transfers belong to the stream that opened them.
- **Admission.** `admit` and `released` claim the global slot, then the identity's, and give each back exactly once. `ResultBytes` can't drift.
- **Auth.** `globMatches` runs in linear time. Tokens are compared as SHA-256 digests with `isEqual`.
- **Keepalives.** They are gated where the other side has to say it takes them, and every wait goes through `receiveCatchingWithin`.
- **Scrape responses.** `ScrapeDispatch`'s status mapping, its filtering of exposition parameters, its `# EOF` merging, its timeouts, and service discovery's cached response all hold.
- **Locks.** Under `pathMap` the proxy takes only leaf monitors. No inversion was found.

### Relay

- **Sizing.** `RelayDiffer`'s message sizing keeps each update under `MAX_MESSAGE_BYTES`.
- **State.** `RelayCopy`'s state machine never refuses an honest agent's sequence.
- **Totals.** Budget totals are summed from the copies under the lock, so they can't drift.
- **Snapshots.** The lazy snapshot from #712 can't go stale.

### Agent

- **Clients.** `HttpClientCache`'s LRU, its in-use counting, and its release in `NonCancellable` all hold.
- **Connections.** Retried 503s and redirected 302s leave no socket open, reproduced over 50 scrapes each.
- **Failover.** Discovery's run loop never runs twice at once, and `EndpointFailover` matches `AgentFailover.tla`.

### Embedding

- `AgentLifecycle`'s state machine, `stopWithin`'s handoff, and the starter's `SmartLifecycle` stop all hold.
- `REFUSED_IN_PATH` agrees with `AgentValues.pathProblem`.
- The `tls` property works on all three surfaces.
- The November 26 embedding fixes (#21 to #27) hold.

### Common and Dashboards

- **Common helpers.** `KeyedThrottle`, `receiveCatchingWithin`, `NonFatal`, `Teardown`, `SharedCollectors`, `ShownThrowable`, `AgentValues`, `sanitizeUrl`, `parseHostPort`, `ScrapeTracing`, `TlsMaterial`'s context builds, and `SettingsSchema` all hold.
- **Dashboard servers.** `LoginLimiter`, `TrustedProxies` (the rightmost untrusted address, CIDR masks), `StaticAsset`, and `SessionOutbox` hold, and `SecurityHeaders` and `Framing` match the rules file. CIO's `remoteAddress` does no reverse lookup.

### Kotlin Idioms the Code Already Follows

- **Null safety.** There is no `!!` in main code.
- **Standard types.** `kotlin.time` is used throughout, with no `java.time.Instant`. `kotlin.concurrent.atomics` is the only atomics package.
- **Resources.** Every stream is closed with `use {}`.
- **Constants.** `Regex` instances are hoisted out of functions, and constants are `const`.
- **Builders and parsing.** Lists and strings are built with `buildList` and `buildString`. Enums are parsed with `entries.firstOrNull`.
- **Formats.** `Locale.ROOT` is used wherever a format depends on the locale. This was checked under ar-SA, fa-IR, hi-IN, th-TH, and de-DE.
- **Catches.** Every generic catch rethrows cancellation, or says why it doesn't.
- **Coroutines.** Every `CoroutineScope` is cancelled on close, and there is no `GlobalScope`. `runBlocking` appears only at lifecycle boundaries.
- **Java interop.** `@JvmStatic` and `@JvmOverloads` appear only on the public API.

### Tests

- **Assertions.** No `shouldThrow` sits inside `assertSoftly`.
- **Mocks.** Every `mockkObject`, `mockkStatic`, and `mockkConstructor` is unmocked in a `finally`.
- **Lincheck.** Every Lincheck spec is tagged, and none uses MockK.
- **Global state.** System properties and Logback levels are restored after each change.
- **Resources.** The harness specs close their HTTP clients in a `finally`.

### Considered, Not Reported

Reviewers raised these leads but didn't verify them, or judged them too small. They are worth a look when their code next changes.

- **A hostile proxy's `stream_keepalive_millis = 1`** would have the agent send a keepalive every millisecond on idle streams, since `AgentGrpcService.registerAgent` sets no floor. Not traced end to end.
- **`ProxyMetrics.pathRegistered`** moves a path's series bytes to a new identity with an unchecked `add`. A takeover can therefore put that identity past `maxPathMBytesPerIdentity` by one path's series, about 36 KiB. Two tracks raised this.
- **`AgentContext.readScrapeRequest` can lose a notifier signal** if a select is cancelled after taking it, leaving the stream one request behind. The stock agent can't reach this. A third-party agent that reads one connection's requests on two streams could.
- **The proxy's response streams catch with `runCatchingCancellable`,** so an `OutOfMemoryError` there ends the stream quietly. AGENTS.md's `runCatchingNonFatal` rule covers only the agent.
- **An embedded agent with `agent.dashboard` on gets a JVM shutdown hook from Ktor** for its dashboard server. AGENTS.md says an embedded agent registers none, but that line means common-utils' hook. The effect is harmless: the dashboard stops early.
- **A repeated `registerAgent` on one connection** logs INFO "Connected to" and rebuilds service discovery's response each time.
- **`MetricBuilders.sampledGauge` throws for a sampler that reports one label set twice,** which fails the default registry's whole scrape. No caller does that today.

Documentation drift noticed in passing:

- `AGENTS.md` still names `AgentRelayRegistry`'s `recount` and `dropCopy`, which no longer exist, as the December 4 audit noted. The totals are summed from the copies.
- `AgentConnectionContext`'s KDoc calls the results channel unbounded. It has been bounded at 8 since #708.
- The starter's `path` Javadoc and the Spring Boot Starter page's table don't list the characters #725 added to `REFUSED_IN_PATH`.
- The agent configuration page says filters match like `metric_relabel_configs`. Fix that with #25.

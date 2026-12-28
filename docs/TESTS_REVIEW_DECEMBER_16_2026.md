# Prometheus-Proxy Test Suite Review — December 16, 2026

**Status:** 72 findings: 71 fixed, 1 won't fix (10 high, 48 medium, 14 low). Three are product issues the review turned up
(#11, #59, #60), and one is documentation drift (#61); the rest are tests that wouldn't catch the regression they're
named for, or behavior no test asserts.

**Progress:** fixed #59 and #61 in #765, step 1 of the plan; #2, #21, #60, and #62, and part of #70, in #789, step 2;
#11 in #774, step 8 of the December 16 code review (`docs/archive/CODE_REVIEW_DECEMBER_16_2026.md`), whose #46 is the same
defect; #47 in #784, step 18 of the December 16 code review; #8, #9, #13, #25, #26, #27, and #64 in #790, step 4; #1,
#12, #20, #23, #24, #30, and #63 in #791, step 3; #4, #7, #28, #34, #35, #36, #58, and #67 in #792, step 6, #58 and #67
with #784; #45, #46, #48, #49, #50, and #65 in #793, step 5, #65 with #784, and the proxy half of #38; #10, #17, #18,
#37, and #68 in #794, step 8, #68 with #784, and the agent half of #38; #5, #6, #16, #29, #31, #32, #33, and #66 in
#795, step 7; #55, #56, and #57 in #796, step 11, and part of #72; #19, #22, #39, #40, #41, #42, #43, #44, and #69 in
#797, step 9; #3, #14, #15, #51, #52, #53, and #54 in #798, step 10, and part of #71; #70 in #799, with what #5 and
#40 left; and the rest of #71 in #801.

**Date:** 2026-12-16

**Scope:** `develop` at `624fc1a2`. The root project's 295 test files (86,215 lines) and the subprojects' 18 (2,805
lines), read against the 154 main files (35,206 lines) they exercise. Two questions for each test: would it fail if the
behavior it's named for broke, and what behavior does no test assert? A fresh Kover run backs the second. Test files
are named without their directories, each name being unique, but for `AgentContextTest.kt` and
`AgentContextManagerTest.kt`, which `agent/` and `proxy/` both hold and are named with theirs. Main files are named the
same way, from `src/main/kotlin/io/prometheus/` unless they start at the repository root.

---

## 📋 Summary

✅ = fixed · ➖ = won't fix · ⬜ = open · 🐞 = product issue · 📄 = documentation

| #  | Finding | Kind | Area | Severity | Status |
|----|---------|------|------|----------|--------|
| 1  | A scrape whose request the agent's stream drops mid-send waits out the whole timeout, and nothing tests the prompt failure | Gap | Proxy gRPC | high | ✅ |
| 2  | A login `next` with a tab, newline, or space, or past 2,048 characters, is never tested, though a tab is what turns it into an off-site redirect | Gap | Dashboard | high | ✅ |
| 3  | No test has the agent refuse a proxy certificate it shouldn't trust | Gap | Agent TLS | high | ✅ |
| 4  | The agent's token header with the transport filter disabled, behind nginx, is never tested | Gap | Agent gRPC | high | ✅ |
| 5  | The retry-bound test passes without retrying: a MockK chained stub zeroes the agent's options | Weak test | Agent HTTP | high | ✅ |
| 6  | The same-origin redirect check is tested on the port alone, never the host or scheme | Gap | Agent HTTP | high | ✅ |
| 7  | A reclaim that fails in transport, with no answer from the proxy, is never tested | Gap | Agent paths | high | ✅ |
| 8  | A consolidated join giving back the gone agents' path bytes is never asserted | Gap | Proxy registry | high | ✅ |
| 9  | Nothing in CI checks that path counts and bytes stay in step with the path map | Gap | Proxy registry | high | ✅ |
| 10 | No test checks that an embedded start runs the runtime-library check | Gap | Embedded agent | high | ✅ |
| 11 | 🐞 An empty `PROXY_HOSTNAME` overrides the configured proxy and fails startup, while `namesProxy()` reads it as unset | Bug | Agent options | medium | ✅ |
| 12 | Two "happy path" chunked-response tests run the refusal path through a relaxed mock | Weak test | Proxy gRPC | medium | ✅ |
| 13 | The path manager spec's mock-context helper answers `isValid()` and `isNotValid()` both false | Weak test | Proxy registry | medium | ✅ |
| 14 | CI's MINI harness profile never has two scrapes or registrations in flight at once | Weak test | Harness | medium | ✅ |
| 15 | No end-to-end test loses an agent with scrapes in flight | Gap | Harness | medium | ✅ |
| 16 | The Bug #11 header tests never call `AgentHttpService` | Weak test | Agent HTTP | medium | ✅ |
| 17 | A JVM `Error` from registering the agent or its paths isn't tested to stop the agent | Gap | Agent | medium | ✅ |
| 18 | Three of `Agent`'s connection-ending paths never run in a test | Gap | Agent | medium | ✅ |
| 19 | The relay's header shrinking, and its last-resort cut of a row, never run in a test | Gap | Agent relay | medium | ✅ |
| 20 | Mutual TLS with a client certificate from another CA is never tested | Gap | Proxy TLS | medium | ✅ |
| 21 | No test sends the dashboard a `Forwarded` header | Gap | Dashboard | medium | ✅ |
| 22 | No relayed page is rendered with a hostile agent name | Gap | Relay pages | medium | ✅ |
| 23 | Four WARN throttles an agent can trigger are untested | Gap | Proxy gRPC | medium | ✅ |
| 24 | The configured `maxZippedContentSizeMBytes` never reaches a transfer in a test | Gap | Proxy gRPC | medium | ✅ |
| 25 | A scrape's identity, captured at its start, isn't tested against a mid-scrape identity change | Gap | Proxy budgets | medium | ✅ |
| 26 | The counted-identity test checks path counts, not path bytes | Gap | Proxy budgets | medium | ✅ |
| 27 | The path manager's Lincheck spec never puts two agents on a consolidated path, nor checks bytes | Weak test | Proxy registry | medium | ✅ |
| 28 | The agent path manager's Lincheck spec doesn't race path notices or the reclaim | Weak test | Agent paths | medium | ✅ |
| 29 | The client cache's Lincheck check for a close during use has a nanosecond window | Weak test | Agent HTTP | medium | ✅ |
| 30 | Two `verify(exactly = 0)` calls can never fail: an omitted default argument matches exactly | Weak test | Proxy gRPC | medium | ✅ |
| 31 | A failed, timed-out, or refused scrape giving back its cached HTTP client is untested | Gap | Agent HTTP | medium | ✅ |
| 32 | A metrics source that swallows the size cap's exception is untested | Gap | Agent HTTP | medium | ✅ |
| 33 | The `unsuccessful` scrape outcome is never asserted | Gap | Agent HTTP | medium | ✅ |
| 34 | A keepalive kept out of the scrape backlog is untested | Gap | Agent gRPC | medium | ✅ |
| 35 | Failover's order, the endpoint moved before the channel is rebuilt, is unchecked | Weak test | Agent gRPC | medium | ✅ |
| 36 | The agent channel's gRPC keepalive options are never checked | Weak test | Agent gRPC | medium | ✅ |
| 37 | The daemon flag of the stop thread a handle abandons is untested | Gap | Embedded agent | medium | ✅ |
| 38 | Tests assert absolute values on collectors the whole JVM shares | Weak test | Metrics | medium | ✅ |
| 39 | The dashboard script specs check source text, never behavior | Weak test | Dashboard scripts | medium | ✅ |
| 40 | `indexOf` ordering checks pass when the call they order is missing | Weak test | Dashboard scripts | medium | ✅ |
| 41 | A changed row at a relay copy's path cap is untested | Gap | Proxy relay | medium | ✅ |
| 42 | `RelayFootprint`'s allowances have no tripwire for a held class gaining a field | Gap | Proxy relay | medium | ✅ |
| 43 | The relayed Scrape now's cooldown is never tested across two launches | Gap | Relay pages | medium | ✅ |
| 44 | "Every live region" is checked for one region | Weak test | Dashboard | medium | ✅ |
| 45 | The service discovery endpoint's test asserts only that the body has brackets | Weak test | Proxy HTTP | medium | ✅ |
| 46 | Option precedence is tested for CLI flags alone | Gap | Options | medium | ✅ |
| 47 | `RecentReqsSynchronizationTest` can't catch the bug it's named for | Weak test | Proxy | medium | ✅ |
| 48 | The event bus test of a disconnect never removes an agent | Weak test | Proxy | medium | ✅ |
| 49 | Size limits aren't tested at their exact boundary for gzip and content-type tokens | Gap | Proxy HTTP | medium | ✅ |
| 50 | Service discovery is never tested with a consolidated path | Gap | Proxy HTTP | medium | ✅ |
| 51 | No end-to-end test of a consolidated path with one member down | Gap | Harness | medium | ✅ |
| 52 | No test runs a released agent against the checkout's proxy | Gap | Containers | medium | ✅ |
| 53 | Failover is tested only from a primary that stops cleanly | Gap | Harness | medium | ✅ |
| 54 | The container test of a passed-through 404 passes for an unregistered path | Weak test | Containers | medium | ✅ |
| 55 | The Spring Boot and Ktor pages' settings tables are checked by nothing | Gap | Docs checks | medium | ✅ |
| 56 | The release check sees only the files already on its list | Gap | Release checks | medium | ✅ |
| 57 | The starter's stop is tested only through `toString()` and the bean's own flags | Gap | Spring Boot starter | medium | ✅ |
| 58 | `agent/AgentContextTest.kt` and `agent/AgentContextManagerTest.kt` are weaker copies of the proxy's specs | Weak test | Agent | medium | ✅ |
| 59 | 🐞 The starter refuses to start with a blank dashboard username, which the Ktor plugin reads as `admin` | Bug | Spring Boot starter | low | ✅ |
| 60 | 🐞 A login's `next` with `%2e%2e` segments lands outside the dashboard's base | Bug | Dashboard | low | ✅ |
| 61 | 📄 `AGENTS.md` names `recount` and `dropCopy`, which no longer exist | Docs | Agent screens | low | ✅ |
| 62 | A dashboard socket whose write fails ending its session is untested | Gap | Dashboard | low | ✅ |
| 63 | Proxy gRPC, auth, and chunking: smaller gaps and weak tests | Mixed | Proxy gRPC | low | ✅ |
| 64 | Proxy registry and budgets: smaller gaps and weak tests | Mixed | Proxy registry | low | ✅ |
| 65 | Proxy HTTP, options, and metrics: smaller gaps and tests that can't fail | Mixed | Proxy HTTP | low | ✅ |
| 66 | Agent scraping and HTTP: smaller gaps and weak tests | Mixed | Agent HTTP | low | ✅ |
| 67 | Agent gRPC and paths: smaller gaps and weak tests | Mixed | Agent gRPC | low | ✅ |
| 68 | Agent lifecycle and embedding: smaller gaps and filler | Mixed | Agent | low | ✅ |
| 69 | Dashboard pages and relay: smaller gaps and loose assertions | Mixed | Relay pages | low | ✅ |
| 70 | `common` and `common/dashboard`: smaller gaps and weak tests | Mixed | Common | low | ✅ |
| 71 | Harness and containers: smaller gaps and cleanup on failure | Mixed | Harness | low | ✅ |
| 72 | `misc/` checks and the subprojects: smaller gaps and fragile parsers | Mixed | Docs checks | low | ➖ |

---

## 🧭 Headline

The suite is in good shape. 3,955 tests ran with none failing. Kover measures 99.1% of lines and 92.5% of branches,
and most tests are named after a past bug and reproduce it. Clocks are injected (`TestTimeSource`), so only 17
`Thread.sleep` calls remain in 86,000 lines. Limits are pinned at their exact boundary, and hostile input is sent over
raw sockets. Every spec but the starter's JUnit ones is a `StringSpec` with an `init {}` block, and every Lincheck spec
keeps MockK out and checks through `@Validate`.

What the review found falls into four groups:

- **Three product issues.** An empty `PROXY_HOSTNAME` stops an agent from starting even when a proxy is configured
  (#11), and the starter treats a blank dashboard username the same way (#59), so blank values aren't read
  consistently. `%2e%2e` gets a login's `next` past the base path, though only to another page of the same origin
  (#60).
- **Security behavior no test pins.**
  - The agent refusing an untrusted proxy certificate (#3).
  - The login redirect's tab case (#2).
  - The same-origin redirect's host check (#6).
  - The token header behind nginx (#4).
  - The `Forwarded` header (#21).
  - A hostile agent name on a relayed page (#22).
  - The cancelled send that should fail a scrape at once (#1).

  Each guard is in the code today. The risk is a later change undoing it with every test green.
- **Accounting checked by count, not by bytes.** The path budgets' bytes have three ways to leak that no test would
  notice (#8, #25, #26). Nothing in CI checks the path map's invariants (#9), and only the Lincheck spec, which CI
  leaves out, checks counts at all (#27).
- **Tests weaker than they look**, almost all through MockK's relaxed mocks:
  - A chained stub that replaces a configured mock (#5).
  - A relaxed answer standing in for `null` (#12).
  - A relaxed `false` for an unstubbed twin method (#13).
  - An omitted default argument that makes `verify` exact (#30).
  - A one-argument overload whose stub never applies (#67).

  Another hundred or so tests can't fail at all. Each is named in the low groups.

---

## 🔁 Recurring Patterns

These cut across areas. A fix that names its pattern in `docs/TESTING.md` would keep it from coming back.

1. **Relaxed-mock traps.** A relaxed MockK mock answers every unstubbed call, so a test can quietly run another path
   than the one its name gives. Five forms turned up:
   - `every { mock.child.x }` replaces a configured `child` with a fresh relaxed one (#5).
   - A relaxed `getChunkedContext` returns a mock, not `null` (#12).
   - `isValid()` is left `false` beside a stubbed `isNotValid()` (#13).
   - `verify` with an omitted default argument matches that default exactly (#30).
   - The one-argument overload of `writeResponsesToProxy` gets its default `Metadata()`, which never equals production's (#67).

   Stubbing through locals, real managers where the logic lives, and an assertion that the path named actually ran
   would each have caught one.
2. **The unit tested, the wiring not.** The pieces are tested, but nothing checks that production code connects them:
   - `RuntimeLibraries.requireSupported` but not `startEmbedded` calling it (#10).
   - The token interceptor but not its install with the filter off (#4).
   - `applyConnectionLimits` with literal flags but not the option (#63).
   - The keepalive options' values but not the channel builder (#36).
   - The SD JSON but not the route's content type (#45).
   - The `stop-timeout` property but not the starter's `stop()` (#57).
3. **Named for a bug, unable to catch it.** These tests build the bug's conditions themselves, or check a copy of the
   code:
   - #5, #16, and #47.
   - The `AgentTest` "Bug #5" set (#68).
   - The `AgentGrpcServiceTest` "Bug #6" test (#67).
   - "Finding 7" in `ProxyPathManagerTest` (#64).
   - The Lincheck copies of `readHeader` and `readChunk` (#63).
4. **Assertions that can't fail.** Examples:
   - `if (a == b)` with two different objects (#58).
   - `indexOf` returning -1 (#40).
   - `shouldBe EMPTY_INSTANCE` on an RPC that always returns it (#63).
   - `shouldNotBeNull` on non-null values.
   - Constants re-stated as literals.
   - A count asserted inside a raw `Thread` (#68).

   Roughly a hundred tests, about 2.5% of the suite, are of this kind (an estimate from the tracks' lists).
5. **A fixed delay deciding which path runs.** Few tests sleep. But in #65 (`ScrapeDispatchTest`), #67, #68, and #70, a
   `delay(…)` decides whether the test reaches the branch it names or an easier one beside it. It passes either way.
6. **Failure and recovery end to end.** The harness covers the paths where everything works over every transport. Its
   failure cases are thinner:
   - An agent lost mid-scrape (#15).
   - A consolidated path with one member down (#51).
   - A released agent against a new proxy (#52).
   - A primary that vanishes without closing its connections (#53).

---

## 🗺️ Plan: Order of Fixing

Eleven steps, one pull request each, grouped by the test files they touch, so the steps in a wave don't conflict but
for their `CHANGELOG.md` and `docs/TESTING.md` lines. Step 1 changes product behavior, so it goes first. The steps that
add tests follow, and those that also delete tests run last in their wave.

| Step | Pull request | Findings | Main files |
|------|--------------|----------|------------|
| 1  | Read a blank proxy or dashboard username as unset | #11, #59, #61 | `AgentOptions.kt`, `PrometheusProxyAgent.java`, `AGENTS.md`, their tests |
| 2  | Dashboard login and server | #2, #21, #60, #62, #70 | `DashboardServer.kt`, `common/dashboard/` tests |
| 3  | Proxy gRPC service | #1, #12, #20, #23, #24, #30, #63 | `ProxyServiceImplTest`, `TlsHandshakesTest`, `ProxyGrpcServiceTest` |
| 4  | Proxy registry and budgets | #8, #9, #13, #25, #26, #27, #64 | `ProxyPathManagerTest` and its Lincheck spec, `ScrapeRequest*Test` |
| 5  | Proxy HTTP, options, and metrics | #38 (proxy), #45–#50, #65 | `ProxyHttpRoutesTest`, `ProxyOptionsTest`, `ProxyTest`, `ProxyMetricsTest` |
| 6  | Agent gRPC and paths | #4, #7, #28, #34, #35, #36, #58, #67 | `AgentGrpcServiceTest`, `AgentPathManagerTest`, `EndpointFailoverTest` |
| 7  | Agent scraping and HTTP | #5, #6, #16, #29, #31, #32, #33, #66 | `AgentHttpServiceTest`, `HttpClientCache*Test`, `MetricsSourceTest` |
| 8  | Agent lifecycle and embedding | #10, #17, #18, #37, #38 (agent), #68 | `AgentTest`, `EmbeddedAgent*Test`, `StartIfConfiguredTest` |
| 9  | Relay and dashboard pages | #19, #22, #39–#44, #69 | `RelayDiffer`, `RelayCopyTest`, `RelayPagesTest`, the script specs |
| 10 | Harness and containers | #3, #14, #15, #51–#54, #71 | `harness/`, `containers/`, `HarnessConfig.kt` |
| 11 | Docs and release checks, and the subprojects | #55, #56, #57, #72 | `misc/`, `ktor-plugin/src/test`, `spring-boot-starter/src/test` |

### Parallel Waves

```
Wave 1   [1] blank values ──────────────────────────────┐
                                                        │
Wave 2   [2] dashboard   [3] proxy gRPC   [4] registry  │   independent: disjoint test files
         [5] proxy HTTP  [6] agent gRPC   [7] agent HTTP│
         [9] relay pages [10] harness                   │
                                                        ▼
Wave 3   [8] agent lifecycle   [11] docs checks + subprojects   (after 1: the same options and starter tests)
```

Merge one pull request at a time. Both branches' protection is strict, so each one after the first needs its branch
updated before it can merge. Step 9 adds a JavaScript runner (#39), so it's the one step that needs a tool decision
first: jsdom through Node, which CI's `build` job already has for `make js-check`, or the cached Playwright WebKit.

### Revised December 16: The Code Review's Fixes

The December 16 code review (`docs/archive/CODE_REVIEW_DECEMBER_16_2026.md`) started its own fixes as this plan's wave 2 did,
and its Wave A rewrites some of the code these tests cover. A test that only shares a file with its fixes goes ahead.
A test of code it's rewriting waits for that step to merge, so the test is written against the fixed code:

| Waits for the code review's | Findings here |
|-----------------------------|---------------|
| Steps 1 and 2 | Step 4, all of it: #8, #9, #13, #25, #26, #27, #64 |
| Step 3 | #45, #50 |
| Steps 1 and 3 | #65's `ScrapeDispatch` items: `missing_results`, and the fixed delays in `ScrapeDispatchTest` |
| Step 4 | #43, and #69's relayed scrape log and Scrape now race |
| Step 5 | #32, #33, and #66's registry source |
| Step 6 | #7, #28, and #67's stopping agent |
| Steps 7 and 8 | #70's missing config, the `BaseOptionsTest` `URI.toURL()` tests, and the `EnvVarsTest` items |
| Step 10 | #39, so the JavaScript runner's choice waits too |
| Step 11 | #41 |

Its step 18 fixes tests this review found too, so they're left to it:
- #47, all of it.
- #58's `agent/AgentContextTest` half; the `agent/AgentContextManagerTest` half stays in step 6.
- #65's `ScrapeDispatchTest:302` and `ProxyTest:796`.
- #67's "Bug #6" test, `AgentGrpcServiceTest:360-426` and `:2052-2114`, `AgentConnectionContextTest:415-444`, and
  `agent/AgentContextTest:184-220`.
- #68's "Bug #5" set and its raw `Thread`.
- #71's dead `CoroutineExceptionHandler`.

---

## 🔬 How This Review Was Done

**Coverage.** `./gradlew koverXmlReport koverHtmlReport koverLog` ran in a worktree of `develop` at `624fc1a2`.
`unitTest` ran 3,752 tests and skipped 19: the 16 container specs' placeholders and 3 `ToolChecksTest` cases.
`harnessTest` ran 203, and the Ktor plugin's specs ran too. None failed. Kover measured 11,938 of 12,049 lines (99.1%) and
5,981 of 6,464 branches (92.5%). Most of the 111 missed lines don't matter: default-argument stubs, logger fields,
`exitProcess` calls, and the two fat-JAR launchers. Each of the rest was read in place, and those that matter are
findings here (#1, #2, #18, #19, #62, and items in #63–#66). Kover counts the missed branches of an inline function at
each place it's inlined, so `ScrapeTracing`'s 64.7% is that, not a gap. The files with the most missed branches:

| File | Missed branches | Branch coverage |
|------|-----------------|-----------------|
| `AgentPathManager.kt` | 49 | 88.7% |
| `Agent.kt` | 46 | 79.7% |
| `DashboardServer.kt` | 27 | 91.3% |
| `RelayDiffer.kt` | 18 | 82.4% |
| `AgentHttpService.kt` | 18 | 90.8% |
| `BaseOptions.kt` | 16 | 91.4% |
| `ProxySnapshot.kt` | 14 | 84.1% |
| `ProxyPathManager.kt` | 14 | 94.6% |

**Reading.** Ten read-only tracks covered the tests in parallel, each of about 7,000 to 13,000 lines, against the main
code they exercise. None ran a build. Each track asked two questions of every test. Would it fail if the behavior it's
named for broke? And what behavior of the main code does no test anywhere assert? A track reported a gap only after a
grep of every test tree, the harness and container specs included, found nothing covering it.

| Track | Tests | Main code |
|-------|-------|-----------|
| 1. Agent scraping and HTTP | `AgentHttpService*Test`, `HttpClientCache*Test`, `MetricsSourceTest`, `AgentMetricsTest`, `filter/`, `discovery/` | `AgentHttpService`, `HttpClientCache`, `MetricsSource`, `MetricFilter`, `PathDiscoveryService` |
| 2. Agent gRPC and paths | `AgentGrpcServiceTest`, `AgentPathManagerTest`, `AgentConnectionContext*Test`, `EndpointFailoverTest`, the client interceptors' | `AgentGrpcService`, `AgentPathManager`, `EndpointFailover`, `Channels`, `NonFatal` |
| 3. Agent lifecycle and embedding | `AgentTest`, `AgentOptionsTest`, `EmbeddedAgent*Test`, `StartIfConfiguredTest`, `agent/dashboard/`, `agent/relay/` | `Agent`, `AgentOptions`, `EmbeddedAgentConfig`, `EmbeddedAgentInfo`, the agent's dashboard and relay |
| 4. Proxy gRPC, auth, TLS, chunking | `ProxyServiceImplTest`, `ProxyGrpcServiceTest`, the interceptors' and transport filter's, `AgentAuth*Test`, `TlsHandshakesTest`, `ChunkedContextTest` | `ProxyServiceImpl`, `ProxyGrpcService`, `AgentAuthManager`, `ChunkedContext`, `TlsMaterial` |
| 5. Proxy registry and budgets | `ProxyPathManagerTest`, `proxy/AgentContext*Test`, `PathBytesTest`, `ResultBytesTest`, `ScrapeRequest*Test`, their Lincheck specs | `ProxyPathManager`, `PathEntries`, `PathCounts`, `PathBudget`, `ScrapeRequestManager` |
| 6. Proxy HTTP, options, metrics | `ScrapeDispatchTest`, `ProxyHttp*Test`, `ProxyTest`, `ProxyOptionsTest`, `ProxyMetricsTest`, `ProxyEventBusTest` | `Proxy`, `ScrapeDispatch`, `ProxyHttpRoutes`, `ProxyOptions`, `ProxyMetrics` |
| 7. Proxy dashboard and relay | `proxy/dashboard/`, `proxy/relay/` | `AgentRelayRegistry`, `RelayCopy`, `RelayFootprint`, `RelayPages`, the screens page |
| 8. Common | `common/`, `common/dashboard/` | `BaseOptions`, `TlsMaterial`, `ScrapeTracing`, `DashboardServer`, `TrustedProxies` |
| 9. Harness and containers | `harness/`, `containers/` | End to end, in-process, Netty, TLS, and Testcontainers |
| 10. Checks and subprojects | `misc/`, `evals/`, `website/`, `hosts/`, `ktor-plugin/src/test`, `spring-boot-starter/src/test` | The docs and CI checks, the Ktor plugin, the Spring Boot starter |

**Checking.** Every high finding, and each product issue and the documentation drift, was checked again by hand
against the source. Four gaps were found twice, once by Kover and once by a track reading the code: #1, #2, #7, and
the redirect limit in #66. Those were merged. The medium and low findings rest on their track's reading of the code,
which names a file and line for each. No fix was written or tried.

---

## 🔐 High

### 1. ✅ A scrape whose request the agent's stream drops mid-send waits out the whole timeout, and nothing tests the prompt failure

**Where:** `ProxyServiceImpl.kt:558-569`, the `catch (e: CancellationException)` around `send(wrapper.scrapeRequest)` in
`readRequestsFromProxy` (the fix for an earlier review's finding 14). Kover shows lines 565–568 never ran.

**Problem:** the request is polled out of the agent's queue before it's sent. If the stream is cancelled in that window,
this `catch` fails the scrape with `AGENT_DISCONNECTED` so the waiting HTTP handler answers at once. No test cancels the
stream with a request polled out, and the harness never loses an agent with a scrape in flight (#15).

**Lets through:** dropping the `catch`, or failing the wrong scrape. Prometheus then waits `scrapeRequestTimeoutSecs`
for each scrape caught in a disconnect and records a timeout rather than a disconnect.

**Fix:** queue a request with the spec's `forwardedRequest` helper, collect `readRequestsFromProxy` in a job whose
collector suspends forever, cancel the job, and verify
`failScrapeRequest(id, "readRequestsFromProxy cancelled", AGENT_DISCONNECTED)`.

**Resolution:** Fixed in #791 (2026-12-18). `ProxyServiceImplTest` cancels a scrape request stream while its collector
holds the request it was sent, and checks that the scrape fails as `AGENT_DISCONNECTED` with "readRequestsFromProxy
cancelled", while a second request, still queued, is neither failed nor untracked.

### 2. ✅ A login `next` with a tab, newline, or space, or past 2,048 characters, is never tested, though a tab is what turns it into an off-site redirect

**Where:** `DashboardServer.kt:1284-1287` (`isPlainPath`); `DashboardServerTest.kt:72-105`. Kover shows the
control-character and whitespace test (5 of its 6 branches taken) and the length test (3 of 4) partly covered.

**Problem:** the refused list covers `//evil.example`, `/\evil.example`, `../`, and the login page. It has no tab,
newline, space, or over-long value. Those are the cases the check exists for. Ktor's `checkHeaderValue` allows a tab in
`Location`, and browsers strip tabs and newlines from a URL, so `/\t/evil.example` reaches the browser as
`//evil.example`.

**Lets through:** dropping `isISOControl() || isWhitespace()` makes `next=/%09/evil.example` at a root mount a 302 to
another site, right after a successful login.

**Fix:** add `"/\t/evil.example"`, `"/\n/evil.example"`, `" //evil.example"`, and `"/" + "a".repeat(2_048)` to the
refused list, for a root mount and for `/dashboard`.

**Resolution:** Fixed in #789 (2026-12-18). `DashboardServerTest` refuses a `next` with a tab or a newline after its
first `/`, one that starts with a space, and one of 2,049 characters, at a root mount and under `/dashboard`, and keeps
one of 2,048.

### 3. ✅ No test has the agent refuse a proxy certificate it shouldn't trust

**Where:** `TlsMutualAuthRejectionTest.kt:38`, `TlsNoMutualAuthTest`, `TlsWithMutualAuthTest`, `TlsPemTest`,
`ContainersTlsTest`, `TlsMaterialTest`.

**Problem:** every TLS spec is a handshake that succeeds. The only refusal tested is the proxy's, of an agent with no
client certificate. Nothing tests the agent refusing an untrusted CA, a name that doesn't match without `--override`,
or a self-signed proxy with `agent.tls.enabled` and only the JVM's trust store. `TlsMaterialTest` builds client contexts
but never handshakes with them.

**Lets through:** an agent channel built with a trust manager that accepts everything, or a forced override authority.
Either leaves the agent open to a man in the middle, with every spec green.

**Fix:** add Netty cases to `TlsMutualAuthRejectionTest`: an agent with `-Dagent.tls.enabled=true` and no `--trust`,
and one with `--trust ca.pem` and no `--override`, against the harness's TLS proxy. Assert a handshake failure in
`connectFailuresByEndpoint` and `awaitInitialConnection(ZERO)` false. The test certificates already cover both.

**Resolution:** Fixed in #798 (2026-12-18). `TlsMutualAuthRejectionTest` has an agent that trusts only the JVM's
store, and one that dials `localhost`, a name the certificate doesn't give, with no `--override`. Each never connects,
and its failed connect's WARN has an `SSLHandshakeException` among its causes.

### 4. ✅ The agent's token header with the transport filter disabled, behind nginx, is never tested

**Where:** `AgentGrpcService.kt:443-451` (`resetGrpcStubs`).

**Problem:** the token interceptor is installed whether or not `transportFilterDisabled` is set, so a token works
through an L7 reverse proxy, as the comment there says. `AgentTokenAuthTest`, `AgentPathAuthTest`, and
`ContainersNginxTest` never combine a token with `--tf_disabled`.

**Lets through:** moving the token interceptor inside the `!transportFilterDisabled` check, beside the one it follows.
Every agent with a token behind a reverse proxy then gets `UNAUTHENTICATED` on every call, for good.

**Fix:** an in-process server with a `ServerInterceptor` that records `META_AGENT_TOKEN_KEY`. `connectAgent()` with
`transportFilterDisabled = true` and `agentToken = "t"` should send `t`; with an empty token, no header.

**Resolution:** Fixed in #792 (2026-12-18). `AgentGrpcServiceTest` connects to an in-process proxy whose
`ServerInterceptor` records `META_AGENT_TOKEN_KEY`: it gets the token with the transport filter disabled and with it on,
and no header with an empty token.

### 5. ✅ The retry-bound test passes without retrying: a MockK chained stub zeroes the agent's options

**Where:** `AgentHttpServiceTest.kt:1750`, "Bug #3: total fetch time should be bounded by scrapeTimeoutSecs despite
retries"; the stub at `:1765`. The same stub is at `:1152`.

**Problem:** `every { mockAgent.options.scrapeTimeoutSecs } returns 3` replaces `mockAgent.options` with a fresh relaxed
mock, as the file's own comment at `:2377` warns. Its `scrapeMaxRetries` is 0, so the scrape never retries, and the
test passes without testing the bound. At `:1152` the same stub zeroes `cacheCleanupIntervalMins`, so the cache's
sweeper spins on `delay(0)` until the service closes.

**Lets through:** removing the `withTimeout(scrapeTimeout)` around `fetchGuarded`'s retries. Ten retries then run for
about 40 seconds.

**Fix:** stub the options mock through a local (`val options = mockAgent.options; every { options.scrapeTimeoutSecs }
returns 3`), and assert the target saw more than one request, so the test shows retries ran. Do the same at `:1152`.

**Resolution:** Fixed in #795 (2026-12-18). `AgentHttpServiceTest`'s mock agent builder takes the scrape timeout, so
the retry-bound test keeps its retries and asserts the target saw more than one request, and the timed-out and
trust-store tests no longer chain their stubs; `docs/TESTING.md`'s MockK section explains the trap. In #799, the
builders other specs chain through, `ProxyServiceImplTest`'s `createMockProxy` and `MetricsMocks`, stub the child mock
MockK makes for each property rather than return a mock of their own, so a spec's chain adds to their stubs; about 60
chains in `ProxyServiceImplTest` had swapped in a bare manager. One had dropped a setting: `proxyWithRelay` lost
`transportFilterDisabled`, so the five relay tests named for a disabled filter ran with it on.

### 6. ✅ The same-origin redirect check is tested on the port alone, never the host or scheme

**Where:** `AgentHttpService.kt:654` (`hasSameOrigin`); `AgentHttpServiceTest.kt:527`.

**Problem:** the only cross-origin case redirects to the same host on another port. Nothing redirects to another host
on the same port, or to the other scheme.

**Lets through:** a comparison of the port and scheme alone, which follows a redirect to an internal address on the
target's port. There, the Basic Auth plugin answers a challenge with the target's credentials, which is the attack the
code's comment describes.

**Fix:** register `http://127.0.0.1:P/metrics` redirecting to `http://localhost:P/steal` (the same server by another
name), and to `https://127.0.0.1:P/…`. Assert a 302 each time, and that `/steal` is never requested.

**Resolution:** Fixed in #795 (2026-12-18). `AgentHttpServiceTest` redirects a target with credentials to `localhost`
on its port and to `https` on it, and asserts a 302 each time and that `/steal` is never requested.

### 7. ✅ A reclaim that fails in transport, with no answer from the proxy, is never tested

**Where:** `AgentPathManager.kt:535-570` (`reclaimFailed`, the `rejection == null` branch at `:558`) and `:1123-1124`
(`TakenOver.refusedFor`). Kover shows lines 559 and 1124 never ran.

**Problem:** no test makes the reclaim throw anything but a `RequestFailureException` or an `Error`. A
`StatusException(UNAVAILABLE)` should keep the takeover and try again after the backoff.

**Lets through:**
- Dropping the takeover on a transport error. The next reconnect then registers the path without `reclaim`, and two
  agents swap it every few seconds (`ProxyRegistry.tla`'s `ReclaimNeverDisplaces`).
- Rethrowing the error, which ends the connection on every network blip.

**Fix:** take a path over, make the reclaim throw `StatusException(UNAVAILABLE)`, move the clock 10 seconds on, and run
`reclaimTakenOverPaths()`. Assert:
- The path is still taken over.
- The next try waits 20 seconds.
- No WARN is logged.
- `clear()` and then `registerPaths()` make no `registerPathOnProxy` call for it.

**Resolution:** Fixed in #792 (2026-12-18). `AgentPathManagerTest` has the reclaim throw `StatusException(UNAVAILABLE)`:
the path stays taken over, only a DEBUG line is logged, the next try comes at 20 seconds and not at 19, and after
`clear()` and `registerPaths()` only the reclaim registers it.

### 8. ✅ A consolidated join giving back the gone agents' path bytes is never asserted

**Where:** `ProxyPathManager.kt:523` (`withoutGoneAgents`); `ProxyPathManagerTest.kt:2968`, `:2996`, and the
`PATH_FULL` test at `:1531`.

**Problem:** the tests check path counts after a join drops gone agents, never `pathBytes`.

**Lets through:** `countPaths(it.agentId, -1, 0)`, giving back the count without the bytes. That leak is permanent: the
gone agent's sweep later sees a count of 0 and skips it. Redeploys that race disconnects slowly fill
`maxPathMBytesPerIdentity`, until every registration is refused as `PATH_BUDGET_FULL`.

**Fix:** at `:2968`, assert `pathBytes.heldBy("team_a")` is 0 and `held` is the newcomer's `chargeOf(…)`. At `:2996`,
assert team_a holds exactly two registrations' bytes.

**Resolution:** Fixed in #790 (2026-12-18). The tests of a join that drops gone agents, partly or wholly, and of
`PATH_FULL` now assert `pathBytes.heldBy` and `held`, and that the gone agent's later sweep gives back nothing more;
giving back the count without the bytes fails all three and the seeded walk.

### 9. ✅ Nothing in CI checks that path counts and bytes stay in step with the path map

**Where:** `ProxyPathManagerTest.kt:3091` (the seeded random walk) and `checkIndex` at `:3097`.

**Problem:** the walk drives takeovers, reclaims, unregisters, and disconnects, but checks only the waiting index. Its
agents are all exclusive, with the identity `""`. Only the Lincheck spec checks counts, and CI leaves the Lincheck specs
out. The disconnect sweep scans only for an agent whose count is above 0, so a count that drifts low leaves a path
pointing at a gone agent.

**Lets through:** any drift between `pathCountFor`, `identityPathCountFor`, `pathBytes`, and the map that the
hand-written cases don't reach.

**Fix:** have `checkIndex` compare each agent's and identity's count with the map, and `pathBytes.held` and `heldBy`
with the sum of the entries' `agentTargets` bytes. Add consolidated agents, two identities, and an "invalidate without
sweeping" step, so `withoutGoneAgents` and orphaning run.

**Resolution:** Fixed in #790 (2026-12-18). Both seeded walks in `ProxyPathManagerTest` now compare each agent's and
identity's path count, and `pathBytes.snapshot()` and `held`, with the path map after every step (`checkCounts`), then
sweep every agent and require nothing left (`sweepsClean`). The second walk, which the code review gave consolidated
agents and an invalidate-without-sweep step, now runs agents of two identities.

### 10. ✅ No test checks that an embedded start runs the runtime-library check

**Where:** `Agent.kt:1225` (`RuntimeLibraries.requireSupported()` in `startEmbedded`).

**Problem:** `RuntimeLibrariesTest` calls `requireSupported` directly. Nothing checks that an embedded start calls it.
The starter's `oldestSpringBootTest` pins kotlinx-coroutines to 1.11.0, a version that passes.

**Lets through:** deleting the call, with every test green. A Spring Boot 4.0 or 4.1 app then starts an agent that
fails later with `NoSuchMethodError` and never serves, though `startAsyncAgent`'s KDoc promises the check.

**Fix:** `mockkObject(RuntimeLibraries)` with `installed()` returning coroutines 1.10.2. Assert that
`embeddedAgent { proxy = "localhost:1" }.start(false)` and `startAsyncAgent(config)` throw an `IllegalStateException`
naming `kotlin-coroutines.version`, and that `startIfConfigured()` returns null and tells its `onFailure` handlers.

**Resolution:** Fixed in #794 (2026-12-18). `RuntimeLibrariesTest` has a MockK object mock of `RuntimeLibraries` report
kotlinx-coroutines 1.10.2, and checks that `start()` and `startAsyncAgent(Config)` throw an `IllegalStateException`
naming `kotlin-coroutines.version`, and that `startIfConfigured()` returns null and tells the builder's and the call's
`onFailure` handlers.

---

## 🐞 Medium: Product Issue

### 11. ✅ 🐞 An empty `PROXY_HOSTNAME` overrides the configured proxy and fails startup, while `namesProxy()` reads it as unset

**Where:** `AgentOptions.kt:471` passes `System.getenv(PROXY_HOSTNAME.name)` to `proxyHostnameSpec` (`:701-710`), whose
`envValue ?: …` keeps an empty string over the config's endpoints. `parseEndpointList("")` at `:476` then throws
"No proxy endpoints found in ''" (`Utils.kt:270`). `EmbeddedAgentConfig.kt:171` (`namesProxy`) reads a blank value as
unset.

**Problem:** an agent with a configured proxy and `PROXY_HOSTNAME` set but empty, as a Kubernetes `value: ""` or a
`.env` line leaves it, fails to start. `namesProxy()` says the settings name a proxy, so the Ktor plugin and the starter
start it. A required agent fails its app, and `startIfConfigured()` logs an ERROR. A standalone agent with endpoints in
its config fails the same way.

**Why no test caught it:** `StartIfConfiguredTest.kt:79` tests a blank variable only with no other proxy, through a
fake launch, and `AgentOptionsTest` never passes `""`.

**Fix:** read a blank variable as unset (`envValue?.ifBlank { null }`), as `namesProxy` does. Test
`proxyHostnameSpec("", "", proxy)` and a real start with `PROXY_HOSTNAME=" "` beside a builder's proxy.

**Resolution:** Fixed in #774 (2026-12-16). `AgentOptions.proxyHostnameSpec` and `EnvironmentSetting.check` read a
blank `PROXY_HOSTNAME` as unset, as `namesProxy` does, so a configured proxy stays. `AgentOptionsTest` and
`EnvironmentSettingTest` pass `""` and whitespace beside a configured proxy. The same change is the December 16
code review's #46.

## 🧪 Medium: Weak Tests and Gaps

### 12. ✅ Two "happy path" chunked-response tests run the refusal path through a relaxed mock

**Where:** `ProxyServiceImplTest.kt:2069` "should process header-chunk-summary sequence" and `:2112` "…multi-chunk
sequence".

**Problem:** the default `createMockProxy` leaves `getChunkedContext` unstubbed on a relaxed `AgentContextManager`. That
answers a mock `ChunkedContext`, not `null`, as the file's comment at `:148` warns for nullable returns. So the chunks
reach `owns()` with a context this stream didn't open and are ignored as another stream's (`ProxyServiceImpl.kt:773-788`).
The end-of-stream sweep then fails the scrape as `AGENT_DISCONNECTED`. The only assertion, `shouldBe EMPTY_INSTANCE`,
holds either way.

**Lets through:** any break in chunk assembly.

**Fix:** real managers and a tracked scrape, as `:3054` uses, asserting the assembled content and a null
`proxyFailure`. Or delete both: `:2402`, `:3054`, and `ProxyServiceImplMetricsTest:360` cover the path.

**Resolution:** Fixed in #791 (2026-12-18). The two tests are one, through a real `AgentContextManager` and
`ScrapeRequestManager` and tracked scrapes: a one-chunk and a two-chunk transfer each complete their scrape with their
chunks' content, in order, with no failure and no transfer left behind.

### 13. ✅ The path manager spec's mock-context helper answers `isValid()` and `isNotValid()` both false

**Where:** `ProxyPathManagerTest.kt:110` (`createMockAgentContext`, used about 135 times).

**Problem:** it stubs `isNotValid()` false and leaves `isValid()` at the relaxed `false`, and every mock shares the
launch ID `""`. A mock is live where the code asks `isNotValid()`:
- `withoutGoneAgents`
- `invalidatedRejection`
- `AgentContextInfo.isNotValid`
- `PathBudget.joins`

It's gone where the code asks `isValid()`:
- `conflictRejection`'s `otherAgentLive`
- `agentsPerPathRejection`
- `reclaimRejection`
- `tellHolder`
- `waitersOf`

So every takeover between mocks takes the same-launch orphan branch: "addPath should overwrite non-consolidated path"
tests orphaning, not a takeover. No mock-based test can reach an identity conflict or `PATH_FULL`.

**Lets through:** a change from `!isNotValid()` to `isValid()`, or back, silently changes what about 135 tests test.

**Fix:** stub `isValid()` true and give each mock its own launch ID, or move these tests to real contexts.

**Resolution:** Fixed in #790 (2026-12-18). `createMockAgentContext` gives each mock a launch of its own and an
`isValid()` that answers as `isNotValid()` does, and a new test shows a mock keeping its path from another identity's
mock and from another launch's reclaim, which failed with the old helper.

### 14. ✅ CI's MINI harness profile never has two scrapes or registrations in flight at once

**Where:** `HarnessConfig.kt:12-20` (MINI), `.github/workflows/ci.yml:28`, `BasicHarnessTests.kt:86`,
`HarnessTests.kt:314-338`.

**Problem:** CI runs MINI, whose `parallelQueryCount`, `concurrentClients`, `addRemoveReps`, and `httpServerCount` are
all 1:
- "should add and remove paths correctly under concurrent access" launches one coroutine.
- `proxyCallTest`'s parallel phase sends one request.
- Only server 0 is ever built.

No harness spec uses `async` and `awaitAll`, and CI leaves the Lincheck specs out.

**Lets through:** a result matched to the wrong waiting scrape, or a registration race, in the main CI job.

**Fix:** give MINI a small concurrent floor: 3 servers, 8 parallel queries, 4 clients, 20 repetitions, seconds of cost.
Or add one spec that fires N concurrent scrapes at paths with distinct bodies and checks each body.

**Resolution:** Fixed in #798 (2026-12-18), both ways: MINI has the floor above, and the standard suite's
`concurrentScrapeTest` has four scrapes, each of a body several chunks long, wait at their targets until all four are
in flight, then checks each client gets its own target's body.

### 15. ✅ No end-to-end test loses an agent with scrapes in flight

**Where:** `ScrapeDispatchTest.kt:441` and `:458` (a spy proxy), `InProcessReconnectTest.kt:52` (no scrape outstanding).

**Problem:** nothing stops or restarts an agent while a scrape waits on it.

**Lets through:** broken wiring from Netty's `transportTerminated` through `removeAgentContext` to the waiting scrapes,
which then hold their in-flight slots until `scrapeRequestTimeoutSecs`.

**Fix:** over Netty, with a target that answers after 5 seconds: start a scrape and stop the agent. Assert a 503 within
about 2 seconds, the history's `agent_disconnected`, and an empty scrape map. Then a new launch on the same path
answers 200.

**Resolution:** Fixed in #798 (2026-12-18). `AgentLossTest` does this over Netty, the 503 within 5 seconds.

### 16. ✅ The Bug #11 header tests never call `AgentHttpService`

**Where:** `AgentHttpServiceHeaderTest.kt` (both tests).

**Problem:** they exercise Ktor's `HttpClient` and common-utils' `newHttpClient`. Every scrape in `AgentHttpServiceTest`
sends one `Accept` and one `Authorization` per service.

**Lets through:** Bug #11 coming back: one scrape's headers baked into the cached client. Among other things, a
forwarded bearer token would then reach later scrapes that share the client.

**Fix:** one service, two scrapes of the same target with different `accept` values, an `authHeader` on the first and
none on the second. The target should see each scrape's own `Accept`, and no `Authorization` on the second.

**Resolution:** Fixed in #795 (2026-12-18). `AgentHttpServiceHeaderTest` scrapes one target three times through one
service and one cached client, and asserts the target saw each scrape's own `Accept`, and `Authorization` only on the
scrape that sent one.

### 17. ✅ A JVM `Error` from registering the agent or its paths isn't tested to stop the agent

**Where:** `Agent.kt:487` and `:500` (`registerAndServe`); `AgentTest.kt:481` covers `connectAgent` alone.

**Lets through:** either call switched from `runCatchingNonFatal` to `runCatching`. An `OutOfMemoryError` during
registration then logs as a failed connect, and the agent reconnects forever.

**Fix:** copy `AgentTest`'s "a JVM Error that stops the agent…" spec twice, with `registerAgent` and then
`registerPathOnProxy` throwing `OutOfMemoryError`, and assert `failureCause()` is it.

**Resolution:** Fixed in #794 (2026-12-18). The new `AgentConnectionEndingTest` starts an agent over a mocked stub and
has `connectAgent`, `registerAgent`, and `registerPathOnProxy` each throw an `OutOfMemoryError`, which fails the agent
with that error before any reconnect pause; it replaces `AgentTest`'s `connectAgent` copy.

### 18. ✅ Three of `Agent`'s connection-ending paths never run in a test

**Where:** `Agent.kt`:
- `:675-681` (`launchConnectionTask`'s `onFailure` while running).
- `:602-603` (`retryRejectedStaticPathsForConnection` ending a connection that serves nothing).
- `:522-529` (the activity feed's `DISCONNECTED`, 4 of its 12 branches taken).

Kover shows the first two never ran.

**Problem:** no test has a connection task fail while the agent runs, so `logStreamFailure` and `noteFailure`, which
give the disconnect its cause, never run. `AgentPathManager`'s `servesNothing` is tested, but not the static retry task
returning on it, which ends the connection so the agent reconnects or fails over.

**Lets through:**
- The disconnect entry losing its cause.
- A non-fatal stream failure handled as if the agent had stopped.
- An agent that idles for good on a proxy that refuses every path, if `awaitCancellation()` became unconditional.

**Fix:**
- An `AgentTest` task that throws `IOException` while running: assert the connection's `endedBy` and the
  `DISCONNECTED` detail "host: cause".
- A static retry where every rejection can't clear and there's no discovery: assert the connection ends.

**Resolution:** Fixed in #794 (2026-12-18). `AgentConnectionEndingTest` has `readRequestsFromProxy` throw an
`IOException` while the agent runs: the connection ends with it as `endedBy`, logged under the task's name, and the
`DISCONNECTED` detail reads "host: IOException: …". A static path refused as `PATH_FULL`, then as `NOT_AUTHORIZED`,
with no discovery, ends the connection, its disconnect naming the host alone.

### 19. ✅ The relay's header shrinking, and its last-resort cut of a row, never run in a test

**Where:** `RelayDiffer.kt:283-335` (`fitHeader`, `trimDiscovery`, `dropEndpoints`) and `:275-279` (a row's `url`,
`labels`, and `name` cut to `SHORT_FIELD_CHARS`). Kover shows these lines never ran.

**Problem:** the relay's size tests cover its batching and the trimming before these steps, but never a header with too
many endpoints or discovery entries, nor a row still too large after its lists are trimmed.

**Lets through:** a header or row past `RelayCodec.MAX_MESSAGE_BYTES`. The proxy's `RelayUpdateLimit` refuses it, the
relay stream fails, and the agent opens it again, in a loop.

**Fix:** a header with many long non-current endpoints and long discovery lists, which should come out at most the
limit, its current endpoint kept. Then a row whose URL, labels, and name are each larger than a message.

**Resolution:** Fixed in #797 (2026-12-18). `RelayDifferTest` sends a header past the limit, which loses its discovery's
lists and then every endpoint but the current one, and one whose skipped entries hold the excess, which keeps the rest;
and a row with no history or patterns left, whose URL, labels, and name are cut.

### 20. ✅ Mutual TLS with a client certificate from another CA is never tested

**Where:** `TlsMaterial.kt:179-183`; `TlsHandshakesTest.kt:82` and `TlsMutualAuthRejectionTest` test only a client with
no certificate. `testing/certs` holds no certificate from another CA.

**Lets through:** the trust collection not applied to a server that still requires client authentication. A client
with any self-signed certificate would then connect.

**Fix:** add a client certificate and key from a second CA, present them to `serverContext(mutualAuth = true)` in
`TlsHandshakesTest`, and expect one `REFUSED` and a failed handshake.

**Resolution:** Fixed in #791 (2026-12-18). `testing/certs/other-ca-client.pem` and its key name the same client as
`client.pem`, signed by another CA (`make regen-certs` makes them). `TlsHandshakesTest` has a mutual-TLS server refuse
it, counted as `REFUSED`, and let the trusted CA's client complete its handshake, counting nothing.

### 21. ✅ No test sends the dashboard a `Forwarded` header

**Where:** `TrustedProxies.kt:38` reads `request.origin.remoteAddress`. `TrustedProxiesTest.kt:166` and `:173` mock
`request.origin`. `ProxyWebDashboardLoginTest:398` sends only `X-Forwarded-For`, from an untrusted peer.

**Problem:** `AGENTS.md` says the client's address never comes from `Forwarded`, but no test sends one.

**Lets through:** installing Ktor's `ForwardedHeaders` plugin. `origin.remoteAddress` then becomes whatever a client
writes, so a guesser walks past the ten-per-address login limit and the WARN names a made-up address. The mock in
`TrustedProxiesTest` hides it.

**Fix:** in `DashboardResponsesTest`, with `trustedProxies` empty and with `[LOOPBACK_HOST]`, send ten wrong logins,
each with a fresh `Forwarded: for=198.51.100.N`. The eleventh should get a 429, and the WARN should name the real peer.

**Resolution:** Fixed in #789 (2026-12-18). `DashboardResponsesTest` sends ten wrong logins, each with a fresh
`Forwarded: for=198.51.100.N`, with `trustedProxies` empty and with `[LOOPBACK_HOST]`: the next gets a 429, and the
WARNs name the loopback peer, never `198.51.100`.

### 22. ✅ No relayed page is rendered with a hostile agent name

**Where:** `RelayPageHtml.kt:118-130` (`emptyStatus`), `AgentDashboardHtml.kt:359` (`statusInner`), `dashboard.js:72`.

**Problem:** a relayed page puts the agent's name in its `<title>`, its brand, and the frame's first tag
(`data-title`, after `data-view`). `dashboard.js` reads the frame's number with the greedy
`/^<span[^>]*\sdata-view="(\d+)"/`, which takes the tag's last `data-view`. Only the proxy's own dashboard is tested
with a forged number (`ProxyDashboardHtmlTest:389`). The waiting page, `statelessFrame`, and `agentFrame` never get a
name with `"`, `<`, or ` data-view="0"` in it.

**Lets through:** an unescaped title, which puts an agent's markup on the proxy's origin, or a forged
`data-view="0"` that freezes every viewer's page.

**Fix:** in `RelayPagesTest`, register an agent named `x" data-view="0" <b>`. Assert the page and frames escape it, and
the frame-number regex still reads the real number.

**Resolution:** Fixed in #797 (2026-12-18). `RelayPagesTest` names an agent `x" data-view="0" <b>`: the waiting page,
the agent's page, and their frames escape it, and each frame's first tag carries only its own number.
`dashboard.test.js` runs the script's reading of that number.

### 23. ✅ Four WARN throttles an agent can trigger are untested

**Where:** `ProxyServiceImpl.kt`:
- `:161`, a connection mismatch.
- `:222`, an identity mismatch.
- `:408`, a denied path.
- `:598`, a result for another agent's scrape.

Only the unknown-agent throttle is tested (`ProxyServiceImplTest:1718`).

**Lets through:** any of them going back to a plain `logger.warn`, so an authenticated agent can flood the log at WARN
(the December 4 audit's #12).

**Fix:** at each site, make the offending call five times and assert the levels `[WARN, DEBUG, DEBUG, DEBUG, DEBUG]`.

**Resolution:** Fixed in #791 (2026-12-18). `ProxyServiceImplTest` makes each of the four calls five times, a connection
mismatch, an identity mismatch, a denied path, and a foreign result, and checks each line is a WARN and then four
DEBUGs, with every call still refused.

### 24. ✅ The configured `maxZippedContentSizeMBytes` never reaches a transfer in a test

**Where:** `ProxyServiceImpl.kt:818-819`; `ChunkedContextTest` tests the limit with a literal.

**Lets through:** the setting misread, which leaves a hostile agent's single transfer bounded only by the in-flight
result budget.

**Fix:** real managers, a 1 MiB limit, then a header and two 600 KB chunks. Assert:
- `INVALID_RESPONSE`.
- A reason containing "exceeds maximum allowed size".
- A chunk-stage validation count of 1.
- An empty transfer map.

**Resolution:** Fixed in #791 (2026-12-18). `ProxyServiceImplTest` configures `maxZippedContentSizeMBytes = 1` and sends
two 600 KB chunks: the scrape fails at the second as `INVALID_RESPONSE`, naming the size and the 1 MiB limit, counted
once at the chunk stage, with its transfer removed.

### 25. ✅ A scrape's identity, captured at its start, isn't tested against a mid-scrape identity change

**Where:** `ScrapeRequestWrapper.kt:68` (`val identity = agentContext.identityName`).

**Problem:** a second `registerAgent` can run `assignProperties` again with another token (`ProxyServiceImpl.kt:243`).
The wrapper gives its in-flight slot and result bytes back to the identity it charged only because it captured that
identity at the start. No test changes the identity mid-scrape.

**Lets through:** the `val` turned into a getter. The old identity's in-flight count and `ResultBytes` are then never
given back, and its scrapes are refused as `IDENTITY_LIMIT` from then on.

**Fix:** admit `wrapperOf("team_a")`, `chargeChunk` 10 bytes, `assignProperties(…, "team_b")`, and remove the wrapper.
Then assert that `inFlightFor("team_a")`, `inFlightFor("team_b")`, and `resultBytes.heldBy("team_a")` are all 0.

**Resolution:** Fixed in #790 (2026-12-18). The code review already made the wrapper's identity the path's, a
constructor value (#773); a new `ScrapeRequestManagerTest` test registers the agent again as team_b mid-scrape and
checks the slot and the result bytes go back to team_a, which fails if `released` or `releaseResult` reads the agent's
identity.

### 26. ✅ The counted-identity test checks path counts, not path bytes

**Where:** `ProxyPathManagerTest.kt:1628` ("an agent's paths should count against the identity its first path registered
as"); `PathCounts.kt:65` (`add`).

**Lets through:** bytes charged to the registration's identity instead of the counted one. They're added to team_b and
given back from team_a, and `IdentityBytes.change` drops the negative entry, so team_b keeps them for good.

**Fix:** assert `heldBy("team_a")` and `heldBy("team_b")` before and after the removal. Then register again as team_b
once the agent's count is 0, to show the counted identity resets.

**Resolution:** Fixed in #790 (2026-12-18). The test asserts `heldBy` for both identities before and after each removal,
and that the agent's next path counts against team_b once it serves none; charging the bytes to the registration's
identity fails it.

### 27. ✅ The path manager's Lincheck spec never puts two agents on a consolidated path, nor checks bytes

**Where:** `ProxyPathManagerLincheckTest.kt:136-145`, `:170`, `:229`.

**Problem:** each identity has one consolidated agent, and `conflictRejection` keeps identities apart. So these never
race register or disconnect:
- `joinedBy` with live agents.
- `withoutGoneAgents`' partial branch, which exists for exactly the race of an invalidate, a join, and a sweep.
- `dropAgentFromPath` with survivors.
- `maxAgentsPerPath`.

`validate()` never compares `pathBytes` with the map, and every registration has the same charge (`"{}"`, no target),
so a misattributed charge can't show. Removing an orphan goes to the shared real `PROXY`'s managers, so in this spec it
does nothing.

**Fix:** add a second consolidated agent to team-a, vary the labels, and check the bytes per identity in `validate()`.

**Resolution:** Fixed in #790 (2026-12-18). The spec has three consolidated team-a agents of their own launches, labels
that differ by agent, and `maxAgentsPerPath = 2`, and `validate()` checks each registration's charge against its path's
kept labels and each identity's bytes against the map (`validateBytes`). Removing an orphan still goes to the shared
`Proxy`'s managers, as the spec's header now says.

### 28. ✅ The agent path manager's Lincheck spec doesn't race path notices or the reclaim

**Where:** `AgentPathManagerLincheckTest.kt:103-153`.

**Problem:** its operations are register, unregister, and reconcile, all under `pathMutex`. `notePathNotice`, the one
writer that doesn't take the lock, isn't raced, nor is `reclaimTakenOverPaths`. The unit tests reach those races only
through single interleavings injected with mock answers.

**Fix:** add `notice(path)`, a free notice so the path is due at once, and `reclaim()` operations. The existing
`local == onProxy` check still applies, since a notice never adds or removes an entry, and it would catch a notice that
brings a path back mid-unregister.

**Resolution:** Fixed in #792 (2026-12-18). `AgentPathManagerLincheckTest` adds `notice(path)`, a free notice, and
`reclaim()` operations, raced with register, unregister, and reconcile under the existing `local == onProxy` check.

### 29. ✅ The client cache's Lincheck check for a close during use has a nanosecond window

**Where:** `HttpClientCacheLincheckTest.kt:115-117` (`scrapeOnce`).

**Problem:** the "closed while a scrape was using it" check is the same `isClosed()` call as the line before it, so the
spec almost never sees the property it's named for.

**Fix:** record each client's `CacheEntry`, and have `RecordingEngine.close()` note a violation when the entry
`isInUse()`. That catches any close during use, whatever the timing.

**Resolution:** Fixed in #795 (2026-12-18). `HttpClientCacheLincheckTest` records each client's entry and notes a
violation if it's in use as the engine closes; a scrape now takes its client in one operation and gives it back in a
later one, so most evictions hit a client in use, and a cache that closes one fails the spec. `HttpClientCacheTest`
also asserts an evicted client in use stays open until released.

### 30. ✅ Two `verify(exactly = 0)` calls can never fail: an omitted default argument matches exactly

**Where:** `ProxyServiceImplTest.kt:741` and `:960`, `verify(exactly = 0) { pathManager.addPath(any(), any(), any()) }`.

**Problem:** MockK fills the omitted fourth argument with its default, `PathMetadata()`, as an exact match. The real
call carries `identityName = "team_a"`, so the verify can never match a call and never fails. The `rejectionCause`
assertions are what catch a regression today.

**Fix:** four `any()`, as `:3896` has.

**Resolution:** Fixed in #791 (2026-12-18). The two `addPath` verifies give all four arguments and the
`assignProperties` one both, so each matches any call.

### 31. ✅ A failed, timed-out, or refused scrape giving back its cached HTTP client is untested

**Where:** `AgentHttpService.kt:404-412` (`fetchContent`'s `finally { onFinishedWithClient }`).

**Lets through:** the `finally` dropped. The client's entry then stays in use for good, so neither eviction nor
`close()` closes its CIO client. Each failing target leaks a client and its sockets, which piles up in an embedded agent
its host restarts.

**Fix:** after a scrape that times out, take the entry with `getOrCreateClient(ClientKey(null, null)) { error("not
cached") }`, give it back, `service.close()`, and assert `!entry.client.isActive`.

**Resolution:** Fixed in #795 (2026-12-18). `AgentHttpServiceTest` runs a refused, a timed-out, and a 413 scrape, then
asserts the shared client's entry isn't in use and that `close()` closes its client.

### 32. ✅ A metrics source that swallows the size cap's exception is untested

**Where:** `AgentHttpService.kt:313-318` (`CappedBytes.exceeded`).

**Problem:** both size-cap tests let the cap's `IOException` propagate. The code's comment promises the case where a
source catches it, or wraps it and returns, but no test has one.

**Lets through:** relying on the exception alone, which serves a silently cut body as a 200, so Prometheus ingests
partial metrics.

**Fix:** one source that swallows the `IOException` and one that rethrows it as an `IllegalStateException`. Assert a 413
for both.

**Resolution:** Fixed in #795 (2026-12-18). `MetricsSourceTest` has a source that swallows the cap's exception and
one that wraps it, and asserts a 413 for both.

### 33. ✅ The `unsuccessful` scrape outcome is never asserted

**Where:** `AgentHttpService.kt:481` and `:535` (`UNSUCCESSFUL_MSG`).

**Problem:** the `invalid_path`, `failure`, `timed_out`, and `success` outcomes are asserted. Nothing asserts
`unsuccessful` for a non-2xx answer or a 413, nor the reason "Unsuccessful response code N".

**Lets through:** a target's 404 or 500 counted as a success or a failure in `agent_scrape_request_count_total` and the
dashboard's history.

**Fix:** in the 404, 500, and 413 tests, assert `scrapeCounterMsg` and verify the counter's call.

**Resolution:** Fixed in #795 (2026-12-18). `AgentHttpServiceTest`'s 404, 500, and 413 tests assert `unsuccessful`
and verify the counter's call, and the 500 test the reason "Unsuccessful response code 500".

### 34. ✅ A keepalive kept out of the scrape backlog is untested

**Where:** `AgentGrpcService.kt:801-806`; `AgentGrpcServiceTest:868` checks the channel alone, on a relaxed mock whose
counter can't be read.

**Lets through:** the keepalive check moved below the `+= 1`. The backlog then grows by one every 30 seconds on an idle
connection, until the agent reports itself unhealthy.

**Fix:** in `AgentBacklogDriftTest`, which uses a real `Agent`, stream `[keepalive, request(1)]` and assert a backlog
of 1.

**Resolution:** Fixed in #792 (2026-12-18). `AgentBacklogDriftTest` streams a keepalive and a request through
`readRequestsFromProxy` on a real `Agent` and asserts a backlog of 1.

### 35. ✅ Failover's order, the endpoint moved before the channel is rebuilt, is unchecked

**Where:** `EndpointFailover.kt:28-31`; `EndpointFailoverTest.kt:50-61` counts calls only.

**Lets through:** the two lines swapped. The channel is then rebuilt for the backup while the cursor still names the
primary, so the agent connects to one and reports the other. `AgentProxyFailoverTest` covers A to B alone, where the
order doesn't show, and no test fails back.

**Fix:** `verifyOrder`, or a real `AgentGrpcService` with three endpoints, asserting `channel.authority()` after each
`beforeAttempt`.

**Resolution:** Fixed in #792 (2026-12-18). `EndpointFailoverTest` walks a real `AgentGrpcService` with three endpoints
through a failed connect, a refused registration, and a registered connection that drops, asserting
`channel.authority()` and the current endpoint after each `beforeAttempt`.

### 36. ✅ The agent channel's gRPC keepalive options are never checked

**Where:** `AgentGrpcServiceTest.kt:1959-1977`, "keepalive options should be applied when the channel is built",
asserts `isShutdown` and `authority()` alone. No test anywhere checks `keepAliveTime`, `keepAliveTimeout`, or
`keepAliveWithoutCalls`.

**Lets through:** the three keepalive lines in `resetGrpcStubs` deleted. An idle connection through a NAT or load
balancer is then dropped with no keepalive to keep it open.

**Fix:** `mockkObject(GrpcDsl)` to capture the builder block, apply it to a mocked `NettyChannelBuilder`, and verify
each call, and none for a value of -1. Or rename the test to what it checks.

**Resolution:** Fixed in #792 (2026-12-18). `AgentGrpcServiceTest` captures the block `resetGrpcStubs` gives
`GrpcDsl.channel` with `mockkObject`, applies it to a mock `ManagedChannelBuilder`, and verifies each keepalive call for
30/10/true, and none for -1/-1/false.

### 37. ✅ The daemon flag of the stop thread a handle abandons is untested

**Where:** `EmbeddedAgentInfo.kt:126` (`stopWithin`); `EmbeddedAgentInfoTest.kt:198` captures the thread but checks
neither its daemon flag nor its name.

**Lets through:** `isDaemon = false`. An abandoned stop then holds the host's JVM up past its platform's shutdown
window, which `stopTimeout` exists to prevent.

**Fix:** in "a stop that fails after the stop timeout is up is logged", assert `stopping.get().isDaemon` and the name
`prometheus-agent-shutdown`.

**Resolution:** Fixed in #794 (2026-12-18). That test now asserts the stop's thread is a daemon named
`prometheus-agent-shutdown`.

### 38. ✅ Tests assert absolute values on collectors the whole JVM shares

**Where:**
- `AgentTest.kt:595`, "updateScrapeResultCounter should count a result under its type…", associates every launch's data
  points by type, so another launch's series overwrites this one's.
- `ProxyMetricsTest.kt:470`, "chunkValidationFailures should increment with stage labels", asserts 1.0 and 2.0 on a
  counter that `SharedCollectors` clears only when the last `ProxyMetrics` closes.

**Lets through:** nothing yet. But each passes or fails by what earlier specs in the `unitTest` JVM left open, not by a
regression.

**Fix:** keep only `agent.launchId`'s data points, and assert deltas against a value read before the increments, as
the harness specs already do.

**Resolution:** Fixed in #793 and #794 (2026-12-18). For the proxy, #793 deletes `ProxyMetricsTest`'s absolute
`chunkValidationFailures` test, and the proxy's metric checks read deltas or a counter of their own. For the agent,
#794 has `AgentTest` read only `agent.launchId`'s series, through `registeredCounts`, whose every type starts at zero
for a new launch.

### 39. ✅ The dashboard script specs check source text, never behavior

**Where:** `ScreensScriptTest`, `AgentScreensScriptTest`, `DashboardScriptTest`.

**Problem:** they assert substrings of `screens.js` and `dashboard.js`, and no test runs them. `ScreensScriptTest:165`
pins `var rest = path.replace(/^[\/\\]+/, '');`. If `screens.js:143` then used `path` instead of `rest`, `#proxy//evil.example`
would load another site in the proxy's frame, and the spec would pass. The rule that a shown screen is never removed
(`departed`, `isShown`) is pinned the same way.

**Fix:** run a few of the functions: `pathUrl`, `departed`, and `applyAgents`. Use jsdom under the Node that
`make js-check` already uses, or the cached Playwright WebKit.

**Resolution:** Fixed in #797 (2026-12-18). `make js-tests`, in CI's `build` job, runs `screens.js` and `dashboard.js`
in jsdom with Node's test runner, on the markup the proxy renders (`ScriptFixturesTest`): `pathUrl`, `applyAgents`,
`departed` and `isShown`, and the frame drop. The source-text checks they replace are gone.

### 40. ✅ `indexOf` ordering checks pass when the call they order is missing

**Where:** `AgentScreensScriptTest:121` and `ScreensScriptTest:546`, `indexOf("measureTabs();") shouldBeLessThan
indexOf("render();")`.

**Problem:** nothing checks that `screensChanged` contains `measureTabs();`. Delete the call, and `indexOf` returns -1,
which is less than anything. The test is named "…measure the tabs only on a change".

**Fix:** a `shouldPrecede` helper that fails on -1, used for every `indexOf` ordering check in the script specs.

**Resolution:** Fixed in #797 (2026-12-18). `ScriptTestSupport.shouldPrecede` fails on a missing snippet, and every
`indexOf` ordering check in the three script specs uses it. #799 moves the seven HTML specs (`ScreensHtmlTest`,
`AgentDashboardHtmlTest`, and others), `LoginHtmlTest`, and `CiHygieneTest`'s release steps to it as well.

### 41. ✅ A changed row at a relay copy's path cap is untested

**Where:** `RelayCopy.kt:162` (`val counted = held != null || paths.size < maxPaths`); `RelayCopyTest:137` sends a full
state at `maxPaths = 2` and nothing after it.

**Lets through:** a regression to `paths.size < maxPaths`. Each changed row of an agent at exactly `maxPathsPerAgent` is
then dropped, and the copy marked `TOO_LARGE`.

**Fix:** `maxPaths = 2`, a full state of `a` and `b`, then a change to `a`'s URL. Assert `a` shows the new URL and
`partial` is null.

**Resolution:** Fixed in #797 (2026-12-18). `RelayCopyTest` changes `a`'s URL in a copy at `maxPaths = 2`: `a` shows the
new URL, `b` stays, and `partial` is null.

### 42. ✅ `RelayFootprint`'s allowances have no tripwire for a held class gaining a field

**Where:** `RelayFootprint`'s `ROW`, `SCRAPE`, `FAILURE`, `FILTER`, and the others; `RelayFootprintTest`.

**Problem:** the hostile-row tests compare the estimate with the budget using the same constants, and
`RelayFootprintTest` derives the same formula again. Neither notices the estimate falling behind the heap.

**Lets through:** a new field in `AgentPathView`, `AgentScrapeRecord`, `RegistrationFailure`, `FilterView`, or
`Setting`, with no new allowance. The guarantee that the heap held stays under 1.6 times the estimate, behind the
64 MiB and 96 MiB budgets, then loosens silently.

**Fix:** a tripwire pinning each held class's constructor parameter count, as `ScrapeResultsTest:503` does for its
class, whose message points at `RelayFootprint`'s KDoc on re-measuring.

**Resolution:** Fixed in #797 (2026-12-18). `RelayFootprintTest` pins the fields of each class a copy holds, and its
message points at `RelayFootprint`'s KDoc on re-measuring.

### 43. ✅ The relayed Scrape now's cooldown is never tested across two launches

**Where:** `RelayPages.kt:209` (the cooldown key, `"$launch/$key"`) and `:173`. The two agents in `RelayPagesTest:401`
scrape different paths. `RelayPagesTest:361` says "without spending the path's cooldown", but its launch is never
scraped again.

**Lets through:**
- A key by path alone, which lets one agent's click block every agent's `/metrics`.
- A launch whose relay is down spending the path's cooldown anyway.

**Fix:** scrape `L1/orders`, then `L2/orders`, and expect both to succeed. Take `L1`'s relay down, scrape, and bring it
back. The next scrape should go through, not get a 429.

**Resolution:** Fixed in #797 (2026-12-18). `RelayPagesTest` scrapes `orders` under `L1` and then under `L2`, both
answered. With `L1`'s relay down, a scrape is refused, and once the relay is back the same path goes through.

### 44. ✅ "Every live region" is checked for one region

**Where:** `ProxyDashboardHtmlTest:100`.

**Problem:** it asserts each id is present and that `hx-swap-oob="true"` appears somewhere, which the status span alone
does. No other test checks the agent list (`AGENT_LIST_ID`) or the detail pane (`DETAIL_ID`) is pushed out of band.

**Fix:** the `pushedIds` regex from `RelayPagesTest:113`, asserting the exact set: status, agent list, detail.

**Resolution:** Fixed in #797 (2026-12-18). `ProxyDashboardHtmlTest` asserts the exact ids a push replaces out of band
(the status bar, the agent list, and the detail pane) through `pushedIds`, now in `DashboardFixtures`.

### 45. ✅ The service discovery endpoint's test asserts only that the body has brackets

**Where:** `ProxyHttpRoutes.kt:68-74`; `ProxyHttpRoutesTest.kt:803` and `:279-351`.

**Problem:**
- The route's only test checks for `[` and `]`, not the `application/json` content type or what the body holds.
- The `ensureLeadingSlash` tests at `:279-351` test common-utils and a route the test builds itself. None starts the
  proxy's routes with an `--sd_path` lacking its slash.
- `ContainersServiceDiscoveryTest`, with a real Prometheus, would catch a wrong content type, but only in the container
  suite.

**Lets through:** in the default build, a text content type, which Prometheus's `http_sd_config` refuses, or an empty
`[]`.

**Fix:** register a path, start the real routes with `--sd_path test-sd`, GET `/test-sd`, and assert the content type
without its parameters and the parsed target and labels. Then drop the `:279-351` tests.

**Resolution:** Fixed in #793 (2026-12-18). `ProxyHttpRoutesTest` registers a path and serves the proxy's own routes at
an `--sd_path` given with and without its leading slash, and asserts the body's `application/json` content type and the
path's parsed target and labels; the `ensureLeadingSlash` tests are deleted. `ProxyOptionsTest` resolves
`proxy.service.discovery` into `sdEnabled`, `sdPath`, and `sdTarget`.

### 46. ✅ Option precedence is tested for CLI flags alone

**Where:**
- `ProxyOptions.kt:411` and on (the `grpc.*` resolutions).
- `ProxyOptionsTest.kt:155-207`, `OptionsTest.kt:180-200`, `ProxyDynamicConfigTest`.
- `BaseOptions`' `resolveIntOption`, `resolveLongOption`, `resolveStringOption`.

**Problem:**
- Five proxy gRPC settings are set through flags only, three times over: `permitKeepAliveTimeSecs`,
  `maxConnectionIdleSecs`, `maxConnectionAgeSecs`, `maxConnectionAgeGraceSecs`, and `permitKeepAliveWithoutCalls`.
  None is ever set through `proxy.grpc.*`.
- No int or string option is given a flag and a different config value to show the flag wins.
- `sdEnabled` is never resolved from `proxy.service.discovery.enabled`.
- The environment's place in the order is untested for every non-boolean option, since those read `System.getenv`
  directly.
- `ProxyDynamicConfigTest` checks only that `-D` reaches `configVals`, which is Typesafe's behavior.

**Lets through:**
- A resolution wired to the wrong config key, which silently ignores an operator's HOCON.
- The environment and config swapped, or an environment value beating an explicit flag.

**Fix:**
- One table-driven test of `-Dproxy.grpc.<key>=N` to each field.
- One giving a flag and a `-D` value for an int option and a string option.
- A pure `resolveValue(cli, unset, env, config, parse)` helper, as `resolveBoolean` has, table-tested.

Then fold `ProxyDynamicConfigTest` into these.

**Resolution:** Fixed in #793 (2026-12-18). `ProxyOptionsTest` reads each gRPC setting from its own `proxy.grpc` key,
has each flag win over a different config value, and does the same for an int and a string option. `BaseOptionsTest`
gives `resolveIntOption`, `resolveLongOption`, and `resolveStringOption` an environment, which they now take, and
asserts the flag, then the variable, then the config, with the variable parsed only when no flag is given;
`ProxyDynamicConfigTest` and `OptionsTest`'s gRPC copies are deleted.

### 47. ✅ `RecentReqsSynchronizationTest` can't catch the bug it's named for

**Where:** `RecentReqsSynchronizationTest.kt`.

**Problem:** it builds its own `EvictingQueue` and `synchronized` block. It never calls `Proxy.logActivity` or reads
the `/debug` servlet.

**Lets through:** `synchronized(recentReqs)` removed from `Proxy.kt`, the regression it's named for.

**Fix:** call `proxy.logActivity` from several coroutines while reading the debug text, and assert no
`ConcurrentModificationException` and a bounded size. Or delete the spec and its `docs/TESTING.md` entry.

**Resolution:** Fixed in #784 (2026-12-17), step 18 of the December 16 code review, as part of its #74.
`RecentReqsSynchronizationTest` is deleted. Two `ProxyTest` cases read the real `/debug` servlet: its entries newest
first with their times, as many as the queue keeps, and `logActivity` and `/debug` each waiting for the queue's lock.

### 48. ✅ The event bus test of a disconnect never removes an agent

**Where:** `ProxyEventBusTest.kt:96`, "AgentContextManager should emit on connect only".

**Problem:** it removes a context it never added, then adds it, and collects one event, so `onRemoved` never runs.

**Lets through:** `AgentContextManager` emitting an `AgentDisconnected` on a real removal. `Proxy.removeAgentContext`
emits one too, so the dashboard gets every disconnect twice. `ProxyTest:715` covers an unannounced agent alone.

**Fix:** add, then remove the context, emit a marker, and assert `[AgentConnected, marker]`. Then assert
`Proxy.removeAgentContext` of an announced agent emits exactly one `AgentDisconnected`.

**Resolution:** Fixed in #793 (2026-12-18). `ProxyEventBusTest` adds and removes a context, emits a marker, and expects
`[AgentConnected, marker]`, and `ProxyTest` expects exactly one `AgentDisconnected` before a marker when
`Proxy.removeAgentContext` removes an announced agent.

### 49. ✅ Size limits aren't tested at their exact boundary for gzip and content-type tokens

**Where:** the gzipped size limit (`unzip`'s `totalBytes > maxSize`, tested at a limit of 0 and well past it);
`ScrapeDispatch`'s `isShortToken` (`MAX_PARAMETER_VALUE_LENGTH = 64`, tested well past it).

**Lets through:** `>` becoming `>=`, which refuses a gzipped scrape of exactly the cap with a 413, or a slip in the
token length.

**Fix:** a gzipped body that inflates to exactly `maxUnzippedContentSizeMBytes` (200) and one byte more (413); `version=`
values of 64 and 65 characters (kept, dropped).

**Resolution:** Fixed in #793 (2026-12-18). `ScrapeDispatchTest` serves a gzipped body that inflates to exactly
`maxUnzippedContentSizeMBytes` and refuses one a byte longer with a 413, and keeps a 64-character `version=` value and
drops a 65-character one; `ProxyUtilsTest` has `unzip` keep a body of exactly its limit and refuse one a byte longer.

### 50. ✅ Service discovery is never tested with a consolidated path

**Where:** `Proxy.kt:538` (`buildServiceDiscoveryJson`, `vals.joinToString(", ")`).

**Lets through:** a consolidated path given two targets, one agent's name alone, or another separator in its joined
agent-name and host-name labels.

**Fix:** one consolidated path from two agents; assert one entry, whose labels are the `", "`-joined values.

**Resolution:** Fixed in #793 (2026-12-18). `ProxyTest` registers one consolidated path from two agents and asserts
`buildServiceDiscoveryJson` gives it one entry whose agent-name and host-name labels are the `", "`-joined values.

### 51. ✅ No end-to-end test of a consolidated path with one member down

**Where:** `ContainersConsolidatedTest.kt:72` (both members up); `NettyTestWithAdminMetricsTest.kt:195-234` stops one
member but checks metric series, never scraping the path.

**Lets through:** a 503 or 404, instead of the survivor's series, once a member leaves or its target fails.

**Fix:** two agents with distinct bodies. Expect both bodies, then stop one and expect a 200 with the survivor's alone.
Then point one at a dead target and expect a 200 with the other's.

**Resolution:** Fixed in #798 (2026-12-18). `AgentLossTest` serves the path with two agents over Netty, then fails
one's target, then stops that agent, expecting a 200 with the other's body alone each time.

### 52. ✅ No test runs a released agent against the checkout's proxy

**Where:** the keepalive, path-notice, and relay gates on registration flags are tested with mocks
(`ProxyServiceImplTest:1487`, `AgentGrpcServiceTest:897`). The nginx demo's 4.6.0 agent
(`demos/nginx/docker/compose.yml:124-125`) isn't in CI.

**Lets through:** a proto change, or a keepalive sent to an agent that never said it takes them, which breaks agents in
the field when their proxy is upgraded.

**Fix:** a container spec running the demo's digest-pinned `pambrose/prometheus-agent:4.6.0` against the proxy image
with `streamKeepAliveSecs=2`. Idle for several intervals, then assert scrapes succeed and no stream ended.

**Resolution:** Fixed in #798 (2026-12-18). `ContainersLegacyAgentTest` runs that image against the proxy image, and
checks throughout five idle intervals that the agent stays on its first connection, with no stream ended and no late
result, then scrapes again.

### 53. ✅ Failover is tested only from a primary that stops cleanly

**Where:** `AgentProxyFailoverTest.kt:90` (`stopSync`), `ContainersProxyFailoverTest.kt:96` (`docker stop`).

**Problem:** both stop the primary cleanly, so the agent gets an immediate reset. A partitioned or crashed primary, the
usual reason to fail over, is found only by the heartbeat and the call deadlines.

**Fix:** pause proxy A's container through the Docker client, and assert the path is served through B within a bound
derived from those settings.

**Resolution:** Fixed in #798 (2026-12-18). `ContainersProxyFailoverTest` pauses A and expects the path through B
within 32 seconds, twice what the agent's heartbeat, deadline, and reconnect settings take; it took about 13.

### 54. ✅ The container test of a passed-through 404 passes for an unregistered path

**Where:** `ContainersProxyHttpTest.kt:119`, "proxy passes through an upstream 404".

**Problem:** the proxy answers 404 for a path it doesn't know too. The agent's container waits for one "Registered"
line (`waitTimes = 1`), and `missing_target` is its third path.

**Fix:** wait until `/discovery` lists `missing_target`, then assert the 404, and that
`proxy_scrape_requests_total{type="path_not_found"}` didn't rise.

**Resolution:** Fixed in #798 (2026-12-18). The agent's container waits for all four of its paths' registrations. The
fix above had the label inverted: an upstream 404 counts as `path_not_found`, and a path the proxy doesn't know as
`invalid_path`, so the case expects the first to rise and the second not.

### 55. ✅ The Spring Boot and Ktor pages' settings tables are checked by nothing

**Where:** `website/prometheus-proxy/docs/spring-boot-starter.md:163` and `ktor-plugin.md:177`.

**Problem:** `WebsiteConfigKeysTest` reads only `proxy.` and `agent.` keys, and `ConfigFileKeysTest.kt:401` lists
`prometheus-proxy` among `NOT_SETTING_ROOTS`. So neither table's names or defaults are compared with the starter's
configuration metadata or the plugin's `FileSettings`. Both are right today.

**Lets through:** a starter property or `FileSettings` key renamed or removed, or the `stop-timeout` default changed,
with the page left behind.

**Fix:** a `misc/` spec comparing each table's names with the metadata JSON and `FileSettings`, and its defaults with
the metadata's. `evals/SettingsCheck` already matches the properties (`Release.starterProperties`).

**Resolution:** Fixed in #796 (2026-12-18). The subprojects' own tests check their pages, where the metadata and
`FileSettings` are at hand: `PropertiesPageTest` matches the starter's table with the jar's metadata both ways, and its
defaults, and `KtorPluginPageTest` matches the plugin's with `FileSettings` and the defaults the keys take. Each page is
an input of its subproject's test tasks.

### 56. ✅ The release check sees only the files already on its list

**Where:** `Makefile:66` (`RELEASE_VERSION_FILES`), `_check-version-files`, `ReleaseCheckTest`.

**Problem:** `ReleaseCheckTest` compares the three lists (`docs/RELEASE.md`'s step 2, the publishing-release skill, the
`Makefile`) for website pages only, so their other entries can drift. And nothing fails when a file off the list
hard-codes the release's version.

**Lets through:** a new demo README, plugin reference, or compose file holding `4.10.0` that the next release doesn't
bump.

**Fix:** a spec that finds `make site-version`'s version in the tracked files and requires each one to be on
`RELEASE_VERSION_FILES` or a short list of history files: `CHANGELOG.md`, `RELEASE_NOTES.md`, `upgrading.md`,
`docs/PRODUCT.md`, and `gradle.properties`. Then compare every entry of the three lists, not only the website's.

**Resolution:** Fixed in #796 (2026-12-18). `ReleaseCheckTest` compares every entry of the three lists, and runs
`_check-version-files` over each file `git grep` finds the docs' release in that's off the list and isn't history (those
five, `docs/archive/`, and the reviews), so a line the next bump would miss fails it.

### 57. ✅ The starter's stop is tested only through `toString()` and the bean's own flags

**Where:** `PrometheusProxyAgent.java:122` (`stop()` calls `started.shutdown()`);
`PrometheusProxyAgentAutoConfigurationTest.java:363-374`.

**Problem:** the tests check `stop-timeout` as `config().toString()` containing `stopTimeout=…`, and, once the context
closes, check only `isRunning()` and `agent()`, which the bean sets itself. Nothing checks `stop()` calls `shutdown()`
rather than `stop()`, or the bean's `SmartLifecycle` phase. The integration test never checks the proxy drops the path
when the context closes, as the Ktor plugin's does.

**Lets through:** a change to `started.stop()`, which ignores the property, so closing the context blocks up to 30
seconds and then throws. Or a phase change that moves the agent's stop past the web server's graceful shutdown.

**Fix:** in the integration test, close the context and assert the proxy no longer serves the path. In a unit test with
a mocked `EmbeddedAgentInfo`, verify `shutdown()`, and assert `getPhase()`.

**Resolution:** Fixed in #796 (2026-12-18). The integration test closes a second app on the same proxy and waits for its
path's 404, and the unit test asserts the started agent's own handle stops with the context, and `getPhase()`.
`EmbeddedAgentInfo` has no `stop()` (only `shutdown()` and `close()`, which calls it), so the tests check the effect,
not the call.

### 58. ✅ `agent/AgentContextTest.kt` and `agent/AgentContextManagerTest.kt` are weaker copies of the proxy's specs

**Where:** both files test `io.prometheus.proxy` classes from the `agent` package, and `docs/TESTING.md` lists both
pairs.

**Problem:** each is a thinner version of its `proxy/` namesake, and some of its tests can't fail:
- "hashCode should be consistent with equals" (`agent/AgentContextTest.kt:257-266`) asserts inside
  `if (context1 == context2)`, which two different contexts never satisfy.
- "totalAgentScrapeRequestBacklogSize should sum all agent backlogs" asserts only 0, so a getter that always returns 0
  passes.
- "readScrapeRequest should return null when no requests queued" tests an invalidated context.

**Fix:** delete both and their `docs/TESTING.md` entries, after moving anything the `proxy/` specs lack.

**Partly fixed:** in #784, step 18 of the December 16 code review: `agent/AgentContextTest.kt` is deleted, its vacuous
hashCode check with it, after its two cases the proxy's spec lacked moved to `proxy/AgentContextTest`. The
`agent/AgentContextManagerTest.kt` half stays with step 6.

**Resolution:** Fixed in #784 and #792 (2026-12-18). #792 deletes `agent/AgentContextManagerTest.kt` and its
`docs/TESTING.md` entry, after moving the one case the proxy's spec lacked, concurrent adds and removes of one
identity's contexts, to `proxy/AgentContextManagerTest`.

---

## 🔧 Low

### 59. ✅ 🐞 The starter refuses to start with a blank dashboard username, which the Ktor plugin reads as `admin`

**Where:** `PrometheusProxyAgent.java:224` (`builder.dashboardLogin(dashboard.getPassword(),
orEmpty(dashboard.getUsername()))`); `FileSettings.kt:70` (`?: "admin"`); `BaseOptions.kt:769`.

**Problem:** the property's default is `admin`. But a value set blank, such as `username: ${DASHBOARD_USER:}`, goes
through as `""`, and the agent refuses it: "agent.dashboard.username (DASHBOARD_USERNAME) is empty, with
agent.dashboard.password set". Everywhere else the starter reads a blank property as unset (`isBlank`, `:187-262`), and
the Ktor plugin reads a missing username as `admin`. Neither subproject tests the case.

**Fix:** read a blank username as unset (`blankToNull`, then the builder's default), and test a blank username with a
password in both subprojects.

**Resolution:** Fixed in #765 (2026-12-16). The starter calls the builder's `dashboardLogin(password)` for a blank
username, so the login keeps `admin`. A test in each subproject checks a blank username with a password; the Ktor
plugin's `FileSettings.string` already read a blank value as unset.

### 60. ✅ 🐞 A login's `next` with `%2e%2e` segments lands outside the dashboard's base

**Where:** `DashboardServer.kt:1296` (`isDashboardPage`).

**Problem:** it refuses literal `.` and `..` segments only. `"/dashboard/%2e%2e/other"` passes, and a browser resolves
`%2e%2e` as `..`, so the login lands on `/other`. That's the same origin, so no off-site redirect, but it's outside the
base the `"/dashboard/../other"` test case means to keep. Found by reading; not run.

**Fix:** compare segments after percent-decoding them, ignoring case. Test `%2e%2e`, `.%2E`, and `%2e`.

**Resolution:** Fixed in #789 (2026-12-18). `isDashboardPage` reads a segment as `.` or `..` once `%2e` is decoded, in
either case, so such a `next` goes to the dashboard, as one written with dots does. `DashboardServerTest` tests
`%2e%2e`, `.%2E`, and `%2e`, and keeps `%2e%2e%2e`, `a%2eb`, and `v1.2`. The same review of #789 found a `..` before a
fragment, as in `/dashboard/..#x`, let through too, since only the query was cut off before the check; `safeNext` now
cuts the fragment as well, and a test covers it.

### 61. ✅ 📄 `AGENTS.md` names `recount` and `dropCopy`, which no longer exist

**Where:** `AGENTS.md:376-377` (Agent screens).

**Problem:** it says `AgentRelayRegistry` counts the copies' total "after each update a copy applies (`recount`)" and
lets go of it "whenever a copy goes (`dropCopy`, the only way to drop one, or the total drifts)". Neither function is in
the source. `AgentRelayRegistry.heldBytes` adds up the copies each time it's read, and `AgentRelayRegistryTotalTest:145`
checks every way a copy goes.

**Fix:** describe the total as `heldBytes` computes it.

**Resolution:** Fixed in #765 (2026-12-16). `AGENTS.md` says the registry reads the total from the copies, under its
lock, as each update applies (`heldBytes`).

### 62. ✅ A dashboard socket whose write fails ending its session is untested

**Where:** `DashboardServer.kt:874-881` (`write`'s `onFailure`). Kover shows lines 879–881 never ran.

**Lets through:** a gone browser's session not ended, so it counts against `maxSessions` until its socket times out.

**Fix:** a session whose outgoing channel is closed: assert the session is removed and the count goes down.

**Resolution:** Fixed in #789 (2026-12-18). `DashboardPushTest` has `SessionOutbox.drain` send to a closed and to a
cancelled channel (a MockK constructor mock) while the page keeps its socket open: the page is ended, its connection
dropped, and its `maxSessions` slot given up to the next page.

### 63. ✅ Proxy gRPC, auth, and chunking: smaller gaps and weak tests

- **Throttle:** `logResponseStreamFailure`'s quiet `CANCELLED` (`ProxyServiceImpl.kt:690-699`) is never sent one.
  Expect no ERROR for `CANCELLED`, and one for `UNAVAILABLE`.
- **Refusal message:** the shared-token refusal (`AgentAuthManager.kt:137-145`) should name identities, never the
  token. `AgentAuthManagerTest:327` and `:343` check only that it throws.
- **Metrics wiring:** how refusals reach `proxy_agent_auth_failures_total{reason}`, and failed handshakes reach
  `proxy_tls_handshake_failures_total{reason}` (`ProxyGrpcService.kt:101`, `:116-119`): the mocked proxy never runs its
  metrics block. Use `CountingProxyMetrics`.
- **Connection limits wiring:** `applyConnectionLimits(options.transportFilterDisabled)` (`ProxyGrpcService.kt:141`) is
  tested with literal flags, so a dropped or inverted call is missed.
- **Registration side effects:** `registerAgent`'s `noteAgentChanged` and `AgentRegistered` event
  (`ProxyServiceImpl.kt:245`, `:256`) aren't verified, so service discovery could keep an agent's old name.
- **Log escaping:** `shownAgentId`'s escaping (`ProxyServiceImpl.kt:989`) is checked for length alone (`:1677`,
  `:1742`). Put CR and LF in those agent IDs.
- **Can't fail:**
  - The tests at `:2008`, `:2036`, `:2456`, and `:2468` assert only `EMPTY_INSTANCE`. `:2468` is named for
    suppressing an error but captures no logs; give it its twin's (`:2318`) log check, and drop `:2008` and `:2036`
    (`:2842` covers them).
  - `ProxyServerTransportFilterTest.kt:249`'s `agentContextSize shouldBe 0` can't fail, since pending contexts aren't
    counted. Assert `getAgentContext(id).shouldBeNull()`.
  - `ProxyServiceImplTest.kt:3177` and `:3216` pass with the connection-owner check deleted. Assert
    `bindingMismatchCount("writeChunkedResponsesToProxy")` is 1.
- **Lincheck copies:** `ChunkedTransferLifetimeLincheckTest.kt:97-111` model-checks hand copies of `readHeader` and
  `readChunk`, and the `readChunk` copy already differs from the product's (`getScrapeRequest`, `chargeChunk`).
  Extract the steps into functions both call.
- **Thread-local context:** `Context.attach()` and `detach()` wrap suspend calls in `onConnection`
  (`ProxyServiceMessages.kt:19`), `asIdentity` (`:3780`), and nine inline blocks. That works only while each test
  resumes on its thread. Use the file's `GrpcContextElement` helpers.
- **Near-duplicates:**
  - `ProxyServiceImplTest`: 663/684, 1804/1821, 2239/2798, 2260/2821, 2036/2842.
  - `ProxyServerTransportFilterTest`: 105/235.
  - `ChunkedContextTest`: 420/440/561.
- **Odds and ends:**
  - `shouldNotBeNull` on non-null values at `AgentAuthServerInterceptorTest:76` and `ChunkedContextTest:55`, `:209`.
  - An unbounded `delay` poll at `:1177`.
  - `ProxyGrpcServiceTest:223-267` stops its servers outside a `finally`.

**Resolution:** Fixed in #791 (2026-12-18). Each item has its test or fix in `ProxyServiceImplTest`,
`ProxyGrpcServiceTest`, `AgentAuthManagerTest`, `ProxyServerTransportFilterTest`, `ChunkedContextTest`, and
`AgentAuthServerInterceptorTest`, the connection-limits wiring checked through a scoped `mockkObject` of the companion.
For the Lincheck copies, the reader's steps are now `openTransfer` and `keepChunk` (`ChunkedTransferSteps.kt`), which
the spec calls too.

### 64. ✅ Proxy registry and budgets: smaller gaps and weak tests

- **Stale agents:** `AgentContextManager.findStaleAgents` (`:220`) has no direct test, and the cleanup tests mock
  `inactivityDuration`, so the strict `>` at `maxAgentInactivitySecs` is untested. Test with `TestTimeSource` contexts at
  the limit, past it, and after a heartbeat.
- **Skipped eviction:** the cleanup service skipping an agent with activity since its stale check
  (`AgentContextCleanupService.kt:61-63`, never run) is untested.
- **Consolidated reclaim:** `reclaimRejection` answering null for a consolidated entry (`ProxyPathManager.kt:638-639`,
  never run) is untested.
- **"Finding 7":** the test at `ProxyPathManagerTest.kt:2103` stubs `getAgentContext`, which `removeFromPathManager` never
  calls; its body is the ordinary sweep of `:988`. The same dead stub is at `:993`, `:1014`, `:1033`, `:1064`, `:2077`,
  and `:2208`. Use a real, invalidated context, and assert the entry, count, and bytes go.
- **Can't fail:**
  - `ProxyPathManagerTest:2289` and `:2758` invalidate `oldAgent` and then assert it's invalid.
  - `:2073` and `ScrapeRequestWrapperTest:187` assert nothing.
  - `proxy/AgentContextTest:509` asserts a `ConcurrentLinkedQueue`'s size isn't negative, while `queuedCount`, the
    counter that can drift, goes unobserved.
  - `proxy/AgentContextManagerTest:566` promises no warning or error logs but captures none.
- **Waits:** `ScrapeRequestWrapperTest.kt:162` passes after its 5-second timeout even if `closeChannel()` no longer wakes
  the waiter. Assert it returns within a second, as `proxy/AgentContextTest:301` does.
- **Replaced scrape:** `admit` giving back a replaced wrapper's result bytes (`ScrapeRequestManagerTest:566`) uses mock
  wrappers whose `releaseResult` does nothing. Use two real wrappers with one scrape ID.
- **Budget edges:**
  - A consolidated joiner refused for the labels the path keeps (only accepted, `:1742`).
  - `chargeResult` with a negative difference.
  - `ScrapeRequestManagerLincheckTest`'s `answer()` sends no content, so nothing is charged under concurrency.
- **Near-duplicates:**
  - `ScrapeRequestManagerTest`: the Bug #15 pair (`:327`, `:355`) and Bug #5 trio (`:401`, `:413`, `:424`). `:105`
    never asserts `assignScrapeResults` is false for an untracked ID.
  - `ScrapeRequestWrapperTest`: `:210` and `:223` repeat `:142` and `:154`, and `:251` repeats `:262`.
  - `ProxyPathManagerTest`: the M1 trio (`:2157-2221`) repeats `:721`, `:886`, and `:1058`.
- **Hygiene:** `AgentContextCleanupServiceTest` starts real service threads outside `try/finally`. `ScrapeRequestWrapperTest`
  sleeps in coroutines (`:146`, `:166`, `:214`) and on the wall clock (`:134`).

**Resolution:** Fixed in #790 (2026-12-18). Every item has a test that can fail: `findStaleAgents` at, past, and after
the limit; the skipped eviction's DEBUG line; a consolidated reclaim; the "Finding 7" sweep with a real invalidated
context and no dead stubs; the tautologies asserting counts, bytes, orphan removal, `queuedCount`, and log levels; a
wait returning within a second (the `closeChannel()` test went with `closeChannel` in #773); real wrappers for a
replaced scrape; the budget edges, with bodies in the scrape Lincheck spec's answers; the near-duplicates merged or
removed; and the service runs in a `finally`, with no sleeps.

### 65. ✅ Proxy HTTP, options, and metrics: smaller gaps and tests that can't fail

- **`ProxyHttpConfigTest`:** about 14 tests can't fail against the proxy's code (`:98`, `:105-161`, `:358`, `:387-419`,
  `:503-519`): Ktor's own constants, a StatusPages handler the test installs itself, `String.startsWith`. Meanwhile
  the proxy's CallLogging filter is never installed in a test. Delete them, and add one test with the real CallLogging
  config, a scrape, and another request.
- **`ProxyMetricsTest`:** nine "should be initialized" tests (`:148-190`, `:376-395`) and the increment and observe
  tests (`:399-500`) test the Prometheus client. `:441` and `:458` write labels directly, past `pathSeries` and the
  path budget. Test `observeLatency` and `observeBytes` for a registered and an unregistered path instead.
- **Client-cancelled scrapes:** a client-cancelled scrape's request count and latency (`ProxyHttpRoutes.kt:218-238`;
  Kover shows `:235` never ran) aren't asserted. `InProcessClientCancelledScrapeTest` checks the path's history alone.
- **`missing_results`:** the 503 (`ScrapeDispatch.kt:202-208`, never run) is untested.
- **Fixed delays:**
  - `ScrapeDispatchTest.kt:441`, `:458`, and `:531` invalidate or stop after a fixed `delay(200.milliseconds)`. On a
    slow runner that lands before the request is queued, and the test passes on the pre-queue check. Wait with
    `eventually` until it's queued.
  - `ScrapeDispatchTest.kt:302` tests `AtomicBoolean` through reflection; `:1579` tests the behavior.
- **Tautologies:**
  - Data-class checks: `ScrapeDispatchTest.kt:212-256` and `:260-297`, the latter `AgentContext`'s.
  - `ProxyHttpRoutesTest.kt:355-389`.
  - `ProxyUtilsTest.kt:131`, `:153`, and `:164`.
- **Weak assertions:**
  - `ProxyUtilsTest.kt:115` verifies a call without its `type` label.
  - `:211` never reads the response's content type.
  - `ProxyTest.kt:592` stubs `Proxy.metrics` and calls the stub.
  - `:796` asserts nothing.
  - The Bug #20 tests (`:739-792`) say themselves that the order isn't tested.
- **`ProxyHttpService`:** `idleTimeout` reaching the engine's connector, and `proxy.http.host` setting the bind address,
  are untested. Start it on `127.0.0.1` and port 0, and assert both.
- **Hygiene:**
  - `ProxyHttpRoutesTest` has two `init {}` blocks, and `:515-652` repeats boilerplate `withScrapeRoutes` covers.
  - Reflection reaches `getFormattedLog`, which is `internal`.
  - `ProxyMetricsLincheckTest` clears the default registry in a lazy and never closes its proxy's metrics, which is
    harmless only because Lincheck runs in a task of its own.

**Partly fixed:** in #784, step 18 of the December 16 code review: `ScrapeDispatchTest.kt:302` is deleted, as `:1579`
tests the behavior, and `ProxyTest.kt:796`'s empty `logActivity` test is replaced by cases that read the real `/debug`
servlet.

**Resolution:** Fixed in #784 and #793 (2026-12-18). #793 deletes the tests that can't fail and adds a real CallLogging
test (`ProxyHttpConfigTest`), `observeLatency` and `observeResponseBytes` for a registered and an unregistered path
(`ProxyMetricsTest`), a client-cancelled scrape's count and latency (`ProxyHttpRoutesTest`), the `missing_results` 503
and `eventually` in place of the delays (`ScrapeDispatchTest`), the teardown order and a real `metrics { }`
(`ProxyTest`), and the bind host and idle timeout (`ProxyHttpServiceTest`). `ProxyHttpRoutesTest` has one `init {}`,
`getFormattedLog` is called directly, and `ProxyMetricsLincheckTest` closes the metrics it opens.

### 66. ✅ Agent scraping and HTTP: smaller gaps and weak tests

- **Retries:** retries on an exception, not a 5xx (`AgentHttpService.kt:591`), are untested. Use a `ServerSocket` that
  closes the first connection and answers the second.
- **Redirect limit:** `MAX_REDIRECTS` (`:634`, `:773`; Kover shows `:651` never ran) is untested. Route `/loop` to itself
  and expect a 302 after exactly six requests.
- **Cache shutdown:** `HttpClientCacheTest.kt:864` returns in microseconds whether or not the fix is there. Its real
  symptom, an ERROR on every shutdown, isn't asserted. Hold the cache's lock as `HttpClientCacheCancellationTest` does.
- **Credentials:** percent-encoded credentials (`:402`, `ClientKey`) are untested. Register `http://scraper:p%40ss@host`
  and assert the Basic header.
- **Discovery:** an ordinary exception from reconciling (`PathDiscoveryService.kt:108`) is untested; only an
  `OutOfMemoryError` is.
- **Call order:** `MetricsSourceTest.kt:330` decides which call sticks by the order two `Dispatchers.IO` tasks start in.
  Decide it from the request.
- **Registry source:** `RegistryMetricsSourceTest.kt:105` passes whether or not `isCollected` is read. Assert it's false
  first, and serve an app gauge named `agent_connected`.
- **Log throttle:** the throttle on invalid-path warnings (`:152`, `:789`, December 4 audit #12) is untested. Scrape the
  same unknown path twice and expect WARN, then DEBUG.
- **Gauges and spans:**
  - The values of `agent_scrape_backlog_size` and `agent_client_cache_size` (`AgentMetrics.kt:291-303`) are never
    asserted.
  - Neither is a dashboard scrape's lack of a fetch span, nor the span's size tags (`:172`, `:184-191`).
- **Real time:**
  - `HttpClientCacheTest.kt:121` has a real 100-millisecond idle limit, which a stall fails.
  - `HttpClientCacheCancellationTest.kt:57` waits a fixed 100 milliseconds, which its own comment says can pass on a
    broken cache. Use `TestTimeSource`.
- **Trust-all and SSL:**
  - `TrustAllX509TrustManagerTest` holds 15 tests of three no-op methods, among them a "singleton" check comparing a
    reference with itself.
  - Kover shows the warning for `http.trustStorePath` with `trustAllX509Certificates` on (`AgentOptions.kt:587-588`)
    never ran.
  - `SslSettingsTest` repeats its file-not-found cases.
- **Tautologies:**
  - `AgentMetricsTest:118-146` asserts `shouldNotBeNull` on non-null `val`s.
  - `:191` asserts only that a family exists.
  - `RequestFailureExceptionTest` tests `Exception`.
  - `AgentHttpServiceTest:1606-1616` tests the standard library.
- **Ports and cleanup:**
  - `localhost:1` (`AgentHttpServiceTest:476`, `:670`) and `PROXY_HTTP_PORT` (8080, a product default) as the target
    (`:1670`, `:1701`, `:1726`, `:1793`, `:2296`) should be `AGENT_HTTP_REFUSED_PORT`.
  - `AgentHttpServiceDashboardTest.closedPort()` targets a released ephemeral port, which another connection can take.
  - Most `service.close()` calls aren't in a `finally`, and the spy test at `:1667` never closes its service.
  - `PathDiscoveryServiceTest:322-329` is mangled.
- **Sweeper error handlers:** the cache sweeper's error handlers (`HttpClientCache.kt:71-74`, `:101-103`) never run.

**Resolution:** Fixed in #795 (2026-12-18). `AgentHttpServiceTest` covers the retry on a dropped connection, the
redirect limit, decoded credentials, the warning throttle, and the fetch span's tags, `AgentMetricsTest` the gauges,
and the new `HttpClientCacheSweeperTest`, on a test dispatcher, the shutdown and the sweeper's error handlers; the
real-time waits, tautologies, fixed ports, and unclosed services are gone, and every other item has its test.

### 67. ✅ Agent gRPC and paths: smaller gaps and weak tests

- **Interceptor guard:** `AgentClientInterceptorTest.kt`'s two "should not assign agentId when one is already set"
  tests (`:68-79`, `:113-129`) never call `onHeaders`, so the `isEmpty()` guard never runs. Fire `onHeaders` with
  another ID and assert the first stays. `:42-111` holds four near-copies.
- **"Bug #6" test:** `AgentGrpcServiceTest.kt:2005-2024` forces the bug's state by reflection and asserts the crash, so
  it can't fail if the fix goes. It also leaks the channel. Instead, make the first `channel()` throw, and assert a
  second `resetGrpcStubs()` builds a working one.
- **Lincheck gap:** `AgentConnectionContextLincheckTest.kt:94-176` doesn't race `dropUnsentResults` or
  `onUndeliveredResult`. Add a `dropUnsent()` operation and check accepted equals read plus dropped.
- **Dashboard scrape count:** a dashboard scrape's result kept out of `agent_scrape_result_count_total` (`countAs`,
  `AgentGrpcService.kt:853`) is untested.
- **Reclaim wake-up:** `AgentPathManagerTest.kt:2674-2691` applies both notices before the reclaim loop first runs, so
  removing `reclaimWake.trySend` passes. Let the loop park first.
- **Registration fields:** `proxyEndpoints`, `currentEndpointIndex`, and `agentName` at registration
  (`AgentGrpcServiceTest:810-825`) aren't asserted.
- **Fixed delays:**
  - `AgentConnectionContextTest:357-386` depends on `delay(10)` against `delay(50)`, and its comment still says
    `trySend`.
  - `:200-215` passes on the "send after close" path if the close comes first.
  - `agent/AgentContextTest:184-220` depends on the wall clock.
  - Gate them on latches or `limitedParallelism(1)`, as `:234` does.
- **Stubs that never apply:** `AgentGrpcServiceTest.kt:2122-2123` stubs the one-argument `writeResponsesToProxy(any())`.
  Its default `Metadata()` never equals the one production passes, so the stubs never apply. Use `any(), any()`.
- **Stopping agent:** a stream failure while the agent stops, and `registrationFailed` after it stopped
  (`AgentGrpcService.kt:989`, `:520`), are untested, since `isRunning = false` is never stubbed.
- **No production code:**
  - `AgentGrpcServiceTest:360-426` and `:2052-2114`, the latter testing kotlinx's `consumeAsFlow`.
  - `AgentConnectionContextTest:274-278` and `:415-444`.
  - `AgentGrpcServiceTest:235-354` holds eleven near-copies of the `parseEndpointList` tests; make them one table.
- **Cleanup:** many `AgentGrpcServiceTest` specs (`:235-354`, `:1004-1036`, `:1347-1644`) shut the service down outside
  a `finally`, where the file's `withService` helper would.
- **Disconnect log:** the channel that doesn't terminate in time (`AgentGrpcService.kt:364`) is never logged in a test.

**Partly fixed:** in #784, step 18 of the December 16 code review: the "Bug #6" test is deleted, with the channel it
leaked. `AgentGrpcServiceTest:360-426` and `:2052-2114` are deleted; its closed-context case now has writers that read
their flows to the end, so it guards the producer's close. `AgentConnectionContextTest:415-444` is deleted, and
`agent/AgentContextTest:184-220` went with its spec.

**Resolution:** Fixed in #784 and #792 (2026-12-18). In #792, `AgentClientInterceptorTest` fires `onHeaders` with
another ID and with none, and the first stays; `AgentConnectionContextLincheckTest` races `dropUnsent()` and checks
every offered result is read or dropped; and `AgentPathManagerTest`'s reclaim loop parks before each notice wakes it.
`AgentGrpcServiceTest` covers a dashboard scrape's uncounted result, the registration's fields, a registration and a
response stream the stop cuts short, the WARN for a channel that won't terminate, and a reconnect after
`GrpcDsl.channel` threw, with the endpoint tests one table and every service shut down in `withService`.
`AgentConnectionContextTest`'s fixed delays and its `backlogCapacity` test are gone.

### 68. ✅ Agent lifecycle and embedding: smaller gaps and filler

- **"Bug #5" set:** `AgentTest.kt:747-834` exercises a local `AtomicInt`, or `+=` and `-=` on the agent's field, and one
  test asserts `-3` as the expected value. None runs `Agent` code. Delete it; `:1020-1135` and the `decrementBacklog`
  clamp test the real guards.
- **Metrics gate:** `AgentTest.kt:677` stubs `Agent.metrics` and calls its stub. The real gate, `collectsMetrics` with a
  proxy path and no metrics port, is never driven through `metrics {}`.
- **Stop timeout:**
  - `EmbeddedAgentInfoTest.kt:85`'s `release.count shouldBe 1` can't fail. If `shutdown()` ignored the timeout, the
    test would hang to Kotest's timeout rather than fail. Run `shutdown()` on a future with a 5-second `get`.
  - `StartIfConfiguredTest.kt:197` checks the `stopTimeout` field, not the stop.
- **`start()` and `onFailure`:** `start()` telling no `onFailure` handler, with handlers set and a start that fails
  (`EmbeddedAgentConfig.kt:89-108`), is untested.
- **Scrape now wiring:**
  - `AgentDashboardWiringTest.kt:62` checks that Scrape now is non-null, never that the dashboard and the relay share
    one. Assert `shouldBeSameInstanceAs`.
  - `AgentScrapeNow.targetOf`'s fallback to a discovered entry, and a registration's URL beating the config's
    (`:69-76`, partly never run), are untested.
- **Wall-clock windows:** `AgentRelayTest.kt:272` depends on wall-clock windows, so dropping `conflate()` can still pass
  on a loaded runner. Use virtual time.
- **Raw `Thread`:** `AgentTest.kt:705` asserts inside a raw `Thread`, whose failure dies with it.
- **Environment:** many tests assume `PROXY_HOSTNAME`, `AGENT_TOKEN`, `AGENT_NAME`, and `SCRAPE_TIMEOUT_SECS` are unset,
  for example `EmbeddedAgentConfigTest.kt:218` and `AgentOptionsTest.kt:605`, `:772`. `configureDotEnv` gives every
  Test task a developer's `.env`. Only `CliReferenceTest` guards against it; add a shared assume.
- **Names and assertions:**
  - `AgentOptionsTest.kt:50` is misnamed: it passes `--proxy`.
  - `:232` asserts `shouldNotBeNull` on a `String`.
  - `AgentTest.kt:566`, `:573`, and `:621` assert nothing.
  - The chunk size is asserted three times (`AgentOptionsTest.kt:118`, `:124`, `:491`).
  - Defaults are asserted `shouldBeGreaterThan 0` where their documented values could be.
  - `EmbeddedAgentConfigTest.kt:328` and `:352` copy a helper.

**Partly fixed:** in #784, step 18 of the December 16 code review: the "Bug #5" set is deleted, as
`AgentBacklogDriftTest` and `AgentTest`'s `processScrapeRequests` cases guard the backlog. The raw `Thread` at
`AgentTest.kt:705` now reads `currentCacheSize()` while the test holds the cache's mutex and asserts the value on the
test thread.

**Resolution:** Fixed in #784 and #794 (2026-12-18). #794 drives `metrics { }` through `collectsMetrics` with a proxy
path and no port, bounds `shutdown()`'s wait, checks the stop and that `start()` tells no `onFailure` handler, asserts
the shared Scrape now and `targetOf`'s fallbacks, moves the relay test to virtual time, skips the option specs while the
environment sets an `EnvVars` variable, and fixes the misnamed, empty, repeated, and loose assertions. #800 replaces the
skip: the build leaves those variables out of every Test task's environment, so the specs run whatever is set.

### 69. ✅ Dashboard pages and relay: smaller gaps and loose assertions

- **Field limits:** the per-field limits below 4,096 characters (`RelayDecoder.kt:138-141`, `156`, `170-175`,
  `244-263`) aren't checked through the decoder: every row-level cut test uses `relayCut(0)` or short values. Use
  `RelayFieldLimits.of(10, 20, 30, 40)` and a 5,000-character value in every field.
- **Redact then cut:** `RelayCut.kt:64` redacts, then cuts, and no test checks the order; cut first, a URL's credentials
  survive. `relayCut(20).url("http://bob:secretpassword@host/m")` shouldn't contain `secret`.
- **Relayed scrape log:** the proxy's log line for a relayed scrape (`RelayPages.kt:180-200`, audit #23) and its
  `shownValue` on the agent's outcome and reason are untested. Capture it with a `ListAppender`.
- **Copy order:** `spareCopies`' longest-idle-first order (`AgentRelayRegistry.kt:531-534`, `:699`) passes with the
  `idleSince` key removed, since registration order is idle order in the tests.
- **Watchers:** two open pages going to one (`AgentRelayRegistry.kt:572`) is untested. An `unwatch` on any decrease
  would drop a watched copy.
- **Status only:** `AgentRelayRegistryTest:355-365` and `:423-431` assert a 503 that both paths give. Assert the reason.
- **Loose assertions:**
  - `ProxyDashboardHtmlTest:196` asserts `shouldContain "gone"`.
  - `RelayPagesTest:476` asserts `parseView("not json") shouldNotBe null`, never which view.
  - `RelayCopyTest:127-132` sends half a start to a copy unrelated to its test.
  - `AgentRelayRegistryTest:105` never shows a 64-character launch ID accepted.
- **Scrape now race:** the registry's Scrape now reply taken as its timeout fires (`AgentRelayRegistry.kt:420-422`)
  never runs.

**Resolution:** Fixed in #797 (2026-12-18). Each item has a test: the decoder's per-kind limits (`RelayDecoderTest`),
the redaction before the cut (`RelayCutTest`), the proxy's log line (`RelayPagesTest`), longest-idle order
(`AgentRelayRegistryTotalTest`), two pages going to one and the 503s' reasons (`AgentRelayRegistryTest`), exact loose
assertions, and the race in virtual time (`AgentRelayRegistryScrapeNowTest`).

### 70. ✅ `common` and `common/dashboard`: smaller gaps and weak tests

- **Missing config:** `BaseOptionsTest.kt:503` rebuilds the message's template itself. The missing-config message and
  exit (`BaseOptions.kt:920-927`, never run) aren't tested. Run `runCliMain("io.prometheus.Agent")` with no `--config`,
  and expect exit code 1 and `AGENT_CONFIG` in the output.
- **Batched push:** `DashboardServerTest.kt:55` emits on `delay(50ms)` against a real 200-millisecond batch, which a CI
  pause can merge or split. Use virtual time.
- **Tracing:** `ScrapeTracingTest.kt:287` asserts only that `newClientInterceptor()` isn't null, so a fresh `Tracing`
  passes. Make a call through it and find the span at the process's reporter.
- **Login limiter:** `LoginLimiterTest.kt` never asserts `recordFailure`'s result, which drives the one-time "Too many
  wrong dashboard logins" WARN. Expect false for failures 1 to 9, true on the 10th, and false on the 11th.
- **Export flags:** `ConfigWrappersTest.kt:172` and `:194` can't catch crossed flags, since each defaults to false. Turn
  them on one at a time.
- **Log levels:** `UtilsTest.kt:187` and `:197` check only that `setLogLevel` doesn't throw. Assert the level for each
  name.
- **`BaseOptionsTest`:** `:307` and `:316` test `URI.toURL()`. `:327`, "version flag should not trigger exitProcess",
  passes `-b`, never `-v`.
- **Tautologies:**
  - `EnvVarsTest.kt:75-123` asserts names equal themselves.
  - `:19-71` and `:127-153` pass vacuously when a variable is set.
  - The "exactly 60 entries" check is made twice (`:181`, `:248`).
  - `ConstantsTest` re-states its literals.
- **Settings schema:** `SettingsSchema` skipping its walk with WARN off is untested.

**Partly fixed:** in #789, step 2 of the plan: the batched push test runs in virtual time; the tracing test makes a
`registerPath` call through the client interceptor and finds its span; the login limiter's result is asserted before,
at, and after its limit; each export flag is turned on alone; each log level name's level is asserted; the version test
passes `-v`; `SettingsSchema` skipping its walk with WARN off is tested; and `ConstantsTest` is deleted. The missing
config, the `URI.toURL()` tests, and the `EnvVarsTest` items are open.

**Resolution:** Fixed in #789 and #799 (2026-12-18). #799 covers the rest. A standalone agent given no config, in a
forked JVM whose environment leaves out every `EnvVars` variable, names `--config` and `$AGENT_CONFIG` and exits 1, in
place of the test that rebuilt the message's template. The two `URI.toURL()` tests are deleted, since a config URL goes
through `ConfigUrlHandler.urlOf`, which `ConfigUrlTest` covers. `EnvVarsTest` reads each typed `getEnv` through a
lookup, for an unset variable, a set one, and one its type can't read, in place of the tests that passed whatever the
environment held; its name and count tautologies are deleted, and the full list of names is the one check of the set.
`getEnv(Boolean)` gained the lookup overload the other typed reads have.

### 71. ✅ Harness and containers: smaller gaps and cleanup on failure

- **Discovery end to end:** a discovered path's URL edit and removal (`AgentDiscoveryTest.kt:51-66` checks the agent's map
  against an unbound port; `ContainersDiscoveryTest.kt:41` adds only) aren't checked at the proxy. Scrape after each.
- **Cleanup on failure:**
  - `NettyTestWithAdminMetricsTest.kt:197-199` starts both consolidated agents before its `try`. If the second fails to
    connect, both leak and keep dialing the harness's gRPC port into later specs' proxies.
  - So do `AgentPathTakeoverTest.kt:50-51`, `:86-87`, and `:120-121`, and `InProcessTransportFilterDisabledTest.kt:116-117`.
  - `AgentDiscoveryTest`, `AgentPathAuthTest`, `AgentTokenAuthTest`, and `TlsMutualAuthRejectionTest` construct the agent
    before the `try`.
  - Add each service to the list right after it's built, inside the `try`, as `AgentRejectedPathRetryTest` does.
- **Dead exception handler:** `TestUtils.kt:108-115` and `HarnessSetup.kt:52-54` put a `CoroutineExceptionHandler` on a
  child of `coroutineScope`, where it's never used. A `stopSync` timeout then replaces the setup's original failure and
  can leave the agent running. The same handler is in `HarnessTests`, `BasicHarnessTests`, and
  `TlsMutualAuthRejectionTest:87`. Use `supervisorScope` and `runCatching` per service.
- **Negative checks that pass for the wrong reason:**
  - `AgentPathAuthTest.kt:40` accepts any `RequestFailureException`.
  - `InProcessTransportFilterDisabledTest.kt:121` passes for a slow agent.
  - `ContainersHttpsTargetTest.kt:101` passes for any 503.
  - Assert the cause each names.
- **OpenMetrics:** no spec has Prometheus 3 negotiate OpenMetrics through the agent and proxy, since the stubs serve
  `application/octet-stream` and Prometheus runs with `fallback_scrape_protocol`.
- **Relay transports:** the relay runs in-process only: never over Netty, with `--tf_disabled`, or from the packaged
  JARs, though every demo turns agent screens on.
- **Large payloads:** `ContainersLargePayloadTest.kt:45`, `:80-87` checks the sentinel line and the last series alone,
  and throws away the line count `largeMetricsText()` returns.
- **Eviction:** a real, connected, idle agent with paths passing `maxAgentInactivitySecs` with heartbeats off isn't
  tested. `InProcessStaleAgentCleanupTest` plants a bare context, and `InProcessHeartbeatEvictionTest` fakes the
  heartbeat.
- **Minor:**
  - `ContainersNginxTest.kt:64` waits a fixed 25 seconds, where `continually` would fail at the first cut.
  - `BasicHarnessTests.kt:78` scrapes the literal port 33.
  - `unregisterPath` isn't in a `finally` (`BasicHarnessTests.kt:83`, `HarnessTests.kt:215`).

**Partly fixed:** in #784, step 18 of the December 16 code review: the dead `CoroutineExceptionHandler` is gone.
`TestUtils.stopAll` stops every service whatever another stop does and throws the first failure with the rest
suppressed, and `TestUtils.withTeardown` keeps a test's own failure over a failed stop (`StopAllTest`).

**Resolution:** Fixed in #784, #798, and #801 (2026-12-18). In #798, `AgentDiscoveryTest` scrapes through the proxy
after each change, `TestUtils.withServices` stops each service built in the specs named, the negative checks
assert their causes, and new cases cover OpenMetrics, the relay over Netty with the transport filter on and off, and
eviction. #801 adds `ContainersAgentScreensTest`, the relay from the packaged JARs.

### 72. ➖ `misc/` checks and the subprojects: smaller gaps and fragile parsers

- **Embedded HOCON:** the HOCON inside YAML, the Helm charts' `config: |` values and the docs' YAML blocks
  (`onboarding.md:167`, `kubernetes.md`), is never checked against `config/config.conf`. `ConfigFileKeysTest` reads only
  fences tagged `hocon`. Extract those strings and run them through the same check.
- **Ktor plugin:**
  - `PrometheusProxyAgentConfigTest.kt:199`, "enabled and required that aren't true or false fail at once", tries
    `enabled` alone.
  - `KtorPluginExamplesTest.kt:60-70` checks every key of the page's config but `token`, and never asserts
    `FileSettings.unknownKeys` is empty for it.
  - `AgentLifecycle`'s `it === application` filters on `ApplicationStopping` and `ApplicationStopped` (`:76-78`) are
    untested; `AgentLifecycleTest:57` covers `ApplicationStarted`'s.
- **CLI Reference:** `CliReferenceTest.kt:81` and `:131-146`: if a role's options fail to build for another reason, its
  flag and its `-D` form fail alike, and every row of the role compares equal. Only the agent role has a sentinel that
  can fail (`:231-232`); add one for the proxy.
- **Untested pins:**
  - Nothing compares `ZIZMOR_IMAGE` (`Makefile:183`) with `zizmor.yml`'s `version`, which `AGENTS.md` says change
    together.
  - Nothing pins `agent-legacy` to 4.6.0 (`demos/nginx/docker/compose.yml:125`) or checks Dependabot's ignore for it.
  - Nothing checks `docs/packages.md` links every public type and only those, as `AGENTS.md` requires.
- **Fragile parsers:**
  - `AgentSkillTest` compares unindented fences only.
  - `CiHygieneTest`'s `MAKE_ASSIGNMENT` ignores `?=`, so an `*_IMAGE ?=` would escape the digest rule.
  - `DashboardMetricNamesTest`'s `demoSources` is a hand-kept list, and its selector tests don't assert they matched
    anything.
- **Website snippets:** the `website/` and `hosts/` snippets are compiled, never run, by design. Running them against a
  closed port, as `MetricsSourceTest` does for the source examples, would catch a snippet that compiles but closes
  before use.

**Partly fixed:** in #796: everything but the website snippets. `ConfigFileKeysTest` checks the HOCON YAML holds; the
Ktor plugin's specs check `required` alone, the examples' token and unknown keys, and the stop events' filters; the
proxy has a CLI Reference sentinel; `CiHygieneTest` pins zizmor and `agent-legacy` and reads every make operator;
`PackagesDocTest` checks `docs/packages.md`; `AgentSkillTest` reads indented fences; and `DashboardMetricNamesTest`
finds the demos' files and requires its selectors to match.

**Resolution:** Won't fix the rest (2026-12-18): the `website/` and `hosts/` snippets aren't run. CI compiles them, the
build every one and `make consumer-check` the embedded agent's as an app's own project does, so one that no longer
matches the API fails; `MetricsSourceTest`, `KtorPluginExamplesTest`, and `StarterExamplesTest` run the source, Ktor
plugin, and starter examples.

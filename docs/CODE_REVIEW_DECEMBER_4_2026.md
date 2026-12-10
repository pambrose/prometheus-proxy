# Prometheus-Proxy Security Audit (OWASP Top 10:2025) — December 4, 2026

**Status:** 44 findings — 40 resolved, 1 partly fixed, 1 won't fix, 2 open (9 medium, 20 low, 15 info; none high).

**Progress:** resolved #1, #10, and #32 in #707; #5, #7, and #17 in #708; #6 and #40 in #709 and #710, reopened before 4.10.0 when the agent went back to Ktor CIO; #3, #20, #21, and #37 in #711; #2, #22, and #35 in #712; #4 in #714; #11 in #715; #8 and #29 in #716; #9 in part in #716, the signing it changed put back on 2026-12-09; #26, #27, #28, #41, and #44 in #718; #16, #18, #19, and #33 in #720; #12, #13, #14, #15, and #38 in #722; #23 in #712 and #723; #34 in #711 and #723; #24 in #724; #25 in GitHub's settings; #30 in #725 and #726; #31 in #725; #36 and #42 in #727; #43 in #728. #39 won't fix. #9 is partly fixed. #6 and #40 are open.

**Date:** 2026-12-04

**Scope:** `develop` at `9dc9d3f3`: the 4.9.0 release (2026-12-03) plus the docs hotfix merged back since. That covers about 37,700 lines of main source across the root project, `:ktor-plugin`, and `:spring-boot-starter`. It also covers the Gradle build, the nine workflows and Dependabot, the Dockerfiles, both Helm charts, the demos and examples, and the docs site. The write-ups are grouped by OWASP Top 10:2025 category, most severe first within each. Paths are relative to `src/main/kotlin/io/prometheus/` unless they start at the repository root.

---

## 📋 Summary

✅ = fixed · 🔶 = partly fixed · ➖ = won't fix · ⬜ = open

| #  | Finding | OWASP | Component | Severity | Status |
|----|---------|-------|-----------|----------|--------|
| 1  | Relay keepalive updates parse at about 83× their wire size and are accepted forever, even with agent screens off | A06 | Proxy relay | medium | ✅ |
| 2  | Relay changes aren't throttled; each one rebuilds a snapshot under the registry lock and re-renders every viewer | A06 | Proxy relay | medium | ✅ |
| 3  | A WebSocket client changing `seq` beats the #40 throttle and gets the full Paths table on every message, on each of its sessions | A06 | Dashboard | medium | ✅ |
| 4  | The default path limits let one agent connection hold more than the shipped chart's heap | A06 | Proxy | medium | ✅ |
| 5  | A hostile proxy can split the agent's request to a target with CRLF in the query | A01 | Agent | medium | ✅ |
| 6  | A hostile target can exhaust the agent's heap with endless response headers | A06 | Agent | medium | ⬜ |
| 7  | A hostile proxy can exhaust the agent's heap through unbounded Scrape now replies and result queues | A06 | Agent | medium | ✅ |
| 8  | Release JARs and images can't be verified, and the release can be overwritten | A08 | Release | medium | ✅ |
| 9  | No Gradle dependency verification, while the release build holds the signing key | A03 | Build | medium | 🔶 |
| 10 | The agent gRPC port runs on gRPC's defaults: no limit on streams, resets, idle time, or message size | A02 | Proxy | low | ✅ |
| 11 | Consolidated fan-out and the global in-flight limit let one identity starve others | A06 | Proxy | low | ✅ |
| 12 | WARN and ERROR lines with no throttle let anyone flood the logs | A09 | Proxy | low | ✅ |
| 13 | A malformed percent-escape logs a stack trace with raw control characters, before any login | A10 | Proxy, dashboards | low | ✅ |
| 14 | The agent logs text from the proxy, targets, and clients unescaped, a forwarded token included | A09 | Agent | low | ✅ |
| 15 | DEBUG logs the agent token and TRACE logs target credentials, contrary to the docs | A09 | Agent, proxy | low | ✅ |
| 16 | The discovery file is parsed as full HOCON, so its writer can read the agent's secrets | A08 | Agent | low | ✅ |
| 17 | A metric-filter regex can run quadratically on a hostile target's metric names, past the timeout | A06 | Agent | low | ✅ |
| 18 | A config URL over plain http is accepted without a warning | A08 | Agent, proxy | low | ✅ |
| 19 | An agent with neither TLS nor a token starts without a warning, and TLS can't use the system trust store | A04 | Agent | low | ✅ |
| 20 | The overall login limit lets an attacker refuse every login, a correct one included | A07 | Dashboard | low | ✅ |
| 21 | No Content-Security-Policy backstop on pages that render hostile agent text | A02 | Dashboard | low | ✅ |
| 22 | An agent can take a gone agent's screens tab by name, and with auth off its launch | A01 | Proxy relay | low | ✅ |
| 23 | Relay abuse and failed TLS handshakes leave no log line or metric | A09 | Proxy | low | ✅ |
| 24 | A maintainer's `@claude` on hostile text can reach a write-capable token | A08 | CI | low | ✅ |
| 25 | Secret scanning is off, the default workflow token can write, and Actions may approve PRs | A02 | GitHub settings | low | ✅ |
| 26 | No NetworkPolicy option, though the security guide recommends one | A02 | Helm charts | low | ✅ |
| 27 | The Quick Start's Docker commands publish the unauthenticated ports on every interface | A02 | Docs | low | ✅ |
| 28 | `examples/cloud-proxy/.env` isn't git-ignored | A02 | Repo | low | ✅ |
| 29 | Dependabot ignores every netty-tcnative update | A03 | Build | low | ✅ |
| 30 | Any identity can learn other identities' paths, agent IDs, and identity names | A01 | Proxy | info | ✅ |
| 31 | The path rules accept `.`, `..`, and Unicode format characters | A05 | Proxy | info | ✅ |
| 32 | No startup warning for `transportFilterDisabled` with fewer than two agent identities | A02 | Proxy, agent | info | ✅ |
| 33 | An enabled dashboard's defaults allow DNS rebinding | A02 | Dashboard | info | ✅ |
| 34 | Successful logins aren't logged, and security metrics have no alert rules | A09 | Proxy, agent | info | ✅ |
| 35 | A relayed agent's Scrape now refusal status passes through, and the viewer's IP address goes to the agent | A05 | Proxy relay | info | ✅ |
| 36 | The configured base path is written raw into a style block | A05 | Dashboard | info | ✅ |
| 37 | Responses advertise `Server: Ktor/3.6.2` | A02 | Proxy, dashboards | info | ✅ |
| 38 | The HTTP catch-all swallows JVM Errors | A10 | Proxy | info | ✅ |
| 39 | The scrape port has no client allowlist | A06 | Proxy | info | ➖ |
| 40 | TLS to targets goes no higher than 1.2 and offers non-forward-secret suites | A04 | Agent | info | ⬜ |
| 41 | Actuator's sanitizer misses keys ending in `pem` | A02 | Spring Boot starter | info | ✅ |
| 42 | kotlinx-html passes `\&` through raw, a latent risk if agent text reaches a URL attribute | A05 | Dashboard | info | ✅ |
| 43 | Dependency watch list: Jackson 2.23.1, the `ktor-server` umbrella artifact, Mermaid without SRI, CodeQL off | A03 | Build | info | ✅ |
| 44 | The nginx example isn't digest-pinned and names a maintainer's host | A02 | Examples | info | ✅ |

---

## 🧭 Headline

The audit found **44 issues: none High, 9 Medium, 20 Low, and 15 Info**. None of them gets around authentication, agent binding, path authorization, or the dashboards' escaping. Seven of the Mediums are cheap ways to exhaust memory: four on the proxy, set off by a hostile agent or a dashboard client, and three on the agent, set off by a hostile proxy or target. The other two are supply-chain gaps in how releases are built and published.

The security controls are sound; what the system lacks is limits on resources. Five risks stand out.

- **A hostile agent can exhaust the proxy's memory cheaply (#1, #2, #4).**
  - A relay keepalive message of under 4 MiB makes the proxy allocate 332 MB, and the relay accepts such messages forever, even with agent screens off.
  - Relay changes aren't throttled, and each one re-renders every viewer's page.
  - The default path limits let one connection hold more memory than the shipped chart's whole heap.
  - With auth off, the default, anyone who can reach port 50051 is an agent.
- **A dashboard client can do the same through the WebSocket (#3).** Changing `seq` with each message beats the November #40 throttle, so each of 50 sockets gets the whole Paths table ten times a second.
- **The agent trusts the proxy more than the docs say (#5, #7, #19).** gRPC runs without TLS by default, and an agent with neither TLS nor a token starts without a warning. In that state, whoever answers as the proxy can:
  - split the agent's requests to its targets with CRLF in the query, reaching any method, path, and virtual host on the target's port;
  - exhaust the agent's heap through unbounded Scrape now replies.

  An embedded agent's heap is the host application's.
- **A hostile target can crash the agent (#6).** Ktor CIO caps the length of each response header but not how many headers there are, so endless headers run the agent out of memory within the scrape timeout.
- **Releases can't be verified (#8, #9).** The GitHub release JARs and Docker images carry no checksums or signatures, and the release can be overwritten. The build runs about 15 third-party plugins, with no dependency verification, in the JVM that holds the GPG signing key.

The controls that matter most all hold: constant-time token and password comparisons, `SecureRandom` sessions, context-correct escaping of every relayed string, SHA-pinned least-privilege CI, and hardened charts. As of today, no dependency has a known advisory that reaches this code.

**Checks against earlier fixes.** The November 26 security fixes all hold (#37 to #43), with two partial exceptions. The #40 WebSocket throttle can be beaten by a client that keeps changing its `seq` value (#3). The #42 log escaping misses exception messages (#13, #14).

---

## 🗺️ Plan: Order of Fixing

Eleven steps, each sized for one pull request into `develop`. All nine Mediums land in the first two waves. Steps in the same wave touch different files, so they can be worked in parallel. A finding listed under two steps is split between them, as each step's theme says.

| Step | Findings | Theme | Touches | Wave | Status |
|------|----------|-------|---------|------|--------|
| 1 | #1, #10, #32 (proxy side) | gRPC server limits, relay stream checks, proxy startup warnings | `ProxyGrpcService.kt`, `RelayStreams.kt`, `ProxyOptions.kt`, `config/config.conf`, the configuration pages | A | ✅ #707 |
| 2 | #3, #20, #21, #34 (login logs), #37 | Dashboard push throttle, login limiter, security headers | `DashboardServer.kt`, `ProxyPageView.kt`, `ProxyDashboardHtml.kt`, `PathTableHtml.kt`, `LoginLimiter.kt`, `ProxyHttpConfig.kt` (`DefaultHeaders`) | A | ✅ #711 |
| 4 | #5, #6, #7, #17 | The agent against a hostile proxy and target | `Utils.kt`, `AgentHttpService.kt`, `AgentRelay.kt`, `AgentConnectionContext.kt`, `Agent.kt`, `MetricFilter.kt` | A | 🔶 #708; #6 reopened |
| 5 | #16, #18, #19, #32 (agent side), #33 | Config trust, the system trust store, agent and dashboard startup warnings | `FileDiscoverySource.kt`, `BaseOptions.kt`, `AgentOptions.kt`, `AgentGrpcService.kt` | A | ✅ #720 |
| 6 | #8, #9, #29 | Release integrity and build verification | `Makefile`, `gradle/verification-metadata.xml`, `gradle-wrapper.properties`, `settings.gradle.kts`, `.github/dependabot.yml`, `docs/RELEASE.md` | A | 🔶 #716 |
| 10 | #24, #25 | CI and repository settings | `.github/workflows/claude.yml`, plus GitHub settings, changed by hand rather than in a PR | A | ✅ settings, #724 |
| 3 | #4, #11 | Path and in-flight byte budgets, cached discovery JSON | `ProxyPathManager.kt`, `ScrapeDispatch.kt`, `Proxy.kt`, `ProxyOptions.kt`, `charts/prometheus-proxy/values.yaml`; run `make tla-checks` if registration changes | B, after 1 | ✅ #714, #715 |
| 7 | #26, #27, #28, #41, #44 | Deployment and docs defaults, the Quick Start's checksum check | `charts/*`, `getting-started.md`, `.gitignore`, `nginx/`, `spring-boot-starter.md` | B, after 6 | ✅ #718 |
| 8 | #2, #22, #23 (relay), #35 | Relay update throttling, identity on tabs, relay logging | `RelayCopy.kt`, `AgentRelayRegistry.kt`, `RelayStreams.kt`, `RelayPages.kt`, `DashboardServer.kt` (`targetedChanges`), `screens.js`, `ScreensHtml.kt` | B, after 1 and 2 | ✅ #712 |
| 9 | #12, #13, #14, #15, #23 (TLS), #34 (alerts), #38 | Log hygiene and alerting | `ProxyUtils.kt`, `ProxyServiceImpl.kt`, `ProxyHttpConfig.kt`, `ScrapeResults.kt`, `AgentHttpService.kt`, `AgentGrpcService.kt`, `AgentPathManager.kt`, `logback.xml`, `grafana/alerts.yml`, the security guide | B, after 4 and 5 | ✅ #722, #723 |
| 11 | #30, #31, #36, #39, #40, #42, #43 | Info-level hardening | `ProxyServiceImpl.kt`, `ProxyPathManager.kt`, `AgentValues.kt`, `ProxyDashboardCss.kt`, `build.gradle.kts` | C, after 8 and 9 | ✅ #30 in #725 and #726; #31 in #725; #36 and #42 in #727; #43 in #728; #40 reopened; #39 won't fix |

Step 1 goes first because it closes the cheapest attack on the proxy, #1, and adds the gRPC limits that later steps assume. Step 6's checksums have to exist before step 7's Quick Start can show the check. Step 10's settings, and turning on immutable releases and a tag ruleset from step 6, are clicks in GitHub, not code.

### Parallel Waves

- **Wave A (no dependencies):** Steps `1`, `2`, `4`, `5`, `6`, `10`
- **Wave B:** Steps `3` (after 1), `7` (after 6), `8` (after 1 and 2), `9` (after 4 and 5)
- **Wave C:** Step `11` (after 8 and 9)

The six steps that hold the nine Mediums, `1`, `2`, `3`, `4`, `6`, and `8`, all sit in Waves A and B.

---

## 🔬 How This Audit Was Done

Six read-only audit tracks covered `develop` at `9dc9d3f3` in parallel, each against the OWASP Top 10:2025 categories. Every High and Medium finding was then checked by hand against the source before it went into this document.

| Track | Scope | Main categories |
| --- | --- | --- |
| 1. Proxy gRPC boundary and scrape port | `proxy_service.proto`, `Proxy.kt`, `proxy/` outside `dashboard/` and `relay/`, gRPC server limits | A01, A05, A06, A07, A10 |
| 2. Agent-screens relay | `agent/relay/`, `proxy/relay/`, `RelayPages`, relayed pages drawn in the proxy's origin | A01, A05, A06, A10 |
| 3. Dashboards as a web app | `common/dashboard/`, `proxy/dashboard/`, `agent/dashboard/`, `bar.js`, `screens.js`, `dashboard.js` | A01, A02, A05, A07 |
| 4. Agent outbound, TLS, secrets, embedding | `AgentHttpService`, `AgentGrpcService`, `TlsMaterial`, `BaseOptions`, `ktor-plugin/`, `spring-boot-starter/` | A01 (SSRF), A04, A08, A09 |
| 5. Supply chain, CI/CD, packaging, deployment | Gradle build and catalog, workflows, Dependabot, Dockerfiles, Helm charts, demos, docs site | A02, A03, A08 |
| 6. Logging, errors, hostile proxy and target, defaults | Cross-cutting across the whole codebase | A06, A09, A10 |

**Threat actors.** Each track considered:

- an unauthenticated client of the agent gRPC port (50051)
- an authenticated but malicious agent, limited by its `proxy.auth` path globs
- a client of the scrape port (8080), which is open by design, so only impact beyond what `SECURITY.md` documents counts
- a hostile scrape target
- a hostile proxy, or a man in the middle on gRPC without TLS
- a malicious website visited by a dashboard user
- a compromised dependency, workflow, or release step

The operator and their config files are trusted.

**Baseline.** The November 26 review (`docs/archive/CODE_REVIEW_NOVEMBER_26_2026.md`, at `74e56674`) fixed 70 issues, seven of them security issues (#37 to #43). Fixed items aren't reported again unless the fix is incomplete. The 116 commits since then, about 10,000 changed lines, got fresh scrutiny. Most of that is the agent-screens relay (#627, #677 to #679), the dashboard script files (#628), and trusted proxies (#620).

**Severity.**

- *Medium:* an attacker inside the threat model can cause harm beyond what `SECURITY.md` documents, usually to availability.
- *Low:* needs an unusual precondition, or does limited harm.
- *Info:* hardening, monitoring, or documentation.

**Confidence.** *Confirmed* means traced end to end in source, or reproduced. *Plausible* means the defect is in the source, but the trigger depends on something not verified, which the finding names.

**Verifications.** Nothing in the repository was edited or built. Every Medium was re-read in the source by hand. The checks behind each finding:

- **#5:** reproduced on the wire against Ktor 3.6.2 CIO.
- **#6:** reproduced as an out-of-memory error in a harness.
- **#12, #13, and #14:** reproduced against a proxy and an agent run from the 4.9.0 fat JAR on spare ports.
- **#1, #2, and #4:** costs measured with small Java programs against the compiled classes.
- **#17:** timing measured with `java.util.regex`.
- **#16:** reproduced with Typesafe Config 1.4.10.
- **#8 and #25:** read-only `gh api` calls and `docker buildx imagetools inspect`.
- **#26:** rendered with `helm template`.
- **Dependencies:** checked against OSV, the GitHub Advisory Database, each project's advisories, and NVD.

---

## 🔐 A01 Broken Access Control

### 5. ✅ A hostile proxy can split the agent's request to a target with CRLF in the query

**Severity:** medium · **Confidence:** confirmed (reproduced on the wire against Ktor 3.6.2 CIO) · **Component:** Agent

In `common/Utils.kt:98-110` (`appendQueryParams`) and `agent/AgentHttpService.kt:257`.

- **Attack.** The proxy, or a man in the middle on gRPC without TLS (the default), sends a `ScrapeRequest` for any path the agent serves, with this `encodedQueryParams`: `a=b HTTP/1.1\r\nHost: internal-vhost\r\n\r\nPOST /admin/x HTTP/1.1\r\n…`.
  1. The agent appends it to the target URL verbatim.
  2. Ktor's URL parser keeps the CR and LF in the path and query.
  3. CIO writes the request line without checking it.
  4. The target receives two requests: the first routed by the attacker's `Host` header, with its body returned as the scrape; the second with any method and path.
- **Limits.** The scheme, host, and port can't change, since the authority ends at `?`. Ktor refuses CR and LF in header values. An honest proxy re-encodes the query with `formUrlEncode()`, so scrape-port clients can't do this.
- **Fix.** On the agent, refuse an `encodedQueryParams` with any byte outside printable ASCII, or reparse it and re-encode it through `URLBuilder.encodedParameters`. Fail the scrape otherwise.

**Resolution:** Fixed in #708 (2026-12-05). The agent fails a scrape whose query parameters from the proxy hold a character outside printable ASCII, without asking the target.

---

### 22. ✅ An agent can take a gone agent's screens tab by name, and with auth off its launch

**Severity:** low · **Confidence:** confirmed (from source; not run in a browser) · **Component:** Proxy relay

In `screens.js:729-742, 758-765, 826-836`, `proxy/dashboard/ScreensHtml.kt:125-141`, and `proxy/relay/AgentRelayRegistry.kt:202-211` (`heldByAnother`).

- **By name, across identities.** Identity A's agent `orders` disconnects. Identity B registers an agent also named `orders`. The next agent-list poll moves A's pane to B, and `/screens#orders` now opens B, because panes are matched by alias alone and the agent list carries no identity.
- **By launch, with auth off.** With auth off, an entry's identity is empty, so any client can register with a victim's launch ID. Every `agent_*` series carries that ID as its `launch_id` label. The victim's relay goes down until the victim reconnects, and its URL shows the impostor's state, with Scrape now clicks going to the impostor.
- **Fix.**
  - Carry the identity, or its hash, in the agent list, and require it to match before a relaunch.
  - Show the identity on relayed tabs.
  - With auth off, refuse a launch whose agent is still connected.

**Resolution:** Fixed in #712 (2026-12-05). A new launch takes over a gone agent's tab only with the same alias and identity name, and each relayed agent's tooltip and frame title name its identity. With agent auth off, the proxy refuses the relay to a connection naming a launch whose agent is still connected.

---

### 30. ✅ Any identity can learn other identities' paths, agent IDs, and identity names

**Severity:** info · **Confidence:** confirmed · **Component:** Proxy

Several answers say more than the caller needs:

- `unregisterPath` runs no path-pattern check. It answers either "path not found" or lists the agent IDs that serve the path (`proxy/ProxyServiceImpl.kt:361-395`, `proxy/ProxyPathManager.kt:761-775`).
- `registerPath` returns the proxy-wide path count, even when it refuses the path (`ProxyServiceImpl.kt:339`).
- A takeover refusal names the identity that serves the path (`ProxyPathManager.kt:548`).

Check the caller's path patterns before answering, and return only the caller's own counts.

**Resolution:** Fixed in #725 and #726 (2026-12-07). `unregisterPath` tells the caller "agentId … doesn't serve it" whether the path is unregistered or served by other agents, so it learns neither, and the proxy's INFO line keeps which, with the agent IDs; with nothing revealed, no path-pattern check is needed. `registerPath` and `pathMapSize` return the calling agent's own path count, and 0 for a call naming another connection's agent, an agent bound to another identity, or one the proxy doesn't know; `pathMapSize` had checked neither binding. A takeover refusal tells the agent that another identity serves the path, and the proxy's log and activity feed name it. No agent reads either count, so older agents are unaffected. #726 closed the probing: with `transportFilterDisabled`, a call naming another identity's agent was refused as a binding mismatch (`PERMISSION_DENIED` on the streams), and one naming an agentId no agent holds as `INVALID_AGENT` (`NOT_FOUND`), so an identity could count the others' connected agents by probing the sequential agentIds. Both are now answered alike, as an unknown agent, for every call that names an agent, each of which resolves its agent through one step (`ProxyServiceImpl.withCallerContext`); an honest agent never names another identity's, and the agent acts on none of the status codes, so nothing changes for it. The proxy's WARN and `proxy_binding_mismatches` keep the difference. A refusal for the proxy's full path budget tells the agent the setting but not its figures, which count every identity's paths (`PathBytes.Refusal`); the log keeps them. Left as is: agentIds, pathIds, and scrapeIds come from counters the whole proxy shares, so the IDs an agent is given still tell it roughly how many connects, registrations, or scrapes the proxy saw between them, though no longer which agents another identity holds.

---

## ⚙️ A02 Security Misconfiguration

### 10. ✅ The agent gRPC port runs on gRPC's defaults

**Severity:** low · **Confidence:** confirmed (defaults read from the grpc-netty 1.86.0 bytecode; the cost of each flood is plausible) · **Component:** Proxy

`proxy/ProxyGrpcService.kt:159-183` (`applyConnectionOptions`) sets only the options an operator configured, so gRPC's defaults apply:

- unlimited concurrent calls per connection
- the RST-flood limit off
- no limit on idle time or connection age
- the 4 MiB inbound message limit, which #1 uses

`ProxyServerTransportFilter` adds an `AgentContext` for every connection before any call authenticates. The cleanup service evicts it after 60 to 70 seconds, but the socket stays open.

**Fix:** set these defaults:

- `maxConcurrentCallsPerConnection`, for example 64 (the agent uses about 6 streams)
- `maxRstFramesPerWindow`, for example 200 per 30 seconds
- a finite `maxConnectionIdle`
- an explicit `maxInboundMessageSize`

Also consider a bind-address option for the agent port.

**Resolution:** Fixed in #707 (2026-12-05). The agent port sets gRPC's 4 MiB message limit itself (`GrpcConstants.MAX_INBOUND_MESSAGE_BYTES`), and with the transport filter on, where a connection is one agent, limits a connection to 64 open calls and 200 stream resets in 30 seconds (`ProxyGrpcService.applyConnectionLimits`). Not done: a default idle limit, which stays the operator's `maxConnectionIdleSecs`, and a bind address for the agent port.

---

### 21. ✅ No Content-Security-Policy backstop on pages that render hostile agent text

**Severity:** low · **Confidence:** confirmed (that the policy below breaks nothing is untested) · **Component:** Dashboard

`common/dashboard/DashboardServer.kt:666-676` sends a CSP only for `frame-ancestors`, and only when framing is off. `nosniff` is sent only on icons (`:805`), and no response sends `Referrer-Policy`.

Relayed pages draw text that a hostile agent chose inside the proxy dashboard's origin. htmx 4 re-runs any `<script>` it swaps in and compiles `hx-on` attributes with `new Function`, and it has no setting to turn either off. The escaping is correct today: tracks 2 and 3 traced every sink. Even so, one future escaping slip would be full XSS on the proxy dashboard, Scrape now included.

**Fix:**

- Send `default-src 'self'; script-src 'self' 'sha256-…'` (hashes for the two inline scripts), `object-src 'none'; base-uri 'none'; form-action 'self'`, plus `frame-ancestors` from `Framing`.
- Send `nosniff` and `Referrer-Policy: same-origin` on every response.
- Test that htmx needs no `unsafe-eval` when no page uses `hx-on`.

**Resolution:** Fixed in #711 (2026-12-05). Every dashboard response carries a `Content-Security-Policy` of `script-src 'self'` plus the two inline scripts' hashes, `object-src 'none'`, `base-uri 'none'`, `form-action 'self'`, and `frame-ancestors` as `framingEnabled` says, with `nosniff` and `Referrer-Policy: same-origin`. A headless Chromium pass over every page found no violation.

---

### 25. ✅ Repository security settings are off or permissive

**Severity:** low · **Confidence:** confirmed (read with `gh api`) · **Component:** GitHub settings

The settings found:

- Secret scanning and push protection are disabled.
- The default workflow token permission is `write`.
- Actions may create and approve pull requests.
- SHA pinning isn't required; zizmor enforces it, but only on pull requests.
- Admins bypass branch protection.

Every workflow sets its own least-privilege permissions, so these settings are defense in depth.

**Fix, in Settings:** turn on secret scanning with push protection, set the default token to read, stop Actions approving pull requests, and require full-SHA pinning.

**Resolution:** Fixed in GitHub's settings. On 2026-12-05: secret scanning with push protection, a read-only default token, and Actions no longer approving pull requests. On 2026-12-07: actions must be pinned to a full-length commit SHA, once every action the workflows use, and every action those use in turn, was found pinned so. **Won't fix:** admins still bypass branch protection, which merging Dependabot's pull requests needs.

---

### 26. ✅ The Helm charts offer no NetworkPolicy, though the security guide recommends one

**Severity:** low · **Confidence:** confirmed · **Component:** Helm charts

`helm template` renders no NetworkPolicy for either chart. The proxy chart's Service exposes 8080, 50051, and metrics to every pod, and admin is on (`charts/prometheus-proxy/values.yaml:49-53`), with `/threaddump` unauthenticated. The security guide says "a `NetworkPolicy` keeps it from the cluster's other pods as well" (`website/prometheus-proxy/docs/security/index.md:304-309`).

**Fix:** add an optional `networkPolicy` value that admits 8080 only from Prometheus, 50051 only from agents, and admin and metrics only from scrapers.

**Resolution:** Fixed in #718 (2026-12-06). Both charts take an optional `networkPolicy` value, off by default, that admits each port only from the peers listed for it. The proxy's HTTP port admits `prometheus`, its gRPC port `agents`, and either chart's metrics and admin ports `scrapers`; a port with none listed admits no pod. The dashboard's port opens only when it listens beyond the pod's loopback. `make helm-lint` fails a chart that renders one by default or opens a loopback-only dashboard.

---

### 27. ✅ The Quick Start's Docker commands publish the unauthenticated ports on every interface

**Severity:** low · **Confidence:** confirmed · **Component:** Docs

`website/prometheus-proxy/docs/getting-started.md:161,176,558` use `-p 8080:8080 -p 50051:50051`, including a `--restart unless-stopped` variant. The page itself warns that Docker publishes past host firewalls. The plugin skill and `etc/compose/proxy.yml:17` bind `127.0.0.1`.

**Fix:** use `-p 127.0.0.1:8080:8080`, and leave 50051 public only in the production page's TLS-plus-token example.

**Resolution:** Fixed in #718 (2026-12-06). The Quick Start's three Docker commands publish 8080 on `127.0.0.1`, and the Docker tab's Prometheus target and `curl` use `localhost`. 50051 stays published, since the Quick Start's agents connect from other hosts, and the page says that setup has no TLS or token. The JAR tab shows the signed `SHA256SUMS` check, which `ReleaseCheckTest` keeps the same as the security guide's.

---

### 28. ✅ `examples/cloud-proxy/.env` isn't git-ignored

**Severity:** low · **Confidence:** confirmed · **Component:** Repo

The example's compose file says to put the TLS key, the agent token, and the dashboard password in a `.env` beside it. `.gitignore:7` covers only `demos/*/docker/.env`, so a contributor testing the example in the checkout could commit them.

**Fix:** ignore `**/.env`, keeping any `.env.example`.

**Resolution:** Fixed in #718 (2026-12-06). `.gitignore` ignores every `.env` and `.env.*`, the demos' `.env.new` among them, and keeps `.env.example`.

---

### 32. ✅ No startup warning for `transportFilterDisabled` with fewer than two agent identities

**Severity:** info · **Confidence:** confirmed · **Component:** Proxy, agent

- **The transport filter.** With it disabled and only mutual TLS or the legacy `agentToken`, any agent can read another's scrape requests, including the `Authorization` headers forwarded with them. The security guide documents this, but startup logs only the forced eviction (`proxy/ProxyOptions.kt:282-294`).
- **An open dashboard is already covered.** `BaseOptions.logDashboardExposure` warns, for the proxy and the agent, when the dashboard has no login and listens on every interface.

**Fix:** a WARN for the transport filter case.

**Resolution:** Fixed in #707 (2026-12-05). The proxy warns at startup when `transportFilterDisabled` is on with fewer than two `proxy.auth` identities.

---

### 33. ✅ An enabled dashboard's defaults allow DNS rebinding

**Severity:** info · **Confidence:** confirmed · **Component:** Dashboard

The defaults are `host = 0.0.0.0`, no password, an empty `allowedHosts`, and `framingEnabled = true` (`config/config.conf:51-65, 216-228`). With them, a malicious page that a LAN user opens can rebind its host name to the dashboard. From there it can read every view, press Scrape now (which returns the first 2 KB of a target's body), and set off #3. This is documented, and the dashboard is off by default.

**Fix:** when no password is set, default `allowedHosts` to localhost, the bind address, and the machine's host name.

**Resolution:** Fixed in #720 (2026-12-06). A dashboard with no password and no `allowedHosts` answers only to `localhost`, the machine's host name, the listen address when it's a name, and IP addresses (`BaseOptions.allowedHostsOf`), and its startup line names them. One with a password still answers to any name, since a rebound page gets only the login page.

---

### 37. ✅ Responses advertise the server version

**Severity:** info · **Confidence:** confirmed · **Component:** Proxy, dashboards

`DefaultHeaders` adds `Server: Ktor/3.6.2` and `X-Engine: Ktor` to every response, the login page and 401s included (`proxy/ProxyHttpConfig.kt:46-48`).

**Resolution:** Fixed in #711 (2026-12-05). The scrape port and the dashboards send a `Date` header and no longer `Server: Ktor/<version>` or `X-Engine: Ktor`.

---

### 41. ✅ Spring Boot's actuator sanitizer misses keys ending in `pem`

**Severity:** info · **Confidence:** confirmed (from the actuator 4.2.0 bytecode) · **Component:** Spring Boot starter

By default (`show-values: never`) actuator masks every value. When an app sets `show-values: always`, the `ifLikelySensitive()` sanitizer masks `token`, `password`, and `client-key`. It doesn't mask `settings.tls.privateKeyPem` or `PRIVATE_KEY_PEM`.

**Fix:** document a `SanitizingFunction` for keys ending in `pem`.

**Resolution:** Fixed in #718 (2026-12-06). The Spring Boot Starter page's Secrets in Actuator's Endpoints section shows `SanitizingFunction.sanitizeValue().ifLikelySensitive().ifKeyEndsWith("pem")`. `StarterExamplesTest` runs it on Spring Boot 4.2 and 4.0, and checks that `ifLikelySensitive()` alone misses the PEM keys. With `show-values` set, Actuator masks nothing unless an app adds such a bean.

---

### 44. ✅ The nginx example isn't digest-pinned and names a maintainer's host

**Severity:** info · **Confidence:** confirmed · **Component:** Examples

- `nginx/docker/Dockerfile:1-4` builds `FROM nginx:1.31-alpine` with no digest and runs `apk upgrade`.
- `run.sh:8` publishes plaintext gRPC with `client_max_body_size 0`.
- `nginx.conf:23` hard-codes the LAN host `alta.lan`.

**Resolution:** Fixed in #718 (2026-12-06). The Dockerfile pins the digest the nginx demo and the container suite use, `nginx.conf` passes to `proxy-host`, and `run.sh` publishes on `127.0.0.1` unless `PUBLISH_ADDRESS` names another address. `CiHygieneTest` now fails any Dockerfile whose base image isn't pinned by digest. Kept: `apk upgrade`, for Alpine's patches, and `client_max_body_size 0`, which every agent needs behind nginx.

---

## 📦 A03 Software Supply Chain Failures

### 9. 🔶 No Gradle dependency verification, while the release build holds the signing key

**Severity:** medium · **Confidence:** confirmed (from the repository contents; exploitation is plausible) · **Component:** Build

- **What's missing:**
  - There's no `gradle/verification-metadata.xml` and no dependency locking.
  - `gradle/wrapper/gradle-wrapper.properties` has no `distributionSha256Sum`.
  - `settings.gradle.kts:2-5` uses `gradlePluginPortal()` with no content filter.
- **Where the secrets are.** `Makefile:196-211, 923` pass the armored GPG secret key, its passphrase, and the Maven Central token through the environment to `publishAndReleaseToMavenCentral`, which runs in the Gradle daemon (`gradle.properties:20`).
- **Scenario.** About 15 third-party plugins run in that JVM, including vanniktech, shadow, dokka, detekt alpha, kover, protobuf, buildconfig, ben-manes, and foojay. Any of these could read the key and token and sign malicious releases for every embedder:
  - a malicious version arriving through a Dependabot bump
  - a compromised Plugin Portal account
  - a swapped distribution zip
- **Likelihood and impact.** Likelihood is low: versions on Central are immutable, and Dependabot waits seven days. Impact is critical. CI validates the wrapper JAR; local release builds don't.
- **Fix:**
  - Commit verification metadata (`--write-verification-metadata sha256,pgp`).
  - Set `distributionSha256Sum` in `tasks.wrapper`.
  - Filter the Plugin Portal with `exclusiveContent`.
  - Run the publish targets with `--no-daemon`.

**Resolution:** Partly fixed. #716 (2026-12-06) had Gradle sign with gpg itself, through `bin/release-gpg.sh`, so the build and its plugins were given only the key's fingerprint. On 2026-12-09 the maintainer chose to sign releases as their other projects do, so the release build holds the key again: make exports it, which has gpg ask for its passphrase in the terminal, and gives it to Gradle in memory with its passphrase from the keychain. What stays: the publish targets run Gradle with `--no-daemon`, so the key and the Maven Central credentials leave with the build, and the wrapper pins its distribution's SHA-256, which `make upgrade-wrapper` writes. Not done: Gradle verification metadata, which was declined, and the Plugin Portal content filter.

---

### 29. ✅ Dependabot ignores every netty-tcnative update

**Severity:** low · **Confidence:** confirmed · **Component:** Build

`.github/dependabot.yml:48` ignores `io.netty:netty-tcnative*` with no version or update-type limit. Fixes to this native TLS library therefore depend on someone tracking them by hand. Version 2.0.86.Final has no known advisory today.

**Fix:** limit the ignore to specific versions.

**Unverified:** whether this ignore also suppresses security updates.

**Resolution:** Fixed in #716 (2026-12-06). The ignore is gone, so Dependabot proposes netty-tcnative updates. `CiHygieneTest` fails if any Gradle dependency is ignored outright again.

---

### 43. ✅ Dependency watch list

**Severity:** info · **Confidence:** confirmed · **Component:** Build

Every security-relevant library had no known advisory reaching this code as of 2026-12-04; Checked and Clean lists them. Items to watch:

- **Jackson 2.23.1:** its release notes list three advisories that aren't published yet. Jackson is reachable only through the admin servlet's metrics JSON.
- **`io.ktor:ktor-server`:** an umbrella artifact. It puts every Ktor server plugin into the fat JARs and onto embedders' classpaths, which is unused surface.
- **Mermaid@12:** loaded from unpkg on a floating minor version with no SRI. This is a deliberate choice.
- **CodeQL:** off until it can read Kotlin 2.5 (documented).
- **The Jackson comment in the build:** it cites the wrong fixed versions for CVE-2025-52999 and CVE-2026-54512/54513.

**Resolution:** Fixed in #728 (2026-12-08), as far as each item allows:

- **`io.ktor:ktor-server`:** replaced by the eight server modules the code uses, `ktor-server-core`, `-cio`, `-caching-headers`, `-call-logging`, `-compression`, `-html-builder`, `-status-pages`, and `-websockets`, of the 27 the umbrella brought. The 19 others leave the runtime classpath, the fat JARs, and the published POM, among them the forwarded-header plugin AGENTS.md says never to install, sessions, CORS, CSRF, and OpenAPI, and with them two YAML parsers (kaml and snakeyaml-engine-kmp). okio, which snakeyaml-engine-kmp raised to 3.12.0, is now the 3.6.0 okhttp 4.12.0 asks for, which no advisory touches. The build fails if a server module the `ktor` bundle doesn't name, the umbrella included, comes onto the runtime classpath, as it does for an unpinned Jackson or Netty module.
- **Jackson:** the build has 2.23.0, the latest release on Maven Central, and GitHub's advisory database lists nothing for its core, databind, or annotations; 2.23.1 isn't published, so its notes' advisories wait for it, and Dependabot raises Jackson when it is.
- **The Jackson comment** (in `libs.versions.toml`, which the build script points to) now names each CVE's module and fixed version, from GitHub's advisories: CVE-2025-52999 is jackson-core's, fixed in 2.15.0, and CVE-2026-54512/54513 jackson-databind's, fixed in 2.18.8 and 2.21.4.
- **Mermaid@12** stays as chosen, and **CodeQL** stays off until it reads Kotlin 2.5, as documented.

---

## 🔑 A04 Cryptographic Failures

### 19. ✅ An agent with neither TLS nor a token starts without a warning, and TLS can't use the system trust store

**Severity:** low · **Confidence:** confirmed · **Component:** Agent

- **No warning.** `agent/AgentOptions.kt:379-385` warns only when a token would be sent in cleartext.
- **What a plaintext agent exposes.** Without TLS or a token, whoever answers at the proxy's address can:
  - drive scrapes with any query string and `Authorization` header
  - read the relayed dashboard (`showOnProxy` defaults to true)
  - run Scrape now
  - use #5 and #7
- **No system trust store.** TLS turns on only with a trust collection or a certificate (`agent/AgentGrpcService.kt:332`). A proxy with a publicly trusted certificate still needs its CA shipped to every agent, which pushes deployments toward plaintext.
- **Fix:**
  - A startup WARN for plaintext gRPC.
  - An `agent.tls.enabled` option that uses the JDK's trust store.
  - Consider defaulting the relay to off without TLS.

**Resolution:** Fixed in #720 (2026-12-06). `agent.tls.enabled` (`--tls`, `TLS_ENABLED`) connects over TLS with no certificate set, trusting the proxy's certificate by the JVM's trust store, and the cleartext token warning names it. The plaintext WARN came with common-utils 6.0.0 in #717. The relay stays on without TLS, by choice: the WARN covers it.

---

### 40. ⬜ The agent's TLS to targets goes no higher than 1.2 and offers non-forward-secret suites

**Severity:** info · **Confidence:** confirmed · **Component:** Agent

Ktor CIO's `ktor-network-tls` 3.6.2 stops at TLS 1.2 and offers static-RSA and CBC-SHA1 suites. Trust and host name checks are present. A JSSE-based engine, which #6 also suggests, would fix this.

**Resolution:** Reopened on 2026-12-09, with #6. #709 had fixed this by moving the agent's scrape client to the JDK's HTTP client, which negotiates TLS 1.3, but the agent went back to Ktor CIO before 4.10.0 (see #6). Apache 5 (Ktor's `apache5` engine), which #6 would move to, uses the JDK's TLS and would fix this too.

---

## 💉 A05 Injection

### 31. ✅ The path rules accept dot segments and Unicode format characters

**Severity:** info · **Confidence:** confirmed · **Component:** Proxy

`common/AgentValues.kt:82, 91-93` accept `.` and `..` as path keys, and accept Unicode format characters.

- **Dot segments.** With an `sdTargetPrefix` that carries a path, such as `https://host/prom`, discovery serves `__metrics_path__ = /prom/..`. A reverse proxy that normalizes paths sends Prometheus's scrape, and the job's credentials, to another location on that host.
- **Format characters.** Characters such as U+202E pass the checks and aren't escaped in logs, so a path can display reversed.

**Fix:** refuse both.

**Resolution:** Fixed in #725 (2026-12-07). `AgentValues.segmentProblem` refuses `.` and `..`, either dot percent-encoded or not, and with any `;` parameters, which Tomcat drops before it resolves a segment, and takes a `\`, and a `/` or `\` percent-encoded, as a slash; `pathCharacterProblem` refuses any Unicode format character (category Cf, those outside the Basic Multilingual Plane included). `AgentValues.pathProblem` applies both, and the proxy checks each registration with it, as the agent does each path where it comes in, so a configured or embedded path fails at startup and a discovered one is skipped; the Spring Boot starter's default path leaves such characters out. `shownValue` escapes every format character, by code point, so no logged value can display reversed or hide text. The proxy also refuses a multi-segment path as `Invalid path`, logged at WARN once per agent and path, as the other form refusals, where it logged an ERROR at every registration.

---

### 35. ✅ A relayed agent's Scrape now refusal status passes through

**Severity:** info · **Confidence:** confirmed · **Component:** Proxy relay

- **The status.** `proxy/relay/AgentRelayRegistry.kt:603-606` accepts any refusal status from 400 to 599, and `ScrapeNowHtml.kt:38-42` serves it. A `refused_status` of 401 makes `bar.js` reload the viewer's page.
- **The viewer's address.** `ScrapeNowRequest.client` sends the viewer's IP address to the agent (`AgentRelayRegistry.kt:626-630`).

**Fix:** map agent refusals to 502, and consider leaving the address out.

**Resolution:** Fixed in #712 (2026-12-05): an agent's Scrape now refusal shows as a 502 with its reason, whatever status the agent sent, so a 401 no longer reloads the viewer's page. **Won't fix:** the viewer's address still goes to the agent, which records who asked for each Scrape now.

---

### 36. ✅ The configured base path is written raw into a style block

**Severity:** info · **Confidence:** confirmed · **Component:** Dashboard

`ProxyDashboardCss.kt:36-37` and `PathTableHtml.kt:79` write `dashboardPath` into the page unescaped, and the path is only checked for being non-empty. It comes from the operator's config, hence Info.

**Fix:** restrict it to URL path characters at startup.

**Resolution:** Fixed in #727 (2026-12-07). While a dashboard is on, the proxy or agent refuses at startup a base path other than segments of letters, digits, `-`, `.`, `_`, and `~` between slashes, or one with a `.` or `..` segment (`isDashboardPath`, in `BaseOptions.kt`), so an embedded agent's too. The path reaches the style block, the pages' links and scripts, and the session cookie's `Path` only as such characters.

---

### 42. ✅ kotlinx-html passes `\&` through raw

**Severity:** info · **Confidence:** confirmed (in the 0.12.0 sources) · **Component:** Dashboard

Its `escapeAppend` lets a relayed string carry character references. No current sink lets that out: every agent value lands in text, or in an attribute whose prefix the server sets. But an `href` built from agent text in the future would be open to `&#106;avascript:`.

**Fix:** keep agent text out of URL attributes, or check the scheme after decoding.

**Resolution:** Fixed in #727 (2026-12-07) as a rule, since no sink needed a change. Every URL attribute that holds agent text percent-encodes it, which encodes the backslash, or checks it to URL characters first: the Links column's placeholders (`encodeURLParameter`), a path's selection link (`encodeURLPathPart`), and a relayed launch ID (`LAUNCH_ID`). The dashboards' Content-Security-Policy, whose `script-src` has no `'unsafe-inline'`, already refuses a `javascript:` URL on every page, so the rule is a second barrier, which also keeps agent text from steering a link off the server's prefix. `.claude/rules/dashboard-constraints.md` states the rule and why. `PathLinkTest` pins kotlinx-html's `\&` and the Links column's encoding, and `AgentDashboardHtmlTest` the selection link's. Escaping `\&` on every page instead would take a kotlinx-html consumer of the project's own, for a feature no page uses.

---

## 🧱 A06 Insecure Design

### 1. ✅ Relay keepalive updates parse at about 83× their wire size, and are accepted forever, even with agent screens off

**Severity:** medium · **Confidence:** the amplification and reachability are confirmed; an out-of-memory crash under concurrent streams is plausible · **Component:** Proxy relay

- **Where:**
  - `proxy/relay/RelayStreams.kt:79-112`: `accept` returns on `update.keepalive` before any check.
  - `proxy/ProxyGrpcService.kt:159-183`: no `maxInboundMessageSize`, so gRPC's 4 MiB default applies.
  - `proxy/relay/RelayCopy.kt:263`: the 1 MiB check runs only after parsing, and only for a watched copy.
- **Attack.** Any connected client opens `writeDashboardUpdatesToProxy`; with auth off, the default, that's anyone who can reach port 50051. It streams `DashboardUpdate { keepalive: true, paths: 2,000,000 × RelayPath{} }`, just under 4 MiB per message.
  - Nothing checks `agentScreens` or a relay grant before `requests.collect`.
  - The early return on a keepalive keeps the stream open.
  - A few such streams at once fill the heap of the proxy, which every scrape goes through.
- **Evidence (measured).** One message allocated 332 MB, 83 times its wire size, and kept 170 MB live while parsed. For comparison, a padded `ScrapeResponse` allocates 6.8 times its size and a `RegisterAgentRequest` 7.1 times, so the relay made this attack about 12 times cheaper.
- **Fix:**
  - Set `maxInboundMessageSize` near the largest legitimate message.
  - Refuse the update stream before collecting when the agent has no relay grant.
  - End a stream whose keepalive carries content.

**Resolution:** Fixed in #707 (2026-12-05). The proxy refuses a dashboard update stream it granted no relay before reading from it, and one whose first message names no agent. It refuses an update larger than `RelayCodec.MAX_MESSAGE_BYTES` before parsing it (`RelayUpdateLimit`), and the agent port takes messages of at most 4 MiB (`GrpcConstants.MAX_INBOUND_MESSAGE_BYTES`).

---

### 2. ✅ Relay changes aren't throttled: each one rebuilds a snapshot under the registry's lock and re-renders every viewer

**Severity:** medium · **Confidence:** the costs were measured on the compiled classes; the queue growth is plausible · **Component:** Proxy relay

- **Where:**
  - `proxy/relay/RelayCopy.kt:373-386`: `change()` always calls `publish`.
  - `RelayCopy.kt:425-432`: each publish builds a new snapshot over every path.
  - `AgentRelayRegistry.kt:549, 560`.
  - `common/dashboard/DashboardServer.kt:928`: `targetedChanges` is collected with no spacing, while `site.changes` is spaced at 250 ms (`:944`).
  - `RelayPages.kt:114-133` and `AgentDashboardHtml.kt:294-313`: each push renders the whole path list.
- **Attack.** This needs `agentScreens` on and a viewer watching the agent: a `/screens` pane, or an All-layout tile that loads near the view.
  1. The agent sends one full state.
  2. It then sends 2-byte `change {}` messages as fast as it likes; an honest agent sends about 4 a second.
  3. If it toggles one row per message, every render differs from the last, so each viewer session gets the whole list every time.
- **Evidence (measured).**

  | Setup | Cost per change |
  | --- | --- |
  | Empty change, 20,000 rows | 162 µs and 80 KB under the registry lock |
  | Empty change, at the 64 MiB budget | 9.4 ms and 36 MB per viewer |
  | One row toggled, 600 rows of maximum-length non-Latin-1 fields | 29 ms and a 9 MB frame per viewer; 32 queued frames reach about 290 MB per session |

  About 100 messages a second keeps the push coroutine busy. A few thousand a second holds the registry lock continuously, which delays `grantRelay`, agent removal, and other agents' relays.
- **Fix:**
  - Bump the version only on a real change.
  - Build snapshots lazily, on `page()`.
  - Rate-limit updates per stream outside a full state.
  - Space targeted pushes per launch, as `site.changes` already is.
  - Bound each session's queue by bytes.

**Resolution:** Fixed in #712 (2026-12-05). The proxy shows a relayed change only when it changes what the proxy holds, and builds an agent's page only when a page reads it. An agent connection's update streams share one pacer, 200 messages at once and then 50 a second, each stream's opening counted. The server pushes an agent's pages at most every 250 ms, and closes a session whose browser has 32 frames or 4 MiB of them waiting.

---

### 3. ✅ The dashboard WebSocket's `seq` beats the #40 push throttle

**Severity:** medium · **Confidence:** the code path is confirmed; the throughput figures are estimates · **Component:** Dashboard

- **Where:**
  - `proxy/dashboard/ProxyPageView.kt`: `ProxyView` is a data class that includes `seq`.
  - `DashboardServer.kt:863-884` (`readViews`): any view that differs from `session.view` triggers a push.
  - `ProxyDashboardHtml.kt:451-454`: the Paths layout renders the whole table.
  - `DashboardServer.kt:709, 1145`: the outgoing queue is bounded by frame count (32), not by bytes.
- **Attack.** This needs the dashboard on. Without a password anyone can do it; with one, any session can. With `allowedHosts` empty, the default, a web page can reach it through DNS rebinding.
  1. Open `maxSessions` (50) sockets.
  2. On each, send `{"layout":"PATH","seq":N}` ten times a second, with N rising each time.
  3. Every message counts as a change, so each socket gets a full Paths table every 100 ms.
  4. Stop reading. Each socket queues 32 frames before Ktor closes it; then reconnect.
- **Evidence.** A path row is about 1.1 KB. At 1,000 paths that comes to about 550 MB/s of rendered HTML and 1.8 GB queued at peak. The agent's dashboard caps its list at 500 rows and skips sending one that hasn't changed; the proxy's does neither. `dashboard-exposure.md:288` says the cost doesn't scale with open dashboards, but rendering does.
- **Fix:**
  - Leave `seq` out of the change test, or push only when the markup differs.
  - Cache each rendered frame per snapshot, layout, and filter, and share it across sessions.
  - Cap the Paths table.
  - Bound each session's queue by bytes.

**Resolution:** Fixed in #711 (2026-12-05). A message that changes only `seq` no longer wakes a push (`DashboardSite.unstamped`); the next frame carries the count. The Paths view draws at most 500 rows, and a session gets its table only when the table changed or the page has sent a message since.

---

### 4. ✅ The default path limits let one agent connection hold more than the shipped chart's heap

**Severity:** medium · **Confidence:** sizes measured; an actual crash wasn't run · **Component:** Proxy

- **Where:**
  - `config/config.conf:128-132`: `maxPathsPerAgent = 20000`, `maxPathsPerIdentity = 100000`, `maxLabelsSizeBytes = 8192`, `maxLabelsPerPath = 64`.
  - `charts/prometheus-proxy/values.yaml:100, 117`: a 512Mi limit at `MaxRAMPercentage=75`, so a 384 MiB heap.
  - `Proxy.kt:707-731` and `ProxyHttpRoutes.kt:74-78`: service discovery.
- **Attack.** An agent with any valid token registers 15,000 to 20,000 paths with 64 distinct labels each; its path patterns limit which names it can use, not how many. Each path keeps about 17.6 KiB of parsed labels (measured), about 352 MB for 20,000 paths, and the proxy dies for every team.
- **The docs.** They give the per-path cost and say to lower `maxPathsPerIdentity`, but the shipped defaults exceed the shipped chart.
- **Service discovery.** With it on, every GET of the discovery path rebuilds the whole pretty-printed array, at 9.2 KB a path. At 20,000 paths that's roughly 0.7 to 1 GB of short-lived allocation per request.
- **Fix:**
  - Give path entries a byte budget per identity and proxy-wide, as `RelayFootprint` does for relayed copies, or ship defaults that fit the chart.
  - Cache the discovery JSON, and rebuild it only when a path changes.

**Resolution:** Fixed in #714 (2026-12-06). The proxy now bounds the memory its paths hold, as it estimates it: each path's entry, labels, target, dashboard history, and metric series. `proxy.internal.maxPathMBytes` defaults to half the JVM's max heap, and `maxPathMBytesPerIdentity` to half that when two or more identities can connect. A registration past either is refused as `PATH_LIMIT_REACHED`, and a path's new metric series past them aren't recorded. Three gauges and two alerts report the budgets, and service discovery rebuilds its response only when the paths change.

---

### 6. ⬜ A hostile target can exhaust the agent's heap with endless response headers

**Severity:** medium · **Confidence:** confirmed (reproduced) · **Component:** Agent

- **Where:** `agent/AgentHttpService.kt:549-606`, the CIO engine. The body size cap applies only after the headers.
- **Attack.** A compromised target, or a man in the middle on a plain-HTTP target, answers `200 OK` and then streams 8,000-byte header lines without end. Ktor CIO limits each header line to 8,192 bytes, but not how many lines there are or their total size.
- **Evidence.** With `-Xmx256m`, the agent hit an OutOfMemoryError after 126 MB in 5.1 seconds, inside a 15-second timeout. The agent chart's heap is about 384 MB. A standalone agent stops on the error; an embedded agent's out-of-memory error is the host application's.
- **Fix:**
  - Use an engine with header limits (Java HttpClient, Apache 5, or OkHttp), or a socket wrapper that caps the bytes read before the body.
  - Report the missing limit to Ktor.

**Resolution:** Reopened on 2026-12-09. #709 moved the agent's scrape client to the JDK's HTTP client (Ktor's Java engine), which fails a response whose headers pass `jdk.http.maxHeaderSize`, and #710 warned at startup on a Java version without that limit. The agent went back to Ktor CIO before 4.10.0, undoing both, since the JDK's client refuses a target whose host name has an underscore, such as a Compose service's `node_exporter`: `java.net.URI` parses no host from it, and every scrape failed with "unsupported URI", where 4.9.0's CIO client scraped it. Apache 5 (Ktor's `apache5` engine) scrapes such a host and fails a response past its header limits, but only when the agent sets `Http1Config`'s `maxHeaderCount` and `maxLineLength` itself: httpcore5 5.4 limits them to 100 lines of 8 KiB by default, while 5.3, which Spring Boot 4.0 gives an app, has no limit. Nothing in CIO can add the limit: every response hook Ktor offers, a plugin's `onResponse`, `HttpSend` after `execute`, and the receive pipeline, runs only once CIO has parsed every header (a response with 32 MiB of them held about 220 MiB of heap by then, and endless headers exhaust the heap first), and the one hook at the socket, the connect function of CIO's `ConnectionFactory`, is internal to Ktor, set only by `CIOEngine` itself, and sits below TLS, so for an HTTPS target it would see only ciphertext. Next: move to Apache 5 with both set, after 4.10.0, and report the missing limit to Ktor. `ContainersSmokeTest` scrapes a host with an underscore, so an engine that refuses one fails the build.

---

### 7. ✅ A hostile proxy can exhaust the agent's heap through unbounded Scrape now replies and result queues

**Severity:** medium · **Confidence:** plausible (traced in source, not reproduced) · **Component:** Agent

- **Where:**
  - `agent/relay/AgentRelay.kt:159-161`: launches a coroutine for each `SCRAPE_NOW` request, in front of a one-slot outbox (`:141`).
  - `agent/AgentConnectionContext.kt:57` and `AgentGrpcService.kt:1037-1038`: use `Channel(UNLIMITED)`.
  - `Agent.kt:611-626`: releases the scrape permit once a result is queued, not once it's sent.
- **Attack.** The attacker is the proxy, or a man in the middle on gRPC, which is plaintext by default. It grants the relay (`showOnProxy` defaults to true), then does either of these:
  - Floods 20-byte Scrape now requests. Each refusal waits in its own coroutine, so pending coroutines grow without limit.
  - Keeps sending scrapes of a large target while not reading `writeResponsesToProxy`, so results of up to 10 MB pile up with no bound.
- **Fix:**
  - Answer Scrape now with `trySend`, and drop the reply when the outbox is full (or cap pending replies).
  - Bound the results channel, and hold the scrape permit until the result reaches the stream.

**Resolution:** Fixed in #708 (2026-12-05). The results channel holds at most 8, and a scrape waits for room holding its permit, so a proxy that doesn't read the results stops the agent's scrapes, then its request stream. The stream of results sent whole queues at most 16 messages, the chunked stream has room for the largest result's chunks, and at most 16 relayed Scrape now replies wait for the update stream.

---

### 11. ✅ Consolidated fan-out and the global in-flight limit let one identity starve others

**Severity:** low · **Confidence:** plausible · **Component:** Proxy

- **Where:**
  - `proxy/ScrapeDispatch.kt:145-154, 275-277`: each scrape of a consolidated path goes to every agent on it, and each agent takes a slot of the global `maxInFlightScrapeRequests` (1,000).
  - `ProxyPathManager.kt:601-615`: no limit on agents per path.
- **Attack.** One identity puts N agents on its path and has them withhold their answers. That takes N slots per Prometheus scrape until the scrape times out, so other teams get `503 proxy_in_flight_limit`.
- **Fix:**
  - A `maxAgentsPerPath` limit.
  - A per-identity share of the in-flight slots.
  - A byte budget for in-flight results.

**Resolution:** Fixed in #715 (2026-12-06). Each auth identity's agents now get at most a share of the scrapes in flight: `proxy.internal.maxInFlightScrapeRequestsPerIdentity` defaults to half of `maxInFlightScrapeRequests` when two or more identities can connect, and a scrape past it gets a 503. The results of the scrapes in flight have a memory budget, `maxInFlightResultMBytes` (a quarter of the max heap) and `maxInFlightResultMBytesPerIdentity` (half that with two or more identities), charged as each chunk or whole result arrives; a result past either fails its scrape with a 503. `maxAgentsPerPath` (100) caps the agents on one consolidated path, refusing another as `PATH_FULL`, which the agent retries.

---

### 17. ✅ A metric-filter regex can run quadratically on a hostile target's metric names, past the timeout

**Severity:** low · **Confidence:** confirmed (timing measured) · **Component:** Agent

- **Where:** `agent/filter/MetricFilter.kt:288-289` matches each family name. A name can be as long as the 10 MB body cap allows.
- **Attack.** A pattern with two unanchored wildcards, such as `.*http.*seconds`, is quadratic in the name's length: 1.5 seconds at 80,000 characters. `java.util.regex` isn't a suspension point, so `withTimeout` can't stop it. With `maxConcurrentHttpClients = 1`, the default, every path stalls.
- **Preconditions.** It needs an operator pattern of that shape; the documented examples are linear.
- **Fix:** skip names over about 1 KB, or use RE2/J.

**Resolution:** Fixed in #708 (2026-12-05). The metric filter drops a name longer than 1,024 characters unmatched (`MAX_MATCHED_NAME_LENGTH`), and checks the scrape's cancellation at each line, so its timeout stops a payload of names each costly to match.

---

### 39. ➖ The scrape port has no client allowlist

**Severity:** info · **Confidence:** confirmed · **Component:** Proxy

The open scrape port is by design and documented. An optional CIDR allowlist (`proxy.http.allowedClients`) would add the defense in depth an ASVS Level 2 reviewer expects.

**Resolution:** Won't fix (2026-12-08). Who reaches the scrape port is the network's to decide, as for any Prometheus target. `SECURITY.md` and the security guide's Scrape Port Access say to bind `proxy.http.host` to a private address and firewall the port, and the proxy's Helm chart keeps it on a `ClusterIP` Service, with a `networkPolicy` value that admits only Prometheus. An allowlist in the proxy would repeat that, and behind a reverse proxy it would see only the reverse proxy's address.

---

## 🪪 A07 Authentication Failures

### 20. ✅ The overall login limit lets an attacker refuse every login, a correct one included

**Severity:** low · **Confidence:** confirmed · **Component:** Dashboard

In `common/dashboard/LoginLimiter.kt:41-43`, `isBlocked` is true for every address once 100 wrong logins fall within the window. `DashboardServer.kt:572-594` checks it before looking at the password.

- **Attack.** Ten addresses each send ten wrong Basic logins a minute. One IPv6 /64 supplies them, and so does any set of clients behind a reverse proxy the dashboard doesn't trust.
- **Effect.** Every new login is refused, including correct ones and monitoring scripts' Basic Auth. Existing sessions keep working.
- **Fix.**
  - Slow logins down past the overall limit instead of refusing them.
  - Exempt addresses with no failures, or with a recent successful login.
  - Group IPv6 addresses by /64.

**Resolution:** Fixed in #711 (2026-12-05). Past the overall limit, an address that logged in rightly within the last week is still let in, though it keeps its own limit of 10, so a guesser with many addresses can't lock out the dashboard's users. The addresses of one IPv6 /64 share one per-address limit.

---

## 🧾 A08 Software or Data Integrity Failures

### 8. ✅ Release JARs and images can't be verified

**Severity:** medium · **Confidence:** confirmed · **Component:** Release

In `Makefile:805` (`gh release upload --clobber`), `:844` (`git tag`, lightweight and unsigned), `:653-654` (docker push), `:658-675` (Homebrew), and the Quick Start (`getting-started.md:52-56`). Only Maven Central's artifacts are signed. Whoever takes the maintainer's GitHub or Docker Hub account can swap artifacts that no user could detect.

- **GitHub release.** It has the fat JARs and the sources JAR, with no `SHA256SUMS`, signature, or attestation. The API reports it `immutable: false`.
- **Images.** No cosign signature and no SBOM, only BuildKit's default provenance from the maintainer's builder.
- **Tags.** No ruleset protects them, yet the docs run `git clone --branch 4.9.0` and load configs from `raw.githubusercontent.com/…/4.9.0/`.
- **Homebrew.** The formula hashes whatever the release holds at that moment.
- **Fix.**
  1. Turn on immutable releases, and drop `--clobber`.
  2. Add a tag ruleset.
  3. Publish `SHA256SUMS` with a signature, and show the check in the Quick Start.
  4. Push images with `--sbom=true --provenance=mode=max`, and sign them with cosign.
  5. Have the Homebrew step compare its hash with `build/libs`.
  6. Later, build and attest releases in CI.

**Resolution:** Immutable releases, and a tag ruleset that blocks updating or deleting any tag, were turned on in GitHub's settings (2026-12-05). The rest was fixed in #716 (2026-12-06). Each GitHub release now has `IMAGE_DIGESTS`, which names each image by its digest, and a `SHA256SUMS` of the JARs and `IMAGE_DIGESTS`, signed with the release key as `SHA256SUMS.asc`. The security guide's Verifying a Release section gives the key's fingerprint and shows the checks. Each image carries an SBOM and full provenance, which `make docker-verify` requires for every platform. `--clobber` is gone: `make github-release` finishes a draft a stopped run left, and checks a published release's files and signature rather than changing it. The Homebrew step checks the JARs against the signed `SHA256SUMS` before writing a formula. Not done: cosign signatures, and building and attesting releases in CI.

---

### 16. ✅ The discovery file is parsed as full HOCON, so its writer can read the agent's secrets

**Severity:** low · **Confidence:** confirmed (with Typesafe Config 1.4.10) · **Component:** Agent

`agent/discovery/FileDiscoverySource.kt:50` runs `ConfigFactory.parseFile(…).resolve()`. That lets the file pull in the agent's secrets:

- `include file("/etc/prometheus-proxy/agent.conf")` brings in the agent's whole config.
- `${AGENT_TOKEN}` can be substituted into a target URL's path. The agent then sends the secret to a host the writer picks, and shows that path on dashboards, since `sanitizeUrl` masks only userinfo and query values.
- `include url(…)` makes the agent fetch a URL while parsing the file.

The docs present the file's writer as needing "permission only to write a file" (`configuration/agent.md:138-140`).

**Fix:** parse with an includer that refuses includes and with `resolve(ConfigResolveOptions.noSystem())`, or parse the file as JSON.

**Resolution:** Fixed in #720 (2026-12-06). The file is parsed with an includer that fails every kind of `include` (`RefusingIncluder`) and resolved with `ConfigResolveOptions.noSystem()`, so its substitutions read only its own values. The docs and `examples/discovery-targets.conf` say so.

---

### 18. ✅ A config URL over plain http is accepted without a warning

**Severity:** low · **Confidence:** confirmed · **Component:** Agent, proxy

`common/BaseOptions.kt:788, 834-848`. A man in the middle on that fetch controls the agent. It can:

- repoint `proxy.hostname` and collect an `AGENT_TOKEN` supplied by the environment
- turn on `enableTrustAllX509Certificates`
- add internal targets

**Fix:** a startup WARN for `http://`, or an explicit opt-in.

**Resolution:** Fixed in #720 (2026-12-06). The agent and proxy log a WARN at startup when they read their config over plain `http://`, naming the URL with its credentials redacted.

---

### 24. ✅ A maintainer's `@claude` on hostile text can reach a write-capable token

**Severity:** low · **Confidence:** plausible (the App's permissions weren't visible) · **Component:** CI

- **What's in place.** The `author_association` guard is correct, and the workflow's own token is read-only.
- **The gap.**
  - `id-token: write` (`.github/workflows/claude.yml:32-37`) lets the action exchange OIDC for the Claude GitHub App's installation token.
  - When a collaborator mentions `@claude` on an outsider's issue or fork PR, that text reaches the agent as context.
  - `claude_args` is unset, so the action's default tools apply.
  - Branch protection requires 0 approvals, and admins are exempt.
- **Fix.**
  - Set `claude_args` to a minimal `--allowed-tools`.
  - Trim the App's permissions; above all, no `workflows`.
  - Limit merges with a ruleset bypass list.

**Resolution:** Fixed in #724 (2026-12-07). The job runs Claude in `acceptEdits` mode, so only the action's own tools run: reading the checkout, editing inside it, committing and pushing to the job's branch, updating its comment, and reading CI. Every other call is refused, where the action's default mode, `auto`, had a safety review decide it. The App's token was already narrower than the App: the Claude App holds `workflows: write` among its permissions, which Anthropic sets, not the installer, but `additional_permissions` has the action ask for a token with write access to contents, issues, and pull requests and read access to actions alone, and a comment now says the list does that. Not done: a ruleset bypass list for merges, since none of the job's tools merges a pull request.

---

## 📜 A09 Security Logging and Alerting Failures

### 12. ✅ WARN and ERROR lines with no throttle let anyone flood the logs

**Severity:** low · **Confidence:** confirmed (the scrape-port line reproduced) · **Component:** Proxy

These log a line on every call:

- `proxy/ProxyUtils.kt:84-96`: a WARN for every scrape-port request for an unknown path.
- `ProxyServiceImpl.kt:139-151`: a WARN for every call naming another agent; with the filter off, an ERROR "missing AgentContext" at `:196, 302, 381, 411`.
- `ProxyServiceImpl.kt:571-578`: a WARN for every result naming another agent's scrape ID.
- `ProxyServiceImpl.kt:355`: a WARN for every unauthorized path.

Values are escaped, so an attacker can multiply lines but not forge them. The bad-token WARN and the dashboard's WARNs are throttled per host; these aren't. The per-address throttles also have no overall limit, so rotating IPv6 addresses earns fresh lines.

**Fix:** a `KeyedThrottle` per client address or connection, with repeats logged at DEBUG. The existing counters already count every event.

**Resolution:** Fixed in #722 (2026-12-06). Each of these lines is a WARN at most once a minute for its key, the line for an unknown path and the RPC and caller for the agent port's, and the rest go to DEBUG (`warnThrottled`); "missing AgentContext" is a WARN, not an ERROR. `KeyedThrottle.forWarnings` also lets through at most twenty keys a minute in all, a throttle for each kind of line, so rotating addresses or paths earns no fresh lines and one kind's flood can't use up another's, and the first line past that says the rest go to DEBUG; the bad-token WARN, the relay's, the agent's for a path it doesn't serve, and the dashboards' login, Origin, and Host lines use it too.

---

### 14. ✅ The agent logs text from the proxy, targets, and clients without escaping or cutting it

**Severity:** low · **Confidence:** confirmed (the Authorization path reproduced) · **Component:** Agent

- **Where:**
  - `common/ScrapeResults.kt:125-133` logs exception messages with URL redaction only.
  - `agent/AgentHttpService.kt:793` logs the proxy's raw path, and `:626-629` a cross-origin `Location`.
  - `AgentGrpcService.kt:571-572`, `Agent.kt:703-713`, and `AgentPathManager.kt:390, 392, 883` log reasons the proxy sent.
- **Reproduced.** A scrape-port request with `Authorization: Bearer s3cr3t\b\b\b\b\b\b***` makes Ktor's `IllegalHeaderValueException` embed the header value. The token lands in the agent's WARN log, the backspaces hide it on a terminal, and the client gets one such line per request.
- **From a target.** CIO's parser errors embed a hostile target's headers, bare CRs included.
- **Fix:** pass every outside string and exception message through `AgentValues.shownValue` or `ShownFailure.of`, as the proxy does.

**Resolution:** Fixed in #722 (2026-12-06). `AgentValues.shownMessage` redacts, escapes, and cuts at 512 characters an exception's message or a reason from outside, and the agent's failure lines use it: `ScrapeResults.errorCode`, the unknown path and cross-origin redirect in `AgentHttpService`, the proxy's rejections in `AgentPathManager`, and the connect, heartbeat, stream, and disconnect lines in `AgentGrpcService`, `Utils.logStreamFailure`, and `Agent`. A logged stack trace goes through `ShownThrowable.of`, which shows each message in its chain the same way when any needs it.

---

### 15. ✅ DEBUG logs the agent token and TRACE logs target credentials, which the docs say never happens

**Severity:** low · **Confidence:** confirmed (from bytecode; not run end to end) · **Component:** Agent, proxy

- **Why it happens.** `--log_level debug` sets the root logger for a standalone process (`BaseOptions.kt`). `src/shadow/resources/logback.xml` pins only `io.grpc.internal`.
- **At DEBUG.** grpc-netty's `Http2FrameLogger` logs every HEADERS frame, `agent-token: <token>` included. On the proxy that means every agent's token.
- **At TRACE.** Ktor's Auth plugin logs request URLs with their userinfo.
- **The docs say otherwise.** They state "The token is never logged" in `security/index.md:60`, `configuration/proxy.md:80`, and `configuration/agent.md:256`.
- **Fix.**
  - Pin `io.grpc.netty`, `io.netty`, and `io.ktor.client` at INFO, or scope `--log_level` to `io.prometheus` as embedded mode does.
  - Correct the docs.

**Resolution:** Fixed in #722 (2026-12-06). `--log_level` sets the `io.prometheus` loggers; a standalone process's `info` or quieter sets the root logger too, so quieting still quiets the libraries, but a noisier level never reaches gRPC's or Ktor's loggers, which only a Logback config sets. The docs no longer say the token is never logged, and the Production page's Logging section names the loggers that log it.

---

### 23. ✅ Relay abuse and failed TLS handshakes leave no log line or metric

**Severity:** low · **Confidence:** confirmed (the TLS part is traced in grpc-netty's source, not run) · **Component:** Proxy

- **The relay.** `proxy/relay/` and `RelayPages.kt` have no logger. None of these leaves a trace on the proxy:
  - a launch refused because another identity holds it
  - refused or superseded update streams
  - an update naming a second agent, which gets no WARN and no `bindingMismatchCount`, unlike `readableAgentContext`
  - every relayed Scrape now
- **TLS handshakes.** grpc-netty logs a failed TLS or mutual-TLS handshake only at FINE, and `transportReady` never runs for it. A deployment that authenticates agents by mutual TLS can't see the clients it refused.
- **Behind nginx.** The bad-token WARN names nginx's address, not the agent's.
- **Fix.**
  - Throttled WARNs and a refusal metric for the relay.
  - An INFO line for each relayed Scrape now, naming the viewer's address.
  - A handshake-failure counter with a throttled WARN.

**Resolution:** Fixed in #712 (2026-12-05) and #723 (2026-12-06). #712 logs a refused relay launch or update, and a relay stream naming a second agent, at WARN, at most once a minute per kind and identity; counts the second agent in `proxy_binding_mismatches_total`; and logs each relayed Scrape now at INFO with the viewer's address. #723 counts the relay's refusals in `proxy_agent_screens_refusals_total` by reason, an oversized update as `too_large`, and an update stream the proxy granted no relay, or whose first update names no agent, as `not_granted` or `no_agent`, which it now warns of too; and it watches each TLS handshake on the agent port (`TlsHandshakes`, wrapping grpc-netty's TLS negotiator): a failure counts in `proxy_tls_handshake_failures_total` by reason, and a plaintext client or a refused one, such as a mutual-TLS client with no certificate, is logged at WARN with its address, at most once a minute for each address and reason; a timeout or a close mid-handshake is logged at DEBUG. Not done: behind nginx, the bad-token WARN and the handshake WARN still name the connection's peer, nginx, since the agent port reads no forwarded address.

---

### 34. ✅ Successful logins aren't logged, and security metrics have no alert rules

**Severity:** info · **Confidence:** confirmed · **Component:** Proxy, agent

- **Logins.** A login or Log out only updates a metric (`DashboardServer.kt:584-589, 769-773`).
- **Alert rules.** `grafana/alerts.yml` has no rule for:
  - `proxy_binding_mismatches_total`, which "stays at zero for the stock agent"
  - dashboard login failures or blocks, on either side
  - `proxy_agent_connect_refusals_total`
- **Origin and Host refusals.** These have no counter at all.

**Fix:** add the log lines, the rules, and the counter.

**Resolution:** Fixed in #711 (2026-12-05) and #723 (2026-12-06). #711 logs a sign-in on the login page and a Log out at INFO with the client's address. #723 counts each dashboard request refused for its Origin or Host in `proxy_dashboard_refusals_total` and `agent_dashboard_refusals_total`, and adds alert rules to `grafana/alerts.yml` for binding mismatches, refused agent connects, wrong and blocked dashboard logins on both sides, dashboard refusals, the relay's refusals, and plaintext or refused TLS handshakes, each tested in `etc/promtool/alerts-test.yml`, with Grafana panels for the new counters.

---

## 💥 A10 Mishandling of Exceptional Conditions

### 13. ✅ A malformed percent-escape logs a stack trace with raw control characters, before any login

**Severity:** low · **Confidence:** confirmed (reproduced) · **Component:** Proxy, dashboards

- **Where.** For a request such as `GET /x?a=%zz\x01\x07`, Ktor throws a `BadRequestException` that carries the raw URI. The catch-all `exception<Throwable>` then logs the whole throwable (`proxy/ProxyHttpConfig.kt:115-118`). That catch-all covers the scrape port and both dashboards (`DashboardServer.kt:694`), whose `/login` needs no session.
- **Evidence.** One 70-byte request produced 71 log lines (6.3 KB), with raw 0x01 and BEL bytes in the file, and the client got a 500 instead of a 400.
- **The earlier fix.** #42 escaped the log lines the code writes itself, not exception messages.
- **Fix.**
  - Add `exception<BadRequestException>` that answers 400 and logs at DEBUG through `shownValue`.
  - In the catch-all, log the class and `shownValue(cause.message)`.

**Resolution:** Fixed in #722 (2026-12-06). A `BadRequestException` is a 400, logged at DEBUG with its message shown. The catch-all logs the throwable through `ShownThrowable.of`, which escapes and cuts each message in its chain, keeping its stack.

---

### 38. ✅ The proxy's HTTP catch-all swallows JVM Errors

**Severity:** info · **Confidence:** confirmed · **Component:** Proxy

`exception<Throwable>` answers an OutOfMemoryError in the scrape route with a 500 and keeps serving (`ProxyHttpConfig.kt:115-118`). The agent, by policy, rethrows JVM Errors.

**Fix:** rethrow `VirtualMachineError` there.

**Resolution:** Fixed in #722 (2026-12-06). The catch-all (`ProxyHttpConfig.respondToUncaught`), which the scrape port and both dashboards share, rethrows a `VirtualMachineError`.

---

## ✅ Checked and Clean

These controls were traced and hold. Future audits can treat them as a baseline, and recheck them only where the code changes.

### Agent Authentication and Binding

- **The auth interceptor covers every service.** It is server-wide and runs before the per-service interceptors, so it covers reflection and both relay streams too. A refused call is closed before its handler runs (`ProxyGrpcService.kt:101-118`, `AgentAuthServerInterceptor.kt:47-62`).
- **Tokens are checked safely.** They are compared as SHA-256 digests with `MessageDigest.isEqual`, and empty or duplicate tokens fail startup (`AgentAuthManager.kt:58-61, 96-148`).
- **With the transport filter on,** every RPC that names an agent is checked against the connection's agent. `readableAgentContext` looks it up once (`ProxyServiceImpl.kt:486-500`).
- **With the transport filter off,** the identity is bound at connect, the context is removed only if it is still current, and contexts are capped per identity (`AgentContextManager.kt:110-140`).
- **The relay streams are bound the same way.** A launch is pinned to its identity, with at most 1,000 tombstones per identity (`RelayStreams.kt:79-128`, `AgentRelayRegistry.kt:177-237`).

### Path Authorization and Scrape Integrity

- **Paths are checked before patterns.** `formRejection` runs first. Path, key, and pattern all lose the same single leading slash. Pattern matching takes linear time. Reclaims, consolidated joins, takeovers, and discovery re-registrations all pass through the same `registerPath` checks.
- **Paths can't be renamed into a match.** No path is case-folded or decoded on the way in, keys are compared exactly, and a gone agent's labels are dropped (`withoutGoneAgents`).
- **Results and chunks reach only their owner.** A result's owner is checked on the same wrapper that is completed. Chunk transfers belong to the stream that opened them (`ScrapeRequestManager.kt:55-97`, `ProxyServiceImpl.kt:741-806`).
- **Scrape responses are limited.** Status is 200 to 599, excluding 204, 205, and 304. Content types are exposition formats only. Bodies are capped, a zip bomb is refused, and every scrape response carries `nosniff` and `CSP: sandbox`.
- **Prometheus's request reaches the agent only in part.** Only the path key, the re-encoded query, `Authorization`, `Accept`, and the timeout are forwarded. Service discovery drops reserved and invalid labels.
- **Agent-supplied values are cut and escaped.** They are cut on arrival and logged through `shownValue` and `shownPath`.

### Dashboards

- **Logins and sessions.** Logins are compared in constant time. Session tokens are 256 bits from `SecureRandom`, stored only as their SHA-256 hash. Sessions last 24 hours idle and 7 days at most, and a login always issues a fresh token. Log out closes the session's sockets.
- **Cookies.** The cookie is `HttpOnly; SameSite=Lax`, `Secure` behind https, and scoped to `<base>` and `/screens`.
- **Client addresses.** `TrustedProxies` takes the rightmost address that isn't a listed proxy, and never reads `Forwarded`.
- **Routes.** `authCheck` is application-wide and runs before routing; the only exemptions are exact paths. `safeNext` was fuzzed with the WHATWG parser in Node, and every result stayed on the dashboard's own origin.
- **Requests from other sites.** `pageGuard` and `HX-Request` are required for every non-GET. The Origin check pins the scheme, so #39 still holds; #41 also holds.
- **Escaping.** Every relayed string was traced to its sink, and all go through kotlinx.html escaping. The scripts set text only with `textContent`, check `e.origin` on every `postMessage`, and parse the Scrape now answer inertly in a `<template>`.
- **Caching and request sizes.** With a login set, pages are `no-store`. Request bodies and WebSocket frames are capped.

### Agent Outbound, TLS, and Secrets

- **Scrape URLs.** The proxy picks a configured path by its key, and can only append a query (#5 is the gap there). Redirects are followed only to the same scheme, host, and port, at most 5. The HTTP client cache is keyed by HMAC-SHA256 with a random salt. The body cap is streamed. CIO speaks HTTP only.
- **gRPC TLS.** TLS 1.2 or later with HTTP/2 ciphers. The host name is verified, honoring the `authority` override. With a trust collection, client certificates are required. Trust-all is an explicit opt-in, and it logs a WARN.
- **Secrets.** Secrets show as `***` or "(set)". URLs are redacted in logs, span tags, dashboard views, relayed settings, `toString()`, and `ConfigLoadException` chains. There is no Java deserialization, and no XML or YAML parsing.

### Supply Chain and Deployment

- **Dependencies.** None had a known advisory reaching this code as of 2026-12-04: Netty 4.2.21, netty-tcnative 2.0.86, gRPC 1.86.0, protobuf 4.36.2, Ktor 3.6.2, Jetty 12.1.15, Guava 33.8.0, Typesafe Config 1.4.10, Brave 6.3.1, Gradle 9.9.3, kotlinx-serialization 1.13.0, and htmx 4.0.2.
- **Workflows.** Every action is pinned to a SHA, with `persist-credentials: false` and least-privilege permissions. There's no `pull_request_target`. Caches are read-only on pull requests, and the docs deploy only on dispatch from `master`. The trivy-action pin postdates the March 2026 tag hijack. Every Dependabot entry has a cooldown.
- **Builds and releases.** Dependencies come only from `mavenCentral()`, with `FAIL_ON_PROJECT_REPOS`. Maven artifacts are GPG-signed, with credentials taken from the keychain.
- **Images and charts.** Images are distroless, digest-pinned, and non-root. The charts run non-root with a read-only root filesystem, every capability dropped, and `RuntimeDefault` seccomp, and take secrets from Secrets; #43 holds. Admin, metrics, dashboard, and service discovery are all off by default.

### Considered, Not Reported

- **By design, as `SECURITY.md` documents:**
  - the open scrape port and its passthrough of the query and `Authorization`
  - the open agent port when no auth is set
  - `transportFilterDisabled` with auth off letting a client name any agent
- **Harmless.** Sequential scrape IDs, because ownership is checked.
- **Documented limits.** A relay copy's header and settings are held past its budget.
- **Deliberate choices.** `framingEnabled = true` by default, and Mermaid served from a CDN.
- **Documentation drift, not a vulnerability.** `AGENTS.md` describes `recount` and `dropCopy` in `AgentRelayRegistry`, which no longer exist. Totals are read from the copies, so they can't drift.

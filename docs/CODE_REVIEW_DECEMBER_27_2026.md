# Prometheus-Proxy Code Review — December 27, 2026

**Status:** 33 issues — 33 resolved, 0 open (1 high, 12 medium, 20 low).

**Progress:** resolved #1, #2, and #3 in #890; #6, #8, and #16 in #891; #7, #17, and #20–#22 in #892; #9–#12 and #23 in #893; #5 in #894; #4 and #33 in #895; #24–#26 in #897; #15 and #27 in #898; #18 and #19 in #899; #13, #14, and #28–#30 in #900; #31 and #32 in #903.

**Date:** 2026-12-27

**Scope:** `develop` at `8f1ab5579`, the 61 commits after `35e752c69`, which is the 4.11.0 release (2026-12-20) and its hotfix: 534 files, 54,341 lines added and 2,471 removed. The review covers what changed, for bugs and for the rules in AGENTS.md. The December 16 review (`docs/archive/CODE_REVIEW_DECEMBER_16_2026.md`) read the whole of the main source. Line numbers are those of `8f1ab5579`.

---

## 📋 Summary

✅ = fixed · 🔶 = partly fixed · ➖ = won't fix · ⬜ = open

| #  | Finding | Area | Kind | Severity | Status |
|----|---------|------|------|----------|--------|
| 1  | An agent that restarts loses its path to a waiting agent of another identity or mode | Proxy & JVM Agent | correctness | high | ✅ |
| 2  | In-process metrics answer 503 to a protobuf scrape when the app leaves out the client's protobuf module | Proxy & JVM Agent | correctness | medium | ✅ |
| 3  | A `NO_PROXY` that ends in a line break doesn't cover its last entry | Proxy & JVM Agent | correctness | medium | ✅ |
| 4  | Only the first address of an HTTP proxy's name is ever tried | Proxy & JVM Agent | correctness | medium | ✅ |
| 5  | The compose example and the Docker commands send the agent through Docker's HTTP proxy | Docker Examples & Demos | correctness | medium | ✅ |
| 6  | A body its handler cut short is served as a complete scrape | Go Agent | correctness | medium | ✅ |
| 7  | An `HTTPS_PROXY` the Go agent can't use stops it, and an `https://` one's login goes out unencrypted | Go Agent | security | medium | ✅ |
| 8  | A handler that waited for its turn is told too long a timeout | Go Agent | correctness | low | ✅ |
| 9  | Behind a gateway without `readPathNoticesFromProxy`, the agent reconnects forever | Rust Agent | correctness | medium | ✅ |
| 10 | An address that accepts and then fails is the only one ever tried | Rust Agent | correctness | low | ✅ |
| 11 | A certificate the agent trusts is refused when the proxy also sends an expired issuer | Rust Agent | correctness | low | ✅ |
| 12 | A first call refused with `REFUSED_STREAM` is never sent again | Rust Agent | correctness | low | ✅ |
| 13 | The Go demo's Squid config leaves out two things the packaged one has | Docker Examples & Demos | correctness | medium | ✅ |
| 14 | `fridge` scenarios of the Go demo die in a locale with a decimal comma | Docker Examples & Demos | correctness | medium | ✅ |
| 15 | The daily cleanup deletes required checks of the owner's open pull requests | CI & Releases | correctness | medium | ✅ |
| 16 | A handler's error body is dropped and logged nowhere | Go Agent | correctness | medium | ✅ |
| 17 | A proxy given as an IPv6 address with a zone passes `New` and can't be dialed | Go Agent | correctness | low | ✅ |
| 18 | The steps for the Rust agent's next version leave the demo's lock file behind | CI & Releases | correctness | medium | ✅ |
| 19 | `make release-check` passes when the Rust agent changed since its published version | CI & Releases | correctness | low | ✅ |
| 20 | A new reason for a failed connect stays at DEBUG for up to 10 minutes | Go Agent | correctness | low | ✅ |
| 21 | A certificate mismatch is logged without the name that was checked | Go Agent | correctness | low | ✅ |
| 22 | A JSON log shows a refusal's cause as a number | Go Agent | correctness | low | ✅ |
| 23 | Heartbeats behind a large result on a slow link end the connection | Rust Agent | correctness | low | ✅ |
| 24 | A refused edit of a discovered path stays on its page after the edit is undone | Proxy & JVM Agent | correctness | low | ✅ |
| 25 | `servesNothing` reads its two collections in the order that lets a freed path slip between them | Proxy & JVM Agent | correctness | low | ✅ |
| 26 | Two docs overstate which waiting agents are told that a path is free | Proxy & JVM Agent | docs | low | ✅ |
| 27 | A waiting CI run on `develop` can be cancelled, and the full TLA+ check with it | CI & Releases | correctness | low | ✅ |
| 28 | The Go tour has the reader select a path in a view that has no selection | Docker Examples & Demos | docs | low | ✅ |
| 29 | Two demos give sizes in characters where the dashboard shows KB | Docker Examples & Demos | docs | low | ✅ |
| 30 | The Rust demo's `NEEDS_RELEASE_AFTER` names too old a release | Docker Examples & Demos | correctness | low | ✅ |
| 31 | The home page and Getting Started count six more demos where there are eight | Docs, Proofs & Tests | docs | low | ✅ |
| 32 | Five Lean models build in code that no copy ties to the source | Docs, Proofs & Tests | tests | low | ✅ |
| 33 | Two new test files spell out port 50051 | Docs, Proofs & Tests | tests | low | ✅ |

---

## 🧭 Headline

The review found **33 issues: 1 High, 12 Medium, and 20 Low**. It covered what's new since 4.11.0: the Go and Rust agents, native histograms, the agent's way out through an HTTP proxy, the notices of freed paths, two demos, and the Lean proofs. No finding lets an agent past its token, its identity's paths, or its connection, and none of the 25 findings that a verifier tried to refute was refuted.

Five themes stand out.

- **A path could go to the wrong agent (#1).** An agent that only restarted lost its path to a waiting agent of another identity, and Prometheus stored that agent's metrics in its place, with `up` 1. 4.11.0 gave the path back.
- **Upgrading could take metrics down (#2, #3, #5).** Each works on 4.11.0 and fails after an upgrade: in-process metrics without the client's protobuf module, a `NO_PROXY` that ends in a line break, and containers whose `HTTPS_PROXY` Docker set.
- **The Go agent can pass off a bad scrape as a good one, or say too little about it (#6, #16).** A body cut short is served as a 200, which the JVM agent had until #766. And a handler's error text is logged nowhere, in a program with no port to `curl`.
- **The new agents give up on a proxy where the JVM's gets through (#7, #9, #10, #11, #12).** Each takes a particular network: a gateway that lacks one method, a name whose first address is bad, an expired issuer in the chain, or an HTTP proxy the Go agent can't use. The outage is total in each, and #7 also sends a login unencrypted.
- **Skipping CI for the owner's pull requests has two side effects (#15, #27).** The daily cleanup deletes checks that an open pull request still needs, and a waiting run on `develop`, now the only one, can be cancelled.

---

## 🗺️ Plan: Order of Fixing

Eleven steps, each sized for one pull request into `develop`. Steps in the same wave touch different files, so they can be worked in parallel.

| Step | Findings | Theme | Touches | Wave | Status |
|------|----------|-------|---------|------|--------|
| 1 | #1, #2, #3 | The notice of a freed path, protobuf without its module, and `NO_PROXY` | `ProxyPathManager.kt`, `FreedPaths.kt` (new), `RegistryMetricsSource.kt`, `NoProxy.kt`, `dial.rs` | A | ✅ |
| 2 | #6, #8, #16 | How the Go agent runs a handler | `go/agent/scrape.go`, `result.go` | A | ✅ |
| 3 | #7, #17, #20, #21, #22 | The Go agent's connection and its log | `go/agent/agent.go`, `scrape.go` (`shown`), `paths.go`, the Go Agent page | B, after 2 | ✅ |
| 4 | #9, #10, #11, #12, #23 | The Rust agent's connection | `rust/src/connection.rs`, `dial.rs`, `tls.rs`, `agent.rs`; for #23 also `go/agent/connection.go`, `Agent.kt`, `AgentGrpcService.kt`, and `docs/AGENT_PROTOCOL.md` | B, after 1 | ✅ |
| 5 | #4, #33 | Every address of an HTTP proxy, and the test ports | `HttpConnectProxy.kt`, `HttpProxyNameResolver.kt` (new), `AgentGrpcService.kt`, `HttpConnectProxyTest.kt`, `NoProxyTest.kt` | B, after 1 | ✅ |
| 6 | #24, #25, #26 | The JVM agent's path records, and the docs on waiting agents | `AgentPathManager.kt`, the Architecture, proxy configuration, upgrade, and Troubleshooting pages, `docs/AGENT_PROTOCOL.md`, `RELEASE_NOTES.md` | B, after 1 | ✅ |
| 7 | #5 | Docker's HTTP proxy in the examples | `etc/compose/proxy.yml`, `bin/docker-agent.sh`, `README.md`, the Docker page, the Quick Start | A | ✅ |
| 8 | #13, #14, #28, #29, #30 | The demos | `demos/go/`, `demos/network/`, `demos/basics/`, `demos/rust/demo.sh`, `bin/demo-lib.sh`, the Basics Demo and Network Demo pages | A | ✅ |
| 9 | #15, #27 | Skipped and cancelled CI runs | `cache-cleanup.yml`, `ci.yml`, `container-tests.yml`, `security.yml`, `zizmor.yml`, `docs.yml`, `CiHygieneTest.kt` | A | ✅ |
| 10 | #18, #19 | The Rust agent's release steps | `docs/RELEASE.md`, the `Makefile`, `RustReleaseTest.kt` | A | ✅ |
| 11 | #31, #32 | The demo counts, and the Lean copies | `index.md`, `getting-started.md`, `DemoTourTablesTest.kt`, `specs/lean/` | A | ✅ |

Step 1 went first because it holds the only High and the regressions with the smallest fixes. Of the rest, steps 2 and 7 are worth having before the next release: step 2 before `go/v0.1.0` is tagged, since a Go version can't be taken back, and step 7 because the release is what sets #5 off. The same goes for step 4 and the Rust agent's first version. In step 9, #27's fix works as soon as it's merged, while #15's, in `cache-cleanup.yml`, waits for `master`, where scheduled workflows run from.

### Parallel Waves

- **Wave A (no dependencies):** Steps `1`, `2`, `7`, `8`, `9`, `10`, and `11`
- **Wave B:** Steps `3` (after 2), `4`, `5`, and `6` (after 1)

---

## 🔬 How This Review Was Done

The review ran at the highest effort level, over the whole diff between 4.11.0 and `develop`, in four phases with 22 agents:

1. **Finding.** Ten reviewers looked for bugs, each on its own. Six took an area each: the JVM agent; the proxy and common code; the Go agent; the Rust agent; the build, CI, and `Makefile`; and the demos and shell scripts. Four took one kind of problem across the whole diff: behavior removed or changed, calls between files and between the three agents, language pitfalls, and wrappers and proxies. An eleventh checked the change against AGENTS.md's rules.
2. **Verifying.** Nine more agents tried to refute 28 of the candidates, which became 25 of the findings, reading the source and running the code where they could. None was refuted. Where a verifier found the wording, the trigger, or the severity wrong, it was corrected here.
3. **Sweeping.** A fresh reviewer, given that list, looked only for what it lacked.
4. **Merging.** The coordinator merged duplicates: 45 candidates raised, 33 distinct. It reported the 15 most serious, and this document adds the other 18. Findings 14, 25, and 28 to 33, which no verifier took, were checked again by hand for this document.

**Severity.**

- *High:* an ordinary event silently gives wrong data.
- *Medium:* a defect a user, or the maintainer, can meet in normal use, or one that defeats a documented limit or behavior.
- *Low:* needs an unusual input, setting, or timing, or does limited harm.

**Kind.** *Correctness* means the code, a script, or a workflow does the wrong thing. *Security* means it exposes a secret. *Docs* means a page or message is wrong, and *tests* that a check covers less than it claims to.

**Confidence.** Every finding is confirmed: reproduced, or traced end to end in the source.

**Reproductions.** These ran in a scratch directory, with fat JARs of this commit and of 4.11.0 side by side:

- **#1:** two agents wanting one path, scraped every 25 ms, through restarts, resets, connection ages, and discovery edits, with JVM, Go, and Rust agents.
- **#2:** the agent embedded without the protobuf module, on both versions.
- **#3, #4, #5, #7:** the shipped agents against stub HTTP proxies.
- **#6, #8, #16, #20, #21, #22:** small Go tests on a copy of the module.
- **#9, #12:** nginx 1.31.11 in front of the proxy, with a delay on the link for #12.
- **#10, #11:** names with one bad address, and chains made with `openssl`.
- **#13:** the image's own Squid, run in a virtual machine without Docker.
- **#14:** the demo's script under `LC_ALL=de_DE.UTF-8`.
- **#18, #19:** the documented steps and the `Makefile` recipe on scratch copies.
- **#23:** links held to 50, 80, 100, and 130 KB/s.
- **#25:** 200,000 rounds of two threads against the agent's classes.

The review changed nothing in the repository.

---

## 📡 Proxy & JVM Agent

### 1. ✅ An agent that restarts loses its path to a waiting agent of another identity or mode

**Severity:** high · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt:920` (`dropAgentFromPath`)
- `src/main/kotlin/io/prometheus/agent/AgentPathManager.kt:771-776`

**Problem:** Since #861 to #863, the proxy tells every agent on a path's waiting list as soon as the path's last agent leaves, agents of another auth identity or of the other consolidated mode included. One of those already has a connection, so it registers the path in a round trip, before an agent that is only restarting, or whose connection dropped for a moment, is back. The returning agent is then refused until the other one stops. An edit of a discovered path on a consolidated agent sets it off too, since the agent unregisters such a path before it registers it again.

**Impact:** Prometheus stores the other agent's metrics under the first agent's path, with a 200 and `up` 1, until someone stops the other agent. It takes two agents set up for one path that the proxy lets both register, such as overlapping patterns, a shared token left on during a move to `proxy.auth`, or agents that disagree on consolidated mode. In runs at the defaults, the waiting agent got the path after 4 of 4 restarts, and after 5 of 5 connection resets with JVM agents, 4 of 4 with Go, and 4 of 4 with Rust. With `maxConnectionAgeSecs=30` the path changed hands 17 times in 300 s. On 4.11.0 the first agent had its path back after 3 of 3 restarts and 5 of 5 resets. A discovery edit lost the path in 80 of 80 tries with the agent 20 ms from the proxy and the other 1 ms.

**Fix:** Hold back the notice to agents of another identity or mode for longer than a restart takes, and drop it if the path is served again by then.

**Resolution:** Fixed in #890. The new `FreedPaths` keeps the agents of another identity or mode waiting until the path has been free for `proxy.internal.freedPathNoticeDelaySecs`, 30 seconds by default and 0 for at once. An agent of the identity and mode of the one that left is still told at once. If an agent registers the path within the delay, those still waiting go back on its waiting list, but for consolidated agents that can join it there, which are told at once. Run again on the fixed build, the first agent had its path back after every restart (4 of 4) and every reset (3 of 3 each for JVM, Go, and Rust agents), and through three connections ended by age. A path whose agent left for good went to the waiting agent after 30 s with each of the three agents. One gap stays, as in 4.11.0: a waiting agent also retries by itself, and one whose retry falls while the path is free gets it.

### 2. ✅ In-process metrics answer 503 to a protobuf scrape when the app leaves out the client's protobuf module

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/agent/RegistryMetricsSource.kt:98`
- `etc/consumer-check/check.sh:126-127`

**Problem:** The agent now passes a scrape's protobuf `Accept` header on to a registry served in-process. The Prometheus client's `findWriter` picks its protobuf writer from the header alone and never asks `isAvailable()`, so without `prometheus-metrics-exposition-formats` on the classpath the writer throws `UnsupportedOperationException`. The comment in `check.sh` says the client falls back to text, which it doesn't.

**Impact:** An app that excludes that module, as the client's docs describe, loses every scrape of its `source()` and `agentMetricsAt` paths once it's upgraded, if the job scrapes native histograms. The same setup gave 503s at this commit and 200s on 4.11.0. The client's code is the same in 1.7.0, 1.9.0, and 1.10.0.

**Fix:** When the writer isn't available, choose again with the protobuf entries taken out of the header, and correct the comment.

**Resolution:** Fixed in #890. `write` checks `isAvailable`, and otherwise chooses again with `AgentHttpService.textOnlyAccept(accept)`, so such an app answers in the text format the scrape takes next, names escaped as it asks. The spec runs the sources in a class loader without the module.

### 3. ✅ A `NO_PROXY` that ends in a line break doesn't cover its last entry

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/agent/NoProxy.kt:24`
- `rust/src/dial.rs:369`

**Problem:** The JVM and Rust agents split `NO_PROXY` on commas, spaces, and tabs. A value from a YAML `|` block, or a ConfigMap made from a file, ends in a line break, which stays on the last entry, so that entry matches nothing. Go's programs trim each entry.

**Impact:** An agent told to reach its proxy directly goes through the HTTP proxy in `HTTPS_PROXY` anyway, and can't connect where that one won't tunnel to the agent port. In runs of both agents, `example.com` connected directly, while `example.com\n`, `*\n`, `10.0.0.0/8\n`, and `example.com:50051\n` each sent the HTTP proxy a `CONNECT`. The 4.11.0 agent doesn't read `HTTPS_PROXY`, so an upgrade would take such an agent's metrics down.

**Fix:** Split on any whitespace as well as commas, in both agents.

**Resolution:** Fixed in #890. Both agents split on commas and any whitespace, and the agent configuration page says so.

### 4. ✅ Only the first address of an HTTP proxy's name is ever tried

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/agent/HttpConnectProxy.kt:41`

**Problem:** `InetAddress.getByName` gives gRPC one address for the HTTP proxy. A proxy reached directly has all of its addresses tried, and the Go and Rust agents try each of the HTTP proxy's.

**Impact:** While the first address of `squid.corp` is down, the agent can't connect, though the name's other address works. In a run it made no connection in 100 s. It recovers if DNS rotates the addresses. gRPC's `ProxyDetectorImpl` has the same limit, so this is failover missing from a new feature, not a regression.

**Fix:** Use `getAllByName`, and start each call at the next address.

**Resolution:** Fixed in #895. The agent gives gRPC every address of the HTTP proxy's name, through a name resolver of its own, and gRPC tries each in turn within one attempt, as it does a server's. The suggested fix, one address an attempt, would have waited out gRPC's 30-second cache of a lookup, and with a failover list the turns could fall in step with the endpoints', so that one endpoint always went through the dead address. An address also has 10 seconds to take the connection, not Netty's 30, which are the connect call's whole deadline. Where the agent before the fix never connected in 60 s, the fixed one does in 1 s when the first address refuses, and in 11 s when it never answers; with a failover list whose first proxy is down too, in 4 s and 21 s. One whose HTTP proxy goes down at the address in use comes back through the other in 3 s.

**Also fixed,** in #896: an agent that dials its proxy directly, with a failover list, never got past a first address that never answers, in 4.11.0 either. The 30 seconds ended the call, and each attempt started at the first address again, on a new channel. Now each address of any name has a third of `agent.grpc.unaryDeadlineSecs`, 10 seconds at most. The agent connects in 14 s, and fails over from a proxy whose host is gone in 11 s, not 31.

**Left as it is:** an HTTP proxy the JVM's `-Dhttps.proxyHost` names, rather than `HTTPS_PROXY` or `httpProxy`, is still gRPC's to look up, which tries its name's first address alone, as the configuration page now says. An address that takes the connection and then says nothing still holds a plaintext agent for the whole 30 seconds, and the name's next address isn't tried.

### 24. ✅ A refused edit of a discovered path stays on its page after the edit is undone

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/agent/AgentPathManager.kt:669`

**Problem:** When a discovery file is put back to what's registered, the reconcile returns early and leaves the path's recorded failure in place.

**Impact:** The agent dashboard's detail pane goes on saying `Refused by the proxy`, `Next try: not until the agent reconnects`, for a path that answers scrapes. The path's state still reads `registered`. 4.11.0 does the same.

**Fix:** Drop the path's recorded failure on that early return.

**Resolution:** Fixed in #897. The proxy's refusal is dropped along with the failure the page shows: left behind, it kept the same edit from being tried when it was made again.

### 25. ✅ `servesNothing` reads its two collections in the order that lets a freed path slip between them

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/agent/AgentPathManager.kt:287`
- `src/main/kotlin/io/prometheus/agent/AgentPathManager.kt:472-474`

**Problem:** `keepFreed` puts a path in `paths` before it takes it off `rejectedStaticPaths`, so that `servesNothing` never finds it in neither. But `servesNothing` reads `paths` first, so a notice that lands between its two reads hides the path from both.

**Impact:** The agent could end a connection that still has a path to register, and reconnect once for nothing. The read was wrong in 26 of 200,000 stress rounds, and in none with the two reads swapped.

**Fix:** Read `hasRejectedStaticPaths` before `servesNoStaticPath()`.

**Resolution:** Fixed in #897. The spec has the notice come between the two reads, so it fails every time with them the other way around.

### 26. ✅ Two docs overstate which waiting agents are told that a path is free

**Severity:** low · **Kind:** docs · **Confidence:** confirmed

**Where:**
- `src/main/kotlin/io/prometheus/proxy/PathWaiters.kt:41`
- `website/prometheus-proxy/docs/architecture.md:163-164`
- `RELEASE_NOTES.md:104-107`

**Problem:** The waiting list keeps one agent of each other identity, a limit the changelog states. The Architecture page says the others `go on waiting`, and the release notes say a moved agent registers its paths at once.

**Impact:** Neither holds for the second agent of such an identity. A consolidated one joins at its next retry, up to 5 minutes later, and an exclusive one takes the path from the first at its next retry. No case was worse than 4.11.0.

**Fix:** Say so in both places. Keeping the latest refused agent, rather than the first, would also cover one whose discovery file has since dropped the path.

**Resolution:** Fixed in #897, in the docs alone: the two named, the proxy configuration, upgrade, and Troubleshooting pages, and `docs/AGENT_PROTOCOL.md`. The proxy still keeps the first refused agent.

---

## 🐹 Go Agent

### 6. ✅ A body its handler cut short is served as a complete scrape

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `go/agent/scrape.go:106`
- `go/agent/scrape.go:136`

**Problem:** The agent serves whatever the handler wrote as a 200. `httputil.ReverseProxy` panics when its upstream dies mid-body only if the request's context holds `http.ServerContextKey`, which the agent's doesn't, and the agent never compares a body with the `Content-Length` its handler set.

**Impact:** A program that relays a sidecar's metrics can lose series, or report a shortened value, with `up` still 1. In a run, 15,421 of 30,890 bytes were served as a 200 and the agent logged nothing, where `net/http` gave the client an `unexpected EOF`. Of every possible cut of a sample body, 22% still parsed. The JVM agent fails such a scrape since #766 (December 16 review, #24).

**Fix:** Put an `*http.Server` under `http.ServerContextKey` in the handler's context, and fail a scrape whose body is shorter than its `Content-Length`.

**Resolution:** Fixed in #891. A handler's context holds an `http.Server`, so a reverse proxy whose upstream dies mid-body panics with `http.ErrAbortHandler`, which fails the scrape and, as in `net/http`, isn't logged as a panic. A body that isn't as long as its `Content-Length`, shorter or longer, fails its scrape with a 503 that gives both numbers.

### 7. ✅ An `HTTPS_PROXY` the Go agent can't use stops it, and an `https://` one's login goes out unencrypted

**Severity:** medium · **Kind:** security · **Confidence:** confirmed

**Where:**
- `go/agent/agent.go:177` (`dialOptions`)
- `website/prometheus-proxy/docs/go-agent.md:158-161`

**Problem:** The Go agent leaves `HTTPS_PROXY` to gRPC, which ignores the URL's scheme and sends a plaintext `CONNECT` to its host and port. It also dials an `http://` URL with no port on 443, not 80. gRPC's `NO_PROXY` ignores a range or `*` with a port, such as `10.0.0.0/8:50051`, which the page the Go Agent page points to says is taken.

**Impact:** With an `https://` or `socks5://` URL the agent never connects, and `https://user:password@…` sends its `Proxy-Authorization` header in the clear at each try, every 3 seconds. The JVM and Rust agents log a warning and connect directly.

**Fix:** Check the variable in `New`. For a URL that isn't `http://`, warn and add `grpc.WithNoProxy()`, as the other two agents do. Take a missing port as 80, and either read `NO_PROXY` as they do or say on the page what gRPC leaves out.

**Resolution:** Fixed in #892. The agent reads `HTTPS_PROXY` and `NO_PROXY` itself (`go/agent/dial.go`), as the Rust agent does, and asks the HTTP proxy for the tunnel, since gRPC has no way to change its default port or how it reads either. A URL that isn't `http://`, or that has a login it can't send, is ignored with a warning that names the variable and never quotes the URL, and the agent connects directly. A missing port is 80, and `NO_PROXY` means what it does to the other two agents, a range or `*` with a port included. A failed connect names the HTTP proxy and what it answered, and one that never answers is given up on.

### 8. ✅ A handler that waited for its turn is told too long a timeout

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `go/agent/scrape.go:118`

**Problem:** `X-Prometheus-Scrape-Timeout-Seconds` gives the whole timeout, though the deadline counts from the scrape's arrival, so the wait for one of the `MaxConcurrentScrapes` turns is left out of it. The Rust agent gives what's left, and the JVM agent starts its clock after the wait.

**Impact:** A probe-style handler that sizes its work by the header overruns, and Prometheus gets a 408 and `up` 0 instead of `probe_success 0`. In a run, the fifth scrape of five at once was told 10 s with 6 s left. The handler's `Context().Deadline()` is right.

**Fix:** Set the header from the time left until the context's deadline.

**Resolution:** Fixed in #891. The header gives the time left until the context's deadline.

### 16. ✅ A handler's error body is dropped and logged nowhere

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `go/agent/result.go:42`
- `go/agent/scrape.go:66`

**Problem:** When a handler answers with an error status, the agent keeps the status and drops the body. Keeping a handler's words from the proxy is deliberate, but the program's log doesn't get them either. The Rust agent logs a source's error as `cause`, and the JVM agent logs an in-process source's.

**Impact:** With the docs' `promhttp.Handler()`, a duplicate or failing collector fails every scrape of the path, and the log says only `the path's handler answered 500 Internal Server Error`. The program has no port to `curl`, so finding the collector takes a code change.

**Fix:** Log the start of the body as `cause`, cut and escaped, beside the status.

**Resolution:** Fixed in #891. The WARN has the start of the body as `cause`, up to 1,024 bytes, since a metrics library's error gives the metric at fault with its labels. The proxy still isn't told it.

### 17. ✅ A proxy given as an IPv6 address with a zone passes `New` and can't be dialed

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `go/agent/agent.go:260`

**Problem:** The endpoint goes into `dns:///` unescaped, so the `%` in `[fe80::1%eth0]:50051` is read as a URL escape. `New` promises an error for any setting that can't work.

**Impact:** The agent logs `invalid URL escape` and never connects, where the JVM agent does. `%25eth0` works in the Go agent and is refused by the JVM's, and the Rust agent refuses both, so no one form suits all three. Very rare.

**Fix:** Escape the zone as the target is built, or refuse one in `New`.

**Resolution:** Fixed in #892. The endpoint is escaped as the target is built, so the form the JVM agent takes works in the Go agent too. The Rust agent still refuses a zone as it's built. `New` now refuses a host with a colon that isn't an IPv6 address, such as `host:50051:50051`, which couldn't be dialed either.

### 20. ✅ A new reason for a failed connect stays at DEBUG for up to 10 minutes

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `go/agent/agent.go:282`

**Problem:** Repeated warnings are told apart by endpoint, step, and gRPC status code. A refused connection and an untrusted certificate are both `Unavailable`. #839 fixed the same thing in the JVM agent, and the Rust agent's key holds the cause.

**Impact:** Someone fixing a proxy goes on reading `connection refused` when the certificate is now the problem. The Go Agent page has the reader tell the two apart in this very line.

**Fix:** Add the error's last cause to the key, without the parts that differ at each try, such as a local port.

**Resolution:** Fixed in #892. The error's text, without its digits, is what tells failures apart, so neither a local port nor the time in an expired certificate's makes it new. As in the other two agents, five causes at most are warned of in 10 minutes, for a text that is new each time.

### 21. ✅ A certificate mismatch is logged without the name that was checked

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `go/agent/scrape.go:249-257` (`maxShown`)

**Problem:** The agent's connect error is cut at 256 characters. gRPC's wrapping takes 187 of them, and Go puts the name it checked last.

**Impact:** For a certificate with more than about 47 characters of names, as a Kubernetes service's has, the line ends before the name. The skill's Go reference tells the reader to look for it there.

**Fix:** Allow more for the agent's own errors, as the JVM agent's 512 does, or drop gRPC's wrapping first.

**Resolution:** Fixed in #892. The error is cut at 1,024 bytes, as a handler's is.

### 22. ✅ A JSON log shows a refusal's cause as a number

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `go/agent/paths.go:76`
- `go/agent/paths.go:191`
- `go/agent/paths.go:198`

**Problem:** The protobuf enum is passed to `slog` itself, whose JSON handler doesn't use `String()`.

**Impact:** The line reads `"cause":1`, so a search for `HELD_BY_ANOTHER_IDENTITY` finds nothing. The WARN lines also carry the proxy's `reason` in words.

**Fix:** Log `cause.String()`.

**Resolution:** Fixed in #892. All three lines log `cause.String()`.

---

## 🦀 Rust Agent

### 9. ✅ Behind a gateway without `readPathNoticesFromProxy`, the agent reconnects forever

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `rust/src/paths.rs:121`
- `rust/src/connection.rs` (`without_details`)

**Problem:** The agent carries on without path notices only on `UNIMPLEMENTED`. When a gateway answers the call with an HTTP 404 that has a body, tonic reads the body's first byte as a message's compression flag and fails the call with `INTERNAL`.

**Impact:** An nginx with a `location =` for each gRPC method but this one, which came with 4.7.0, leaves a Rust agent with no metrics at all. Through nginx 1.31.11 it connected 8 times in 19 s and no scrape got a 200, while the Go and JVM agents connected once and answered every scrape. `docs/AGENT_PROTOCOL.md` says to carry on without the stream.

**Fix:** In `without_details`, empty the body of an answer that isn't a 200 and has no `grpc-status`, so tonic maps the 404 to `UNIMPLEMENTED`. With that change in a scratch copy, the agent connected once and answered every scrape.

**Resolution:** Fixed in #893. The agent empties the body of every answer whose HTTP status isn't 200, so tonic goes by the status: the 404 is `UNIMPLEMENTED`, and the agent carries on without notices. A gateway's other pages are named by their status too, such as `Unavailable` for a 502, where the log line spoke of an invalid compression flag. Behind the same nginx, the agent before the fix connected 10 times in 25 s, and the fixed one once, with its scrape answered.

### 10. ✅ An address that accepts and then fails is the only one ever tried

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `rust/src/dial.rs:249`

**Problem:** hyper-util goes on to a name's next address only when a TCP connect fails. TLS and HTTP/2 come after that, so a failure there ends the attempt, and the next attempt starts at the first address again.

**Impact:** A proxy whose name lists a dead load balancer or a wrong certificate first, in a fixed order, is never reached. In runs, 6 of 6 connections in 15 s went to the bad address, while the Go and JVM agents moved on to the good one. DNS that rotates the addresses lets a later attempt through.

**Fix:** Take each address through the whole handshake before giving up on it, or start each attempt at the address after the one that failed.

**Resolution:** Fixed in #893. An attempt goes on to the name's next address when nothing at the last one answers as a proxy does: the connection closes, TLS fails, or no answer comes. An answer, even an error, ends the attempt. The HTTP proxy's addresses get the same, up to its answer. The log names the first address's failure. With a name whose first address takes the connection and closes it, the agent before the fix never got to the second, and the fixed one connects there within its first attempt, as the Go agent does. The first fix, which left such an address out of the next attempt, was replaced before the merge: behind an HTTP proxy with a dead address, a primary proxy that was down had the agent leave out the HTTP proxy's good one, so it never got to the standby.

### 11. ✅ A certificate the agent trusts is refused when the proxy also sends an expired issuer

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `rust/src/tls.rs:134` (`Verifier`)

**Problem:** `Verifier` falls back to its list of trusted certificates only on `UnknownIssuer` or `Other`. webpki reports the most specific error it met, and here that's the issuer's `CertExpired`.

**Impact:** An agent set to trust the proxy's certificate itself stops connecting once an issuer the proxy still sends has expired, and the error, `certificate expired`, reads as if the trusted one had. The Go and JVM agents connect. An issuer not yet valid, or without the `serverAuth` usage, does the same. The fallback isn't a security hole: an expired or misnamed certificate is still refused.

**Fix:** When the certificate is itself trusted, verify it without the intermediates. In a scratch copy that still refused an expired one, a wrong name, and a stranger's.

**Resolution:** Fixed in #893. A certificate that is itself trusted is checked with no issuers at all. One the proxy sends that has expired, isn't valid yet, or is for clients alone no longer matters, nor does another the agent trusts that has the issuer's name and a newer key. The certificate's name and dates still count, and an agent that doesn't trust it still refuses it.

### 12. ✅ A first call refused with `REFUSED_STREAM` is never sent again

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `rust/src/connection.rs:531`
- `rust/src/connection.rs:154` (`was_not_taken`)

**Problem:** `connectAgent` goes out before the server's settings are acknowledged. nginx refuses a stream at that point when `http2_body_preread_size` is below 65,535 bytes. `REFUSED_STREAM` means the call wasn't handled and can be sent again, but `was_not_taken` doesn't count it, and `ask_for_id` never resends.

**Impact:** Behind such an nginx, the agent never connects on a link with ordinary latency. With 32k and 10 ms, nginx refused 6 of 6 attempts in plaintext and 6 of 6 over TLS, while the Go and JVM agents connected. The directive's default doesn't cause it, and nothing in the repository sets it.

**Fix:** Have `was_not_taken` accept a remote `REFUSED_STREAM`, and have `ask_for_id` make such a call again.

**Resolution:** Fixed in #893. The first call goes through the same resend as the others, which now also takes a remote `REFUSED_STREAM` for a call that wasn't handled. Behind an nginx with a 32k preread and 10 ms each way, the agent before the fix never connected, and the fixed one did at once. A call that's refused every time is made 3 times, and then the attempt fails with that reason.

### 23. ✅ Heartbeats behind a large result on a slow link end the connection

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `rust/src/connection.rs:435`

**Problem:** On a link under about 105 KB/s, a heartbeat waits behind a result's chunks and misses its 5-second deadline, and three in a row end the connection. The JVM agent does the same at 4.11.0, and `docs/AGENT_PROTOCOL.md` prescribes the timing. The JVM agent has `heartbeatMaxInactivitySecs` to get around it, and the Rust agent has nothing.

**Impact:** At 100 KB/s, a result of 2.3 MB gzipped got a 503 after 21.6 s and the agent reconnected. It takes a scrape timeout well past Prometheus's default 10 s to wait that long. The Go agent gets that one through, and fails at 50 KB/s.

**Fix:** Decide whether to add the setting, or to count a result's progress as a sign of life in all three agents and the protocol document.

**Resolution:** Fixed in #893. A result's progress counts, in all three agents and `docs/AGENT_PROTOCOL.md`: a heartbeat that fails while messages of a result still go out starts the count of failures over. A setting would have left each user to find out that they need it. With a result of 2.3 MB gzipped, all three agents failed at 100 KB/s and at 50 KB/s before the change. Now all three get it through at 100 KB/s, the Go and Rust agents at 50 KB/s too, and the JVM agent at 55 KB/s but not at 50. **A limit stays:** up to 1 MiB is still on its way once the last chunk is handed over, and three failed heartbeats take 20 seconds, so below about 50 KB/s a larger result can still end the connection. The JVM agent's `heartbeatMaxInactivitySecs` sets how long that takes.

---

## 🐳 Docker Examples & Demos

### 5. ✅ The compose example and the Docker commands send the agent through Docker's HTTP proxy

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `etc/compose/proxy.yml:30-32`
- `bin/docker-agent.sh`
- `README.md`
- `website/prometheus-proxy/docs/docker.md`
- `website/prometheus-proxy/docs/getting-started.md` (the Quick Start's Docker tab)

**Problem:** Docker sets `HTTPS_PROXY` in every container when `~/.docker/config.json` names an HTTP proxy, and from the next release the agent follows it. That HTTP proxy can't resolve `proxy`, a name only Docker's network knows. `demos/no-http-proxy.env` closes the same gap for the demos.

**Impact:** From the next release, someone on a network with an HTTP proxy follows the compose example and the agent never connects. With those variables set, the agent at this commit got no connection and both paths answered 404, while 4.11.0 connected. `bin/docker-agent.sh`, the README, and Basic Usage break newly only where the config URL can also be fetched directly.

**Fix:** Blank the four variables for the agent in each example, as that file does, or set `NO_PROXY` to the proxy's name. With `docker run`, blank both cases, since Docker fills in whichever is missing. Say on the Docker page that Docker sets the variable.

**Resolution:** Fixed in #894. Each example whose agent shares a Docker network with its proxy sets `NO_PROXY` to the proxy's name: `etc/compose/proxy.yml`, `bin/docker-agent.sh`, the README, `llms.txt`, and the Docker page's Basic Usage, background, and compose examples. One variable is enough, since the agent reads the capitals first, where blanking `HTTPS_PROXY` takes both cases. The script leaves a `PROXY_HOSTNAME` that's set to Docker's config, and an example whose proxy is on another host sets nothing, since the HTTP proxy may be its only way there. The Docker page's new section, Docker's HTTP Proxy, says what Docker sets and when to add `NO_PROXY`, and the Quick Start, Troubleshooting, the upgrade notes, and the coding-agent skill link to it. With an HTTP proxy in Docker's config, the compose example's agent never connected before, and connects at once now.

### 13. ✅ The Go demo's Squid config leaves out two things the packaged one has

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `demos/go/squid/squid.conf:4`
- `demos/go/squid/squid.conf:6`

**Problem:** The file replaces the image's config. Without its `max_filedescriptors 1024`, Squid sizes a table by the container's open-file limit. And it lets in clients from three private ranges only, where the packaged list is wider.

**Impact:** On Debian 13 with the distribution's own Docker packages, a container's limit is 1073741816, and Squid dies over and over with `FATAL: xcalloc: Unable to allocate 1073741816 blocks of 432 bytes!`. `make up` then gives up after 60 s. With Docker's address pools moved to 100.64.0.0/10, each truck gets a 403. Both failures were reproduced with the image's Squid. Current Docker releases mostly set a lower limit.

**Fix:** Add `max_filedescriptors 1024`, and allow every client, since Squid's port isn't published.

**Resolution:** Fixed in #900. The config sets `max_filedescriptors 1024` and lets in every client, still to port 443 alone. In Docker with a limit of 1073741816 files, the old config's Squid ran out of memory and was killed, and with its network in 100.64.0.0/10 it answered a client 403; the new one opens the tunnel in both.

### 14. ✅ `fridge` scenarios of the Go demo die in a locale with a decimal comma

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `demos/go/demo.sh:321` (`show_scrape`)

**Problem:** `printf '%.1f'` is given curl's `0.004321`. In a German, French, or Spanish locale bash refuses that as a number and returns 1, and `set -e` ends the script.

**Impact:** `./demo.sh fridge panic`, `hang`, and `fix` stop after their first line, which ends the tour's part 5 and leaves the taco truck's sensor broken. Reproduced with `LC_ALL=de_DE.UTF-8`.

**Fix:** Format the time with `LC_ALL=C awk`, or cut the string. A `LC_ALL=C` prefix on `printf` does nothing in macOS's bash 3.2.

**Resolution:** Fixed in #900. `bin/demo-lib.sh`, which every demo's script sources, sets `LC_NUMERIC=C`, and moves `LC_ALL`, which would override it, to `LANG`. So `show_scrape` and `prom_number`, which failed the same way on a value that isn't whole, read a number in any locale, and the network demo's `kb` prints 7.5 where it printed 7,5. With `LC_ALL=de_DE.UTF-8`, the three scenarios and the tour's part 5 now run to their end.

### 28. ✅ The Go tour has the reader select a path in a view that has no selection

**Severity:** low · **Kind:** docs · **Confidence:** confirmed

**Where:**
- `demos/go/demo.sh:471-473`

**Problem:** Part 5 opens the proxy dashboard's Paths view and says to select the fridge's path to see its recent scrapes. That view has no selection or drill-in on purpose.

**Impact:** Clicking the path does nothing. Recent scrapes are in the Agents view, under the selected agent.

**Fix:** Send the reader to the Agents view, and have them select `taco-truck`.

**Resolution:** Fixed in #900. The step sends the reader to the Agents view, to click taco-truck, whose recent scrapes list each of the fridge's with its status and outcome.

### 29. ✅ Two demos give sizes in characters where the dashboard shows KB

**Severity:** low · **Kind:** docs · **Confidence:** confirmed

**Where:**
- `demos/network/demo.sh:603, 622`
- `demos/basics/demo.sh:286`
- `demos/network/README.md:178`
- `demos/basics/README.md:158`

**Problem:** The proxy dashboard's Recent scrapes give a body's size in KB since native histograms came in. The two tours still say `about 199,000 characters` and the like.

**Impact:** The reader looks for a number that isn't on the page. The rows read about 194 KB, 484 KB, and 469 KB.

**Fix:** Give the sizes as the dashboard shows them.

**Resolution:** Fixed in #900. The tours and READMEs give about 195 KB, 485 KB, and 469 KB, as do the site's Basics Demo and Network Demo pages, which gave characters too. 4.11.0's dashboard still shows characters, so both demos' `NEEDS_RELEASE_AFTER` is now 4.11.0, and until the next release their `make up` builds the proxy and agents from the checkout.

### 30. ✅ The Rust demo's `NEEDS_RELEASE_AFTER` names too old a release

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `demos/rust/demo.sh:33`

**Problem:** It's 4.7.0, but part 3 shows the proxy's TLS handshake failures, which came in 4.10.0. The newest release that lacks something the demo shows is 4.9.0.

**Impact:** None today, since the docs give 4.11.0. AGENTS.md defines the value, and nothing checks this one.

**Fix:** Set it to 4.9.0, and name the handshake count in the comment.

**Resolution:** Fixed in #900. It's 4.9.0, and the comment names the count of failed TLS handshakes. No other demo uses a metric that the first release its `make up` would run lacks.

---

## ⚙️ CI & Releases

### 15. ✅ The daily cleanup deletes required checks of the owner's open pull requests

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `.github/workflows/container-tests.yml:28`
- `.github/workflows/container-tests.yml:75`
- `.github/workflows/cache-cleanup.yml:91`

**Problem:** Both container jobs skip at the job level for the owner's pull requests into `develop`, so the whole run concludes `skipped`. The cleanup deletes every skipped run, whatever its age, and the run's check results go with it.

**Impact:** A pull request left open past the daily cleanup waits for `container-tests` and `helm-smoke`, which `develop`'s protection requires, until something is pushed to it or an admin bypasses it. Cleanup run 51795688089 deleted run 51751048510 of #859 while that was open. #859 merged only after a later commit brought the checks back.

**Fix:** Skip in the jobs' steps, as `security.yml`'s image scan does, which works as soon as it's merged. Or leave `pull_request` runs out of the cleanup, which runs from `master`.

**Resolution:** Fixed in #898, in the cleanup: it no longer deletes a run for having been skipped. That rule was for the Claude Code workflow, most of whose runs were skipped, and which #757 removed. Since then it could delete only these runs. The cleanup runs from `master`, so the fix takes effect with the next release. Until then, closing the pull request and opening it again brings its checks back.

### 18. ✅ The steps for the Rust agent's next version leave the demo's lock file behind

**Severity:** medium · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `docs/RELEASE.md:282-284`
- `demos/rust/app/Cargo.lock:663-664`

**Problem:** The steps bump `rust/Cargo.toml` and run `cargo update -w` in `rust`. The demo's `Cargo.lock` records the crate's version too, and its check and its image build use `--locked`.

**Impact:** Followed as written, on scratch copies, `cargo clippy --locked` and `cargo build --release --locked` in the demo both exit 101. The owner's pull request skips the `rust` job, so it would first show on `develop`, where it holds up `make rust-release` and `make release-check` until a second change.

**Fix:** Add `cargo update -w` in `demos/rust/app` to the step.

**Resolution:** Fixed in #899. `RustReleaseTest`, which runs before each commit, also fails when either lock file gives the crate another version than its `Cargo.toml`.

### 19. ✅ `make release-check` passes when the Rust agent changed since its published version

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `Makefile:1039-1046` (`_check-rust-crate`)
- `docs/RELEASE.md:129-130`

**Problem:** The check compares only the version in `rust/Cargo.toml` with crates.io and the tag, not the code under it. `docs/RELEASE.md` warns of the same gap for the Go agent, with a `git log` to run, and has no such warning for the Rust one.

**Impact:** A proxy release could deploy docs for a method that the crate on crates.io doesn't have. It can't happen until 0.1.0 is published and `rust/` changes after that.

**Fix:** Fail when `rust/`'s sources differ from the tag's, or give the Rust step the Go step's warning.

**Resolution:** Fixed in #899: the check fails, and lists the commits, when the agent's sources or its `Cargo.toml` differ from the tag's, leaving out its tests and dev dependencies, which no user of the crate gets.

### 27. ✅ A waiting CI run on `develop` can be cancelled, and the full TLA+ check with it

**Severity:** low · **Kind:** correctness · **Confidence:** confirmed

**Where:**
- `.github/workflows/ci.yml:15`
- `.github/workflows/ci.yml:153-173`

**Problem:** GitHub cancels a waiting run when a newer one joins its concurrency group, whatever `cancel-in-progress` says, so the comment that `develop` runs are never cancelled is wrong. The next run compares only its own commit with the one before, so it doesn't see the spec change.

**Impact:** With three merges within one run, the middle one's TLA+ change gets only the quick check. It happened to run 50372299565 (#796), before the owner's pull requests skipped the job. `make release` runs the full check, so a broken spec is found late, not released.

**Fix:** Give each push a concurrency group of its own, or set `queue: max` for pushes, and correct the comment.

**Resolution:** Fixed in #898: every run but a pull request's has a concurrency group of its own, by its run ID, in `ci.yml` and in the four other workflows a push runs, which said or did the same.

---

## 📚 Docs, Proofs & Tests

### 31. ✅ The home page and Getting Started count six more demos where there are eight

**Severity:** low · **Kind:** docs · **Confidence:** confirmed

**Where:**
- `website/prometheus-proxy/docs/index.md:137`
- `website/prometheus-proxy/docs/getting-started.md:634`

**Problem:** Both say the Demos page `lists six more`, three of them apps that embed the agent. With the Go and Rust demos it's eight, five of them apps.

**Impact:** The two pages most readers start at leave out the new demos.

**Fix:** Correct both counts.

**Resolution:** Fixed in #903. Both pages say `eight more`, five of them apps. `DemoTourTablesTest` now compares both counts, and the Demos page's count of them all, with the demos there are, so the next new demo can't leave them behind.

### 32. ✅ Five Lean models build in code that no copy ties to the source

**Severity:** low · **Kind:** tests · **Confidence:** confirmed

**Where:**
- `specs/lean/TrustedProxies/Model.lean:84, 117`
- `specs/lean/KeyedThrottle/Model.lean:67`
- `specs/lean/MetricFilter/Model.lean:375`
- `specs/lean/MergeTexts/Model.lean:64`
- `specs/lean/SafeNext/Model.lean:81`

**Problem:** `LeanModelTest` compares each copy in a model with the Kotlin. These models spell out a function or constant, such as `isTrusted` or `MAX_WARNINGS_PER_WINDOW`, without a copy of it, which `specs/lean/README.md` asks for.

**Impact:** A change to one of them would leave a proof about the old value, with every check green.

**Fix:** Add the copies.

**Resolution:** Fixed in #903. The five models copy `isTrusted` and `BYTE_MASK`; `forWarnings` and `MAX_WARNINGS_PER_WINDOW`; `Exposition.firstNonBlank`; `EOF_MARKER`; and `MAX_NEXT_LENGTH`. A check of the other eight, against every function and constant their copies name, found four more with the same gap: `RelayFeed` (`RelayLimits.FEED`, which the model takes to be `RelayCodec.MAX_FEED`), `RelayRows` (`worse`), `RelayBatches` (`pathsUpdate`), and `PathLedger` (`of`, `identityOf`, `chargeOf`, `takeBack`, `showingFirstAgent`, and `keepWaiting`). They have their copies too. Every model already matched its source, so no proof changed.

### 33. ✅ Two new test files spell out port 50051

**Severity:** low · **Kind:** tests · **Confidence:** confirmed

**Where:**
- `src/test/kotlin/io/prometheus/agent/NoProxyTest.kt:98`
- `src/test/kotlin/io/prometheus/agent/HttpConnectProxyTest.kt:123, 130, 158, 173, 201, 251-252`

**Problem:** AGENTS.md asks new tests to use `TestPorts.PROXY_AGENT_PORT`.

**Impact:** None: nothing binds the port.

**Fix:** Import the constant.

**Resolution:** Fixed in #895.

---

## ✅ Checked and Clean

These were run or traced, and hold. Later reviews can treat them as a baseline, and recheck them only where the code changes.

- **Path handover.**
  - With one identity for both agents, the agent that restarted took its path back, 3 of 3.
  - An agent kept its path through a rolling redeploy, where the new process registers before the old one stops, in one run.
- **Path notices missing.** A proper gRPC refusal (`grpc-status: 12`) and a 404 with no body leave all three agents connected without the notices.
- **TLS in the Rust agent.** `Verifier`'s fallback skips neither the expiry nor the name. A wrong name, a stranger's certificate, and an expired trusted one are all refused.
- **HTTP proxies.** The JVM and Rust agents ignore an `HTTPS_PROXY` they can't use, with a warning, and connect directly. The Go agent gets through an `http://` one given with its port.
- **nginx.** The configs in the repository and its docs route `location /` and leave `http2_body_preread_size` alone, so none of them sets off #9 or #12.
- **Docker's HTTP proxy.** The demos, the Helm charts, and the container tests aren't affected by #5.
- **Large results.** At 130 KB/s, all three agents got a result of 4.4 MB gzipped through.

### Considered, Not Reported

- **A path listed twice in `pathConfigs`** would trip `PathNoticeGate.holding`, but the agent refuses to start with one.
- **A `ConnectionBinding` left from an earlier attempt** was traced and does no harm: each is made with its channel, and a channel that's shut down makes no more connections.
- **The two new Grafana dashboards' queries** name series that exist.
- **A second outage within 10 minutes** can log nothing above DEBUG in the Go and Rust agents. The Go Agent page says that a repeated failure is, so this is as documented.

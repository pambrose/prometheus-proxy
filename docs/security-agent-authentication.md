# Security Finding: Unauthenticated Agent Registration / Path Hijacking

**Status:** Mitigated when agent authentication is configured — per-agent identities (`proxy.auth`), a pre-shared
token, and/or mutual TLS. The agent port is still **unauthenticated by default**, and remediation item 4 is only
partly implemented.
**Severity:** High when no authentication is configured and the agent port is reachable
**Component:** Proxy gRPC service (agent-facing port, default `50051`)
**Identified:** 2026-06 code review · **Updated:** 2026-11 (per-agent identities, call binding, reflection off by default, and limits per identity)

> This document tracks a security limitation in the proxy's agent-facing gRPC interface. It was first recorded as
> a design gap: the proxy performed no application-level agent authentication. Since then the proxy has gained a
> pre-shared token, per-agent identities with path authorization (#204), and checks that bind each agent call to
> the agent it names (#208, and findings #1 and #2 of `docs/archive/CODE_REVIEW_SEPTEMBER_2026.md`). The sections below
> describe the current state and the gaps that remain.

## Summary

By default the proxy accepts agent gRPC connections on port `50051` with **no application-level
authentication**. Any process that can reach that port can register itself as an agent and register paths.
Because path registration for a non-consolidated path **displaces** the path's existing owner, a rogue agent can
take over a path and serve arbitrary metrics to Prometheus in place of the legitimate agent.

Three controls close this, and they can be combined:

| Control                            | What it stops                                                          |
|:-----------------------------------|:-----------------------------------------------------------------------|
| Per-agent identities (`proxy.auth`) | Unknown agents, and registration of paths outside an identity's globs  |
| Pre-shared token (`agentToken`)    | Unknown agents only — token holders can still take over any path       |
| Mutual TLS                         | Peers without a client certificate from the proxy's trust store        |

Network segmentation — restricting port `50051` to trusted agents — remains the minimum bar for any plaintext
deployment.

## How agent calls are authenticated and bound

1. **Authentication.** When at least one identity is configured (a `proxy.auth` entry or the legacy
   `proxy.agentToken`), `AgentAuthServerInterceptor` requires an `agent-token` metadata header on every
   `ProxyService` call and, when reflection is enabled, every reflection call. `AgentAuthManager` resolves the token
   to an identity by comparing SHA-256 digests with `MessageDigest.isEqual`. A missing or unknown token is rejected
   with `UNAUTHENTICATED` before the call runs. The proxy's and the agent's own log lines never show a token;
   grpc-netty's DEBUG lines do, so `--log_level` never sets a library's logger noisier than INFO (December 4 audit,
   #15).
2. **Path authorization.** `registerPath` rejects a path that matches none of the caller identity's glob patterns.
   An identity with an empty `paths` list — and the legacy shared token — may register any path. However many paths
   its globs match, an identity's agents may hold at most `proxy.internal.maxPathsPerIdentity` (100,000) together, and
   each connection at most `maxPathsPerAgent` (20,000), and its paths at most `maxPathMBytesPerIdentity` of the
   proxy's memory, as the proxy estimates it.
3. **Binding calls to the agent they name.** Agent calls carry a caller-supplied `agentId`, and agentIds count up,
   from a number each proxy process picks at random, so the proxy checks that the caller is the agent it names:
   - **Transport filter enabled (the default).** `ProxyServerTransportFilter` assigns an agentId to each connection
     and `ProxyServerInterceptor` publishes it on the gRPC context. `registerAgent`, `registerPath`,
     `unregisterPath`, `readRequestsFromProxy`, `readPathNoticesFromProxy`, and `sendHeartBeat` reject a request whose
     agentId is not the connection's. Scrape results — unary and chunked — are accepted only from the agent the scrape was sent to.
     A connection serves one agent (`ConnectionHold`): each of those calls, scrape results included, must also present
     the identity of the first that named the agent, and `registerAgent` refuses a second agent, by its identity or its
     launch ID, until the first has left, when `AgentConnection` gives the connection a new agentId. So a reverse proxy
     or service mesh that puts several agents on one connection needs the transport filter disabled.
   - **Transport filter disabled (`transportFilterDisabled`, for example behind nginx).** There is no
     connection-assigned agentId. Instead, `connectAgentWithTransportFilterDisabled` records the caller's identity
     on the new agent context, and the same calls, including scrape results, must present that identity. Each call
     checks the identity on the context it then acts on, from one lookup: `readRequestsFromProxy` streams that
     context, and as the stream ends removes only that context (`Proxy.removeAgentContextIfCurrent`), so a stream
     that names an agentId before it is assigned gets `NOT_FOUND` and can't later read or remove the context
     another identity connects with under it. Each identity may hold at most `proxy.internal.maxAgentsPerIdentity`
     (10,000) agent contexts; a connect past that gets `RESOURCE_EXHAUSTED`.

The binding checks are `connectionMismatchReason`, `callerMayActOn`, `sharedConnectionReason`, and
`isScrapeOwnedByConnection` in `proxy/ProxyServiceImpl.kt`. A rejected call never refreshes the named agent's activity
time and never removes its context.

## Remaining gaps

- **Unauthenticated by default.** With no token, no identities, and no mutual TLS, the original finding applies in
  full. The proxy logs a startup warning in this configuration. If reflection is also enabled, any peer can list
  and describe the API.
- **A shared token authenticates agents but cannot tell them apart.** Every holder of `proxy.agentToken` has
  allow-all path authorization and the same identity, so any of them can take over any other holder's path. When
  `proxy.auth` is added alongside a legacy token, the legacy token keeps allow-all path authorization until it is
  removed, though it can no longer take over a path a live `proxy.auth` identity serves.
- **Transport filter disabled, without per-agent identities.** In this mode calls can be bound only to an
  identity. Agents that share one — the legacy token, or a single `proxy.auth` entry used by several agents — or
  that connect with no authentication at all are indistinguishable to the proxy. One of them can act on another's
  agent context: read its scrape requests (including a forwarded Prometheus `Authorization` header), unregister its
  paths, or answer its scrapes. Give each agent its own identity, or keep the transport filter enabled and give each
  agent a connection of its own, as one that connects directly or through TCP pass-through has.
- **One identity's agent limit is shared by its agents.** With the transport filter disabled, a peer of an
  identity that calls `connectAgentWithTransportFilterDisabled` in a loop can hold all
  `proxy.internal.maxAgentsPerIdentity` of that identity's contexts until they are evicted, about 70 seconds after
  its last call, and meanwhile that identity's other agents can't reconnect. The limit bounds the proxy's memory,
  which a peer could otherwise exhaust, and other identities are unaffected; but with agent auth off, or on the
  legacy token, every agent has one identity, so such a peer keeps every agent from reconnecting.
- **One identity's path limit is shared by its agents.** `proxy.internal.maxPathsPerIdentity` bounds the paths an
  identity's agents hold together, however many connections they open, so one of them can register paths until the
  identity's other agents are refused new ones, until it gives them up or disconnects. Other identities are
  unaffected; but with agent auth off, or on the legacy token, every agent has one identity, so such a peer fills the
  whole fleet's limit. The count is a ceiling, not a share; `proxy.internal.maxPathMBytesPerIdentity` is the share,
  by default half of `maxPathMBytes` with two identities or more, so one identity's paths can't fill the proxy's path
  budget, though one identity's agents still compete with each other. The scrapes in flight for its paths, and what
  their results and unzipped bodies hold, have shares too, `maxInFlightScrapeRequestsPerIdentity` and
  `maxInFlightResultMBytesPerIdentity`, half of each total by default with two identities or more.
- **Path takeover within one identity.** A non-consolidated registration still replaces a live owner that
  connected with the same identity, which keeps redeploys working. Unauthenticated agents, and every holder of the
  legacy token, share one identity, so any of them can still take over another's path. See remediation item 4.
- **Consolidated paths within one identity.** A consolidated path now records the identity that registered it, and
  an agent of another identity is refused while agents still serve it — but agents that share an identity can still
  join each other's consolidated paths, and every unauthenticated agent, like every holder of the legacy token,
  shares one. An agent that joins answers a share of every scrape of the path: its output is merged into the
  response, and one that never answers holds each scrape until it times out. Separating those agents takes
  per-agent identities.

## Affected code

These code paths define the default, unauthenticated behavior:

- `proxy/ProxyServerTransportFilter.kt` — `transportReady()` creates an `AgentContext`, through `AgentConnection`, and
  assigns the next `agentId` for every accepted transport, before any application message is exchanged.
- `proxy/ProxyServiceImpl.kt` — `connectAgent()` only checks that the agent's `transportFilterDisabled` setting
  matches the proxy's. With no identities configured, no token or client identity is required.
- `proxy/ProxyServiceImpl.kt` → `proxy/ProxyPathManager.kt` — `registerPath()` → `addPath()`. For a
  non-consolidated registration of a path that already has a non-consolidated owner, the proxy overwrites the
  path when the owner connected with the same identity or is no longer valid, and increments
  `agentDisplacementCount`. It invalidates the displaced agent's context only when it holds no other paths and is of
  the registering agent's launch; one of another launch stays connected, is told who took the path, and may take it
  back with a reclaim, which the proxy refuses while a live agent of another launch serves it. A live owner of
  another identity keeps the path.
- `proxy/ProxyGrpcService.kt` — installs `AgentAuthServerInterceptor` for every service on the agent port only when
  `AgentAuthManager` holds at least one identity, and registers the reflection service only when
  `reflectionDisabled` is false (the default is true).

## Preconditions

The original finding is exploitable when **all** of the following hold:

1. **Network reachability** — the attacker can reach the proxy's agent gRPC port (default `50051`). In a correct
   deployment this port is exposed only to trusted agents inside the firewall; the exposure is what elevates this
   to High.
2. **No mutual TLS** — the proxy does not require agents to present a client certificate. TLS is opt-in:
   `isTlsEnabled` requires both a certificate chain and a private key, each as a file (`certChainFilePath`,
   `privateKeyFilePath`) or as PEM (`certChainPem`, `privateKeyPem`), and all four default to empty, i.e. plaintext.
3. **No agent authentication, or a token the attacker holds** — no token or identities are configured, or the
   attacker holds a token whose identity is authorized for the target path (for example the shared
   `proxy.agentToken`).

## Attack scenario

1. The attacker reaches `proxy-host:50051` — for example, the port is exposed to a wider network than intended, or
   the attacker has a foothold on an adjacent host. *Blocked by network segmentation.*
2. The attacker runs a minimal gRPC client speaking the `ProxyService` protocol
   (`src/main/proto/proxy_service.proto`), which is public in the project's repository. If gRPC reflection has been
   enabled without agent authentication, `grpcurl` can also enumerate the service shape.
3. The attacker calls `connectAgent` → `registerAgent` → `registerPath` for an existing path such as
   `/node-exporter`. *Blocked by mutual TLS or by agent authentication; per-agent identities also block a path
   outside the attacker's globs, and a path a live agent of another identity already serves.*
4. The proxy gives the path to the attacker's context. The legitimate agent, of another launch, stays connected
   without the path, is told who holds it, and has its reclaims refused while the attacker's agent stays connected.
5. Prometheus scrapes `proxy-host:8080/node-exporter` and receives **attacker-controlled metrics**. The attacker
   can fabricate values to mask an outage, hide an intrusion, or trigger or suppress alerting and autoscaling
   decisions driven by those metrics.

In **consolidated** mode the attacker cannot displace the existing owner — the proxy rejects a consolidated /
non-consolidated mismatch — and can no longer *join* the path either, unless it holds the identity that registered
it or the agents serving it are already gone. Where every agent shares one identity — no agent auth, or the legacy
token — joining still answers a fraction of scrape requests with fabricated data.

## Impact

- **Integrity of metrics** — Prometheus consumes attacker-controlled data for hijacked paths. This is the primary
  risk: monitoring, alerting, and autoscaling built on these metrics can be misled.
- **Availability** — one registration, held open, keeps the path from the real agent, through the real agent's
  reconnects too, until the attacker's agent disconnects or is evicted, or the real agent restarts as a new launch.
- **Information disclosure** — when reflection is enabled without agent authentication, a peer can enumerate the
  full RPC surface.
- **Confidentiality, in one configuration** — with the transport filter disabled, a peer that shares another
  agent's identity (or any peer, when no authentication is configured) can read that agent's scrape requests,
  which include any `Authorization` header Prometheus forwards. With the transport filter enabled, the connection and
  identity bindings prevent this, but between peers that share both an identity and a connection.

## Current mitigations

- **Per-agent identities with path authorization** — define identities under `proxy.auth`, each with its own token
  and allowed path globs. Agents present their identity's token with `--agent_token` / `AGENT_TOKEN` /
  `agent.agentToken`. This closes path takeover between identities and makes a shared proxy safe for multiple
  teams. Identities are read at startup, so revoking one requires a proxy restart. See the Security page of the
  documentation site for configuration and migration from a shared token.
- **Pre-shared agent token** — set the same secret on both sides with `--agent_token` / `AGENT_TOKEN` /
  `proxy.agentToken` (proxy) and `agent.agentToken` (agent). The proxy rejects any call with a missing or
  unrecognized token. It authenticates agents but does not scope what they may register.
- **Mutual TLS** — set the proxy's `trustCertCollectionFilePath` (or `trustCertCollectionPem`) together with the TLS
  certificate and key so the proxy requires a valid client certificate, and provision agents with certificates. See
  the `tls { … }` blocks in `config/config.conf`.
- **Network segmentation** — restricting port `50051` to trusted agents (firewall rules, a private network, a
  service mesh) removes the reachability precondition, and should be treated as a hard requirement for any
  plaintext deployment. A service mesh whose sidecars handle HTTP/2 shares connections among agents, so disable the
  transport filter with one, or have it pass the port through as TCP.

## Recommended remediation

In rough priority order:

1. **Optional pre-shared agent token.** ✅ **Implemented.** A shared secret (`--agent_token` / `AGENT_TOKEN` /
   `proxy.agentToken` on the proxy, `agent.agentToken` on the agent) sent in the `agent-token` metadata header. The
   proxy rejects a missing or unrecognized token with `UNAUTHENTICATED`, and when no token is configured it keeps
   the open behavior and logs a startup warning. It has since been extended into per-agent identities (below).
2. **Document mutual TLS as the recommended production posture** and network segmentation as the minimum bar for
   plaintext deployments. **Partially addressed:** the documentation site's Security page recommends mutual TLS
   and/or restricting the agent port for production.
3. **Disable gRPC reflection by default.** ✅ **Implemented.** `reflectionDisabled` defaults to `true` in
   `config/config.conf`, so a peer cannot trivially enumerate the API; operators who need reflection for tooling can
   set it to `false`. When enabled, reflection sits behind the same agent authentication as `ProxyService`.
4. **Consider rejecting path displacement by default.** **Partly implemented.** A live agent's non-consolidated
   path can now be taken over only by an agent that connected with the same identity, so a redeploy still reclaims
   its paths while one `proxy.auth` identity can no longer replace another's. Takeover between agents that share an
   identity — every unauthenticated agent, or every holder of the legacy token — is unchanged, because rejecting it
   would break redeploys; separating those agents takes per-agent identities. `agentDisplacementCount` counts each
   takeover. A consolidated path is covered by the same rule: it records the identity that registered it, and an
   agent of another identity may join only once no valid agent still serves it.

### Implemented since the original finding

- **Per-agent identities and path authorization** (#204) — `proxy.auth` identities, each scoped by path globs.
- **agentId bound to the connection** (#208) — `registerAgent`, `registerPath`, `unregisterPath`, and
  `readRequestsFromProxy` reject a request naming another connection's agent.
- **Scrape results and heartbeats bound, and identity binding with the transport filter disabled** (#241, findings
  #1 and #2 of `docs/archive/CODE_REVIEW_SEPTEMBER_2026.md`) — scrape results are accepted only from the agent the scrape
  was sent to, `sendHeartBeat` is bound like the other calls, and filter-disabled deployments bind calls to the
  identity recorded at connect.
- **Accurate startup warnings** (finding #6 of `docs/archive/CODE_REVIEW_SEPTEMBER_2026.md`) — the "agent port is
  unauthenticated" warning no longer treats a trust store as mutual TLS unless TLS is enabled, and the proxy and
  the agent each warn when agent tokens are configured without TLS and would be sent in cleartext.
- **Consolidated paths bound to one identity** — a consolidated path records the identity that registered it, and an
  agent of another identity may join only once no valid agent still serves it, closing the last way one identity
  could put its metrics on another's path.
- **Per-agent path limits** (finding #14 of `docs/archive/CODE_REVIEW_LATE_SEPTEMBER_2026.md`) — `proxy.internal.maxPathsPerAgent`
  (20,000), `maxPathLength` (512), and `maxLabelsSizeBytes` (8 KiB) bound what one agent connection can register. On
  their own they didn't bound an identity, which could open any number of connections, each with a fresh quota; see
  the paths-per-identity limit below.
- **No pre-auth agents** (finding #15) — the transport filter still assigns every connection an `agentId`, but its
  context stays pending until the connection's first authenticated call: until then it isn't logged at INFO,
  counted in `proxy_agent_map_size`, listed on the dashboard or health checks, or announced as `AgentConnected`.
  That first call can be any RPC on the agent service, not only `connectAgent` (finding #26 of
  `docs/archive/CODE_REVIEW_OCTOBER_27_2026.md`): `ProxyServerInterceptor` announces the connection on every call that
  reaches it, and with agent auth configured a call reaches it only after `AgentAuthServerInterceptor`, which runs
  first as a server-wide interceptor, has accepted its token. Before, only `connectAgent` announced, so a client that
  skipped it, learning its `agentId` from the `agent-id` header of any response, could register paths and serve
  scrapes while missing from the agent views. The stock agent calls `connectAgent` first, so it is announced as
  before.
- **Paths bounded before they are authorized** (finding #22 of `docs/archive/CODE_REVIEW_OCTOBER_27_2026.md`) —
  `registerPath` checks a path's length, segment, and labels size before it matches the path against the caller's
  globs, and the globs are matched by a linear two-pointer matcher instead of a backtracking regex, which took
  seconds on a 512-character path for a glob with four stars. A denied path is logged and returned truncated.
- **Agent-reported fields bounded** (finding #23 of `docs/archive/CODE_REVIEW_OCTOBER_27_2026.md`) —
  `proxy.internal.maxAgentFieldLength` (256) and `maxAgentProxyEndpoints` (16) cut the name, host name, launch ID,
  and endpoint list an agent reports at `registerAgent`, which are repeated for every path it serves in logs,
  service discovery, the dashboard, and `/debug`. The per-path log lines name the `agentId` instead.
- **Service-discovery labels limited** (finding #12 of `docs/archive/CODE_REVIEW_LATE_SEPTEMBER_2026.md`) — agent labels can no
  longer set `__`-prefixed keys, and `proxy.service.discovery.reserveJobAndInstanceLabels` keeps them from setting `job`
  and `instance`, so an identity can't pass its targets off as another identity's.
- **Path metadata and scrape results bounded** (finding #12 of `docs/archive/CODE_REVIEW_NOVEMBER_11_2026.md`) — a path's
  target URL is redacted and then cut to `proxy.internal.maxTargetUrlLength` (2048), and its source to
  `maxAgentFieldLength`, so ~100 registrations of 4 MiB values can no longer exhaust the proxy's heap. A scrape's
  failure reason, URL, and content type are cut to 4,096 characters, as a chunked transfer's header already was, before
  `/debug` keeps them or a log line shows them.
- **Service-discovery labels parsed once** (finding #15) — a path's labels are parsed and filtered when it registers,
  which warns about the ones left out; each service-discovery request, on the unauthenticated scrape port, only copies
  the result, where it re-parsed every path's labels and logged each bad value whole at WARN.
- **Agent-supplied values escaped in the logs** (finding #16) — every value an agent supplies is logged through one
  helper, `AgentValues.shownValue`, which cuts it and escapes its control characters, so a path, a label key, or the
  agent's name, host name, or launch ID can't forge log lines. A path with whitespace, a control character, `?`, or
  `#`, which no scrape can reach, is refused at registration (and in an agent's `pathConfigs` at startup).
- **The scrape-request stream bound on one lookup** (finding #14) — with the transport filter disabled,
  `readRequestsFromProxy` checked the caller's identity on one lookup, streamed what a second found, and removed the
  agentId as it ended, even after a `NOT_FOUND`. A caller that named the next agentId could stream, or remove, the
  context another identity connected with under it. It now checks, streams, and removes the one context it looked up.
- **Agent contexts per identity limited** (finding #17) — with the transport filter disabled, each
  `connectAgentWithTransportFilterDisabled` call created and announced a context, with its own path quota, that
  lasted until its stream ended or it was evicted, with no limit. `proxy.internal.maxAgentsPerIdentity` (10,000)
  now bounds the contexts each identity holds, and a connect past it is refused with `RESOURCE_EXHAUSTED`, which the
  agent retries.
- **Labels bounded, and paths per identity** (finding #20 of `docs/archive/CODE_REVIEW_NOVEMBER_23_2026.md`) — within
  `maxLabelsSizeBytes`, 8 KiB of one-character labels kept about 130 KiB a path once parsed, beside the labels as
  sent, so a few thousand registrations on one connection, a fraction of its quota, could exhaust the Helm chart's
  proxy heap. A path's labels are now parsed once, and kept only parsed, and `proxy.internal.maxLabelsPerPath` (64)
  refuses more labels than that as `INVALID_PATH`, which bounds what a path keeps to about 28 KiB at the defaults.
  `proxy.internal.maxPathsPerIdentity` (100,000) bounds the paths an identity's agents hold together, whether or not
  the transport filter is on, and refuses more as `PATH_LIMIT_REACHED`; with agent auth off, or on the legacy token,
  every agent shares one identity, so the limit is a total. The defaults are set above normal use, not to fit a small
  heap: a connection at `maxPathsPerAgent` with paths at every other limit still holds about 400 MiB, more than the
  chart's 384 MiB heap. Since then, `proxy.internal.maxPathMBytes`, half the heap by default, and
  `maxPathMBytesPerIdentity` bound what the paths hold in bytes, metric series and dashboard history included, and
  refuse more as `PATH_BUDGET_FULL`, which an agent retries until paths go.
- **A connection serves one agent** — with the transport filter on, calls are bound to the identity that has the
  connection as well as to the connection, and a second agent there is refused, with a reason that names the setting to
  change. An agent gets back in over a connection a reverse proxy kept open, once the proxy has seen the last one leave
  or evicted it.

## References

- gRPC service definition: `src/main/proto/proxy_service.proto`
- Authentication: `src/main/kotlin/io/prometheus/proxy/AgentAuthManager.kt`,
  `src/main/kotlin/io/prometheus/proxy/AgentAuthServerInterceptor.kt`
- Call binding and agent RPCs: `src/main/kotlin/io/prometheus/proxy/ProxyServiceImpl.kt`,
  `src/main/kotlin/io/prometheus/proxy/ProxyServerInterceptor.kt`
- Transport filter (agentId assignment): `src/main/kotlin/io/prometheus/proxy/ProxyServerTransportFilter.kt`,
  `src/main/kotlin/io/prometheus/proxy/AgentConnection.kt`, `src/main/kotlin/io/prometheus/proxy/ConnectionHold.kt`
- Path management and displacement: `src/main/kotlin/io/prometheus/proxy/ProxyPathManager.kt`
- Interceptor and reflection registration: `src/main/kotlin/io/prometheus/proxy/ProxyGrpcService.kt`
- TLS configuration: `config/config.conf` (`tls { … }` blocks), `common/BaseOptions.kt`
- Documentation site: `website/prometheus-proxy/docs/security/index.md`, `website/prometheus-proxy/docs/security/tls.md`
- Tests: `harness/AgentTokenAuthTest.kt`, `harness/AgentPathAuthTest.kt`, `harness/TlsWithMutualAuthTest.kt`,
  `harness/TlsMutualAuthRejectionTest.kt`, `containers/ContainersAgentTokenAuthTest.kt`, the binding tests in
  `proxy/ProxyServiceImplTest.kt`, and the reflection tests in `proxy/ProxyGrpcServiceTest.kt`

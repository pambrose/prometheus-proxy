---
icon: lucide/shield
---

# Security

The proxy accepts connections from agents and scrapes from Prometheus, and out of the box it authenticates neither.
This page covers what to decide before a proxy is reachable from more than one machine: who may connect as an agent,
which paths each agent may register, who can reach the scrape port and the dashboard, and how credentials in target
URLs and scrape headers are protected. Read it before you put a proxy into production, and before a second team shares
one.

## Security Model

The firewall stays closed: the agent opens its gRPC connection *outward* to the proxy, so no inbound port has to be
opened to reach the agents' networks. From there:

- An agent can be made to authenticate with a [pre-shared token](#agent-authentication-pre-shared-token), with
  [per-agent identities](#per-agent-identities-and-path-authorization) that also limit which paths it may register, with
  [mutual TLS](tls.md), or with a token and mutual TLS together.
- The proxy evicts an agent whose connection has gone quiet, so a dead connection doesn't hold its paths.
- The proxy's scrape port, which Prometheus scrapes, has no authentication, so keep it where only Prometheus can reach
  it (see [Scrape Port Access](#scrape-port-access)).
- The admin and metrics ports, when they're on, have no authentication either, and the admin port's `/threaddump`
  shows every thread's stack. They listen on every interface unless `admin.host` and `metrics.host` name another
  address, such as `127.0.0.1` where only the host's own health checks and scrapes read them; each logs a WARN at
  startup while it listens on every interface.
- The agent limits each header line of a target's response to 8 KiB, but not how many lines there are, so a target
  that sends headers without end can exhaust the agent's memory. Scrape only targets you trust.
- The proxy's scrape port and the dashboards limit a request's headers the same way, and read them before any login, so
  a client can exhaust the memory of the proxy, or of an agent with a dashboard. That
  [ends the process](../troubleshooting.md#out-of-memory) where its JVM runs with `-XX:+ExitOnOutOfMemoryError`, as in
  the Docker images; without the flag, it can go on running without serving anything. Keep those ports where only
  clients you trust reach them, or put a reverse proxy that limits a request's headers in front of them, as nginx does
  by default.

!!! warning "The agent gRPC port is unauthenticated by default"

    With neither a pre-shared agent token nor mutual TLS configured, any process that can reach the
    agent port (default `50051`) can register as an agent. Set a token (below), require mutual TLS,
    restrict the port to trusted networks, or do more than one of these. The proxy logs a startup warning
    when the agent port is left unauthenticated.

## TLS Encryption

Agents connect to the proxy using [gRPC](https://grpc.io), which supports TLS with or without
mutual authentication.

| Mode                  | Proxy Needs                 | Agent Needs                 |
|:----------------------|:----------------------------|:----------------------------|
| **No TLS**            | Nothing                     | Nothing                     |
| **TLS (server only)** | Server cert + key           | CA cert (trust store)       |
| **Mutual TLS**        | Server cert + key + CA cert | Client cert + key + CA cert |

See [TLS Setup](tls.md) for detailed configuration instructions.

## Agent Authentication (Pre-Shared Token)

By default the proxy accepts agent gRPC connections with **no application-level authentication**. Set
a shared **pre-shared token** so the proxy rejects agents that do not present it:

| Side  | CLI             | Env Var       | Config             |
|:------|:----------------|:--------------|:-------------------|
| Proxy | `--agent_token` | `AGENT_TOKEN` | `proxy.agentToken` |
| Agent | `--agent_token` | `AGENT_TOKEN` | `agent.agentToken` |

Both sides must use the **same** value. When set, the agent attaches the token as a gRPC metadata header on every call
and the proxy rejects any call with a missing or mismatched token (`UNAUTHENTICATED`). When the token is empty (the
default) and no [per-agent identities](#per-agent-identities-and-path-authorization) are configured, the port stays
open, and the proxy logs a startup warning unless mutual TLS is configured, which already authenticates agents. The
proxy's and the agent's own log lines never show the token, but gRPC's do at DEBUG
([Logging](../production.md#logging)). If a token or per-agent identities are configured without TLS, the proxy and the
agent each log a startup warning that tokens are sent in cleartext.

```bash
# Proxy requiring a token
java -jar prometheus-proxy.jar --agent_token "$AGENT_TOKEN"

# Agent presenting the token
java -jar prometheus-agent.jar --config myconfig.conf --agent_token "$AGENT_TOKEN"
```

!!! note "Token vs. mutual TLS"

    A pre-shared token is a lightweight, app-level control that authenticates *that* a peer may
    connect. [Mutual TLS](tls.md) also encrypts the channel and verifies a certificate's identity. The
    two can be combined. For production, prefer mutual TLS, restrict the agent port to trusted
    networks, or do both.

### What a Token Can Hold

A token goes in a gRPC header, so it can hold printable ASCII: the letters a to z, digits, punctuation, and spaces. The
proxy and the agent refuse to start with a token that has any other character, such as a tab or an accented letter, and
name the setting, not the token. They drop a line break at its end, as a token read from a file, or made with `echo`,
has. Nothing is left of a token of line breaks alone: the proxy refuses to start with one, rather than ask agents for no
token, and an agent sends none.

Through 4.11.0, only an embedded agent's `fromEnvironment()` drops the line break, and an agent doesn't connect when
either side's token still has it. Upgrade both, or take it out of the token. If a JVM agent has run with such a token,
make a new one. The [Go](../go-agent.md) and [Rust](../rust-agent.md) agents drop it from `PROMETHEUS_AGENT_TOKEN`, and
refuse a token set in code that has it.

## Per-Agent Identities and Path Authorization

A single shared `agentToken` authenticates agents but cannot tell them apart: any agent holding the
token can register **any** path, including one already served by another agent, and so silently take over
its metrics. Nothing fails and nothing alerts: the dashboard keeps drawing a line, but from another
agent's numbers. The shared secret also makes revocation all-or-nothing, since rotating it means
reconfiguring every agent at once, and leaves the proxy unable to say *who* registered a path.

Define named identities under `proxy.auth`, each with a token and a list of allowed path glob
patterns, to scope what each agent may register. This closes the takeover hole and makes a shared
proxy safe for **multiple teams**, none of which can step on another's paths:

```hocon
proxy {
  auth = [
    { name = team-a, token = ${TEAM_A_TOKEN}, paths = ["team_a_*"] }
    { name = team-b, token = ${TEAM_B_TOKEN}, paths = ["team_b_*"] }
    { name = infra,  token = ${INFRA_TOKEN},  paths = [] }  // empty paths = may register any path
  ]
}
```

Each token comes from an environment variable of the proxy's, through HOCON substitution, so no token is written in
the config file; a variable that isn't set stops the proxy at startup.

Each agent presents its identity's token the usual way (`--agent_token`, `AGENT_TOKEN`, or
`agent.agentToken`), so the agent's config needs no other change. The proxy resolves the token to an identity and
enforces, on every path registration, that the requested path matches one of the identity's patterns.

| Condition                | Result                                             |
|:-------------------------|:---------------------------------------------------|
| Unknown token            | Connection rejected with `UNAUTHENTICATED`         |
| Path matches a pattern   | Registration succeeds                              |
| Path matches no pattern  | Registration fails with a "not authorized" reason  |
| Empty `paths` list       | Identity may register **any** path (allow-all)     |

The [Basics Demo](../basics-demo.md#per-team-tokens-restrict-which-paths-an-agent-can-register) shows a contractor's
agent refused a path its identity doesn't allow, with the proxy's reason. In the
[nginx Demo](../nginx-demo.md#two-agents-reach-the-proxy-through-nginx-over-tls) each agent has a separate token, and in
the [Rust Demo](../rust-demo.md#a-stolen-machine) a stolen machine's token can't get another machine's path.

<span id="path-patterns"></span>Patterns are single-segment globs, such as `team_a_*`: `*` matches any run of
characters and `?` matches exactly one. A pattern may start with one `/`, as a path may, and matches the same paths
without it: `/team_a_*` is `team_a_*`. The proxy refuses to start with a pattern that can't match any path it accepts,
naming the identity and the pattern: one with a `/` after that, such as `team_a/*` or `//team_a_*`; a blank one, `""`
or `"/"`, which allows no path (an empty `paths` list is what allows every path); and one with whitespace, a control
character, an invisible formatting character, or `#`, which no path may hold.

A path is checked against the patterns only once its form and size have passed
(`proxy.internal.maxPathLength` and `maxLabelsSizeBytes`; see
[Proxy configuration](../configuration/proxy.md#internal-settings)), so a path that is too long, has more
than one segment, is `.` or `..`, or has whitespace, a control character, an invisible formatting character, `?`, or
`#` in it is refused as invalid, whatever the
patterns. A `*` matches any run of characters, line breaks included, so this check is what keeps an agent from
registering a path that would forge lines in the proxy's log.

However many paths its patterns match, an identity's agents may hold at most `proxy.internal.maxPathsPerIdentity`
(100,000) paths together, and each connection at most `maxPathsPerAgent` (20,000), so an identity can't register
without limit by opening more connections. A path past either limit, or with more than `maxLabelsPerPath` (64)
labels, is refused once the patterns have passed it. Nor can its paths hold more of the proxy's memory, as the proxy
estimates it, than `proxy.internal.maxPathMBytesPerIdentity`, by default half of `maxPathMBytes`, itself half the heap,
when two identities or more can connect, so large labels, or scrapes that leave a path a metric series for every
outcome, can't fill the heap either. The scrapes for its paths may hold only their share of the in-flight slots,
`maxInFlightScrapeRequestsPerIdentity`, and of what the results and their unzipped bodies in flight hold,
`maxInFlightResultMBytesPerIdentity`,
by default half of each with two identities or more, so agents that hold back their answers, or send them slowly,
can't keep the other identities' scrapes from going. With agent auth off, or only the legacy `agentToken`, every agent
shares one identity, and the limits count them all; see [Internal Settings](../configuration/proxy.md#internal-settings).

A path also belongs to the identity whose agent serves it: while a live agent serves a path in
[consolidated mode](../advanced.md#consolidated-mode) (multiple agents serving one path), only an agent of the same
identity may join it, so agents that share a consolidated path must present one identity. Another identity's
registration is refused, and retried, until the path's agents are gone, even when its patterns match.

A non-consolidated path is protected the same way. While a live agent serves it, only an agent of the
same identity may take it over, which keeps redeploys working; an agent of another identity is refused
with a reason, logged at WARN, until the serving agent is gone. With no agent authentication, or only
the legacy shared token, every agent has the same identity, so takeovers behave as they always have. The
legacy token and a `proxy.auth` identity cannot take over each other's live paths.

Both protect a path only while its agent is connected. When that agent restarts, the path is free until it's back, and
any identity whose patterns match may register it. The proxy waits 30 seconds before it tells another identity's
waiting agents that the path is free
([`proxy.internal.freedPathNoticeDelaySecs`](../configuration/proxy.md#internal-settings)), but one that asks by itself
in that time gets it. To keep a path for one identity, let only that identity's patterns match it.

!!! note "Config-file only"

    `proxy.auth` is a list of objects, so it can only be set in a config file: it has no CLI flag or
    environment variable, and the `-D` property override, parsed as Java properties, can't express a
    list. Identity names must be unique, tokens non-empty and distinct, from
    each other and from `proxy.agentToken`, and no identity may be named `legacy-agent-token`, the name the
    proxy gives the legacy shared token in its logs (the dashboard shows it as *shared token*), even when
    `proxy.agentToken` isn't set; the proxy fails fast at startup otherwise.

    A token can still come from the environment, through HOCON substitution, as in the example above. In
    Kubernetes, set the variables from a Secret, or keep the whole config in one (the proxy chart's
    `existingSecret`); a ConfigMap can be read by anyone who can read ConfigMaps in its namespace.

<span id="onboarding-a-team"></span>Adding a team's identity restarts the shared proxy;
[Onboarding a Team](../onboarding.md) walks through it, with a check before the restart and the way back if the proxy
doesn't start.

### Migrating from a Shared Token

Setting `proxy.auth` does **not** disable a legacy `proxy.agentToken`. When both are present, the
shared token is honored as an additional **allow-all** identity (the proxy logs a warning that it is
active), so you can adopt per-agent identities incrementally:

1. Add a `proxy.auth` entry per agent while leaving `proxy.agentToken` in place. Existing agents
   keep connecting with the shared token.
2. Move each agent onto a separate identity token, one at a time, stopping the old agent before starting
   its replacement. While the old agent still serves a path, the proxy rejects the new identity's
   registration of it. The proxy tells the new agent once the old one is gone, and it then
   [registers the path](../architecture.md#connection-lifecycle).
3. Once every agent presents an identity token, remove `proxy.agentToken` to close the shared
   allow-all path.

Step 3 is the one that actually secures anything: until the shared token is removed, anyone holding
it still has allow-all access, since the per-agent entries constrain only the agents that use them.

!!! note "Current limits"

    Identities are read only at startup, so adding or revoking one requires a **proxy restart**, which
    reconnects every agent (see [Onboarding a Team](../onboarding.md)). An identity comes from the token
    an agent presents, not from an mTLS client certificate, and tokens come from the proxy's config,
    written there or substituted from environment variables as described above. Weigh the work of
    managing tokens against [mutual TLS](tls.md)'s when choosing how to authenticate agents; the two can
    be combined.

## Isolation between Agents

Authenticated agents share one proxy, so the proxy keeps each agent to its own traffic: an agent's scrape results,
heartbeats, and calls count only as its own, and behind a reverse proxy, one identity can connect only so many agents.

??? info "How the proxy keeps each agent to its own traffic"

    - **Scrape results come only from the agent the scrape was sent to.** Scrape IDs come from one
      counter shared by every agent, so the proxy checks each result, failure, and chunked-transfer message
      against the agent that owns the scrape. A message for another agent's scrape is dropped and logged
      at WARN, and the rest of the stream is still processed.
    - **Heartbeats are bound to their connection.** A heartbeat naming another agent is refused and does
      not keep that agent from being evicted as stale.
    - **A connection serves one agent.** With the
      [transport filter](../configuration/proxy.md#transport-filter) on, the default, the proxy takes a connection for
      the first agent that registers on it, and refuses any other there until that one has left. Each later call on
      the connection has to present the identity the agent registered with, scrape results included. Behind a reverse
      proxy or service mesh that puts several agents on one connection, disable the filter, so each of them is served.
    - **Behind a reverse proxy, calls are bound to an identity.** With
      [`transportFilterDisabled`](../configuration/proxy.md#transport-filter) there is no connection to tie a
      call to, so the proxy records the auth identity an agent connected with and refuses a call naming that
      agent under a different identity, answering it as it answers a call naming an agent ID no agent holds, so
      an identity can't tell which IDs other identities' agents hold. The stream an agent reads its scrape
      requests from checks, reads, and, when it ends, removes the one agent it found when it opened, so a stream
      that names an agent ID before that agent connects is refused, rather than later reading or removing the
      agent another identity connects with under that ID.
    - **Behind a reverse proxy, each identity's agents are limited.** Every connect adds an agent, so the
      proxy refuses a connect once `proxy.internal.maxAgentsPerIdentity` (10,000) agents are connected with
      the same identity, rather than let one caller add agents without limit. Agents of other identities
      are unaffected, but agents that share an identity share its limit, and with agent auth off that is
      every agent.

!!! warning "Identity binding is only as fine-grained as the identities"

    Calls are bound only when agent authentication is configured (`proxy.auth` or `proxy.agentToken`).
    Agents that share one identity cannot be told apart when the transport filter is disabled, and
    that includes every agent on the legacy `proxy.agentToken`, which is a single allow-all identity.
    Behind a reverse proxy, give each agent its own `proxy.auth` token; the proxy warns at startup when
    the transport filter is disabled with fewer than two. With the transport filter enabled, calls are
    bound by connection too, so this limit applies only to agents that share both an identity and a
    connection.

## The Dashboard on a Shared Proxy

Identities keep each team to its paths, but the proxy's [dashboard](../web-dashboard.md) has one login, which isn't
scoped to a team. Whoever signs in sees every team's agents, with their identities, addresses, and host names; every
path, with its target URL (its credentials masked) and its recent scrapes; what the proxy refused; and the proxy's
settings. With [Scrape now](../web-dashboard.md#scrape-now) on, they can also scrape any path.

With `proxy.dashboard.agentScreens` on (it's off by default), the same login opens each connected agent's
[dashboard](../agent-dashboard.md) on the [screens page](../screens-page.md#agent-screens) as a relayed agent dashboard,
through the agent's connection. It shows what the proxy's dashboard doesn't: every path the agent has, those the proxy
refused included, with their target URLs; its proxy endpoints; its settings (never a token or password); its activity;
and, while both the agent's and the proxy's `scrapeNowEnabled` are on, its Scrape now, which fetches a target from
inside the agent's network whether or not the proxy has its path. A direct agent dashboard's password doesn't guard that
page, and every agent shows there by default, embedded ones included, whether or not its direct dashboard is on.

To keep it to the people who may read every team's agents:

- **Set the dashboard's login**, with `DASHBOARD_PASSWORD` or `proxy.dashboard.password`, before turning
  `agentScreens` on. The proxy logs a warning at startup when it's on without one.
- **Keep the port private.** Bind it to an address only operators reach with `proxy.dashboard.host`, and put TLS in
  front of it ([Exposing the Proxy Dashboard](../dashboard-exposure.md#exposure)).
- **Leave `agentScreens` off** where more people can sign in than may read every agent. The **Settings** view shows
  whether it's on, as Agent screens. `proxy.dashboard.scrapeNowEnabled = false` turns off Scrape now, the proxy's and
  the agents' through it.
- **Keep an agent off the proxy** with `agent.dashboard.showOnProxy = false`, in its config file, or as
  `-Dagent.dashboard.showOnProxy=false` on its command line, since it has no flag or environment variable. An
  embedded agent calls `setting("dashboard.showOnProxy", false)`, or sets the Ktor plugin's or the Spring Boot starter's
  `settings.dashboard.showOnProxy` to `false`. The agent's relayed dashboard is then off every proxy's screens page, and
  its paths and scrapes don't change. The agent's **Settings** view shows the choice as Show on proxy.

## Credentials in URLs

A target URL can carry credentials, such as `http://user:pass@host/metrics?api_key=...`. The agent
redacts the user info and query values everywhere a target URL is sent, logged, or displayed: in its
logs, in what it sends the proxy, and so on the dashboard and `/debug` pages. Its HTTP client gets the
URL without the user info, which the agent sends as Basic Auth, so neither the client's error messages nor
its log lines have a user name and password that are percent-encoded as they should be. The agent redacts
the query values in those messages too, but not in the lines the client logs at `TRACE`. The proxy redacts
the target URLs that agents send it again, in a path, in a scrape's result, and in a relayed dashboard,
since an older agent redacts fewer.

Percent-encode a user name and password in a target URL: a `/` as `%2F`, a `?` as `%3F`, a `#` as `%23`, a `\` as `%5C`,
an `@` as `%40`, a `:` in the user name as `%3A`, and a `%` as `%25`. Left as it is, a `/`, `?`, `#`, or `\` ends the
host early, so the scrape fails, most often with `The target's URL can't be read as it's written`. The URL is then
redacted up to its last `@`, but not where a host, with a port or without, could be what comes before that character:
`http://ops:80/secret@host/metrics` is shown as it is, and `http://ops:p@ss/word@host/metrics` as
`http://***@ss/word@host/metrics`. Upgrade the agents as well as the proxy, which can't find every such login in what an
agent through 4.11.0 sends it. Once you've percent-encoded a password, change it too.

A config URL (`--config https://user:pass@host/agent.conf`) is redacted from the
error the agent or proxy reports when the config fails to load, and when it loads but holds a setting
that is rejected, such as a value of the wrong type or an unresolved `${…}` substitution, whose message
names the URL the value came from. That covers the error log, which is all a standalone agent or proxy
reports before it exits, and the `ConfigLoadException` an embedding application catches, every message
in its cause chain included. The agent or proxy sends a config URL's user info as HTTP Basic auth to the URL's own
host and port alone: a redirect to another gets none. A config read over plain `http://` logs a startup warning,
since anyone on its network path can change any setting, or read its credentials; serve it over `https`. An
`include url("http://…")` inside a config logs none, so include over `https` too.

The JDK's HTTP client, which fetches a config URL, logs each request's headers at its debug level, `FINE`, the
`Authorization` header among them, whose credentials are only base64-encoded. The Logback config in the agent's and
proxy's JARs and images keeps its logger, `sun.net.www.protocol.http.HttpURLConnection`, at `INFO` whatever the root
logger's level. Keep it there in a Logback config of your own. An application that embeds the agent and logs at debug
level should set that logger to `INFO` too: a Spring Boot app with `logging.level.root=debug`, for one, with
`logging.level.sun.net.www.protocol.http.HttpURLConnection=info`.

The agent sends a URL's credentials as HTTP Basic auth with the first request to the target, and follows a
redirect only within the target's origin, so they reach only that host. An `Authorization` header that
Prometheus sends with the scrape takes precedence; the URL's credentials then answer only a 401 challenge.
A user name alone, as in `http://token@host/metrics`, is sent with an empty password, as `curl` sends it.

## Scrape Port Access

!!! warning "The scrape port is unauthenticated"

    The proxy's HTTP port (default `8080`) answers any client, with no authentication, and it listens on
    every interface by default (`proxy.http.host = "0.0.0.0"`). Anyone who can reach it can do what
    Prometheus does, and what Prometheus does reaches inside the agents' networks.

A client of the scrape port can:

- **Have the agents scrape their targets.** A `GET` of a registered path sends a scrape to the agent
  serving it, or to every agent serving it in [consolidated mode](../advanced.md#consolidated-mode). The
  agent fetches the path's `url` from inside its network and the proxy returns what the target
  answered.
- **Choose the query string.** The request's query parameters are appended to the path's `url`, after any
  it already has. One that changes the target's format or metric names can get around a metric filter, unless
  [the filter names the parameters a scrape may send](../configuration/agent.md#filter-query-params).
- **Choose the `Authorization` header.** The proxy forwards it to the agent, which sends it to the target
  ahead of any credentials in the path's `url` (see [Credentials in URLs](#credentials-in-urls)).
- **List the paths.** With [service discovery](../service-discovery.md) enabled, its endpoint on this port
  lists every registered path, with the names and host names of the agents serving it.

For most exporters that is a read of metrics Prometheus already collects. An exporter that takes its target
as a query parameter is different: blackbox_exporter's and snmp_exporter's `/probe?target=…`, for example,
turn the query string into a choice of host, so a client of the scrape port can have the exporter probe any
address it can reach, from inside the agent's network, and read the result. The `target` in the path's `url`
doesn't prevent that by itself: the client's `target` is sent too, and which of the two an exporter uses is up to
the exporter. An empty [`allowedQueryParams`](../configuration/agent.md#filter-query-params) for the path does, as no
parameter of the client's is sent.

To keep the port to Prometheus:

- **Bind it to a private address** with `proxy.http.host`, one Prometheus can reach and the wider network
  can't (`-Dproxy.http.host=10.0.0.5` sets it from the command line). In a container, which listens on all
  of its interfaces, publish the port on a private address instead (`-p 10.0.0.5:8080:8080`). The proxy's
  Helm chart makes its Service a `ClusterIP`, and its `agentService` exposes only the gRPC port, so in
  Kubernetes the scrape port stays inside the cluster unless you expose it; its `networkPolicy` value adds a
  `NetworkPolicy` that admits it only from Prometheus, not the cluster's other pods.
- **Firewall it** so that only Prometheus can connect.
- **Take care with exporters that take a target parameter.** Give each target a path of its own, with the
  `target` in its `url` and an empty [`allowedQueryParams`](../configuration/agent.md#filter-query-params). Where
  Prometheus has to choose the target, serve them only through a proxy whose scrape port nothing but Prometheus can
  reach, and limit what the exporter can reach, with its settings or the network around it, to the hosts it should
  probe.

## Scrape Port Responses

A compromised target can't serve a page that runs as script on the proxy's origin in an operator's browser, and a
compromised agent can't send Prometheus a status line or a `Content-Type` header it would refuse.

??? info "What the scrape port passes through, and what it refuses"

    The proxy passes a target's `Content-Type` through only for the Prometheus exposition formats
    (`text/plain`, `application/openmetrics-text`, and the protobuf format), with only those formats'
    parameters (`version`, `charset`, `escaping`, `proto`, and `encoding`), each with a short value;
    anything else is served as `text/plain`. A `charset` is always served as `utf-8`, which the formats
    require and Prometheus reads. Every scrape-port response also carries
    `X-Content-Type-Options: nosniff` and `Content-Security-Policy: sandbox`.

    A status the proxy can't serve, one outside 200–599, or a 204, 205, or 304, which can't carry a
    body, fails the scrape with a 502 (`invalid_response`).

## Auth Header Forwarding

When Prometheus scrape configurations include `basic_auth` or `bearer_token`, the proxy forwards
the `Authorization` header to the agent over the gRPC channel. The agent then includes this
header when fetching metrics from the target endpoint.

```yaml
--8<-- "PrometheusConfigs.txt:auth-scrape-config"
```

Of a job's login and its `http_headers`, only `Authorization` reaches the target. Any other header, such as
`X-Scope-OrgID`, is left out, and nothing logs it. For a target that needs one, put a reverse proxy beside it that adds
the header, and point the path's `url` at that. The job's `tls_config` is for Prometheus's connection to the proxy, so
[a target never sees the client certificate it names](#targets-that-ask-for-a-client-certificate).

!!! danger "Credentials transmitted in plaintext without TLS"

    Without TLS, the `Authorization` header is transmitted in plaintext between the proxy
    and agent. The proxy logs a warning on the first request that includes an
    `Authorization` header when TLS is not enabled.

    **Always enable TLS when forwarding authentication headers.**

```text
--8<-- "TlsExamples.txt:auth-header-tls"
```

## Redirects from Scrape Targets

The agent follows a redirect only to the target's origin: the same scheme, host, and port.
A redirect to any other origin is not followed: the scrape reports the 3xx status and the agent logs
a warning. This keeps a target, or an open redirect reached through forwarded query parameters, from
sending the agent to another host that would receive the target's basic-auth credentials, or to an
internal address whose response would come back through the proxy. Point the path's `url` at the
final location if a target redirects elsewhere.

## Scraping HTTPS Endpoints

For HTTPS scrape targets signed by a custom or private CA, such as an internal corporate CA,
point the agent at a trust store containing that CA so certificates are **still validated**:

```text
--8<-- "TlsExamples.txt:https-truststore"
```

An empty path uses the JDK default trust store. The trust store is process-wide: it applies
to every HTTPS target the agent scrapes, and it is ignored when `trust_all_x509` is enabled.

### What a Target's Certificate Must Name

A target's certificate must name the host in the target's URL in its `subjectAltName`, as Prometheus requires of a
target it scrapes itself: a host name as `DNS:app.internal`, and an IP address as `IP:10.0.0.5`. A host name there
doesn't stand for an address in the URL, nor an address for a host name, and a common name (`CN`) doesn't count. When
the certificate doesn't name it, the scrape answers 503, and the agent's log says what the URL needs and what the
certificate names. To see what a target's names:

```shell
--8<-- "TlsExamples.txt:target-certificate-names"
```

If that prints nothing, and the target is up, its certificate names nothing that counts. If one of the names is the
target's, put it in the path's `url`. If not, give the target a certificate that has the name. `openssl req -x509` and
`keytool` write only a common name unless you ask for more, so for a self-signed certificate, ask for the host name, the
IP address, or both, as the URLs of the target use them:

=== "openssl"

    ```shell
    --8<-- "TlsExamples.txt:target-certificate-openssl"
    ```

=== "keytool"

    ```shell
    --8<-- "TlsExamples.txt:target-certificate-keytool"
    ```

The agent trusts a self-signed certificate once it's in its trust store, which it reads as it starts. So import the new
one, and restart the agent, before the target changes to it. Each certificate has an alias of its own, and `keytool`
refuses one the store already has, so the old certificate can stay until the target has changed:

```shell
--8<-- "TlsExamples.txt:target-certificate-trust"
```

If a CA of yours signs the certificate, put the names in the request, with the same `-addext` or `-ext`, and check that
the certificate has them: `openssl x509 -req` leaves them out unless it's given `-copy_extensions copy`.

Give a target at an IPv6 address a host name, and use that in its URL. At an IPv6 address itself, as in
`https://[2001:db8::7]/metrics`, the agent also looks up the address's name in reverse DNS, and refuses a certificate
that names hosts but not that one.

### Targets That Ask for a Client Certificate

The agent has no client certificate to show a target, and the one in a Prometheus job's `tls_config` goes no farther
than the proxy, so a target that requires one, such as a node_exporter whose `client_auth_type` is
`RequireAndVerifyClientCert`, refuses the agent's connection, and the scrape answers 503. Give the target a listener for
its metrics that asks for no client certificate and that only the agent's host can reach, or put a reverse proxy beside
it that shows the certificate, and point the path's `url` at that.

### Trusting Any Certificate

As a last resort, you can trust any certificate chain:

```text
--8<-- "TlsExamples.txt:trust-all-x509"
```

The agent then also takes a certificate with only a common name. At a host name or an IPv4 address, it takes one with no
name of the URL's kind, but still refuses one whose names of that kind are all other hosts'. At an IPv6 address, it
still refuses one that names hosts, but not the one reverse DNS gives for the address.

!!! warning "Development only"

    Only use `trust_all_x509` in development or testing environments: it turns off certificate
    chain validation for **every** HTTPS target and takes precedence over the trust store. In
    production, configure a trust store, or give your metrics endpoints certificates the JDK
    already trusts, instead.

## Verifying a Release

Every release is signed with the release key, whose fingerprint is `D2785BD75B11AC5F2C3CE3A4B91796202183BA57`:

- Its artifacts on Maven Central each have their signature, the `.asc` file beside them.
- Its GitHub release has `IMAGE_DIGESTS`, which names each of its Docker images by its digest, `SHA256SUMS`, the
  SHA-256 of each of its JARs and of `IMAGE_DIGESTS`, and `SHA256SUMS.asc`, the release key's signature of it.

To check what you downloaded from a release, download `SHA256SUMS` and `SHA256SUMS.asc` from the same release into the
same directory, then check the signature, and then the files. `BASE` is the release's download URL, as in the
[Quick Start](../getting-started.md#installation):

```bash
curl -fLO "$BASE/SHA256SUMS"
curl -fLO "$BASE/SHA256SUMS.asc"
gpg --keyserver keyserver.ubuntu.com --recv-keys D2785BD75B11AC5F2C3CE3A4B91796202183BA57
gpg --verify SHA256SUMS.asc SHA256SUMS
sha256sum --ignore-missing --check SHA256SUMS
```

`gpg --verify` must report a good signature by the key with that fingerprint. It also warns that the key isn't
certified, which only you can do, so compare the fingerprint it prints instead. The last command, `shasum -a 256
--ignore-missing --check SHA256SUMS` on macOS, must print `OK` for each file you downloaded; it skips the ones you
didn't.

For a Docker image, download `IMAGE_DIGESTS` with the other two, so the last command checks it too. Its line for the
image names it by the digest the release published, which you can pull or run as it's written:

```bash
docker pull "$(grep 'prometheus-proxy:' IMAGE_DIGESTS)"
```

Each image has an SBOM of what it holds and the provenance of its build, which
`docker buildx imagetools inspect pambrose/prometheus-proxy@sha256:<digest> --format '{{json .SBOM}}'` prints (or
`'{{json .Provenance}}'`). The digest covers both, so once it matches the signed one, they're the release's too.

## Reporting a Vulnerability

Report a security problem privately, not in a public issue, pull request, or discussion: use GitHub's
[private vulnerability reporting](https://github.com/pambrose/prometheus-proxy/security/advisories/new). The report
stays visible only to you and the maintainer until an advisory is published with the fix. Security fixes go into
the latest release only, so upgrade to receive them.

[`SECURITY.md`](https://github.com/pambrose/prometheus-proxy/blob/master/SECURITY.md) lists what a useful report
includes, and which documented behavior is by design rather than a vulnerability: the agent port accepting any
agent without a token, identities, or mutual TLS; the scrape port having no authentication, so that whoever can
reach it can trigger scrapes with any query string and `Authorization` header; the admin and metrics ports
having no authentication; and the dashboard having no TLS, and no authentication until its password is set.

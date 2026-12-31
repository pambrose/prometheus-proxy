---
icon: lucide/book-a
---

# Glossary

The terms the documentation, the logs, and the dashboards use, grouped by topic.

## The Proxy and the Agent

### Agent

The component that runs **inside** the firewall, next to the services it monitors. It opens an outbound gRPC
connection to the proxy, receives scrape requests over it, fetches each path's [target URL](#target-url), and streams
the responses back. See [Agent Configuration](configuration/agent.md).

### Embedded Agent

An agent run inside another JVM application rather than as a standalone process, started with `embeddedAgent { }` or
`startAsyncAgent()`, or by the [Spring Boot Starter](spring-boot-starter.md) or the [Ktor Plugin](ktor-plugin.md). It
can serve the app's metrics registry in-process, with no URL to scrape. See [Embedded Agent](embedded-agent.md). A Go or
Rust program can run a smaller one: see [Go Agent](go-agent.md) and [Rust Agent](rust-agent.md).

### `launch_id`

An identifier each agent instance gets when it starts, attached as a label to agent metrics, so a Prometheus target can
tell an agent's series from those of its previous run, and from those of other agents embedded in the same JVM. See
[Monitoring](monitoring.md#agent-metrics).

### Proxy

The component that runs **outside** the firewall, alongside Prometheus. It accepts agent connections on its gRPC port
(`50051`) and serves the agents' paths to Prometheus on its HTTP port (`8080`). See [Architecture](architecture.md).

## Paths and Scrapes

### Chunking

Splitting a large scrape response into several `ChunkedScrapeResponse` messages to stay within gRPC message limits,
once its gzipped size reaches `agent.chunkContentSizeKbs` (default 32 KB). See [Architecture](architecture.md#chunking).

### Consolidated Mode

A mode (`agent.consolidated = true`) in which several agents serve the **same** path, and the proxy merges their
answers to each scrape, instead of the later registration [taking the path over](#takeover). See
[Consolidated Mode](advanced.md#consolidated-mode).

### Metric Filter

An optional per-path set of allow and deny rules (`agent.filters`) applied at the agent, which drops whole metric
families before a payload is compressed and sent to the proxy. Its regexes are fully anchored, and a family's
`_bucket`, `_sum`, and `_count` series are kept or dropped together. See
[Metric Filtering](configuration/agent.md#metric-filtering).

### Path

A single URL path segment an agent registers with the proxy, such as `app1_metrics`. Prometheus scrapes
`http://proxy-host:8080/<path>`, the path being its `metrics_path`, and the proxy routes the request to the agent that
registered the path. A path must be a **single segment**: one with an embedded `/` or `\`, such as `app/metrics`,
is refused at registration, as is `.` or `..`, or one with whitespace, a control character, an invisible formatting
character, `?`, or `#`. See
[Path Rules](configuration/agent.md#path-rules).

### pathConfig

An entry in the agent's `pathConfigs` list that maps a proxy `path` to the `url` the agent fetches, its
[target URL](#target-url), with a `name`, and optionally `labels`. See [Example Configs](examples.md).

### Scrape Request / Response

The gRPC messages exchanged over the agent's streams: the proxy sends a **ScrapeRequest** for a path, and the agent
returns a **ScrapeResponse** with the fetched body, status code, and content type.

### Takeover

What happens when an agent registers a path another agent already serves, without
[consolidated mode](#consolidated-mode): the later registration takes the path, provided both agents present the same
[identity](#agent-identity); another identity's registration is refused while the first agent is connected. The
displaced agent stays connected without the path. The proxy tells it so, it logs a warning naming the agent that took
the path, and its [dashboard](agent-dashboard.md) shows the path `retrying`, taken over by that agent. It takes the path
back once no agent serves it, as when a rolling deploy's new version stops, which is why an app's metrics need
[a label for each instance](cloud-platforms.md#a-label-for-each-instance). See
[An Agent Is Connected but Serves No Paths](troubleshooting.md#an-agent-is-connected-but-serves-no-paths).

### Target URL

The URL an agent scrapes for a [path](#path): its [pathConfig](#pathconfig)'s `url`, or a discovered target's. A path
an [embedded agent](#embedded-agent) serves from its app's registry has none, and the dashboards show its target as
`in-process`. The agent reports the target URL as it registers the path, with its query's values redacted, and the
proxy's dashboard shows it with any credentials redacted too. Prometheus never sees it: it scrapes the path on the
proxy.

## Discovery

### Dynamic Target Discovery

The agent's reconcile loop (`agent.discovery`) that keeps its registered paths in step with a watched
[HOCON](#hocon) or JSON file at runtime, so targets can be added and removed without restarting the agent. It never
touches the agent's [static paths](#static-and-discovered-paths). See
[Dynamic Target Discovery](configuration/agent.md#dynamic-target-discovery).

### Prometheus Service Discovery { #service-discovery }

The proxy's HTTP endpoint that lists the registered paths as targets in Prometheus's `http_sd_config` format, so
Prometheus finds them with no target in its config. It's distinct from [dynamic target
discovery](#dynamic-target-discovery), the agent's side. See [Prometheus Service Discovery](service-discovery.md).

### `STATIC` and `DISCOVERED` Paths

A path's source, how its agent came to serve it. A `STATIC` path comes from the agent's `pathConfigs` or its code, and
discovery never touches it; a `DISCOVERED` path comes from the agent's discovery file, and discovery adds, changes, and
removes it. When both name the same path, the static one wins. The proxy's dashboard tags the two `cfg` and `disc`, and
the agent's dashboard, its log, and its `agent_paths` metric call them `static` and `discovered`. See
[Dynamic Target Discovery](configuration/agent.md#dynamic-target-discovery).

## Connections

### Departed

An agent that has left the proxy, by disconnecting or being [evicted](#stale-agent-cleanup), and a path no agent serves
any more, since its last agent left or unregistered it. The proxy stops routing a departed path at once, so a scrape of
it gets a 404, but its dashboard's Paths view keeps the path, its agent tagged [`gone`](#gone), for
`proxy.dashboard.departedPathRetentionSecs` (an hour by default) or until an agent registers it again, and the status
bar counts it among the departed. A path another agent still serves, as in [consolidated mode](#consolidated-mode),
hasn't departed. See [Paths Whose Agent Has Gone](web-dashboard.md#paths-whose-agent-has-gone).

### Heartbeat

A keepalive message the agent sends after a few seconds without other traffic (5 by default), so the proxy knows the
connection is still alive. See [Architecture](architecture.md#heartbeat).

### Proxy Failover

The agent's high-availability mechanism: an ordered `agent.proxy.endpoints` list. A failed connect, or a proxy that
rejects the agent's registration, moves the agent to the next endpoint. When a connection that registered drops, the
agent starts again from the head of the list, so it returns to a recovered primary at its next reconnect. One
connection is active at a time. See [High Availability](production.md#high-availability).

### Stale Agent Cleanup

The proxy's periodic eviction of agents that have been inactive longer than
[`proxy.internal.maxAgentInactivitySecs`](configuration/proxy.md#internal-settings) (default 60s). An evicted agent has
[departed](#departed). See [Architecture](architecture.md#stale-agent-cleanup).

### Transport Filter

A gRPC server filter with which the proxy serves one agent on each connection, and detects agent disconnects promptly.
Disabling it (`transportFilterDisabled`) is required when fronting the gRPC port with an L7 proxy such as nginx or
Envoy, or a service mesh. Without it, an agent is removed when its request stream ends, and the inactivity timeout
covers only an agent that dies before opening its stream, or whose connection stays half-open. See
[Transport Filter](configuration/proxy.md#transport-filter).

## Configuration and Security

### Agent Identity

A named entry in the proxy's `proxy.auth` list: a token, with the path glob patterns its agents may register, which
lets the proxy tell agents apart and refuse a `registerPath` outside the identity's scope. The shared
[agent token](#agent-token) predates identities, and the proxy honors it as an allow-all identity. See
[Per-Agent Identities](security/index.md#per-agent-identities-and-path-authorization).

### Agent Token

An optional pre-shared secret (`--agent_token` / `AGENT_TOKEN`) the agent attaches to every gRPC call so the proxy can
authenticate agents at the application layer. See [Security](security/index.md#agent-authentication-pre-shared-token).

### HOCON

The format of the proxy's and the agent's config files: Human-Optimized Config Object Notation, the superset of JSON
that the [Typesafe Config](https://github.com/lightbend/config) library reads. It allows comments, unquoted keys and
strings, nested keys written with dots, such as `agent.proxy.hostname`, and values from environment variables, such as
`${?AGENT_NAME}`. A JSON or Java properties file works too. See [HOCON Basics](configuration/index.md#hocon-basics).

## Dashboards

### Agent Dashboard

The agent's live-updating web page (`agent.dashboard`, default port `8095`) showing its connection to the proxy,
each proxy endpoint's last connect error, every path with the proxy's reason for refusing one and its recent scrapes as
the agent saw them, its filters, discovery, and settings, and an activity feed of what happened to them: what the
proxy's dashboard can't see. A Scrape now button fetches a path's target from the agent. It's reached two ways: as a
[direct agent dashboard](#direct-agent-dashboard), off by default and unauthenticated until a password is set, or as a
[relayed agent dashboard](#relayed-agent-dashboard) on a proxy's [screens page](#screens-page). See
[Agent Dashboard](agent-dashboard.md).

### Dashboard

The proxy's live-updating web page (`proxy.dashboard`, default port `8094`) showing connected agents, registered
paths, [departed](#departed) ones included, and recent scrape results. Off by default, and unauthenticated until a
password is set. See [Proxy Dashboard](web-dashboard.md).

### Direct Agent Dashboard

The [agent dashboard](#agent-dashboard) as the agent serves it, on a separate port (`agent.dashboard.enabled`), which a
browser reaches directly, through `kubectl port-forward`, or as a screen the [screens page](#screens-page) lists by its
URL. It answers whether or not the agent is connected, so it shows why an agent can't reach its proxy. See
[Direct and Relayed Agent Dashboards](agent-dashboard.md#direct-and-relayed-agent-dashboards).

### `gone`

The tag the proxy dashboard's Paths view puts beside the agent of a [departed](#departed) path: the last agent that
served it, which has left. The status bar counts such paths as `departed`.

### Relayed Agent Dashboard

The [agent dashboard](#agent-dashboard) as a proxy shows it on its [screens page](#screens-page), through the agent's
gRPC connection (`proxy.dashboard.agentScreens`, and the agent's `agent.dashboard.showOnProxy`), so the agent opens no
port. Its tab is marked with a signal, and it's there only while the agent is connected to that proxy. See
[Direct and Relayed Agent Dashboards](agent-dashboard.md#direct-and-relayed-agent-dashboards).

### Screens Page

A page the proxy serves at `/screens` on its dashboard's port while `proxy.dashboard.screens` lists any screens or
`proxy.dashboard.agentScreens` is on. It shows the proxy's dashboard and each other screen, such as a
[direct agent dashboard](#direct-agent-dashboard), Grafana, or Prometheus, in a separate tab, in one of three
layouts: one at a time (One), two side by side (Split), or all in a grid (All). With `agentScreens` on, each connected
agent that allows it gets a tab of its [relayed agent dashboard](#relayed-agent-dashboard), so the agent opens no port.
See [Screens Page](screens-page.md).

### View

One of a dashboard's tabs, each at a separate address: the proxy dashboard's Agents, Paths, Activity, and Settings,
and the agent dashboard's Paths, Connection, Activity, and Settings. The [screens page](#screens-page)'s One, Split,
and All aren't views but layouts, which arrange screens. See [Proxy Dashboard](web-dashboard.md#four-layouts) and
[Agent Dashboard](agent-dashboard.md).

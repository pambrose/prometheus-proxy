---
icon: lucide/server
---

# Proxy Configuration

The proxy runs outside the firewall alongside Prometheus. It accepts scrape requests from
Prometheus on HTTP and communicates with agents via gRPC.

The settings below are keys in the proxy's config file. Each section's table gives a key over its command-line option
and environment variable, where it has them, and links the key to its row in the
[CLI Reference](../cli-reference.md#proxy-options). A key with neither is set in the config file, or with `-D`.

| Section                                            | Covers                                                                                               |
|:---------------------------------------------------|:-----------------------------------------------------------------------------------------------------|
| [HTTP Service](#http-service)                      | `proxy.http`: the port Prometheus scrapes                                                            |
| [gRPC Service](#grpc-service)                      | `proxy.agent.port` and `proxy.grpc`: the port agents connect to, its keepalives, and its time limits |
| [Agent Authentication](#agent-authentication)      | `proxy.agentToken`: one token every agent presents                                                   |
| [Per-Agent Identities](#per-agent-identities)      | `proxy.auth`: each identity's token, and the paths it may register                                   |
| [Prometheus Service Discovery](#service-discovery) | `proxy.service.discovery`: where Prometheus finds the paths                                          |
| [Admin Endpoints](#admin-endpoints)                | `proxy.admin`: ping, health check, and debug endpoints                                               |
| [Dashboard](#dashboard)                            | `proxy.dashboard`: the dashboard, its login, and the screens page                                    |
| [Metrics](#metrics)                                | `proxy.metrics`: the proxy's own metrics                                                             |
| [Internal Settings](#internal-settings)            | `proxy.internal`: agent eviction, scrape limits, and what agents may register                        |
| [Content Size Limits](#content-size-limits)        | The largest result the proxy takes, zipped and unzipped                                              |
| [Transport Filter](#transport-filter)              | `proxy.transportFilterDisabled`, behind a reverse proxy                                              |
| [gRPC Reflection](#grpc-reflection)                | `proxy.reflectionDisabled`                                                                           |
| [Log Level](#log-level)                            | `proxy.logLevel`                                                                                     |
| [Full Example](#full-example)                      | A starting point for a proxy's config file                                                           |
| [Full Reference](#full-reference)                  | Every setting with its default                                                                       |

## HTTP Service

Configure the HTTP service that Prometheus scrapes:

```hocon
--8<-- "ConfigExamples.txt:proxy-http-config"
```

| Setting / CLI Option / Env Var                                                           | Default   | Description                                           |
|:-----------------------------------------------------------------------------------------|:----------|:------------------------------------------------------|
| [`proxy.http.port`](../cli-reference.md#proxy.http.port)<br>`--port, -p`<br>`PROXY_PORT` | 8080      | The port Prometheus scrapes                           |
| `proxy.http.host`                                                                        | "0.0.0.0" | The address the scrape port listens on                |
| `proxy.http.idleTimeoutSecs`                                                             | 45        | Seconds an idle connection from Prometheus stays open |
| `proxy.http.requestLoggingEnabled`                                                       | true      | Log each request the scrape port answers              |

`proxy.http.idleTimeoutSecs` is how long the proxy keeps an idle connection from Prometheus open. `-1` gives the
default, 45 seconds. `0` doesn't turn the timeout off: it, and any other negative value, fails the proxy's startup,
since the scrape port would close every connection before answering it.

## gRPC Service

Configure the gRPC service that agents connect to:

```hocon
--8<-- "ConfigExamples.txt:proxy-grpc-config"
```

| Setting / CLI Option / Env Var                                                                                                                                                   | Default | Description                                                                                         |
|:---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|:--------|:----------------------------------------------------------------------------------------------------|
| [`proxy.agent.port`](../cli-reference.md#proxy.agent.port)<br>`--agent_port, -a`<br>`AGENT_PORT`                                                                                 | 50051   | The port agents connect to                                                                          |
| [`proxy.grpc.handshakeTimeoutSecs`](../cli-reference.md#proxy.grpc.handshakeTimeoutSecs)<br>`--handshake_timeout_secs`<br>`HANDSHAKE_TIMEOUT_SECS`                               | 120     | Seconds a new connection has to finish its handshake                                                |
| [`proxy.grpc.keepAliveTimeSecs`](../cli-reference.md#proxy.grpc.keepAliveTimeSecs)<br>`--keepalive_time_secs`<br>`KEEPALIVE_TIME_SECS`                                           | 7200    | Seconds a connection goes quiet before the proxy sends a PING                                       |
| [`proxy.grpc.keepAliveTimeoutSecs`](../cli-reference.md#proxy.grpc.keepAliveTimeoutSecs)<br>`--keepalive_timeout_secs`<br>`KEEPALIVE_TIMEOUT_SECS`                               | 20      | Seconds the proxy waits for a PING's acknowledgment before closing the connection                   |
| [`proxy.grpc.permitKeepAliveWithoutCalls`](../cli-reference.md#proxy.grpc.permitKeepAliveWithoutCalls)<br>`--permit_keepalive_without_calls`<br>`PERMIT_KEEPALIVE_WITHOUT_CALLS` | false   | Accept an agent's PINGs while it has no call open                                                   |
| [`proxy.grpc.permitKeepAliveTimeSecs`](../cli-reference.md#proxy.grpc.permitKeepAliveTimeSecs)<br>`--permit_keepalive_time_secs`<br>`PERMIT_KEEPALIVE_TIME_SECS`                 | 300     | Shortest interval between an agent's PINGs the proxy accepts; PINGs more often close the connection |
| [`proxy.grpc.maxConnectionIdleSecs`](../cli-reference.md#proxy.grpc.maxConnectionIdleSecs)<br>`--max_connection_idle_secs`<br>`MAX_CONNECTION_IDLE_SECS`                         | INT_MAX | Seconds a connection with no call open stays before the proxy closes it                             |
| [`proxy.grpc.maxConnectionAgeSecs`](../cli-reference.md#proxy.grpc.maxConnectionAgeSecs)<br>`--max_connection_age_secs`<br>`MAX_CONNECTION_AGE_SECS`                             | INT_MAX | Seconds a connection lasts before the proxy closes it gracefully                                    |
| [`proxy.grpc.maxConnectionAgeGraceSecs`](../cli-reference.md#proxy.grpc.maxConnectionAgeGraceSecs)<br>`--max_connection_age_grace_secs`<br>`MAX_CONNECTION_AGE_GRACE_SECS`       | INT_MAX | Seconds a connection past its age has to finish its calls                                           |

A gRPC setting of `-1`, which the config file has unless you set it, leaves gRPC's default, the one the table
gives. `INT_MAX` means no limit.

Whatever these settings, the proxy takes a message of at most 4 MiB from an agent, gRPC's default, and a dashboard
relay update of at most 1 MiB, the largest an agent sends. With the [transport filter](#transport-filter) on, where
each connection is one agent, a connection may also have at most 64 calls open at once, and one that resets more than
200 streams in 30 seconds is closed. With the filter off, a reverse proxy may carry many agents' calls on one
connection, so those two are left to gRPC, which doesn't limit them.

## Agent Authentication

The agent gRPC port is unauthenticated by default. Set a
[pre-shared token](../security/index.md#agent-authentication-pre-shared-token) so the proxy rejects
agents that do not present a matching value (`UNAUTHENTICATED`). `--agent_token` overrides `AGENT_TOKEN`, which
overrides `proxy.agentToken`. Empty, the default, turns the check off unless `proxy.auth` (below) is set, and the proxy
then logs a startup warning unless `proxy.auth` or mutual TLS is configured. A line break at its end, as a token read
from a file has, is dropped; a token of nothing else, or with a character a gRPC header can't carry, fails startup
([What a Token Can Hold](../security/index.md#what-a-token-can-hold)). The proxy's own log lines never show the token,
but gRPC's do at DEBUG ([Logging](../production.md#logging)).

```hocon
proxy {
  agentToken = "shared-secret"   // Agents must present the same value
}
```

## Per-Agent Identities

Scope agents to specific paths with `proxy.auth`: a list of named identities, each with a token
and allowed path glob patterns. The proxy resolves an agent's token to an identity and rejects any
`registerPath` for a path that does not match the identity's patterns. An empty `paths` list allows
all paths. A pattern loses one leading `/`, as a path does, and one that can't match a path fails startup: one with a
`/` left after it, a blank one, or one with a character no path may hold, such as a space or `#`. A legacy
`proxy.agentToken` (above) is honored alongside `auth` as an allow-all identity, which eases migration. See
[Per-Agent Identities and Path Authorization](../security/index.md#per-agent-identities-and-path-authorization)
for details and a migration walkthrough.

```hocon
proxy {
  auth = [
    { name = team-a, token = "team-a-token", paths = ["team_a_*"] }
    { name = team-b, token = "team-b-token", paths = ["team_b_*"] }
  ]
}
```

Because `auth` is a list of objects, it can only be set in a config file: it has no command-line option or
environment variable, and the `-D` override can't express a list. Identity names must be unique, and tokens non-empty
and unique, the legacy `proxy.agentToken` included, without the line break at the end of one. The name
`legacy-agent-token` is reserved for the legacy `proxy.agentToken`, which the logs name that way and the dashboard shows
as *shared token*, so the proxy refuses to start with an entry of that name, whether or not `proxy.agentToken` is set.

## Prometheus Service Discovery { #service-discovery }

Enable Prometheus HTTP service discovery:

```hocon
--8<-- "ServiceDiscoveryExamples.txt:sd-enable-config"
```

| Setting / CLI Option / Env Var                                                                                                                   | Default          | Description                                                                                              |
|:-------------------------------------------------------------------------------------------------------------------------------------------------|:-----------------|:---------------------------------------------------------------------------------------------------------|
| [`proxy.service.discovery.enabled`](../cli-reference.md#proxy.service.discovery.enabled)<br>`--sd_enabled`<br>`SD_ENABLED`                       | false            | Serve Prometheus's HTTP service discovery                                                                |
| [`proxy.service.discovery.path`](../cli-reference.md#proxy.service.discovery.path)<br>`--sd_path`<br>`SD_PATH`                                   | "discovery"      | The path it's served at, with at most one leading `/`                                                    |
| [`proxy.service.discovery.targetPrefix`](../cli-reference.md#proxy.service.discovery.targetPrefix)<br>`--sd_target_prefix`<br>`SD_TARGET_PREFIX` | "localhost:8080" | Each target's address: the proxy's `host:port` as Prometheus reaches it, or an `http(s)` URL             |
| `proxy.service.discovery.reserveJobAndInstanceLabels`                                                                                            | false            | Also drop the `job` and `instance` labels an agent gives a path; labels starting `__` are always dropped |

See [Prometheus Service Discovery](../service-discovery.md) for complete details.

## Admin Endpoints

Enable admin endpoints for health checks and debugging:

```hocon
proxy {
  admin {
    enabled = true
    port = 8092
    pingPath = "ping"
    versionPath = "version"
    healthCheckPath = "healthcheck"
    threadDumpPath = "threaddump"
    debugEnabled = false
  }
}
```

| Setting / CLI Option / Env Var                                                                                 | Default       | Description                                                              |
|:---------------------------------------------------------------------------------------------------------------|:--------------|:-------------------------------------------------------------------------|
| [`proxy.admin.enabled`](../cli-reference.md#proxy.admin.enabled)<br>`--admin, -r`<br>`ADMIN_ENABLED`           | false         | Serve the endpoints below                                                |
| [`proxy.admin.port`](../cli-reference.md#proxy.admin.port)<br>`--admin_port, -i`<br>`ADMIN_PORT`               | 8092          | Their port                                                               |
| [`proxy.admin.host`](../cli-reference.md#proxy.admin.host)<br>`--admin_host`<br>`ADMIN_HOST`                   | "0.0.0.0"     | The address they listen on; `"127.0.0.1"` keeps them on the proxy's host |
| `proxy.admin.pingPath`                                                                                         | "ping"        | The ping endpoint's path                                                 |
| `proxy.admin.versionPath`                                                                                      | "version"     | The version endpoint's path                                              |
| `proxy.admin.healthCheckPath`                                                                                  | "healthcheck" | The health check endpoint's path                                         |
| `proxy.admin.threadDumpPath`                                                                                   | "threaddump"  | The thread dump endpoint's path                                          |
| [`proxy.admin.debugEnabled`](../cli-reference.md#proxy.admin.debugEnabled)<br>`--debug, -b`<br>`DEBUG_ENABLED` | false         | Serve `/debug`, the proxy's state as text                                |
| `proxy.admin.recentRequestsQueueSize`                                                                          | 50            | Recent requests `/debug` lists                                           |

When enabled, the following endpoints are available:

| Endpoint           | Description                                       |
|:-------------------|:--------------------------------------------------|
| `GET /ping`        | Returns "pong" (liveness check)                   |
| `GET /healthcheck` | Returns health status JSON                        |
| `GET /version`     | Returns version information                       |
| `GET /threaddump`  | Returns JVM thread dump                           |
| `GET /debug`       | Proxy debug info (requires `debugEnabled = true`) |

## Dashboard

The proxy can serve an operational dashboard on a separate port. It's off by default.

```hocon
proxy {
  dashboard {
    enabled = true
    port = 8094
    host = "127.0.0.1"   // Keeps it on the proxy's host
    password = ""        // Requires a login; better set as DASHBOARD_PASSWORD
  }
}
```

| Setting / CLI Option / Env Var                                                                                   | Default     | Description                                                                                        |
|:-----------------------------------------------------------------------------------------------------------------|:------------|:---------------------------------------------------------------------------------------------------|
| [`proxy.dashboard.enabled`](../cli-reference.md#proxy.dashboard.enabled)<br>`--dashboard`<br>`DASHBOARD_ENABLED` | false       | Serve the dashboard                                                                                |
| [`proxy.dashboard.port`](../cli-reference.md#proxy.dashboard.port)<br>`--dashboard_port`<br>`DASHBOARD_PORT`     | 8094        | Its port, not the admin port                                                                       |
| [`proxy.dashboard.path`](../cli-reference.md#proxy.dashboard.path)<br>`--dashboard_path`<br>`DASHBOARD_PATH`     | "dashboard" | Its base path, as in `http://<proxy>:8094/dashboard`: letters, digits, `-`, `.`, `_`, and `~` between slashes, with no `.` or `..` segment |
| [`proxy.dashboard.host`](../cli-reference.md#proxy.dashboard.host)<br>`--dashboard_host`<br>`DASHBOARD_HOST`     | "0.0.0.0"   | The address it listens on; `"127.0.0.1"` keeps it on the proxy's host                              |
| [`proxy.dashboard.username`](../cli-reference.md#proxy.dashboard.username)<br>`DASHBOARD_USERNAME`               | "admin"     | The login's username, once a password is set                                                       |
| [`proxy.dashboard.password`](../cli-reference.md#proxy.dashboard.password)<br>`DASHBOARD_PASSWORD`               |             | Requires a login, from the login page or as Basic Auth; empty leaves it open                       |
| `proxy.dashboard.refreshIntervalSecs`                                                                            | 2           | Seconds between pushes of values that drift rather than change, such as backlogs                   |
| `proxy.dashboard.pathHistorySize`                                                                                | 20          | Scrapes kept per path, for the History column and each agent's Recent scrapes                      |
| `proxy.dashboard.departedPathRetentionSecs`                                                                      | 3600        | Seconds a path whose agent has gone stays in the path table                                        |
| `proxy.dashboard.activityLogSize`                                                                                | 500         | Lines kept in the Activity view: agents and paths coming, going, and refused                       |
| `proxy.dashboard.scrapeNowEnabled`                                                                               | true        | A Scrape button on each path, which scrapes it at once and shows the result                        |
| `proxy.dashboard.maxSessions`                                                                                    | 50          | Pages open at once; the next is refused until one closes, with a warning in the log                |
| `proxy.dashboard.allowedOrigins`                                                                                 | []          | Browser origins allowed besides the dashboard's host                                               |
| `proxy.dashboard.allowedHosts`                                                                                   | []          | Host names the dashboard answers to; empty, this machine's own without a login, any with one       |
| `proxy.dashboard.trustedProxies`                                                                                 | []          | Reverse proxies, IP addresses or CIDR ranges, whose `X-Forwarded-For` gives the client's address   |
| `proxy.dashboard.framingEnabled`                                                                                 | true        | Lets any web page show the dashboard in a frame; false refuses framing                             |
| `proxy.dashboard.links`                                                                                          | []          | Links from each path into other tools, each `{ name = "...", url = "...", icon = "..." }`          |
| `proxy.dashboard.screens`                                                                                        | []          | Screens `/screens` shows beside the dashboard, each `{ name = "...", url = "...", start = "..." }` |
| `proxy.dashboard.agentScreens`                                                                                   | false       | A tab on `/screens` for each connected agent that allows it, its relayed agent dashboard           |
| `proxy.dashboard.agentScreensMaxMBytes`                                                                          | 96          | MiB the proxy keeps of every relayed agent dashboard's state together, as it estimates their memory |

`password` turns on a login, from the dashboard's login page or, for a script, as HTTP Basic Auth, with `username`
(`admin` unless set). Both are settable as `DASHBOARD_USERNAME` / `DASHBOARD_PASSWORD`, but have no command-line flags,
since a command line shows in `ps`; a blank `DASHBOARD_USERNAME` counts as unset. The proxy never logs the password,
and refuses to start with an empty username, a colon in it, or a control character in either. The dashboard serves
plain HTTP, so put TLS in front of it; see [Login](../web-dashboard.md#login).

Without a login, the proxy logs a warning at startup when the dashboard is enabled on all interfaces. A WebSocket from a
browser origin other than the dashboard's host is refused; behind a reverse proxy that rewrites the Host header,
list the public origin (for example `"https://dash.example.com"`) in `allowedOrigins`. An origin listed there pins its scheme
for its host and port, so listing `"https://dash.example.com"` refuses `http://dash.example.com`. Being a list,
`allowedOrigins` must be set in a config file rather than with `-D`.

`allowedHosts` (for example `["dash.internal"]`) lists the names you reach the dashboard by, which stops DNS rebinding.
Left empty, the default, a dashboard with no login answers only to `localhost`, this machine's host name, and the
`host` it listens on when that's a name, and one with a login to any name; IP addresses are always answered. The
startup log names the hosts. Like `allowedOrigins`, it must be set in a config file. See
[Exposure](../dashboard-exposure.md#exposure) for what both lists guard against.

`trustedProxies` (for example `["10.0.0.5", "10.1.0.0/16"]`) lists the reverse proxies in front of the dashboard. A
request from one of them takes the client's address from `X-Forwarded-For`, for the limit on wrong logins, the log, and
the Activity view, so the users behind a reverse proxy don't share one limit. Each entry is an IP address or a CIDR
range, and one that isn't fails startup. Empty, the default, every client is its connection's peer. It too must be set
in a config file. See [Client Addresses](../dashboard-exposure.md#client-addresses).

`framingEnabled` lets any web page show the dashboard in a frame, the default; `false` refuses framing on every
response, but for the proxy's `/screens` while `screens` lists any or `agentScreens` is on, which may then frame
it from the same origin.
See [Exposure](../dashboard-exposure.md#exposure) for what framing lets another site's page do.

`links` gives each row of the Paths table links into other tools, each a `name` and a `url` template whose
placeholders (`{path}`, `{agent}`, `{identity}`, and `{label.<name>}`) every row fills from its path, for example
`{ name = "Grafana", url = "http://grafana:3000/d/proxy-targets?var-job={label.job}" }`. It too must be set in a config
file, and a link the dashboard can't use stops the proxy at startup. On the screens page, a link into a tool `screens`
lists opens in that tool's tab. See [Links](../web-dashboard.md#links).

`screens` lists the screens the proxy's screens page, `/screens` on the dashboard's port, shows beside its
dashboard, each in a tab: direct agent dashboards, Prometheus, Grafana, or any page that allows framing. Each has a
`name`, the tab's title, whose lowercase form is its id in links into the page; a `url`, an absolute `http` or `https`
URL, which a value from the environment can set with `${?NAME}`; and optionally a `start`, the path it opens on,
appended to `url`, such as `/alerts`. While it lists any, the dashboard port's root leads to the page; with none, it
leads to the dashboard, and `/screens` answers 404. It too must be set in a config file, and a list the page can't use
stops the proxy at startup, naming the screen. See [Screens Page](../screens-page.md#screens).

It runs on a separate port rather than the admin port, partly because the admin port is a servlet container
that cannot host WebSockets, and partly so the dashboard can be firewalled without also cutting off the
`/ping` and `/healthcheck` endpoints Kubernetes probes target.

It serves plain HTTP, with **no TLS**, and without a `password` it has **no authentication**, like the admin and
metrics endpoints, so treat the port as internal. See [Proxy Dashboard](../web-dashboard.md) for what it shows.

## Metrics

Enable internal metrics collection:

```hocon
--8<-- "MonitoringExamples.txt:enable-metrics-proxy"
```

| Setting / CLI Option / Env Var                                                                               | Default   | Description                                                           |
|:-------------------------------------------------------------------------------------------------------------|:----------|:----------------------------------------------------------------------|
| [`proxy.metrics.enabled`](../cli-reference.md#proxy.metrics.enabled)<br>`--metrics, -e`<br>`METRICS_ENABLED` | false     | Serve the proxy's metrics on a separate port                          |
| [`proxy.metrics.port`](../cli-reference.md#proxy.metrics.port)<br>`--metrics_port, -m`<br>`METRICS_PORT`     | 8082      | Their port                                                            |
| [`proxy.metrics.host`](../cli-reference.md#proxy.metrics.host)<br>`--metrics_host`<br>`METRICS_HOST`         | "0.0.0.0" | The address it listens on; `"127.0.0.1"` keeps it on the proxy's host |
| `proxy.metrics.path`                                                                                         | "metrics" | Their path                                                            |

The JVM's metric groups each have a switch under `proxy.metrics`, such as `proxy.metrics.standardExportsEnabled`, all
off by default (see [JVM Metrics](../monitoring.md#jvm-metrics)). See [Monitoring](../monitoring.md) for the complete
metrics reference.

## Internal Settings

Configure agent cleanup and scrape request management. These settings have no command-line option or environment
variable: set them in the config file, or with `-D`, as `-Dproxy.internal.maxAgentInactivitySecs=120`.

```hocon
--8<-- "AdvancedExamples.txt:stale-agent-config"
```

| Setting                                               | Default | Description                                                                                                            |
|:------------------------------------------------------|:--------|:-----------------------------------------------------------------------------------------------------------------------|
| `proxy.internal.staleAgentCheckEnabled`               | true    | Enable periodic stale agent cleanup                                                                                    |
| `proxy.internal.maxAgentInactivitySecs`               | 60      | Seconds an agent may go without contacting the proxy before the proxy evicts it                                        |
| `proxy.internal.staleAgentCheckPauseSecs`             | 10      | Interval between cleanup checks                                                                                        |
| `proxy.internal.scrapeRequestTimeoutSecs`             | 90      | Longest the proxy waits for an agent to answer a scrape; it waits less when Prometheus sends its timeout               |
| `proxy.internal.scrapeRequestBacklogUnhealthySize`    | 25      | Backlog that marks the proxy unhealthy; each agent's queue is capped at twice this                                     |
| `proxy.internal.maxInFlightScrapeRequests`            | 1000    | Max scrapes in flight across all agents; more get a 503                                                                |
| `proxy.internal.maxInFlightScrapeRequestsPerIdentity` | 0       | Max scrapes in flight for one identity's paths; more get a 503 (0 = half the total with 2+ identities)                 |
| `proxy.internal.maxInFlightResultMBytes`              | 0       | Max MiB in-flight results may hold, chunks and unzipped bodies too; more get a 503 (0 = a quarter of the max heap)     |
| `proxy.internal.maxInFlightResultMBytesPerIdentity`   | 0       | Max MiB the in-flight results and bodies of one identity's paths may hold (0 = half the total with 2+ identities)      |
| `proxy.internal.scrapeRequestMapUnhealthySize`        | 0       | Scrapes in flight that mark the proxy unhealthy (0 = 80% of `proxy.internal.maxInFlightScrapeRequests`)                |
| `proxy.internal.chunkContextMapUnhealthySize`         | 0       | Chunked transfers in progress that mark the proxy unhealthy (0 = 80% of the same)                                      |
| `proxy.internal.maxPathsPerAgent`                     | 20000   | Max paths one agent connection may register; more are refused (0 = unlimited)                                          |
| `proxy.internal.maxPathsPerIdentity`                  | 100000  | Max paths the agents of one auth identity may register together; more are refused (0 = unlimited)                      |
| `proxy.internal.maxAgentsPerPath`                     | 100     | Max agents on one consolidated path; more are refused until one leaves (0 = unlimited)                                 |
| `proxy.internal.freedPathNoticeDelaySecs`             | 30      | Seconds a path is free before agents waiting on it, of another identity or mode, are told so (0 = at once)             |
| `proxy.internal.maxPathMBytes`                        | 0       | Max estimated memory, in MiB, every path may hold together (0 = half the JVM's max heap)                               |
| `proxy.internal.maxPathMBytesPerIdentity`             | 0       | Max estimated memory, in MiB, one identity's paths may hold (0 = half the total with 2+ identities)                    |
| `proxy.internal.maxPathLength`                        | 512     | Max characters in a registered path (0 = unlimited)                                                                    |
| `proxy.internal.maxLabelsSizeBytes`                   | 8192    | Max size of a path's labels JSON, in bytes (0 = unlimited)                                                             |
| `proxy.internal.maxLabelsPerPath`                     | 64      | Max labels in a path's labels JSON object (0 = unlimited)                                                              |
| `proxy.internal.maxAgentFieldLength`                  | 256     | Max characters of an agent's name, host, launch ID, or endpoint (0 = unlimited)                                        |
| `proxy.internal.maxAgentProxyEndpoints`               | 16      | Max entries of an agent's proxy endpoint list (0 = unlimited)                                                          |
| `proxy.internal.maxTargetUrlLength`                   | 2048    | Max characters of a path's target URL, as the agent reports it (0 = unlimited)                                         |
| `proxy.internal.maxAgentsPerIdentity`                 | 10000   | Max agents connected as one identity with `transportFilterDisabled` (0 = unlimited)                                    |
| `proxy.internal.streamKeepAliveSecs`                  | 30      | Seconds a stream to or from an agent goes quiet before a keepalive, both ways (0 = off)                                |

The five path limits are safety nets against a runaway or misbehaving agent, set well above normal use. A path
over a limit is refused at registration, and the agent logs the rejection once without retrying it. A path too long,
or with labels too large, is refused before it is checked against the agent's
[identity patterns](#per-agent-identities); one with too many labels, or past a path count, after. The proxy warns
when an agent reaches 80% of `maxPathsPerAgent`, and when an identity's agents reach 80% of `maxPathsPerIdentity`, and
warns again only once the count has fallen below 70%, so a count that hovers at the threshold is warned of once. The
counts and limits are on the proxy's `/metrics` too, in `proxy_identity_paths`, `proxy_agent_paths_max`,
`proxy_identity_agents`, and `proxy_limit`: the Grafana dashboard's Paths & Limits row shows them, and the
`ProxyIdentityNearPathLimit`, `ProxyAgentNearPathLimit`, and `ProxyIdentityNearAgentLimit` alerts warn past 80% (see
[Proxy Metrics](../monitoring.md#proxy-metrics)).

`maxPathsPerAgent` counts one connection's paths, and an agent may open any number of connections, so
`maxPathsPerIdentity` counts the paths of every agent of an [identity](#per-agent-identities) together, whether or not
the transport filter is on. With agent auth off, or every agent on the legacy `agentToken`, all agents share one
identity, and the limit counts the paths of the whole fleet. An agent that takes over a path from another agent of its
identity leaves the count as it was, so a redeploy at the limit still registers, but an agent that joins a consolidated
path adds to it. An agent that reconnects takes its old connection's place on a consolidated path, so it counts once
even before the proxy has seen the old connection close, but a restarted agent, a launch of its own, counts twice until
the proxy drops its old connection.

The path counts don't bound memory on their own: a path with no labels costs at most about 3 KiB, with `maxPathLength`
and `maxTargetUrlLength` at their defaults, and one with 64 labels filling `maxLabelsSizeBytes` about 20 KiB, or 28 KiB
with non-Latin text. Each metric series a path's scrapes record costs about 2 KiB more: a path that's scraped has two,
and up to 17, one for each way a scrape can end and each encoding of its body. So `maxPathMBytes` and
`maxPathMBytesPerIdentity` bound what the paths hold, as the proxy estimates their memory: each path's entry, labels,
and target, the agents that wait for it to be free, its metric series, and, with the [dashboard](../web-dashboard.md)
on, its ring of `proxy.dashboard.pathHistorySize` recent scrapes. By default every path together may hold half the JVM's
max heap, about 192 MiB in the Helm chart's 384 MiB heap, room for about 30,000 scraped paths with the dashboard on;
with two identities or more, one identity's paths may hold half that, so no one of them can fill it. The proxy logs both
budgets at startup.

A registration that would take its identity's paths, or every path, past its budget is refused as `PATH_BUDGET_FULL`,
which the agent retries until enough paths go to make room; an older agent tries the path again only when it reconnects.
A re-registration is checked only on what it holds past its last one, and a takeover within an identity gives back what
the displaced agent's registration held, so a redeploy at its budget still registers. An agent that joins a
[consolidated](../advanced.md#consolidated-mode) path counts the path's labels, which its first agent set. Past a
budget, a path's new metric series aren't recorded, though its scrapes still succeed, and the proxy warns of that once a
minute for each identity. It warns as the paths reach 80% of either budget, and reports them in
`proxy_identity_path_bytes`, `proxy_path_max_bytes`, and `proxy_identity_path_max_bytes`, which the Grafana dashboard's
Paths & Limits row shows and the `ProxyIdentityNearPathBudget` and `ProxyNearPathBudget` alerts watch.

Each scrape the proxy sends an agent holds an in-flight slot until the agent answers or the scrape times out, and holds
its result as it arrives, a chunked one up to `maxZippedContentSizeMBytes`, and then its body, unzipped, until the
proxy has answered the scrape. Both count against the identity the scrape's path was registered under. So the scrapes
for one identity's paths may hold at most `maxInFlightScrapeRequestsPerIdentity` of the `maxInFlightScrapeRequests`
slots, by default half of them with two identities or more, and a scrape past that share gets a 503
`proxy_identity_in_flight_limit`. The results and bodies in flight may hold at most `maxInFlightResultMBytes`, by
default a quarter of the JVM's max heap, about 96 MiB in the Helm chart's 384 MiB heap, and one identity's at most
`maxInFlightResultMBytesPerIdentity`, by default half that with two identities or more. A result, a chunk of one, or a
body as it's unzipped, past either budget fails its scrape with a 503 `proxy_result_bytes_limit`, and the proxy warns of
that once a minute for each identity. With agent auth off, or only the legacy `agentToken`, every agent has one
identity, so its share is the whole. The proxy logs the share and both budgets at startup.

A scrape of a [consolidated](../advanced.md#consolidated-mode) path goes to each of its agents and takes a slot for
each, so `maxAgentsPerPath` bounds how many may serve one: an agent that would join a path that many live agents serve
is refused as `PATH_FULL`, and the agent retries, as it does a path another identity holds, registering it once one of
them leaves.

When the last agent serving a path leaves, the proxy tells the agents waiting for that path, and each asks for it at
once. Agents with the [identity](#per-agent-identities) and mode, consolidated or not, of the one that left are told
right away. The others would put other metrics at the path, so they're told only once it has been free for
`freedPathNoticeDelaySecs`, 30 seconds by default, and of each other identity, only the last agent to ask for it is
([Connection Lifecycle](../architecture.md#connection-lifecycle)). An agent that restarts, or loses its connection, then
finds its path still free. If a consolidated agent registers the path in that time, the consolidated agents of its
identity that wait for it are told right away, and join it. If your agents take longer than that to restart, raise it.
To pass paths to another identity's agents sooner, as when you move agents to a new identity, lower it. The setting
holds back only the notice: a waiting agent also asks by itself, every `agent.internal.rejectedPathRetrySecs` at first
and then less often, and gets a path that's free then.

The agent limits bound what an agent reports about itself and its targets. The proxy only displays these values, in
its logs, service discovery labels, dashboard, and `/debug` page, but it keeps them, and repeats some of them for
every path the agent serves. A longer name, host name, launch ID, endpoint, or path source is cut to its first
`maxAgentFieldLength` characters, a longer endpoint list to its first `maxAgentProxyEndpoints` entries, and a longer
target URL to its first `maxTargetUrlLength` characters, after its credentials are redacted. The agent and its paths
stay registered, and the proxy logs one warning naming what it cut. The agent redacts a target URL's query values
before it sends it, so a real one is far shorter than 2048 characters.

`maxAgentsPerIdentity` applies only with the [transport filter](#transport-filter) disabled; see there.

## Content Size Limits

```hocon
proxy.internal {
  maxZippedContentSizeMBytes = 5      // Max zipped content size
  maxUnzippedContentSizeMBytes = 10   // Max unzipped content size of a scrape's bodies together
}
```

`maxZippedContentSizeMBytes` bounds a result the agent sends in chunks, as it arrives, before the proxy unzips it: one
past it fails its scrape with a 502 (`invalid_response`). `maxUnzippedContentSizeMBytes` bounds any result once it's
unzipped, and one the agent sent without gzip, as it does a small one: one past it fails its scrape with a 413
(`payload_too_large`). It bounds a scrape's bodies together, so the bodies of a
[consolidated](../advanced.md#consolidated-mode) path's agents may hold no more than it between them: an agent whose
body is past what the others' leave answers 413, and the path answers with the rest. The agent's
`agent.http.maxContentLengthMBytes` bounds what it takes from a target ([Troubleshooting](../troubleshooting.md#413-payload-too-large)).

## Transport Filter

With the transport filter on, the default, the proxy serves one agent on each connection, and sees at once when an
agent disconnects. What to do with it depends on what is between the agents and the proxy:

| Between the agents and the proxy | Transport filter |
|:---------------------------------|:-----------------|
| Nothing, or something that passes the TCP connection on as it is: a layer 4 load balancer, TLS or TCP pass-through, or an [HTTP proxy's tunnel](agent.md#going-out-through-an-http-proxy) | Leave it on |
| Something that handles HTTP/2 itself, and makes its own connections to the proxy: [nginx](../advanced.md#nginx-reverse-proxy), Envoy, Caddy, a gRPC or HTTP/2 ingress, or a service mesh's sidecars | Disable it |

Disable it on the proxy and on each of its agents, since the proxy refuses an agent whose setting doesn't match the
proxy's:

```hocon
proxy.transportFilterDisabled = true   // The proxy's config
agent.transportFilterDisabled = true   // Each agent's config
```

Each also takes [`--tf-disabled`](../cli-reference.md#proxy.transportFilterDisabled) or
`TRANSPORT_FILTER_DISABLED=true`. The [Go](../go-agent.md) and [Rust](../rust-agent.md) agents follow the proxy's
setting, and have none.

With the filter on, a second agent on a connection is refused until the first has left, and tries again after its
reconnect pause. The proxy logs a warning that names both agents, at most once a minute, and counts each refusal in
`proxy_agent_connect_refusals_total` as `shared_connection`. See
[`Another agent already has this connection`](../troubleshooting.md#shared-connection).

!!! warning

    With `transportFilterDisabled`, the proxy can't see a connection close, only the agent's request
    stream end. An agent that disconnects ends that stream, and is removed at once. One that dies
    before opening its stream, or whose connection stays half-open, is removed after the inactivity
    timeout (default: 60 seconds, [`proxy.internal.maxAgentInactivitySecs`](#internal-settings)).

!!! note "Give each agent its own identity"

    With the filter disabled, the proxy can't tie a call to a connection, so it binds each agent's calls
    to the auth identity the agent connected with. Agents that share an identity, including every agent
    on the legacy `proxy.agentToken`, can't be told apart, so give each agent its own `proxy.auth` token.
    The proxy warns at startup when the filter is disabled with fewer than two `proxy.auth` identities.
    See [Isolation Between Agents](../security/index.md#isolation-between-agents).

!!! note "Agents per identity"

    With the filter disabled, every connect adds an agent on the proxy, so the proxy limits the agents
    connected as one auth identity to `proxy.internal.maxAgentsPerIdentity` (10,000). It refuses a connect
    past the limit with `RESOURCE_EXHAUSTED`, rather than drop an agent already connected, and the refused
    agent tries again after its reconnect pause. The proxy warns as an identity reaches 80% of the limit,
    again only once its count has fallen below 70%, and when it refuses a connect, at most once a minute for
    each identity. With agent auth off, or on the
    legacy `proxy.agentToken`, every agent has the same identity, so the limit is a total. Leave room for
    agents that count twice for a while: one that reconnects while its old connection is half-open, until
    the old one is evicted, and one whose registration is refused, once for each retry until each is
    evicted. Set `0` for no limit.

## gRPC Reflection

[gRPC Reflection](https://grpc.io/docs/guides/reflection/) is disabled by default, because it lets anyone who
reaches the agent port list and describe the proxy's API. Enable it for debugging and tooling:

```hocon
proxy.reflectionDisabled = false
```

Or set `REFLECTION_DISABLED=false`. The [`--ref-disabled`](../cli-reference.md#proxy.reflectionDisabled) flag only
turns it off.

When agent authentication is configured (`proxy.agentToken` or `proxy.auth`), reflection calls need a valid agent
token, like every other call on the agent port.

## Log Level

```hocon
--8<-- "ConfigExamples.txt:log-level-config"
```

It sets the level of the proxy's own loggers, and, at `info` or quieter, its libraries' too; a library's DEBUG or TRACE
comes only from a Logback config (see [Logging](../production.md#logging)).

## Full Example

[`examples/proxy.conf`](../examples.md#production-proxy-proxyconf) is a starting point for a proxy's config file: the
settings the [Pre-Flight Checklist](../production.md#pre-flight-checklist) asks for, each with the section that
explains it. The proxy also runs with no config file, on its defaults.

```hocon
--8<-- "examples/proxy.conf"
```

## Full Reference

See the complete configuration schema:
[`config/config.conf`](https://github.com/pambrose/prometheus-proxy/blob/master/config/config.conf)

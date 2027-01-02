---
icon: lucide/activity
---

# Monitoring

Both the proxy and agent expose operational metrics and admin endpoints.

## Enabling Metrics

Metrics are disabled by default. Enable them via CLI, environment variables, or config file.

=== "Proxy"

    ```hocon
    --8<-- "MonitoringExamples.txt:enable-metrics-proxy"
    ```

    Or via CLI: `--metrics` or `METRICS_ENABLED=true`

    Default endpoint: `http://proxy-host:8082/metrics`

=== "Agent"

    ```hocon
    --8<-- "MonitoringExamples.txt:enable-metrics-agent"
    ```

    Or via CLI: `--metrics` or `METRICS_ENABLED=true`

    Default endpoint: `http://agent-host:8083/metrics`. Since 4.7.0, an agent can serve its metrics through the
    proxy instead, with no port (see [Scraping Internal Metrics](#scraping-internal-metrics)).

### Scraping Internal Metrics

The proxy runs next to Prometheus, so Prometheus scrapes its metrics port directly. The agents sit behind firewalls,
where Prometheus can't reach their ports, so it scrapes each agent's metrics through the proxy, at a path of the
agent's own, one job per agent (the Agents dashboard tells agents apart by `job`). Since 4.7.0, the agent serves them
at that path itself, read in-process, with no metrics port to open (`agent.metrics.proxyPath`):

```hocon
--8<-- "MonitoringExamples.txt:agent-metrics-proxy-path"
```

Or via CLI: `--metrics_proxy_path cluster_a_agent_metrics` or `METRICS_PROXY_PATH=cluster_a_agent_metrics`. Its
labels, `agent.metrics.proxyPathLabels`, are the path's labels in the proxy's
[service discovery](service-discovery.md), as a `pathConfigs` entry's are, and only the config sets them. The path is
checked as a `pathConfigs` entry is: one another path also names, or that has a character the proxy refuses, stops the
agent at startup.

Give each agent a separate path, as each is a separate job. Agents that share a config file, such as replicas or
the agents of a [consolidated](advanced.md#consolidated-mode) path, would otherwise name the same one, and the proxy
would serve one agent there, or, consolidated, one job for them all. Set each one's path with `METRICS_PROXY_PATH` or
`--metrics_proxy_path`, or build it in the shared file from an environment variable whose value differs per agent,
such as the host name a container gets: `proxyPath = ${HOSTNAME}_agent_metrics`.

Then add the scrape jobs to your `prometheus.yml`:

```yaml
--8<-- "PrometheusConfigs.txt:metrics-scrape-config"
```

Before 4.7.0, an agent served them only on its metrics port, so it scraped that port through a separate path.
That still works, and suits an agent whose port is on for another reason
(see [Port or Proxy Path](#port-or-proxy-path)):

```hocon
agent {
  metrics.enabled = true
  pathConfigs: [
    // ... the agent's targets, plus its own metrics, from its own port:
    { name: "Agent metrics", path: cluster_a_agent_metrics, url: "http://localhost:8083/metrics" }
  ]
}
```

An [embedded agent](embedded-agent.md) sets the path with its builder's `agentMetricsAt(path)`, or with the
`metrics-proxy-path` property of the [Spring Boot Starter](spring-boot-starter.md) or the
[Ktor Plugin](ktor-plugin.md). It serves its `agent_*` series there, and leaves the JVM's metrics to the app's
path (see [Agent's Metrics](embedded-agent.md#the-agents-own-metrics)).

### Port or Proxy Path

An agent serves its metrics on its metrics port, at its proxy path, or both:

|                          | Metrics port                                                                                   | Proxy path                                                                                  |
|:-------------------------|:-----------------------------------------------------------------------------------------------|:--------------------------------------------------------------------------------------------|
| Turned on by             | `agent.metrics.enabled`, `--metrics`, `METRICS_ENABLED`                                        | `agent.metrics.proxyPath`, `--metrics_proxy_path`, `METRICS_PROXY_PATH`                     |
| Read                     | At `http://agent-host:8083/metrics`, by whatever can reach the agent's host                    | Through the proxy, as the agent's targets are, while the agent is connected                 |
| Opens a port             | Yes                                                                                            | No                                                                                          |
| A standalone agent's     | Its `agent_*` metrics, and the [JVM metrics](#jvm-metrics) its `agent.metrics` settings turn on | The same                                                                                    |
| An embedded agent's      | Everything in its JVM's default registry, the app's metrics too, when they're kept there       | Its `agent_*` series alone: the app's path carries the JVM's                                |

Prometheus, outside the firewall, can read only the proxy path, so an agent that serves its metrics only to it needs no
port, as the [Plain Kotlin Demo](plain-kotlin-demo.md#its-metrics-and-its-agents)'s agents do. The port is for
something inside the firewall:

- **A scraper on the agent's network,** such as a Prometheus, Grafana Alloy, or an OpenTelemetry Collector there,
  which reads the agent whether or not it reaches the proxy.
- **An agent that can't reach the proxy.** What the proxy serves of an agent stops when the agent's link does: an
  agent that never connects, for a wrong endpoint, token, or certificate, one whose registration fails, and every agent
  while the proxy, or the network between, is down. Prometheus then sees only the path go: its job's `up` goes to 0,
  and `agent_connected` can't report 0 (see [Agent Metrics](#agent-metrics)). For a path Prometheus finds through
  service discovery, `up` is 0 while the proxy itself is down, but
  [goes missing](service-discovery.md#when-a-paths-agent-goes-away) when only the agent has gone. The agent keeps
  counting, `agent_connect_count_total{type="failure"}` among them, but nothing outside reads it until it reconnects; a
  scraper inside reads it throughout.

Without such a scraper, leave the port off: nothing outside the firewall can reach it, and the proxy's own metrics and
[dashboard](web-dashboard.md), and the job's `up`, at 0 or missing, report an agent that's gone. Both can be on at once,
serving the same series, so have each scraper read one of them.

### JVM Metrics

Both components support optional JVM metrics:

```hocon
--8<-- "MonitoringExamples.txt:jvm-metrics-config"
```

The same options are available under `agent.metrics`. An agent serves the groups they turn on on its metrics port, and
a standalone agent at its proxy path too, with the port off or on (see [Port or Proxy Path](#port-or-proxy-path)). An
embedded agent's JVM metrics are its app's, so with its port off the options do nothing.

The JVM metrics come from the Prometheus Java client 1.x. Since the move to it, the memory metrics put the unit
last (`jvm_memory_used_bytes`, not `jvm_memory_bytes_used`; `jvm_memory_pool_used_bytes`, not
`jvm_memory_pool_bytes_used`; the same for `committed`, `max` and `init`), `jvm_info` is `jvm_runtime_info`, and
`memoryPoolsExportsEnabled` also adds `jvm_memory_pool_allocated_bytes_total`.

Since 4.3.0, three more groups are available, also off by default:

- `bufferPoolExportsEnabled` adds `jvm_buffer_pool_used_bytes`, `jvm_buffer_pool_capacity_bytes` and
  `jvm_buffer_pool_used_buffers`, by `pool` (`direct` and `mapped`): the memory the JVM's NIO buffer pools hold
  outside the heap.
- `compilationExportsEnabled` adds `jvm_compilation_time_seconds_total`, the time the JIT compiler has spent.
- `nativeMemoryExportsEnabled` adds `jvm_native_memory_reserved_bytes` and `jvm_native_memory_committed_bytes`, by
  `pool`. It reads the JVM's Native Memory Tracking, which is off unless the JVM starts with
  `-XX:NativeMemoryTracking=summary` (for the Docker images, set `JAVA_TOOL_OPTIONS=-XX:NativeMemoryTracking=summary`).
  Without it the flag exports nothing, and tracking adds some overhead.

## Proxy Metrics

### Counters

| Metric                                    | Labels    | Description                                                     |
|:------------------------------------------|:----------|:----------------------------------------------------------------|
| `proxy_scrape_requests_total`             | `type`    | Scrape request outcomes (see below)                             |
| `proxy_connect_count_total`               | —         | Agent connects the proxy accepted                               |
| `proxy_agent_connect_refusals_total`      | `reason`  | Agent connects refused (see below)                              |
| `proxy_agent_disconnects_total`           | `reason`  | Agents the proxy removed: `eviction`, `termination`, `stream_terminated`, `replaced` |
| `proxy_eviction_count_total`              | —         | Stale agent evictions                                           |
| `proxy_heartbeat_count_total`             | —         | Heartbeats the proxy accepted                                   |
| `proxy_agent_auth_failures_total`         | `reason`  | Agent calls refused for their token: `missing_token`, `unknown_token` |
| `proxy_path_rejections_total`             | `cause`   | Path registrations refused, by cause (see below)                |
| `proxy_binding_mismatches_total`          | `rpc`     | Agent calls naming another agent or identity than their connection's |
| `proxy_tls_handshake_failures_total`      | `reason`  | TLS handshakes on the agent port that failed (see below)        |
| `proxy_late_scrape_results_total`         | —         | Scrape results that arrived after their scrape had ended        |
| `proxy_chunk_validation_failures_total`   | `stage`   | Chunk integrity failures (`chunk` or `summary`)                 |
| `proxy_chunked_transfers_abandoned_total` | —         | Chunked transfers whose scrape ended before they finished       |
| `proxy_agent_displacement_total`          | —         | Path registrations that displaced another agent                 |
| `proxy_dashboard_logins_total`            | `outcome` | Dashboard logins: `success`, `failure`, `blocked`               |
| `proxy_dashboard_refusals_total`          | `reason`  | Dashboard requests refused for their Origin or Host: `origin`, `host` |
| `proxy_agent_screens_refusals_total`      | `reason`  | Relayed agent dashboards' launches and update streams refused (see below) |

**`proxy_scrape_requests_total` type labels:**

| Value                            | Meaning                                                                               |
|:---------------------------------|:--------------------------------------------------------------------------------------|
| `success`                        | Scrape completed successfully                                                         |
| `timed_out`                      | Agent did not answer, and the proxy stopped waiting for it (503)                      |
| `upstream_timed_out`             | The agent's fetch timed out, or the target answered 408 or 504                        |
| `invalid_path`                   | No agent has registered the requested path, or none can: one with a `/` in it or at its end |
| `missing_path`                   | A request for `/`, as a load balancer or an uptime monitor makes. It isn't a scrape, so leave it out of a success rate |
| `agent_disconnected`             | Agent disconnected, evicted, or displaced before answering (503)                      |
| `agent_backlog_full`             | The proxy's queue for the agent was full (2 × `scrapeRequestBacklogUnhealthySize`), as the agent isn't taking requests |
| `proxy_in_flight_limit`          | In-flight scrapes across agents hit `maxInFlightScrapeRequests`                       |
| `proxy_identity_in_flight_limit` | In-flight scrapes for one identity's paths hit `maxInFlightScrapeRequestsPerIdentity` |
| `proxy_result_bytes_limit`       | The result or unzipped body didn't fit `maxInFlightResultMBytes` or its share (503)   |
| `client_cancelled`               | Prometheus hung up before the agent answered                                          |
| `missing_results`                | Internal error: results object was null                                               |
| `path_not_found`                 | The agent doesn't serve the path, or the target answered 404                          |
| `upstream_error`                 | Any other non-2xx from the target, or an unreachable target (503)                     |
| `invalid_response`               | Agent answered, but a chunk failed validation, or the answer is unusable (502)        |
| `content_too_large`              | Over the agent's content-length limit, or the target answered 413                     |
| `payload_too_large`              | Unzipped content exceeded the proxy's size limit                                      |
| `invalid_gzip`                   | Gzip decompression failed                                                             |
| `proxy_stopped`                  | Proxy is shutting down (503)                                                          |
| `invalid_agent_context`          | All agents for the path are in an invalid state                                       |
| `internal_error`                 | The scrape threw, and the client got a 500                                            |

**Agents and paths the proxy refused:**

- `proxy_agent_connect_refusals_total`'s `reason` is `identity_limit`, a connect past
  `proxy.internal.maxAgentsPerIdentity` (with `transportFilterDisabled`); `transport_filter_mismatch`, an agent and
  proxy that disagree on `transportFilterDisabled`; or `shared_connection`, an agent on a connection another agent has,
  as behind a reverse proxy or service mesh that shares its connections, for which the
  [transport filter](configuration/proxy.md#transport-filter) has to be off. The first two aren't in
  `proxy_connect_count_total`. The last is, since the agent is refused only as it registers. A proxy with its transport
  filter off refuses a Go or Rust agent's first connect once, as a `transport_filter_mismatch`, and accepts its next.
  That's how the agent finds out, and nothing is wrong.
- `proxy_path_rejections_total`'s `cause` is the reason the agent is told, lowercased: `held_by_another_identity`,
  `consolidation_mismatch`, `not_authorized`, `invalid_path`, `invalid_agent`, `binding_mismatch`,
  `path_limit_reached`, `path_full`, a consolidated path `proxy.internal.maxAgentsPerPath` agents serve,
  `path_budget_full`, a path past `proxy.internal.maxPathMBytes` or `maxPathMBytesPerIdentity`, or
  `held_by_another_agent`, a displaced agent's attempt to take back a path another agent still serves; an agent repeats
  each of the last three until it clears. Every rejection counts, retries included, while the dashboard's Activity view
  shows a path's first, and leaves out `held_by_another_agent`, which the path's `taken over` line already explains.
- `proxy_agent_auth_failures_total` counts every refused call, though the proxy's warning about a host's bad token is
  logged at most once a minute. An agent with a wrong token reconnects every few seconds, so it climbs steadily.
- `proxy_binding_mismatches_total` stays at zero for the stock agent, but for two cases. Its `rpc` label names the call,
  such as `registerPath` or `writeResponsesToProxy`. Behind a reverse proxy or ingress that spreads an agent's calls
  over several connections, such as nginx, it climbs for every agent until the
  [transport filter is off](troubleshooting.md#shared-connection). And an agent from 4.11.0 or earlier adds one, most
  often `sendHeartBeat`, each time its connection reaches
  [`proxy.grpc.maxConnectionAgeSecs`](cli-reference.md#proxy.grpc.maxConnectionAgeSecs), if you set it, until you
  upgrade the agent. Neither is an attack.
- `proxy_tls_handshake_failures_total`'s `reason` is `not_tls`, a client that didn't speak TLS, as an agent with TLS
  off doesn't; `refused`, a certificate one side didn't accept, such as an agent offering none to a mutual-TLS proxy,
  or no TLS version or cipher suite in common; `timeout`, a client that sent no handshake within 10 seconds; or
  `closed`, a connection that closed before its handshake ended. A TCP health check or a port scan counts as `closed`
  or `timeout`, so only `not_tls` and `refused` are logged at WARN, at most once a minute for each host and reason. It
  stays at zero with TLS off.

`proxy_scrape_requests_total` exposes each of its types at zero from the start, and each of these counters every value
of its label, so `increase()` and `rate()`, and an alert built on them, see the first event, such as a single
`timed_out` scrape, rather than only a second one. So does `proxy_agent_connection_duration_seconds`, below, each bucket
of it.

**Agents that leave:** `proxy_agent_disconnects_total` counts each agent the proxy removes, by why:
`eviction` (no contact within [`maxAgentInactivitySecs`](configuration/proxy.md#internal-settings), also in
`proxy_eviction_count_total`), `termination` (its connection closed, or it had left one that a reverse proxy kept open,
when the next agent came on it), `stream_terminated` (its scrape stream ended, with `transportFilterDisabled`), or
`replaced` (the agent reconnected before the proxy saw its old connection close, and its new one took the old one's last
path). A connection that never authenticated, such as a port probe, isn't counted.

**Late and abandoned results:** a result that arrives after its scrape ended, usually at Prometheus's timeout, counts in
`proxy_late_scrape_results_total`. The scrape itself was already counted as `timed_out` or `client_cancelled`. A chunked
transfer under way when its scrape ends counts once in `proxy_chunked_transfers_abandoned_total`.

!!! tip "Proxy-side and agent-side pairs"

    `timed_out` means the proxy gave up waiting on the agent; `upstream_timed_out` means the agent
    answered to report that the *target* was slow. For a target that never answers, you'll see
    `upstream_timed_out` only when `agent.scrapeTimeoutSecs` (15s) is below Prometheus's `scrape_timeout`
    (10s by default), or on a [consolidated](advanced.md#consolidated-mode) path. Otherwise Prometheus
    hangs up first, and the scrape counts as `client_cancelled`. An agent that never answers counts as
    `client_cancelled` too, or as `timed_out` on a consolidated path.

    Likewise `content_too_large` is the agent's `maxContentLengthMBytes` limit, or the target's 413,
    while `payload_too_large` is the proxy's unzip limit. Both surface as HTTP 413.

    The target's non-2xx status passes through, so each agent-side label is the agent's own condition or
    the target's same status: `path_not_found` for 404, `upstream_timed_out` for 408 or 504,
    `content_too_large` for 413, and `upstream_error` for the rest. A target the agent couldn't reach, such as
    a refused connection, is the agent's own 503 `upstream_error`; the agent's
    `agent_scrape_request_count_total{type="failure"}` tells those apart. A scrape the proxy fails itself names
    why instead: `agent_disconnected` (look at the agent's connection, not the target), `proxy_stopped`, or
    `invalid_response`, an answer it can't use, such as a status outside 200–599, or a 204, 205, or 304. On a
    consolidated path, `invalid_response` is also one agent's
    [web page or cut answer](advanced.md#left-out-answers), left out while the path serves the others'.

### Histograms

| Metric                                 | Labels             | Description                                                   |
|:---------------------------------------|:-------------------|:--------------------------------------------------------------|
| `proxy_scrape_request_latency_seconds` | `path`, `outcome`  | End-to-end scrape latency                                     |
| `proxy_scrape_queue_wait_seconds`      | —                  | Time a scrape waited in the proxy for the agent's stream to take it |
| `proxy_scrape_response_bytes`          | `path`, `encoding` | Response payload size after decompression                     |
| `proxy_agent_connection_duration_seconds` | `reason`        | How long each agent the proxy removed was connected           |

A path's series are removed when its last registration goes away, whether it is unregistered or its agent disconnects, so a retired path stops appearing on `/metrics`. A scrape still in flight when that happens is not recorded, so it cannot bring the series back.

The latency histogram's `outcome` label takes the `proxy_scrape_requests_total` `type` values above, so latency can be split
by result.

`proxy_scrape_queue_wait_seconds` is next to nothing however busy an agent is. The agent takes each request as it comes,
and the request then waits for its turn in the agent, where the proxy doesn't see it. The proxy's queue wait climbs only
while an agent isn't taking requests, as while it registers the paths in its `pathConfigs`. To find a busy agent, see
[A Busy Agent](#a-busy-agent). Like the latency histogram, the queue wait leaves out the dashboard's Scrape now.

Latency buckets: 5ms, 10ms, 25ms, 50ms, 100ms, 250ms, 500ms, 1s, 2.5s, 5s, 10s, 15s, 30s, 60s, 90s

The queue wait histogram has the same buckets.

Response size buckets: 1KB, 10KB, 100KB, 500KB, 1MB, 5MB, 10MB

`proxy_agent_connection_duration_seconds` is observed as `proxy_agent_disconnects_total` counts, with the same
`reason`, from the agent's connect to its removal, so connections that end young, closing within seconds or minutes of
connecting, point at a flaky link or an agent that keeps restarting. Its buckets are 5s, 15s, 30s, 1m, 90s, 2m, 5m,
10m, 30m, 1h, 4h, 1d, and 1w. Each `reason` has its series from the start, so a `histogram_quantile()` of them is `NaN`
for one no agent has left for: add `>= 0` after it, as the dashboards do, to leave those out.

### Gauges

| Metric                                | Description                                                          |
|:--------------------------------------|:---------------------------------------------------------------------|
| `proxy_start_time_seconds`            | Proxy start time (Unix epoch), by `launch_id`                        |
| `proxy_build_info`                    | Always 1, by `launch_id` and `version`                               |
| `proxy_agent_map_size`                | Number of connected agents                                           |
| `proxy_path_map_size`                 | Number of registered scrape paths                                    |
| `proxy_scrape_map_size`               | Number of in-flight scrape requests                                  |
| `proxy_chunk_context_map_size`        | Number of in-flight chunked transfers                                |
| `proxy_cumulative_agent_backlog_size` | Scrape requests the agents haven't taken from the proxy yet, which stays at 0 for [a busy agent](#a-busy-agent) |
| `proxy_dashboard_sessions`            | Dashboard pages open                                                 |
| `proxy_agent_screens_bytes`           | Estimated memory the relayed agent dashboards' states hold, in bytes |
| `proxy_agent_screens_max_bytes`       | `proxy.dashboard.agentScreensMaxMBytes`, in bytes                    |
| `proxy_tls_cert_expiry_timestamp_seconds` | When the first certificate in each TLS collection expires (Unix epoch), by `material`: `cert`, `trust` |
| `proxy_identity_paths`                | The paths each auth identity's agents serve together, by `identity`  |
| `proxy_identity_path_bytes`           | Estimated memory the paths of each auth identity's agents hold, in bytes, by `identity` |
| `proxy_path_max_bytes`                | `proxy.internal.maxPathMBytes`, in bytes, as the proxy works it out |
| `proxy_identity_path_max_bytes`       | `proxy.internal.maxPathMBytesPerIdentity`, in bytes, as the proxy works it out |
| `proxy_identity_agents`               | The connected agents of each auth identity, by `identity`            |
| `proxy_agent_paths_max`               | The paths of the agent that serves the most                          |
| `proxy_limit`                         | Each limit on what agents hold, by `setting`: `maxPathsPerAgent`, `maxPathsPerIdentity`, `maxAgentsPerIdentity` (0 unless `transportFilterDisabled`); 0 is none |
| `proxy_consolidated_path_agents`      | The agents serving each consolidated path, by `path`                 |
| `proxy_agent_screens_partial`         | Relayed agent dashboards shown in part, by `reason`: `too_large`, `total_full`, `resending` |

`proxy_tls_cert_expiry_timestamp_seconds` has a series for each TLS collection the proxy was given: `cert`, its
certificate chain, and with mutual TLS `trust`, the collection it checks agents' certificates against, so with TLS off
it has none. Each is the earliest NotAfter among the collection's certificates, so an intermediate that expires before
the proxy's own certificate counts. `ProxyTlsCertExpiringSoon` in the [alerting rules](grafana.md#alerting-rules)
warns 14 days ahead.

**Limits on what agents hold:** `proxy_limit` gives each [`proxy.internal`](configuration/proxy.md#internal-settings)
limit as the proxy enforces it, every one always, so a panel or an alert can set a count against it:
`proxy_identity_paths` against `maxPathsPerIdentity`, `proxy_agent_paths_max` against `maxPathsPerAgent`, and
`proxy_identity_agents` against `maxAgentsPerIdentity`. That one applies only with `transportFilterDisabled`, so its
series is 0 unless the transport filter is disabled. An identity is the `proxy.auth` entry an agent's token names;
agents with no auth identity, as with agent auth off, are `none`, and those on the legacy `proxy.agentToken`
`legacy-agent-token`. An identity with no paths or agents has no series. In the
[alerting rules](grafana.md#alerting-rules), `ProxyIdentityNearPathLimit`, `ProxyAgentNearPathLimit`, and
`ProxyIdentityNearAgentLimit` warn past 80% of each limit, unless it's 0.

**Path budgets:** the [path budgets](configuration/proxy.md#internal-settings) are in bytes, of memory as the proxy
estimates it: `proxy_identity_path_bytes` against `proxy_identity_path_max_bytes`, and, added up, against
`proxy_path_max_bytes`, each budget as the proxy works it out from the heap when its setting is 0. Agents with no auth
identity are `none`, as for the path counts. `ProxyIdentityNearPathBudget` and `ProxyNearPathBudget` warn past 80%.

**Consolidated paths:** `proxy_consolidated_path_agents` has a series for each
[consolidated](advanced.md#consolidated-mode) path, the number of agents serving it; an exclusive path has none. A path
at 1 has lost its redundancy, or never had it: `consolidated` covers every path an agent registers, so a consolidated
agent's own metrics path (`agent.metrics.proxyPath`), named for that agent alone, stays at 1. One whose last agent
leaves is unregistered, so its series goes.

`proxy_agent_screens_bytes` is the proxy's estimate of the memory it holds for the
[relayed agent dashboards](screens-page.md) on its screens page, and `proxy_agent_screens_max_bytes` the most they may
hold together. Both are 0 with `proxy.dashboard.agentScreens` off. At the limit, the proxy lets go of gone agents'
states and shows the rest in part, so a total that stays at it is a reason to raise `agentScreensMaxMBytes`, with the
heap. `proxy_agent_screens_partial` counts the agents' dashboards the proxy shows in part, by `reason`: `too_large`, an
agent's state larger than the proxy keeps of one, or with a path it refuses, as one past `proxy.internal.maxPathLength`;
`total_full`, the room for every agent's state full; `resending`, an agent sending its whole state again, shown as it
comes until it ends. Each is 0 with agent screens off.

`proxy_agent_screens_refusals_total` counts what the relay refused, by `reason`. An agent's launch is refused as
`invalid_launch`, a launch ID that isn't one; `other_identity`, a launch another identity's agent holds; or `connected`,
with agent auth off, a launch whose agent is still connected, which the agent's relay waits for until that agent's
connection ends. An update stream is refused as `not_granted`, from an agent the proxy granted no relay; `no_agent`,
its first update naming no agent with the transport filter off; `invalid_update`, an update the proxy's copy can't
apply; or `too_large`, an update past the relay's limit; or it ends as `not_registered` or `superseded`, which an
agent's reconnect brings about, as does a relay waiting for its launch. A stock agent's are only ever the last two, and
`connected`, once, when it reconnects before the proxy has dropped the connection it lost.

`proxy_dashboard_logins_total` counts a sign-in on the login page as `success`, a wrong login, from the page or a
script's Basic Auth, as `failure`, and a login refused because its address made too many wrong ones as `blocked`. A
script's right Basic Auth logs in on every request, so it isn't counted.

`proxy_dashboard_refusals_total` counts the requests the dashboard refused for their headers, by `reason`: `origin`, a
page's action or a login from an Origin it doesn't allow (`allowedOrigins`), and `host`, a request for a Host it doesn't
(`allowedHosts`). A reverse proxy the settings don't name climbs it as surely as another site's page does; each
refusal's INFO line names the client's address and the header.

### A Busy Agent

An agent runs only so many scrapes at once, one by default for a JVM agent, and the others wait for their turn in the
agent. The proxy's metrics don't show that wait, except as a part of each scrape's latency. To find an agent that has
too much to do, look at:

- **Its metrics, for a JVM agent.** `agent_scrape_queue_wait_seconds` is how long its scrapes waited for their turn, and
  `agent_scrape_backlog_size` is how many wait.
- **The latency of its paths, for any agent,** since a Go or Rust agent has no metrics. When all of an agent's paths
  slow down together, the agent is busy, or its link to the proxy is slow. When one path does, look at its target.

To help a busy agent, have it run more scrapes at once: raise `agent.http.maxConcurrentClients`, a Go agent's
`MaxConcurrentScrapes`, or a Rust agent's `max_concurrent_scrapes`. [Scaling & Sizing](scaling.md#agents) has how many
scrapes a second an agent can then serve.

## Agent Metrics

### Counters

| Metric                             | Labels              | Description                                                                                   |
|:-----------------------------------|:--------------------|:----------------------------------------------------------------------------------------------|
| `agent_scrape_request_count_total` | `launch_id`, `type` | Scrape requests processed (`success`, `unsuccessful`, `timed_out`, `failure`, `invalid_path`) |
| `agent_scrape_result_count_total`  | `launch_id`, `type` | Results sent (`non-gzipped`, `gzipped`, `chunked`, `dropped`)                                 |
| `agent_connect_count_total`        | `launch_id`, `type` | Connection attempts (`success`, `failure`, `rejected`)                                        |
| `agent_disconnects_total`          | `launch_id`         | Registered connections to the proxy that ended                                                |
| `agent_endpoint_advances_total`    | `launch_id`         | Moves to the next proxy endpoint after a failed connect or a rejected registration            |
| `agent_heartbeats_total`           | `launch_id`, `outcome` | Heartbeats sent (`success`, `evicted`, `transient_failure`)                                |
| `agent_path_rejections_total`      | `launch_id`, `cause` | Path registrations the proxy refused, by the cause it gave                                   |
| `agent_discovery_reconciles_total` | `launch_id`, `outcome` | Path discovery reconciles (`success`, `failure`)                                           |
| `agent_scrape_retries_total`       | `launch_id`         | Retries of a target's request, under `agent.scrapeMaxRetries`                                 |
| `agent_filter_lines_dropped_total` | `launch_id`, `path` | Lines the path's metric filter removed from text payloads; protobuf has none                  |
| `agent_filter_bytes_saved_total`   | `launch_id`, `path` | Bytes the metric filter saved before gzip, in text and protobuf                               |
| `agent_filter_fail_open_total`     | `launch_id`, `path`, `reason` | Scrapes the filter passed through unfiltered (`non_text`: neither text nor protobuf) |
| `agent_dashboard_scrapes_total`    | `launch_id`         | Scrapes the proxy's dashboard asked for, which the `agent_scrape_*` metrics leave out         |
| `agent_dashboard_logins_total`     | `launch_id`, `outcome` | The direct agent dashboard's logins (`success`, `failure`, `blocked`)                      |
| `agent_dashboard_refusals_total`   | `launch_id`, `reason` | Direct agent dashboard requests refused for their Origin or Host (`origin`, `host`)         |
| `agent_path_takeovers_total`       | `launch_id`         | Paths the proxy said another agent took over                                                  |
| `agent_dashboard_relay_failures_total` | `launch_id`     | Failures of the relay to the proxy's screens page, each retried while connected               |

The `launch_id` label identifies each agent instance: an agent gets a new one each time it starts, and each of several
agents embedded in one JVM has a different one. `unsuccessful` means the target answered with a non-2xx status or a
response over `agent.http.maxContentLengthMBytes`; `timed_out` means the scrape ran out of time, its wait for a turn
included; `failure` means the fetch failed without an answer, such as a refused connection or a DNS failure;
`invalid_path` means the proxy asked for a path the agent doesn't serve. A result counts as sent once gRPC takes it to
send, and as `dropped` when the connection to the proxy closes first.

A connect counts as `success` once the proxy has registered the agent, as `rejected` when the proxy refuses the
registration, and as `failure` when it can't be made or registered. `agent_disconnects_total` counts each registered
connection that ends, however it ends, unless the agent is stopping, and `agent_endpoint_advances_total` each move to
the next endpoint in `agent.proxy.endpoints` after a failed connect or a rejected registration; a return to the primary
shows as `agent_proxy_endpoint_index` going back to 0. A heartbeat is `evicted` when the proxy no longer knows the agent.

`agent_path_rejections_total` counts every refusal, retries included, while the agent's dashboard and log show a path's
first; its `cause` is the cause the proxy gave, lowercased, or `unspecified` from a proxy that predates it.
`agent_path_takeovers_total` counts each path the proxy said another agent [took over](glossary.md#takeover), or got
first once it was free, once, as the agent's log and dashboard report it, and not each time the proxy names the holder
again.
`agent_dashboard_relay_failures_total` counts each failure of the relay that shows the agent's dashboard on the proxy's
[screens page](screens-page.md#agent-screens), the repeats the agent logs at DEBUG included, but not the relay's end as
the connection ends.
`agent_discovery_reconciles_total` counts each poll of the discovery file, a failure keeping the paths read last, and
`agent_filter_fail_open_total` each scrape a filter let through unfiltered, which the agent logs only the first time.

The scrape requests', results', and dashboard scrapes' counters, the connection's, the heartbeats', the path
rejections', the takeovers', and the retries' expose each value of their labels at zero from the start, and
discovery's, the dashboard's logins', and the relay's failures' do on an agent that has them (the relay's with
`agent.dashboard.showOnProxy` on), so `increase()` and `rate()` see the first event, such as a single `timed_out`
scrape, rather than only a second one.

The `agent_scrape_*` counters and latency histogram count only Prometheus's scrapes. A
[scrape from the dashboard](web-dashboard.md#scrape-now) counts in `agent_dashboard_scrapes_total` instead, whatever
its outcome, which the dashboard shows to whoever asked. Neither it nor a [Scrape now](agent-dashboard.md#scrape-now) on
the agent's dashboard counts in the `agent_filter_*` counters, and the agent's Scrape now counts in none of these.

The three `agent_filter_*` counters only create series for paths that have a filter configured, so
they are absent entirely unless [metric filtering](configuration/agent.md#metric-filtering) is in
use. See that section for what the filter does and does not drop.

### Histograms

| Metric                                 | Labels                    | Description                                                  |
|:---------------------------------------|:--------------------------|:-------------------------------------------------------------|
| `agent_scrape_request_latency_seconds` | `launch_id`, `agent_name` | Time to fetch from target endpoint                           |
| `agent_scrape_queue_wait_seconds`      | `launch_id`               | Time a scrape request waited before its scrape started       |

Both have the proxy latency histogram's buckets, up to 90s, past the agent's 15s scrape timeout. The queue wait is the
time a request waited for one of `agent.http.maxConcurrentClients`; it leaves out a dashboard's scrape, as the latency
histogram does.

### Gauges

| Metric                                           | Labels                             | Description                                                |
|:-------------------------------------------------|:-----------------------------------|:-----------------------------------------------------------|
| `agent_start_time_seconds`                       | `launch_id`                        | Agent start time (Unix epoch)                              |
| `agent_build_info`                               | `launch_id`, `agent_name`, `version` | Always 1                                                 |
| `agent_connected`                                | `launch_id`                        | 1 while connected to a proxy and registered, else 0        |
| `agent_proxy_endpoint_index`                     | `launch_id`                        | The endpoint in use, by its place in `agent.proxy.endpoints`: 0 is the primary |
| `agent_paths`                                    | `launch_id`, `source`              | Paths registered with the proxy (`static`, `discovered`)   |
| `agent_discovery_last_success_timestamp_seconds` | `launch_id`                        | Path discovery's last successful reconcile (Unix epoch)    |
| `agent_dashboard_sessions`                       | `launch_id`                        | The direct agent dashboard's open pages, with it on        |
| `agent_scrape_backlog_size`                      | `launch_id`                        | Scrape requests that wait for one of `agent.http.maxConcurrentClients`; a scrape that runs isn't counted |
| `agent_client_cache_size`                        | `launch_id`                        | Number of cached HTTP clients                              |
| `agent_tls_cert_expiry_timestamp_seconds`        | `launch_id`, `material`            | When the first certificate in each TLS collection expires (Unix epoch): `trust`, `cert` |
| `agent_paths_waiting`                            | `launch_id`, `reason`              | Paths not registered with the proxy, by why: `taken_over`, `retrying` |
| `agent_discovery_skipped_entries`                | `launch_id`                        | Discovery file entries the last read skipped as unusable, with discovery on |
| `agent_dashboard_relay_up`                       | `launch_id`                        | 1 while the dashboard relay to the proxy's screens page is open, else 0 |
| `agent_stuck_sources`                            | `launch_id`                        | In-process sources with a call that outlived its scrape's timeout |

An agent's metrics reach Prometheus through the proxy unless it scrapes the agent directly, so a disconnected agent
can't report `agent_connected` as 0: its job's `up` goes to 0 instead, or, for a path found through service discovery,
[goes missing](service-discovery.md#when-a-paths-agent-goes-away) once the proxy no longer lists the path. A scraper on
the agent's network can read it from its metrics port throughout (see [Port or Proxy Path](#port-or-proxy-path)).

`agent_tls_cert_expiry_timestamp_seconds` has a series for each TLS collection the agent was given: `trust`, the
collection it checks the proxy's certificate against, and with mutual TLS `cert`, its own certificate chain, so with
TLS off it has none. Each is the earliest NotAfter among the collection's certificates. An agent whose certificate has
expired can't connect, so through the proxy it can't report it then: `AgentTlsCertExpiringSoon` warns 14 days ahead.

`agent_paths_waiting` reports both reasons for every agent, 0 when no path waits: `taken_over`, a path another agent
took over, or got first once it was free, which the agent takes once no agent serves it, and `retrying`, a static path
waiting for the retry task, or a discovered one for the next reconcile, after a refusal that can clear or a call the
proxy never answered. A path refused for a cause that can't clear isn't waiting, and shows as `refused` on the agent's
dashboard. The agent that takes a path over usually serves the displaced agent's metrics path too, as a second copy of
the agent does, so Prometheus reads the displaced agent's `taken_over` only through its metrics port, or a metrics path
the other agent doesn't serve. `AgentPathsWaiting` warns once a path has waited 10 minutes, and
`AgentDiscoverySkippedEntries` once the discovery file has kept an unusable entry for 5.

`agent_dashboard_relay_up` has a series only while the agent is connected to a proxy that shows it on its
[screens page](screens-page.md#agent-screens), so an agent whose proxy has agent screens off reports none, rather than
a 0 an alert would read as down. It's 0 for the 5 seconds the relay waits, after a failure or after the proxy ended its
streams, before it opens them again. `agent_stuck_sources` has a series only for an agent with a path served
[in-process](embedded-agent.md#metrics-served-in-process), and counts each source whose call ignored its scrape's
timeout and hasn't returned: the source fails its scrapes until it does.

## Metric Flow

```text
Prometheus --- HTTP GET ---> Proxy                        Agent
                              |                             |
                  records the start time                    |
                              |                             |
                  writeScrapeRequest()                      |
                  queueWait.observe(age) -- gRPC stream --> fetchScrapeUrl()
                              |                     agentLatency.startTimer()
                              |                             |
                              |                     HTTP GET to target
                              |                             |
                              |                     agentLatency.observeDuration()
                              |                     scrapeRequestCount.inc()
                              |                     scrapeResultCount.inc()
                              |                             |
                  assignScrapeResults() <-- gRPC -----------+
                              |
                  responseBytes.observe()
                  latency.observe(elapsed)
                  scrapeRequestCount.labelValues(outcome).inc()
                              |
                <-- HTTP response ---
```

## PromQL Examples

### Scrape Success Rate

A request for `/`, which a load balancer or an uptime monitor may make every few seconds, is no scrape, so it's left
out:

```promql
--8<-- "MonitoringExamples.txt:promql-success-rate"
```

### P99 Scrape Latency

```promql
--8<-- "MonitoringExamples.txt:promql-p99-latency"
```

### P99 Latency per Path

```promql
--8<-- "MonitoringExamples.txt:promql-p99-per-path"
```

### Error Rate by Type

```promql
--8<-- "MonitoringExamples.txt:promql-error-rate"
```

### Agent Latency by Name

```promql
--8<-- "MonitoringExamples.txt:promql-agent-latency"
```

## Admin Endpoints

```text
--8<-- "MonitoringExamples.txt:admin-endpoints"
```

Enable admin endpoints:

```bash
java -jar prometheus-proxy.jar --admin
java -jar prometheus-agent.jar --admin
```

## Grafana Dashboards

```text
--8<-- "MonitoringExamples.txt:grafana-import"
```

### Proxy Dashboard

Key panels to monitor:

| Section                   | What to Watch                                                                                                        |
|:--------------------------|:---------------------------------------------------------------------------------------------------------------------|
| **Overview**              | Success rate dropping below 99%, error count spikes, each proxy's version, a TLS certificate near its expiry        |
| **Throughput**            | Sudden changes in request volume or error ratio                                                                      |
| **Latency**               | P99 creeping up indicates slow targets, network issues, or [a busy agent](#a-busy-agent), whose queue wait is on the agents dashboard |
| **Payload**               | Unexpectedly large responses, gzip vs plain distribution                                                             |
| **Internal State**        | A backlog that lasts means an agent isn't taking requests, not that it's busy; agents heartbeat only when idle, so zero heartbeats is normal under load |
| **Paths & Limits**        | An identity's paths or agents, or the busiest agent's paths, nearing its limit; a consolidated path down to one agent |
| **Errors & Events**       | Which error types dominate; agents disconnecting, and why, and connections that end young; refused connects; results arriving after a timeout |
| **Security & Rejections** | Agents refused for their token, paths refused and why, any binding mismatch; failed TLS handshakes, dashboard requests refused for their Origin or Host, and relayed dashboards refused |
| **Chunk Health**          | Any chunk validation failure or abandoned transfer                                                                   |
| **Dashboard**             | Wrong or blocked dashboard logins, how many pages are open, and relayed agent dashboards' memory against its limit, and those shown in part |

The **Job** and **Instance** pickers pick out one proxy when Prometheus scrapes more than one, such as a
high-availability pair.

### Agents Dashboard

Key panels to monitor:

| Section             | What to Watch                                                                         |
|:--------------------|:--------------------------------------------------------------------------------------|
| **Overview**          | Unexpected agent count changes; an agent not connected, or on a backup endpoint; each agent's version; a TLS certificate near its expiry, and the agent it's in |
| **Connections**       | Failure spikes indicate proxy or network issues; a rejected connect is the proxy refusing the agent; an agent scraped through the proxy can't be read while it can't connect, so watch its job's `up`, which goes to 0, or missing for a path found through service discovery whose agent has gone |
| **Scrape Activity**   | Imbalanced load; unsuccessful scrapes point at a failing target; any `dropped` result; retries; a filter letting scrapes through unfiltered; an in-process source stuck past its scrape's timeout |
| **Paths & Discovery** | A path the proxy keeps refusing, by cause; paths waiting, taken over or retrying, and takeovers; a discovery file that fails to read, or has entries the agent skips |
| **Latency**           | Per-agent latency outliers point to slow targets; queue wait climbing means too few `agent.http.maxConcurrentClients` |
| **Agent Internals**   | Growing backlog means the agent is falling behind                                                     |
| **Dashboard**         | Wrong or blocked logins to a direct agent dashboard, and its requests refused for their Origin or Host; a relay to the proxy's screens page that's down or failing |

Every agent panel keys on `job`, so scrape each agent in a separate job, as in
[Scraping Internal Metrics](#scraping-internal-metrics).
